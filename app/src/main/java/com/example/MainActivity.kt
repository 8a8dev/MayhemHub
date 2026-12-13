package com.example

import android.annotation.SuppressLint
import android.content.Intent
import android.graphics.Bitmap
import android.hardware.usb.UsbDevice
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.example.ui.theme.MayhemHubTheme
import org.json.JSONObject

/** Where the PortaPack link stands, from the user's point of view. */
enum class LinkState { NO_DEVICE, HACKRF_MODE, NEEDS_PERMISSION, READY, CONNECTED }

data class UiState(
    val link: LinkState = LinkState.NO_DEVICE,
    val deviceLabel: String? = null,
    val baudRate: Int = 0,
    val pageLoaded: Boolean = false,
    val pageProgress: Int = 0,
    val pageError: String? = null,
)

class MainActivity : ComponentActivity() {

    companion object {
        private const val TAG = "MayhemHub"
        private const val APP_URL = "https://hackrf.app/"
        private const val APP_ORIGIN = "https://hackrf.app"
        private const val APP_HOST = "hackrf.app"
        private const val JS = "window.__mayhemSerial&&window.__mayhemSerial"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var bridge: UsbSerialBridge
    private lateinit var webView: WebView
    private lateinit var rx: RxCoalescer
    private lateinit var polyfill: String
    private lateinit var nativeUi: String
    private var destroyed = false

    private var ui by mutableStateOf(UiState())

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        polyfill = assets.open("webserial-polyfill.js").bufferedReader().use { it.readText() }
        nativeUi = assets.open("native-ui.js").bufferedReader().use { it.readText() }
        rx = RxCoalescer(post = { mainHandler.post(it) }, deliver = ::deliverToPage)
        bridge = UsbSerialBridge(this, usbListener).also { it.register() }
        webView = createWebView()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })

        setContent {
            MayhemHubTheme {
                MainScreen(
                    state = ui,
                    webView = webView,
                    onPrimaryAction = ::onPrimaryAction,
                    onReload = ::reloadPage,
                )
            }
        }

        refreshDeviceState()
        loadApp()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Re-launched by USB_DEVICE_ATTACHED while already running (the user accepted
        // "open MayhemHub", which also grants permission): connect like a re-plug.
        onDeviceAvailable()
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        refreshDeviceState()
    }

    override fun onPause() {
        webView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        destroyed = true
        bridge.release()
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.removeJavascriptInterface("AndroidSerial")
        webView.destroy()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ USB state

    private val usbListener = object : UsbSerialBridge.Listener {
        override fun onData(data: ByteArray, length: Int) = rx.append(data, length)

        override fun onOpened(device: UsbDevice, baudRate: Int) = runOnUiThread {
            refreshDeviceState()
        }

        override fun onClosed(lost: Boolean) = runOnUiThread {
            if (destroyed) return@runOnUiThread
            rx.clear()
            if (lost) {
                evaluate("$JS.lost('The device has been lost.')")
                toast("PortaPack disconnected")
            }
            refreshDeviceState()
        }

        override fun onDevicesChanged() = runOnUiThread { refreshDeviceState() }

        override fun onDeviceAttached() = runOnUiThread { onDeviceAvailable() }

        override fun onPermissionResult(granted: Boolean) = runOnUiThread {
            if (!granted) toast("USB permission denied")
            refreshDeviceState()
        }
    }

    /** A device appeared: if it is usable and the page isn't connected, let the page connect. */
    private fun onDeviceAvailable() {
        if (destroyed) return
        val before = ui.link
        refreshDeviceState()
        if (before != LinkState.READY && ui.link == LinkState.READY && ui.pageLoaded) {
            evaluate("$JS.permissionGranted()")
        }
    }

    private fun refreshDeviceState() {
        val found = bridge.findDevice()
        val link = when {
            found == null -> LinkState.NO_DEVICE
            !found.hasSerial -> LinkState.HACKRF_MODE
            bridge.isOpen -> LinkState.CONNECTED
            bridge.hasPermission(found.device) -> LinkState.READY
            else -> LinkState.NEEDS_PERMISSION
        }
        val label = found?.let {
            val name = when (it.kind) {
                DeviceKind.PORTAPACK_SERIAL -> "PortaPack"
                DeviceKind.HACKRF_MODE -> "HackRF"
                DeviceKind.GENERIC_SERIAL -> it.device.productName ?: "Serial device"
            }
            "%s · %04x:%04x".format(name, it.vendorId, it.productId)
        }
        ui = ui.copy(link = link, deviceLabel = label)

        // Keep the screen awake while the phone is acting as a remote control.
        if (link == LinkState.CONNECTED) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun onPrimaryAction() {
        when (ui.link) {
            LinkState.NO_DEVICE -> {
                refreshDeviceState()
                if (ui.link == LinkState.NO_DEVICE) toast("No PortaPack found. Check the OTG cable.")
            }
            LinkState.HACKRF_MODE -> Unit // the button opens a help dialog instead
            LinkState.NEEDS_PERMISSION -> bridge.requestPermission { granted ->
                runOnUiThread {
                    refreshDeviceState()
                    if (granted) evaluate("$JS.permissionGranted()")
                }
            }
            LinkState.READY -> evaluate("$JS.permissionGranted()")
            LinkState.CONNECTED -> bridge.close {
                runOnUiThread {
                    evaluate("$JS.lost('Disconnected from MayhemHub.')")
                    refreshDeviceState()
                }
            }
        }
    }

    // ------------------------------------------------------------------ WebView

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView = WebView(this).apply {
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        setBackgroundColor(android.graphics.Color.parseColor("#0A0B11")) // hackrf.app's background
        overScrollMode = android.view.View.OVER_SCROLL_NEVER
        isHorizontalScrollBarEnabled = false
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            allowFileAccess = false
            allowContentAccess = false
            setSupportMultipleWindows(false)
            loadWithOverviewMode = true
            useWideViewPort = true
            offscreenPreRaster = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
        }

        addJavascriptInterface(SerialJsInterface(), "AndroidSerial")

        // Install navigator.serial before any page script runs, so hackrf.app's
        // one-time `"serial" in navigator` check sees it. Older WebViews fall back
        // to injecting as early as the page lifecycle allows.
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            runCatching {
                WebViewCompat.addDocumentStartJavaScript(this, polyfill, setOf(APP_ORIGIN))
                WebViewCompat.addDocumentStartJavaScript(this, nativeUi, setOf(APP_ORIGIN))
            }
                .onFailure { Log.w(TAG, "Document-start injection unavailable", it) }
        }

        webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                if (isAppUri(uri)) return false
                // Everything else opens outside the app: the serial bridge is for hackrf.app only.
                runCatching { startActivity(Intent(Intent.ACTION_VIEW, uri)) }
                return true
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                ui = ui.copy(pageError = null)
                view?.let { injectFallback(it, url) }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                view?.let { injectFallback(it, url) }
                ui = ui.copy(pageLoaded = true)
            }

            override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: WebResourceError?) {
                if (request?.isForMainFrame == true) {
                    Log.w(TAG, "Page load failed: ${error?.errorCode} ${error?.description}")
                    ui = ui.copy(pageError = error?.description?.toString() ?: "Page failed to load")
                }
            }
        }

        webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                ui = ui.copy(pageProgress = newProgress)
                if (view != null && newProgress in 10..99) injectFallback(view, view.url)
            }

            override fun onConsoleMessage(message: ConsoleMessage?): Boolean {
                if (BuildConfig.DEBUG && message != null) {
                    Log.d(TAG, "console[${message.messageLevel()}] ${message.message()} (${message.sourceId()}:${message.lineNumber()})")
                }
                return true
            }
        }
    }

    private fun isAppUri(uri: Uri): Boolean =
        uri.scheme == "https" && uri.host == APP_HOST

    /**
     * Belt and braces: also inject during page load. The script is idempotent, so this
     * is a no-op when the document-start copy already ran.
     */
    private fun injectFallback(view: WebView, url: String?) {
        if (url == null || !isAppUri(Uri.parse(url))) return
        view.evaluateJavascript(polyfill, null) // both idempotent
        view.evaluateJavascript(nativeUi, null)
    }

    private fun loadApp() {
        // Offline in the field? Serve the cached UI rather than an error page.
        webView.settings.cacheMode =
            if (isOnline()) WebSettings.LOAD_DEFAULT else WebSettings.LOAD_CACHE_ELSE_NETWORK
        webView.loadUrl(APP_URL)
    }

    private fun reloadPage() {
        ui = ui.copy(pageError = null)
        if (webView.url == null) loadApp() else {
            webView.settings.cacheMode =
                if (isOnline()) WebSettings.LOAD_DEFAULT else WebSettings.LOAD_CACHE_ELSE_NETWORK
            webView.reload()
        }
    }

    private fun isOnline(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    /** Runs [script] in the page. Safe from any thread. */
    private fun evaluate(script: String) {
        if (destroyed) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            webView.evaluateJavascript(script, null)
        } else {
            mainHandler.post { if (!destroyed) webView.evaluateJavascript(script, null) }
        }
    }

    /** Called on the main thread by [RxCoalescer]. */
    private fun deliverToPage(bytes: ByteArray) {
        if (destroyed) return
        val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
        webView.evaluateJavascript(
            StringBuilder(b64.length + 48).append(JS).append(".data('").append(b64).append("')").toString(),
            null,
        )
    }

    private fun resolveJs(id: Int, error: String?) {
        val msg = if (error == null) "null" else JSONObject.quote(error)
        evaluate("$JS.resolve($id,${error == null},$msg)")
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    /**
     * Exposed to the page as `window.AndroidSerial` (used only by webserial-polyfill.js).
     * Methods run on the WebView's JavaBridge thread and must return quickly.
     */
    private inner class SerialJsInterface {
        @JavascriptInterface
        fun getDeviceInfo(): String = bridge.deviceInfoJson()

        @JavascriptInterface
        fun requestPermission(id: Int) {
            bridge.requestPermission { granted ->
                resolveJs(id, if (granted) null else "USB permission denied")
            }
        }

        @JavascriptInterface
        fun open(id: Int, baudRate: Int) {
            bridge.open(baudRate) { error -> resolveJs(id, error) }
        }

        @JavascriptInterface
        fun close(id: Int) {
            bridge.close { resolveJs(id, null) }
        }

        /** Queues a write and returns at once; false if the port is closed. */
        @JavascriptInterface
        fun write(base64: String): Boolean {
            val bytes = try {
                Base64.decode(base64, Base64.DEFAULT)
            } catch (e: IllegalArgumentException) {
                return false
            }
            return bridge.write(bytes)
        }
    }
}

// ---------------------------------------------------------------------- UI

private val Green = Color(0xFF00A96E)
private val Amber = Color(0xFFFFB300)
private val Red = Color(0xFFE57373)

@Composable
private fun MainScreen(
    state: UiState,
    webView: WebView,
    onPrimaryAction: () -> Unit,
    onReload: () -> Unit,
) {
    var dialog by remember { mutableStateOf<String?>(null) }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            StatusBar(
                state = state,
                onPrimaryAction = {
                    if (state.link == LinkState.HACKRF_MODE) dialog = "hackrf" else onPrimaryAction()
                },
                onReload = onReload,
                onShowPowerHelp = { dialog = "power" },
                onShowAbout = { dialog = "about" },
            )
        },
    ) { padding ->
        Box(
            Modifier
                .fillMaxSize()
                .padding(padding)
                .consumeWindowInsets(padding)
                .imePadding()
        ) {
            AndroidView(
                factory = { webView.also { (it.parent as? ViewGroup)?.removeView(it) } },
                modifier = Modifier.fillMaxSize(),
            )

            if (state.pageProgress in 1..99) {
                LinearProgressIndicator(
                    progress = { state.pageProgress / 100f },
                    modifier = Modifier.fillMaxWidth().height(2.dp),
                )
            }

            when {
                state.pageError != null -> PageError(state.pageError, onReload)
                !state.pageLoaded -> Loading()
            }
        }
    }

    when (dialog) {
        "power" -> InfoDialog("Screen freeze or squealing?", POWER_HELP) { dialog = null }
        "hackrf" -> InfoDialog("HackRF mode", HACKRF_MODE_HELP) { dialog = null }
        "about" -> InfoDialog(
            "MayhemHub ${BuildConfig.VERSION_NAME}",
            "Control your HackRF / PortaPack running Mayhem straight from your phone over USB OTG.\n\n" +
                "Made by 8a8dev.",
            link = "Visit 8a8.dev" to MADE_BY_URL,
        ) { dialog = null }
    }
}

@Composable
private fun StatusBar(
    state: UiState,
    onPrimaryAction: () -> Unit,
    onReload: () -> Unit,
    onShowPowerHelp: () -> Unit,
    onShowAbout: () -> Unit,
) {
    val (dot, headline) = when (state.link) {
        LinkState.CONNECTED -> Green to "Connected"
        LinkState.READY -> Amber to "Ready to connect"
        LinkState.NEEDS_PERMISSION -> Amber to "Permission needed"
        LinkState.HACKRF_MODE -> Red to "HackRF mode – no serial"
        LinkState.NO_DEVICE -> MaterialTheme.colorScheme.onSurfaceVariant to "No device"
    }
    val action = when (state.link) {
        LinkState.CONNECTED -> "Disconnect"
        LinkState.READY -> "Connect"
        LinkState.NEEDS_PERMISSION -> "Authorize"
        LinkState.HACKRF_MODE -> "Help"
        LinkState.NO_DEVICE -> null
    }
    var menuOpen by remember { mutableStateOf(false) }
    val uriHandler = LocalUriHandler.current

    Column(Modifier.background(MaterialTheme.colorScheme.surface).windowInsetsPadding(WindowInsets.statusBars)) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(10.dp).background(dot, CircleShape))
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                "MayhemHub · $headline",
                color = MaterialTheme.colorScheme.onSurface,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                state.deviceLabel ?: "Plug in your PortaPack with a USB OTG cable",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 11.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (action != null) {
            Button(
                onClick = onPrimaryAction,
                shape = RoundedCornerShape(10.dp),
                colors = if (state.link == LinkState.CONNECTED) {
                    ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828), contentColor = Color.White)
                } else {
                    ButtonDefaults.buttonColors()
                },
                contentPadding = ButtonDefaults.ContentPadding,
                modifier = Modifier.height(36.dp),
            ) { Text(action, fontSize = 13.sp, fontWeight = FontWeight.Bold) }
        } else {
            IconButton(onClick = onPrimaryAction) {
                Icon(Icons.Default.Refresh, contentDescription = "Scan for USB devices")
            }
        }
        Box {
            IconButton(onClick = { menuOpen = true }) {
                Icon(Icons.Default.MoreVert, contentDescription = "More")
            }
            DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                DropdownMenuItem(text = { Text("Reload") }, onClick = { menuOpen = false; onReload() })
                DropdownMenuItem(text = { Text("Power / brownout help") }, onClick = { menuOpen = false; onShowPowerHelp() })
                HorizontalDivider()
                // The links from hackrf.app's (hidden) website header.
                LINKS.forEach { (label, url) ->
                    DropdownMenuItem(text = { Text(label) }, onClick = { menuOpen = false; uriHandler.openUri(url) })
                }
                HorizontalDivider()
                DropdownMenuItem(
                    text = { Text("Made by 8a8dev", color = MaterialTheme.colorScheme.primary) },
                    onClick = { menuOpen = false; uriHandler.openUri(MADE_BY_URL) },
                )
                DropdownMenuItem(text = { Text("About") }, onClick = { menuOpen = false; onShowAbout() })
            }
        }
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
    }
}

@Composable
private fun Loading() {
    Box(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("MayhemHub", color = MaterialTheme.colorScheme.onBackground, fontSize = 28.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(24.dp))
            CircularProgressIndicator()
            Spacer(Modifier.height(24.dp))
            MadeBy()
        }
    }
}

@Composable
private fun PageError(message: String, onRetry: () -> Unit) {
    Box(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(Icons.Default.CloudOff, contentDescription = null, tint = Red, modifier = Modifier.size(48.dp))
            Text("Couldn't load hackrf.app", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onBackground)
            Text(
                "$message\n\nThe web UI needs an internet connection the first time; after that it loads from cache.",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.sp,
            )
            Button(onClick = onRetry) { Text("Retry") }
        }
    }
}

/** "Made by 8a8dev" – tapping it opens 8a8.dev. */
@Composable
private fun MadeBy() {
    val uriHandler = LocalUriHandler.current
    Text(
        buildAnnotatedString {
            withStyle(SpanStyle(color = MaterialTheme.colorScheme.onSurfaceVariant)) { append("Made by ") }
            withStyle(SpanStyle(color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.SemiBold)) { append("8a8dev") }
        },
        fontSize = 13.sp,
        modifier = Modifier
            .clickable { uriHandler.openUri(MADE_BY_URL) }
            .padding(8.dp),
    )
}

@Composable
private fun InfoDialog(
    title: String,
    body: String,
    link: Pair<String, String>? = null,
    onDismiss: () -> Unit,
) {
    val uriHandler = LocalUriHandler.current
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = onDismiss) { Text("OK") } },
        dismissButton = link?.let { (label, url) ->
            { TextButton(onClick = { uriHandler.openUri(url) }) { Text(label) } }
        },
        title = { Text(title) },
        text = { Text(body, fontSize = 14.sp, lineHeight = 20.sp) },
    )
}

private const val MADE_BY_URL = "https://8a8.dev"

private val LINKS = listOf(
    "Mayhem wiki" to "https://wiki.hackrf.app",
    "Firmware releases" to "https://release.hackrf.app",
    "Discord" to "https://discord.hackrf.app",
    "MayhemHub on GitHub" to "https://github.com/8a8dev/MayhemHub",
)

private const val POWER_HELP =
    "If the PortaPack screen goes white, it squeals, or it freezes when you use the controls, " +
        "the phone is not supplying enough USB OTG current (the PortaPack can draw ~500 mA).\n\n" +
        "• Use a powered USB-C OTG hub or Y-cable so the PortaPack gets its own 5 V supply.\n" +
        "• Keep the phone battery above ~50%; many phones throttle OTG power when low.\n" +
        "• Charge the PortaPack battery if it has one."

private const val HACKRF_MODE_HELP =
    "The device is connected as a HackRF (USB 1d50:6089), which has no serial port.\n\n" +
        "On the PortaPack, leave HackRF mode so Mayhem is running; it will reconnect as " +
        "a serial device (1d50:6018) and MayhemHub will pick it up automatically."
