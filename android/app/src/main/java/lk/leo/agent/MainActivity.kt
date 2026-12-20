package lk.leo.agent

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioManager
import android.net.Uri
import android.net.http.SslError
import android.os.Bundle
import android.os.Handler
import android.os.Build
import android.os.Looper
import android.provider.Settings
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.SslErrorHandler
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.zxing.integration.android.IntentIntegrator
import android.media.projection.MediaProjectionManager
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/**
 * LEO phone app: a full-screen shell around LEO's web UI.
 *  - "standalone" mode (default): the UI is bundled inside the APK and the brain (Gemini, memory,
 *    reminders) runs on the phone - no PC needed.
 *  - "pc" mode: the UI is served by LEO on your PC (full PC control).
 * Android WebView has no Web Speech API, so speech recognition is done natively and
 * exposed to the page as window.SpeechRecognition (see SPEECH_POLYFILL). Voice output uses
 * Android's TextToSpeech through the LeoNative bridge.
 */
class MainActivity : Activity() {

    private lateinit var webView: WebView
    private lateinit var setupPanel: LinearLayout
    private lateinit var urlInput: EditText
    private lateinit var statusText: TextView
    private val ui = Handler(Looper.getMainLooper())

    private var recognizer: SpeechRecognizer? = null
    private var beepMuted = false

    private var tts: TextToSpeech? = null
    private var ttsReady = false
    private var ttsWaiting: (() -> Unit)? = null

    private var triedFileFallback = false
    private var lastLang = "en-US"
    private var langOverride: String? = null
    private var pendingShareCb = 0

    // --- listening / wake-word state ---
    @Volatile private var paused = false          // activity is not in the foreground
    private var listening = false                 // a native recognizer cycle is running
    private var ttsSpeaking = false               // LEO's own voice is playing
    private var bargeIn = true                    // may the user talk over LEO?
    private var holdLang: String? = null          // a listen request parked until LEO stops talking
    private var lastPartial = ""                  // newest partial transcript of the current cycle
    private var pendingWebPerm: PermissionRequest? = null

    /** Serves the bundled UI for https://appassets.androidx.com/... straight from the APK's assets. */
    private fun serveAsset(uri: Uri): WebResourceResponse? = Assets.serve(this, uri)

    private val prefs by lazy { getSharedPreferences("leo", Context.MODE_PRIVATE) }
    private var savedUrl: String
        get() = prefs.getString("url", "") ?: ""
        set(v) = prefs.edit().putString("url", v).apply()
    private var mode: String
        get() = prefs.getString("mode", "standalone") ?: "standalone"
        set(v) = prefs.edit().putString("mode", v).apply()

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.parseColor("#040812")
        window.navigationBarColor = Color.parseColor("#040812")

        val root = FrameLayout(this).apply { setBackgroundColor(Color.parseColor("#040812")) }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#040812"))
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            addJavascriptInterface(Bridge(), "LeoNative")
            webViewClient = LeoClient()
            webChromeClient = object : WebChromeClient() {
                override fun onPermissionRequest(request: PermissionRequest) {
                    runOnUiThread {
                        // Only hand the page the microphone once Android itself has granted it to the app.
                        if (request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE) && !hasMic()) {
                            pendingWebPerm?.deny()
                            pendingWebPerm = request
                            requestMic()
                        } else {
                            request.grant(request.resources)
                        }
                    }
                }
            }
        }
        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(webView, SPEECH_POLYFILL, setOf("*"))
        }
        root.addView(webView, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

        setupPanel = buildSetupPanel()
        root.addView(setupPanel, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
        setContentView(root)

        val wanted = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.READ_CONTACTS)
        if (android.os.Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)

        WakeState.onStopped = {
            ui.post {
                js("window.dispatchEvent(new Event('leo-wake-stopped'))")
            }
        }

        // A link opened from outside (e.g. scanned with the camera app) becomes the saved PC address.
        intent?.data?.let { savedUrl = it.toString(); mode = "pc" }
        connect()
    }

    // ---------------------------------------------------------------- setup screen
    private fun buildSetupPanel(): LinearLayout {
        fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.parseColor("#040812"))
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }
        panel.addView(TextView(this).apply {
            text = "LEO"; textSize = 34f; setTextColor(Color.parseColor("#38e2ff")); gravity = Gravity.CENTER
        })
        statusText = TextView(this).apply {
            text = "LEO runs on this phone by default. You can also link it to your PC."
            setTextColor(Color.parseColor("#8aa4c2")); textSize = 14f; gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(18))
        }
        panel.addView(statusText)
        panel.addView(Button(this).apply {
            text = "Use LEO on this phone (no PC needed)"
            setOnClickListener { mode = "standalone"; connect() }
        })
        panel.addView(TextView(this).apply {
            text = "Or connect to LEO on your PC (LEO \u2192 Settings \u2192 Phone Access):"
            setTextColor(Color.parseColor("#8aa4c2")); textSize = 13f; gravity = Gravity.CENTER
            setPadding(0, dp(22), 0, dp(6))
        })
        urlInput = EditText(this).apply {
            hint = "https://192.168.x.x:8766/?key=..."
            setHintTextColor(Color.parseColor("#4d6580")); setTextColor(Color.WHITE)
            setSingleLine(true); setText(savedUrl)
        }
        panel.addView(urlInput, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        panel.addView(Button(this).apply {
            text = "Scan QR code"
            setOnClickListener { IntentIntegrator(this@MainActivity).setOrientationLocked(false).setBeepEnabled(false).setPrompt("Scan the QR code in LEO \u2192 Settings \u2192 Phone Access").initiateScan() }
        })
        panel.addView(Button(this).apply {
            text = "Connect to PC"
            setOnClickListener {
                var u = urlInput.text.toString().trim()
                if (u.isNotEmpty() && !u.contains("://")) u = "https://$u"
                savedUrl = u
                mode = "pc"
                connect()
            }
        })
        return panel
    }

    private fun showSetup(message: String? = null) {
        if (message != null) statusText.text = message
        urlInput.setText(savedUrl)
        setupPanel.visibility = View.VISIBLE
    }

    private fun connect() {
        setupPanel.visibility = View.GONE
        if (mode == "pc") {
            if (savedUrl.isBlank()) { showSetup("Enter or scan your PC address first."); return }
            webView.loadUrl(savedUrl)
        } else {
            val have = try { assets.list("")?.toList() ?: emptyList() } catch (e: Exception) { emptyList<String>() }
            if (!have.contains("index.html")) {
                showSetup("LEO's screen files are missing inside this APK (found: ${have.joinToString()}). Rebuild the APK from the full leo-ai-agent folder, with web/ and assets/ uploaded too.")
                return
            }
            webView.loadUrl("https://$ASSET_HOST/index.html")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == REQ_PROJECTION) {
            if (resultCode == RESULT_OK && data != null) {
                val svc = Intent(this, ScreenCaptureService::class.java).putExtra("code", resultCode).putExtra("data", data)
                ContextCompat.startForegroundService(this, svc)
                ui.postDelayed({
                    if (!ScreenShare.active && pendingShareCb != 0) {
                        resolveCb(pendingShareCb, JSONObject().put("ok", false).put("error", "Screen capture did not start."))
                        pendingShareCb = 0
                    }
                }, 6000)
            } else {
                if (pendingShareCb != 0) resolveCb(pendingShareCb, JSONObject().put("ok", false).put("error", "denied"))
                pendingShareCb = 0
            }
            return
        }
        val scan = IntentIntegrator.parseActivityResult(requestCode, resultCode, data)
        if (scan?.contents != null) {
            savedUrl = scan.contents.trim()
            mode = "pc"
            connect()
        } else super.onActivityResult(requestCode, resultCode, data)
    }

    // ---------------------------------------------------------------- web client
    private inner class LeoClient : WebViewClient() {
        // Standalone mode: the bundled UI is served from the APK's assets over https://appassets.androidx.com
        override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
            serveAsset(request.url)

        // Links to other sites (e.g. "Get Gemini API key") open in the browser, not inside LEO.
        override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
            val host = request.url.host
            val own = host == ASSET_HOST || request.url.scheme == "file" || (savedUrl.isNotBlank() && host == Uri.parse(savedUrl).host)
            if (own) return false
            openExternal(request.url.toString())
            return true
        }

        // The PC uses a self-signed certificate: accept it ONLY for the address you saved.
        override fun onReceivedSslError(view: WebView, handler: SslErrorHandler, error: SslError) {
            val host = Uri.parse(error.url).host
            if (host != null && host == Uri.parse(savedUrl).host) handler.proceed() else handler.cancel()
        }

        override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
            if (!request.isForMainFrame) return
            if (mode == "pc") {
                showSetup("Can't reach LEO. Is LEO running on the PC, with Phone Access on, and the phone on the same Wi-Fi? Or switch to on-phone LEO.")
            } else if (!triedFileFallback && request.url.host == ASSET_HOST) {
                triedFileFallback = true // last resort: load the bundled page straight from the APK
                ui.post { webView.loadUrl("file:///android_asset/index.html") }
            } else {
                showSetup("Could not open LEO's built-in screen: ${error.description} (${request.url})")
            }
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
            view.evaluateJavascript(SPEECH_POLYFILL, null) // idempotent; also covers file:// pages
        }

        override fun onPageFinished(view: WebView, url: String?) {
            view.evaluateJavascript(CHANGE_PC_CHIP, null)
        }
    }

    // ---------------------------------------------------------------- native speech
    private fun js(code: String): Boolean = ui.post { webView.evaluateJavascript(code, null) }

    private fun muteBeep(on: Boolean) {
        if (beepMuted == on) return
        try {
            val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val dir = if (on) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
            am.adjustStreamVolume(AudioManager.STREAM_NOTIFICATION, dir, 0)
            am.adjustStreamVolume(AudioManager.STREAM_SYSTEM, dir, 0)
            beepMuted = on
        } catch (_: Exception) { /* Do-Not-Disturb can forbid this: harmless */ }
    }

    private fun finishListening() {
        listening = false
        muteBeep(false)
        js("window.__leoSR && __leoSR.end()")
    }

    private fun deliver(text: String, final: Boolean) {
        if (text.isNotBlank()) js("__leoSR.result(${JSONObject.quote(text)}, $final)")
    }

    private val listener: RecognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) { js("window.__leoSR && __leoSR.status('listening')") }
        override fun onBeginningOfSpeech() { js("window.__leoSR && __leoSR.status('speech')") }
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partial: Bundle?) {
            val t = partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: return
            if (t.isNotBlank()) { lastPartial = t; deliver(t, false) }
        }

        override fun onResults(results: Bundle?) {
            val t = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            // Some recognizers end with an empty final result after good partials: don't lose what was said.
            val text = if (!t.isNullOrBlank()) t else lastPartial
            lastPartial = ""
            deliver(text, true)
            finishListening()
        }

        override fun onError(error: Int) {
            val code = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "no-speech"
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "not-allowed"
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "network"
                SpeechRecognizer.ERROR_AUDIO -> "audio-capture"
                12, 13 -> "language-not-supported" // ERROR_LANGUAGE_NOT_SUPPORTED / ERROR_LANGUAGE_UNAVAILABLE
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "busy"
                SpeechRecognizer.ERROR_SERVER -> "server"
                else -> "aborted"
            }
            android.util.Log.d("LEO", "speech error $error -> $code (lang=$lastLang override=$langOverride partial='$lastPartial')")
            // "No match" right after partial words means the words WERE heard: use them instead of dropping them.
            if (code == "no-speech" && lastPartial.isNotBlank()) {
                val t = lastPartial
                lastPartial = ""
                deliver(t, true)
                finishListening()
                return
            }
            lastPartial = ""
            // This phone's recognizer has no Sinhala: fall back to English once instead of failing silently.
            if (code == "language-not-supported" && langOverride == null && !lastLang.startsWith("en")) {
                langOverride = "en-US"
                js("window.__leoSR && __leoSR.status('lang-fallback')")
                ui.postDelayed({ startListening(lastLang) }, 300)
                return
            }
            if (code != "no-speech") js("window.__leoSR && __leoSR.error('$code')")
            finishListening()
        }
    }

    private fun hasMic() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private fun requestMic() {
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
    }

    private fun openAppSettings() {
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {}
    }

    private fun startListening(lang: String): Unit = runOnUiThread {
        lastLang = lang
        holdLang = null
        val useLang = langOverride ?: lang
        if (!hasMic()) {
            requestMic()
            js("__leoSR.error('not-allowed')"); finishListening(); return@runOnUiThread
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            js("__leoSR.error('service-not-allowed')"); finishListening(); return@runOnUiThread
        }
        // App in the background without the wake-word service: Android would refuse the microphone anyway.
        if (paused) {
            js("window.__leoSR && __leoSR.status('paused')"); finishListening(); return@runOnUiThread
        }
        // LEO is talking and barge-in is off: wait (without telling the page) until the voice ends, so
        // the recognizer never hears LEO's own speech. resumeHeldListening() restarts it.
        if (ttsSpeaking && !bargeIn) { holdLang = lang; return@runOnUiThread }
        lastPartial = ""
        recognizer?.destroy()
        recognizer = Speech.create(this).also { it.setRecognitionListener(listener) }
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, useLang)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
            putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        }
        muteBeep(true)
        listening = true
        try {
            recognizer?.startListening(i)
        } catch (e: Exception) {
            android.util.Log.e("LEO", "startListening failed", e)
            js("__leoSR.error('audio-capture')"); finishListening()
        }
    }

    /** Park the recognizer (no callbacks to the page) while LEO speaks and barge-in is off. */
    private fun holdListening() {
        if (!listening) return
        holdLang = lastLang
        listening = false
        try { recognizer?.cancel() } catch (_: Exception) {}
        muteBeep(false)
    }

    private fun resumeHeldListening() {
        if (holdLang == null) return
        // small delay: the room still echoes the last syllables of LEO's voice
        ui.postDelayed({ val l = holdLang; if (l != null && !ttsSpeaking) startListening(l) }, 500)
    }

    private fun stopListening(cancel: Boolean): Unit = runOnUiThread {
        val wasHeld = holdLang != null
        holdLang = null
        listening = false
        lastPartial = ""
        try { if (cancel) recognizer?.cancel() else recognizer?.stopListening() } catch (_: Exception) {}
        muteBeep(false)
        // A parked request has no recognizer running, so nothing would ever report "end" to the page.
        if (cancel || wasHeld) js("window.__leoSR && __leoSR.end()")
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_SETUP) {
            ui.postDelayed({ runSetupStep(false) }, 400)
            return
        }
        val ci = permissions.indexOf(Manifest.permission.READ_CONTACTS)
        if (ci >= 0) {
            val granted: Boolean = grantResults.getOrNull(ci) == PackageManager.PERMISSION_GRANTED
            val pc: Pair<String, Int>? = pendingContact
            pendingContact = null
            if (pc != null) {
                if (granted) Thread { resolveCb(pc.second, Contacts.find(applicationContext, pc.first)) }.start()
                else resolveCb(pc.second, JSONObject().put("ok", false).put("error", "no_permission").put("message", "The Contacts permission was denied. Allow it in Android settings > Apps > LEO > Permissions."))
            }
        }
        val i = permissions.indexOf(Manifest.permission.RECORD_AUDIO)
        if (i < 0) return
        val ok = grantResults.getOrNull(i) == PackageManager.PERMISSION_GRANTED
        pendingWebPerm?.let { if (ok) it.grant(it.resources) else it.deny() }
        pendingWebPerm = null
        if (ok) {
            js("window.dispatchEvent(new Event('leo-mic-granted'))")
        } else {
            // After "Don't ask again" Android never shows the dialog again: send the user to the app settings.
            val permanent = !shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)
            js("window.dispatchEvent(new CustomEvent('leo-mic-denied', {detail: {permanent: $permanent}}))")
            if (permanent) {
                Toast.makeText(this, "Allow Microphone for LEO in Settings > Permissions", Toast.LENGTH_LONG).show()
                openAppSettings()
            }
        }
    }

    private fun resolveCb(cb: Int, obj: JSONObject) {
        if (cb != 0) js("window.__leoCb && __leoCb.resolve($cb, ${JSONObject.quote(obj.toString())})")
    }

    // ---------------------------------------------------------------- YouTube / contacts / WhatsApp (shared with the background service)
    private fun playYoutubeNative(query: String, cb: Int) {
        Thread { resolveCb(cb, YouTube.play(applicationContext, query)) }.start()
    }

    private var pendingContact: Pair<String, Int>? = null

    private fun findContactNative(query: String, cb: Int) {
        if (Contacts.hasPermission(this)) {
            Thread { resolveCb(cb, Contacts.find(applicationContext, query)) }.start()
            return
        }
        // ask now; the lookup continues in onRequestPermissionsResult
        runOnUiThread {
            pendingContact = Pair(query, cb)
            requestPermissions(arrayOf(Manifest.permission.READ_CONTACTS), REQ_CONTACTS)
        }
    }

    private fun sendWhatsappNative(number: String, message: String, cb: Int) {
        Thread { resolveCb(cb, Contacts.sendWhatsApp(applicationContext, number, message)) }.start()
    }

    // ---------------------------------------------------------------- one-time phone setup (permissions, assistant role)
    private val setupPrefs by lazy { getSharedPreferences("leo_setup", Context.MODE_PRIVATE) }

    private fun runPhoneSetupNative(force: Boolean): Unit = runOnUiThread {
        if (force) setupPrefs.edit().clear().apply()
        runSetupStep(force)
    }

    /** Asks for one thing at a time (each at most once on its own) so LEO can work hands-free afterwards. */
    private fun runSetupStep(force: Boolean) {
        if (isFinishing || paused) return
        setupPrefs.edit().putBoolean("pending", false).apply()
        // 1) runtime permissions: contacts (WhatsApp / calls), phone (calls), notifications (replies, reminders)
        val wanted: MutableList<String> = mutableListOf(Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE)
        if (Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing: List<String> = wanted.filter { p: String -> checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty() && !setupPrefs.getBoolean("perm_asked", false)) {
            setupPrefs.edit().putBoolean("perm_asked", true).apply()
            requestPermissions(missing.toTypedArray(), REQ_SETUP)
            return
        }
        // 2) display over other apps: lets LEO open WhatsApp / YouTube / the dialer while the screen is off or another app is open
        if (Build.VERSION.SDK_INT >= 23 && !Settings.canDrawOverlays(this)) {
            val shown: Boolean = askSetupStep("ask_overlay", "Let LEO open apps for you",
                "So LEO can open WhatsApp, YouTube and calls by voice while another app is in front, allow \"Display over other apps\" for LEO on the next screen.") {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            }
            if (shown) return
        }
        // 3) do not let Android put LEO's microphone to sleep
        val pm: android.os.PowerManager = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            val shown: Boolean = askSetupStep("ask_battery", "Keep LEO awake",
                "Allow LEO to run without battery limits so \"Leo\" keeps listening with the screen off.") { requestBatteryExemption() }
            if (shown) return
        }
        // 4) default assistant: starts by itself after reboot / unlock, long-press Home or power opens LEO
        if (!isDefaultAssistant()) {
            val shown: Boolean = askSetupStep("ask_assistant", "Make LEO your assistant",
                "Choose LEO as the phone's Digital assistant app. Then LEO starts by itself after the phone restarts or unlocks, like Siri, with no need to open the app.") { askAssistantRole() }
            if (shown) return
        }
        // 5) notifications access (only used when you ask "check my notifications")
        if (!LeoNotifications.enabled(this)) {
            askSetupStep("ask_notif", "Read notifications",
                "Allow Notification access for LEO if you want to ask \"what notifications do I have?\"") {
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
        }
    }

    private fun askSetupStep(key: String, title: String, msg: String, onAllow: () -> Unit): Boolean {
        if (setupPrefs.getBoolean(key, false)) return false
        setupPrefs.edit().putBoolean(key, true).apply()
        val next: Runnable = Runnable { runSetupStep(false) }
        android.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(msg)
            .setPositiveButton("Allow", DialogInterface.OnClickListener { _: DialogInterface, _: Int ->
                setupPrefs.edit().putBoolean("pending", true).apply()
                try { onAllow() } catch (e: Exception) { android.util.Log.w("LEO", "setup step failed", e) }
            })
            .setNegativeButton("Later", DialogInterface.OnClickListener { _: DialogInterface, _: Int -> ui.postDelayed(next, 200) })
            .setOnCancelListener(DialogInterface.OnCancelListener { _: DialogInterface -> ui.postDelayed(next, 200) })
            .show()
        return true
    }

    private fun isDefaultAssistant(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= 29) {
                val rm: android.app.role.RoleManager? = getSystemService(android.app.role.RoleManager::class.java)
                rm != null && rm.isRoleHeld(android.app.role.RoleManager.ROLE_ASSISTANT)
            } else {
                val cur: String? = Settings.Secure.getString(contentResolver, "voice_interaction_service")
                cur != null && cur.startsWith(packageName)
            }
        } catch (_: Exception) { false }
    }

    private fun askAssistantRole() {
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val rm: android.app.role.RoleManager? = getSystemService(android.app.role.RoleManager::class.java)
                if (rm != null && rm.isRoleAvailable(android.app.role.RoleManager.ROLE_ASSISTANT)) {
                    if (!rm.isRoleHeld(android.app.role.RoleManager.ROLE_ASSISTANT)) {
                        startActivityForResult(rm.createRequestRoleIntent(android.app.role.RoleManager.ROLE_ASSISTANT), REQ_ROLE)
                    }
                    return
                }
            }
            startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS))
        } catch (e: Exception) {
            android.util.Log.w("LEO", "assistant role request failed", e)
            try { startActivity(Intent(Settings.ACTION_VOICE_INPUT_SETTINGS)) } catch (_: Exception) {}
        }
    }

    private fun phoneActionNative(name: String, argsJson: String, cb: Int) {
        Thread { resolveCb(cb, PhoneActions.run(applicationContext, name, argsJson)) }.start()
    }

    // ---------------------------------------------------------------- always-on voice service
    private fun startVoiceService(mode: String, lang: String, activate: Boolean) {
        if (!hasMic()) { requestMic(); return }
        try {
            val i: Intent = Intent(this, WakeWordService::class.java)
                .putExtra(WakeWordService.EXTRA_MODE, mode)
                .putExtra(WakeWordService.EXTRA_LANG, lang)
                .putExtra(WakeWordService.EXTRA_ACTIVATE, activate)
            ContextCompat.startForegroundService(this, i)
        } catch (e: Exception) {
            android.util.Log.e("LEO", "voice service start failed", e)
            js("window.__leoVoice && __leoVoice.state('error', 'Could not start background listening: ' + ${JSONObject.quote(e.message ?: "")})")
        }
    }

    private fun stopVoiceService() {
        try { startService(Intent(this, WakeWordService::class.java).setAction(WakeWordService.ACTION_STOP)) } catch (_: Exception) {}
    }

    /** Android may stop a background app's microphone service to save battery; ask once to be exempt. */
    private fun requestBatteryExemption() {
        try {
            val pm: android.os.PowerManager = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        } catch (e: Exception) { android.util.Log.w("LEO", "battery exemption dialog", e) }
    }

    // ---------------------------------------------------------------- screen sharing (MediaProjection)
    private fun startShare(cb: Int): Unit = runOnUiThread {
        if (ScreenShare.active) { resolveCb(cb, JSONObject().put("ok", true)); return@runOnUiThread }
        pendingShareCb = cb
        ScreenShare.onChange = { on ->
            ui.post {
                js("window.__leoScreen && __leoScreen($on)")
                if (pendingShareCb != 0) {
                    resolveCb(pendingShareCb, JSONObject().put("ok", on))
                    pendingShareCb = 0
                }
            }
        }
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(mgr.createScreenCaptureIntent(), REQ_PROJECTION)
    }

    private fun stopShare(): Unit = runOnUiThread {
        ScreenShare.stop()
        stopService(Intent(this, ScreenCaptureService::class.java))
    }

    private fun captureNative(delayMs: Int, cb: Int) {
        if (!ScreenShare.active) {
            resolveCb(cb, JSONObject().put("ok", false).put("error", "Screen sharing is off."))
            return
        }
        // LEO's own window would be in the picture, so for "look at the other app" LEO steps aside first.
        if (delayMs > 0) runOnUiThread { moveTaskToBack(true) }
        Thread {
            try { if (delayMs > 0) Thread.sleep(delayMs.toLong()) } catch (_: InterruptedException) {}
            var b64: String? = null
            for (i in 0 until 15) {
                b64 = try { ScreenShare.captureBase64() } catch (e: Exception) { android.util.Log.e("LEO", "capture", e); null }
                if (b64 != null) break
                try { Thread.sleep(100) } catch (_: InterruptedException) {}
            }
            val res = JSONObject()
            if (b64 != null) res.put("ok", true).put("image", b64).put("mime", "image/jpeg")
            else res.put("ok", false).put("error", "No screen frame available yet.")
            resolveCb(cb, res)
        }.start()
    }

    /** Blocking variant for JS: newest frame as base64 JPEG, or "" when sharing is off / no frame yet. */
    private fun captureNow(): String {
        if (!ScreenShare.active) return ""
        return try { ScreenShare.captureBase64() ?: "" } catch (e: Exception) { android.util.Log.e("LEO", "capture", e); "" }
    }

    // PC mode only: the page still uses this activity's recognizer there, so keep the barge-in switch.
    private fun applyListenMode(handsFree: Boolean, wake: Boolean, barge: Boolean): Unit = runOnUiThread {
        bargeIn = barge
        getSharedPreferences("leo_voice", Context.MODE_PRIVATE).edit().putBoolean("barge", barge).apply() // the background service reads this too
    }

    // ---------------------------------------------------------------- native voice output
    private fun ttsEnded(ok: Boolean) {
        ui.post { ttsSpeaking = false; resumeHeldListening() }
        js("window.__leoTTS && __leoTTS.done($ok)")
    }

    private val ttsListener: UtteranceProgressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) { ttsSpeaking = true }
        override fun onDone(utteranceId: String?) { ttsEnded(true) }
        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) { ttsEnded(false) }
        override fun onError(utteranceId: String?, errorCode: Int) { ttsEnded(false) }
        override fun onStop(utteranceId: String?, interrupted: Boolean) { ttsSpeaking = false }
    }

    private fun withTts(action: () -> Unit) {
        if (ttsReady) { action(); return }
        ttsWaiting = action
        if (tts == null) {
            tts = TextToSpeech(this) { status ->
                if (status == TextToSpeech.SUCCESS) {
                    ttsReady = true
                    tts?.setOnUtteranceProgressListener(ttsListener)
                    ttsWaiting?.invoke()
                } else {
                    js("window.__leoTTS && __leoTTS.done(false)")
                }
                ttsWaiting = null
            }
        }
    }

    private fun speak(text: String, langTag: String): Unit = runOnUiThread {
        withTts {
            val engine = tts
            if (engine != null) {
                val r = engine.setLanguage(Locale.forLanguageTag(langTag))
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                    js("window.__leoTTS && __leoTTS.unsupported('$langTag')")
                } else {
                    val r2 = engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "leo")
                    if (r2 != TextToSpeech.SUCCESS) {
                        // The engine refused: tell the page now, or it would wait for a "done" that never comes.
                        android.util.Log.w("LEO", "tts speak() returned $r2")
                        ttsEnded(false)
                    } else {
                        ttsSpeaking = true
                        if (!bargeIn) holdListening() // keep the mic from hearing LEO's own voice
                    }
                }
            }
        }
    }

    private fun stopSpeaking(): Unit = runOnUiThread {
        try { tts?.stop() } catch (_: Exception) {}
        ttsSpeaking = false
        resumeHeldListening()
    }

    private fun openExternal(url: String) {
        if (!(url.startsWith("https://") || url.startsWith("http://"))) return
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) { /* no app can open it */ }
    }

    private inner class Bridge {
        @JavascriptInterface fun mode(): String = this@MainActivity.mode
        @JavascriptInterface fun ttsSpeak(text: String, lang: String) = speak(text, lang)
        @JavascriptInterface fun ttsStop() = stopSpeaking()
        @JavascriptInterface fun openUrl(url: String) { runOnUiThread { openExternal(url) } }
        @JavascriptInterface fun notify(title: String, body: String) {
            Alarms.notify(applicationContext, (System.currentTimeMillis() % 1_000_000L).toInt(), title, body)
        }
        @JavascriptInterface fun syncReminders(json: String) { Alarms.sync(applicationContext, json) }
        @JavascriptInterface fun playYoutube(query: String, cb: Int) = playYoutubeNative(query, cb)
        @JavascriptInterface fun startScreenShare(cb: Int) = startShare(cb)
        @JavascriptInterface fun stopScreenShare() = stopShare()
        @JavascriptInterface fun screenActive(): Boolean = ScreenShare.active
        @JavascriptInterface fun captureScreen(delayMs: Int, cb: Int) = captureNative(delayMs, cb)
        @JavascriptInterface fun captureScreenNow(): String = captureNow()
        @JavascriptInterface fun hasMicPermission(): Boolean = hasMic()
        @JavascriptInterface fun requestMicPermission() { runOnUiThread { if (hasMic()) js("window.dispatchEvent(new Event('leo-mic-granted'))") else requestMic() } }
        @JavascriptInterface fun openAppSettings() { runOnUiThread { this@MainActivity.openAppSettings() } }
        @JavascriptInterface fun setListenMode(handsFree: Boolean, wake: Boolean, barge: Boolean) = applyListenMode(handsFree, wake, barge)
        @JavascriptInterface fun wakeServiceRunning(): Boolean = WakeState.running
        @JavascriptInterface fun voiceStart(mode: String, lang: String) { runOnUiThread { startVoiceService(mode, lang, false) } }
        @JavascriptInterface fun voiceActivate(lang: String) { runOnUiThread { startVoiceService(WakeWordService.MODE_ONCE, lang, true) } }
        @JavascriptInterface fun phoneAction(name: String, argsJson: String, cb: Int) = phoneActionNative(name, argsJson, cb)
        @JavascriptInterface fun runPhoneSetup(force: Boolean) = runPhoneSetupNative(force)
        @JavascriptInterface fun isDefaultAssistant(): Boolean = this@MainActivity.isDefaultAssistant()
        @JavascriptInterface fun openAssistantSettings() { runOnUiThread { askAssistantRole() } }
        @JavascriptInterface fun voiceHush() {
            try { startService(Intent(this@MainActivity, WakeWordService::class.java).setAction(WakeWordService.ACTION_HUSH)) } catch (_: Exception) {}
        }
        @JavascriptInterface fun voiceStop() { runOnUiThread { stopVoiceService() } }
        @JavascriptInterface fun voiceRunning(): Boolean = WakeState.running
        @JavascriptInterface fun requestBatteryExemption() { runOnUiThread { requestBatteryExemption() } }
        @JavascriptInterface fun hasContactsPermission(): Boolean = Contacts.hasPermission(this@MainActivity)
        @JavascriptInterface fun findContact(query: String, cb: Int) = findContactNative(query, cb)
        @JavascriptInterface fun sendWhatsapp(number: String, message: String, cb: Int) = sendWhatsappNative(number, message, cb)
        @JavascriptInterface fun startListening(lang: String) = this@MainActivity.startListening(lang)
        @JavascriptInterface fun stopListening() = this@MainActivity.stopListening(false)
        @JavascriptInterface fun cancelListening() = this@MainActivity.stopListening(true)
        @JavascriptInterface fun openSetup() { runOnUiThread { showSetup("Switch between on-phone LEO and your PC, or scan a new QR code.") } }
    }

    // ---------------------------------------------------------------- lifecycle
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            setupPanel.visibility == View.VISIBLE -> setupPanel.visibility = View.GONE
            webView.canGoBack() -> webView.goBack()
            else -> super.onBackPressed()
        }
    }

    override fun onPause() {
        super.onPause()
        paused = true
        AppState.resumed = false
        // The always-on voice lives in WakeWordService now, so this screen can pause normally.
        stopListening(true); stopSpeaking(); webView.onPause()
        js("window.dispatchEvent(new Event('leo-app-pause'))")
    }

    override fun onResume() {
        super.onResume()
        paused = false
        AppState.resumed = true
        VoiceHub.ui = { code: String -> js(code) }
        webView.onResume()
        js("window.dispatchEvent(new Event('leo-app-resume'))")
        AutoStart.tryStart(this, "app-visible") // Siri-style: if "always on" was enabled, bring the listener back whenever LEO is opened
        if (setupPrefs.getBoolean("pending", false)) ui.postDelayed({ runSetupStep(false) }, 700) // back from a settings screen: next setup step
    }

    override fun onDestroy() {
        muteBeep(false)
        WakeState.onStopped = null
        VoiceHub.ui = null
        recognizer?.destroy(); tts?.shutdown(); webView.destroy(); super.onDestroy()
    }

    companion object {
        private const val ASSET_HOST = "appassets.androidx.com"
        private const val REQ_PROJECTION = 4242
        private const val REQ_MIC = 1
        private const val REQ_CONTACTS = 7
        private const val REQ_SETUP = 8
        private const val REQ_ROLE = 9

        /** Gives LEO's web page the same SpeechRecognition API Chrome has, backed by Android's recognizer. */
        private const val SPEECH_POLYFILL = """
(function(){
  if (window.__leoNativeSR) return; window.__leoNativeSR = true;
  var cur = null;
  function SR(){ this.lang='en-US'; this.continuous=false; this.interimResults=false; this.maxAlternatives=1; }
  SR.prototype.start = function(){ cur = this; LeoNative.startListening(this.lang || 'en-US'); };
  SR.prototype.stop = function(){ LeoNative.stopListening(); };
  SR.prototype.abort = function(){ LeoNative.cancelListening(); };
  window.__leoSR = {
    result: function(text, final){
      if (!cur || !cur.onresult) return;
      var res = [{transcript: text, confidence: 1}]; res.isFinal = final;
      cur.onresult({resultIndex: 0, results: [res]});
    },
    error: function(code){ if (cur && cur.onerror) cur.onerror({error: code}); },
    status: function(kind){ window.dispatchEvent(new CustomEvent('leo-sr-status', {detail: kind})); },
    end: function(){ var c = cur; cur = null; if (c && c.onend) c.onend(); }
  };
  window.SpeechRecognition = SR; window.webkitSpeechRecognition = SR;
})();
"""

        /** Small "PC" chip (bottom-left) to change the saved PC address. */
        private const val CHANGE_PC_CHIP = """
(function(){
  if (document.getElementById('leoPcChip')) return;
  var b = document.createElement('button'); b.id = 'leoPcChip'; b.textContent = '\u2699';
  b.style.cssText = 'position:fixed;left:8px;bottom:84px;z-index:99999;opacity:.55;font-size:11px;padding:4px 9px;border-radius:999px;border:1px solid #38e2ff55;background:#0a1830;color:#8aa4c2';
  b.onclick = function(){ LeoNative.openSetup(); };
  document.body.appendChild(b);
})();
"""
    }
}
