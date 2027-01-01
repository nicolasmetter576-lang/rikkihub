package me.rerere.document.book

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class PdfBookOptimizationTest {

    private fun linearPageNumberAtOffset(pages: List<BookPage>, offset: Int): Int {
        if (pages.isEmpty()) return 1
        for (page in pages) {
            if (page.start < page.end && offset in page.start until page.end) return page.pageNumber
        }
        for (page in pages) {
            if (offset <= page.start) return page.pageNumber
        }
        return pages.last().pageNumber
    }

    private fun page(num: Int, start: Int, end: Int, kind: BookPageKind = if (start < end) BookPageKind.TEXT else BookPageKind.BLANK) =
        BookPage(pageNumber = num, kind = kind, start = start, end = end)

    @Test
    fun pageNumberAtOffsetBinarySearchMatchesLinearScanOnAllEdgeCases() {
        val scenarios: List<Pair<String, List<BookPage>>> = listOf(
            "empty" to emptyList(),
            "single-blank" to listOf(page(1, 0, 0)),
            "single-text" to listOf(page(1, 0, 10)),
            "all-blank" to listOf(page(1, 0, 0), page(2, 0, 0), page(3, 0, 0)),
            "leading-middle-trailing-blanks-and-gaps" to listOf(
                page(1, 0, 0),
                page(2, 0, 0),
                page(3, 0, 10),
                page(4, 11, 11),
                page(5, 11, 20),
                page(6, 20, 20), // zero-width join right after page 5
                page(7, 20, 30),
                page(8, 30, 30),
                page(9, 30, 30),
            ),
            "non-contiguous-gaps" to listOf(
                page(1, 5, 15),
                page(2, 20, 30),
                page(3, 35, 35),
                page(4, 40, 50),
            ),
        )

        for ((label, pages) in scenarios) {
            val maxOffset = (pages.maxOfOrNull { it.end } ?: 0) + 5
            for (offset in -3..maxOffset) {
                assertEquals(
                    "Scenario '$label' diverged at offset=$offset",
                    linearPageNumberAtOffset(pages, offset),
                    pageNumberAtOffset(pages, offset),
                )
            }
        }
    }

    @Test
    fun pageNumberAtOffsetHandlesTenThousandPagesAccurately() {
        val pages = ArrayList<BookPage>(10_000)
        var cursor = 0
        for (p in 1..10_000) {
            if (p % 17 == 0) {
                // Blank page anchored at next page start.
                pages.add(page(p, cursor, cursor))
            } else {
                val start = cursor
                val end = cursor + 50
                pages.add(page(p, start, end))
                cursor = end + 1 // "\n" separator between pages
            }
        }

        // Verify exact match against reference at boundaries, mid-pages, separator gaps, and extremes.
        assertEquals(1, pageNumberAtOffset(pages, -10))
        assertEquals(10_000, pageNumberAtOffset(pages, cursor + 100))
        for (idx in pages.indices step 7) {
            val bp = pages[idx]
            for (offset in listOf(bp.start - 1, bp.start, (bp.start + bp.end) / 2, bp.end)) {
                assertEquals(
                    "Diverged near page ${bp.pageNumber} offset=$offset",
                    linearPageNumberAtOffset(pages, offset),
                    pageNumberAtOffset(pages, offset),
                )
            }
        }
    }

    private fun rawLine(text: String, y0: Float, y1: Float, fontSize: Float = 10f): RawLine =
        RawLine(
            text = text,
            x0 = 40f,
            y0 = y0,
            x1 = 240f,
            y1 = y1,
            blockIndex = 0,
            fontSize = fontSize,
            wmode = 0,
            normalChars = text.length,
            garbledChars = 0,
        )

    private fun rawPage(pageNumber: Int, header: String? = null, footer: String? = null): RawPage {
        val lines = ArrayList<RawLine>(3)
        if (header != null) lines.add(rawLine(header, y0 = 30f, y1 = 42f)) // yRatio = 0.036 <= 0.14
        lines.add(rawLine("正文内容第${pageNumber}页", y0 = 400f, y1 = 414f, fontSize = 11f))
        if (footer != null) lines.add(rawLine(footer, y0 = 940f, y1 = 952f)) // yRatio = 0.946 >= 0.86
        return RawPage(
            pageNumber = pageNumber,
            width = 600f,
            height = 1000f,
            lines = lines,
            hasImages = false,
            imageCoverage = 0f,
            hasLargeImage = false,
            hasOutlinedVectors = false,
            overrideText = null,
        )
    }

    @Test
    fun detectHeadersFootersLocalClusterMatchesExactTenPageWindowAndSentenceRule() {
        // 100 pages -> globalThreshold = max(3, 100 / 10) = 10.
        // Header A appears on pages [1, 11, 21]: only page 11 has 3 pages within abs(other - page) <= 10!
        // Header B appears on pages [30, 31, 32, 80, 81]: 30..32 form a local cluster of 3, 80..81 only have 2.
        // Header C appears on pages [40, 51, 62]: gaps of 11 (> 10), none qualify.
        // Header D ends with '。' and appears 3 times locally ([5, 6, 7]): rejected by exactCount < 4 rule.
        // Header E ends with '。' and appears 4 times locally ([70, 71, 72, 73]): stripped.
        val pages = (1..100).map { p ->
            val header = when (p) {
                1, 11, 21 -> "Running Title A"
                30, 31, 32, 80, 81 -> "Chapter Header B"
                40, 51, 62 -> "Sparse Title C"
                5, 6, 7 -> "句子结尾标题。"
                70, 71, 72, 73 -> "重复四次句子。"
                else -> null
            }
            rawPage(p, header = header)
        }

        val stripped = detectHeadersFootersAndPageNumbers(pages, docBodyFontSize = 11f)

        // Header A: only page 11 has |other - 11| <= 10 count == 3.
        assertFalse(0 in stripped[1].orEmpty())
        assertTrue(0 in stripped[11].orEmpty())
        assertFalse(0 in stripped[21].orEmpty())

        // Header B: 30, 31, 32 stripped; 80, 81 retained.
        for (p in listOf(30, 31, 32)) assertTrue("Page $p should be stripped", 0 in stripped[p].orEmpty())
        for (p in listOf(80, 81)) assertFalse("Page $p should not be stripped", 0 in stripped[p].orEmpty())

        // Header C: gaps of 11 -> none stripped.
        for (p in listOf(40, 51, 62)) assertFalse("Page $p should not be stripped", 0 in stripped[p].orEmpty())

        // Header D (< 4 sentence-ending occurrences) retained; Header E (>= 4) stripped.
        for (p in listOf(5, 6, 7)) assertFalse("Page $p sentence header < 4 must be retained", 0 in stripped[p].orEmpty())
        for (p in listOf(70, 71, 72, 73)) assertTrue("Page $p sentence header >= 4 must be stripped", 0 in stripped[p].orEmpty())

        // Verify local-window equivalence directly against naive O(P^2) formula for an irregular cluster pattern.
        val irregularPages = listOf(2, 4, 15, 25, 27, 36, 37, 50, 60, 70, 71, 90)
        val expectedLocal = irregularPages.filterTo(HashSet()) { p ->
            irregularPages.count { abs(it - p) <= 10 } >= 3
        }
        val irregularDoc = (1..200).map { p ->
            rawPage(p, header = if (p in irregularPages) "Irregular Header" else null)
        }
        val irregularStripped = detectHeadersFootersAndPageNumbers(irregularDoc, docBodyFontSize = 11f)
        val actualLocal = irregularPages.filterTo(HashSet()) { p -> 0 in irregularStripped[p].orEmpty() }
        assertEquals(expectedLocal, actualLocal)
    }

    @Test
    fun detectHeadersFootersHandlesFiveThousandPagesWithGlobalAndLocalClusters() {
        // 5,000 pages -> globalThreshold = 500.
        // Footer appears on all 5,000 pages (hits global shortcut).
        // Header alternates across 20 chapters using distinct letters (digits are masked to '#' by normalizeMarginText),
        // so each group has 250 pages (< 500) and genuinely exercises the O(P) sliding window.
        val pages = (1..5_000).map { p ->
            val chapterLetter = ('A'.code + (p - 1) / 250).toChar()
            rawPage(
                pageNumber = p,
                header = "Chapter $chapterLetter Header",
                footer = "Book Running Footer",
            )
        }

        val stripped = detectHeadersFootersAndPageNumbers(pages, docBodyFontSize = 11f)
        assertEquals(5_000, stripped.size)
        for (p in 1..5_000) {
            // Line 0 = header, Line 1 = body (retained), Line 2 = footer.
            assertEquals("Unexpected stripped lines on page $p", setOf(0, 2), stripped[p])
        }
    }
}
