package me.rerere.rikkihub.data.freehand

import me.rerere.common.prompt.PromptTexts

internal object FreehandPrompts {
    fun render(
        /** null 表示不让模型整理上下文，也就没有经文件加图片的办法。 */
        transcriptPath: String?,
        wireName: String,
        collaboration: Collection<String> = emptyList(),
        texts: PromptTexts = PromptTexts.ORIGINAL_EN,
    ): String {
        val commands = if (collaboration.isEmpty()) {
            texts.text("prompt.freehand_command", "command" to wireName)
        } else {
            texts.text(
                "prompt.freehand_command_collaboration",
                "command" to wireName,
                "tools" to collaboration.joinToString(texts.text("prompt.freehand_tool_separator")),
            )
        }
        return if (transcriptPath == null) texts.text("prompt.freehand_runtime_without_editing", "commands" to commands)
        else texts.text("prompt.freehand_runtime", "commands" to commands, "transcript_path" to transcriptPath)
    }
}
