package me.red9.hand

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One memory. kind: 'f' something it was told or learned, 'a' a job it did. */
class Note(val id: Long, val at: Long, val kind: Char, val text: String) {
    override fun toString() = "#$id ${SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(at))} $text"
}

/**
 * Long memory, built like `know`: short dated notes, found by meaning. A note that is no longer true is replaced
 * by a new one, not piled on top of it. Everything stays on the phone: the words in a small database, their meaning
 * in a file beside it (see [Near]).
 */
object Memory {
    private class Db(c: Context) : SQLiteOpenHelper(c, "memory.db", null, 2) {
        /** True right after a move from version 1. */
        var moved = false

        // x: when it was replaced, e: 1 once its meaning is in the file
        override fun onCreate(d: SQLiteDatabase) { d.execSQL("CREATE TABLE n (i INTEGER PRIMARY KEY AUTOINCREMENT, c INTEGER NOT NULL, k TEXT NOT NULL, t TEXT NOT NULL, x INTEGER NOT NULL DEFAULT 0, e BLOB)") }

        /** Version 1 kept the meaning in the database, as 768 floats. If this is cut short, nothing has changed and it runs again. */
        override fun onUpgrade(d: SQLiteDatabase, a: Int, b: Int) {
            var last = 0L
            do {
                val got = d.rawQuery("SELECT i, t, e FROM n WHERE i > $last AND x = 0 AND e IS NOT NULL ORDER BY i LIMIT 500", null).use { c ->
                    while (c.moveToNext()) { last = c.getLong(0); near.put(last, FloatArray(Leaf.OUT).also { ByteBuffer.wrap(c.getBlob(2)).asFloatBuffer().get(it) }, c.getString(1)) }
                    c.count
                }
            } while (got > 0)
            near.keep()
            d.execSQL("UPDATE n SET e = CASE WHEN x = 0 AND e IS NOT NULL THEN 1 END")
            moved = true
        }
    }

    private lateinit var app: Context
    private val near by lazy { Near(File(app.filesDir, "memory.near")) }
    private val db by lazy {
        val h = Db(app)
        h.writableDatabase.also { d ->
            if (h.moved) d.execSQL("VACUUM") // gives the room the floats took back to the phone
            // the file got lost: work it all out again
            if (d.rawQuery("SELECT max(i) FROM n WHERE e IS NOT NULL", null).use { it.moveToFirst(); it.getLong(0) } >= maxOf(near.size, 1)) d.execSQL("UPDATE n SET e = NULL")
        }
    }
    private var leaf: Leaf? = null
    private var rest: Job? = null
    /** How close a note must be to count. Measured with 24 questions on 600 real notes: right ones 0.23 to 0.47, nonsense up to 0.32. */
    private const val CLOSE = 0.30f

    fun open(c: Context) { app = c }

    /** The model takes about 20 MB while awake, so it goes back to sleep. */
    @Synchronized private fun embed(t: String, ask: Boolean): FloatArray {
        val l = leaf ?: Leaf(app.assets.open("leaf.bin"), app.assets.open("vocab.txt")).also { leaf = it }
        rest?.cancel(); rest = Hub.scope.launch { delay(120_000); synchronized(this@Memory) { leaf = null } }
        return l.embed(t, ask)
    }

    /** They are about to ask something. */
    fun ready() { if (leaf == null) Hub.scope.launch(Dispatchers.Default) { synchronized(this@Memory) { if (leaf == null) embed("hello", true) } } }

    private fun read(where: String, vararg a: String): List<Note> = db.rawQuery("SELECT i, c, k, t FROM n WHERE x = 0 AND $where", a).use { c ->
        buildList { while (c.moveToNext()) add(Note(c.getLong(0), c.getLong(1), c.getString(2)[0], c.getString(3))) }
    }

    fun save(text: String, kind: Char = 'f', replaces: Long? = null): Long {
        val t = text.replace(Regex("\\s+"), " ").trim().take(540)
        if (t.isEmpty()) return 0
        if (kind != 'a') Ways.clear()
        val same = read("lower(t) = lower(?)", t).firstOrNull()
        val id = same?.id ?: db.insert("n", null, ContentValues().apply { put("c", System.currentTimeMillis()); put("k", kind.toString()); put("t", t) })
        if (replaces != null && replaces != id) { db.execSQL("UPDATE n SET x = ? WHERE i = ?", arrayOf(System.currentTimeMillis(), replaces)); near.drop(replaces) }
        Hub.scope.launch(Dispatchers.Default) { learn() }
        return id
    }

    /** A job that is over. The same job done again takes the place of the last time. way: the steps, when all of them worked. */
    fun did(job: String, how: String, way: String) {
        val head = "Did: ${job.replace(Regex("\\s+"), " ").trim().take(200)} ->"
        val old = read("k = 'a' AND lower(substr(t, 1, ${head.length})) = lower(?)", head).lastOrNull()
        save("$head ${how.take(160)}" + if (way.isEmpty()) "" else " Way: ${way.take(160)}", 'a', old?.id)
    }

    fun forget(id: Long): Boolean = (db.delete("n", "i = ?", arrayOf(id.toString())) > 0).also { near.drop(id); Ways.clear() }
    fun clear() { near.clear(); Ways.clear(); db.delete("n", null, null) }
    fun count() = db.rawQuery("SELECT count(*) FROM n WHERE x = 0", null).use { it.moveToFirst(); it.getInt(0) }

    /** Works out the meaning of notes that do not have one yet. */
    @Synchronized private fun learn() {
        for (n in read("e IS NULL")) {
            near.put(n.id, embed(n.text, false), n.text); near.keep()
            if (db.update("n", ContentValues().apply { put("e", 1) }, "i = ? AND x = 0", arrayOf(n.id.toString())) == 0) near.drop(n.id) // forgotten meanwhile
        }
    }

    /** The notes that answer this, best first. Meaning does most of it, a shared word helps a name or number along. */
    fun ask(q: String, most: Int = 8): List<Note> {
        learn()
        return near.ask(embed(q, true), Match.words(q), CLOSE, most) { read("i = ?", "$it").firstOrNull() }
    }

    /** What a new call starts with: the newest notes. The rest is one recall away. */
    fun newest(most: Int = 15) = read("1 ORDER BY c DESC, i DESC LIMIT $most").reversed()
}
