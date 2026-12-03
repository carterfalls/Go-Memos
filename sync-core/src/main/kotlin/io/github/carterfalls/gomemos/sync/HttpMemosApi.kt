package io.github.carterfalls.gomemos.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/** Memos v1 REST client. The token is held only in memory and never logged. */
class HttpMemosApi(
    baseUrl: String,
    private val token: String,
    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(60, TimeUnit.SECONDS).build(),
) : MemosApi {
    private val base: HttpUrl = baseUrl.trimEnd('/').toHttpUrl()
    private val json = Json { ignoreUnknownKeys = true }
    private val jsonType = "application/json".toMediaType()

    private fun url(path: String, query: Map<String, String> = emptyMap()): HttpUrl =
        base.newBuilder().addPathSegments(path).apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()

    private fun call(builder: Request.Builder): Pair<Int, String> {
        val request = builder.header("Authorization", "Bearer $token").header("Accept", "application/json").build()
        try {
            client.newCall(request).execute().use { r ->
                val body = r.body?.string().orEmpty()
                if (r.code == 401) throw AuthException("Server rejected the credentials (401)")
                return r.code to body
            }
        } catch (e: IOException) {
            // Includes timeouts after the request was sent: the outcome is unknown.
            throw NetworkException("${request.method} ${request.url.encodedPath} failed: ${e.javaClass.simpleName}", e)
        }
    }

    private fun fail(code: Int, body: String): Nothing {
        if (code >= 500) throw NetworkException("Server error $code")
        // Memos' request limits: back off and retry later rather than treating it as a failure.
        if (code == 429 || "too many requests" in body) throw NetworkException("The server asked to slow down; will retry")
        throw ApiException(code, describeRefusal(code, body))
    }


    override fun listMemos(state: String, pageToken: String, pageSize: Int, creator: String?, space: String?): MemoPage {
        val q = mutableMapOf("state" to state, "pageSize" to pageSize.toString())
        fun quoted(v: String) = "\"" + v.replace("\"", "") + "\""
        listOfNotNull(creator?.let { "creator == " + quoted(it) }, space?.let { "space == " + quoted(it) })
            .takeIf { it.isNotEmpty() }?.let { q["filter"] = it.joinToString(" && ") }
        if (pageToken.isNotEmpty()) q["pageToken"] = pageToken
        val (code, body) = call(Request.Builder().url(url("api/v1/memos", q)).get())
        if (code != 200) fail(code, body)
        val obj = json.parseToJsonElement(body).jsonObject
        val memos = (obj["memos"] as? JsonArray)?.map { parseMemo(it.jsonObject) }.orEmpty()
        return MemoPage(memos, obj.str("nextPageToken"))
    }

    override fun getMemo(id: String): ServerMemo? {
        val (code, body) = call(Request.Builder().url(url("api/v1/memos/$id")).get())
        // 403: the memo exists but is no longer visible to this account (e.g. moved out of a shared Space).
        if (code == 404 || code == 403) return null
        if (code != 200) fail(code, body)
        return parseMemo(json.parseToJsonElement(body).jsonObject)
    }

    override fun createMemo(id: String, content: String, visibility: String, pinned: Boolean, createTime: String,
                            attachmentIds: List<String>, space: String?): CreateResult {
        val payload = buildJsonObject {
            put("content", content); put("visibility", visibility); put("pinned", pinned); put("createTime", createTime)
            if (!space.isNullOrEmpty()) put("space", space)
            if (attachmentIds.isNotEmpty()) put("attachments", JsonArray(attachmentIds.map { buildJsonObject { put("name", "attachments/$it") } }))
        }
        val (code, body) = call(Request.Builder().url(url("api/v1/memos", mapOf("memoId" to id)))
            .post(payload.toString().toRequestBody(jsonType)))
        if (code == 409) return CreateResult.AlreadyExists
        if (code != 200) fail(code, body)
        return CreateResult.Created(parseMemo(json.parseToJsonElement(body).jsonObject))
    }

    override fun updateMemo(id: String, patch: MemoPatch): ServerMemo {
        val mask = mutableListOf<String>()
        val payload = buildJsonObject {
            patch.content?.let { put("content", it); mask += "content"; mask += "update_time" }
            patch.updateTime?.let { put("updateTime", it); if ("update_time" !in mask) mask += "update_time" }
            patch.pinned?.let { put("pinned", it); mask += "pinned" }
            patch.state?.let { put("state", it); mask += "state" }
            patch.visibility?.let { put("visibility", it); mask += "visibility" }
            patch.space?.let { put("space", it); mask += "space" }
        }
        val (code, body) = call(Request.Builder().url(url("api/v1/memos/$id", mapOf("updateMask" to mask.joinToString(","))))
            .patch(payload.toString().toRequestBody(jsonType)))
        if (code == 404) throw ApiException(404, "memo not found")
        if (code != 200) fail(code, body)
        return parseMemo(json.parseToJsonElement(body).jsonObject)
    }

    override fun attachmentExists(id: String): Boolean {
        val (code, body) = call(Request.Builder().url(url("api/v1/attachments/$id")).get())
        if (code == 404) return false
        if (code != 200) fail(code, body)
        return true
    }

    override fun downloadAttachment(a: AttachmentRef): ByteArray {
        val request = Request.Builder().url(base.newBuilder().addPathSegments("file/attachments").addPathSegment(a.id).addPathSegment(a.filename).build())
            .header("Authorization", "Bearer $token").build()
        try {
            client.newCall(request).execute().use { r ->
                if (r.code == 401) throw AuthException("Server rejected the credentials (401)")
                if (r.code != 200) fail(r.code, "attachment ${a.filename}: HTTP ${r.code}")
                return r.body!!.bytes()
            }
        } catch (e: IOException) { throw NetworkException("download of ${a.filename} failed", e) }
    }

    override fun createAttachment(a: AttachmentRef, content: ByteArray?) {
        val payload = buildJsonObject {
            put("filename", a.filename); put("type", a.type)
            if (content != null) put("content", java.util.Base64.getEncoder().encodeToString(content))
            if (a.externalLink.isNotEmpty()) put("externalLink", a.externalLink)
        }
        val (code, body) = call(Request.Builder().url(url("api/v1/attachments", mapOf("attachmentId" to a.id)))
            .post(payload.toString().toRequestBody(jsonType)))
        if (code == 409 || (code == 400 && "already exists" in body)) return
        if (code != 200) fail(code, body)
    }

    override fun setMemoAttachments(memoId: String, attachmentIds: List<String>) {
        val payload = buildJsonObject {
            put("name", "memos/$memoId")
            put("attachments", JsonArray(attachmentIds.map { buildJsonObject { put("name", "attachments/$it") } }))
        }
        val (code, body) = call(Request.Builder().url(url("api/v1/memos/$memoId/attachments")).patch(payload.toString().toRequestBody(jsonType)))
        if (code != 200) fail(code, body)
    }

    override fun deleteMemo(id: String) {
        val (code, body) = call(Request.Builder().url(url("api/v1/memos/$id")).delete())
        if (code == 404) return // already gone: the desired end state
        if (code != 200) fail(code, body)
    }

    /** Turns off sign-ups, so other apps on the phone cannot create accounts on the phone's own server. Best effort. */
    fun disallowRegistration() {
        val body = buildJsonObject {
            put("name", "instance/settings/GENERAL")
            put("generalSetting", buildJsonObject { put("disallowUserRegistration", true) })
        }
        runCatching {
            call(Request.Builder().url(url("api/v1/instance/settings/GENERAL", mapOf("updateMask" to "general_setting.disallow_user_registration")))
                .patch(body.toString().toRequestBody(jsonType)))
        }
    }

    /**
     * Raises the longest memo the server accepts (a new server allows only 8 KB). Used for the phone's
     * own server, so long memos from the server can be copied. Requires an admin token.
     */
    fun setContentLengthLimit(bytes: Int) {
        val body = buildJsonObject {
            put("name", "instance/settings/MEMO_RELATED")
            put("memoRelatedSetting", buildJsonObject { put("contentLengthLimit", bytes) })
        }
        val (code, text) = call(Request.Builder().url(url("api/v1/instance/settings/MEMO_RELATED",
            mapOf("updateMask" to "memo_related_setting.content_length_limit"))).patch(body.toString().toRequestBody(jsonType)))
        if (code != 200) fail(code, text)
    }

    // ------------------------------------------------------------------ Spaces (copied server -> phone)

    /** Spaces this account belongs to. [iconJson] is the raw icon object, copied as-is. */
    fun listSpaces(): List<SpaceInfo> = try { paged("api/v1/spaces", "spaces") } catch (e: ApiException) {
        // Memos before 0.31 has no Spaces: treat as none instead of failing the sync.
        if (e.httpStatus == 404 || e.httpStatus == 501) emptyList() else throw e
    }.map { o ->
        SpaceInfo(o.str("name").removePrefix("spaces/"), o.str("title"), o.str("description"), o["icon"]?.toString().orEmpty(), o.str("currentUserRole"))
    }

    /** False on Memos versions without Spaces (before 0.31). */
    fun supportsSpaces(): Boolean {
        val (code, body) = call(Request.Builder().url(url("api/v1/spaces", mapOf("pageSize" to "1"))).get())
        if (code == 404 || code == 501) return false
        if (code != 200) fail(code, body)
        return true
    }

    /** Members of a Space as username to role (ADMIN or USER). */
    fun listSpaceMembers(spaceId: String): Map<String, String> = paged("api/v1/spaces/$spaceId/members", "spaceMembers")
        .associate { it.str("user").removePrefix("users/") to it.str("role") }

    fun spaceExists(spaceId: String): Boolean {
        val (code, body) = call(Request.Builder().url(url("api/v1/spaces/$spaceId")).get())
        if (code == 404 || code == 403) return false
        if (code != 200) fail(code, body)
        return true
    }

    fun createSpace(s: SpaceInfo) {
        val (code, body) = call(Request.Builder().url(url("api/v1/spaces", mapOf("spaceId" to s.id))).post(spaceBody(s).toString().toRequestBody(jsonType)))
        if (code == 409 || (code == 400 && "already exists" in body)) return
        if (code != 200) fail(code, body)
    }

    fun updateSpace(s: SpaceInfo) {
        val mask = listOfNotNull("title", "description", if (s.iconJson.isNotEmpty()) "icon" else null).joinToString(",")
        val (code, body) = call(Request.Builder().url(url("api/v1/spaces/${s.id}", mapOf("updateMask" to mask))).patch(spaceBody(s).toString().toRequestBody(jsonType)))
        if (code != 200) fail(code, body)
    }

    fun inviteToSpace(spaceId: String, username: String, role: String) {
        val payload = buildJsonObject { put("invitee", "users/$username"); put("role", role) }
        val (code, body) = call(Request.Builder().url(url("api/v1/spaces/$spaceId/invitations")).post(payload.toString().toRequestBody(jsonType)))
        if (code == 409 || "already exists" in body) return
        if (code != 200) fail(code, body)
    }

    /** Accepts this account's invitation to the Space (invitations are named after the invitee). */
    fun acceptSpaceInvitation(spaceId: String, username: String) {
        val (code, body) = call(Request.Builder().url(url("api/v1/spaces/$spaceId/invitations/$username:accept")).post("{}".toRequestBody(jsonType)))
        if (code != 200) fail(code, body)
    }

    fun setSpaceMemberRole(spaceId: String, username: String, role: String) {
        val payload = buildJsonObject { put("name", "spaces/$spaceId/members/$username"); put("user", "users/$username"); put("role", role) }
        val (code, body) = call(Request.Builder().url(url("api/v1/spaces/$spaceId/members/$username", mapOf("updateMask" to "role")))
            .patch(payload.toString().toRequestBody(jsonType)))
        if (code != 200) fail(code, body)
    }

    fun removeSpaceMember(spaceId: String, username: String) {
        val (code, body) = call(Request.Builder().url(url("api/v1/spaces/$spaceId/members/$username")).delete())
        if (code != 200 && code != 404) fail(code, body)
    }

    /** Creates an account (requires an admin token). Used for stand-ins of other Space members on the phone. */
    fun createUser(username: String, password: String, role: String = "USER") {
        val payload = buildJsonObject { put("username", username); put("password", password); put("role", role) }
        val (code, body) = call(Request.Builder().url(url("api/v1/users")).post(payload.toString().toRequestBody(jsonType)))
        if (code == 409 || "already exists" in body) return
        if (code != 200) fail(code, body)
    }

    private fun spaceBody(s: SpaceInfo) = buildJsonObject {
        put("name", "spaces/${s.id}"); put("title", s.title); put("description", s.description)
        if (s.iconJson.isNotEmpty() && s.iconJson != "null") put("icon", json.parseToJsonElement(s.iconJson))
    }

    private fun paged(path: String, key: String): List<JsonObject> {
        val out = mutableListOf<JsonObject>()
        var token = ""
        do {
            val q = mutableMapOf("pageSize" to "1000"); if (token.isNotEmpty()) q["pageToken"] = token
            val (code, body) = call(Request.Builder().url(url(path, q)).get())
            if (code != 200) fail(code, body)
            val o = json.parseToJsonElement(body).jsonObject
            (o[key] as? JsonArray)?.forEach { out += it.jsonObject }
            token = o.str("nextPageToken")
        } while (token.isNotEmpty())
        return out
    }

    /** Server-wide role of the account the token belongs to: ADMIN or USER. */
    fun currentRole(): String {
        val (code, body) = call(Request.Builder().url(url("api/v1/auth/me")).get())
        if (code != 200) fail(code, body)
        return json.parseToJsonElement(body).jsonObject["user"]?.jsonObject?.str("role").orEmpty()
    }

    /** Changes another account's server-wide role (requires an admin token). */
    fun setUserRole(username: String, role: String) {
        val payload = buildJsonObject { put("name", "users/$username"); put("role", role) }
        val (code, body) = call(Request.Builder().url(url("api/v1/users/$username", mapOf("updateMask" to "role")))
            .patch(payload.toString().toRequestBody(jsonType)))
        if (code != 200) fail(code, body)
    }

    /** Resource name of the account the token belongs to, e.g. `users/alice`. */
    fun currentUser(): String {
        val (code, body) = call(Request.Builder().url(url("api/v1/auth/me")).get())
        if (code != 200) fail(code, body)
        val user = json.parseToJsonElement(body).jsonObject["user"]?.jsonObject ?: throw ApiException(code, "no user")
        return user.str("name")
    }

    companion object {
        /** Creates the first account on a brand-new server (it becomes the admin). Used only for the phone's own server. */
        fun createFirstUser(baseUrl: String, username: String, password: String, client: OkHttpClient = OkHttpClient()) {
            val req = Request.Builder().url(baseUrl.trimEnd('/').toHttpUrl().newBuilder().addPathSegments("api/v1/users").build())
                .post(buildJsonObject { put("username", username); put("password", password); put("role", "ADMIN") }.toString()
                    .toRequestBody("application/json".toMediaType())).build()
            try {
                client.newCall(req).execute().use { if (it.code != 200) throw ApiException(it.code, it.body?.string().orEmpty().take(300)) }
            } catch (e: IOException) { throw NetworkException("local server not reachable", e) }
        }

        /**
         * Signs in once with a username and password, creates a revocable access token for this
         * device, then ends the sign-in session. The password is not stored anywhere.
         */
        fun createDeviceToken(
            baseUrl: String, username: String, password: String,
            description: String = "Go Memos (Android)",
            client: OkHttpClient = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).build(),
        ): String {
            val base = baseUrl.trimEnd('/').toHttpUrl()
            val type = "application/json".toMediaType()
            val json = Json { ignoreUnknownKeys = true }
            fun post(path: String, body: JsonObject, bearer: String? = null): Pair<Int, String> {
                val req = Request.Builder().url(base.newBuilder().addPathSegments(path).build())
                    .post(body.toString().toRequestBody(type)).apply { bearer?.let { header("Authorization", "Bearer $it") } }.build()
                return try { client.newCall(req).execute().use { it.code to it.body?.string().orEmpty() } }
                catch (e: IOException) { throw NetworkException("could not reach the server", e) }
            }
            val (code, body) = post("api/v1/auth/signin", buildJsonObject {
                put("passwordCredentials", buildJsonObject { put("username", username); put("password", password) })
            })
            if (code == 400 || code == 401 || code == 403 || code == 404) throw AuthException("Wrong username or password")
            if (code != 200) throw ApiException(code, body.take(300))
            val signIn = json.parseToJsonElement(body).jsonObject
            val session = (signIn["accessToken"] as? JsonPrimitive)?.content ?: throw ApiException(code, "no session token")
            val user = (signIn["user"]?.jsonObject?.get("name") as? JsonPrimitive)?.content ?: throw ApiException(code, "no user")
            try {
                val (tc, tb) = post("api/v1/$user/personalAccessTokens", buildJsonObject {
                    put("description", description); put("expiresInDays", 0)
                }, bearer = session)
                if (tc != 200) throw ApiException(tc, tb.take(300))
                return (json.parseToJsonElement(tb).jsonObject["token"] as? JsonPrimitive)?.content ?: throw ApiException(tc, "no token returned")
            } finally {
                runCatching { post("api/v1/auth/signout", buildJsonObject {}, bearer = session) }
            }
        }
    }

    private fun JsonObject.str(key: String): String = (this[key] as? JsonPrimitive)?.content.orEmpty()

    private fun parseMemo(o: JsonObject): ServerMemo = ServerMemo(
        id = o.str("name").removePrefix("memos/"),
        content = o.str("content"),
        pinned = (o["pinned"] as? JsonPrimitive)?.booleanOrNull ?: false,
        state = o.str("state").ifEmpty { "NORMAL" },
        visibility = o.str("visibility").ifEmpty { "PRIVATE" },
        createTime = o.str("createTime"),
        updateTime = o.str("updateTime"),
        tags = (o["tags"] as? JsonArray)?.map { it.jsonPrimitive.content }.orEmpty(),
        attachmentsJson = (o["attachments"] ?: JsonArray(emptyList())).toString(),
        relationsJson = (o["relations"] ?: JsonArray(emptyList())).toString(),
        creator = o.str("creator"),
        space = o.str("space"),
        attachments = (o["attachments"] as? JsonArray)?.map { it.jsonObject }?.map { a ->
            AttachmentRef(a.str("name").removePrefix("attachments/"), a.str("filename"), a.str("type"), a.str("externalLink"),
                a.str("size").toLongOrNull() ?: 0)
        }.orEmpty(),
    )
}

/**
 * A server refusal in plain words, with the server's own reason in brackets, e.g.
 * `{"code":5,"message":"user not found"}` -> "Not found on the server (user not found)".
 */
fun describeRefusal(httpStatus: Int, body: String): String {
    val o = runCatching { Json.parseToJsonElement(body).jsonObject }.getOrNull()
    val reason = (o?.get("message") as? JsonPrimitive)?.content?.takeIf { it.isNotBlank() }
        ?: body.trim().takeIf { it.isNotEmpty() && !it.startsWith("<") }?.take(200)
    val grpc = (o?.get("code") as? JsonPrimitive)?.content?.toIntOrNull()
    val what = when {
        grpc == 5 || httpStatus == 404 -> "Not found on the server"
        grpc == 6 || httpStatus == 409 -> "Already exists on the server"
        grpc == 7 || httpStatus == 403 -> "Not allowed by the server"
        grpc == 3 || httpStatus == 400 -> "The server refused it as invalid"
        grpc == 8 || httpStatus == 413 -> "Too large for the server"
        else -> "The server refused it (HTTP $httpStatus)"
    }
    return if (reason != null) "$what ($reason)" else what
}
