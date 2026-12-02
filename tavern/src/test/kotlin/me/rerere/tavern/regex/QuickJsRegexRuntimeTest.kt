package me.rerere.tavern.regex

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.tavern.core.JsRegexSpec
import me.rerere.tavern.core.JsRegexSyntaxException
import me.rerere.tavern.core.JsRegexTimeoutException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class QuickJsRegexRuntimeTest {
    private val runtime = QuickJsRegexRuntime()

    @After fun tearDown() = runtime.close()

    private fun res(name: String) = javaClass.getResource("/regex/$name")!!.readText()

    @Test fun matchAllReportsIndexGroupsAndNamedGroups() = runBlocking {
        val re = runtime.compile("(?<k>\\w+)@(\\w+)(x)?", "g")
        val ms = re.matchAll("bob@host and amy@home")
        assertEquals(2, ms.size)
        assertEquals(0, ms[0].index)
        assertEquals("bob@host", ms[0].text)
        assertEquals(listOf("bob", "host", null), ms[0].groups)
        assertEquals(mapOf<String, String?>("k" to "bob"), ms[0].named)
        assertEquals(13, ms[1].index)
    }

    @Test fun nonGlobalReturnsAtMostOneMatch() = runBlocking {
        assertEquals(1, runtime.compile("a", "").matchAll("aaa").size)
        assertTrue(runtime.compile("z", "").matchAll("aaa").isEmpty())
    }

    @Test fun testIgnoresLastIndexState() = runBlocking {
        val re = runtime.compile("a", "g")
        assertTrue(re.test("a"))
        assertTrue(re.test("a")) // 带 g 的 RegExp.test 在 JS 里会有 lastIndex 状态，这里每次从头
    }

    @Test fun syntaxErrorsAreReported() = runBlocking {
        try {
            runtime.compile("(", "")
            fail("expected JsRegexSyntaxException")
        } catch (_: JsRegexSyntaxException) {
        }
        try {
            runtime.compile("a", "zz")
            fail("expected JsRegexSyntaxException")
        } catch (_: JsRegexSyntaxException) {
        }
    }

    @Test fun runawayBacktrackingTimesOut() = runBlocking {
        val fast = QuickJsRegexRuntime(evalTimeoutMillis = 300)
        try {
            val re = fast.compile("^(a+)+$", "")
            try {
                re.test("a".repeat(40) + "b")
                fail("expected timeout")
            } catch (_: JsRegexTimeoutException) {
            }
            // 超时之后运行时还能继续用
            assertTrue(fast.compile("a", "").test("a"))
        } finally {
            fast.close()
        }
    }

    @Test fun compileCacheEvictsAndRecompilesTransparently() = runBlocking {
        val small = QuickJsRegexRuntime(cacheSize = 2)
        try {
            val a = small.compile("a", "")
            repeat(5) { small.compile("x$it", "") }
            assertTrue(a.test("a"))
        } finally {
            small.close()
        }
    }

    /**
     * 55 条常见写法（覆盖 Java/ICU 直译会出问题的情形），与 V8（node 22）比对“是否接受该写法”。
     * 替换结果的逐条一致（55/55）在选型时另行验证过。
     */
    @Test fun catalogueMatchesV8() = runBlocking {
        val cases = Json.parseToJsonElement(res("cases.json")).jsonArray
        val expected = Json.parseToJsonElement(res("node.out.json")).jsonObject
        val long = "a".repeat(200_000)
        val long2 = "<a>" + "z".repeat(300_000) + "</a>"
        val engine = QuickJsRegexRuntime()
        val failures = mutableListOf<String>()
        try {
            for (c in cases) {
                val o = c.jsonObject
                val id = o["id"]!!.jsonPrimitive.content
                val input = when (val raw = o["in"]!!.jsonPrimitive.content) { "@LONG@" -> long; "@LONG2@" -> long2; else -> raw }
                val exp = expected[id]!!.jsonObject
                val expOk = exp["ok"]!!.jsonPrimitive.boolean
                val got: Result<String> = runCatching {
                    val re = engine.compile(o["pat"]!!.jsonPrimitive.content, o["flags"]!!.jsonPrimitive.content)
                    re.matchAll(input).joinToString("|") { "${it.index}:${it.text.take(40)}" }
                }
                if (expOk != got.isSuccess) failures += "$id: V8 ok=$expOk, ours ok=${got.isSuccess} ${got.exceptionOrNull()?.message ?: ""}"
            }
        } finally {
            engine.close()
        }
        assertTrue(failures.joinToString("\n"), failures.isEmpty())
    }

    @Test fun matchAllBatchHandlesLargeRuleSetsSmallCacheAndEmptyInput() = runBlocking {
        assertTrue(runtime.matchAllBatch(emptyList(), "abc").isEmpty())

        // Empty text must NOT be short-circuited: /^$/ matches empty input at index 0.
        val emptyMatches = runtime.matchAllBatch(listOf(JsRegexSpec("^$", "g"), JsRegexSpec("a", "g")), "")
        assertEquals(2, emptyMatches.size)
        assertEquals(1, emptyMatches[0].size)
        assertEquals(0, emptyMatches[0][0].index)
        assertEquals("", emptyMatches[0][0].text)
        assertTrue(emptyMatches[1].isEmpty())

        // > 300 rules across two consecutive passes + duplicate (source, flags) sharing one compiled ID.
        val specs = buildList {
            for (i in 0 until 340) {
                add(JsRegexSpec("token_$i=(\\d+)", "g"))
            }
            add(JsRegexSpec("(?<tag>hit)_(\\w+)", "g"))
            add(JsRegexSpec("(?<tag>hit)_(\\w+)", "g"))
        }
        val sample = "prefix token_0=12 middle hit_alpha token_339=987 hit_beta suffix"
        repeat(2) {
            val res = runtime.matchAllBatch(specs, sample)
            assertEquals(specs.size, res.size)
            assertEquals("12", res[0].single().groups.single())
            assertEquals("987", res[339].single().groups.single())
            assertTrue(res[150].isEmpty())
            assertEquals(res[340], res[341])
            assertEquals(listOf(listOf("hit", "alpha"), listOf("hit", "beta")), res[340].map { it.groups })
            assertEquals(listOf("hit", "hit"), res[340].map { it.named["tag"] })
            assertEquals(0, runtime.boundTextLengthForTest())
        }

        // Small cacheSize = 2 with 10 distinct specs must chunk by <= cacheSize without evicting live IDs.
        val tiny = QuickJsRegexRuntime(cacheSize = 2)
        try {
            val tinySpecs = (0 until 10).map { JsRegexSpec("w$it", "g") }
            val tinyRes = tiny.matchAllBatch(tinySpecs, "w0 w3 w9 w0")
            assertEquals(2, tinyRes[0].size)
            assertEquals(1, tinyRes[3].size)
            assertEquals(1, tinyRes[9].size)
            assertTrue(tinyRes[5].isEmpty())
            assertEquals(0, tiny.boundTextLengthForTest())
        } finally {
            tiny.close()
        }
    }

    @Test fun matchAllBatchIsolatesSyntaxErrorsAndTimeoutsAndClearsBoundText() = runBlocking {
        val fast = QuickJsRegexRuntime(evalTimeoutMillis = 250)
        try {
            val specs = listOf(
                JsRegexSpec("start_(\\d+)", "g"),
                JsRegexSpec("(", "g"),
                JsRegexSpec("^(a+)+$", ""),
                JsRegexSpec("end_(\\w+)", "g"),
            )
            val input = "a".repeat(40) + "b start_42 end_ok"
            val batch = fast.matchAllBatch(specs, input)
            assertEquals(4, batch.size)
            assertEquals(listOf("42"), batch[0].single().groups)
            assertTrue(batch[1].isEmpty())
            assertTrue(batch[2].isEmpty())
            assertEquals(listOf("ok"), batch[3].single().groups)
            assertEquals(0, fast.boundTextLengthForTest())
        } finally {
            fast.close()
        }
    }
}
