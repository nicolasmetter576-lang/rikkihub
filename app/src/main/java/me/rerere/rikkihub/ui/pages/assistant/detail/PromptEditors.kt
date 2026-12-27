package me.rerere.rikkihub.ui.pages.assistant.detail

import androidx.annotation.StringRes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Settings03
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.EntryPlacement
import me.rerere.rikkihub.data.model.DistillEntrySource
import me.rerere.rikkihub.data.model.distillEntrySource
import me.rerere.rikkihub.data.model.placement
import me.rerere.rikkihub.data.model.withEntryUpdated
import me.rerere.rikkihub.data.model.withPlacement
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.tavern.core.PromptRole
import me.rerere.tavern.prompt.PromptEntry
import me.rerere.tavern.prompt.PromptPreset

/** 提示词条目正文并发冲突或原条目消失时保留的双方内容，供界面对照选择或另存副本。 */
internal data class PromptDraftConflict(
    val entryId: String,
    val entryName: String,
    val baselineContent: String,
    val latestContent: String?,
    val draftContent: String,
    val entryMissing: Boolean = latestContent == null,
    val isDistillEntry: Boolean = false,
    val literalText: Boolean = false,
    val detectedAtMillis: Long = System.currentTimeMillis(),
    val linkedSource: DistillEntrySource? = null,
)

/** 提示词条目正文在写锁中核对后的回执，供 [PromptDrafts] 推进原值及界面通知。 */
internal sealed interface PromptWriteReceipt {
    val entryId: String
    val entryName: String

    data class Committed(
        override val entryId: String,
        override val entryName: String,
        val previousContent: String,
        val writtenContent: String,
        val token: Long,
        @StringRes val noticeRes: Int = R.string.distill_saved,
    ) : PromptWriteReceipt

    data class Conflict(
        val conflict: PromptDraftConflict,
        val token: Long,
        @StringRes val titleRes: Int = R.string.distill_conflict_title,
        @StringRes val descriptionRes: Int = R.string.distill_conflict_desc,
    ) : PromptWriteReceipt {
        override val entryId: String get() = conflict.entryId
        override val entryName: String get() = conflict.entryName
    }

    data class CopySaved(
        override val entryId: String,
        override val entryName: String,
        val copiedEntryId: String,
        val copiedEntryName: String,
        @StringRes val noticeRes: Int = R.string.distill_saved,
    ) : PromptWriteReceipt

    data class Failed(
        override val entryId: String,
        override val entryName: String,
        val baselineContent: String,
        val draftContent: String,
        val token: Long,
        @StringRes val messageRes: Int = R.string.distill_save_failed,
    ) : PromptWriteReceipt
}

internal fun interface PromptEntryCommitter {
    fun commit(
        entryId: String,
        expectedContent: String,
        newContent: String,
        entryName: String,
        token: Long,
        onReceipt: (PromptWriteReceipt) -> Unit,
    )
}

/**
 * 在写锁最新助手 [current] 上按基线 [expectedContent] 逐项比对并更新提示词正文。
 * - 条目已消失：不复活条目，返回 [PromptWriteReceipt.Conflict]（`entryMissing = true`）。
 * - 当前正文与基线不同且与目标不同：不覆盖最新内容，返回 [PromptWriteReceipt.Conflict] 保留双方。
 * - 其余情况：更新正文（保留来源、字面选择、排序与其余原生字段）并返回 [PromptWriteReceipt.Committed]。
 */
internal fun applyPromptEntryContentEdit(
    current: Assistant,
    entryId: String,
    expectedContent: String,
    newContent: String,
    entryName: String = "",
    token: Long = 0L,
    originalBaseline: String = expectedContent,
): Pair<Assistant, PromptWriteReceipt> {
    val entry = current.promptPreset.prompts.firstOrNull { it.identifier == entryId }
    val distillMeta = current.distillEntrySource(entryId)
    if (entry == null) {
        val deletedRecord = current.distillDeletedSources.values.firstOrNull { it.entryId == entryId }
        return current to PromptWriteReceipt.Conflict(
            conflict = PromptDraftConflict(
                entryId = entryId,
                entryName = entryName,
                baselineContent = originalBaseline,
                latestContent = null,
                draftContent = newContent,
                entryMissing = true,
                isDistillEntry = deletedRecord != null,
                literalText = deletedRecord?.previousSource?.literalText == true,
            ),
            token = token,
        )
    }
    val actualContent = entry.content.orEmpty()
    val resolvedName = entry.name?.takeIf { it.isNotBlank() } ?: entryName
    return when {
        actualContent == newContent -> {
            current to PromptWriteReceipt.Committed(
                entryId = entryId,
                entryName = resolvedName,
                previousContent = actualContent,
                writtenContent = newContent,
                token = token,
            )
        }
        actualContent != expectedContent -> {
            current to PromptWriteReceipt.Conflict(
                conflict = PromptDraftConflict(
                    entryId = entryId,
                    entryName = resolvedName,
                    baselineContent = originalBaseline,
                    latestContent = actualContent,
                    draftContent = newContent,
                    entryMissing = false,
                    isDistillEntry = distillMeta != null,
                    literalText = distillMeta?.literalText == true,
                    linkedSource = distillMeta?.takeIf { it.followFinalized },
                ),
                token = token,
            )
        }
        else -> {
            val nextSources = if (distillMeta?.followFinalized == true) {
                current.distillEntrySources + (entryId to distillMeta.copy(followFinalized = false))
            } else {
                current.distillEntrySources
            }
            val updated = current.copy(
                promptPreset = current.promptPreset.withEntryUpdated(entryId) {
                    it.copy(content = newContent)
                },
                distillEntrySources = nextSources,
            )
            updated to PromptWriteReceipt.Committed(
                entryId = entryId,
                entryName = resolvedName,
                previousContent = expectedContent,
                writtenContent = newContent,
                token = token,
            )
        }
    }
}

private class LegacyPromptEntryCommitter(
    private val onUpdate: ((Assistant) -> Assistant) -> Unit,
) : PromptEntryCommitter {
    override fun commit(
        entryId: String,
        expectedContent: String,
        newContent: String,
        entryName: String,
        token: Long,
        onReceipt: (PromptWriteReceipt) -> Unit,
    ) {
        var syncOutcome: PromptWriteReceipt? = null
        var returned = false
        onUpdate { latest ->
            val (next, receipt) = applyPromptEntryContentEdit(
                current = latest,
                entryId = entryId,
                expectedContent = expectedContent,
                newContent = newContent,
                entryName = entryName,
                token = token,
            )
            if (!returned) {
                syncOutcome = receipt
            } else {
                Snapshot.withMutableSnapshot { onReceipt(receipt) }
            }
            next
        }
        returned = true
        syncOutcome?.let(onReceipt)
    }
}

/**
 * 提示词正文草稿管理：
 * - 首次编辑即冻结原正文与条目标识；
 * - [sync] 不把外部修改误当成原稿，原条目消失时保留未提交草稿；
 * - [commit] 在写锁最新值上逐项比对，仅自己的已确认回写推进原值，冲突时保留双方内容；
 * - 保存后等到预设回传再撤下草稿，避免切换页面或上一笔保存回传时闪回旧正文。
 */
internal class PromptDrafts(
    private val committer: PromptEntryCommitter,
    private val onConflictUpdated: (PromptDraftConflict) -> Unit = {},
    private val onConflictCleared: (String) -> Unit = {},
) {
    internal constructor(onUpdate: ((Assistant) -> Assistant) -> Unit) : this(
        committer = LegacyPromptEntryCommitter(onUpdate),
    )

    private data class InFlightCommit(
        val token: Long,
        val expected: String,
        val target: String,
    )

    private data class ConflictSignature(
        val latestContent: String?,
        val entryMissing: Boolean,
        val draftContent: String,
    )

    private data class Draft(
        val entryId: String,
        val entryName: String,
        val original: String,
        val text: String,
        val isDistillEntry: Boolean = false,
        val literalText: Boolean = false,
        val inFlight: InFlightCommit? = null,
        val pendingCommitAfterInFlight: Boolean = false,
        val confirmedAwaitingSync: String? = null,
        val previousOriginalBeforeSync: String? = null,
        val conflict: PromptDraftConflict? = null,
        val lastReportedConflictSignature: ConflictSignature? = null,
        val saveFailed: Boolean = false,
    )

    private val drafts = mutableStateMapOf<String, Draft>()
    private var nextWriteToken: Long = 0L
    private var lastSyncedPreset: PromptPreset? = null
    private var lastSyncedAssistant: Assistant? = null

    val conflicts: List<PromptDraftConflict>
        get() = drafts.values
            .mapNotNull { it.conflict }
            .sortedWith(compareBy<PromptDraftConflict> { it.detectedAtMillis }.thenBy { it.entryId })

    val hasConflicts: Boolean
        get() = drafts.values.any { it.conflict != null }

    fun conflictFor(id: String): PromptDraftConflict? = drafts[id]?.conflict

    val failedEntryIds: Set<String>
        get() = drafts.entries.mapNotNullTo(LinkedHashSet()) { (id, draft) -> id.takeIf { draft.saveFailed } }

    fun hasSaveFailure(id: String): Boolean = drafts[id]?.saveFailed == true

    fun overlay(entries: List<PromptEntry>): List<PromptEntry> = if (drafts.isEmpty()) entries else entries.map { entry ->
        drafts[entry.identifier]?.let { entry.copy(content = it.text) } ?: entry
    }

    fun edit(entry: PromptEntry, value: String) {
        val id = entry.identifier
        val existing = drafts[id]
        val resolvedName = entry.name?.takeIf { it.isNotBlank() } ?: existing?.entryName.orEmpty()
        if (existing == null) {
            val baseline = entry.content.orEmpty()
            if (value == baseline) return
            val distillMeta = lastSyncedAssistant?.distillEntrySource(id)
            drafts[id] = Draft(
                entryId = id,
                entryName = resolvedName,
                original = baseline,
                text = value,
                isDistillEntry = distillMeta != null,
                literalText = distillMeta?.literalText == true,
            )
            return
        }
        val activeConflict = existing.conflict
        if (activeConflict != null && !activeConflict.entryMissing &&
            value == activeConflict.latestContent && existing.inFlight == null
        ) {
            drafts.remove(id)
            onConflictCleared(id)
            return
        }
        if (existing.inFlight == null && existing.confirmedAwaitingSync == null &&
            activeConflict == null && value == existing.original
        ) {
            drafts.remove(id)
            return
        }
        val updatedConflict = activeConflict?.copy(
            entryName = resolvedName.ifBlank { activeConflict.entryName },
            draftContent = value,
        )
        drafts[id] = existing.copy(
            entryName = resolvedName,
            text = value,
            confirmedAwaitingSync = existing.confirmedAwaitingSync?.takeIf { it == value },
            conflict = updatedConflict,
            saveFailed = false,
        )
        if (updatedConflict != null) onConflictUpdated(updatedConflict)
    }

    fun hasPendingEdit(id: String): Boolean {
        val draft = drafts[id] ?: return false
        if (draft.conflict != null || draft.saveFailed) return false
        val pendingTarget = draft.inFlight?.target ?: draft.original
        return draft.text != pendingTarget
    }

    fun commit(id: String) {
        val draft = drafts[id] ?: return
        if (draft.inFlight != null) {
            if (draft.text != draft.inFlight.target && !draft.pendingCommitAfterInFlight) {
                drafts[id] = draft.copy(pendingCommitAfterInFlight = true)
            }
            return
        }
        if (draft.conflict == null && draft.text == draft.original) {
            return
        }
        val source = lastSyncedAssistant?.distillEntrySource(id)
        if (draft.conflict == null && source?.followFinalized == true) {
            val decision = PromptDraftConflict(
                entryId = id, entryName = draft.entryName, baselineContent = draft.original,
                latestContent = draft.original, draftContent = draft.text, isDistillEntry = true,
                literalText = source.literalText, linkedSource = source,
            )
            drafts[id] = draft.copy(conflict = decision)
            onConflictUpdated(decision)
            return
        }
        val existingConflict = draft.conflict
        if (existingConflict != null) {
            if (existingConflict.linkedSource != null) return
            val currentSig = ConflictSignature(
                latestContent = existingConflict.latestContent,
                entryMissing = existingConflict.entryMissing,
                draftContent = draft.text,
            )
            if (draft.lastReportedConflictSignature == currentSig) {
                return
            }
        }
        val token = ++nextWriteToken
        val expected = draft.original
        val target = draft.text
        val name = draft.entryName
        drafts[id] = draft.copy(
            inFlight = InFlightCommit(token = token, expected = expected, target = target),
            pendingCommitAfterInFlight = false,
            saveFailed = false,
        )
        committer.commit(
            entryId = id,
            expectedContent = expected,
            newContent = target,
            entryName = name,
            token = token,
            onReceipt = ::applyReceipt,
        )
    }

    fun commitAll() {
        drafts.keys.toList().forEach(::commit)
    }

    fun retry(id: String) {
        val draft = drafts[id] ?: return
        if (!draft.saveFailed) return
        drafts[id] = draft.copy(saveFailed = false)
        commit(id)
    }

    fun acceptLatest(id: String) {
        val removed = drafts.remove(id)
        if (removed != null) onConflictCleared(id)
    }

    fun discard(id: String) {
        val removed = drafts.remove(id)
        if (removed != null) onConflictCleared(id)
    }

    internal fun restoreConflicts(retained: List<PromptDraftConflict>) {
        for (conflict in retained) {
            if (conflict.entryId in drafts) continue
            drafts[conflict.entryId] = Draft(
                entryId = conflict.entryId,
                entryName = conflict.entryName,
                original = conflict.baselineContent,
                text = conflict.draftContent,
                isDistillEntry = conflict.isDistillEntry,
                literalText = conflict.literalText,
                conflict = conflict,
                lastReportedConflictSignature = ConflictSignature(
                    latestContent = conflict.latestContent,
                    entryMissing = conflict.entryMissing,
                    draftContent = conflict.draftContent,
                ),
            )
        }
    }

    internal fun applyReceipt(receipt: PromptWriteReceipt) {
        when (receipt) {
            is PromptWriteReceipt.Committed -> {
                val draft = drafts[receipt.entryId] ?: return
                if (receipt.token != 0L && draft.inFlight != null && draft.inFlight.token != receipt.token) return
                val shouldFollowUp = draft.pendingCommitAfterInFlight
                drafts[receipt.entryId] = draft.copy(
                    entryName = receipt.entryName.ifBlank { draft.entryName },
                    original = receipt.writtenContent,
                    inFlight = null,
                    pendingCommitAfterInFlight = false,
                    confirmedAwaitingSync = receipt.writtenContent.takeIf { draft.text == it },
                    previousOriginalBeforeSync = receipt.previousContent.takeIf { it != receipt.writtenContent },
                    conflict = null,
                    lastReportedConflictSignature = null,
                    saveFailed = false,
                )
                onConflictCleared(receipt.entryId)
                lastSyncedPreset?.let { preset ->
                    val syncedAssistant = lastSyncedAssistant?.takeIf {
                        it.promptPreset === preset || it.promptPreset == preset
                    }
                    reconcileEntryWithPreset(receipt.entryId, preset, syncedAssistant)
                }
                if (shouldFollowUp && drafts[receipt.entryId]?.let { it.conflict == null && it.text != it.original } == true) {
                    commit(receipt.entryId)
                }
            }

            is PromptWriteReceipt.Conflict -> {
                val incoming = receipt.conflict
                val draft = drafts[incoming.entryId]
                if (draft == null) {
                    val sig = ConflictSignature(incoming.latestContent, incoming.entryMissing, incoming.draftContent)
                    drafts[incoming.entryId] = Draft(
                        entryId = incoming.entryId,
                        entryName = incoming.entryName,
                        original = incoming.baselineContent,
                        text = incoming.draftContent,
                        isDistillEntry = incoming.isDistillEntry,
                        literalText = incoming.literalText,
                        conflict = incoming,
                        lastReportedConflictSignature = sig,
                    )
                    onConflictUpdated(incoming)
                    return
                }
                if (receipt.token != 0L && draft.inFlight != null && draft.inFlight.token != receipt.token) return
                val liveConflict = incoming.copy(
                    entryName = incoming.entryName.ifBlank { draft.entryName },
                    draftContent = draft.text,
                )
                if (!liveConflict.entryMissing && liveConflict.latestContent == draft.text) {
                    drafts.remove(incoming.entryId)
                    onConflictCleared(incoming.entryId)
                    return
                }
                val sig = ConflictSignature(liveConflict.latestContent, liveConflict.entryMissing, liveConflict.draftContent)
                drafts[incoming.entryId] = draft.copy(
                    entryName = liveConflict.entryName,
                    isDistillEntry = liveConflict.isDistillEntry || draft.isDistillEntry,
                    literalText = if (liveConflict.isDistillEntry) liveConflict.literalText else draft.literalText,
                    inFlight = null,
                    pendingCommitAfterInFlight = false,
                    confirmedAwaitingSync = null,
                    conflict = liveConflict,
                    lastReportedConflictSignature = sig,
                    saveFailed = false,
                )
                onConflictUpdated(liveConflict)
            }

            is PromptWriteReceipt.CopySaved -> {
                drafts.remove(receipt.entryId)
                onConflictCleared(receipt.entryId)
            }

            is PromptWriteReceipt.Failed -> {
                val draft = drafts[receipt.entryId] ?: return
                if (receipt.token != 0L && draft.inFlight != null && draft.inFlight.token != receipt.token) return
                drafts[receipt.entryId] = draft.copy(
                    inFlight = null,
                    pendingCommitAfterInFlight = false,
                    saveFailed = true,
                )
            }
        }
    }

    fun sync(assistant: Assistant) {
        lastSyncedAssistant = assistant
        sync(assistant.promptPreset)
    }

    fun sync(preset: PromptPreset) {
        lastSyncedPreset = preset
        val syncedAssistant = lastSyncedAssistant?.takeIf { it.promptPreset === preset || it.promptPreset == preset }
        drafts.keys.toList().forEach { id ->
            reconcileEntryWithPreset(id, preset, syncedAssistant)
        }
    }

    private fun reconcileEntryWithPreset(id: String, preset: PromptPreset, assistant: Assistant?) {
        val draft = drafts[id] ?: return
        if (draft.inFlight != null) return

        val entry = preset.prompts.firstOrNull { it.identifier == id }
        val distillMeta = assistant?.distillEntrySource(id)
        val deletedMeta = assistant?.distillDeletedSources?.values?.firstOrNull { it.entryId == id }
        val isDistill = distillMeta != null || deletedMeta != null || draft.isDistillEntry
        val literal = when {
            distillMeta != null -> distillMeta.literalText
            deletedMeta?.previousSource != null -> deletedMeta.previousSource.literalText
            else -> draft.literalText
        }

        if (entry == null) {
            if (draft.conflict == null && draft.text == draft.original) {
                drafts.remove(id)
                onConflictCleared(id)
                return
            }
            val missingConflict = PromptDraftConflict(
                entryId = id,
                entryName = draft.entryName,
                baselineContent = draft.original,
                latestContent = null,
                draftContent = draft.text,
                entryMissing = true,
                isDistillEntry = isDistill,
                literalText = literal,
                detectedAtMillis = draft.conflict?.detectedAtMillis ?: System.currentTimeMillis(),
            )
            drafts[id] = draft.copy(
                isDistillEntry = isDistill,
                literalText = literal,
                confirmedAwaitingSync = null,
                previousOriginalBeforeSync = null,
                conflict = missingConflict,
            )
            onConflictUpdated(missingConflict)
            return
        }

        val currentContent = entry.content.orEmpty()
        val resolvedName = entry.name?.takeIf { it.isNotBlank() } ?: draft.entryName

        if (draft.confirmedAwaitingSync != null && draft.text == draft.original) {
            if (currentContent == draft.confirmedAwaitingSync) {
                drafts.remove(id)
                onConflictCleared(id)
                return
            }
            if (draft.previousOriginalBeforeSync != null && currentContent == draft.previousOriginalBeforeSync) {
                return
            }
            drafts.remove(id)
            onConflictCleared(id)
            return
        }

        if (currentContent == draft.original) {
            if (draft.conflict?.linkedSource != null && draft.conflict.linkedSource == distillMeta) return
            val hadConflict = draft.conflict != null
            if (draft.text == draft.original) {
                drafts.remove(id)
                if (hadConflict) onConflictCleared(id)
            } else {
                drafts[id] = draft.copy(
                    entryName = resolvedName,
                    isDistillEntry = isDistill,
                    literalText = literal,
                    previousOriginalBeforeSync = null,
                    conflict = null,
                    lastReportedConflictSignature = null,
                )
                if (hadConflict) onConflictCleared(id)
            }
            return
        }

        if (draft.previousOriginalBeforeSync != null && currentContent == draft.previousOriginalBeforeSync) {
            return
        }

        if (currentContent == draft.text) {
            drafts.remove(id)
            onConflictCleared(id)
            return
        }

        // 外部内容与冻结原稿和本地草稿均不同：绝不把外部修改当成原稿，保留双方内容。
        val conflict = PromptDraftConflict(
            entryId = id,
            entryName = resolvedName,
            baselineContent = draft.original,
            latestContent = currentContent,
            draftContent = draft.text,
            entryMissing = false,
            isDistillEntry = isDistill,
            literalText = literal,
            detectedAtMillis = draft.conflict?.detectedAtMillis ?: System.currentTimeMillis(),
            linkedSource = distillMeta?.takeIf { it.followFinalized },
        )
        drafts[id] = draft.copy(
            entryName = resolvedName,
            isDistillEntry = isDistill,
            literalText = literal,
            confirmedAwaitingSync = null,
            previousOriginalBeforeSync = null,
            conflict = conflict,
        )
        onConflictUpdated(conflict)
    }
}

@Composable
internal fun SeamlessMergedPromptEditor(
    entries: List<PromptEntry>,
    drafts: PromptDrafts,
    focusId: String?,
    onFocused: (String) -> Unit,
    modifier: Modifier = Modifier,
    onFocusHandled: () -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val shape = MaterialTheme.shapes.medium
    if (entries.isEmpty()) {
        Text(
            stringResource(R.string.prompt_layout_empty_merged),
            Modifier.padding(vertical = 12.dp),
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
        )
        return
    }
    BoxWithConstraints(
        modifier.clip(shape).background(colors.surfaceContainerLowest)
            .border(.65.dp, colors.outlineVariant, shape),
    ) {
        // 手机整页滚动，只有宽屏的定高右栏需要独立滚动。
        val labelWidth = maxWidth * .75f
        val bounded = constraints.hasBoundedHeight
        val scroll = if (bounded) Modifier.verticalScroll(rememberScrollState()) else Modifier
        val singleHeight = if (bounded) (maxHeight - 20.dp).coerceAtLeast(0.dp) else 240.dp
        Column(Modifier.fillMaxWidth().then(scroll).padding(horizontal = 6.dp, vertical = 10.dp)) {
            entries.forEachIndexed { index, entry ->
                key(entry.identifier) {
                    if (index > 0) {
                        Row(
                            Modifier.fillMaxWidth().padding(horizontal = 6.dp, vertical = 3.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Canvas(Modifier.weight(1f).height(1.dp)) {
                                drawLine(
                                    colors.outlineVariant, Offset(0f, center.y), Offset(size.width, center.y),
                                    strokeWidth = 1.dp.toPx(),
                                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())),
                                )
                            }
                            val title = entryTitle(entry)
                            Text(
                                if ((entry.role ?: PromptRole.SYSTEM) == PromptRole.SYSTEM) title
                                else "$title · ${roleLabel(entry.role)}",
                                modifier = Modifier.widthIn(max = labelWidth),
                                color = colors.onSurfaceVariant.copy(alpha = .7f),
                                fontSize = 11.sp, lineHeight = 15.sp,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    PromptBody(
                        entry, drafts,
                        modifier = Modifier.fillMaxWidth().heightIn(min = if (entries.size == 1) singleHeight else 0.dp),
                        showFocusBar = entries.size > 1,
                        requestFocus = entry.identifier == focusId,
                        onFocused = { onFocused(entry.identifier) },
                        onFocusHandled = onFocusHandled,
                    )
                }
            }
        }
    }
}

@Composable
private fun PromptBody(
    entry: PromptEntry,
    drafts: PromptDrafts,
    modifier: Modifier,
    showFocusBar: Boolean = false,
    requestFocus: Boolean = false,
    onFocused: () -> Unit = {},
    onFocusHandled: () -> Unit = {},
) {
    val id = entry.identifier
    val colors = MaterialTheme.colorScheme
    val title = entryTitle(entry)
    val style = MaterialTheme.typography.bodyMedium.copy(fontSize = 14.sp, lineHeight = 23.sp, color = colors.onSurface)
    val focus = remember { FocusRequester() }
    val reveal = remember { BringIntoViewRequester() }
    var focused by remember { mutableStateOf(false) }
    LaunchedEffect(requestFocus) {
        if (requestFocus) {
            focus.requestFocus()
            reveal.bringIntoView(Rect(0f, 0f, 1f, 1f))
            onFocusHandled()
        }
    }
    if (drafts.hasPendingEdit(id)) {
        LaunchedEffect(entry.content) {
            delay(300)
            drafts.commit(id)
        }
    }
    DisposableEffect(drafts, id) {
        onDispose { drafts.commit(id) }
    }

    BasicTextField(
        value = entry.content.orEmpty(),
        onValueChange = { drafts.edit(entry, it) },
        textStyle = style,
        cursorBrush = SolidColor(colors.primary),
        modifier = modifier
            .semantics { contentDescription = title }
            .focusRequester(focus)
            .bringIntoViewRequester(reveal)
            .onFocusChanged {
                if (it.isFocused) onFocused() else if (focused) drafts.commit(id)
                focused = it.isFocused
            }
            .drawBehind {
                val hasIssue = drafts.conflictFor(id) != null || drafts.hasSaveFailure(id)
                if (hasIssue || (showFocusBar && focused)) {
                    val x = 1.dp.toPx()
                    drawLine(
                        color = if (hasIssue) colors.error else colors.primary,
                        start = Offset(x, 0f),
                        end = Offset(x, size.height),
                        strokeWidth = 2.dp.toPx(),
                    )
                }
            }
            .padding(horizontal = 7.dp, vertical = 3.dp),
        decorationBox = { field ->
            Box {
                if (entry.content.isNullOrEmpty()) {
                    Text(title, style = style, color = colors.onSurfaceVariant.copy(alpha = .5f))
                }
                field()
            }
        },
    )
}

@Composable
internal fun SinglePromptEditor(
    entry: PromptEntry,
    drafts: PromptDrafts,
    wide: Boolean,
    onAdvanced: () -> Unit,
    onUpdate: ((Assistant) -> Assistant) -> Unit,
    modifier: Modifier = Modifier,
) {
    val id = entry.identifier
    fun change(transform: (PromptEntry) -> PromptEntry) {
        onUpdate { it.copy(promptPreset = it.promptPreset.withEntryUpdated(id, transform)) }
    }
    key(id) {
        val colors = MaterialTheme.colorScheme
        val title = if (entry.name.isNullOrBlank()) "" else entryTitle(entry)
        val latestOnUpdate by rememberUpdatedState(onUpdate)
        var name by remember(id) { mutableStateOf(title) }
        var renamed by remember(id) { mutableStateOf(false) }
        var baselineRawName by remember(id) { mutableStateOf(entry.name) }
        var baselineTitle by remember(id) { mutableStateOf(title) }
        LaunchedEffect(title, entry.name) {
            if (!renamed) {
                name = title
                baselineRawName = entry.name
                baselineTitle = title
            }
        }
        val nameLabel = stringResource(R.string.prompt_layout_entry_name)
        fun saveName() {
            if (!renamed) return
            val value = name
            val expectedRaw = baselineRawName
            val expectedTitle = baselineTitle
            renamed = false
            if (value == expectedTitle) return
            latestOnUpdate { latest ->
                val current = latest.promptPreset.prompts.firstOrNull { it.identifier == id }
                if (current == null || (current.name != expectedRaw && current.name != value)) latest
                else latest.copy(promptPreset = latest.promptPreset.withEntryUpdated(id) { it.copy(name = value) })
            }
        }
        DisposableEffect(id) {
            onDispose { saveName() }
        }
        Column(modifier, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 40.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                BasicTextField(
                    value = name,
                    onValueChange = {
                        if (!renamed) {
                            baselineRawName = entry.name
                            baselineTitle = title
                        }
                        name = it
                        renamed = it != baselineTitle
                    },
                    modifier = Modifier.weight(1f).semantics { contentDescription = nameLabel }
                        .onFocusChanged { if (!it.isFocused) saveName() }
                        .border(.65.dp, colors.outlineVariant, MaterialTheme.shapes.small).padding(8.dp),
                    singleLine = true,
                    textStyle = MaterialTheme.typography.titleSmall.copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    decorationBox = { field ->
                        Box {
                            if (name.isEmpty()) Text(nameLabel, color = colors.onSurfaceVariant, maxLines = 1)
                            field()
                        }
                    },
                )
                val current = entry.role ?: PromptRole.SYSTEM
                Row(Modifier.weight(1.45f), horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    PromptRole.entries.forEach { role ->
                        CliChoiceChip(
                            roleLabel(role), current == role, { change { it.copy(role = role) } },
                            Modifier.weight(1f),
                        )
                    }
                }
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
                    IconButton(
                        onClick = {
                            saveName()
                            drafts.commit(id)
                            onAdvanced()
                        },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(HugeIcons.Settings03, stringResource(R.string.prompt_layout_advanced), Modifier.size(18.dp))
                    }
                }
            }
            if (wide) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CliChoiceChip(
                        stringResource(R.string.prompt_layout_position_relative),
                        entry.placement == EntryPlacement.RELATIVE,
                        { change { it.withPlacement(EntryPlacement.RELATIVE) } },
                    )
                    CliChoiceChip(
                        stringResource(R.string.prompt_layout_position_in_chat),
                        entry.placement == EntryPlacement.IN_CHAT,
                        { change { it.withPlacement(EntryPlacement.IN_CHAT) } },
                    )
                }
            }
            PromptBody(
                entry, drafts,
                Modifier.fillMaxSize().clip(MaterialTheme.shapes.medium).background(colors.surfaceContainerLowest)
                    .border(.65.dp, colors.outlineVariant, MaterialTheme.shapes.medium).padding(6.dp),
            )
        }
    }
}

@Composable
internal fun PromptEditSheet(
    entry: PromptEntry,
    entries: List<PromptEntry>,
    drafts: PromptDrafts,
    onSelect: (String) -> Unit,
    onAdvanced: () -> Unit,
    onDismiss: () -> Unit,
    onUpdate: ((Assistant) -> Assistant) -> Unit,
) {
    val editable = entries.filter { it.marker != true }
    val index = editable.indexOfFirst { it.identifier == entry.identifier }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(
            initialValue = SheetValue.Hidden,
            enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .fillMaxHeight(.85f)
                .imePadding(),
        ) {
            SinglePromptEditor(
                entry, drafts, wide = false,
                onAdvanced = onAdvanced,
                onUpdate = onUpdate,
                modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = AppSpacing.sm),
            )
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = AppSpacing.sm),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = { onSelect(editable[index - 1].identifier) }, enabled = index > 0) {
                    Icon(HugeIcons.ArrowLeft01, null, Modifier.size(16.dp))
                    Text(stringResource(R.string.prompt_layout_previous))
                }
                Text("${index + 1} / ${editable.size}", style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { onSelect(editable[index + 1].identifier) }, enabled = index < editable.lastIndex) {
                    Text(stringResource(R.string.prompt_layout_next))
                    Icon(HugeIcons.ArrowRight01, null, Modifier.size(16.dp))
                }
            }
        }
    }
}
