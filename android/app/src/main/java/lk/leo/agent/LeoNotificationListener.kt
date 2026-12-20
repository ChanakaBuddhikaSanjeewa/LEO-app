package lk.leo.agent

import android.service.notification.NotificationListenerService

/** Lets LEO read what is on the notification shade when the user asks "check my notifications". */
class LeoNotificationListener : NotificationListenerService() {
    override fun onListenerConnected() {
        super.onListenerConnected()
        instance = this
    }

    override fun onListenerDisconnected() {
        instance = null
        super.onListenerDisconnected()
    }

    companion object {
        @Volatile var instance: LeoNotificationListener? = null
    }
}
