package lk.leo.agent

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject

/**
 * LEO's on-device brain without any screen: a hidden WebView that loads web/brain.html (+ standalone.js), so the
 * background voice service reuses the exact same Groq/Gemini routing, memory, reminders and tools as the app UI.
 * It shares localStorage with the visible UI (same origin), so chat history and memories stay in sync.
 * All methods must be called on the main thread.
 */
class LeoBrain(private val ctx: Context) {
    private val main: Handler = Handler(Looper.getMainLooper())
    private var web: WebView? = null
    private var ready: Boolean = false
    private var seq: Int = 0
    private val waiting: HashMap<Int, (JSONObject) -> Unit> = HashMap()
    private val queued: ArrayList<Pair<Int, String>> = ArrayList()

    @SuppressLint("SetJavaScriptEnabled")
    fun start() {
        if (web != null) return
        val w = WebView(ctx.applicationContext)
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.settings.mediaPlaybackRequiresUserGesture = false
        w.addJavascriptInterface(Bridge(), "LeoNative")
        w.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                Assets.serve(ctx, request.url)
        }
        web = w
        w.loadUrl("https://${Assets.HOST}/web/brain.html")
    }

    /** Ask LEO something. [cb] is always called exactly once, on the main thread (also on timeout / failure). */
    fun ask(text: String, timeoutMs: Long, cb: (JSONObject) -> Unit) {
        if (web == null) start()
        val id: Int = ++seq
        waiting[id] = cb
        main.postDelayed({
            val f: ((JSONObject) -> Unit)? = waiting.remove(id)
            if (f != null) f(JSONObject().put("ok", false).put("reply", "").put("error", "timeout"))
        }, timeoutMs)
        if (ready) dispatch(id, text) else queued.add(Pair(id, text))
    }

    private fun dispatch(id: Int, text: String) {
        web?.evaluateJavascript("window.LeoBrain && LeoBrain.ask(${JSONObject.quote(text)}, $id)", null)
    }

    fun destroy() {
        for ((_, f) in waiting) f(JSONObject().put("ok", false).put("reply", "").put("error", "stopped"))
        waiting.clear()
        queued.clear()
        try { web?.destroy() } catch (_: Exception) {}
        web = null
        ready = false
    }

    private fun resolveCb(cb: Int, obj: JSONObject) {
        main.post { web?.evaluateJavascript("window.__leoCb && __leoCb.resolve($cb, ${JSONObject.quote(obj.toString())})", null) }
    }

    /** The subset of the app's native bridge that works without a visible screen. */
    inner class Bridge {
        @JavascriptInterface fun mode(): String = "standalone"

        @JavascriptInterface fun brainReady() {
            main.post {
                ready = true
                for ((id, t) in queued) dispatch(id, t)
                queued.clear()
            }
        }

        @JavascriptInterface fun brainReply(id: Int, json: String) {
            main.post {
                val f: ((JSONObject) -> Unit)? = waiting.remove(id)
                if (f != null) {
                    val o: JSONObject = try { JSONObject(json) } catch (_: Exception) { JSONObject().put("ok", false).put("reply", json) }
                    f(o)
                }
            }
        }

        @JavascriptInterface fun phoneAction(name: String, argsJson: String, cb: Int) {
            Thread { resolveCb(cb, PhoneActions.run(ctx.applicationContext, name, argsJson)) }.start()
        }

        @JavascriptInterface fun notify(title: String, body: String) { /* the service notification already shows replies */ }

        @JavascriptInterface fun syncReminders(json: String) { try { Alarms.sync(ctx.applicationContext, json) } catch (e: Exception) { android.util.Log.e("LEO", "sync reminders", e) } }

        @JavascriptInterface fun openUrl(url: String): Boolean {
            val how: String = Launch.startOrNotify(
                ctx.applicationContext,
                listOf(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url))),
                4205, "LEO opened a link", url
            )
            return how != "failed"
        }

        @JavascriptInterface fun playYoutube(query: String, cb: Int) {
            Thread { resolveCb(cb, YouTube.play(ctx.applicationContext, query)) }.start()
        }

        @JavascriptInterface fun findContact(query: String, cb: Int) {
            Thread { resolveCb(cb, Contacts.find(ctx.applicationContext, query)) }.start()
        }

        @JavascriptInterface fun sendWhatsapp(number: String, message: String, cb: Int) {
            Thread { resolveCb(cb, Contacts.sendWhatsApp(ctx.applicationContext, number, message)) }.start()
        }

        // --- screen: a running share can be read from here; starting one needs the visible app ---
        @JavascriptInterface fun screenActive(): Boolean = ScreenShare.active

        @JavascriptInterface fun startScreenShare(cb: Int) {
            resolveCb(cb, JSONObject().put("ok", ScreenShare.active).put("error", if (ScreenShare.active) "" else "Screen sharing is off. Open LEO and tap Share screen first."))
        }

        @JavascriptInterface fun stopScreenShare() {}

        @JavascriptInterface fun captureScreen(delayMs: Int, cb: Int) {
            Thread {
                val res = JSONObject()
                try {
                    if (!ScreenShare.active) {
                        res.put("ok", false).put("error", "Screen sharing is off.")
                    } else {
                        Thread.sleep(delayMs.coerceIn(0, 3000).toLong())
                        var b64: String? = null
                        for (i in 0 until 8) { b64 = ScreenShare.captureBase64(); if (b64 != null) break; Thread.sleep(250) }
                        if (b64 != null) res.put("ok", true).put("image", b64).put("mime", "image/jpeg") else res.put("ok", false).put("error", "No screen frame yet.")
                    }
                } catch (e: Exception) { res.put("ok", false).put("error", e.message ?: "capture failed") }
                resolveCb(cb, res)
            }.start()
        }
    }
}
