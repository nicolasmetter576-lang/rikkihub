package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.dice.DiceRecord
import me.rerere.rikkihub.data.ai.transformers.messageRecord
import me.rerere.rikkihub.data.ai.transformers.withMessageRecord
import me.rerere.rikkihub.data.ai.transformers.withoutMessageRecord
import me.rerere.rikkihub.data.model.DicePosition

internal sealed interface CliInput {
    enum class Local(val command: String) {
        MODEL("/model"), MODE("/mode"), EFFORT("/effort"), STATUS("/status"), RESTART("/restart"), LOGIN("/login")
    }

    data class LocalCommand(val local: Local) : CliInput
    data class Shell(val command: String) : CliInput
    data object Prompt : CliInput
    data class RoutedPrompt(val head: String?, val message: UIMessage)

    companion object {
        private const val COMMAND_KEY = "rikkihub_agy_command"
        val agyTextCommands = setOf("plan", "learn")

        fun parse(text: String): CliInput {
            val trimmed = text.trim()
            if (trimmed.startsWith("!") && trimmed.length > 1) return Shell(trimmed.substring(1).trim())
            val local = Local.entries.firstOrNull { it.command == trimmed || (it == Local.EFFORT && trimmed == "/thinking") }
            return local?.let(::LocalCommand) ?: Prompt
        }

        fun hasCommandHead(text: String): Boolean = text.trimStart().startsWith('!') || slashName(text) != null

        fun promotedCommand(original: List<UIMessagePart>, processed: List<UIMessagePart>): Boolean {
            val transformed = firstText(processed)?.text ?: return false
            if (!hasCommandHead(transformed)) return false
            val typed = firstText(original)?.text ?: return true
            return when {
                transformed.trimStart().startsWith('!') -> !typed.trimStart().startsWith('!')
                else -> slashName(transformed) != slashName(typed)
            }
        }

        fun slashName(text: String): String? {
            val start = text.indexOfFirst { !it.isWhitespace() }
            if (start < 0 || text[start] != '/') return null
            var end = start + 1
            while (end < text.length && !text[end].isWhitespace()) {
                if (text[end] == '/' || text[end].isISOControl()) return null
                end++
            }
            return text.substring(start + 1, end).ifEmpty { null }
        }

        fun arguments(text: String): String = text.trimStart().dropWhile { !it.isWhitespace() }.trimStart()

        fun isBareCompact(text: String): Boolean = text.trim() == "/compact"

        private fun firstText(parts: List<UIMessagePart>): UIMessagePart.Text? =
            parts.firstOrNull { it !is UIMessagePart.Text || it.text.isNotBlank() } as? UIMessagePart.Text

        fun isDirectCommand(message: UIMessage): Boolean {
            if (message.role != MessageRole.USER || message.isContextCheckpoint || message.isNoticeOnly() || message.isSynthetic || message.literalInput) {
                return false
            }
            val text = firstText(message.parts)?.text ?: return false
            val name = slashName(text) ?: return false
            return !isBareCompact(text) && message.parts.messageRecord(COMMAND_KEY) == JsonPrimitive(name)
        }

        fun sameLeadingCommand(a: UIMessage, b: UIMessage): Boolean {
            val original = firstText(a.parts)?.text ?: return false
            val wrapped = firstText(b.parts)?.text ?: return false
            val name = slashName(original) ?: return false
            if (DiceRecord.of(a)?.let { DiceRecord.block(it, DicePosition.USER_TOP) } != null) return false
            return wrapped.startsWith(original) && slashName(wrapped) == name
        }

        /**
         * agy scans every whitespace-delimited slash word in its first nonempty text block, including history.
         * Break that block after the slash so the joined content stays identical without reactivating old commands.
         */
        fun neutralizeAgyContext(
            blocks: List<JsonObject>,
            onSplit: ((JsonObject, JsonObject) -> Unit)? = null,
        ): List<JsonObject> = splitAgyBlock(blocks, direct = false, onSplit)

        /** Expose only the explicit first command if later words could otherwise trigger a second one. */
        fun isolateAgyCommand(
            blocks: List<JsonObject>,
            onSplit: ((JsonObject, JsonObject) -> Unit)? = null,
        ): List<JsonObject> = splitAgyBlock(blocks, direct = true, onSplit)

        private fun splitAgyBlock(
            blocks: List<JsonObject>,
            direct: Boolean,
            onSplit: ((JsonObject, JsonObject) -> Unit)?,
        ): List<JsonObject> {
            val index = blocks.indexOfFirst { it.str("type") == "text" && !it.str("text").isNullOrEmpty() }
            if (index < 0) return blocks
            val first = blocks[index]
            val text = first.str("text")!!
            val headEnd = if (direct) {
                val name = slashName(text) ?: return blocks
                text.indexOf('/') + name.length + 1
            } else 0
            var slash = text.indexOf('/', headEnd)
            while (slash >= 0 && slash + 1 < text.length) {
                if (slash == 0 || text[slash - 1].isWhitespace()) {
                    var end = slash + 1
                    while (end < text.length && !text[end].isWhitespace()) {
                        if (text[end] == '/' || text[end].isISOControl()) break
                        end++
                    }
                    if (end > slash + 1 && (end == text.length || text[end].isWhitespace())) {
                        val cut = if (direct) headEnd else slash + 1
                        return blocks.toMutableList().apply {
                            this[index] = JsonObject(first + ("text" to JsonPrimitive(text.substring(0, cut))))
                            add(index + 1, buildJsonObject {
                                put("type", "text")
                                put("text", text.substring(cut))
                            })
                            onSplit?.invoke(first, this[index])
                        }
                    }
                }
                slash = text.indexOf('/', slash + 1)
            }
            return blocks
        }

        fun stripAgyCommand(parts: List<UIMessagePart>): List<UIMessagePart> =
            parts.withoutMessageRecord(COMMAND_KEY)

        /** A hint for text ordering only. Never authorize an operation from message metadata. */
        fun markAgyCommand(original: List<UIMessagePart>, processed: List<UIMessagePart>): List<UIMessagePart> {
            val clean = stripAgyCommand(processed)
            val text = firstText(original)?.text ?: return clean
            val name = slashName(text) ?: return clean
            if (name == "compact" && isBareCompact(text)) return clean
            val transformed = firstText(clean)?.text ?: return clean
            if (slashName(transformed) != name || name == "compact" && isBareCompact(transformed)) return clean
            return clean.withMessageRecord(COMMAND_KEY, JsonPrimitive(name))
        }

        fun onlyContinuationOnRetry(message: UIMessage): UIMessage {
            if (message.parts.messageRecord(COMMAND_KEY) != JsonPrimitive("compact") ||
                message.role != MessageRole.USER || message.isSynthetic || message.isContextCheckpoint || message.isNoticeOnly() || message.literalInput
            ) return message
            val part = firstText(message.parts) ?: return message
            if (slashName(part.text) != "compact" || isBareCompact(part.text)) return message
            val remaining = message.parts.toMutableList()
            remaining[remaining.indexOf(part)] = part.copy(text = arguments(part.text))
            return message.copy(parts = remaining.withoutMessageRecord(COMMAND_KEY))
        }

        suspend fun routeAgyCommand(
            message: UIMessage,
            channel: AcpSession.Channel,
            hasPrefix: Boolean,
        ): RoutedPrompt {
            val unchanged = RoutedPrompt(null, message)
            if (message.role != MessageRole.USER || message.isContextCheckpoint || message.isNoticeOnly() || message.isSynthetic || message.literalInput) {
                return unchanged
            }
            val name = (message.parts.messageRecord(COMMAND_KEY) as? JsonPrimitive)?.content ?: return unchanged
            val part = firstText(message.parts) ?: return unchanged
            if (slashName(part.text) != name || name == "compact" && isBareCompact(part.text)) {
                return unchanged
            }
            if (!hasPrefix && DiceRecord.of(message)?.let { DiceRecord.block(it, DicePosition.USER_TOP) } == null) {
                return unchanged
            }
            val runtime = channel.awaitCommands()
            if (runtime.commandsReady) {
                if (runtime.commands.none { it.name == name }) return unchanged
            } else if (name !in agyTextCommands) return unchanged

            // Leave the text part in place even for a bare command. It can carry dice and companion letters.
            val remaining = message.parts.toMutableList()
            remaining[remaining.indexOf(part)] = part.copy(text = arguments(part.text))
            return RoutedPrompt("/$name", message.copy(parts = remaining))
        }
    }
}
