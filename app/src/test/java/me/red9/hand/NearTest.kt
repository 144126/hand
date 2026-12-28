package me.red9.hand

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.util.Random
import kotlin.math.sqrt

/** The file of meanings, against the slow way: every note, exact numbers, every word. */
class NearTest {
    @get:Rule val tmp = TemporaryFolder()
    private val r = Random(5)
    private val names = "ada bola chidi dayo efua femi grace hassan ife joy kemi lola musa ngozi obi peter".split(' ')
    private val things = "birthday phone rent wifi keys car school lunch gym doctor flight visa laptop music garden shoes".split(' ')

    private fun unit(f: (Int) -> Double) = FloatArray(Leaf.OUT) { f(it).toFloat() }.also { v -> val k = sqrt(v.sumOf { (it * it).toDouble() }).toFloat(); for (i in v.indices) v[i] /= k }
    private val topics = List(12) { unit { r.nextGaussian() } }
    private fun about(t: Int, stray: Double) = unit { topics[t][it] + stray * r.nextGaussian() / 27.7 }

    private val notes = List(3000) { i -> Note(i + 1L, 0, 'f', "${names[r.nextInt(16)]} and ${names[r.nextInt(16)]}: ${things[i % 12]} ${things[r.nextInt(16)]} ${r.nextInt(500)}") }
    private val vecs = notes.map { about((it.id % 12).toInt(), 0.5 + 2 * r.nextDouble()) }

    private fun score(v: FloatArray, want: Set<String>, i: Int): Float {
        val s = v.indices.sumOf { (v[it] * vecs[i][it]).toDouble() }.toFloat()
        return s + if (want.isEmpty()) 0f else 0.15f * Match.words(notes[i].text).count { it in want } / want.size
    }

    private fun full() = Near(tmp.newFile()).also { n -> notes.forEachIndexed { i, x -> n.put(x.id, vecs[i], x.text) } }

    @Test fun finds_what_the_slow_way_finds() {
        val near = full()
        var same = 0; var all = 0
        repeat(60) { k ->
            val q = about(k % 12, 0.5 + k % 5 * 0.6); val want = if (k % 6 == 0) emptySet() else Match.words("${names[k % 16]}'s ${things[k % 16]} ${things[k * 7 % 16]}")
            var read = 0
            val got = near.ask(q, want, 0.30f, 8) { read++; notes[it.toInt() - 1] }.map { it.id.toInt() - 1 }
            val slow = notes.indices.map { it to score(q, want, it) }.filter { it.second >= 0.30f }.sortedByDescending { it.second }.take(8)
            assertEquals(slow.size, got.size)
            // 8 bits instead of 32 can only swap notes that are as good as equal
            for ((a, b) in slow.map { it.second }.zip(got.map { score(q, want, it) })) assertEquals(a, b, 0.004f)
            assertTrue("read $read", read < 120)
            same += got.count { g -> slow.any { it.first == g } }; all += slow.size
        }
        assertTrue("$same of $all", all > 300 && same >= all * 0.97)
    }

    @Test fun gone_notes_stay_gone() {
        val near = full(); val q = vecs[41]
        fun ask(gone: Set<Long> = emptySet()) = near.ask(q, emptySet(), 0.30f, 8) { id -> notes[id.toInt() - 1].takeIf { id !in gone } }.map { it.id }
        assertEquals(42L, ask().first())
        val was = ask(setOf(42L)); assertTrue(42L !in was) // gone from the database, the file not told yet
        near.drop(42); assertEquals(was, ask())
        val size = near.size; near.drop(0); near.drop(-3); near.drop(987_654_321_000); assertEquals(size, near.size) // made up numbers must not blow the file up
        near.put(42, q, notes[41].text); assertEquals(42L, ask().first())
        near.clear(); assertEquals(0, near.size); assertEquals(emptyList<Long>(), ask())
        near.put(3000, vecs[2999], "after a clear the numbers go on"); assertEquals(3001, near.size) // all empty places before it
        assertEquals(listOf(3000L), near.ask(vecs[2999], emptySet(), 0.30f, 8) { notes[it.toInt() - 1] }.map { it.id })
    }

    @Test fun a_half_written_end_does_no_harm() {
        val f = tmp.newFile(); val near = Near(f); for (i in 0..9) near.put(i + 1L, vecs[i], notes[i].text); near.keep()
        java.io.RandomAccessFile(f, "rw").use { it.setLength(it.length() - 300) }
        val again = Near(f); assertEquals(10, again.size) // places 0 to 9, note 10 has to be worked out again
        assertEquals(9L, again.ask(vecs[8], emptySet(), 0.30f, 8) { notes[it.toInt() - 1] }.first().id)
        again.put(10, vecs[9], notes[9].text); assertEquals(10L, again.ask(vecs[9], emptySet(), 0.30f, 8) { notes[it.toInt() - 1] }.first().id)
    }
}
