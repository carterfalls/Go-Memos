package io.github.carterfalls.gomemos.sync

/**
 * Moves the phone's memos to another Memos version (typically an older one, after the server was
 * moved back) without converting any database. Memos can only upgrade its database, never downgrade it,
 * so instead a fresh, empty server running the target version is filled from the current one through
 * the official API of each version: the same memo IDs, creation times, text, pins, archive state,
 * placement, files, Spaces and members. Each version only ever reads and writes its own database.
 *
 * The source is never written to. The result is checked memo by memo before the app switches to it,
 * and the app keeps the source data as a backup.
 */
class PhoneRebuild(
    /** The phone's current server, as the signed-in user. */
    private val from: HttpMemosApi,
    /** Username of the signed-in user. */
    private val me: String,
    /** Whether the target version has Spaces (versions before 0.31 do not). */
    private val toSupportsSpaces: Boolean,
) {
    data class Plan(
        val memos: Int,
        /** Own memos in a Space: kept, but private on the phone when the target version has no Spaces. */
        val ownSpaceMemos: Int,
        /** Other members' Space memos: left out when the target version has no Spaces (they stay in the backup and on the server). */
        val othersSpaceMemos: Int,
    )

    /**
     * [leftOut]: other members' Space memos not copied (target without Spaces).
     * [madePrivate]: own Space memos copied as private memos (target without Spaces).
     */
    data class Result(val copied: Int, val leftOut: Set<String>, val spaces: Set<String>, val madePrivate: Set<String> = emptySet())

    companion object {
        /**
         * Connecting a server to a phone that was used on its own: copies every memo of the phone-only copy
         * ([from], signed in as [fromUser]) into a fresh phone server ([to], signed in as [toUser], the
         * server account's username), with the same IDs, creation times, text, pins, archive state,
         * visibility and files, then checks the result. The first sync with the server then uploads them;
         * their IDs are unique, so they never clash with the server's memos. Throws [Failed] if anything
         * could not be copied exactly. The source is never written to. Returns the number of memos copied.
         */
        fun copyOwnMemos(from: MemosApi, fromUser: String, to: MemosApi, toUser: String, store: BaselineStore,
                         progress: (done: Int, total: Int) -> Unit = { _, _ -> }): Int {
            val sync = MirrorSync(to, "users/$toUser", from, "users/$fromUser", store)
            val r = sync.fullSync(progress)
            if (r.failures.isNotEmpty()) throw Failed("${r.failures.size} memo(s) could not be copied, e.g. ${r.failures.values.first()}")
            if (r.toServer > 0 || r.conflicts > 0) throw Failed("The copy unexpectedly changed the source")
            val diff = sync.differences()
            if (diff.isNotEmpty()) throw Failed("${diff.size} memo(s) differ after copying, e.g. ${diff.entries.first().let { "${it.key}: ${it.value}" }}")
            return r.serverTotal ?: 0
        }

        /**
         * Updates the sync history after a rebuild, so the next syncs neither treat left-out memos as deleted
         * on the phone nor treat own Space memos made private by the rebuild as the user's choice.
         */
        fun adoptBaseline(store: BaselineStore, result: Result) {
            result.leftOut.forEach(store::remove)
            for (id in result.madePrivate) store.get(id)?.let { store.put(id, it.copy(visibility = "PRIVATE", space = "")) }
            store.setMeta("spaces", result.spaces.joinToString(","))
        }
    }

    class Failed(message: String) : Exception(message)

    /** What a rebuild would keep and leave out. Reads only the source. */
    fun plan(): Plan {
        val memos = listSource()
        val inSpaces = memos.values.filter { it.space.isNotEmpty() }
        val others = inSpaces.count { it.creator.isNotEmpty() && it.creator != "users/$me" }
        return Plan(memos.size, inSpaces.size - others, if (toSupportsSpaces) 0 else others)
    }

    /**
     * Fills the new, empty server, reached through [to] (its first account is the signed-in user). [serverRole] is the user's role on the server they sync with (the phone copies it);
     * [contentLimit] is set first so long memos fit. Throws [Failed] if anything could not be copied exactly.
     */
    fun run(to: PhoneAccounts, serverRole: String, contentLimit: Int, store: BaselineStore, progress: (done: Int, total: Int) -> Unit = { _, _ -> }): Result {
        to.alignRole(serverRole)
        val admin = to.admin()
        admin.disallowRegistration()
        admin.setContentLengthLimit(contentLimit)

        val spaces = if (toSupportsSpaces) {
            val sm = SpaceMirror(from, me, to::forUser).sync()
            if (sm.failures.isNotEmpty()) throw Failed("Space ${sm.failures.keys.first()} could not be copied: ${sm.failures.values.first()}")
            sm.spaces
        } else emptySet()

        val owner = "users/$me"
        fun sync() = MirrorSync(to.mine, owner, from, owner, store, spaces = spaces,
            phoneAs = { creator -> to.forUser(creator.removePrefix("users/")) })
        val report = sync().fullSync(progress)
        if (report.failures.isNotEmpty())
            throw Failed("${report.failures.size} memo(s) could not be copied, e.g. ${report.failures.values.first()}")
        if (report.toServer > 0 || report.conflicts > 0) throw Failed("The copy unexpectedly changed the source") // never expected
        val diff = sync().differences()
        if (diff.isNotEmpty()) throw Failed("${diff.size} memo(s) differ after copying, e.g. ${diff.entries.first().let { "${it.key}: ${it.value}" }}")

        val onTarget = listIds(to.mine, owner, spaces)
        val source = listSource()
        val madePrivate = if (toSupportsSpaces) emptySet() else source.values.filter { it.space.isNotEmpty() && it.id in onTarget }.map { it.id }.toSet()
        return Result(onTarget.size, source.keys - onTarget, spaces, madePrivate)
    }

    /** Every memo the phone currently mirrors: own memos and all memos in its Spaces, both states. */
    private fun listSource(): Map<String, ServerMemo> {
        val spaces = from.listSpaces().map { "spaces/${it.id}" }
        val out = LinkedHashMap<String, ServerMemo>()
        val scopes = listOf<Pair<String?, String?>>("users/$me" to null) + spaces.map { null to it }
        for ((creator, space) in scopes) for (state in listOf("NORMAL", "ARCHIVED")) {
            var token = ""
            do {
                val page = from.listMemos(state, token, 1000, creator, space)
                page.memos.forEach { out[it.id] = it }
                token = page.nextPageToken
            } while (token.isNotEmpty())
        }
        return out
    }

    private fun listIds(api: MemosApi, owner: String, spaces: Set<String>): Set<String> {
        val out = HashSet<String>()
        val scopes = listOf<Pair<String?, String?>>(owner to null) + spaces.map { null to it }
        for ((creator, space) in scopes) for (state in listOf("NORMAL", "ARCHIVED")) {
            var token = ""
            do {
                val page = api.listMemos(state, token, 1000, creator, space)
                page.memos.forEach { out += it.id }
                token = page.nextPageToken
            } while (token.isNotEmpty())
        }
        return out
    }
}
