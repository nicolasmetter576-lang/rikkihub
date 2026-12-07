package me.rerere.rikkihub.data.ai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds

/**
 * 返回值里哪些 JSON 字段是应用自己写的话。工具把文件、技能正文、命令输出、用户消息或脚本结果原样
 * 交回的，整个返回值都是数据，一个字段都不碰（空集合）。
 */
private fun messageFields(toolId: String): Set<String> = when (toolId) {
    BuiltinToolIds.USE_SKILL, BuiltinToolIds.EVAL_JAVASCRIPT, BuiltinToolIds.BASH, BuiltinToolIds.PSEUDO_READ, BuiltinToolIds.CODEMODE -> emptySet()
    BuiltinToolIds.CHART_DISPLAY -> setOf("error", "message")
    else -> setOf("error")
}

/** 抓取工具把「二进制内容已跳过」的回执放在网页正文的位置：整段正好是这一句才换，其余正文是数据。 */
private const val BINARY_RECEIPT_KEY = "result.s04"

/** 纯文本返回值本身就是应用写的话的工具（编辑器的结果总带应用自己的外框）。 */
private val PLAIN_MESSAGE_TOOLS = setOf(BuiltinToolIds.STR_REPLACE_EDITOR)

/** 这次工具调用的参数里的简单值（例如 path），翻译报错时可以拿来填译文里的数据。 */
internal fun toolArgumentsAsVars(json: Json, input: String): Map<String, String> =
    runCatching { json.parseToJsonElement(input).jsonObject }.getOrNull()
        ?.mapNotNull { (name, value) -> (value as? JsonPrimitive)?.let { name to it.content } }
        ?.toMap()
        .orEmpty()

/**
 * 内置工具在代码里产生的是英文报错和回传；当前模板不是出厂的原版·英时，把应用自己写的那几处换成模板里的
 * 文字，匹配不上的保持原样。[toolId] 是内置工具的稳定 ID，决定哪些内容算应用写的话。
 */
internal fun localizeToolOutput(
    json: Json,
    texts: PromptTexts,
    ambient: Map<String, String>,
    parts: List<UIMessagePart>,
    toolId: String,
): List<UIMessagePart> {
    if (texts.isShippedDefault) return parts
    val fields = messageFields(toolId)
    return parts.map { part ->
        if (part !is UIMessagePart.Text) return@map part
        if (toolId in PLAIN_MESSAGE_TOOLS) {
            return@map texts.translate(part.text, ambient)?.let { part.copy(text = it) } ?: part
        }
        if (fields.isEmpty()) return@map part
        val obj = runCatching { json.parseToJsonElement(part.text) as? JsonObject }.getOrNull() ?: return@map part
        val mapped = JsonObject(obj.mapValues { (name, value) ->
            when {
                name in fields -> value.translated(texts, ambient)
                toolId == BuiltinToolIds.SCRAPE_WEB && name == "urls" && value is JsonArray ->
                    JsonArray(value.map { it.withTranslatedReceipt(texts) })
                else -> value
            }
        })
        if (mapped != obj) part.copy(text = json.encodeToString(JsonObject.serializer(), mapped)) else part
    }
}

private fun JsonElement.translated(texts: PromptTexts, ambient: Map<String, String>, onlyKey: String? = null): JsonElement =
    (this as? JsonPrimitive)?.takeIf { it.isString }
        ?.let { texts.translate(it.content, ambient, onlyKey) }
        ?.let(::JsonPrimitive)
        ?: this

private fun JsonElement.withTranslatedReceipt(texts: PromptTexts): JsonElement {
    val page = this as? JsonObject ?: return this
    val content = page["content"] ?: return this
    return JsonObject(page + ("content" to content.translated(texts, emptyMap(), BINARY_RECEIPT_KEY)))
}

/** 工具执行抛出的意外异常的文字：能翻译的整句译文，翻译不了的走模板里的外壳（出厂默认保留异常类名和堆栈）。 */
internal fun toolFailureText(
    texts: PromptTexts,
    failure: Throwable,
    ambient: Map<String, String>,
    builtinTool: Boolean,
    maxStackChars: Int,
): String {
    val message = failure.message
    if (builtinTool) texts.translate(message.orEmpty(), ambient)?.let { return it }
    return texts.text(
        "result.f11",
        "exceptionClass" to failure.javaClass.name,
        "message" to message.toString(),
        "messageOrClass" to (message?.takeIf { it.isNotBlank() } ?: failure.javaClass.simpleName),
        "stack" to failure.stackTraceToString().take(maxStackChars),
    )
}
