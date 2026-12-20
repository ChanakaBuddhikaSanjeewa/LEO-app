package lk.leo.agent

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioManager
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
        // Visible app: start directly. Otherwise Android blocks it, EXCEPT for apps that hold "Display over other apps".
        val overlayOk: Boolean = Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(ctx)
        if (AppState.resumed || overlayOk) {
            for (i in intents) {
                try {
                    ctx.startActivity(i)
                    if (!AppState.resumed) safetyNet(ctx, i, notifId, title, text) // in case Android still blocked it
                    return "started"
                } catch (_: Exception) { /* try the next one */ }
            }
        }
        return notifyTap(ctx, intents[0], notifId, title, text)
    }

    /** Quiet tap-to-open notification that disappears by itself: a fallback when a background start is silently blocked. */
    private fun safetyNet(ctx: Context, intent: Intent, notifId: Int, title: String, text: String) {
        try {
            val nm: NotificationManager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            if (!nm.areNotificationsEnabled()) return
            if (Build.VERSION.SDK_INT >= 26) nm.createNotificationChannel(NotificationChannel("leo_launch_quiet", "LEO opened something", NotificationManager.IMPORTANCE_LOW))
            val pi: PendingIntent = PendingIntent.getActivity(ctx, notifId + 100, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val b: NotificationCompat.Builder = NotificationCompat.Builder(ctx, "leo_launch_quiet")
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle(title).setContentText(text + " (tap if it did not open)")
                .setContentIntent(pi).setAutoCancel(true).setTimeoutAfter(15000L)
            nm.notify(notifId + 100, b.build())
        } catch (_: Exception) {}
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


/** Picks a speech recognizer that is NOT LEO's own stub (LEO's assistant role registers one; using it would break listening). */
object Speech {
    fun create(ctx: Context): android.speech.SpeechRecognizer {
        var pick: android.content.ComponentName? = null
        try {
            val cfg: String? = android.provider.Settings.Secure.getString(ctx.contentResolver, "voice_recognition_service")
            val c: android.content.ComponentName? = if (cfg.isNullOrEmpty()) null else android.content.ComponentName.unflattenFromString(cfg)
            if (c != null && c.packageName != ctx.packageName) pick = c
        } catch (_: Exception) {}
        if (pick == null) {
            try {
                @Suppress("DEPRECATION")
                val list: List<android.content.pm.ResolveInfo> = ctx.packageManager.queryIntentServices(Intent("android.speech.RecognitionService"), 0)
                for (ri in list) {
                    val si: android.content.pm.ServiceInfo = ri.serviceInfo ?: continue
                    if (si.packageName == ctx.packageName) continue
                    val c = android.content.ComponentName(si.packageName, si.name)
                    if (si.packageName == "com.google.android.googlequicksearchbox") { pick = c; break }
                    if (pick == null) pick = c
                }
            } catch (_: Exception) {}
        }
        val chosen: android.content.ComponentName? = pick
        return if (chosen != null) android.speech.SpeechRecognizer.createSpeechRecognizer(ctx, chosen)
        else android.speech.SpeechRecognizer.createSpeechRecognizer(ctx)
    }
}

/** Phone voice-control tools (open apps, calls, flashlight, volume, settings, alarms, timers, notifications, status). */
object PhoneActions {
    private fun err(msg: String): JSONObject = JSONObject().put("ok", false).put("error", msg)

    fun run(ctx: Context, name: String, argsJson: String): JSONObject {
        val a: JSONObject = try { JSONObject(argsJson) } catch (_: Exception) { JSONObject() }
        return try {
            when (name) {
                "open_app" -> openApp(ctx, a.optString("name", ""))
                "call" -> call(ctx, a.optString("number", ""), a.optString("name", ""))
                "control" -> control(ctx, a.optString("action", ""), if (a.has("value") && !a.isNull("value")) a.optInt("value", -1) else -1)
                "set_alarm" -> setAlarm(ctx, a.optInt("hour", -1), a.optInt("minute", 0), a.optString("label", "LEO"))
                "set_timer" -> setTimer(ctx, a.optInt("seconds", 0), a.optString("label", "LEO"))
                "notifications" -> LeoNotifications.read(ctx, a.optInt("limit", 8))
                "device_status" -> deviceStatus(ctx)
                else -> err("Unknown phone action: $name")
            }
        } catch (e: Exception) {
            err(e.message ?: "Phone action failed")
        }
    }

    private fun startResult(how: String, okNote: String, bgNote: String): JSONObject = when (how) {
        "started" -> JSONObject().put("ok", true).put("note", okNote)
        "notified" -> JSONObject().put("ok", true).put("mode", "notification").put("note", bgNote)
        else -> err("Android blocked it. Open LEO once, allow 'Display over other apps' and notifications, then try again.")
    }

    private const val BG_NOTE: String = "LEO is in the background so Android needs one tap: a notification was posted. Tell the user to tap it."

    // ---- open any app
    private fun norm(s: String): String = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFKC).lowercase(Locale.ROOT).filter { it.isLetterOrDigit() }

    private class AppRow(val label: String, val pkg: String)

    @Suppress("DEPRECATION")
    private fun launchable(ctx: Context): List<AppRow> {
        val pm: android.content.pm.PackageManager = ctx.packageManager
        val q: Intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val out: MutableList<AppRow> = mutableListOf()
        for (ri in pm.queryIntentActivities(q, 0)) {
            val ai: android.content.pm.ActivityInfo = ri.activityInfo ?: continue
            out.add(AppRow(ri.loadLabel(pm).toString(), ai.packageName))
        }
        return out
    }

    private val ALIASES: Map<String, String> = mapOf(
        "whatsapp" to "com.whatsapp", "youtube" to "com.google.android.youtube", "chrome" to "com.android.chrome",
        "maps" to "com.google.android.apps.maps", "playstore" to "com.android.vending", "gmail" to "com.google.android.gm",
        "facebook" to "com.facebook.katana", "instagram" to "com.instagram.android", "telegram" to "org.telegram.messenger",
        "tiktok" to "com.zhiliaoapp.musically", "messenger" to "com.facebook.orca", "spotify" to "com.spotify.music"
    )

    fun openApp(ctx: Context, wanted: String): JSONObject {
        val w: String = norm(wanted)
        if (w.isEmpty()) return err("No app name given.")
        val pm: android.content.pm.PackageManager = ctx.packageManager
        var pkg: String? = null
        var label: String = wanted
        val alias: String? = ALIASES[w]
        if (alias != null && Launch.isInstalled(ctx, alias)) pkg = alias
        if (pkg == null) {
            var best = 0
            for (r in launchable(ctx)) {
                val l: String = norm(r.label)
                val sc: Int = when {
                    l == w -> 100
                    l.startsWith(w) -> 85
                    l.contains(w) -> 70
                    w.contains(l) && l.length >= 4 -> 55
                    else -> 0
                }
                if (sc > best) { best = sc; pkg = r.pkg; label = r.label }
            }
        }
        val p: String = pkg ?: return err("I could not find an app called \"$wanted\" on this phone.")
        val intent: Intent = pm.getLaunchIntentForPackage(p) ?: return err("\"$wanted\" cannot be opened.")
        val how: String = Launch.startOrNotify(ctx, listOf(intent), 4207, "LEO: open $label", "Tap to open $label")
        return startResult(how, "Opened $label.", BG_NOTE).put("app", label)
    }

    // ---- calls
    fun call(ctx: Context, numberIn: String, name: String): JSONObject {
        val raw: String = numberIn.trim()
        val digits: String = raw.filter { it.isDigit() }
        if (digits.length < 3) return err("That does not look like a phone number.")
        val dial: String = if (digits.length <= 6) digits else "+" + Contacts.toWhatsAppNumber(null, raw) // 119, 1990 stay as they are
        val uri: Uri = Uri.fromParts("tel", dial, null)
        val intents: MutableList<Intent> = mutableListOf()
        val canCall: Boolean = ctx.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED
        if (canCall) intents.add(Intent(Intent.ACTION_CALL, uri))
        intents.add(Intent(Intent.ACTION_DIAL, uri))
        val who: String = if (name.isNotBlank()) name else dial
        val how: String = Launch.startOrNotify(ctx, intents, 4206, "LEO: call $who", "Tap to call $who")
        val r: JSONObject = startResult(how, if (canCall) "Calling $who now." else "Dialer opened with the number; the user must press the green call button (the Phone permission for LEO is off).", BG_NOTE)
        return r.put("number", dial)
    }

    // ---- flashlight / volume / settings
    private fun torch(ctx: Context, on: Boolean): JSONObject {
        val cm: android.hardware.camera2.CameraManager = ctx.getSystemService(Context.CAMERA_SERVICE) as android.hardware.camera2.CameraManager
        var id: String? = null
        for (c in cm.cameraIdList) {
            val ch: android.hardware.camera2.CameraCharacteristics = cm.getCameraCharacteristics(c)
            val flash: Boolean? = ch.get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE)
            val face: Int? = ch.get(android.hardware.camera2.CameraCharacteristics.LENS_FACING)
            if (flash == true && face == android.hardware.camera2.CameraCharacteristics.LENS_FACING_BACK) { id = c; break }
            if (flash == true && id == null) id = c
        }
        val cam: String = id ?: return err("This phone has no flashlight.")
        cm.setTorchMode(cam, on)
        return JSONObject().put("ok", true).put("note", if (on) "Flashlight is on." else "Flashlight is off.")
    }

    private fun volume(ctx: Context, action: String, value: Int): JSONObject {
        val am: AudioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val max: Int = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val cur: Int = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        val step: Int = maxOf(1, Math.round(max * 0.15f))
        val target: Int = when (action) {
            "volume_up" -> minOf(max, cur + step)
            "volume_down" -> maxOf(0, cur - step)
            "volume_max" -> max
            "volume_mute" -> 0
            else -> Math.round(value.coerceIn(0, 100) / 100f * max)
        }
        am.setStreamVolume(AudioManager.STREAM_MUSIC, target, AudioManager.FLAG_SHOW_UI)
        return JSONObject().put("ok", true).put("volume_percent", Math.round(target * 100f / max)).put("note", "Media volume is now ${Math.round(target * 100f / max)}%.")
    }

    private fun settingsScreen(ctx: Context, intent: Intent, what: String, note: String): JSONObject {
        val how: String = Launch.startOrNotify(ctx, listOf(intent), 4208, "LEO: $what", "Tap to open $what")
        return startResult(how, note, BG_NOTE)
    }

    fun control(ctx: Context, action: String, value: Int): JSONObject {
        return when (action) {
            "flashlight_on" -> torch(ctx, true)
            "flashlight_off" -> torch(ctx, false)
            "volume_up", "volume_down", "volume_max", "volume_mute", "volume_set" -> {
                if (action == "volume_set" && value < 0) err("volume_set needs a value from 0 to 100.") else volume(ctx, action, value)
            }
            "wifi_settings" -> {
                val i: Intent = if (Build.VERSION.SDK_INT >= 29) Intent(android.provider.Settings.Panel.ACTION_INTERNET_CONNECTIVITY) else Intent(android.provider.Settings.ACTION_WIFI_SETTINGS)
                settingsScreen(ctx, i, "Wi-Fi settings", "Wi-Fi panel opened. Android does not let apps switch Wi-Fi on or off by themselves; the user taps the switch.")
            }
            "bluetooth_settings" -> settingsScreen(ctx, Intent(android.provider.Settings.ACTION_BLUETOOTH_SETTINGS), "Bluetooth settings", "Bluetooth settings opened.")
            "airplane_settings" -> settingsScreen(ctx, Intent(android.provider.Settings.ACTION_AIRPLANE_MODE_SETTINGS), "Airplane mode settings", "Airplane mode settings opened.")
            "location_settings" -> settingsScreen(ctx, Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS), "Location settings", "Location settings opened.")
            "battery_settings" -> settingsScreen(ctx, Intent(android.provider.Settings.ACTION_BATTERY_SAVER_SETTINGS), "Battery settings", "Battery saver settings opened.")
            "open_settings" -> settingsScreen(ctx, Intent(android.provider.Settings.ACTION_SETTINGS), "Settings", "Settings opened.")
            "go_home" -> settingsScreen(ctx, Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), "Home screen", "Went to the home screen.")
            else -> err("Unknown control action: $action")
        }
    }

    // ---- alarms / timers (the phone's own clock app)
    fun setAlarm(ctx: Context, hour: Int, minute: Int, label: String): JSONObject {
        if (hour !in 0..23 || minute !in 0..59) return err("Alarm time must be hour 0-23 and minute 0-59.")
        val i: Intent = Intent(android.provider.AlarmClock.ACTION_SET_ALARM)
            .putExtra(android.provider.AlarmClock.EXTRA_HOUR, hour)
            .putExtra(android.provider.AlarmClock.EXTRA_MINUTES, minute)
            .putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, label)
            .putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
        val how: String = Launch.startOrNotify(ctx, listOf(i), 4209, "LEO: alarm ready", "Tap to set the alarm for %02d:%02d".format(hour, minute))
        return startResult(how, "Alarm set for %02d:%02d.".format(hour, minute), BG_NOTE)
    }

    fun setTimer(ctx: Context, seconds: Int, label: String): JSONObject {
        if (seconds < 1 || seconds > 86400) return err("Timer must be between 1 second and 24 hours.")
        val i: Intent = Intent(android.provider.AlarmClock.ACTION_SET_TIMER)
            .putExtra(android.provider.AlarmClock.EXTRA_LENGTH, seconds)
            .putExtra(android.provider.AlarmClock.EXTRA_MESSAGE, label)
            .putExtra(android.provider.AlarmClock.EXTRA_SKIP_UI, true)
        val how: String = Launch.startOrNotify(ctx, listOf(i), 4210, "LEO: timer ready", "Tap to start the timer")
        return startResult(how, "Timer started for $seconds seconds.", BG_NOTE)
    }

    // ---- battery / status
    fun deviceStatus(ctx: Context): JSONObject {
        val res = JSONObject().put("ok", true)
        try {
            val b: Intent? = ctx.registerReceiver(null, android.content.IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            if (b != null) {
                val level: Int = b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
                val scale: Int = b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
                val st: Int = b.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)
                if (level >= 0 && scale > 0) res.put("battery_percent", Math.round(level * 100f / scale))
                res.put("charging", st == android.os.BatteryManager.BATTERY_STATUS_CHARGING || st == android.os.BatteryManager.BATTERY_STATUS_FULL)
            }
        } catch (_: Exception) {}
        try {
            val am: AudioManager = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val max: Int = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            res.put("media_volume_percent", Math.round(am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / maxOf(1, max)))
        } catch (_: Exception) {}
        try {
            val wm: android.net.wifi.WifiManager = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager
            res.put("wifi_on", wm.isWifiEnabled)
        } catch (_: Exception) {}
        res.put("notification_access", LeoNotifications.enabled(ctx))
        res.put("contacts_permission", Contacts.hasPermission(ctx))
        res.put("call_permission", ctx.checkSelfPermission(Manifest.permission.CALL_PHONE) == PackageManager.PERMISSION_GRANTED)
        res.put("display_over_apps", Build.VERSION.SDK_INT < 23 || android.provider.Settings.canDrawOverlays(ctx))
        return res
    }
}

/** Reads the notifications currently on the phone (the user must enable "Notification access" for LEO once). */
object LeoNotifications {
    fun enabled(ctx: Context): Boolean =
        androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)

    fun read(ctx: Context, limit: Int): JSONObject {
        val res = JSONObject()
        if (!enabled(ctx)) {
            Launch.startOrNotify(ctx, listOf(Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)), 4211, "LEO needs notification access", "Tap, then switch LEO on")
            return res.put("ok", false).put("error", "notification_access_off")
                .put("note", "Tell the user in one short sentence: turn on Notification access for LEO in the screen that just opened, then ask again.")
        }
        val svc: LeoNotificationListener? = LeoNotificationListener.instance
        if (svc == null) {
            try { android.service.notification.NotificationListenerService.requestRebind(android.content.ComponentName(ctx, LeoNotificationListener::class.java)) } catch (_: Exception) {}
            return res.put("ok", false).put("error", "Notification access is starting; ask again in a few seconds.")
        }
        val out = JSONArray()
        val pm: PackageManager = ctx.packageManager
        val list: List<android.service.notification.StatusBarNotification> = try { svc.activeNotifications?.toList() ?: emptyList() } catch (_: Exception) { emptyList() }
        val sorted: List<android.service.notification.StatusBarNotification> = list
            .filter { it.packageName != ctx.packageName && !it.isOngoing && (it.notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY) == 0 }
            .sortedByDescending { it.postTime }
        for (n in sorted.take(limit.coerceIn(1, 15))) {
            val ex: android.os.Bundle = n.notification.extras
            val title: String = ex.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString() ?: ""
            val text: String = ex.getCharSequence(android.app.Notification.EXTRA_TEXT)?.toString() ?: ""
            if (title.isBlank() && text.isBlank()) continue
            val app: String = try { pm.getApplicationLabel(pm.getApplicationInfo(n.packageName, 0)).toString() } catch (_: Exception) { n.packageName.substringAfterLast('.') }
            out.put(JSONObject().put("app", app).put("title", title.take(80)).put("text", text.take(160)))
        }
        return res.put("ok", true).put("count", out.length()).put("notifications", out)
    }
}
