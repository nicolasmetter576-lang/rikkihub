package me.rerere.rikkihub.data.creator

import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.management.common.DiffLine

@Serializable
data class CreatorResult(
    val conversationId: String,
    val messageId: String,
    val revision: Long,
    val items: List<CreatorChange>,
)

@Serializable
data class CreatorChange(
    val id: String,
    val title: String,
    val status: String,
    val reason: String = "",
    val diff: List<DiffLine> = emptyList(),
    val permissionTool: String = "",
    val waiting: Boolean = false,
)

@Serializable
data class CreatorAction(
    val conversationId: String,
    val messageId: String,
    val revision: Long,
    val action: String,
    val itemId: String? = null,
)
