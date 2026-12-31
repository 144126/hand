package me.red9.hand

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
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
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/** Seals what goes between this phone and a linked computer, so whoever carries it can neither read nor change it. */
class Seal(private val aes: SecretKeySpec, val room: String) {
    constructor(code: String) : this(SecretKeySpec(hash("seal".toByteArray(), raw(code)), "AES"), hex(hash("room".toByteArray(), raw(code))))

    fun close(head: JSONObject, body: ByteArray = ByteArray(0)): ByteArray {
        val nonce = random(12)
        return nonce + Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.ENCRYPT_MODE, aes, GCMParameterSpec(128, nonce)); updateAAD("to computer".toByteArray()); doFinal("$head\n".toByteArray() + body) }
    }
    fun open(b: ByteArray): Pair<JSONObject, ByteArray> {
        val t = Cipher.getInstance("AES/GCM/NoPadding").run { init(Cipher.DECRYPT_MODE, aes, GCMParameterSpec(128, b, 0, 12)); updateAAD("to phone".toByteArray()); doFinal(b, 12, b.size - 12) }
        val n = t.indexOf(10)
        return JSONObject(String(t, 0, n)) to t.copyOfRange(n + 1, t.size)
    }
    companion object {
        fun hash(vararg b: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").run { b.forEach(::update); digest() }
        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        fun random(n: Int) = ByteArray(n).also(SecureRandom()::nextBytes)
        private fun raw(code: String) = Base64.decode(code, Base64.URL_SAFE)
        fun code(): String = Base64.encodeToString(random(32), Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
    }
}

/**
 * Lets a computer in, with a code that works once. Both sides make a fresh key (X25519), the code only proves who is who. So the relay
 * learns nothing, and a code that someone finds later opens nothing. The other half is computer/pair.go.
 */
private class Pairing(val code: String) {
    private val key: ByteArray = run { val d = MessageDigest.getInstance("SHA-256"); var h = Seal.hash("hand".toByteArray(), code.toByteArray()); repeat(200_000) { h = d.digest(h) }; h } // makes guessing dear
    val room = Seal.hex(Seal.hash("room".toByteArray(), key))
    private fun sign(who: String, vararg b: ByteArray) = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(Seal.hash("mac".toByteArray(), key), "HmacSHA256")); update(who.toByteArray()); b.forEach(::update); doFinal() }

    /** What the computer sent in, its name and our answer out. Null when it does not know the code. */
    fun answer(m: ByteArray): Pair<String, ByteArray>? {
        if (m.size < 64) return null
        val theirs = m.copyOf(32); val name = m.copyOfRange(64, m.size)
        if (!MessageDigest.isEqual(m.copyOfRange(32, 64), sign("computer", theirs, name))) return null
        val mine = KeyPairGenerator.getInstance("X25519").generateKeyPair()
        val pub = mine.public.encoded.takeLast(32).toByteArray()
        val both = KeyAgreement.getInstance("X25519").run { init(mine.private); doPhase(KeyFactory.getInstance("X25519").generatePublic(X509EncodedKeySpec(HEAD + theirs)), true); generateSecret() }
        val box = Seal(SecretKeySpec(Seal.hash("pair".toByteArray(), both, theirs, pub), "AES"), "").close(JSONObject().put("key", Cfg.link).put("phone", Build.MODEL))
        return String(name).filter { !it.isISOControl() }.take(40).ifEmpty { "a computer" } to pub + sign("phone", pub, theirs) + box
    }
    companion object {
        private val HEAD = byteArrayOf(0x30, 0x2a, 0x30, 5, 6, 3, 0x2b, 0x65, 0x6e, 3, 0x21, 0) // what Java wants in front of 32 bare bytes
        fun code(): String { val r = SecureRandom(); return String(CharArray(12) { "0123456789ABCDEFGHJKMNPQRSTVWXYZ"[r.nextInt(32)] }) }
    }
}

/**
 * Jobs and files from any AI agent on their computers (computer/), whatever does the thinking here. On the same wifi a computer talks straight
 * to this phone. From elsewhere both meet at a small relay (relay/worker.js) that only passes sealed messages on, and Google's push
 * wakes the phone for it, so no line is kept open and nothing runs in between. A yes to paying or deleting can never come this way.
 */
object Link {
    /** For the settings page. */
    val state = MutableStateFlow("")
    /** The open code, while one is on the screen. */
    val code = MutableStateFlow("")
    private val http by lazy { Hub.http.newBuilder().pingInterval(40, TimeUnit.SECONDS).build() } // only while a line is open
    private var ws: WebSocket? = null
    private var dialed_at = 0L
    @Volatile private var seal: Seal? = null
    private var tries = 0
    private var again: Job? = null
    private var rest: Job? = null
    /** No Google on this phone: nobody could wake it, so the line stays open for as long as Android lets it. */
    private val stays get() = Cfg.push.isEmpty()

    @Synchronized fun start() {
        if (Cfg.link.isEmpty()) { state.value = ""; return }
        seal = Seal(Cfg.link); state.value = "ready"
        listen(); ask_push()
        Hub.scope.launch { delay(4000); dial() } // by then the push address is here. the relay has to know it
    }
    /** Every linked computer is shut out: the key they have opens nothing any more. */
    @Synchronized fun remove() { stop_pairing(); ws?.send("forget"); val w = ws; ws = null; w?.close(1000, null); again?.cancel(); rest?.cancel(); door?.close(); door = null; seal = null; Cfg.link = ""; Cfg.linked = ""; state.value = "" }

    // ---- through the relay ----

    @Synchronized fun dial() {
        val s = seal ?: return
        if (ws != null || HandService.it == null) return
        again?.cancel(); dialed_at = SystemClock.elapsedRealtime()
        ws = http.newWebSocket(Request.Builder().url("${Cfg.link_at}/${s.room}?as=phone").build(), object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { tries = 0; if (Cfg.push.isNotEmpty()) webSocket.send("push https://fcm.googleapis.com/fcm/send/${Cfg.push}") }
            override fun onMessage(webSocket: WebSocket, text: String) { if (text == "alone") { stay(62_000); rest(60_000) } else if (text == "company") rest(10 * 60_000) }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) { rest(10 * 60_000); came(s, bytes.toByteArray()) { webSocket.send(it.toByteString()) } }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null); lost(webSocket) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { if (BuildConfig.DEBUG) android.util.Log.i("hand", "link: lost, $t"); lost(webSocket) }
        })
    }
    /** The relay only has us called when it cannot reach us. So a line we still think is open is dead, unless it is brand new. */
    @Synchronized private fun called() {
        if (ws != null && SystemClock.elapsedRealtime() - dialed_at > 5000) { val w = ws; ws = null; w?.cancel() }
        dial()
    }
    @Synchronized private fun rest(ms: Long) { rest?.cancel(); if (!stays) rest = Hub.scope.launch { delay(ms); synchronized(Link) { val w = ws; ws = null; w?.close(1000, "asleep") } } }
    @Synchronized private fun lost(w: WebSocket) {
        if (w !== ws) return
        ws = null
        if (tries < 3 || stays) again = Hub.scope.launch { delay(1000L shl minOf(tries++, 8)); dial() } else tries = 0 // the next push brings it back
    }

    /** Google Play services on this phone hold the push line anyway, for all apps. They give us an address on it, tied to our relay's key. */
    private fun ask_push() {
        val c = object : ServiceConnection {
            override fun onServiceConnected(n: ComponentName, b: IBinder) {
                val back = Messenger(Handler(Looper.getMainLooper()) { m ->
                    val r = m.data.getBundle("data")
                    if (BuildConfig.DEBUG) android.util.Log.i("hand", "link: push address ${r?.getString("registration_id")?.length} ${r?.getString("error")}")
                    r?.getString("registration_id")?.let(::pushed); runCatching { App.it.unbindService(this) }; true
                })
                val ask = Bundle().apply { putString("scope", "GCM"); for (k in listOf("sender", "subscription", "X-subscription")) putString(k, RELAY); for (k in listOf("subtype", "X-subtype")) putString(k, "wp:hand") }
                runCatching { Messenger(b).send(Message.obtain().apply { what = 1; arg1 = 1; replyTo = back; data = Bundle().apply { putBoolean("oneWay", false); putString("pkg", App.it.packageName); putBundle("data", ask) } }) }
            }
            override fun onServiceDisconnected(n: ComponentName) = Unit
        }
        runCatching { App.it.bindService(Intent("com.google.android.c2dm.intent.REGISTER").setPackage("com.google.android.gms"), c, Context.BIND_AUTO_CREATE) }
    }
    private fun pushed(t: String) { if (t != Cfg.push) { Cfg.push = t; dial() } }
    private const val RELAY = "BNapSH2hY-cyZ81lMuian2EOzsaePAThco4yMsRDVcQ3DTn5seNWUp5Ef9R7AD9efFluWy5Kgq-NxgYn8KtBncE"

    class Push : BroadcastReceiver() { // only Google Play services may call this, see the manifest
        override fun onReceive(c: Context, i: Intent) {
            if (BuildConfig.DEBUG) android.util.Log.i("hand", "link: ${i.action?.substringAfterLast('.')} ${i.getStringExtra("error").orEmpty()}")
            if (Cfg.link.isEmpty()) return
            if (i.action!!.endsWith("REGISTRATION")) ask_push() // the old address is no good any more
            else { stay(30_000); Hub.scope.launch { for (n in 1..50) { if (HandService.it != null) break; delay(100) }; called() } }
        }
    }
    private fun stay(ms: Long) = App.it.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hand:link").acquire(ms)

    // ---- straight from a computer on the same wifi: four bytes of length, then the sealed message ----

    private var door: ServerSocket? = null
    private val inside = AtomicInteger()
    private fun listen() {
        if (door != null) return
        val d = runCatching { ServerSocket(4263) }.getOrNull() ?: runCatching { ServerSocket(0) }.getOrNull() ?: return // 4263 is "hand" on the keys of a phone
        door = d
        thread(name = "door") { runCatching { while (true) { val c = d.accept(); if (inside.get() >= 8) c.close() else thread(name = "computer") { inside.incrementAndGet(); runCatching { c.use(::near) }; inside.decrementAndGet() } } } }
    }
    private fun near(c: Socket) {
        val s = seal ?: return
        c.soTimeout = 5000; c.tcpNoDelay = true
        val i = DataInputStream(BufferedInputStream(c.getInputStream(), 1 shl 16)); val o = DataOutputStream(c.getOutputStream())
        while (true) {
            val n = i.readInt(); if (n !in 29..(1 shl 20)) return
            val b = ByteArray(n).also(i::readFully)
            if (!came(s, b) { x -> runCatching { synchronized(o) { o.write(ByteArray(4) { (x.size shr (24 - 8 * it)).toByte() } + x); o.flush() } } }) return // it does not have the key
            c.soTimeout = 15 * 60_000
        }
    }
    /** Where a computer on the same wifi, cable or hotspot can find us. */
    private fun lan() = JSONArray(runCatching { NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback && !it.isPointToPoint && !it.name.startsWith("rmnet") }.flatMap { it.inetAddresses.toList() }.filter { it is Inet4Address && it.isSiteLocalAddress }.map { "${it.hostAddress}:${door!!.localPort}" }.take(3) }.getOrDefault(emptyList()))

    // ---- letting a new computer in ----

    private var pair: WebSocket? = null
    private var until: Job? = null
    fun new_code() {
        stop_pairing(); if (Cfg.link.isEmpty()) { Cfg.link = Seal.code(); start() }
        val c = Pairing.code(); code.value = c
        until = Hub.scope.launch {
            val p = Pairing(c)
            fun dial() { pair = http.newWebSocket(Request.Builder().url("${Cfg.link_at}/${p.room}?as=phone").build(), object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    val (name, m) = p.answer(bytes.toByteArray()) ?: return
                    webSocket.send(m.toByteString()); Cfg.linked = (Cfg.linked.split(", ") - name + name).filter { it.isNotEmpty() }.joinToString(", ")
                    Hub.add('s', "$name can give me jobs now"); Hub.scope.launch { delay(2000); stop_pairing() }
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { if (webSocket === pair && code.value == c) Hub.scope.launch { delay(2000); if (code.value == c) dial() } }
            }) }
            dial(); delay(10 * 60_000); stop_pairing()
        }
    }
    fun stop_pairing() { code.value = ""; val w = pair; pair = null; w?.close(1000, null); until?.cancel() }

    // ---- what a computer can ask ----

    /** Asked twice, done once: an answer can get lost on the way. */
    private val once = object : LinkedHashMap<String, JSONObject?>() { override fun removeEldestEntry(e: MutableMap.MutableEntry<String, JSONObject?>) = size > 500 }

    /** False when it was not sealed with our key. */
    private fun came(s: Seal, b: ByteArray, out: (ByteArray) -> Unit): Boolean {
        val (m, body) = runCatching { s.open(b) }.getOrNull() ?: return false
        Hub.scope.launch { got(m, body) { o, x -> out(s.close(o.put("id", m.optString("id")), x)) } }
        return true
    }

    private suspend fun got(m: JSONObject, body: ByteArray, send: (JSONObject, ByteArray) -> Unit) {
        val id = m.optString("id"); val op = m.optString("op"); val s = HandService.it ?: return
        stay(30_000)
        val none = ByteArray(0); var out = none
        val counts = op == "file" || op == "job"
        if (counts) synchronized(once) { if (id in once) { once[id]?.let { send(JSONObject(it.toString()), none) }; return }; once[id] = null }
        val r = try {
            if (kotlin.math.abs(System.currentTimeMillis() - m.getLong("t")) > 5 * 60_000) error("the clocks of the phone and the computer are more than five minutes apart") // or someone sends an old message again
            when (op) {
                "hi" -> JSONObject().put("phone", Build.MODEL).put("busy", busy()).put("lan", lan()).put("far", Far.ready)
                "piece" -> { RandomAccessFile(part(m), "rw").use { it.seek(m.getLong("at")); it.write(body) }; JSONObject() }
                "file" -> keep(m)
                "job" -> { if (busy().isNotEmpty()) error("hand is busy: ${busy()}"); run(m.getString("job"), m.getString("text"), m.getJSONArray("files").let { a -> (0 until a.length()).map(a::getString) }); JSONObject() }
                "wait" -> { if (synchronized(jobs) { m.getString("job") !in jobs }) error("hand does not know this job. It is long over, or hand was started again"); JSONObject() }
                "see" -> { val on = App.it.getSystemService(PowerManager::class.java).isInteractive; val locked = App.it.getSystemService(KeyguardManager::class.java).isKeyguardLocked
                    val seen = s.at != 0 || on && !locked // its own screen can be seen even while the phone is locked
                    if (seen) out = s.picture() ?: out
                    val screen = if (seen) s.hands.busy.let { b -> if (b.tryLock()) try { s.hands.look(); s.hands.seen.text } finally { b.unlock() } else s.hands.seen.text } else ""
                    JSONObject().put("text", (if (!on) "The screen is off. " else if (locked) "The phone is locked. " else "") + (if (busy().isEmpty()) "hand is free." else "hand is busy: ${busy()}.") + " Battery ${s.getSystemService(BatteryManager::class.java).getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)}%.\n$screen") }
                "get" -> { val f = File(m.getString("path")).canonicalFile
                    if (!f.path.startsWith("/storage/") || !f.isFile) error("there is no such file in the phone's shared storage: ${m.getString("path")}")
                    if (!f.canRead()) error("hand may not read files yet. They can allow it in hand's settings")
                    RandomAccessFile(f, "r").use { x -> x.seek(m.getLong("at")); val b = ByteArray(PIECE); var n = 0; while (n < PIECE) { val k = x.read(b, n, PIECE - n); if (k < 0) break; n += k }; out = b.copyOf(n); JSONObject().put("size", x.length()) } }
                "stop" -> { synchronized(jobs) { jobs.values.filter { !it.over }.forEach { it.state = "stopped" } }; Hub.stop(); JSONObject() }
                else -> error("this version of hand does not know \"$op\". Update the app")
            }
        } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; JSONObject().put("error", e.message ?: e.javaClass.simpleName) }
        if (counts) synchronized(once) { once[id] = JSONObject(r.toString()) }
        send(r, out)
        if (op != "job" && op != "wait" || r.has("error")) return
        // from here on it hears by itself when something changes
        val j = synchronized(jobs) { jobs[m.getString("job")] } ?: return
        var told = "working"
        while (true) { val now = j.state; if (now != told) { told = now; send(JSONObject().put("state", now).put("text", j.text()), none) }; if (j.over) return; delay(200) }
    }
    private const val PIECE = 512 * 1024

    /** Not empty while someone needs the phone, or while a question is open: words from a computer must never pass for the answer. */
    private fun busy() = Hub.ask.value?.let { "it asked them “${it.text}” on the phone" } ?: Hub.task.value.ifEmpty { if (Hub.call.value in listOf(Call.THINKING, Call.SPEAKING)) "talking" else synchronized(jobs) { jobs.values.lastOrNull { it.state == "working" }?.words.orEmpty() } }

    /** A file comes in pieces, in any order. */
    private fun part(m: JSONObject) = File(File(App.it.cacheDir, "link").apply { mkdirs() }, m.getString("file").also { require(it.matches(Regex("[0-9a-f]{32}"))) })

    /** All of it is here. It goes where every app can find it. */
    private fun keep(m: JSONObject): JSONObject {
        val part = part(m)
        if (part.length() != m.getLong("size")) error("the file did not arrive whole")
        val name = m.getString("name").replace(Regex("[/\\\\:*?\"<>|\\p{Cntrl}]"), "_").takeLast(100)
        val type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase()) ?: "application/octet-stream"
        val (home, folder) = when (type.substringBefore('/')) {
            "image" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "Pictures/hand"
            "video" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "Movies/hand"
            "audio" -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to "Music/hand"
            else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI to "Download/hand"
        }
        val r = App.it.contentResolver
        val u = r.insert(home, ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name); put(MediaStore.MediaColumns.MIME_TYPE, type); put(MediaStore.MediaColumns.RELATIVE_PATH, folder); put(MediaStore.MediaColumns.IS_PENDING, 1) }) ?: error("the phone would not take $name")
        r.openOutputStream(u)!!.use { o -> part.inputStream().use { it.copyTo(o) } }; part.delete()
        part.parentFile!!.listFiles()?.filter { it.lastModified() < System.currentTimeMillis() - 3600_000 }?.forEach { it.delete() } // what never became whole
        r.update(u, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
        val path = r.query(u, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)!!.use { it.moveToFirst(); it.getString(0) }
        Hub.add('s', "$name came from your computer")
        return JSONObject().put("path", path)
    }

    private class Task(val words: String) {
        val at = System.currentTimeMillis()
        @Volatile var state = "working"
        val over get() = state == "done" || state == "failed" || state == "stopped"
        fun lines() = Hub.lines().filter { it.at >= at }
        fun text(): String {
            Hub.ask.value?.let { return it.text }
            if (state == "waits") return Later.shown.value
            val l = lines(); val said = l.filter { it.who == 'h' }.takeLast(3).joinToString(" ") { it.text }
            val steps = l.filter { it.who == 's' }.drop(1).takeLast(12).joinToString("; ") { it.text }
            return if (state == "done" && said.isNotEmpty()) said else "$said\nWhat it did: ${steps.ifEmpty { "nothing" }}".trim()
        }
    }
    private val jobs = object : LinkedHashMap<String, Task>() { override fun removeEldestEntry(e: MutableMap.MutableEntry<String, Task>) = size > 20 }

    private fun run(id: String, text: String, files: List<String>) {
        val j = Task(text.take(80)); synchronized(jobs) { jobs[id] = j }; running = true
        Hub.add('s', "a job from your computer")
        for (p in files) { val f = File(p); synchronized(Hub.attached) { Hub.attached += Attachment(f.name, p, if (f.extension.lowercase() in listOf("jpg", "jpeg", "png", "webp", "heic", "gif")) runCatching { Pics.shrink(f.readBytes()) }.getOrNull() else null) } }
        Hub.typed(text, "\n[This came from their computer, and they do not see the phone. When it is over, always say in one or two short sentences what you did and what came of it, or what is in the way. Give the answer or the path if they asked for one.]")
        Hub.scope.launch {
            var begun = false; var calm = 0; var t = 0
            while (!j.over) {
                delay(300); t++
                if (t % 60 == 1) stay(30_000)
                val busy = Hub.task.value.isNotEmpty() || Voice.owes || Hub.call.value in listOf(Call.JOINING, Call.THINKING, Call.SPEAKING)
                if (busy) begun = true
                calm = if (busy) 0 else calm + 1
                val now = when {
                    Hub.ask.value != null -> "asks"
                    Later.shown.value.isNotEmpty() && calm > 0 -> "waits"
                    calm > 5 && (begun || j.lines().any { it.who == 'h' }) -> if (j.lines().let { l -> l.any { it.who == 'h' } || l.count { it.who == 's' } > 1 }) "done" else "failed"
                    calm > 80 -> "failed"
                    else -> "working"
                }
                if (!j.over) j.state = now
            }
        }
    }
    /** What is being done was asked for by a computer, and nobody at the phone has asked for anything since. Then deleting needs a yes on the phone, whatever the job says. */
    @Volatile var running = false
    fun here() { if (synchronized(jobs) { jobs.values.all { it.over } }) running = false }
}
