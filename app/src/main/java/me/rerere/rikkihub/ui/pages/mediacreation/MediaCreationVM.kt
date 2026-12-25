package me.rerere.rikkihub.ui.pages.mediacreation

import android.app.Application
import android.net.Uri
import android.util.Log
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.clearText
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.paging.PagingData
import androidx.paging.cachedIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.mediagen.model.ImageRole
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationCapabilities
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.mediagen.provider.capabilities
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.files.MediaCreationFiles
import me.rerere.rikkihub.data.remote.RemoteFileStore
import me.rerere.rikkihub.data.model.MediaCreationAsset
import me.rerere.rikkihub.data.model.MediaCreationAssetType
import me.rerere.rikkihub.data.model.MediaCreationDraft
import me.rerere.rikkihub.data.model.MediaCreationNode
import me.rerere.rikkihub.data.model.MediaCreationOutput
import me.rerere.rikkihub.data.model.MediaCreationParams
import me.rerere.rikkihub.data.model.MediaCreationRecord
import me.rerere.rikkihub.data.model.MediaCreationSession
import me.rerere.rikkihub.data.model.MediaCreationStatus
import me.rerere.rikkihub.data.model.afterSubmit
import me.rerere.rikkihub.data.model.canSubmit
import me.rerere.rikkihub.data.model.slot
import me.rerere.rikkihub.data.model.supportedBy
import me.rerere.rikkihub.data.model.withAssets
import me.rerere.rikkihub.data.model.withModel
import me.rerere.rikkihub.data.model.withRequired
import me.rerere.rikkihub.data.repository.MediaCreationRepository
import me.rerere.rikkihub.service.MediaCreationService
import me.rerere.rikkihub.service.MediaCreationSubmission
import me.rerere.rikkihub.ui.components.sketch.SketchResult
import java.io.File
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

private const val TAG = "MediaCreationVM"

/** 草稿选中的模型，以及它所属的提供商和适配器能力。 */
data class MediaCreationModelSelection(
    val provider: MediaGenerationProviderSetting,
    val model: MediaGenerationModel,
    val capabilities: MediaGenerationCapabilities,
)

/** 可以再次放进输入区的一项历史产出。 */
data class MediaCreationRecentOutput(
    val recordId: Uuid,
    val output: MediaCreationOutput,
)

/** 一次成功的提交：新记录落在时间线的第 [position] 项上。 */
data class MediaCreationSubmitted(
    val nodeId: Uuid,
    val position: Int,
)

sealed interface MediaCreationEvent {
    data class Error(val message: String) : MediaCreationEvent

    /** 当前模型的素材需要公网地址，但还没有配置上传用的 S3。 */
    data object UploadNotConfigured : MediaCreationEvent

    /** 会话已经不存在，页面应当关闭。 */
    data object SessionGone : MediaCreationEvent
}

/** 一个媒体创作会话：它的时间线和输入区的草稿。 */
@OptIn(FlowPreview::class)
class MediaCreationVM(
    id: String,
    private val context: Application,
    private val settingsStore: SettingsStore,
    private val repository: MediaCreationRepository,
    private val service: MediaCreationService,
    private val remoteFileStore: RemoteFileStore,
    private val appScope: AppScope,
) : ViewModel() {
    val sessionId: Uuid = Uuid.parse(id)

    // 输入区的草稿；null 表示还在加载
    private val draftState = MutableStateFlow<MediaCreationDraft?>(null)

    // 已经写进数据库的草稿，只在主线程读写
    private var savedDraft: MediaCreationDraft? = null

    /** 提示词输入框。草稿里的 prompt 跟随它更新，需要准确值的地方先调用 [syncPrompt]。 */
    val promptState = TextFieldState()

    val settings = settingsStore.settingsFlow

    val draft: StateFlow<MediaCreationDraft?> = draftState.asStateFlow()

    val session: StateFlow<MediaCreationSession?> = repository.observeSession(sessionId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val nodes: Flow<PagingData<MediaCreationNode>> = repository.observeNodes(sessionId).cachedIn(viewModelScope)

    internal fun observePreview(id: Uuid) = service.observePreview(id)

    internal fun observeRecord(id: Uuid) = repository.observeRecord(id).flowOn(Dispatchers.Default)

    val selection: StateFlow<MediaCreationModelSelection?> =
        combine(settingsStore.settingsFlow, draft) { settings, draft ->
            settings.mediaGenerationProviders.findSelection(draft?.modelId)
        }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    val uploadConfigured: StateFlow<Boolean> = settingsStore.settingsFlow
        .map { remoteFileStore.isConfigured }
        .stateIn(viewModelScope, SharingStarted.Eagerly, remoteFileStore.isConfigured)

    val recentOutputs: StateFlow<List<MediaCreationRecentOutput>> =
        repository.observeRecentSucceededRecords(RECENT_RECORD_LIMIT)
            .map { records ->
                records.flatMap { record -> record.outputs.map { MediaCreationRecentOutput(record.id, it) } }
            }
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _events = Channel<MediaCreationEvent>(Channel.BUFFERED)
    val events: Flow<MediaCreationEvent> = _events.receiveAsFlow()

    private val _submitted = MutableSharedFlow<MediaCreationSubmitted>(extraBufferCapacity = 1)

    /** 每提交一条新记录发出一次，时间线据此滚到它所在的那一项。 */
    val submitted: Flow<MediaCreationSubmitted> = _submitted.asSharedFlow()

    private val _selectedNodes = MutableStateFlow<Set<Uuid>?>(null)

    /** 多选时选中的项；null 表示不在多选状态。 */
    val selectedNodes: StateFlow<Set<Uuid>?> = _selectedNodes.asStateFlow()

    // 输入区最近一次提交，还没有结果时不接受下一次
    private var generateJob: Job? = null
    private var pendingImages by mutableIntStateOf(0)
    val preparingImages: Boolean get() = pendingImages > 0
    private val vmDraftToken: Uuid = Uuid.random()

    init {
        viewModelScope.launch { load() }
        viewModelScope.launch {
            // 通知对应的会话可能已经删掉了，打开期间也可能在别处被删掉
            repository.observeSession(sessionId).first { it == null }
            _events.send(MediaCreationEvent.SessionGone)
        }
        viewModelScope.launch {
            snapshotFlow { promptState.text.toString() }.collect { syncPrompt() }
        }
        viewModelScope.launch {
            draftState.filterNotNull().debounce(DRAFT_SAVE_DELAY).collect { save(it) }
        }
    }

    override fun onCleared() {
        syncPrompt()
        val draft = draftState.value
        val previous = savedDraft
        appScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                if (draft != null && draft != previous) service.saveDraft(sessionId, draft)
            } finally {
                repository.trackDraft(vmDraftToken, null)
                service.clearActiveDraftPaths(vmDraftToken)
            }
        }
    }

    fun resolve(path: String): File = repository.resolve(path)

    fun rename(title: String) {
        appScope.launch(start = CoroutineStart.UNDISPATCHED) { repository.renameSession(sessionId, title.trim()) }
    }

    private suspend fun load() {
        val draft = service.openDraft(sessionId, vmDraftToken) ?: return
        val providers = settingsStore.settingsFlow.first { !it.init }.mediaGenerationProviders
        val assets = withContext(Dispatchers.IO) {
            val first = draft.assets.firstOrNull { it.role == ImageRole.REFERENCE }
            draft.assets.filter { repository.resolve(it.path).isFile }.map { asset ->
                if (asset.role.isEditLayer && asset.sourcePath == null) asset.copy(sourcePath = first?.path) else asset
            }
        }
        val keepPaths = assets.mapTo(HashSet()) { it.path }
        if (assets.size != draft.assets.size) service.updateActiveDraftPaths(sessionId, vmDraftToken, keepPaths)
        // 草稿目录里不再被引用的文件是之前移除或上次异常退出的残留素材
        service.pruneUnusedDraftFiles(sessionId, keepPaths)
        val selected = if (providers.findSelection(draft.modelId) != null) draft else {
            // 选中的模型已经删掉，它的参数不能套到顶替的模型上
            val fallback = providers.firstNotNullOfOrNull { provider ->
                provider.models.firstNotNullOfOrNull { providers.findSelection(it.id) }
            }
            if (fallback == null) draft.copy(modelId = null)
            else draft.withModel(
                fallback.model.id, fallback.capabilities, previousCapabilities = null, sameShape = false,
            )
        }
        val editingNodeId = draft.editingNodeId?.takeIf { repository.hasNode(it) }
        savedDraft = draft
        val loaded = selected.copy(
            paramsByModel = selected.paramsByModel.filterKeys { providers.findSelection(it) != null },
            assets = assets,
            editingNodeId = editingNodeId,
        )
        if (!loaded.isEmpty) repository.trackDraft(vmDraftToken, sessionId)
        promptState.setTextAndPlaceCursorAtEnd(loaded.prompt)
        draftState.value = loaded
    }

    private suspend fun save(draft: MediaCreationDraft) {
        if (draft == savedDraft) return
        // 写入期间若把输入撤回旧值再退出，onCleared 仍须把最新值刷回去。
        savedDraft = null
        service.saveDraft(sessionId, draft)
        savedDraft = draft
    }

    // ---- 草稿 ----

    private fun syncPrompt() = updateDraft { it.copy(prompt = promptState.text.toString()) }

    fun updateParams(params: MediaCreationParams) = updateDraft { it.copy(params = params) }

    /** 清空提示词和素材，模型和参数保留。 */
    fun clearDraft() {
        promptState.clearText()
        updateDraft { it.copy(prompt = "", assets = emptyList(), editingNodeId = null, inputRecordId = null) }
    }

    /** 不再修改原来那一项：输入区的内容保留，生成时另起一项。 */
    fun stopEditing() = updateDraft { it.copy(editingNodeId = null) }

    /** 切换模型。素材全部留在草稿里，参数跟着模型走，见 [withModel]。 */
    fun selectModel(provider: MediaGenerationProviderSetting, model: MediaGenerationModel) =
        updateDraft { it.switchTo(provider, model) }

    private fun MediaCreationDraft.switchTo(
        provider: MediaGenerationProviderSetting,
        model: MediaGenerationModel,
    ): MediaCreationDraft {
        val capabilities = provider.capabilities(model.kind, model.modelId) ?: return this
        val previous = currentSelection(this)
        return withModel(
            modelId = model.id,
            capabilities = capabilities,
            previousCapabilities = previous?.capabilities,
            sameShape = previous != null &&
                previous.provider::class == provider::class &&
                previous.model.kind == model.kind,
        )
    }

    // 素材还在写入时不能提交，否则付费请求可能缺少参考图或编辑图层。
    private fun prepareImages(block: suspend () -> Unit) {
        viewModelScope.launch {
            pendingImages++
            try {
                block()
            } finally {
                pendingImages--
            }
        }
    }

    /** 把相册里选的文件导入草稿。 */
    fun importAssets(uris: List<Uri>, type: MediaCreationAssetType, role: ImageRole) {
        if (draftState.value == null || uris.isEmpty()) return
        prepareImages {
            val dir = repository.draftDir(sessionId)
            val files = withContext(Dispatchers.IO) {
                uris.mapNotNull { uri ->
                    runCatching {
                        when (type) {
                            MediaCreationAssetType.IMAGE -> MediaCreationFiles.importImage(context, uri, dir)
                            MediaCreationAssetType.VIDEO -> MediaCreationFiles.importVideo(context, uri, dir)
                        }
                    }.onFailure {
                        Log.e(TAG, "Failed to import $uri", it)
                    }.getOrNull()
                }
            }
            if (files.size < uris.size) {
                _events.send(
                    MediaCreationEvent.Error(
                        context.getString(R.string.media_creation_page_files_unreadable, uris.size - files.size)
                    )
                )
            }
            files.forEach { addAsset(MediaCreationAsset(repository.relativePath(it), type, role)) }
        }
    }

    /**
     * 合成图替换底图；单独导出的蒙版或标注跟原图一起保留。
     */
    fun addSketch(result: SketchResult, role: ImageRole, source: MediaCreationAsset?) {
        if (draftState.value == null) return
        prepareImages {
            val file = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = repository.draftDir(sessionId).apply { mkdirs() }
                    File(dir, "${Uuid.random()}.${result.extension}").also { file ->
                        if (role.isEditLayer) {
                            MediaCreationFiles.saveEditLayer(result.bitmap, role, resolve(requireNotNull(source).path), file)
                        } else {
                            file.writeBytes(result.encode())
                        }
                    }
                }.onFailure {
                    Log.e(TAG, "Failed to save sketch", it)
                }.getOrNull()
            }
            if (file == null) {
                _events.send(MediaCreationEvent.Error(context.getString(R.string.media_creation_page_asset_add_failed)))
                return@prepareImages
            }
            val asset = MediaCreationAsset(
                path = repository.relativePath(file),
                role = role,
                sourcePath = source?.path?.takeIf { role.isEditLayer },
            )
            updateDraft { draft ->
                val assets = if (role.isEditLayer) {
                    if (draft.references().firstOrNull()?.path != source?.path) return@updateDraft draft
                    draft.assets.filterNot { it.role.isEditLayer } + asset
                } else if (source != null && source in draft.assets) {
                    draft.assets.map { if (it == source) asset else it }
                } else {
                    draft.assets + asset
                }
                draft.withAssets(assets)
            }
            if (draftState.value?.assets?.none { it.path == asset.path } == true) {
                cleanupRemovedDraftFiles(setOf(asset.path))
            }
        }
    }

    /** 本次会发出去的参考图，编辑图层依附其中第一张。首帧、尾帧在图像模型里也按参考图算。 */
    private fun MediaCreationDraft.references(): List<MediaCreationAsset> =
        currentSelection(this)?.capabilities?.let { assets.supportedBy(it) }.orEmpty()
            .filter { it.type == MediaCreationAssetType.IMAGE && it.role == ImageRole.REFERENCE }

    fun removeAsset(asset: MediaCreationAsset) = updateDraft { it.withAssets(it.assets - asset) }

    fun toggleMaskIsolation(mask: MediaCreationAsset) = updateDraft { draft ->
        draft.copy(assets = draft.assets.map { if (it == mask) it.copy(isolateMask = !it.isolateMask) else it })
    }

    fun setAssetRole(asset: MediaCreationAsset, role: ImageRole) = updateDraft { draft ->
        val source = draft.references().firstOrNull { it.path != asset.path }
        val updated = asset.copy(
            role = role,
            sourcePath = source?.path?.takeIf { role.isEditLayer },
            isolateMask = role == ImageRole.MASK && asset.isolateMask,
        )
        // 原位替换：挪动顺序会换掉编辑图层依附的首图。同一个位置上原来的那份让出来
        draft.withAssets(
            draft.assets
                .filter { it == asset || updated.slot == null || it.slot != updated.slot }
                .map { if (it == asset) updated else it }
        )
    }

    /**
     * 把一项产出作为图片素材放进输入区。当前模型不接受 [role] 时切换到能接受的模型（首帧、尾帧需要视频模型）。
     */
    fun useImage(output: MediaCreationOutput, role: ImageRole) {
        prepareImages {
            if (!ensureModel { role in it.imageRoles }) return@prepareImages
            addCopy(output.path, MediaCreationAssetType.IMAGE, role)
        }
    }

    /** 把一段视频作为参考视频放进输入区。 */
    fun useVideo(output: MediaCreationOutput) {
        viewModelScope.launch {
            if (!ensureModel { it.videoInput }) return@launch
            addCopy(output.path, MediaCreationAssetType.VIDEO)
        }
    }

    /** 续写：用视频的最后一帧作为下一段的首帧。 */
    fun continueVideo(output: MediaCreationOutput) {
        viewModelScope.launch {
            // 接口随视频返回了尾帧就用它，没有的话自己从视频里抽
            val framePath = output.lastFramePath?.let { copyToDraft(it) } ?: withContext(Dispatchers.IO) {
                val target = File(repository.draftDir(sessionId), "${Uuid.random()}.jpg")
                val extracted = MediaCreationFiles.extractFrame(repository.resolve(output.path), target, last = true)
                if (extracted) repository.relativePath(target) else null
            }
            if (framePath == null) {
                _events.send(
                    MediaCreationEvent.Error(context.getString(R.string.media_creation_page_last_frame_failed))
                )
                return@launch
            }
            if (!ensureModel { ImageRole.FIRST_FRAME in it.imageRoles }) {
                cleanupRemovedDraftFiles(setOf(framePath))
                return@launch
            }
            addAsset(MediaCreationAsset(framePath, MediaCreationAssetType.IMAGE, ImageRole.FIRST_FRAME))
        }
    }

    private suspend fun addCopy(path: String, type: MediaCreationAssetType, role: ImageRole = ImageRole.REFERENCE) {
        val copy = copyToDraft(path)
        if (copy == null) {
            _events.send(MediaCreationEvent.Error(context.getString(R.string.media_creation_page_asset_add_failed)))
            return
        }
        addAsset(MediaCreationAsset(copy, type, role))
    }

    /**
     * 把一条记录的产出复制进草稿目录，返回副本的路径：产出可能来自别的会话，那条记录或会话被删除时草稿不受影响。
     * 副本的名字由来源决定，同一个文件再选一次得到的还是同一份。复制不了时返回 null。
     */
    private suspend fun copyToDraft(path: String): String? {
        val source = repository.resolve(path)
        val rasterize = currentSelection()?.capabilities?.supportsImage26 == true &&
            source.extension.lowercase() in setOf("gif", "svg")
        val name = "${source.parentFile?.name}_${source.name}" + if (rasterize) ".png" else ""
        return service.withDraftCopyLock(sessionId) {
            withContext(Dispatchers.IO) {
                val target = File(repository.draftDir(sessionId), name)
                runCatching {
                    if (!target.isFile) {
                        if (rasterize) MediaCreationFiles.rasterizeReference(context, source, target)
                        else source.copyTo(target)
                    }
                    repository.relativePath(target)
                }.onFailure {
                    Log.e(TAG, "Failed to copy $path into the draft", it)
                    target.delete()
                }.getOrNull()
            }
        }
    }

    private fun addAsset(asset: MediaCreationAsset) = updateDraft { it.withAssets(it.assets + asset) }

    private fun updateDraft(transform: (MediaCreationDraft) -> MediaCreationDraft) {
        val before = draftState.value ?: return
        val after = transform(before)
        if (before.isEmpty != after.isEmpty) repository.trackDraft(vmDraftToken, sessionId.takeUnless { after.isEmpty })
        draftState.value = after
        if (before.assets != after.assets) {
            val afterPaths = after.assets.mapTo(HashSet()) { it.path }
            service.updateActiveDraftPaths(sessionId, vmDraftToken, afterPaths)
            val removedDraftPaths = before.assets
                .asSequence()
                .map { it.path }
                .filter { it !in afterPaths && isSessionDraftPath(it) }
                .toSet()
            if (removedDraftPaths.isNotEmpty()) {
                cleanupRemovedDraftFiles(removedDraftPaths)
            }
        }
    }

    private fun isSessionDraftPath(path: String): Boolean = service.isSessionDraftPath(sessionId, path)

    private fun cleanupRemovedDraftFiles(candidatePaths: Set<String>) {
        service.cleanupRemovedDraftFiles(sessionId, candidatePaths)
    }

    private fun currentSelection(draft: MediaCreationDraft? = draftState.value): MediaCreationModelSelection? =
        settingsStore.settingsFlow.value.mediaGenerationProviders.findSelection(draft?.modelId)

    // 当前模型不满足要求时换一个满足的；这里的要求（首尾帧、视频素材）都只有视频模型能满足
    private suspend fun ensureModel(requirement: (MediaGenerationCapabilities) -> Boolean): Boolean {
        if (currentSelection()?.capabilities?.let(requirement) == true) return true
        val candidates = settingsStore.settingsFlow.value.mediaGenerationProviders.flatMap { provider ->
            provider.models.mapNotNull { model ->
                provider.capabilities(model.kind, model.modelId)?.takeIf(requirement)
                    ?.let { MediaCreationModelSelection(provider, model, it) }
            }
        }
        if (candidates.isEmpty()) {
            _events.send(MediaCreationEvent.Error(context.getString(R.string.media_creation_page_no_video_model)))
            return false
        }
        // 优先用上一次生成视频时的模型
        val recent = repository.getLatestRecordOfKind(MediaKind.VIDEO)
        val target = candidates.find { it.provider.id == recent?.providerId && it.model.modelId == recent.modelId }
            ?: candidates.first()
        selectModel(target.provider, target.model)
        return true
    }

    // ---- 生成 ----

    /** 提交输入区里当前模型用得上的内容。提交成功后清空提示词和发出去的素材，没参与的素材、模型和参数保留。 */
    fun generate() {
        if (preparingImages || generateJob?.isActive == true) return
        syncPrompt()
        val submitted = draftState.value ?: return
        val selection = currentSelection(submitted)
        if (selection == null) {
            _events.trySend(
                MediaCreationEvent.Error(context.getString(R.string.media_creation_page_select_model_first))
            )
            return
        }
        if (!submitted.canSubmit(selection.capabilities)) return
        generateJob = submit(
            MediaCreationSubmission(
                sessionId = sessionId,
                nodeId = submitted.editingNodeId,
                provider = selection.provider,
                model = selection.model,
                prompt = submitted.prompt,
                params = submitted.params,
                assets = submitted.assets.supportedBy(selection.capabilities),
                inputRecordId = submitted.inputRecordId,
            ),
            selection.capabilities,
        ) {
            // 重跑的不同版本可能共用完全相同的素材和提示词。
            if (draftState.value?.inputRecordId != submitted.inputRecordId) return@submit
            val untouched = promptState.text.toString() == submitted.prompt &&
                draftState.value?.assets == submitted.assets
            if (untouched) {
                promptState.clearText()
                updateDraft { it.afterSubmit(selection.capabilities) }
            } else {
                // 提交期间又动过输入区：新的内容留着，但不再算作对原来那一项的修改
                updateDraft {
                    if (it.editingNodeId == submitted.editingNodeId) it.copy(editingNodeId = null) else it
                }
            }
        }
    }

    /** 用同样的输入和参数再生成一次，作为同一项的新版本。 */
    fun rerun(record: MediaCreationRecord) {
        val provider = settingsStore.settingsFlow.value.mediaGenerationProviders.find { it.id == record.providerId }
        val capabilities = provider?.capabilities(record.kind, record.modelId)
        if (provider == null || capabilities == null) {
            _events.trySend(
                MediaCreationEvent.Error(
                    context.getString(R.string.media_creation_error_provider_deleted, record.providerName)
                )
            )
            return
        }
        submit(
            MediaCreationSubmission(
                sessionId = record.sessionId,
                nodeId = record.nodeId,
                provider = provider,
                model = MediaGenerationModel(modelId = record.modelId, kind = record.kind),
                prompt = record.prompt,
                params = record.params,
                assets = record.inputs,
                inputRecordId = record.id,
            ),
            capabilities,
        )
    }

    private fun submit(
        submission: MediaCreationSubmission,
        capabilities: MediaGenerationCapabilities,
        onSubmitted: () -> Unit = {},
    ): Job? {
        if (capabilities.requiresRemoteInputs && submission.assets.isNotEmpty() && !remoteFileStore.isConfigured) {
            _events.trySend(MediaCreationEvent.UploadNotConfigured)
            return null
        }
        if (!capabilities.supportsImage26 && submission.params.image26 != null) {
            _events.trySend(MediaCreationEvent.Error(context.getString(R.string.media_image26_model_changed)))
            return null
        }
        if (capabilities.supportsImage26) {
            submission.params.image26Error()?.let {
                _events.trySend(MediaCreationEvent.Error(context.getString(it)))
                return null
            }
        }
        // 接口必填的参数没有设置时用默认值，记录里保存的就是实际下发的值
        val defaults = submission.provider.presets(submission.model.kind).defaults
        val completed = submission.copy(params = submission.params.withRequired(capabilities, defaults))
        // UNDISPATCHED 确保 service.submit 在返回前立即同步登记提交中草稿保护，消除提交与移除草稿之间的竞态窗口
        return viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                val record = service.submit(completed)
                _submitted.tryEmit(MediaCreationSubmitted(record.nodeId, repository.getNodePosition(record.nodeId)))
                onSubmitted()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Failed to submit", e)
                _events.send(
                    MediaCreationEvent.Error(e.message ?: context.getString(R.string.media_creation_page_submit_failed))
                )
            }
        }
    }

    /** 把一条记录的提示词、素材和参数填回输入区，之后生成的结果成为它所在那一项的新版本。 */
    fun editFrom(record: MediaCreationRecord) {
        updateDraft { draft ->
            val providers = settingsStore.settingsFlow.value.mediaGenerationProviders
            val provider = providers.find { it.id == record.providerId }
            val model = provider?.models?.find { it.modelId == record.modelId && it.kind == record.kind }
            // 模型还在且当前支持就切回去；否则保留当前模型和参数，只带回提示词和素材
            val selected = if (provider == null || model == null || provider.capabilities(model.kind, model.modelId) == null) draft
            else draft.switchTo(provider, model).copy(params = record.params)
            selected.copy(
                prompt = record.prompt,
                editingNodeId = record.nodeId,
                inputRecordId = record.id,
            ).withAssets(record.inputs.map { asset ->
                if (asset.role.isEditLayer && asset.sourcePath == null) {
                    asset.copy(sourcePath = record.inputs.firstOrNull { it.role == ImageRole.REFERENCE }?.path)
                } else asset
            })
        }
        promptState.setTextAndPlaceCursorAtEnd(record.prompt)
    }

    fun retry(record: MediaCreationRecord) {
        viewModelScope.launch { service.retry(record.id) }
    }

    fun cancel(record: MediaCreationRecord) {
        viewModelScope.launch { service.cancel(record.id) }
    }

    /** 让时间线上的一项显示上一个（[offset] 为 -1）或下一个（1）版本。 */
    fun switchVersion(node: MediaCreationNode, offset: Int) {
        viewModelScope.launch { repository.switchVersion(node.id, offset) }
    }

    /** 删除一个版本；它是所在项唯一的版本时，这一项也从时间线上消失。 */
    fun delete(record: MediaCreationRecord) {
        viewModelScope.launch {
            service.deleteRecord(record.id)
            val removed = if (repository.hasNode(record.nodeId)) emptySet() else setOf(record.nodeId)
            forgetDeletedInputs(setOf(record.id), removed)
        }
    }

    private fun forgetDeletedInputs(records: Set<Uuid>, nodes: Set<Uuid>) {
        val recordDirs = records.map { repository.relativePath(repository.recordDir(sessionId, it)) + File.separator }
        updateDraft { draft ->
            val removedSource = draft.inputRecordId in records
            draft.withAssets(
                draft.assets.filterNot { asset ->
                    recordDirs.any { asset.path.startsWith(it) } ||
                        removedSource && service.isSessionInputPath(sessionId, asset.path)
                }
            ).copy(
                editingNodeId = draft.editingNodeId.takeUnless { it in nodes },
                inputRecordId = draft.inputRecordId.takeUnless { removedSource },
            )
        }
    }

    // ---- 多选 ----

    /** 进入多选状态，[nodeId] 非空时顺带选中它。 */
    fun startSelection(nodeId: Uuid? = null) {
        _selectedNodes.update { selected -> (selected ?: emptySet()) + listOfNotNull(nodeId) }
    }

    fun endSelection() {
        _selectedNodes.value = null
    }

    fun toggleSelection(nodeId: Uuid) {
        _selectedNodes.update { selected ->
            selected?.let { if (nodeId in it) it - nodeId else it + nodeId }
        }
    }

    /** 选中时间线上的所有项，包括还没有加载出来的。 */
    fun selectAll() {
        viewModelScope.launch {
            val all = repository.getSelectedRecordsOfSession(sessionId).map { it.nodeId }.toSet()
            // 查询期间退出了多选的话不再进入
            _selectedNodes.update { selected -> selected?.let { all } }
        }
    }

    fun clearSelection() {
        _selectedNodes.update { selected -> selected?.let { emptySet() } }
    }

    /** 选中的各项当前显示的版本里所有的产出，从最早的一项排起。 */
    suspend fun getSelectedOutputs(): List<MediaCreationOutput> {
        val selected = _selectedNodes.value.orEmpty()
        return repository.getSelectedRecordsOfSession(sessionId)
            .filter { it.nodeId in selected && it.status == MediaCreationStatus.SUCCEEDED }
            .flatMap { it.outputs }
    }

    /** 删除选中的项，连同它们的所有版本，然后退出多选。 */
    fun deleteSelected() {
        val nodeIds = _selectedNodes.value?.takeIf { it.isNotEmpty() } ?: return
        _selectedNodes.value = null
        viewModelScope.launch {
            val records = service.deleteNodes(sessionId, nodeIds)
            forgetDeletedInputs(records.toSet(), nodeIds)
        }
    }

    companion object {
        private const val RECENT_RECORD_LIMIT = 60
        private val DRAFT_SAVE_DELAY = 500.milliseconds
    }
}

private fun List<MediaGenerationProviderSetting>.findSelection(modelId: Uuid?): MediaCreationModelSelection? {
    if (modelId == null) return null
    forEach { provider ->
        val model = provider.models.find { it.id == modelId } ?: return@forEach
        val capabilities = provider.capabilities(model.kind, model.modelId) ?: return@forEach
        return MediaCreationModelSelection(provider, model, capabilities)
    }
    return null
}
