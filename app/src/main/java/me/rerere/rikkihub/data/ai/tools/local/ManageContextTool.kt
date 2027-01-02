package me.rerere.rikkihub.data.ai.tools.local

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.ai.tools.BuiltinToolCatalog
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.freehand.CONTEXT_EDIT_LOADED
import me.rerere.rikkihub.data.freehand.ContextEditOutcome

internal fun PromptTexts.originalChatDescription(): String? {
    val key = "tool.manage_context.description"
    if (hasCustomEntry(key)) return null
    return text(key).substringBeforeLast("\n\n") + "\n\n" + text("tool.manage_context.original_chat")
}

/** [edit] 绑定发起这次生成的主聊。 */
internal fun buildManageContextTool(edit: suspend (code: String) -> ContextEditOutcome): Tool = Tool(
    name = BuiltinToolIds.MANAGE_CONTEXT,
    description = BuiltinToolCatalog.require(BuiltinToolIds.MANAGE_CONTEXT).defaultDescription,
    parameters = {
        InputSchema.Obj(
            properties = buildJsonObject {
                put("code", buildJsonObject {
                    put("type", "string")
                    put("description", "The JavaScript code to run")
                })
            },
            required = listOf("code"),
        )
    },
    execute = { args -> listOf(UIMessagePart.Text(edit(args.contextCode()).output)) },
    executeWithContext = { args, context ->
        val outcome = edit(args.contextCode())
        if (outcome.loaded) context.publishMetadata(CONTEXT_EDIT_LOADED)
        listOf(UIMessagePart.Text(outcome.output))
    },
)

private fun JsonElement.contextCode() =
    requireNotNull(jsonObject["code"]?.jsonPrimitive?.contentOrNull) { "JavaScript code is required" }
