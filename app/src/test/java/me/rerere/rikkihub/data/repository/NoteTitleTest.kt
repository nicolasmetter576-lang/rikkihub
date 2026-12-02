package me.rerere.rikkihub.data.repository

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class NoteTitleTest {
    private fun referenceDisplay(content: String): String {
        val title = content.lineSequence().firstOrNull { it.isNotBlank() }?.removePrefix("# ")?.trim().orEmpty()
        return title.substring(0, title.offsetByCodePoints(0, minOf(40, title.codePointCount(0, title.length))))
    }

    private class GuardedCharSequence(private val backing: String) : CharSequence {
        var reads = 0
            private set

        override val length: Int get() = backing.length

        override fun get(index: Int): Char {
            reads++
            return backing[index]
        }

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence =
            backing.substring(startIndex, endIndex)

        override fun toString(): String {
            throw AssertionError("Full CharSequence.toString() must not be called")
        }
    }

    @Test
    fun charSequenceDisplayMatchesStringDisplayAcrossEdgeCases() {
        val cases = listOf(
            "",
            " ",
            " \t\r\n  \r  \n",
            "# Title\nSecond line",
            "# ",
            "#\nSecond line",
            "#   \nSecond line",
            "# \r\nSecond line",
            "   # Hello",
            "\t# Indented hash",
            "# # Heading level two",
            "  \r\n\t\r#   Trimmed Heading   \r\nBody",
            "Plain first line\n# Heading on second line",
            "　　中文全角缩进标题  \n正文",
            "# " + "🌙".repeat(40),
            "# " + "🌙".repeat(45) + "\nMore",
            "# " + "a".repeat(39) + " b",
            "# " + "a".repeat(39) + "     \nNext",
            "# " + "a".repeat(39) + "     ",
            "a".repeat(40) + "   \rRest",
        )
        for (raw in cases) {
            val expected = referenceDisplay(raw)
            val seq = GuardedCharSequence(raw)
            assertEquals("Mismatch for <${raw.replace("\r", "\\r").replace("\n", "\\n")}>", expected, NoteTitle.display(seq))
            assertEquals(expected, NoteTitle.display(raw))
        }
    }

    @Test
    fun longSingleLineNoteReadsBoundedPrefixWithoutFullCopy() {
        val raw = "# 章节速记：" + "正文内容".repeat(20_000)
        val seq = GuardedCharSequence(raw)
        val actual = NoteTitle.display(seq)
        assertEquals(referenceDisplay(raw), actual)
        assertEquals(40, actual.codePointCount(0, actual.length))
        assertTrue("Expected bounded prefix scan, but read ${seq.reads} chars", seq.reads < 100)
    }
}
