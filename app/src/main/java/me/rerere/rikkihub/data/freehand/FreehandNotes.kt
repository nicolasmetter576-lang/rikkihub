package me.rerere.rikkihub.data.freehand

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.WorkspaceToolMode
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.ai.tools.issuedWorkspaceIdentity
import kotlin.uuid.Uuid

/** 模型对 transcript.json 的修改没有被采用的原因，对应提示词键 `freehand.edit.<id>`。 */
internal enum class FreehandEditDrop(val id: String) {
    TIMEOUT("timeout"),
    INCOMPLETE("incomplete"),
    CHANGED("changed"),
    INVALID("invalid"),
    UNREADABLE("unreadable"),
    REJECTED("rejected"),
}

// 只在工具记录里存原因和数字，发送时才写成文字。聊天原文和 transcript.json 都不含这些说明，
// 每条说明固定跟着自己的那次调用，已发送的前缀不会变。
private const val DROPPED_EDIT = "freehand_dropped_edit"
private const val CONTEXT_TOKENS = "freehand_context_tokens"
private const val MAX_DETAIL_CHARS = 300

private fun UIMessagePart.Tool.with(key: String, value: JsonElement) =
    copy(metadata = JsonObject(metadata.orEmpty() + (key to value)))

private fun List<UIMessage>.editLastTool(accept: (UIMessagePart.Tool) -> Boolean, edit: (UIMessagePart.Tool) -> UIMessagePart.Tool): List<UIMessage> {
    val index = indexOfLast { message -> message.parts.any { it is UIMessagePart.Tool && accept(it) } }
    if (index < 0) return this
    val message = this[index]
    val part = message.parts.indexOfLast { it is UIMessagePart.Tool && accept(it) }
    val parts = message.parts.toMutableList().apply { set(part, edit(get(part) as UIMessagePart.Tool)) }
    return toMutableList().apply { set(index, message.copy(parts = parts)) }
}

/** 记在最近一次 Freehand 命令上，修改就是那一批命令留下的。 */
internal fun List<UIMessage>.withDroppedFreehandEdit(drop: FreehandEditDrop, detail: String? = null): List<UIMessage> =
    editLastTool({ it.isExecuted && it.issuedWorkspaceIdentity?.mode == WorkspaceToolMode.FREEHAND }) { tool ->
        tool.with(DROPPED_EDIT, buildJsonObject {
            put("reason", drop.id)
            if (!detail.isNullOrBlank()) put("detail", detail.trim().take(MAX_DETAIL_CHARS))
        })
    }

/** 把产生这批调用的那次请求的上下文大小记在最后一个结果上。模型服务没有报用量时不记。 */
internal fun List<UIMessage>.withFreehandContextTokens(): List<UIMessage> {
    val tokens = last().contextTokens()?.takeIf { it > 0 } ?: return this
    return dropLast(1) + listOf(last()).editLastTool({ it.isExecuted }) { it.with(CONTEXT_TOKENS, JsonPrimitive(tokens)) }
}

/**
 * 发送前写上说明，在 transcript.json 已经取好内容之后调用。[usage] 关闭时不写任何用量，旧记录里存过的也不写。
 * 用户消息的用量取自 [history] 里紧挨着的上一条回复，所以每次请求算出来都一样。
 */
internal fun List<UIMessage>.withFreehandNotes(
    history: List<UIMessage>, texts: PromptTexts, usage: Boolean, window: Int?,
): List<UIMessage> {
    fun usageNote(tokens: Int) =
        if (window == null) texts.text("freehand.context.tokens", "tokens" to tokens.toString())
        else texts.text("freehand.context.usage", "tokens" to tokens.toString(), "window" to window.toString())
    val replies = mutableMapOf<Uuid, Int>()
    if (usage) for ((reply, next) in history.zipWithNext()) {
        if (reply.role != MessageRole.ASSISTANT || next.role != MessageRole.USER || next.isContextCheckpoint) continue
        reply.contextTokens()?.takeIf { it > 0 }?.let { replies[next.id] = it }
    }
    return map { message ->
        val parts = message.parts.map { part ->
            if (part !is UIMessagePart.Tool || !part.isExecuted) return@map part
            val dropped = part.metadata?.get(DROPPED_EDIT) as? JsonObject
            val used = if (usage) (part.metadata?.get(CONTEXT_TOKENS) as? JsonPrimitive)?.intOrNull else null
            val notes = listOfNotNull(
                dropped?.let {
                    fun field(name: String) = (it[name] as? JsonPrimitive)?.contentOrNull.orEmpty()
                    texts.text("freehand.edit.${field("reason")}", "detail" to field("detail"))
                },
                used?.let(::usageNote),
            )
            if (notes.isEmpty()) part else part.copy(output = part.output + notes.map { UIMessagePart.Text(it) })
        }
        val tokens = replies[message.id].takeUnless { message.isSynthetic }
        when {
            tokens != null -> {
                // 并进原来的文字，只认纯文本消息的网关才不会收到内容数组。
                val last = parts.lastOrNull() as? UIMessagePart.Text
                message.copy(parts = if (last == null) parts + UIMessagePart.Text(usageNote(tokens))
                    else parts.dropLast(1) + last.copy(text = last.text + "\n\n" + usageNote(tokens)))
            }
            parts != message.parts -> message.copy(parts = parts)
            else -> message
        }
    }
}
