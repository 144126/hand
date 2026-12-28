package me.red9.hand

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One memory. kind: 'f' something it was told or learned, 'a' a job it did. */
class Note(val id: Long, val at: Long, val kind: Char, val text: String, val vec: FloatArray?) {
    override fun toString() = "#$id ${SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(at))} $text"
}

/**
 * Long memory, built like `know`: short dated notes, found by meaning. A note that is no longer true is replaced
 * by a new one, not piled on top of it. Everything stays in one small database on the phone.
 */
object Memory {
    private class Db(c: Context) : SQLiteOpenHelper(c, "memory.db", null, 1) {
        // x: when it was replaced, e: its meaning as numbers, null until worked out
        override fun onCreate(d: SQLiteDatabase) { d.execSQL("CREATE TABLE n (i INTEGER PRIMARY KEY AUTOINCREMENT, c INTEGER NOT NULL, k TEXT NOT NULL, t TEXT NOT NULL, x INTEGER NOT NULL DEFAULT 0, e BLOB)") }
        override fun onUpgrade(d: SQLiteDatabase, a: Int, b: Int) = Unit
    }

    private lateinit var app: Context
    private val db by lazy { Db(app).writableDatabase }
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

    private fun read(where: String, vararg a: String): List<Note> = db.rawQuery("SELECT i, c, k, t, e FROM n WHERE x = 0 AND $where", a).use { c ->
        buildList { while (c.moveToNext()) add(Note(c.getLong(0), c.getLong(1), c.getString(2)[0], c.getString(3), c.getBlob(4)?.let { b -> FloatArray(b.size / 4).also { ByteBuffer.wrap(b).asFloatBuffer().get(it) } })) }
    }

    fun save(text: String, kind: Char = 'f', replaces: Long? = null): Long {
        val t = text.replace(Regex("\\s+"), " ").trim().take(540)
        if (t.isEmpty()) return 0
        val same = read("lower(t) = lower(?)", t).firstOrNull()
        val id = same?.id ?: db.insert("n", null, ContentValues().apply { put("c", System.currentTimeMillis()); put("k", kind.toString()); put("t", t) })
        if (replaces != null && replaces != id) db.execSQL("UPDATE n SET x = ? WHERE i = ?", arrayOf(System.currentTimeMillis(), replaces))
        Hub.scope.launch(Dispatchers.Default) { learn() }
        return id
    }

    fun forget(id: Long) = db.delete("n", "i = ?", arrayOf(id.toString())) > 0
    fun clear() { db.delete("n", null, null) }
    fun count() = db.rawQuery("SELECT count(*) FROM n WHERE x = 0", null).use { it.moveToFirst(); it.getInt(0) }

    /** Works out the meaning of notes that do not have one yet. */
    @Synchronized private fun learn() {
        for (n in read("e IS NULL")) {
            val v = embed(n.text, false)
            db.update("n", ContentValues().apply { put("e", ByteBuffer.allocate(v.size * 4).also { it.asFloatBuffer().put(v) }.array()) }, "i = ?", arrayOf(n.id.toString()))
        }
    }

    /** The notes that answer this, best first. Meaning does most of it, a shared word helps a name or number along. */
    fun ask(q: String, most: Int = 8): List<Note> {
        learn()
        val v = embed(q, true)
        val want = Match.words(q)
        return read("e IS NOT NULL").map { n ->
            var s = 0f; val e = n.vec!!; for (i in v.indices) s += v[i] * e[i]
            val both = Match.words(n.text).count { it in want }
            n to s + if (want.isEmpty()) 0f else 0.15f * both / want.size
        }.filter { it.second >= CLOSE }.sortedByDescending { it.second }.take(most).map { it.first }
    }

    /** What a new call starts with: the newest notes. The rest is one recall away. */
    fun newest(most: Int = 15) = read("1 ORDER BY c DESC, i DESC LIMIT $most").reversed()
}
