package me.red9.hand

import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.math.sqrt

/** libhand.so, see native/. */
object Native {
    fun interface Sink { fun got(pcm: ByteArray): Boolean }

    /** Old phones lack two steps of arithmetic that the voice is built on. */
    val ok by lazy {
        val cpu = runCatching { File("/proc/cpuinfo").readText() }.getOrDefault("")
        val arm = android.os.Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"
        (!arm || "asimddp" in cpu && "asimdhp" in cpu) && runCatching { System.loadLibrary("hand") }.isSuccess
    }

    @JvmStatic external fun open(dir: String): Long
    @JvmStatic external fun say(h: Long, voice: String, text: String, to: Sink)
    @JvmStatic external fun close(h: Long)
    @JvmStatic external fun terminal(args: Array<String>, vars: Array<String>, dir: String): LongArray
    @JvmStatic external fun end(pid: Int): Boolean
}

/** Phonon 4.5M by Gradium: a small voice that lives on the phone. No internet, no key, and the first sound is there in an instant. */
object Phonon {
    private val IDS = linkedMapOf("Tilly" to "4rdlkbxRv4m3UQTW", "Harper" to "4SZHfMpw-p46Ywgs", "Brooklyn" to "D6COLz20Hw7uh3UK", "Marlowe" to "Bla6SbVMczYnOhfK", "Freya" to "GgfEkEJtxZR7gnpy",
        "Sterling" to "6MFfc37kq0sBjBjy", "Reuben" to "CF0NgaMwHMMrHZn0", "Russell" to "_6Aslh2DxfmnRLmP", "Toby" to "dME3IWyZBvmh1n1q")
    val VOICES = IDS.keys.toList()
    private val voice get() = (IDS[Cfg.own_voice] ?: IDS.values.first()) + ".ba7a5a45@300"
    const val RATE = 24_000
    private val one = Executors.newSingleThreadExecutor { Thread(it, "phonon").apply { priority = Thread.MAX_PRIORITY } }
    @Volatile private var h = 0L
    private var rest: Job? = null
    @Volatile private var turn = 0

    /** Its files come with the app but have to lie open on the phone to be read. */
    private fun files(): String {
        val d = File(Hub.dir, "phonon")
        for (n in listOf("config.json", "tokenizer.json", "model.q8.gguf")) {
            val to = File(d, n); val size = App.it.assets.open("phonon/$n").use { it.available().toLong() }
            if (to.length() == size) continue
            d.mkdirs(); val part = File(d, "part")
            App.it.assets.open("phonon/$n").use { i -> part.outputStream().use { i.copyTo(it, 1 shl 16) } }
            part.renameTo(to)
        }
        return d.path
    }

    private fun wake(): Long {
        rest?.cancel()
        if (h == 0L) { val t = SystemClock.uptimeMillis(); Os.setenv("RAYON_NUM_THREADS", "2", true); h = Native.open(files()); if (BuildConfig.DEBUG) Log.i("hand", "phonon: awake after ${SystemClock.uptimeMillis() - t} ms") }
        return h
    }

    /** Loads it before the first words are there. */
    fun ready() = one.execute { runCatching { Native.say(wake(), voice, "") { true } }.onFailure { Log.w("hand", "phonon", it) } }

    /** Stops in the middle of a word. */
    fun hush() { turn++ }

    /** Gives the sound with the words that belong to it. over: all of it is made. It is not called after hush. */
    fun say(text: String, over: (IOException?) -> Unit) {
        val me = turn; val t = SystemClock.uptimeMillis()
        one.execute {
            val words = Regex("\\S+\\s*").findAll(text).map { it.value }.toList(); var next = 0; var bytes = 0L; var told = 0
            var bad: IOException? = null
            try {
                Native.say(wake(), voice, text) { pcm ->
                    // the words show up as they are said, at the speed people read out loud
                    val upto = (bytes / (RATE * 2f) * 15).toInt() + 1; val now = StringBuilder()
                    while (next < words.size && told < upto) { told += words[next].length; now.append(words[next++]) }
                    if (BuildConfig.DEBUG && bytes == 0L) Log.i("hand", "phonon: first sound after ${SystemClock.uptimeMillis() - t} ms")
                    bytes += pcm.size
                    if (me == turn) Voice.speak(pcm, now.toString())
                    me == turn
                }
                if (me == turn) Voice.speak(ByteArray(0), words.drop(next).joinToString("") + " ")
            } catch (e: IOException) { bad = e }
            if (BuildConfig.DEBUG) Log.i("hand", "phonon: ${bytes / 48} ms of sound in ${SystemClock.uptimeMillis() - t} ms")
            if (me == turn) over(bad)
        }
    }

    /** Gives its memory back a while after a call. */
    fun sleep() { rest?.cancel(); rest = Hub.scope.launch { delay(120_000); one.execute { if (h != 0L) { Native.close(h); h = 0 } } } }
}

/** What a terminal shows, as far as Claude Code's plain mode for screen readers needs it: lines, a cursor, and wiping. */
class Glass {
    private val rows = ArrayList<StringBuilder>().apply { add(StringBuilder()) }
    private var y = 0
    private var x = 0
    private val code = StringBuilder()
    private var mode = 0 // 0 plain, 1 after escape, 2 in a [ code, 3 in a ] title, 4 one more letter to skip

    @Synchronized fun feed(t: String) {
        for (c in t) when (mode) {
            1 -> mode = when (c) { '[' -> { code.setLength(0); 2 }; ']', 'P', '_', '^' -> 3; '(', ')', '#' -> 4; else -> 0 }
            2 -> if (c in '@'..'~') { mode = 0; act(c, code.toString()) } else code.append(c)
            3 -> if (c == '\u0007') mode = 0 else if (c == '\u001b') mode = 1
            4 -> mode = 0
            else -> when (c) {
                '\u001b' -> mode = 1
                '\r' -> x = 0
                '\n' -> down()
                '\b' -> x = maxOf(0, x - 1)
                else -> if (c >= ' ') { val r = rows[y]; while (r.length < x) r.append(' '); if (x < r.length) r.setCharAt(x, c) else r.append(c); x++ }
            }
        }
    }

    private fun down() { if (++y == rows.size) rows += StringBuilder(); if (rows.size > 60) { rows.removeAt(0); y-- } }

    private fun act(c: Char, a: String) {
        val n = a.takeWhile(Char::isDigit).toIntOrNull(); val r = rows[y]
        when (c) {
            'G' -> x = (n ?: 1) - 1
            'A' -> y = maxOf(0, y - (n ?: 1)); 'B' -> repeat(n ?: 1) { down() }
            'C' -> x += n ?: 1; 'D' -> x = maxOf(0, x - (n ?: 1))
            'K' -> when (n ?: 0) { 2 -> r.setLength(0); 0 -> if (x < r.length) r.setLength(x); else -> for (i in 0 until minOf(x + 1, r.length)) r.setCharAt(i, ' ') }
            'J' -> { if (n == 2 || n == 3) { rows.clear(); rows += StringBuilder(); y = 0; x = 0 } else { if (x < r.length) r.setLength(x); while (rows.size > y + 1) rows.removeAt(rows.size - 1) } }
            'H' -> { y = minOf(rows.size - 1, (n ?: 1) - 1); x = (a.substringAfter(';', "1").toIntOrNull() ?: 1) - 1 }
        }
    }

    /** What stands at the prompt. Null while there is no prompt. */
    @Synchronized fun prompt(): String? = rows.lastOrNull { it.startsWith("$") }?.substring(1)?.replace('\u00a0', ' ')?.trim()
    @Synchronized fun has(t: String) = rows.takeLast(6).any { t in it }
    @Synchronized fun all(): String = rows.joinToString("\n")
    @Synchronized fun last(): String = rows.filter { it.isNotBlank() && !it.startsWith("$") }.takeLast(3).joinToString(" / ")
}

/** What listens and speaks for Claude, see [Thinker]. */
interface Ears {
    val ready: Boolean
    fun open()
    fun close()
    fun hear(pcm: ByteArray)
    fun read_out(t: String)
    /** Not a word more of what it is reading out. */
    fun hush() = Unit
    /** The microphone was switched off. */
    fun quiet()
}

/**
 * Ears and mouth with nobody else in between: Claude Code's own dictation (/voice) hears, and Phonon speaks on the phone.
 * Claude Code takes sound only in its terminal. So a second one, unchanged and signed in as the same user, runs in a
 * terminal nobody sees; hand presses its talk key and reads the words off its screen. They are never sent off there:
 * the Claude that thinks gets them, see [Thinker]. When someone has finished talking is for us to tell.
 */
class OwnEars private constructor() : Ears {
    companion object {
        val able get() = Native.ok && Claude.fits

        // starting takes seconds, so after a call they stay up for a while, deaf, with the microphone's end closed
        private var spare: OwnEars? = null
        private var taken: OwnEars? = null // in a call right now
        private var count = 0
        private var rest: Job? = null
        @Synchronized fun of(l: Thinker): OwnEars { rest?.cancel(); val e = spare?.takeUnless { it.dead } ?: OwnEars(); spare = null; taken = e; e.up = l; return e }
        @Synchronized private fun keep(e: OwnEars) { if (taken === e) taken = null; if (e.old) return e.end(); if (spare !== e) spare?.end(); spare = e; rest?.cancel(); rest = Hub.scope.launch { delay(10 * 60_000); synchronized(OwnEars) { spare?.end(); spare = null } } }
        /** They belong to one account. For another one, new ones. */
        @Synchronized fun moved() { spare?.end(); spare = null; taken?.old = true }
        /** A call may be coming. During one, a second pair would only take room. */
        @Synchronized fun warm() { if (taken?.dead != false && spare?.dead != false) { val e = OwnEars(); keep(e); e.open() } }
    }

    @Volatile override var ready = false; private set
    @Volatile private var up: Thinker? = null // who listens to us. nobody: we hear nothing
    @Volatile private var dead = false
    @Volatile private var old = false // the account has changed since
    @Volatile private var begun = false
    private var pid = 0
    private var pipe: File? = null
    @Volatile private var mic: FileDescriptor? = null
    @Volatile private var keys: FileOutputStream? = null
    private val glass = Glass()

    // the sound. all of this belongs to the microphone's thread
    private val held = ArrayDeque<ByteArray>() // not taken by the recorder yet
    private var floor = 0.004f
    private var loud = 0 // frames in a row
    private var voice_at = 0L
    private var hurried = true

    // the words
    private var on = false // the talk key is pressed
    private var again = true // press it as soon as we can
    private var pressed_at = 0L
    private var stopped_at = 0L
    private var tries = 0
    private var used = 0 // how many words of the page were passed on already
    private var seen = ""
    private var changed_at = 0L
    private var cut = false // these words already made us be quiet
    private var soft_at = 0L
    private var duds = 0 // turned down for nothing
    private var spoke_at = 0L
    private val spoken = ArrayDeque<String>() // what we said last, to know our own voice when it comes back in

    private fun log(t: String) { if (BuildConfig.DEBUG) Log.i("hand", "ears: $t") }

    override fun open() {
        held.clear(); again = true; tries = 0
        if (up != null) Phonon.ready()
        if (begun) { if (ready) up?.ears_ready(); return }
        begun = true
        thread(name = "ears of claude") {
            val t = SystemClock.uptimeMillis()
            try {
                val dir = Claude.ears_dir()
                val pipe = File(dir, "mic${synchronized(OwnEars) { ++count }}"); pipe.delete() // each its own: one that starts must never take the sound of another
                this.pipe = pipe; Os.mkfifo(pipe.path, 384)
                mic = Os.open(pipe.path, OsConstants.O_RDWR or OsConstants.O_NONBLOCK, 0)
                val (args, vars) = Claude.ears_command(dir, pipe)
                val (p, f) = Native.terminal(args.toTypedArray(), vars.map { "${it.key}=${it.value}" }.toTypedArray(), dir.path)
                val fd = ParcelFileDescriptor.adoptFd(f.toInt())
                synchronized(this) { pid = p.toInt(); if (dead) end() }
                Hub.scope.launch { delay(25_000); if (!ready) gone("no answer. ${glass.last()}") }
                keys = FileOutputStream(fd.fileDescriptor)
                val r = FileInputStream(fd.fileDescriptor).reader(); val b = CharArray(4096)
                try {
                    while (true) {
                        val n = r.read(b); if (n < 0) break
                        glass.feed(String(b, 0, n))
                        if (!ready && !dead && glass.prompt() != null) { log("ready after ${SystemClock.uptimeMillis() - t} ms"); ready = true; up?.ears_ready() }
                    }
                } catch (_: IOException) { } // a terminal always ends with an error
                fd.close(); gone(glass.last())
            } catch (e: IOException) { gone(e.message.orEmpty()) } catch (e: ErrnoException) { gone(e.message.orEmpty()) }
        }
    }

    private fun gone(why: String) { if (dead) return; log("gone, $why"); end(); up?.ears_lost(this, 0, why.ifEmpty { "they stopped" }) }

    /** The call is over. */
    override fun close() {
        if (up == null) return
        up = null; Voice.soft = false; Phonon.hush(); Phonon.sleep()
        if (dead) return
        keep(this)
        Hub.scope.launch { delay(120); if (up == null) stop(SystemClock.uptimeMillis()) } // after the last bit of sound
    }

    @Synchronized private fun end() { dead = true; ready = false; val p = pid; val m = mic; pid = 0; mic = null; pipe?.delete(); thread { if (p > 0) Native.end(p); m?.let { runCatching { Os.close(it) } } } }

    private fun press(k: String) { runCatching { keys?.write(k.toByteArray()) } }

    private fun start(t: Long) { on = true; again = false; used = 0; seen = ""; pressed_at = t; press(if (glass.prompt().isNullOrEmpty()) " " else "\u0015 ") } // a clean line first

    /** Clears the page and lets go of the microphone. */
    private fun stop(t: Long) {
        if (!on) return
        on = false; stopped_at = t; used = 0; seen = ""; press("\u001b")
        val b = ByteArray(4096); while (runCatching { Os.read(mic, b, 0, b.size) }.getOrDefault(0) > 0) Unit // old sound does not belong on the next page
    }

    override fun quiet() { stop(SystemClock.uptimeMillis()); held.clear(); loud = 0; if (cut) { cut = false; up?.pass("") } }

    /** Comes every 40 ms, so it is the clock for everything here too. */
    override fun hear(pcm: ByteArray) {
        val up = up ?: return
        if (!ready) return
        val t = SystemClock.uptimeMillis(); val v = level(pcm)
        floor = (if (v < floor) (floor + v) / 2 else floor * 1.008f).coerceIn(0.001f, 0.05f)
        if (v > maxOf(0.008f, floor * 3.5f)) { if (++loud > 1) { voice_at = t; hurried = false } } else loud = 0
        if (loud == 3) Claude.ready()
        if (Voice.speaking) spoke_at = t
        held.addLast(pcm)
        // the far side waits for most of a second of silence before it gives the last word. it goes by the sound, not by the clock: so it gets that silence all at once
        if (on && !hurried && t - voice_at >= 200) { hurried = true; repeat(30) { held.addLast(ByteArray(1280)) } }
        val rec = glass.has("● REC")
        if (!on) {
            while (held.size > 15) held.removeFirst() // a little of before they were heard
            if ((again || loud >= 2) && !rec && t - stopped_at > 150) start(t)
        } else {
            pour()
            if (rec) { if (t - pressed_at > 1500) tries = 0 } // it says so for a moment even when it cannot record
            else if (t - pressed_at > 3500) { if (++tries > 1) return gone(glass.last()); log("the key again. ${glass.all()}"); start(t) } // the key was missed, or it has stopped by itself
            listen(t, up)
            if (seen.isEmpty() && t - maxOf(voice_at, pressed_at) > 40_000) { log("nobody talks"); stop(t) } // so no sound leaves the phone
        }
        turn_down(t)
    }

    /** Hands the recorder what it can take. */
    private fun pour() {
        val f = mic ?: return
        while (held.isNotEmpty()) { val b = held.first(); try { Os.write(f, b, 0, b.size) } catch (_: ErrnoException) { break }; held.removeFirst() } // full: the recorder is not there yet
        while (held.size > 250) held.removeFirst()
    }

    private fun listen(t: Long, up: Thinker) {
        val all = glass.prompt()?.split(' ')?.filter(String::isNotEmpty) ?: return
        val new = all.drop(used).joinToString(" ")
        if (new != seen) { seen = new; changed_at = t; Voice.early(new) }
        val still = t - changed_at; val quiet = t - voice_at
        if (new.isEmpty()) {
            if (cut && still > 1500) { cut = false; up.pass("") } // it took the words back
            if (used > 0 && quiet > 4000) { stop(t); again = true } // a fresh page for the next words
            return
        }
        val stop = Match.halt(new)
        if (!cut && !stop && t - spoke_at < 500 && Match.echo(new, synchronized(spoken) { spoken.joinToString(" ") })) { if (still > 600) used = all.size; return }
        if (!cut) { cut = true; duds = 0; log("words ${t - voice_at} ms after the last sound"); up.cut_in() }
        if (new.last() in ".?!" && still >= 60 && (quiet >= 240 || still > 1200) || stop && still > 300 && quiet > 300 || still > 700 && quiet > 700 || still > 2500) {
            log("“$new” $quiet ms after the last sound, $still ms after the last word")
            used = all.size; seen = ""; cut = false
            Voice.heard("$new "); up.pass(new)
        }
    }

    /** Someone seems to talk over us: quieter at once, silent when words come. */
    private fun turn_down(t: Long) {
        if (soft_at == 0L) { if (Voice.speaking && !cut && loud >= 3 && duds < 3) { soft_at = t; Voice.soft = true } }
        else if (cut || !Voice.speaking || t - voice_at > 600 || t - soft_at > 2500) { if (!cut) duds++; soft_at = 0; Voice.soft = false }
    }

    private fun level(b: ByteArray): Float {
        var s = 0.0; var i = 0
        while (i + 1 < b.size) { val v = (b[i + 1].toInt() shl 8) or (b[i].toInt() and 255); s += v.toDouble() * v; i += 2 }
        return (sqrt(s / maxOf(1, b.size / 2)) / 32768).toFloat()
    }

    // ---- the mouth ----

    override fun read_out(t: String) {
        synchronized(spoken) { spoken.addLast(t); while (spoken.size > 4) spoken.removeFirst() }
        Phonon.say(t) { bad -> if (bad != null) up?.ears_lost(this, 0, "the voice: ${bad.message}") else up?.read() }
    }

    override fun hush() = Phonon.hush()
}
