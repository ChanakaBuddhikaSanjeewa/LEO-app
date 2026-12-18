package lk.leo.agent

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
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
    private var wakeMode = false                  // "Leo" wake word on -> foreground service keeps the mic alive
    private var holdLang: String? = null          // a listen request parked until LEO stops talking
    private var lastPartial = ""                  // newest partial transcript of the current cycle
    private var pendingWebPerm: PermissionRequest? = null

    /** Serves the bundled UI for https://appassets.androidx.com/... straight from the APK's assets. */
    private fun serveAsset(uri: Uri): WebResourceResponse? {
        if (uri.host != ASSET_HOST) return null
        var p = (uri.path ?: "").trimStart('/')
        if (p.isEmpty()) p = "index.html"
        val ext = p.substringAfterLast('.', "").lowercase()
        val mime = when (ext) {
            "html" -> "text/html"
            "js" -> "text/javascript"
            "css" -> "text/css"
            "json", "webmanifest" -> "application/json"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "svg" -> "image/svg+xml"
            "ico" -> "image/x-icon"
            "mp4" -> "video/mp4"
            else -> "application/octet-stream"
        }
        val textual = mime.startsWith("text/") || mime == "application/json"
        val headers = mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-cache")
        return try {
            WebResourceResponse(mime, if (textual) "utf-8" else null, 200, "OK", headers, assets.open(p))
        } catch (e: Exception) {
            android.util.Log.e("LEO", "asset not found: $p", e)
            WebResourceResponse("text/plain", "utf-8", 404, "Not Found", headers, java.io.ByteArrayInputStream("not found: $p".toByteArray()))
        }
    }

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

        val wanted = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (android.os.Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)

        WakeState.onStopped = {
            ui.post {
                wakeMode = false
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
        if (paused && !wakeMode) {
            js("window.__leoSR && __leoSR.status('paused')"); finishListening(); return@runOnUiThread
        }
        // LEO is talking and barge-in is off: wait (without telling the page) until the voice ends, so
        // the recognizer never hears LEO's own speech. resumeHeldListening() restarts it.
        if (ttsSpeaking && !bargeIn) { holdLang = lang; return@runOnUiThread }
        lastPartial = ""
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).also { it.setRecognitionListener(listener) }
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

    // ---------------------------------------------------------------- YouTube: find the top video and play it
    private fun fetchYoutubeHtml(host: String, q: String): String {
        val url = URL("https://$host/results?search_query=" + URLEncoder.encode(q, "UTF-8") + "&sp=EgIQAQ%3D%3D") // videos only
        val c = url.openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 8000
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
        c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        c.setRequestProperty("Cookie", "CONSENT=YES+1; SOCS=CAI")
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    private fun jsonUnescape(raw: String): String =
        try { JSONObject("{\"t\":\"$raw\"}").optString("t", raw) } catch (_: Exception) { raw }

    /** Returns (videoId, title) of the first real video result, or null. */
    private fun findYoutubeVideo(q: String): Pair<String, String>? {
        for (host in listOf("www.youtube.com", "m.youtube.com")) {
            val html = try { fetchYoutubeHtml(host, q) } catch (e: Exception) {
                android.util.Log.w("LEO", "youtube lookup on $host failed", e); continue
            }
            // 1) normal result card; 2) any watch link / watch endpoint in the page (layout changes happen)
            val vid = Regex("\"videoRenderer\":\\{\"videoId\":\"([A-Za-z0-9_-]{11})\"").find(html)?.groupValues?.get(1)
                ?: Regex("\"watchEndpoint\":\\{\"videoId\":\"([A-Za-z0-9_-]{11})\"").find(html)?.groupValues?.get(1)
                ?: Regex("/watch\\?v=([A-Za-z0-9_-]{11})").find(html)?.groupValues?.get(1)
                ?: continue
            val title = try {
                val raw = Regex("\"videoId\":\"" + vid + "\".{0,2500}?\"title\":\\{\"runs\":\\[\\{\"text\":\"(.*?)\"\\}").find(html)?.groupValues?.get(1) ?: ""
                jsonUnescape(raw)
            } catch (e: Exception) { "" }
            return Pair(vid, title)
        }
        return null
    }

    private fun youtubeIntentFor(vid: String): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse("vnd.youtube:$vid")).setPackage("com.google.android.youtube").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    private fun launchYoutube(vid: String): Boolean {
        try { startActivity(youtubeIntentFor(vid)); return true } catch (_: Exception) {}
        return try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$vid")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Exception) { false }
    }

    private fun launchYoutubeSearch(q: String): Boolean {
        try {
            startActivity(Intent(Intent.ACTION_SEARCH).setPackage("com.google.android.youtube").putExtra("query", q).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return true
        } catch (_: Exception) {}
        return try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=" + URLEncoder.encode(q, "UTF-8"))).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: Exception) { false }
    }

    /**
     * Android 10+ silently ignores startActivity() from an app that is in the background (e.g. LEO answering
     * the wake word while another app is open). A notification the user taps is allowed, so post one instead.
     */
    private fun notifyTapToPlay(vid: String, title: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(android.app.NotificationChannel("leo_play", "LEO video", android.app.NotificationManager.IMPORTANCE_HIGH))
        }
        val pi = android.app.PendingIntent.getActivity(
            this, 3, youtubeIntentFor(vid), android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
        )
        val n = androidx.core.app.NotificationCompat.Builder(this, "leo_play")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("LEO found your video")
            .setContentText(if (title.isNotBlank()) "Tap to play: $title" else "Tap to play it on YouTube")
            .setContentIntent(pi).setAutoCancel(true)
            .setPriority(androidx.core.app.NotificationCompat.PRIORITY_HIGH)
            .build()
        nm.notify(4203, n)
    }

    private fun playYoutubeNative(query: String, cb: Int) {
        Thread {
            val res = JSONObject()
            try {
                val found = try { findYoutubeVideo(query) } catch (e: Exception) { android.util.Log.w("LEO", "youtube lookup failed", e); null }
                val background = paused && Build.VERSION.SDK_INT >= 29
                if (found != null && background) {
                    notifyTapToPlay(found.first, found.second)
                    res.put("ok", true).put("mode", "notification").put("video_id", found.first).put("title", found.second)
                        .put("note", "LEO is in the background, so Android needs one tap: a notification to play the video was posted.")
                } else if (found != null) {
                    val ok = launchYoutube(found.first)
                    res.put("ok", ok).put("mode", "video").put("video_id", found.first).put("title", found.second)
                } else if (background) {
                    res.put("ok", false).put("error", "LEO is in the background and Android blocks opening YouTube from there. Open LEO and ask again.")
                } else {
                    res.put("ok", launchYoutubeSearch(query)).put("mode", "search")
                        .put("note", "Could not pick a video automatically; opened YouTube search results instead.")
                }
            } catch (e: Exception) {
                res.put("ok", false).put("error", e.message ?: "YouTube error")
            }
            resolveCb(cb, res)
        }.start()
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

    // ---------------------------------------------------------------- wake word ("Leo") foreground service
    private fun applyListenMode(handsFree: Boolean, wake: Boolean, barge: Boolean): Unit = runOnUiThread {
        bargeIn = barge
        val want = handsFree && wake
        if (want == wakeMode) return@runOnUiThread
        if (want) {
            if (!hasMic()) return@runOnUiThread // the page asks for the permission first
            try {
                ContextCompat.startForegroundService(this, Intent(this, WakeWordService::class.java))
                wakeMode = true
            } catch (e: Exception) {
                android.util.Log.e("LEO", "wake service start failed", e)
                wakeMode = false
                js("window.__leoSR && __leoSR.status('wake-service-failed')")
            }
        } else {
            wakeMode = false
            stopService(Intent(this, WakeWordService::class.java))
        }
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
        // With the wake word on, LEO keeps listening (and the page keeps running) behind other apps.
        if (!wakeMode) { stopListening(true); stopSpeaking(); webView.onPause() }
        js("window.dispatchEvent(new Event('leo-app-pause'))")
    }

    override fun onResume() {
        super.onResume()
        paused = false
        webView.onResume()
        js("window.dispatchEvent(new Event('leo-app-resume'))")
    }

    override fun onDestroy() {
        muteBeep(false)
        WakeState.onStopped = null
        if (wakeMode) { wakeMode = false; stopService(Intent(this, WakeWordService::class.java)) }
        recognizer?.destroy(); tts?.shutdown(); webView.destroy(); super.onDestroy()
    }

    companion object {
        private const val ASSET_HOST = "appassets.androidx.com"
        private const val REQ_PROJECTION = 4242
        private const val REQ_MIC = 1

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
