package me.rerere.rikkihub.ui.pages.extensions.workspace

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import me.rerere.rikkihub.data.ai.tools.WorkspacePersistentBashSessionManager
import me.rerere.rikkihub.data.ai.tools.BookPromptLanguage
import me.rerere.rikkihub.data.db.entity.CodemodeApprovalPolicy
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.CacheCleanScope
import me.rerere.rikkihub.data.workspace.RootfsInstallAlreadyRunningException
import me.rerere.rikkihub.data.workspace.RootfsInstallState
import me.rerere.rikkihub.data.workspace.SharedRuntimeSnapshot
import me.rerere.rikkihub.data.workspace.WorkspaceEnvItem
import me.rerere.rikkihub.data.workspace.WorkspaceEnvMirror
import me.rerere.rikkihub.data.workspace.WorkspaceEnvSetupService
import me.rerere.rikkihub.data.workspace.WorkspaceEnvStatus
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteDraft
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteService
import me.rerere.rikkihub.data.workspace.WorkspaceRootfsInstallService
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeManager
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
    private val runtimeManager: WorkspaceRuntimeManager,
    private val rootfsInstallService: WorkspaceRootfsInstallService,
) : ViewModel() {
    val workspaces = repository.listFlow()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyList())

    val remoteConfigs = remoteService.observeAllConfigs()
        .stateIn(viewModelScope, SharingStarted.Lazily, emptyMap())

    val sharedRuntime = runtimeManager.sharedRuntimeState
        .stateIn(viewModelScope, SharingStarted.Eagerly, SharedRuntimeSnapshot())

    val storageStats = runtimeManager.storageStats
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val sharedInstallProgress = rootfsInstallService.states
        .map { it[WorkspaceRuntimeIds.RUNTIME_KEY_SHARED]?.takeIf { s -> s.installing }?.toProgress() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _sharedActionError = MutableStateFlow<String?>(null)
    val sharedInstallError = combine(rootfsInstallService.states, _sharedActionError) { states, actionErr ->
        actionErr ?: states[WorkspaceRuntimeIds.RUNTIME_KEY_SHARED]
            ?.takeIf { it.status == RootfsInstallState.STATUS_FAILED }?.error
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val sharedEnvSetup = envSetupService.states
        .map { it[WorkspaceRuntimeIds.RUNTIME_KEY_SHARED] }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val sharedEnvStatus = envSetupService.envStatuses
        .map { it[WorkspaceRuntimeIds.RUNTIME_KEY_SHARED] }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _runtimeBusy = MutableStateFlow(false)
    val runtimeBusy = _runtimeBusy.asStateFlow()

    private val _cleanedFreedBytes = MutableStateFlow<Long?>(null)
    val cleanedFreedBytes = _cleanedFreedBytes.asStateFlow()

    val lastEnvMirror: WorkspaceEnvMirror get() = envSetupService.lastMirror

    init {
        viewModelScope.launch {
            runCatching { runtimeManager.refreshSharedSnapshot() }
            runtimeManager.refreshStorageStatsAsync()
        }
    }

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
            if (envMirror != null && mode != WorkspaceMode.BOOK) {
                runCatching {
                    if (workspace.isSharedRuntime) {
                        if (!runtimeManager.isSharedReady()) {
                            envSetupService.installSharedThenSetup(items = WorkspaceEnvItem.DEFAULT, mirror = envMirror)
                        } else {
                            envSetupService.startShared(WorkspaceEnvItem.DEFAULT, envMirror)
                        }
                    } else {
                        envSetupService.installRootfsThenSetup(
                            workspace.id,
                            defaultRootfsUrl(mirror = envMirror),
                            WorkspaceEnvItem.DEFAULT,
                            envMirror,
                        )
                    }
                }
            }
        }
    }

    fun installShared(mirror: WorkspaceEnvMirror, customUrl: String? = null, setupEnv: Boolean = false) {
        viewModelScope.launch {
            _sharedActionError.value = null
            val url = customUrl?.trim()?.takeIf { it.isNotEmpty() } ?: defaultRootfsUrl(mirror = mirror)
            if (setupEnv) {
                envSetupService.dismissShared()
                runCatching {
                    envSetupService.installSharedThenSetup(url = url, items = WorkspaceEnvItem.DEFAULT, mirror = mirror)
                }.onFailure { _sharedActionError.value = it.message }
                return@launch
            }
            rootfsInstallService.dismissShared()
            try {
                rootfsInstallService.startShared(url = url, mirror = mirror)
            } catch (_: RootfsInstallAlreadyRunningException) {
                // already running
            } catch (t: Throwable) {
                _sharedActionError.value = t.message
            }
        }
    }

    fun cancelSharedInstall() {
        rootfsInstallService.cancelShared()
    }

    fun dismissSharedError() {
        _sharedActionError.value = null
        rootfsInstallService.dismissShared()
    }

    fun uninstallShared() {
        viewModelScope.launch {
            _runtimeBusy.value = true
            _sharedActionError.value = null
            try {
                rootfsInstallService.cancelShared()
                runtimeManager.uninstallShared()
            } catch (t: Throwable) {
                _sharedActionError.value = t.message
            } finally {
                _runtimeBusy.value = false
            }
        }
    }

    fun promoteToShared(workspaceId: String) {
        viewModelScope.launch {
            _runtimeBusy.value = true
            _sharedActionError.value = null
            try {
                runtimeManager.promoteWorkspaceToShared(workspaceId)
            } catch (t: Throwable) {
                _sharedActionError.value = t.message
            } finally {
                _runtimeBusy.value = false
            }
        }
    }

    fun cleanSharedCache(scope: CacheCleanScope) {
        viewModelScope.launch {
            _runtimeBusy.value = true
            _sharedActionError.value = null
            try {
                _cleanedFreedBytes.value = runtimeManager.cleanCache(scope)
            } catch (t: Throwable) {
                _sharedActionError.value = t.message
            } finally {
                _runtimeBusy.value = false
            }
        }
    }

    fun cleanOrphanIsolatedDir(workspaceId: String) {
        viewModelScope.launch {
            _runtimeBusy.value = true
            _sharedActionError.value = null
            try {
                _cleanedFreedBytes.value = runtimeManager.cleanOrphanIsolatedDir(workspaceId)
            } catch (t: Throwable) {
                _sharedActionError.value = t.message
            } finally {
                _runtimeBusy.value = false
            }
        }
    }

    fun consumeCleanedFreedBytes() {
        _cleanedFreedBytes.value = null
    }

    fun updateSharedSettings(shellCompatibilityMode: Boolean? = null, mirror: WorkspaceEnvMirror? = null) {
        viewModelScope.launch {
            runCatching { runtimeManager.updateSharedSettings(shellCompatibilityMode, mirror) }
        }
    }

    fun refreshSharedEnvStatus() {
        viewModelScope.launch {
            if (runtimeManager.isSharedReady()) {
                runCatching { envSetupService.checkShared() }
            }
        }
    }

    fun startSharedEnvSetup(items: Set<WorkspaceEnvItem>, mirror: WorkspaceEnvMirror) {
        envSetupService.dismissShared()
        runCatching { envSetupService.startShared(items, mirror) }
            .onFailure { _sharedActionError.value = it.message }
    }

    fun cancelSharedEnvSetup() = envSetupService.cancel(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED)

    fun dismissSharedEnvSetup() = envSetupService.dismissShared()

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
            if (!workspace.isSharedRuntime) {
                envSetupService.cancel(workspace.id)
            }
            terminalSessionManager.closeWorkspace(workspace.root)
            persistentBashSessionManager.closeWorkspaceAndAwait(workspace.id)
            // Credential & SSH pool cleanup runs inside repository.delete() AFTER gate/closer succeed and DB commits.
            repository.delete(workspace.id)
        }
    }
}
