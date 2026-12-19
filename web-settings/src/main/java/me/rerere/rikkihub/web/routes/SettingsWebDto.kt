package me.rerere.rikkihub.web.dto

import kotlinx.serialization.Serializable
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.CliModelInfo
import me.rerere.rikkihub.data.cli.CliHost
import me.rerere.rikkihub.data.cli.AntigravityCliQueue

@Serializable
data class CreateAssistantRequest(
    val name: String? = null,
)

@Serializable
data class AssistantTagRequest(
    val name: String? = null,
)

@Serializable
data class CreateProviderRequest(
    val type: String,
    val name: String? = null,
)

@Serializable
data class ReorderIdsRequest(
    val ids: List<String>,
)

@Serializable
data class RemoteModelsResponse(
    val models: List<Model> = emptyList(),
    val error: String? = null,
)

@Serializable
data class CliProviderStatus(
    val hostId: String?,
    val hosts: List<CliHost>,
    val hasGeminiApiKeyOverride: Boolean,
    val needsBinding: Boolean,
    val refreshing: Boolean,
    val refreshError: String?,
    val catalog: Map<String, CliModelInfo>,
    val models: List<Model>,
    val sourceRevision: String?,
    val queue: List<AntigravityCliQueue.State>,
    val titleFailures: List<String> = emptyList(),
)

@Serializable
data class CliHostRequest(val hostId: String? = null)

@Serializable
data class CliSlotRequest(val slot: String, val id: String? = null)
