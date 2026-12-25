package me.rerere.rikkihub.data.freehand

import me.rerere.common.prompt.PromptTexts

internal object FreehandPrompts {
    fun render(
        transcriptPath: String,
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
        return texts.text("prompt.freehand_runtime", "commands" to commands, "transcript_path" to transcriptPath)
    }
}
