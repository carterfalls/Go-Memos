package io.github.carterfalls.gomemos.sync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * The Memos server ("engine") the phone runs is not built into the app. The app downloads the
 * official release build matching the server's version, verifies it against the release's published
 * checksums, and self-tests it before use. A server upgrade therefore never needs a new app.
 */
object EngineRelease {
    const val DEFAULT_BASE = "https://github.com/usememos/memos/releases/download"
    private val client = OkHttpClient.Builder().connectTimeout(15, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).build()

    fun assetName(version: String) = "memos_${version}_linux_arm64.tar.gz"

    /** A version this app can fetch: a plain release number such as 0.31.0 (not "dev" or a custom build). */
    fun isReleaseVersion(version: String?) = version != null && Regex("""\d+\.\d+\.\d+(-rc\.\d+)?""").matches(version)

    /**
     * Downloads, verifies and unpacks the engine for [version] to [target] (made executable).
     * Throws if the checksum does not match: an unverified program is never kept.
     */
    fun install(version: String, target: File, base: String = DEFAULT_BASE, progress: (Long, Long) -> Unit = { _, _ -> }) {
        require(isReleaseVersion(version)) { "Memos version \"$version\" is not an official release, so it cannot be fetched" }
        val asset = assetName(version)
        val sums = String(get("$base/v$version/checksums.txt"))
        val expected = sums.lineSequence().map { it.trim().split(Regex("\\s+")) }.firstOrNull { it.size == 2 && it[1] == asset }?.get(0)
            ?: throw IOException("The $version release has no phone (linux arm64) build")
        val tmp = File(target.parentFile, target.name + ".download").apply { parentFile.mkdirs(); delete() }
        val digest = MessageDigest.getInstance("SHA-256")
        download("$base/v$version/$asset", tmp, digest, progress)
        val actual = digest.digest().joinToString("") { "%02x".format(it) }
        if (!actual.equals(expected, ignoreCase = true)) { tmp.delete(); throw IOException("Download of Memos $version failed verification") }
        val bin = File(target.parentFile, target.name + ".tmp")
        tmp.inputStream().use { if (!TarGz.extract(it, "memos", bin)) throw IOException("The $version release has no server program") }
        tmp.delete()
        bin.setExecutable(true, true)
        if (!bin.renameTo(target)) { target.delete(); if (!bin.renameTo(target)) throw IOException("Could not install Memos $version") }
    }

    private fun get(url: String): ByteArray = try {
        client.newCall(Request.Builder().url(url).build()).execute().use { r ->
            if (r.code != 200) throw IOException("HTTP ${r.code} for $url")
            r.body!!.bytes()
        }
    } catch (e: IOException) { throw NetworkException("Could not download ${url.substringAfterLast('/')}: ${e.message}", e) }

    private fun download(url: String, out: File, digest: MessageDigest, progress: (Long, Long) -> Unit) {
        try {
            client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                if (r.code != 200) throw IOException("HTTP ${r.code}")
                val total = r.body!!.contentLength()
                var done = 0L
                r.body!!.byteStream().use { input -> out.outputStream().use { o ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        o.write(buf, 0, n); digest.update(buf, 0, n); done += n; progress(done, total)
                    }
                } }
            }
        } catch (e: IOException) { out.delete(); throw NetworkException("Could not download Memos: ${e.message}", e) }
    }

    /** Compares release numbers: negative if a < b. Unknown formats compare as equal. */
    fun compare(a: String, b: String): Int {
        fun parts(v: String): List<Int>? = v.substringBefore('-').split('.').map { it.toIntOrNull() ?: return null }
        val x = parts(a) ?: return 0; val y = parts(b) ?: return 0
        if (x.size != 3 || y.size != 3) return 0
        for (i in 0..2) if (x[i] != y[i]) return x[i].compareTo(y[i])
        return 0
    }
}

/** Minimal .tar.gz reader: extracts one regular file by name. */
object TarGz {
    fun extract(gz: InputStream, name: String, out: File): Boolean {
        val tar = GZIPInputStream(gz.buffered())
        val header = ByteArray(512)
        while (true) {
            if (!readFully(tar, header)) return false
            if (header.all { it.toInt() == 0 }) return false
            val entry = String(header, 0, 100).trimEnd('\u0000').removePrefix("./")
            val size = String(header, 124, 12).trim('\u0000', ' ').toLongOrNull(8) ?: 0L
            val type = header[156].toInt().toChar()
            val padded = (size + 511) / 512 * 512
            if (entry == name && (type == '0' || type == '\u0000')) {
                out.outputStream().use { o -> copy(tar, o, size) }
                skip(tar, padded - size)
                return true
            }
            skip(tar, padded)
        }
    }

    private fun readFully(i: InputStream, b: ByteArray): Boolean {
        var off = 0
        while (off < b.size) { val n = i.read(b, off, b.size - off); if (n < 0) return false; off += n }
        return true
    }
    private fun copy(i: InputStream, o: java.io.OutputStream, n: Long) {
        val buf = ByteArray(64 * 1024); var left = n
        while (left > 0) { val r = i.read(buf, 0, minOf(buf.size.toLong(), left).toInt()); if (r < 0) throw IOException("truncated"); o.write(buf, 0, r); left -= r }
    }
    private fun skip(i: InputStream, n: Long) { var left = n; while (left > 0) { val s = i.skip(left); if (s <= 0) { if (i.read() < 0) return; left-- } else left -= s } }
}

/**
 * Checks that a running Memos server behaves the way the sync relies on, using a scratch copy of the
 * phone's data (it writes test memos). Run before the phone switches to a new Memos version; if any
 * check fails the phone keeps its current version and syncing with the server pauses.
 */
class EngineSelfTest(private val api: HttpMemosApi) {
    /** Whether the tested version has Spaces (known after [run]). Versions before 0.31 do not; that is not a failure. */
    var spacesSupported = true; private set

    fun run(): List<String> {
        val problems = mutableListOf<String>()
        fun check(what: String, block: () -> Unit) {
            try { block() } catch (e: Throwable) { problems += "$what: ${e.message ?: e.javaClass.simpleName}" }
        }
        val me = runCatching { api.currentUser() }.getOrElse { return listOf("sign-in: ${it.message}") }
        val tag = "selftest-" + MirrorSync.newId().take(12)
        val img = AttachmentRef("$tag-img", "dot.png", "image/png")
        val png = java.util.Base64.getDecoder().decode("iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR4nGP4z8AAAAMBAQDJ/pLvAAAAAElFTkSuQmCC")
        check("list memos by author") { api.listMemos("NORMAL", "", 5, me) }
        check("attachments") {
            api.createAttachment(img, png)
            require(api.attachmentExists(img.id)) { "attachment not found after upload" }
            require(api.downloadAttachment(img).contentEquals(png)) { "attachment content differs" }
        }
        check("create memo with ID, time and image") {
            val r = api.createMemo(tag, "self-test ![](/file/attachments/${img.id}/dot.png)", "PRIVATE", false, "2020-02-02T02:02:02Z", listOf(img.id))
            require(r is CreateResult.Created) { "not created" }
            val m = api.getMemo(tag) ?: error("not readable")
            require(m.createTime == "2020-02-02T02:02:02Z") { "creation time not kept" }
            require(m.attachments.map { it.id } == listOf(img.id)) { "attachment not linked" }
            require(api.createMemo(tag, "x", "PRIVATE", false, "2020-02-02T02:02:02Z") == CreateResult.AlreadyExists) { "duplicate ID not refused" }
        }
        check("update memo") {
            api.updateMemo(tag, MemoPatch(pinned = true, state = "ARCHIVED"))
            api.updateMemo(tag, MemoPatch(content = "self-test edited", updateTime = "2021-01-01T00:00:00Z"))
            api.setMemoAttachments(tag, emptyList())
            val m = api.getMemo(tag) ?: error("not readable")
            require(m.pinned && m.state == "ARCHIVED" && m.content == "self-test edited") { "fields not saved" }
            require(api.listMemos("ARCHIVED", "", 1000, me).memos.any { it.id == tag }) { "archived memo not listed" }
        }
        spacesSupported = runCatching { api.supportsSpaces() }.getOrDefault(true)
        if (spacesSupported) check("spaces") {
            val space = SpaceInfo(tag, "Self-test", "")
            api.createSpace(space)
            require(api.listSpaces().any { it.id == tag }) { "space not listed" }
            require(api.listSpaceMembers(tag).isNotEmpty()) { "no members" }
            api.createMemo("$tag-s", "in space", "SPACE", false, "2020-02-02T02:02:02Z", space = "spaces/$tag")
            require(api.listMemos("NORMAL", "", 100, null, "spaces/$tag").memos.any { it.id == "$tag-s" }) { "space memo not listed" }
            api.deleteMemo("$tag-s")
        }
        check("delete memo") {
            api.deleteMemo(tag)
            require(api.getMemo(tag) == null) { "still present after delete" }
        }
        return problems
    }
}

/** Public version of a Memos server (no sign-in needed), e.g. "0.31.0"; null if unreachable. */
fun memosVersion(baseUrl: String, client: OkHttpClient = OkHttpClient.Builder().connectTimeout(3, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).build()): String? =
    runCatching {
        client.newCall(Request.Builder().url(baseUrl.trimEnd('/') + "/api/v1/instance/profile").build()).execute().use { r ->
            if (r.code != 200) null else (Json.parseToJsonElement(r.body!!.string()).jsonObject["version"] as? JsonPrimitive)?.content
        }
    }.getOrNull()
