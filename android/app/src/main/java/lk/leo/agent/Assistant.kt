package lk.leo.agent

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat

/** Registers the screen-unlock receiver for the whole life of LEO's process. (USER_PRESENT cannot be declared in the manifest.) */
class LeoApp : Application() {
    private val unlock: BroadcastReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_USER_PRESENT) AutoStart.tryStart(context, "unlock")
        }
    }

    override fun onCreate() {
        super.onCreate()
        try {
            ContextCompat.registerReceiver(this, unlock, IntentFilter(Intent.ACTION_USER_PRESENT), ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (e: Exception) {
            android.util.Log.w("LEO", "unlock receiver not registered", e)
        }
    }
}

/**
 * Start / resume the always-on voice service. Android 14+ only allows a microphone foreground service to be started
 * from the background by (a) a visible app or (b) the app that is the device's Digital Assistant (VoiceInteractionService).
 * If it is refused, a "tap to turn on LEO" notification is posted instead (tapping a notification is always allowed).
 */
object AutoStart {
    private const val PREFS: String = "leo_voice"
    private const val CHANNEL: String = "leo_autostart"

    fun enabled(ctx: Context): Boolean = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("enabled", false)

    fun setEnabled(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("enabled", on).apply()
    }

    fun tryStart(ctx: Context, why: String): Boolean {
        if (!enabled(ctx) || WakeState.running) return false
        if (ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) return false
        return try {
            ContextCompat.startForegroundService(ctx, Intent(ctx, WakeWordService::class.java))
            android.util.Log.i("LEO", "voice service start requested ($why)")
            true
        } catch (e: Exception) {
            android.util.Log.w("LEO", "voice service start refused ($why)", e)
            postTapToStart(ctx)
            false
        }
    }

    /** Assistant gesture / "Leo" shortcut: start (or wake) the service and open a listening window right now. */
    fun activate(ctx: Context) {
        try {
            val i: Intent = Intent(ctx, WakeWordService::class.java)
                .putExtra(WakeWordService.EXTRA_MODE, WakeWordService.MODE_ONCE)
                .putExtra(WakeWordService.EXTRA_ACTIVATE, true)
            ContextCompat.startForegroundService(ctx, i)
        } catch (e: Exception) {
            android.util.Log.w("LEO", "activate failed", e)
        }
    }

    fun postTapToStart(ctx: Context) {
        try {
            val nm: android.app.NotificationManager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
            if (!nm.areNotificationsEnabled()) return
            if (android.os.Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(android.app.NotificationChannel(CHANNEL, "LEO start", android.app.NotificationManager.IMPORTANCE_HIGH))
            val open: android.app.PendingIntent = android.app.PendingIntent.getActivity(
                ctx, 11, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK).putExtra("autostart", true),
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE
            )
            nm.notify(
                4299,
                androidx.core.app.NotificationCompat.Builder(ctx, CHANNEL)
                    .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                    .setContentTitle("Tap to turn LEO's voice on")
                    .setContentText("Make LEO your default assistant once and this is never needed again.")
                    .setContentIntent(open).setAutoCancel(true).build()
            )
        } catch (_: Exception) {}
    }
}

/** Makes LEO selectable as the phone's Digital Assistant app; Android then starts this service itself after boot / unlock. */
class LeoVoiceInteractionService : VoiceInteractionService() {
    override fun onReady() {
        super.onReady()
        AutoStart.tryStart(applicationContext, "assistant-ready")
    }
}

class LeoSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = LeoSession(this)
}

/** Long-press Home / power button: LEO starts listening. */
class LeoSession(ctx: Context) : VoiceInteractionSession(ctx) {
    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        AutoStart.activate(context)
        hide()
    }
}

/** Required by the assistant declaration. Never used for real recognition: LEO picks Google's recognizer itself (see [Speech]). */
class LeoRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent?, listener: RecognitionService.Callback?) {
        try { listener?.error(SpeechRecognizer.ERROR_CLIENT) } catch (_: Exception) {}
    }
    override fun onCancel(listener: RecognitionService.Callback?) {}
    override fun onStopListening(listener: RecognitionService.Callback?) {}
}
