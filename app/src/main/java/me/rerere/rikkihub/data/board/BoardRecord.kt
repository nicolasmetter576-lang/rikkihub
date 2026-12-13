package me.rerere.rikkihub.data.board

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.transformers.InputMessageTransformer
import me.rerere.rikkihub.data.ai.transformers.TransformerContext
import me.rerere.rikkihub.data.ai.transformers.messageRecord
import me.rerere.rikkihub.data.ai.transformers.withMessageRecord
import me.rerere.rikkihub.data.ai.transformers.withTextAround
import me.rerere.rikkihub.data.ai.transformers.withoutMessageRecord
import me.rerere.rikkihub.utils.JsonInstant
import kotlin.math.ceil

/**
 * The board as the main model saw it on one user message, frozen when the message was sent so later
 * requests reuse it byte for byte; only [text] is sent. New messages no longer get one.
 */
@Serializable
data class BoardNote(
    val v: Int = 1,
    val boardId: String,
    val revisionId: String? = null,
    val state: JsonObject = JsonObject(emptyMap()),
    val panels: List<String> = emptyList(),
    val full: Boolean = true,
    val text: String,
    /** SHA-256 of the last injected `<spatial>` digest; null when omitted or legacy v1 note. */
    val spatialHash: String? = null,
    /** Whether GM revealHidden was on when this note was frozen; null for legacy notes. */
    val viewerRevealHidden: Boolean? = null,
    /** Deterministic hash of active v2 map fog configs when this note was frozen; null when none or legacy. */
    val fogFingerprint: String? = null,
)

object BoardRecord {
    const val KEY = "board"

    fun of(parts: List<UIMessagePart>): BoardNote? =
        (parts.messageRecord(KEY) as? JsonObject)?.let { runCatching { JsonInstant.decodeFromJsonElement(BoardNote.serializer(), it) }.getOrNull() }

    fun of(message: UIMessage): BoardNote? = if (message.role == MessageRole.USER) of(message.parts) else null

    fun attach(parts: List<UIMessagePart>, note: BoardNote?): List<UIMessagePart> =
        if (note == null) strip(parts) else parts.withMessageRecord(KEY, JsonInstant.encodeToJsonElement(BoardNote.serializer(), note))

    fun strip(parts: List<UIMessagePart>): List<UIMessagePart> = parts.withoutMessageRecord(KEY)

    /** Estimates mixed CJK/ASCII tokens transparently (`ceil(cjk * 0.72 + other * 0.28)`). */
    fun estimateTokens(text: String): Int {
        if (text.isEmpty()) return 0
        var cjk = 0
        var other = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (cp >= 0x2E80) cjk++ else other++
        }
        return ceil(cjk * 0.72 + other * 0.28).toInt().coerceAtLeast(1)
    }

    /** The message with its frozen note appended to its last text part; other messages unchanged. */
    fun withUserBlock(message: UIMessage): UIMessage {
        if (message.role != MessageRole.USER || message.isSynthetic) return message
        val note = of(message.parts) ?: return message
        return message.copy(parts = message.parts.withTextAround(null, "\n\n${note.text}"))
    }
}

/**
 * The steward's letters to the main chat that a user message carried: frozen when the
 * message is sent and kept on edit and reroll, like the board note.
 */
@Serializable
data class StewardLetters(val letters: List<Letter>) {
    @Serializable
    data class Letter(val id: String, val text: String, val sender: String = "TRINE")
}

object StewardRecord {
    const val KEY = "steward"

    fun of(parts: List<UIMessagePart>): StewardLetters? =
        (parts.messageRecord(KEY) as? JsonObject)?.let { runCatching { JsonInstant.decodeFromJsonElement(StewardLetters.serializer(), it) }.getOrNull() }

    fun of(message: UIMessage): StewardLetters? = if (message.role == MessageRole.USER) of(message.parts) else null

    fun attach(parts: List<UIMessagePart>, letters: StewardLetters?): List<UIMessagePart> =
        if (letters == null) strip(parts) else parts.withMessageRecord(KEY, JsonInstant.encodeToJsonElement(StewardLetters.serializer(), letters))

    fun strip(parts: List<UIMessagePart>): List<UIMessagePart> = parts.withoutMessageRecord(KEY)

    /** The message with its letters appended to its last text part; other messages unchanged. */
    fun withUserBlock(message: UIMessage): UIMessage {
        if (message.role != MessageRole.USER || message.isSynthetic) return message
        val letters = of(message.parts)?.letters?.takeIf { it.isNotEmpty() } ?: return message
        val block = buildString {
            var previous: String? = null
            for (letter in letters) {
                val tag = if (letter.sender == "FUSION") "助手消息" else "总管消息"
                if (tag != previous) {
                    if (previous != null) append("\n</$previous>\n\n")
                    append("<$tag>\n")
                    previous = tag
                } else append("\n\n")
                append(letter.text.trim())
            }
            append("\n</$previous>")
        }
        return message.copy(parts = message.parts.withTextAround(null, "\n\n$block"))
    }
}

/**
 * Puts each user message's frozen board note and steward letters at its end, for the model only, while the main chat
 * knows the board ([BoardSettings.mainAware]); otherwise neither is sent. Runs with the dice, after the template.
 */
class BoardTransformer(private val mainAware: suspend () -> Boolean) : InputMessageTransformer {
    override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>): List<UIMessage> =
        if (mainAware()) messages.map { StewardRecord.withUserBlock(BoardRecord.withUserBlock(it)) } else messages
}
