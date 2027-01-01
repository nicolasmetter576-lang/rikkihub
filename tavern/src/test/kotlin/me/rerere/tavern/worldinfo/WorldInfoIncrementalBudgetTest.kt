package me.rerere.tavern.worldinfo

import kotlinx.coroutines.runBlocking
import me.rerere.tavern.core.ChatLine
import me.rerere.tavern.core.JsRegex
import me.rerere.tavern.core.JsRegexFactory
import me.rerere.tavern.core.TavernRandom
import me.rerere.tavern.token.TokenCounter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WorldInfoIncrementalBudgetTest {

    private val plainRegexFactory = object : JsRegexFactory {
        override suspend fun compile(source: String, flags: String): JsRegex =
            error("Unexpected regex compile in plain-key test")

        override suspend fun compileFromString(input: String): JsRegex? = null
    }

    private fun hostWith(counter: (String) -> Int): WorldInfoHost = object : WorldInfoHost {
        override fun substitute(text: String): String = text
        override suspend fun applyWorldInfoRegex(text: String, depth: Int?): String = text
        override val regexFactory: JsRegexFactory = plainRegexFactory
        override fun countTokens(text: String): Int = counter(text)
        override val random: TavernRandom = TavernRandom { 0.0 }
    }

    /** Reference SillyTavern budget simulation using full-buffer stTextTokens on every entry. */
    private fun referenceActivatedUids(
        entriesInOrder: List<WorldInfoEntry>,
        budget: Int,
        counter: (String) -> Int,
    ): Pair<List<Int>, Boolean> {
        var newContent = ""
        var overflowed = false
        val activated = ArrayList<Int>()
        for (e in entriesInOrder) {
            if (overflowed && !e.ignoreBudget) continue
            newContent += e.content + "\n"
            val stTokens = if (newContent.isEmpty()) 0 else counter(newContent) + WorldInfoEngine.ST_TEXT_COUNT_OVERHEAD
            if (!e.ignoreBudget && stTokens >= budget) {
                overflowed = true
                continue
            }
            activated.add(e.uid)
        }
        return activated to overflowed
    }

    @Test
    fun incrementalBudgetMatchesExactRecountAcrossAllBoundaryOffsets() = runBlocking {
        // Mix ASCII, CJK, blank lines (causing \n\n BPE merges), whitespace-leading lines, and ignoreBudget entries.
        val rawContents = listOf(
            "The ancient dragon sleeps beneath the northern peak.",
            "",
            "\n\nA blank-line-prefixed lore entry.",
            "   \nWhitespace before newline tests cl100k boundary interaction.",
            "古老的巨龙沉睡在雪山之下，守护着失落王国的宝藏。",
            "Short.",
            "",
            "",
            "An entry that ignores budget right in the middle.",
            "Another normal entry with several words and punctuation!\n",
            "\nTrailing and leading newlines together.\n",
            "   \n   \nMultiple indented blank lines.",
        )
        val entries = (0 until 36).map { i ->
            WorldInfoEntry(
                uid = i,
                key = listOf("trigger"),
                content = rawContents[i % rawContents.size] + if (i % 6 == 0) "" else " #$i",
                // Higher order is evaluated first in checkWorldInfo.
                order = 1000 - i,
                ignoreBudget = (i == 8 || i == 22),
            )
        }
        val books = WorldInfoBooks(
            global = listOf(WorldInfoBookRef("book", WorldInfoBook(entries = entries))),
        )
        val chat = listOf(ChatLine(name = "User", isUser = true, isSystem = false, text = "trigger"))
        val engine = WorldInfoEngine(hostWith { TokenCounter.count(it) })

        // Compute exact cumulative token thresholds for every entry so we test T-1, T, T+1 around each boundary.
        val probeBudgets = LinkedHashSet<Int>()
        probeBudgets.addAll(listOf(1, 7, 8, 15, 16, 17))
        var running = ""
        for (e in entries) {
            running += e.content + "\n"
            val exact = TokenCounter.count(running) + WorldInfoEngine.ST_TEXT_COUNT_OVERHEAD
            probeBudgets.add(maxOf(1, exact - 1))
            probeBudgets.add(exact)
            probeBudgets.add(exact + 1)
        }

        for (budget in probeBudgets) {
            val (expectedUids, expectedOverflow) = referenceActivatedUids(entries, budget) { TokenCounter.count(it) }
            val result = engine.check(
                chat = chat,
                books = books,
                settings = WorldInfoSettings(budget = 100, budgetCap = 0),
                maxContext = budget,
            )
            assertEquals("Activated UIDs diverged at budget=$budget", expectedUids, result.activated.map { it.uid })
            assertEquals("budgetOverflowed diverged at budget=$budget", expectedOverflow, result.budgetOverflowed)
        }
    }

    @Test
    fun sixtyActivatedEntriesScaleLinearlyInTokenizedCharacters() = runBlocking {
        val entries = (0 until 60).map { i ->
            WorldInfoEntry(
                uid = i,
                key = listOf("lore"),
                content = "Entry $i: " + "The silver tower stands above the mist-covered valley. ".repeat(8),
                order = 500 - i,
            )
        }
        val totalInputChars = entries.sumOf { it.content.length + 1 }

        var countCalls = 0
        var totalTokenizedChars = 0L
        val host = hostWith { text ->
            countCalls++
            totalTokenizedChars += text.length
            TokenCounter.count(text)
        }

        val books = WorldInfoBooks(
            global = listOf(WorldInfoBookRef("big", WorldInfoBook(entries = entries))),
        )
        val result = WorldInfoEngine(host).check(
            chat = listOf(ChatLine(name = "User", isUser = true, isSystem = false, text = "lore")),
            books = books,
            settings = WorldInfoSettings(budget = 25),
            maxContext = 200_000,
        )

        assertEquals(60, result.activated.size)
        assertEquals(false, result.budgetOverflowed)
        // O(K) calls and O(K * L) tokenized characters instead of O(K^2 * L) (~30x totalInputChars).
        assertTrue("Expected linear countTokens calls, got $countCalls", countCalls <= 62)
        assertTrue(
            "Expected linear tokenized chars (< 2x $totalInputChars), got $totalTokenizedChars",
            totalTokenizedChars < totalInputChars * 2L,
        )
    }

    @Test
    fun superadditiveCustomTokenizerStillHonorsExactBudgetBoundary() = runBlocking {
        // Floor division is superadditive: count("ab\n") == 0 individually, but 30 entries have length 90 -> 22 tokens.
        val floorTokenizer: (String) -> Int = { it.length / 4 }
        val entries = (0 until 30).map { i ->
            WorldInfoEntry(
                uid = i,
                key = listOf("go"),
                content = "ab",
                order = 100 - i,
            )
        }
        val books = WorldInfoBooks(
            global = listOf(WorldInfoBookRef("tiny", WorldInfoBook(entries = entries))),
        )
        val chat = listOf(ChatLine(name = "User", isUser = true, isSystem = false, text = "go"))
        val engine = WorldInfoEngine(hostWith(floorTokenizer))

        for (budget in 7..30) {
            val (expectedUids, expectedOverflow) = referenceActivatedUids(entries, budget, floorTokenizer)
            val result = engine.check(
                chat = chat,
                books = books,
                settings = WorldInfoSettings(budget = 100),
                maxContext = budget,
            )
            assertEquals("Mismatch at budget=$budget", expectedUids, result.activated.map { it.uid })
            assertEquals("Overflow mismatch at budget=$budget", expectedOverflow, result.budgetOverflowed)
        }
    }
}
