package lk.leo.agent

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

class ReminderReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Alarms.onFired(context, intent.getIntExtra("id", 0))
    }
}
