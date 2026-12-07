package me.rerere.rikkihub.ui.pages.extensions.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkihub.data.ai.tools.WorkspacePersistentBashSessionManager
import me.rerere.rikkihub.data.ai.tools.BookPromptLanguage
import me.rerere.rikkihub.data.db.entity.CodemodeApprovalPolicy
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceEnvItem
import me.rerere.rikkihub.data.workspace.WorkspaceEnvMirror
import me.rerere.rikkihub.data.workspace.WorkspaceEnvSetupService
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteDraft
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteService
import me.rerere.rikkihub.data.workspace.defaultRootfsUrl
import me.rerere.workspace.ssh.SshProbeResult
import me.rerere.workspace.ssh.SshSecret
import java.util.Locale

class WorkspaceVM(
    private val repository: WorkspaceRepository,
    private val terminalSessionManager: WorkspaceTerminalSessionManager,
    private val persistentBashSessionManager: WorkspacePersistentBashSessionManager,
    private val envSetupService: WorkspaceEnvSetupService,
    private val remoteService: WorkspaceRemoteService,
) : ViewModel() {
    val workspaces = repository.listFlow()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    val remoteConfigs = remoteService.observeAllConfigs()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyMap())

    val lastEnvMirror: WorkspaceEnvMirror get() = envSetupService.lastMirror

    /** [envMirror] non-null: install the rootfs right away and run the default environment setup on it. */
    fun create(
        name: String,
        mode: WorkspaceMode,
        envMirror: WorkspaceEnvMirror? = null,
        codemodeMode: CodemodeMode = CodemodeMode.OFF,
        codemodeApproval: CodemodeApprovalPolicy = CodemodeApprovalPolicy.FOLLOW_TOOLS,
    ) {
        viewModelScope.launch {
            val language = if (Locale.getDefault().language == "zh") BookPromptLanguage.ZH else BookPromptLanguage.EN
            val workspace = runCatching {
                repository.create(
                    name = name,
                    mode = mode,
                    bookPromptLanguage = language,
                    codemodeMode = codemodeMode,
                    codemodeApproval = codemodeApproval,
                )
            }.getOrNull() ?: return@launch
            if (envMirror != null) {
                runCatching {
                    envSetupService.installRootfsThenSetup(workspace.id, defaultRootfsUrl(), WorkspaceEnvItem.DEFAULT, envMirror)
                }
            }
        }
    }

    suspend fun testAndBrowseRemote(
        draft: WorkspaceRemoteDraft,
        secret: SshSecret?,
        browsePath: String?,
        acceptNew: Boolean,
        acceptChangedFingerprint: String?,
    ): SshProbeResult = remoteService.testAndBrowse(
        workspaceId = null,
        draft = draft,
        secretInput = secret,
        browsePath = browsePath,
        acceptNewHostKey = acceptNew,
        acceptChangedFingerprint = acceptChangedFingerprint,
    )

    suspend fun createRemote(
        name: String,
        mode: WorkspaceMode,
        draft: WorkspaceRemoteDraft,
        secret: SshSecret,
        codemodeMode: CodemodeMode = CodemodeMode.OFF,
        codemodeApproval: CodemodeApprovalPolicy = CodemodeApprovalPolicy.FOLLOW_TOOLS,
    ): WorkspaceEntity {
        val language = if (Locale.getDefault().language == "zh") BookPromptLanguage.ZH else BookPromptLanguage.EN
        return remoteService.createRemoteWorkspace(name, mode, draft, secret, language, codemodeMode, codemodeApproval)
    }

    fun rename(workspace: WorkspaceEntity, name: String) {
        viewModelScope.launch {
            runCatching { repository.rename(workspace.id, name) }
        }
    }

    fun delete(workspace: WorkspaceEntity) {
        viewModelScope.launch {
            envSetupService.cancel(workspace.id)
            terminalSessionManager.closeWorkspace(workspace.root)
            persistentBashSessionManager.closeWorkspace(workspace.id)
            // Credential & SSH pool cleanup runs inside repository.delete() AFTER gate/closer succeed and DB commits.
            repository.delete(workspace.id)
        }
    }
}
