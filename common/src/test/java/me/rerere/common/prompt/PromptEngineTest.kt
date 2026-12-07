package me.rerere.common.prompt

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class PromptEngineTest {
    private val keys = listOf(
        PromptKeyMeta("result.denied", "t", vars = listOf("reason"), requiredVars = listOf("reason")),
        PromptKeyMeta("result.plain", "t"),
        PromptKeyMeta("tool.read.hint", "t", vars = listOf("path")),
        PromptKeyMeta("prompt.title", "t", format = "<rk-title>.*</rk-title>"),
        PromptKeyMeta("prompt.main", "t", render = PromptRender.DOWNSTREAM, vars = listOf("path")),
        PromptKeyMeta("fragment.clause", "t", vars = listOf("cwd")),
        PromptKeyMeta("result.write", "t", vars = listOf("written", "path"), match = true),
        PromptKeyMeta("result.generic", "t", vars = listOf("name"), match = true),
        PromptKeyMeta("result.path", "t", match = true),
        PromptKeyMeta("result.tiny", "t", vars = listOf("x"), match = true),
    ).associateBy { it.key }

    private fun builtin(id: String, locale: String? = null, vararg entries: Pair<String, String>) =
        PromptTemplate(id, id, locale = locale, entries = entries.toMap())

    private val data = PromptRegistryData(
        keys,
        listOf(
            builtin(
                PromptRegistry.ORIGINAL_EN, null,
                "result.denied" to "Denied. Reason: {{reason}}",
                "result.plain" to "Plain {{user}}",
                "tool.read.hint" to "Use {{tool:read_file}} on {{path}}",
                "prompt.title" to "End with <rk-title>t</rk-title>",
                "prompt.main" to "Hi {{user}} \\{{x}} {{path}}",
                "fragment.clause" to " Defaults to '{{cwd}}'.",
                "result.write" to "Incomplete write ({{written}} bytes): {{path}}",
                "result.generic" to "{{name}} is required",
                "result.path" to "path is required",
                "result.tiny" to "{{x}} ok",
            ),
            builtin(
                PromptRegistry.ROLEPLAY_ZH, "zh-CN",
                "result.denied" to "{{user}}拒绝了（理由：{{reason}}）",
                "result.write" to "写入不完整（{{written}} 字节）：{{path}}",
                "result.generic" to "漏写了 {{name}}",
                "result.path" to "我漏写 path 了",
                "result.tiny" to "{{x}} 好",
            ),
        ).associateBy { it.id },
    )

    private fun texts(template: PromptTemplate, user: String = "Mika", tools: (String) -> String? = { it }) =
        PromptTexts.of(template, data, user, tools)

    private val original get() = data.builtins.getValue(PromptRegistry.ORIGINAL_EN)

    // ---- rendering ----

    @Test
    fun `data placeholders are filled and other braces stay`() {
        val t = texts(original)
        assertEquals("Denied. Reason: busy {{other}}", t.text("result.denied", "reason" to "busy {{other}}"))
        assertEquals("Use read_file on {{x}}", t.text("tool.read.hint", "path" to "{{x}}"))
    }

    @Test
    fun `values are never scanned again`() {
        val t = texts(original)
        // 数据里的 {{user}} 与 {{tool:..}} 不会被二次展开
        assertEquals("Denied. Reason: {{user}} {{tool:read_file}}", t.text("result.denied", "reason" to "{{user}} {{tool:read_file}}"))
    }

    @Test
    fun `user and tool names resolve in shell keys`() {
        val t = texts(original, user = "Mika") { id -> if (id == "read_file") "fs_read" else null }
        assertEquals("Plain Mika", t.text("result.plain"))
        assertEquals("Use fs_read on a.txt", t.text("tool.read.hint", "path" to "a.txt"))
        // 没有名字就回落到 id
        assertEquals("Use read_file on a.txt", texts(original) { null }.text("tool.read.hint", "path" to "a.txt"))
    }

    @Test
    fun `downstream keys leave user macro and escapes to the next evaluator`() {
        val t = texts(original)
        assertEquals("Hi {{user}} \\{{x}} a.txt", t.text("prompt.main", "path" to "a.txt"))
    }

    @Test
    fun `escaped braces become literal in shell keys`() {
        val custom = PromptTemplate("mine", "mine", entries = mapOf("result.plain" to "a \\{{user}} b {{user}}"))
        assertEquals("a {{user}} b Mika", texts(custom).text("result.plain"))
    }

    @Test
    fun `unterminated or unknown placeholders stay literal`() {
        val custom = PromptTemplate("mine", "mine", entries = mapOf("result.plain" to "{{unknown}} {{ user }} {{user"))
        assertEquals("{{unknown}} {{ user }} {{user", texts(custom).text("result.plain"))
    }

    @Test
    fun `fragments carry their own spacing`() {
        val t = texts(original)
        assertEquals("Run it. Defaults to 'src'.", "Run it." + t.text("fragment.clause", "cwd" to "src"))
    }

    // ---- translating code-produced English ----

    @Test
    fun `translate replaces a known English message and fills the captured data`() {
        val roleplay = texts(data.builtins.getValue(PromptRegistry.ROLEPLAY_ZH))
        assertEquals("写入不完整（12 字节）：/a b/c.md", roleplay.translate("Incomplete write (12 bytes): /a b/c.md"))
        assertEquals("写入不完整（3\n4 字节）：x", roleplay.translate("Incomplete write (3\n4 bytes): x"))
    }

    @Test
    fun `the more specific message wins over the generic one`() {
        val roleplay = texts(data.builtins.getValue(PromptRegistry.ROLEPLAY_ZH))
        assertEquals("我漏写 path 了", roleplay.translate("path is required"))
        assertEquals("漏写了 query", roleplay.translate("query is required"))
    }

    @Test
    fun `translate leaves unknown, partial and too generic messages alone`() {
        val roleplay = texts(data.builtins.getValue(PromptRegistry.ROLEPLAY_ZH))
        assertNull(roleplay.translate("something else entirely"))
        assertNull(roleplay.translate("a ok"))
    }

    @Test
    fun `the shipped default never translates`() {
        assertNull(texts(original).translate("path is required"))
        // 自定义模板（哪怕基于 original-en）会翻译
        val custom = PromptTemplate("mine", "mine", entries = mapOf("result.path" to "mine says no"))
        assertEquals("mine says no", texts(custom).translate("path is required"))
    }

    // ---- fallback chain ----

    @Test
    fun `custom template falls back to base then original`() {
        val custom = PromptTemplate("mine", "mine", base = PromptRegistry.ROLEPLAY_ZH, entries = mapOf("result.plain" to "mine"))
        val t = texts(custom)
        assertEquals("mine", t.text("result.plain"))
        assertEquals("Mika拒绝了（理由：x）", t.text("result.denied", "reason" to "x"))
        assertEquals("Use read_file on p", t.text("tool.read.hint", "path" to "p"))
    }

    @Test
    fun `missing key returns the key`() {
        assertEquals("no.such.key", texts(original).text("no.such.key"))
    }

    @Test
    fun `locale is inherited from base unless the template sets one`() {
        val inherit = PromptTemplate("a", "a", base = PromptRegistry.ROLEPLAY_ZH)
        val own = PromptTemplate("b", "b", base = PromptRegistry.ROLEPLAY_ZH, locale = "en")
        assertEquals(Locale.forLanguageTag("zh-CN"), texts(inherit).locale)
        assertEquals(Locale.forLanguageTag("en"), texts(own).locale)
        assertNull(texts(original).locale)
    }

    @Test
    fun `fingerprint tracks content and only counts the nickname when it is used`() {
        val a = PromptTemplate("mine", "mine", entries = mapOf("result.plain" to "one"))
        val b = a.copy(entries = mapOf("result.plain" to "two"))
        assertTrue(texts(a).fingerprint != texts(b).fingerprint)
        // 这份测试数据的 original-en 里有 {{user}}，链上用到昵称，所以昵称变化算
        assertTrue(texts(a, "X").fingerprint != texts(a, "Y").fingerprint)

        val noUser = PromptRegistryData(
            keys,
            mapOf(PromptRegistry.ORIGINAL_EN to builtin(PromptRegistry.ORIGINAL_EN, null, "result.plain" to "Plain")),
        )
        val plain = PromptTemplate("mine", "mine", entries = mapOf("result.plain" to "one"))
        assertEquals(
            PromptTexts.of(plain, noUser, "X").fingerprint,
            PromptTexts.of(plain, noUser, "Y").fingerprint,
        )
    }

    // ---- codec ----

    private fun doc(builder: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) = Json.encodeToString(JsonObject.serializer(), buildJsonObject(builder))

    private fun valid(extra: Map<String, String> = emptyMap(), id: String = "mine") = doc {
        put("format", PromptTemplateCodec.FORMAT); put("version", 1); put("id", id); put("name", "Mine"); put("base", PromptRegistry.ROLEPLAY_ZH)
        put("entries", buildJsonObject { extra.forEach { (k, v) -> put(k, v) } })
    }

    private fun parse(text: String, tools: Set<String> = emptySet()) = PromptTemplateCodec.parse(text, data, tools)

    @Test
    fun `a valid template imports without issues`() {
        val ok = parse(valid(mapOf("result.denied" to "{{user}} said no: {{reason}}"))) as PromptParseResult.Ok
        assertEquals("mine", ok.template.id)
        assertEquals(PromptRegistry.ROLEPLAY_ZH, ok.template.base)
        assertTrue(ok.report.dropped.isEmpty() && ok.report.warnings.isEmpty())
    }

    @Test
    fun `rejections`() {
        fun reason(text: String) = (parse(text) as PromptParseResult.Rejected).reason
        assertEquals(PromptRejection.NOT_JSON, reason("nope"))
        assertEquals(PromptRejection.WRONG_FORMAT, reason(doc { put("format", "x"); put("version", 1) }))
        assertEquals(PromptRejection.NEWER_VERSION, reason(doc { put("format", PromptTemplateCodec.FORMAT); put("version", 2) }))
        assertEquals(PromptRejection.RESERVED_ID, reason(valid(id = PromptRegistry.ORIGINAL_EN)))
        assertEquals(PromptRejection.BAD_ID, reason(valid(id = "Bad Id")))
        assertEquals(PromptRejection.BAD_BASE, reason(doc {
            put("format", PromptTemplateCodec.FORMAT); put("version", 1); put("id", "x"); put("name", "n"); put("base", "custom")
        }))
        assertEquals(PromptRejection.TOO_LARGE, reason(valid(mapOf("result.plain" to "x".repeat(PromptTemplateCodec.MAX_IMPORT_BYTES)))))
        assertEquals(PromptRejection.BAD_LOCALE, reason(doc {
            put("format", PromptTemplateCodec.FORMAT); put("version", 1); put("id", "x"); put("name", "n"); put("locale", "!!")
        }))
    }

    @Test
    fun `fields of the wrong type are rejected rather than defaulted`() {
        fun raw(extra: String) = """{"format":"${PromptTemplateCodec.FORMAT}","version":1,"id":"x","name":"n"$extra}"""
        fun reason(text: String) = (parse(text) as PromptParseResult.Rejected).reason
        assertTrue(parse(raw("")) is PromptParseResult.Ok)
        assertTrue(parse(raw(""","locale":null""")) is PromptParseResult.Ok)
        assertEquals(PromptRejection.WRONG_FORMAT, reason("""{"format":"${PromptTemplateCodec.FORMAT}","version":[1],"id":"x","name":"n"}"""))
        assertEquals(PromptRejection.BAD_BASE, reason(raw(""","base":5""")))
        assertEquals(PromptRejection.BAD_LOCALE, reason(raw(""","locale":7""")))
        assertEquals(PromptRejection.WRONG_FORMAT, reason(raw(""","entries":["a"]""")))
    }

    @Test
    fun `a pretty printed export of a template near the size cap can be imported again`() {
        val value = "\n".repeat(20_000)
        val template = PromptTemplate("big", "Big", entries = mapOf("result.plain" to value, "result.denied" to "{{reason}} " + "x".repeat(60_000)))
        assertTrue(PromptTemplateCodec.sizeOf(template) <= PromptTemplateCodec.MAX_TEMPLATE_BYTES)
        val back = parse(PromptTemplateCodec.export(template, data, full = false))
        assertTrue(back.toString(), back is PromptParseResult.Ok)
    }

    @Test
    fun `sanitize and check also look at the name and the locale`() {
        val bad = listOf(PromptTemplate("a", " "), PromptTemplate("b", "x".repeat(81)), PromptTemplate("c", "c", locale = "!!"))
        assertTrue(PromptTemplateCodec.sanitize(bad, data).isEmpty())
        bad.forEach { assertNotNull(PromptTemplateCodec.check(listOf(it), data)) }
    }

    @Test
    fun `entries equal to the base do not count as changed`() {
        val key = "result.plain"
        val baseText = data.builtins.getValue(PromptRegistry.ORIGINAL_EN).entries[key]
        val template = PromptTemplate("x", "x", entries = buildMap {
            baseText?.let { put(key, it) }
            put("result.denied", "different")
        })
        assertEquals(1, PromptTemplateCodec.changedFromBase(template, data))
    }

    @Test
    fun `unknown keys and broken formats are dropped, lint issues only warn`() {
        val ok = parse(
            valid(
                mapOf(
                    "no.such.key" to "x",
                    "prompt.title" to "no tag here",
                    "result.denied" to "{{reason}} {{bogus}} read_file",
                    "result.plain" to "use {{tool:read_file}} and read_file",
                ),
            ),
            tools = setOf("read_file"),
        ) as PromptParseResult.Ok
        assertEquals(setOf("no.such.key" to PromptIssueKind.UNKNOWN_KEY, "prompt.title" to PromptIssueKind.FORMAT_MISSING), ok.report.dropped.map { it.key to it.kind }.toSet())
        assertFalse("prompt.title" in ok.template.entries)
        assertTrue("result.denied" in ok.template.entries)
        val kinds = ok.report.warnings.map { it.key to it.kind }.toSet()
        assertTrue(("result.denied" to PromptIssueKind.UNKNOWN_PLACEHOLDER) in kinds)
        assertTrue(("result.denied" to PromptIssueKind.HARDCODED_TOOL_NAME) in kinds)
        assertTrue(("result.plain" to PromptIssueKind.HARDCODED_TOOL_NAME) in kinds)
    }

    @Test
    fun `a missing required placeholder is a warning`() {
        val ok = parse(valid(mapOf("result.denied" to "no data here"))) as PromptParseResult.Ok
        assertEquals(listOf(PromptIssueKind.MISSING_REQUIRED_VAR), ok.report.warnings.map { it.kind })
    }

    @Test
    fun `export diff and full round trip`() {
        val template = PromptTemplate("mine", "Mine", base = PromptRegistry.ROLEPLAY_ZH, entries = mapOf(
            "result.denied" to "{{user}}拒绝了（理由：{{reason}}）", // 与 base 相同
            "result.plain" to "changed",
        ))
        val diff = Json.parseToJsonElement(PromptTemplateCodec.export(template, data, full = false)).jsonObject["entries"]!!.jsonObject
        assertEquals(setOf("result.plain"), diff.keys)
        val full = Json.parseToJsonElement(PromptTemplateCodec.export(template, data, full = true)).jsonObject["entries"]!!.jsonObject
        assertEquals(keys.keys, full.keys)
        assertEquals("changed", full["result.plain"]!!.jsonPrimitive.content)

        val back = parse(PromptTemplateCodec.export(template, data, full = false)) as PromptParseResult.Ok
        assertEquals(mapOf("result.plain" to "changed"), back.template.entries)
    }

    @Test
    fun `sanitize drops invalid templates and check explains why`() {
        val good = PromptTemplate("good", "g")
        val bad = listOf(
            good,
            good.copy(name = "dup"),
            PromptTemplate(PromptRegistry.ORIGINAL_EN, "reserved"),
            PromptTemplate("Bad Id", "x"),
            PromptTemplate("nobase", "x", base = "custom"),
            PromptTemplate("huge", "x", entries = mapOf("result.plain" to "x".repeat(PromptTemplateCodec.MAX_ENTRY_BYTES + 1))),
        )
        assertEquals(listOf("good"), PromptTemplateCodec.sanitize(bad, data).map { it.id })
        assertNotNull(PromptTemplateCodec.check(bad, data))
        assertNull(PromptTemplateCodec.check(listOf(good), data))
        val tooMany = (1..PromptTemplateCodec.MAX_TEMPLATES + 2).map { PromptTemplate("t$it", "t") }
        assertEquals(PromptTemplateCodec.MAX_TEMPLATES, PromptTemplateCodec.sanitize(tooMany, data).size)
        assertNotNull(PromptTemplateCodec.check(tooMany, data))
    }

    @Test
    fun `the lenient serializer skips elements it cannot decode`() {
        val json = Json { ignoreUnknownKeys = true }
        val text = JsonArray(
            listOf(
                buildJsonObject { put("id", "ok"); put("name", "Ok") },
                JsonPrimitive("garbage"),
                buildJsonObject { put("id", "no-name") },
                buildJsonObject { put("id", "ok2"); put("name", "Ok2"); put("entries", buildJsonObject { put("k", "v") }) },
            ),
        ).toString()
        val decoded = json.decodeFromString(PromptTemplateListSerializer, text)
        assertEquals(listOf("ok", "ok2"), decoded.map { it.id })
    }
}
