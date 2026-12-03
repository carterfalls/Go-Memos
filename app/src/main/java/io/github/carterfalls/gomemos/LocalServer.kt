package io.github.carterfalls.gomemos

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import io.github.carterfalls.gomemos.sync.EngineRelease
import io.github.carterfalls.gomemos.sync.EngineSelfTest
import io.github.carterfalls.gomemos.sync.HttpMemosApi
import io.github.carterfalls.gomemos.sync.ServerIdentity
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Runs the official Memos server on this phone, listening only on 127.0.0.1.
 *
 * The app does not contain Memos. It downloads the official release build matching the server's
 * version ([Engines]), so a server upgrade only needs a download, not a new app. Running a downloaded
 * program is why the app targets Android 9 (API 28) behaviour, as Termux does.
 */
object LocalServer {
    const val PORT = 15230
    const val URL = "http://127.0.0.1:$PORT"
    private const val TRIAL_PORT = 15231
    private const val REBUILD_PORT = 15232
    private val quick = OkHttpClient.Builder().connectTimeout(1, TimeUnit.SECONDS).readTimeout(3, TimeUnit.SECONDS).build()
    private var process: Process? = null

    /**
     * The folder of the Memos copy in use. Memos records each file's full path, so a copy's folder is never
     * renamed: a rebuild creates a new folder and the switch only changes which folder is in use.
     */
    fun dataDir(ctx: Context) = File(ctx.filesDir, Engines.dataName(ctx)).apply { mkdirs() }
    private const val BACKUP_NAME = "memos-server-backup"
    private fun backupDir(ctx: Context) = File(ctx.filesDir, BACKUP_NAME)
    private fun trialDir(ctx: Context) = File(ctx.cacheDir, "memos-trial")

    private fun profile(url: String = URL): Map<String, Any?>? = runCatching {
        quick.newCall(Request.Builder().url("$url/api/v1/instance/profile").build()).execute().use { r ->
            if (r.code != 200) return null
            val o = Json.parseToJsonElement(r.body!!.string()).jsonObject
            mapOf("needsSetup" to (o["needsSetup"] as? JsonPrimitive)?.booleanOrNull, "version" to (o["version"] as? JsonPrimitive)?.content)
        }
    }.getOrNull()

    fun needsSetup(): Boolean = profile()?.get("needsSetup") == true
    fun runningVersion(): String? = profile()?.get("version") as? String

    /**
     * Starts the installed Memos version if it is not running, and waits until it answers.
     * With [expectedFingerprint], also checks the answering server is ours (not another app on the port).
     */
    @Synchronized
    fun ensureRunning(ctx: Context, expectedFingerprint: String? = null): Result<Unit> {
        if (profile() != null) return verify(expectedFingerprint)
        val version = Engines.active(ctx) ?: return Result.failure(IllegalStateException("Memos is not installed on this phone yet"))
        val started = start(ctx, Engines.binary(ctx, version), dataDir(ctx), PORT)
        process = started.getOrElse { return Result.failure(it) }
        return verify(expectedFingerprint)
    }

    @Synchronized
    fun stop() {
        process?.let { p -> p.destroy(); runCatching { p.waitFor(10, TimeUnit.SECONDS) }; if (p.isAlive) p.destroyForcibly() }
        process = null
        // Wait until the port is free.
        repeat(40) { if (profile() == null) return; Thread.sleep(250) }
    }

    private fun start(ctx: Context, binary: File, data: File, port: Int): Result<Process> {
        if (!binary.isFile) return Result.failure(IllegalStateException("Memos is not downloaded yet (${binary.parentFile?.name})"))
        if (!binary.canExecute()) Engines.makeExecutable(binary)
        data.mkdirs()
        val log = File(ctx.cacheDir, "memos-server.log").apply { if (length() > 1_000_000) delete() }
        // Request limits are for public servers; only versions that have the option (0.31+) accept it.
        val args = listOf(binary.path, "--data", data.path, "--addr", "127.0.0.1", "--port", "$port") +
            (if (Engines.hasOption(ctx, binary, "--rate-limit")) listOf("--rate-limit=false") else emptyList())
        val pb = ProcessBuilder(args)
            .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.appendTo(log))
        pb.environment()["HOME"] = data.path
        pb.environment()["TMPDIR"] = ctx.cacheDir.path
        pb.environment()["ZONEINFO"] = Engines.zoneInfo(ctx).path // official builds have no built-in time zones
        val p = runCatching { pb.start() }.getOrElse {
            return Result.failure(IllegalStateException("Android did not let Memos run (${it.message}; " +
                "size ${binary.length()} bytes, executable=${binary.canExecute()}, app target ${ctx.applicationInfo.targetSdkVersion})"))
        }
        val deadline = System.currentTimeMillis() + 120_000 // first start of a new version migrates the database
        while (System.currentTimeMillis() < deadline) {
            if (profile("http://127.0.0.1:$port") != null) return Result.success(p)
            if (!p.isAlive) return Result.failure(IllegalStateException("Memos stopped: " + log.readLastLine()))
            Thread.sleep(250)
        }
        p.destroy()
        return Result.failure(IllegalStateException("Memos did not start in time"))
    }

    private fun verify(expected: String?): Result<Unit> =
        if (expected == null || ServerIdentity.fingerprint(URL) == expected) Result.success(Unit)
        else Result.failure(IllegalStateException("Another app is using port $PORT"))

    /**
     * Moves the phone to Memos [newVersion] without risking its data:
     *  1. rehearsal: a copy of the data is opened with the new version (which upgrades the copy)
     *     and self-tested; the real data is untouched;
     *  2. backup of the real data;
     *  3. the new version opens the real data;
     *  4. on any failure the backup and the previous version are restored.
     * Returns null on success, or the reason it was not done.
     */
    @Synchronized
    fun upgrade(ctx: Context, newVersion: String, phoneToken: String, progress: (String) -> Unit): String? {
        val oldVersion = Engines.active(ctx)
        val data = dataDir(ctx)
        val hadSpaces = runCatching { HttpMemosApi(URL, phoneToken).supportsSpaces() }.getOrDefault(false)
        progress("Downloading Memos $newVersion…")
        try { Engines.install(ctx, newVersion) { done, total -> if (total > 0) progress("Downloading Memos $newVersion… ${done * 100 / total}%") } }
        catch (e: Exception) { return "Could not download Memos $newVersion: ${e.message}" }

        progress("Checking Memos $newVersion with a copy of your memos…")
        stop()
        val trial = trialDir(ctx).apply { deleteRecursively() }
        try {
            data.copyRecursively(trial, overwrite = true)
            val p = start(ctx, Engines.binary(ctx, newVersion), trial, TRIAL_PORT).getOrElse { return "Memos $newVersion would not start: ${it.message}" }
            try {
                val test = EngineSelfTest(HttpMemosApi("http://127.0.0.1:$TRIAL_PORT", phoneToken))
                val problems = test.run()
                if (problems.isNotEmpty()) return "Memos $newVersion is not supported yet (${problems.first()})"
                if (!test.spacesSupported && hadSpaces) return "Memos $newVersion has no Spaces, which this phone uses"
            } finally { p.destroy(); runCatching { p.waitFor(10, TimeUnit.SECONDS) } }
        } catch (e: Exception) {
            return "Could not check Memos $newVersion: ${e.message}"
        } finally {
            trial.deleteRecursively()
            if (Engines.active(ctx) == oldVersion) ensureRunning(ctx) // keep the current version running when stopping early
        }

        progress("Updating Memos on this phone to $newVersion…")
        stop()
        val backup = backupDir(ctx).apply { deleteRecursively() }
        data.copyRecursively(backup, overwrite = true)
        Engines.setActive(ctx, newVersion)
        val result = ensureRunning(ctx)
        if (result.isFailure || runningVersion() != newVersion) {
            // Roll back: previous version and its data.
            stop()
            data.deleteRecursively(); backup.copyRecursively(data, overwrite = true)
            oldVersion?.let { Engines.setActive(ctx, it) }
            ensureRunning(ctx)
            return "Memos $newVersion failed on this phone and was rolled back: ${result.exceptionOrNull()?.message ?: "wrong version answered"}"
        }
        oldVersion?.let { Engines.removeExcept(ctx, setOf(newVersion, it)) } // keep the previous version for one rollback
        return null
    }

    /** Result of trying a Memos version on an empty scratch server. */
    data class Trial(val problem: String?, val spacesSupported: Boolean)

    /**
     * Downloads Memos [version] and self-tests it on an empty scratch server (the phone's memos are not
     * touched, and the current server keeps running). Used before offering a rebuild on that version.
     */
    fun tryVersion(ctx: Context, version: String, progress: (String) -> Unit): Trial {
        progress("Downloading Memos $version…")
        try { Engines.install(ctx, version) { done, total -> if (total > 0) progress("Downloading Memos $version… ${done * 100 / total}%") } }
        catch (e: Exception) { return Trial("Could not download Memos $version: ${e.message}", false) }
        progress("Checking Memos $version…")
        val dir = File(ctx.cacheDir, "memos-trial-empty").apply { deleteRecursively() }
        val p = start(ctx, Engines.binary(ctx, version), dir, TRIAL_PORT).getOrElse { dir.deleteRecursively(); return Trial("Memos $version would not start: ${it.message}", false) }
        return try {
            val url = "http://127.0.0.1:$TRIAL_PORT"
            val pw = java.util.UUID.randomUUID().toString()
            HttpMemosApi.createFirstUser(url, "selftest", pw)
            val test = EngineSelfTest(HttpMemosApi(url, HttpMemosApi.createDeviceToken(url, "selftest", pw, "self-test")))
            val problems = test.run()
            Trial(problems.firstOrNull()?.let { "Memos $version is not supported ($it)" }, test.spacesSupported)
        } catch (e: Exception) {
            Trial("Could not check Memos $version: ${e.message}", false)
        } finally { p.destroy(); runCatching { p.waitFor(10, TimeUnit.SECONDS) }; dir.deleteRecursively() }
    }

    /**
     * Rebuilds the phone's copy on Memos [version]: a new, empty server on that version is started in a new
     * folder next to the current one, [fill] copies everything into it (through the API, see PhoneRebuild),
     * [stage] records the new copy's sign-ins, and only then the phone switches to the new folder and version
     * in a single step. The previous copy stays untouched in its own folder as the backup. [commit] makes the
     * new sign-ins current once the new server is confirmed running. On any failure the phone stays on its
     * current copy. Returns null on success, or the reason.
     */
    @Synchronized
    fun rebuild(ctx: Context, version: String, fill: (url: String) -> Unit, stage: (folder: String) -> Unit, commit: () -> Unit): String? {
        val oldVersion = Engines.active(ctx) ?: return "Memos is not installed on this phone"
        val oldName = Engines.dataName(ctx)
        val name = "memos-server-$version-${System.currentTimeMillis()}"
        val next = File(ctx.filesDir, name)
        val p = start(ctx, Engines.binary(ctx, version), next, REBUILD_PORT).getOrElse { next.deleteRecursively(); return "Memos $version would not start: ${it.message}" }
        try { fill("http://127.0.0.1:$REBUILD_PORT"); stage(name) }
        catch (e: Exception) { next.deleteRecursively(); return e.message ?: e.javaClass.simpleName }
        finally { p.destroy(); runCatching { p.waitFor(10, TimeUnit.SECONDS) }; if (p.isAlive) p.destroyForcibly() }

        stop()
        Engines.switchTo(ctx, version, name)
        val started = ensureRunning(ctx)
        if (started.isFailure || runningVersion() != version) {
            stop()
            Engines.switchTo(ctx, oldVersion, oldName)
            ensureRunning(ctx)
            next.deleteRecursively()
            return "Memos $version did not start with the rebuilt copy: ${started.exceptionOrNull()?.message ?: "wrong version answered"}"
        }
        commit()
        // Keep the previous copy and its Memos version as the backup; older rebuilt copies go.
        ctx.filesDir.listFiles()?.filter { it.isDirectory && it.name.startsWith("memos-server-") && it.name != BACKUP_NAME && it.name != name && it.name != oldName }
            ?.forEach { it.deleteRecursively() }
        Engines.removeExcept(ctx, setOf(version, oldVersion))
        return null
    }

    /**
     * Removes a copy that is not in use: a rebuilt copy that was never switched to (e.g. the app was closed
     * during the rebuild), or, with [includingFirst], also the original copy (after "start fresh").
     */
    fun discardCopy(ctx: Context, folder: String, includingFirst: Boolean = false) {
        val allowed = folder.startsWith("memos-server-") || (includingFirst && folder == "memos-server")
        if (allowed && folder != Engines.dataName(ctx) && folder != BACKUP_NAME) File(ctx.filesDir, folder).deleteRecursively()
    }

    private fun File.readLastLine(): String = runCatching { readLines().lastOrNull().orEmpty() }.getOrDefault("").take(200)
}

/** Installed official Memos versions in app storage. */
object Engines {
    private fun dir(ctx: Context) = File(ctx.filesDir, "engines")
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("engines", Context.MODE_PRIVATE)

    fun binary(ctx: Context, version: String) = File(dir(ctx), "$version/memos")
    fun active(ctx: Context): String? = prefs(ctx).getString("active", null)
    fun setActive(ctx: Context, version: String) = prefs(ctx).edit().putString("active", version).commit()
    /** Folder name (in app storage) of the Memos copy in use. */
    fun dataName(ctx: Context): String = prefs(ctx).getString("data_dir", null) ?: "memos-server"
    /** Switches version and copy together, in one write, so they can never disagree. */
    fun switchTo(ctx: Context, version: String, dataName: String) =
        prefs(ctx).edit().putString("active", version).putString("data_dir", dataName).commit()

    /** Memos version for phones used on their own (the newest version this app is tested with). */
    const val STANDALONE_VERSION = "0.31.0"

    /** Download source; changeable for testing. */
    var releaseBase: String = EngineRelease.DEFAULT_BASE

    fun install(ctx: Context, version: String, progress: (Long, Long) -> Unit = { _, _ -> }) {
        val target = binary(ctx, version)
        if (target.isFile && target.length() > 0) { if (!target.canExecute()) makeExecutable(target); return }
        EngineRelease.install(version, target, releaseBase, progress)
        makeExecutable(target)
    }

    /** True if the active version's program is present (it can vanish if app storage was partly cleared). */
    fun activeInstalled(ctx: Context): Boolean = active(ctx)?.let { binary(ctx, it).isFile } ?: false

    /** chmod 700 through the OS (java.io.File.setExecutable fails silently on some phones). */
    fun makeExecutable(f: File) {
        f.parentFile?.let { runCatching { android.system.Os.chmod(it.path, 448 + 8 + 1) } } // dirs: rwx--x--x
        try { android.system.Os.chmod(f.path, 448) } // rwx------
        catch (e: android.system.ErrnoException) { throw java.io.IOException("Could not mark Memos as a program: ${e.message}", e) }
    }

    fun removeExcept(ctx: Context, keep: Set<String>) {
        dir(ctx).listFiles()?.filter { it.name !in keep }?.forEach { it.deleteRecursively() }
    }

    /** Whether a Memos program accepts a command-line [option] (read once from its help text, then remembered). */
    fun hasOption(ctx: Context, binary: File, option: String): Boolean {
        val key = "opt:${binary.parentFile?.name}:$option"
        val p = prefs(ctx)
        if (p.contains(key)) return p.getBoolean(key, false)
        val has = runCatching {
            val proc = ProcessBuilder(binary.path, "--help").redirectErrorStream(true).start()
            val text = proc.inputStream.bufferedReader().readText()
            proc.waitFor(20, TimeUnit.SECONDS)
            option in text
        }.getOrNull() ?: return option == "--rate-limit" && binary.parentFile?.name?.let { EngineRelease.compare(it, "0.31.0") >= 0 } == true
        p.edit().putBoolean(key, has).apply()
        return has
    }

    /** Go time-zone database for the official builds (they look it up via ZONEINFO). */
    fun zoneInfo(ctx: Context): File = File(ctx.filesDir, "zoneinfo.zip").also { f ->
        if (!f.exists()) ctx.assets.open("zoneinfo.zip").use { i -> f.outputStream().use { i.copyTo(it) } }
    }
}
