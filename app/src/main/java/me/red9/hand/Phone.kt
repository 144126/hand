package me.red9.hand

import android.Manifest
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.Settings
import android.view.KeyEvent
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipFile

/** Things the phone can do at once, without touching the screen. */
class Phone(private val s: HandService) {

    class AppInfo(val name: String, val pkg: String)

    private var cached: List<AppInfo> = emptyList()
    @Volatile private var cached_at = 0L

    /** An app came or went: what we knew is old. Their names take a moment to collect, so that is done before anyone asks. */
    fun forget_apps() { cached_at = 0; Hub.scope.launch { apps() } }

    @Synchronized fun apps(): List<AppInfo> {
        if (System.currentTimeMillis() - cached_at > 3600_000) {
            cached = s.packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .map { AppInfo(it.loadLabel(s.packageManager).toString(), it.activityInfo.packageName) }.distinctBy { it.pkg }.sortedBy { it.name.lowercase() }
            cached_at = System.currentTimeMillis()
        }
        return cached
    }

    /** Opens an app, a link or a settings page. Returns null when it worked, else what to do instead. */
    fun open(what: String, show: Boolean = false): String? {
        this.show = show
        val w = what.trim().trim('"', '.')
        if (Match.is_link(w)) return go(Intent(Intent.ACTION_VIEW, Uri.parse(if ("://" in w || w.startsWith("tel:") || w.startsWith("mailto:") || w.startsWith("geo:")) w else "https://$w")), w)
        val low = w.lowercase()
        val exact = apps().firstOrNull { it.name.equals(w, true) || it.pkg == w }
        if (exact == null && "setting" in low || low in SETTINGS || low == "settings") {
            val page = low.replace(Regex("\\b(the|open|settings?|page|for|of|in)\\b"), " ").replace(Regex("\\s+"), " ").trim()
            if (Regex("(your |my |its )?(own )?(hand|own|yours?)( app)?").matches(page)) return go(Intent(s, MainActivity::class.java).putExtra("settings", true), "hand settings")
            val key = if (page.isEmpty()) "" else if (page in SETTINGS) page else Match.best(page, SETTINGS.keys.filter { it.isNotEmpty() })
            if (key != null) return go(Intent(SETTINGS[key]).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK), w)
            // "whatsapp settings": the page about that app
            Match.best(page, apps().map { it.name })?.let { n -> return go(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + apps().first { it.name == n }.pkg)), w) }
            return go(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TASK), w)
        }
        val hit = exact ?: Match.best(w, apps().map { it.name })?.let { n -> apps().first { it.name == n } }
            ?: return "No app called \"$w\" is on this phone. Closest: ${Match.near(w, apps().map { it.name }, 6).joinToString()}. To install it, open \"Play Store\"."
        val i = s.packageManager.getLaunchIntentForPackage(hit.pkg) ?: return "\"${hit.name}\" cannot be opened."
        return go(i, hit.name)
    }

    /** The next thing is opened for them to see. */
    private var show = false
    private var early = ""
    private var early_at = 0L
    /** This will be needed in a moment, so it is opened now. False when that is known already. When it is then asked for, it is there, see [ahead]. */
    fun early(what: String): Boolean {
        if (what.equals(early, true) && SystemClock.uptimeMillis() - early_at < 20_000) return false
        early = what; early_at = SystemClock.uptimeMillis(); target = null
        return true
    }
    /** Something was opened ahead just now. */
    val opening get() = early.isNotEmpty() && SystemClock.uptimeMillis() - early_at < 5000
    /** When this was opened ahead, if it was, and nothing else since. */
    fun ahead(what: String): Long? = early_at.takeIf { what.trim().equals(early, true) && SystemClock.uptimeMillis() - it < 20_000 && target != null && s.top_root()?.packageName == target }.also { early = "" }

    /** The app the last open() is heading for. */
    var target: String? = null
        private set

    private fun go(i: Intent, name: String): String? =
        runCatching {
            target = i.component?.packageName ?: i.resolveActivity(s.packageManager)?.packageName?.takeIf { it != "android" }
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_NO_ANIMATION)
            // an app can only be in one place, so what they are using is never taken away from them
            val far = if (show || target == s.packageName || target != null && target == s.theirs()) 0 else Far.up()
            s.at = far; show = false
            if (far == 0 && !Far.ready || !Far.start(i, far == 0)) { s.at = 0; s.startActivity(i) }
        }.exceptionOrNull()?.let { "Nothing on this phone can open \"$name\"." }

    fun volume(v: String): String {
        val am = s.getSystemService(AudioManager::class.java)
        val streams = if (Hub.call.value != Call.OFF) listOf(AudioManager.STREAM_MUSIC, AudioManager.STREAM_VOICE_CALL) else listOf(AudioManager.STREAM_MUSIC)
        var now = 0
        for (st in streams) {
            val max = am.getStreamMaxVolume(st)
            val cur = am.getStreamVolume(st)
            val to = when (v.lowercase().trim()) { "up" -> cur + maxOf(1, max / 5); "down" -> cur - maxOf(1, max / 5); "mute", "off" -> 0; "max" -> max; else -> Math.round((v.filter(Char::isDigit).toIntOrNull() ?: return "Give volume 0 to 100, up, down or mute.") * max / 100f) }
            runCatching { am.setStreamVolume(st, to.coerceIn(am.getStreamMinVolume(st), max), 0) }
            if (st == AudioManager.STREAM_MUSIC) now = am.getStreamVolume(st) * 100 / max
        }
        return "Volume is now $now of 100."
    }

    fun torch(on: Boolean): String {
        val cm = s.getSystemService(CameraManager::class.java)
        val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true } ?: return "This phone has no torch."
        return runCatching { cm.setTorchMode(id, on); "Torch is ${if (on) "on" else "off"}." }.getOrElse { "The torch is busy (the camera may be open)." }
    }

    suspend fun media(key: Int): String {
        val am = s.getSystemService(AudioManager::class.java)
        am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, key)); am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, key))
        val stop = key == KeyEvent.KEYCODE_MEDIA_PAUSE
        for (i in 1..20) { delay(100); if (am.isMusicActive != stop && i > 3) break }
        return if (stop) (if (am.isMusicActive) "Pressed pause, but something is still playing." else "Paused.")
        else if (am.isMusicActive) "It is playing." else "Pressed it, but nothing is playing. Open the music or video app and start something there."
    }

    /** Opens the phone's own new-contact form, already filled in, so it lands in the account Ed normally saves to. */
    fun add_contact(v: String): String? {
        val (name, number) = Match.contact(v) ?: return "Give a name and a number, like \"Bola, 08031234567\"."
        return go(Intent(Intent.ACTION_INSERT, ContactsContract.Contacts.CONTENT_URI).putExtra(ContactsContract.Intents.Insert.NAME, name).putExtra(ContactsContract.Intents.Insert.PHONE, number), "new contact")
    }

    /** null when we are not allowed to look. */
    fun has_contact(v: String): Boolean? {
        if (!s.hasPerm(Manifest.permission.READ_CONTACTS)) return null
        val (name, number) = Match.contact(v) ?: return false
        fun tail(t: String) = t.filter(Char::isDigit).takeLast(9)
        return contacts(name).any { tail(it.second) == tail(number) }
    }

    suspend fun alarm(v: String): String {
        val (h, m, label) = Match.clock(v) ?: return "Give a time like 07:30, or 7:30 pm wake up."
        return ask_clock(Intent(AlarmClock.ACTION_SET_ALARM).putExtra(AlarmClock.EXTRA_HOUR, h).putExtra(AlarmClock.EXTRA_MINUTES, m).putExtra(AlarmClock.EXTRA_MESSAGE, label.ifEmpty { "hand" }), "Alarm set for %02d:%02d.".format(h, m))
    }

    suspend fun timer(v: String): String {
        val sec = Match.seconds(v) ?: return "Give a length like 10 minutes or 1 hour 30 minutes."
        return ask_clock(Intent(AlarmClock.ACTION_SET_TIMER).putExtra(AlarmClock.EXTRA_LENGTH, sec), "Timer set for ${v.trim()}.")
    }

    /** Clock apps drop a second request that lands on top of the first, so each gets its own task, and only the clock's own message counts as done. */
    private suspend fun ask_clock(i: Intent, done: String): String {
        val t = SystemClock.uptimeMillis()
        val at = s.at
        go(i.putExtra(AlarmClock.EXTRA_SKIP_UI, true).addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK), "clock").also { s.at = at }?.let { return it }
        while (SystemClock.uptimeMillis() - t < 3000) { if ((spoke_at() ?: 0) >= t) return done; delay(40) }
        return "The clock app was asked, but it did not say it worked. Open Clock and check."
    }

    private fun spoke_at() = target?.let { s.spoke[it] }

    fun contacts(name: String): List<Pair<String, String>> {
        if (!s.hasPerm(Manifest.permission.READ_CONTACTS)) return emptyList()
        val out = LinkedHashMap<String, Pair<String, String>>()
        val uri = Uri.withAppendedPath(ContactsContract.CommonDataKinds.Phone.CONTENT_FILTER_URI, Uri.encode(name))
        s.contentResolver.query(uri, arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER), null, null, null)?.use {
            while (it.moveToNext() && out.size < 12) { val num = it.getString(1).orEmpty(); out.putIfAbsent(num.filter(Char::isDigit).takeLast(9), it.getString(0).orEmpty() to num) }
        }
        return out.values.toList()
    }

    suspend fun call(who: String): String {
        var number = who.trim(); var name = who
        if (number.count(Char::isDigit) < 3) {
            if (!s.hasPerm(Manifest.permission.READ_CONTACTS)) return "Contacts are not allowed yet. Ask for the number, or use the Phone app on screen."
            val c = contacts(who)
            val pick = c.singleOrNull() ?: c.singleOrNull { it.first.equals(who.trim(), true) }
                ?: return if (c.isEmpty()) "No contact called \"$who\"." else "Which one? ${c.joinToString("; ") { "${it.first} ${it.second}" }}. Call again with the number."
            name = pick.first; number = pick.second
        }
        val direct = s.hasPerm(Manifest.permission.CALL_PHONE)
        show = true // a call is theirs to hold
        go(Intent(if (direct) Intent.ACTION_CALL else Intent.ACTION_DIAL, Uri.fromParts("tel", number, null)), "phone")?.let { return it }
        if (!direct) { delay(800); return "The number is on the dial pad. Tap the call button to ring $name." }
        val am = s.getSystemService(AudioManager::class.java)
        for (i in 1..40) { if (am.mode == AudioManager.MODE_IN_CALL) return "Calling $name."; delay(100) }
        return "The call to $name has not started yet. The phone may be asking which SIM to use, so look at the screen."
    }

    fun notifications(): String = synchronized(s.notes) {
        if (s.notes.isEmpty()) "No notifications have come in since hand was turned on. For older ones: phone(\"notifications_panel\")."
        else s.notes.take(20).mapIndexed { i, n -> "(${i + 1}) ${n.app}, ${ago(n.at)}: ${n.text.take(300)}" + if (reply_action(n) != null) " [can reply]" else "" }.joinToString("\n")
    }

    private fun reply_action(n: HandService.Note) = n.n?.actions?.firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }

    /** Answers a message straight from its notification, without opening the app. */
    fun reply(v: String): String {
        val m = Regex("^\\s*\\(?(\\d+)\\)?\\s*[:,\\- ]\\s*(.+)$", RegexOption.DOT_MATCHES_ALL).find(v) ?: return "Give it like this: 1: your reply. The number comes from phone(\"notifications\")."
        val note = synchronized(s.notes) { s.notes.getOrNull(m.groupValues[1].toInt() - 1) } ?: return "No notification with that number. Call phone(\"notifications\") again."
        val a = reply_action(note) ?: return "That notification cannot be answered from here. Open ${note.app} instead."
        val i = Intent()
        RemoteInput.addResultsToIntent(a.remoteInputs, i, Bundle().apply { a.remoteInputs.forEach { putCharSequence(it.resultKey, m.groupValues[2].trim()) } })
        return runCatching { a.actionIntent.send(s, 0, i); "Replied to ${note.text.substringBefore(':').take(60)} on ${note.app}." }
            .getOrElse { if (it is PendingIntent.CanceledException) "That notification is gone. Open ${note.app} instead." else "Reply failed. Open ${note.app} instead." }
    }

    private fun ago(t: Long): String { val m = (System.currentTimeMillis() - t) / 60_000; return if (m < 1) "now" else if (m < 60) "$m min ago" else "${m / 60} h ago" }

    fun info(): String {
        val b = s.getSystemService(BatteryManager::class.java)
        val cm = s.getSystemService(ConnectivityManager::class.java)
        val c = cm.getNetworkCapabilities(cm.activeNetwork)
        val net = when { c == null -> "offline"; c.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "on wi-fi"; else -> "on mobile data" }
        val next = s.getSystemService(AlarmManager::class.java).nextAlarmClock?.triggerTime?.let { SimpleDateFormat("EEE HH:mm", Locale.US).format(Date(it)) } ?: "none"
        val free = Environment.getDataDirectory().usableSpace / 1_000_000_000
        return "${now()}. Battery ${b.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)}%${if (b.isCharging) ", charging" else ""}. $net. Next alarm: $next. Free storage: $free GB."
    }

    fun battery(): String = s.getSystemService(BatteryManager::class.java).let { "Your battery is at ${it.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)} percent${if (it.isCharging) " and charging" else ""}." }

    /** The same numbers as in the settings. */
    fun storage(): String = s.getSystemService(android.app.usage.StorageStatsManager::class.java).let { m ->
        val all = m.getTotalBytes(android.os.storage.StorageManager.UUID_DEFAULT); val free = m.getFreeBytes(android.os.storage.StorageManager.UUID_DEFAULT)
        "You have ${String.format(Locale.US, if (free < 10_000_000_000) "%.1f" else "%.0f", free / 1e9)} of ${all / 1_000_000_000} gigabytes left." }

    fun next_alarm(): String = s.getSystemService(AlarmManager::class.java).nextAlarmClock?.triggerTime?.let { "Your next alarm is ${SimpleDateFormat("EEEE 'at' h:mm a", Locale.ENGLISH).format(Date(it))}." } ?: "No alarm is set."

    fun now(): String = SimpleDateFormat("EEEE d MMMM yyyy, HH:mm", Locale.US).format(Date())
    fun model(): String = "${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}, Android ${android.os.Build.VERSION.RELEASE}"

    /** Reads a web page as plain text without opening a browser. */
    fun web(url: String): String {
        val r = Request.Builder().url(if ("://" in url) url else "https://$url").header("User-Agent", "Mozilla/5.0 (Linux; Android 15) AppleWebKit/537.36 Chrome/140 Mobile Safari/537.36").build()
        return runCatching {
            Hub.http.newCall(r).execute().use { a ->
                if (!a.isSuccessful) return "The page answered with error ${a.code}. Open it on screen instead: phone(\"open\", \"$url\")."
                val t = Match.plain(a.body?.source()?.let { it.request(1_500_000); it.buffer.clone().readUtf8(minOf(it.buffer.size, 1_500_000)) }.orEmpty())
                if (t.length < 80) "The page has almost no plain text. Open it on screen instead: phone(\"open\", \"$url\")." else t.take(9000)
            }
        }.getOrElse { "Could not load it (${it.message}). Check the internet, or open it on screen." }
    }

    fun search(q: String): String = web("https://html.duckduckgo.com/html/?q=" + URLEncoder.encode(q, "UTF-8")).substringAfter("Past Year", "").trim()
        .ifEmpty { "Search gave nothing. Open it on screen instead: phone(\"open\", \"https://www.google.com/search?q=${URLEncoder.encode(q, "UTF-8")}\")." }.take(5000)

    // ---- files ----

    private val home: File get() = Environment.getExternalStorageDirectory()
    private fun can_read() = Environment.isExternalStorageManager()

    fun find_files(q: String): String {
        if (!can_read()) return NO_FILES
        val words = q.lowercase().split(Regex("[\\s_\\-]+")).filter { it.isNotEmpty() }
        val hits = home.walkTopDown().onEnter { it.name != "Android" && !it.name.startsWith(".") }.filter { f -> f.isFile && words.all { it in f.name.lowercase() } }.take(4000).sortedByDescending { it.lastModified() }.take(25).toList()
        return if (hits.isEmpty()) "No file with \"$q\" in its name." else hits.joinToString("\n") { "${it.path} (${it.length() / 1024} KB, ${SimpleDateFormat("d MMM yyyy", Locale.US).format(Date(it.lastModified()))})" }
    }

    /** Text of any common file. PDFs and pictures come back as images for the model to see. */
    fun read_file(path: String): Out {
        val f = File(path.trim().trim('"')).let { if (it.isAbsolute) it else File(home, it.path) }
        if (!f.path.startsWith(s.filesDir.path) && !can_read()) return Out(NO_FILES)
        if (!f.exists()) return Out("No file at ${f.path}. Use find_files(name) to get the exact path.")
        if (f.isDirectory) return Out(f.listFiles().orEmpty().sortedByDescending { it.lastModified() }.take(60).joinToString("\n") { it.path + if (it.isDirectory) "/" else "" }.ifEmpty { "Empty folder." })
        return runCatching {
            when (f.extension.lowercase()) {
                "pdf" -> pdf(f)
                "docx", "xlsx", "pptx", "odt", "epub" -> Out(office(f).take(TEXT_MAX))
                "jpg", "jpeg", "png", "webp", "heic", "gif", "bmp" -> Out("Picture: ${f.name}", listOf(Pics.shrink(f.readBytes())))
                else -> {
                    val b = f.inputStream().use { it.readNBytes(TEXT_MAX * 2) }
                    if (b.take(2000).count { it.toInt() == 0 } > 3) Out("${f.name} is not a text file. Open it on screen instead.") else Out(String(b).take(TEXT_MAX))
                }
            }
        }.getOrElse { Out("Could not read ${f.name}: ${it.message}") }
    }

    private fun pdf(f: File): Out {
        val pages = ArrayList<ByteArray>()
        val total: Int
        PdfRenderer(ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)).use { r ->
            total = r.pageCount
            for (i in 0 until minOf(total, 10)) r.openPage(i).use { p ->
                val k = 1100f / p.width
                val b = Bitmap.createBitmap(1100, (p.height * k).toInt(), Bitmap.Config.ARGB_8888).apply { eraseColor(-1) }
                p.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                pages += ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 70, it) }.toByteArray()
                b.recycle()
            }
        }
        return Out("${f.name}: $total pages." + if (total > 10) " Showing the first 10." else "", pages)
    }

    private fun office(f: File): String = ZipFile(f).use { z ->
        z.entries().asSequence().filter { Regex("(document|sharedStrings|slide\\d+|content)\\.xml$|\\.x?html$").containsMatchIn(it.name) }.sortedBy { it.name }
            .joinToString("\n") { e -> Match.plain(z.getInputStream(e).bufferedReader().readText().replace(Regex("</(w:p|si|a:p|text:p)>"), "\n")) }
    }

    companion object {
        const val TEXT_MAX = 14_000
        const val NO_FILES = "hand is not allowed to read files yet. Tell the user to open the hand app and turn on \"files\"."
        val SETTINGS = mapOf(
            "" to Settings.ACTION_SETTINGS, "wifi" to Settings.ACTION_WIFI_SETTINGS, "wi-fi" to Settings.ACTION_WIFI_SETTINGS, "internet" to Settings.ACTION_WIRELESS_SETTINGS,
            "bluetooth" to Settings.ACTION_BLUETOOTH_SETTINGS, "airplane mode" to Settings.ACTION_AIRPLANE_MODE_SETTINGS, "mobile data" to Settings.ACTION_DATA_ROAMING_SETTINGS, "data usage" to Settings.ACTION_DATA_USAGE_SETTINGS,
            "display" to Settings.ACTION_DISPLAY_SETTINGS, "sound" to Settings.ACTION_SOUND_SETTINGS, "battery" to Intent.ACTION_POWER_USAGE_SUMMARY, "storage" to Settings.ACTION_INTERNAL_STORAGE_SETTINGS,
            "apps" to Settings.ACTION_APPLICATION_SETTINGS, "location" to Settings.ACTION_LOCATION_SOURCE_SETTINGS, "security" to Settings.ACTION_SECURITY_SETTINGS, "privacy" to Settings.ACTION_PRIVACY_SETTINGS,
            "date" to Settings.ACTION_DATE_SETTINGS, "language" to Settings.ACTION_LOCALE_SETTINGS, "keyboard" to Settings.ACTION_INPUT_METHOD_SETTINGS, "accessibility" to Settings.ACTION_ACCESSIBILITY_SETTINGS,
            "notifications" to Settings.ACTION_ALL_APPS_NOTIFICATION_SETTINGS, "do not disturb" to Settings.ACTION_ZEN_MODE_PRIORITY_SETTINGS, "nfc" to Settings.ACTION_NFC_SETTINGS, "vpn" to Settings.ACTION_VPN_SETTINGS,
            "accounts" to Settings.ACTION_SYNC_SETTINGS, "about phone" to Settings.ACTION_DEVICE_INFO_SETTINGS, "developer" to Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS,
            "brightness" to Settings.ACTION_DISPLAY_SETTINGS, "screen timeout" to Settings.ACTION_DISPLAY_SETTINGS, "font size" to Settings.ACTION_DISPLAY_SETTINGS, "dark theme" to "android.settings.DARK_THEME_SETTINGS", "dark mode" to "android.settings.DARK_THEME_SETTINGS",
            "night light" to Settings.ACTION_NIGHT_DISPLAY_SETTINGS, "battery saver" to Settings.ACTION_BATTERY_SAVER_SETTINGS, "hotspot" to "com.android.settings.TETHER_SETTINGS", "default apps" to Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS,
            "ringtone" to Settings.ACTION_SOUND_SETTINGS, "volume" to Settings.ACTION_SOUND_SETTINGS, "cast" to Settings.ACTION_CAST_SETTINGS, "wallpaper" to Intent.ACTION_SET_WALLPAPER, "home app" to Settings.ACTION_HOME_SETTINGS,
        )
    }
}
