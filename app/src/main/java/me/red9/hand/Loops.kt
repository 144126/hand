package me.red9.hand

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Jobs that are done again and again, whoever does the thinking. Claude Code has /loop, but its clock lives in its own
 * process, and that ends or stands still when the phone sleeps. So Android's alarms keep the time, and nothing runs in between.
 */
object Loops {
    class Loop(val id: Int, val job: String, val min: Int, val left: Int, val next: Long, val far: Boolean) // left: how many more times, 0: until it is stopped. far: a computer asked for it

    private val file get() = File(Hub.dir, "loops.json")
    private var list = listOf<Loop>()
    /** For the screen. Empty when nothing repeats. */
    val shown = MutableStateFlow("")

    /** The service is up: goes on with what was left when the phone was switched off. */
    @Synchronized fun load() {
        list = runCatching { JSONArray(file.readText()).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.map { Loop(it.getInt("id"), it.getString("job"), it.getInt("min"), it.getInt("left"), it.getLong("next"), it.optBoolean("far")) } }.getOrDefault(emptyList())
        set(list)
    }

    @Synchronized fun add(job: String, min: Int, times: Int): Loop {
        val l = Loop((list.maxOfOrNull { it.id } ?: 0) + 1, job, min, times, System.currentTimeMillis() + min * 60_000L, Link.running)
        set(list.filter { !it.job.equals(job, true) } + l)
        return l
    }

    /** id 0: all of them. Returns the jobs that ended. */
    @Synchronized fun end(id: Int = 0): List<String> { val (out, rest) = list.partition { id == 0 || it.id == id }; if (out.isNotEmpty()) set(rest); return out.map { it.job } }
    @Synchronized fun all() = list

    @Synchronized private fun set(l: List<Loop>) {
        list = l
        file.writeText(JSONArray(l.map { JSONObject().put("id", it.id).put("job", it.job).put("min", it.min).put("left", it.left).put("next", it.next).put("far", it.far) }).toString())
        shown.value = l.joinToString(" and ") { "${it.job}, every ${it.min} min" }
        val am = App.it.getSystemService(AlarmManager::class.java)
        val ring = PendingIntent.getBroadcast(App.it, 1, Intent(App.it, Tick::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val t = l.minOfOrNull { it.next } ?: return am.cancel(ring)
        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t, ring)
    }

    @Synchronized fun due() {
        val now = System.currentTimeMillis(); val (ripe, rest) = list.partition { it.next <= now + 1000 }
        // counted from now: rounds that were slept through are not made up for
        set(rest + ripe.filter { it.left != 1 }.map { Loop(it.id, it.job, it.min, maxOf(0, it.left - 1), now + it.min * 60_000L, it.far) })
        ripe.forEach { Voice.round(it) }
    }

    class Tick : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            if (HandService.it == null) return // off, or not up yet: it looks by itself when it comes up
            c.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "hand:again").acquire(60_000)
            due()
        }
    }
}
