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
import android.os.Looper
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
import org.json.JSONObject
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
                    runOnUiThread { request.grant(request.resources) }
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
    private fun js(code: String) = ui.post { webView.evaluateJavascript(code, null) }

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
        muteBeep(false)
        js("window.__leoSR && __leoSR.end()")
    }

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {}
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partial: Bundle?) {
            val t = partial?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: return
            if (t.isNotBlank()) js("__leoSR.result(${JSONObject.quote(t)}, false)")
        }

        override fun onResults(results: Bundle?) {
            val t = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            if (!t.isNullOrBlank()) js("__leoSR.result(${JSONObject.quote(t)}, true)")
            finishListening()
        }

        override fun onError(error: Int) {
            val code = when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "no-speech"
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "not-allowed"
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "network"
                SpeechRecognizer.ERROR_AUDIO -> "audio-capture"
                else -> "aborted" // busy, client, server: the page just restarts listening
            }
            if (code != "no-speech" && code != "aborted") js("__leoSR.error('$code')")
            finishListening()
        }
    }

    private fun startListening(lang: String) = runOnUiThread {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            js("__leoSR.error('not-allowed')"); finishListening(); return@runOnUiThread
        }
        if (!SpeechRecognizer.isRecognitionAvailable(this)) {
            js("__leoSR.error('service-not-allowed')"); finishListening(); return@runOnUiThread
        }
        recognizer?.destroy()
        recognizer = SpeechRecognizer.createSpeechRecognizer(this).also { it.setRecognitionListener(listener) }
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
            putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, packageName)
        }
        muteBeep(true)
        recognizer?.startListening(i)
    }

    private fun stopListening(cancel: Boolean) = runOnUiThread {
        try { if (cancel) recognizer?.cancel() else recognizer?.stopListening() } catch (_: Exception) {}
        muteBeep(false)
        if (cancel) js("window.__leoSR && __leoSR.end()")
    }

    // ---------------------------------------------------------------- native voice output
    private val ttsListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {}
        override fun onDone(utteranceId: String?) { js("window.__leoTTS && __leoTTS.done(true)") }
        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) { js("window.__leoTTS && __leoTTS.done(false)") }
        override fun onError(utteranceId: String?, errorCode: Int) { js("window.__leoTTS && __leoTTS.done(false)") }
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

    private fun speak(text: String, langTag: String) = runOnUiThread {
        withTts {
            val engine = tts
            if (engine != null) {
                val r = engine.setLanguage(Locale.forLanguageTag(langTag))
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                    js("window.__leoTTS && __leoTTS.unsupported('$langTag')")
                } else {
                    engine.speak(text, TextToSpeech.QUEUE_FLUSH, null, "leo")
                }
            }
        }
    }

    private fun stopSpeaking() = runOnUiThread { try { tts?.stop() } catch (_: Exception) {} }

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

    override fun onPause() { super.onPause(); stopListening(true); stopSpeaking(); webView.onPause() }
    override fun onResume() { super.onResume(); webView.onResume() }
    override fun onDestroy() { muteBeep(false); recognizer?.destroy(); tts?.shutdown(); webView.destroy(); super.onDestroy() }

    companion object {
        private const val ASSET_HOST = "appassets.androidx.com"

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
