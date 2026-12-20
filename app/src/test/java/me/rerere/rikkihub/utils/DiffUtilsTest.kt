package me.rerere.rikkihub.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DiffUtilsTest {
    @Test
    fun `large workspace edit shows the real line numbers and surrounding text`() {
        val prefix = "行\r\n".repeat(100_000)
        val diff = workspaceEditDiff(prefix + "原文\n后", prefix + "改文\n后", "文稿.md")!!
        assertTrue(diff.contains("@@ -99998,5 +99998,5 @@"))
        assertTrue(diff.endsWith(" 行\n-原文\n+改文\n 后"))
    }

    @Test
    fun `very long line keeps both sides of the edit and does not split emoji`() {
        val padding = "🎯".repeat(200_000)
        val diff = workspaceEditDiff(padding + "a旧b" + padding, padding + "a新b" + padding, "line")!!
        assertTrue(diff.length < 20_000)
        assertTrue(diff.contains("a旧b") && diff.contains("a新b") && diff.contains("…"))
        assertEquals(diff, diff.encodeToByteArray().decodeToString())
    }


    @Test
    fun `returns null when texts are identical`() {
        assertNull(generateUnifiedDiff("a\nb\nc", "a\nb\nc", "file.txt"))
    }

    @Test
    fun `generates unified diff for single line replacement`() {
        val diff = generateUnifiedDiff(
            oldText = "line1\nline2\nline3",
            newText = "line1\nchanged\nline3",
            path = "file.txt",
        )
        assertEquals(
            """
            --- a/file.txt
            +++ b/file.txt
            @@ -1,3 +1,3 @@
             line1
            -line2
            +changed
             line3
            """.trimIndent(),
            diff,
        )
    }

    @Test
    fun `generates diff for appended lines`() {
        val diff = generateUnifiedDiff(
            oldText = "line1\nline2",
            newText = "line1\nline2\nline3",
            path = "file.txt",
        )!!
        assertEquals(listOf("+line3"), diff.lines().filter { it.startsWith("+") && !it.startsWith("+++") })
    }

    @Test
    fun `splits distant changes into separate hunks`() {
        val oldLines = (1..20).map { "line$it" }
        val newLines = oldLines.toMutableList().also {
            it[0] = "changed1"
            it[19] = "changed20"
        }
        val diff = generateUnifiedDiff(
            oldText = oldLines.joinToString("\n"),
            newText = newLines.joinToString("\n"),
            path = "file.txt",
        )!!
        assertEquals(2, diff.lines().count { it.startsWith("@@") })
    }

    @Test
    fun `merges nearby changes into one hunk`() {
        val oldLines = (1..10).map { "line$it" }
        val newLines = oldLines.toMutableList().also {
            it[2] = "changed3"
            it[5] = "changed6"
        }
        val diff = generateUnifiedDiff(
            oldText = oldLines.joinToString("\n"),
            newText = newLines.joinToString("\n"),
            path = "file.txt",
        )!!
        assertEquals(1, diff.lines().count { it.startsWith("@@") })
    }

    @Test
    fun `handles replace all style multiple replacements`() {
        val diff = generateUnifiedDiff(
            oldText = "foo\nbar\nfoo",
            newText = "baz\nbar\nbaz",
            path = "file.txt",
        )!!
        assertEquals(
            listOf("-foo", "-foo"),
            diff.lines().filter { it.startsWith("-") && !it.startsWith("---") },
        )
        assertEquals(
            listOf("+baz", "+baz"),
            diff.lines().filter { it.startsWith("+") && !it.startsWith("+++") },
        )
    }
}
