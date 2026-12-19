package lk.leo.agent

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.ContactsContract
import android.webkit.WebResourceResponse
import androidx.core.app.NotificationCompat
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/** Is the LEO screen visible right now? Android only lets a visible app start other apps directly. */
object AppState {
    @Volatile var resumed: Boolean = false
}

/** Serves the bundled web UI (and the hidden brain page) from the APK's assets for https://appassets.androidx.com/. */
object Assets {
    const val HOST: String = "appassets.androidx.com"

    fun serve(ctx: Context, uri: Uri): WebResourceResponse? {
        if (uri.host != HOST) return null
        var p: String = (uri.path ?: "").trimStart('/')
        if (p.isEmpty()) p = "index.html"
        val ext: String = p.substringAfterLast('.', "").lowercase(Locale.ROOT)
        val mime: String = when (ext) {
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
        val textual: Boolean = mime.startsWith("text/") || mime == "application/json"
        val headers: Map<String, String> = mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-cache")
        return try {
            WebResourceResponse(mime, if (textual) "utf-8" else null, 200, "OK", headers, ctx.assets.open(p))
        } catch (e: Exception) {
            android.util.Log.e("LEO", "asset not found: $p", e)
            WebResourceResponse("text/plain", "utf-8", 404, "Not Found", headers, java.io.ByteArrayInputStream("not found: $p".toByteArray()))
        }
    }
}

/**
 * Starting an activity from the background (service, screen off, another app in front) is blocked by Android 10+.
 * What IS allowed: a heads-up notification the user taps, and a full-screen intent (opens by itself on a locked /
 * idle screen). So: visible -> start directly; otherwise -> notification with both.
 */
object Launch {
    private const val CHANNEL: String = "leo_launch"

    fun isInstalled(ctx: Context, pkg: String): Boolean =
        try { ctx.packageManager.getPackageInfo(pkg, 0); true } catch (_: Exception) { false }

    /** @return "started", "notified" or "failed" */
    fun startOrNotify(ctx: Context, intents: List<Intent>, notifId: Int, title: String, text: String): String {
        if (intents.isEmpty()) return "failed"
        for (i in intents) i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (AppState.resumed) {
            for (i in intents) {
                try { ctx.startActivity(i); return "started" } catch (_: Exception) { /* try the next one */ }
            }
        }
        return notifyTap(ctx, intents[0], notifId, title, text)
    }

    private fun notifyTap(ctx: Context, intent: Intent, notifId: Int, title: String, text: String): String {
        val nm: NotificationManager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.areNotificationsEnabled()) return "failed"
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CHANNEL, "LEO opens apps", NotificationManager.IMPORTANCE_HIGH)
            ch.enableVibration(true)
            nm.createNotificationChannel(ch)
        }
        val flags: Int = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val pi: PendingIntent = PendingIntent.getActivity(ctx, notifId, intent, flags)
        val b: NotificationCompat.Builder = NotificationCompat.Builder(ctx, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_REMINDER)
        val fsiAllowed: Boolean = if (Build.VERSION.SDK_INT >= 34) nm.canUseFullScreenIntent() else true
        if (fsiAllowed) b.setFullScreenIntent(pi, true) // opens straight away when the screen is off / locked
        nm.notify(notifId, b.build())
        return "notified"
    }
}

object YouTube {
    private fun fetchHtml(host: String, q: String): String {
        val url = URL("https://$host/results?search_query=" + URLEncoder.encode(q, "UTF-8") + "&sp=EgIQAQ%3D%3D") // videos only
        val c: HttpURLConnection = url.openConnection() as HttpURLConnection
        c.connectTimeout = 8000
        c.readTimeout = 8000
        c.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
        c.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
        c.setRequestProperty("Cookie", "CONSENT=YES+1; SOCS=CAI")
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    private fun unescape(raw: String): String =
        try { JSONObject("{\"t\":\"$raw\"}").optString("t", raw) } catch (_: Exception) { raw }

    /** (videoId, title) of the first real video result, or null. */
    fun find(q: String): Pair<String, String>? {
        for (host in listOf("www.youtube.com", "m.youtube.com")) {
            val html: String = try { fetchHtml(host, q) } catch (e: Exception) {
                android.util.Log.w("LEO", "youtube lookup on $host failed", e); continue
            }
            val vid: String = Regex("\"videoRenderer\":\\{\"videoId\":\"([A-Za-z0-9_-]{11})\"").find(html)?.groupValues?.get(1)
                ?: Regex("\"watchEndpoint\":\\{\"videoId\":\"([A-Za-z0-9_-]{11})\"").find(html)?.groupValues?.get(1)
                ?: Regex("/watch\\?v=([A-Za-z0-9_-]{11})").find(html)?.groupValues?.get(1)
                ?: continue
            val title: String = try {
                val raw: String = Regex("\"videoId\":\"" + vid + "\".{0,2500}?\"title\":\\{\"runs\":\\[\\{\"text\":\"(.*?)\"\\}").find(html)?.groupValues?.get(1) ?: ""
                unescape(raw)
            } catch (_: Exception) { "" }
            return Pair(vid, title)
        }
        return null
    }

    private fun intentsFor(ctx: Context, vid: String): List<Intent> {
        val web: Intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/watch?v=$vid"))
        if (!Launch.isInstalled(ctx, "com.google.android.youtube")) return listOf(web)
        val app: Intent = Intent(Intent.ACTION_VIEW, Uri.parse("vnd.youtube:$vid")).setPackage("com.google.android.youtube")
        return listOf(app, web)
    }

    /** Blocking: look the video up and play it (or post a tap-to-play notification when LEO is in the background). */
    fun play(ctx: Context, query: String): JSONObject {
        val res = JSONObject()
        try {
            val found: Pair<String, String>? = find(query)
            if (found != null) {
                val title: String = found.second
                val how: String = Launch.startOrNotify(ctx, intentsFor(ctx, found.first), 4203, "LEO found your video", if (title.isNotBlank()) "Tap to play: $title" else "Tap to play it on YouTube")
                res.put("video_id", found.first).put("title", title)
                when (how) {
                    "started" -> res.put("ok", true).put("mode", "video")
                    "notified" -> res.put("ok", true).put("mode", "notification")
                        .put("note", "LEO is in the background, so Android needs one tap: a heads-up notification to play the video was posted.")
                    else -> res.put("ok", false).put("error", "Could not open YouTube. Allow notifications for LEO and try again.")
                }
            } else {
                val q: String = URLEncoder.encode(query, "UTF-8")
                val list: MutableList<Intent> = mutableListOf()
                if (Launch.isInstalled(ctx, "com.google.android.youtube")) {
                    list.add(Intent(Intent.ACTION_SEARCH).setPackage("com.google.android.youtube").putExtra("query", query))
                }
                list.add(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.youtube.com/results?search_query=$q")))
                val how: String = Launch.startOrNotify(ctx, list, 4203, "LEO searched YouTube", "Tap to see results for: $query")
                res.put("ok", how != "failed").put("mode", "search")
                    .put("note", "Could not pick a video automatically; YouTube search results were opened instead.")
            }
        } catch (e: Exception) {
            res.put("ok", false).put("error", e.message ?: "YouTube error")
        }
        return res
    }
}

object Contacts {
    private const val DEFAULT_CC: String = "94" // Sri Lanka: local numbers like 077... become 9477...

    fun hasPermission(ctx: Context): Boolean =
        ctx.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED

    private class Row(val id: Long, val name: String, val raw: String, val normalized: String?, val type: Int, val primary: Boolean)

    private fun norm(s: String): String =
        java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC).lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    private fun lev(a: String, b: String): Int {
        val d = IntArray(b.length + 1) { it }
        for (i in 1..a.length) {
            var prev: Int = d[0]
            d[0] = i
            for (j in 1..b.length) {
                val tmp: Int = d[j]
                d[j] = minOf(d[j] + 1, d[j - 1] + 1, prev + if (a[i - 1] == b[j - 1]) 0 else 1)
                prev = tmp
            }
        }
        return d[b.length]
    }

    /** 0..100 how well a saved contact name matches what the user said. */
    private fun score(saved: String, wanted: String): Int {
        val s: String = norm(saved)
        val w: String = norm(wanted)
        if (s.isEmpty() || w.isEmpty()) return 0
        if (s == w) return 100
        if (s.startsWith(w)) return 85
        if (s.contains(w)) return 70
        if (w.contains(s) && s.length >= 3) return 55
        val tokens: List<String> = saved.split(Regex("\\s+")).map { norm(it) }.filter { it.length >= 2 }
        if (tokens.any { it == w }) return 80
        if (w.length >= 4 && tokens.any { lev(it, w) <= 1 }) return 45
        if (w.length >= 5 && lev(s, w) <= 2) return 35
        return 0
    }

    fun toWhatsAppNumber(normalized: String?, raw: String): String {
        val src: String = if (normalized != null && normalized.startsWith("+")) normalized else raw.trim()
        val digits: String = src.filter { it.isDigit() }
        if (src.startsWith("+")) return digits
        if (digits.startsWith("00")) return digits.substring(2)
        if (digits.startsWith("0")) return DEFAULT_CC + digits.substring(1)
        if (digits.length == 9) return DEFAULT_CC + digits // 77xxxxxxx written without the 0
        return digits
    }

    /** @param query one or more names separated by '|' (the user's spelling first, then alternatives) */
    fun find(ctx: Context, query: String): JSONObject {
        val res = JSONObject()
        if (!hasPermission(ctx)) return res.put("ok", false).put("error", "no_permission")
            .put("message", "LEO needs the Contacts permission. Open LEO once and tap Allow.")
        val names: List<String> = query.split("|").map { it.trim() }.filter { it.isNotEmpty() }
        if (names.isEmpty()) return res.put("ok", false).put("error", "No name given.")
        val rows: MutableList<Row> = mutableListOf()
        val proj: Array<String> = arrayOf(
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.NORMALIZED_NUMBER,
            ContactsContract.CommonDataKinds.Phone.TYPE,
            ContactsContract.CommonDataKinds.Phone.IS_PRIMARY
        )
        try {
            // Reading the whole (phone-number) table is fine for a personal address book and lets us match
            // Sinhala / English spellings and small typos in Kotlin instead of relying on SQL LIKE.
            ctx.contentResolver.query(ContactsContract.CommonDataKinds.Phone.CONTENT_URI, proj, null, null, null)?.use { c ->
                val iId: Int = c.getColumnIndexOrThrow(proj[0])
                val iName: Int = c.getColumnIndexOrThrow(proj[1])
                val iNum: Int = c.getColumnIndexOrThrow(proj[2])
                val iNorm: Int = c.getColumnIndexOrThrow(proj[3])
                val iType: Int = c.getColumnIndexOrThrow(proj[4])
                val iPri: Int = c.getColumnIndexOrThrow(proj[5])
                var n = 0
                while (c.moveToNext() && n < 20000) {
                    n++
                    rows.add(Row(c.getLong(iId), c.getString(iName) ?: "", c.getString(iNum) ?: "", c.getString(iNorm), c.getInt(iType), c.getInt(iPri) != 0))
                }
            }
        } catch (e: Exception) {
            return res.put("ok", false).put("error", "Could not read contacts: " + (e.message ?: ""))
        }
        // best score per contact over all spellings
        val best: MutableMap<Long, Int> = HashMap()
        for (r in rows) {
            var sc = 0
            for (w in names) sc = maxOf(sc, score(r.name, w))
            if (sc > 0 && sc > (best[r.id] ?: 0)) best[r.id] = sc
        }
        val ordered: List<Map.Entry<Long, Int>> = best.entries.sortedByDescending { it.value }.take(6)
        val out = JSONArray()
        for (e in ordered) {
            val mine: List<Row> = rows.filter { it.id == e.key }
            val pick: Row = mine.firstOrNull { it.primary } ?: mine.firstOrNull { it.type == 2 } ?: mine[0] // 2 = mobile
            val number: String = toWhatsAppNumber(pick.normalized, pick.raw)
            val others = JSONArray()
            for (o in mine) {
                val n2: String = toWhatsAppNumber(o.normalized, o.raw)
                if (n2 != number && (0 until others.length()).none { others.getString(it) == n2 }) others.put(n2)
            }
            out.put(JSONObject().put("name", pick.name).put("number", number).put("score", e.value).put("other_numbers", others))
        }
        return res.put("ok", true).put("matches", out)
    }

    /** Opens WhatsApp on the chat with [number], message typed in. (WhatsApp offers no way to press Send for the user.) */
    fun sendWhatsApp(ctx: Context, number: String, message: String): JSONObject {
        val res = JSONObject()
        val digits: String = number.filter { it.isDigit() }
        if (digits.length < 7) return res.put("ok", false).put("error", "That does not look like a phone number.")
        val uri: Uri = Uri.parse("https://api.whatsapp.com/send?phone=$digits&text=" + Uri.encode(message))
        val intents: MutableList<Intent> = mutableListOf()
        for (pkg in listOf("com.whatsapp", "com.whatsapp.w4b")) {
            if (Launch.isInstalled(ctx, pkg)) intents.add(Intent(Intent.ACTION_VIEW, uri).setPackage(pkg))
        }
        intents.add(Intent(Intent.ACTION_VIEW, uri))
        val how: String = Launch.startOrNotify(ctx, intents, 4204, "LEO: WhatsApp message ready", "Tap to open the chat with your message typed in")
        return when (how) {
            "started" -> res.put("ok", true).put("mode", "opened")
                .put("note", "WhatsApp opened on that chat with the message typed in. The user must press Send (WhatsApp does not allow apps to send for them).")
            "notified" -> res.put("ok", true).put("mode", "notification")
                .put("note", "LEO is in the background, so a heads-up notification was posted. Tapping it opens WhatsApp with the message typed in; then press Send.")
            else -> res.put("ok", false).put("error", "Could not open WhatsApp. Is it installed, and are LEO's notifications allowed?")
        }
    }
}
