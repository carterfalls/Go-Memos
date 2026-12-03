package io.github.carterfalls.gomemos.sync

/**
 * Copies the server's Spaces that the signed-in account belongs to onto the phone's server:
 * title, description, icon, members and their roles. One-way (the server decides Spaces).
 *
 * Other members exist on the phone as stand-in accounts with the same usernames, so their memos
 * keep their authors. Each phone Space is created by an account that is an ADMIN of the server
 * Space (the signed-in account when it is one), and every member gets the same role, so the phone
 * allows exactly the edits the server allows.
 */
class SpaceMirror(
    private val server: HttpMemosApi,
    private val me: String, // username, without "users/"
    /** The phone account for a username: the signed-in account, or a stand-in created on demand. */
    private val phoneAs: (username: String) -> HttpMemosApi,
) {
    data class Result(val spaces: Set<String>, val failures: Map<String, String>)

    fun sync(): Result {
        val mirrored = linkedSetOf<String>()
        val failures = linkedMapOf<String, String>()
        for (s in server.listSpaces()) {
            try {
                val members = server.listSpaceMembers(s.id)
                val admins = members.filterValues { it == "ADMIN" }.keys
                val owner = if (me in admins) me else admins.firstOrNull() ?: me
                val ownerApi = phoneAs(owner)
                if (!ownerApi.spaceExists(s.id)) ownerApi.createSpace(s)
                else ownerApi.listSpaces().firstOrNull { it.id == s.id }?.let { p ->
                    if (p.title != s.title || p.description != s.description || normalized(p.iconJson) != normalized(s.iconJson)) ownerApi.updateSpace(s)
                }
                val onPhone = ownerApi.listSpaceMembers(s.id)
                for ((user, role) in members) {
                    when {
                        user !in onPhone -> {
                            // The member's phone account must exist before the invitation ("user not found" otherwise).
                            val memberApi = phoneAs(user)
                            ownerApi.inviteToSpace(s.id, user, role); memberApi.acceptSpaceInvitation(s.id, user)
                        }
                        onPhone[user] != role -> ownerApi.setSpaceMemberRole(s.id, user, role)
                    }
                }
                for (user in onPhone.keys - members.keys) if (user != owner) ownerApi.removeSpaceMember(s.id, user)
                mirrored += "spaces/${s.id}"
            } catch (e: ApiException) {
                failures["Space ${s.title}"] = (e.message ?: "refused").take(200)
            }
        }
        return Result(mirrored, failures)
    }

    private fun normalized(icon: String) = icon.takeUnless { it == "null" }.orEmpty().replace(" ", "")
}
