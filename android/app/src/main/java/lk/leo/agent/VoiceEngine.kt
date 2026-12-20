package lk.leo.agent

import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONObject
import java.util.Locale

/** Hands-free speech loop that lives in [WakeWordService]: wake word -> chime -> command -> LEO brain -> spoken reply. */
object VoiceHub {
    /** Set by the visible app so it can mirror what the background service hears and says. */
    @Volatile var ui: ((String) -> Unit)? = null

    fun toUi(js: String) { ui?.invoke(js) }
}

class VoiceEngine(private val ctx: Context, private val brain: LeoBrain, private val host: Host) {

    interface Host {
        /** state: standby | active | thinking | speaking | error */
        fun onStatus(state: String, detail: String)
        fun onReply(text: String)
        fun onFatal(reason: String)
        /** The conversation window closed (only interesting for one-shot sessions). */
        fun onWindowExpired()
    }

    private enum class Phase { IDLE, LISTENING, THINKING, SPEAKING }

    private val main: Handler = Handler(Looper.getMainLooper())
    private val audio: AudioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private var recognizer: SpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var ttsReady: Boolean = false
    private var phase: Phase = Phase.IDLE
    private var running: Boolean = false

    private var wakeRequired: Boolean = true
    private var prefLang: String = "si-LK"
    private var activeUntil: Long = 0L

    private var cycle: Int = 0
    private var token: Int = 0           // bumped on every new listen cycle: stale callbacks / timers are ignored
    private var errorStreak: Int = 0
    private var lastPartial: String = ""
    private var siMissing: Boolean = false
    private var beepMuted: Boolean = false
    private var focusReq: AudioFocusRequest? = null
    private var utt: Int = 0
    private var lastStatus: String = ""

    // barge-in
    private var bargeMode: Boolean = false
    private var bargeCycle: Int = 0
    private var bargeFails: Int = 0
    private var speakStartedAt: Long = 0L
    private var spokenWords: Set<String> = emptySet()
    private var spokenRaw: String = ""

    // ------------------------------------------------------------------ control
    fun configure(wake: Boolean, lang: String) {
        wakeRequired = wake
        prefLang = if (lang.startsWith("en")) "en-US" else "si-LK"
        if (!wake) activeUntil = Long.MAX_VALUE
        else if (activeUntil == Long.MAX_VALUE) activeUntil = 0L
    }

    fun start() {
        if (running) return
        running = true
        if (!SpeechRecognizer.isRecognitionAvailable(ctx)) {
            host.onFatal("No speech recognizer on this phone. Install / enable the Google app (Speech Recognition & Synthesis).")
            return
        }
        ensureTts(null)
        setStatus(if (isActive()) "active" else "standby", "")
        schedule(300)
    }

    fun stop() {
        running = false
        bargeMode = false
        token++
        main.removeCallbacksAndMessages(null)
        destroyRecognizer()
        try { tts?.stop(); tts?.shutdown() } catch (_: Exception) {}
        tts = null
        ttsReady = false
        abandonFocus()
        muteBeep(false)
        phase = Phase.IDLE
    }

    /** Behave as if the user just said "Leo": chime, then listen for a command. */
    fun activateNow() {
        if (!running) return
        activeUntil = if (wakeRequired) System.currentTimeMillis() + ACTIVE_MS else Long.MAX_VALUE
        if (phase == Phase.THINKING || phase == Phase.SPEAKING) return
        chime()
        setStatus("active", "")
        restartListening(450)
    }

    /** Immediately silence LEO (notification "Hush", tap in the app, or a barge-in) and go back to listening. */
    fun stopSpeaking() {
        if (phase != Phase.SPEAKING) return
        utt++
        try { tts?.stop() } catch (_: Exception) {}
        afterSpeech()
    }

    private fun isActive(): Boolean = !wakeRequired || System.currentTimeMillis() < activeUntil
    private fun inCall(): Boolean {
        val m: Int = audio.mode
        return m == AudioManager.MODE_IN_CALL || m == AudioManager.MODE_IN_COMMUNICATION || m == AudioManager.MODE_RINGTONE
    }

    private fun setStatus(state: String, detail: String) {
        val key: String = "$state|$detail"
        if (key == lastStatus) return
        lastStatus = key
        host.onStatus(state, detail)
        VoiceHub.toUi("window.__leoVoice && __leoVoice.state(${JSONObject.quote(state)}, ${JSONObject.quote(detail)})")
    }

    // ------------------------------------------------------------------ listening
    private fun schedule(delayMs: Long) {
        main.postDelayed({ if (running) listen() }, delayMs) // listen() ignores the call while thinking / speaking / already listening
    }

    private fun restartListening(delayMs: Long) {
        token++
        destroyRecognizer()
        phase = Phase.IDLE
        schedule(delayMs)
    }

    private fun destroyRecognizer() {
        try { recognizer?.cancel() } catch (_: Exception) {}
        try { recognizer?.destroy() } catch (_: Exception) {}
        recognizer = null
    }

    private fun listen() {
        if (!running) return
        if (phase == Phase.THINKING || phase == Phase.SPEAKING || phase == Phase.LISTENING) return
        if (!isActive() && lastStatus.startsWith("active")) {
            setStatus("standby", "")
            host.onWindowExpired()
        }
        if (inCall()) { schedule(3000); return }

        val active: Boolean = isActive()
        cycle++
        // Waiting for the wake word: English hears "Leo" best; every 4th round also try Sinhala ("ලියෝ").
        val lang: String = when {
            active -> if (prefLang == "si-LK" && siMissing) "en-US" else prefLang
            prefLang == "si-LK" && !siMissing && cycle % 4 == 0 -> "si-LK"
            else -> "en-US"
        }
        val my: Int = ++token
        destroyRecognizer()
        lastPartial = ""
        bargeMode = false
        val r: SpeechRecognizer = Speech.create(ctx)
        r.setRecognitionListener(makeListener(my, lang))
        recognizer = r
        val i: Intent = recognizerIntent(lang)
        phase = Phase.LISTENING
        setStatus(if (active) "active" else "standby", "")
        muteBeep(true)
        try {
            r.startListening(i)
        } catch (e: Exception) {
            android.util.Log.e("LEO", "startListening failed", e)
            phase = Phase.IDLE
            errorStreak++
            schedule(backoff())
            return
        }
        armWatchdog(my, 20000L)
    }

    private fun recognizerIntent(lang: String): Intent {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        i.putExtra(RecognizerIntent.EXTRA_LANGUAGE, lang)
        i.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        i.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        i.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
        i.putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
        return i
    }

    // ------------------------------------------------------------------ barge-in (talk over LEO)
    /**
     * While LEO speaks, a second recognizer keeps listening. The moment the user says something that is NOT just LEO's own
     * voice coming back through the mic ("stop", "ඇති", "නවත්තන්න", "Leo", or any real sentence), the speech is cut off with
     * tts.stop() and the SAME recognizer carries on listening, so no words are lost.
     */
    private fun startBarge() {
        if (!running || phase != Phase.SPEAKING || bargeFails >= 6 || !bargeAllowed()) return
        bargeCycle++
        // English hears "stop"/"Leo" best; every other round try Sinhala so "ඇති"/"නවත්තන්න" work too.
        val lang: String = if (!siMissing && prefLang == "si-LK" && bargeCycle % 2 == 0) "si-LK" else "en-US"
        val my: Int = ++token
        destroyRecognizer()
        lastPartial = ""
        bargeMode = true
        val r: SpeechRecognizer = Speech.create(ctx)
        r.setRecognitionListener(makeListener(my, lang))
        recognizer = r
        muteBeep(true)
        try {
            r.startListening(recognizerIntent(lang))
        } catch (e: Exception) {
            android.util.Log.w("LEO", "barge listener failed", e)
            bargeMode = false
            bargeFails++
            muteBeep(false)
        }
    }

    private fun bargeAllowed(): Boolean =
        ctx.getSharedPreferences("leo_voice", Context.MODE_PRIVATE).getBoolean("barge", true)

    private fun restartBargeSoon() {
        if (phase != Phase.SPEAKING) return
        bargeFails++
        val my: Int = token
        main.postDelayed({ if (running && phase == Phase.SPEAKING && my == token) startBarge() }, 250L)
    }

    private fun normWord(w: String): String = w.lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    /** true when what the mic heard is mostly LEO's own reply (speaker -> mic echo). */
    private fun looksLikeEcho(words: List<String>): Boolean {
        if (words.isEmpty() || spokenWords.isEmpty()) return false
        var hit = 0
        for (w in words) if (spokenWords.contains(w)) hit++
        return hit * 100 >= words.size * 60
    }

    private fun isBargeTrigger(heard: String): Boolean {
        val t: String = heard.trim()
        if (t.isEmpty()) return false
        if (System.currentTimeMillis() - speakStartedAt < 450L) return false // the first instant is pure echo
        val words: List<String> = t.split(Regex("\\s+")).map { normWord(it) }.filter { it.isNotEmpty() }
        if (words.isEmpty()) return false
        // "stop" / "ඇති" / "නවත්තන්න" ... a short command is always meant for LEO
        if (words.size <= 3 && STOP_RE.containsMatchIn(t.lowercase(Locale.ROOT))) return true
        // "Leo ..." (unless LEO itself just said its own name)
        if (WAKE_RE.containsMatchIn(t) && !WAKE_RE.containsMatchIn(spokenRaw)) return true
        // anything else counts only if it is not an echo of the reply and is more than a stray word
        return words.size >= 3 && !looksLikeEcho(words)
    }

    /** Cut LEO off right now and keep listening with the recognizer that is already running. */
    private fun interruptSpeech(my: Int, heard: String) {
        if (phase != Phase.SPEAKING) return
        utt++ // late onDone / onStop callbacks of the cut-off sentence are ignored
        try { tts?.stop() } catch (_: Exception) {}
        abandonFocus()
        bargeMode = false
        phase = Phase.LISTENING
        errorStreak = 0
        bargeFails = 0
        if (wakeRequired) activeUntil = System.currentTimeMillis() + ACTIVE_MS
        setStatus("active", "")
        lastPartial = heard
        armWatchdog(my, 15000L)
        VoiceHub.toUi("window.__leoVoice && __leoVoice.heard(${JSONObject.quote(heard)}, false)")
    }

    /** A recognizer that stops calling back (it happens) must not freeze the loop. */
    private fun armWatchdog(my: Int, ms: Long) {
        main.postDelayed({
            if (running && my == token && phase == Phase.LISTENING) {
                android.util.Log.w("LEO", "recognizer watchdog fired")
                restartListening(300)
            }
        }, ms)
    }

    private fun backoff(): Long = minOf(10000L, 500L * (1 shl minOf(errorStreak, 5)))

    private fun makeListener(my: Int, lang: String): RecognitionListener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) {
            if (my != token) return
            // the recognizer's own start "ding" has played by now: let notification sounds through again
            main.postDelayed({ muteBeep(false) }, 450)
        }
        override fun onBeginningOfSpeech() { if (my == token) armWatchdog(my, 25000L) }
        override fun onRmsChanged(rmsdB: Float) {}
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() {}
        override fun onEvent(eventType: Int, params: Bundle?) {}

        override fun onPartialResults(partialResults: Bundle?) {
            if (my != token) return
            val t: String = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: return
            if (bargeMode) {
                if (phase == Phase.SPEAKING && isBargeTrigger(t)) interruptSpeech(my, t)
                return
            }
            if (t.isNotBlank()) {
                lastPartial = t
                errorStreak = 0
                armWatchdog(my, 15000L)
                VoiceHub.toUi("window.__leoVoice && __leoVoice.heard(${JSONObject.quote(t)}, false)")
            }
        }

        override fun onResults(results: Bundle?) {
            if (my != token) return
            val t: String? = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()
            val text: String = if (!t.isNullOrBlank()) t else lastPartial
            if (bargeMode) { // nothing interrupted LEO while it spoke (silence or only its own echo)
                muteBeep(false)
                if (phase == Phase.SPEAKING && isBargeTrigger(text)) { interruptSpeech(my, text); bargeMode = false; phase = Phase.IDLE; errorStreak = 0; handleHeard(text) }
                else restartBargeSoon()
                return
            }
            finishCycle()
            errorStreak = 0
            handleHeard(text)
        }

        override fun onError(error: Int) {
            if (my != token) return
            android.util.Log.d("LEO", "speech error $error lang=$lang partial='$lastPartial' barge=$bargeMode")
            if (bargeMode) {
                muteBeep(false)
                if (error == 12 || error == 13) { if (lang == "si-LK") siMissing = true }
                if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) return
                restartBargeSoon()
                return
            }
            val partial: String = lastPartial
            finishCycle()
            when (error) {
                SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> {
                    // "No match" after partial words means the words WERE heard: use them.
                    if (partial.isNotBlank()) { errorStreak = 0; handleHeard(partial) } else { errorStreak = 0; schedule(120) }
                }
                SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> host.onFatal("Microphone permission is off. Open LEO and allow the microphone.")
                SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> { destroyRecognizer(); schedule(1000) }
                SpeechRecognizer.ERROR_CLIENT -> { destroyRecognizer(); schedule(500) }
                12, 13 -> { // ERROR_LANGUAGE_NOT_SUPPORTED / UNAVAILABLE
                    if (lang == "si-LK") { siMissing = true; setStatus("error", "Sinhala speech recognition isn't available on this phone: using English.") }
                    schedule(300)
                }
                SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT, SpeechRecognizer.ERROR_SERVER -> {
                    errorStreak++
                    setStatus("error", "Speech service unreachable (check internet)")
                    schedule(backoff())
                }
                else -> {
                    errorStreak++
                    if (errorStreak >= 4) setStatus("error", "Microphone problem (code $error)")
                    schedule(backoff())
                }
            }
        }
    }

    private fun finishCycle() {
        muteBeep(false)
        if (phase == Phase.LISTENING) phase = Phase.IDLE
    }

    // ------------------------------------------------------------------ understanding
    private fun handleHeard(raw: String) {
        val text: String = raw.trim()
        if (text.isEmpty()) { schedule(120); return }
        VoiceHub.toUi("window.__leoVoice && __leoVoice.heard(${JSONObject.quote(text)}, true)")
        val woke: Boolean = WAKE_RE.containsMatchIn(text)
        var cmd: String = text
        if (wakeRequired && !isActive()) {
            if (!woke) { schedule(100); return } // not addressed to LEO
            cmd = stripWake(text)
            activeUntil = System.currentTimeMillis() + ACTIVE_MS
            chime()
            if (cmd.length < 2) { setStatus("active", ""); schedule(450); return } // just "Leo": now listen for the command
        } else if (woke) {
            cmd = stripWake(text)
            if (cmd.length < 2) { chime(); schedule(450); return }
        }
        if (END_RE.matches(cmd.trim().lowercase(Locale.ROOT))) {
            activeUntil = 0L
            setStatus("standby", "")
            host.onWindowExpired()
            schedule(300)
            return
        }
        think(cmd)
    }

    private fun stripWake(t: String): String =
        t.replace(WAKE_RE, " ").replace(Regex("^[\\s,.!?:;-]+|[\\s,.!?:;-]+$"), "").trim()

    private fun think(cmd: String) {
        phase = Phase.THINKING
        setStatus("thinking", cmd)
        VoiceHub.toUi("window.__leoVoice && __leoVoice.turn('user', ${JSONObject.quote(cmd)})")
        brain.ask(cmd, 90000L) { res: JSONObject ->
            if (!running) return@ask
            val raw: String = res.optString("reply", "").trim()
            val err: String = res.optString("error", "")
            val ok: Boolean = res.optBoolean("ok", true)
            val looksLikeError: Boolean = raw.startsWith("API Error") || raw.startsWith("Error:") || raw.contains("[Groq") || raw.contains("[Gemini")
            val shown: String
            val spoken: String
            if (res.optBoolean("needs_api_key", false)) {
                shown = "Please open LEO and add your API key first."
                spoken = shown
            } else if (!ok || raw.isEmpty() || looksLikeError) {
                // Errors are only SHOWN (notification / app), never read aloud: LEO says one short friendly sentence.
                val soft: String = res.optString("spoken", "").trim()
                spoken = when {
                    soft.isNotEmpty() -> soft
                    err == "timeout" -> "Sorry, that took too long. Please try again."
                    else -> "Sorry, I'm having a little trouble right now. Please try again in a moment."
                }
                shown = if (raw.isNotEmpty()) raw else spoken
            } else {
                shown = raw
                spoken = raw
            }
            VoiceHub.toUi("window.__leoVoice && __leoVoice.turn('assistant', ${JSONObject.quote(shown)})")
            host.onReply(if (shown.length > 300 && spoken != shown) spoken else shown)
            speak(spoken)
        }
    }

    // ------------------------------------------------------------------ speaking
    private fun cleanForSpeech(t: String): String {
        var s: String = t
        s = s.replace(Regex("```[\\s\\S]*?```"), " code omitted. ")
        s = s.replace(Regex("`([^`]*)`"), "$1")
        s = s.replace(Regex("https?://\\S+"), " link ")
        s = s.replace(Regex("[*_#>~|]+"), " ")
        s = s.replace(Regex("\\s+"), " ").trim()
        return if (s.length > 700) s.substring(0, 700).substringBeforeLast(' ') + "." else s
    }

    private fun ensureTts(then: ((TextToSpeech) -> Unit)?) {
        val cur: TextToSpeech? = tts
        if (cur != null && ttsReady) { then?.invoke(cur); return }
        if (cur == null) {
            var created: TextToSpeech? = null
            created = TextToSpeech(ctx, TextToSpeech.OnInitListener { status: Int ->
                main.post {
                    val e: TextToSpeech? = created
                    if (status == TextToSpeech.SUCCESS && e != null && running) {
                        e.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                        e.setOnUtteranceProgressListener(ttsListener)
                        ttsReady = true
                        pendingTts?.invoke(e)
                    } else if (status != TextToSpeech.SUCCESS) {
                        ttsReady = false
                        tts = null // so the next reply creates a fresh engine
                        try { e?.shutdown() } catch (_: Exception) {}
                        setStatus("error", "Text-to-speech engine failed to start")
                        pendingTts?.let { _ -> afterSpeech() }
                    }
                    pendingTts = null
                }
            })
            tts = created
        }
        pendingTts = then
    }

    private var pendingTts: ((TextToSpeech) -> Unit)? = null

    private val ttsListener: UtteranceProgressListener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {
            main.post {
                if (utteranceId == "leo-$utt" && phase == Phase.SPEAKING) {
                    speakStartedAt = System.currentTimeMillis()
                    bargeFails = 0
                    main.postDelayed({ if (running && phase == Phase.SPEAKING && utteranceId == "leo-$utt") startBarge() }, 500L)
                }
            }
        }
        override fun onDone(utteranceId: String?) { main.post { if (utteranceId == "leo-$utt") afterSpeech() } }
        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) { main.post { if (utteranceId == "leo-$utt") afterSpeech() } }
        override fun onError(utteranceId: String?, errorCode: Int) { main.post { if (utteranceId == "leo-$utt") afterSpeech() } }
    }

    private fun speak(reply: String) {
        val clean: String = cleanForSpeech(reply)
        if (clean.isEmpty()) { phase = Phase.SPEAKING; afterSpeech(); return }
        phase = Phase.SPEAKING
        setStatus("speaking", reply)
        spokenRaw = clean
        spokenWords = clean.split(Regex("\\s+")).map { normWord(it) }.filter { it.isNotEmpty() }.toSet()
        speakStartedAt = System.currentTimeMillis()
        val id: Int = ++utt
        // watchdog: a TTS engine that never reports "done" must not leave LEO stuck "speaking"
        main.postDelayed({ if (running && phase == Phase.SPEAKING && id == utt) { android.util.Log.w("LEO", "tts watchdog"); try { tts?.stop() } catch (_: Exception) {}; afterSpeech() } }, 15000L + clean.length * 110L)
        ensureTts { e: TextToSpeech ->
            val sinhala: Boolean = SINHALA.containsMatchIn(clean)
            val loc: Locale = if (sinhala) Locale("si", "LK") else Locale.US
            val lr: Int = e.setLanguage(loc)
            if (lr == TextToSpeech.LANG_MISSING_DATA || lr == TextToSpeech.LANG_NOT_SUPPORTED) {
                // Reading Sinhala with an English voice would be gibberish: show the text in the notification instead.
                setStatus("error", "This phone has no ${if (sinhala) "Sinhala" else "English"} voice installed")
                afterSpeech()
            } else {
                requestFocus()
                val r: Int = e.speak(clean, TextToSpeech.QUEUE_FLUSH, null, "leo-$id")
                if (r != TextToSpeech.SUCCESS) afterSpeech()
            }
        }
    }

    private fun afterSpeech() {
        if (phase != Phase.SPEAKING) return
        abandonFocus()
        bargeMode = false
        destroyRecognizer()
        muteBeep(false)
        phase = Phase.IDLE
        // keep the conversation window open so follow-ups need no wake word
        if (wakeRequired) activeUntil = System.currentTimeMillis() + ACTIVE_MS
        setStatus("active", "")
        token++
        schedule(700) // let LEO's last syllables die out so the mic never hears them
    }

    // ------------------------------------------------------------------ audio helpers
    private fun chime() {
        try {
            val g = ToneGenerator(AudioManager.STREAM_MUSIC, 80)
            g.startTone(ToneGenerator.TONE_PROP_ACK, 180)
            main.postDelayed({ try { g.release() } catch (_: Exception) {} }, 500)
        } catch (e: Exception) { android.util.Log.w("LEO", "chime failed", e) }
    }

    private fun muteBeep(on: Boolean) {
        if (on == beepMuted) return
        beepMuted = on
        val dir: Int = if (on) AudioManager.ADJUST_MUTE else AudioManager.ADJUST_UNMUTE
        for (st in intArrayOf(AudioManager.STREAM_SYSTEM, AudioManager.STREAM_NOTIFICATION)) {
            try { audio.adjustStreamVolume(st, dir, 0) } catch (_: Exception) {}
        }
    }

    @Suppress("DEPRECATION")
    private fun requestFocus() {
        try {
            if (Build.VERSION.SDK_INT >= 26) {
                val r: AudioFocusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    .build()
                focusReq = r
                audio.requestAudioFocus(r)
            } else {
                audio.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            }
        } catch (_: Exception) {}
    }

    @Suppress("DEPRECATION")
    private fun abandonFocus() {
        try {
            if (Build.VERSION.SDK_INT >= 26) { focusReq?.let { audio.abandonAudioFocusRequest(it) }; focusReq = null }
            else audio.abandonAudioFocus(null)
        } catch (_: Exception) {}
    }

    companion object {
        private const val ACTIVE_MS: Long = 45_000L
        private val SINHALA: Regex = Regex("[\\u0D80-\\u0DFF]")
        // "leo" and the ways recognizers mis-hear it (English accent, Sinhala accent, Sinhala script)
        private val WAKE_RE: Regex = Regex("(?:\\b(?:hey|hi|ok|okay)[\\s,]+)?\\b(?:leo|leon|lio|lyo|leyo|liyo|lee[\\s-]?o)\\b|ලියෝ|ලීයෝ|ලියො|ලියෝන්|ලියෝව", RegexOption.IGNORE_CASE)
        private val END_RE: Regex = Regex("(?:stop|bye|goodbye|thank you|thanks|that's all|that is all|never ?mind|cancel|ස්තූතියි|එච්චරයි|ඇති|නවත්තන්න|නවත්වන්න|නවතින්න)[.!\\s]*")
        // words that cut LEO off while it is talking
        private val STOP_RE: Regex = Regex("\\b(?:stop|hush|quiet|enough|wait|pause|cancel|shut up|hold on|okay stop)\\b|ඇති|නවත්තන්න|නවත්වන්න|නවතින්න|ඉන්න|නවත්ත|හරි හරි")
    }
}
