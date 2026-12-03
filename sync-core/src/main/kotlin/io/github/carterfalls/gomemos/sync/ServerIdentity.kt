package io.github.carterfalls.gomemos.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Identifies a Memos server WITHOUT sending credentials, so the app can check that
 * a LAN or Tailscale address really is the user's server before using the token.
 */
object ServerIdentity {
    private val quick = OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build()

    /** "admin-name|admin-created" from the public instance profile, or null if unreachable / not Memos. */
    fun fingerprint(baseUrl: String, client: OkHttpClient = quick): String? {
        val url = baseUrl.trimEnd('/').toHttpUrlOrNull()?.newBuilder()?.addPathSegments("api/v1/instance/profile")?.build() ?: return null
        return try {
            client.newCall(Request.Builder().url(url).get().build()).execute().use { r ->
                if (r.code != 200) return null
                val admin = Json.parseToJsonElement(r.body?.string().orEmpty()).jsonObject["admin"] as? JsonObject ?: return null
                val name = (admin["name"] as? JsonPrimitive)?.content.orEmpty()
                val created = (admin["createTime"] as? JsonPrimitive)?.content.orEmpty()
                if (name.isEmpty()) null else "$name|$created"
            }
        } catch (e: Exception) { null }
    }

    /**
     * Plain HTTP is accepted only for addresses that never leave a private network:
     * Tailscale (100.64.0.0/10, *.ts.net, which Tailscale encrypts) and LAN ranges.
     * Anything else must use HTTPS.
     */
    fun isAllowedUrl(baseUrl: String): Boolean {
        val u = baseUrl.toHttpUrlOrNull() ?: return false
        if (u.isHttps) return true
        val host = u.host
        if (host.endsWith(".ts.net") || host == "localhost") return true
        val parts = host.split(".").mapNotNull { it.toIntOrNull() }
        if (parts.size != 4) return false
        val (a, b) = parts
        return a == 10 || a == 127 || (a == 192 && b == 168) || (a == 172 && b in 16..31) || (a == 100 && b in 64..127)
    }

}
