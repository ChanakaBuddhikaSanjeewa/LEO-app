package lk.leo.agent

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject

/**
 * Reminder alarms that keep working when LEO is closed.
 * The web UI hands over its pending reminders ([sync]); they are stored here, scheduled with
 * AlarmManager, and shown as notifications by [ReminderReceiver].
 * Item format: {"id":1,"title":"..","notes":"..","at":epochMillis,"rec":"none|daily|weekly"}
 */
object Alarms {
    private const val CHANNEL = "leo_reminders"
    private const val PREFS = "leo_alarms"
    private const val KEY = "items"
    const val ACTION = "lk.leo.agent.REMINDER"

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun load(ctx: Context): JSONArray =
        try { JSONArray(prefs(ctx).getString(KEY, "[]")) } catch (e: Exception) { JSONArray() }

    private fun store(ctx: Context, items: JSONArray) {
        prefs(ctx).edit().putString(KEY, items.toString()).apply()
    }

    private fun pendingIntent(ctx: Context, id: Int): PendingIntent {
        val i = Intent(ctx, ReminderReceiver::class.java).setAction(ACTION).putExtra("id", id)
        return PendingIntent.getBroadcast(ctx, id, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun alarmManager(ctx: Context) = ctx.getSystemService(Context.ALARM_SERVICE) as AlarmManager

    private fun cancelAll(ctx: Context, items: JSONArray) {
        val am = alarmManager(ctx)
        for (i in 0 until items.length()) {
            val id = items.getJSONObject(i).optInt("id")
            am.cancel(pendingIntent(ctx, id))
        }
    }

    private fun schedule(ctx: Context, item: JSONObject) {
        val at = item.optLong("at")
        if (at <= System.currentTimeMillis()) return
        alarmManager(ctx).setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pendingIntent(ctx, item.optInt("id")))
    }

    /** Replace everything with the list the web UI sent. */
    fun sync(ctx: Context, json: String) {
        val newItems = try { JSONArray(json) } catch (e: Exception) { return }
        cancelAll(ctx, load(ctx))
        store(ctx, newItems)
        for (i in 0 until newItems.length()) schedule(ctx, newItems.getJSONObject(i))
    }

    private fun stepMillis(rec: String): Long = when (rec) {
        "daily" -> 86_400_000L
        "weekly" -> 7 * 86_400_000L
        else -> 0L
    }

    /** An alarm rang: notify, then re-arm it (recurring) or forget it (one-time). */
    fun onFired(ctx: Context, id: Int) {
        val items = load(ctx)
        val keep = JSONArray()
        for (i in 0 until items.length()) {
            val it = items.getJSONObject(i)
            if (it.optInt("id") != id) { keep.put(it); continue }
            notify(ctx, id, "LEO Reminder", listOf(it.optString("title"), it.optString("notes")).filter { s -> s.isNotBlank() }.joinToString("\n"))
            val step = stepMillis(it.optString("rec"))
            if (step > 0) {
                var next = it.optLong("at") + step
                while (next <= System.currentTimeMillis()) next += step
                it.put("at", next)
                keep.put(it)
                schedule(ctx, it)
            }
        }
        store(ctx, keep)
    }

    /** After a reboot all alarms are gone: set them again (and ring overdue one-time ones now). */
    fun rearm(ctx: Context) {
        val items = load(ctx)
        val keep = JSONArray()
        val now = System.currentTimeMillis()
        for (i in 0 until items.length()) {
            val it = items.getJSONObject(i)
            if (it.optLong("at") > now) { keep.put(it); schedule(ctx, it); continue }
            val step = stepMillis(it.optString("rec"))
            if (step > 0) {
                var next = it.optLong("at") + step
                while (next <= now) next += step
                it.put("at", next)
                keep.put(it)
                schedule(ctx, it)
            } else {
                notify(ctx, it.optInt("id"), "LEO Reminder", it.optString("title"))
            }
        }
        store(ctx, keep)
    }

    fun notify(ctx: Context, id: Int, title: String, body: String) {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "LEO reminders", NotificationManager.IMPORTANCE_HIGH))
        }
        val open = PendingIntent.getActivity(
            ctx, 0,
            Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(open)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setDefaults(NotificationCompat.DEFAULT_ALL)
            .build()
        try { nm.notify(id, n) } catch (e: SecurityException) { /* notification permission not granted */ }
    }
}
