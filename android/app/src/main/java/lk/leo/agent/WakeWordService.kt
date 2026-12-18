package lk.leo.agent

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/** Shared flag between [MainActivity] and [WakeWordService]. */
object WakeState {
    @Volatile var running = false
    /** Called when the user taps "Stop" in the notification, so the web UI can switch hands-free off. */
    var onStopped: (() -> Unit)? = null
}

/**
 * Foreground service (type "microphone") that is running while the "Leo" wake word is on.
 * The speech recognizer itself lives in [MainActivity] (it feeds the web page); this service
 * keeps the app process allowed to use the microphone when the screen is dimmed / another app is
 * in front (Android 11+ blocks background microphone use otherwise) and shows the persistent
 * "LEO is listening" notification that Android requires.
 */
class WakeWordService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            WakeState.running = false
            WakeState.onStopped?.invoke()
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }
        try {
            startForegroundNow()
            WakeState.running = true
        } catch (e: Exception) {
            // e.g. started while the app is not allowed to use the microphone
            android.util.Log.e("LEO", "wake-word service could not start", e)
            WakeState.running = false
            WakeState.onStopped?.invoke()
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        WakeState.running = false
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= 24) stopForeground(Service.STOP_FOREGROUND_REMOVE) else stopForeground(true)
    }

    private fun startForegroundNow() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "LEO wake word", NotificationManager.IMPORTANCE_LOW))
        }
        val flags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val stop = PendingIntent.getService(this, 2, Intent(this, WakeWordService::class.java).setAction(ACTION_STOP), flags)
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            flags
        )
        val n: Notification = NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentTitle("LEO is listening for \u201cLeo\u201d")
            .setContentText("Say \u201cLeo\u201d to wake me. Tap Stop to turn this off.")
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(android.R.drawable.ic_media_pause, "Stop", stop)
            .build()
        if (Build.VERSION.SDK_INT >= 30) {
            startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
        } else {
            startForeground(NOTIF_ID, n)
        }
    }

    companion object {
        const val ACTION_STOP = "lk.leo.agent.STOP_WAKE"
        private const val CHANNEL = "leo_wake"
        private const val NOTIF_ID = 4202
    }
}
