package me.rerere.rikkihub.data.book.history

import me.rerere.rikkihub.data.book.history.BookBranchMerge.Choice
import me.rerere.rikkihub.data.book.history.BookBranchMerge.Choice.BOTH_OURS_FIRST
import me.rerere.rikkihub.data.book.history.BookBranchMerge.Choice.BOTH_THEIRS_FIRST
import me.rerere.rikkihub.data.book.history.BookBranchMerge.Choice.MOVE_MERGED
import me.rerere.rikkihub.data.book.history.BookBranchMerge.Choice.NEITHER
import me.rerere.rikkihub.data.book.history.BookBranchMerge.Choice.OURS
import me.rerere.rikkihub.data.book.history.BookBranchMerge.Choice.THEIRS
import me.rerere.rikkihub.data.book.history.BookBranchMerge.Kind
import me.rerere.rikkihub.data.book.history.BookBranchMerge.Kind.CONFLICT
import me.rerere.rikkihub.data.book.history.BookBranchMerge.Kind.ONLY_THEIRS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class BookBranchMergeTest {
    private val p1 = "清晨，雨停了，石板路泛着微光。"
    private val p2 = "他推开木门，看见院子里积了一层水。"
    private val p3 = "远处传来几声狗叫，很快又安静下来。"
    private val p4 = "她在厨房里慢慢搅着锅里的白粥。"
    private val p5 = "这一天就这样不动声色地开始了。"
    private val p6 = "镇口石桥上走过一个打伞的老人。"
    private val p7 = "屋檐下挂着的风铃轻轻晃了一下。"
    private val p2o = "他推开门，看见院子里积了一层薄水。"
    private val p3t = "远处传来一阵狗叫。"
    private val p4o = "她在厨房里慢慢搅着锅里的红豆粥。"
    private val cue = "新插入的过渡段：雨声渐渐停歇。"
    private val short = "“嗯。”"
    private val five get() = md(p1, p2, p3, p4, p5)
    private val moved get() = md(p1, p4, p2, p3, p5)

    private fun md(vararg lines: String) = lines.joinToString("\n\n")
    private fun txt(vararg lines: String) = lines.joinToString("\n")

    private data class Drafts(
        val base: String,
        val ours: String,
        val theirs: String,
        val isMarkdown: Boolean = true,
        val locks: List<PassageLock> = emptyList(),
    ) {
        val analysis by lazy { BookBranchMerge.analyze(base, ours, theirs, locks, isMarkdown) }
        fun apply(choices: Map<Int, Choice> = emptyMap()) = BookBranchMerge.apply(base, ours, theirs, choices, locks, isMarkdown)
        fun all(choice: Choice) = apply(analysis.blocks.associate { it.index to choice })
    }

    private fun assertText(expected: String, result: BookBranchMerge.ApplyResult, count: Int? = null) {
        assertEquals(result.failure, expected, result.text)
        assertNull(result.failure)
        count?.let { assertEquals(it, result.appliedCount) }
    }

    private fun assertFailure(reason: String, result: BookBranchMerge.ApplyResult) {
        assertEquals(BookBranchMerge.ApplyResult(null, 0, reason), result)
    }

    private fun assertLinked(drafts: Drafts, size: Int, kind: Kind = CONFLICT, sameText: Boolean = false) {
        val blocks = drafts.analysis.blocks
        assertEquals(size, blocks.size)
        assertNotNull(blocks.first().moveGroupId)
        assertTrue(blocks.toString(), blocks.all {
            it.kind == kind && it.moveGroupId == blocks.first().moveGroupId && it.sameTextLink == sameText && !it.allowNeither
        })
    }

    @Test
    fun `one sided insert delete rewrite split and join`() {
        val variants = mapOf(
            "插入" to md(p1, p2, cue, p3, p4, p5),
            "删除" to md(p1, p2, p4, p5),
            "改写" to md(p1, p2o, p3, p4, p5),
            "拆段" to md(p1, "他推开门。", "院子里积了一层水。", p3, p4, p5),
            "合段" to md(p1, p2 + p3, p4, p5),
        )
        for ((name, theirs) in variants) {
            val drafts = Drafts(five, five, theirs)
            val block = drafts.analysis.blocks.single()
            assertEquals(name, ONLY_THEIRS, block.kind)
            assertEquals(name, THEIRS, block.defaultChoice)
            assertFalse(name, block.nearOursEdit)
            assertText(theirs, drafts.apply(), count = 1)
            assertText(five, drafts.all(OURS), count = 0)
        }

        val insert = Drafts(five, five, variants.getValue("插入")).analysis.blocks.single()
        assertEquals(emptyList<String>(), insert.base)
        assertEquals(emptyList<String>(), insert.ours)
        assertEquals(listOf(cue), insert.theirs)
        val seam = checkNotNull(insert.oursRows)
        assertEquals(3, seam.first)
        assertTrue(seam.isEmpty())
        val delete = Drafts(five, five, variants.getValue("删除")).analysis.blocks.single()
        assertEquals(4..4, delete.oursRows)
        assertEquals(listOf(p3), delete.base)
        assertEquals(emptyList<String>(), delete.theirs)
    }

    @Test
    fun `normalization and layout flags follow short circuit priority`() {
        val base = txt(p1, p2, p3)
        val ours = txt(p1, p2o, p3)
        val layout = md("　　$p1", p2, p3)
        fun analyze(b: String, o: String, t: String) = BookBranchMerge.analyze(b, o, t)
        assertEquals(BookBranchMerge.Analysis(noChange = true), analyze("\uFEFF$p1\r\n$p2\r$p3", ours, base))
        assertEquals(BookBranchMerge.Analysis(noChange = true), analyze(base, base, base))
        assertEquals(BookBranchMerge.Analysis(alreadySame = true), analyze(base, ours, "\uFEFF$p1\r\n$p2o\r$p3"))
        assertEquals(BookBranchMerge.Analysis(alreadySame = true), analyze(base, layout, layout))
        assertEquals(BookBranchMerge.Analysis(layoutOnly = true), analyze(base, base, layout))
        assertEquals(BookBranchMerge.Analysis(layoutOnly = true), analyze(base, "　　$base", layout))
        assertEquals(BookBranchMerge.Analysis(alreadySame = true, layoutDiff = true), analyze(base, ours, md("　　$p1", p2o, p3)))
        assertText(ours, BookBranchMerge.apply(base, "\uFEFF$p1\r\n$p2o\r$p3", base, emptyMap()), count = 0)

        val edited = Drafts("\uFEFF$p1\r\n\r\n$p2\r\n\r\n$p3", "$p1\r\r$p2\n\n$p3", md(p1, p2o, p3))
        assertText(edited.theirs, edited.apply(), count = 1)
    }

    @Test
    fun `shared and disjoint edits stay out of the conflict list`() {
        val samePlusTheirs = Drafts(five, md(p1, p2o, p3, p4, p5), md(p1, p2o, p3, p4o, p5))
        assertEquals(listOf(p4), samePlusTheirs.analysis.blocks.single().base)
        assertText(samePlusTheirs.theirs, samePlusTheirs.apply())

        val samePlusOurs = Drafts(five, md(p1, p2o, p3t, p4, p5), samePlusTheirs.ours)
        assertTrue(samePlusOurs.analysis.blocks.isEmpty())
        assertText(samePlusOurs.ours, samePlusOurs.apply(), count = 0)

        val disjoint = Drafts(five, samePlusTheirs.ours, md(p1, p2, p3, p4o, p5))
        assertFalse(disjoint.analysis.blocks.single().nearOursEdit)
        assertNull(disjoint.analysis.blocks.single().nearOursPreview)
        assertText(samePlusTheirs.theirs, disjoint.apply())
    }

    @Test
    fun `touching boundaries expose a preview and do not turn into conflicts`() {
        data class Neighbor(val drafts: Drafts, val expected: String, val preview: String)
        val examples = listOf(
            Neighbor(Drafts(five, md(p1, p2o, p3, p4, p5), md(p1, p2, p3t, p4, p5)), md(p1, p2o, p3t, p4, p5), p2o),
            Neighbor(Drafts(five, md(p1, p2o, p3, p4, p5), md(p1, p2, cue, p3, p4, p5)), md(p1, p2o, cue, p3, p4, p5), p2o),
            Neighbor(Drafts(five, md(p1, p2, p3t, p4, p5), md(p1, p2, cue, p3, p4, p5)), md(p1, p2, cue, p3t, p4, p5), p3t),
            Neighbor(Drafts(five, md(p1, p3, p4, p5), md(p1, p2, p3t, p4, p5)), md(p1, p3t, p4, p5), p2),
            Neighbor(Drafts(five, md(p1, p3, p4, p5), md(p1, p2, cue, p3, p4, p5)), md(p1, cue, p3, p4, p5), p2),
            Neighbor(
                Drafts(txt(short, p2, short, p3, short, p4), txt(short, p2, short, p3t, short, p4), txt(short, p2, p3, short, p4), false),
                txt(short, p2, p3t, short, p4),
                p3t,
            ),
        )
        for ((drafts, expected, preview) in examples) {
            val block = drafts.analysis.blocks.single()
            assertEquals(ONLY_THEIRS, block.kind)
            assertTrue(block.nearOursEdit)
            assertEquals(preview, block.nearOursPreview)
            assertText(expected, drafts.apply())
        }
    }

    @Test
    fun `same start and same seam follow strict cross side overlap`() {
        val sameStart = Drafts(five, md(p1, p2o, p3, p4, p5), md(p1, cue, p2, p3, p4, p5))
        val reversed = Drafts(five, sameStart.theirs, sameStart.ours)
        assertEquals(ONLY_THEIRS, sameStart.analysis.blocks.single().kind)
        assertEquals(ONLY_THEIRS, reversed.analysis.blocks.single().kind)
        assertTrue(sameStart.analysis.blocks.single().nearOursEdit)
        assertTrue(reversed.analysis.blocks.single().nearOursEdit)
        assertText(md(p1, cue, p2o, p3, p4, p5), sameStart.apply())
        assertText(md(p1, cue, p2o, p3, p4, p5), reversed.apply())

        val cueO = "作者在院墙后埋下伏笔。"
        val sameSeam = Drafts(five, md(p1, p2, cueO, p3, p4, p5), md(p1, p2, cue, p3, p4, p5))
        assertEquals(CONFLICT, sameSeam.analysis.blocks.single().kind)
        assertText(sameSeam.theirs, sameSeam.all(THEIRS))
        assertText(md(p1, p2, cueO, cue, p3, p4, p5), sameSeam.all(BOTH_OURS_FIRST))
        assertText(md(p1, p2, cue, cueO, p3, p4, p5), sameSeam.all(BOTH_THEIRS_FIRST))
        assertText(five, sameSeam.all(NEITHER))

        val inside = Drafts(five, md(p1, p2, cueO, p3, p4, p5), md(p1, p4, p5))
        assertEquals(CONFLICT, inside.analysis.blocks.single().kind)
        assertText(inside.ours, inside.all(OURS))
        assertText(inside.theirs, inside.all(THEIRS))
    }

    @Test
    fun `a local conflict requires an explicit choice and supports both orders`() {
        val theirs = "他把门虚掩上，院里的水漫过石阶。"
        val drafts = Drafts(five, md(p1, p2o, p3, p4, p5), md(p1, theirs, p3, p4, p5))
        val block = drafts.analysis.blocks.single()
        assertEquals(CONFLICT, block.kind)
        assertTrue(block.allowNeither)
        assertNull(block.defaultChoice)
        assertFailure("CHOICE_REQUIRED", drafts.apply())
        assertText(drafts.ours, drafts.all(OURS), count = 0)
        assertText(drafts.theirs, drafts.all(THEIRS), count = 1)
        assertText(md(p1, p2o, theirs, p3, p4, p5), drafts.all(BOTH_OURS_FIRST))
        assertText(md(p1, theirs, p2o, p3, p4, p5), drafts.all(BOTH_THEIRS_FIRST))
        assertText(md(p1, p3, p4, p5), drafts.all(NEITHER))

        val split = drafts.copy(theirs = md(p1, "他推开门。", "院子里积了一层水。", p3, p4, p5))
        assertEquals(CONFLICT, split.analysis.blocks.single().kind)
        assertText(split.theirs, split.all(THEIRS))
        val delete = drafts.copy(theirs = md(p1, p3, p4, p5))
        assertEquals(CONFLICT, delete.analysis.blocks.single().kind)
        assertText(delete.theirs, delete.all(THEIRS))
        assertText(delete.ours, delete.all(BOTH_THEIRS_FIRST), count = 0)
    }

    @Test
    fun `both choices keep a shared exact paragraph once and preserve intentional repetitions`() {
        val first = "我方多写了这一段正文。"
        val second = "平行稿补了另一段正文。"
        val shared = "双方都续写了这一段过渡。"
        val drafts = Drafts(md(p1, p2), md(p1, first, short, shared, p2), md(p1, shared, short, second, p2))
        assertEquals(CONFLICT, drafts.analysis.blocks.single().kind)
        assertText(md(p1, first, short, shared, short, second, p2), drafts.all(BOTH_OURS_FIRST))
        assertText(md(p1, shared, short, second, first, short, p2), drafts.all(BOTH_THEIRS_FIRST))
    }

    @Test
    fun `pure movement and a transition at its destination are linked without splitting`() {
        val pure = Drafts(five, five, moved)
        assertLinked(pure, 2, ONLY_THEIRS)
        assertText(pure.theirs, pure.apply(), count = 2)
        assertText(pure.ours, pure.all(OURS), count = 0)
        assertFailure("MOVE_GROUP_MISMATCH", pure.apply(mapOf(0 to OURS, 1 to THEIRS)))
        assertFailure("MOVE_GROUP_MISMATCH", pure.apply(mapOf(0 to OURS)))
        assertFailure("NEITHER_FORBIDDEN", pure.all(NEITHER))
        assertFailure("BOTH_FORBIDDEN", pure.all(BOTH_OURS_FIRST))

        val base = md(p1, p2, p3, p4, p5, p6, p7)
        val withTransition = Drafts(base, base, md(cue, p6, p1, p2, p3, p4, p5, p7))
        assertLinked(withTransition, 2, ONLY_THEIRS)
        assertEquals(listOf(cue, "", p6), withTransition.analysis.blocks.first().theirs)
        assertText(withTransition.theirs, withTransition.apply())

        val reversedPair = Drafts(md(p1, p2, p3, p4, p5, p6), md(p1, p2, p3, p4, p5, p6), md(p1, p4, p5, p3, p2, p6))
        assertLinked(reversedPair, 2, ONLY_THEIRS)
        assertText(reversedPair.theirs, reversedPair.apply())
    }

    @Test
    fun `move and rewrite offer the rewritten paragraph at the new location in both directions`() {
        val edited = md(p1, p2, p3, p4o, p5)
        val nonLocal = md(p1, p4o, p2, p3, p5)
        for (drafts in listOf(Drafts(five, edited, moved), Drafts(five, moved, edited))) {
            assertLinked(drafts, 2)
            assertTrue(drafts.analysis.blocks.all { it.allowMoveMerged && it.defaultChoice == null })
            assertText(drafts.ours, drafts.all(OURS), count = 0)
            assertText(drafts.theirs, drafts.all(THEIRS), count = 2)
            assertText(nonLocal, drafts.all(MOVE_MERGED))
            assertFailure("NEITHER_FORBIDDEN", drafts.all(NEITHER))
            assertFailure("BOTH_FORBIDDEN", drafts.all(BOTH_THEIRS_FIRST))
        }
        val unrelated = Drafts(five, md(p1, p2, p3, "完全无关的新段落：天边划过一道闪电。", p5), moved)
        assertTrue(unrelated.analysis.blocks.none { it.allowMoveMerged })
        assertFailure("MOVE_MERGED_FORBIDDEN", unrelated.all(MOVE_MERGED))
    }

    @Test
    fun `delete versus move and an occupied target upgrade both locations`() {
        val deleted = md(p1, p2, p3, p5)
        val occupied = md(p1, cue, p2, p3, p4, p5)
        for ((ours, theirs) in listOf(deleted to moved, moved to deleted, occupied to moved, moved to occupied)) {
            val drafts = Drafts(five, ours, theirs)
            assertLinked(drafts, 2)
            assertTrue(drafts.analysis.blocks.none { it.allowMoveMerged })
            assertText(ours, drafts.all(OURS))
            assertText(theirs, drafts.all(THEIRS))
            assertFailure("NEITHER_FORBIDDEN", drafts.all(NEITHER))
        }
        val nearMove = Drafts(five, md(p1, p2, p3t, p4, p5), moved)
        assertLinked(nearMove, 2, ONLY_THEIRS)
        assertEquals(p3t, nearMove.analysis.blocks.last().nearOursPreview)
        assertText(md(p1, p4, p2, p3t, p5), nearMove.apply())
    }

    @Test
    fun `swaps and moves with a rewritten neighbor preserve the entire selected side`() {
        val base = txt(p1, p2, p3, p4, p5, p6, p7)
        val p6o = "镇口石桥上走过一个撑黑伞的老人。"
        val ours = txt(p1, p2, p3, p4, p5, p6o, p7)
        val swapped = txt(p1, p6, p3, p4, p5, p2, p7)
        val pureSwap = Drafts(base, base, swapped)
        assertLinked(pureSwap, 2, ONLY_THEIRS)
        assertText(swapped, pureSwap.apply())
        for (theirs in listOf(
            swapped,
            txt(p1, p6, p2, p3, p4, "这一天就这样悄无声息地开始了。", p7),
            txt(p1, p6, "他推开木门，看见院子里积了浅浅一层水。", p3, p4, p5, p7),
        )) {
            val drafts = Drafts(base, ours, theirs)
            assertLinked(drafts, 2)
            assertTrue(drafts.analysis.blocks.none { it.allowMoveMerged })
            assertText(ours, drafts.all(OURS))
            assertText(theirs, drafts.all(THEIRS))
        }
    }

    @Test
    fun `two move targets and an implicit move share one conflict`() {
        val base = md(p1, p2, p3, p4, p5, p6)
        val bothMoves = Drafts(base, md(p1, p4, p2, p3, p5, p6), md(p1, p2, p3, p5, p4, p6))
        val implicit = Drafts(base, md(p4, cue, p2, p3, p5, p6), md(p1, p2, p3, p5, p6, p4))
        for (drafts in listOf(bothMoves, implicit)) {
            assertLinked(drafts, 3)
            assertTrue(drafts.analysis.blocks.none { it.allowMoveMerged })
            assertText(drafts.ours, drafts.all(OURS))
            assertText(drafts.theirs, drafts.all(THEIRS))
        }
    }

    @Test
    fun `cyclic movements merge with source conflicts and crossing moves`() {
        val base = md(p1, p2, p3, p4, p5, p6, p7)
        val examples = listOf(
            Drafts(base, md(p1, p2, p3, p4o, p5, p6, p7), md(p1, p6, p3, p2, p5, p4, p7)),
            Drafts(base, md(p1, p2, p3, p4 + p5, p6, p7), md(p1, p4, p2, p3, p5, p6, p7)),
            Drafts(base, md(p1, p3, p4o, p5, p2, p6, p7), md(p1, p2o, p3, p5, p4, p6, p7)),
        )
        for (drafts in examples) {
            assertTrue(drafts.analysis.blocks.all { it.kind == CONFLICT && it.moveGroupId != null && !it.allowMoveMerged })
            assertEquals(1, drafts.analysis.blocks.map { it.moveGroupId }.distinct().size)
            assertText(drafts.ours, drafts.all(OURS))
            assertText(drafts.theirs, drafts.all(THEIRS))
        }
        val rewritten = "远山被雾气彻底吞没。"
        val second = "渡口早已没了船夫。"
        val swap = md(p1, p3, p2, p4, p5)
        val boundaryMove = Drafts(five, md(p1, rewritten, second, p2, p5), swap)
        assertLinked(boundaryMove, 2)
        assertFailure("NEITHER_FORBIDDEN", boundaryMove.all(NEITHER))
        assertText(md(p1, rewritten, second, p3, p2, p4, p5), boundaryMove.all(THEIRS))

        val internalMove = Drafts(five, md(p1, rewritten, second, p5), swap)
        val block = internalMove.analysis.blocks.single()
        assertNull(block.moveGroupId)
        assertTrue(block.allowNeither)
        assertText(md(p1, p5), internalMove.all(NEITHER))

        val movedAndEdited = "她在厨房里轻轻搅着锅里的白粥。"
        val differentKeys = Drafts(five, md(p1, p2, p3, p4o, p5), md(p1, movedAndEdited, p2, p3, p5))
        assertTrue(differentKeys.analysis.blocks.none { it.moveGroupId != null })
        assertText(md(p1, movedAndEdited, p2, p3, p4o, p5), differentKeys.apply(
            differentKeys.analysis.blocks.filter { it.kind == CONFLICT }.associate { it.index to OURS },
        ))
    }

    @Test
    fun `known duplicates and short paragraphs do not create false movement links`() {
        val shortMove = Drafts(md(p1, short, p2, p3), md(p1, short, p2, p3), md(p1, p2, short, p3))
        assertEquals(2, shortMove.analysis.blocks.size)
        assertTrue(shortMove.analysis.blocks.none { it.moveGroupId != null })
        assertText(shortMove.theirs, shortMove.apply())

        val intentional = Drafts(five, md(p1, p2, p3, p4, p5, p4), moved)
        assertText(md(p1, p4, p2, p3, p5, p4), intentional.apply())
        assertText(intentional.ours, intentional.all(OURS))
        val duplicateBase = Drafts(md(p1, p4, p2, p3, p4, p5), md(p1, p2, p3, p4, p5), md(p1, p4, p2, p3, p5, p4))
        assertText(md(p1, p2, p3, p5, p4), duplicateBase.apply())
    }

    @Test
    fun `pairing checks changed rows across the draft and accepts unchanged interior rows`() {
        val a = "他缓缓推开院门，看着雨后的石板路发呆。"
        val b = "她站在廊下轻声问，今天是不是还要出远门。"
        val c = "他低头系紧鞋带，说天黑之前一定赶回来。"
        val bo = b.replace("出远门", "冒雨出远门")
        val bt = b.replace("出远门", "带雨伞")
        val ct = c.replace("鞋带", "草鞋")
        val base = txt(p1, a, b, c, p5)
        val moveWithRewrite = Drafts(base, txt(p1, a, bo, c, p5), txt(p1, a, bt, ct, p5, b))
        assertLinked(moveWithRewrite, 2)
        assertText(moveWithRewrite.ours, moveWithRewrite.all(OURS))
        assertText(moveWithRewrite.theirs, moveWithRewrite.all(THEIRS))
        val oneSide = moveWithRewrite.copy(ours = base)
        assertLinked(oneSide, 2, ONLY_THEIRS)
        assertText(oneSide.theirs, oneSide.apply())

        val edits = Drafts(five, five, md(p1, p2o, p3, p4o, p5))
        assertEquals(listOf(2..2, 6..6), edits.analysis.blocks.map { it.oursRows })
        assertEquals(2, BookBranchMerge.changesBetween(edits.base, edits.theirs))
    }

    @Test
    fun `same new text in two places links inserts rewrites and mixed changes`() {
        val shared = "双方新写下的关键伏笔：窗外的雨声忽然停了。"
        val otherDraft = Drafts(five, md(shared, p1, p2, p3, p4, p5), md(p1, p2, p3, p4, p5, shared))
        val sameRewrite = Drafts(five, md(p1, p2, p3, p4o, p5), md(p1, p4o, p2, p3, p5))
        for (drafts in listOf(otherDraft, sameRewrite)) {
            assertLinked(drafts, 2, sameText = true)
            assertTrue(drafts.analysis.blocks.none { it.allowMoveMerged })
            assertText(drafts.ours, drafts.all(OURS))
            assertText(drafts.theirs, drafts.all(THEIRS))
            assertFailure("NEITHER_FORBIDDEN", drafts.all(NEITHER))
            assertFailure("MOVE_GROUP_MISMATCH", drafts.apply(mapOf(0 to OURS, 1 to THEIRS)))
        }
        val differentRewrites = Drafts(five, md(p1, shared, p3, p4, p5), md(p1, p2, p3, shared, p5))
        assertLinked(differentRewrites, 2, sameText = true)
        assertText(differentRewrites.ours, differentRewrites.all(OURS))
        assertText(differentRewrites.theirs, differentRewrites.all(THEIRS))

        val base = md(p1, p2, p3, p4, p5, p6, p7)
        val chainOurs = md(shared, p1, p2, p3, p4, p5, cue, p6, p7)
        val separate = Drafts(base, chainOurs, md(p1, p2, shared, p3, p5, p6, p4, cue, p7))
        assertEquals(listOf(2, 3), separate.analysis.blocks.groupBy { it.moveGroupId }.values.map { it.size })
        assertEquals(2, separate.analysis.blocks.count { it.sameTextLink })
        assertText(separate.ours, separate.all(OURS))
        assertText(separate.theirs, separate.all(THEIRS))

        val chain = Drafts(base, chainOurs, md(p1, p2, p3, p5, p6, shared, p4, cue, p7))
        assertLinked(chain, 4)
        assertText(chain.ours, chain.all(OURS))
        assertText(chain.theirs, chain.all(THEIRS))

        val noMergedMove = Drafts(five, sameRewrite.ours, md(p1, p4, p2, p3, p5, p4o))
        assertLinked(noMergedMove, 3)
        assertTrue(noMergedMove.analysis.blocks.none { it.allowMoveMerged })
        assertText(noMergedMove.ours, noMergedMove.all(OURS))
        assertText(noMergedMove.theirs, noMergedMove.all(THEIRS))
    }

    @Test
    fun `same text links leave unrelated edits short keys and repeated keys independent`() {
        val shared = "双方新写下的关键伏笔：窗外的雨声忽然停了。"
        val lines = List(24) { "第${it + 1}段独立长文本段落用于检验相邻小改。" }
        val ours = lines.mapIndexed { i, line -> if (i % 2 == 0) "$line（正）" else line }
        val theirs = lines.mapIndexed { i, line -> if (i % 2 == 1) "$line（平）" else line }
        fun at(o: Int, t: Int) = Drafts(
            lines.joinToString("\n\n"),
            ours.toMutableList().apply { add(o, shared) }.joinToString("\n\n"),
            theirs.toMutableList().apply { add(t, shared) }.joinToString("\n\n"),
        )
        val drafts = at(ours.size, 0)
        val linked = drafts.analysis.blocks.filter { it.kind == CONFLICT }
        assertEquals(12, drafts.analysis.blocks.count { it.kind == ONLY_THEIRS })
        assertEquals(2, linked.size)
        assertTrue(linked.all { it.sameTextLink && it.moveGroupId == linked.first().moveGroupId })
        val truth = lines.indices.map { if (it % 2 == 0) ours[it] else theirs[it] }
        assertText((listOf(shared) + truth).joinToString("\n\n"), drafts.all(THEIRS))

        val besideRewrite = at(2, 20)
        val linkedBesideRewrite = besideRewrite.analysis.blocks.filter { it.kind == CONFLICT }
        assertEquals(2, linkedBesideRewrite.size)
        assertTrue(linkedBesideRewrite.all { it.sameTextLink && it.moveGroupId == linkedBesideRewrite.first().moveGroupId })
        assertNotNull(besideRewrite.all(THEIRS).text)

        for ((a, b, expected) in listOf(
            Triple(md(short, p1, p2, p3, p4, p5), md(p1, p2, p3, p4, p5, short), md(short, p1, p2, p3, p4, p5, short)),
            Triple(md(shared, p1, p2, shared, p3, p4, p5), md(p1, p2, p3, p4, p5, shared), md(shared, p1, p2, shared, p3, p4, p5, shared)),
        )) {
            val repeat = Drafts(five, a, b)
            assertTrue(repeat.analysis.blocks.none { it.sameTextLink || it.moveGroupId != null })
            assertText(expected, repeat.apply())
        }
    }

    @Test
    fun `alternating edits keep their own boundaries`() {
        val lines = List(30) { "第${it + 1}段：雨点敲打着青瓦，檐下的铜铃发出清脆的声响。" }
        val ours = lines.mapIndexed { i, line -> if (i % 2 == 0) line.replace("清脆", "低沉") else line }
        val theirs = lines.mapIndexed { i, line -> if (i % 2 == 1) line.replace("青瓦", "木窗") else line }
        val expected = lines.indices.map { if (it % 2 == 0) ours[it] else theirs[it] }
        for (separator in listOf("\n", "\n\n")) {
            val drafts = Drafts(lines.joinToString(separator), ours.joinToString(separator), theirs.joinToString(separator))
            assertFalse(drafts.analysis.wholeOnly)
            assertEquals(15, drafts.analysis.blocks.size)
            assertTrue(drafts.analysis.blocks.all { it.kind == ONLY_THEIRS && it.nearOursEdit })
            assertText(expected.joinToString(separator), drafts.apply())
        }
    }

    @Test
    fun `standalone insertions and deletions split only at blank rows`() {
        val inserted = md(p1, p2, p3, p4, p5)
        for (base in listOf(md(p1, p5), "", "\n　\n")) {
            val drafts = Drafts(base, base, inserted)
            val isEmpty = base.isBlank()
            val insertions = if (isEmpty) 5 else 3
            assertEquals(insertions, drafts.analysis.blocks.size)
            assertTrue(drafts.analysis.blocks.all { it.oursRows!!.isEmpty() })
            assertText(inserted, drafts.apply(), count = insertions)
            val choices = drafts.analysis.blocks.associate { it.index to if (it.theirs == listOf(p3)) OURS else THEIRS }
            assertText(md(p1, p2, p4, p5), drafts.apply(choices))
        }
        val deleteMiddle = Drafts(inserted, inserted, md(p1, p5))
        assertEquals(3, deleteMiddle.analysis.blocks.size)
        assertText(deleteMiddle.theirs, deleteMiddle.apply(), count = 3)
        assertText(md(p1, p3, p5), deleteMiddle.apply(mapOf(1 to OURS)))
        val deleteTail = Drafts("$inserted\n", "$inserted\n", p1)
        assertText("$p1\n", deleteTail.apply(), count = 4)
        assertText(p1, Drafts(inserted, inserted, p1).apply())
        assertText("", Drafts(inserted, inserted, "").apply(), count = 5)
        assertText("", Drafts("\n$inserted\n", "\n$inserted\n", "").apply())

        val tight = Drafts(md(p1, p5), md(p1, p5), "$p1\n\n$p2\n$p3\n\n$p5")
        assertEquals(listOf(p2, p3), tight.analysis.blocks.single().theirs)
        assertText(tight.theirs, tight.apply())
        assertText(txt(p1, cue, p3), Drafts(txt(p1, p2, p3), txt(p1, p2, p3), txt(p1, cue, p3), false).apply())
    }

    @Test
    fun `touching deletes and inserts share a single edit across empty seams`() {
        data class Example(val drafts: Drafts, val expected: String)
        val head = "新插段落正：正文在开头插入的段落。"
        val examples = listOf(
            Example(Drafts(five, md(head, p1, p5), md(p2, cue, p1, p5)), md(head, p2, cue, p1, p5)),
            Example(Drafts(md(p1, p2, p3, p4), md(p1, p2, p4), md(p1, p3, cue, p4)), md(p1, cue, p4)),
            Example(Drafts(md(p1, p2, p3), md(p1, p3), md(p2, cue, p3)), md(cue, p3)),
            Example(Drafts(md(p1, p2, p3), md(p1, p3), md(p1, cue, p2)), md(p1, cue)),
            Example(Drafts(md(p1, p2), p1, md(p2, cue)), cue),
            Example(Drafts(md(p1, p2), "\n$p1\n", md(p2, cue) + "\n"), "$cue\n"),
            Example(Drafts(md(p1, p2), "\n\n" + md(p1, p2) + "\n", cue), "$cue\n"),
            Example(Drafts(five, md(p1, p2, p4, p5), md(p1, cue, p5)), md(p1, cue, p5)),
            Example(Drafts(five, md(p1, p2, p4, p5), md(p1, p3, cue, p5)), md(p1, cue, p5)),
        )
        for ((drafts, expected) in examples) {
            assertText(expected, drafts.all(THEIRS))
        }
        for (tail in listOf("", "\n")) {
            val drafts = Drafts(md(p1, p2, p3) + tail, md(p1, p2) + tail, md(p1, p3, cue) + tail)
            assertEquals(2, drafts.analysis.blocks.size)
            assertText(md(p1, cue) + tail, drafts.apply(), count = 2)
        }
    }

    @Test
    fun `one paragraph falls back to base then branch then the file type`() {
        for (markdown in listOf(true, false)) {
            assertText(md(p1, p3), Drafts(md(p1, p2), p1, md(p1, p3), markdown).all(THEIRS))
            assertText(md(cue, p1), Drafts(md(p1, p2), p1, md(cue, p1, p2), markdown).apply())
            assertText(txt(cue, p1), Drafts(txt(p1, p2), p1, txt(cue, p1, p2), markdown).apply())
            assertText(md(p1, p2), Drafts(p1, p1, md(p1, p2), markdown).apply())
            assertText(txt(p1, p2), Drafts(p1, p1, txt(p1, p2), markdown).apply())
            val drafts = Drafts("", p1, p2, markdown)
            assertText(p2, drafts.all(THEIRS))
            assertText(if (markdown) md(p1, p2) else txt(p1, p2), drafts.all(BOTH_OURS_FIRST))
        }
    }

    @Test
    fun `rewrites insertions and splits inherit the matching indent`() {
        val base = txt(p1, p2, p3)
        val indent = "　　"
        val ours = txt("$indent$p1", "$indent$p2", "$indent$p3")
        assertText(txt("$indent$p1", "$indent$p2o", "$indent$p3"), Drafts(base, ours, txt(p1, p2o, p3)).apply())
        assertText(txt("$indent$p1", "  $p2o", "$indent$p3"), Drafts(base, ours, txt(p1, "  $p2o", p3)).apply())
        for ((theirs, expected) in listOf(
            txt(cue, p1, p2, p3) to txt("$indent$cue", "$indent$p1", "$indent$p2", "$indent$p3"),
            txt(p1, p2, cue, p3) to txt("$indent$p1", "$indent$p2", "$indent$cue", "$indent$p3"),
            txt(p1, p2o, cue, p3) to txt("$indent$p1", "$indent$p2o", "$indent$cue", "$indent$p3"),
            txt(p1, p2o, "  $cue", p3) to txt("$indent$p1", "$indent$p2o", "  $cue", "$indent$p3"),
        )) {
            assertText(expected, Drafts(base, ours, theirs).apply())
        }
    }

    @Test
    fun `adjacent replacements keep the exact original gap in mixed layout`() {
        val title = "# 第一章：冬夜的客人"
        val subtitle = "## 小引：暗巷里的风声"
        val nextTitle = "$title（上）"
        val nextSubtitle = "$subtitle（序）"
        val base = "$title\n$subtitle\n\n" + md(p1, p2, p3)
        val theirs = "$nextTitle\n\n$nextSubtitle\n\n" + md(p1, p2, p3)
        val drafts = Drafts(base, base, theirs)
        assertEquals(2, drafts.analysis.blocks.size)
        assertText("$nextTitle\n$nextSubtitle\n\n" + md(p1, p2, p3), drafts.apply())

        val tight = "$title\n \t\n$subtitle\n" + txt(p1, p2, p3)
        val branch = "$nextTitle\n$nextSubtitle\n" + txt(p1, p2, p3)
        assertText("$nextTitle\n \t\n$nextSubtitle\n" + txt(p1, p2, p3), Drafts(tight, tight, branch).apply())
    }

    @Test
    fun `locks use real row numbers including late rows and seams`() {
        val paragraphs = List(60) { "第${it + 1}段正文内容，用来测试锁定行与未锁定行的位置。" }
        for ((separator, firstEdited) in listOf("\n" to 2, "\n\n" to 1)) {
            val base = paragraphs.joinToString(separator)
            val theirs = paragraphs.mapIndexed { i, line -> if (i in listOf(firstEdited, 50)) "$line（平行改）" else line }
            val rows = if (separator.length == 2) listOf(firstEdited * 2, 100) else listOf(firstEdited, 50)
            val doc = BookLocks.Doc(base)
            for (i in rows.indices) {
                val lock = BookLocks.passageAt(doc, rows[i]..rows[i], "p", 0L, "", false)
                val drafts = Drafts(base, base, theirs.joinToString(separator), locks = listOf(lock))
                assertEquals(rows.map { it..it }, drafts.analysis.blocks.map { it.oursRows })
                assertEquals(rows.indices.map { it == i }, drafts.analysis.blocks.map { it.locked })
                assertEquals(rows.indices.map { if (it == i) OURS else THEIRS }, drafts.analysis.blocks.map { it.defaultChoice })
                assertText(
                    theirs.toMutableList().apply {
                        val at = if (i == 0) firstEdited else 50
                        this[at] = paragraphs[at]
                    }.joinToString(separator),
                    drafts.apply(),
                    count = 1,
                )
            }
        }

        val lock = BookLocks.passageAt(BookLocks.Doc(five), 2..4, "seams", 0L, "", false)
        val inside = Drafts(five, five, md(p1, p2, cue, p3, p4, p5), locks = listOf(lock))
        val block = inside.analysis.blocks.single()
        val seam = checkNotNull(block.oursRows)
        assertTrue(block.locked)
        assertEquals(3, seam.first)
        assertTrue(seam.isEmpty())
        assertText(five, inside.apply(), count = 0)
        assertText(inside.theirs, inside.all(THEIRS), count = 1)
        for (outside in listOf(md(p1, cue, p2, p3, p4, p5), md(p1, p2, p3, cue, p4, p5))) {
            val drafts = inside.copy(theirs = outside)
            assertFalse(drafts.analysis.blocks.single().locked)
            assertText(drafts.theirs, drafts.apply())
        }
    }

    @Test
    fun `one locked member changes the default for the whole movement`() {
        val lock = BookLocks.passageAt(BookLocks.Doc(five), 6..6, "move", 0L, "", false)
        for (ours in listOf(five, md("　　$p1", p2, p3, p4, p5))) {
            val drafts = Drafts(five, ours, moved, locks = listOf(lock))
            assertLinked(drafts, 2, ONLY_THEIRS)
            assertTrue(drafts.analysis.blocks.all { it.locked && it.defaultChoice == OURS })
            assertText(ours, drafts.apply(), count = 0)
        }

        val conflict = Drafts(five, five.replace(p4, p4o), moved)
        val conflictLock = BookLocks.passageAt(BookLocks.Doc(conflict.ours), 6..6, "conflict", 0L, "", false)
        val lockedConflict = conflict.copy(locks = listOf(conflictLock))
        assertTrue(lockedConflict.analysis.blocks.all { it.locked && it.defaultChoice == null })
        assertText(conflict.ours, lockedConflict.all(OURS))
        val independent = lockedConflict.copy(theirs = five.replace(p4, p4 + cue))
        assertTrue(independent.analysis.blocks.single().locked)
        assertText(md(p1, p2, p3, p5), independent.all(NEITHER))
    }

    @Test
    fun `any visible giant rewrite reaches whole only at ninety percent`() {
        val original = List(20) { "原第${it + 1}段：雨打青瓦，窗外一片漆黑。" }
        val base = original.joinToString("\n")
        for (count in listOf(17, 18, 20)) {
            val theirs = original.mapIndexed { i, line ->
                if (i < count || i == 19) "全新重写的第${i + 1}个段落：阳光洒满整个操场与远山。" else line
            }.joinToString("\n")
            val drafts = Drafts(base, base, theirs)
            assertEquals("覆盖 $count 段", count >= 18, drafts.analysis.wholeOnly)
            if (count >= 18) assertFailure("WHOLE_ONLY", drafts.apply()) else assertText(theirs, drafts.apply())
        }
        val ours = original.mapIndexed { i, line -> if (i < 18) "另写第$i 段：遥远星系中的行星连成一条光带。" else line }.joinToString("\n")
        val theirs = original.mapIndexed { i, line -> if (i < 18) "全新重写的第$i 段：阳光洒满整个操场与远山。" else line }.joinToString("\n")
        assertTrue(Drafts(base, ours, theirs).analysis.wholeOnly)
        assertFalse(Drafts(base, base, "").analysis.wholeOnly)
        val short = original.take(19).joinToString("\n")
        val shortRewrite = List(19) { "完全不同的段落 $it，阳光照在远山。" }.joinToString("\n")
        assertFalse(Drafts(short, short, shortRewrite).analysis.wholeOnly)
    }

    @Test
    fun `change count shares normalization pairing and diff limits`() {
        assertEquals(0, BookBranchMerge.changesBetween("\uFEFF$p1\r\n\r\n$p2", txt("　　$p1", "  $p2")))
        assertEquals(2, BookBranchMerge.changesBetween(five, md(p1, p2o, p3, p4, p5, cue)))
        assertEquals(2, BookBranchMerge.changesBetween(five, moved))
        assertEquals(1, BookBranchMerge.changesBetween(five, ""))
        val atLimit = List(BookLocks.MAX_DIFF_LINES) { "第$it 段：窗外一片漆黑。" }.joinToString("\n")
        assertEquals(1, BookBranchMerge.changesBetween(atLimit, atLimit.replaceFirst("窗外", "室内")))
        val tooLong = "$atLimit\n$cue"
        assertNull(BookBranchMerge.changesBetween(tooLong, atLimit))
        assertNull(BookBranchMerge.changesBetween(atLimit, tooLong))
        assertTrue(Drafts(atLimit, atLimit, tooLong).analysis.wholeOnly)
        assertTrue(Drafts(tooLong, tooLong, tooLong).analysis.noChange)
    }

    @Test
    fun `invalid choices and injected write errors leave no result`() {
        val drafts = Drafts(five, five, moved)
        val choices = drafts.analysis.blocks.associate { it.index to THEIRS }
        assertFailure("INVALID_BLOCK_INDEX", drafts.apply(mapOf(99 to THEIRS)))
        assertFailure("MOVE_MERGED_FORBIDDEN", drafts.all(MOVE_MERGED))
        assertFailure("MOVE_GROUP_MISMATCH", drafts.apply(choices + (0 to OURS)))

        fun inject(editLines: (List<BookBranchMerge.Edit>) -> List<BookBranchMerge.Edit>) =
            BookBranchMerge.apply(drafts.base, drafts.ours, drafts.theirs, choices, emptyList(), true, editLines)
        assertFailure("L2_STRUCTURE", inject { edits -> edits.filter { it.lines.isNotEmpty() } })
        assertFailure("L2_STRUCTURE", inject { edits -> edits.filter { it.lines.isEmpty() } })
        assertFailure("L1_OVERLAP", inject { listOf(BookBranchMerge.Edit(0, 3, listOf(p1)), BookBranchMerge.Edit(2, 4, listOf(p2))) })
        assertFailure("L1_BOUNDS", inject { listOf(BookBranchMerge.Edit(0, 999, listOf(p1))) })
    }

    @Test
    fun `chapter length performance baseline`() {
        for ((size, limit) in listOf(1000 to 100.0, 3000 to 500.0)) {
            val lines = List(size) { "第${it + 1}段：清晨的薄雾笼罩着山谷，远处钟声悠扬，林渊站在青石阶前沉默片刻。" }
            val base = lines.joinToString("\n\n")
            val ours = lines.mapIndexed { i, line -> if (i % 20 == 0 || i % 100 == 5) "$line 正文微调。" else line }
            val theirs = lines.mapIndexed { i, line -> if (i % 20 == 10 || i % 100 == 5) "$line 平行润色。" else line }.toMutableList()
            for (i in 0..2) {
                val from = 20 + i * 50
                theirs.add(from + 15, theirs.removeAt(from))
            }
            val common = Drafts(base, ours.joinToString("\n\n"), theirs.joinToString("\n\n"))
            val polished = Drafts(
                base,
                base.replace("沉默片刻", "驻足良久"),
                base.replace("薄雾", "轻雾").replace("悠扬", "低沉"),
            )
            for ((label, drafts) in listOf("常规改动与移动" to common, "双边整章润色" to polished)) {
                val times = DoubleArray(8)
                repeat(11) { run ->
                    val start = System.nanoTime()
                    val analysis = BookBranchMerge.analyze(drafts.base, drafts.ours, drafts.theirs)
                    val choices = analysis.blocks.associate { it.index to THEIRS }
                    val result = drafts.apply(choices)
                    val elapsed = (System.nanoTime() - start) / 1_000_000.0
                    if (run >= 3) times[run - 3] = elapsed
                    assertFalse(analysis.wholeOnly)
                    assertTrue(analysis.blocks.isNotEmpty())
                    assertNotNull(result.failure, result.text)
                    if (drafts === polished) assertText(drafts.theirs, result, count = size)
                }
                times.sort()
                val median = (times[3] + times[4]) / 2
                println(String.format(Locale.ROOT, "BookBranchMerge %d 段 %s，中位数 %.2f ms", size, label, median))
                assertTrue("$size 段 $label 中位数 $median ms", median < limit)
            }
            if (size == 3000) {
                val oneConflict = polished.copy(ours = lines.mapIndexed { i, line ->
                    if (i == 1500) line.replace("青石阶", "白石阶") else line
                }.joinToString("\n\n"))
                assertEquals(3000, oneConflict.analysis.blocks.size)
                assertEquals(listOf(3000..3000), oneConflict.analysis.blocks.filter { it.kind == CONFLICT }.map { it.oursRows })
                assertText(oneConflict.theirs, oneConflict.all(THEIRS))
                val plusInsertion = polished.copy(ours = base, theirs = polished.theirs.split("\n\n").toMutableList().apply {
                    add(1500, cue)
                }.joinToString("\n\n"))
                assertTrue(plusInsertion.analysis.wholeOnly)
            }
        }
    }
}
