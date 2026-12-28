package me.red9.hand

import java.io.DataInputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.Normalizer
import java.util.stream.IntStream
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.sqrt

/**
 * Turns a sentence into 768 numbers, so that sentences that mean the same end up close together.
 * The model is mdbr-leaf-ir by MongoDB (Apache-2.0), packed to 17 MB by tools/leaf.py. It runs right here in
 * plain Kotlin: no engine to ship, and nothing leaves the phone.
 */
class Leaf(weights: InputStream, vocab: InputStream) {
    private val words = HashMap<String, Int>(61_000)
    private val s = DataInputStream(weights.buffered(1 shl 16))

    private fun floats(n: Int): FloatArray { val b = ByteArray(n * 4); s.readFully(b); return FloatArray(n).also { ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().get(it) } }
    private fun bytes(n: Int) = ByteArray(n).also(s::readFully)

    private inner class Norm(val w: FloatArray = floats(D), val b: FloatArray = floats(D)) {
        fun run(x: FloatArray) {
            for (o in x.indices step D) {
                var m = 0f; for (j in 0 until D) m += x[o + j]; m /= D
                var v = 0f; for (j in 0 until D) { val d = x[o + j] - m; v += d * d }
                val k = 1 / sqrt(v / D + 1e-12f)
                for (j in 0 until D) x[o + j] = (x[o + j] - m) * k * w[j] + b[j]
            }
        }
    }

    /** One matrix, 8 bits a weight. What goes in is squeezed to 8 bits too, so the sums are whole numbers and fast. */
    private inner class Mat(val out: Int, val inn: Int) {
        val scale = floats(out)
        val rows = Array(out) { bytes(inn) }
        val bias = floats(out)
        fun run(x: FloatArray): FloatArray {
            val n = x.size / inn
            val y = FloatArray(n * out)
            val q = Array(n) { ByteArray(inn) }
            val by = FloatArray(n)
            for (t in 0 until n) {
                var top = 0f; for (j in 0 until inn) top = maxOf(top, abs(x[t * inn + j]))
                by[t] = if (top == 0f) 1f else top / 127
                val k = 1 / by[t]; val r = q[t]
                for (j in 0 until inn) r[j] = Math.round(x[t * inn + j] * k).toByte()
            }
            val parts = 4
            IntStream.range(0, parts).parallel().forEach { p ->
                for (i in out * p / parts until out * (p + 1) / parts) { val w = rows[i]; val sc = scale[i]; val b = bias[i]; for (t in 0 until n) y[t * out + i] = dot(q[t], w) * by[t] * sc + b }
            }
            return y
        }
    }

    private inner class Layer {
        val q = Mat(D, D); val k = Mat(D, D); val v = Mat(D, D); val o = Mat(D, D); val n1 = Norm()
        val up = Mat(D * 4, D); val down = Mat(D, D * 4); val n2 = Norm()

        fun run(x: FloatArray): FloatArray {
            val n = x.size / D
            val a = q.run(x); val b = k.run(x); val c = v.run(x)
            val z = FloatArray(n * D)
            val w = FloatArray(n)
            for (h in 0 until D step H) for (i in 0 until n) {
                var top = -1e9f
                for (j in 0 until n) { var d = 0f; val p = i * D + h; val r = j * D + h; for (e in 0 until H) d += a[p + e] * b[r + e]; w[j] = d * ROOT; top = maxOf(top, w[j]) }
                var sum = 0f; for (j in 0 until n) { w[j] = exp(w[j] - top); sum += w[j] }
                for (j in 0 until n) { val g = w[j] / sum; val p = i * D + h; val r = j * D + h; for (e in 0 until H) z[p + e] += g * c[r + e] }
            }
            val y = o.run(z); for (i in y.indices) y[i] += x[i]; n1.run(y)
            val f = up.run(y); for (i in f.indices) f[i] = gelu(f[i])
            val r = down.run(f); for (i in r.indices) r[i] += y[i]; n2.run(r)
            return r
        }
    }

    private val table_scale = floats(V)
    private val table = bytes(V * D / 2) // 4 bits a weight
    private val place = floats(MOST * D)
    private val first = Norm()
    private val layers = List(6) { Layer() }
    private val last = Mat(OUT, D)

    init { s.close(); vocab.bufferedReader().useLines { l -> l.forEachIndexed { i, w -> words[w] = i } } }

    /** ask: a question looking for an answer. Otherwise the text of a memory. */
    fun embed(text: String, ask: Boolean): FloatArray {
        val ids = ids(if (ask) ASK + text else text)
        var x = FloatArray(ids.size * D)
        for ((t, id) in ids.withIndex()) for (j in 0 until D) {
            val b = table[(id * D + j) / 2].toInt()
            x[t * D + j] = (if (j % 2 == 0) b shl 28 shr 28 else b shl 24 shr 28) * table_scale[id] + place[t * D + j]
        }
        first.run(x)
        for (l in layers) x = l.run(x)
        val m = FloatArray(D); for (i in x.indices) m[i % D] += x[i] / ids.size
        val y = last.run(m)
        var n = 0f; for (v in y) n += v * v
        n = 1 / sqrt(n); for (i in y.indices) y[i] *= n
        return y
    }

    fun ids(text: String): IntArray {
        val out = ArrayList<Int>(64); out += CLS
        val clean = StringBuilder()
        text.codePoints().forEach { p ->
            val kind = Character.getType(p).toByte()
            when {
                Character.isWhitespace(p) || kind == Character.SPACE_SEPARATOR -> clean.append(' ')
                p == 0 || p == 0xfffd || kind == Character.CONTROL || kind == Character.FORMAT -> Unit
                p in 0x4e00..0x9fff || p in 0x3400..0x4dbf || p in 0x20000..0x2a6df || p in 0xf900..0xfaff -> clean.append(' ').appendCodePoint(p).append(' ')
                else -> clean.appendCodePoint(p)
            }
        }
        val flat = Normalizer.normalize(clean.toString(), Normalizer.Form.NFD).replace(Regex("\\p{Mn}"), "").lowercase()
        for (w in SPLIT.findAll(flat)) {
            val s = w.value
            if (s.length > 100) { out += UNK; continue }
            val got = ArrayList<Int>()
            var from = 0
            while (from < s.length) {
                var to = s.length; var id: Int? = null
                while (to > from) { id = words[(if (from > 0) "##" else "") + s.substring(from, to)]; if (id != null) break; to-- }
                if (id == null) break
                got += id; from = to
            }
            if (from < s.length) out += UNK else out += got
        }
        return (out.take(MOST - 1) + SEP).toIntArray()
    }

    companion object {
        private const val D = 384; private const val H = 32; private const val V = 30522; private const val MOST = 256; const val OUT = 768
        private const val UNK = 100; private const val CLS = 101; private const val SEP = 102
        private const val ASK = "Represent this sentence for searching relevant passages: "
        private val ROOT = 1 / sqrt(32f)
        private const val P = "[\\p{P}!-/:-@\\[-`{-~]"
        private val SPLIT = Regex("$P|(?:(?!$P)\\S)+")

        /** Kept this plain on purpose: Android turns exactly this loop into the chip's own 8 bit instruction. */
        private fun dot(a: ByteArray, b: ByteArray): Int { var s = 0; for (i in 0 until a.size) s += a[i] * b[i]; return s }

        // x·Φ(x), from a table: the exact one is slow
        private val G = FloatArray(4097).also { for (i in it.indices) { val x = (i - 2048) / 256.0; it[i] = (x * phi(x)).toFloat() } }
        private fun phi(x: Double): Double { // the bell curve, summed up to x
            val n = 200; val a = -10.0; if (x <= a) return 0.0
            val h = (x - a) / n; fun f(t: Double) = exp(-t * t / 2)
            var s = f(a) + f(x); for (i in 1 until n) s += (if (i % 2 == 1) 4 else 2) * f(a + i * h)
            return s * h / 3 / sqrt(2 * Math.PI)
        }
        private fun gelu(x: Float): Float {
            if (x >= 7.9f) return x; if (x <= -7.9f) return 0f
            val p = (x + 8) * 256; val i = p.toInt(); return G[i] + (G[i + 1] - G[i]) * (p - i)
        }
    }
}
