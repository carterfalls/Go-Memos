package io.github.carterfalls.gomemos.sync

import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** The fields kept identical on both servers. Visibility is stored in the server's form; attachments as sorted IDs. */
data class Fields(val content: String, val pinned: Boolean, val state: String, val visibility: String,
                  val attachments: List<String> = emptyList(), val space: String = "")

fun ServerMemo.fields() = Fields(content, pinned, state, visibility, attachments.map { it.id }.sorted(), space)

/** Last version both servers agreed on, per memo. One store per (phone server, server account). */
class BaselineStore(private val db: SqlDb) {
    init {
        db.transaction {
            db.exec("""CREATE TABLE IF NOT EXISTS base(id TEXT PRIMARY KEY, content TEXT NOT NULL, pinned INTEGER NOT NULL,
                       state TEXT NOT NULL, visibility TEXT NOT NULL)""")
            db.exec("CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        }
        // Added in 1.0.2; older baselines get an empty list, so existing attachments are copied on the next sync.
        runCatching { db.exec("ALTER TABLE base ADD COLUMN attachments TEXT NOT NULL DEFAULT ''") }
        runCatching { db.exec("ALTER TABLE base ADD COLUMN space TEXT NOT NULL DEFAULT ''") } // added in 1.1.0
    }

    fun get(id: String): Fields? = db.query("SELECT * FROM base WHERE id = ?", id, row = ::fields).firstOrNull()
    fun all(): Map<String, Fields> = db.query("SELECT * FROM base") { it.str("id") to fields(it) }.toMap()
    fun put(id: String, f: Fields) = db.exec("INSERT OR REPLACE INTO base(id, content, pinned, state, visibility, attachments, space) VALUES(?,?,?,?,?,?,?)",
        id, f.content, if (f.pinned) 1 else 0, f.state, f.visibility, f.attachments.joinToString(","), f.space)
    fun remove(id: String) = db.exec("DELETE FROM base WHERE id = ?", id)
    fun meta(key: String): String? = db.query("SELECT value FROM meta WHERE key = ?", key) { it.str("value") }.firstOrNull()
    fun setMeta(key: String, value: String) = db.exec("INSERT OR REPLACE INTO meta(key, value) VALUES(?, ?)", key, value)

    private fun fields(r: Row) = Fields(r.str("content"), r.bool("pinned"), r.str("state"), r.str("visibility"),
        r.str("attachments").split(',').filter { it.isNotEmpty() }, r.str("space"))
}

data class SyncReport(
    var toPhone: Int = 0, // memos created/updated/deleted on the phone's server
    var toServer: Int = 0, // memos created/updated/deleted on the server
    var conflicts: Int = 0, // conflict copies created
    var skipped: Int = 0, // changed during sync; retried next time
    var serverTotal: Int? = null,
    var phoneTotal: Int? = null,
) {
    /** IDs written during this sync (for diagnostics; not part of equality). */
    val changed: MutableList<String> = java.util.Collections.synchronizedList(mutableListOf())
    /** Memos one server refused (memo ID to reason). They are retried on every sync; the rest still syncs. */
    val failures: MutableMap<String, String> = java.util.Collections.synchronizedMap(linkedMapOf())
}

/**
 * Keeps the phone's own Memos server identical to the server for one account.
 *
 * Every memo has the same ID on both servers. A baseline (the last version both agreed on)
 * tells which side changed:
 *  - changed on one side only  -> copied to the other;
 *  - pin/archive and text changed on different sides -> merged;
 *  - text changed on both sides -> the server's text stays, and the phone's text is saved as
 *    a separate memo tagged #conflict on both servers (nothing is overwritten or lost);
 *  - deleted on one side and unchanged on the other -> deleted on the other;
 *  - deleted on one side but changed on the other -> the changed memo is restored.
 * Absences are confirmed with a direct read (listing uses offset paging, which can skip
 * a memo while others are deleted), and every write re-reads the target first so an edit
 * made during the sync is never overwritten (it is picked up on the next run).
 */
class MirrorSync(
    private val phone: MemosApi,
    private val phoneOwner: String,
    private val server: MemosApi,
    private val serverOwner: String,
    private val store: BaselineStore,
    private val parallelism: Int = 4,
    /** Spaces mirrored to the phone (`spaces/{id}`): every member's memos in them are synced too. */
    private val spaces: Set<String> = emptySet(),
    /** The phone's account for a member (by `users/{name}`), used to create and change that member's memos there. */
    private val phoneAs: (creator: String) -> MemosApi = { phone },
) {
    /** Full two-way sync: lists both servers. */
    fun fullSync(progress: (done: Int, total: Int) -> Unit = { _, _ -> }): SyncReport {
        val report = SyncReport()
        val p = listAll(phone, phoneOwner)
        val s = listAll(server, serverOwner)
        report.phoneTotal = p.size; report.serverTotal = s.size
        val base = store.all()
        val ids = (p.keys + s.keys + base.keys).toList()
        // First sync: copy brand-new server memos in parallel (the slow part on a phone).
        val bulk = ids.filter { it !in p && it !in base && it in s }
        runParallel(bulk) { id -> isolate(id, report) { copyToPhone(s.getValue(id)); synchronized(report) { report.toPhone++ } } }
        var done = bulk.size
        progress(done, ids.size)
        for (id in ids) {
            if (id in bulk) continue
            val before = report.toPhone + report.toServer + report.conflicts
            isolate(id, report) { reconcile(id, p[id], s[id], base[id], report, confirmAbsence = true) }
            if (report.toPhone + report.toServer + report.conflicts != before) report.changed += id
            if (++done % 200 == 0) progress(done, ids.size)
        }
        progress(ids.size, ids.size)
        store.setMeta("last_full_sync", java.time.Instant.now().toString())
        store.setMeta("server_total", s.size.toString())
        return report
    }

    /** Fast path after an edit on the phone: lists only the phone's server, checks each changed memo on the server. */
    fun pushPhoneChanges(): SyncReport {
        val report = SyncReport()
        val p = listAll(phone, phoneOwner)
        report.phoneTotal = p.size
        val base = store.all()
        for (id in changedOnPhone(p, base)) {
            val s = mine(server.getMemo(id), serverOwner)
            isolate(id, report) { reconcile(id, p[id], s, base[id], report, confirmAbsence = true) }
        }
        store.setMeta("last_push", java.time.Instant.now().toString())
        return report
    }

    /**
     * Read-only check that the phone holds exactly the server's memos, as the phone shows them
     * (text, pin, archive state, placement, files and creation time). Returns memo ID to what differs.
     */
    fun differences(): Map<String, String> {
        val p = listAll(phone, phoneOwner)
        val s = listAll(server, serverOwner)
        val out = linkedMapOf<String, String>()
        for ((id, sm) in s) {
            val pm = p[id]
            when {
                pm == null -> out[id] = "missing"
                !samePhone(pm, sm.fields()) -> out[id] = "content, pin, state, placement or files differ"
                pm.createTime != sm.createTime -> out[id] = "creation time differs"
            }
        }
        for (id in p.keys - s.keys) out[id] = "not on the source"
        return out
    }

    /** Phone changes not yet on the server. Reads only the phone's server, so it works offline. */
    fun pendingPhoneChanges(): Int = changedOnPhone(listAll(phone, phoneOwner), store.all()).size

    private fun changedOnPhone(p: Map<String, ServerMemo>, base: Map<String, Fields>): List<String> =
        p.filter { (id, m) -> base[id]?.let { !samePhone(m, it) } ?: true }.keys.toList() + base.keys.filter { it !in p }

    // ------------------------------------------------------------------ per-memo decision

    private fun reconcile(id: String, listedP: ServerMemo?, listedS: ServerMemo?, b: Fields?, r: SyncReport, confirmAbsence: Boolean) {
        val pm = if (listedP == null && confirmAbsence && (b != null || listedS != null)) mine(phone.getMemo(id), phoneOwner) else listedP
        val sm = if (listedS == null && confirmAbsence && (b != null || listedP != null)) mine(server.getMemo(id), serverOwner) else listedS
        when {
            pm == null && sm == null -> store.remove(id)
            pm != null && sm != null -> merge(id, pm, sm, b, r)
            pm != null -> when { // missing on the server
                b == null -> { copyToServer(pm); r.toServer++ }
                samePhone(pm, b) -> { if (unchanged(phone, id, pm)) { phoneAs(pm.creator).deleteMemo(id); store.remove(id); r.toPhone++ } else r.skipped++ }
                else -> { copyToServer(pm); r.toServer++ } // edited on the phone, deleted on the server: keep the edit
            }
            else -> when { // missing on the phone
                b == null -> { copyToPhone(sm!!); r.toPhone++ }
                sm!!.fields() == b -> { if (unchanged(server, id, sm)) { server.deleteMemo(id); store.remove(id); r.toServer++ } else r.skipped++ }
                else -> { copyToPhone(sm); r.toPhone++ } // deleted on the phone, edited on the server: keep the edit
            }
        }
    }

    private fun merge(id: String, pm: ServerMemo, sm: ServerMemo, b: Fields?, r: SyncReport) {
        // Without a baseline (e.g. both created the same ID), the server is treated as the reference.
        val base = b ?: sm.fields()
        val phoneChangedText = pm.content != base.content
        val serverChangedText = sm.content != base.content
        // With no history (b == null) a text difference cannot be attributed to one side, so both are kept.
        val conflict = if (b == null) pm.content != sm.content else phoneChangedText && serverChangedText && pm.content != sm.content
        fun <T> pick(phoneV: T, serverV: T, baseV: T): T = if (serverV != baseV) serverV else if (phoneV != baseV) phoneV else serverV
        val result = Fields(
            content = if (conflict) sm.content else pick(pm.content, sm.content, base.content),
            pinned = pick(pm.pinned, sm.pinned, base.pinned),
            state = pick(pm.state, sm.state, base.state),
            // A Space memo is shown as private on the phone; its visibility is managed on the server only.
            visibility = pick(onPhone(pm, base), sm.placement(), base.placement()).first,
            space = pick(onPhone(pm, base), sm.placement(), base.placement()).second,
            attachments = pm.fields().attachments.let { pa -> sm.fields().attachments.let { sa ->
                // Added on both sides differently: keep every file.
                if (pa != base.attachments && sa != base.attachments && pa != sa) (pa + sa).distinct().sorted() else pick(pa, sa, base.attachments)
            } },
        )
        val refs = (sm.attachments + pm.attachments).associateBy { it.id }
        if (conflict) {
            // Keep the phone's text as its own memo; the ID is derived from it so a retry cannot duplicate it.
            val copyId = "conflict-" + sha(id + "\u0000" + pm.content).take(26)
            val note = pm.content.trimEnd() + "\n\n#conflict (this phone's version of a memo that was also changed elsewhere)"
            // Files stay with the original memo (a file belongs to one memo).
            // The copy is the signed-in account's own memo (it holds this phone's text), even for another member's memo.
            val copy = pm.copy(id = copyId, content = note, attachments = emptyList(), creator = phoneOwner)
            copyToServer(copy); copyToPhone(server.getMemo(copyId) ?: copy)
            r.conflicts++
        }
        val toServer = diff(sm.fields(), result, serverSide = true)
        val serverFiles = result.attachments != sm.fields().attachments
        var newS = sm
        if (toServer != null || serverFiles) {
            if (!unchanged(server, id, sm)) { r.skipped++; return }
            newS = apply(server, phone, id, toServer, sm.fields().attachments, result.attachments, refs, null) ?: sm; r.toServer++
        }
        val phoneTarget = result.copy(visibility = phoneVis(result.visibility, result.space), space = phoneSpace(result.space))
        val toPhone = diff(pm.fields(), phoneTarget, serverSide = false)
        val phoneFiles = result.attachments != pm.fields().attachments
        if (toPhone != null || phoneFiles) {
            if (!unchanged(phone, id, pm)) { r.skipped++; return }
            apply(phoneAs(pm.creator), server, id, toPhone, pm.fields().attachments, result.attachments, refs, newS.updateTime); r.toPhone++
        }
        store.put(id, newS.fields())
    }

    // ------------------------------------------------------------------ copies

    /**
     * Writes a merge result to [target]. Attachment files are copied from [source] first; the memo is
     * linked to the old and new files while its text changes (Memos refuses text showing an unlinked
     * image), then to exactly the new set.
     */
    private fun apply(target: MemosApi, source: MemosApi, id: String, patch: MemoPatch?, current: List<String>, wanted: List<String>,
                      refs: Map<String, AttachmentRef>, updateTime: String?): ServerMemo? {
        val filesChange = wanted != current
        if (filesChange) {
            ensureFiles(target, source, wanted.mapNotNull(refs::get))
            target.setMemoAttachments(id, (current + wanted).distinct())
        }
        val updated = patch?.let { target.updateMemo(id, it.copy(updateTime = if (it.content != null) updateTime else null)) }
        if (filesChange && (current + wanted).distinct().sorted() != wanted) target.setMemoAttachments(id, wanted)
        return if (filesChange) target.getMemo(id) else updated
    }

    /** Copies attachment files missing on [target] from [source], under the same IDs. */
    private fun ensureFiles(target: MemosApi, source: MemosApi, files: List<AttachmentRef>) {
        for (a in files) {
            if (target.attachmentExists(a.id)) continue
            if (a.externalLink.isNotEmpty()) { target.createAttachment(a, null); continue }
            if (a.size > MAX_FILE_BYTES) throw ApiException(413, "${a.filename} is larger than ${MAX_FILE_BYTES / 1_000_000} MB and is not copied yet")
            target.createAttachment(a, source.downloadAttachment(a))
        }
    }

    private fun copyToPhone(sm: ServerMemo) {
        val as_ = phoneAs(sm.creator) // the memo's own author on the phone, as on the server
        ensureFiles(as_, server, sm.attachments)
        when (as_.createMemo(sm.id, sm.content, phoneVis(sm.visibility, sm.space), sm.pinned, sm.createTime, sm.attachments.map { it.id },
            phoneSpace(sm.space).ifEmpty { null })) {
            is CreateResult.Created, CreateResult.AlreadyExists -> Unit
        }
        // Memos ignores "pinned" when creating a memo, so pin and archive are set afterwards.
        if (sm.pinned || sm.state != "NORMAL") as_.updateMemo(sm.id, MemoPatch(pinned = sm.pinned.takeIf { it }, state = sm.state.takeIf { it != "NORMAL" }))
        store.put(sm.id, sm.fields())
    }

    private fun copyToServer(pm: ServerMemo) {
        if (pm.creator.isNotEmpty() && pm.creator != phoneOwner)
            throw ApiException(403, "created by ${pm.creator.removePrefix("users/")} and no longer on your server; it can only be restored there")
        ensureFiles(server, phone, pm.attachments)
        when (server.createMemo(pm.id, pm.content, pm.visibility, pm.pinned, pm.createTime, pm.attachments.map { it.id }, pm.space.ifEmpty { null })) {
            is CreateResult.Created, CreateResult.AlreadyExists -> Unit
        }
        if (pm.pinned || pm.state != "NORMAL") server.updateMemo(pm.id, MemoPatch(pinned = pm.pinned.takeIf { it }, state = pm.state.takeIf { it != "NORMAL" }))
        store.put(pm.id, pm.fields())
    }

    // ------------------------------------------------------------------ helpers

    /**
     * A memo that a server refuses (e.g. too long, invalid) is recorded and skipped, so it cannot block
     * every other memo. Connection and sign-in problems still stop the whole sync (nothing is lost).
     */
    private inline fun isolate(id: String, report: SyncReport, block: () -> Unit) {
        try { block() } catch (e: ApiException) { report.failures[id] = (e.message ?: "refused").take(200) }
    }

    /** Re-reads [id] and checks it still matches what this sync decided on. */
    private fun unchanged(api: MemosApi, id: String, seen: ServerMemo): Boolean = api.getMemo(id)?.fields() == seen.fields()

    private fun samePhone(pm: ServerMemo, b: Fields) = pm.content == b.content && pm.pinned == b.pinned && pm.state == b.state &&
        onPhone(pm, b) == b.placement() && pm.fields().attachments == b.attachments

    // A memo's "placement" is its visibility plus its Space. A Space that is not on the phone is shown as private there,
    // and that placement is then managed on the server only.
    private fun ServerMemo.placement() = visibility to space
    private fun Fields.placement() = visibility to space
    private fun mirrored(space: String) = space.isNotEmpty() && space in spaces
    private fun phoneVis(v: String, space: String) = if (v == "SPACE" && !mirrored(space)) "PRIVATE" else v
    private fun phoneSpace(space: String) = if (mirrored(space)) space else ""
    /** The phone memo's placement in server terms: unchanged unless the user actually changed it on the phone. */
    private fun onPhone(pm: ServerMemo, base: Fields): Pair<String, String> {
        val expected = phoneVis(base.visibility, base.space) to phoneSpace(base.space)
        return if (pm.visibility to pm.space == expected) base.placement() else pm.visibility to pm.space
    }

    private fun diff(from: Fields, to: Fields, serverSide: Boolean): MemoPatch? {
        val p = MemoPatch(
            content = to.content.takeIf { it != from.content },
            pinned = to.pinned.takeIf { it != from.pinned },
            state = to.state.takeIf { it != from.state },
            visibility = to.visibility.takeIf { (it != from.visibility || to.space != from.space) },
            // Memos requires visibility and Space to change together.
            space = to.space.takeIf { to.visibility != from.visibility || it != from.space },
        )
        return p.takeUnless { it.isEmpty() }
    }

    private fun mine(m: ServerMemo?, owner: String) = m?.takeIf { it.creator.isEmpty() || it.creator == owner || mirrored(it.space) }

    private fun listAll(api: MemosApi, owner: String): Map<String, ServerMemo> {
        val out = LinkedHashMap<String, ServerMemo>()
        // Own memos, plus every member's memos in the mirrored Spaces.
        val scopes = listOf<Pair<String?, String?>>(owner to null) + spaces.map { null to it }
        for ((creator, space) in scopes) for (state in listOf("NORMAL", "ARCHIVED")) {
            var token = ""
            do {
                val page = api.listMemos(state, token, 1000, creator, space)
                page.memos.filter { mine(it, owner) != null }.forEach { out[it.id] = it }
                token = page.nextPageToken
            } while (token.isNotEmpty())
        }
        return out
    }

    private fun runParallel(ids: List<String>, work: (String) -> Unit) {
        if (ids.isEmpty()) return
        val pool = Executors.newFixedThreadPool(parallelism)
        val errors = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        ids.forEach { id -> pool.execute { if (errors.isEmpty()) runCatching { work(id) }.onFailure { errors += it } } }
        pool.shutdown(); pool.awaitTermination(2, TimeUnit.HOURS)
        errors.firstOrNull()?.let { throw it }
    }

    companion object {
        /** Files above this size are reported instead of copied (they would be held in memory on the phone). */
        const val MAX_FILE_BYTES = 50_000_000L
        /** Memos in a server "Space" are shown as private on the phone (the phone has no Spaces). */
        fun phoneVisibility(v: String) = if (v == "SPACE") "PRIVATE" else v
        private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
        fun newId(): String = UUID.randomUUID().toString()
    }
}
