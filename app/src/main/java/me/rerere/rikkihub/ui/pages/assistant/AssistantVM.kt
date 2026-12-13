package me.rerere.rikkihub.ui.pages.assistant

import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Avatar
import me.rerere.rikkihub.data.model.SubagentPolicy
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.MemoryRepository

class AssistantVM(
    private val settingsStore: SettingsStore,
    private val memoryRepository: MemoryRepository,
    private val conversationRepo: ConversationRepository,
    private val filesManager: FilesManager,
    private val boardRepository: BoardRepository,
) : ViewModel() {
    val settings: StateFlow<Settings> = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, Settings.dummy())

    /** 在最新的设置上修改，不整份写回界面手里的快照 */
    fun updateSettings(transform: (Settings) -> Settings) {
        viewModelScope.launch {
            settingsStore.tryUpdate(transform)
        }
    }

    fun addAssistant(assistant: Assistant) {
        viewModelScope.launch {
            settingsStore.tryUpdate { latest -> latest.copy(
                    assistants = latest.assistants + assistant.copy(subagents = assistant.subagents.forNewAssistant())
                ) }
        }
    }

    fun removeAssistant(assistant: Assistant) {
        viewModelScope.launch {
            cleanupAssistantFiles(assistant)

            settingsStore.tryUpdate { latest -> latest.copy(
                    assistants = latest.assistants.filter { it.id != assistant.id }
                ) }
            memoryRepository.deleteFilesOfAssistant(assistant.id.toString())
            conversationRepo.deleteConversationOfAssistant(assistant.id)
            // Persistent boards outlive the assistant; only its binding goes.
            boardRepository.unbindAssistant(assistant.id.toString())
        }
    }

    private fun cleanupAssistantFiles(assistant: Assistant) {
        val uris = buildList {
            (assistant.avatar as? Avatar.Image)?.let { add(it.url.toUri()) }
            assistant.background?.let { add(it.toUri()) }
        }

        if (uris.isNotEmpty()) {
            filesManager.deleteChatFiles(uris)
        }
    }

    fun copyAssistant(assistant: Assistant) {
        viewModelScope.launch {
            settingsStore.tryUpdate { latest ->
                val source = latest.assistants.find { it.id == assistant.id } ?: return@tryUpdate latest
                if (CreatorAssistantDefinition.isCreator(source.id)) return@tryUpdate latest
                val copiedAssistant = source.copy(
                    id = kotlin.uuid.Uuid.random(),
                    name = "${source.name} (Clone)",
                    avatar = if (source.avatar is Avatar.Image) Avatar.Dummy else source.avatar,
                    subagents = source.subagents.forNewAssistant(),
                )
                latest.copy(assistants = latest.assistants + copiedAssistant)
            }
        }
    }

    private fun SubagentPolicy.forNewAssistant() = SubagentPolicy(
        enabled = enabled,
        modes = modes,
        genericToolEnabled = genericToolEnabled,
        specialistOverrides = specialistOverrides,
        generic = if (legacyWorkspaceId == null) generic else generic ?: false,
        legacySoloOptOut = legacySoloOptOut,
        genericDefaults = genericDefaults.takeUnless { followWorkspaceDefaults },
    )
}
