package me.red9.hand

import android.os.SystemClock
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Claude gives its first answer before it has seen any screen, so that answer hangs on the words alone: the same words, the same steps.
 * It could still hang on the talk before it. So only when it was the same answer twice are they done again at once,
 * through the same tools and the same checks as when Claude asks for them.
 * What it decides after that hangs on what the screen says, so that is never repeated.
 */
object Ways {
    /** say: what to tell them when it has worked. Empty: the answer is on the screen it ends on, and Claude has to read it. */
    class Way(val key: String, val steps: List<Pair<String, JSONObject>>, val say: String)

    private val file get() = File(Hub.dir, "ways.json")
    private var known: JSONObject? = null
    private val all get() = known ?: runCatching { JSONObject(file.readText()) }.getOrElse { JSONObject() }.also { known = it }
    private var last = ""
    private var last_at = 0L

    @Synchronized fun find(text: String): Way? {
        val key = Match.same_again(text) ?: return null
        val w = all.optJSONObject(key) ?: return Match.switch(key)?.let { (page, name, to) ->
            Way(key, listOf("phone" to JSONObject().put("action", "open").put("value", page).put("then", "$name=$to")), "${key_name(name)} is $to.") }
        val s = w.optJSONArray("steps")?.takeIf { w.optInt("times") > 1 } ?: return null // none when it did not work, see drop
        return Way(key, (0 until s.length()).map { s.getJSONArray(it).let { x -> x.getString(0) to x.getJSONObject(1) } }, w.optString("say"))
    }
    private fun key_name(n: String) = n.removePrefix("Use ").replaceFirstChar(Char::uppercase)

    @Synchronized fun learn(text: String, steps: List<Pair<String, JSONObject>>, say: String) {
        val key = Match.same_again(text) ?: return
        if (steps.first().first != "phone" || !steps.all { (n, a) -> harmless(n, a) }) return
        val s = JSONArray(); steps.forEach { (n, a) -> s.put(JSONArray().put(n).put(JSONObject(a.toString()).apply { remove("say") })) }
        val times = 1 + if (all.optJSONObject(key)?.optJSONArray("steps")?.toString().equals(s.toString(), true)) all.getJSONObject(key).optInt("times") else 0
        all.remove(key); all.put(key, JSONObject().put("steps", s).put("say", say).put("times", times)) // the newest is last
        while (all.length() > 400) all.remove(all.keys().next())
        used(key); keep()
        if (BuildConfig.DEBUG) Log.i("hand", "ways: “$key” $s $say, $times times")
    }

    fun used(key: String) { last = key; last_at = SystemClock.uptimeMillis() }
    /** It does not fit any more: the next time Claude finds a new one. */
    @Synchronized fun drop(key: String) { all.put(key, JSONObject()); keep() }
    /** They did not like what was just done. */
    fun wrong() { if (last.isNotEmpty() && SystemClock.uptimeMillis() - last_at < 60_000) { drop(last); last = "" } }
    /** Something new to remember can give the same words another meaning. */
    @Synchronized fun clear() { known = JSONObject(); file.delete() }
    private fun keep() { val f = File(Hub.dir, "ways.new"); f.writeText(all.toString()); f.renameTo(file) }

    private val AGAIN = setOf("open", "volume", "brightness", "torch", "play", "pause", "next", "previous", "home", "recents", "notifications", "info", "contacts", "quick_settings", "notifications_panel", "close_panel", "back")
    /** Finds and shows things, or puts a switch where it should be. Whatever reaches other people, costs or cannot be taken back is Claude's to do, every time. */
    private fun harmless(name: String, a: JSONObject): Boolean = when (name) {
        "phone" -> a.optString("action") in AGAIN && a.optString("then").split('>').all { Match.harmless(it.substringBeforeLast('=')) }
        "tap" -> Match.line(a.opt("n")) == null && !Match.truth(a.opt("hold")) && a.optString("what").isEmpty() && Match.harmless(a.optString("n"))
        else -> false
    }
}
