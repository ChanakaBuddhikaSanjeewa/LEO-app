package lk.leo.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat

/** Shared flags between [MainActivity] and [WakeWordService]. */
object WakeState {
    @Volatile var running: Boolean = false
    /** Called when the service stops itself (notification "Stop", fatal error), so the app UI can switch hands-free off. */
    var onStopped: (() -> Unit)? = null
}

/**
 * LEO's always-on ears. A foreground service (type "microphone", persistent notification, partial wake lock) that owns
 * the whole voice loop, so it keeps working with the screen off or another app (WhatsApp, YouTube) in front:
 *   wake word "Leo" -> chime -> command (Sinhala/English) -> hidden brain WebView (Groq/Gemini + tools) -> spoken reply.
 * The visible app only mirrors what happens here (see [VoiceHub]).
 */
class WakeWordService : Service(), VoiceEngine.Host {

    private var brain: LeoBrain? = null
    private var engine: VoiceEngine? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var mode: String = MODE_STANDBY
    private var lastReply: String = ""
    private var state: String = "standby"
    private var detail: String = ""

    override fun onBind(intent: Intent?): IBinder? = null

    private val prefs: SharedPreferences by lazy { getSharedPreferences("leo_voice", Context.MODE_PRIVATE) }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action: String? = intent?.action
        if (action == ACTION_STOP) { AutoStart.setEnabled(this, false); shutdown(true); return START_NOT_STICKY }
        if (action == ACTION_HUSH) { engine?.stopSpeaking(); return START_STICKY }

        // Always satisfy startForegroundService() first (Android kills the app if this is late).
        try {
            startInForeground()
        } catch (e: Exception) {
            // e.g. restarted by the system in the background on Android 14: microphone FGS is not allowed there
            android.util.Log.e("LEO", "cannot start voice service in foreground", e)
            AutoStart.postTapToStart(this) // a notification tap is always allowed to start the microphone
            shutdown(false)
            return START_NOT_STICKY
        }
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            postStoppedNotice("LEO needs the microphone permission. Open LEO and tap Allow.")
            shutdown(true)
            return START_NOT_STICKY
        }

        // Settings: from the Intent, or (system restart with a null Intent) from the last run.
        val askedMode: String = intent?.getStringExtra(EXTRA_MODE) ?: prefs.getString("mode", MODE_STANDBY) ?: MODE_STANDBY
        val lang: String = intent?.getStringExtra(EXTRA_LANG) ?: prefs.getString("lang", "si-LK") ?: "si-LK"
        val activate: Boolean = intent?.getBooleanExtra(EXTRA_ACTIVATE, false) ?: false
        val alreadyPersistent: Boolean = engine != null && (mode == MODE_STANDBY || mode == MODE_CONTINUOUS)
        if (!(askedMode == MODE_ONCE && alreadyPersistent)) mode = askedMode // the mic button must not downgrade a running wake-word mode
        if (mode != MODE_ONCE) prefs.edit().putString("mode", mode).putString("lang", lang).putBoolean("enabled", true).apply()

        acquireWakeLock()
        if (engine == null) {
            val b = LeoBrain(this)
            b.start()
            val e = VoiceEngine(this, b, this)
            brain = b
            engine = e
            e.configure(mode == MODE_STANDBY || mode == MODE_ONCE, lang)
            WakeState.running = true
            e.start()
        } else {
            engine?.configure(mode == MODE_STANDBY || mode == MODE_ONCE, lang)
        }
        if (activate || mode == MODE_ONCE) engine?.activateNow()
        return START_STICKY
    }

    override fun onDestroy() {
        releaseWakeLock()
        engine?.stop()
        brain?.destroy()
        engine = null
        brain = null
        WakeState.running = false
        super.onDestroy()
    }

    // ------------------------------------------------------------------ VoiceEngine.Host
    override fun onStatus(state: String, detail: String) {
        this.state = state
        this.detail = detail
        refreshNotification()
    }

    override fun onReply(text: String) {
        lastReply = text
        refreshNotification()
    }

    override fun onFatal(reason: String) {
        postStoppedNotice(reason)
        VoiceHub.toUi("window.__leoVoice && __leoVoice.state('error', ${org.json.JSONObject.quote(reason)})")
        shutdown(true)
    }

    override fun onWindowExpired() {
        if (mode == MODE_ONCE) shutdown(true)
    }

    // ------------------------------------------------------------------ helpers
    private fun shutdown(notifyUi: Boolean) {
        engine?.stop()
        brain?.destroy()
        engine = null
        brain = null
        releaseWakeLock()
        WakeState.running = false
        if (notifyUi) WakeState.onStopped?.invoke()
        if (Build.VERSION.SDK_INT >= 24) stopForeground(Service.STOP_FOREGROUND_REMOVE) else @Suppress("DEPRECATION") stopForeground(true)
        stopSelf()
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm: PowerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        val wl: PowerManager.WakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "leo:voice")
        wl.setReferenceCounted(false)
        wl.acquire() // released in onDestroy / Stop; keeps the CPU awake so listening continues with the screen off
        wakeLock = wl
    }

    private fun releaseWakeLock() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        wakeLock = null
    }

    private fun ensureChannels() {
        if (Build.VERSION.SDK_INT < 26) return
        val nm: NotificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "LEO listening", NotificationManager.IMPORTANCE_LOW))
        nm.createNotificationChannel(NotificationChannel(CHANNEL_NOTICE, "LEO notices", NotificationManager.IMPORTANCE_DEFAULT))
    }

    private fun buildNotification(): Notification {
        val flags: Int = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val stop: PendingIntent = PendingIntent.getService(this, 2, Intent(this, WakeWordService::class.java).setAction(ACTION_STOP), flags)
        val hush: PendingIntent = PendingIntent.getService(this, 3, Intent(this, WakeWordService::class.java).setAction(ACTION_HUSH), flags)
        val open: PendingIntent = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK), flags
        )
        val title: String = when (state) {
            "active" -> "LEO is listening\u2026"
            "thinking" -> "LEO is thinking\u2026"
            "speaking" -> "LEO is speaking"
            "error" -> "LEO: " + detail
            else -> "LEO is listening for \u201cLeo\u201d"
        }
        val body: String = when {
            lastReply.isNotBlank() && (state == "speaking" || state == "standby" || state == "active") -> lastReply
            state == "thinking" && detail.isNotBlank() -> detail
            else -> "Say \u201cLeo\u201d any time, even with the screen off."
        }
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_lock_silent_mode, "Hush", hush)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stop)
            .build()
    }

    private fun startInForeground() {
        ensureChannels()
        val n: Notification = buildNotification()
        if (Build.VERSION.SDK_INT >= 30) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        else startForeground(NOTIF_ID, n)
    }

    private fun refreshNotification() {
        try {
            val nm: NotificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification())
        } catch (_: Exception) {}
    }

    private fun postStoppedNotice(text: String) {
        try {
            ensureChannels()
            val nm: NotificationManager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val open: PendingIntent = PendingIntent.getActivity(
                this, 1, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            nm.notify(
                NOTIF_ID + 1,
                NotificationCompat.Builder(this, CHANNEL_NOTICE)
                    .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                    .setContentTitle("LEO")
                    .setContentText(text)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                    .setContentIntent(open)
                    .setAutoCancel(true)
                    .build()
            )
        } catch (_: Exception) {}
    }

    companion object {
        const val ACTION_STOP: String = "lk.leo.agent.STOP_WAKE"
        const val ACTION_HUSH: String = "lk.leo.agent.HUSH"
        const val EXTRA_MODE: String = "mode"
        const val EXTRA_LANG: String = "lang"
        const val EXTRA_ACTIVATE: String = "activate"
        /** wake word required, always on */
        const val MODE_STANDBY: String = "standby"
        /** no wake word needed (hands-free conversation), always on */
        const val MODE_CONTINUOUS: String = "continuous"
        /** mic button: listen once for a command; the service stops afterwards */
        const val MODE_ONCE: String = "once"
        private const val CHANNEL: String = "leo_wake"
        private const val CHANNEL_NOTICE: String = "leo_notice"
        private const val NOTIF_ID: Int = 4202
    }
}
