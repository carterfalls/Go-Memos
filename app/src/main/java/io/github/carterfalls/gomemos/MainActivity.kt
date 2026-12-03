package io.github.carterfalls.gomemos

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.text.format.DateUtils
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val dark = androidx.compose.foundation.isSystemInDarkTheme()
            MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                val account by Mirror.account.collectAsState()
                // Surface sets readable text colours for the theme (plain Text defaults to black).
                androidx.compose.material3.Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    Box(Modifier.fillMaxSize().statusBarsPadding()) {
                        if (account == null) SetupScreen() else MirrorScreen()
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------------- main screen

@Composable
fun MirrorScreen() {
    val s by Mirror.state.collectAsState()
    val account by Mirror.account.collectAsState()
    val standalone = account?.standalone == true
    var menu by remember { mutableStateOf(false) }
    var connecting by remember { mutableStateOf(false) }
    var direct by remember { mutableStateOf(false) } // showing the server itself instead of the phone copy
    LaunchedEffect(s.online) { if (!s.online) direct = false }
    LaunchedEffect(standalone) { if (!standalone) connecting = false }

    if (connecting && standalone) { SetupScreen(connect = true, onCancel = { connecting = false }); return }
    Column(Modifier.fillMaxSize()) {
        StatusLine(s, direct, standalone) { menu = true }
        when {
            // Versions differ (or the phone is being updated): show the server's own Memos while online.
            (direct || s.versionMismatch) && s.endpoint != null -> key("server") {
                MemosWebView(s.endpoint!!, Mirror.accounts.serverToken().orEmpty())
            }
            s.phoneReady -> key("phone") {
                MemosWebView(LocalServer.URL, Mirror.accounts.phoneToken().orEmpty())
            }
            s.phoneError != null && s.endpoint != null -> key("server-fallback") {
                Column { Text("Memos could not start on this phone (${s.phoneError}). Showing your server.", fontSize = 13.sp,
                    color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)); MemosWebView(s.endpoint!!, Mirror.accounts.serverToken().orEmpty()) }
            }
            s.phoneError != null -> Centered("Memos could not start on this phone:\n${s.phoneError}") {
                val scope = rememberCoroutineScope()
                Button(onClick = { scope.launch { Mirror.startPhoneServer() } }) { Text("Try again") }
            }
            else -> Centered("Starting Memos…") { CircularProgressIndicator() }
        }
    }
    if (menu && standalone) StandaloneMenu(s, onConnect = { menu = false; connecting = true }, onClose = { menu = false })
    else if (menu) StatusMenu(s, direct, onDirect = { direct = it; menu = false }, onClose = { menu = false })
}

/** The status menu while the phone is used on its own. */
@Composable
fun StandaloneMenu(s: MirrorState, onConnect: () -> Unit, onClose: () -> Unit) {
    var showAbout by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("On this phone only") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Your memos are stored only on this phone (Memos ${s.phoneVersion ?: Engines.STANDALONE_VERSION}). They are not backed up anywhere else, " +
                    "and uninstalling the app deletes them.", style = MaterialTheme.typography.bodySmall)
                Text("If you set up your own Memos server, connect it here: you can upload your memos to it, and the phone then stays in sync with it.",
                    style = MaterialTheme.typography.bodySmall)
                Button(onClick = onConnect) { Text("Connect a server…") }
                TextButton(onClick = { showAbout = true }) { Text("About Go Memos") }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
    )
    if (showAbout) AboutDialog { showAbout = false }
}

@Composable
fun Centered(text: String, extra: @Composable () -> Unit = {}) {
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(text); extra()
    }
}

/** One thin line above the official interface: sync state at a glance. Tap for details. */
@Composable
fun StatusLine(s: MirrorState, direct: Boolean, standalone: Boolean = false, onClick: () -> Unit) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { delay(30_000); now = System.currentTimeMillis() } }
    val (dot, text) = when {
        standalone && s.engineMessage != null -> Color(0xFF3B82F6) to s.engineMessage
        standalone -> Color(0xFF9CA3AF) to "On this phone only · tap to connect a server"
        s.versionMismatch && s.engineMessage != null -> Color(0xFF3B82F6) to s.engineMessage
        direct -> Color(0xFF3B82F6) to "Viewing your server directly · tap to return"
        s.progress != null -> Color(0xFFF59E0B) to "Copying your memos to this phone… ${s.progress.first} / ${s.progress.second}"
        s.syncing -> Color(0xFFF59E0B) to "Syncing…"
        s.message != null -> Color(0xFFEF4444) to s.message
        !s.online && s.pending > 0 -> Color(0xFF9CA3AF) to "Offline · ${s.pending} change(s) saved on phone, will sync"
        !s.online -> Color(0xFF9CA3AF) to "Offline · everything saved on this phone"
        s.pending > 0 -> Color(0xFFF59E0B) to "${s.pending} change(s) waiting to sync"
        s.lastSync != null -> Color(0xFF22C55E) to "Synced " + DateUtils.getRelativeTimeSpanString(s.lastSync, now, DateUtils.MINUTE_IN_MILLIS)
        else -> Color(0xFF22C55E) to "Online"
    }
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 12.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.padding(end = 8.dp).background(dot, shape = androidx.compose.foundation.shape.CircleShape).padding(4.dp))
        Text(text, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun StatusMenu(s: MirrorState, direct: Boolean, onDirect: (Boolean) -> Unit, onClose: () -> Unit) {
    val account by Mirror.account.collectAsState()
    val a = account ?: return
    var lan by remember { mutableStateOf(a.lanUrl) }
    var ts by remember { mutableStateOf(a.tailscaleUrl) }
    var confirmSignOut by remember { mutableStateOf(false) }
    var confirmRebuild by remember { mutableStateOf(false) }
    var showAbout by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Sync") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                // Problems first, in full, and selectable so they can be copied.
                if (s.message != null || s.lastError != null || s.failures.isNotEmpty()) androidx.compose.foundation.text.selection.SelectionContainer {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Problem", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.error)
                        s.message?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                        s.lastError?.takeIf { it != s.message }?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                        if (s.failures.isNotEmpty()) {
                            Text("Not copied yet (retried on every sync):", style = MaterialTheme.typography.labelMedium)
                            s.failures.forEach { (memo, why) -> Text("• $memo — $why", style = MaterialTheme.typography.bodySmall) }
                        }
                    }
                }
                s.rebuildOffer?.let { o ->
                    if (!s.rebuilding) {
                        Text("Your server runs an older Memos", style = MaterialTheme.typography.titleSmall)
                        Text("Your server was moved back to Memos ${o.version}; this phone runs ${o.fromVersion}. A Memos copy cannot be moved to an older version " +
                            "directly, so this phone can rebuild its copy on ${o.version}: your memos are copied one by one into a fresh copy and checked before it is used. " +
                            "Syncing then resumes, and changes made on this phone are sent to your server.", style = MaterialTheme.typography.bodySmall)
                        Button(onClick = { confirmRebuild = true }) { Text("Rebuild on Memos ${o.version}…") }
                    }
                }
                Text("You always use the Memos on this phone. It copies changes to and from your server in the background whenever your server can be reached.",
                    style = MaterialTheme.typography.bodySmall)
                Text("Server: " + (s.endpoint?.let { "connected ($it)" } ?: "not reachable"))
                Text("Last full sync: " + (s.lastSync?.let { DateUtils.getRelativeTimeSpanString(it).toString() } ?: "not yet"))
                Text("Changes waiting to go to your server: ${s.pending}")
                s.serverTotal?.let { Text("Your memos on your server: $it") }
                Text("If a memo is changed in two places, both versions are kept; the second has the tag #conflict.", style = MaterialTheme.typography.bodySmall)

                Text("Account: ${a.user.removePrefix("users/")}")
                Text("Memos version: this phone ${s.phoneVersion ?: "?"} · server ${s.serverVersion ?: "?"}")
                if (s.versionMismatch) Text("Versions differ: your server is shown directly while online, and syncing waits until this phone runs the same version (updated automatically when possible).",
                    style = MaterialTheme.typography.bodySmall)
                s.engineMessage?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                OutlinedTextField(ts, { ts = it }, label = { Text("Server address") }, singleLine = true)
                OutlinedTextField(lan, { lan = it }, label = { Text("Second address (optional)") }, singleLine = true)
                if (lan != a.lanUrl || ts != a.tailscaleUrl) OutlinedButton(onClick = { Mirror.updateAddresses(lan, ts) }) { Text("Save addresses") }
                if (s.online && !direct) TextButton(onClick = { onDirect(true) }) { Text("Open your server directly (e.g. to make share links)") }
                if (direct) TextButton(onClick = { onDirect(false) }) { Text("Back to Memos on this phone") }
                BatteryHint()
                TextButton(onClick = { showAbout = true }) { Text("About Go Memos") }
                TextButton(onClick = { confirmSignOut = true }) { Text("Stop syncing (sign out)…") }
            }
        },
        confirmButton = { Button(onClick = { Mirror.requestFull(force = true); onClose() }, enabled = !s.syncing && !s.rebuilding) { Text("Sync now") } },
        dismissButton = { TextButton(onClick = onClose) { Text("Close") } },
    )
    if (showAbout) AboutDialog { showAbout = false }
    val offer = s.rebuildOffer
    if (confirmRebuild && offer != null) AlertDialog(
        onDismissRequest = { confirmRebuild = false },
        title = { Text("Rebuild on Memos ${offer.version}?") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("${offer.plan.memos} memo(s) will be copied into a fresh Memos ${offer.version} copy on this phone and checked one by one. " +
                    "This takes about as long as the first sync. Your server shows directly meanwhile.")
                if (!offer.spacesSupported && offer.plan.ownSpaceMemos + offer.plan.othersSpaceMemos > 0)
                    Text("Memos ${offer.version} has no Spaces: ${offer.plan.ownSpaceMemos} of your memos in Spaces become private memos on this phone, and " +
                        "${offer.plan.othersSpaceMemos} memo(s) by other Space members are left out (they stay in the backup copy).",
                        color = MaterialTheme.colorScheme.error)
                if (s.pending > 0) Text("Your ${s.pending} change(s) not yet on your server are kept and sent afterwards.")
                Text("The current copy is kept as a backup. If anything fails, this phone stays as it is.", style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = { Button(onClick = { confirmRebuild = false; onClose(); Mirror.rebuildPhoneCopy() }) { Text("Rebuild") } },
        dismissButton = { TextButton(onClick = { confirmRebuild = false }) { Text("Not now") } },
    )
    if (confirmSignOut) AlertDialog(
        onDismissRequest = { confirmSignOut = false },
        title = { Text("Stop syncing?") },
        text = { Text("Your memos stay on this phone" + if (s.pending > 0) ", including ${s.pending} change(s) not yet on your server. They are sent when you sign in again." else ".") },
        confirmButton = { TextButton(onClick = { confirmSignOut = false; onClose(); Mirror.signOut() }) { Text("Stop syncing") } },
        dismissButton = { TextButton(onClick = { confirmSignOut = false }) { Text("Cancel") } },
    )
}

// ------------------------------------------------------------------------- the official interface

/**
 * The official Memos web interface for [base], signed in with [token]: the token is placed where
 * the interface keeps its own login (local storage) before its scripts run, so there is no sign-in page.
 */
@SuppressLint("SetJavaScriptEnabled", "RequiresFeature")
@Composable
fun MemosWebView(base: String, token: String) {
    var webView by remember { mutableStateOf<WebView?>(null) }
    var canGoBack by remember { mutableStateOf(false) }
    var pendingUpload by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        pendingUpload?.onReceiveValue(uris.toTypedArray()); pendingUpload = null
    }
    BackHandler(enabled = canGoBack) { webView?.goBack() }

    AndroidView(modifier = Modifier.fillMaxSize().imePadding(), factory = { ctx ->
        CookieManager.getInstance().setAcceptCookie(true)
        val signIn = "try{localStorage.setItem('memos_access_token',${JsonPrimitive(token)});" +
            "localStorage.setItem('memos_token_expires_at','2099-01-01T00:00:00.000Z');}catch(e){};" + FIX_STYLES
        WebView(ctx).apply {
            // Fill the screen explicitly: with the default wrap-content size the page's 100vh is wrong.
            layoutParams = android.view.ViewGroup.LayoutParams(android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.MATCH_PARENT)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            val origin = Uri.parse(base)
            var injectedLate = false
            val early = WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)
            if (early) WebViewCompat.addDocumentStartJavaScript(this, signIn, setOf("${origin.scheme}://${origin.host}:${origin.port}"))
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                    val u = request.url
                    if (u.scheme == origin.scheme && u.host == origin.host && u.port == origin.port) return false
                    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, u)) }
                    return true
                }
                override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) { canGoBack = view.canGoBack() }
                override fun onPageFinished(view: WebView, url: String?) {
                    view.evaluateJavascript(FIX_STYLES, null)
                    // Older WebView without early scripts: sign in after the first load, then reload once.
                    if (!early && !injectedLate) { injectedLate = true; view.evaluateJavascript(signIn) { view.reload() } }
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams): Boolean {
                    pendingUpload?.onReceiveValue(null); pendingUpload = callback
                    val types = params.acceptTypes.filter { it.isNotBlank() }.ifEmpty { listOf("*/*") }
                    return runCatching { picker.launch(types.toTypedArray()); true }.getOrElse { pendingUpload = null; callback.onReceiveValue(null); false }
                }
            }
            setDownloadListener { url, userAgent, disposition, mime, _ ->
                runCatching {
                    val req = DownloadManager.Request(Uri.parse(url))
                        .addRequestHeader("Authorization", "Bearer $token").addRequestHeader("User-Agent", userAgent)
                        .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                        .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, URLUtil.guessFileName(url, disposition, mime))
                    ctx.getSystemService(DownloadManager::class.java).enqueue(req)
                    Toast.makeText(ctx, "Downloading…", Toast.LENGTH_SHORT).show()
                }.onFailure { Toast.makeText(ctx, "Download failed", Toast.LENGTH_SHORT).show() }
            }
            loadUrl(base)
            webView = this
        }
    }, onRelease = { it.destroy() })
}

// ------------------------------------------------------------------------- first-time setup

const val PROJECT_URL = "https://github.com/carterfalls/go-memos"

/** Version, links, license and the "unofficial" note. */
@Composable
fun AboutDialog(onClose: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val version = remember { runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?" }
    fun open(url: String) { runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Go Memos $version") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Your self-hosted Memos on your phone, with or without a connection. Go Memos runs the official, unmodified Memos " +
                    "program downloaded from the Memos releases, and keeps it in sync with your server.")
                Text("An independent project, not affiliated with or endorsed by the Memos project. Memos is © the Memos authors (MIT license).",
                    style = MaterialTheme.typography.bodySmall)
                Text("Go Memos is open source under the MIT license. It includes the Go time-zone database (BSD license) and AndroidX, " +
                    "Kotlin and OkHttp (Apache 2.0); see NOTICE in the repository.", style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { open(PROJECT_URL) }) { Text("Project page and guide") }
                TextButton(onClick = { open("$PROJECT_URL/issues") }) { Text("Report a problem") }
            }
        },
        confirmButton = { TextButton(onClick = onClose) { Text("Close") } },
    )
}

/** Android may delay background sync for apps under battery optimisation; offer the setting once that is the case. */
@Composable
fun BatteryHint() {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val pm = ctx.getSystemService(android.os.PowerManager::class.java)
    if (pm == null || pm.isIgnoringBatteryOptimizations(ctx.packageName)) return
    Text("Android may delay syncing in the background to save battery. Allowing Go Memos to run unrestricted keeps your server up to date sooner.",
        style = MaterialTheme.typography.bodySmall)
    TextButton(onClick = { runCatching { ctx.startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } }) {
        Text("Battery settings")
    }
}

@Composable
fun SetupScreen(connect: Boolean = false, onCancel: () -> Unit = {}) {
    val scope = rememberCoroutineScope()
    var ts by remember { mutableStateOf("") }
    var lan by remember { mutableStateOf("") }
    var username by remember { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var useToken by remember { mutableStateOf(false) }
    var token by remember { mutableStateOf("") }
    var alone by remember { mutableStateOf(false) } // "use on this phone only" chosen at first setup
    var name by remember { mutableStateOf("me") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var phoneMemos by remember { mutableStateOf<Int?>(null) }
    var choosing by remember { mutableStateOf(false) }
    var confirmFresh by remember { mutableStateOf(false) }
    if (connect) LaunchedEffect(Unit) { phoneMemos = Mirror.phoneMemoCount() }
    val ready = (ts.isNotBlank() || lan.isNotBlank()) && (if (useToken) token.isNotBlank() else username.isNotBlank() && password.isNotEmpty())

    fun go(keep: Boolean) {
        busy = true; error = null
        scope.launch {
            error = when {
                !connect -> if (useToken) Mirror.setUp(lan, ts, "", "", token) else Mirror.setUp(lan, ts, username, password, "")
                useToken -> Mirror.connectServer(lan, ts, "", "", token, keep)
                else -> Mirror.connectServer(lan, ts, username, password, "", keep)
            }
            password = ""; token = ""; busy = false
        }
    }

    Column(Modifier.fillMaxSize().imePadding().verticalScroll(rememberScrollState()).padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(if (connect) "Connect a server" else "Go Memos", style = MaterialTheme.typography.headlineSmall)
        if (alone && !connect) {
            Text("Use Go Memos on this phone only: the full Memos app, with no server. Your memos stay on this phone. " +
                "You can connect your own Memos server later from the status line.")
            OutlinedTextField(name, { name = it }, label = { Text("Your name (shown on your memos)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Text("Needs the internet once, to download the official Memos program (about 20 MB). Memos kept only on the phone are not backed up: " +
                "uninstalling the app or losing the phone loses them.", style = MaterialTheme.typography.bodySmall)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(enabled = !busy && name.isNotBlank(), onClick = {
                busy = true; error = null
                scope.launch { error = Mirror.setUpStandalone(name); busy = false }
            }) { Text(if (busy) "Setting up…" else "Start on this phone") }
            TextButton(onClick = { alone = false; error = null }) { Text("Back: connect to a server instead") }
            return@Column
        }
        Text(if (connect) "Your Memos server's address and your account on it. Next, you choose what happens to the memos on this phone."
            else "Go Memos runs a private copy of your Memos on this phone and keeps it in sync with your own Memos server. It works the same with or without a connection.")
        OutlinedTextField(ts, { ts = it }, label = { Text("Memos server address, e.g. https://memos.example.com") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
        OutlinedTextField(lan, { lan = it }, label = { Text("Second address, e.g. on home Wi-Fi (optional)") }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
        Text("Plain http:// works only for addresses on your home network, Tailscale (100.x.y.z or *.ts.net) or this phone; anywhere else use https://. " +
            "The first connection downloads the official Memos program (about 20 MB) matching your server's version.",
            style = MaterialTheme.typography.bodySmall)
        if (!useToken) {
            OutlinedTextField(username, { username = it }, label = { Text("Memos username") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(password, { password = it }, label = { Text("Memos password") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth())
            Text("Your password is used once to create a sign-in for this phone, then forgotten. You can revoke it in Memos → Settings → Access tokens (\"Go Memos (Android)\").",
                style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { useToken = true; error = null }) { Text("Sign in with an access token instead (e.g. if you use single sign-on)") }
        } else {
            OutlinedTextField(token, { token = it }, label = { Text("Access token") }, singleLine = true,
                visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                modifier = Modifier.fillMaxWidth())
            Text("Create one in Memos → Settings → Access tokens, with no expiry, and paste it here. It is stored encrypted on this phone.",
                style = MaterialTheme.typography.bodySmall)
            TextButton(onClick = { useToken = false; error = null }) { Text("Sign in with username and password instead") }
        }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        Button(enabled = !busy && ready, onClick = {
            // Connecting a phone used on its own: ask what happens to its memos (nothing to ask if there are none).
            if (connect && (phoneMemos ?: 1) > 0) choosing = true else go(keep = true)
        }) { Text(if (busy) (if (connect) "Connecting…" else "Setting up…") else "Connect") }
        if (connect) TextButton(enabled = !busy, onClick = onCancel) { Text("Cancel") }
        else TextButton(onClick = { alone = true; error = null }) { Text("No server? Use Go Memos on this phone only") }
    }

    val n = phoneMemos
    if (choosing) AlertDialog(
        onDismissRequest = { choosing = false },
        title = { Text("Your memos on this phone") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(if (n != null) "This phone has $n memo(s). What should happen to them?" else "What should happen to the memos on this phone?")
                Button(onClick = { choosing = false; go(keep = true) }, modifier = Modifier.fillMaxWidth()) { Text("Keep them and upload to the server") }
                Text("They are added to your server next to its memos, with their dates, pins, images and files. Nothing on the server is changed or removed.",
                    style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = { choosing = false; confirmFresh = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("Start fresh from the server", color = MaterialTheme.colorScheme.error)
                }
                Text("Deletes every memo on this phone, then copies your server's memos here.", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = { choosing = false }) { Text("Cancel") } },
    )
    if (confirmFresh) AlertDialog(
        onDismissRequest = { confirmFresh = false },
        title = { Text("Delete ${n ?: "all"} memo(s) on this phone?") },
        text = {
            Text("All ${if (n != null) "$n " else ""}memos on this phone, with their images and files, will be permanently deleted. " +
                "They are not on your server and cannot be recovered. Your server's memos are then copied to this phone.")
        },
        confirmButton = {
            Button(onClick = { confirmFresh = false; go(keep = false) },
                colors = androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)) { Text("Delete and start fresh") }
        },
        dismissButton = { TextButton(onClick = { confirmFresh = false }) { Text("Cancel") } },
    )
}

/**
 * Layout fix for the official Memos page inside the app (added once per page, harmless elsewhere).
 * Memos caps dialogs at "100vh - 2rem". Inside the app's WebView 100vh came out near zero, so dialogs such as
 * the delete confirmation collapsed to an empty strip with only the close button. This caps them by the
 * real window height instead. (Reproduced in Chromium by forcing that cap to zero; fixed by this rule.)
 */
private val FIX_STYLES = """
(function(){try{
 if(window.__sleeveFix)return; window.__sleeveFix=1;
 var st=null;
 function set(){ var root=document.head||document.documentElement; if(!root)return;
  if(!st){st=document.createElement('style');st.id='sleeve-fixes';}
  if(st.parentNode!==root)root.appendChild(st);
  st.textContent='[role=dialog],[role=alertdialog]{max-height:'+Math.max(window.innerHeight-32,240)+'px !important}';
 }
 set(); addEventListener('resize',set); document.addEventListener('DOMContentLoaded',set); addEventListener('load',set);
}catch(e){}})();
""".trimIndent()
