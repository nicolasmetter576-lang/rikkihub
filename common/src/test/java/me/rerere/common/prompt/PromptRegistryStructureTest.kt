package me.rerere.common.prompt

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 读取真实的内置资源，检查四套模板与注册表的结构不变量。 */
class PromptRegistryStructureTest {
    private val data = PromptRegistry.data
    private val placeholder = Regex("""(?<!\\)\{\{([^{}]+?)\}\}""")

    @Test
    fun `the four built-in templates and the registry cover the same keys`() {
        assertEquals(PromptRegistry.BUILTIN_IDS.toSet(), data.builtins.keys)
        val problems = PromptRegistry.BUILTIN_IDS.flatMap { id ->
            val keys = data.builtins.getValue(id).entries.keys
            (data.keys.keys - keys).map { "$id is missing $it" } + (keys - data.keys.keys).map { "$id has unregistered $it" }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun `placeholders follow the registry rules in every built-in text`() {
        val problems = ArrayList<String>()
        for (id in PromptRegistry.BUILTIN_IDS) {
            for ((key, text) in data.builtins.getValue(id).entries) {
                val meta = data.keys[key] ?: continue
                val used = placeholder.findAll(text).map { it.groupValues[1] }.toSet()
                val unknown = used.filter { it !in meta.vars && it != "user" && !it.startsWith("tool:") }
                // 下游宏的条目允许出现酒馆宏，只检查数据占位符不越界
                if (meta.render == PromptRender.SHELL && unknown.isNotEmpty()) problems += "$id/$key unknown $unknown"
                val missing = meta.requiredVars.filter { it !in used }
                if (missing.isNotEmpty()) problems += "$id/$key lacks required $missing"
                if (meta.render == PromptRender.DOWNSTREAM && "\\{{" in text) problems += "$id/$key escapes in a downstream key"
                meta.format?.let {
                    if (!Regex(it, RegexOption.DOT_MATCHES_ALL).containsMatchIn(text)) problems += "$id/$key fails format $it"
                }
            }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }

    @Test
    fun `registry entries are well formed`() {
        val problems = data.keys.values.flatMap { meta ->
            buildList {
                if (!Regex("^[a-z0-9_]+(\\.[a-z0-9_]+)+$").matches(meta.key)) add("${meta.key} is not a dotted key")
                if (!meta.vars.containsAll(meta.requiredVars)) add("${meta.key} requires vars it does not declare")
                meta.format?.let { runCatching { Regex(it) }.onFailure { add("${meta.key} has a bad format regex") } }
            }
        }
        assertTrue(problems.joinToString("\n"), problems.isEmpty())
    }
}
