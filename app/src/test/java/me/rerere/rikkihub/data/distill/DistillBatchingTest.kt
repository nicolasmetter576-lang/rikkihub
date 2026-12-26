package me.rerere.rikkihub.data.distill

import me.rerere.rikkihub.ui.pages.distill.chapterIndices
import me.rerere.rikkihub.ui.pages.distill.computeSubtreeEnds
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class DistillBatchingTest {

    private fun section(
        title: String,
        start: Int,
        end: Int,
        tokens: Int,
        level: Int = 1,
        selected: Boolean = true,
        supplement: Boolean = false,
        preview: String = "",
    ) = DistillMaterialSection(
        title = title,
        preview = preview,
        level = level,
        start = start,
        end = end,
        tokens = tokens,
        supplement = supplement,
        selected = selected,
    )

    private fun readFrom(fullText: String): (DistillTextRange) -> String = { range ->
        fullText.substring(range.start, range.end)
    }

    private fun flattenText(plans: List<DistillBatchPlan>, fullText: String): String =
        plans.flatMap { it.ranges }.joinToString("") { fullText.substring(it.start, it.end) }

    private fun assertValidUtf16Slices(plans: List<DistillBatchPlan>, fullText: String) {
        var prevEnd = -1
        for (plan in plans) {
            assertTrue("Plan must have non-empty ranges", plan.ranges.isNotEmpty())
            for (range in plan.ranges) {
                assertTrue("Range must be non-empty: $range", range.start < range.end)
                assertTrue("Ranges must be strictly ordered without overlap: $prevEnd vs $range", range.start >= prevEnd)
                prevEnd = range.end
                val piece = fullText.substring(range.start, range.end)
                assertFalse("Slice starts with lone low surrogate at ${range.start}", piece.first().isLowSurrogate())
                assertFalse("Slice ends with lone high surrogate at ${range.end}", piece.last().isHighSurrogate())
            }
        }
    }

    // ---- DistillBatching.plan ----

    @Test
    fun planKeepsChaptersWholeAndPacksByTokenBudgetWithoutReadingText() {
        val sections = listOf(
            section("第一章", 0, 40, tokens = 40),
            section("第二章", 40, 90, tokens = 50),
            section("第三章", 90, 150, tokens = 60),
            section("第四章", 150, 180, tokens = 30),
            section("", 180, 260, tokens = 80, preview = "第五章首句"),
        )
        var readCalls = 0
        val plans = DistillBatching.plan(sections, maxTokens = 100, maxChapters = null) {
            readCalls++
            ""
        }

        assertEquals("readText must not be called when no chapter exceeds maxTokens", 0, readCalls)
        assertEquals(3, plans.size)

        assertEquals(listOf(DistillTextRange(0, 90)), plans[0].ranges)
        assertEquals("第一章", plans[0].firstTitle)
        assertEquals("第二章", plans[0].lastTitle)
        assertEquals(90, plans[0].tokens)

        assertEquals(listOf(DistillTextRange(90, 180)), plans[1].ranges)
        assertEquals("第三章", plans[1].firstTitle)
        assertEquals("第四章", plans[1].lastTitle)
        assertEquals(90, plans[1].tokens)

        assertEquals(listOf(DistillTextRange(180, 260)), plans[2].ranges)
        assertEquals("第五章首句", plans[2].firstTitle)
        assertEquals("第五章首句", plans[2].lastTitle)
        assertEquals(80, plans[2].tokens)
    }

    @Test
    fun planPacksByChapterCountAndCombinedTokenAndChapterLimits() {
        val sections = listOf(
            section("一", 0, 30, tokens = 30),
            section("二", 30, 60, tokens = 30),
            section("三", 60, 90, tokens = 30),
            section("四", 90, 160, tokens = 70),
            section("五", 160, 200, tokens = 40),
        )

        val byChapters = DistillBatching.plan(sections, maxTokens = null, maxChapters = 2) { "" }
        assertEquals(3, byChapters.size)
        assertEquals(listOf(DistillTextRange(0, 60)), byChapters[0].ranges)
        assertEquals(listOf(DistillTextRange(60, 160)), byChapters[1].ranges)
        assertEquals(listOf(DistillTextRange(160, 200)), byChapters[2].ranges)

        // Both limits active: batch 0 stops at 2 chapters (60 tokens <= 100),
        // batch 1 packs ch3+ch4 (100 tokens, 2 chapters), batch 2 takes ch5 (40 tokens).
        val byBoth = DistillBatching.plan(sections, maxTokens = 100, maxChapters = 2) { "" }
        assertEquals(3, byBoth.size)
        assertEquals("一", byBoth[0].firstTitle)
        assertEquals("二", byBoth[0].lastTitle)
        assertEquals(60, byBoth[0].tokens)
        assertEquals("三", byBoth[1].firstTitle)
        assertEquals("四", byBoth[1].lastTitle)
        assertEquals(100, byBoth[1].tokens)
        assertEquals("五", byBoth[2].firstTitle)
        assertEquals("五", byBoth[2].lastTitle)
        assertEquals(40, byBoth[2].tokens)

        // Token limit triggers before chapter limit.
        val tokenTighter = DistillBatching.plan(sections, maxTokens = 90, maxChapters = 3) { "" }
        assertEquals(3, tokenTighter.size)
        assertEquals(listOf(DistillTextRange(0, 90)), tokenTighter[0].ranges)
        assertEquals(listOf(DistillTextRange(90, 160)), tokenTighter[1].ranges)
        assertEquals(listOf(DistillTextRange(160, 200)), tokenTighter[2].ranges)
    }

    @Test
    fun planRejectsNonPositiveLimits() {
        val sections = listOf(section("一", 0, 10, tokens = 10))
        for ((maxTokens, maxChapters) in listOf(0 to null, -5 to null, null to 0, null to -1)) {
            try {
                DistillBatching.plan(sections, maxTokens, maxChapters) { "" }
                fail("Expected IllegalArgumentException for maxTokens=$maxTokens, maxChapters=$maxChapters")
            } catch (_: IllegalArgumentException) {
                // expected
            }
        }
    }

    @Test
    fun planSkipsUnselectedAndEmptySectionsAndCoversSelectedTextExactlyOnce() {
        val text = "封面版权" + "第一章正文甲" + "第二章跳过乙" + "第三章正文丙" + "第四章正文丁"
        val p0 = 0
        val p1 = "封面版权".length
        val p2 = p1 + "第一章正文甲".length
        val p3 = p2 + "第二章跳过乙".length
        val p4 = p3 + "第三章正文丙".length
        val p5 = text.length

        val sections = listOf(
            section("卷一", p0, p0, tokens = 0, level = 1, selected = true),
            section("封面", p0, p1, tokens = 10, level = 2, selected = false, supplement = true),
            section("第一章", p1, p2, tokens = 20, level = 2, selected = true),
            section("空章", p2, p2, tokens = 0, level = 2, selected = true),
            section("第二章", p2, p3, tokens = 20, level = 2, selected = false),
            section("第三章", p3, p4, tokens = 20, level = 2, selected = true),
            section("第四章", p4, p5, tokens = 20, level = 2, selected = true),
        )

        val plans = DistillBatching.plan(sections, maxTokens = 50, maxChapters = null, readText = readFrom(text))
        assertEquals(2, plans.size)
        // Batch 0 holds ch1 + ch3 (disjoint ranges because ch2 is unselected), total 40 tokens.
        assertEquals(listOf(DistillTextRange(p1, p2), DistillTextRange(p3, p4)), plans[0].ranges)
        assertEquals("第一章", plans[0].firstTitle)
        assertEquals("第三章", plans[0].lastTitle)
        // Batch 1 holds ch4.
        assertEquals(listOf(DistillTextRange(p4, p5)), plans[1].ranges)

        val rebuilt = flattenText(plans, text)
        assertEquals("第一章正文甲第三章正文丙第四章正文丁", rebuilt)
        assertFalse(rebuilt.contains("封面版权"))
        assertFalse(rebuilt.contains("第二章跳过乙"))
        assertValidUtf16Slices(plans, text)
    }

    @Test
    fun planCutsOversizedChapterAtParagraphBoundaryFirstThenSentenceBoundary() {
        // 1) Paragraph boundary available in the second half of the target slice.
        val para1 = "甲".repeat(80) + "\n"
        val para2 = "乙".repeat(80) + "\n"
        val para3 = "丙".repeat(80)
        val paraChapter = para1 + para2 + para3
        val paraPlans = DistillBatching.plan(
            sections = listOf(section("长章段", 0, paraChapter.length, tokens = 240)),
            maxTokens = 100,
            maxChapters = null,
            readText = readFrom(paraChapter),
        )
        assertTrue("Oversized chapter must be cut into multiple batches", paraPlans.size >= 3)
        assertEquals(paraChapter, flattenText(paraPlans, paraChapter))
        assertValidUtf16Slices(paraPlans, paraChapter)
        assertTrue(
            "First cut should land right after paragraph newline",
            paraChapter.substring(paraPlans[0].ranges.single().start, paraPlans[0].ranges.single().end).endsWith("\n"),
        )
        assertTrue(paraPlans.all { it.firstTitle == "长章段" && it.lastTitle == "长章段" })

        // 2) No newline at all: must fall back to sentence-ending punctuation.
        val sent1 = "春风吹过青石巷尾灯笼".repeat(6) + "。" // 61 chars: '。' sits in the second half of size ~80
        val sent2 = "长街无人听见屋檐水声".repeat(6) + "！" // 61 chars
        val sent3 = "天色微明石桥边起薄雾".repeat(12) + "。" // 121 chars -> total 243 chars, pieces=3, size=81
        val sentChapter = sent1 + sent2 + sent3
        val sentPlans = DistillBatching.plan(
            sections = listOf(section("长章句", 0, sentChapter.length, tokens = 250)),
            maxTokens = 100,
            maxChapters = null,
            readText = readFrom(sentChapter),
        )
        assertTrue("Oversized chapter without newlines must still be cut", sentPlans.size >= 3)
        assertEquals(sentChapter, flattenText(sentPlans, sentChapter))
        assertValidUtf16Slices(sentPlans, sentChapter)
        val firstSentPiece = sentChapter.substring(
            sentPlans[0].ranges.single().start,
            sentPlans[0].ranges.single().end,
        )
        assertEquals("First cut should land right after sentence punctuation", sent1, firstSentPiece)
    }

    @Test
    fun planCutsOversizedChapterWithoutBreakingSurrogatePairs() {
        val emoji = "\uD83D\uDE00" // 😀 (2 UTF-16 code units)
        val extB = "\uD840\uDC00" // 𠀀 (2 UTF-16 code units)
        // Pure surrogate-pair stream with no newlines or punctuation: odd target size would land mid-pair.
        val text = "头" + (emoji + extB).repeat(45) + "尾"
        val plans = DistillBatching.plan(
            sections = listOf(section("表情章", 0, text.length, tokens = 300)),
            maxTokens = 60,
            maxChapters = null,
            readText = readFrom(text),
        )
        assertTrue(plans.size >= 5)
        assertEquals(text, flattenText(plans, text))
        assertValidUtf16Slices(plans, text)

        // Extreme tiny case: single surrogate pair with size == 1 must terminate cleanly without splitting it.
        val tiny = emoji + "a"
        val tinyPlans = DistillBatching.plan(
            sections = listOf(section("微章", 0, tiny.length, tokens = 10)),
            maxTokens = 3,
            maxChapters = null,
            readText = readFrom(tiny),
        )
        assertEquals(tiny, flattenText(tinyPlans, tiny))
        assertValidUtf16Slices(tinyPlans, tiny)
    }

    // ---- DistillBatching.split ----

    @Test
    fun splitReturnsNullBelowMinimumAndHalvesSingleAndMultiRangeBatchesCleanly() {
        val tooShortLen = DistillBatching.MIN_SPLIT_CHARS * 2 - 1
        val tooShortText = "字".repeat(tooShortLen)
        val tooShortBatch = DistillBatchPlan(
            ranges = listOf(DistillTextRange(0, tooShortLen)),
            firstTitle = "短",
            lastTitle = "短",
            tokens = 5_000,
        )
        assertNull(
            "Batch shorter than 2 * MIN_SPLIT_CHARS must not split",
            DistillBatching.split(tooShortBatch, emptyList(), readFrom(tooShortText)),
        )

        // Single range at minimum splittable length with paragraph break near midpoint.
        val minText = "甲".repeat(3_800) + "\n" + "乙".repeat(4_199)
        assertEquals(DistillBatching.MIN_SPLIT_CHARS * 2, minText.length)
        val minBatch = DistillBatchPlan(
            ranges = listOf(DistillTextRange(0, minText.length)),
            firstTitle = "第一章",
            lastTitle = "第二章",
            tokens = 8_000,
        )
        val chapters = listOf(
            section(title = "第一章", start = 0, end = 3_801, tokens = 3_800),
            section(title = "第二章", start = 3_801, end = 8_000, tokens = 4_200),
        )
        val halves = DistillBatching.split(minBatch, chapters, readFrom(minText))
        assertNotNull(halves)
        assertEquals(2, halves!!.size)
        assertEquals(listOf(DistillTextRange(0, 3_801)), halves[0].ranges)
        assertEquals(listOf(DistillTextRange(3_801, 8_000)), halves[1].ranges)
        assertEquals("第一章" to "第一章", halves[0].firstTitle to halves[0].lastTitle)
        assertEquals("第二章" to "第二章", halves[1].firstTitle to halves[1].lastTitle)
        assertEquals(minText, flattenText(halves, minText))
        assertValidUtf16Slices(halves, minText)
        assertTrue(halves[0].tokens in 3_700..3_900)
        assertTrue(halves[1].tokens in 4_100..4_300)

        // Multi-range batch (disjoint selected ranges spanning 9,000 chars total).
        val full = "甲".repeat(3_000) +
            "跳过区间".repeat(250) +
            "乙".repeat(1_400) + "。" + "丙".repeat(1_599) +
            "再跳".repeat(500) +
            "丁".repeat(3_000)
        val r1 = DistillTextRange(0, 3_000)
        val r2Start = 4_000
        val r2 = DistillTextRange(r2Start, r2Start + 3_000)
        val r3Start = r2.end + 1_000
        val r3 = DistillTextRange(r3Start, r3Start + 3_000)
        val multi = DistillBatchPlan(
            ranges = listOf(r1, r2, r3),
            firstTitle = "一",
            lastTitle = "五",
            tokens = 9_000,
        )
        val multiHalves = DistillBatching.split(multi, emptyList(), readFrom(full))
        assertNotNull(multiHalves)
        assertEquals(2, multiHalves!!.size)
        val expectedSelected = full.substring(r1.start, r1.end) +
            full.substring(r2.start, r2.end) +
            full.substring(r3.start, r3.end)
        assertEquals(expectedSelected, flattenText(multiHalves, full))
        assertValidUtf16Slices(multiHalves, full)
        // Cut point should land right after "。" inside r2 (at r2Start + 1401).
        assertEquals(listOf(r1, DistillTextRange(r2Start, r2Start + 1_401)), multiHalves[0].ranges)
        assertEquals(listOf(DistillTextRange(r2Start + 1_401, r2.end), r3), multiHalves[1].ranges)
    }

    @Test
    fun splitNeverBreaksSurrogatePairAtMidpoint() {
        val emoji = "\uD83D\uDE00"
        // Place a surrogate pair straddling index 4000 (char 3999 = high, char 4000 = low).
        val text = "甲".repeat(3_999) + emoji + "乙".repeat(3_999)
        assertEquals(8_000, text.length)
        val batch = DistillBatchPlan(
            ranges = listOf(DistillTextRange(0, text.length)),
            firstTitle = "章",
            lastTitle = "章",
            tokens = 8_000,
        )
        val halves = DistillBatching.split(batch, emptyList(), readFrom(text))
        assertNotNull(halves)
        assertEquals(2, halves!!.size)
        assertEquals(text, flattenText(halves, text))
        assertValidUtf16Slices(halves, text)
    }

    // ---- DistillBatching.remaining & covers ----

    @Test
    fun coversDetectsFullCoveragePartialOverlapAndDeselectedMiddle() {
        val selected = listOf(DistillTextRange(0, 100), DistillTextRange(200, 300))

        assertTrue(DistillBatching.covers(selected, listOf(DistillTextRange(0, 100))))
        assertTrue(DistillBatching.covers(selected, listOf(DistillTextRange(10, 90), DistillTextRange(210, 290))))
        // Partial overlap sticking outside selected range must be invalidated.
        assertFalse(DistillBatching.covers(selected, listOf(DistillTextRange(0, 101))))
        assertFalse(DistillBatching.covers(selected, listOf(DistillTextRange(199, 250))))
        // Batch spanning a deselected middle gap [100, 200) must be invalidated.
        assertFalse(DistillBatching.covers(selected, listOf(DistillTextRange(50, 250))))
        assertFalse(DistillBatching.covers(selected, listOf(DistillTextRange(0, 300))))
    }

    @Test
    fun remainingSubtractsDoneRangesWithPartialMiddleAndFullOverlapAndHandlesDeselection() {
        val sections = listOf(
            section("一", 0, 100, tokens = 100, selected = true),
            section("二", 100, 200, tokens = 100, selected = true),
            section("三", 200, 300, tokens = 100, selected = false),
            section("四", 300, 400, tokens = 100, selected = true),
            section("空", 400, 400, tokens = 0, selected = true),
        )
        // Section 1 completely covered; section 2 split in the middle [130, 170); section 4 prefix [300, 340) done.
        val done = listOf(
            DistillTextRange(0, 100),
            DistillTextRange(130, 170),
            DistillTextRange(280, 340),
        )

        val left = DistillBatching.remaining(sections, done)
        assertEquals(3, left.size)

        assertEquals(100, left[0].start)
        assertEquals(130, left[0].end)
        assertEquals(30, left[0].tokens)

        assertEquals(170, left[1].start)
        assertEquals(200, left[1].end)
        assertEquals(30, left[1].tokens)

        assertEquals(340, left[2].start)
        assertEquals(400, left[2].end)
        assertEquals(60, left[2].tokens)

        // End-to-end reuse rule: batch0=[0, 200) covered, batch1=[200, 400) touches deselected section 3 -> invalidated.
        val selectedRanges = DistillMaterialService.selectedRanges(sections)
        val batch0 = listOf(DistillTextRange(0, 200))
        val batch1 = listOf(DistillTextRange(200, 400))
        assertTrue(DistillBatching.covers(selectedRanges, batch0))
        assertFalse(DistillBatching.covers(selectedRanges, batch1))
        val keptDone = listOf(batch0, batch1).filter { DistillBatching.covers(selectedRanges, it) }.flatten()
        val afterDeselect = DistillBatching.remaining(sections, keptDone)
        assertEquals(1, afterDeselect.size)
        assertEquals(300, afterDeselect[0].start)
        assertEquals(400, afterDeselect[0].end)
    }

    // ---- DistillBatching.groupNotes ----

    @Test
    fun groupNotesReturnsNullWhenNotesFitOrLimitUnknown() {
        assertNull(DistillBatching.groupNotes(listOf(100, 200, 300), maxTokens = null))
        assertNull(DistillBatching.groupNotes(listOf(100, 200, 300), maxTokens = 600))
        assertNull(DistillBatching.groupNotes(emptyList(), maxTokens = 100))
    }

    @Test
    fun groupNotesEnsuresAtLeastTwoPerGroupAvoidsTrailingSingleAndMakesProgressWhenOneNoteExceedsLimit() {
        // Even split: 6 notes of 100 with max 250 -> [0..1, 2..3, 4..5].
        val even = DistillBatching.groupNotes(listOf(100, 100, 100, 100, 100, 100), maxTokens = 250)
        assertEquals(listOf(0..1, 2..3, 4..5), even)

        // Odd count (5 notes of 100, max 250): trailing single note merges into last group -> [0..1, 2..4].
        val odd = DistillBatching.groupNotes(listOf(100, 100, 100, 100, 100), maxTokens = 250)
        assertEquals(listOf(0..1, 2..4), odd)
        assertTrue("Every group must contain at least 2 notes", odd!!.all { it.count() >= 2 })

        // Single note alone already exceeds maxTokens: must still group pairs so each round strictly reduces count.
        val oversized = listOf(600, 600, 600, 600)
        val grouped = DistillBatching.groupNotes(oversized, maxTokens = 500)
        assertEquals(listOf(0..1, 2..3), grouped)
        assertTrue("Round must make forward progress", grouped!!.size < oversized.size)
        assertTrue("Every group must contain at least 2 notes", grouped.all { it.count() >= 2 })

        // Odd number of oversized notes: 5 -> 2 groups ([0..1, 2..4]), no trailing single, strictly shrinks.
        val oddOversized = listOf(600, 600, 600, 600, 600)
        val oddGrouped = DistillBatching.groupNotes(oddOversized, maxTokens = 500)
        assertEquals(listOf(0..1, 2..4), oddGrouped)
        assertTrue(oddGrouped!!.size < oddOversized.size)
        assertTrue(oddGrouped.all { it.count() >= 2 })

        // Simulate condensing rounds to verify termination without infinite loop.
        var counts = List(9) { 800 }
        var rounds = 0
        while (true) {
            val g = DistillBatching.groupNotes(counts, maxTokens = 500) ?: break
            if (g.size >= counts.size) break
            assertTrue("Groups must cover all notes contiguously", g.flatten() == counts.indices.toList())
            assertTrue("Every group must have >= 2 notes", g.all { it.count() >= 2 })
            counts = g.map { 400 }
            rounds++
            assertTrue("Condense loop failed to terminate", rounds < 10)
        }
        assertTrue(rounds in 1..4)
    }

    // ---- Prompts & Labels ----

    @Test
    fun promptsIncludeSlotsAndSupplementAndFinalNotesPromptOmitsNovelTextClaim() {
        val slots = listOf(
            DistillPromptSlot(
                shortCode = 1,
                blockId = "b1",
                blockKey = DistillBlockKey.NARRATION,
                title = "叙述",
                effectiveTier = DistillTier.BRIEF,
                effectivePrompt = "分析叙述视角与人称。",
            ),
            DistillPromptSlot(
                shortCode = 2,
                blockId = "b2",
                blockKey = DistillBlockKey.PROSE,
                title = "行文",
                effectiveTier = DistillTier.BRIEF,
                effectivePrompt = "分析句式节奏与用词。",
            ),
        )
        val general = "保持克制、准确，不空泛评价。"
        val supplement = "重点观察景物白描和短句断行。"

        val observe = DistillBatching.observationPrompt(slots, general, supplement)
        assertTrue(observe.contains("## 1. 叙述"))
        assertTrue(observe.contains("分析叙述视角与人称。"))
        assertTrue(observe.contains("## 2. 行文"))
        assertTrue(observe.contains("分析句式节奏与用词。"))
        assertTrue(observe.contains(general))
        assertTrue(observe.contains(supplement))

        val observeNoExtras = DistillBatching.observationPrompt(slots, generalPrompt = "   ", supplement = "")
        assertFalse(observeNoExtras.contains("成品的总体要求"))
        assertFalse(observeNoExtras.contains("本次补充要求"))

        val condense = DistillBatching.condensePrompt(slots)
        assertTrue(condense.contains("1. 叙述"))
        assertTrue(condense.contains("2. 行文"))
        assertFalse(condense.contains("待分析的小说原文"))

        val joined = DistillBatching.joinNotes(listOf("第一章 至 第二章" to "  笔记甲  ", "第三章" to "笔记乙"))
        assertTrue(joined.contains("第 1 份，共 2 份"))
        assertTrue(joined.contains("第一章 至 第二章"))
        assertTrue(joined.contains("第 2 份，共 2 份"))
        assertTrue(joined.contains("第三章"))
        assertEquals("第一章", DistillBatching.rangeLabel("第一章", "第一章"))
        assertEquals("第一章 至 第三章", DistillBatching.rangeLabel("第一章", "第三章"))

        // Final synthesis prompt (sourceIsNotes = true) must include slots & supplement,
        // and must NOT claim that the next message is novel source text.
        val template = DistillTemplate(
            id = "tpl-test",
            name = "测试模板",
            tier = DistillTier.BRIEF,
            generalPrompt = general,
            blocks = listOf(
                DistillTemplateBlock(id = "b1", key = DistillBlockKey.NARRATION, title = "叙述", prompt = "分析叙述视角与人称。"),
                DistillTemplateBlock(id = "b2", key = DistillBlockKey.PROSE, title = "行文", prompt = "分析句式节奏与用词。"),
            ),
        )
        val finalNotesPrompt = DistillPrompt.assemble(
            DistillPromptRequest(
                template = template,
                sourceText = joined,
                customInstruction = supplement,
                sourceIsNotes = true,
            ),
        ).systemPrompt

        assertTrue(finalNotesPrompt.contains("## 1. 叙述"))
        assertTrue(finalNotesPrompt.contains("## 2. 行文"))
        assertTrue(finalNotesPrompt.contains(supplement))
        assertTrue(finalNotesPrompt.contains("文风观察"))
        assertFalse(
            "Final synthesis prompt for batched notes must not say next message is novel text",
            finalNotesPrompt.contains("待分析的小说原文"),
        )
        assertFalse(
            "Final synthesis prompt for batched notes must not say next message is novel text",
            finalNotesPrompt.contains("下一条是小说原文"),
        )

        // Sanity contrast: single-request prompt (sourceIsNotes = false) keeps the novel-text wording.
        val directPrompt = DistillPrompt.assemble(
            DistillPromptRequest(
                template = template,
                sourceText = "檐下滴水不停。",
                customInstruction = supplement,
                sourceIsNotes = false,
            ),
        ).systemPrompt
        assertTrue(directPrompt.contains("待分析的小说原文"))
    }

    // ---- BookSourceSection helpers (internal in same module) ----

    @Test
    fun computeSubtreeEndsHandlesEmptyFlatAndNestedHierarchies() {
        assertArrayEquals(IntArray(0), computeSubtreeEnds(emptyList()))

        val flat = listOf(
            section("第一章", 0, 10, 10, level = 1),
            section("第二章", 10, 20, 10, level = 1),
            section("第三章", 20, 30, 10, level = 1),
        )
        assertArrayEquals(intArrayOf(0, 1, 2), computeSubtreeEnds(flat))

        val nested = listOf(
            section("上部", 0, 0, 0, level = 1),
            section("卷一", 0, 0, 0, level = 2),
            section("第一章", 0, 10, 10, level = 3),
            section("第二章", 10, 20, 10, level = 3),
            section("卷二", 20, 20, 0, level = 2),
            section("第三章", 20, 30, 10, level = 3),
            section("后记", 30, 40, 10, level = 1),
        )
        assertArrayEquals(intArrayOf(5, 3, 2, 3, 5, 5, 6), computeSubtreeEnds(nested))
    }

    @Test
    fun chapterIndicesExcludesEmptyVolumeHeadingsButKeepsIntroVolumesAndLeafChapters() {
        val sections = listOf(
            section("卷一", 0, 0, 0, level = 1),              // 0: empty volume heading -> excluded
            section("第一章", 0, 20, 20, level = 2),          // 1: chapter -> included
            section("空章", 20, 20, 0, level = 2),            // 2: empty leaf chapter -> included
            section("卷二", 20, 35, 15, level = 1),           // 3: volume with its own intro text -> included
            section("第二章", 35, 55, 20, level = 2),         // 4: chapter -> included
            section("尾声", 55, 55, 0, level = 1),            // 5: trailing empty leaf -> included
        )
        assertEquals(listOf(1, 2, 3, 4, 5), chapterIndices(sections))
        assertEquals(emptyList<Int>(), chapterIndices(emptyList()))
    }
}
