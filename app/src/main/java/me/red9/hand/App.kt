package me.red9.hand

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

class App : Application() {
    override fun onCreate() {
        super.onCreate()
        it = this
        Cfg.p = getSharedPreferences("hand", MODE_PRIVATE)
        Hub.dir = filesDir
        if (Cfg.claude_model == "haiku") Cfg.claude_model = "sonnet"
        Memory.open(this)
        Hub.load()
        Past.load(Hub.lines())
    }
    companion object { lateinit var it: App }
}

/** Everything Ed can change. Test builds start with the keys from local.properties, the real one with none. */
object Cfg {
    lateinit var p: SharedPreferences

    private class S(val d: String) : ReadWriteProperty<Any?, String> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = p.getString(property.name, d) ?: d
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: String) = p.edit().putString(property.name, value.trim()).apply()
    }

    private class B(val d: Boolean) : ReadWriteProperty<Any?, Boolean> {
        override fun getValue(thisRef: Any?, property: KProperty<*>) = p.getBoolean(property.name, d)
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: Boolean) = p.edit().putBoolean(property.name, value).apply()
    }

    var owner by S(BuildConfig.OWNER)

    // the live voice: "gemini" or "phonic"
    var voice by S("phonic")
    var gemini_key by S(BuildConfig.GEMINI_KEY)
    var gemini_model by S("gemini-4-live")
    var gemini_voice by S("Puck")
    var gemini_effort by S("minimal")
    var phonic_key by S(BuildConfig.PHONIC_KEY)
    var phonic_model by S("phonic-1.1")
    var phonic_voice by S("sabrina")
    var phonic_effort by S("high")
    var phonic_wait by S("standard") // these two count for gemini as well
    var phonic_speed by S("1")

    /** Off: the live voice does everything itself. On: it hands screen work to the brain below. */
    var helper by B(false)

    // the brain, only used when helper is on (and to describe pictures to a voice that cannot see): any OpenAI-compatible server
    var brain_url by S(BuildConfig.BRAIN_URL)
    var brain_key by S(BuildConfig.BRAIN_KEY)
    var brain_model by S("subq-savant-latest")
    var brain_effort by S("low")

    /** Claude Code does the thinking, right here on the phone. Its own dictation hears, and a voice on the phone reads out. */
    var claude by B(false)
    var claude_model by S("sonnet")
    var claude_effort by S("low")
    var ears by S("claude") // what hears and speaks for it: claude code's own ears with a voice on the phone, or "phonic"
    var own_voice by S("Tilly")
    var claude_who by S("home") // the account in use: the name of its folder
    var claude_session by S("") // the talk to go on with
    var claude_at by S("") // it knows everything up to here

    /** The key shared with their computers, and where the two meet, see [Link]. */
    var link by S("")
    var link_at by S("wss://hand.red9.me")
    var linked by S("") // their names
    var push by S("") // where Google can wake us

    var guard by B(true)
    var captions by B(true)
    var orb by B(true)
    var orb_x by S("")
    var orb_y by S("")
    var facts by S("")

    // where the last gemini call can be picked up again, for two hours
    var gemini_handle by S("")
    var gemini_handle_at by S("")

    val ready get() = Claude.on || (gemini_key.isNotEmpty() || phonic_key.isNotEmpty()) && (!helper || brain_url.isNotEmpty())

    /** Takes all the keys in one paste, one NAME=value a line. Returns what it understood. */
    fun paste(t: String): List<String> = Match.keys(t).mapNotNull { (k, v) ->
        when (k) {
            "GEMINI_KEY" -> { gemini_key = v; "gemini" }
            "PHONIC_KEY" -> { phonic_key = v; "phonic" }
            "BRAIN_URL" -> { brain_url = v; "brain address" }
            "BRAIN_KEY" -> { brain_key = v; "brain key" }
            "BRAIN_MODEL" -> { brain_model = v; "brain model" }
            "OWNER" -> { owner = v; "your name" }
            else -> null
        }
    }
}

/** One line of the chat. who: 'e' Ed, 'h' hand, 's' a step hand took. */
class Line(val who: Char, val text: String, val at: Long = 0)

/** Something only Ed can answer. */
class Ask(val text: String, val yes_no: Boolean) {
    val answer = CompletableDeferred<String>()
    val at = System.currentTimeMillis()
}

enum class Call { OFF, JOINING, LISTENING, THINKING, SPEAKING }

/** The one place state lives. Every screen draws from here and nothing else. */
object Hub {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + CoroutineExceptionHandler { _, e -> if (BuildConfig.DEBUG) android.util.Log.w("hand", "broke", e); note("something broke: ${e.message ?: e.javaClass.simpleName}") })
    val http: OkHttpClient by lazy {
        OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS).pingInterval(20, TimeUnit.SECONDS).build()
    }

    val call = MutableStateFlow(Call.OFF)
    val muted = MutableStateFlow(false)
    val task = MutableStateFlow("")
    val caption = MutableStateFlow("")
    val ask = MutableStateFlow<Ask?>(null)
    val chat_version = MutableStateFlow(0)
    val problem = MutableStateFlow("")

    /** The hand app itself is in front, so the floating button steps out of the way. */
    val app_open = MutableStateFlow(false)

    /** Sound level 0..1 of whoever is talking, for the button's bars. */
    @Volatile var level = 0f

    /** Last time Ed himself said or typed something. */
    @Volatile var ed_at = 0L

    /** Pictures and files Ed attached, newest last. The next task gets them. */
    val attached = ArrayList<Attachment>()

    lateinit var dir: File
    private val chat = ArrayList<Line>()
    private val file get() = File(dir, "chat.jsonl")

    @Synchronized fun lines(): List<Line> = ArrayList(chat)

    @Synchronized fun add(who: Char, text: String, at: Long = System.currentTimeMillis()) {
        if (text.isBlank()) return
        if (who != 's') Past.add(who, text, at = at)
        val l = Line(who, text.trim(), at)
        chat += l
        if (chat.size > 400) { chat.subList(0, 100).clear(); save() } else runCatching { file.appendText(json(l)) }
        chat_version.value++
    }

    @Synchronized fun clear() { chat.clear(); file.delete(); Past.clear(); Gemini.handle = ""; Phonic.talk = ""; Claude.forget(); chat_version.value++ }

    @Synchronized fun load() {
        runCatching { file.forEachLine { l -> runCatching { JSONObject(l).let { chat += Line(it.getString("w")[0], it.getString("t")) } } } }
    }

    private fun save() = runCatching { file.writeText(chat.joinToString("") { json(it) }) }
    private fun json(l: Line) = JSONObject().put("w", l.who.toString()).put("t", l.text).toString() + "\n"

    /** A problem Ed should see, in words he can act on. */
    fun note(text: String) { problem.value = text; add('s', text) }

    /** Puts a question to Ed and waits. Answers come from the card, the chat or the call. */
    suspend fun ask(text: String, yes_no: Boolean): String {
        val a = Ask(text, yes_no)
        ask.value = a
        add('h', text)
        HandService.it?.tell_ed(text)
        Voice.event("[the task needs an answer] $text\nAsk this out loud now. When he replies, call tell_task with his answer.")
        return try {
            withTimeoutOrNull(15 * 60_000L) { a.answer.await() } ?: "no answer"
        } finally {
            if (ask.value === a) ask.value = null
            HandService.it?.untell()
        }
    }

    /** True if this text answered an open question. */
    fun answer(text: String): Boolean = ask.value?.answer?.complete(text) == true

    /** A question is open and the hands are at work this very moment: then it is hand that touches our own buttons, and it can never answer for him. */
    val self get() = ask.value != null && HandService.it?.hands?.busy?.isLocked == true

    /** Everything Ed types ends up here, from the app or the floating button. */
    fun typed(text: String, extra: String = "") {
        val t = text.trim()
        val has_file = synchronized(attached) { attached.any { !it.told } }
        if (t.isEmpty() && !has_file) return
        if (self) return
        ed_at = System.currentTimeMillis(); Link.here()
        if (t.isNotEmpty()) add('e', t)
        when {
            Cfg.helper && answer(t) -> Unit
            Cfg.helper && call.value == Call.OFF -> Worker.say(t.ifEmpty { "Look at what I attached and tell me what it is." } + extra)
            t.isNotEmpty() && Voice.at_once(t) { Voice.typed(t, extra) } -> Unit
            else -> Voice.typed(t.ifEmpty { "Look at what I attached and tell me what it is." }, extra)
        }
    }

    /** The stop button: whoever is working, stops. */
    fun stop() { Later.clear(); if (Loops.end().isNotEmpty()) add('s', "nothing repeats any more"); Worker.stop("stopped"); Voice.halt() }
}

fun Context.hasPerm(p: String) = checkSelfPermission(p) == android.content.pm.PackageManager.PERMISSION_GRANTED
