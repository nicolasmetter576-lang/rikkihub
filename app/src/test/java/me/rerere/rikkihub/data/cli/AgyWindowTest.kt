package me.rerere.rikkihub.data.cli

import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AgyWindowTest {
    private val full = "a".repeat(64)
    private val suffix = "b".repeat(64)

    @Test
    fun `window metadata binds both archives including empty and assistant-first windows`() {
        for (start in listOf(1, 128, 139, 140)) {
            val binding = "140 $start $full $suffix"
            val window = AgyWindow.decode(binding)
            assertEquals(140, window.count)
            assertEquals(start, window.start)
            assertEquals(full, window.fullHash)
            assertEquals(binding, window.encode())
        }
    }

    @Test
    fun `invalid cut points and incomplete archive proofs are not windows`() {
        for (broken in listOf(
            "0 0 $full $suffix", "140 0 $full $suffix",
            "140 141 $full $suffix", "140 -1 $full $suffix", "140 1 $full",
            "140 1 $full short", "140 1 short $suffix", "140 1 $full $suffix extra",
        )) {
            assertFailsWith<IllegalArgumentException>(broken) { AgyWindow.decode(broken) }
        }
        val odd = AgyWindow.decode("139 1 $full $suffix")
        assertEquals(139, odd.count)
        assertEquals(1, odd.start)
        assertEquals("139 1 $full $suffix", odd.encode())
    }

    @Test
    fun `a window counts sealed native steps independently of user messages`() {
        val bind = "140 139 $full $suffix 6"
        assertEquals(6, AgyWindow.decode(bind).sealedSteps)
        assertEquals(1, AgyWindow.decode("140 140 $full $suffix").sealedSteps)
        assertEquals(bind, AgyWindow.decode(bind).encode())
        val prefixOnly = "6 0 $full $suffix 7"
        assertEquals(prefixOnly, AgyWindow.decode(prefixOnly).encode())
    }
}
