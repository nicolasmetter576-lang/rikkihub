package me.rerere.common.prompt

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.util.Locale

enum class PromptIssueKind {
    /** 注册表里没有这个键。 */
    UNKNOWN_KEY,
    NOT_TEXT,
    ENTRY_TOO_LARGE,

    /** 没有满足这个键要求的机器可解析格式。 */
    FORMAT_MISSING,
    UNKNOWN_PLACEHOLDER,
    MISSING_REQUIRED_VAR,
    HARDCODED_TOOL_NAME,
}

data class PromptIssue(val kind: PromptIssueKind, val key: String, val detail: String = "")

/** [dropped] 的条目没有进入模板（回落到 base）；[warnings] 的条目照常导入，只是提醒。 */
class ImportReport(val dropped: List<PromptIssue>, val warnings: List<PromptIssue>)

enum class PromptRejection { TOO_LARGE, NOT_JSON, WRONG_FORMAT, NEWER_VERSION, BAD_ID, RESERVED_ID, BAD_BASE, BAD_NAME, BAD_LOCALE }

sealed interface PromptParseResult {
    class Ok(val template: PromptTemplate, val report: ImportReport) : PromptParseResult
    class Rejected(val reason: PromptRejection) : PromptParseResult
}

object PromptTemplateCodec {
    const val FORMAT = "rikkihub-prompt-template"
    const val VERSION = 1
    const val MAX_TEMPLATE_BYTES = 256 * 1024
    const val MAX_ENTRY_BYTES = 64 * 1024
    const val MAX_TEMPLATES = 8
    const val MAX_TOTAL_BYTES = 1024 * 1024

    /** 导入文件本身的上限：缩进和转义让同一套模板的 JSON 比内容大，读入前按它限流。 */
    const val MAX_IMPORT_BYTES = 2 * MAX_TEMPLATE_BYTES
    private const val MAX_NAME_CHARS = 80

    private val ID_PATTERN = Regex("^[a-z0-9][a-z0-9_-]{0,47}$")
    private val PLACEHOLDER = Regex("""(?<!\\)\{\{([^{}]+?)\}\}""")
    private val parser = Json { ignoreUnknownKeys = true }
    private val writer = Json { prettyPrint = true; prettyPrintIndent = "  " }

    fun isValidId(id: String): Boolean = ID_PATTERN.matches(id)

    fun sizeOf(template: PromptTemplate): Int =
        template.id.utf8Size() + template.name.utf8Size() + template.base.utf8Size() + template.locale.orEmpty().utf8Size() +
            template.entries.entries.sumOf { it.key.utf8Size() + it.value.utf8Size() }

    /** 写入边界的严格校验（普通编辑）：有问题返回原因，没问题返回 null。 */
    fun check(templates: List<PromptTemplate>, data: PromptRegistryData): String? {
        if (templates.size > MAX_TEMPLATES) return "at most $MAX_TEMPLATES custom prompt templates"
        if (templates.sumOf(::sizeOf) > MAX_TOTAL_BYTES) return "custom prompt templates exceed $MAX_TOTAL_BYTES bytes in total"
        val seen = HashSet<String>()
        for (template in templates) {
            if (!isValidId(template.id)) return "invalid prompt template id '${template.id}'"
            if (template.id in data.builtins) return "prompt template id '${template.id}' is reserved"
            if (!seen.add(template.id)) return "duplicate prompt template id '${template.id}'"
            if (template.base !in data.builtins) return "prompt template base '${template.base}' is not built in"
            if (!hasValidNameAndLocale(template)) return "prompt template '${template.id}' has an invalid name or locale"
            if (sizeOf(template) > MAX_TEMPLATE_BYTES) return "prompt template '${template.id}' is too large"
            if (template.entries.values.any { it.utf8Size() > MAX_ENTRY_BYTES }) return "prompt template '${template.id}' has an oversized entry"
        }
        return null
    }

    /** 读取边界的宽松净化（冷恢复、旧数据）：丢掉不合法的模板，不抛异常。 */
    fun sanitize(templates: List<PromptTemplate>, data: PromptRegistryData): List<PromptTemplate> {
        val seen = HashSet<String>()
        val kept = ArrayList<PromptTemplate>()
        var total = 0L
        for (template in templates) {
            if (kept.size >= MAX_TEMPLATES) break
            val size = sizeOf(template)
            val valid = isValidId(template.id) && template.id !in data.builtins && template.base in data.builtins &&
                hasValidNameAndLocale(template) &&
                size <= MAX_TEMPLATE_BYTES && total + size <= MAX_TOTAL_BYTES &&
                template.entries.values.none { it.utf8Size() > MAX_ENTRY_BYTES }
            if (valid && seen.add(template.id)) {
                kept += template
                total += size
            }
        }
        return kept
    }

    /**
     * 解析并校验导入的 JSON。[knownToolNames] 是应当用 `{{tool:..}}` 引用的工具名，
     * 文字里写死它们只给警告。
     */
    fun parse(text: String, data: PromptRegistryData, knownToolNames: Set<String> = emptySet()): PromptParseResult {
        if (text.utf8Size() > MAX_IMPORT_BYTES) return PromptParseResult.Rejected(PromptRejection.TOO_LARGE)
        val root = runCatching { parser.parseToJsonElement(text).jsonObject }.getOrNull()
            ?: return PromptParseResult.Rejected(PromptRejection.NOT_JSON)
        if (root.string("format") != FORMAT) return PromptParseResult.Rejected(PromptRejection.WRONG_FORMAT)
        val version = (root["version"] as? JsonPrimitive)?.intOrNull ?: return PromptParseResult.Rejected(PromptRejection.WRONG_FORMAT)
        if (version > VERSION) return PromptParseResult.Rejected(PromptRejection.NEWER_VERSION)

        val id = root.string("id").orEmpty()
        if (!isValidId(id)) return PromptParseResult.Rejected(PromptRejection.BAD_ID)
        if (id in data.builtins) return PromptParseResult.Rejected(PromptRejection.RESERVED_ID)
        val name = root.string("name").orEmpty().trim()
        if (name.isEmpty() || name.length > MAX_NAME_CHARS) return PromptParseResult.Rejected(PromptRejection.BAD_NAME)
        // 写错类型的字段按错误处理，不静默当成缺省
        val base = if ("base" in root) root.string("base") else PromptRegistry.ORIGINAL_EN
        if (base == null || base !in data.builtins) return PromptParseResult.Rejected(PromptRejection.BAD_BASE)
        val localeElement = root["locale"]
        val locale = root.string("locale")
        if (localeElement != null && localeElement != JsonNull && (locale == null || !isValidLocale(locale))) {
            return PromptParseResult.Rejected(PromptRejection.BAD_LOCALE)
        }
        if ("entries" in root && root["entries"] !is JsonObject) return PromptParseResult.Rejected(PromptRejection.WRONG_FORMAT)

        val dropped = ArrayList<PromptIssue>()
        val warnings = ArrayList<PromptIssue>()
        val entries = LinkedHashMap<String, String>()
        val rawEntries = (root["entries"] as? JsonObject) ?: JsonObject(emptyMap())
        for ((key, value) in rawEntries) {
            val meta = data.keys[key]
            val entry = (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            when {
                meta == null -> dropped += PromptIssue(PromptIssueKind.UNKNOWN_KEY, key)
                entry == null -> dropped += PromptIssue(PromptIssueKind.NOT_TEXT, key)
                entry.utf8Size() > MAX_ENTRY_BYTES -> dropped += PromptIssue(PromptIssueKind.ENTRY_TOO_LARGE, key)
                meta.format != null && !Regex(meta.format, RegexOption.DOT_MATCHES_ALL).containsMatchIn(entry) ->
                    dropped += PromptIssue(PromptIssueKind.FORMAT_MISSING, key, meta.format)
                else -> {
                    entries[key] = entry
                    warnings += lint(meta, entry, knownToolNames)
                }
            }
        }
        val template = PromptTemplate(id = id, name = name, base = base, locale = locale, entries = entries)
        if (sizeOf(template) > MAX_TEMPLATE_BYTES) return PromptParseResult.Rejected(PromptRejection.TOO_LARGE)
        return PromptParseResult.Ok(template, ImportReport(dropped, warnings))
    }

    /**
     * 导出为 JSON。[full] 为假时只含与 base 不同的条目（升级后没改过的条目会自动跟进新文案）；
     * 为真时含全部键，仅供手写参考。
     */
    fun export(template: PromptTemplate, data: PromptRegistryData, full: Boolean): String {
        val effective = data.chainOf(template)
        val baseChain = data.builtins[template.base]?.let(data::chainOf) ?: data.chainOf(data.builtins.getValue(PromptRegistry.ORIGINAL_EN))
        fun lookup(chain: List<Map<String, String>>, key: String) = chain.firstNotNullOfOrNull { it[key] }
        val ordered = data.keys.keys + template.entries.keys.filter { it !in data.keys }
        val entries = buildJsonObject {
            for (key in ordered) {
                val text = lookup(effective, key) ?: continue
                if (full || text != lookup(baseChain, key)) put(key, text)
            }
        }
        val root = buildJsonObject {
            put("format", FORMAT)
            put("version", VERSION)
            put("id", template.id)
            put("name", template.name)
            put("base", template.base)
            template.locale?.let { put("locale", it) }
            put("entries", entries)
        }
        return writer.encodeToString(JsonObject.serializer(), root)
    }

    /** 和底版文字不一样的条目数（导入预览用）。 */
    fun changedFromBase(template: PromptTemplate, data: PromptRegistryData): Int {
        val baseChain = data.chainOf(data.builtins.getValue(template.base))
        return template.entries.count { (key, value) -> baseChain.firstNotNullOfOrNull { it[key] } != value }
    }

    private val SUSPICIOUS = Regex("https?://|\\b(curl|wget|rm -rf)\\b", RegexOption.IGNORE_CASE)

    /** 带链接或命令样内容的条目，导入预览里要单独列出：这些文字会进到工具说明和系统提示里。 */
    fun suspiciousKeys(template: PromptTemplate): List<String> =
        template.entries.filterValues { SUSPICIOUS.containsMatchIn(it) }.keys.toList()

    /** 这条文字是否满足键要求的机器可解析格式（没有要求就算满足）。 */
    fun formatOk(meta: PromptKeyMeta, text: String): Boolean =
        meta.format == null || Regex(meta.format, RegexOption.DOT_MATCHES_ALL).containsMatchIn(text)

    /** 未知占位符、缺必需占位符、写死的工具名只提醒，不丢弃。 */
    fun lint(meta: PromptKeyMeta, text: String, knownToolNames: Set<String>): List<PromptIssue> {
        val issues = ArrayList<PromptIssue>()
        val used = PLACEHOLDER.findAll(text).map { it.groupValues[1] }.toSet()
        used.filter { it != "user" && !it.startsWith("tool:") && it !in meta.vars }
            .forEach { issues += PromptIssue(PromptIssueKind.UNKNOWN_PLACEHOLDER, meta.key, it) }
        meta.requiredVars.filter { it !in used }
            .forEach { issues += PromptIssue(PromptIssueKind.MISSING_REQUIRED_VAR, meta.key, it) }
        val withoutToolRefs = PLACEHOLDER.replace(text, "")
        knownToolNames.filter { Regex("(?<![A-Za-z0-9_])${Regex.escape(it)}(?![A-Za-z0-9_])").containsMatchIn(withoutToolRefs) }
            .forEach { issues += PromptIssue(PromptIssueKind.HARDCODED_TOOL_NAME, meta.key, it) }
        return issues
    }

    private fun isValidLocale(tag: String): Boolean = Locale.forLanguageTag(tag).language.isNotEmpty()

    private fun hasValidNameAndLocale(template: PromptTemplate): Boolean =
        template.name.isNotBlank() && template.name.length <= MAX_NAME_CHARS &&
            (template.locale == null || isValidLocale(template.locale))

    private fun JsonObject.string(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun String.utf8Size(): Int = toByteArray(Charsets.UTF_8).size
}
