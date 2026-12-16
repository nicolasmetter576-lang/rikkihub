package me.rerere.rikkihub.data.projects

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.transformers.messageRecord
import me.rerere.rikkihub.data.ai.transformers.withMessageRecord
import me.rerere.rikkihub.data.ai.transformers.withoutMessageRecord
import me.rerere.rikkihub.utils.JsonInstant

@Serializable
internal data class ProjectTurn(
    val taskId: String,
    val taskName: String = "",
    val posts: List<Post> = emptyList(),
) {
    @Serializable
    data class Post(val id: String, val revision: Long, val title: String, val author: String, val number: String = "")

    fun attach(text: String): List<UIMessagePart> = listOf(UIMessagePart.Text(text))
        .withMessageRecord(KEY, JsonInstant.encodeToJsonElement(serializer(), this))

    companion object {
        private const val KEY = "rk_project_turn"

        fun of(message: UIMessage): ProjectTurn? {
            if (!message.literalInput || message.role != MessageRole.USER) return null
            val record = message.parts.messageRecord(KEY) as? JsonObject ?: return null
            return runCatching { JsonInstant.decodeFromJsonElement(serializer(), record) }.getOrNull()
        }

        fun hasRecord(message: UIMessage) = message.parts.messageRecord(KEY) != null

        fun strip(message: UIMessage): UIMessage {
            val parts = message.parts.withoutMessageRecord(KEY)
            return if (parts === message.parts) message else message.copy(parts = parts)
        }
    }
}
