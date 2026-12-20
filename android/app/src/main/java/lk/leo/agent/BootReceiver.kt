package lk.leo.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val a: String? = intent.action
        if (a == Intent.ACTION_BOOT_COMPLETED || a == Intent.ACTION_MY_PACKAGE_REPLACED) {
            Alarms.rearm(context)
            // Turn the always-on voice back on (or post a "tap to turn on" notice if Android refuses a microphone start from boot).
            AutoStart.tryStart(context, "boot")
        }
    }
}
