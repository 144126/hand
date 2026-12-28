package me.red9.hand

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * What each note means, in one flat file: note 5 sits in place 5, 804 bytes each. A question reads it front to back
 * through one small buffer, so it needs next to no memory however many notes there are. Words and dates stay in the
 * database, and only a note that still exists there counts, so a crash halfway does no harm.
 */
class Near(f: File) {
    private val file = RandomAccessFile(f, "rw")

    /** How many places the file has. */
    val size get() = file.length() / SIZE

    /** One place: how much a step is worth, a 256 bit mark of the words in the note, and its numbers in 8 bits each. */
    @Synchronized fun put(id: Long, v: FloatArray, text: String) {
        val step = v.maxOf { abs(it) } / 127
        val b = ByteBuffer.allocate(SIZE).putFloat(step)
        for (w in Match.words(text)) bit(w).let { b.put(4 + it / 8, (b.get(4 + it / 8).toInt() or (1 shl it % 8)).toByte()) }
        b.position(HEAD); b.put(small(v, step))
        file.seek(id * SIZE); file.write(b.array())
    }

    @Synchronized fun drop(id: Long) { if (id in 0 until size) { file.seek(id * SIZE); file.write(ByteArray(SIZE)) } }
    @Synchronized fun clear() = file.setLength(0)
    /** Safe on the disk from here on. */
    @Synchronized fun keep() = file.fd.sync()

    /**
     * The closest notes, best first: how alike the meaning is, plus up to [EXTRA] for shared words. The marks can only
     * guess too high about words, so going from the best guess down, it can stop reading notes once no other can win.
     */
    @Synchronized fun ask(v: FloatArray, want: Set<String>, close: Float, most: Int, note: (Long) -> Note?): List<Note> {
        val step = v.maxOf { abs(it) } / 127; val q = small(v, step)
        val bits = want.map(::bit).toIntArray()
        val page = ByteArray(SIZE * 64); val b = ByteBuffer.wrap(page); val one = ByteArray(OUT)
        var hits = LongArray(256); var n = 0
        var id = 0L
        while (true) {
            file.seek(id * SIZE)
            val got = file.read(page) / SIZE; if (got <= 0) break
            for (o in 0 until got * SIZE step SIZE) {
                val k = b.getFloat(o)
                if (k > 0) {
                    System.arraycopy(page, o + HEAD, one, 0, OUT)
                    var s = Leaf.dot(q, one) * step * k
                    if (bits.isNotEmpty()) s += EXTRA * bits.count { page[o + 4 + it / 8].toInt() shr it % 8 and 1 == 1 } / bits.size
                    if (s >= close) { if (n == hits.size) hits = hits.copyOf(n * 2); hits[n++] = s.toRawBits().toLong() shl 32 or id }
                }
                id++
            }
        }
        hits.sort(0, n)
        val best = ArrayList<Pair<Note, Float>>()
        for (i in n - 1 downTo 0) {
            var s = Float.fromBits((hits[i] shr 32).toInt())
            if (best.size == most && s < best.last().second) break
            val x = note(hits[i] and 0xffffffffL) ?: continue
            if (bits.isNotEmpty()) { val w = Match.words(x.text); val m = w.map(::bit).toSet(); s += EXTRA * (want.count { it in w } - bits.count { it in m }) / bits.size }
            if (s < close) continue
            best += x to s; best.sortWith(compareBy({ -it.second }, { it.first.id })); if (best.size > most) best.removeAt(most)
        }
        return best.map { it.first }
    }

    private companion object {
        const val OUT = Leaf.OUT; const val HEAD = 4 + 32; const val SIZE = HEAD + OUT; const val EXTRA = 0.15f
        fun small(v: FloatArray, step: Float) = ByteArray(v.size) { Math.round(v[it] / step).toByte() }
        /** Which bit of the mark stands for this word. If this or Match.words ever changes, every place has to be written again. */
        fun bit(w: String) = w.hashCode() * -0x61c88647 ushr 24
    }
}
