package me.rerere.rikkihub.ui.pages.extensions.workspace

import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.catch
import me.rerere.rikkihub.data.repository.SubagentPresetRepository
import me.rerere.rikkihub.ui.pages.setting.subagent.SubagentLibraryUiState
import me.rerere.rikkihub.ui.pages.setting.subagent.subagentBindingBlock
import me.rerere.rikkihub.ui.pages.setting.subagent.subagentBindingBlockResource
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPreset
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPresets
import me.rerere.rikkihub.data.ai.tools.SubagentPresetConflictException
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import me.rerere.rikkihub.data.workspace.RootfsInstallAlreadyRunningException
import me.rerere.rikkihub.data.workspace.RootfsInstallState
import me.rerere.rikkihub.data.workspace.WORKSPACE_FILE_SNAPSHOT_MAX_DEPTH
import me.rerere.rikkihub.data.workspace.WorkspaceEnvItem
import me.rerere.rikkihub.data.workspace.WorkspaceEnvMirror
import me.rerere.rikkihub.data.workspace.WorkspaceEnvSetupService
import me.rerere.rikkihub.data.workspace.WorkspaceEnvStatus
import me.rerere.rikkihub.data.workspace.WorkspaceRootfsInstallService
import me.rerere.rikkihub.data.workspace.WorkspaceSandboxDraft
import me.rerere.rikkihub.data.workspace.WorkspaceSandboxService
import me.rerere.rikkihub.data.workspace.WorkspaceSandboxStatusSnapshot
import me.rerere.workspace.sandbox.SandboxConfigMissingException
import me.rerere.workspace.sandbox.SandboxLostException
import me.rerere.workspace.sandbox.SandboxNotCreatedException
import me.rerere.workspace.sandbox.SandboxPausedException
import me.rerere.workspace.sandbox.SandboxStatus
import me.rerere.workspace.ssh.WorkspaceBackendKind
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import android.webkit.MimeTypeMap
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolEnablement
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.files.FileManagerSource
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.utils.JsonInstant
import android.content.Context
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.WorkspaceFileOperationException
import me.rerere.workspace.WorkspaceTransferMode
import me.rerere.workspace.WorkspaceTransferResult
import me.rerere.rikkihub.data.repository.WorkspaceTransferWorkspaceNotFoundException
import kotlinx.coroutines.Job

internal data class SandboxResetFailure(
    val sandboxId: String,
    val message: String,
)

class WorkspaceDetailVM(
    private val id: String,
    private val repository: WorkspaceRepository,
    private val subagentPresetRepository: SubagentPresetRepository,
    private val rootfsInstallService: WorkspaceRootfsInstallService,
    private val envSetupService: WorkspaceEnvSetupService,
    private val context: Context,
    private val remoteService: me.rerere.rikkihub.data.workspace.WorkspaceRemoteService,
    private val localConversion: me.rerere.rikkihub.data.workspace.WorkspaceLocalConversion,
    private val sandboxService: WorkspaceSandboxService,
) : ViewModel() {

    private val _state = MutableStateFlow(WorkspaceDetailState())
    val state = _state.asStateFlow()

    val remoteStatus = remoteService.observeStatus(id)
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val sandboxStatus = sandboxService.observeStatus(id)
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _sandboxActionBusy = MutableStateFlow(false)
    val sandboxActionBusy = _sandboxActionBusy.asStateFlow()

    private val _sandboxActionError = MutableStateFlow<String?>(null)
    val sandboxActionError = _sandboxActionError.asStateFlow()

    private val _sandboxResetFailure = MutableStateFlow<SandboxResetFailure?>(null)
    internal val sandboxResetFailure = _sandboxResetFailure.asStateFlow()

    fun dismissSandboxResetFailure() {
        _sandboxResetFailure.value = null
    }

    fun refreshSandboxStatus() {
        if (_sandboxActionBusy.value) return
        viewModelScope.launch {
            _sandboxActionBusy.value = true
            _sandboxActionError.value = null
            try {
                sandboxService.getStatus(id, refreshRemote = true)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _sandboxActionError.value = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            } finally {
                _sandboxActionBusy.value = false
            }
        }
    }

    suspend fun testSandboxConnection(
        draft: WorkspaceSandboxDraft,
        apiKeyInput: String?,
    ) {
        sandboxService.testConnection(
            workspaceId = id,
            draft = draft,
            apiKeyInput = apiKeyInput,
        )
    }

    suspend fun saveSandboxConfig(
        draft: WorkspaceSandboxDraft,
        apiKeyInput: String?,
        resetActiveSandbox: Boolean,
        forceClearLocalWithoutKill: Boolean = false,
        expectedResetSandboxId: String? = null,
    ) {
        sandboxService.saveConfig(
            workspaceId = id,
            draft = draft,
            apiKeyInput = apiKeyInput,
            resetActiveSandbox = resetActiveSandbox,
            forceClearLocalWithoutKill = forceClearLocalWithoutKill,
            expectedResetSandboxId = expectedResetSandboxId,
        )
        _sandboxActionError.value = null
        _sandboxResetFailure.value = null
    }

    fun pauseSandbox() {
        if (_sandboxActionBusy.value) return
        viewModelScope.launch {
            _sandboxActionBusy.value = true
            _sandboxActionError.value = null
            try {
                sandboxService.pause(id)
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _sandboxActionError.value = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
            } finally {
                _sandboxActionBusy.value = false
            }
        }
    }

    fun resetSandbox(
        expectedSandboxId: String? = null,
        forceClearLocalWithoutKill: Boolean = false,
    ) {
        if (_sandboxActionBusy.value) return
        val originSandboxId = expectedSandboxId?.trim()?.takeIf { it.isNotEmpty() }
            ?: sandboxStatus.value?.config?.sandboxId?.trim()?.takeIf { it.isNotEmpty() }
        viewModelScope.launch {
            _sandboxActionBusy.value = true
            _sandboxActionError.value = null
            _sandboxResetFailure.value = null
            try {
                sandboxService.reset(
                    workspaceId = id,
                    forceClearLocalWithoutKill = forceClearLocalWithoutKill,
                    expectedSandboxId = originSandboxId,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                _sandboxActionError.value = msg
                val currentSandboxId = sandboxStatus.value?.config?.sandboxId?.trim()?.takeIf { it.isNotEmpty() }
                if (!forceClearLocalWithoutKill && originSandboxId != null && currentSandboxId == originSandboxId) {
                    _sandboxResetFailure.value = SandboxResetFailure(
                        sandboxId = originSandboxId,
                        message = msg,
                    )
                }
            } finally {
                _sandboxActionBusy.value = false
            }
        }
    }

    fun clearSandboxUncertainCreate() {
        sandboxService.clearUncertainCreate(id)
        _sandboxActionError.value = null
    }

    fun wakeAndRefreshSandboxFiles() {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch { loadEntries(allowWakeSandbox = true) }
    }

    suspend fun testAndBrowseRemote(
        draft: me.rerere.rikkihub.data.workspace.WorkspaceRemoteDraft,
        secret: me.rerere.workspace.ssh.SshSecret?,
        browsePath: String?,
        acceptNew: Boolean,
        acceptChangedFingerprint: String?,
    ) = remoteService.testAndBrowse(
        workspaceId = id,
        draft = draft,
        secretInput = secret,
        browsePath = browsePath,
        acceptNewHostKey = acceptNew,
        acceptChangedFingerprint = acceptChangedFingerprint,
    )

    suspend fun saveRemote(
        draft: me.rerere.rikkihub.data.workspace.WorkspaceRemoteDraft,
        secret: me.rerere.workspace.ssh.SshSecret?,
    ) {
        remoteService.saveAndEnable(id, draft, secret)
    }

    suspend fun unbindRemote() {
        val disabled = remoteService.disableRemote(id, clearCredentials = false)
        check(disabled) { "Workspace not found: $id" }
    }

    /** This workspace's conversion or sync-back task (service-level: it keeps running when the page is left). */
    val localTransfer = localConversion.states.map { it[id] }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Converted to local and able to sync back: re-checked whenever the workspace row or the task changes. */
    val hasConversionBaseline = combine(repository.getByIdFlow(id), localConversion.states.map { it[id]?.status }) { ws, _ -> ws }
        .map { ws -> ws != null && withContext(Dispatchers.IO) { localConversion.hasBaseline(ws) } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Not bound and `files/` has content: binding would hide it, so the panel says the files stay on the phone. */
    val unboundLocalFiles = repository.getByIdFlow(id)
        .map { ws -> ws != null && withContext(Dispatchers.IO) { localConversion.hasUnboundLocalFiles(ws) } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    suspend fun conversionPreflight() = localConversion.preflight(id)

    fun startConversion(excludeNodeModules: Boolean) = runTransferStart { localConversion.startConversion(id, excludeNodeModules) }

    suspend fun hasLocalChangesSinceConversion() = localConversion.hasLocalChanges(id)

    suspend fun previewPushback(mode: me.rerere.workspace.ssh.PushbackMode) = localConversion.previewPushback(id, mode)

    fun startPushback(previewId: String, unchecked: Set<String>) =
        runTransferStart { localConversion.startPushback(id, previewId, unchecked) }

    suspend fun reconnectToPc(discardLocalCopy: Boolean) = localConversion.reconnect(id, discardLocalCopy)

    fun cancelLocalTransfer() = localConversion.cancel(id)

    fun abandonConversion() {
        viewModelScope.launch { localConversion.abandonConversion(id) }
    }

    fun dismissLocalTransfer() = localConversion.clearFinished(id)

    private fun runTransferStart(start: () -> Unit) {
        try {
            start()
        } catch (e: IllegalStateException) {
            _settingsError.value = if (e is me.rerere.rikkihub.data.workspace.WorkspaceTransferAlreadyRunningException) {
                context.getString(R.string.workspace_transfer_already_running)
            } else {
                e.message.orEmpty()
            }
        }
    }

    private val runtimeKeyFlow = repository.getByIdFlow(id)
        .map { ws ->
            if (ws?.isSharedRuntime == true) me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.RUNTIME_KEY_SHARED
            else id
        }
        .distinctUntilChanged()

    // Rootfs 安装在服务级跑（App/Web 共用，离开页面不中断），按 runtimeKey 动态订阅共享或独立任务。
    val installProgress = combine(rootfsInstallService.states, runtimeKeyFlow) { states, key ->
        states[key]?.takeIf { it.installing }?.toProgress()
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _installStartError = MutableStateFlow<String?>(null)
    val installError = combine(rootfsInstallService.states, runtimeKeyFlow, _installStartError) { states, key, startError ->
        startError ?: states[key]?.takeIf { it.status == RootfsInstallState.STATUS_FAILED }?.error
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val _settingsError = MutableStateFlow<String?>(null)
    val settingsError = _settingsError.asStateFlow()

    /** This workspace's (or global shared runtime's) one-click environment setup run. */
    val envSetup = combine(envSetupService.states, runtimeKeyFlow) { states, key ->
        states[key]
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** What the READY rootfs already has; null until checked (or while not READY). */
    private val _envStatus = MutableStateFlow<WorkspaceEnvStatus?>(null)
    val envStatus = _envStatus.asStateFlow()

    val sharedRuntimeState = repository.sharedRuntimeManager()?.sharedRuntimeState
        ?: MutableStateFlow(me.rerere.rikkihub.data.workspace.SharedRuntimeSnapshot())

    val storageStats = repository.sharedRuntimeManager()?.storageStats
        ?: MutableStateFlow(null)

    private val _runtimeModeBusy = MutableStateFlow(false)
    val runtimeModeBusy = _runtimeModeBusy.asStateFlow()

    val lastEnvMirror: WorkspaceEnvMirror get() = envSetupService.lastMirror

    private val _subagentPresetEditor = MutableStateFlow(WorkspaceSubagentPresetEditorState())
    val subagentPresetEditor = _subagentPresetEditor.asStateFlow()
    private val _subagentPresetBusy = MutableStateFlow(false)
    val subagentPresetBusy = _subagentPresetBusy.asStateFlow()
    val subagentPresetWorkspaces = repository.listFlow().stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList(),
    )

    private val _subagentLibrary = MutableStateFlow(SubagentLibraryUiState())
    val subagentLibrary = _subagentLibrary.asStateFlow()
    private var observingSubagentLibrary = false

    fun reloadSubagentLibrary() {
        if (observingSubagentLibrary) return
        observingSubagentLibrary = true
        _subagentLibrary.update { it.copy(loading = true, error = null, errorDetail = null) }
        viewModelScope.launch {
            try {
                subagentPresetRepository.libraryFlow().catch { error ->
                    if (error is CancellationException) throw error
                    _subagentLibrary.update { it.copy(loading = false, presets = null,
                        error = R.string.subagent_library_page_load_failed, errorDetail = error.message) }
                }.collect { library ->
                    _subagentLibrary.update { it.copy(loading = false, presets = library.presets, corrupt = library.corrupt,
                        error = it.error.takeUnless { error -> error == R.string.subagent_library_page_load_failed },
                        errorDetail = it.errorDetail.takeUnless { _ -> it.error == R.string.subagent_library_page_load_failed }) }
                }
            } finally { observingSubagentLibrary = false }
        }
    }

    fun setLibraryPresetEnabled(preset: WorkspaceSubagentPreset, enabled: Boolean) {
        val library = _subagentLibrary.value
        if (library.busy || library.loading || library.corrupt || library.presets == null) return
        val workspace = state.value.workspace ?: return
        val block = if (enabled) subagentBindingBlock(preset, workspace) else null
        if (block != null) {
            _subagentLibrary.update { it.copy(error = subagentBindingBlockResource(block), errorDetail = null) }
            return
        }
        _subagentLibrary.update { it.copy(busy = true, error = null, errorDetail = null) }
        viewModelScope.launch {
            try {
                subagentPresetRepository.setWorkspaceEnabled(id, preset.id, enabled, preset.version)
            } catch (error: CancellationException) {
                throw error
            } catch (error: SubagentPresetConflictException) {
                _subagentLibrary.update { it.copy(error = R.string.subagent_library_page_binding_conflict, errorDetail = error.message) }
            } catch (error: Throwable) {
                _subagentLibrary.update { it.copy(error = R.string.workspace_subagent_preset_save_failed, errorDetail = error.message) }
            } finally { _subagentLibrary.update { it.copy(busy = false) } }
        }
    }

    private fun refuseLinkedPreset(preset: WorkspaceSubagentPreset): Boolean {
        if (preset.libraryPresetId == null) return false
        _settingsError.value = context.getString(R.string.subagent_library_page_linked_notice)
        return true
    }


    private val fileCreation = WorkspaceFileCreation()
    val fileCreationState = fileCreation.state
    fun dismissFileCreationError() = fileCreation.dismissError()

    fun openCreatedFile(event: WorkspaceCreatedFile, open: (WorkspaceNewFileRequest) -> Unit) =
        fileCreation.open(event, open)

    fun createFile(request: WorkspaceNewFileRequest): Boolean {
        if (request.target.workspaceId != id || request.target.mountId != null ||
            (!request.isDirectory && request.target.area != WorkspaceStorageArea.FILES) ||
            state.value.isTransferring
        ) return false
        if (!fileCreation.begin(request)) return false // Synchronous double-tap admission.
        viewModelScope.launch {
            try {
                if (request.isDirectory) repository.createDirectory(id, request.target.area, request.path)
                else repository.createFile(id, request.path)
                fileCreation.created(request)
                refresh()
            } catch (error: CancellationException) {
                // IO cancellation may follow a successful disk write; never retry by overwriting.
                fileCreation.failed(WorkspaceCreateError.INTERRUPTED)
                refresh()
                throw error
            } catch (error: Exception) {
                fileCreation.failed(
                    if (error is me.rerere.rikkihub.data.workspace.WorkspaceGateException) {
                        WorkspaceCreateError.UNAVAILABLE
                    } else workspaceCreateError(error),
                )
            } finally {
                fileCreation.finish()
            }
        }
        return true
    }

    fun dismissSettingsError() {
        _settingsError.value = null
    }

    @Volatile
    private var currentTopology: WorkspaceBrowserTopology? = null
    internal var importSource = kotlin.uuid.Uuid.random().toString()
        private set
    private var refreshJob: Job? = null
    private val refreshSeq = java.util.concurrent.atomic.AtomicLong(0L)
    private var envCheckJob: Job? = null
    private val envCheckSeq = java.util.concurrent.atomic.AtomicLong(0L)

    init {
        // Rootfs 就绪或一次配置跑完后重新检测已装的环境项（仅本地工作区，绑定远程时立即取消并清空）
        viewModelScope.launch {
            combine(
                repository.getByIdFlow(id),
                envSetup.map { it?.active == true },
            ) { workspace, running -> shouldCheckWorkspaceEnv(workspace, running) }
                .distinctUntilChanged()
                .collect { checkable ->
                    if (checkable) {
                        refreshEnvStatus()
                    } else {
                        envCheckSeq.incrementAndGet()
                        envCheckJob?.cancel()
                        envCheckJob = null
                        _envStatus.value = null
                    }
                }
        }
        // 装完（不论哪一端发起）只在浏览 LINUX 区时刷新文件列表，不打断 FILES 区
        viewModelScope.launch {
            installProgress
                .map { it != null }
                .distinctUntilChanged()
                .drop(1)
                .collect { installing ->
                    if (!installing && _state.value.area == WorkspaceStorageArea.LINUX) refresh()
                }
        }
        // 统一观察工作区实体与远程/云沙箱配置，避免首帧占位 null 误重置目录，并在切远程/换机/切模式时单飞刷新
        viewModelScope.launch {
            combine(
                repository.getByIdFlow(id),
                remoteService.observeStatus(id),
                sandboxService.observeStatus(id),
            ) { workspace, status, sandbox -> Triple(workspace, status, sandbox) }.collect { (workspace, status, sandbox) ->
                val prevTopology = currentTopology
                val nextTopology = workspace?.let { ws ->
                    WorkspaceBrowserTopology(
                        backendKind = ws.backendKind,
                        remoteEnabled = ws.remoteEnabled,
                        host = if (ws.isSsh) status?.config?.host else null,
                        port = if (ws.isSsh) status?.config?.port else null,
                        username = if (ws.isSsh) status?.config?.username else null,
                        remotePath = if (ws.isSsh) status?.config?.remotePath else null,
                        configUpdatedAt = if (ws.isSandbox) sandbox?.config?.updatedAt else status?.config?.updatedAt,
                        sandboxId = if (ws.isSandbox) sandbox?.config?.sandboxId else null,
                        sandboxWorkspaceDir = if (ws.isSandbox) sandbox?.config?.workspaceDir else null,
                        linuxRuntimeId = ws.linuxRuntimeId,
                        shellReady = ws.shellReady,
                    )
                }
                val prior = _state.value.workspace
                if (prevTopology != null && (nextTopology == null || !prevTopology.sameLocationTarget(nextTopology) ||
                        prevTopology.linuxRuntimeId != nextTopology.linuxRuntimeId || prior?.root != workspace.root ||
                        prior.createdAt != workspace.createdAt)
                ) importSource = kotlin.uuid.Uuid.random().toString()
                currentTopology = nextTopology
                var action = WorkspaceBrowserRefreshAction.NONE
                _state.update { current ->
                    action = resolveWorkspaceBrowserUpdate(
                        previousTopology = prevTopology,
                        nextTopology = nextTopology,
                        currentArea = current.area,
                        currentPath = current.path,
                    )
                    when (action) {
                        WorkspaceBrowserRefreshAction.RESET_TO_FILES_ROOT -> current.copy(
                            workspace = workspace,
                            area = if (workspace?.remoteEnabled == true) WorkspaceStorageArea.FILES else current.area,
                            path = "",
                            entries = emptyList(),
                            error = null,
                        )
                        WorkspaceBrowserRefreshAction.REFRESH_IN_PLACE,
                        WorkspaceBrowserRefreshAction.NONE,
                        -> current.copy(workspace = workspace)
                    }
                }
                if (action != WorkspaceBrowserRefreshAction.NONE) {
                    refresh()
                }
                _subagentPresetEditor.update { editor ->
                    val draft = editor.draft
                    if (draft == null || draft.workspaceId != null) editor else editor.copy(
                        conflict = editor.conflict || workspaceSubagentPresetDraftConflict(
                            draft, workspace?.let { WorkspaceSubagentPresets.tryParse(it.subagentPresets) },
                        ),
                    )
                }
            }
        }
        viewModelScope.launch {
            repository.listFlow().collect { workspaces ->
                _subagentPresetEditor.update { editor ->
                    val draft = editor.draft ?: return@update editor
                    val targetId = draft.workspaceId ?: return@update editor
                    editor.copy(
                        conflict = editor.conflict || workspaceSubagentPresetDraftConflict(
                            draft, workspaces.firstOrNull { it.id == targetId }
                                ?.let { WorkspaceSubagentPresets.tryParse(it.subagentPresets) },
                        ),
                    )
                }
            }
        }
        reloadSubagentLibrary()
    }

    fun selectArea(area: WorkspaceStorageArea) {
        if (state.value.workspace?.remoteEnabled == true && area == WorkspaceStorageArea.LINUX) return
        _state.update {
            it.copy(
                area = area,
                path = "",
                entries = emptyList(),
                error = null,
            )
        }
        refresh()
    }

    fun open(entry: WorkspaceFileEntry) {
        if (!entry.isDirectory) return
        _state.update { it.copy(path = entry.path, entries = emptyList(), error = null) }
        refresh()
    }

    private var initialDirectoryApplied = false

    /** Starts this browser at [path] in [area] once (the editor's reference side opens at the main file's folder). */
    fun openDirectoryOnce(area: WorkspaceStorageArea, path: String) {
        if (initialDirectoryApplied) return
        initialDirectoryApplied = true
        val remote = state.value.workspace?.remoteEnabled == true
        val effectiveArea = if (remote && area == WorkspaceStorageArea.LINUX) WorkspaceStorageArea.FILES else area
        val effectivePath = if (remote && area == WorkspaceStorageArea.LINUX) "" else path
        if (state.value.area == effectiveArea && state.value.path == effectivePath) return
        _state.update { it.copy(area = effectiveArea, path = effectivePath, entries = emptyList(), error = null) }
        if (currentTopology != null) refresh()
    }

    fun goUp() {
        val path = state.value.path
        if (path.isBlank()) return
        _state.update {
            it.copy(
                path = path.substringBeforeLast('/', missingDelimiterValue = ""),
                entries = emptyList(),
                error = null,
            )
        }
        refresh()
    }

    fun refresh() {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch { loadEntries(allowWakeSandbox = false) }
    }

    /** 列当前目录；会清掉 error，所以要在它之后再写结果提示；按请求序号+拓扑校验防止旧结果覆盖新端点 */
    private suspend fun loadEntries(allowWakeSandbox: Boolean = false) {
        val seq = refreshSeq.incrementAndGet()
        val expectedTopology = currentTopology
        val ws = state.value.workspace
        if (ws?.isSandbox == true && !allowWakeSandbox) {
            val cachedSnap = sandboxStatus.value ?: sandboxService.getStatus(id, refreshRemote = false)
            if (cachedSnap == null || cachedSnap.needsConfiguration) {
                _state.update {
                    it.copy(
                        entries = emptyList(),
                        loading = false,
                        sandboxPausedAwaitingWake = false,
                        error = context.getString(R.string.workspace_sandbox_needs_config_notice),
                    )
                }
                return
            }
            if (cachedSnap.config.sandboxId.isNullOrBlank()) {
                // Lazy create: browsing an uncreated cloud sandbox must not start a billable instance.
                _state.update {
                    it.copy(
                        entries = emptyList(),
                        loading = false,
                        sandboxPausedAwaitingWake = false,
                        error = null,
                    )
                }
                return
            }
        }
        _state.update { it.copy(loading = true, error = null, sandboxPausedAwaitingWake = false) }
        val (area, path) = state.value.let { it.area to it.path }
        runCatching {
            if (allowWakeSandbox) {
                repository.listFiles(id = id, area = area, path = path)
            } else {
                repository.listFilesWithoutWake(id = id, area = area, path = path)
            }
        }.onSuccess { entries ->
            if (refreshSeq.get() != seq || currentTopology != expectedTopology) return
            _state.update { state ->
                if (state.area != area || state.path != path) return@update state
                state.copy(entries = entries, loading = false, sandboxPausedAwaitingWake = false)
            }
        }.onFailure { error ->
            if (error is CancellationException) throw error
            if (refreshSeq.get() != seq || currentTopology != expectedTopology) return
            val isNotCreated = error is SandboxNotCreatedException || error.cause is SandboxNotCreatedException
            val isPaused = error is SandboxPausedException || error.cause is SandboxPausedException
            val isLost = error is SandboxLostException || error.cause is SandboxLostException
            val isMissingConfig = error is SandboxConfigMissingException || error.cause is SandboxConfigMissingException
            _state.update { state ->
                if (state.area != area || state.path != path) return@update state
                state.copy(
                    entries = emptyList(),
                    loading = false,
                    sandboxPausedAwaitingWake = isPaused,
                    error = when {
                        isNotCreated || isPaused -> null
                        isLost -> context.getString(R.string.workspace_sandbox_lost_files_notice)
                        isMissingConfig -> context.getString(R.string.workspace_sandbox_needs_config_notice)
                        else -> error.message ?: context.getString(R.string.workspace_files_load_failed)
                    },
                )
            }
        }
    }

    fun delete(entry: WorkspaceFileEntry) {
        viewModelScope.launch {
            runCatching {
                repository.deleteFile(
                    id = id,
                    area = state.value.area,
                    path = entry.path,
                    recursive = entry.isDirectory,
                )
            }.onSuccess {
                refresh()
            }.onFailure { error ->
                _state.update { it.copy(error = error.message ?: error.javaClass.simpleName) }
            }
        }
    }

    /** 同一文件夹内改名（FILES 区）；新名字含后缀，已存在同名项时失败不覆盖。 */
    fun rename(entry: WorkspaceFileEntry, newName: String) {
        viewModelScope.launch {
            runCatching {
                val parent = entry.path.substringBeforeLast('/', missingDelimiterValue = "")
                repository.moveFile(id, entry.path, if (parent.isEmpty()) newName else "$parent/$newName", overwrite = false)
            }.onSuccess {
                refresh()
            }.onFailure { error ->
                _state.update { it.copy(error = error.message ?: error.javaClass.simpleName) }
            }
        }
    }

    /** 移动/复制面板可选的目标工作区（全部工作区） */
    val transferWorkspaces = repository.listFlow().stateIn(
        viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList(),
    )

    /** 移动/复制面板浏览用: 列 [workspaceId] FILES 区 [path] 下的全部条目（文件夹供进入，名字供重名预告）；对云沙箱绝不自动唤醒。 */
    suspend fun listTransferEntries(workspaceId: String, path: String): List<WorkspaceFileEntry> =
        try {
            repository.listFilesWithoutWake(id = workspaceId, area = WorkspaceStorageArea.FILES, path = path)
        } catch (e: CancellationException) {
            throw e
        } catch (_: SandboxNotCreatedException) {
            emptyList()
        } catch (_: SandboxPausedException) {
            emptyList()
        } catch (_: SandboxLostException) {
            emptyList()
        } catch (_: SandboxConfigMissingException) {
            emptyList()
        }

    private val _extraction = MutableStateFlow<WorkspaceExtractionState?>(null)
    /** 解压对话框/进度；null = 没有进行中的解压 */
    val extraction = _extraction.asStateFlow()
    private var extractionJob: kotlinx.coroutines.Job? = null

    /** 打开解压对话框（先不带密码，需要时对话框再要密码）。 */
    fun requestExtract(entry: WorkspaceFileEntry) {
        if (_extraction.value?.running == true) return
        _extraction.value = WorkspaceExtractionState(entry)
    }

    fun extract(password: String?, nameEncoding: String?) {
        val current = _extraction.value ?: return
        if (current.running) return
        _extraction.value = current.copy(running = true, progress = null, errorCode = null, errorMessage = null)
        extractionJob = viewModelScope.launch {
            try {
                val result = repository.extractArchive(
                    id = id,
                    path = current.entry.path,
                    password = password?.takeIf { it.isNotEmpty() }?.toCharArray(),
                    nameEncoding = nameEncoding,
                ) { progress -> _extraction.update { it?.copy(progress = progress) } }
                _extraction.value = null
                _state.update {
                    it.copy(
                        transferNotice = if (result.skipped > 0) {
                            context.getString(R.string.workspace_extract_done_skipped, result.name, result.skipped)
                        } else {
                            context.getString(R.string.workspace_extract_done, result.name)
                        },
                    )
                }
                refresh()
            } catch (e: CancellationException) {
                _extraction.value = null
                throw e
            } catch (error: Throwable) {
                val code = (error as? me.rerere.workspace.WorkspaceFileOperationException)?.code
                _extraction.update { it?.copy(running = false, progress = null, errorCode = code, errorMessage = error.message) }
            }
        }
    }

    fun cancelExtract() {
        extractionJob?.cancel()
        _extraction.value = null
    }

    fun dismissExtract() {
        if (_extraction.value?.running == true) return
        _extraction.value = null
    }

    private var transferJob: Job? = null

    /**
     * 「移动到 / 复制到」：[entries] 是确认时的快照，放进 [targetWorkspaceId]（可为本工作区）FILES 区的
     * [destinationDir]，保留原名、重名自动改名。与导入/导出/批删互斥；逐项处理，单项失败不影响其余，
     * 结束后先刷新列表再如实报告（刷新会清掉 error，所以顺序不能反）；可取消，已完成的项保留。
     */
    fun transfer(
        entries: List<WorkspaceFileEntry>,
        targetWorkspaceId: String,
        destinationDir: String,
        mode: WorkspaceTransferMode,
    ) {
        val sameWorkspace = targetWorkspaceId == id
        val paths = entries
            .filter { workspaceTransferAllowed(it.path, sameWorkspace, destinationDir, mode) }
            .map { it.path }
        if (paths.isEmpty() || !beginTransfer()) return
        val destination = workspaceTransferDestinationLabel(
            workspaceName = transferWorkspaces.value.firstOrNull { it.id == targetWorkspaceId }?.name,
            sameWorkspace = sameWorkspace,
            dir = destinationDir,
        )
        var finished = 0
        _state.update {
            it.copy(
                canCancelTransfer = true,
                transferTotal = paths.size,
                transferCompleted = 0,
                transferFraction = 0f,
                transferProgressText = transferProgressText(mode, 0, paths.size, 0L, 0L),
            )
        }
        transferJob = viewModelScope.launch {
            var message: Pair<String?, String?> = null to null
            try {
                val result = repository.transferFiles(id, paths, targetWorkspaceId, destinationDir, mode) { progress ->
                    finished = progress.itemIndex
                    _state.update {
                        it.copy(
                            transferCompleted = progress.itemIndex,
                            transferFraction = workspaceTransferFraction(progress),
                            transferProgressText = transferProgressText(
                                mode, progress.itemIndex, progress.itemCount, progress.bytesDone, progress.bytesTotal,
                            ),
                        )
                    }
                }
                message = transferResultMessage(result, mode, destination)
            } catch (error: CancellationException) {
                withContext(NonCancellable) {
                    loadEntries()
                    _state.update {
                        it.copy(
                            error = if (finished == 0) {
                                context.getString(R.string.workspace_transfer_cancelled_none)
                            } else {
                                context.getString(R.string.workspace_transfer_cancelled, finished)
                            },
                        )
                    }
                }
                throw error
            } catch (error: Throwable) {
                message = null to transferRequestErrorText(error)
            } finally {
                transferJob = null
                _state.update {
                    it.copy(
                        isTransferring = false,
                        canCancelTransfer = false,
                        transferProgressText = null,
                        transferFraction = null,
                        transferCompleted = 0,
                        transferTotal = 0,
                    )
                }
            }
            loadEntries()
            _state.update { it.copy(transferNotice = message.first, error = message.second) }
        }
    }

    fun cancelTransfer() {
        transferJob?.cancel()
    }

    /** 完成提示里的去向：本工作区 "/dir"，其它工作区带名字 */
    private fun workspaceTransferDestinationLabel(workspaceName: String?, sameWorkspace: Boolean, dir: String): String {
        val path = "/" + dir.trim('/')
        return if (sameWorkspace || workspaceName == null) path
        else context.getString(R.string.workspace_transfer_destination_other, workspaceName, path)
    }

    private fun transferProgressText(mode: WorkspaceTransferMode, index: Int, count: Int, done: Long, total: Long): String {
        val position = (index + 1).coerceAtMost(count)
        return when (mode) {
            WorkspaceTransferMode.MOVE -> context.getString(R.string.workspace_transfer_progress_move, position, count)
            WorkspaceTransferMode.COPY -> context.getString(
                R.string.workspace_transfer_progress_copy, position, count,
                if (total > 0) (done * 100 / total).toInt() else 0,
            )
        }
    }

    /** (transferNotice, error)：全部成功给提示，有失败给错误卡并逐条列原因 */
    private fun transferResultMessage(
        result: WorkspaceTransferResult,
        mode: WorkspaceTransferMode,
        destination: String,
    ): Pair<String?, String?> {
        val summary = workspaceTransferSummary(result)
        val details = buildString {
            if (summary.renamed > 0) append(context.getString(R.string.workspace_transfer_renamed, summary.renamed))
            if (summary.skippedLinks > 0) append(context.getString(R.string.workspace_transfer_skipped_links, summary.skippedLinks))
        }
        if (summary.failures.isEmpty()) {
            val done = when (mode) {
                WorkspaceTransferMode.MOVE -> context.getString(R.string.workspace_transfer_move_done, summary.succeeded, destination)
                WorkspaceTransferMode.COPY -> context.getString(R.string.workspace_transfer_copy_done, summary.succeeded, destination)
            }
            return (done + details) to null
        }
        val head = when (mode) {
            WorkspaceTransferMode.MOVE -> context.getString(R.string.workspace_move_selection_partial, summary.succeeded, summary.failures.size)
            WorkspaceTransferMode.COPY -> context.getString(R.string.workspace_transfer_copy_partial, summary.succeeded, summary.failures.size)
        }
        val lines = summary.failures.joinToString("\n") { item ->
            "${item.source.substringAfterLast('/')}: ${transferFailureReason(item.errorCode, item.error)}"
        }
        return null to (head + details + "\n" + lines)
    }

    private fun transferFailureReason(code: String?, raw: String?): String = when (code) {
        WorkspaceFileOperationException.FILE_NOT_FOUND -> context.getString(R.string.workspace_transfer_error_not_found)
        WorkspaceFileOperationException.TRANSFER_SAME_LOCATION -> context.getString(R.string.workspace_transfer_error_same_location)
        WorkspaceFileOperationException.TRANSFER_INTO_ITSELF -> context.getString(R.string.workspace_transfer_error_into_itself)
        WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED -> context.getString(R.string.workspace_transfer_error_symlink)
        WorkspaceFileOperationException.NOT_ENOUGH_SPACE -> context.getString(R.string.workspace_transfer_error_no_space)
        WorkspaceFileOperationException.FILE_LOCKED -> context.getString(R.string.workspace_transfer_error_locked)
        WorkspaceFileOperationException.FILE_ALREADY_EXISTS -> context.getString(R.string.workspace_transfer_error_name_taken)
        WorkspaceFileOperationException.PARENT_NOT_FOUND,
        WorkspaceFileOperationException.PARENT_NOT_DIRECTORY -> context.getString(R.string.workspace_transfer_error_target_missing)
        else -> raw?.takeIf { it.isNotBlank() } ?: context.getString(R.string.workspace_transfer_error_failed)
    }

    /** 整次请求失败（目标文件夹或工作区已不存在等），不是逐项失败 */
    private fun transferRequestErrorText(error: Throwable): String = when (error) {
        is WorkspaceTransferWorkspaceNotFoundException -> context.getString(R.string.workspace_transfer_error_workspace_missing)
        is WorkspaceFileOperationException -> transferFailureReason(error.code, error.message)
        else -> error.message?.takeIf { it.isNotBlank() } ?: context.getString(R.string.workspace_transfer_error_failed)
    }

    /**
     * 多选批量删除. [paths] 与 [area] 必须是确认对话框发起时的快照, 这里不读
     * state 的当前目录/选择, 因此确认期间用户切目录或列表刷新不会改目标.
     * 走 beginTransfer 与导入/导出互斥; 单协程内串行删除并等待全部完成才统一刷新.
     * 已删除的条目不可回滚; 部分失败时 error 里如实报告成功/失败数量.
     */
    fun deleteSelection(paths: List<String>, area: WorkspaceStorageArea) {
        if (paths.isEmpty() || !beginTransfer()) return
        viewModelScope.launch {
            try {
                val result = repository.deleteFiles(id = id, area = area, paths = paths)
                when {
                    result.failures.isEmpty() -> _state.update {
                        it.copy(transferNotice = context.getString(R.string.file_manager_deleted, result.deletedCount))
                    }

                    result.deletedCount > 0 -> _state.update {
                        it.copy(
                            error = context.getString(R.string.file_manager_delete_partial, result.deletedCount, result.failures.size) +
                                result.failures.joinToString("; ") { f -> "${f.path} (${f.error})" },
                        )
                    }

                    else -> _state.update {
                        it.copy(
                            error = context.getString(R.string.workspace_files_delete_failed) + " · " +
                                result.failures.joinToString("; ") { f -> "${f.path} (${f.error})" },
                        )
                    }
                }
            } catch (error: CancellationException) {
                // 已删除的条目无法回滚, 但仍要如实告知这是一次被取消的批量删除
                _state.update {
                    it.copy(
                        error = context.getString(R.string.workspace_delete_cancelled),
                    )
                }
                throw error
            } catch (error: Throwable) {
                _state.update { it.copy(error = error.message ?: context.getString(R.string.workspace_files_delete_failed)) }
            } finally {
                _state.update { it.copy(isTransferring = false) }
            }
            // 删完/失败后统一按当前目录刷新一次 (取消路径协程已死, 由 finally 恢复忙态)
            refresh()
        }
    }

    fun exportFile(entry: WorkspaceFileEntry, outputStream: OutputStream) {
        viewModelScope.launch {
            runCatching {
                repository.exportFile(
                    id = id,
                    area = state.value.area,
                    path = entry.path,
                    outputStream = outputStream,
                )
            }.onFailure { error ->
                _state.update { it.copy(error = error.message ?: context.getString(R.string.workspace_files_export_failed)) }
            }
        }
    }

    /**
     * 整文件夹导入. [uri] 来自 ACTION_OPEN_DOCUMENT_TREE;
     * [area]/[destinationPath] 必须是发起时的快照, 由调用方传入, 这里不读 state,
     * 因此传输期间用户在 picker 里切目录不会改变落点. 已在传输中时忽略重入.
     */
    fun dismissSafImportResult() {
        _state.update { it.copy(safImportResult = null) }
    }

    /** 系统 SAF 多选导入：逐个写入快照目录，单项失败不阻断其余文件，全部结束后刷新并在有失败时弹窗明细。 */
    fun importSafFiles(uris: List<Uri>, area: WorkspaceStorageArea, destinationPath: String) {
        if (uris.isEmpty() || !beginTransfer()) return
        _state.update {
            it.copy(
                transferTotal = uris.size,
                transferCompleted = 0,
                safImportResult = null,
            )
        }
        viewModelScope.launch {
            val failures = mutableListOf<WorkspaceSafImportFailure>()
            try {
                val resolver = context.contentResolver
                uris.forEachIndexed { index, uri ->
                    var fileName = sanitizeSafFileName(uri.lastPathSegment)
                    try {
                        withContext(Dispatchers.IO) {
                            resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                                val col = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                                if (col >= 0 && cursor.moveToFirst()) {
                                    cursor.getString(col)?.takeIf { it.isNotBlank() }?.let {
                                        fileName = sanitizeSafFileName(it)
                                    }
                                }
                            }
                            val input = resolver.openInputStream(uri)
                                ?: throw IllegalStateException(context.getString(R.string.workspace_import_failed))
                            input.use { repository.importFile(id, area, destinationPath, fileName, it) }
                        }
                    } catch (error: CancellationException) {
                        throw error
                    } catch (error: Throwable) {
                        failures += WorkspaceSafImportFailure(
                            name = fileName,
                            reason = error.message?.takeIf { it.isNotBlank() }
                                ?: context.getString(R.string.workspace_import_failed),
                        )
                    }
                    _state.update { it.copy(transferCompleted = index + 1) }
                }
            } finally {
                _state.update {
                    it.copy(
                        isTransferring = false,
                        transferCompleted = 0,
                        transferTotal = 0,
                    )
                }
            }
            loadEntries()
            val succeeded = uris.size - failures.size
            if (failures.isEmpty()) {
                _state.update {
                    it.copy(transferNotice = context.getString(R.string.workspace_import_done, succeeded))
                }
            } else {
                _state.update {
                    it.copy(
                        safImportResult = WorkspaceSafImportResult(
                            succeeded = succeeded,
                            total = uris.size,
                            failures = failures,
                        ),
                    )
                }
            }
        }
    }

    /** 仅对本地可直接访问且体积在上限内的图片返回宿主机文件，避免 SSH 远端目录自动全量拉图。 */
    suspend fun resolveImageFile(entry: WorkspaceFileEntry, area: WorkspaceStorageArea): File? {
        if (entry.isDirectory || entry.sizeBytes > MAX_THUMBNAIL_BYTES) return null
        return repository.resolveLocalFile(id, area, entry.path)
    }

    /**
     * Built-in file manager import: copies the picked files and folders into [area]/[destinationPath]
     * (names that already exist there become "name (n)", nothing is overwritten).
     */
    fun importSources(sources: List<FileManagerSource>, area: WorkspaceStorageArea, destinationPath: String) {
        if (sources.isEmpty() || !beginTransfer()) return
        viewModelScope.launch {
            try {
                val items = sources.flatMap { source ->
                    when (source) {
                        is FileManagerSource.Items -> repository.importHostFiles(id, area, source.dir, source.paths, destinationPath).items
                        is FileManagerSource.Folder -> listOf(repository.importHostFolder(id, area, source.dir, source.name, destinationPath))
                    }
                }
                val imported = items.count { it.ok }
                val failures = items.filterNot { it.ok }
                _state.update {
                    it.copy(
                        transferNotice = context.getString(R.string.workspace_import_done, imported),
                        error = failures.takeIf { it.isNotEmpty() }?.joinToString("\n") { failure ->
                            "${failure.source}: ${failure.error ?: failure.errorCode}"
                        },
                    )
                }
                refresh()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                _state.update { it.copy(error = error.message ?: context.getString(R.string.workspace_import_failed)) }
            } finally {
                _state.update { it.copy(isTransferring = false) }
            }
        }
    }

    /**
     * 批量导出: [paths] 打包成单个 ZIP 写入 SAF 文档 [destinationUri].
     * ContentResolver 流由本函数自己打开/关闭; 已开始写入后失败/取消时尽力删除
     * 刚创建的半成品文档, 不会动用户的其他文件.
     */
    fun exportArchive(paths: List<String>, area: WorkspaceStorageArea, destinationUri: Uri) {
        if (paths.isEmpty() || !beginTransfer()) return
        viewModelScope.launch {
            var openedForWrite = false
            try {
                val stream = withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(destinationUri)
                } ?: error("Cannot open output stream for export")
                openedForWrite = true
                // 在创建点立即用 use 包住下游调用: 若协程在 withContext 调度前的
                // 取消窗口里被取消, repository 内部的 exportZip 可能根本没执行,
                // 这层的 use 仍保证流被关掉. Android 的 ParcelFileDescriptor
                // AutoCloseOutputStream.close() 幂等, 与 exportZip 的 use 双重关闭安全.
                val result = stream.use {
                    repository.exportArchive(
                        id = id,
                        area = area,
                        paths = paths,
                        outputStream = it,
                    )
                }
                _state.update {
                    it.copy(transferNotice = context.getString(R.string.workspace_export_directory_done, result.fileCount))
                }
                refresh()
            } catch (error: CancellationException) {
                if (openedForWrite) deletePartialDocument(destinationUri)
                throw error
            } catch (error: Throwable) {
                if (openedForWrite) deletePartialDocument(destinationUri)
                _state.update { it.copy(error = error.message ?: context.getString(R.string.workspace_files_export_failed)) }
            } finally {
                _state.update { it.copy(isTransferring = false) }
            }
        }
    }

    /**
     * 普通文件批量导出到用户选择的 SAF 目录.
     * [files] 与 [area] 是 picker 打开前的快照; [treeUri] 来自
     * ACTION_OPEN_DOCUMENT_TREE. 只收普通文件 —— UI 在含目录时禁用入口,
     * 引擎对漏网目录条目也记显式失败. 目标同名自动选非冲突名, 不覆盖用户
     * 现存文件; 取消/失败只清本轮已确认新建的半成品, 成功文件保留.
     */
    fun exportFilesToDirectory(
        files: List<WorkspaceDirectoryExportFile>,
        area: WorkspaceStorageArea,
        treeUri: Uri,
    ) {
        val snapshotFiles = files.toList()
        if (snapshotFiles.isEmpty() || !beginTransfer()) return
        viewModelScope.launch {
            try {
                _state.update { it.copy(transferTotal = snapshotFiles.size, transferCompleted = 0) }
                // All provider queries/create/open/delete are blocking IO, not just construction.
                val result = withContext(Dispatchers.IO) {
                    exportWorkspaceFilesToDirectory(
                        files = snapshotFiles,
                        target = SafExportDirectory(context.contentResolver, treeUri),
                        mimeType = { file ->
                            MimeTypeMap.getSingleton().getMimeTypeFromExtension(
                                file.name.substringAfterLast('.', "").lowercase(java.util.Locale.ROOT)
                            ) ?: "application/octet-stream"
                        },
                        onProgress = { completed, _ ->
                            _state.update { it.copy(transferCompleted = completed) }
                        },
                    ) { file, out ->
                        repository.exportFile(
                            id = id,
                            area = area,
                            path = file.path,
                            outputStream = out,
                        )
                    }
                }
                when {
                    result.failures.isEmpty() -> _state.update {
                        it.copy(
                            transferNotice = context.getString(
                                R.string.workspace_export_directory_done,
                                result.exportedCount,
                            ),
                        )
                    }

                    result.exportedCount > 0 -> _state.update {
                        it.copy(
                            error = context.getString(
                                R.string.workspace_export_directory_partial,
                                result.exportedCount,
                                result.totalCount,
                            ) + "\n" + result.failures.joinToString("\n") { failure ->
                                workspaceExportFailureText(failure)
                            },
                        )
                    }

                    else -> _state.update {
                        it.copy(
                            error = context.getString(
                                R.string.workspace_export_directory_failed,
                            ) + "\n" + result.failures.joinToString("\n") { failure ->
                                workspaceExportFailureText(failure)
                            },
                        )
                    }
                }
            } catch (error: CancellationException) {
                // 取消不粉饰成成功: 半成品已由引擎 finally 清理, 如实提示
                _state.update {
                    it.copy(
                        error = context.getString(
                            R.string.workspace_export_directory_cancelled,
                        ),
                    )
                }
                throw error
            } catch (error: Exception) {
                _state.update {
                    it.copy(
                        error = context.getString(R.string.workspace_export_directory_failed) +
                            (error.message?.takeIf { it.isNotBlank() }?.let { "\n$it" } ?: ""),
                    )
                }
            } finally {
                _state.update {
                    it.copy(
                        isTransferring = false,
                        transferCompleted = 0,
                        transferTotal = 0,
                    )
                }
            }
        }
    }

    private fun workspaceExportFailureText(failure: WorkspaceExportFileFailure): String {
        val reason = when (failure.reason) {
            WorkspaceExportFailure.DIRECTORY_REJECTED ->
                context.getString(R.string.workspace_export_directory_error_directory)

            WorkspaceExportFailure.UNSAFE_NAME ->
                context.getString(R.string.workspace_export_directory_error_name)

            WorkspaceExportFailure.NAME_COLLISION_EXHAUSTED ->
                context.getString(R.string.workspace_export_directory_error_collision)

            WorkspaceExportFailure.TARGET_ID_REUSED ->
                context.getString(R.string.workspace_export_directory_error_reused)

            WorkspaceExportFailure.WRITE_FAILED ->
                context.getString(R.string.workspace_export_directory_error_write)
        }
        return buildString {
            append(failure.path)
            append(": ")
            append(reason)
            failure.detail?.takeIf { it.isNotBlank() }?.let { append(" (").append(it).append(")") }
        }
    }

    /** 原子置位 isTransferring; 已在传输中返回 false, 防止两个传输并发 */
    private fun beginTransfer(): Boolean {
        val previous = _state.getAndUpdate { s ->
            if (s.isTransferring) {
                s
            } else {
                s.copy(isTransferring = true, transferNotice = null, error = null)
            }
        }
        return !previous.isTransferring
    }

    /** 取消语境下也要能跑, 所以走 NonCancellable */
    private suspend fun deletePartialDocument(uri: Uri) {
        withContext(NonCancellable + Dispatchers.IO) {
            deleteDocumentQuietly(context.contentResolver, uri)
        }
    }

    fun dismissTransferNotice() {
        _state.update { it.copy(transferNotice = null) }
    }

    /**
     * 把当前区域下的文件导出到 cacheDir 的临时文件, 完成后回调 [onReady].
     * 供分享 / 图片预览 / 交给系统应用打开等复用 (它们都需要一个 FileProvider 可访问的真实 File).
     */
    fun exportToCacheFile(
        entry: WorkspaceFileEntry,
        cacheDir: File,
        area: WorkspaceStorageArea = state.value.area,
        onReady: (File) -> Unit,
    ) {
        viewModelScope.launch {
            runCatching {
                withContext(Dispatchers.IO) {
                    val baseDir = File(cacheDir, "workspace_share").apply { mkdirs() }
                    val cutoff = System.currentTimeMillis() - SHARE_CACHE_RETENTION_MS
                    baseDir.listFiles()?.forEach { child ->
                        if (child.lastModified() < cutoff) child.deleteRecursively()
                    }
                    val targetDir = File(baseDir, UUID.randomUUID().toString()).apply { mkdirs() }
                    val file = File(targetDir, sanitizeSafFileName(entry.name))
                    try {
                        file.outputStream().use { output ->
                            repository.exportFile(
                                id = id,
                                area = area,
                                path = entry.path,
                                outputStream = output,
                            )
                        }
                    } catch (error: Throwable) {
                        file.delete()
                        targetDir.delete()
                        throw error
                    }
                    file
                }
            }.onSuccess(onReady).onFailure { error ->
                if (error is CancellationException) throw error
                _state.update { it.copy(error = error.message ?: context.getString(R.string.workspace_files_export_failed)) }
            }
        }
    }

    /**
     * 统一配置写入口: 所有 patch 走 Repo.applyConfigPatch (单事务 + gate 发布 + 运行
     * 期取消由 repo/gate 协调), UI 不自行 close bash/终端会话。
     * transform 内异常 (如 tool_enablement 损坏时 merge 失败) 写到 settingsError。
     */
    private fun patchWorkspace(transform: suspend (WorkspaceEntity) -> WorkspaceEntity) {
        viewModelScope.launch {
            try {
                repository.applyConfigPatch(id, transform)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                _settingsError.value = error.message.orEmpty()
            }
        }
    }

    fun setExposedMount(target: String, exposed: Boolean) {
        patchWorkspace { workspace ->
            when (target) {
                "/upload" -> workspace.copy(exposeUpload = exposed)
                "/skills" -> workspace.copy(exposeSkills = exposed)
                "/tool_outputs" -> workspace.copy(exposeToolOutputs = exposed)
                else -> workspace
            }
        }
    }

    fun hostMountEntries(target: String): List<WorkspaceFileEntry> {
        val folder = when (target) {
            "/upload" -> FileFolders.UPLOAD
            "/skills" -> FileFolders.SKILLS
            "/tool_outputs" -> FileFolders.TOOL_OUTPUTS
            else -> return emptyList()
        }
        val dir = File(context.applicationContext.filesDir, folder)
        if (!dir.isDirectory) return emptyList()
        return dir.listFiles()
            .orEmpty()
            .sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
            .map { file ->
                WorkspaceFileEntry(
                    path = "${target.trimEnd('/')}/${file.name}",
                    name = file.name,
                    isDirectory = file.isDirectory,
                    sizeBytes = if (file.isFile) file.length() else 0L,
                    updatedAt = file.lastModified(),
                )
            }
    }

    fun editSubagentPreset(preset: WorkspaceSubagentPreset? = null, create: Boolean = false) {
        if (_subagentPresetBusy.value) return
        if (preset != null && !create && refuseLinkedPreset(preset)) return
        val saved = state.value.workspace?.let { WorkspaceSubagentPresets.tryParse(it.subagentPresets) }
        if (saved == null) {
            _settingsError.value = context.getString(R.string.workspace_subagent_preset_corrupt)
            return
        }
        if ((preset == null || create) && saved.size >= WorkspaceSubagentPresets.MAX_PRESETS) {
            _settingsError.value = context.getString(R.string.workspace_subagent_preset_limit)
            return
        }
        val selected = preset ?: WorkspaceSubagentPreset(
            capabilities = WorkspaceSubagentPresets.newRoleSources,
            key = if (saved.none { it.key == "preset" }) "preset" else
                workspaceSubagentPresetCopyKey("preset", saved.map { it.key }.toSet()),
        )
        _subagentPresetEditor.value = WorkspaceSubagentPresetEditorState(
            draft = WorkspaceSubagentPresetDraft(
                preset = selected,
                expectedVersion = selected.version.takeIf { preset != null && !create },
            ),
        )
    }

    fun cloneSubagentPreset(preset: WorkspaceSubagentPreset) {
        val saved = state.value.workspace?.let { WorkspaceSubagentPresets.tryParse(it.subagentPresets) }
            ?: return
        editSubagentPreset(workspaceSubagentPresetClone(preset, saved.map { it.key }.toSet()), create = true)
    }

    fun createSubagentPresetFromTemplate(preset: WorkspaceSubagentPreset) {
        val saved = state.value.workspace?.let { WorkspaceSubagentPresets.tryParse(it.subagentPresets) }
            ?: return
        val key = if (saved.none { it.key == preset.key }) preset.key else
            workspaceSubagentPresetCopyKey(preset.key, saved.map { it.key }.toSet())
        editSubagentPreset(preset.copy(key = key), create = true)
    }

    fun updateSubagentPresetDraft(transform: (WorkspaceSubagentPresetDraft) -> WorkspaceSubagentPresetDraft) {
        if (_subagentPresetBusy.value) return
        _subagentPresetEditor.update { editor ->
            val draft = editor.draft ?: return@update editor
            val next = transform(draft)
            editor.copy(draft = next.copy(
                // Existing keys and optimistic versions are never editable.
                expectedVersion = draft.expectedVersion,
                workspaceId = draft.workspaceId,
                preset = next.preset.copy(
                    id = draft.preset.id,
                    key = if (draft.expectedVersion != null) draft.preset.key else next.preset.key,
                    version = draft.preset.version,
                    executionRevision = draft.preset.executionRevision,
                ),
            ))
        }
    }

    fun dismissSubagentPresetEditor() {
        if (!_subagentPresetBusy.value) _subagentPresetEditor.value = WorkspaceSubagentPresetEditorState()
    }

    fun saveSubagentPreset() {
        val editor = _subagentPresetEditor.value
        val draft = editor.draft ?: return
        if (refuseLinkedPreset(draft.preset)) return
        if (editor.conflict) {
            _settingsError.value = context.getString(R.string.workspace_subagent_preset_conflict)
            return
        }
        val error = draft.validationError()
        if (error != null) {
            _settingsError.value = context.getString(workspaceSubagentPresetDraftErrorResource(error))
            return
        }
        mutateSubagentPresets {
            val preset = draft.toPreset()
            val targetId = draft.workspaceId ?: id
            if (draft.expectedVersion == null) repository.createSubagentPreset(targetId, preset)
            else repository.updateSubagentPreset(targetId, preset, draft.expectedVersion)
            _subagentPresetEditor.value = WorkspaceSubagentPresetEditorState()
        }
    }

    fun deleteSubagentPreset(preset: WorkspaceSubagentPreset) {
        if (refuseLinkedPreset(preset)) return
        mutateSubagentPresets { repository.deleteSubagentPreset(id, preset.id, preset.version) }
    }

    fun reorderSubagentPresets(presets: List<WorkspaceSubagentPreset>, presetId: String, offset: Int) {
        val selected = presets.firstOrNull { it.id == presetId } ?: return
        if (refuseLinkedPreset(selected)) return
        // Keep shared snapshots in their existing slots while moving local roles relative to each other.
        val localIndices = presets.indices.filter { presets[it].libraryPresetId == null }
        val localIndex = localIndices.indexOfFirst { presets[it].id == presetId }
        val targetLocalIndex = localIndex + offset
        if (localIndex < 0 || targetLocalIndex !in localIndices.indices) return
        val index = localIndices[localIndex]
        val target = localIndices[targetLocalIndex]
        val ordered = presets.toMutableList().apply {
            this[index] = presets[target]
            this[target] = presets[index]
        }
        mutateSubagentPresets {
            repository.reorderSubagentPresets(id, ordered.map { it.id }, presets.associate { it.id to it.version })
        }
    }

    fun resetSubagentPresets() = mutateSubagentPresets { repository.resetSubagentPresets(id) }

    /** Copy is another explicit-save draft, not a live link or an immediate target write. */
    fun copySubagentPreset(preset: WorkspaceSubagentPreset, targetWorkspaceId: String) {
        if (_subagentPresetBusy.value) return
        val target = subagentPresetWorkspaces.value.firstOrNull { it.id == targetWorkspaceId }
        val saved = target?.let { WorkspaceSubagentPresets.tryParse(it.subagentPresets) }
        if (saved == null) {
            _settingsError.value = context.getString(R.string.workspace_subagent_preset_corrupt)
            return
        }
        if (saved.size >= WorkspaceSubagentPresets.MAX_PRESETS) {
            _settingsError.value = context.getString(R.string.workspace_subagent_preset_limit)
            return
        }
        _subagentPresetEditor.value = WorkspaceSubagentPresetEditorState(
            draft = WorkspaceSubagentPresetDraft(
                preset = workspaceSubagentPresetClone(preset, saved.map { it.key }.toSet()),
                workspaceId = targetWorkspaceId,
            ),
        )
    }

    private fun mutateSubagentPresets(block: suspend () -> Unit) {
        if (!_subagentPresetBusy.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                block()
            } catch (error: CancellationException) {
                throw error
            } catch (error: SubagentPresetConflictException) {
                _subagentPresetEditor.update { it.copy(conflict = it.draft != null) }
                _settingsError.value = context.getString(R.string.workspace_subagent_preset_conflict)
            } catch (error: Throwable) {
                _settingsError.value = context.getString(R.string.workspace_subagent_preset_save_failed) +
                    (error.message?.takeIf { it.isNotBlank() }?.let { "\n$it" } ?: "")
            } finally {
                _subagentPresetBusy.value = false
            }
        }
    }

    fun setSubagentModel(modelId: String?) {
        val normalized = modelId?.trim()?.takeIf { it.isNotEmpty() }
        patchWorkspace { it.copy(subagentModelId = normalized) }
    }

    fun setSubagentAllowContext(allowContext: Boolean) {
        patchWorkspace { it.copy(subagentAllowContext = allowContext) }
    }

    fun hasActiveModelExecution() = repository.runtimeGate.hasActiveModelExecution(id)

    internal suspend fun modeChange(workspace: WorkspaceEntity, target: WorkspaceMode) = WorkspaceModeChange(
        source = workspace,
        target = target,
        generating = hasActiveModelExecution() || repository.runtimeGate.hasActiveCliGeneration(id),
        unconfirmed = repository.hasUnconfirmedFreehandCommand(id) || repository.hasUnconfirmedBackgroundTask(id),
        backgroundTaskCount = repository.activeBackgroundTaskCount(id),
    )

    internal fun setMode(change: WorkspaceModeChange) {
        patchWorkspace { current ->
            val latest = modeChange(current, change.target)
            check(current == change.source &&
                (!latest.generating || change.generating) &&
                (!latest.unconfirmed || change.unconfirmed)
            ) { context.getString(R.string.workspace_mode_recheck) }
            current.withMode(change.target)
        }
    }

    fun setCodemodeMode(mode: me.rerere.rikkihub.data.db.entity.CodemodeMode) {
        patchWorkspace { it.copy(codemodeMode = mode.id) }
    }

    fun setCodemodeApproval(policy: me.rerere.rikkihub.data.db.entity.CodemodeApprovalPolicy) {
        patchWorkspace { it.copy(codemodeApproval = policy.id) }
    }

    fun setShellCompatibilityMode(enabled: Boolean) {
        patchWorkspace { it.copy(shellCompatibilityMode = enabled) }
    }

    fun setFirstMessageFileSnapshot(enabled: Boolean) {
        patchWorkspace { it.copy(firstMessageFileSnapshot = enabled) }
    }

    fun setFirstMessageFileSnapshotDepth(depth: Int) {
        val clamped = depth.coerceIn(1, WORKSPACE_FILE_SNAPSHOT_MAX_DEPTH)
        patchWorkspace { it.copy(firstMessageFileSnapshotDepth = clamped) }
    }

    fun setToolApproval(toolName: String, needsApproval: Boolean) {
        patchWorkspace { workspace ->
            workspace.copy(
                toolApprovals = WorkspaceToolEnablement.mergedJson(
                    workspace.toolApprovals, workspace.toolSettingPatch(toolName, needsApproval),
                )
            )
        }
    }

    fun setFreehandContextEditing(enabled: Boolean) = saveFreehandOption { repository.setFreehandContextEditing(enabled) }

    fun setFreehandContextUsage(enabled: Boolean) = saveFreehandOption { repository.setFreehandContextUsage(enabled) }

    private fun saveFreehandOption(save: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                save()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _settingsError.value = error.message.orEmpty()
            }
        }
    }

    /**
     * 逐工具启用开关 (独立於 tool_approvals): 事务内读最新 JSON 增量 merge,
     * [toolId] 必须是 [WorkspaceToolEnablement.configurableIds] 之一。
     * 存储配置损坏时 mergedJson 抛错 -> settingsError, 不会把坏配置写回。
     */
    fun setToolEnablement(toolId: String, enabled: Boolean) {
        patchWorkspace { workspace ->
            workspace.copy(
                toolEnablement = WorkspaceToolEnablement.mergedJson(
                    workspace.toolEnablement,
                    workspace.toolSettingPatch(toolId, enabled),
                )
            )
        }
    }

    /** 用户确认后恢复工具的默认启用状态。 */
    fun resetToolEnablement() {
        patchWorkspace { it.copy(toolEnablement = WorkspaceToolEnablement.validatedJson(emptyMap(), it.toolEnablement)) }
    }

    fun refreshEnvStatus() {
        val seq = envCheckSeq.incrementAndGet()
        envCheckJob?.cancel()
        if (state.value.workspace?.remoteEnabled == true) {
            envCheckJob = null
            _envStatus.value = null
            return
        }
        envCheckJob = viewModelScope.launch {
            val checked = try {
                envSetupService.check(id)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Throwable) {
                null
            }
            if (envCheckSeq.get() == seq && state.value.workspace?.remoteEnabled != true) {
                _envStatus.value = checked
            }
        }
    }

    private fun activeRuntimeKey(): String =
        if (state.value.workspace?.isSharedRuntime == true) {
            me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds.RUNTIME_KEY_SHARED
        } else {
            id
        }

    fun startEnvSetup(items: Set<WorkspaceEnvItem>, mirror: WorkspaceEnvMirror) {
        val key = activeRuntimeKey()
        envSetupService.dismiss(key)
        runCatching {
            if (state.value.workspace?.isSharedRuntime == true) {
                envSetupService.startShared(items, mirror)
            } else {
                envSetupService.start(id, items, mirror)
            }
        }
    }

    fun cancelEnvSetup() {
        envSetupService.cancel(activeRuntimeKey())
    }

    fun dismissEnvSetup() {
        envSetupService.dismiss(activeRuntimeKey())
    }

    /** [envMirror] non-null: run the default one-click setup from that source once the rootfs is READY. */
    fun installRootfs(url: String, envMirror: WorkspaceEnvMirror? = null) {
        val isShared = state.value.workspace?.isSharedRuntime == true
        if (envMirror != null) {
            _installStartError.value = null
            envSetupService.dismiss(activeRuntimeKey())
            runCatching {
                if (isShared) {
                    envSetupService.installSharedThenSetup(url = url, items = WorkspaceEnvItem.DEFAULT, mirror = envMirror)
                } else {
                    envSetupService.installRootfsThenSetup(id, url, WorkspaceEnvItem.DEFAULT, envMirror)
                }
            }
            return
        }
        viewModelScope.launch {
            _installStartError.value = null
            if (isShared) rootfsInstallService.dismissShared() else rootfsInstallService.dismiss(id)
            try {
                rootfsInstallService.start(id, url)
            } catch (e: CancellationException) {
                throw e
            } catch (_: RootfsInstallAlreadyRunningException) {
                // 另一端（Web）已经在装，进度会照常显示
            } catch (error: Throwable) {
                _installStartError.value = error.message ?: context.getString(R.string.workspace_detail_rootfs_install_failed)
            }
        }
    }

    fun cancelRootfsInstall() {
        if (state.value.workspace?.isSharedRuntime == true) {
            rootfsInstallService.cancelShared()
        } else {
            rootfsInstallService.cancel(id)
        }
    }

    fun dismissInstallError() {
        _installStartError.value = null
        if (state.value.workspace?.isSharedRuntime == true) {
            rootfsInstallService.dismissShared()
        } else {
            rootfsInstallService.dismiss(id)
        }
    }

    fun switchRuntimeMode(action: String) {
        val rt = repository.sharedRuntimeManager() ?: return
        viewModelScope.launch {
            _runtimeModeBusy.value = true
            _settingsError.value = null
            try {
                when (action) {
                    "isolated_clone" -> rt.detachSharedToIsolatedClone(id)
                    "isolated_fresh" -> rt.detachSharedToFreshIsolated(id)
                    "merge_to_shared" -> rt.mergeIsolatedToShared(id)
                    "promote_to_shared" -> rt.promoteWorkspaceToShared(id)
                    "clean_orphan" -> rt.cleanOrphanIsolatedDir(id)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                _settingsError.value = t.message
            } finally {
                _runtimeModeBusy.value = false
            }
        }
    }
}

data class WorkspaceDetailState(
    val workspace: WorkspaceEntity? = null,
    val area: WorkspaceStorageArea = WorkspaceStorageArea.FILES,
    val path: String = "",
    val entries: List<WorkspaceFileEntry> = emptyList(),
    val loading: Boolean = false,
    /** 文件夹导入 / 批量导出进行中; UI 可据此禁用入口并显示进度 */
    val isTransferring: Boolean = false,
    /** 传输成功的一次性提示 (可选消费, dismissTransferNotice 清除); 失败仍走 error */
    val transferNotice: String? = null,
    /** 批量导出到目录的逐文件进度; total=0 表示无明细进度 (ZIP/导入) */
    val transferCompleted: Int = 0,
    val transferTotal: Int = 0,
    /** 移动/复制：含当前项字节进度的总进度（0..1）；null = 按 transferCompleted/transferTotal */
    val transferFraction: Float? = null,
    /** 移动/复制的进度文字；null = 沿用「导出到目录」的文字 */
    val transferProgressText: String? = null,
    /** 当前传输可取消（移动/复制） */
    val canCancelTransfer: Boolean = false,
    /** 系统 SAF 多选导入存在失败项时弹出明细 */
    val safImportResult: WorkspaceSafImportResult? = null,
    /** 云沙箱处于暂停态，等待用户显式确认唤醒后再浏览文件（防误计费） */
    val sandboxPausedAwaitingWake: Boolean = false,
    val error: String? = null,
)

data class WorkspaceSafImportFailure(
    val name: String,
    val reason: String,
)

data class WorkspaceSafImportResult(
    val succeeded: Int,
    val total: Int,
    val failures: List<WorkspaceSafImportFailure>,
)

private const val MAX_THUMBNAIL_BYTES = 20L * 1024 * 1024

data class WorkspaceExtractionState(
    val entry: WorkspaceFileEntry,
    val running: Boolean = false,
    val progress: me.rerere.workspace.WorkspaceExtractProgress? = null,
    /** [me.rerere.workspace.WorkspaceArchiveException] 的 code（或其他文件错误码）；null = 无错误 */
    val errorCode: String? = null,
    val errorMessage: String? = null,
)

internal data class WorkspaceModeChange(
    val source: WorkspaceEntity,
    val target: WorkspaceMode,
    val generating: Boolean,
    val unconfirmed: Boolean,
    val backgroundTaskCount: Int = 0,
) {
    val needsConfirmation get() = generating || unconfirmed || backgroundTaskCount > 0
}

internal fun WorkspaceEntity.toolSettingPatch(tool: String, enabled: Boolean): Map<String, Boolean> =
    if (mode == WorkspaceMode.FREEHAND && (tool == BuiltinToolIds.BASH || tool == BuiltinToolIds.WORKSPACE_SHELL)) {
        mapOf(BuiltinToolIds.BASH to enabled, BuiltinToolIds.WORKSPACE_SHELL to enabled)
    } else {
        mapOf(tool to enabled)
    }

internal data class WorkspaceBrowserTopology(
    val remoteEnabled: Boolean,
    val backendKind: WorkspaceBackendKind = if (remoteEnabled) WorkspaceBackendKind.SSH_DIRECT else WorkspaceBackendKind.LOCAL,
    val host: String? = null,
    val port: Int? = null,
    val username: String? = null,
    val remotePath: String? = null,
    val configUpdatedAt: Long? = null,
    val sandboxId: String? = null,
    val sandboxWorkspaceDir: String? = null,
    val linuxRuntimeId: String? = null,
    val shellReady: Boolean = false,
) {
    fun sameLocationTarget(other: WorkspaceBrowserTopology): Boolean =
        backendKind == other.backendKind &&
            remoteEnabled == other.remoteEnabled &&
            when (backendKind) {
                WorkspaceBackendKind.LOCAL -> true
                WorkspaceBackendKind.SSH_DIRECT ->
                    host == other.host && port == other.port && username == other.username && remotePath == other.remotePath
                WorkspaceBackendKind.SANDBOX ->
                    sandboxId == other.sandboxId && sandboxWorkspaceDir == other.sandboxWorkspaceDir
            }
}

internal enum class WorkspaceBrowserRefreshAction { NONE, REFRESH_IN_PLACE, RESET_TO_FILES_ROOT }

internal fun shouldCheckWorkspaceEnv(workspace: WorkspaceEntity?, setupRunning: Boolean): Boolean =
    workspace != null && !workspace.remoteEnabled && workspace.shellStatus == WorkspaceShellStatus.READY.name && !setupRunning

internal fun resolveWorkspaceBrowserUpdate(
    previousTopology: WorkspaceBrowserTopology?,
    nextTopology: WorkspaceBrowserTopology?,
    currentArea: WorkspaceStorageArea,
    currentPath: String,
): WorkspaceBrowserRefreshAction {
    if (nextTopology == null) return WorkspaceBrowserRefreshAction.NONE
    if (nextTopology.remoteEnabled && currentArea != WorkspaceStorageArea.FILES) {
        return WorkspaceBrowserRefreshAction.RESET_TO_FILES_ROOT
    }
    if (previousTopology == null) {
        return WorkspaceBrowserRefreshAction.REFRESH_IN_PLACE
    }
    if (!previousTopology.sameLocationTarget(nextTopology)) {
        return WorkspaceBrowserRefreshAction.RESET_TO_FILES_ROOT
    }
    // Changing shared/isolated runtime or Linux install readiness ONLY affects LINUX area, never resets FILES!
    if (currentArea == WorkspaceStorageArea.LINUX &&
        (previousTopology.linuxRuntimeId != nextTopology.linuxRuntimeId || previousTopology.shellReady != nextTopology.shellReady)
    ) {
        return WorkspaceBrowserRefreshAction.RESET_TO_FILES_ROOT
    }
    if (nextTopology.remoteEnabled && previousTopology.configUpdatedAt != nextTopology.configUpdatedAt) {
        return WorkspaceBrowserRefreshAction.REFRESH_IN_PLACE
    }
    return WorkspaceBrowserRefreshAction.NONE
}

private const val SHARE_CACHE_RETENTION_MS = 24L * 60 * 60 * 1000

private fun sanitizeSafFileName(raw: String?): String {
    val segment = raw
        ?.replace('\\', '/')
        ?.split('/')
        ?.lastOrNull { it.isNotBlank() }
        ?.trim()
        ?: return "imported_file"
    val cleaned = buildString(segment.length) {
        for (ch in segment) {
            if (ch.code < 0x20 || ch.code == 0x7F) append('_') else append(ch)
        }
    }.trim()
    return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "imported_file" else cleaned
}
