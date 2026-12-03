package io.github.carterfalls.gomemos.sync

/** Memo as the server reports it. `id` is the part after `memos/`. */
data class ServerMemo(
    val id: String,
    val content: String,
    val pinned: Boolean,
    val state: String, // NORMAL | ARCHIVED
    val visibility: String, // PRIVATE | PROTECTED | PUBLIC | SPACE
    val createTime: String,
    val updateTime: String,
    val tags: List<String>,
    /** Raw JSON arrays kept for display; not edited offline in this phase. */
    val attachmentsJson: String = "[]",
    val relationsJson: String = "[]",
    /** Resource name of the account that created the memo, e.g. `users/alice`. */
    val creator: String = "",
    val attachments: List<AttachmentRef> = emptyList(),
    /** `spaces/{id}` for a memo placed in a Space, else empty. */
    val space: String = "",
)

/** A file attached to a memo. `id` is the part after `attachments/`; the same ID is used on both servers. */
data class AttachmentRef(val id: String, val filename: String, val type: String, val externalLink: String = "", val size: Long = 0)

data class MemoPage(val memos: List<ServerMemo>, val nextPageToken: String)

/** Fields the client may change. Only non-null fields are sent. */
data class MemoPatch(
    val content: String? = null,
    val pinned: Boolean? = null,
    val state: String? = null,
    val visibility: String? = null,
    /** Explicit update time to record (used when copying a change, so both servers show the same time). */
    val updateTime: String? = null,
    /** Moves the memo into this Space (`spaces/{id}`); sent together with [visibility]. */
    val space: String? = null,
) {
    fun isEmpty() = content == null && pinned == null && state == null && visibility == null
}

sealed interface CreateResult {
    data class Created(val memo: ServerMemo) : CreateResult
    /** A memo with this ID exists: a previous attempt may have succeeded. */
    data object AlreadyExists : CreateResult
}

/** The server could not be reached, or the outcome of the request is unknown. */
class NetworkException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Credentials were rejected. Sync stops; nothing local is discarded. */
class AuthException(message: String) : Exception(message)

/** The server answered with an error that is not one of the above. */
class ApiException(val httpStatus: Int, message: String) : Exception(message)

/**
 * The small, stable subset of the Memos v1 REST API the sync engine depends on.
 * See phase0/FINDINGS.md for the verified behaviour of each call.
 */
interface MemosApi {
    /** Lists memos in [state]. With [creator], only that account's own memos (the server
     * otherwise also returns other accounts' public and shared memos). */
    fun listMemos(state: String, pageToken: String, pageSize: Int = 1000, creator: String? = null, space: String? = null): MemoPage
    /** Returns null when the memo does not exist (HTTP 404). */
    fun getMemo(id: String): ServerMemo?
    /** [attachmentIds] are linked at creation, which Memos requires when the text shows an attached image. */
    fun createMemo(id: String, content: String, visibility: String, pinned: Boolean, createTime: String,
                   attachmentIds: List<String> = emptyList(), space: String? = null): CreateResult
    /** Content changes also refresh the server's update time, as the official web UI does. */
    fun updateMemo(id: String, patch: MemoPatch): ServerMemo
    fun deleteMemo(id: String)

    fun attachmentExists(id: String): Boolean
    /** The file's bytes. Not used for external links. */
    fun downloadAttachment(a: AttachmentRef): ByteArray
    /** Creates the attachment under its own ID; an existing one with that ID counts as done. */
    fun createAttachment(a: AttachmentRef, content: ByteArray?)
    /** Replaces the memo's attachment list. */
    fun setMemoAttachments(memoId: String, attachmentIds: List<String>)
}

/** A Memos Space. [myRole] is the signed-in account's role in it (ADMIN or USER). */
data class SpaceInfo(val id: String, val title: String, val description: String, val iconJson: String = "", val myRole: String = "")
