package me.rerere.rikkihub.ui.pages.assistant

import androidx.core.net.toUri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.uuid.Uuid
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.data.character.savePresetImport
import me.rerere.rikkihub.data.character.undoPresetImport
import me.rerere.rikkihub.ui.pages.assistant.detail.readPreset
import android.content.Context
import android.net.Uri
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Avatar
import me.rerere.rikkihub.data.model.SubagentPolicy
import me.rerere.rikkihub.data.model.withClonedDistillMetadata
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.data.repository.MemoryRepository
import me.rerere.rikkihub.ui.pages.assistant.detail.clearRetainedPromptConflicts

class AssistantVM(
    private val settingsStore: SettingsStore,
    private val memoryRepository: MemoryRepository,
    private val conversationRepo: ConversationRepository,
    private val filesManager: FilesManager,
    private val boardRepository: BoardRepository,
    private val appScope: AppScope,
) : ViewModel() {
    val settings: StateFlow<Settings> = settingsStore.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, Settings.dummy())

    /** 在最新的设置上修改，不整份写回界面手里的快照 */
    fun updateSettings(transform: (Settings) -> Settings) {
        viewModelScope.launch {
            settingsStore.tryUpdate(transform)
        }
    }

    internal data class Import(
        val uri: Uri,
        val id: kotlin.uuid.Uuid = kotlin.uuid.Uuid.random(),
        val error: String? = null,
        val committing: Boolean = false,
        val name: String = "",
        val percent: Int? = null,
        val saved: Boolean = false,
        val used: Boolean = false,
    )

    internal val presetImports = MutableStateFlow<List<Import>>(emptyList())
    internal var newName by androidx.compose.runtime.mutableStateOf("")
    private val importing = mutableMapOf<Uuid, Job>()

    private fun replaceReceipt(operation: Import) {
        presetImports.update { rows -> rows.map { if (it.id == operation.id) operation else it } }
    }

    internal fun importPreset(context: Context, operation: Import) {
        if (operation.id in importing) return
        var pending = operation.copy(error = null, committing = false, percent = null)
        presetImports.update { rows -> listOf(pending) + rows.filterNot { it.id == operation.id } }
        importing[operation.id] = viewModelScope.launch {
            try {
                val preset = withContext(Dispatchers.IO) {
                    readPreset(context.applicationContext, operation.uri) { name, percent ->
                        ensureActive()
                        if (pending.percent != percent || pending.name != name) {
                            pending = pending.copy(name = name, percent = percent)
                            replaceReceipt(pending)
                        }
                    }
                }
                replaceReceipt(pending.copy(committing = true))
                settingsStore.savePresetImport(preset.assistant, operation.id)
                replaceReceipt(pending.copy(saved = true))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: Exception) {
                replaceReceipt(pending.copy(error = failure.message ?: failure.javaClass.simpleName))
            } finally {
                importing.remove(operation.id)
            }
        }
    }

    internal fun dismissImport(operation: Uuid) {
        val receipt = presetImports.value.firstOrNull { it.id == operation } ?: return
        if (!receipt.committing) importing.remove(operation)?.cancel()
        presetImports.update { rows -> rows.filterNot { it.id == operation } }
    }

    internal fun undoImport(receipt: Import) {
        viewModelScope.launch {
            try {
                if (settingsStore.undoPresetImport(receipt.id, conversationRepo)) dismissImport(receipt.id)
                else replaceReceipt(receipt.copy(used = true, error = null))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                replaceReceipt(receipt.copy(error = e.message ?: e.javaClass.simpleName))
            }
        }
    }

    internal fun startImported(receipt: Import, navigate: () -> Unit) {
        viewModelScope.launch {
            try {
                settingsStore.updateAssistant(receipt.id)
                val current = presetImports.value.firstOrNull()?.id == receipt.id
                dismissImport(receipt.id)
                if (current) navigate()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (e: Exception) {
                replaceReceipt(receipt.copy(error = e.message ?: e.javaClass.simpleName))
            }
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
        // 设置写入后还要逐条清理，离开页面不能让它停在半途。
        appScope.launch {
            var removed: Assistant? = null
            val saved = settingsStore.tryUpdate { latest ->
                removed = latest.assistants.find { it.id == assistant.id } ?: return@tryUpdate latest
                latest.copy(assistants = latest.assistants.filterNot { it.id == assistant.id })
            }
            if (!saved) return@launch
            clearRetainedPromptConflicts(assistant.id)
            cleanupAssistantFiles(removed ?: return@launch)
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
                val copiedAssistant = source.copy(
                    id = kotlin.uuid.Uuid.random(),
                    name = "${source.name} (Clone)",
                    avatar = if (source.avatar is Avatar.Image) Avatar.Dummy else source.avatar,
                    subagents = source.subagents.forNewAssistant(),
                ).withClonedDistillMetadata(source)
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
