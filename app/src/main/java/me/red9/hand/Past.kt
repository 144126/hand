package me.red9.hand

import org.json.JSONObject
import java.io.File

/** One thing that happened. who: 'e' they said it, 'h' hand said it, 't' a step with what came back, 'p' news from the phone. */
class Moment(val who: Char, val text: String, val result: String, val at: Long)

/**
 * The whole conversation, word for word, steps and answers included. The voice services forget a call soon
 * after it ends, so a new line gets this and goes on as if it had never dropped.
 */
object Past {
    private val all = ArrayList<Moment>()
    private val file get() = File(Hub.dir, "past.jsonl")

    @Synchronized fun add(who: Char, text: String, result: String = "", at: Long = System.currentTimeMillis()) {
        if (text.isBlank()) return
        val m = Moment(who, text.trim(), result.take(6000), at)
        all += m
        if (all.size > 1500) { all.subList(0, 500).clear(); runCatching { file.writeText(all.joinToString("") { json(it) }) } } else runCatching { file.appendText(json(m)) }
    }

    @Synchronized fun clear() { all.clear(); file.delete() }

    @Synchronized fun load(chat: List<Line>) {
        if (file.exists()) runCatching { file.forEachLine { l -> runCatching { JSONObject(l).let { all += Moment(it.getString("w")[0], it.getString("t"), it.optString("r"), it.getLong("at")) } } } }
        else chat.filter { it.who != 's' }.forEach { add(it.who, it.text, at = 0) } // from before this file existed
    }

    @Synchronized fun last(who: Char, since: Long) = all.lastOrNull { it.who == who }?.takeIf { it.at >= since }?.text

    @Synchronized fun tell(since: Long, most: Int) = write(all.filter { it.at >= since }, System.currentTimeMillis(), most)

    private fun json(m: Moment) = JSONObject().put("w", m.who.toString()).put("t", m.text).put("r", m.result).put("at", m.at).toString() + "\n"

    /** Every word stays. Old screens go, because they are not on the phone any more: only the last few steps keep theirs. */
    fun write(list: List<Moment>, now: Long, most: Int): String {
        val l = list.sortedBy { it.at }
        val full = l.indices.filter { l[it].who == 't' }.takeLast(3).toSet()
        val out = ArrayDeque<String>()
        var size = 0
        var next = now
        for (i in l.indices.reversed()) {
            val m = l[i]
            val gap = if (m.at == 0L) null else pause(next - m.at)
            if (m.at > 0) next = m.at
            val s = when (m.who) {
                'e' -> "They said: ${m.text}"
                'h' -> "You said: ${m.text}"
                't' -> "You did: ${m.text} -> ${if (i in full) m.result else m.result.substringBefore("\n\nSCREEN NOW:").take(1500)}"
                else -> m.text
            } + (gap?.let { "\n($it)" } ?: "")
            if (size + s.length > most) break
            size += s.length + 1
            out.addFirst(s)
        }
        return out.joinToString("\n")
    }

    private fun pause(ms: Long): String? {
        val min = ms / 60_000
        return when { min < 10 -> null; min < 90 -> "$min minutes later"; min < 36 * 60 -> "${(min + 30) / 60} hours later"; else -> "${(min + 720) / 1440} days later" }
    }
}
