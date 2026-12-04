package io.github.carterfalls.gomemos.sync

import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

class JdbcSqlDb(url: String) : SqlDb {
    val connection: Connection = DriverManager.getConnection(url)
    private var depth = 0

    override fun exec(sql: String, vararg args: Any?) {
        connection.prepareStatement(sql).use { st -> bind(st, args); st.execute() }
    }

    override fun <T> query(sql: String, vararg args: Any?, row: (Row) -> T): List<T> =
        connection.prepareStatement(sql).use { st ->
            bind(st, args)
            st.executeQuery().use { rs -> val r = JdbcRow(rs); buildList { while (rs.next()) add(row(r)) } }
        }

    override fun <T> transaction(block: () -> T): T {
        if (depth > 0) { depth++; try { return block() } finally { depth-- } }
        connection.autoCommit = false
        depth = 1
        try {
            val result = block()
            connection.commit()
            return result
        } catch (e: Throwable) {
            connection.rollback(); throw e
        } finally {
            depth = 0; connection.autoCommit = true
        }
    }

    private fun bind(st: java.sql.PreparedStatement, args: Array<out Any?>) =
        args.forEachIndexed { i, a -> st.setObject(i + 1, if (a is Boolean) (if (a) 1 else 0) else a) }

    private class JdbcRow(val rs: ResultSet) : Row {
        override fun string(column: String): String? = rs.getString(column)
        override fun long(column: String): Long? = rs.getLong(column).takeUnless { rs.wasNull() }
    }
}

class MutableClock(var instant: Instant = Instant.parse("2026-11-24T12:00:00Z")) : Clock() {
    override fun getZone() = ZoneOffset.UTC
    override fun withZone(zone: java.time.ZoneId?) = this
    override fun instant() = instant
    fun advance(seconds: Long) { instant = instant.plusSeconds(seconds) }
}

/**
 * In-memory server mimicking verified Memos v0.31.0 behaviour: offset paging,
 * 409 on a repeated create ID, 404 after delete, and updateTime changing only
 * when the client asks for it (content edits from this client do).
 */
/** Thread-safe like a real server: the sync copies several memos in parallel. */
class FakeMemosApi(private val clock: MutableClock) : MemosApi {
    val memos = linkedMapOf<String, ServerMemo>()
    var offline = false
    var rejectAuth = false
    /** Apply the next create on the server, then fail as if the response was lost. */
    var loseNextCreateResponse = false
    var calls = 0

    private fun gate() {
        calls++
        if (rejectAuth) throw AuthException("401")
        if (offline) throw NetworkException("offline")
    }

    private fun now() = clock.instant().toString()

    var currentUser = "users/me"

    @Synchronized fun seed(id: String, content: String, state: String = "NORMAL", pinned: Boolean = false, create: String = "2020-01-01T00:00:00Z",
             creator: String = currentUser, visibility: String = "PRIVATE", space: String = "") {
        memos[id] = ServerMemo(id, content, pinned, state, visibility, create, create, emptyList(), creator = creator, space = space)
    }

    /** An edit made elsewhere (web UI with update_time, or an API client without). */
    @Synchronized fun editElsewhere(id: String, content: String? = null, pinned: Boolean? = null, state: String? = null, bumpTime: Boolean = false) {
        val m = memos.getValue(id)
        memos[id] = m.copy(content = content ?: m.content, pinned = pinned ?: m.pinned, state = state ?: m.state,
            tags = emptyList(), updateTime = if (bumpTime) now() else m.updateTime)
    }

    /** Like Memos: lists the caller's memos plus other accounts' PUBLIC/PROTECTED ones, unless filtered by creator. */
    @Synchronized override fun listMemos(state: String, pageToken: String, pageSize: Int, creator: String?, space: String?): MemoPage {
        gate()
        val all = memos.values.filter { it.state == state && (it.creator == currentUser || it.visibility != "PRIVATE") }
            .filter { creator == null || it.creator == creator }.filter { space == null || it.space == space }.sortedWith(compareByDescending<ServerMemo> { it.pinned }.thenByDescending { it.createTime })
        val offset = pageToken.ifEmpty { "0" }.toInt()
        val page = all.drop(offset).take(pageSize)
        val next = if (offset + pageSize < all.size) (offset + pageSize).toString() else ""
        return MemoPage(page, next)
    }

    @Synchronized override fun getMemo(id: String): ServerMemo? { gate(); return memos[id] }

    /** Attachment files by ID, and which memo each is linked to. */
    val files = linkedMapOf<String, Pair<AttachmentRef, ByteArray?>>()

    @Synchronized fun seedFile(id: String, filename: String = "$id.png", bytes: ByteArray = id.toByteArray(), type: String = "image/png") {
        files[id] = AttachmentRef(id, filename, type, size = bytes.size.toLong()) to bytes
    }

    @Synchronized fun attach(memoId: String, vararg ids: String) {
        val m = memos.getValue(memoId); memos[memoId] = m.copy(attachments = ids.map { files.getValue(it).first })
    }

    /** Like Memos: text showing /file/attachments/<id>/... needs that attachment linked to the memo. */
    private fun checkImages(content: String, linked: List<String>) {
        Regex("/file/attachments/([A-Za-z0-9-]+)/").findAll(content).map { it.groupValues[1] }.firstOrNull { it !in linked }?.let {
            throw ApiException(400, "managed image attachment $it must be bound to the memo")
        }
    }

    @Synchronized override fun createMemo(id: String, content: String, visibility: String, pinned: Boolean, createTime: String,
                            attachmentIds: List<String>, space: String?): CreateResult {
        gate()
        if (id in memos) return CreateResult.AlreadyExists
        checkImages(content, attachmentIds)
        // Like Memos v0.31: "pinned" is ignored on creation.
        val m = ServerMemo(id, content, false, "NORMAL", visibility, createTime, now(), emptyList(), creator = currentUser,
            attachments = attachmentIds.map { files[it]?.first ?: throw ApiException(400, "attachment $it not found") }, space = space.orEmpty())
        memos[id] = m
        if (loseNextCreateResponse) { loseNextCreateResponse = false; throw NetworkException("response lost") }
        return CreateResult.Created(m)
    }

    @Synchronized override fun updateMemo(id: String, patch: MemoPatch): ServerMemo {
        gate()
        val m = memos[id] ?: throw ApiException(404, "not found")
        patch.content?.let { checkImages(it, m.attachments.map { a -> a.id }) }
        val u = m.copy(
            content = patch.content ?: m.content, pinned = patch.pinned ?: m.pinned, state = patch.state ?: m.state,
            visibility = patch.visibility ?: m.visibility, tags = emptyList(), space = patch.space ?: m.space,
            updateTime = patch.updateTime ?: if (patch.content != null) now() else m.updateTime,
        )
        memos[id] = u
        return u
    }

    @Synchronized override fun deleteMemo(id: String) { gate(); memos.remove(id) }

    @Synchronized override fun attachmentExists(id: String): Boolean { gate(); return id in files }
    @Synchronized override fun downloadAttachment(a: AttachmentRef): ByteArray { gate(); return files[a.id]?.second ?: throw ApiException(404, "no file") }
    @Synchronized override fun createAttachment(a: AttachmentRef, content: ByteArray?) { gate(); files.putIfAbsent(a.id, a to content) }
    @Synchronized override fun setMemoAttachments(memoId: String, attachmentIds: List<String>) {
        gate()
        val m = memos[memoId] ?: throw ApiException(404, "not found")
        checkImages(m.content, attachmentIds)
        memos[memoId] = m.copy(attachments = attachmentIds.map { files[it]?.first ?: throw ApiException(400, "attachment $it not found") })
    }
}
