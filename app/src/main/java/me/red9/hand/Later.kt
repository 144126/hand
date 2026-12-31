package me.red9.hand

import android.os.SystemClock
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/** Something slow that a job is waiting for, such as an install. words may be empty: then it is just time passing. */
class Wait(val words: String, val job: String, val pkg: String, val end: Long, val sec: Int, val at: Int = 0)

/** Watches the phone for slow things, so the voice is free to talk, or gone, and is called back when they happen. */
object Later {
    private val list = ArrayList<Wait>()
    private class App(val pkg: String, val name: String, val at: Long)
    private val fresh = ArrayDeque<App>() // apps that were just installed
    private var loop: Job? = null

    /** What it is waiting for, for the screen. Empty when nothing. */
    val shown = MutableStateFlow("")

    @Synchronized fun add(w: Wait) {
        list.removeAll { it.words.equals(w.words, true) }
        list += w; show()
        if (loop?.isActive != true) loop = Hub.scope.launch { watch() }
    }

    @Synchronized fun clear() { list.clear(); show() }
    @Synchronized private fun all() = list.toList()
    @Synchronized private fun take(w: Wait) = list.remove(w).also { show() }
    private fun show() { shown.value = list.joinToString(" and ") { it.words.ifEmpty { "${it.sec} seconds" } } }

    private fun happened(w: Wait, what: String) { if (take(w)) Voice.happened(what, w.job) }

    /** An app has just arrived on the phone, or a newer version of one. */
    fun installed(pkg: String, name: String, update: Boolean) {
        synchronized(fresh) { fresh.addLast(App(pkg, name, SystemClock.uptimeMillis())); while (fresh.size > 10) fresh.removeFirst() }
        val l = all()
        for (i in Match.waits_for(name, update, l.map { it.words to it.job })) happened(l[i], "“$name” is ${if (update) "updated" else "installed"} now.")
    }

    fun removed(pkg: String) { synchronized(fresh) { fresh.removeAll { it.pkg == pkg } } }

    /** The app these words are about, if it landed after this moment. */
    fun landed(words: String, job: String, since: Long): String? = synchronized(fresh) { fresh.filter { it.at >= since } }.lastOrNull { Match.waits_for(it.name, false, listOf(words to job)).isNotEmpty() }?.name

    fun noted(app: String, text: String) { for (w in all()) if (w.words.isNotEmpty() && Match.shows("$app: $text", w.words)) happened(w, "A notification from $app says: “${text.take(300)}”.") }

    private suspend fun watch() {
        var read = 0L
        while (true) {
            synchronized(this) { if (list.isEmpty()) { loop = null; return } }
            delay(1000)
            val s = HandService.it ?: continue
            val t = SystemClock.uptimeMillis()
            for (w in all()) if (t > w.end) happened(w, if (w.words.isEmpty()) "The ${w.sec} seconds are over." else "“${w.words}” has still not shown up after ${w.sec / 60} minutes. Look at what is in the way.")
            if (s.last_event < read && all().all { it.at == s.at }) continue // nothing on the screen moved
            for ((place, waits) in all().groupBy { it.at }) {
                val front = s.top_root(place)?.packageName?.toString() ?: continue
                if (front == s.packageName) continue // our own chat always has the words in it
                val here = waits.filter { it.words.isNotEmpty() && (it.pkg.isEmpty() || it.pkg == front) }
                if (here.isEmpty() || !s.hands.busy.tryLock()) continue
                val scr = try { read = t; s.on(place) { s.eyes.read() } } finally { s.hands.busy.unlock() }
                for (w in here) if (Match.shows(scr.text, w.words)) happened(w, "“${w.words}” is on the screen now.")
            }
        }
    }
}
