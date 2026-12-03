package io.github.carterfalls.gomemos

import android.app.Application
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import io.github.carterfalls.gomemos.sync.AuthException
import io.github.carterfalls.gomemos.sync.BaselineStore
import io.github.carterfalls.gomemos.sync.HttpMemosApi
import io.github.carterfalls.gomemos.sync.MirrorSync
import io.github.carterfalls.gomemos.sync.EngineRelease
import io.github.carterfalls.gomemos.sync.NetworkException
import io.github.carterfalls.gomemos.sync.memosVersion
import io.github.carterfalls.gomemos.sync.PhoneAccounts
import io.github.carterfalls.gomemos.sync.PhoneRebuild
import io.github.carterfalls.gomemos.sync.SpaceMirror
import io.github.carterfalls.gomemos.sync.ServerIdentity
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

data class MirrorState(
    val phoneReady: Boolean = false,
    val phoneError: String? = null,
    val online: Boolean = false, // server reachable and verified
    val endpoint: String? = null,
    val syncing: Boolean = false,
    val progress: Pair<Int, Int>? = null, // first copy: done / total
    val pending: Int = 0, // phone changes not yet on the server
    val lastSync: Long? = null, // epoch millis of the last successful full sync
    val serverTotal: Int? = null,
    val conflictsLastSync: Int = 0,
    val message: String? = null,
    val firstCopyDone: Boolean = false,
    /** Memos versions: the phone's own and the server's. */
    val phoneVersion: String? = null,
    val serverVersion: String? = null,
    /** The versions differ and the phone has not (yet) been moved to the server's version: show the server itself when online. */
    val versionMismatch: Boolean = false,
    /** Progress or outcome of moving the phone to the server's Memos version. */
    val engineMessage: String? = null,
    /** Offered when the server runs an older Memos: rebuild the phone's copy on that version (needs the user's OK). */
    val rebuildOffer: RebuildOffer? = null,
    val rebuilding: Boolean = false,
    /** Memos a server refused in the last sync: short description to reason. */
    val failures: Map<String, String> = emptyMap(),
    /** Full text of the last error, for the sync menu. */
    val lastError: String? = null,
)

/** A tested way to put the phone on the server's older Memos [version]; see PhoneRebuild. */
data class RebuildOffer(val version: String, val fromVersion: String, val spacesSupported: Boolean, val plan: PhoneRebuild.Plan)

class MemosApp : Application() {
    override fun onCreate() {
        super.onCreate()
        Mirror.init(this)
    }
}

/**
 * Local-first mirror: the screen always shows the Memos server running on this phone; this
 * object keeps it in step with the server in the background whenever the server is reachable.
 */
object Mirror {
    private lateinit var ctx: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val syncLock = Mutex()
    lateinit var accounts: AccountStore; private set

    private val _state = MutableStateFlow(MirrorState())
    val state: StateFlow<MirrorState> = _state
    private val _account = MutableStateFlow<Account?>(null)
    val account: StateFlow<Account?> = _account

    private var foreground = false
    private var listeners: List<Job> = emptyList()
    private var pushJob: Job? = null
    private var lastOwnServerWrite = 0L
    private var lastOwnPhoneWrite = 0L
    private val streaming = OkHttpClient.Builder().connectTimeout(5, TimeUnit.SECONDS).readTimeout(0, TimeUnit.SECONDS).build()

    fun init(app: Application) {
        ctx = app
        accounts = AccountStore(app)
        _account.value = accounts.load()
        _state.value = _state.value.copy(firstCopyDone = _account.value?.let { baseline(it).meta("last_full_sync") != null } == true)
        ProcessLifecycleOwner.get().lifecycle.addObserver(object : DefaultLifecycleObserver {
            override fun onStart(owner: LifecycleOwner) { foreground = true; onForeground() }
            override fun onStop(owner: LifecycleOwner) { foreground = false; stopListeners() }
        })
        app.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { requestFull(force = true) }
            override fun onLost(network: Network) { set { copy(online = false, endpoint = null) } }
        })
        WorkManager.getInstance(app).enqueueUniquePeriodicWork("memos-mirror", ExistingPeriodicWorkPolicy.UPDATE,
            PeriodicWorkRequestBuilder<MirrorWorker>(30, TimeUnit.MINUTES)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build())
                .build())
    }

    private fun set(f: MirrorState.() -> MirrorState) { synchronized(this) { _state.value = _state.value.f() } }

    /** One open connection per sync history, reused (opening one per sync leaked connections). */
    private val baselines = java.util.concurrent.ConcurrentHashMap<String, BaselineStore>()
    private fun baseline(a: Account) = baselines.getOrPut(a.baselineName) { BaselineStore(AndroidSqlDb(ctx, a.baselineName)) }
    private fun phoneApi() = accounts.phoneToken()?.let { HttpMemosApi(LocalServer.URL, it) }

    /** The phone's accounts: same server role as on the server, hidden housekeeping admin, Space member stand-ins. */
    private fun phoneAccounts(): PhoneAccounts? {
        val a = _account.value ?: return null
        val token = accounts.phoneToken() ?: return null
        return PhoneAccounts(LocalServer.URL, a.phoneUser.removePrefix("users/"), token, object : PhoneAccounts.TokenStore {
            override fun get(key: String) = accounts.phoneSecret(key)
            override fun put(key: String, token: String) = accounts.savePhoneSecret(key, token)
        }, ::randomSecret)
    }

    /** Spaces mirrored at the last full sync. */
    private fun mirroredSpaces(a: Account): Set<String> =
        baseline(a).meta("spaces")?.split(',')?.filter { it.isNotEmpty() }?.toSet().orEmpty()

    // ------------------------------------------------------------------ lifecycle

    private fun onForeground() {
        scope.launch {
            if (_account.value == null) return@launch
            val phoneUp = startPhoneServer()
            if (phoneUp) refreshPending()
            requestFull(force = true) // also finds the server, which is shown if the phone's Memos cannot run
            if (phoneUp) startListeners()
        }
    }

    /** Starts the phone's server. Shows an error on screen if it cannot start. */
    suspend fun startPhoneServer(): Boolean = withContext(Dispatchers.IO) {
        // A rebuild that did not finish (the app was closed during it): return to the previous copy.
        if (!rebuilding && recoveryChecked.compareAndSet(false, true)) accounts.pendingRebuild()?.let { folder ->
            if (Engines.dataName(ctx) == folder) {
                // The switch was saved, the new sign-ins not yet: finish it.
                LocalServer.ensureRunning(ctx).onSuccess {
                    accounts.finishRebuild(ServerIdentity.fingerprint(LocalServer.URL).orEmpty()); _account.value = accounts.load()
                }
            } else {
                LocalServer.discardCopy(ctx, folder); accounts.abandonRebuild()
                set { copy(engineMessage = "A rebuild of this phone's copy was interrupted; the previous copy was kept.") }
            }
        }
        // Repairs an active version whose program is missing (re-downloaded and verified).
        val wanted = Engines.active(ctx)?.takeIf { !Engines.activeInstalled(ctx) }
        if (wanted != null) {
            set { copy(engineMessage = "Downloading Memos $wanted for this phone…") }
            runCatching { Engines.install(ctx, wanted); Engines.setActive(ctx, wanted) }.onFailure {
                set { copy(phoneReady = false, engineMessage = null, phoneError = "Memos $wanted could not be downloaded (${it.message}). Connect to the internet and try again.") }
                return@withContext false
            }
            set { copy(engineMessage = null) }
        }
        val result = LocalServer.ensureRunning(ctx, _account.value?.phoneFingerprint?.takeIf { it.isNotEmpty() })
        if (result.isSuccess) preparePhoneServer()
        set { copy(phoneReady = result.isSuccess, phoneError = result.exceptionOrNull()?.message) }
        result.isSuccess
    }

    @Volatile private var prepared = false
    @Volatile private var rebuilding = false
    private val recoveryChecked = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Settings the phone's server needs: no sign-ups, and room for long memos (a new server allows only 8 KB). */
    private fun preparePhoneServer() {
        if (prepared) return
        val admin = phoneAccounts()?.admin() ?: phoneApi() ?: return
        admin.disallowRegistration()
        runCatching { admin.setContentLengthLimit(PHONE_MEMO_LIMIT) }.onSuccess { prepared = true }
    }
    private const val PHONE_MEMO_LIMIT = 1024 * 1024

    // ------------------------------------------------------------------ setup

    /**
     * Sets up the mirror: verifies the server, signs in (password used once, or an existing token),
     * prepares the phone's own server with the same username, then starts the first copy.
     */
    /** A verified sign-in to the user's server, or the reason it failed. */
    private class ServerSignIn(val lan: String, val tailscale: String, val url: String, val fingerprint: String, val token: String, val user: String)

    private fun signInToServer(lan: String, tailscale: String, username: String, password: String, existingToken: String): Pair<ServerSignIn?, String?> {
        val urls = listOf(lan, tailscale).map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }
        if (urls.isEmpty()) return null to "Enter your Memos server's address"
        urls.firstOrNull { !ServerIdentity.isAllowedUrl(it) }?.let { return null to "$it: use https://, or a Wi-Fi / Tailscale address for http://" }
        val reachable = urls.firstNotNullOfOrNull { u -> ServerIdentity.fingerprint(u)?.let { u to it } }
            ?: return null to "No Memos server answered. Check the address and your connection (Wi-Fi or VPN such as Tailscale)."
        for (u in urls) {
            val fp = ServerIdentity.fingerprint(u)
            if (fp != null && fp != reachable.second) return null to "$u is a different Memos server"
        }
        val token = existingToken.trim().ifEmpty {
            try { HttpMemosApi.createDeviceToken(reachable.first, username.trim(), password) }
            catch (e: AuthException) { return null to "Wrong username or password" }
            catch (e: Exception) { return null to "Could not sign in: ${e.message}" }
        }
        val user = try { HttpMemosApi(reachable.first, token).currentUser() }
            catch (e: AuthException) { return null to if (existingToken.isNotBlank()) "The server did not accept this access token" else "Sign-in rejected by the server" }
            catch (e: Exception) { return null to "Could not sign in: ${e.message}" }
        return ServerSignIn(lan.trim(), tailscale.trim(), reachable.first, reachable.second, token, user) to null
    }

    suspend fun setUp(lan: String, tailscale: String, username: String, password: String, existingToken: String): String? = withContext(Dispatchers.IO) {
        val (si, problem) = signInToServer(lan, tailscale, username, password, existingToken)
        if (si == null) return@withContext problem
        val reachable = si.url to si.fingerprint
        val token = si.token
        val user = si.user

        // The phone's own server, with the same username so memos look identical.
        // Memos on this phone: the same official version the server runs, downloaded now.
        val version = memosVersion(reachable.first)
        if (!EngineRelease.isReleaseVersion(version))
            return@withContext "Your server runs a custom Memos build (version ${version ?: "unknown"}); only official releases can be installed on the phone"
        if (Engines.active(ctx) == null) {
            try { Engines.install(ctx, version!!); Engines.setActive(ctx, version) }
            catch (e: Exception) { return@withContext "Could not download Memos $version: ${e.message}" }
        }
        LocalServer.ensureRunning(ctx).onFailure { return@withContext "Could not start Memos on this phone: ${it.message}" }
        if (LocalServer.needsSetup()) {
            val pw = randomSecret()
            try {
                HttpMemosApi.createFirstUser(LocalServer.URL, user.removePrefix("users/"), pw)
                accounts.savePhoneLogin(HttpMemosApi.createDeviceToken(LocalServer.URL, user.removePrefix("users/"), pw, "Memos app on this phone"))
            } catch (e: Exception) { return@withContext "Could not set up Memos on this phone: ${e.message}" }
        }
        val phone = phoneApi() ?: return@withContext "This phone's Memos data belongs to an earlier setup. Clear the app's storage to start again."
        prepared = false; preparePhoneServer()
        val phoneUser = runCatching { phone.currentUser() }.getOrElse { return@withContext "Phone Memos sign-in failed: ${it.message}" }
        if (phoneUser.removePrefix("users/") != user.removePrefix("users/"))
            return@withContext "This phone already mirrors the account ${phoneUser.removePrefix("users/")}. Clear the app's storage to switch accounts."
        val a = Account(lan.trim(), tailscale.trim(), user, reachable.second, phoneUser, ServerIdentity.fingerprint(LocalServer.URL).orEmpty())
        accounts.save(a, token)
        _account.value = a
        set { copy(phoneReady = true, phoneError = null) }
        requestFull(force = true)
        if (foreground) startListeners()
        null
    }

    /**
     * Use on this phone only: the official Memos (the version this app is tested with) runs on the phone
     * with no server. A server can be connected later ([connectServer]).
     */
    suspend fun setUpStandalone(name: String): String? = withContext(Dispatchers.IO) {
        val username = name.trim().lowercase().ifEmpty { "me" }
        if (!Regex("[a-z0-9]([a-z0-9_-]{0,30}[a-z0-9])?").matches(username)) return@withContext "Use letters, digits, - or _ for your name"
        if (Engines.active(ctx) == null) {
            try { Engines.install(ctx, Engines.STANDALONE_VERSION); Engines.setActive(ctx, Engines.STANDALONE_VERSION) }
            catch (e: Exception) { return@withContext "Could not download Memos ${Engines.STANDALONE_VERSION}: ${e.message}. Connect to the internet once and try again." }
        }
        LocalServer.ensureRunning(ctx).onFailure { return@withContext "Could not start Memos on this phone: ${it.message}" }
        if (LocalServer.needsSetup()) {
            val pw = randomSecret()
            try {
                HttpMemosApi.createFirstUser(LocalServer.URL, username, pw)
                accounts.savePhoneLogin(HttpMemosApi.createDeviceToken(LocalServer.URL, username, pw, "Memos app on this phone"))
            } catch (e: Exception) { return@withContext "Could not set up Memos on this phone: ${e.message}" }
        }
        val phone = phoneApi() ?: return@withContext "This phone's Memos data belongs to an earlier setup. Clear the app's storage to start again."
        prepared = false; preparePhoneServer()
        val phoneUser = runCatching { phone.currentUser() }.getOrElse { return@withContext "Phone Memos sign-in failed: ${it.message}" }
        val a = Account("", "", "", "", phoneUser, ServerIdentity.fingerprint(LocalServer.URL).orEmpty())
        accounts.save(a, "")
        _account.value = a
        set { copy(phoneReady = true, phoneError = null, phoneVersion = Engines.active(ctx)) }
        null
    }

    /** Memos on this phone (own memos, both states), e.g. for the connect choice. */
    suspend fun phoneMemoCount(): Int? = withContext(Dispatchers.IO) {
        val a = _account.value ?: return@withContext null
        val phone = phoneApi() ?: return@withContext null
        runCatching {
            var n = 0
            for (state in listOf("NORMAL", "ARCHIVED")) {
                var token = ""
                do { val page = phone.listMemos(state, token, 1000, a.phoneUser, null); n += page.memos.size; token = page.nextPageToken } while (token.isNotEmpty())
            }
            n
        }.getOrNull()
    }

    /**
     * Connects a server to a phone used on its own. A fresh phone copy is built on the server's Memos
     * version under the server account's username; with [keepPhoneMemos] the phone's memos are copied into
     * it first (same IDs, times, pins, archive state, files) and the first sync uploads them. Without it,
     * the phone's memos are deleted and the server's are copied down. Nothing changes unless every step works.
     */
    suspend fun connectServer(lan: String, tailscale: String, username: String, password: String, existingToken: String,
                              keepPhoneMemos: Boolean): String? = withContext(Dispatchers.IO) {
        val alone = _account.value?.takeIf { it.standalone } ?: return@withContext "This phone is already connected to a server"
        val (si, problem) = signInToServer(lan, tailscale, username, password, existingToken)
        if (si == null) return@withContext problem
        val version = memosVersion(si.url)
        if (!EngineRelease.isReleaseVersion(version))
            return@withContext "Your server runs a custom Memos build (version ${version ?: "unknown"}); only official releases can be installed on the phone"
        val phoneToken = accounts.phoneToken() ?: return@withContext "This phone's Memos sign-in is missing"
        val me = si.user.removePrefix("users/")
        val connected = Account(si.lan, si.tailscale, si.user, si.fingerprint, "users/$me", "")
        val oldFolder = Engines.dataName(ctx)
        syncLock.withLock {
            rebuilding = true
            stopListeners()
            set { copy(engineMessage = "Connecting to your server…") }
            val work = "connect-work.db"
            try {
                try { Engines.install(ctx, version!!) { done, total -> if (total > 0) set { copy(engineMessage = "Downloading Memos $version… ${done * 100 / total}%") } } }
                catch (e: Exception) { return@withContext "Could not download Memos $version: ${e.message}" }
                // A sync history left from an earlier connection to this account would make the first sync
                // treat memos missing on the fresh copy as deleted. Start from none.
                baselines.remove(connected.baselineName); ctx.deleteDatabase(connected.baselineName)
                ctx.deleteDatabase(work)
                val workDb = AndroidSqlDb(ctx, work)
                var newToken = ""
                val outcome = try {
                    LocalServer.rebuild(ctx, version!!, fill = { url ->
                        val pw = randomSecret()
                        HttpMemosApi.createFirstUser(url, me, pw)
                        newToken = HttpMemosApi.createDeviceToken(url, me, pw, "Memos app on this phone")
                        val fresh = HttpMemosApi(url, newToken)
                        fresh.disallowRegistration(); fresh.setContentLengthLimit(PHONE_MEMO_LIMIT)
                        if (keepPhoneMemos) PhoneRebuild.copyOwnMemos(HttpMemosApi(LocalServer.URL, phoneToken), alone.phoneUser.removePrefix("users/"),
                            fresh, me, BaselineStore(workDb)) { done, total -> set { copy(engineMessage = "Preparing your memos for the server… $done / $total") } }
                    }, stage = { folder -> accounts.stageRebuild(folder, newToken, emptyMap(), connected, si.token) },
                        commit = { accounts.finishRebuild(ServerIdentity.fingerprint(LocalServer.URL).orEmpty()) })
                } finally { workDb.close(); ctx.deleteDatabase(work) }
                if (outcome != null) {
                    accounts.abandonRebuild()
                    set { copy(engineMessage = null) }
                    return@withContext "Could not connect: $outcome. Nothing on this phone was changed."
                }
                // "Start fresh": the phone-only copy goes, as the user confirmed.
                if (!keepPhoneMemos) LocalServer.discardCopy(ctx, oldFolder, includingFirst = true)
                _account.value = accounts.load()
                prepared = false; preparePhoneServer()
                set { copy(phoneReady = true, phoneError = null, versionMismatch = false, phoneVersion = version, engineMessage = null, message = null) }
            } finally { rebuilding = false }
        }
        requestFull(force = true)
        if (foreground) startListeners()
        null
    }

    fun updateAddresses(lan: String, tailscale: String) {
        accounts.saveAddresses(lan.trim(), tailscale.trim())
        _account.value = accounts.load()
        requestFull(force = true)
    }

    /** Stops syncing with the server. Memos on the phone, and any changes not yet sent, are kept. */
    fun signOut() {
        stopListeners()
        accounts.signOut()
        _account.value = null
        set { MirrorState() }
    }

    // ------------------------------------------------------------------ syncing

    /** Full two-way sync, at most once a minute unless [force]d (opening the app, reconnecting, manual). */
    fun requestFull(force: Boolean = false) {
        if (!force && System.currentTimeMillis() - lastFullStart < AUTO_FULL_INTERVAL) return
        // Never stack syncs: if one is running, run exactly one more full sync after it.
        if (syncLock.isLocked) { wantFull = true; return }
        scope.launch { runSync(full = true) }
    }

    /** After an edit on the phone: send it soon (edits are grouped for 2 seconds). */
    private fun requestPush() {
        if (syncLock.isLocked) { wantPush = true; return }
        pushJob?.cancel()
        pushJob = scope.launch { delay(2_000); runSync(full = false) }
    }

    @Volatile private var wantFull = false
    @Volatile private var wantPush = false
    private var lastFullStart = 0L
    /** Automatic full syncs (server change signals, e.g. from bots or other devices) run at most this often. */
    private const val AUTO_FULL_INTERVAL = 2 * 60_000L

    suspend fun runSync(full: Boolean): Boolean {
        val ok = syncOnce(full)
        // Whatever was requested while this sync ran: one follow-up, not a queue.
        when {
            wantFull -> { wantFull = false; wantPush = false; scope.launch { runSync(full = true) } }
            wantPush -> { wantPush = false; scope.launch { delay(2_000); runSync(full = false) } }
        }
        return ok
    }

    private suspend fun syncOnce(full: Boolean): Boolean = syncLock.withLock {
        if (full) lastFullStart = System.currentTimeMillis()
        val a = _account.value ?: return false
        if (a.standalone) { startPhoneServer(); return false } // no server to sync with
        val endpoint = a.urls.firstOrNull { ServerIdentity.isAllowedUrl(it) && ServerIdentity.fingerprint(it) == a.serverFingerprint }
        set { copy(online = endpoint != null, endpoint = endpoint) }
        // If Memos cannot run on the phone, the screen falls back to the server itself whenever it is reachable.
        if (!startPhoneServer()) return false
        val phone = phoneApi() ?: return false
        val token = accounts.serverToken() ?: return false
        if (endpoint == null) { refreshPending(); return false }
        if (!matchServerVersion(endpoint)) return false
        val server = HttpMemosApi(endpoint, token)
        val people = phoneAccounts() ?: return false
        set { copy(syncing = true, message = null) }
        try {
            // Spaces first (full syncs only): same Spaces, members and roles as the server, and the same
            // server-wide role for the user, so the phone allows exactly the edits the server allows.
            var spaceProblems = emptyMap<String, String>()
            val spaces = if (full) {
                people.alignRole(server.currentRole())
                val sm = SpaceMirror(server, a.phoneUser.removePrefix("users/"), people::forUser).sync()
                baseline(a).setMeta("spaces", sm.spaces.joinToString(","))
                spaceProblems = sm.failures
                sm.spaces
            } else mirroredSpaces(a)
            val sync = MirrorSync(phone, a.phoneUser, server, a.user, baseline(a), spaces = spaces,
                phoneAs = { creator -> people.forUser(creator.removePrefix("users/")) })
            val r = if (full) sync.fullSync { done, total ->
                if (!_state.value.firstCopyDone) set { copy(progress = done to total) }
            } else sync.pushPhoneChanges()
            if (r.toServer > 0) lastOwnServerWrite = System.currentTimeMillis()
            if (r.toPhone > 0) lastOwnPhoneWrite = System.currentTimeMillis()

            val failed = spaceProblems + r.failures.entries.take(20).associate { (id, why) -> describe(id, phone) to why }
            r.failures.putAll(spaceProblems)
            set {
                copy(syncing = false, progress = null, firstCopyDone = firstCopyDone || full,
                    lastSync = if (full) System.currentTimeMillis() else lastSync,
                    serverTotal = r.serverTotal ?: serverTotal, conflictsLastSync = r.conflicts,
                    failures = if (full || failed.isNotEmpty()) failed else failures,
                    lastError = r.failures.values.firstOrNull()?.let { "Some memos could not be copied: $it" },
                    message = when {
                        r.failures.isNotEmpty() -> "Synced, but ${r.failures.size} memo(s) could not be copied · tap for details"
                        r.conflicts > 0 -> "${r.conflicts} memo(s) were changed in two places. Both versions are kept; search #conflict."
                        else -> null
                    })
            }
            refreshPending()
            true
        } catch (e: NetworkException) {
            set { copy(syncing = false, progress = null, online = false, endpoint = null, message = null, lastError = e.message) }; refreshPending(); false
        } catch (e: AuthException) {
            set { copy(syncing = false, progress = null, lastError = e.message,
                message = "Your server rejected this phone's sign-in. Sign in again from the status menu; nothing on the phone is lost.") }; false
        } catch (e: Exception) {
            val detail = "${e.javaClass.simpleName}: ${e.message}"
            set { copy(syncing = false, progress = null, message = "Sync problem · tap for details", lastError = detail) }; false
        }
    }

    /**
     * Keeps the phone on the server's Memos version. A newer server version is installed and switched to
     * automatically (rehearsed on a copy and self-tested first; rolled back on failure). While the versions
     * differ, the screen shows the server itself when online and syncing pauses, so nothing is written
     * across versions that have not been checked. Phone changes are kept and sync afterwards.
     */
    private fun matchServerVersion(endpoint: String): Boolean {
        val serverV = memosVersion(endpoint)
        val phoneV = Engines.active(ctx) ?: LocalServer.runningVersion()
        set { copy(phoneVersion = phoneV, serverVersion = serverV, rebuildOffer = rebuildOffer?.takeIf { it.version == serverV }) }
        if (serverV == null || serverV == phoneV) { set { copy(versionMismatch = false, engineMessage = null, rebuildOffer = null) }; return true }
        set { copy(versionMismatch = true) }
        val reason = when {
            !EngineRelease.isReleaseVersion(serverV) -> "Your server runs a custom Memos build ($serverV), which cannot be installed here"
            phoneV != null && EngineRelease.compare(serverV, phoneV) < 0 -> offerRebuild(serverV, phoneV)
            rejectedRecently(serverV) -> engines.getString("rejected_reason", null) ?: "Memos $serverV is not supported yet"
            else -> {
                val token = accounts.phoneToken() ?: return false
                stopListeners()
                val outcome = LocalServer.upgrade(ctx, serverV, token) { step -> set { copy(engineMessage = step) } }
                if (foreground) startListeners()
                if (outcome == null) {
                    prepared = false; preparePhoneServer()
                    set { copy(phoneVersion = serverV, versionMismatch = false, engineMessage = "Memos on this phone was updated to $serverV") }
                    return true
                }
                engines.edit().putString("rejected_version", serverV).putLong("rejected_at", System.currentTimeMillis())
                    .putString("rejected_reason", outcome).apply()
                outcome
            }
        }
        set { copy(engineMessage = if (rebuildOffer != null) reason
            else "$reason. Showing your server directly while online; changes on this phone are kept and sync once the versions match.") }
        return false
    }

    /**
     * The server runs an older Memos than the phone. Databases cannot be downgraded, so the phone offers to
     * rebuild its copy on the server's version (PhoneRebuild). That version is downloaded and self-tested
     * on an empty scratch server first; the rebuild itself only runs when the user confirms.
     */
    private fun offerRebuild(version: String, phoneV: String): String {
        val older = "Your server runs an older Memos ($version) than this phone ($phoneV)"
        _state.value.rebuildOffer?.takeIf { it.version == version }?.let { return "$older · tap to rebuild this phone's copy on $version" }
        if (rejectedRecently(version)) return engines.getString("rejected_reason", null) ?: older
        val trial = LocalServer.tryVersion(ctx, version) { step -> set { copy(engineMessage = step) } }
        val problem = trial.problem ?: run {
            val a = _account.value ?: return older
            val phone = phoneApi() ?: return older
            val plan = runCatching { PhoneRebuild(phone, a.phoneUser.removePrefix("users/"), trial.spacesSupported).plan() }
                .getOrElse { return "$older; could not read this phone's memos: ${it.message}" }
            set { copy(rebuildOffer = RebuildOffer(version, phoneV, trial.spacesSupported, plan)) }
            return "$older · tap to rebuild this phone's copy on $version"
        }
        val reason = "$older, and this phone cannot run $version: $problem"
        engines.edit().putString("rejected_version", version).putLong("rejected_at", System.currentTimeMillis()).putString("rejected_reason", reason).apply()
        return reason
    }

    /** Rebuilds the phone's copy on the server's older Memos version, after the user confirmed the offer. */
    fun rebuildPhoneCopy() {
        scope.launch {
            syncLock.withLock { doRebuild() }
            requestFull(force = true)
        }
    }

    private fun doRebuild() {
        val offer = _state.value.rebuildOffer ?: return
        val a = _account.value ?: return
        val endpoint = _state.value.endpoint ?: run { set { copy(engineMessage = "Connect to your server to rebuild this phone's copy.") }; return }
        val serverToken = accounts.serverToken() ?: return
        val phoneToken = accounts.phoneToken() ?: return
        if (Engines.active(ctx) == null) return
        val me = a.phoneUser.removePrefix("users/")
        val work = "rebuild-work.db"
        rebuilding = true
        stopListeners()
        set { copy(rebuilding = true, engineMessage = "Rebuilding this phone's copy on Memos ${offer.version}…") }
        try {
            val serverRole = HttpMemosApi(endpoint, serverToken).currentRole()
            val secrets = linkedMapOf<String, String>()
            var result: PhoneRebuild.Result? = null
            ctx.deleteDatabase(work)
            val workDb = AndroidSqlDb(ctx, work)
            var token = ""
            val outcome = LocalServer.rebuild(ctx, offer.version, fill = { url ->
                val pw = randomSecret()
                HttpMemosApi.createFirstUser(url, me, pw)
                token = HttpMemosApi.createDeviceToken(url, me, pw, "Memos app on this phone")
                val to = PhoneAccounts(url, me, token, object : PhoneAccounts.TokenStore {
                    override fun get(key: String) = secrets[key]
                    override fun put(key: String, token: String) { secrets[key] = token }
                }, ::randomSecret)
                result = PhoneRebuild(HttpMemosApi(LocalServer.URL, phoneToken), me, offer.spacesSupported)
                    .run(to, serverRole, PHONE_MEMO_LIMIT, BaselineStore(workDb)) { done, total ->
                        set { copy(engineMessage = "Rebuilding this phone's copy on Memos ${offer.version}… $done / $total") }
                    }
            }, stage = { folder -> accounts.stageRebuild(folder, token, secrets) }, commit = { accounts.finishRebuild(ServerIdentity.fingerprint(LocalServer.URL).orEmpty()) })
            workDb.close(); ctx.deleteDatabase(work)
            if (outcome != null) {
                accounts.abandonRebuild()
                set { copy(message = "The rebuild did not finish; this phone's copy is unchanged · tap for details", lastError = "Rebuild: $outcome") }
                return
            }
            _account.value = accounts.load()
            PhoneRebuild.adoptBaseline(baseline(a), result!!)
            prepared = false; preparePhoneServer()
            engines.edit().remove("rejected_version").remove("rejected_at").remove("rejected_reason").apply()
            set { copy(rebuildOffer = null, versionMismatch = false, phoneVersion = offer.version, phoneReady = true, phoneError = null,
                engineMessage = "This phone's copy was rebuilt on Memos ${offer.version}. The previous copy is kept as a backup.") }
        } catch (e: Exception) {
            accounts.abandonRebuild()
            set { copy(message = "The rebuild did not finish; this phone's copy is unchanged · tap for details", lastError = "Rebuild: ${e.message}") }
        } finally {
            rebuilding = false
            set { copy(rebuilding = false) }
            if (foreground) startListeners()
        }
    }

    private val engines get() = ctx.getSharedPreferences("engines", Context.MODE_PRIVATE)
    /** A version that failed its checks is retried once a day, not on every sync. */
    private fun rejectedRecently(v: String) = engines.getString("rejected_version", null) == v &&
        System.currentTimeMillis() - engines.getLong("rejected_at", 0) < 24 * 3600_000L

    /** Counts phone changes not yet on the server (works offline: reads only the phone's server). */
    private fun refreshPending() {
        val a = _account.value?.takeUnless { it.standalone } ?: return
        val phone = phoneApi() ?: return
        runCatching { MirrorSync(phone, a.phoneUser, phone, a.user, baseline(a), spaces = mirroredSpaces(a)).pendingPhoneChanges() }
            .onSuccess { n -> set { copy(pending = n) } }
    }

    // ------------------------------------------------------------------ change notifications

    /** While the app is open, listen to both servers' "memo changed" signals. */
    private fun startListeners() {
        stopListeners()
        val a = _account.value?.takeUnless { it.standalone } ?: return
        listeners = listOf(
            listen({ LocalServer.URL }, { accounts.phoneToken() }) {
                // The user edited on the phone (ignore echoes of our own copying).
                if (System.currentTimeMillis() - lastOwnPhoneWrite > 5_000) { scope.launch { refreshPending() }; requestPush() }
            },
            listen({ _state.value.endpoint ?: a.urls.firstOrNull() }, { accounts.serverToken() }) {
                // Changed on the server by the web, another app or another device.
                // Memos signals every change on the server, including other users' memos, so this is throttled.
                if (System.currentTimeMillis() - lastOwnServerWrite > 10_000) requestFull(force = false)
            },
        )
    }

    private fun stopListeners() { listeners.forEach { it.cancel() }; listeners = emptyList() }

    private fun listen(url: () -> String?, token: () -> String?, onChange: () -> Unit): Job = scope.launch {
        var backoff = 2_000L
        while (isActive) {
            val base = url(); val t = token()
            if (base != null && t != null) runCatching {
                streaming.newCall(Request.Builder().url("$base/api/v1/sse").header("Authorization", "Bearer $t")
                    .header("Accept", "text/event-stream").build()).execute().use { r ->
                    if (r.isSuccessful) {
                        backoff = 2_000L
                        val source = r.body!!.source()
                        while (isActive) {
                            val line = source.readUtf8Line() ?: break
                            if (line.startsWith("data:") || line.startsWith("event:")) onChange()
                        }
                    }
                }
            }
            delay(backoff); backoff = minOf(backoff * 2, 60_000L)
        }
    }

    /** First line of a memo, for showing which memo had a problem. */
    private fun describe(id: String, phone: HttpMemosApi): String =
        runCatching { phone.getMemo(id)?.content?.lineSequence()?.firstOrNull { it.isNotBlank() }?.take(60) }.getOrNull() ?: "memo $id"

    private fun randomSecret(): String = ByteArray(24).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
}

/** Background sync on Android's schedule (best effort; Android decides the exact time). */
class MirrorWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = when {
        Mirror.account.value?.standalone == true -> Result.success() // phone only: nothing to sync
        Mirror.runSync(full = true) -> Result.success()
        else -> Result.retry()
    }
}
