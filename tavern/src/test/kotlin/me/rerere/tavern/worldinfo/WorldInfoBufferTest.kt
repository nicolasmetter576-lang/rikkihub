package me.rerere.tavern.worldinfo

import kotlinx.coroutines.runBlocking
import me.rerere.tavern.core.ChatLine
import me.rerere.tavern.core.TavernRandom
import me.rerere.tavern.macro.MacroEngine
import me.rerere.tavern.macro.MacroEnv
import me.rerere.tavern.regex.QuickJsRegexRuntime
import me.rerere.tavern.variable.Variables
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class WorldInfoBufferTest {
    private val regexRuntime = QuickJsRegexRuntime()

    @After
    fun tearDown() = regexRuntime.close()

    @Test
    fun clampedDepthSharesMemoizedSliceAndSupportsMixedCaseSensitivity() = runBlocking {
        val buffer = WorldInfoBuffer(
            messages = listOf("Alice: Look at the Dragon!", "Bob: Quiet in the hall."),
            globalScan = WorldInfoGlobalScanData(scenario = "Ancient castle", personaDescription = ""),
            settings = WorldInfoSettings(depth = 2, caseSensitive = false),
            regexFactory = regexRuntime,
        )

        val depth2 = WorldInfoEntry(uid = 1, scanDepth = 2, matchScenario = true)
        val depth8 = WorldInfoEntry(uid = 2, scanDepth = 8, matchScenario = true)
        val depth500 = WorldInfoEntry(uid = 3, scanDepth = 500, matchScenario = true, matchPersonaDescription = true)
        val zeroDepth = WorldInfoEntry(uid = 4, scanDepth = 0)

        val s2 = buffer.getSlice(depth2, ScanState.INITIAL)
        val s8 = buffer.getSlice(depth8, ScanState.INITIAL)
        val s500 = buffer.getSlice(depth500, ScanState.INITIAL)

        // Depths >= depthBuffer.size and blank personaDescription collapse to the same SliceKey.
        assertSame(s2, s8)
        assertSame(s2, s500)
        assertEquals("", buffer.getSlice(zeroDepth, ScanState.INITIAL).raw)

        val insensitive = WorldInfoEntry(uid = 5, scanDepth = 4, matchScenario = true, caseSensitive = false)
        val sensitive = WorldInfoEntry(uid = 6, scanDepth = 4, matchScenario = true, caseSensitive = true)
        assertTrue(buffer.matchKeys(s2, "dragon", insensitive))
        assertFalse(buffer.matchKeys(s2, "dragon", sensitive))
        assertTrue(buffer.matchKeys(s2, "Dragon", sensitive))

        // Positive scanDepth on empty chat history still emits the leading matcher prefix + global scan data.
        val emptyChatBuf = WorldInfoBuffer(
            messages = emptyList(),
            globalScan = WorldInfoGlobalScanData(scenario = "Solo realm"),
            settings = WorldInfoSettings(depth = 2),
            regexFactory = regexRuntime,
        )
        val emptySlice = emptyChatBuf.getSlice(WorldInfoEntry(uid = 7, scanDepth = 2, matchScenario = true), ScanState.INITIAL)
        assertTrue(emptySlice.raw.isNotEmpty())
        assertTrue(emptyChatBuf.matchKeys(emptySlice, "solo realm", insensitive))
    }

    @Test
    fun addRecurseAndAddInjectInvalidateExpectedSlicesWhileMinActivationsSkipsRecursion() = runBlocking {
        val buffer = WorldInfoBuffer(
            messages = listOf("User: hello"),
            globalScan = WorldInfoGlobalScanData(),
            settings = WorldInfoSettings(depth = 2),
            regexFactory = regexRuntime,
        )
        val entry = WorldInfoEntry(uid = 1, key = listOf("elder_sigil"))
        val initialBefore = buffer.getSlice(entry, ScanState.INITIAL)
        assertFalse(buffer.matchKeys(initialBefore, "elder_sigil", entry))

        buffer.addRecurse("Triggered elder_sigil")
        val recurseSlice1 = buffer.getSlice(entry, ScanState.RECURSION)
        val minActSlice = buffer.getSlice(entry, ScanState.MIN_ACTIVATIONS)
        assertTrue(buffer.matchKeys(recurseSlice1, "elder_sigil", entry))
        assertFalse(buffer.matchKeys(minActSlice, "elder_sigil", entry))
        // Non-recursion slice stays cached across addRecurse.
        assertSame(initialBefore, minActSlice)

        buffer.addRecurse("Second astral_key")
        val recurseSlice2 = buffer.getSlice(entry, ScanState.RECURSION)
        assertNotSame(recurseSlice1, recurseSlice2)
        assertTrue(buffer.matchKeys(recurseSlice2, "astral_key", entry))
        assertSame(initialBefore, buffer.getSlice(entry, ScanState.MIN_ACTIVATIONS))

        buffer.addInject("Injected crown_jewel")
        val afterInject = buffer.getSlice(entry, ScanState.MIN_ACTIVATIONS)
        assertNotSame(initialBefore, afterInject)
        assertTrue(buffer.matchKeys(afterInject, "crown_jewel", entry))
    }

    @Test
    fun advanceScanExtendsDefaultDepthWithoutMutatingExplicitScanDepth() = runBlocking {
        // messages are newest-first
        val buffer = WorldInfoBuffer(
            messages = listOf("newest_msg", "older_msg", "oldest_msg"),
            globalScan = WorldInfoGlobalScanData(),
            settings = WorldInfoSettings(depth = 1),
            regexFactory = regexRuntime,
        )
        val defaultEntry = WorldInfoEntry(uid = 1, scanDepth = null)
        val fixedEntry = WorldInfoEntry(uid = 2, scanDepth = 1)

        assertFalse(buffer.matchKeys(buffer.getSlice(defaultEntry, ScanState.MIN_ACTIVATIONS), "older_msg", defaultEntry))
        buffer.advanceScan()
        assertTrue(buffer.matchKeys(buffer.getSlice(defaultEntry, ScanState.MIN_ACTIVATIONS), "older_msg", defaultEntry))
        assertFalse(buffer.matchKeys(buffer.getSlice(fixedEntry, ScanState.MIN_ACTIVATIONS), "older_msg", fixedEntry))
    }

    @Test
    fun macroFastGuardPreservesKeywordSideEffectsShortCircuitAndElseMarkerCleanup() = runBlocking {
        val macroEngine = MacroEngine()
        val vars = Variables()
        fun evalMacro(text: String): String =
            macroEngine.evaluate(text, MacroEnv(content = text, variables = vars))

        // Plaintext fast guard returns identical string; scoped {{if}} / {{else}} strips internal ELSE_MARKER.
        assertEquals("plain dragon lore", evalMacro("plain dragon lore"))
        assertEquals("chosen plain branch", evalMacro("{{if true}}chosen plain branch{{else}}ignored{{/if}}"))
        assertEquals("beforeafter", evalMacro("before{{else}}after"))
        assertFalse(evalMacro("{{if true}}ok{{else}}alt{{/if}}").contains('\u0000'))

        val substituteCalls = ArrayList<String>()
        val host = object : WorldInfoHost {
            override fun substitute(text: String): String {
                substituteCalls += text
                return evalMacro(text)
            }
            override suspend fun applyWorldInfoRegex(text: String, depth: Int?): String = text
            override val regexFactory = regexRuntime
            override fun countTokens(text: String): Int = (text.length + 3) / 4
            override val random = TavernRandom { 0.1 }
        }

        val entry = WorldInfoEntry(
            uid = 10,
            key = listOf("{{setvar::primary_step::first}}dragon", "{{setvar::primary_step::second}}wyvern"),
            keysecondary = listOf("{{setvar::sec_step::one}}castle", "{{setvar::sec_step::two}}tower"),
            selective = true,
            selectiveLogic = WorldInfoLogic.AND_ANY,
            content = "Dragon lore activated.",
        )
        val books = WorldInfoBooks(
            global = listOf(WorldInfoBookRef("lore", WorldInfoBook(entries = listOf(entry)))),
        )
        val result = WorldInfoEngine(host).check(
            chat = listOf(ChatLine(name = "User", isUser = true, isSystem = false, text = "A dragon guards the castle.")),
            books = books,
            settings = WorldInfoSettings(depth = 2),
            maxContext = 4096,
        )

        assertEquals(1, result.activated.size)
        // Primary and AND_ANY secondary both short-circuited on their first matching key.
        assertEquals("first", vars.local.get("primary_step"))
        assertEquals("one", vars.local.get("sec_step"))
        assertEquals(
            listOf(
                "{{setvar::primary_step::first}}dragon",
                "{{setvar::sec_step::one}}castle",
                "Dragon lore activated.",
            ),
            substituteCalls,
        )
    }
}
