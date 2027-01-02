package me.rerere.common.prompt

import java.security.MessageDigest
import java.util.Locale

/**
 * 一次生成用的提示词解析器：持有回落链、用户称呼和工具名解析，不可变。
 *
 * [text] 单遍从左到右扫描，替换进去的内容不会再被扫描，所以路径、文件内容、昵称等数据里
 * 即使含有 `{{user}}` 也不会被二次展开。
 *  - `\{{` 输出字面 `{{`（只在 [PromptRender.SHELL] 下处理）
 *  - `{{user}}` 填用户称呼（只在 SHELL 下处理）
 *  - `{{tool:<id>}}` 填该工具在当前渲染面的最终名字，没有名字就用 id
 *  - `{{名字}}` 在传入的数据里就填入
 *  - 其余原样保留
 */
class PromptTexts private constructor(
    val templateId: String,
    val locale: Locale?,
    private val chain: List<Map<String, String>>,
    private val meta: Map<String, PromptKeyMeta>,
    private val matchers: List<MessageMatcher>,
    private val userName: String,
    private val toolName: (String) -> String?,
    private val contentHash: String,
) {
    fun raw(key: String): String? {
        for (entries in chain) entries[key]?.let { return it }
        return null
    }

    fun hasCustomEntry(key: String): Boolean = contentHash != "builtin" && key in chain.first()

    fun has(key: String): Boolean = raw(key) != null

    /** 出厂的原版·英（没有用户改动）：翻译层对它什么都不做，输出与历史版本逐字节一致。 */
    val isShippedDefault: Boolean get() = templateId == PromptRegistry.ORIGINAL_EN && contentHash == "builtin"

    /** 找不到键时返回键名，不抛异常，避免一个坏模板打断生成。 */
    fun text(key: String, vars: Map<String, String> = emptyMap()): String {
        val raw = raw(key) ?: return key
        val shell = (meta[key]?.render ?: PromptRender.SHELL) == PromptRender.SHELL
        return expand(raw, shell, vars)
    }

    fun text(key: String, vararg vars: Pair<String, String>): String = text(key, vars.toMap())

    /**
     * 内置工具的报错和回传在代码里是英文原文。这里按原版·英的文字找到它对应的键，换成当前模板的文字；
     * 找不到、或当前就是原版·英，返回 null，调用方保持原样。[ambient] 见下；[onlyKey] 只认这一个键，
     * 用在大部分内容是数据、只有某一句是应用写的位置。
     */
    fun translate(message: String, ambient: Map<String, String> = emptyMap(), onlyKey: String? = null): String? {
        if (isShippedDefault) return null
        for (matcher in matchers) {
            if (onlyKey != null && matcher.key != onlyKey) continue
            val found = matcher.regex.matchEntire(message) ?: continue
            // [ambient] 是英文报错里没有、但译文可能要用的数据（例如这次调用的 path 参数）；报错里捕获到的优先
            val vars = HashMap<String, String>(ambient)
            val captured = HashSet<String>()
            matcher.vars.forEachIndexed { i, name -> if (captured.add(name)) vars[name] = found.groupValues[i + 1] }
            return text(matcher.key, vars)
        }
        return null
    }

    /** 为另一个渲染面（子代理、记忆整理、改名后的请求）派生，工具名由 [names] 决定。 */
    fun withToolNames(names: (String) -> String?): PromptTexts =
        PromptTexts(templateId, locale, chain, meta, matchers, userName, names, contentHash)

    /**
     * 本次请求用到的模板的指纹，给缓存保活比较。昵称只在文字里真的用到 `{{user}}` 时才计入，
     * 所以默认模板下改昵称不会停保活。
     */
    val fingerprint: String by lazy {
        val user = if (chain.any { entries -> entries.values.any { "{{user}}" in it } }) userName else ""
        "$templateId|$contentHash|${locale?.toLanguageTag().orEmpty()}|$user"
    }

    private fun expand(raw: String, shell: Boolean, vars: Map<String, String>): String {
        val out = StringBuilder(raw.length + 16)
        var i = 0
        while (i < raw.length) {
            if (shell && raw.startsWith("\\{{", i)) {
                out.append("{{")
                i += 3
                continue
            }
            if (raw.startsWith("{{", i)) {
                val end = raw.indexOf("}}", i + 2)
                if (end > 0) {
                    val value = resolve(raw.substring(i + 2, end), shell, vars)
                    if (value != null) {
                        out.append(value)
                        i = end + 2
                        continue
                    }
                }
            }
            out.append(raw[i])
            i++
        }
        return out.toString()
    }

    private fun resolve(name: String, shell: Boolean, vars: Map<String, String>): String? {
        vars[name]?.let { return it }
        if (shell && name == "user") return userName
        if (name.startsWith("tool:")) {
            val id = name.substring(5)
            return toolName(id) ?: id
        }
        return null
    }

    companion object {
        /** 默认模板（原版·英）、称呼 `user`、工具名取 id；供没有设置上下文的调用方和测试使用。 */
        val ORIGINAL_EN: PromptTexts by lazy {
            of(PromptRegistry.data.builtins.getValue(PromptRegistry.ORIGINAL_EN), PromptRegistry.data, "user")
        }

        fun of(
            template: PromptTemplate,
            data: PromptRegistryData,
            userName: String,
            toolName: (String) -> String? = { it },
        ): PromptTexts {
            val custom = template.id !in data.builtins
            return PromptTexts(
                templateId = template.id,
                locale = data.localeOf(template)?.let(Locale::forLanguageTag)?.takeIf { it.language.isNotEmpty() },
                chain = data.chainOf(template),
                meta = data.keys,
                matchers = data.matchers,
                userName = userName,
                toolName = toolName,
                contentHash = if (custom) hashOf(template) else "builtin",
            )
        }

        private fun hashOf(template: PromptTemplate): String {
            val digest = MessageDigest.getInstance("SHA-256")
            digest.update(template.base.toByteArray())
            template.entries.toSortedMap().forEach { (key, value) ->
                digest.update(key.toByteArray())
                digest.update(0)
                digest.update(value.toByteArray())
                digest.update(0)
            }
            return digest.digest().joinToString("") { "%02x".format(it) }.take(16)
        }
    }
}
