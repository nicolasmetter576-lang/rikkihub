package me.rerere.highlight.core

import java.util.regex.Pattern
import me.rerere.highlight.HighlightToken
import me.rerere.highlight.languages.builtinLanguages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies that region-based end matching and per-scan reusable [MultiRegex] matchers preserve
 * exact token-for-token equivalence while scaling linearly on large code blocks.
 */
class HighlightEnginePerformanceAndEquivalenceTest {

    @Test
    fun `region-based end matching preserves start-anchoring and opaque bounds semantics`() {
        // Multiline `^` end match on a subsequent line.
        val multilineCaret = language("caret-multiline") {
            contains = listOf(
                mode {
                    scope = "string"
                    begin = "foo"
                    end = """^end"""
                },
            )
        }
        assertEquals("string:foo\nend| rest", highlight("foo\nend rest", multilineCaret).describe())

        // Mid-line end match reached via endsWithParent fallthrough: `parent.endRe` must evaluate
        // against `region(match.index, code.length)` with anchoringBounds=true and
        // transparentBounds=false, matching `code.substring(match.index)` identically.
        fun parentFallthroughLanguage(parentEnd: String) = language("fallthrough") {
            contains = listOf(
                mode {
                    scope = "outer"
                    begin = "foo"
                    end = parentEnd
                    contains = listOf(
                        mode {
                            scope = "inner"
                            begin = "a"
                            end = "end"
                            endsWithParent = true
                            onEnd = { _, response -> response.ignoreMatch() }
                        },
                    )
                },
            )
        }

        // At match.index = 5 ("end tail" preceded by 'a'), all four patterns match `substring(5)`:
        assertEquals("outer:foo|inner:aaend| tail", highlight("fooaaend tail", parentFallthroughLanguage("""\Aend""")).describe())
        assertEquals("outer:foo|inner:aaend| tail", highlight("fooaaend tail", parentFallthroughLanguage("""^end""")).describe())
        assertEquals("outer:foo|inner:aaend| tail", highlight("fooaaend tail", parentFallthroughLanguage("""\bend""")).describe())
        assertEquals("outer:foo|inner:aaend| tail", highlight("fooaaend tail", parentFallthroughLanguage("""(?<!a)end""")).describe())
    }

    @Test
    fun `endSameAsBegin, endsWithParent, and multi-group endScopes stay exact`() {
        val delimiterLang = language("delim") {
            contains = listOf(
                mode {
                    scope = "string"
                    begin = """<<<(\w+)\n"""
                    end = """(\w+)"""
                }.endSameAsBegin(),
            )
        }
        val heredoc = "<<<EOF\nNOT_EOF\nEOF tail"
        assertEquals("string:<<<EOF\nNOT_EOF\nEOF| tail", highlight(heredoc, delimiterLang).describe())

        val multiEndScopeLang = language("multi-end") {
            contains = listOf(
                mode {
                    begin = "\\["
                    endList = listOf("""(\w+)""", """:""", """(\d+)""")
                    endScopes = mapOf(1 to "attr", 3 to "number")
                },
            )
        }
        assertEquals(
            "[body |attr:k|:|number:42| tail",
            highlight("[body k:42 tail", multiEndScopeLang).describe(),
        )

        val endsWithParentLang = language("ends-with-parent") {
            contains = listOf(
                mode {
                    scope = "outer"
                    begin = "\\["
                    end = "\\]"
                    contains = listOf(
                        mode {
                            scope = "inner"
                            begin = "inner:"
                            end = """(\]|END)"""
                            endsWithParent = true
                            onEnd = { match, response ->
                                if (match[1] == "]") response.ignoreMatch()
                            }
                        },
                    )
                },
            )
        }
        assertEquals(
            "outer:[|inner:inner:body ]| tail",
            highlight("[inner:body ] tail", endsWithParentLang).describe(),
        )
    }

    @Test
    fun `ResumableMultiRegex with ScanMatcherCache matches uncached results across rules and resumes`() {
        val modeA = mode { label = "a" }
        val modeB = mode { label = "b" }
        val modeC = mode { label = "c" }
        val resumable = ResumableMultiRegex(caseInsensitive = false, unicodeRegex = false).apply {
            addRule("""(foo)-(\d+)""", RuleInfo(modeA, MatchType.BEGIN))
            addRule("""foo-(\w+)""", RuleInfo(modeB, MatchType.BEGIN))
            addRule("""bar""", RuleInfo(modeC, MatchType.BEGIN))
            addRule("""END""", RuleInfo(null, MatchType.END))
        }

        val input = "xx foo-123 yy foo-abc zz bar END"
        val cache = ScanMatcherCache(input)

        val pattern = Pattern.compile("foo")
        val m1 = cache.matcherFor(pattern, input)
        val m2 = cache.matcherFor(pattern, input)
        val mOther = cache.matcherFor(pattern, String(input.toCharArray()))
        assertSame(m1, m2)
        assertNotSame(m1, mOther)

        val uncachedCursor = ScanCursor()
        val cachedCursor = ScanCursor()
        // Includes same-position resume (pos=3 twice: once matching rule 1 at pos=3, then falling
        // through via fullMatcher at pos+1=4 to match "foo-abc" at index 14).
        val steps = listOf(
            0 to true,
            3 to false,
            3 to false,
            14 to true,
            25 to true,
            29 to true,
        )
        for ((pos, resetAll) in steps) {
            uncachedCursor.lastIndex = pos
            cachedCursor.lastIndex = pos
            if (resetAll) {
                uncachedCursor.considerAll()
                cachedCursor.considerAll()
            }
            val expected = resumable.exec(input, uncachedCursor, matcherCache = null)
            val actual = resumable.exec(input, cachedCursor, matcherCache = cache)
            assertNotNull(expected)
            assertNotNull(actual)
            assertEquals(expected!!.index, actual!!.index)
            assertEquals(expected.value, actual.value)
            assertEquals(expected.type, actual.type)
            assertEquals(expected.rule, actual.rule)
            assertEquals(expected.position, actual.position)
            assertEquals(expected.groupCount, actual.groupCount)
            for (g in 0..expected.groupCount) {
                assertEquals(expected[g], actual[g])
            }
            assertNull(actual[actual.groupCount + 1])
            assertEquals(uncachedCursor.regexIndex, cachedCursor.regexIndex)
        }
    }

    @Test
    fun `large multi-thousand-line code blocks stay lossless, linear in tokens, and fast`() {
        val engine = HighlightEngine(builtinLanguages())

        val kotlinUnit = """
            // comment line with "quoted" and 12345
            fun compute(items: List<Int>, label: String): String {
                val sum = items.fold(0) { acc, x -> acc + x * 2 }
                /* block comment */
                return "${'$'}label=${'$'}{sum + 1}"
            }
        """.trimIndent() + "\n"

        val unitTokens = engine.highlight(kotlinUnit, "kotlin")!!
        val unitStyledCount = unitTokens.count { it is HighlightToken.Styled }
        assertTrue(unitStyledCount > 10)

        val smallCount = 40
        val largeCount = 400
        val smallCode = buildString(kotlinUnit.length * smallCount) { repeat(smallCount) { append(kotlinUnit) } }
        val largeCode = buildString(kotlinUnit.length * largeCount) { repeat(largeCount) { append(kotlinUnit) } }

        // Warm up compilation & JIT on the small block.
        val smallTokens = engine.highlight(smallCode, "kotlin")!!
        assertEquals(smallCode, smallTokens.joinToString(separator = "") { it.content })
        assertEquals(unitStyledCount * smallCount, smallTokens.count { it is HighlightToken.Styled })

        val startNanos = System.nanoTime()
        val largeTokens = engine.highlight(largeCode, "kotlin")!!
        val elapsedMs = (System.nanoTime() - startNanos) / 1_000_000L

        assertEquals(largeCode, largeTokens.joinToString(separator = "") { it.content })
        assertEquals(unitStyledCount * largeCount, largeTokens.count { it is HighlightToken.Styled })
        assertEquals(
            smallTokens.filterIsInstance<HighlightToken.Styled>().take(unitStyledCount),
            largeTokens.filterIsInstance<HighlightToken.Styled>().take(unitStyledCount),
        )
        assertTrue("Large Kotlin highlight took too long: ${elapsedMs}ms", elapsedMs < 5_000L)

        // Also exercise JS with many strings/comments/template literals (heavy doEndMatch traffic).
        val jsUnit = """
            const msg = `hello ${'$'}{name} world`; // inline comment
            function run(x) { return x > 0 ? "positive" : 'non-positive'; }
        """.trimIndent() + "\n"
        val largeJs = buildString(jsUnit.length * 300) { repeat(300) { append(jsUnit) } }
        val jsStartNanos = System.nanoTime()
        val jsTokens = engine.highlight(largeJs, "javascript")!!
        val jsElapsedMs = (System.nanoTime() - jsStartNanos) / 1_000_000L
        assertEquals(largeJs, jsTokens.joinToString(separator = "") { it.content })
        assertTrue("Large JS highlight took too long: ${jsElapsedMs}ms", jsElapsedMs < 5_000L)
    }

    private fun language(vararg aliases: String, root: Mode.() -> Unit) = Language(
        name = aliases.first(),
        aliases = aliases.toSet(),
        root = mode(root),
    )

    private fun highlight(code: String, language: Language): List<HighlightToken> {
        highlightDebugMode = true
        try {
            return HighlightEngine(listOf(language)).highlight(code, language.name).orEmpty()
        } finally {
            highlightDebugMode = false
        }
    }

    private fun List<HighlightToken>.describe(): String = joinToString(separator = "|") { token ->
        when (token) {
            is HighlightToken.Plain -> token.content
            is HighlightToken.Styled -> "${token.type}:${token.content}"
        }
    }
}
