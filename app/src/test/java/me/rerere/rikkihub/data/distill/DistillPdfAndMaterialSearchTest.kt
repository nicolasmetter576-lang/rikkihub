package me.rerere.rikkihub.data.distill

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class DistillPdfAndMaterialSearchTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // ---- D6: Single-generation sync cache (R-Beta B-5) ----

    @Test
    fun singleGenSyncCacheZeroDiskReadsOnUnchangedProgressAndReadsOnlyChangedPage() {
        val store = DistillMaterialStore(File(tempFolder.root, "materials-sync"))
        val page1Text = "第一页OCR识别结果"
        val page2Text = "第二页OCR识别结果"
        val page3Text = "第三页OCR识别结果"
        val fullText = page1Text + "\n" + page2Text + "\n" + page3Text
        val textFile = store.publishText(fullText)

        val p1Start = 0
        val p1End = page1Text.length
        val p2Start = p1End + 1
        val p2End = p2Start + page2Text.length
        val p3Start = p2End + 1
        val p3End = p3Start + page3Text.length

        val row = samplePdfMaterial(id = "mat-1", textFile = textFile, charLength = fullText.length)
        val pages = listOf(
            samplePage("mat-1", 1, DistillMaterialPageStatus.RECOGNIZED, page1Text, p1Start, p1End, revision = 1L),
            samplePage("mat-1", 2, DistillMaterialPageStatus.RECOGNIZED, page2Text, p2Start, p2End, revision = 1L),
            samplePage("mat-1", 3, DistillMaterialPageStatus.RECOGNIZED, page3Text, p3Start, p3End, revision = 1L),
        )

        val cache = PdfPageSyncCache()
        val readCalls = AtomicInteger(0)
        val readRangesCount = AtomicInteger(0)
        val reader: (String, List<DistillTextRange>) -> List<String>? = { tf, ranges ->
            readCalls.incrementAndGet()
            readRangesCount.addAndGet(ranges.size)
            store.readText(tf, ranges)
        }

        // Initial pass checks all 3 pages.
        val unsynced1 = cache.computeUnsynced("gen-1", row, pages, isFullPageList = true, readSlices = reader)
        assertTrue(unsynced1.isEmpty())
        assertEquals(1, readCalls.get())
        assertEquals(3, readRangesCount.get())

        // Simulated 100 progress events with unchanged pages must perform ZERO disk reads!
        repeat(100) {
            val unsynced = cache.computeUnsynced("gen-1", row, pages, isFullPageList = true, readSlices = reader)
            assertTrue(unsynced.isEmpty())
        }
        assertEquals("Progress ticks must incur zero disk reads", 1, readCalls.get())
        assertEquals(3, readRangesCount.get())

        // Edit page 2 with same length but different characters -> ONLY page 2 is re-read!
        val editedPage2 = pages[1].copy(
            status = DistillMaterialPageStatus.CORRECTED,
            text = "第二页人工校对修改稿", // exact same length as page2Text (10 chars)
            revision = 2L,
        )
        assertEquals(page2Text.length, editedPage2.text.length)
        val updatedPages = listOf(pages[0], editedPage2, pages[2])
        val unsyncedAfterEdit = cache.computeUnsynced("gen-1", row, updatedPages, isFullPageList = true, readSlices = reader)
        assertEquals(setOf(2), unsyncedAfterEdit)
        assertEquals("Only the changed page should trigger a slice read", 2, readCalls.get())
        assertEquals("Only 1 slice (page 2) should be read", 4, readRangesCount.get())
    }

    @Test
    fun singleGenSyncCacheInvalidatesImmediatelyOnRestorePreRefineOldUuidAndGenerationChange() {
        val store = DistillMaterialStore(File(tempFolder.root, "materials-rollback"))
        val textA = "精修前原页内容甲"
        val textB = "精修后改写内容乙"
        val fileA = store.publishText(textA)
        val fileB = store.publishText(textB)

        val rowA = samplePdfMaterial(id = "mat-rb", textFile = fileA, charLength = textA.length)
        val rowB = samplePdfMaterial(id = "mat-rb", textFile = fileB, charLength = textB.length)
        val pageHoldingA = samplePage("mat-rb", 1, DistillMaterialPageStatus.RECOGNIZED, textA, 0, textA.length, revision = 1L)
        val pageHoldingB = samplePage("mat-rb", 1, DistillMaterialPageStatus.CORRECTED, textB, 0, textB.length, revision = 2L)

        val cache = PdfPageSyncCache()
        val readCalls = AtomicInteger(0)
        val reader: (String, List<DistillTextRange>) -> List<String>? = { tf, ranges ->
            readCalls.incrementAndGet()
            store.readText(tf, ranges)
        }

        // Generation 1 (fileA): pageHoldingA is synced.
        assertTrue(cache.computeUnsynced("gen-1", rowA, listOf(pageHoldingA), isFullPageList = true, readSlices = reader).isEmpty())
        assertEquals(1, readCalls.get())

        // Refine switches textFile A -> B: old generation A is evicted immediately.
        assertTrue(cache.computeUnsynced("gen-1", rowB, listOf(pageHoldingB), isFullPageList = true, readSlices = reader).isEmpty())
        assertEquals(2, readCalls.get())

        // restorePreRefine switches textFile BACK to old UUID fileA while page still holds B!
        // Single-gen cache MUST invalidate B and re-read fileA, detecting page 1 as UNSYNCED.
        val unsyncedOnRollback = cache.computeUnsynced("gen-1", rowA, listOf(pageHoldingB), isFullPageList = true, readSlices = reader)
        assertEquals("Rollback to old UUID must immediately detect mismatch", setOf(1), unsyncedOnRollback)
        assertEquals(3, readCalls.get())

        // Changing restoreGeneration with identical textFile/page MUST also drop cache and re-verify.
        val unsyncedNewGen = cache.computeUnsynced("gen-2", rowA, listOf(pageHoldingB), isFullPageList = true, readSlices = reader)
        assertEquals(setOf(1), unsyncedNewGen)
        assertEquals(4, readCalls.get())
    }

    @Test
    fun singleGenSyncCacheNeverCachesSuccessWhenTextFileMissing() {
        val row = samplePdfMaterial(id = "mat-missing", textFile = "00000000-0000-0000-0000-000000000000.text", charLength = 6)
        val page = samplePage("mat-missing", 1, DistillMaterialPageStatus.RECOGNIZED, "缺失文件测试", 0, 6, revision = 1L)
        val cache = PdfPageSyncCache()
        val calls = AtomicInteger(0)

        // First read returns null (missing file): must NOT cache a false synced entry.
        cache.computeUnsynced("gen-1", row, listOf(page), isFullPageList = true) { _, _ ->
            calls.incrementAndGet()
            null
        }
        // Second read must re-attempt disk read and detect real mismatch once file is restored.
        val unsynced = cache.computeUnsynced("gen-1", row, listOf(page), isFullPageList = true) { _, _ ->
            calls.incrementAndGet()
            listOf("已被替换内容")
        }
        assertEquals(2, calls.get())
        assertEquals(setOf(1), unsynced)
    }

    // ---- D6: Bounded 2-slot preview document pool ----

    @Test
    fun previewDocumentPoolEnforcesTwoSlotLruSingleThreadAndClosesOnEvictErrorAndGeneration() = runBlocking {
        val opened = CopyOnWriteArrayList<String>()
        val closed = CopyOnWriteArrayList<String>()
        val closeThreadMatchesOpen = CopyOnWriteArrayList<Boolean>()
        val trimCalls = AtomicInteger(0)
        val openThreads = HashMap<String, Long>()
        val lruCloseLatch = CountDownLatch(1)
        val evictCloseLatch = CountDownLatch(1)
        val genCloseLatch = CountDownLatch(1)
        var activeLatch: CountDownLatch? = null

        data class FakeDoc(val label: String, val openThreadId: Long)

        val pool = PdfPreviewDocumentPool<FakeDoc>(
            maxSlots = 2,
            open = { file ->
                val label = file.name
                val tid = Thread.currentThread().id
                opened.add(label)
                synchronized(openThreads) { openThreads[label] = tid }
                FakeDoc(label, tid)
            },
            close = { doc ->
                closed.add(doc.label)
                closeThreadMatchesOpen.add(Thread.currentThread().id == doc.openThreadId)
                activeLatch?.countDown()
            },
            onRetiredClosed = { trimCalls.incrementAndGet() },
        )

        val f1 = File(tempFolder.root, "doc1.pdf").apply { writeText("1") }
        val f2 = File(tempFolder.root, "doc2.pdf").apply { writeText("2") }
        val f3 = File(tempFolder.root, "doc3.pdf").apply { writeText("3") }
        val k1 = PdfPreviewDocKey("gen-1", "m1", "f1.orig")
        val k2 = PdfPreviewDocKey("gen-1", "m2", "f2.orig")
        val k3 = PdfPreviewDocKey("gen-1", "m3", "f3.orig")

        // Borrow doc1 twice -> reused on the exact same dedicated single thread, opened only once!
        val t1a = pool.withDocument(k1, f1) { it.openThreadId to Thread.currentThread().id }
        val t1b = pool.withDocument(k1, f1) { it.openThreadId to Thread.currentThread().id }
        assertEquals(t1a.first, t1a.second)
        assertEquals(t1a.first, t1b.second)
        assertEquals(listOf("doc1.pdf"), opened)
        assertEquals(1, pool.activeSlotCount())

        // Borrow doc2 -> 2 slots active.
        pool.withDocument(k2, f2) { it.label }
        assertEquals(2, pool.activeSlotCount())

        // Touch doc1 so doc2 is LRU, then borrow doc3 -> doc2 must be evicted and closed!
        pool.withDocument(k1, f1) { it.label }
        activeLatch = lruCloseLatch
        pool.withDocument(k3, f3) { it.label }
        assertTrue("LRU slot doc2 must close", lruCloseLatch.await(3, TimeUnit.SECONDS))
        assertEquals(2, pool.activeSlotCount())
        assertTrue("doc2.pdf" in closed)

        // Explicit evict(m1) must retire and close doc1.
        activeLatch = evictCloseLatch
        pool.evict("m1")
        assertTrue("Evicted slot doc1 must close", evictCloseLatch.await(3, TimeUnit.SECONDS))
        assertEquals(1, pool.activeSlotCount())
        assertTrue("doc1.pdf" in closed)

        // Error during render retires and closes the slot synchronously on return.
        val errDocFile = File(tempFolder.root, "doc-err.pdf").apply { writeText("err") }
        val kErr = PdfPreviewDocKey("gen-1", "mErr", "err.orig")
        var caught = false
        try {
            pool.withDocument(kErr, errDocFile) { throw IllegalStateException("corrupt page") }
        } catch (_: IllegalStateException) {
            caught = true
        }
        assertTrue(caught)
        assertTrue("Errored slot must be retired & closed immediately", "doc-err.pdf" in closed)
        assertEquals(1, pool.activeSlotCount())

        // Switching restoreGeneration retires and closes remaining slots from gen-1.
        activeLatch = genCloseLatch
        val kGen2 = PdfPreviewDocKey("gen-2", "m3", "f3.orig")
        pool.withDocument(kGen2, f3) { it.label }
        assertTrue("Generation change must close prior generation slot", genCloseLatch.await(3, TimeUnit.SECONDS))

        // Final evictAll closes the gen-2 slot cleanly.
        val finalLatch = CountDownLatch(1)
        activeLatch = finalLatch
        pool.evictAll()
        assertTrue(finalLatch.await(3, TimeUnit.SECONDS))
        assertEquals(0, pool.activeSlotCount())
        assertTrue("Every close must run on the exact same dedicated thread that opened it", closeThreadMatchesOpen.all { it })
        assertTrue("onRetiredClosed should be triggered on slot retirements", trimCalls.get() >= 4)
    }

    @Test
    fun materialStoreTextWriteEpochIncrementsOnPublishAndSweep() = runBlocking {
        val store = DistillMaterialStore(File(tempFolder.root, "materials-epoch"))
        val e0 = store.textWriteEpoch
        val f1 = store.publishText("alpha")
        val e1 = store.textWriteEpoch
        assertTrue(e1 > e0)

        val raw = File(tempFolder.root, "sample.orig").apply { writeText("orig") }
        val orig = store.publishOriginal(raw)
        val e2 = store.textWriteEpoch
        assertTrue(e2 > e1)

        // Sweep deleting nothing keeps epoch unchanged.
        store.sweep(referenced = { setOf(f1, orig) }, canSweepNow = { true })
        assertEquals(e2, store.textWriteEpoch)

        // Sweep deleting an unreferenced file increments epoch.
        store.sweep(referenced = { setOf(f1) }, canSweepNow = { true })
        assertTrue(store.textWriteEpoch > e2)
    }

    // ---- D7: 256 KiB sliding-window search equivalence vs full-book oracle (R-Beta S-4) ----

    @Test
    fun slidingWindowSearchMatchesFullBookOracleAcrossBoundariesSurrogatesChaptersAndTruncation() {
        val store = DistillMaterialStore(File(tempFolder.root, "materials-search"))
        val emoji = "\uD83D\uDE00" // 2 UTF-16 code units
        val extB = "\uD840\uDC00"  // 2 UTF-16 code units

        // Build a book packed with:
        // - surrogate pairs placed right at snippetBefore (20) & snippetAfter (60) boundaries,
        // - matches straddling small window seams (32 & 64) AND large 131_072 seam,
        // - case-insensitive ASCII + Chinese hits,
        // - overlapping patterns ("AAA" inside "AAAAAAA") to verify non-overlapping nextAllowed,
        // - multiple chapters.
        val sb = StringBuilder()
        val sections = ArrayList<DistillMaterialSection>()

        fun addChapter(title: String, body: String) {
            val start = sb.length
            sb.append(body)
            val end = sb.length
            sections.add(
                DistillMaterialSection(
                    title = title,
                    preview = "",
                    level = 1,
                    start = start,
                    end = end,
                    tokens = 10,
                    supplement = false,
                    selected = true,
                ),
            )
        }

        // Chapter 0: Surrogate pairs landing directly on snippetBefore and snippetAfter offsets
        addChapter(
            "第一章",
            "甲".repeat(11) + emoji + "乙".repeat(19) + "AbC" + "丙".repeat(59) + extB + "丁".repeat(15) +
                "aaaaaaa" + emoji + "aBc" + extB + "尾",
        )
        // Chapter 1: Matches spanning across 131,072 UTF-16 boundary
        val fillerBeforeSeam = "文".repeat(131_072 - sb.length - 1)
        addChapter(
            "第二章",
            fillerBeforeSeam + "aBc" + emoji.repeat(31) + "ABC" + "字".repeat(400),
        )
        // Chapter 2: Dense matches to test exact maxMatches & truncated probe across window boundary
        val dense = buildString {
            repeat(25) { idx ->
                append(if (idx % 2 == 0) emoji else "星")
                append("Abc")
                append("中".repeat(7))
            }
        }
        addChapter("第三章", dense)

        val fullText = sb.toString()
        val textFile = store.publishText(fullText)

        // Compare against full-book reference oracle across multiple queries, window sizes, and maxMatches caps!
        val queries = listOf("abc", "aaa", emoji + "abc", "文aB")
        val windowSizes = listOf(16, 32, 64, 131_072)
        val caps = listOf(1, 5, 10, 200)

        for (q in queries) {
            for (maxM in caps) {
                val expected = referenceFullBookSearch(fullText, sections, q, maxMatches = maxM)
                for (win in windowSizes) {
                    val actual = DistillMaterialService.searchSlidingWindow(
                        store = store,
                        textFile = textFile,
                        charLength = fullText.length,
                        sections = sections,
                        query = q,
                        windowChars = win,
                        maxMatches = maxM,
                    )
                    assertNotNull(actual)
                    assertEquals(
                        "Mismatch for query='$q' win=$win maxMatches=$maxM",
                        expected,
                        actual,
                    )
                }
            }
        }

        // Exact maxMatches boundary: when total matches == exactCount -> truncated = false; exactCount - 1 -> truncated = true.
        val allAbc = referenceFullBookSearch(fullText, sections, "abc", maxMatches = 1_000)
        assertTrue(allAbc.matches.size > 10)
        val exactCap = DistillMaterialService.searchSlidingWindow(
            store = store,
            textFile = textFile,
            charLength = fullText.length,
            sections = sections,
            query = "abc",
            windowChars = 32,
            maxMatches = allAbc.matches.size,
        )!!
        assertFalse("Exact maxMatches must NOT be truncated", exactCap.truncated)
        assertEquals(allAbc.matches, exactCap.matches)

        val oneLessCap = DistillMaterialService.searchSlidingWindow(
            store = store,
            textFile = textFile,
            charLength = fullText.length,
            sections = sections,
            query = "abc",
            windowChars = 32,
            maxMatches = allAbc.matches.size - 1,
        )!!
        assertTrue("One fewer than total matches must set truncated=true", oneLessCap.truncated)
        assertEquals(allAbc.matches.dropLast(1), oneLessCap.matches)
    }

    @Test
    fun slidingWindowSearchHandlesEdgeCasesMissingFileBlankQueryAndLongQuery() {
        val store = DistillMaterialStore(File(tempFolder.root, "materials-edge"))
        val sec = listOf(DistillMaterialSection("一", "", 1, 0, 10, 5, false, true))

        assertNull(
            DistillMaterialService.searchSlidingWindow(
                store = store,
                textFile = "00000000-0000-0000-0000-000000000000.text",
                charLength = 10,
                sections = sec,
                query = "abc",
            ),
        )

        val file = store.publishText("0123456789")
        assertEquals(
            DistillMaterialMatches(emptyList(), truncated = false),
            DistillMaterialService.searchSlidingWindow(store, file, 10, sec, "   "),
        )
        assertEquals(
            DistillMaterialMatches(emptyList(), truncated = false),
            DistillMaterialService.searchSlidingWindow(store, file, 10, emptyList(), "123"),
        )
        assertEquals(
            DistillMaterialMatches(emptyList(), truncated = false),
            DistillMaterialService.searchSlidingWindow(store, file, 10, sec, "01234567890"),
        )
    }

    // ---- Helpers ----

    private fun referenceFullBookSearch(
        text: String,
        sections: List<DistillMaterialSection>,
        query: String,
        maxMatches: Int = 200,
        snippetBefore: Int = 20,
        snippetAfter: Int = 60,
    ): DistillMaterialMatches {
        if (text.isEmpty() || sections.isEmpty() || query.isBlank()) {
            return DistillMaterialMatches(emptyList(), truncated = false)
        }
        val matches = ArrayList<DistillMaterialMatch>()
        var section = 0
        var at = text.indexOf(query, ignoreCase = true)
        while (at >= 0 && matches.size < maxMatches) {
            while (section < sections.lastIndex && at >= sections[section].end) section++
            val end = at + query.length
            val from = DistillEditing.snapSurrogateOffset(text, maxOf(0, at - snippetBefore))
            val to = DistillEditing.snapSurrogateOffset(text, minOf(text.length, end + snippetAfter))
            matches.add(DistillMaterialMatch(section, at, end, text.substring(from, to), at - from))
            at = text.indexOf(query, end, ignoreCase = true)
        }
        return DistillMaterialMatches(matches, truncated = at >= 0)
    }

    private fun samplePdfMaterial(
        id: String,
        textFile: String,
        charLength: Int,
    ): DistillMaterialEntity = DistillMaterialEntity(
        id = id,
        styleId = "style-pdf",
        title = "扫描件",
        fileName = "scan.pdf",
        format = "pdf",
        textFile = textFile,
        charLength = charLength,
        createdAt = 1_000L,
        updatedAt = 1_000L,
    )

    private fun samplePage(
        materialId: String,
        pageNumber: Int,
        status: String,
        text: String,
        startOffset: Int,
        endOffset: Int,
        revision: Long,
    ): DistillMaterialPageEntity = DistillMaterialPageEntity(
        materialId = materialId,
        pageNumber = pageNumber,
        status = status,
        text = text,
        startOffset = startOffset,
        endOffset = endOffset,
        revision = revision,
        updatedAt = 1_000L,
    )
}
