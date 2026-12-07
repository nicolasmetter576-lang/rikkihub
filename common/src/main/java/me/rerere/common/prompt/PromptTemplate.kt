@file:OptIn(ExperimentalSerializationApi::class)

package me.rerere.common.prompt

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.decodeFromStream

/** 这条文字之后还会不会被别的求值器处理，见 [PromptTexts]。 */
@Serializable
enum class PromptRender {
    /** 模板壳，一遍完整渲染（转义、`{{user}}`、`{{tool:..}}`、数据占位符）。 */
    @SerialName("shell") SHELL,

    /** 之后还要经过酒馆宏求值：只替换 `{{tool:..}}` 与数据占位符，转义和 `{{user}}` 原样留给下游。 */
    @SerialName("downstream") DOWNSTREAM,
}

@Serializable
data class PromptKeyMeta(
    val key: String,
    /** 编辑器分组。 */
    val group: String,
    /** 编辑器里显示的中文标题。 */
    val title: String = "",
    /** 允许的数据占位符；`{{user}}` 与 `{{tool:..}}` 是全局占位符，不列在这里。 */
    val vars: List<String> = emptyList(),
    @SerialName("required_vars") val requiredVars: List<String> = emptyList(),
    /** 非空时是一个正则：这条文字里必须能找到匹配，用来保护会被代码解析回来的格式。 */
    val format: String? = null,
    val render: PromptRender = PromptRender.SHELL,
    /**
     * true：这条是内置工具报错/回传的一句话，代码里仍以英文原文产生。[PromptTexts.translate] 用它的
     * 原版·英文字当匹配模式（`{{名字}}` 是可变部分），把代码产生的英文换成当前模板的文字。
     */
    val match: Boolean = false,
    /** 持久化默认文本的历史版本，用来判断用户没改过。 */
    val legacy: List<String> = emptyList(),
)

/** 内置四套与用户自定义模板共用的类型。自定义模板缺的键依次回落到 [base] 与 [PromptRegistry.ORIGINAL_EN]。 */
@Serializable
data class PromptTemplate(
    val id: String,
    val name: String,
    val base: String = PromptRegistry.ORIGINAL_EN,
    /** 日期与星期的格式化语言（BCP-47）；空表示沿用设备 Locale。 */
    val locale: String? = null,
    val entries: Map<String, String> = emptyMap(),
)

class PromptRegistryData(
    val keys: Map<String, PromptKeyMeta>,
    val builtins: Map<String, PromptTemplate>,
) {
    /** 报错翻译用的匹配模式，字面部分长的在前（更具体的优先）。 */
    internal val matchers: List<MessageMatcher> by lazy {
        val original = builtins[PromptRegistry.ORIGINAL_EN]?.entries.orEmpty()
        keys.values.filter { it.match }.mapNotNull { meta -> original[meta.key]?.let { MessageMatcher.of(meta.key, it) } }
            .sortedByDescending { it.literalLength }
    }

    /** 解析 [template] 时依次查找的条目表。 */
    fun chainOf(template: PromptTemplate): List<Map<String, String>> {
        val builtin = builtins[template.id]
        val chain = ArrayList<Map<String, String>>(3)
        if (builtin == null) {
            chain += template.entries
            builtins[template.base]?.let { chain += it.entries }
        } else {
            chain += builtin.entries
        }
        builtins[PromptRegistry.ORIGINAL_EN]?.let { original ->
            if (chain.none { it === original.entries }) chain += original.entries
        }
        return chain
    }

    /** [template] 实际生效的日期语言：自己写了就用自己的，没写就继承 base。 */
    fun localeOf(template: PromptTemplate): String? =
        template.locale ?: if (template.id in builtins) null else builtins[template.base]?.locale
}

object PromptRegistry {
    const val ORIGINAL_ZH = "original-zh"
    const val ROLEPLAY_ZH = "roleplay-zh"
    const val ORIGINAL_EN = "original-en"
    const val ROLEPLAY_EN = "roleplay-en"

    /** 界面里的显示顺序。 */
    val BUILTIN_IDS = listOf(ORIGINAL_ZH, ROLEPLAY_ZH, ORIGINAL_EN, ROLEPLAY_EN)

    val data: PromptRegistryData by lazy { load() }

    private val json = Json { ignoreUnknownKeys = true }

    private fun load(): PromptRegistryData {
        val keys = open("/prompt/registry.json").use {
            json.decodeFromStream(ListSerializer(PromptKeyMeta.serializer()), it)
        }
        val builtins = BUILTIN_IDS.associateWith { id ->
            open("/prompt/$id.json").use { json.decodeFromStream(PromptTemplate.serializer(), it) }
        }
        return PromptRegistryData(keys.associateBy { it.key }, builtins)
    }

    // 绝对路径加类加载器查找：不依赖 R8 改名后的包路径。
    private fun open(path: String) =
        checkNotNull(PromptRegistry::class.java.getResourceAsStream(path)) { "missing prompt resource $path" }
}

/**
 * 逐元素宽松解码自定义模板列表：单个模板解不出来只丢弃该项，不让整份设置解码失败。
 * 结构是否合法（`id` 重名、超限等）由 [PromptTemplateCodec.sanitize] 处理。
 */
object PromptTemplateListSerializer : KSerializer<List<PromptTemplate>> {
    private val delegate = ListSerializer(PromptTemplate.serializer())
    override val descriptor: SerialDescriptor = delegate.descriptor

    override fun serialize(encoder: Encoder, value: List<PromptTemplate>) =
        delegate.serialize(encoder, value)

    override fun deserialize(decoder: Decoder): List<PromptTemplate> {
        val jsonDecoder = decoder as? JsonDecoder ?: return delegate.deserialize(decoder)
        val array = jsonDecoder.decodeJsonElement() as? JsonArray ?: return emptyList()
        return array.mapNotNull { element ->
            runCatching { jsonDecoder.json.decodeFromJsonElement(PromptTemplate.serializer(), element) }.getOrNull()
        }
    }
}

internal class MessageMatcher private constructor(
    val key: String,
    val regex: Regex,
    val vars: List<String>,
    val literalLength: Int,
) {
    companion object {
        private val PARAMETER_NAME_VARS = setOf("name", "field", "key")
        private val TOKEN = Regex("""(?<!\\)\{\{([^{}]+?)\}\}""")

        /** 字面部分太短（几乎是纯占位符）的文字太笼统，不做匹配。 */
        fun of(key: String, text: String): MessageMatcher? {
            val vars = ArrayList<String>()
            val pattern = StringBuilder("^")
            var literal = 0
            var last = 0
            for (token in TOKEN.findAll(text)) {
                val chunk = text.substring(last, token.range.first).replace("\\{{", "{{")
                pattern.append(Regex.escape(chunk))
                literal += chunk.length
                val name = token.groupValues[1]
                // 整句以占位符开头时（例如 `{{name}} is required`），只接受这类数据实际的样子，
                // 免得把随便一句话（`Consent is required`）当成缺参数报错
                val leading = vars.isEmpty() && literal == 0
                vars += name
                pattern.append(
                    when {
                        leading && name in PARAMETER_NAME_VARS -> "([a-z][a-z0-9_]*)"
                        leading && name == "action" -> "([A-Z][A-Za-z ]{0,30}?)"
                        else -> "(.+?)"
                    },
                )
                last = token.range.last + 1
            }
            val tail = text.substring(last).replace("\\{{", "{{")
            pattern.append(Regex.escape(tail)).append('$')
            literal += tail.length
            if (literal < 8) return null
            return MessageMatcher(key, Regex(pattern.toString(), RegexOption.DOT_MATCHES_ALL), vars, literal)
        }
    }
}
