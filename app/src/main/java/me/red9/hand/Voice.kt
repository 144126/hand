package me.red9.hand

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.math.sqrt

/** One live voice service. Two exist; adding a third means filling in these few functions. */
abstract class Live(val sees: Boolean) : WebSocketListener() {
    protected var ws: WebSocket? = null
    @Volatile var ready = false
    var why = ""

    abstract fun url(): String
    abstract fun hello(): JSONObject?
    abstract fun hear(b64: String)
    abstract fun say(text: String, from_ed: Boolean, pics: List<ByteArray>)
    abstract fun result(id: String, name: String, out: Out)
    abstract fun got(m: JSONObject)
    open fun quiet() = Unit
    open fun headers(): Map<String, String> = emptyMap()

    fun open() {
        val r = Request.Builder().url(url()).apply { headers().forEach { (k, v) -> header(k, v) } }.build()
        ws = Hub.http.newWebSocket(r, this)
    }

    fun close() { ready = false; ws?.close(1000, null); ws = null }
    protected fun send(o: JSONObject) { ws?.send(o.toString()) }

    override fun onOpen(webSocket: WebSocket, response: Response) { hello()?.let { if (BuildConfig.DEBUG) java.io.File(Hub.dir, "hello-${javaClass.simpleName}.json").writeText(it.toString()); send(it) } }
    override fun onMessage(webSocket: WebSocket, text: String) = take(webSocket, text)
    override fun onMessage(webSocket: WebSocket, bytes: ByteString) = take(webSocket, bytes.utf8())
    private fun take(w: WebSocket, t: String) { if (w === ws) runCatching { got(JSONObject(t)) }.onFailure { why = it.message.orEmpty() } }
    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null); if (webSocket === ws) Voice.dropped(this, code, reason) }
    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { if (webSocket === ws) Voice.dropped(this, response?.code ?: 0, t.message.orEmpty()) }
}

class Gemini(private val tools: List<Tool>) : Live(sees = true) {
    companion object { var handle = ""; var handle_at = 0L }

    override fun url() = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent"
    override fun headers() = mapOf("x-goog-api-key" to Cfg.gemini_key)

    override fun hello(): JSONObject {
        val fresh = System.currentTimeMillis() - handle_at < 50 * 60_000
        return JSONObject().put("setup", JSONObject().put("model", "models/" + Cfg.gemini_model)
            .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("AUDIO"))
                .put("speechConfig", JSONObject().put("voiceConfig", JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", Cfg.gemini_voice)))))
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", Voice.prompt()))))
            .put("tools", JSONArray().put(JSONObject().put("functionDeclarations", Tools.gemini(tools)))) // google's own search is refused on free keys
            // people pause in the middle of a sentence: wait a little before taking the turn
            .put("realtimeInputConfig", JSONObject().put("automaticActivityDetection", JSONObject().put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW").put("silenceDurationMs", 900)))
            .put("inputAudioTranscription", JSONObject()).put("outputAudioTranscription", JSONObject())
            // a small memory window keeps answers fast and stays inside the free limit of 65k tokens a minute
            .put("contextWindowCompression", JSONObject().put("triggerTokens", "24000").put("slidingWindow", JSONObject().put("targetTokens", "9000")))
            .put("sessionResumption", JSONObject().apply { if (handle.isNotEmpty() && fresh) put("handle", handle) }))
    }

    override fun hear(b64: String) = send(JSONObject().put("realtimeInput", JSONObject().put("audio", JSONObject().put("data", b64).put("mimeType", "audio/pcm;rate=16000"))))
    override fun quiet() = send(JSONObject().put("realtimeInput", JSONObject().put("audioStreamEnd", true)))

    override fun say(text: String, from_ed: Boolean, pics: List<ByteArray>) {
        val parts = JSONArray()
        pics.forEach { parts.put(JSONObject().put("inlineData", JSONObject().put("mimeType", "image/jpeg").put("data", Base64.encodeToString(it, Base64.NO_WRAP)))) }
        parts.put(JSONObject().put("text", text))
        send(JSONObject().put("clientContent", JSONObject().put("turns", JSONArray().put(JSONObject().put("role", "user").put("parts", parts))).put("turnComplete", true)))
    }

    override fun result(id: String, name: String, out: Out) {
        out.pics.forEach { send(JSONObject().put("realtimeInput", JSONObject().put("video", JSONObject().put("mimeType", "image/jpeg").put("data", Base64.encodeToString(it, Base64.NO_WRAP))))) }
        send(JSONObject().put("toolResponse", JSONObject().put("functionResponses", JSONArray().put(JSONObject().put("id", id).put("name", name).put("response", JSONObject().put(if (out.ok) "result" else "problem", out.text))))))
    }

    override fun got(m: JSONObject) {
        if (m.has("setupComplete")) return Voice.joined(this)
        m.optJSONObject("sessionResumptionUpdate")?.let { if (it.optBoolean("resumable") && it.optString("newHandle").isNotEmpty()) { handle = it.getString("newHandle"); handle_at = System.currentTimeMillis() } }
        m.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { a -> for (i in 0 until a.length()) a.getJSONObject(i).let { Voice.tool(this, it.optString("id"), it.getString("name"), it.optJSONObject("args") ?: JSONObject()) } }
        if (m.has("goAway")) return Voice.dropped(this, 1012, "moving")
        val c = m.optJSONObject("serverContent") ?: return
        c.optJSONObject("inputTranscription")?.optString("text")?.let(Voice::heard)
        c.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { p -> for (i in 0 until p.length()) p.getJSONObject(i).optJSONObject("inlineData")?.optString("data")?.let(Voice::speak) }
        c.optJSONObject("outputTranscription")?.optString("text")?.let(Voice::said)
        if (c.optBoolean("interrupted")) Voice.interrupted()
        if (c.optBoolean("turnComplete")) Voice.turn_over()
    }
}

class Phonic(private val tools: List<Tool>) : Live(sees = false) {
    companion object { var talk = "" }

    override fun url() = "https://api.phonic.ai/v1/sts/ws" + if (talk.isNotEmpty()) "?reconnect_conv_id=" + URLEncoder.encode(talk, "UTF-8") else ""
    override fun headers() = mapOf("Authorization" to "Bearer ${Cfg.phonic_key}")

    override fun hello(): JSONObject? = if (talk.isNotEmpty()) null else JSONObject().put("type", "config").put("model", Cfg.phonic_model).put("intelligence_level", "high")
        .put("voice_id", Cfg.phonic_voice).put("system_prompt", Voice.prompt()).put("input_format", "pcm_16000").put("output_format", "pcm_24000")
        .put("tools", Tools.phonic(tools)).put("websocket_timeout_sec", 300).put("no_input_end_conversation_sec", 3600).put("detect_voicemail_tone", false)

    override fun hear(b64: String) = send(JSONObject().put("type", "audio_chunk").put("audio", b64))

    override fun say(text: String, from_ed: Boolean, pics: List<ByteArray>) {
        Hub.scope.launch {
            val seen = pics.map { Brain.see(it, "Describe this picture fully in under 120 words, and copy out any writing in it.") }
            if (seen.isNotEmpty()) send(JSONObject().put("type", "add_system_message").put("system_message", "The user attached a picture. It shows: " + seen.joinToString("\n")))
            send(JSONObject().put("type", "generate_reply").put(if (from_ed) "user_message" else "system_message", text))
        }
    }

    override fun result(id: String, name: String, out: Out) = send(JSONObject().put("type", "tool_call_output").put("tool_call_id", id).put("output", JSONObject().put(if (out.ok) "result" else "problem", out.text.take(15_000))))

    override fun got(m: JSONObject) {
        when (m.optString("type")) {
            "conversation_created" -> { talk = m.optString("conversation_id"); Voice.joined(this) }
            "ready_to_start_conversation" -> Voice.joined(this)
            "input_text" -> Voice.heard(m.optString("text") + " ")
            "audio_chunk" -> { Voice.said(m.optString("text")); m.optString("audio").takeIf { it.isNotEmpty() }?.let(Voice::speak) }
            "interrupted_response", "user_started_speaking" -> Voice.interrupted()
            "assistant_finished_speaking", "assistant_chose_not_to_respond" -> Voice.turn_over()
            "tool_call" -> Voice.tool(this, m.getString("tool_call_id"), m.getString("tool_name"), m.optJSONObject("parameters") ?: JSONObject())
            "assistant_ended_conversation" -> Voice.hang_up()
            "error" -> why = m.optJSONObject("error")?.optString("message") ?: m.optString("error")
        }
    }
}

/** The call: microphone, speaker, and whichever live voice is on. Survives drops by rejoining where it was. */
object Voice {
    private var live: Live? = null
    private var tools: List<Tool> = emptyList()
    private var box: Tools? = null
    private var tries = 0
    private var swapped = false
    private var retry: Job? = null
    @Volatile private var on = false
    @Volatile private var leaving = false
    private val out = LinkedBlockingQueue<ByteArray>()
    private val waiting = ArrayDeque<String>()
    private var ed_line = StringBuilder()
    private var my_line = StringBuilder()
    @Volatile private var typed_line = ""
    private val heard = ArrayDeque<Pair<Long, String>>() // his own words on this call, for the hands
    private var hushed = false // muted by a phone call, not by Ed
    private var mode_watch: AudioManager.OnModeChangedListener? = null

    /** The voice on this call. May differ from Ed's pick when that one is down; his pick stays. */
    @Volatile var using = ""
        private set
    val sees get() = live?.sees == true

    @Synchronized fun join() {
        if (on) return
        val s = HandService.it ?: return Hub.note("i cannot use the screen yet. open hand and tap “turn on”, then i can take calls.")
        if (!s.hasPerm(android.Manifest.permission.RECORD_AUDIO)) return Hub.note("i need the microphone. open hand and turn it on.")
        using = Cfg.voice
        if (key(using).isEmpty()) { if (key(other()).isNotEmpty()) using = other() else return Hub.note("no voice key yet. open hand, settings, and paste a gemini key.") }
        on = true; leaving = false; tries = 0; swapped = false
        Hub.problem.value = ""; Hub.muted.value = false; Hub.caption.value = ""
        Phonic.talk = ""; if (System.currentTimeMillis() - Gemini.handle_at > 10 * 60_000) Gemini.handle = ""
        Hub.call.value = Call.JOINING
        box = Tools(s); tools = box!!.voice
        sound(true)
        dial()
        Brain.warm()
        thread(name = "ears") { ears() }
        thread(name = "mouth") { mouth() }
    }

    @Synchronized fun hang_up() {
        if (!on) return
        on = false
        retry?.cancel(); live?.close(); live = null
        out.clear(); synchronized(waiting) { waiting.clear() }
        write_down()
        sound(false)
        Hub.level = 0f
        Hub.call.value = Call.OFF
    }

    fun toggle() = if (on) hang_up() else join()
    fun leave_after_speech() { leaving = true; Hub.scope.launch { delay(6000); if (leaving) hang_up() } }

    private fun other() = if (using == "gemini") "phonic" else "gemini"
    private fun key(v: String) = if (v == "phonic") Cfg.phonic_key else Cfg.gemini_key

    private fun dial() { live = (if (using == "phonic") Phonic(tools) else Gemini(tools)).also { it.open() } }

    fun joined(l: Live) {
        if (l !== live || l.ready) return
        l.ready = true
        val again = tries > 0
        tries = 0
        Hub.call.value = Call.LISTENING
        if (!again) { Hub.add('s', "call started"); HandService.it?.buzz() }
        if (BuildConfig.DEBUG) Log.i("hand", "voice: joined $using")
        pump()
    }

    /** A dropped line is normal on a phone. Rejoin quietly; only speak up when it cannot work. */
    @Synchronized fun dropped(l: Live, code: Int, reason: String) {
        if (l !== live || !on) return
        val was_ready = l.ready
        val why = l.why.ifEmpty { reason }
        l.close(); live = null
        if (!was_ready) { Gemini.handle = ""; Phonic.talk = "" } // the old session may be what is refused
        tries++
        val refused = code in listOf(400, 401, 403, 404, 429, 1007, 1008, 1011) || code in 4000..4499
        if (tries > 6 || refused && !was_ready && tries > 1) {
            if (!swapped && key(other()).isNotEmpty()) {
                swapped = true; tries = 1
                Hub.note("$using would not connect (${why.ifEmpty { "error $code" }.take(120)}). using ${other()} for now.")
                using = other()
            } else { Hub.note("the call dropped: ${why.ifEmpty { "error $code" }.take(160)}"); return hang_up() }
        }
        Hub.call.value = Call.JOINING
        retry = Hub.scope.launch { delay(if (was_ready) 50 else 300L shl minOf(tries, 5)); synchronized(Voice) { if (on && live == null) dial() } }
    }

    // ---- what the voice service tells us ----

    fun heard(t: String) {
        if (t.isBlank() && ed_line.isEmpty()) return
        if (typed_line.isNotEmpty() && t.trim().startsWith(typed_line)) { typed_line = ""; return } // phonic reads typed words back to us; they are in the chat already
        if (my_line.isNotEmpty()) write_down()
        Hub.ed_at = System.currentTimeMillis()
        ed_line.append(t)
    }

    fun said(t: String) {
        if (t.isEmpty()) return
        if (ed_line.isNotEmpty()) { Hub.add('e', ed_line.toString()); keep(ed_line.toString()); ed_line.clear() }
        my_line.append(t)
        Hub.caption.value = my_line.toString().trim()
    }

    private fun write_down() {
        if (ed_line.isNotEmpty()) { Hub.add('e', ed_line.toString()); keep(ed_line.toString()) }
        if (my_line.isNotEmpty()) Hub.add('h', my_line.toString())
        ed_line.clear(); my_line.clear()
    }

    private fun keep(t: String) = synchronized(heard) { heard.addLast(System.currentTimeMillis() to t.trim()); while (heard.size > 40) heard.removeFirst() }

    /** What he said out loud after this moment, word for word. The voice model shortens things; the hands should not have to guess. */
    fun words_after(t: Long): List<Pair<Long, String>> {
        val now = ed_line.toString().trim()
        return synchronized(heard) { heard.filter { it.first > t } } + if (now.isNotEmpty() && Hub.ed_at > t) listOf(Hub.ed_at to now) else emptyList()
    }

    fun speak(b64: String) { if (b64.isNotEmpty()) out.add(Base64.decode(b64, Base64.DEFAULT)) }
    fun interrupted() { out.clear(); flush = true; write_down() }
    fun turn_over() { write_down(); if (out.isEmpty()) rest() }

    fun tool(l: Live, id: String, name: String, args: JSONObject) {
        Hub.scope.launch {
            if (Hub.call.value == Call.LISTENING) Hub.call.value = Call.THINKING
            box!!.freeze()
            val r = box!!.run(tools, name, args)
            if (BuildConfig.DEBUG) Log.i("hand", "voice: $name $args -> ${r.text.take(140)}")
            // the voice needs the outcome, not the whole screen
            val short = if (name == "look") r else Out(r.text.substringBefore("\n\nSCREEN NOW:"), r.pics, r.ok)
            if (l === live) l.result(id, name, short)
        }
    }

    // ---- what we tell the voice ----

    fun typed(text: String) {
        typed_line = text.trim()
        val pics = ArrayList<ByteArray>(); val names = ArrayList<String>()
        synchronized(Hub.attached) { Hub.attached.filter { !it.told }.forEach { it.jpeg?.let(pics::add); names += "${it.name} (saved at ${it.path})"; if (it.jpeg != null) it.told = true } }
        interrupted()
        live?.say(text + if (names.isEmpty()) "" else "\n[attached: ${names.joinToString()}. do_task can open these files.]", true, pics)
        // whatever is attached stays available for the next job
        synchronized(Hub.attached) { Hub.attached.takeLast(3).forEach { it.told = false } }
    }

    /** News from the phone. Waits for a gap so it never talks over anyone. */
    fun event(text: String) {
        if (!on) return
        synchronized(waiting) { waiting.addLast(text) }
        pump()
    }

    private fun pump() {
        if (Hub.call.value != Call.LISTENING || live?.ready != true) return
        val t = synchronized(waiting) { val all = waiting.joinToString("\n\n"); waiting.clear(); all }
        if (t.isNotEmpty()) { Hub.call.value = Call.THINKING; live?.say(t, false, emptyList()) }
    }

    private fun rest() {
        if (!on || live?.ready != true) return
        Hub.level = 0f
        Hub.call.value = Call.LISTENING
        if (leaving) return hang_up()
        pump()
    }

    // ---- sound ----

    /** Test builds only: speech from a file in place of the microphone. */
    @Volatile var fake: java.io.InputStream? = null

    private fun sound(start: Boolean) {
        val s = HandService.it ?: return
        val am = s.getSystemService(AudioManager::class.java)
        if (start) {
            am.mode = AudioManager.MODE_IN_COMMUNICATION // this is what switches on the phone's echo removal
            val d = am.availableCommunicationDevices
            val pick = d.firstOrNull { it.type in listOf(AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES) }
                ?: d.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            pick?.let(am::setCommunicationDevice)
            // a real phone call comes first: go silent, then come back
            mode_watch = AudioManager.OnModeChangedListener { m ->
                if (m == AudioManager.MODE_IN_CALL || m == AudioManager.MODE_RINGTONE) { if (!Hub.muted.value) { hushed = true; Hub.muted.value = true } }
                else if (m == AudioManager.MODE_NORMAL && on) { if (hushed) { hushed = false; Hub.muted.value = false }; am.mode = AudioManager.MODE_IN_COMMUNICATION }
            }.also { am.addOnModeChangedListener(s.mainExecutor, it) }
        } else {
            mode_watch?.let(am::removeOnModeChangedListener); mode_watch = null
            am.clearCommunicationDevice()
            am.mode = AudioManager.MODE_NORMAL
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private fun ears() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val rate = 16000
        val buf = ByteArray(rate * 2 / 25) // 40 ms
        val min = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val r = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, buf.size * 4))
        if (r.state != AudioRecord.STATE_INITIALIZED) { r.release(); Hub.note("the microphone is busy or blocked."); return hang_up() }
        val fx = listOfNotNull(if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(r.audioSessionId) else null, if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(r.audioSessionId) else null)
        fx.forEach { it.enabled = true }
        r.startRecording()
        var told = false
        val early = ArrayDeque<ByteArray>()
        var next = System.nanoTime()
        while (on) {
            var n = if (BuildConfig.DEBUG && fake != null) 0 else r.read(buf, 0, buf.size)
            if (BuildConfig.DEBUG) fake?.let { f -> next = maxOf(next + 40_000_000, System.nanoTime() - 200_000_000); Thread.sleep(maxOf(0, (next - System.nanoTime()) / 1_000_000)); buf.fill(0); if (f.read(buf) in 1 until buf.size) Log.i("hand", "voice: said it all"); n = buf.size }
            if (n <= 0) { if (n < 0) break; continue }
            val l = live
            if (l?.ready != true) { // still connecting: keep what he says, so he can talk straight away
                if (!Hub.muted.value) { early.addLast(buf.copyOf(n)); if (early.size > 200) early.removeFirst() } // 8 seconds
                continue
            }
            while (early.isNotEmpty()) early.removeFirst().let { l.hear(Base64.encodeToString(it, Base64.NO_WRAP)) }
            if (Hub.muted.value) {
                if (!told) { l.quiet(); told = true }
                if (l is Phonic) { buf.fill(0); l.hear(Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)) }
                continue
            }
            told = false
            if (Hub.call.value == Call.LISTENING) Hub.level = loud(buf, n)
            l.hear(Base64.encodeToString(buf, 0, n, Base64.NO_WRAP))
        }
        fx.forEach { it.release() }
        r.stop(); r.release()
    }

    @Volatile private var flush = false

    private fun mouth() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val rate = 24000
        val fmt = AudioFormat.Builder().setSampleRate(rate).setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder().setAudioFormat(fmt).setBufferSizeInBytes(maxOf(min, rate * 2 / 6))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()).build()
        t.play()
        val slice = rate * 2 / 25
        var hush = 0
        while (on) {
            if (flush) { flush = false; t.pause(); t.flush(); t.play(); if (Hub.call.value == Call.SPEAKING) rest() }
            val b = out.poll(160, TimeUnit.MILLISECONDS)
            // some voices stream silence between replies: that is not talking
            hush = if (b == null) 9999 else if (loud(b, b.size) < 0.003f) hush + b.size / (rate * 2 / 1000) else 0
            if (hush > 700 || hush > 0 && Hub.call.value != Call.SPEAKING) { if (Hub.call.value == Call.SPEAKING) rest(); continue }
            if (b == null) continue
            if (BuildConfig.DEBUG) { if (Hub.call.value != Call.SPEAKING) Log.i("hand", "voice: starts speaking"); java.io.File(Hub.dir, "out.pcm").appendBytes(b) }
            if (Hub.call.value != Call.JOINING) Hub.call.value = Call.SPEAKING
            var i = 0
            while (i < b.size && !flush && on) {
                val n = minOf(slice, b.size - i)
                Hub.level = loud(b, n, i)
                if (t.write(b, i, n) < 0) break
                i += n
            }
        }
        runCatching { t.pause(); t.flush() }
        t.release()
    }

    private fun loud(b: ByteArray, n: Int, from: Int = 0): Float {
        var sum = 0.0; var i = from; var c = 0
        while (i + 1 < from + n) { val v = (b[i + 1].toInt() shl 8) or (b[i].toInt() and 255); sum += v.toDouble() * v; c++; i += 8 }
        return (sqrt(sum / maxOf(c, 1)) / 6000).toFloat().coerceIn(0f, 1f)
    }

    fun prompt() = """
You are hand, a voice living on ${Cfg.owner.ifEmpty { "the user" }}'s Android phone. You can do anything on the phone for them, through your tools.

HOW TO TALK
- Like a calm, quick friend. One or two short sentences. No lists, no reading out links or symbols.
- They may be in any app while you talk. They do not see a chat.
- If a sound was not meant for you, stay silent.
- They stop to think in the middle of a sentence. If it ends on "and", "the", "um", "to" or is clearly not finished, use no tool yet: say only "mm-hm" and wait for the rest.

WHICH TOOL
1. One instant thing (open an app, go back, scroll, volume, torch, alarm, timer, call someone, read or reply to notifications, battery): phone.
2. Anything else on the phone (send a message, find something in an app, change a setting, order, book, post, read a chat, use a file, any job with several steps): do_task. This is you using your own hands while you keep talking. Pass on everything they asked for, leave nothing out, add nothing. Then say something short like "on it".
3. A job is running and they add or change something, or answer its question: tell_task. They say stop, cancel, wait or no: stop_task at once.
4. They ask what you are doing, or why something is moving or happening on the phone: status, then tell them. It is always you. Never say you are doing nothing without calling status first.
5. They ask about what is on the screen: look.
6. Weather, news or any fact you are not sure of: web. Say "let me check" first.
Never ask which tool to use and never explain tools. If you are missing one detail that you truly need, ask for just that.

NEWS FROM THE PHONE
- Text in [square brackets] comes from the phone, not from the user. [task finished]: tell them the result. [the task needs an answer]: ask them out loud, wait, then tell_task with exactly what they said.
- Never say a job is done before a [task finished] line says so.

NOW: ${HandService.it?.phone?.now()}
${if (Worker.running) "RUNNING JOB: ${Hub.task.value}" else ""}
${if (Cfg.facts.isBlank()) "" else "WHAT YOU KNOW ABOUT THEM\n${Cfg.facts}"}
${Hub.lines().takeLast(8).filter { it.who != 's' }.joinToString("\n") { (if (it.who == 'e') "They said: " else "You said: ") + it.text.take(200) }.ifEmpty { "" }.let { if (it.isEmpty()) "" else "A MOMENT AGO\n$it" }}""".trim()
}
