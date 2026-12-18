package me.rerere.rikkihub.data.workspace

import me.rerere.rikkihub.ui.components.message.computeSourceLineCharRange
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceLinkRefsTest {
    private val cwd = "/workspace"

    @Test
    fun `parses antigravity file uri with CJK path and L1 anchor`() {
        val ref = WorkspaceLinkRefs.parse(
            "file:///workspace/第14章/场景4-情报汇总与脱困线索.md#L1",
            cwd,
        )
        assertEquals(
            WorkspaceLinkRef(
                guestPath = "/workspace/第14章/场景4-情报汇总与脱困线索.md",
                fallbackPath = null,
                lines = 1..1,
            ),
            ref,
        )
    }

    @Test
    fun `parses percent-encoded paths, angle brackets, and line range variants`() {
        assertEquals(
            WorkspaceLinkRef(
                guestPath = "/workspace/第14章/场景 4.md",
                lines = 128..136,
            ),
            WorkspaceLinkRefs.parse(
                "<file:///workspace/%E7%AC%AC14%E7%AB%A0/%E5%9C%BA%E6%99%AF%204.md#L128-L136>",
                cwd,
            ),
        )
        assertEquals(
            WorkspaceLinkRef(
                guestPath = "/workspace/src/main.kt",
                lines = 42..50,
            ),
            WorkspaceLinkRefs.parse("file://localhost/workspace/src/main.kt#L42C5-L50C12", cwd),
        )
        assertEquals(
            WorkspaceLinkRef(
                guestPath = "/workspace/notes.md",
                lines = 19..19,
            ),
            WorkspaceLinkRefs.parse("file:///workspace/notes.md?line=19", cwd),
        )
    }

    @Test
    fun `parses colon line suffixes and keeps literal fallback path`() {
        val ref = WorkspaceLinkRefs.parse("/workspace/第14章/场景4.md:42:8", cwd)
        assertEquals(
            WorkspaceLinkRef(
                guestPath = "/workspace/第14章/场景4.md",
                fallbackPath = "/workspace/第14章/场景4.md:42:8",
                lines = 42..42,
            ),
            ref,
        )

        val rangeRef = WorkspaceLinkRefs.parse("./draft.md:10-25", "/workspace/book")
        assertEquals(
            WorkspaceLinkRef(
                guestPath = "/workspace/book/draft.md",
                fallbackPath = "/workspace/book/draft.md:10-25",
                lines = 10..25,
            ),
            rangeRef,
        )
    }

    @Test
    fun `supports guest mounts while leaving bare web domains and external schemes untouched`() {
        assertEquals("/tmp/report.txt", WorkspaceLinkRefs.parse("/tmp/report.txt", cwd)?.guestPath)
        assertEquals("/upload/spec.pdf", WorkspaceLinkRefs.parse("/upload/spec.pdf", cwd)?.guestPath)
        assertEquals("/tool_outputs/log.txt", WorkspaceLinkRefs.parse("/tool_outputs/log.txt", cwd)?.guestPath)
        assertEquals("/device/docs/a.md", WorkspaceLinkRefs.parse("/device/docs/a.md", cwd)?.guestPath)

        assertNull(WorkspaceLinkRefs.parse("https://example.com/workspace/a.md", cwd))
        assertNull(WorkspaceLinkRefs.parse("mailto:test@example.com", cwd))
        assertNull(WorkspaceLinkRefs.parse("www.example.com", cwd))
        assertNull(WorkspaceLinkRefs.parse("github.com/google/gson", cwd))
    }

    @Test
    fun `rejects traversal, encoded control chars, remote file hosts, and reserved paths`() {
        for (bad in listOf(
            "file:///workspace/../etc/passwd",
            "file:///workspace/%2e%2e/secret",
            "file:///workspace/a%00b.md",
            "file:///workspace/a%0ab.md",
            "file:///workspace/a%5cb.md",
            "file://attacker.local/workspace/a.md",
            "file:///workspace",
            "/workspace",
            "file:///.rikkihub-agy/profile.md",
            "file:///.freehand/transcript.json",
            "javascript:alert(1)",
        )) {
            assertNull(bad, WorkspaceLinkRefs.parse(bad, cwd))
        }

        // Huge line numbers overflow Int safely without throwing; path still parses cleanly without line anchor.
        val hugeLine = WorkspaceLinkRefs.parse("file:///workspace/a.md#L999999999999999999", cwd)
        assertEquals(WorkspaceLinkRef(guestPath = "/workspace/a.md", lines = null), hugeLine)
    }

    @Test
    fun `identifies ephemeral freehand exchange paths and workspace-like unbound paths`() {
        assertEquals(
            "/.freehand/out.txt",
            WorkspaceLinkRefs.extractFreehandExchangePath("file:///.freehand/out.txt#L1"),
        )
        assertNull(WorkspaceLinkRefs.extractFreehandExchangePath("file:///workspace/out.txt"))

        assertTrue(WorkspaceLinkRefs.looksLikeWorkspacePath("file:///workspace/a.md#L1"))
        assertTrue(WorkspaceLinkRefs.looksLikeWorkspacePath("/workspace/a.md"))
        assertTrue(WorkspaceLinkRefs.looksLikeWorkspacePath("./a.md"))
        assertFalse(WorkspaceLinkRefs.looksLikeWorkspacePath("file:///etc/passwd"))
        assertFalse(WorkspaceLinkRefs.looksLikeWorkspacePath("https://example.com"))
    }

    @Test
    fun `computes source line character ranges accurately across multi-line prose`() {
        val text = "第一行标题\n\n第三行长段落内容，包含中文标点。\n第四行结尾"
        // Line 1: [0, 5)
        assertEquals(0..5, computeSourceLineCharRange(text, 1, 1))
        // Line 2 (empty line): [6, 6)
        assertEquals(6..6, computeSourceLineCharRange(text, 2, 2))
        // Line 3..4: [7, text.length)
        assertEquals(7..text.length, computeSourceLineCharRange(text, 3, 4))
        // Past EOF clamps to last line ("第四行结尾")
        val lastLineStart = text.lastIndexOf('\n') + 1
        assertEquals(lastLineStart..text.length, computeSourceLineCharRange(text, 99, 120))
    }
}
