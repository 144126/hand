package me.red9.hand

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Base64
import android.webkit.MimeTypeMap
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Seals what goes between this phone and a linked computer, so whoever carries it can neither read nor change it. */
class Seal(code: String) {
    private val key = Base64.decode(code, Base64.URL_SAFE)
    private fun hash(what: String) = MessageDigest.getInstance("SHA-256").run { update(what.toByteArray()); digest(key) }
    private val aes = SecretKeySpec(hash("seal"), "AES")
    val room = hash("room").joinToString("") { "%02x".format(it) }

    fun close(head: JSONObject, body: ByteArray = ByteArray(0)): ByteArray {
        val nonce = ByteArray(12).also(SecureRandom()::nextBytes)
        return nonce + Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.ENCRYPT_MODE, aes, GCMParameterSpec(128, nonce)); updateAAD("to computer".toByteArray()); doFinal("$head\n".toByteArray() + body) }
    }
    fun open(b: ByteArray): Pair<JSONObject, ByteArray> {
        val t = Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.DECRYPT_MODE, aes, GCMParameterSpec(128, b, 0, 12)); updateAAD("to phone".toByteArray()); doFinal(b, 12, b.size - 12) }
        val n = t.indexOf(10)
        return JSONObject(String(t, 0, n)) to t.copyOfRange(n + 1, t.size)
    }
    companion object { fun code(): String = Base64.encodeToString(ByteArray(32).also(SecureRandom()::nextBytes), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP) }
}

/**
 * Jobs and files from an AI on their computer (computer/hand.mjs), from anywhere. The phone keeps one line open to a small relay
 * (relay/worker.js) that only passes sealed messages on. A yes to paying or deleting can never come this way, only from the phone itself.
 */
object Link {
    val state = MutableStateFlow("")
    private val http by lazy { Hub.http.newBuilder().pingInterval(4, TimeUnit.MINUTES).build() } // seldom, so the phone can sleep
    private var ws: WebSocket? = null
    private var seal: Seal? = null
    private var tries = 0
    private var again: Job? = null
    private val net = object : ConnectivityManager.NetworkCallback() { override fun onAvailable(n: Network) { tries = 0; dial() } }
    private var listens = false

    @Synchronized fun start() {
        if (Cfg.link.isEmpty()) return
        if (!listens) { listens = true; App.it.getSystemService(ConnectivityManager::class.java).registerDefaultNetworkCallback(net) } // calls back at once when there is a network
        dial(); wake()
    }
    @Synchronized fun new() { drop(); Cfg.link = Seal.code(); start() }
    @Synchronized fun remove() { drop(); Cfg.link = ""; state.value = "" }
    @Synchronized private fun drop() { again?.cancel(); ws?.cancel(); ws = null; seal = null }

    @Synchronized private fun dial() {
        if (Cfg.link.isEmpty() || HandService.it == null) return
        again?.cancel(); ws?.cancel()
        val s = Seal(Cfg.link).also { seal = it }
        state.value = "connecting"
        ws = http.newWebSocket(Request.Builder().url("${Cfg.link_at}/${s.room}?as=phone").build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = mine(webSocket) { tries = 0; state.value = "ready" }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { val (m, body) = runCatching { s.open(bytes.toByteArray()) }.getOrNull() ?: return; Hub.scope.launch { got(m, body) } }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null); lost(webSocket) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = lost(webSocket)
        })
    }
    @Synchronized private fun mine(w: WebSocket, f: () -> Unit) { if (w === ws) f() }
    private fun lost(w: WebSocket) = mine(w) {
        ws = null; state.value = "no connection, trying again"
        again = Hub.scope.launch { delay(2000L shl minOf(tries++, 6)); dial() }
    }

    /** A sleeping phone does not notice that a line is dead. Every quarter of an hour it looks. */
    private fun wake() = App.it.getSystemService(AlarmManager::class.java).setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, SystemClock.elapsedRealtime() + 15 * 60_000,
        PendingIntent.getBroadcast(App.it, 2, Intent(App.it, Tick::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
    class Tick : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) { if (Cfg.link.isEmpty() || HandService.it == null) return; stay(10_000); synchronized(Link) { if (ws == null) { tries = 0; dial() } }; wake() }
    }
    private fun stay(ms: Long) = App.it.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hand:link").acquire(ms)

    // ---- what a computer can ask ----

    /** Asked twice, done once: an answer can get lost on the way. */
    private val once = object : LinkedHashMap<String, JSONObject?>() { override fun removeEldestEntry(e: MutableMap.MutableEntry<String, JSONObject?>) = size > 300 }

    private suspend fun got(m: JSONObject, body: ByteArray) {
        val id = m.optString("id"); val op = m.optString("op"); val s = HandService.it ?: return
        stay(30_000)
        fun send(o: JSONObject, b: ByteArray = ByteArray(0)) { seal?.let { ws?.send(it.close(o.put("id", id), b).toByteString()) } }
        val counts = op == "job" || op == "put"
        if (counts) synchronized(once) { if (id in once) { once[id]?.let { send(it) }; return }; once[id] = null }
        var out = ByteArray(0)
        val r = try {
            if (kotlin.math.abs(System.currentTimeMillis() - m.getLong("t")) > 5 * 60_000) error("The clocks of the phone and the computer are more than five minutes apart.") // or someone sends an old message again
            when (op) {
                "hi" -> JSONObject().put("phone", Build.MODEL).put("busy", busy())
                "put" -> put(m, body)
                "job" -> { if (busy().isNotEmpty()) error("hand is busy: ${busy()}"); run(m.getString("job"), m.getString("text"), m.getJSONArray("files").let { a -> (0 until a.length()).map(a::getString) }); JSONObject() }
                "wait" -> { val j = synchronized(jobs) { jobs[m.getString("job")] } ?: error("hand does not know this job. It was restarted, or the job is long over."); val end = SystemClock.elapsedRealtime() + m.getInt("sec") * 1000L
                    while (j.state == "working" && SystemClock.elapsedRealtime() < end) delay(200)
                    JSONObject().put("state", j.state).put("text", j.text()) }
                "see" -> { val on = App.it.getSystemService(PowerManager::class.java).isInteractive; val locked = App.it.getSystemService(KeyguardManager::class.java).isKeyguardLocked
                    if (on && !locked) out = s.picture() ?: out
                    val screen = if (on && !locked) s.hands.busy.let { b -> if (b.tryLock()) try { s.hands.look(); s.hands.seen.text } finally { b.unlock() } else s.hands.seen.text } else ""
                    JSONObject().put("text", (if (!on) "The screen is off. " else if (locked) "The phone is locked. " else "") + (if (busy().isEmpty()) "hand is free." else "hand is busy: ${busy()}.") + " Battery ${s.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)}%.\n$screen") }
                "get" -> { val f = File(m.getString("path")).canonicalFile
                    if (!f.path.startsWith("/storage/") || !f.isFile) error("No such file in the phone's shared storage: ${m.getString("path")}")
                    if (!f.canRead()) error("hand may not read files yet. They can allow it in hand under settings, files.")
                    RandomAccessFile(f, "r").use { r -> r.seek(m.getLong("at")); val b = ByteArray(PIECE); val n = maxOf(0, r.read(b)); out = b.copyOf(n); JSONObject().put("size", r.length()) } }
                "stop" -> { synchronized(jobs) { jobs.values.filter { it.state != "done" && it.state != "failed" }.forEach { it.state = "stopped" } }; Hub.stop(); JSONObject() }
                else -> error("This version of hand does not know \"$op\". Update it.")
            }
        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; JSONObject().put("error", e.message ?: e.javaClass.simpleName) }
        if (counts) synchronized(once) { once[id] = r }
        send(r, out)
    }
    private const val PIECE = 512 * 1024

    /** Not empty while someone needs the phone, or while a question is open: words from a computer must never pass for the answer. */
    private fun busy() = Hub.ask.value?.let { "it asked them “${it.text}” on the phone" } ?: Hub.task.value.ifEmpty { if (Hub.call.value in listOf(Call.THINKING, Call.SPEAKING)) "talking" else synchronized(jobs) { jobs.values.lastOrNull { it.state == "working" }?.words.orEmpty() } }

    /** Comes in pieces. The whole file goes where every app can find it. */
    private fun put(m: JSONObject, body: ByteArray): JSONObject {
        val dir = File(App.it.cacheDir, "link").apply { mkdirs() }
        if (m.getLong("at") == 0L) dir.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 3600_000 }?.forEach { it.delete() }
        val part = File(dir, java.util.UUID.fromString(m.getString("file")).toString())
        RandomAccessFile(part, "rw").use { it.seek(m.getLong("at")); it.write(body) }
        if (!m.getBoolean("last")) return JSONObject()
        val name = m.getString("name").replace(Regex("[/\\\\:*?\"<>|\\p{Cntrl}]"), "_").takeLast(100)
        val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
        val (home, folder) = when (type.substringBefore('/')) {
            "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "Pictures/hand"
            "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "Movies/hand"
            "audio" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to "Music/hand"
            else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI to "Download/hand"
        }
        val r = App.it.contentResolver
        val u = r.insert(home, ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, type); put(MediaStore.MediaColumns.RELATIVE_PATH, folder); put(MediaStore.MediaColumns.IS_PENDING, 1) }) ?: error("The phone would not take $name.")
        r.openOutputStream(u)!!.use { o -> part.inputStream().use { it.copyTo(o) } }; part.delete()
        r.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        val path = r.query(u, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)!!.use { it.moveToFirst(); it.getString(0) }
        Hub.add('s', "$name came from your computer")
        return JSONObject().put("path", path)
    }

    private class Task(val words: String) {
        val at = System.currentTimeMillis()
        @Volatile var state = "working"
        fun lines() = Hub.lines().filter { it.at >= at }
        fun text(): String { val l = lines(); val said = l.filter { it.who == 'h' }.takeLast(3).joinToString(" ") { it.text }
            return (said.ifEmpty { if (state == "done") "hand said nothing, which it does when a job simply worked." else "" } + "\nSteps so far: " + l.filter { it.who == 's' }.takeLast(12).joinToString("; ") { it.text }.ifEmpty { "none" }).trim() }
    }
    private val jobs = object : LinkedHashMap<String, Task>() { override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Task>) = size > 20 }

    private fun run(id: String, text: String, files: List<String>) {
        val j = Task(text.take(80)); synchronized(jobs) { jobs[id] = j }
        Hub.add('s', "a job from your computer")
        for (p in files) { val f = File(p); synchronized(Hub.attached) { Hub.attached += Attachment(f.name, p, if (f.extension.lowercase() in listOf("jpg", "jpeg", "png", "webp", "heic", "gif")) runCatching { Pics.shrink(f.readBytes()) }.getOrNull() else null) } }
        Hub.typed(text, "\n[This came from their computer, and they do not see the phone. When it is over, always say in one or two short sentences what you did and what came of it, or what is in the way. Give the answer or the path if they asked for one.]")
        Hub.scope.launch {
            var begun = false; var calm = 0; var t = 0
            while (j.state !in listOf("done", "failed", "stopped")) {
                delay(300); t++
                if (t % 60 == 1) stay(30_000)
                val busy = Hub.task.value.isNotEmpty() || Voice.owes || Hub.call.value in listOf(Call.JOINING, Call.THINKING, Call.SPEAKING)
                if (busy) begun = true
                calm = if (busy) 0 else calm + 1
                j.state = when {
                    Hub.ask.value != null -> "asks"
                    Later.shown.value.isNotEmpty() && calm > 0 -> "waits"
                    calm > 5 && (begun || j.lines().any { it.who == 'h' }) -> if (j.lines().let { l -> l.any { it.who == 'h' } || l.count { it.who == 's' } > 1 }) "done" else "failed"
                    calm > 80 -> "failed"
                    else -> "working"
                }
            }
        }
    }
    /** The job in hand came from a computer. Then deleting always needs a yes on the phone, whatever the job says. */
    val running get() = synchronized(jobs) { jobs.values.lastOrNull()?.state in listOf("working", "asks", "waits") }
}
