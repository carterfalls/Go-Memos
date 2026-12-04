package io.github.carterfalls.gomemos.sync

/**
 * Accounts on the phone's own Memos server, kept faithful to the server:
 *  - the signed-in account has the same server-wide role as on the server;
 *  - when that role is USER, a separate hidden admin account does the phone's housekeeping
 *    (settings, stand-in accounts), so the user's own account is not more powerful than on the server;
 *  - other Space members exist as stand-in accounts with the same usernames.
 * Tokens are kept by [tokens], which the app backs with encrypted storage.
 */
class PhoneAccounts(
    private val phoneUrl: String,
    private val me: String, // username
    private val myToken: String,
    private val tokens: TokenStore,
    private val newPassword: () -> String,
) {
    interface TokenStore { fun get(key: String): String?; fun put(key: String, token: String) }

    val mine: HttpMemosApi get() = HttpMemosApi(phoneUrl, myToken)

    /** Account allowed to change server settings and create accounts on the phone. */
    fun admin(): HttpMemosApi = tokens.get(ADMIN_KEY)?.let { HttpMemosApi(phoneUrl, it) } ?: mine

    /** Gives the signed-in account the same server-wide role as on the server. */
    @Synchronized
    fun alignRole(serverRole: String) {
        val current = mine.currentRole()
        if (current == serverRole) return
        if (serverRole == "USER" && current == "ADMIN") {
            if (tokens.get(ADMIN_KEY) == null) {
                val pw = newPassword()
                mine.createUser(ADMIN_NAME, pw, "ADMIN")
                tokens.put(ADMIN_KEY, HttpMemosApi.createDeviceToken(phoneUrl, ADMIN_NAME, pw, "Phone housekeeping"))
            }
            admin().setUserRole(me, "USER")
        } else if (serverRole == "ADMIN") {
            admin().setUserRole(me, "ADMIN")
        }
    }

    /**
     * The phone account for [username]: the signed-in account, or a stand-in created on first use.
     * Synchronized: parallel copies of a new member's memos must not create the account twice.
     */
    @Synchronized
    fun forUser(username: String): HttpMemosApi {
        if (username == me) return mine
        tokens.get("standin:$username")?.let { return HttpMemosApi(phoneUrl, it) }
        val pw = newPassword()
        admin().createUser(username, pw)
        val token = HttpMemosApi.createDeviceToken(phoneUrl, username, pw, "Stand-in for a Space member")
        tokens.put("standin:$username", token)
        return HttpMemosApi(phoneUrl, token)
    }

    companion object {
        const val ADMIN_NAME = "phone-admin"
        private const val ADMIN_KEY = "admin"
    }
}
