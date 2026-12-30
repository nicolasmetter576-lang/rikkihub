package me.rerere.rikkihub.ui.pages.assistant.detail

import android.util.Log
import androidx.core.net.toUri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.ui.hooks.WorkspaceSelection
import me.rerere.rikkihub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkihub.data.ai.MemoryConsolidationStatus
import me.rerere.rikkihub.data.ai.migrateMemoryToGlobal
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.mergeObjectEdits
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.files.SkillManager
import me.rerere.rikkihub.data.files.SkillMetadata
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Avatar
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.DistillEntrySource
import me.rerere.rikkihub.data.model.MemoryFile
import me.rerere.rikkihub.data.model.Tag
import me.rerere.rikkihub.data.model.defaultDistillInsertBeforeIdentifier
import me.rerere.rikkihub.data.model.distillEntrySource
import me.rerere.rikkihub.data.model.newPromptTextEntry
import me.rerere.rikkihub.data.model.preservingDistillMetadataFrom
import me.rerere.rikkihub.data.model.withDistillEntryLiteral
import me.rerere.rikkihub.data.model.withEntryAdded
import me.rerere.rikkihub.data.model.withPromptEntryRemoved
import me.rerere.rikkihub.data.repository.MemoryConflictStrategy
import me.rerere.rikkihub.data.repository.MemoryMigrationOutcome
import me.rerere.rikkihub.data.repository.MemoryMigrationPreview
import me.rerere.rikkihub.data.repository.MemoryRepository
import me.rerere.rikkihub.data.repository.memoryId
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.tavern.core.PromptRole
import kotlin.uuid.Uuid

private const val TAG = "AssistantDetailVM"

/**
 * 进程内按助手保留的未解决提示词草稿冲突与写入回执流。
 * 失焦或离开提示词页后在 [AppScope] 内才检测到并发冲突时，原条目最新内容与本地草稿双方均不丢失，
 * 重新进入提示词页或详情页可继续对照处理。不写日志或全局事件，避免泄露私稿正文。
 */
private object RetainedPromptConflicts {
    private val conflictsByAssistant = MutableStateFlow<Map<Uuid, Map<String, PromptDraftConflict>>>(emptyMap())
    private val receiptBus = MutableSharedFlow<Pair<Uuid, PromptWriteReceipt>>(extraBufferCapacity = 16)

    fun conflictsFor(assistantId: Uuid): List<PromptDraftConflict> =
        conflictsByAssistant.value[assistantId]?.values
            ?.sortedWith(compareBy<PromptDraftConflict> { it.detectedAtMillis }.thenBy { it.entryId })
            .orEmpty()

    fun conflictFor(assistantId: Uuid, entryId: String): PromptDraftConflict? =
        conflictsByAssistant.value[assistantId]?.get(entryId)

    fun observe(assistantId: Uuid): Flow<List<PromptDraftConflict>> =
        conflictsByAssistant.map { byAssistant ->
            byAssistant[assistantId]?.values
                ?.sortedWith(compareBy<PromptDraftConflict> { it.detectedAtMillis }.thenBy { it.entryId })
                .orEmpty()
        }.distinctUntilChanged()

    fun receiptsFor(assistantId: Uuid): Flow<PromptWriteReceipt> =
        receiptBus.filter { it.first == assistantId }.map { it.second }

    fun upsert(assistantId: Uuid, conflict: PromptDraftConflict) {
        conflictsByAssistant.update { all ->
            val current = all[assistantId].orEmpty()
            if (current[conflict.entryId] == conflict) return@update all
            all + (assistantId to (current + (conflict.entryId to conflict)))
        }
    }

    fun remove(assistantId: Uuid, entryId: String) {
        conflictsByAssistant.update { all ->
            val current = all[assistantId] ?: return@update all
            if (entryId !in current) return@update all
            val next = current - entryId
            if (next.isEmpty()) all - assistantId else all + (assistantId to next)
        }
    }

    fun clearAssistant(assistantId: Uuid) {
        conflictsByAssistant.update { all ->
            if (assistantId in all) all - assistantId else all
        }
    }

    fun emitReceipt(assistantId: Uuid, receipt: PromptWriteReceipt) {
        receiptBus.tryEmit(assistantId to receipt)
    }
}

internal fun clearRetainedPromptConflicts(assistantId: Uuid) {
    RetainedPromptConflicts.clearAssistant(assistantId)
}

class AssistantDetailVM(
    private val id: String,
    private val settingsStore: SettingsStore,
    private val memoryRepository: MemoryRepository,
    private val memoryConsolidationScheduler: MemoryConsolidationScheduler,
    private val filesManager: FilesManager,
    private val skillManager: SkillManager,
    private val workspaceRepository: WorkspaceRepository,
    private val appScope: AppScope,
) : ViewModel() {
    private val assistantId = Uuid.parse(id)

    private val _skills = MutableStateFlow<List<SkillMetadata>>(emptyList())
    val skills = _skills.asStateFlow()

    init {
        viewModelScope.launch(Dispatchers.IO) {
            _skills.value = skillManager.listSkills()
        }
    }

    val settings: StateFlow<Settings> =
        settingsStore.settingsFlow.stateIn(viewModelScope, SharingStarted.Eagerly, Settings.dummy())

    val mcpServerConfigs = settingsStore
        .settingsFlow.map { settings ->
            settings.mcpServers
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    val assistant: StateFlow<Assistant> = settingsStore
        .settingsFlow
        .map { settings ->
            settings.assistants.find { it.id == assistantId } ?: Assistant()
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = Assistant()
        )

    // 助手刚加载出来前是占位的 Assistant()，id 不对，不能拿它查记忆库
    private val memoryIdFlow = assistant
        .map { currentAssistant -> currentAssistant.takeIf { it.id == assistantId }?.memoryId ?: assistantId.toString() }
        .distinctUntilChanged()

    val memories: StateFlow<List<MemoryFile>> = memoryIdFlow
        .flatMapLatest { memoryId -> memoryRepository.getFilesFlow(memoryId) }
        .stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    val memoryConsolidation: StateFlow<MemoryConsolidationStatus> = memoryIdFlow
        .flatMapLatest { memoryId -> memoryConsolidationScheduler.statusOf(memoryId) }
        .stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = MemoryConsolidationStatus()
        )

    /** 本助手独立记忆库的文件数（即使开启全局记忆仍独立统计，用于提示原私有记忆仍保留） */
    val privateMemoryCount: StateFlow<Int> = memoryRepository
        .getFileCountFlow(assistantId.toString())
        .stateIn(scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = 0)

    /** 全局共享记忆库的文件数 */
    val globalMemoryCount: StateFlow<Int> = memoryRepository
        .getFileCountFlow(MemoryRepository.GLOBAL_MEMORY_ID)
        .stateIn(scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = 0)

    val globalMemoryDreamRunning: StateFlow<Boolean> = memoryConsolidationScheduler
        .statusOf(MemoryRepository.GLOBAL_MEMORY_ID)
        .map { it.running }
        .stateIn(scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = false)

    val globalMemoryAssistantCount: StateFlow<Int> = settingsStore
        .settingsFlow
        .map { settings -> settings.assistants.count { it.enableMemory && it.useGlobalMemory } }
        .stateIn(scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = 0)

    val providers = settingsStore
        .settingsFlow
        .map { settings ->
            settings.providers
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    val tags = settingsStore
        .settingsFlow
        .map { settings ->
            settings.assistantTags
        }.stateIn(
            scope = viewModelScope, started = SharingStarted.Eagerly, initialValue = emptyList()
        )

    val workspaces: StateFlow<List<WorkspaceEntity>> = workspaceRepository
        .listFlow()
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = emptyList(),
        )

    fun updateTags(tagIds: List<Uuid>, tags: List<Tag>) {
        appScope.launch {
            val saved = settingsStore.tryUpdate { settings ->
                settings.copy(
                    assistantTags = tags
                )
            }
            if (!saved) return@launch
            update(
                assistant.value.copy(
                    tags = tagIds.toList()
                )
            )
            Log.d(TAG, "updateTags: ${tagIds.joinToString(",")}")
            cleanupUnusedTags()
        }
    }

    fun cleanupUnusedTags() {
        appScope.launch {
            settingsStore.tryUpdate { settings ->
                val validTagIds = settings.assistantTags.map { it.id }.toSet()

                // 清理 assistant 中的无效 tag id
                val cleanedAssistants = settings.assistants.map { assistant ->
                    val validTags = assistant.tags.filter { tagId ->
                        validTagIds.contains(tagId)
                    }
                    if (validTags.size != assistant.tags.size) {
                        assistant.copy(tags = validTags)
                    } else {
                        assistant
                    }
                }

                // 获取清理后的 assistant 中使用的 tag id
                val usedTagIds = cleanedAssistants.flatMap { it.tags }.toSet()

                // 清理未使用的 tags
                val cleanedTags = settings.assistantTags.filter { tag ->
                    usedTagIds.contains(tag.id)
                }

                settings.copy(
                    assistants = cleanedAssistants,
                    assistantTags = cleanedTags
                )
            }
        }
    }

    suspend fun updateCollaboration(
        source: Assistant, config: CollaborationConfig?, displayed: CollaborationConfig, chooseMode: Boolean = false,
    ) {
        require(source.id == assistantId)
        settingsStore.updateAssistantCollaboration(assistantId, config, source, displayed, chooseMode)
    }

    // 正文防抖、焦点切换和拖动可能连续提交。每次都在写锁内修改最新预设，避免整份 promptPreset 相互覆盖。
    internal fun updatePrompt(change: (Assistant) -> Assistant) {
        appScope.launch {
            settingsStore.tryUpdate { latest ->
                latest.copy(assistants = latest.assistants.map { if (it.id == assistantId) change(it) else it })
            }
        }
    }

    /** 本助手待处理的提示词草稿并发冲突（含离开页面后在写锁中触发的保留草稿）。 */
    internal val promptDraftConflicts: StateFlow<List<PromptDraftConflict>> =
        RetainedPromptConflicts.observe(assistantId)
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.Eagerly,
                initialValue = RetainedPromptConflicts.conflictsFor(assistantId),
            )

    /** 提示词条目正文写入、冲突、另存副本与写失败回执流，供界面提示与冲突展示。 */
    internal val promptWriteReceipts: Flow<PromptWriteReceipt> =
        RetainedPromptConflicts.receiptsFor(assistantId)

    private var promptDraftsInitialized = false

    /** 绑定写锁基线校验、回执通知与跨离页冲突保留的提示词草稿管理器，供提示词页复用。 */
    internal val promptDrafts: PromptDrafts by lazy {
        promptDraftsInitialized = true
        PromptDrafts(
            committer = PromptEntryCommitter { entryId, expectedContent, newContent, entryName, token, onReceipt ->
                commitPromptEntryContent(
                    entryId = entryId,
                    expectedContent = expectedContent,
                    newContent = newContent,
                    entryName = entryName,
                    token = token,
                    onReceipt = onReceipt,
                )
            },
            onConflictUpdated = { conflict ->
                RetainedPromptConflicts.upsert(assistantId, conflict)
            },
            onConflictCleared = { entryId ->
                RetainedPromptConflicts.remove(assistantId, entryId)
            },
        ).apply {
            restoreConflicts(RetainedPromptConflicts.conflictsFor(assistantId))
            val current = assistant.value
            if (current.id == assistantId) {
                sync(current)
            }
        }
    }

    /**
     * 在 Settings 写锁内按冻结基线 [expectedContent] 逐项比对并写入提示词正文。
     * 若目标条目已被并发修改或删除，不覆盖最新内容也不复活已删条目，保留双方并返回冲突回执。
     */
    internal fun commitPromptEntryContent(
        entryId: String,
        expectedContent: String,
        newContent: String,
        entryName: String = "",
        token: Long = 0L,
        originalBaseline: String = expectedContent,
        onReceipt: (PromptWriteReceipt) -> Unit = {},
    ) {
        appScope.launch {
            var outcome: PromptWriteReceipt? = null
            val saved = settingsStore.tryUpdate { latest ->
                val current = latest.assistants.find { it.id == assistantId }
                if (current == null) {
                    outcome = PromptWriteReceipt.Conflict(
                        conflict = PromptDraftConflict(
                            entryId = entryId,
                            entryName = entryName,
                            baselineContent = originalBaseline,
                            latestContent = null,
                            draftContent = newContent,
                            entryMissing = true,
                        ),
                        token = token,
                    )
                    return@tryUpdate latest
                }
                val (updated, receipt) = applyPromptEntryContentEdit(
                    current = current,
                    entryId = entryId,
                    expectedContent = expectedContent,
                    newContent = newContent,
                    entryName = entryName,
                    token = token,
                    originalBaseline = originalBaseline,
                )
                outcome = receipt
                if (updated === current) latest
                else latest.copy(assistants = latest.assistants.map { if (it.id == assistantId) updated else it })
            }
            val finalOutcome = outcome
            val receipt = when {
                !saved && finalOutcome !is PromptWriteReceipt.Conflict -> PromptWriteReceipt.Failed(
                    entryId = entryId,
                    entryName = entryName,
                    baselineContent = originalBaseline,
                    draftContent = newContent,
                    token = token,
                )
                finalOutcome != null -> finalOutcome
                else -> PromptWriteReceipt.Failed(
                    entryId = entryId,
                    entryName = entryName,
                    baselineContent = originalBaseline,
                    draftContent = newContent,
                    token = token,
                )
            }
            recordPromptWriteReceipt(receipt)
            onReceipt(receipt)
        }
    }

    /** 冲突解决：以用户已核对的当前最新正文为基线，强制写入本地草稿。若期间再次变化则刷新冲突不盲覆盖。 */
    internal fun resolvePromptConflictKeepMine(entryId: String) {
        val conflict = (if (promptDraftsInitialized) promptDrafts.conflictFor(entryId) else null)
            ?: RetainedPromptConflicts.conflictFor(assistantId, entryId)
            ?: return
        val expectedLatest = conflict.latestContent ?: return
        if (conflict.entryMissing) return
        commitPromptEntryContent(
            entryId = entryId,
            expectedContent = expectedLatest,
            newContent = conflict.draftContent,
            entryName = conflict.entryName,
            token = 0L,
            originalBaseline = conflict.baselineContent,
            onReceipt = { receipt ->
                if (promptDraftsInitialized) promptDrafts.applyReceipt(receipt)
            },
        )
    }

    /** 冲突解决：采用助手最新内容（或关闭已消失条目的本地草稿），放弃冲突草稿。 */
    internal fun resolvePromptConflictKeepLatest(entryId: String) {
        if (promptDraftsInitialized) {
            promptDrafts.acceptLatest(entryId)
        } else {
            RetainedPromptConflicts.remove(assistantId, entryId)
        }
    }

    /**
     * 冲突解决：保留原条目最新内容及其来源映射不变，将本地草稿另存为一条独立新条目。
     * 原条目来自提炼文风时，新副本仅继承字面选择（不继承来源与重合入目标）。
     */
    internal fun resolvePromptConflictSaveCopy(entryId: String, copyName: String? = null) {
        val conflict = (if (promptDraftsInitialized) promptDrafts.conflictFor(entryId) else null)
            ?: RetainedPromptConflicts.conflictFor(assistantId, entryId)
            ?: return
        appScope.launch {
            var outcome: PromptWriteReceipt? = null
            val saved = settingsStore.tryUpdate { latest ->
                val current = latest.assistants.find { it.id == assistantId }
                if (current == null) {
                    outcome = PromptWriteReceipt.Failed(
                        entryId = entryId,
                        entryName = conflict.entryName,
                        baselineContent = conflict.baselineContent,
                        draftContent = conflict.draftContent,
                        token = 0L,
                    )
                    return@tryUpdate latest
                }
                val layoutEntries = current.promptPreset.layout().entries
                val origIndex = layoutEntries.indexOfFirst { it.identifier == entryId }
                val originalEntry = layoutEntries.getOrNull(origIndex)
                    ?: current.promptPreset.prompts.firstOrNull { it.identifier == entryId }
                val baseName = originalEntry?.name?.takeIf { it.isNotBlank() }
                    ?: conflict.entryName.takeIf { it.isNotBlank() }
                    ?: entryId
                val resolvedCopyName = copyName?.takeIf { it.isNotBlank() } ?: "$baseName (2)"
                val newEntryId = Uuid.random().toString()
                val baseNewEntry = newPromptTextEntry(
                    name = resolvedCopyName,
                    content = conflict.draftContent,
                    identifier = newEntryId,
                    enabled = originalEntry?.enabled ?: true,
                )
                val newEntry = if (originalEntry != null) {
                    baseNewEntry.copy(
                        role = originalEntry.role ?: PromptRole.SYSTEM,
                        injectionPosition = originalEntry.injectionPosition,
                        injectionDepth = originalEntry.injectionDepth,
                        injectionOrder = originalEntry.injectionOrder,
                        injectionTrigger = originalEntry.injectionTrigger,
                    )
                } else {
                    baseNewEntry
                }
                val beforeId = if (origIndex >= 0) {
                    layoutEntries.getOrNull(origIndex + 1)?.identifier
                        ?: current.defaultDistillInsertBeforeIdentifier()
                } else {
                    current.defaultDistillInsertBeforeIdentifier()
                }
                var updated = current.copy(
                    promptPreset = current.promptPreset.withEntryAdded(newEntry, beforeIdentifier = beforeId),
                )
                val sourceMeta = current.distillEntrySource(entryId)
                    ?: current.distillDeletedSources.values.firstOrNull { it.entryId == entryId }?.previousSource
                if (sourceMeta != null || conflict.isDistillEntry) {
                    val literal = sourceMeta?.literalText ?: conflict.literalText
                    updated = updated.copy(
                        distillEntrySources = updated.distillEntrySources + (newEntryId to DistillEntrySource(literalText = literal)),
                    )
                }
                outcome = PromptWriteReceipt.CopySaved(
                    entryId = entryId,
                    entryName = conflict.entryName,
                    copiedEntryId = newEntryId,
                    copiedEntryName = resolvedCopyName,
                )
                latest.copy(assistants = latest.assistants.map { if (it.id == assistantId) updated else it })
            }
            val finalOutcome = outcome
            val receipt = if (saved && finalOutcome is PromptWriteReceipt.CopySaved) {
                finalOutcome
            } else {
                PromptWriteReceipt.Failed(
                    entryId = entryId,
                    entryName = conflict.entryName,
                    baselineContent = conflict.baselineContent,
                    draftContent = conflict.draftContent,
                    token = 0L,
                )
            }
            recordPromptWriteReceipt(receipt)
            if (promptDraftsInitialized) promptDrafts.applyReceipt(receipt)
        }
    }

    /** 重试写失败后保留在本地的提示词正文草稿。 */
    internal fun retryPromptSave(entryId: String) {
        if (promptDraftsInitialized) promptDrafts.retry(entryId)
    }

    /** 主动提交全部待保存提示词草稿（如进入提炼合入前）。 */
    internal fun commitPendingPromptDrafts() {
        if (promptDraftsInitialized) promptDrafts.commitAll()
    }

    /** 显式删除提示词条目：清理本页草稿并同笔在最新助手上移除条目及写入提炼删除记录。 */
    internal fun removePromptEntry(entryId: String) {
        if (promptDraftsInitialized) {
            promptDrafts.discard(entryId)
        } else {
            RetainedPromptConflicts.remove(assistantId, entryId)
        }
        updatePrompt { it.withPromptEntryRemoved(entryId) }
    }

    /** 切换已存在提炼条目的字面文本开关（在写锁内仅对当前仍存在的对应条目生效）。 */
    internal fun setPromptEntryLiteral(entryId: String, literal: Boolean) {
        updatePrompt { it.withDistillEntryLiteral(entryId, literal) }
    }

    private fun recordPromptWriteReceipt(receipt: PromptWriteReceipt) {
        when (receipt) {
            is PromptWriteReceipt.Committed -> RetainedPromptConflicts.remove(assistantId, receipt.entryId)
            is PromptWriteReceipt.CopySaved -> RetainedPromptConflicts.remove(assistantId, receipt.entryId)
            is PromptWriteReceipt.Conflict -> RetainedPromptConflicts.upsert(assistantId, receipt.conflict)
            is PromptWriteReceipt.Failed -> Unit
        }
        RetainedPromptConflicts.emitReceipt(assistantId, receipt)
    }

    internal fun changeWorkspaces(seen: Assistant, bindingId: String, workspaceIds: List<Uuid>) {
        WorkspaceSelection.select(settingsStore, appScope, seen, bindingId, workspaceIds, workspaces.value)
    }

    fun update(assistant: Assistant, old: Assistant = this.assistant.value) {
        // 写入必须活到 VM 销毁之后（CommitOnDoneTextField 在 onDispose 提交）。
        // 页面提交的是整份助手：以页面读取时的助手为基线算出这次改了哪些字段，只把这些
        // 字段写到最新的助手上。快速输入时基线可能落后于最新值，按字段合并不会冲突丢字，
        // 也不会把别处（网页端、配置技能）刚改的其他字段改回旧值。
        // 文件清理只在提交成功后、且无其他引用时进行。
        if (old.id != assistant.id || old == assistant) return
        appScope.launch {
            var replaced: Pair<Assistant, Assistant>? = null
            val committed = settingsStore.tryUpdate { latest ->
                val current = latest.assistants.find { it.id == assistant.id } ?: return@tryUpdate latest
                val merged = mergeObjectEdits(Assistant.serializer(), old, assistant, current)
                    .let { it.copy(
                        enabledSkills = current.enabledSkills,
                        collaboration = current.collaboration,
                        workspaceId = current.workspaceId,
                        extraWorkspaceIds = current.extraWorkspaceIds,
                        subagents = current.subagents,
                        defaultGenericSubagentEnabled = current.defaultGenericSubagentEnabled,
                    ) }
                    .preservingDistillMetadataFrom(current)
                replaced = current to merged
                latest.copy(assistants = latest.assistants.map { if (it.id == assistant.id) merged else it })
            }
            replaced?.takeIf { committed }?.let { (before, after) ->
                releaseReplacedFiles(before, after)
                if (before.useGlobalMemory != after.useGlobalMemory || before.enableMemory != after.enableMemory) {
                    memoryConsolidationScheduler.onAssistantMemoryScopeChanged(
                        assistantId = assistantId,
                        oldMemoryId = before.memoryId,
                        newMemoryId = after.memoryId,
                    )
                }
            }
        }
    }

    private suspend fun releaseReplacedFiles(old: Assistant, new: Assistant) {
        val latest = settingsStore.settingsSnapshot()
        val stillReferenced = buildSet {
            latest.assistants.forEach { a ->
                (a.avatar as? Avatar.Image)?.let { add(it.url) }
                a.background?.let { add(it) }
            }
        }
        if (old.avatar is Avatar.Image && old.avatar != new.avatar && old.avatar.url !in stillReferenced) {
            checkAvatarDelete(old, new)
        }
        if (old.background != null && old.background != new.background && old.background !in stillReferenced) {
            checkBackgroundDelete(old, new)
        }
    }

    /** 当前助手读写的记忆库 */
    val memoryId: String
        get() = assistant.value.takeIf { it.id == assistantId }?.memoryId ?: assistantId.toString()

    /** 立即做梦：先整理所有待整理的对话，再把整个记忆库清理一遍 */
    fun organizeMemory() {
        memoryConsolidationScheduler.organize(memoryId)
    }

    fun cancelDream() {
        memoryConsolidationScheduler.cancel(memoryId)
    }

    suspend fun countBackfillCandidates(sinceMs: Long): Int =
        memoryConsolidationScheduler.countBackfillCandidates(memoryId, sinceMs)

    fun backfillMemory(sinceMs: Long) {
        memoryConsolidationScheduler.backfill(memoryId, sinceMs)
    }

    suspend fun previewMigrateToGlobal(): MemoryMigrationPreview =
        memoryRepository.previewMigration(
            fromMemoryId = assistantId.toString(),
            toMemoryId = MemoryRepository.GLOBAL_MEMORY_ID,
        )

    suspend fun migrateToGlobal(
        strategy: MemoryConflictStrategy,
        syncMarks: Boolean,
        seen: Map<String, String>,
    ): MemoryMigrationOutcome =
        migrateMemoryToGlobal(memoryRepository, memoryConsolidationScheduler, assistantId, strategy, syncMarks, seen)

    fun deleteMemory(memory: MemoryFile) {
        val memoryId = memoryId
        appScope.launch {
            memoryRepository.deleteFile(memoryId, memory.path)
        }
    }

    fun checkAvatarDelete(old: Assistant, new: Assistant) {
        if (old.avatar is Avatar.Image && old.avatar != new.avatar) {
            filesManager.deleteChatFiles(listOf(old.avatar.url.toUri()))
        }
    }

    fun checkBackgroundDelete(old: Assistant, new: Assistant) {
        val oldBackground = old.background
        val newBackground = new.background

        if (oldBackground != null && oldBackground != newBackground) {
            try {
                val oldUri = oldBackground.toUri()
                if (oldUri.scheme == "content" || oldUri.scheme == "file") {
                    filesManager.deleteChatFiles(listOf(oldUri))
                }
            } catch (e: Exception) {
                Log.w(TAG, "Failed to delete background file: $oldBackground", e)
            }
        }
    }
}
