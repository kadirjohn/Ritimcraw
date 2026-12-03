package com.ritim.ritimcraw.data.timeline

import java.text.BreakIterator
import java.util.Locale
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * WP 5.2 — grapheme counting for title animation (plan acceptance). The device
 * uses android.icu's character iterator; here the JVM's iterator stands in and
 * [GraphemeClusters] restores the emoji clusters it splits. Device parity: §9.
 */
class TitleGraphemeTest {

    private fun jdkBoundaries(text: String): IntArray {
        val it = BreakIterator.getCharacterInstance(Locale.ROOT)
        it.setText(text)
        val out = ArrayList<Int>()
        var b = it.first()
        while (b != BreakIterator.DONE) {
            out += b
            b = it.next()
        }
        return out.toIntArray()
    }

    private fun count(text: String) = GraphemeClusters.starts(text, jdkBoundaries(text)).size

    @Test
    fun graphemeFixtures() {
        assertEquals(6, count("İıŞşĞğ"))
        assertEquals(1, count("👍🏽"))
        assertEquals(1, count("🇹🇷"))
        assertEquals(2, count("🇹🇷🇹🇷"))
        assertEquals(1, count("👨‍👩‍👧‍👦"))
        assertEquals(12, count("Merhaba שלום")) // mixed LTR / RTL: 7 + space + 4
        assertEquals(2, count("éx")) // combining acute stays with its base
        assertEquals(0, count(""))

        // Starts are UTF-16 offsets of each cluster; already-correct boundaries pass through.
        val s = "a👍🏽🇹🇷b"
        val starts = GraphemeClusters.starts(s, jdkBoundaries(s))
        assertArrayEquals(intArrayOf(0, 1, 5, 9), starts)
        assertArrayEquals(starts, GraphemeClusters.starts(s, intArrayOf(0, 1, 5, 9, s.length)))
    }
}
