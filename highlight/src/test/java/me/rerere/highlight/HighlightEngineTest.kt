package me.rerere.highlight

import java.util.concurrent.Callable
import java.util.concurrent.CancellationException
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import me.rerere.highlight.core.HighlightEngine
import me.rerere.highlight.core.Language
import me.rerere.highlight.core.NUMBER_MODE
import me.rerere.highlight.core.keywords
import me.rerere.highlight.core.mode
import me.rerere.highlight.languages.builtinLanguages
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class HighlightEngineTest {

    @Test
    fun `concurrent cold compilation and highlighting match single-threaded golden output`() {
        val workloads = listOf(
            "rust" to """
                fn main() {
                    let a = r#"inner "quote" and "#fake not ending"#;
                    let b = r##"nested "# still inside "##;
                    println!("{} {}", a, b);
                }
            """.trimIndent(),
            "php" to """
                <?php
                ${'$'}text = <<<EOF
                line with NOT_EOF and ${'$'}interpolated
                EOF;
                ${'$'}raw = <<<'NOW'
                literal text with EOF inside
                NOW;
            """.trimIndent(),
            "kotlin" to """
                suspend fun compute(items: List<Int>): Map<String, Int> =
                    items.filter { it > 0 }.associateBy({ "k_${'$'}it" }, { it * 2 })
            """.trimIndent(),
            "cpp" to """
                #include <vector>
                template <typename T>
                auto sum(const std::vector<T>& v) -> T {
                    /* multi-line
                       comment */
                    return v.empty() ? T{} : v.front();
                }
            """.trimIndent(),
            "html" to """
                <!DOCTYPE html>
                <html>
                <head><style>body { color: #333; margin: 0; }</style></head>
                <body><script>const x = () => 42;</script></body>
                </html>
            """.trimIndent(),
            "yaml" to """
                pipeline:
                  script: <% if enabled %><%= run_task() %><% end %>
                  retries: 3
            """.trimIndent(),
            "typescript" to """
                type Result<T> = { ok: true; value: T } | { ok: false; error: Error };
                export function wrap<T>(v: T): Result<T> { return { ok: true, value: v }; }
            """.trimIndent(),
            "java" to """
                public record Point(int x, int y) {
                    public int normSq() { return x * x + y * y; }
                }
            """.trimIndent(),
        )

        val baselineEngine = HighlightEngine(builtinLanguages())
        val expected = workloads.map { (lang, src) ->
            baselineEngine.highlight(src, lang) ?: error("Missing language $lang")
        }

        // Fresh uncompiled engine so all 8 threads race on both ModeCompiler and lock-free scan().
        val sharedEngine = HighlightEngine(builtinLanguages())
        val threadCount = 8
        val barrier = CyclicBarrier(threadCount)
        val pool = Executors.newFixedThreadPool(threadCount)
        try {
            val futures = (0 until threadCount).map { worker ->
                pool.submit(Callable {
                    barrier.await()
                    repeat(40) { round ->
                        val idx = (worker + round) % workloads.size
                        val (lang, src) = workloads[idx]
                        val actual = sharedEngine.highlight(src, lang)
                        assertEquals("Mismatch on $lang (worker=$worker, round=$round)", expected[idx], actual)
                    }
                })
            }
            futures.forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `checkCancelled rethrows CancellationException in main scan and sub-languages`() {
        val highlighter = CodeHighlighter()
        val longKotlin = buildString {
            repeat(120) { i ->
                append("val item").append(i).append(" = ").append(i).append(" + 1\n")
            }
        }
        val checks = AtomicInteger(0)
        try {
            highlighter.highlight(longKotlin, "kotlin") {
                if (checks.incrementAndGet() >= 2) {
                    throw CancellationException("cancelled mid-scan")
                }
            }
            fail("Expected CancellationException to propagate")
        } catch (expected: CancellationException) {
            assertEquals("cancelled mid-scan", expected.message)
        }
        assertTrue(checks.get() >= 2)

        // Verify subLanguageList (highlightAuto) also propagates CancellationException.
        val host = Language(
            name = "host",
            aliases = setOf("host"),
            root = mode {
                contains = listOf(
                    mode {
                        begin = "<%"
                        end = "%>"
                        subLanguageList = listOf("sub-a", "sub-b")
                        excludeBegin = true
                        excludeEnd = true
                    }
                )
            },
        )
        val subA = Language(name = "sub-a", aliases = setOf("sub-a"), root = mode { keywords = keywords("let") })
        val subB = Language(name = "sub-b", aliases = setOf("sub-b"), root = mode { contains = listOf(NUMBER_MODE) })
        val engine = HighlightEngine(listOf(host, subA, subB))

        var subChecks = 0
        try {
            engine.highlight("<% let x = 1 %>", "host") {
                subChecks++
                if (subChecks >= 3) {
                    throw CancellationException("cancelled in subLanguageList")
                }
            }
            fail("Expected CancellationException from subLanguageList")
        } catch (expected: CancellationException) {
            assertEquals("cancelled in subLanguageList", expected.message)
        }
    }
}
