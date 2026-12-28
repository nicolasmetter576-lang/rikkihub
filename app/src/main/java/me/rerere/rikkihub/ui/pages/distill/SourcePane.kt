package me.rerere.rikkihub.ui.pages.distill

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.Clipboard
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.FloppyDisk
import me.rerere.hugeicons.stroke.Pause
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Stop
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.distill.DistillBatchMode
import me.rerere.rikkihub.data.distill.DistillBatchOptions
import me.rerere.rikkihub.data.distill.DistillBatchStatus
import me.rerere.rikkihub.data.distill.DistillBatching
import me.rerere.rikkihub.data.distill.DistillBlock
import me.rerere.rikkihub.data.distill.DistillBlockRunOverride
import me.rerere.rikkihub.data.distill.DistillBufferSelection
import me.rerere.rikkihub.data.distill.DistillBuiltInTemplates
import me.rerere.rikkihub.data.distill.DistillCapacity
import me.rerere.rikkihub.data.distill.DistillConfig
import me.rerere.rikkihub.data.distill.DistillConfigUpdateResult
import me.rerere.rikkihub.data.distill.DistillCreateStyleRequest
import me.rerere.rikkihub.data.distill.DistillDraftRecovery
import me.rerere.rikkihub.data.distill.DistillEditing
import me.rerere.rikkihub.data.distill.DistillErrorCodes
import me.rerere.rikkihub.data.distill.DistillExtractScopeMode
import me.rerere.rikkihub.data.distill.DistillExtractTargetMode
import me.rerere.rikkihub.data.distill.DistillFieldChange
import me.rerere.rikkihub.data.distill.DistillFieldConflict
import me.rerere.rikkihub.data.distill.DistillGeneration
import me.rerere.rikkihub.data.distill.DistillJob
import me.rerere.rikkihub.data.distill.DistillJobControlResult
import me.rerere.rikkihub.data.distill.DistillJobService
import me.rerere.rikkihub.data.distill.DistillJobSnapshot
import me.rerere.rikkihub.data.distill.DistillJobStartResult
import me.rerere.rikkihub.data.distill.DistillJobStatus
import me.rerere.rikkihub.data.distill.DistillMarkdownPlan
import me.rerere.rikkihub.data.distill.DistillMarkdownService
import me.rerere.rikkihub.data.distill.DistillMaterial
import me.rerere.rikkihub.data.distill.DistillMaterialRef
import me.rerere.rikkihub.data.distill.DistillMaterialService
import me.rerere.rikkihub.data.distill.DistillMetadataPatch
import me.rerere.rikkihub.data.distill.DistillModelResolution
import me.rerere.rikkihub.data.distill.DistillModelSelection
import me.rerere.rikkihub.data.distill.DistillOutputFormat
import me.rerere.rikkihub.data.distill.DistillPrompt
import me.rerere.rikkihub.data.distill.DistillRetryJobParams
import me.rerere.rikkihub.data.distill.DistillSampling
import me.rerere.rikkihub.data.distill.DistillSelectionService
import me.rerere.rikkihub.data.distill.DistillSelectionStatus
import me.rerere.rikkihub.data.distill.DistillSourceConflict
import me.rerere.rikkihub.data.distill.DistillSourcePatch
import me.rerere.rikkihub.data.distill.DistillStartJobParams
import me.rerere.rikkihub.data.distill.DistillStyleDetail
import me.rerere.rikkihub.data.distill.DistillStyleUpdateRequest
import me.rerere.rikkihub.data.distill.DistillStyleUpdateResult
import me.rerere.rikkihub.data.distill.DistillTemplate
import me.rerere.rikkihub.data.distill.DistillTemplateBlock
import me.rerere.rikkihub.data.distill.DistillTemplateSaveRequest
import me.rerere.rikkihub.data.distill.DistillTemplateSaveResult
import me.rerere.rikkihub.data.distill.DistillTextChange
import me.rerere.rikkihub.data.distill.DistillTextRange
import me.rerere.rikkihub.data.distill.DistillTextSelection
import me.rerere.rikkihub.data.distill.DistillTier
import me.rerere.rikkihub.data.distill.instantiateBlocksFromTemplate
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.inputSurface
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import me.rerere.rikkihub.utils.JsonInstant
import org.koin.compose.koinInject
import java.io.OutputStream
import kotlin.uuid.Uuid

internal const val DISTILL_MOBILE_SOURCE_CLIENT_KEY = "mobile_source"

internal enum class SourceSaveState {
    IDLE,
    DIRTY,
    SAVING,
    SAVED,
    FAILED,
    CONFLICT,
}

internal enum class SourceRetryEditField {
    MODEL,
    STREAM,
    SELECTION,
    TARGET_BLOCKS,
    SUPPLEMENT,
}

@Serializable
internal data class SourceDraftRecoveryPayload(
    val draftId: String,
    val baseRevision: Long = 0L,
    val editSeq: Long = 0L,
    val name: String = "",
    val sourceText: String = "",
    val scopeMode: DistillExtractScopeMode = DistillExtractScopeMode.FULL,
    val pinnedSelection: DistillTextSelection? = null,
    val targetMode: DistillExtractTargetMode = DistillExtractTargetMode.FULL,
    val selectedBlockIds: List<String> = emptyList(),
    val templateId: String = DistillTemplate.BUILTIN_BRIEF_ID,
    val outputFormat: DistillOutputFormat = DistillOutputFormat(),
    val supplementText: String = "",
    val modelConfig: DistillModelSelection? = null,
    val blockRunOverrides: Map<String, DistillBlockRunOverride> = emptyMap(),
    val updatedAt: Long = 0L,
)

internal data class SourceFieldSnapshot(
    val name: String = "",
    val sourceTitle: String = "",
    val sourceContent: String = "",
    val selection: DistillTextSelection? = null,
    val scopeMode: DistillExtractScopeMode = DistillExtractScopeMode.FULL,
    val targetMode: DistillExtractTargetMode = DistillExtractTargetMode.FULL,
    val selectedBlockIds: List<String>? = null,
    val templateId: String = DistillTemplate.BUILTIN_BRIEF_ID,
    val templateSnapshot: DistillTemplate? = null,
    val outputFormat: DistillOutputFormat? = null,
    val supplementText: String = "",
    val modelConfig: DistillModelSelection? = null,
)

internal data class SourceCreatePlan(
    val templateId: String,
    val templateRevision: Long,
    val sourceTemplateBlocks: List<DistillTemplateBlock>,
    val createdBlocks: List<DistillBlock>,
    val templateToStyleIdMap: Map<String, String>,
    val remappedTemplateSnapshot: DistillTemplate,
)

internal data class PreparedSourceCreate(
    val request: DistillCreateStyleRequest,
    val plan: SourceCreatePlan,
    val submittedSnapshot: SourceFieldSnapshot,
    val submittedEditSeq: Long,
)

internal data class PreparedSourceUpdate(
    val request: DistillStyleUpdateRequest,
    val submittedSnapshot: SourceFieldSnapshot,
    val submittedEditSeq: Long,
    val forcedFields: Set<String>,
)

/**
 * In-process draft holder for the Source tab keyed strictly by immutable [draftId]
 * (never a shared global null key).
 *
 * Preserves per-field original baselines across compare-and-update conflicts so leaving the page
 * or backgrounding never promotes remote values to local base and auto-overwrites either side.
 */
internal class SourceDraftSession(
    val draftId: String,
    initialPersistedStyleId: String?,
    defaultTemplateId: String,
    defaultOutputFormat: DistillOutputFormat,
) {
    val saveMutex = Mutex()
    val recoveryMutex = Mutex()

    var styleId: String? by mutableStateOf(initialPersistedStyleId?.takeIf { it == draftId })
        private set
    var syncedRevision: Long by mutableLongStateOf(0L)
        private set
    var syncedDetail: DistillStyleDetail? by mutableStateOf(null)
        private set

    var baseValues: SourceFieldSnapshot by mutableStateOf(
        SourceFieldSnapshot(
            templateId = defaultTemplateId,
            outputFormat = defaultOutputFormat,
        ),
    )
        private set

    var name: String by mutableStateOf("")
    var sourceField: TextFieldValue by mutableStateOf(TextFieldValue(""))
    var scopeMode: DistillExtractScopeMode by mutableStateOf(DistillExtractScopeMode.FULL)
    var pinnedSelection: DistillTextSelection? by mutableStateOf(null)
    var targetMode: DistillExtractTargetMode by mutableStateOf(DistillExtractTargetMode.FULL)
    var selectedBlockIds: Set<String> by mutableStateOf(emptySet())
    var templateId: String by mutableStateOf(defaultTemplateId)
    var outputFormat: DistillOutputFormat by mutableStateOf(defaultOutputFormat)
    var supplementText: String by mutableStateOf("")
    var modelConfig: DistillModelSelection? by mutableStateOf(null)
    var blockRunOverrides: Map<String, DistillBlockRunOverride> by mutableStateOf(emptyMap())

    // Workspace UI state persisted across tab switches (原文 ↔ 文风) for this draft
    val bookUiState: BookSourceUiState = BookSourceUiState()
    var savedScrollOffset: Int = 0
    var bookTabSelected: Boolean? by mutableStateOf(null)
    var lastActivatedMaterialId: String? by mutableStateOf(null)
    var consolidate: Boolean by mutableStateOf(true)
    var separateRunSummary: DistillSeparateRunSummary? by mutableStateOf(null)
    var expandedSettingsRow: String? by mutableStateOf(null)
    var lastNotifiedCompletionKey: String? = null
    var lastObservedActiveJobId: String? = null

    /**
     * Explicit 1-to-1 map from template block IDs to this style's real persisted [DistillBlock.id]s,
     * captured once at style creation so custom blocks never rely on title matching.
     */
    var templateBlockIdMap: Map<String, String> by mutableStateOf(emptyMap())
        private set
    var explicitTemplateChanged: Boolean by mutableStateOf(false)

    var saveState: SourceSaveState by mutableStateOf(SourceSaveState.IDLE)
    var conflictedFields: Set<String> by mutableStateOf(emptySet())
        private set
    var unresolvedFieldConflicts: List<DistillFieldConflict> by mutableStateOf(emptyList())
        private set
    var unresolvedSourceConflicts: List<DistillSourceConflict> by mutableStateOf(emptyList())
        private set
    var pendingConflict: DistillStyleUpdateResult.PartialConflict? by mutableStateOf(null)
    var dirty: Boolean by mutableStateOf(false)
    var editSeq: Long by mutableLongStateOf(0L)
        private set
    var recoveredDraftNotice: Boolean by mutableStateOf(false)

    var pendingStartOperationId: String? by mutableStateOf(null)
    var pendingRetryOperationId: String? by mutableStateOf(null)
    var pendingRetryOpSignature: String? = null
    var pendingCreateOperationId: String? = null
        private set
    var pendingCreatePlan: SourceCreatePlan? = null
        private set
    var pendingUpdateOperationId: String? = null
        private set
    var lastRecoveryWriteSeq: Long = -1L

    private var retryTrackingJobKey: String? = null
    var retryEditedFields: Set<SourceRetryEditField> by mutableStateOf(emptySet())
        private set

    fun hasPersistableInput(): Boolean =
        name.isNotBlank() ||
            sourceField.text.isNotBlank() ||
            supplementText.isNotBlank()

    fun syncRetryBaseJob(job: DistillJob?) {
        val nextKey = job?.let { "${it.id}:${it.attempt}" }
        if (nextKey != retryTrackingJobKey) {
            retryTrackingJobKey = nextKey
            retryEditedFields = emptySet()
            pendingRetryOperationId = null
            pendingRetryOpSignature = null
        }
    }

    fun markRetryEdited(field: SourceRetryEditField) {
        if (field !in retryEditedFields) {
            retryEditedFields = retryEditedFields + field
        }
        pendingRetryOperationId = null
        pendingRetryOpSignature = null
    }

    fun invalidatePendingCreatePlan() {
        pendingCreatePlan = null
        pendingCreateOperationId = null
    }

    fun hydrateFromDetail(
        detail: DistillStyleDetail,
        fallbackFormat: DistillOutputFormat,
        currentRawTemplate: DistillTemplate,
    ) {
        if (detail.id != draftId) return
        if (styleId == null && (dirty || hasPersistableInput())) {
            adoptExternallyCreatedStyle(detail, currentRawTemplate)
            return
        }
        if (styleId == detail.id && (dirty || conflictedFields.isNotEmpty() || saveState == SourceSaveState.SAVING)) {
            absorbNonConflictingRemoteFields(detail, fallbackFormat)
            return
        }
        if (syncedDetail != null && syncedRevision == detail.revision && styleId == detail.id) return

        val snap = snapshotFromDetail(detail, fallbackFormat)
        styleId = detail.id
        syncedRevision = detail.revision
        syncedDetail = detail
        baseValues = snap
        name = snap.name
        if (sourceField.text != snap.sourceContent) {
            sourceField = TextFieldValue(
                text = snap.sourceContent,
                selection = TextRange(snap.sourceContent.length),
            )
        }
        scopeMode = snap.scopeMode
        pinnedSelection = snap.selection
        targetMode = snap.targetMode
        selectedBlockIds = snap.selectedBlockIds?.toSet() ?: emptySet()
        templateId = snap.templateId
        explicitTemplateChanged = false
        outputFormat = snap.outputFormat ?: fallbackFormat
        supplementText = snap.supplementText
        modelConfig = snap.modelConfig
        dirty = false
        conflictedFields = emptySet()
        unresolvedFieldConflicts = emptyList()
        unresolvedSourceConflicts = emptyList()
        pendingConflict = null
        pendingCreateOperationId = null
        pendingCreatePlan = null
        pendingUpdateOperationId = null
        saveState = SourceSaveState.IDLE
    }

    /**
     * Called when the sibling Style tab created [detail] for our shared [draftId] first.
     * Anchors server baselines onto [detail], remaps template block selections/overrides onto
     * [detail.blocks] by exact ID or unique built-in key (never title), and keeps all local
     * Source inputs dirty so the next `updateStyle` persists them without overwriting Style blocks.
     */
    fun adoptExternallyCreatedStyle(
        detail: DistillStyleDetail,
        currentRawTemplate: DistillTemplate,
        plannedIdMap: Map<String, String> = emptyMap(),
    ) {
        if (detail.id != draftId) return
        val fallbackFormat = outputFormat
        val idMap = buildTemplateToExistingStyleBlockMap(currentRawTemplate, detail.blocks, plannedIdMap)
        if (idMap.isNotEmpty()) {
            templateBlockIdMap = idMap
            remapSelectionAndOverrides(idMap, detail.blocks)
        }
        styleId = detail.id
        syncedRevision = detail.revision
        syncedDetail = detail
        baseValues = snapshotFromDetail(detail, fallbackFormat)
        pendingCreateOperationId = null
        pendingCreatePlan = null
        pendingUpdateOperationId = null
        val savedSource = detail.source
        val currentPinned = pinnedSelection
        if (currentPinned != null && savedSource != null && savedSource.content == sourceField.text) {
            pinnedSelection = currentPinned.copy(
                sourceId = savedSource.id,
                sourceVersion = savedSource.version,
            )
        }
        val stillPending = hasPendingDiff(detail.templateSnapshot ?: currentRawTemplate)
        dirty = stillPending
        if (conflictedFields.isEmpty()) {
            saveState = if (stillPending) SourceSaveState.DIRTY else SourceSaveState.SAVED
        }
    }

    private fun absorbNonConflictingRemoteFields(
        detail: DistillStyleDetail,
        fallbackFormat: DistillOutputFormat,
    ) {
        val prevBase = baseValues
        val remote = snapshotFromDetail(detail, fallbackFormat)
        syncedDetail = detail
        syncedRevision = detail.revision

        var nextBase = prevBase
        if ("name" !in conflictedFields && name.trim() == prevBase.name && remote.name != prevBase.name) {
            name = remote.name
            nextBase = nextBase.copy(name = remote.name)
        }
        if ("source.title" !in conflictedFields && name.trim() == prevBase.sourceTitle && remote.sourceTitle != prevBase.sourceTitle) {
            nextBase = nextBase.copy(sourceTitle = remote.sourceTitle)
        }
        if ("source.content" !in conflictedFields && sourceField.text == prevBase.sourceContent && remote.sourceContent != prevBase.sourceContent) {
            sourceField = TextFieldValue(
                text = remote.sourceContent,
                selection = TextRange(remote.sourceContent.length),
            )
            nextBase = nextBase.copy(sourceContent = remote.sourceContent)
        }
        if ("selection" !in conflictedFields && effectiveLocalSelection(detail) == prevBase.selection && remote.selection != prevBase.selection) {
            pinnedSelection = remote.selection
            nextBase = nextBase.copy(selection = remote.selection)
        }
        if ("extractScopeMode" !in conflictedFields && scopeMode == prevBase.scopeMode && remote.scopeMode != prevBase.scopeMode) {
            scopeMode = remote.scopeMode
            nextBase = nextBase.copy(scopeMode = remote.scopeMode)
        }
        if ("extractTargetMode" !in conflictedFields && targetMode == prevBase.targetMode && remote.targetMode != prevBase.targetMode) {
            targetMode = remote.targetMode
            nextBase = nextBase.copy(targetMode = remote.targetMode)
        }
        if ("selectedBlockIds" !in conflictedFields && desiredSelectedBlockIds(detail.blocks) == prevBase.selectedBlockIds && remote.selectedBlockIds != prevBase.selectedBlockIds) {
            selectedBlockIds = remote.selectedBlockIds?.toSet() ?: emptySet()
            nextBase = nextBase.copy(selectedBlockIds = remote.selectedBlockIds)
        }
        if ("templateId" !in conflictedFields && templateId == prevBase.templateId && remote.templateId != prevBase.templateId) {
            templateId = remote.templateId
            explicitTemplateChanged = false
            nextBase = nextBase.copy(templateId = remote.templateId, templateSnapshot = remote.templateSnapshot)
        }
        if ("outputFormat" !in conflictedFields && outputFormat == prevBase.outputFormat && remote.outputFormat != prevBase.outputFormat) {
            remote.outputFormat?.let { outputFormat = it }
            nextBase = nextBase.copy(outputFormat = remote.outputFormat)
        }
        if ("supplementText" !in conflictedFields && supplementText == prevBase.supplementText && remote.supplementText != prevBase.supplementText) {
            supplementText = remote.supplementText
            nextBase = nextBase.copy(supplementText = remote.supplementText)
        }
        if ("modelConfig" !in conflictedFields && modelConfig == prevBase.modelConfig && remote.modelConfig != prevBase.modelConfig) {
            modelConfig = remote.modelConfig
            nextBase = nextBase.copy(modelConfig = remote.modelConfig)
        }
        baseValues = nextBase
    }

    fun applySourceFieldChange(next: TextFieldValue) {
        val prev = sourceField
        if (prev.text != next.text) {
            val currentPinned = pinnedSelection
            if (currentPinned != null) {
                val diff = DistillEditing.inferBufferEditDiff(
                    oldText = prev.text,
                    oldSelection = DistillBufferSelection(prev.selection.start, prev.selection.end),
                    oldComposing = prev.composition?.let { DistillTextRange(it.start, it.end) },
                    newText = next.text,
                    newSelection = DistillBufferSelection(next.selection.start, next.selection.end),
                    newComposing = next.composition?.let { DistillTextRange(it.start, it.end) },
                )
                if (diff != null) {
                    val change = DistillTextChange(
                        start = diff.replaceStart,
                        end = diff.replaceEnd,
                        insertedLength = diff.insertedText.length,
                    )
                    val mapped = DistillEditing.mapSelection(
                        selection = currentPinned,
                        change = change,
                        newSourceVersion = currentPinned.sourceVersion + 1L,
                        newText = next.text,
                    )
                    pinnedSelection = mapped.takeUnless { it.isEmpty }
                }
            }
            markDirty()
        }
        sourceField = next
    }

    fun pinCurrentSelection() {
        val sel = sourceField.selection
        if (sel.collapsed) return
        val start = DistillEditing.snapSurrogateOffset(sourceField.text, sel.min, biasForward = false)
        val end = DistillEditing.snapSurrogateOffset(sourceField.text, sel.max, biasForward = true)
        if (start >= end) return
        val syncedSource = syncedDetail?.source
        val matchesSyncedSource = syncedSource != null && syncedSource.content == sourceField.text
        val sourceId = if (matchesSyncedSource) syncedSource.id else "src-$draftId"
        val sourceVersion = if (matchesSyncedSource) syncedSource.version else ((syncedSource?.version ?: 0L) + 1L)
        pinnedSelection = DistillTextSelection(
            sourceId = sourceId,
            sourceVersion = sourceVersion,
            startOffset = start,
            endOffset = end,
        )
        scopeMode = DistillExtractScopeMode.SELECTION
        markRetryEdited(SourceRetryEditField.SELECTION)
        markDirty()
    }

    fun clearPinnedSelection() {
        pinnedSelection = null
        scopeMode = DistillExtractScopeMode.FULL
        markRetryEdited(SourceRetryEditField.SELECTION)
        markDirty()
    }

    fun markDirty() {
        editSeq++
        dirty = true
        pendingUpdateOperationId = null
        pendingStartOperationId = null
        if (conflictedFields.isEmpty()) {
            saveState = SourceSaveState.DIRTY
        } else {
            saveState = SourceSaveState.CONFLICT
        }
    }

    fun exportRecoveryPayload(): SourceDraftRecoveryPayload = SourceDraftRecoveryPayload(
        draftId = draftId,
        baseRevision = syncedRevision,
        editSeq = editSeq,
        name = name,
        sourceText = sourceField.text,
        scopeMode = scopeMode,
        pinnedSelection = pinnedSelection,
        targetMode = targetMode,
        selectedBlockIds = selectedBlockIds.toList(),
        templateId = templateId,
        outputFormat = outputFormat,
        supplementText = supplementText,
        modelConfig = modelConfig,
        blockRunOverrides = blockRunOverrides,
        updatedAt = System.currentTimeMillis(),
    )

    fun applyRecoveredDraft(payload: SourceDraftRecoveryPayload) {
        if (payload.draftId != draftId) return
        name = payload.name
        sourceField = TextFieldValue(
            text = payload.sourceText,
            selection = TextRange(payload.sourceText.length),
        )
        scopeMode = payload.scopeMode
        pinnedSelection = payload.pinnedSelection
        targetMode = payload.targetMode
        selectedBlockIds = payload.selectedBlockIds.toSet()
        templateId = payload.templateId
        outputFormat = payload.outputFormat
        supplementText = payload.supplementText
        modelConfig = payload.modelConfig
        blockRunOverrides = payload.blockRunOverrides
        recoveredDraftNotice = true
        markDirty()
    }

    fun prepareCreatePlan(resolvedTemplate: DistillTemplate): SourceCreatePlan {
        val existing = pendingCreatePlan
        if (existing != null &&
            existing.templateId == resolvedTemplate.id &&
            existing.templateRevision == resolvedTemplate.revision &&
            existing.sourceTemplateBlocks == resolvedTemplate.blocks
        ) {
            return existing
        }
        val instantiated = instantiateBlocksFromTemplate(resolvedTemplate)
        return SourceCreatePlan(
            templateId = resolvedTemplate.id,
            templateRevision = resolvedTemplate.revision,
            sourceTemplateBlocks = resolvedTemplate.blocks,
            createdBlocks = instantiated.blocks,
            templateToStyleIdMap = instantiated.templateBlockIdToStyleBlockId,
            remappedTemplateSnapshot = instantiated.boundTemplateSnapshot,
        ).also { pendingCreatePlan = it }
    }

    fun buildCreateRequest(resolvedTemplate: DistillTemplate): PreparedSourceCreate {
        val plan = prepareCreatePlan(resolvedTemplate)
        val createdIdSet = plan.createdBlocks.mapTo(HashSet(plan.createdBlocks.size)) { it.id }
        val mappedSelectedSet = selectedBlockIds.mapNotNullTo(LinkedHashSet()) { id ->
            plan.templateToStyleIdMap[id] ?: id.takeIf { it in createdIdSet }
        }
        val mappedSelectedIds = if (targetMode == DistillExtractTargetMode.PARTIAL) {
            plan.createdBlocks.map { it.id }.filter { it in mappedSelectedSet }
        } else {
            null
        }
        val effectiveSelection = if (scopeMode == DistillExtractScopeMode.SELECTION) {
            pinnedSelection?.copy(sourceVersion = 1L)
        } else null

        val opId = pendingCreateOperationId ?: Uuid.random().toString().also {
            pendingCreateOperationId = it
        }
        val trimmedName = name.trim()
        val request = DistillCreateStyleRequest(
            operationId = opId,
            styleId = draftId,
            name = trimmedName,
            blocks = plan.createdBlocks,
            sourceTitle = trimmedName,
            sourceText = sourceField.text,
            selection = effectiveSelection,
            templateId = plan.remappedTemplateSnapshot.id,
            templateSnapshot = plan.remappedTemplateSnapshot,
            outputFormat = outputFormat,
            supplementText = supplementText,
            modelConfig = modelConfig,
            selectedBlockIds = mappedSelectedIds,
            extractScopeMode = scopeMode,
            extractTargetMode = targetMode,
        )
        val submitted = SourceFieldSnapshot(
            name = trimmedName,
            sourceTitle = trimmedName,
            sourceContent = sourceField.text,
            selection = effectiveSelection,
            scopeMode = scopeMode,
            targetMode = targetMode,
            selectedBlockIds = mappedSelectedIds,
            templateId = plan.remappedTemplateSnapshot.id,
            templateSnapshot = plan.remappedTemplateSnapshot,
            outputFormat = outputFormat,
            supplementText = supplementText,
            modelConfig = modelConfig,
        )
        return PreparedSourceCreate(
            request = request,
            plan = plan,
            submittedSnapshot = submitted,
            submittedEditSeq = editSeq,
        )
    }

    /** Builds a fresh independent copy request (distinct UUID, never reusing [draftId]). */
    fun buildCopyCreateRequest(
        resolvedTemplate: DistillTemplate,
        copyName: String,
    ): DistillCreateStyleRequest {
        val instantiated = instantiateBlocksFromTemplate(resolvedTemplate)
        val createdIdSet = instantiated.blocks.mapTo(HashSet(instantiated.blocks.size)) { it.id }
        val mappedSelectedSet = instantiated.mapBlockIdSet(selectedBlockIds)
        val mappedSelectedIds = if (targetMode == DistillExtractTargetMode.PARTIAL) {
            instantiated.blocks.map { it.id }.filter { it in mappedSelectedSet && it in createdIdSet }
        } else {
            null
        }
        val effectiveSelection = if (scopeMode == DistillExtractScopeMode.SELECTION) {
            pinnedSelection?.copy(sourceVersion = 1L)
        } else null
        val trimmedCopyName = copyName.trim()
        return DistillCreateStyleRequest(
            operationId = Uuid.random().toString(),
            styleId = Uuid.random().toString(),
            name = trimmedCopyName,
            blocks = instantiated.blocks,
            sourceTitle = trimmedCopyName,
            sourceText = sourceField.text,
            selection = effectiveSelection,
            templateId = resolvedTemplate.id,
            templateSnapshot = instantiated.boundTemplateSnapshot,
            outputFormat = outputFormat,
            supplementText = supplementText,
            modelConfig = modelConfig,
            selectedBlockIds = mappedSelectedIds,
            extractScopeMode = scopeMode,
            extractTargetMode = targetMode,
        )
    }

    fun buildUpdateRequest(
        resolvedTemplate: DistillTemplate,
        forceOverwriteFields: Set<String> = emptySet(),
        includeConflicted: Boolean = false,
    ): PreparedSourceUpdate? {
        val targetId = styleId ?: return null
        val detail = syncedDetail ?: return null
        val base = baseValues
        val normalizedForced = forceOverwriteFields.mapTo(HashSet()) { normalizeConflictField(it) }

        fun allowField(field: String): Boolean =
            includeConflicted || field !in conflictedFields || field in normalizedForced

        val trimmedName = name.trim()
        val alignedTemplateSnapshot = alignTemplateSnapshotToStyle(resolvedTemplate, detail.blocks)
        val desiredSelectedIds = desiredSelectedBlockIds(detail.blocks)
        val targetSourceVersion = if (sourceField.text != (detail.source?.content.orEmpty())) {
            (detail.source?.version ?: 0L) + 1L
        } else {
            detail.source?.version ?: 1L
        }
        val effectiveSelection = if (scopeMode == DistillExtractScopeMode.SELECTION) {
            pinnedSelection?.copy(
                sourceId = detail.source?.id ?: pinnedSelection!!.sourceId,
                sourceVersion = targetSourceVersion,
            )
        } else null

        val nameChange = if (allowField("name") && trimmedName != base.name) {
            DistillFieldChange(base.name, trimmedName)
        } else null
        val templateIdChange = if (allowField("templateId") && alignedTemplateSnapshot.id != base.templateId) {
            DistillFieldChange(base.templateId, alignedTemplateSnapshot.id)
        } else null
        val templateSnapshotChange = if (allowField("templateSnapshot") && alignedTemplateSnapshot != base.templateSnapshot) {
            DistillFieldChange(base.templateSnapshot, alignedTemplateSnapshot)
        } else null
        val outputFormatChange = if (allowField("outputFormat") && outputFormat != base.outputFormat) {
            DistillFieldChange(base.outputFormat, outputFormat)
        } else null
        val supplementChange = if (allowField("supplementText") && supplementText != base.supplementText) {
            DistillFieldChange(base.supplementText, supplementText)
        } else null
        val modelChange = if (allowField("modelConfig") && modelConfig != base.modelConfig) {
            DistillFieldChange(base.modelConfig, modelConfig)
        } else null
        val selectedBlockIdsChange = if (allowField("selectedBlockIds") && desiredSelectedIds != base.selectedBlockIds) {
            DistillFieldChange(base.selectedBlockIds, desiredSelectedIds)
        } else null
        val scopeModeChange = if (allowField("extractScopeMode") && scopeMode != base.scopeMode) {
            DistillFieldChange(base.scopeMode, scopeMode)
        } else null
        val targetModeChange = if (allowField("extractTargetMode") && targetMode != base.targetMode) {
            DistillFieldChange(base.targetMode, targetMode)
        } else null

        val metadataPatch = DistillMetadataPatch(
            name = nameChange,
            templateId = templateIdChange,
            templateSnapshot = templateSnapshotChange,
            outputFormat = outputFormatChange,
            supplementText = supplementChange,
            modelConfig = modelChange,
            selectedBlockIds = selectedBlockIdsChange,
            extractScopeMode = scopeModeChange,
            extractTargetMode = targetModeChange,
        )
        val hasMetadataChange = nameChange != null ||
            templateIdChange != null ||
            templateSnapshotChange != null ||
            outputFormatChange != null ||
            supplementChange != null ||
            modelChange != null ||
            selectedBlockIdsChange != null ||
            scopeModeChange != null ||
            targetModeChange != null

        val sourceTitleChange = if (allowField("source.title") && trimmedName != base.sourceTitle) {
            DistillFieldChange(base.sourceTitle, trimmedName)
        } else null
        val sourceContentChange = if (allowField("source.content") && sourceField.text != base.sourceContent) {
            DistillFieldChange(base.sourceContent, sourceField.text)
        } else null
        val selectionChange = if (allowField("selection") && effectiveSelection != base.selection) {
            DistillFieldChange(base.selection, effectiveSelection)
        } else null

        val hasSourceChange = sourceTitleChange != null ||
            sourceContentChange != null ||
            selectionChange != null

        val sourcePatch = if (hasSourceChange) {
            DistillSourcePatch(
                sourceId = detail.source?.id,
                title = sourceTitleChange,
                content = sourceContentChange,
                selection = selectionChange,
            )
        } else null

        if (!hasMetadataChange && sourcePatch == null) return null

        val wireForceFields = buildSet {
            for (field in normalizedForced) {
                add(field)
                if (field == "selection") {
                    add("source.selection")
                }
            }
        }
        val opId = if (normalizedForced.isNotEmpty()) {
            Uuid.random().toString()
        } else {
            pendingUpdateOperationId ?: Uuid.random().toString().also { pendingUpdateOperationId = it }
        }
        val request = DistillStyleUpdateRequest(
            operationId = opId,
            styleId = targetId,
            baseRevision = detail.revision,
            metadataPatch = metadataPatch.takeIf { hasMetadataChange },
            sourcePatch = sourcePatch,
            forceOverwriteFields = wireForceFields,
        )
        val submitted = SourceFieldSnapshot(
            name = trimmedName,
            sourceTitle = trimmedName,
            sourceContent = sourceField.text,
            selection = effectiveSelection,
            scopeMode = scopeMode,
            targetMode = targetMode,
            selectedBlockIds = desiredSelectedIds,
            templateId = alignedTemplateSnapshot.id,
            templateSnapshot = alignedTemplateSnapshot,
            outputFormat = outputFormat,
            supplementText = supplementText,
            modelConfig = modelConfig,
        )
        return PreparedSourceUpdate(
            request = request,
            submittedSnapshot = submitted,
            submittedEditSeq = editSeq,
            forcedFields = normalizedForced,
        )
    }

    fun hasPendingDiff(resolvedTemplate: DistillTemplate): Boolean {
        if (styleId == null) return hasPersistableInput()
        if (conflictedFields.isNotEmpty()) return true
        return buildUpdateRequest(
            resolvedTemplate = resolvedTemplate,
            forceOverwriteFields = emptySet(),
            includeConflicted = true,
        ) != null
    }

    /**
     * Reconcile a confirmed creation response. Returns true if [created] already reflects this
     * tab's submitted inputs, or false if the style had already been created by the sibling tab
     * and still requires an `updateStyle` pass for Source inputs.
     */
    fun onCreateResult(
        created: DistillStyleDetail,
        prepared: PreparedSourceCreate,
        resolvedTemplate: DistillTemplate,
        fallbackFormat: DistillOutputFormat,
    ): Boolean {
        if (created.id != draftId) return false
        val createdBlockIds = created.blocks.map { it.id }
        val expectedBlockIds = prepared.plan.createdBlocks.map { it.id }
        val matchesOurCreation = createdBlockIds == expectedBlockIds

        if (!matchesOurCreation) {
            adoptExternallyCreatedStyle(
                detail = created,
                currentRawTemplate = resolvedTemplate,
                plannedIdMap = prepared.plan.templateToStyleIdMap,
            )
            return !dirty && editSeq == prepared.submittedEditSeq
        }

        templateBlockIdMap = prepared.plan.templateToStyleIdMap
        remapSelectionAndOverrides(prepared.plan.templateToStyleIdMap, created.blocks)

        styleId = created.id
        syncedRevision = created.revision
        syncedDetail = created
        pendingCreateOperationId = null
        pendingCreatePlan = null
        pendingUpdateOperationId = null
        explicitTemplateChanged = false
        recoveredDraftNotice = false

        val confirmedSnap = snapshotFromDetail(created, fallbackFormat)
        baseValues = confirmedSnap

        val savedSource = created.source
        val currentPinned = pinnedSelection
        if (currentPinned != null && savedSource != null && savedSource.content == sourceField.text) {
            pinnedSelection = currentPinned.copy(
                sourceId = savedSource.id,
                sourceVersion = savedSource.version,
            )
        }

        val stillHasLocalDiff = editSeq != prepared.submittedEditSeq ||
            hasPendingDiff(created.templateSnapshot ?: resolvedTemplate)
        dirty = stillHasLocalDiff
        saveState = if (stillHasLocalDiff) SourceSaveState.DIRTY else SourceSaveState.SAVED
        return true
    }

    fun onUpdateApplied(
        result: DistillStyleUpdateResult.Applied,
        prepared: PreparedSourceUpdate,
        resolvedTemplate: DistillTemplate,
        fallbackFormat: DistillOutputFormat,
    ) {
        val detail = result.style
        if (detail.id != draftId) return
        val remote = snapshotFromDetail(detail, fallbackFormat)
        val appliedNormalized = result.appliedFields.mapTo(HashSet()) { normalizeConflictField(it) }
        val resolvedFields = appliedNormalized + prepared.forcedFields

        styleId = detail.id
        syncedRevision = detail.revision
        syncedDetail = detail
        pendingUpdateOperationId = null
        recoveredDraftNotice = false

        val remainingConflicts = conflictedFields - resolvedFields
        conflictedFields = remainingConflicts
        unresolvedFieldConflicts = unresolvedFieldConflicts.filterNot { normalizeConflictField(it.field) in resolvedFields }
        unresolvedSourceConflicts = unresolvedSourceConflicts.filterNot { normalizeConflictField(it.field) in resolvedFields }
        if (remainingConflicts.isEmpty()) {
            pendingConflict = null
        }

        // Advance base ONLY for applied/untouched fields; preserve local edits typed while in flight.
        val prevBase = baseValues
        val nextBase = mergeConfirmedBase(
            prevBase = prevBase,
            remote = remote,
            appliedFields = resolvedFields,
            remainingConflicts = remainingConflicts,
            detail = detail,
        )
        baseValues = nextBase
        absorbUntouchedRemoteValues(prevBase = prevBase, remote = remote, remainingConflicts = remainingConflicts, detail = detail)

        val savedSource = detail.source
        val currentPinned = pinnedSelection
        if (currentPinned != null && savedSource != null && savedSource.content == sourceField.text) {
            pinnedSelection = currentPinned.copy(
                sourceId = savedSource.id,
                sourceVersion = savedSource.version,
            )
        }

        val stillDirty = editSeq != prepared.submittedEditSeq ||
            hasPendingDiff(resolvedTemplate)
        dirty = stillDirty
        saveState = when {
            remainingConflicts.isNotEmpty() -> SourceSaveState.CONFLICT
            stillDirty -> SourceSaveState.DIRTY
            else -> SourceSaveState.SAVED
        }
    }

    /**
     * Record a partial conflict WITHOUT promoting conflicting remote values into [baseValues].
     * Already-applied non-conflicting fields advance cleanly; unresolved conflicted fields keep
     * their original pre-conflict baseline and local proposed values until the user decides.
     */
    fun onUpdateConflict(
        result: DistillStyleUpdateResult.PartialConflict,
        prepared: PreparedSourceUpdate,
        fallbackFormat: DistillOutputFormat,
    ) {
        val detail = result.style
        if (detail.id != draftId) return
        val remote = snapshotFromDetail(detail, fallbackFormat)
        val appliedNormalized = result.appliedFields.mapTo(HashSet()) { normalizeConflictField(it) }
        val newFieldMap = LinkedHashMap<String, DistillFieldConflict>()
        unresolvedFieldConflicts.forEach { c ->
            val key = normalizeConflictField(c.field)
            if (key !in appliedNormalized) newFieldMap[key] = c
        }
        result.fieldConflicts.forEach { c ->
            newFieldMap[normalizeConflictField(c.field)] = c
        }

        val newSourceMap = LinkedHashMap<String, DistillSourceConflict>()
        unresolvedSourceConflicts.forEach { c ->
            val key = normalizeConflictField(c.field)
            if (key !in appliedNormalized) newSourceMap[key] = c
        }
        result.sourceConflicts.forEach { c ->
            newSourceMap[normalizeConflictField(c.field)] = c
        }

        val nextConflicted = (conflictedFields - appliedNormalized) +
            newFieldMap.keys +
            newSourceMap.keys

        syncedRevision = detail.revision
        syncedDetail = detail
        pendingUpdateOperationId = null
        conflictedFields = nextConflicted
        unresolvedFieldConflicts = newFieldMap.values.toList()
        unresolvedSourceConflicts = newSourceMap.values.toList()
        pendingConflict = result.copy(
            fieldConflicts = unresolvedFieldConflicts,
            sourceConflicts = unresolvedSourceConflicts,
        )

        val prevBase = baseValues
        baseValues = mergeConfirmedBase(
            prevBase = prevBase,
            remote = remote,
            appliedFields = appliedNormalized,
            remainingConflicts = nextConflicted,
            detail = detail,
        )
        absorbUntouchedRemoteValues(
            prevBase = prevBase,
            remote = remote,
            remainingConflicts = nextConflicted,
            detail = detail,
        )

        val savedSource = detail.source
        val currentPinned = pinnedSelection
        if ("selection" !in nextConflicted &&
            "source.content" !in nextConflicted &&
            currentPinned != null &&
            savedSource != null &&
            savedSource.content == sourceField.text
        ) {
            pinnedSelection = currentPinned.copy(
                sourceId = savedSource.id,
                sourceVersion = savedSource.version,
            )
        }

        dirty = true
        saveState = SourceSaveState.CONFLICT
    }

    fun acceptLatestFromConflict(
        fallbackFormat: DistillOutputFormat,
        resolvedTemplate: DistillTemplate,
    ) {
        val latest = pendingConflict?.style ?: syncedDetail ?: return
        val remote = snapshotFromDetail(latest, fallbackFormat)
        val toAdopt = conflictedFields
        var nextBase = baseValues

        if ("name" in toAdopt || "source.title" in toAdopt) {
            name = remote.name
            nextBase = nextBase.copy(name = remote.name, sourceTitle = remote.sourceTitle)
        }
        if ("source.content" in toAdopt) {
            sourceField = TextFieldValue(
                text = remote.sourceContent,
                selection = TextRange(remote.sourceContent.length),
            )
            nextBase = nextBase.copy(sourceContent = remote.sourceContent)
        }
        if ("selection" in toAdopt) {
            pinnedSelection = remote.selection
            nextBase = nextBase.copy(selection = remote.selection)
        }
        if ("extractScopeMode" in toAdopt) {
            scopeMode = remote.scopeMode
            nextBase = nextBase.copy(scopeMode = remote.scopeMode)
        }
        if ("extractTargetMode" in toAdopt) {
            targetMode = remote.targetMode
            nextBase = nextBase.copy(targetMode = remote.targetMode)
        }
        if ("selectedBlockIds" in toAdopt) {
            selectedBlockIds = remote.selectedBlockIds?.toSet() ?: emptySet()
            nextBase = nextBase.copy(selectedBlockIds = remote.selectedBlockIds)
        }
        if ("templateId" in toAdopt || "templateSnapshot" in toAdopt) {
            templateId = remote.templateId
            explicitTemplateChanged = false
            nextBase = nextBase.copy(templateId = remote.templateId, templateSnapshot = remote.templateSnapshot)
        }
        if ("outputFormat" in toAdopt) {
            remote.outputFormat?.let { outputFormat = it }
            nextBase = nextBase.copy(outputFormat = remote.outputFormat)
        }
        if ("supplementText" in toAdopt) {
            supplementText = remote.supplementText
            nextBase = nextBase.copy(supplementText = remote.supplementText)
        }
        if ("modelConfig" in toAdopt) {
            modelConfig = remote.modelConfig
            nextBase = nextBase.copy(modelConfig = remote.modelConfig)
        }

        baseValues = nextBase
        syncedDetail = latest
        syncedRevision = latest.revision
        conflictedFields = emptySet()
        unresolvedFieldConflicts = emptyList()
        unresolvedSourceConflicts = emptyList()
        pendingConflict = null
        pendingUpdateOperationId = null
        val stillDirty = hasPendingDiff(latest.templateSnapshot ?: resolvedTemplate)
        dirty = stillDirty
        saveState = if (stillDirty) SourceSaveState.DIRTY else SourceSaveState.SAVED
    }

    fun confirmedDetailIfClean(resolvedTemplate: DistillTemplate): DistillStyleDetail? {
        val detail = syncedDetail ?: return null
        if (detail.id != draftId || styleId != draftId) return null
        if (conflictedFields.isNotEmpty()) return null
        if (saveState == SourceSaveState.FAILED || saveState == SourceSaveState.CONFLICT) return null
        if (hasPendingDiff(resolvedTemplate)) return null
        if (detail.source?.content.orEmpty() != sourceField.text) return null
        return detail
    }

    private fun remapSelectionAndOverrides(
        idMap: Map<String, String>,
        styleBlocks: List<DistillBlock>,
    ) {
        if (idMap.isEmpty()) return
        val validIds = styleBlocks.mapTo(HashSet(styleBlocks.size)) { it.id }
        val nextSelected = LinkedHashSet<String>(selectedBlockIds.size)
        for (id in selectedBlockIds) {
            val mapped = idMap[id] ?: id.takeIf { it in validIds }
            if (mapped != null) nextSelected.add(mapped)
        }
        selectedBlockIds = nextSelected

        if (blockRunOverrides.isNotEmpty()) {
            val nextOverrides = LinkedHashMap<String, DistillBlockRunOverride>(blockRunOverrides.size)
            for ((oldId, ov) in blockRunOverrides) {
                val mapped = idMap[oldId] ?: oldId.takeIf { it in validIds }
                if (mapped != null) {
                    nextOverrides[mapped] = ov.copy(blockId = mapped)
                }
            }
            blockRunOverrides = nextOverrides
        }
    }

    private fun alignTemplateSnapshotToStyle(
        template: DistillTemplate,
        styleBlocks: List<DistillBlock>,
    ): DistillTemplate {
        if (styleBlocks.isEmpty()) return template
        val validIds = styleBlocks.mapTo(HashSet(styleBlocks.size)) { it.id }
        val aligned = if (templateBlockIdMap.isNotEmpty()) {
            template.copy(
                blocks = template.blocks.map { tb ->
                    val mapped = templateBlockIdMap[tb.id]
                    if (mapped != null && mapped in validIds) tb.copy(id = mapped) else tb
                },
            )
        } else {
            template
        }
        return DistillPrompt.bindTemplateToStyle(
            template = aligned,
            styleBlocks = styleBlocks,
        )
    }

    private fun desiredSelectedBlockIds(styleBlocks: List<DistillBlock>): List<String>? {
        if (targetMode != DistillExtractTargetMode.PARTIAL) return null
        if (styleBlocks.isEmpty()) return selectedBlockIds.toList()
        val validIds = styleBlocks.mapTo(HashSet(styleBlocks.size)) { it.id }
        return selectedBlockIds.map { id ->
            templateBlockIdMap[id]?.takeIf { it in validIds } ?: id
        }.distinct()
    }

    private fun effectiveLocalSelection(detail: DistillStyleDetail): DistillTextSelection? {
        if (scopeMode != DistillExtractScopeMode.SELECTION) return null
        val sel = pinnedSelection ?: return null
        val targetSourceVersion = if (sourceField.text != detail.source?.content.orEmpty()) {
            (detail.source?.version ?: 0L) + 1L
        } else {
            detail.source?.version ?: 1L
        }
        return sel.copy(
            sourceId = detail.source?.id ?: sel.sourceId,
            sourceVersion = targetSourceVersion,
        )
    }

    private fun mergeConfirmedBase(
        prevBase: SourceFieldSnapshot,
        remote: SourceFieldSnapshot,
        appliedFields: Set<String>,
        remainingConflicts: Set<String>,
        detail: DistillStyleDetail,
    ): SourceFieldSnapshot {
        fun <T> resolveBase(field: String, oldVal: T, remoteVal: T, localVal: T): T = when {
            field in remainingConflicts -> oldVal
            field in appliedFields -> remoteVal
            localVal == oldVal -> remoteVal
            else -> oldVal
        }
        val trimmedName = name.trim()
        val desiredSelected = desiredSelectedBlockIds(detail.blocks)
        val localSelection = effectiveLocalSelection(detail)
        return SourceFieldSnapshot(
            name = resolveBase("name", prevBase.name, remote.name, trimmedName),
            sourceTitle = resolveBase("source.title", prevBase.sourceTitle, remote.sourceTitle, trimmedName),
            sourceContent = resolveBase("source.content", prevBase.sourceContent, remote.sourceContent, sourceField.text),
            selection = resolveBase("selection", prevBase.selection, remote.selection, localSelection),
            scopeMode = resolveBase("extractScopeMode", prevBase.scopeMode, remote.scopeMode, scopeMode),
            targetMode = resolveBase("extractTargetMode", prevBase.targetMode, remote.targetMode, targetMode),
            selectedBlockIds = resolveBase("selectedBlockIds", prevBase.selectedBlockIds, remote.selectedBlockIds, desiredSelected),
            templateId = resolveBase("templateId", prevBase.templateId, remote.templateId, templateId),
            templateSnapshot = when {
                "templateSnapshot" in remainingConflicts -> prevBase.templateSnapshot
                "templateSnapshot" in appliedFields -> remote.templateSnapshot
                templateId == prevBase.templateId && !explicitTemplateChanged -> remote.templateSnapshot
                else -> prevBase.templateSnapshot
            },
            outputFormat = resolveBase("outputFormat", prevBase.outputFormat, remote.outputFormat, outputFormat),
            supplementText = resolveBase("supplementText", prevBase.supplementText, remote.supplementText, supplementText),
            modelConfig = resolveBase("modelConfig", prevBase.modelConfig, remote.modelConfig, modelConfig),
        )
    }

    private fun absorbUntouchedRemoteValues(
        prevBase: SourceFieldSnapshot,
        remote: SourceFieldSnapshot,
        remainingConflicts: Set<String>,
        detail: DistillStyleDetail,
    ) {
        if ("name" !in remainingConflicts && name.trim() == prevBase.name && remote.name != prevBase.name) {
            name = remote.name
        }
        if ("source.content" !in remainingConflicts && sourceField.text == prevBase.sourceContent && remote.sourceContent != prevBase.sourceContent) {
            sourceField = TextFieldValue(
                text = remote.sourceContent,
                selection = TextRange(remote.sourceContent.length),
            )
        }
        if ("selection" !in remainingConflicts && effectiveLocalSelection(detail) == prevBase.selection && remote.selection != prevBase.selection) {
            pinnedSelection = remote.selection
        }
        if ("extractScopeMode" !in remainingConflicts && scopeMode == prevBase.scopeMode && remote.scopeMode != prevBase.scopeMode) {
            scopeMode = remote.scopeMode
        }
        if ("extractTargetMode" !in remainingConflicts && targetMode == prevBase.targetMode && remote.targetMode != prevBase.targetMode) {
            targetMode = remote.targetMode
        }
        if ("selectedBlockIds" !in remainingConflicts && desiredSelectedBlockIds(detail.blocks) == prevBase.selectedBlockIds && remote.selectedBlockIds != prevBase.selectedBlockIds) {
            selectedBlockIds = remote.selectedBlockIds?.toSet() ?: emptySet()
        }
        if ("templateId" !in remainingConflicts && templateId == prevBase.templateId && remote.templateId != prevBase.templateId) {
            templateId = remote.templateId
            explicitTemplateChanged = false
        }
        if ("outputFormat" !in remainingConflicts && outputFormat == prevBase.outputFormat && remote.outputFormat != prevBase.outputFormat) {
            remote.outputFormat?.let { outputFormat = it }
        }
        if ("supplementText" !in remainingConflicts && supplementText == prevBase.supplementText && remote.supplementText != prevBase.supplementText) {
            supplementText = remote.supplementText
        }
        if ("modelConfig" !in remainingConflicts && modelConfig == prevBase.modelConfig && remote.modelConfig != prevBase.modelConfig) {
            modelConfig = remote.modelConfig
        }
    }

    companion object {
        fun normalizeConflictField(field: String): String = when (field) {
            "source.selection" -> "selection"
            else -> field
        }

        fun snapshotFromDetail(
            detail: DistillStyleDetail,
            fallbackFormat: DistillOutputFormat,
        ): SourceFieldSnapshot = SourceFieldSnapshot(
            name = detail.name,
            sourceTitle = detail.source?.title.orEmpty(),
            sourceContent = detail.source?.content.orEmpty(),
            selection = detail.selection,
            scopeMode = detail.extractScopeMode,
            targetMode = detail.extractTargetMode,
            selectedBlockIds = detail.selectedBlockIds,
            templateId = detail.templateId,
            templateSnapshot = detail.templateSnapshot,
            outputFormat = detail.outputFormat ?: detail.templateSnapshot?.outputFormat ?: fallbackFormat,
            supplementText = detail.supplementText,
            modelConfig = detail.modelConfig,
        )

        fun buildTemplateToExistingStyleBlockMap(
            template: DistillTemplate,
            styleBlocks: List<DistillBlock>,
            plannedIdMap: Map<String, String> = emptyMap(),
        ): Map<String, String> {
            val styleById = styleBlocks.associateBy { it.id }
            val styleByUniqueKey = styleBlocks
                .filter { !it.key.isNullOrBlank() }
                .groupBy { it.key!! }
                .filterValues { it.size == 1 }
                .mapValues { it.value.first() }
            val map = LinkedHashMap<String, String>(template.blocks.size)
            for (tb in template.blocks) {
                val plannedId = plannedIdMap[tb.id]
                val matched = plannedId?.let { styleById[it] }
                    ?: styleById[tb.id]
                    ?: tb.key?.let { styleByUniqueKey[it] }
                if (matched != null) {
                    map[tb.id] = matched.id
                }
            }
            return map
        }
    }
}

internal object SourceDraftRegistry {
    private const val MAX_CACHED_SESSIONS = 16
    private val sessions = LinkedHashMap<String, SourceDraftSession>()

    @Synchronized
    fun getOrCreate(
        draftId: String,
        persistedStyleId: String?,
        defaultTemplateId: String,
        defaultOutputFormat: DistillOutputFormat,
    ): SourceDraftSession {
        require(draftId.isNotBlank()) { "draftId must not be blank" }
        val existing = sessions[draftId]
        if (existing != null) return existing
        val created = SourceDraftSession(
            draftId = draftId,
            initialPersistedStyleId = persistedStyleId,
            defaultTemplateId = defaultTemplateId,
            defaultOutputFormat = defaultOutputFormat,
        )
        sessions[draftId] = created
        trimIfNeeded(keepKey = draftId)
        return created
    }

    private fun trimIfNeeded(keepKey: String) {
        while (sessions.size > MAX_CACHED_SESSIONS) {
            val victim = sessions.entries.firstOrNull { (key, s) ->
                key != keepKey && !s.dirty && s.conflictedFields.isEmpty()
            }?.key ?: break
            sessions.remove(victim)
        }
    }
}

internal fun encodeSourceRecoveryPayloadJson(payload: SourceDraftRecoveryPayload): String =
    JsonInstant.encodeToString(SourceDraftRecoveryPayload.serializer(), payload)

internal fun decodeSourceRecoveryPayloadJson(raw: String): SourceDraftRecoveryPayload? =
    runCatching { JsonInstant.decodeFromString(SourceDraftRecoveryPayload.serializer(), raw) }.getOrNull()

/**
 * Full workspace Source tab implementation:
 * - Single-passage paste & style name (blank visits never create empty Room records).
 * - Full text vs continuous UTF-16 selection scope (with ProseMirror StepMap offset mapping on edit).
 * - Full vs partial block target selection with per-block tier override ("局部选档").
 * - Independent template & output format controls, in-place template editor, supplement & "save as template".
 * - Live dual preview ("发给提炼模型" / "交给写作助手").
 * - Model / provider / thinking effort / stream override selection with honest SIWC & invalid-model handling.
 * - Job status observation (AGY unverified receipt never masks other statuses or blocks adoption) and
 *   manual Start / Stop / Pause / Retry / Non-stream Retry controls.
 */
internal data class SourcePaneInput(
    val state: DistillUiState,
    val settings: Settings,
    val styleId: String?,
    val styleDetail: DistillStyleDetail?,
    val focusBlockIds: Set<String>,
    val initialJobId: String?,
)

internal class SourcePaneServices(
    val builtIns: DistillBuiltInTemplates,
    val jobService: DistillJobService,
    val materialService: DistillMaterialService,
    val flushScope: CoroutineScope,
)

internal class SourcePaneCallbacks(
    val onCreateStyle: suspend (DistillCreateStyleRequest) -> DistillStyleDetail?,
    val onUpdateStyle: suspend (DistillStyleUpdateRequest) -> DistillStyleUpdateResult,
    val onSaveTemplate: suspend (DistillTemplateSaveRequest) -> DistillTemplateSaveResult,
    val onDeleteTemplate: suspend (templateId: String) -> Boolean,
    val onRestoreDeletedTemplate: suspend (templateId: String) -> Boolean,
    val onSetDefaultTemplate: suspend (base: DistillConfig, templateId: String) -> DistillConfigUpdateResult?,
    val onCopyText: (String) -> Unit,
    val onShowMessage: (text: String, isError: Boolean, undoLabel: String?, onUndo: (() -> Unit)?) -> Unit,
    val onOpenSettings: () -> Unit,
    val onOpenProviders: () -> Unit,
    val onSwitchToStyle: () -> Unit,
    val onOpenStyle: (styleId: String, tab: DistillWorkspaceTab, jobId: String?) -> Unit = { _, _, _ -> },
    val onDraftCreated: (String) -> Unit,
    val onLoadDraftRecovery: (suspend (styleId: String) -> DistillDraftRecovery?)? = null,
    val onSaveDraftRecovery: (suspend (styleId: String, baseRevision: Long, pendingOpId: String?, payloadJson: String) -> Unit)? = null,
    val onClearDraftRecovery: (suspend (styleId: String) -> Unit)? = null,
)

internal data class SourcePaneSnapshot(
    val input: SourcePaneInput,
    val allTemplates: List<DistillTemplate>,
    val matchedStyleDetail: DistillStyleDetail?,
    val observedStyleId: String?,
    val activeJobSnapshot: DistillJobSnapshot?,
    val selectedRawTemplate: DistillTemplate,
    val boundTemplate: DistillTemplate,
    val modelResolution: DistillModelResolution,
    val effectiveSelectedBlockIds: List<String>?,
    val effectiveTargetBlocks: List<DistillTemplateBlock>,
    val activeMaterials: List<DistillMaterial>,
    val activeMaterial: DistillMaterial?,
    val usingBook: Boolean,
    val isSeparateMode: Boolean,
    val isAssignedMode: Boolean,
    val allActiveMaterialsTextAvailable: Boolean,
    val anyActiveMaterialTextAvailable: Boolean,
    val anyActiveSamplingMode: Boolean,
    val anyActiveRangesNeedReview: Boolean,
    val allActiveRangesNeedReview: Boolean,
    val participatingMaterials: List<DistillMaterial>,
    val activeMaterialEffectiveChars: Int,
    val hasValidAssignedBlocks: Boolean,
    val hasValidSource: Boolean,
    val blockedByRangeReview: Boolean,
    val hasValidScope: Boolean,
    val hasValidTargetBlocks: Boolean,
    val hasValidBatchOptions: Boolean,
    val hasMaterialConflicts: Boolean,
    val isJobActive: Boolean,
    val canStart: Boolean,
    val writingStyleChangedOnExisting: Boolean,
    val consolidate: Boolean,
) {
    val activeJob: DistillJob? get() = activeJobSnapshot?.job
    val modelReady: Boolean get() = modelResolution is DistillModelResolution.Ready
}

internal class SourcePaneHost(
    val draftId: String,
    val context: Context,
    val scope: CoroutineScope,
    val services: SourcePaneServices,
    val markdownService: DistillMarkdownService,
    val session: SourceDraftSession,
    initialInput: SourcePaneInput,
    initialCallbacks: SourcePaneCallbacks,
) {
    var latestInput: SourcePaneInput = initialInput
        private set
    var latestCallbacks: SourcePaneCallbacks = initialCallbacks
        private set
    var latestUi: SourcePaneSnapshot? = null
        private set
    private var onTrackJobId: (String?) -> Unit = {}
    var onScrollToTopRequested: () -> Unit = {}

    var launchBookPicker: () -> Unit = {}
    var launchMultiBookPicker: () -> Unit = {}
    var launchPdfOriginalPicker: () -> Unit = {}
    var launchMarkdownCreate: (String) -> Unit = {}

    val bookController = BookSourceController(
        context = context,
        materialService = services.materialService,
        scope = scope,
        flushScope = services.flushScope,
        onShowMessage = { text, isError, undoLabelArg, onUndoArg ->
            latestCallbacks.onShowMessage(text, isError, undoLabelArg, onUndoArg)
        },
        uiState = session.bookUiState,
    )

    var bookTabSelected: Boolean
        get() = session.bookTabSelected ?: (bookController.activeMaterial != null || session.sourceField.text.isBlank())
        set(value) { session.bookTabSelected = value }
    var lastActivatedMaterialId: String?
        get() = session.lastActivatedMaterialId
        set(value) { session.lastActivatedMaterialId = value }
    var separateRunSummary: DistillSeparateRunSummary?
        get() = session.separateRunSummary
        set(value) { session.separateRunSummary = value }
    var expandedSettingsRow: String?
        get() = session.expandedSettingsRow
        set(value) { session.expandedSettingsRow = value }

    var openContentsMaterialId by mutableStateOf<String?>(null)
    var openContentsFocusSection by mutableStateOf<Int?>(null)
    var showPreviewSheet by mutableStateOf(false)
    var previewInitialTab by mutableStateOf(DistillPreviewTab.TO_MODEL)
    var showModelPickerSheet by mutableStateOf(false)
    var showTemplateEditor by mutableStateOf(false)
    var templateEditorOpenConfig by mutableStateOf(initialInput.state.config)
    var templateSaving by mutableStateOf(false)
    var templateConflict by mutableStateOf<DistillTemplateSaveResult.Conflict?>(null)
    var showSaveAsTemplateDialog by mutableStateOf(false)
    var jobActionBusy by mutableStateOf(false)
    var dismissedJobKey by mutableStateOf<String?>(null)
    var unconfirmedBatchPrompt by mutableStateOf<UnconfirmedBatchPrompt?>(null)
    var bookAutoName by mutableStateOf<String?>(null)
    var pendingPdfOriginalCallback by mutableStateOf<((Uri) -> Unit)?>(null)
    var pendingMarkdownSave by mutableStateOf<PendingMarkdownSave?>(null)
    var openSamplingSheetTab by mutableStateOf<DistillSamplingSheetTab?>(null)
    var pdfProofreadRequest by mutableStateOf<DistillPdfProofreadRequest?>(null)
    var markdownRefineRequest by mutableStateOf<DistillMarkdownRefineRequest?>(null)
    var aiSelectionRequest by mutableStateOf<DistillAiSelectionRequest?>(null)
    var startConflictMessage by mutableStateOf<String?>(null)
    var pendingSeparateOperationId by mutableStateOf<String?>(null)
    var recoveryCheckedFor: String? = null

    private val latestSelectedRawTemplate: DistillTemplate
        get() = latestUi?.selectedRawTemplate ?: services.builtIns.brief

    private val latestDefaultOutputFormat: DistillOutputFormat
        get() = latestInput.state.config.defaultOutputFormat

    private val savedToast: String get() = context.getString(R.string.distill_saved)
    private val saveFailedToast: String get() = context.getString(R.string.distill_save_failed)
    private val startFailedToast: String get() = context.getString(R.string.distill_mat_start_failed)
    private val conflictToast: String get() = context.getString(R.string.distill_conflict_title)
    private val untitledLabel: String get() = context.getString(R.string.distill_untitled)
    private val undoLabel: String get() = context.getString(R.string.distill_undo)

    /** Ensures at most one modal sheet is active at any time. */
    fun closeAllOverlays() {
        openContentsMaterialId = null
        openContentsFocusSection = null
        showPreviewSheet = false
        showModelPickerSheet = false
        showTemplateEditor = false
        templateConflict = null
        showSaveAsTemplateDialog = false
        unconfirmedBatchPrompt = null
        openSamplingSheetTab = null
        pdfProofreadRequest = null
        markdownRefineRequest = null
        aiSelectionRequest = null
    }

    fun openModelPicker() {
        closeAllOverlays()
        showModelPickerSheet = true
    }

    fun openPreview(tab: DistillPreviewTab = DistillPreviewTab.TO_MODEL) {
        closeAllOverlays()
        previewInitialTab = tab
        showPreviewSheet = true
    }

    fun openTemplateEditor(config: DistillConfig) {
        closeAllOverlays()
        templateConflict = null
        templateEditorOpenConfig = config
        showTemplateEditor = true
    }

    fun openBookContents(materialId: String, focusSection: Int?) {
        closeAllOverlays()
        openContentsMaterialId = materialId
        openContentsFocusSection = focusSection
    }

    fun openSamplingSheet(tab: DistillSamplingSheetTab) {
        closeAllOverlays()
        openSamplingSheetTab = tab
    }

    fun openPdfProofread(materialId: String, initialPage: Int?) {
        closeAllOverlays()
        pdfProofreadRequest = DistillPdfProofreadRequest(materialId, initialPage)
    }

    fun openMarkdownRefine(materialId: String, mode: DistillMarkdownRefineMode) {
        scope.launch {
            bookController.flushSelection(materialId)
            closeAllOverlays()
            markdownRefineRequest = DistillMarkdownRefineRequest(materialId, mode)
        }
    }

    fun openAiSelection(initialWorkId: String?) {
        closeAllOverlays()
        aiSelectionRequest = DistillAiSelectionRequest(initialWorkId)
    }

    fun openSaveAsTemplate() {
        closeAllOverlays()
        showSaveAsTemplateDialog = true
    }

    fun syncLatest(
        input: SourcePaneInput,
        callbacks: SourcePaneCallbacks,
        ui: SourcePaneSnapshot,
        onTrackJobId: (String?) -> Unit,
    ) {
        latestInput = input
        latestCallbacks = callbacks
        latestUi = ui
        this.onTrackJobId = onTrackJobId
    }

    fun trackJob(jobId: String?) {
        onTrackJobId(jobId)
    }

    suspend fun runDraftRecoveryIfNeeded(matchedStyleDetail: DistillStyleDetail?) {
        val loader = latestCallbacks.onLoadDraftRecovery ?: return
        if (recoveryCheckedFor == draftId) return
        recoveryCheckedFor = draftId
        if (session.dirty || session.conflictedFields.isNotEmpty()) return
        val seqBeforeLoad = session.editSeq
        val recovered = runCatching { loader(draftId) }.getOrNull() ?: return
        val payload = decodeSourceRecoveryPayloadJson(recovered.draftPayloadJson) ?: return
        if (payload.draftId != draftId) return
        if (session.editSeq != seqBeforeLoad || session.dirty || session.conflictedFields.isNotEmpty()) return
        val currentText = matchedStyleDetail?.source?.content ?: session.sourceField.text
        val currentName = matchedStyleDetail?.name ?: session.name
        val currentSupplement = matchedStyleDetail?.supplementText ?: session.supplementText
        val differs = payload.sourceText != currentText ||
            payload.name != currentName ||
            payload.supplementText != currentSupplement ||
            payload.pinnedSelection != (matchedStyleDetail?.selection ?: session.pinnedSelection)
        if (differs) {
            session.applyRecoveredDraft(payload)
        } else {
            latestCallbacks.onClearDraftRecovery?.let { clear ->
                session.recoveryMutex.withLock {
                    if (session.editSeq == seqBeforeLoad && !session.dirty && session.conflictedFields.isEmpty()) {
                        runCatching { clear(draftId) }
                    }
                }
            }
        }
    }

    suspend fun persistRecoverySnapshot(
        targetSession: SourceDraftSession,
        snapshotSeq: Long,
        snapshotBaseRev: Long,
        snapshotPendingOp: String?,
        snapshotJson: String,
    ) {
        val saver = latestCallbacks.onSaveDraftRecovery ?: return
        targetSession.recoveryMutex.withLock {
            if (snapshotSeq < targetSession.lastRecoveryWriteSeq) return@withLock
            if (!targetSession.dirty && targetSession.conflictedFields.isEmpty() && targetSession.editSeq > snapshotSeq) {
                return@withLock
            }
            targetSession.lastRecoveryWriteSeq = snapshotSeq
            runCatching {
                saver(targetSession.draftId, snapshotBaseRev, snapshotPendingOp, snapshotJson)
            }
        }
    }

    suspend fun clearRecoveryIfStillClean(
        targetSession: SourceDraftSession,
        expectedSeq: Long,
    ) {
        val clearer = latestCallbacks.onClearDraftRecovery ?: return
        targetSession.recoveryMutex.withLock {
            if (targetSession.editSeq == expectedSeq &&
                !targetSession.dirty &&
                targetSession.conflictedFields.isEmpty()
            ) {
                runCatching { clearer(targetSession.draftId) }
            }
        }
    }

    suspend fun flushSession(
        targetSession: SourceDraftSession = session,
        resolvedTemplateProvider: () -> DistillTemplate = { latestSelectedRawTemplate },
        forceOverwriteFields: Set<String> = emptySet(),
    ): DistillStyleDetail? {
        return targetSession.saveMutex.withLock {
            if (targetSession.conflictedFields.isNotEmpty() && forceOverwriteFields.isEmpty()) {
                val nonConflicted = targetSession.buildUpdateRequest(
                    resolvedTemplate = resolvedTemplateProvider(),
                    forceOverwriteFields = emptySet(),
                    includeConflicted = false,
                )
                if (nonConflicted != null) {
                    targetSession.saveState = SourceSaveState.SAVING
                    try {
                        when (val res = latestCallbacks.onUpdateStyle(nonConflicted.request)) {
                            is DistillStyleUpdateResult.Applied -> {
                                targetSession.onUpdateApplied(
                                    result = res,
                                    prepared = nonConflicted,
                                    resolvedTemplate = resolvedTemplateProvider(),
                                    fallbackFormat = latestDefaultOutputFormat,
                                )
                            }
                            is DistillStyleUpdateResult.PartialConflict -> {
                                targetSession.onUpdateConflict(
                                    result = res,
                                    prepared = nonConflicted,
                                    fallbackFormat = latestDefaultOutputFormat,
                                )
                            }
                            is DistillStyleUpdateResult.NotFound -> {
                                targetSession.saveState = SourceSaveState.FAILED
                            }
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        targetSession.saveState = SourceSaveState.FAILED
                    }
                }
                return@withLock null
            }

            if (targetSession.styleId == null) {
                if (!targetSession.hasPersistableInput()) return@withLock null
                val templateNow = resolvedTemplateProvider()
                val preparedCreate = targetSession.buildCreateRequest(templateNow)
                targetSession.saveState = SourceSaveState.SAVING
                try {
                    val created = latestCallbacks.onCreateStyle(preparedCreate.request)
                    if (created == null || created.id != targetSession.draftId) {
                        targetSession.saveState = SourceSaveState.FAILED
                        persistRecoverySnapshot(
                            targetSession = targetSession,
                            snapshotSeq = targetSession.editSeq,
                            snapshotBaseRev = targetSession.syncedRevision,
                            snapshotPendingOp = targetSession.pendingCreateOperationId,
                            snapshotJson = encodeSourceRecoveryPayloadJson(targetSession.exportRecoveryPayload()),
                        )
                        return@withLock null
                    }
                    val reflectedOurCreate = targetSession.onCreateResult(
                        created = created,
                        prepared = preparedCreate,
                        resolvedTemplate = templateNow,
                        fallbackFormat = latestDefaultOutputFormat,
                    )
                    latestCallbacks.onDraftCreated(targetSession.draftId)
                    if (reflectedOurCreate && !targetSession.dirty && targetSession.conflictedFields.isEmpty()) {
                        clearRecoveryIfStillClean(targetSession, preparedCreate.submittedEditSeq)
                        return@withLock targetSession.confirmedDetailIfClean(
                            created.templateSnapshot ?: templateNow,
                        )
                    }
                } catch (cancel: CancellationException) {
                    withContext(NonCancellable) {
                        persistRecoverySnapshot(
                            targetSession = targetSession,
                            snapshotSeq = targetSession.editSeq,
                            snapshotBaseRev = targetSession.syncedRevision,
                            snapshotPendingOp = targetSession.pendingCreateOperationId,
                            snapshotJson = encodeSourceRecoveryPayloadJson(targetSession.exportRecoveryPayload()),
                        )
                    }
                    throw cancel
                } catch (_: Exception) {
                    targetSession.saveState = SourceSaveState.FAILED
                    persistRecoverySnapshot(
                        targetSession = targetSession,
                        snapshotSeq = targetSession.editSeq,
                        snapshotBaseRev = targetSession.syncedRevision,
                        snapshotPendingOp = targetSession.pendingCreateOperationId,
                        snapshotJson = encodeSourceRecoveryPayloadJson(targetSession.exportRecoveryPayload()),
                    )
                    return@withLock null
                }
            }

            var remainingForce = forceOverwriteFields
            var lastAttemptedSeq = -1L
            while (true) {
                val currentSeq = targetSession.editSeq
                if (currentSeq == lastAttemptedSeq && remainingForce.isEmpty()) {
                    break
                }
                val templateNow = resolvedTemplateProvider()
                val prepared = targetSession.buildUpdateRequest(
                    resolvedTemplate = templateNow,
                    forceOverwriteFields = remainingForce,
                    includeConflicted = false,
                )
                if (prepared == null) {
                    if (targetSession.conflictedFields.isEmpty()) {
                        targetSession.dirty = false
                        if (targetSession.saveState != SourceSaveState.IDLE) {
                            targetSession.saveState = SourceSaveState.SAVED
                        }
                        clearRecoveryIfStillClean(targetSession, currentSeq)
                    }
                    break
                }
                lastAttemptedSeq = currentSeq
                remainingForce = emptySet()
                targetSession.saveState = SourceSaveState.SAVING
                try {
                    when (val result = latestCallbacks.onUpdateStyle(prepared.request)) {
                        is DistillStyleUpdateResult.Applied -> {
                            targetSession.onUpdateApplied(
                                result = result,
                                prepared = prepared,
                                resolvedTemplate = templateNow,
                                fallbackFormat = latestDefaultOutputFormat,
                            )
                            if (!targetSession.dirty && targetSession.conflictedFields.isEmpty()) {
                                clearRecoveryIfStillClean(targetSession, prepared.submittedEditSeq)
                                return@withLock targetSession.confirmedDetailIfClean(templateNow)
                            }
                            if (targetSession.editSeq == prepared.submittedEditSeq) {
                                break
                            }
                        }
                        is DistillStyleUpdateResult.PartialConflict -> {
                            targetSession.onUpdateConflict(
                                result = result,
                                prepared = prepared,
                                fallbackFormat = latestDefaultOutputFormat,
                            )
                            persistRecoverySnapshot(
                                targetSession = targetSession,
                                snapshotSeq = targetSession.editSeq,
                                snapshotBaseRev = result.style.revision,
                                snapshotPendingOp = null,
                                snapshotJson = encodeSourceRecoveryPayloadJson(targetSession.exportRecoveryPayload()),
                            )
                            return@withLock null
                        }
                        is DistillStyleUpdateResult.NotFound -> {
                            targetSession.saveState = SourceSaveState.FAILED
                            persistRecoverySnapshot(
                                targetSession = targetSession,
                                snapshotSeq = targetSession.editSeq,
                                snapshotBaseRev = targetSession.syncedRevision,
                                snapshotPendingOp = prepared.request.operationId,
                                snapshotJson = encodeSourceRecoveryPayloadJson(targetSession.exportRecoveryPayload()),
                            )
                            return@withLock null
                        }
                    }
                } catch (cancel: CancellationException) {
                    withContext(NonCancellable) {
                        persistRecoverySnapshot(
                            targetSession = targetSession,
                            snapshotSeq = targetSession.editSeq,
                            snapshotBaseRev = targetSession.syncedRevision,
                            snapshotPendingOp = prepared.request.operationId,
                            snapshotJson = encodeSourceRecoveryPayloadJson(targetSession.exportRecoveryPayload()),
                        )
                    }
                    throw cancel
                } catch (_: Exception) {
                    targetSession.saveState = SourceSaveState.FAILED
                    persistRecoverySnapshot(
                        targetSession = targetSession,
                        snapshotSeq = targetSession.editSeq,
                        snapshotBaseRev = targetSession.syncedRevision,
                        snapshotPendingOp = prepared.request.operationId,
                        snapshotJson = encodeSourceRecoveryPayloadJson(targetSession.exportRecoveryPayload()),
                    )
                    return@withLock null
                }
            }
            targetSession.confirmedDetailIfClean(resolvedTemplateProvider())
        }
    }

    suspend fun flushForAction(): DistillStyleDetail? {
        val confirmed = flushSession(
            targetSession = session,
            resolvedTemplateProvider = { latestSelectedRawTemplate },
            forceOverwriteFields = emptySet(),
        ) ?: return null
        if (confirmed.id != draftId) return null
        if (session.conflictedFields.isNotEmpty() || session.saveState == SourceSaveState.FAILED) return null
        if (session.hasPendingDiff(latestSelectedRawTemplate)) return null
        if (confirmed.source?.content.orEmpty() != session.sourceField.text) return null
        return confirmed
    }

    fun launchPendingSnapshotFlush() {
        val capturedSession = session
        if ((capturedSession.dirty || capturedSession.conflictedFields.isNotEmpty()) &&
            capturedSession.hasPersistableInput()
        ) {
            val capturedTemplate = latestSelectedRawTemplate
            val snapshotSeq = capturedSession.editSeq
            val snapshotRev = capturedSession.syncedRevision
            val snapshotOp = capturedSession.pendingUpdateOperationId ?: capturedSession.pendingCreateOperationId
            val snapshotJson = encodeSourceRecoveryPayloadJson(capturedSession.exportRecoveryPayload())
            services.flushScope.launch {
                withContext(NonCancellable) {
                    persistRecoverySnapshot(capturedSession, snapshotSeq, snapshotRev, snapshotOp, snapshotJson)
                    flushSession(
                        targetSession = capturedSession,
                        resolvedTemplateProvider = { capturedTemplate },
                        forceOverwriteFields = emptySet(),
                    )
                }
            }
        }
    }

    fun onLifecyclePause() {
        bookController.flushAllPendingOnLeave()
        launchPendingSnapshotFlush()
    }

    suspend fun flushForRegisteredLeave() {
        bookController.flushAllPendingNow()
        val capturedSession = session
        if ((capturedSession.dirty || capturedSession.conflictedFields.isNotEmpty()) &&
            capturedSession.hasPersistableInput()
        ) {
            val capturedTemplate = latestSelectedRawTemplate
            val snapshotSeq = capturedSession.editSeq
            val snapshotRev = capturedSession.syncedRevision
            val snapshotOp = capturedSession.pendingUpdateOperationId ?: capturedSession.pendingCreateOperationId
            val snapshotJson = encodeSourceRecoveryPayloadJson(capturedSession.exportRecoveryPayload())
            withContext(NonCancellable) {
                persistRecoverySnapshot(capturedSession, snapshotSeq, snapshotRev, snapshotOp, snapshotJson)
                flushSession(
                    targetSession = capturedSession,
                    resolvedTemplateProvider = { capturedTemplate },
                    forceOverwriteFields = emptySet(),
                )
            }
        }
    }

    fun onDisposeCleanup() {
        bookController.cancelImport()
        bookController.flushAllPendingOnLeave()
        launchPendingSnapshotFlush()
    }

    suspend fun ensureStyleReadyForMaterial(suggestedName: String): Pair<String, Boolean>? {
        val wasNameBlank = session.name.isBlank() || session.name == bookAutoName
        if (wasNameBlank) {
            session.name = suggestedName.substringBeforeLast('.').ifBlank { suggestedName }
            bookAutoName = session.name
            session.markDirty()
        }
        val existingId = session.styleId ?: latestUi?.observedStyleId
        if (existingId != null) {
            return existingId to wasNameBlank
        }
        val created = flushSession(
            targetSession = session,
            resolvedTemplateProvider = { latestSelectedRawTemplate },
            forceOverwriteFields = emptySet(),
        )
        val readyId = created?.id ?: session.styleId
        return if (readyId != null) readyId to wasNameBlank else null
    }

    fun onMaterialImportedOrPasted(imported: DistillMaterial, autoNamed: Boolean) {
        bookTabSelected = true
        lastActivatedMaterialId = imported.id
        if (autoNamed && session.name == bookAutoName && imported.title.isNotBlank()) {
            session.name = imported.title
            bookAutoName = null
            session.markDirty()
        }
    }

    fun onBookPicked(uri: Uri) {
        bookTabSelected = true
        bookController.startImport(
            uri = uri,
            append = false,
            ensureStyleReady = ::ensureStyleReadyForMaterial,
            onImportSucceeded = ::onMaterialImportedOrPasted,
        )
    }

    fun onMultiBooksPicked(uris: List<Uri>) {
        bookTabSelected = true
        bookController.startMultiImport(
            uris = uris,
            append = bookController.materials.isNotEmpty(),
            ensureStyleReady = ::ensureStyleReadyForMaterial,
            onImportSucceeded = ::onMaterialImportedOrPasted,
        )
    }

    fun onPdfOriginalPicked(uri: Uri?) {
        val cb = pendingPdfOriginalCallback
        pendingPdfOriginalCallback = null
        if (uri != null) cb?.invoke(uri)
    }

    fun onMarkdownDocumentCreated(uri: Uri?) {
        val pending = pendingMarkdownSave
        pendingMarkdownSave = null
        if (pending == null) return
        if (uri == null) {
            pending.onResult(false)
            return
        }
        services.flushScope.launch(Dispatchers.IO) {
            withContext(NonCancellable) {
                val ok = runCatching {
                    val out = context.contentResolver.openOutputStream(uri, "wt")
                        ?: return@runCatching false
                    val counter = CountingOutputStream(out)
                    counter.use { stream ->
                        markdownService.writeTo(pending.plan, stream)
                        stream.flush()
                    }
                    if (counter.bytesWritten <= 0L) return@runCatching false
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                        afd.length < 0 || afd.length == counter.bytesWritten
                    } ?: true
                }.getOrDefault(false)
                withContext(Dispatchers.Main) {
                    pending.onResult(ok)
                    if (ok) {
                        latestCallbacks.onShowMessage(
                            context.getString(R.string.distill_mat_export_saved_toast, pending.plan.fileName),
                            false,
                            null,
                            null,
                        )
                    } else {
                        latestCallbacks.onShowMessage(
                            context.getString(R.string.distill_mat_export_failed_toast),
                            true,
                            null,
                            null,
                        )
                    }
                }
            }
        }
    }

    fun launchSaveMarkdownDocument(
        plan: DistillMarkdownPlan,
        onResult: (Boolean) -> Unit,
    ) {
        pendingMarkdownSave = PendingMarkdownSave(plan, onResult)
        runCatching {
            launchMarkdownCreate(plan.fileName)
        }.onFailure {
            pendingMarkdownSave = null
            onResult(false)
            latestCallbacks.onShowMessage(
                context.getString(R.string.distill_mat_export_failed_toast),
                true,
                null,
                null,
            )
        }
    }

    fun launchShareMarkdownDocument(
        plan: DistillMarkdownPlan,
        onResult: (Boolean) -> Unit,
    ) {
        services.flushScope.launch(Dispatchers.IO) {
            withContext(NonCancellable) {
                val sharedUri = runCatching {
                    val file = markdownService.exportToShareFile(plan)
                    if (!file.isFile || file.length() <= 0L) return@runCatching null
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                }.getOrNull()
                withContext(Dispatchers.Main) {
                    if (sharedUri == null) {
                        onResult(false)
                        latestCallbacks.onShowMessage(
                            context.getString(R.string.distill_mat_share_failed_toast),
                            true,
                            null,
                            null,
                        )
                    } else {
                        val started = runCatching {
                            val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                type = plan.mimeType
                                putExtra(Intent.EXTRA_STREAM, sharedUri)
                                putExtra(Intent.EXTRA_SUBJECT, plan.fileName)
                                clipData = ClipData.newRawUri(plan.fileName, sharedUri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            val chooser = Intent.createChooser(sendIntent, plan.fileName).apply {
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(chooser)
                            true
                        }.getOrDefault(false)
                        onResult(started)
                        if (!started) {
                            latestCallbacks.onShowMessage(
                                context.getString(R.string.distill_mat_share_failed_toast),
                                true,
                                null,
                                null,
                            )
                        }
                    }
                }
            }
        }
    }

    suspend fun buildConfirmedStartContext(
        opId: String,
        forceNonStream: Boolean,
        selectionWorkId: String?,
        overrideMaterials: List<DistillMaterial>? = null,
        forAiSelection: Boolean = false,
        allowPartialBookIssues: Boolean = false,
    ): DistillAiSelectionStartContext? {
        val ui = latestUi ?: return null
        val onShowMessage = latestCallbacks.onShowMessage
        val confirmedMaterials = if (overrideMaterials != null) {
            overrideMaterials
        } else if (bookController.activeMaterials.isNotEmpty()) {
            val flushed = bookController.flushAllActiveMaterials()
            if (flushed == null) {
                startConflictMessage = context.getString(R.string.distill_mat_conflict_start_blocked)
                return null
            }
            if (!allowPartialBookIssues && flushed.any { !it.textAvailable }) {
                onShowMessage(context.getString(R.string.distill_book_text_unavailable), true, null, null)
                return null
            }
            if (!forAiSelection && !allowPartialBookIssues && selectionWorkId == null && flushed.any { it.rangesNeedReview }) {
                onShowMessage(context.getString(R.string.distill_mat_sample_range_needs_check), true, null, null)
                return null
            }
            flushed
        } else {
            emptyList()
        }

        val persisted = flushForAction()
        if (persisted == null) {
            val message = if (session.conflictedFields.isNotEmpty()) conflictToast else saveFailedToast
            onShowMessage(message, true, null, null)
            return null
        }

        val persistedSource = persisted.source
        if (confirmedMaterials.isEmpty()) {
            if (persistedSource == null ||
                persistedSource.content.isBlank() ||
                persistedSource.content != session.sourceField.text
            ) {
                onShowMessage(saveFailedToast, true, null, null)
                return null
            }
        }
        val confirmedSelection = if (confirmedMaterials.isEmpty() && session.scopeMode == DistillExtractScopeMode.SELECTION) {
            val candidateSel = session.pinnedSelection?.takeUnless { it.isEmpty }
                ?.takeIf { it.sourceId == persistedSource!!.id && it.sourceVersion == persistedSource.version }
                ?: persisted.selection?.takeUnless { it.isEmpty }
                    ?.takeIf { it.sourceId == persistedSource!!.id && it.sourceVersion == persistedSource.version }
            if (candidateSel == null) {
                onShowMessage(saveFailedToast, true, null, null)
                return null
            }
            candidateSel
        } else {
            null
        }

        val persistedTemplateBase = if (!session.explicitTemplateChanged &&
            persisted.templateSnapshot != null &&
            persisted.templateSnapshot.id == session.templateId
        ) {
            persisted.templateSnapshot
        } else {
            val raw = latestSelectedRawTemplate
            val validIds = persisted.blocks.mapTo(HashSet(persisted.blocks.size)) { it.id }
            if (session.templateBlockIdMap.isNotEmpty()) {
                raw.copy(
                    blocks = raw.blocks.map { tb ->
                        val mapped = session.templateBlockIdMap[tb.id]
                        if (mapped != null && mapped in validIds) tb.copy(id = mapped) else tb
                    },
                )
            } else {
                raw
            }
        }
        val confirmedBoundTemplate = DistillPrompt.bindTemplateToStyle(
            template = persistedTemplateBase,
            styleBlocks = persisted.blocks,
        )
        val confirmedSelectedBlockIds = if (session.targetMode == DistillExtractTargetMode.PARTIAL) {
            val ids = confirmedBoundTemplate.blocks
                .filter { it.id in session.selectedBlockIds }
                .map { it.id }
            if (ids.isEmpty()) {
                onShowMessage(
                    context.getString(R.string.distill_job_error_no_target_blocks),
                    true,
                    null,
                    null,
                )
                return null
            }
            ids
        } else {
            null
        }
        val confirmedTargetBlocks = if (confirmedSelectedBlockIds != null) {
            val idSet = confirmedSelectedBlockIds.toSet()
            confirmedBoundTemplate.blocks.filter { it.id in idSet }
        } else {
            confirmedBoundTemplate.blocks
        }
        val wireMaterialMode = when {
            confirmedMaterials.size >= 2 && bookController.multiMaterialMode == DistillMultiMaterialMode.ASSIGNED -> "assigned"
            else -> "combined"
        }
        if (wireMaterialMode == "assigned") {
            val covered = confirmedMaterials.flatMapTo(HashSet()) { it.blockIds }
            if (confirmedTargetBlocks.none { it.id in covered }) {
                onShowMessage(context.getString(R.string.distill_mat_assigned_empty_hint), true, null, null)
                return null
            }
        }
        if (confirmedMaterials.isNotEmpty() && selectionWorkId == null && !allowPartialBookIssues) {
            if (confirmedMaterials.any { !it.textAvailable }) {
                onShowMessage(context.getString(R.string.distill_book_text_unavailable), true, null, null)
                return null
            }
            if (!forAiSelection && confirmedMaterials.any { it.rangesNeedReview }) {
                onShowMessage(context.getString(R.string.distill_mat_sample_range_needs_check), true, null, null)
                return null
            }
            val participatingConfirmed = if (wireMaterialMode == "assigned") {
                confirmedMaterials.filter { mat ->
                    isMaterialAssignedToTargetBlocks(mat.blockIds, confirmedTargetBlocks)
                }
            } else {
                confirmedMaterials
            }
            if (forAiSelection) {
                val allowedChars = participatingConfirmed.sumOf { mat ->
                    allowedRangesForMaterial(mat, bookController.selectedSetFor(mat)).sumOf { it.length }
                }
                if (allowedChars <= 0) {
                    onShowMessage(context.getString(R.string.distill_book_no_chapters_selected_hint), true, null, null)
                    return null
                }
            } else {
                val allActiveTaskSampling = isTaskSamplingActive(
                    bookController.activeMaterials.ifEmpty { confirmedMaterials },
                )
                val totalChars = participatingConfirmed.sumOf { mat ->
                    effectiveRangesForMaterial(
                        mat,
                        bookController.selectedSetFor(mat),
                        taskSamplingActive = allActiveTaskSampling,
                    ).sumOf { it.length }
                }
                if (totalChars <= 0) {
                    val hintRes = if (allActiveTaskSampling) {
                        R.string.distill_mat_sample_empty_start_hint
                    } else {
                        R.string.distill_book_no_chapters_selected_hint
                    }
                    onShowMessage(context.getString(hintRes), true, null, null)
                    return null
                }
            }
        }

        val confirmedBlockIdsSet = confirmedBoundTemplate.blocks.mapTo(HashSet()) { it.id }
        val confirmedBlockOverrides = session.blockRunOverrides.filterKeys { it in confirmedBlockIdsSet }
        val effectiveModelOverride = if (forceNonStream) {
            (session.modelConfig
                ?: (ui.modelResolution as? DistillModelResolution.Ready)?.target?.selectionSnapshot
                ?: DistillModelSelection()).copy(streamOverride = false)
        } else {
            session.modelConfig
        }

        val materialRefs = confirmedMaterials.map { DistillMaterialRef(it.id, it.revision) }
        val startParams = if (confirmedMaterials.isNotEmpty()) {
            val firstMat = confirmedMaterials.first()
            DistillStartJobParams(
                operationId = opId,
                styleId = persisted.id,
                scopeMode = DistillExtractScopeMode.FULL,
                selectionOverride = null,
                targetMode = session.targetMode,
                selectedBlockIds = confirmedSelectedBlockIds,
                templateIdOverride = persistedTemplateBase.id,
                templateOverride = confirmedBoundTemplate,
                outputFormatOverride = session.outputFormat,
                blockOverrides = confirmedBlockOverrides,
                supplementOverride = session.supplementText,
                modelOverride = effectiveModelOverride,
                defaultConfig = latestInput.state.config,
                baseRevision = persisted.revision,
                sourceId = firstMat.id,
                sourceVersion = firstMat.revision,
                sourceText = null,
                batchOptions = bookController.effectiveBatchOptions().copy(consolidate = ui.consolidate),
                materials = materialRefs,
                materialMode = wireMaterialMode,
                selectionWorkId = selectionWorkId,
            )
        } else {
            DistillStartJobParams(
                operationId = opId,
                styleId = persisted.id,
                scopeMode = session.scopeMode,
                selectionOverride = confirmedSelection,
                targetMode = session.targetMode,
                selectedBlockIds = confirmedSelectedBlockIds,
                templateIdOverride = persistedTemplateBase.id,
                templateOverride = confirmedBoundTemplate,
                outputFormatOverride = session.outputFormat,
                blockOverrides = confirmedBlockOverrides,
                supplementOverride = session.supplementText,
                modelOverride = effectiveModelOverride,
                defaultConfig = latestInput.state.config,
                baseRevision = persisted.revision,
                sourceId = persistedSource!!.id,
                sourceVersion = persistedSource.version,
                sourceText = persistedSource.content,
                batchOptions = DistillBatchOptions(consolidate = ui.consolidate),
            )
        }

        val hostMode = if (confirmedMaterials.size >= 2) {
            bookController.multiMaterialMode.wireValue
        } else {
            "combined"
        }
        return DistillAiSelectionStartContext(
            styleId = persisted.id,
            styleRevision = persisted.revision,
            materials = confirmedMaterials,
            materialRefs = materialRefs,
            materialMode = hostMode,
            targetBlocks = confirmedTargetBlocks,
            startJobParams = startParams,
        )
    }

    /** The range on screen says "sample" while the committed range is still something else: never send that. */
    private fun rejectUnconfirmedSampling(ui: SourcePaneSnapshot): Boolean {
        if (!bookController.hasUnconfirmedSampling(ui.activeMaterials)) return false
        latestCallbacks.onShowMessage(context.getString(R.string.distill_mat_sample_unconfirmed_hint), true, null, null)
        onScrollToTopRequested()
        return true
    }

    fun startNewExtraction(forceNonStream: Boolean = false, selectionWorkId: String? = null) {
        val ui = latestUi ?: return
        if (jobActionBusy || ui.isJobActive) return
        if (selectionWorkId == null && (!ui.hasValidSource || !ui.hasValidScope || !ui.hasValidTargetBlocks || !ui.hasValidBatchOptions || !ui.hasValidAssignedBlocks || ui.blockedByRangeReview || !ui.modelReady)) return
        if (selectionWorkId == null && rejectUnconfirmedSampling(ui)) return
        val opId = if (forceNonStream || selectionWorkId != null) {
            Uuid.random().toString()
        } else {
            session.pendingStartOperationId ?: Uuid.random().toString().also {
                session.pendingStartOperationId = it
            }
        }
        jobActionBusy = true
        startConflictMessage = null
        scope.launch {
            try {
                val startCtx = buildConfirmedStartContext(
                    opId = opId,
                    forceNonStream = forceNonStream,
                    selectionWorkId = selectionWorkId,
                ) ?: return@launch

                when (val result = services.jobService.start(startCtx.startJobParams)) {
                    is DistillJobStartResult.Accepted -> {
                        trackJob(result.job.id)
                        dismissedJobKey = null
                        session.pendingStartOperationId = null
                        onScrollToTopRequested()
                    }
                    is DistillJobStartResult.Rejected -> {
                        session.pendingStartOperationId = null
                        if (result.errorCode == DistillErrorCodes.SOURCE_MISMATCH ||
                            result.errorCode == DistillErrorCodes.STYLE_REVISION_CONFLICT
                        ) {
                            startConflictMessage = context.getString(R.string.distill_mat_conflict_start_blocked)
                            bookController.refreshMaterials(startCtx.styleId)
                        } else {
                            latestCallbacks.onShowMessage(
                                context.getString(distillJobErrorLabelRes(result.errorCode)),
                                true,
                                null,
                                null,
                            )
                        }
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                latestCallbacks.onShowMessage(startFailedToast, true, null, null)
            } finally {
                jobActionBusy = false
            }
        }
    }

    fun startSeparateExtraction(
        retryOnlyFailed: DistillSeparateRunSummary? = null,
        selectionWorkId: String? = null,
    ) {
        if (jobActionBusy) return
        val targetMaterials = if (retryOnlyFailed != null) {
            val failedIds = retryOnlyFailed.failedItems.mapTo(HashSet()) { it.materialId }
            bookController.activeMaterials.filter { it.id in failedIds }
        } else {
            bookController.activeMaterials
        }
        if (targetMaterials.isEmpty()) return
        val ui = latestUi
        if (retryOnlyFailed == null && selectionWorkId == null && ui != null && rejectUnconfirmedSampling(ui)) return

        val opId = if (retryOnlyFailed != null) {
            Uuid.random().toString()
        } else {
            pendingSeparateOperationId ?: Uuid.random().toString().also { pendingSeparateOperationId = it }
        }
        val effectiveWorkId = selectionWorkId ?: retryOnlyFailed?.selectionWorkId
        jobActionBusy = true
        startConflictMessage = null
        scope.launch {
            try {
                val flushedAll = bookController.flushAllActiveMaterials()
                if (flushedAll == null) {
                    startConflictMessage = context.getString(R.string.distill_mat_conflict_start_blocked)
                    return@launch
                }
                val wantedIds = targetMaterials.mapTo(HashSet()) { it.id }
                val confirmedTargets = flushedAll.filter { it.id in wantedIds }
                if (confirmedTargets.isEmpty()) return@launch

                val startCtx = buildConfirmedStartContext(
                    opId = opId,
                    forceNonStream = false,
                    selectionWorkId = effectiveWorkId,
                    overrideMaterials = confirmedTargets,
                    allowPartialBookIssues = true,
                ) ?: return@launch

                val results = services.jobService.startSeparate(startCtx.startJobParams)
                val newItemsByMaterialId = LinkedHashMap<String, DistillSeparateRunItem>()
                var anyRevisionConflict = false
                confirmedTargets.forEachIndexed { idx, mat ->
                    val res = results.getOrNull(idx)
                    val item = when (res) {
                        is DistillJobStartResult.Accepted -> DistillSeparateRunItem(
                            materialId = mat.id,
                            materialRevision = mat.revision,
                            title = mat.title.ifBlank { mat.fileName },
                            createdStyleId = res.job.styleId,
                            jobId = res.job.id,
                        )
                        is DistillJobStartResult.Rejected -> {
                            if (res.errorCode == DistillErrorCodes.SOURCE_MISMATCH ||
                                res.errorCode == DistillErrorCodes.STYLE_REVISION_CONFLICT
                            ) {
                                anyRevisionConflict = true
                            }
                            DistillSeparateRunItem(
                                materialId = mat.id,
                                materialRevision = mat.revision,
                                title = mat.title.ifBlank { mat.fileName },
                                errorCode = res.errorCode,
                            )
                        }
                        null -> DistillSeparateRunItem(
                            materialId = mat.id,
                            materialRevision = mat.revision,
                            title = mat.title.ifBlank { mat.fileName },
                            errorCode = DistillErrorCodes.UNKNOWN_ERROR,
                        )
                    }
                    newItemsByMaterialId[mat.id] = item
                }

                if (anyRevisionConflict) {
                    startConflictMessage = context.getString(R.string.distill_mat_conflict_start_blocked)
                    bookController.refreshMaterials(startCtx.styleId)
                }

                val mergedItems = if (retryOnlyFailed != null) {
                    retryOnlyFailed.items.map { old -> newItemsByMaterialId[old.materialId] ?: old }
                } else {
                    confirmedTargets.mapNotNull { newItemsByMaterialId[it.id] }
                }
                separateRunSummary = DistillSeparateRunSummary(
                    parentOperationId = retryOnlyFailed?.parentOperationId ?: opId,
                    selectionWorkId = effectiveWorkId,
                    items = mergedItems,
                )
                pendingSeparateOperationId = null
                onScrollToTopRequested()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                latestCallbacks.onShowMessage(startFailedToast, true, null, null)
            } finally {
                jobActionBusy = false
            }
        }
    }

    fun launchRetryPriorJob(
        priorJob: DistillJob,
        forceNonStream: Boolean,
        resendUnconfirmed: Boolean = false,
        useFinishedBatches: Boolean = false,
    ) {
        val ui = latestUi ?: return
        if (jobActionBusy || ui.isJobActive) return
        val edited = session.retryEditedFields
        val retrySig = "${priorJob.id}:${priorJob.attempt}:$forceNonStream:$resendUnconfirmed:$useFinishedBatches:${session.editSeq}"
        val opId = if (session.pendingRetryOpSignature == retrySig && session.pendingRetryOperationId != null) {
            session.pendingRetryOperationId!!
        } else {
            Uuid.random().toString().also {
                session.pendingRetryOperationId = it
                session.pendingRetryOpSignature = retrySig
            }
        }

        val streamOverride: Boolean? = when {
            forceNonStream -> false
            SourceRetryEditField.STREAM in edited -> session.modelConfig?.streamOverride
            else -> null
        }
        val modelOverride: DistillModelSelection? = if (SourceRetryEditField.MODEL in edited) {
            session.modelConfig?.takeIf { !it.modelId.isNullOrBlank() }
                ?: (ui.modelResolution as? DistillModelResolution.Ready)?.target?.selectionSnapshot
        } else {
            null
        }
        val selectionOverride: DistillTextSelection? = if (
            !useFinishedBatches &&
            SourceRetryEditField.SELECTION in edited &&
            session.scopeMode == DistillExtractScopeMode.SELECTION
        ) {
            val rawSel = session.pinnedSelection?.takeUnless { it.isEmpty }
            val syncedSource = session.syncedDetail?.source
            if (rawSel != null &&
                syncedSource != null &&
                syncedSource.id == priorJob.sourceId &&
                syncedSource.version == priorJob.sourceVersion &&
                syncedSource.content == session.sourceField.text
            ) {
                rawSel.copy(sourceId = syncedSource.id, sourceVersion = syncedSource.version)
            } else {
                rawSel
            }
        } else {
            null
        }
        val selectedBlockIdsOverride: List<String>? = if (
            !useFinishedBatches &&
            SourceRetryEditField.TARGET_BLOCKS in edited &&
            session.targetMode == DistillExtractTargetMode.PARTIAL
        ) {
            ui.effectiveSelectedBlockIds?.takeIf { it.isNotEmpty() }
        } else {
            null
        }
        val supplementOverride: String? = if (!useFinishedBatches && SourceRetryEditField.SUPPLEMENT in edited) {
            session.supplementText
        } else {
            null
        }

        jobActionBusy = true
        scope.launch {
            try {
                val result = services.jobService.retry(
                    DistillRetryJobParams(
                        operationId = opId,
                        jobId = priorJob.id,
                        streamOverride = streamOverride,
                        modelOverride = modelOverride,
                        selectionOverride = selectionOverride,
                        selectedBlockIds = selectedBlockIdsOverride,
                        supplementOverride = supplementOverride,
                        resendUnconfirmed = resendUnconfirmed,
                        useFinishedBatches = useFinishedBatches,
                    ),
                )
                when (result) {
                    is DistillJobStartResult.Accepted -> {
                        trackJob(result.job.id)
                        dismissedJobKey = null
                        session.pendingRetryOperationId = null
                        session.pendingRetryOpSignature = null
                        onScrollToTopRequested()
                    }
                    is DistillJobStartResult.Rejected -> {
                        session.pendingRetryOperationId = null
                        session.pendingRetryOpSignature = null
                        if (result.errorCode == DistillErrorCodes.BATCH_UNCONFIRMED) {
                            closeAllOverlays()
                            unconfirmedBatchPrompt = UnconfirmedBatchPrompt(
                                job = priorJob,
                                forceNonStream = forceNonStream,
                            )
                        } else {
                            latestCallbacks.onShowMessage(
                                context.getString(distillJobErrorLabelRes(result.errorCode)),
                                true,
                                null,
                                null,
                            )
                        }
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                latestCallbacks.onShowMessage(startFailedToast, true, null, null)
            } finally {
                jobActionBusy = false
            }
        }
    }

    fun retryPriorJob(priorJob: DistillJob, forceNonStream: Boolean) {
        val ui = latestUi ?: return
        if (jobActionBusy || ui.isJobActive) return
        val currentActives = bookController.activeMaterials
        if (priorJob.status == DistillJobStatus.NEEDS_VERIFICATION ||
            priorJob.sources.size > 1 ||
            currentActives.size > 1
        ) {
            launchRetryPriorJob(priorJob, forceNonStream)
            return
        }
        val currentActiveBook = currentActives.singleOrNull()
        if (currentActiveBook != null) {
            jobActionBusy = true
            scope.launch {
                val confirmedBook = try {
                    bookController.flushSelection(currentActiveBook.id)
                } catch (cancel: CancellationException) {
                    jobActionBusy = false
                    throw cancel
                } catch (_: Exception) {
                    jobActionBusy = false
                    latestCallbacks.onShowMessage(startFailedToast, true, null, null)
                    return@launch
                }
                jobActionBusy = false
                if (confirmedBook == null) return@launch
                val sourceChanged = confirmedBook.id != priorJob.sourceId ||
                    confirmedBook.revision != priorJob.sourceVersion
                if (sourceChanged) {
                    val effectiveChars = effectiveRangesForMaterial(
                        confirmedBook,
                        bookController.selectedSetFor(confirmedBook),
                        taskSamplingActive = confirmedBook.sampling.mode != DistillSampling.MODE_FULL,
                    ).sumOf { it.length }
                    when {
                        !confirmedBook.textAvailable -> latestCallbacks.onShowMessage(
                            context.getString(R.string.distill_book_text_unavailable),
                            true,
                            null,
                            null,
                        )
                        confirmedBook.rangesNeedReview -> latestCallbacks.onShowMessage(
                            context.getString(R.string.distill_mat_sample_range_needs_check),
                            true,
                            null,
                            null,
                        )
                        effectiveChars <= 0 -> latestCallbacks.onShowMessage(
                            context.getString(
                                if (confirmedBook.sampling.mode != DistillSampling.MODE_FULL) R.string.distill_mat_sample_empty_start_hint
                                else R.string.distill_book_no_chapters_selected_hint,
                            ),
                            true,
                            null,
                            null,
                        )
                        !bookController.hasValidBatchOptions() -> latestCallbacks.onShowMessage(
                            context.getString(R.string.distill_batch_manual_require_one),
                            true,
                            null,
                            null,
                        )
                        else -> {
                            if (priorJob.batches.isNotEmpty() &&
                                confirmedBook.id == priorJob.sourceId &&
                                priorJob.batches.any { it.level == 0 && it.status == DistillBatchStatus.DONE }
                            ) {
                                latestCallbacks.onShowMessage(
                                    context.getString(R.string.distill_batch_reuse_hint),
                                    false,
                                    null,
                                    null,
                                )
                            }
                            startNewExtraction(forceNonStream = forceNonStream)
                        }
                    }
                } else {
                    launchRetryPriorJob(priorJob, forceNonStream)
                }
            }
            return
        }
        if (bookController.materials.any { it.id == priorJob.sourceId } && ui.hasValidSource) {
            startNewExtraction(forceNonStream = forceNonStream)
            return
        }
        launchRetryPriorJob(priorJob, forceNonStream)
    }

    fun stopJob(jobId: String) {
        if (jobActionBusy) return
        jobActionBusy = true
        scope.launch {
            try {
                services.jobService.stop(jobId)
            } finally {
                jobActionBusy = false
            }
        }
    }

    fun pauseJob(snapshotJob: DistillJob) {
        if (jobActionBusy) return
        jobActionBusy = true
        scope.launch {
            try {
                val control = services.jobService.pause(snapshotJob.id)
                if (control is DistillJobControlResult.Updated) {
                    val pauseNoteRes = if (snapshotJob.batches.isNotEmpty()) {
                        R.string.distill_batch_pause_note
                    } else {
                        R.string.distill_job_pause_single_batch_note
                    }
                    latestCallbacks.onShowMessage(
                        context.getString(pauseNoteRes),
                        false,
                        null,
                        null,
                    )
                }
            } finally {
                jobActionBusy = false
            }
        }
    }

    fun saveDraftAsIndependentCopy(resolveConflictAfterCopy: Boolean) {
        val rawTemplate = latestSelectedRawTemplate
        val defaultOutputFormat = latestDefaultOutputFormat
        scope.launch {
            try {
                val baseName = session.name.trim().ifBlank { untitledLabel }
                val copyName = context.getString(R.string.distill_template_duplicate_name, baseName)
                val created = latestCallbacks.onCreateStyle(
                    session.buildCopyCreateRequest(
                        resolvedTemplate = rawTemplate,
                        copyName = copyName,
                    ),
                )
                if (created != null) {
                    if (resolveConflictAfterCopy && session.conflictedFields.isNotEmpty()) {
                        session.acceptLatestFromConflict(
                            fallbackFormat = defaultOutputFormat,
                            resolvedTemplate = rawTemplate,
                        )
                        clearRecoveryIfStillClean(session, session.editSeq)
                    }
                    latestCallbacks.onShowMessage(
                        context.getString(
                            R.string.distill_duplicated_toast,
                            created.name.ifBlank { untitledLabel },
                        ),
                        false,
                        null,
                        null,
                    )
                } else {
                    latestCallbacks.onShowMessage(saveFailedToast, true, null, null)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                latestCallbacks.onShowMessage(saveFailedToast, true, null, null)
            }
        }
    }

    fun pasteFromClipboard() {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clipText = clipboard?.primaryClip
            ?.takeIf { it.itemCount > 0 }
            ?.getItemAt(0)
            ?.coerceToText(context)
            ?.toString()
        if (!clipText.isNullOrEmpty()) {
            val cur = session.sourceField
            val start = cur.selection.min.coerceIn(0, cur.text.length)
            val end = cur.selection.max.coerceIn(start, cur.text.length)
            val replaced = buildString(cur.text.length - (end - start) + clipText.length) {
                append(cur.text, 0, start)
                append(clipText)
                append(cur.text, end, cur.text.length)
            }
            val nextCursor = start + clipText.length
            session.applySourceFieldChange(
                TextFieldValue(
                    text = replaced,
                    selection = TextRange(nextCursor),
                ),
            )
        }
    }

    fun addLegacyPasteAsMaterial() {
        val rawText = session.sourceField.text
        if (rawText.isBlank()) return
        val suggested = session.name.trim().ifBlank {
            context.getString(
                R.string.distill_mat_paste_default_name,
                bookController.materials.size + 1,
            )
        }
        bookController.pasteAsMaterial(
            title = suggested,
            text = rawText,
            ensureStyleReady = ::ensureStyleReadyForMaterial,
            onPasted = ::onMaterialImportedOrPasted,
        )
    }

    fun saveTemplateFromEditor(draft: DistillTemplate, base: DistillTemplate, forceOverwrite: Boolean) {
        if (templateSaving) return
        templateSaving = true
        scope.launch {
            try {
                val req = DistillTemplateSaveRequest(
                    template = draft,
                    baseRevision = base.revision,
                    baseTemplate = base,
                    forceOverwrite = forceOverwrite,
                )
                when (val result = latestCallbacks.onSaveTemplate(req)) {
                    is DistillTemplateSaveResult.Saved -> {
                        templateConflict = null
                        showTemplateEditor = false
                        session.templateId = result.template.id
                        session.explicitTemplateChanged = true
                        session.outputFormat = result.template.outputFormat
                        session.invalidatePendingCreatePlan()
                        session.markDirty()
                        latestCallbacks.onShowMessage(savedToast, false, null, null)
                    }
                    is DistillTemplateSaveResult.Conflict -> {
                        templateConflict = result
                    }
                    is DistillTemplateSaveResult.BuiltInReadOnly -> {
                        latestCallbacks.onShowMessage(saveFailedToast, true, null, null)
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                latestCallbacks.onShowMessage(saveFailedToast, true, null, null)
            } finally {
                templateSaving = false
            }
        }
    }

    fun duplicateTemplateFromEditor(duplicated: DistillTemplate) {
        if (templateSaving) return
        templateSaving = true
        scope.launch {
            try {
                when (val result = latestCallbacks.onSaveTemplate(DistillTemplateSaveRequest(template = duplicated, baseRevision = null))) {
                    is DistillTemplateSaveResult.Saved -> {
                        templateConflict = null
                        session.templateId = result.template.id
                        session.explicitTemplateChanged = true
                        session.outputFormat = result.template.outputFormat
                        session.invalidatePendingCreatePlan()
                        session.markDirty()
                        latestCallbacks.onShowMessage(savedToast, false, null, null)
                    }
                    is DistillTemplateSaveResult.Conflict -> {
                        templateConflict = result
                    }
                    is DistillTemplateSaveResult.BuiltInReadOnly -> {
                        latestCallbacks.onShowMessage(saveFailedToast, true, null, null)
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                latestCallbacks.onShowMessage(saveFailedToast, true, null, null)
            } finally {
                templateSaving = false
            }
        }
    }

    fun deleteTemplateFromEditor(toDelete: DistillTemplate) {
        if (templateSaving) return
        templateSaving = true
        scope.launch {
            try {
                if (latestCallbacks.onDeleteTemplate(toDelete.id)) {
                    showTemplateEditor = false
                    templateConflict = null
                    if (session.templateId == toDelete.id) {
                        session.templateId = DistillTemplate.BUILTIN_BRIEF_ID
                        session.explicitTemplateChanged = true
                        session.invalidatePendingCreatePlan()
                        session.markDirty()
                    }
                    latestCallbacks.onShowMessage(
                        context.getString(R.string.distill_deleted_toast, toDelete.name),
                        false,
                        undoLabel,
                    ) {
                        scope.launch { latestCallbacks.onRestoreDeletedTemplate(toDelete.id) }
                    }
                } else {
                    latestCallbacks.onShowMessage(saveFailedToast, true, null, null)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                latestCallbacks.onShowMessage(saveFailedToast, true, null, null)
            } finally {
                templateSaving = false
            }
        }
    }

    fun setDefaultTemplateFromEditor(id: String) {
        val baseConfig = templateEditorOpenConfig
        scope.launch {
            try {
                when (val res = latestCallbacks.onSetDefaultTemplate(baseConfig, id)) {
                    is DistillConfigUpdateResult.Applied -> {
                        templateEditorOpenConfig = res.config
                        latestCallbacks.onShowMessage(savedToast, false, null, null)
                    }
                    is DistillConfigUpdateResult.PartialConflict -> {
                        latestCallbacks.onShowMessage(conflictToast, true, null, null)
                    }
                    null -> {
                        latestCallbacks.onShowMessage(saveFailedToast, true, null, null)
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                latestCallbacks.onShowMessage(saveFailedToast, true, null, null)
            }
        }
    }

    fun saveSupplementAsTemplate(boundTemplate: DistillTemplate, newName: String) {
        showSaveAsTemplateDialog = false
        scope.launch {
            var candidate = boundTemplate.duplicateAsUserTemplate(newName = newName.trim())
                .withOutputFormat(session.outputFormat)
            if (session.supplementText.isNotBlank()) {
                val mergedGeneral = buildString {
                    append(candidate.generalPrompt)
                    if (isNotEmpty()) append("\n\n")
                    append(session.supplementText.trim())
                }
                candidate = candidate.withGeneralPrompt(mergedGeneral)
            }
            session.blockRunOverrides.forEach { (blockId, runOverride) ->
                runOverride.tierOverride?.let { tier ->
                    candidate = candidate.withBlockTier(blockId, tier, services.builtIns)
                }
                runOverride.promptOverride?.let { prompt ->
                    candidate = candidate.withBlockPrompt(blockId, prompt)
                }
                runOverride.formatOverride?.let { fmt ->
                    candidate = candidate.withBlockFormatOverride(blockId, fmt)
                }
            }
            when (val res = latestCallbacks.onSaveTemplate(DistillTemplateSaveRequest(template = candidate, baseRevision = null))) {
                is DistillTemplateSaveResult.Saved -> {
                    session.templateId = res.template.id
                    session.explicitTemplateChanged = true
                    session.supplementText = ""
                    session.blockRunOverrides = emptyMap()
                    session.invalidatePendingCreatePlan()
                    session.markDirty()
                    latestCallbacks.onShowMessage(savedToast, false, null, null)
                }
                else -> latestCallbacks.onShowMessage(saveFailedToast, true, null, null)
            }
        }
    }

    fun switchToManualStyle() {
        scope.launch {
            if (session.dirty && session.hasPersistableInput()) {
                flushSession(
                    targetSession = session,
                    resolvedTemplateProvider = { latestSelectedRawTemplate },
                    forceOverwriteFields = emptySet(),
                )
            }
            latestCallbacks.onSwitchToStyle()
        }
    }
}

private const val SOURCE_ROW_SUPPLEMENT = "supplement"
private const val SOURCE_ROW_PARTS = "parts"
private const val SOURCE_ROW_FORMAT = "format"
private const val SOURCE_ROW_NAME = "name"
private const val SOURCE_ROW_BATCHING = "batching"

internal data class SourceRequestEstimate(
    val totalRequests: Int,
    val reusedBatches: Int = 0,
)

internal class SourcePaneState internal constructor(
    internal val host: SourcePaneHost,
    internal val scrollState: ScrollState,
    initialUi: SourcePaneSnapshot,
) {
    internal var ui: SourcePaneSnapshot by mutableStateOf(initialUi)
    internal var requestEstimate: SourceRequestEstimate? by mutableStateOf(null)
    internal var hasActiveAiSelection: Boolean by mutableStateOf(false)

    val isJobActive: Boolean get() = ui.isJobActive
    val canStart: Boolean get() = ui.canStart
}

/**
 * Shared state holder for the Source workspace so callers (such as the 9-grid shell) can mount
 * [SourcePaneContent] inside a scrollable body and [SourcePaneBottomBar] inside a fixed bottom
 * bar slot without duplicating side effects or activity launchers.
 */
@Composable
internal fun rememberSourcePaneState(
    input: SourcePaneInput,
    services: SourcePaneServices,
    callbacks: SourcePaneCallbacks,
): SourcePaneState {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val markdownService: DistillMarkdownService = koinInject()
    val selectionService: DistillSelectionService = koinInject()

    val fallbackDraftId = remember(input.styleId) { input.styleId ?: Uuid.random().toString() }
    val draftId = input.state.draftId.ifBlank { fallbackDraftId }

    val session = remember(draftId) {
        SourceDraftRegistry.getOrCreate(
            draftId = draftId,
            persistedStyleId = input.styleId?.takeIf { it == draftId },
            defaultTemplateId = input.state.config.defaultTemplateId,
            defaultOutputFormat = input.state.config.defaultOutputFormat,
        )
    }

    val host = remember(
        draftId,
        services.builtIns,
        services.jobService,
        services.materialService,
        services.flushScope,
    ) {
        SourcePaneHost(
            draftId = draftId,
            context = context,
            scope = scope,
            services = services,
            markdownService = markdownService,
            session = session,
            initialInput = input,
            initialCallbacks = callbacks,
        )
    }

    val scrollState = rememberScrollState(initial = session.savedScrollOffset)
    var trackedJobId by remember(draftId, input.initialJobId) { mutableStateOf(input.initialJobId) }

    val ui = rememberSourcePaneSnapshot(
        host = host,
        input = input,
        trackedJobId = trackedJobId,
        consolidate = session.consolidate,
    )

    val selectionWorksFlow = remember(selectionService, ui.observedStyleId) {
        val styleId = ui.observedStyleId
        if (styleId != null) selectionService.observeWorksForStyle(styleId) else flowOf(emptyList())
    }
    val selectionWorks by selectionWorksFlow.collectAsStateWithLifecycle(initialValue = emptyList())
    val hasActiveAiSelection = remember(selectionWorks) {
        selectionWorks.any {
            it.status.isActive ||
                it.status == DistillSelectionStatus.AWAITING_REVIEW ||
                it.status == DistillSelectionStatus.NEEDS_INPUT ||
                it.status == DistillSelectionStatus.NEEDS_VERIFICATION ||
                it.status == DistillSelectionStatus.READY
        }
    }

    host.syncLatest(
        input = input,
        callbacks = callbacks,
        ui = ui,
        onTrackJobId = { trackedJobId = it },
    )
    host.onScrollToTopRequested = {
        scope.launch {
            runCatching { scrollState.animateScrollTo(0) }
        }
    }

    val paneState = remember(host, scrollState) {
        SourcePaneState(
            host = host,
            scrollState = scrollState,
            initialUi = ui,
        )
    }
    paneState.ui = ui
    paneState.hasActiveAiSelection = hasActiveAiSelection

    SourcePaneLaunchers(host = host)
    SourcePaneEffects(
        host = host,
        ui = ui,
        scrollState = scrollState,
        onRequestEstimateUpdated = { paneState.requestEstimate = it },
    )

    return paneState
}

/**
 * Compatibility overload used by [DistillPage]: composes [rememberSourcePaneState],
 * [SourcePaneContent] (scrollable body), and [SourcePaneBottomBar] (fixed bottom bar).
 */
@Composable
internal fun SourcePaneContent(
    input: SourcePaneInput,
    services: SourcePaneServices,
    callbacks: SourcePaneCallbacks,
    modifier: Modifier = Modifier,
) {
    val paneState = rememberSourcePaneState(
        input = input,
        services = services,
        callbacks = callbacks,
    )
    Column(modifier = modifier.fillMaxSize()) {
        SourcePaneContent(
            state = paneState,
            modifier = Modifier.weight(1f),
        )
        SourcePaneBottomBar(state = paneState)
    }
}

/**
 * Scrollable Source workspace body WITHOUT bottom bar (mounts overlays once).
 */
@Composable
internal fun SourcePaneContent(
    state: SourcePaneState,
    modifier: Modifier = Modifier,
) {
    val host = state.host
    val ui = state.ui
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Column(
            modifier = modifier
                .fillMaxWidth()
                .verticalScroll(state.scrollState)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            SourcePaneBanners(host = host, ui = ui)
            SourceMaterialsBlock(
                host = host,
                ui = ui,
                hasActiveAiSelection = state.hasActiveAiSelection,
            )
            HorizontalDivider(
                thickness = 0.65.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
            )
            SourceTemplateBlock(
                host = host,
                ui = ui,
                onConsolidateChange = { host.session.consolidate = it },
            )
            HorizontalDivider(
                thickness = 0.65.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
            )
            SourceDisclosureRows(host = host, ui = ui)
            Box(
                modifier = Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 6.dp),
                contentAlignment = Alignment.CenterEnd,
            ) {
                TextButton(
                    onClick = host::switchToManualStyle,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                    modifier = Modifier.testTag("distill_source_switch_manual"),
                ) {
                    Text(
                        text = stringResource(R.string.distill_source_go_manual),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
    SourcePaneOverlays(host = host, ui = ui)
}

@Composable
private fun rememberSourcePaneSnapshot(
    host: SourcePaneHost,
    input: SourcePaneInput,
    trackedJobId: String?,
    consolidate: Boolean,
): SourcePaneSnapshot {
    val session = host.session
    val bookController = host.bookController
    val builtIns = host.services.builtIns
    val matchedStyleDetail = input.styleDetail?.takeIf { it.id == host.draftId }

    val allTemplates = remember(builtIns, input.state.templates) {
        builtIns.all + input.state.templates.filterNot {
            it.builtIn || DistillTemplate.isBuiltInId(it.id)
        }
    }

    val observedStyleId = session.styleId ?: input.styleId?.takeIf { it == host.draftId }
    val activeJobSnapshot = rememberObservedDistillJobSnapshot(
        jobService = host.services.jobService,
        styleId = observedStyleId,
        preferredJobId = trackedJobId ?: input.initialJobId,
    )?.takeIf { it.job.styleId == host.draftId }

    val selectedRawTemplate = remember(
        session.templateId,
        session.explicitTemplateChanged,
        allTemplates,
        matchedStyleDetail?.templateId,
        matchedStyleDetail?.templateSnapshot,
        builtIns,
    ) {
        val snapshot = matchedStyleDetail?.templateSnapshot
        if (!session.explicitTemplateChanged &&
            snapshot != null &&
            snapshot.id == session.templateId
        ) {
            snapshot
        } else {
            allTemplates.firstOrNull { it.id == session.templateId }
                ?: snapshot?.takeIf { it.id == session.templateId }
                ?: builtIns.brief
        }
    }

    val boundTemplate = remember(selectedRawTemplate, matchedStyleDetail?.blocks, session.templateBlockIdMap) {
        val styleBlocks = matchedStyleDetail?.blocks
        if (!styleBlocks.isNullOrEmpty()) {
            val validIds = styleBlocks.mapTo(HashSet(styleBlocks.size)) { it.id }
            val aligned = if (session.templateBlockIdMap.isNotEmpty()) {
                selectedRawTemplate.copy(
                    blocks = selectedRawTemplate.blocks.map { tb ->
                        val mappedId = session.templateBlockIdMap[tb.id]
                        if (mappedId != null && mappedId in validIds) tb.copy(id = mappedId) else tb
                    },
                )
            } else {
                selectedRawTemplate
            }
            DistillPrompt.bindTemplateToStyle(
                template = aligned,
                styleBlocks = styleBlocks,
            )
        } else {
            selectedRawTemplate
        }
    }

    val modelResolution = remember(input.settings, session.modelConfig, input.state.config.defaultModel) {
        DistillGeneration.resolveTarget(
            settings = input.settings,
            styleSelection = session.modelConfig,
            configDefaultSelection = input.state.config.defaultModel,
        )
    }

    val effectiveSelectedBlockIds = remember(session.targetMode, session.selectedBlockIds, boundTemplate.blocks) {
        if (session.targetMode == DistillExtractTargetMode.PARTIAL) {
            boundTemplate.blocks.filter { it.id in session.selectedBlockIds }.map { it.id }
        } else {
            null
        }
    }
    val effectiveTargetBlocks = remember(session.targetMode, effectiveSelectedBlockIds, boundTemplate.blocks) {
        if (session.targetMode == DistillExtractTargetMode.PARTIAL) {
            val idSet = effectiveSelectedBlockIds.orEmpty().toSet()
            boundTemplate.blocks.filter { it.id in idSet }
        } else {
            boundTemplate.blocks
        }
    }

    val activeMaterials = bookController.activeMaterials
    val activeMaterial = bookController.activeMaterial
    val usingBook = activeMaterials.isNotEmpty()
    val isSeparateMode = activeMaterials.size >= 2 &&
        bookController.multiMaterialMode == DistillMultiMaterialMode.SEPARATE
    val isAssignedMode = activeMaterials.size >= 2 &&
        bookController.multiMaterialMode == DistillMultiMaterialMode.ASSIGNED

    val allActiveMaterialsTextAvailable = remember(activeMaterials) {
        activeMaterials.all { it.textAvailable }
    }
    val anyActiveMaterialTextAvailable = remember(activeMaterials) {
        activeMaterials.any { it.textAvailable }
    }
    val anyActiveSamplingMode = remember(activeMaterials) {
        isTaskSamplingActive(activeMaterials)
    }
    val anyActiveRangesNeedReview = remember(activeMaterials) {
        activeMaterials.any { it.rangesNeedReview }
    }
    val allActiveRangesNeedReview = remember(activeMaterials) {
        activeMaterials.isNotEmpty() && activeMaterials.all { it.rangesNeedReview }
    }
    val participatingMaterials = remember(
        activeMaterials,
        isAssignedMode,
        effectiveTargetBlocks,
        bookController.selectionRevisionToken,
    ) {
        if (isAssignedMode) {
            activeMaterials.filter { mat ->
                isMaterialAssignedToTargetBlocks(
                    bookController.effectiveBlockIdsFor(mat),
                    effectiveTargetBlocks,
                )
            }
        } else {
            activeMaterials
        }
    }
    val activeMaterialEffectiveChars = remember(
        participatingMaterials,
        anyActiveSamplingMode,
        bookController.selectionRevisionToken,
    ) {
        participatingMaterials.sumOf { mat ->
            effectiveRangesForMaterial(
                mat,
                bookController.selectedSetFor(mat),
                taskSamplingActive = anyActiveSamplingMode,
            ).sumOf { it.length }
        }
    }
    val assignedCoveredBlockIds = remember(activeMaterials, bookController.selectionRevisionToken) {
        activeMaterials.flatMapTo(HashSet()) { bookController.effectiveBlockIdsFor(it) }
    }
    val hasValidAssignedBlocks = !isAssignedMode ||
        effectiveTargetBlocks.any { it.id in assignedCoveredBlockIds }

    val hasValidSource = if (usingBook) {
        val textOk = if (isSeparateMode) anyActiveMaterialTextAvailable else allActiveMaterialsTextAvailable
        textOk && activeMaterialEffectiveChars > 0
    } else {
        !host.bookTabSelected && session.sourceField.text.isNotBlank()
    }
    val blockedByRangeReview = usingBook && if (isSeparateMode) {
        allActiveRangesNeedReview
    } else {
        anyActiveRangesNeedReview
    }
    val hasValidScope = if (usingBook) {
        true
    } else {
        session.scopeMode == DistillExtractScopeMode.FULL ||
            (session.pinnedSelection != null && !session.pinnedSelection!!.isEmpty)
    }
    val hasValidTargetBlocks = session.targetMode == DistillExtractTargetMode.FULL ||
        !effectiveSelectedBlockIds.isNullOrEmpty()
    val hasValidBatchOptions = !usingBook || bookController.hasValidBatchOptions()
    val hasMaterialConflicts = bookController.hasUnresolvedMaterialConflicts()

    val isJobActive = activeJobSnapshot?.job?.status?.isActive == true
    val modelReady = modelResolution is DistillModelResolution.Ready
    val canStart = modelReady &&
        hasValidSource &&
        hasValidScope &&
        hasValidTargetBlocks &&
        hasValidBatchOptions &&
        hasValidAssignedBlocks &&
        !blockedByRangeReview &&
        !hasMaterialConflicts &&
        !isJobActive &&
        !host.jobActionBusy

    val baselineFormat = matchedStyleDetail?.outputFormat ?: selectedRawTemplate.outputFormat
    val writingStyleChangedOnExisting = matchedStyleDetail != null &&
        matchedStyleDetail.blocks.any { it.content.isNotBlank() } &&
        session.outputFormat.requiresReExtractionComparedTo(baselineFormat)

    return SourcePaneSnapshot(
        input = input,
        allTemplates = allTemplates,
        matchedStyleDetail = matchedStyleDetail,
        observedStyleId = observedStyleId,
        activeJobSnapshot = activeJobSnapshot,
        selectedRawTemplate = selectedRawTemplate,
        boundTemplate = boundTemplate,
        modelResolution = modelResolution,
        effectiveSelectedBlockIds = effectiveSelectedBlockIds,
        effectiveTargetBlocks = effectiveTargetBlocks,
        activeMaterials = activeMaterials,
        activeMaterial = activeMaterial,
        usingBook = usingBook,
        isSeparateMode = isSeparateMode,
        isAssignedMode = isAssignedMode,
        allActiveMaterialsTextAvailable = allActiveMaterialsTextAvailable,
        anyActiveMaterialTextAvailable = anyActiveMaterialTextAvailable,
        anyActiveSamplingMode = anyActiveSamplingMode,
        anyActiveRangesNeedReview = anyActiveRangesNeedReview,
        allActiveRangesNeedReview = allActiveRangesNeedReview,
        participatingMaterials = participatingMaterials,
        activeMaterialEffectiveChars = activeMaterialEffectiveChars,
        hasValidAssignedBlocks = hasValidAssignedBlocks,
        hasValidSource = hasValidSource,
        blockedByRangeReview = blockedByRangeReview,
        hasValidScope = hasValidScope,
        hasValidTargetBlocks = hasValidTargetBlocks,
        hasValidBatchOptions = hasValidBatchOptions,
        hasMaterialConflicts = hasMaterialConflicts,
        isJobActive = isJobActive,
        canStart = canStart,
        writingStyleChangedOnExisting = writingStyleChangedOnExisting,
        consolidate = consolidate,
    )
}

@Composable
private fun SourcePaneLaunchers(host: SourcePaneHost) {
    val bookPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null) host.onBookPicked(uri)
    }
    val multiBookPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNotEmpty()) host.onMultiBooksPicked(uris)
    }
    val pdfOriginalPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        host.onPdfOriginalPicked(uri)
    }
    val markdownCreateLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument(DistillMarkdownService.MIME_TYPE),
    ) { uri ->
        host.onMarkdownDocumentCreated(uri)
    }

    host.launchBookPicker = { bookPicker.launch(arrayOf("*/*")) }
    host.launchMultiBookPicker = { multiBookPicker.launch(arrayOf("*/*")) }
    host.launchPdfOriginalPicker = { pdfOriginalPicker.launch(arrayOf("application/pdf", "*/*")) }
    host.launchMarkdownCreate = { fileName -> markdownCreateLauncher.launch(fileName) }
}

@Composable
private fun SourcePaneEffects(
    host: SourcePaneHost,
    ui: SourcePaneSnapshot,
    scrollState: ScrollState,
    onRequestEstimateUpdated: (SourceRequestEstimate?) -> Unit,
) {
    val session = host.session
    val bookController = host.bookController
    val activeJob = ui.activeJob
    val matchedStyleDetail = ui.matchedStyleDetail

    LaunchedEffect(scrollState) {
        snapshotFlow { scrollState.value }.collect { session.savedScrollOffset = it }
    }

    LaunchedEffect(activeJob?.id, activeJob?.attempt, activeJob?.status) {
        session.syncRetryBaseJob(activeJob)
        if (activeJob == null) return@LaunchedEffect
        if (activeJob.status.isActive) {
            if (session.lastObservedActiveJobId != activeJob.id) {
                session.lastObservedActiveJobId = activeJob.id
                runCatching { scrollState.animateScrollTo(0) }
            }
        } else if (activeJob.status == DistillJobStatus.COMPLETED) {
            val hasResult = activeJob.candidateId != null ||
                activeJob.appliedToStyle ||
                !activeJob.outputText.isNullOrBlank()
            val completionKey = "${activeJob.id}:${activeJob.attempt}"
            if (hasResult &&
                session.lastObservedActiveJobId == activeJob.id &&
                session.lastNotifiedCompletionKey != completionKey
            ) {
                session.lastNotifiedCompletionKey = completionKey
                val toastText = host.context.getString(
                    if (activeJob.candidateId != null) R.string.distill_mat_bar_candidate_toast
                    else R.string.distill_mat_bar_done_toast,
                )
                val actionLabel = host.context.getString(
                    if (activeJob.candidateId != null) R.string.distill_mat_bar_view_candidate
                    else R.string.distill_mat_bar_view_style,
                )
                host.latestCallbacks.onShowMessage(
                    toastText,
                    false,
                    actionLabel,
                    host.latestCallbacks.onSwitchToStyle,
                )
            }
        }
    }

    // Async IO request count estimation (never blocks main thread)
    val batchOptions = bookController.effectiveBatchOptions()
    val resolvedModelId = (ui.modelResolution as? DistillModelResolution.Ready)?.target?.selectionSnapshot?.modelId
    val requestEditedSinceJob = session.retryEditedFields.any { it != SourceRetryEditField.STREAM }
    val doneBatchCount = activeJob?.batches?.count { it.level == 0 && it.status == DistillBatchStatus.DONE } ?: 0
    LaunchedEffect(
        ui.usingBook,
        ui.participatingMaterials,
        ui.anyActiveSamplingMode,
        ui.isSeparateMode,
        ui.isAssignedMode,
        ui.boundTemplate.id,
        ui.boundTemplate.tier,
        ui.effectiveTargetBlocks,
        ui.consolidate,
        batchOptions,
        bookController.capacity,
        bookController.selectionRevisionToken,
        session.targetMode,
        session.sourceField.text.length,
        activeJob?.id,
        activeJob?.status,
        doneBatchCount,
        requestEditedSinceJob,
        resolvedModelId,
    ) {
        val estimate = withContext(Dispatchers.IO) {
            runCatching {
                estimateSourceRequestCount(
                    materialService = host.services.materialService,
                    usingBook = ui.usingBook,
                    hasPasteText = session.sourceField.text.isNotBlank(),
                    participatingMaterials = ui.participatingMaterials,
                    selectedByMaterial = { bookController.selectedSetFor(it) },
                    assignedBlockIdsByMaterial = { bookController.effectiveBlockIdsFor(it) },
                    taskSamplingActive = ui.anyActiveSamplingMode,
                    isSeparateMode = ui.isSeparateMode,
                    isAssignedMode = ui.isAssignedMode,
                    boundTemplate = ui.boundTemplate,
                    targetMode = session.targetMode,
                    effectiveTargetBlocks = ui.effectiveTargetBlocks,
                    consolidate = ui.consolidate,
                    batchOptions = batchOptions,
                    capacity = bookController.capacity,
                    activeJob = activeJob,
                    requestEditedSinceJob = requestEditedSinceJob,
                    resolvedModelId = resolvedModelId,
                )
            }.getOrNull()
        }
        onRequestEstimateUpdated(estimate)
    }

    LaunchedEffect(matchedStyleDetail?.id, matchedStyleDetail?.revision) {
        if (matchedStyleDetail != null) {
            session.hydrateFromDetail(
                detail = matchedStyleDetail,
                fallbackFormat = ui.input.state.config.defaultOutputFormat,
                currentRawTemplate = ui.selectedRawTemplate,
            )
        }
    }

    LaunchedEffect(host.draftId, ui.input.focusBlockIds) {
        if (ui.input.focusBlockIds.isNotEmpty()) {
            session.targetMode = DistillExtractTargetMode.PARTIAL
            session.selectedBlockIds = ui.input.focusBlockIds
            session.markRetryEdited(SourceRetryEditField.TARGET_BLOCKS)
            session.markDirty()
        }
    }

    LaunchedEffect(session.targetMode, ui.boundTemplate.blocks) {
        if (session.targetMode == DistillExtractTargetMode.PARTIAL && session.selectedBlockIds.isEmpty()) {
            val valid = ui.input.focusBlockIds.filter { id -> ui.boundTemplate.blocks.any { it.id == id } }.toSet()
            session.selectedBlockIds = valid.ifEmpty {
                ui.boundTemplate.blocks.filter { it.enabled }.map { it.id }.toSet()
            }
        }
    }

    val hasRecoveryLoader = host.latestCallbacks.onLoadDraftRecovery != null
    LaunchedEffect(host.draftId, matchedStyleDetail?.id, hasRecoveryLoader) {
        host.runDraftRecoveryIfNeeded(matchedStyleDetail)
    }

    LaunchedEffect(ui.observedStyleId, host.services.materialService) {
        val styleId = ui.observedStyleId
        if (styleId == null) {
            bookController.updateObserved(emptyList())
            return@LaunchedEffect
        }
        host.services.materialService.observe(styleId).collect { list ->
            bookController.updateObserved(list)
        }
    }

    LaunchedEffect(ui.activeMaterial?.id) {
        val mat = ui.activeMaterial
        if (mat != null) {
            host.bookTabSelected = true
            host.lastActivatedMaterialId = mat.id
        }
    }

    LaunchedEffect(
        ui.observedStyleId,
        ui.activeMaterial?.id,
        matchedStyleDetail?.revision,
        session.modelConfig,
        session.templateId,
        session.outputFormat,
        session.supplementText,
        ui.input.state.config.defaultModel,
        ui.input.settings.providers,
    ) {
        val id = ui.observedStyleId
        if (id == null || ui.activeMaterial == null) {
            bookController.capacity = null
            return@LaunchedEffect
        }
        bookController.capacity = runCatching {
            host.services.jobService.capacity(id, session.modelConfig)
        }.getOrNull()
    }

    LaunchedEffect(session.editSeq, session.draftId) {
        if (session.editSeq == 0L || !session.dirty || !session.hasPersistableInput()) return@LaunchedEffect
        if (session.conflictedFields.isNotEmpty()) return@LaunchedEffect
        delay(650L)
        host.flushSession()
    }

    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        host.onLifecyclePause()
    }

    val registerDraftFlusher = LocalRegisterDistillDraftFlusher.current
    DisposableEffect(registerDraftFlusher, host) {
        val unregister = registerDraftFlusher?.invoke(host.draftId) {
            host.flushForRegisteredLeave()
        }
        onDispose {
            unregister?.invoke()
            host.onDisposeCleanup()
        }
    }
}

private suspend fun planBatchesOnIo(
    materialService: DistillMaterialService,
    mat: DistillMaterial,
    ranges: List<DistillTextRange>,
    maxTokens: Int?,
    maxChapters: Int?,
): Int {
    if (ranges.isEmpty()) return 0
    if (maxTokens == null && maxChapters == null) return 1
    val preloaded = if (maxTokens != null && mat.textAvailable) {
        val clipped = DistillBatching.clipSectionsToRanges(mat.sections, ranges)
        buildMap<DistillTextRange, String> {
            for (sec in clipped) {
                if (sec.tokens > maxTokens && sec.end > sec.start) {
                    val r = DistillTextRange(sec.start, sec.end)
                    put(r, materialService.readText(mat.id, r.start, r.end).orEmpty())
                }
            }
        }
    } else {
        emptyMap()
    }
    return DistillBatching.planForRanges(
        sections = mat.sections,
        ranges = ranges,
        maxTokens = maxTokens,
        maxChapters = maxChapters,
        readText = { range -> preloaded[range].orEmpty() },
    ).size
}

private suspend fun estimateSourceRequestCount(
    materialService: DistillMaterialService,
    usingBook: Boolean,
    hasPasteText: Boolean,
    participatingMaterials: List<DistillMaterial>,
    selectedByMaterial: (DistillMaterial) -> Set<Int>,
    assignedBlockIdsByMaterial: (DistillMaterial) -> List<String>,
    taskSamplingActive: Boolean,
    isSeparateMode: Boolean,
    isAssignedMode: Boolean,
    boundTemplate: DistillTemplate,
    targetMode: DistillExtractTargetMode,
    effectiveTargetBlocks: List<DistillTemplateBlock>,
    consolidate: Boolean,
    batchOptions: DistillBatchOptions,
    capacity: DistillCapacity?,
    activeJob: DistillJob?,
    requestEditedSinceJob: Boolean,
    resolvedModelId: String?,
): SourceRequestEstimate? {
    val isProfessional = boundTemplate.tier == DistillTier.PROFESSIONAL
    val targets = effectiveTargetBlocks.filter {
        targetMode == DistillExtractTargetMode.PARTIAL || it.enabled
    }

    if (!usingBook) {
        if (!hasPasteText) return null
        val total = if (isProfessional) {
            val blockCalls = targets.size.coerceAtLeast(1)
            blockCalls + if (targets.size > 1 && consolidate) 1 else 0
        } else {
            1
        }
        return SourceRequestEstimate(totalRequests = total)
    }

    if (participatingMaterials.isEmpty()) return null
    val limit = capacity?.availableTokens?.takeIf { it > 0 }
    if (batchOptions.mode == DistillBatchMode.MANUAL &&
        batchOptions.tokensPerBatch == null &&
        batchOptions.chaptersPerBatch == null
    ) {
        return null
    }
    if (batchOptions.mode == DistillBatchMode.AUTO && limit == null) {
        return null
    }

    val rangesById = participatingMaterials.associate { mat ->
        mat.id to effectiveRangesForMaterial(mat, selectedByMaterial(mat), taskSamplingActive)
    }
    val tokensById = participatingMaterials.associate { mat ->
        mat.id to estimateTokensForRanges(mat, rangesById[mat.id].orEmpty())
    }
    val maxTokens = when (batchOptions.mode) {
        DistillBatchMode.AUTO -> limit
        DistillBatchMode.MANUAL -> batchOptions.tokensPerBatch
        DistillBatchMode.SINGLE -> null
    }
    val maxChapters = if (batchOptions.mode == DistillBatchMode.MANUAL) {
        batchOptions.chaptersPerBatch
    } else {
        null
    }

    val plannedPerMat = HashMap<String, Int>(participatingMaterials.size)
    if (batchOptions.mode != DistillBatchMode.SINGLE) {
        for (mat in participatingMaterials) {
            val ranges = rangesById[mat.id].orEmpty()
            plannedPerMat[mat.id] = planBatchesOnIo(materialService, mat, ranges, maxTokens, maxChapters)
        }
    }

    val runs = if (isSeparateMode) {
        participatingMaterials.map { listOf(it) }
    } else {
        listOf(participatingMaterials)
    }

    val rawTotal = if (isProfessional) {
        runs.sumOf { runMats ->
            var covered = 0
            val calls = targets.sumOf { block ->
                val sources = if (isAssignedMode) {
                    runMats.filter { block.id in assignedBlockIdsByMaterial(it) }
                } else {
                    runMats
                }
                if (isAssignedMode && sources.isEmpty()) {
                    0
                } else {
                    covered++
                    val sumTokens = sources.sumOf { (tokensById[it.id] ?: 0).toLong() }
                    val batches = when (batchOptions.mode) {
                        DistillBatchMode.SINGLE -> 1
                        DistillBatchMode.AUTO -> if (limit != null && sumTokens <= limit.toLong()) {
                            1
                        } else {
                            sources.sumOf { plannedPerMat[it.id] ?: 0 }.coerceAtLeast(1)
                        }
                        DistillBatchMode.MANUAL -> sources.sumOf { plannedPerMat[it.id] ?: 0 }.coerceAtLeast(1)
                    }
                    if (batches > 1) batches + 1 else 1
                }
            }
            calls + if (covered > 1 && consolidate) 1 else 0
        }
    } else {
        runs.sumOf { runMats ->
            if (isAssignedMode) {
                val targetIdSet = targets.mapTo(HashSet()) { it.id }
                val grouped = runMats.groupBy { mat ->
                    assignedBlockIdsByMaterial(mat).filter { it in targetIdSet }.sorted()
                }.filterKeys { it.isNotEmpty() }
                grouped.values.sumOf { groupMats ->
                    val sumTokens = groupMats.sumOf { (tokensById[it.id] ?: 0).toLong() }
                    val batches = when (batchOptions.mode) {
                        DistillBatchMode.SINGLE -> 1
                        DistillBatchMode.AUTO -> if (limit != null && sumTokens <= limit.toLong()) {
                            1
                        } else {
                            groupMats.sumOf { plannedPerMat[it.id] ?: 0 }.coerceAtLeast(1)
                        }
                        DistillBatchMode.MANUAL -> groupMats.sumOf { plannedPerMat[it.id] ?: 0 }.coerceAtLeast(1)
                    }
                    if (batches > 1) batches + 1 else 1
                }
            } else {
                val sumTokens = runMats.sumOf { (tokensById[it.id] ?: 0).toLong() }
                val batches = when (batchOptions.mode) {
                    DistillBatchMode.SINGLE -> 1
                    DistillBatchMode.AUTO -> if (limit != null && sumTokens <= limit.toLong()) {
                        1
                    } else {
                        runMats.sumOf { plannedPerMat[it.id] ?: 0 }.coerceAtLeast(1)
                    }
                    DistillBatchMode.MANUAL -> runMats.sumOf { plannedPerMat[it.id] ?: 0 }.coerceAtLeast(1)
                }
                if (batches > 1) batches + 1 else 1
            }
        }
    }.coerceAtLeast(1)

    var reusableDone = 0
    if (!isSeparateMode &&
        !requestEditedSinceJob &&
        activeJob != null &&
        !activeJob.status.isActive &&
        activeJob.status != DistillJobStatus.COMPLETED &&
        activeJob.batches.isNotEmpty()
    ) {
        val sameTemplate = activeJob.templateSnapshot?.id == boundTemplate.id
        val sameModel = resolvedModelId == null || activeJob.modelConfig.modelId == resolvedModelId
        if (sameTemplate && sameModel) {
            val matIds = participatingMaterials.mapTo(HashSet()) { it.id }
            val done = activeJob.batches.count { batch ->
                batch.level == 0 &&
                    batch.status == DistillBatchStatus.DONE &&
                    (batch.materialId == null || batch.materialId in matIds)
            }
            reusableDone = done.coerceAtMost((rawTotal - 1).coerceAtLeast(0))
        }
    }

    return SourceRequestEstimate(
        totalRequests = (rawTotal - reusableDone).coerceAtLeast(1),
        reusedBatches = reusableDone,
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourcePaneBanners(
    host: SourcePaneHost,
    ui: SourcePaneSnapshot,
) {
    val session = host.session
    val bookController = host.bookController
    val activeJobSnapshot = ui.activeJobSnapshot
    val currentJobKey = ui.activeJob?.let { "${it.id}:${it.attempt}:${it.seq}" }
    val showJobPanel = activeJobSnapshot != null &&
        (activeJobSnapshot.job.status.isActive || currentJobKey != host.dismissedJobKey)

    if (showJobPanel && activeJobSnapshot != null) {
        val snapshotJob = activeJobSnapshot.job
        val activeMaterial = ui.activeMaterial
        val bookChaptersChangedForJob = activeMaterial != null &&
            snapshotJob.sources.size <= 1 &&
            snapshotJob.batches.isNotEmpty() &&
            activeMaterial.id == snapshotJob.sourceId &&
            (activeMaterial.revision != snapshotJob.sourceVersion ||
                bookController.hasPendingSelection(activeMaterial.id))
        val jobBlockTitles = remember(ui.boundTemplate.blocks) {
            ui.boundTemplate.blocks.associate { it.id to it.title }
        }
        JobStatusSnapshotPanel(
            snapshot = activeJobSnapshot,
            actionBusy = host.jobActionBusy,
            onStop = { host.stopJob(snapshotJob.id) },
            onPause = { host.pauseJob(snapshotJob) },
            bookChaptersChangedForJob = bookChaptersChangedForJob,
            isFullTextEligible = snapshotJob.fullTextCompleted,
            blockTitles = jobBlockTitles,
            onRetry = { host.retryPriorJob(snapshotJob, forceNonStream = false) },
            onRetryNonStream = { host.retryPriorJob(snapshotJob, forceNonStream = true) },
            onUseFinishedBatches = {
                host.launchRetryPriorJob(
                    priorJob = snapshotJob,
                    forceNonStream = false,
                    resendUnconfirmed = false,
                    useFinishedBatches = true,
                )
            },
            onOpenCandidate = host.latestCallbacks.onSwitchToStyle,
            onOpenModelPicker = host::openModelPicker,
            onOpenProviders = host.latestCallbacks.onOpenProviders,
            onOpenBatchSettings = if (ui.usingBook) {
                { host.expandedSettingsRow = SOURCE_ROW_BATCHING }
            } else null,
            onCopyText = host.latestCallbacks.onCopyText,
            onDismiss = if (!snapshotJob.status.isActive) {
                { host.dismissedJobKey = currentJobKey }
            } else null,
        )
    }

    if (ui.observedStyleId != null) {
        DistillAiSelectionStatusBanner(
            styleId = ui.observedStyleId,
            onOpenSelection = { workId -> host.openAiSelection(workId) },
            onStartExtractionWithWork = { workId ->
                if (ui.isSeparateMode) {
                    host.startSeparateExtraction(selectionWorkId = workId)
                } else {
                    host.startNewExtraction(selectionWorkId = workId)
                }
            },
            onShowMessage = { text, isError -> host.latestCallbacks.onShowMessage(text, isError, null, null) },
        )
    }

    host.separateRunSummary?.let { summary ->
        SeparateExtractionResultsPanel(
            summary = summary,
            actionBusy = host.jobActionBusy,
            onOpenChildStyle = { childStyleId, childJobId ->
                host.latestCallbacks.onOpenStyle(childStyleId, DistillWorkspaceTab.SOURCE, childJobId)
            },
            onRetryFailed = {
                host.startSeparateExtraction(retryOnlyFailed = summary)
            },
            onDismiss = { host.separateRunSummary = null },
        )
    }

    host.startConflictMessage?.let { msg ->
        Surface(
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
            modifier = Modifier.fillMaxWidth().testTag("distill_start_conflict_banner"),
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.Alert02,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f),
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_mat_refresh_check),
                        selected = false,
                        onClick = {
                            host.startConflictMessage = null
                            ui.observedStyleId?.let { id ->
                                host.scope.launch { bookController.refreshMaterials(id) }
                            }
                        },
                    )
                    CliChoiceChip(
                        label = stringResource(R.string.distill_close),
                        selected = false,
                        onClick = { host.startConflictMessage = null },
                    )
                }
            }
        }
    }

    if (session.saveState == SourceSaveState.FAILED) {
        Surface(
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
            modifier = Modifier.fillMaxWidth().testTag("distill_source_save_failed"),
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_save_failed),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_retry),
                        selected = false,
                        onClick = { host.scope.launch { host.flushSession() } },
                    )
                    CliChoiceChip(
                        label = stringResource(R.string.distill_conflict_save_copy),
                        selected = false,
                        onClick = { host.saveDraftAsIndependentCopy(resolveConflictAfterCopy = false) },
                    )
                }
            }
        }
    } else if (session.pendingConflict != null && session.conflictedFields.isNotEmpty()) {
        Surface(
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
            modifier = Modifier.fillMaxWidth().testTag("distill_source_conflict_banner"),
        ) {
            Column(
                modifier = Modifier.padding(10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_conflict_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.error,
                )
                Text(
                    text = stringResource(R.string.distill_conflict_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_conflict_keep_mine),
                        selected = false,
                        onClick = {
                            val fieldsToForce = session.conflictedFields
                            host.scope.launch {
                                host.flushSession(forceOverwriteFields = fieldsToForce)
                            }
                        },
                    )
                    CliChoiceChip(
                        label = stringResource(R.string.distill_conflict_keep_latest),
                        selected = false,
                        onClick = {
                            session.acceptLatestFromConflict(
                                fallbackFormat = ui.input.state.config.defaultOutputFormat,
                                resolvedTemplate = ui.selectedRawTemplate,
                            )
                            host.scope.launch {
                                host.clearRecoveryIfStillClean(session, session.editSeq)
                            }
                        },
                    )
                    CliChoiceChip(
                        label = stringResource(R.string.distill_conflict_save_copy),
                        selected = false,
                        onClick = { host.saveDraftAsIndependentCopy(resolveConflictAfterCopy = true) },
                    )
                }
            }
        }
    } else if (session.recoveredDraftNotice) {
        Surface(
            shape = MaterialTheme.shapes.small,
            color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.7f),
            modifier = Modifier.fillMaxWidth().testTag("distill_source_recovered_banner"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_editor_recovered_draft),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = { host.scope.launch { host.flushSession() } },
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                ) {
                    Text(stringResource(R.string.distill_save))
                }
                TextButton(
                    onClick = { session.recoveredDraftNotice = false },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                ) {
                    Text(stringResource(R.string.distill_close))
                }
            }
        }
    }
}

@Composable
private fun SourceMaterialsBlock(
    host: SourcePaneHost,
    ui: SourcePaneSnapshot,
    hasActiveAiSelection: Boolean,
) {
    val session = host.session
    val bookController = host.bookController

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.distill_mat_read_which_label),
                style = MaterialTheme.typography.titleSmall.copy(
                    fontSize = 14.5.sp,
                    lineHeight = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (!host.bookTabSelected) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (session.sourceField.text.isNotEmpty()) {
                        Text(
                            text = stringResource(
                                R.string.distill_preview_char_count,
                                session.sourceField.text.length,
                            ),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    TextButton(
                        onClick = host::pasteFromClipboard,
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.testTag("distill_source_paste"),
                    ) {
                        Icon(HugeIcons.Clipboard, null, modifier = Modifier.size(14.dp))
                        Text(
                            text = stringResource(R.string.distill_source_paste),
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(start = 3.dp),
                        )
                    }
                }
            }
        }

        DistillFlatSegmentedBar(
            labels = listOf(
                stringResource(R.string.distill_book_mode_import),
                stringResource(R.string.distill_book_mode_paste),
            ),
            selectedIndex = if (host.bookTabSelected) 0 else 1,
            itemTestTags = listOf("distill_source_mode_book", "distill_source_mode_paste"),
            onSelect = { idx ->
                if (idx == 0) {
                    if (host.bookTabSelected) return@DistillFlatSegmentedBar
                    host.bookTabSelected = true
                    val id = ui.observedStyleId
                    val list = bookController.materials
                    if (id != null && list.isNotEmpty() && bookController.activeMaterial == null) {
                        val targetId = host.lastActivatedMaterialId?.takeIf { lid ->
                            list.any { it.id == lid }
                        } ?: list.first().id
                        host.scope.launch {
                            bookController.activate(id, targetId)
                        }
                    }
                } else {
                    if (!host.bookTabSelected) return@DistillFlatSegmentedBar
                    host.bookTabSelected = false
                    val id = ui.observedStyleId
                    val activeId = bookController.activeMaterial?.id
                    if (id != null && activeId != null) {
                        host.lastActivatedMaterialId = activeId
                        host.scope.launch {
                            val ok = bookController.activate(id, null)
                            if (!ok) host.bookTabSelected = true
                        }
                    }
                }
            },
            modifier = Modifier.testTag("distill_source_input_mode"),
        )

        if (host.bookTabSelected) {
            val untitledLabel = stringResource(R.string.distill_untitled)
            BookSourceSection(
                controller = bookController,
                targetBlocks = ui.effectiveTargetBlocks,
                hasLegacyPastedText = session.sourceField.text.isNotBlank(),
                onPickSingleReplaceFile = { host.launchBookPicker() },
                onPickMoreFiles = { host.launchMultiBookPicker() },
                onPasteNewMaterial = { pasteTitle, pasteContent ->
                    bookController.pasteAsMaterial(
                        title = pasteTitle,
                        text = pasteContent,
                        ensureStyleReady = host::ensureStyleReadyForMaterial,
                        onPasted = host::onMaterialImportedOrPasted,
                    )
                },
                onAddLegacyPasteAsMaterial = host::addLegacyPasteAsMaterial,
                onOpenContents = host::openBookContents,
                onRenameBook = { materialId, title ->
                    host.scope.launch { bookController.renameBook(materialId, title) }
                },
                onChangeCharset = { materialId, charset ->
                    host.scope.launch { bookController.changeCharset(materialId, charset) }
                },
                onOpenPdfProofread = host::openPdfProofread,
                onOpenMarkdownRefine = host::openMarkdownRefine,
                onOpenSamplingSheet = host::openSamplingSheet,
                onOpenAiSelection = {
                    host.scope.launch {
                        val readyId = ui.observedStyleId ?: run {
                            val fallbackName = ui.activeMaterial?.title?.ifBlank { ui.activeMaterial.fileName }
                                ?: untitledLabel
                            host.ensureStyleReadyForMaterial(fallbackName)?.first
                        }
                        if (readyId != null) {
                            host.openAiSelection(initialWorkId = null)
                        }
                    }
                },
                onBatchOptionsChanged = {
                    session.pendingStartOperationId = null
                    host.pendingSeparateOperationId = null
                },
                hasActiveAiSelection = hasActiveAiSelection,
                showBatchOptions = false,
                showUsageLine = false,
            )
        } else {
            SourcePastedTextInput(host = host)
        }
    }
}

@Composable
private fun SourcePastedTextInput(host: SourcePaneHost) {
    val session = host.session
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 136.dp)
            .inputSurface(MaterialTheme.shapes.small)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        if (session.sourceField.text.isEmpty()) {
            Text(
                text = stringResource(R.string.distill_source_text_placeholder),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
            )
        }
        BasicTextField(
            value = session.sourceField,
            onValueChange = { next ->
                // Clearing the text must not flip the page back to "import a book" under the cursor.
                host.bookTabSelected = false
                session.applySourceFieldChange(next)
            },
            textStyle = MaterialTheme.typography.bodyMedium.copy(
                color = MaterialTheme.colorScheme.onSurface,
            ),
            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
            minLines = 5,
            maxLines = 12,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("distill_source_input"),
        )
    }

    if (session.sourceField.text.isNotBlank()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.End,
        ) {
            TextButton(
                onClick = host::addLegacyPasteAsMaterial,
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                modifier = Modifier.testTag("distill_paste_to_material_btn"),
            ) {
                Icon(HugeIcons.Add01, null, modifier = Modifier.size(14.dp))
                Text(
                    text = stringResource(R.string.distill_mat_add_legacy_paste),
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(start = 3.dp),
                )
            }
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            text = stringResource(R.string.distill_mat_read_how_much_label),
            style = MaterialTheme.typography.titleSmall.copy(
                fontSize = 14.5.sp,
                lineHeight = 19.sp,
                fontWeight = FontWeight.SemiBold,
            ),
            color = MaterialTheme.colorScheme.onSurface,
        )
        DistillFlatSegmentedBar(
            labels = listOf(
                stringResource(R.string.distill_source_scope_full),
                stringResource(R.string.distill_source_scope_selection),
            ),
            selectedIndex = if (session.scopeMode == DistillExtractScopeMode.FULL) 0 else 1,
            itemTestTags = listOf("distill_scope_full", "distill_scope_selection"),
            onSelect = { idx ->
                if (idx == 0) {
                    session.scopeMode = DistillExtractScopeMode.FULL
                    session.markRetryEdited(SourceRetryEditField.SELECTION)
                    session.markDirty()
                } else {
                    session.scopeMode = DistillExtractScopeMode.SELECTION
                    if (!session.sourceField.selection.collapsed) {
                        session.pinCurrentSelection()
                    } else {
                        session.markRetryEdited(SourceRetryEditField.SELECTION)
                        session.markDirty()
                    }
                }
            },
        )

        if (session.scopeMode == DistillExtractScopeMode.SELECTION) {
            SourceSelectionRangeBox(
                sourceText = session.sourceField.text,
                liveSelection = session.sourceField.selection,
                pinnedSelection = session.pinnedSelection,
                onPinCurrent = session::pinCurrentSelection,
                onClearSelection = session::clearPinnedSelection,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceTemplateBlock(
    host: SourcePaneHost,
    ui: SourcePaneSnapshot,
    onConsolidateChange: (Boolean) -> Unit,
) {
    val session = host.session
    val selectedRawTemplate = ui.selectedRawTemplate
    val builtInList = remember(ui.allTemplates) {
        listOfNotNull(
            ui.allTemplates.firstOrNull { it.id == DistillTemplate.BUILTIN_BRIEF_ID },
            ui.allTemplates.firstOrNull { it.id == DistillTemplate.BUILTIN_DETAILED_ID },
            ui.allTemplates.firstOrNull { it.id == DistillTemplate.BUILTIN_PROFESSIONAL_ID },
        )
    }
    val customTemplates = remember(ui.allTemplates) {
        ui.allTemplates.filterNot { DistillTemplate.isBuiltInId(it.id) || it.builtIn }
    }

    fun selectTemplate(tmpl: DistillTemplate) {
        if (session.styleId == null && tmpl.id != session.templateId) {
            val oldById = selectedRawTemplate.blocks.associateBy { it.id }
            val nextByKey = tmpl.blocks
                .filter { !it.key.isNullOrBlank() }
                .groupBy { it.key!! }
                .filterValues { it.size == 1 }
                .mapValues { it.value.first().id }
            val nextValidIds = tmpl.blocks.mapTo(HashSet()) { it.id }
            session.selectedBlockIds = session.selectedBlockIds.mapNotNullTo(LinkedHashSet()) { oldId ->
                oldId.takeIf { it in nextValidIds }
                    ?: oldById[oldId]?.key?.let { nextByKey[it] }
            }
        }
        session.templateId = tmpl.id
        session.explicitTemplateChanged = true
        session.outputFormat = tmpl.outputFormat
        session.blockRunOverrides = emptyMap()
        session.invalidatePendingCreatePlan()
        session.markDirty()
    }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = stringResource(R.string.distill_mat_write_format_label),
                style = MaterialTheme.typography.titleSmall.copy(
                    fontSize = 14.5.sp,
                    lineHeight = 19.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = MaterialTheme.colorScheme.onSurface,
            )
            TextButton(
                onClick = { host.openTemplateEditor(ui.input.state.config) },
                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                modifier = Modifier.testTag("distill_source_edit_template"),
            ) {
                Icon(HugeIcons.PencilEdit01, null, modifier = Modifier.size(14.dp))
                Text(
                    text = stringResource(R.string.edit),
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(start = 3.dp),
                )
            }
        }

        if (builtInList.isNotEmpty()) {
            val builtInLabels = builtInList.map { tmpl ->
                when (tmpl.id) {
                    DistillTemplate.BUILTIN_BRIEF_ID -> stringResource(R.string.distill_template_brief)
                    DistillTemplate.BUILTIN_DETAILED_ID -> stringResource(R.string.distill_template_detailed)
                    DistillTemplate.BUILTIN_PROFESSIONAL_ID -> stringResource(R.string.distill_template_professional)
                    else -> tmpl.name
                }
            }
            DistillFlatSegmentedBar(
                labels = builtInLabels,
                selectedIndex = builtInList.indexOfFirst { it.id == selectedRawTemplate.id },
                itemTestTags = builtInList.map { "distill_source_template_${it.id}" },
                onSelect = { idx -> selectTemplate(builtInList[idx]) },
            )
        }

        if (customTemplates.isNotEmpty()) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                customTemplates.forEach { tmpl ->
                    CliChoiceChip(
                        label = tmpl.name,
                        selected = tmpl.id == selectedRawTemplate.id,
                        onClick = { selectTemplate(tmpl) },
                        modifier = Modifier.testTag("distill_source_template_${tmpl.id}"),
                    )
                }
            }
        }

        val proTargets = ui.effectiveTargetBlocks.filter {
            session.targetMode == DistillExtractTargetMode.PARTIAL || it.enabled
        }
        if (ui.boundTemplate.tier == DistillTier.PROFESSIONAL && proTargets.size > 1) {
            CliChoiceChip(
                label = stringResource(R.string.distill_consolidate),
                selected = ui.consolidate,
                onClick = { onConsolidateChange(!ui.consolidate) },
            )
        }
    }
}

@Composable
private fun SourceDisclosureRow(
    title: String,
    value: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    testTag: String,
    content: @Composable () -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 42.dp)
                .clickable(onClick = onToggle)
                .padding(vertical = 8.dp)
                .testTag(testTag),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium.copy(
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.5.sp),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Icon(
                imageVector = if (expanded) HugeIcons.ArrowDown01 else HugeIcons.ArrowRight01,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(16.dp),
            )
        }
        if (expanded) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                content()
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceDisclosureRows(
    host: SourcePaneHost,
    ui: SourcePaneSnapshot,
) {
    val session = host.session
    val bookController = host.bookController
    val boundTemplate = ui.boundTemplate
    val selectedRawTemplate = ui.selectedRawTemplate
    val expandedRow = host.expandedSettingsRow

    fun toggleRow(key: String) {
        host.expandedSettingsRow = if (expandedRow == key) null else key
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        // 1. 补充要求
        val supplementSummary = session.supplementText.trim().let { raw ->
            if (raw.isEmpty()) stringResource(R.string.distill_mat_row_none)
            else raw.replace('\n', ' ').take(24)
        }
        SourceDisclosureRow(
            title = stringResource(R.string.distill_mat_row_supplement),
            value = supplementSummary,
            expanded = expandedRow == SOURCE_ROW_SUPPLEMENT,
            onToggle = { toggleRow(SOURCE_ROW_SUPPLEMENT) },
            testTag = "distill_row_supplement",
        ) {
            OutlinedTextField(
                value = session.supplementText,
                onValueChange = {
                    session.supplementText = it
                    session.markRetryEdited(SourceRetryEditField.SUPPLEMENT)
                    session.markDirty()
                },
                placeholder = { Text(stringResource(R.string.distill_source_supplement_hint)) },
                minLines = 2,
                maxLines = 6,
                modifier = Modifier.fillMaxWidth().testTag("distill_source_supplement"),
            )
            if (session.supplementText.isNotBlank() ||
                session.outputFormat != selectedRawTemplate.outputFormat ||
                session.blockRunOverrides.isNotEmpty()
            ) {
                OutlinedButton(
                    onClick = host::openSaveAsTemplate,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("distill_source_save_as_template"),
                ) {
                    Icon(HugeIcons.FloppyDisk, null, modifier = Modifier.size(15.dp))
                    Text(
                        text = stringResource(R.string.distill_source_save_as_template),
                        modifier = Modifier.padding(start = 5.dp),
                    )
                }
            }
        }

        HorizontalDivider(
            thickness = 0.65.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
        )

        // 2. 只提某几部分
        val selectedBlocksCount = session.selectedBlockIds.count { id -> boundTemplate.blocks.any { it.id == id } }
        val partsSummary = if (session.targetMode == DistillExtractTargetMode.PARTIAL) {
            stringResource(R.string.distill_mat_row_selected_parts, selectedBlocksCount, boundTemplate.blocks.size)
        } else {
            stringResource(R.string.distill_mat_row_all)
        }
        SourceDisclosureRow(
            title = stringResource(R.string.distill_mat_row_only_parts),
            value = partsSummary,
            expanded = expandedRow == SOURCE_ROW_PARTS,
            onToggle = { toggleRow(SOURCE_ROW_PARTS) },
            testTag = "distill_row_parts",
        ) {
            DistillFlatSegmentedBar(
                labels = listOf(
                    stringResource(R.string.distill_source_target_full),
                    stringResource(R.string.distill_source_target_partial),
                ),
                selectedIndex = if (session.targetMode == DistillExtractTargetMode.FULL) 0 else 1,
                itemTestTags = listOf("distill_target_full", "distill_target_partial"),
                onSelect = { idx ->
                    if (idx == 0) {
                        session.targetMode = DistillExtractTargetMode.FULL
                    } else {
                        session.targetMode = DistillExtractTargetMode.PARTIAL
                        if (session.selectedBlockIds.isEmpty()) {
                            session.selectedBlockIds = boundTemplate.blocks
                                .filter { it.enabled }
                                .map { it.id }
                                .toSet()
                        }
                    }
                    session.markRetryEdited(SourceRetryEditField.TARGET_BLOCKS)
                    session.markDirty()
                },
            )
            if (session.targetMode == DistillExtractTargetMode.PARTIAL) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(
                            R.string.distill_source_selected_blocks_count,
                            selectedBlocksCount,
                            boundTemplate.blocks.size,
                        ),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(
                            onClick = {
                                session.selectedBlockIds = boundTemplate.blocks.map { it.id }.toSet()
                                session.markRetryEdited(SourceRetryEditField.TARGET_BLOCKS)
                                session.markDirty()
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        ) {
                            Text(
                                stringResource(R.string.distill_multiselect_pick_all),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                        TextButton(
                            onClick = {
                                session.selectedBlockIds = emptySet()
                                session.markRetryEdited(SourceRetryEditField.TARGET_BLOCKS)
                                session.markDirty()
                            },
                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        ) {
                            Text(
                                stringResource(R.string.distill_multiselect_clear),
                                style = MaterialTheme.typography.labelSmall,
                            )
                        }
                    }
                }
                boundTemplate.blocks.forEachIndexed { idx, block ->
                    val selected = block.id in session.selectedBlockIds
                    val runOverride = session.blockRunOverrides[block.id]
                    val effectiveTier = runOverride?.tierOverride
                        ?: block.effectiveTier(boundTemplate.tier)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("distill_partial_block_${block.id}"),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CliChoiceChip(
                            label = "${idx + 1}. ${block.title}",
                            selected = selected,
                            onClick = {
                                session.selectedBlockIds = if (selected) {
                                    session.selectedBlockIds - block.id
                                } else {
                                    session.selectedBlockIds + block.id
                                }
                                session.markRetryEdited(SourceRetryEditField.TARGET_BLOCKS)
                                session.markDirty()
                            },
                            modifier = Modifier.weight(1f),
                        )
                        if (selected) {
                            CliChoiceChip(
                                label = stringResource(effectiveTier.labelRes),
                                selected = runOverride?.tierOverride != null,
                                onClick = {
                                    val nextTier = DistillTier.entries[(effectiveTier.ordinal + 1) % DistillTier.entries.size]
                                    val nextOverride = (runOverride ?: DistillBlockRunOverride(block.id))
                                        .copy(tierOverride = nextTier)
                                    session.blockRunOverrides =
                                        session.blockRunOverrides + (block.id to nextOverride)
                                },
                                modifier = Modifier.testTag("distill_partial_block_tier_${block.id}"),
                            )
                        }
                    }
                }
            }
        }

        HorizontalDivider(
            thickness = 0.65.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
        )

        // 3. 输出格式
        SourceDisclosureRow(
            title = stringResource(R.string.distill_template_tab_format),
            value = distillFormatCompactSummary(session.outputFormat),
            expanded = expandedRow == SOURCE_ROW_FORMAT,
            onToggle = { toggleRow(SOURCE_ROW_FORMAT) },
            testTag = "distill_source_toggle_format",
        ) {
            TemplateFormatEditorSection(
                format = session.outputFormat,
                onFormatChange = { next ->
                    session.outputFormat = next
                    session.markDirty()
                },
                showReExtractionHint = ui.writingStyleChangedOnExisting,
                onRequestReExtract = if (ui.canStart) {
                    { host.startNewExtraction() }
                } else null,
            )
        }

        HorizontalDivider(
            thickness = 0.65.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
        )

        // 4. 名称
        SourceDisclosureRow(
            title = stringResource(R.string.distill_meta_name),
            value = session.name.trim().ifBlank { stringResource(R.string.distill_mat_row_auto_name) },
            expanded = expandedRow == SOURCE_ROW_NAME,
            onToggle = { toggleRow(SOURCE_ROW_NAME) },
            testTag = "distill_row_name",
        ) {
            OutlinedTextField(
                value = session.name,
                onValueChange = {
                    session.name = it
                    session.markDirty()
                },
                placeholder = { Text(stringResource(R.string.distill_source_name_hint)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("distill_source_name"),
            )
        }

        // 5. 分批方式 (仅在书本模式下显示；自动分批默认隐藏详情，展开可调单批/手动上限)
        if (ui.usingBook) {
            HorizontalDivider(
                thickness = 0.65.dp,
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
            )
            val batchSummary = when (bookController.batchMode) {
                DistillBatchMode.AUTO -> stringResource(R.string.distill_mat_row_batch_auto)
                DistillBatchMode.SINGLE -> stringResource(R.string.distill_mat_row_batch_single)
                DistillBatchMode.MANUAL -> stringResource(R.string.distill_mat_row_batch_manual)
            }
            SourceDisclosureRow(
                title = stringResource(R.string.distill_mat_row_batching),
                value = batchSummary,
                expanded = expandedRow == SOURCE_ROW_BATCHING,
                onToggle = { toggleRow(SOURCE_ROW_BATCHING) },
                testTag = "distill_row_batching",
            ) {
                BookBatchOptionsRow(
                    mode = bookController.batchMode,
                    manualTokensInput = bookController.manualTokensInput,
                    manualChaptersInput = bookController.manualChaptersInput,
                    onModeChange = { next ->
                        if (bookController.batchMode != next) {
                            bookController.batchMode = next
                            session.pendingStartOperationId = null
                            host.pendingSeparateOperationId = null
                        }
                    },
                    onManualTokensChange = { raw ->
                        val cleaned = raw.filter { it.isDigit() }.take(9)
                        if (bookController.manualTokensInput != cleaned) {
                            bookController.manualTokensInput = cleaned
                            session.pendingStartOperationId = null
                            host.pendingSeparateOperationId = null
                        }
                    },
                    onManualChaptersChange = { raw ->
                        val cleaned = raw.filter { it.isDigit() }.take(9)
                        if (bookController.manualChaptersInput != cleaned) {
                            bookController.manualChaptersInput = cleaned
                            session.pendingStartOperationId = null
                            host.pendingSeparateOperationId = null
                        }
                    },
                    showLabel = false,
                )
                val selectedTokens = remember(
                    ui.participatingMaterials,
                    ui.anyActiveSamplingMode,
                    bookController.selectionRevisionToken,
                ) {
                    ui.participatingMaterials.sumOf { mat ->
                        val ranges = effectiveRangesForMaterial(
                            mat,
                            bookController.selectedSetFor(mat),
                            taskSamplingActive = ui.anyActiveSamplingMode,
                        )
                        estimateTokensForRanges(mat, ranges)
                    }
                }
                val opts = bookController.effectiveBatchOptions()
                val manualCount = remember(
                    ui.participatingMaterials,
                    ui.anyActiveSamplingMode,
                    bookController.selectionRevisionToken,
                    opts,
                ) {
                    if (opts.mode == DistillBatchMode.MANUAL) {
                        ui.participatingMaterials.sumOf { mat ->
                            val selSet = bookController.selectedSetFor(mat)
                            val ranges = effectiveRangesForMaterial(mat, selSet, ui.anyActiveSamplingMode)
                            estimateManualBatchCount(
                                mat.sections, selSet, opts.tokensPerBatch, opts.chaptersPerBatch, ranges,
                            ) ?: 0
                        }.takeIf { it > 0 }
                    } else null
                }
                BookUsageLine(
                    selectedTokens = selectedTokens,
                    capacity = bookController.capacity,
                    batchOptions = opts,
                    estimatedManualBatches = manualCount,
                )
            }
        }
    }
}

/**
 * Fixed bottom action bar for the Source workspace (safe to host in a 9-grid Scaffold `bottomBar`
 * slot or directly beneath [SourcePaneContent]).
 */
@Composable
internal fun SourcePaneBottomBar(
    state: SourcePaneState,
    modifier: Modifier = Modifier,
) {
    val host = state.host
    val ui = state.ui
    val context = LocalContext.current
    val session = host.session
    val bookController = host.bookController
    val aiPickPending = ui.usingBook &&
        !ui.anyActiveSamplingMode &&
        !bookController.pendingSamplingOpen &&
        state.hasActiveAiSelection &&
        !bookController.fullScopeChosen
    // The estimate covers the committed range; an unfinished AI pick has no range to count yet.
    val estimate = state.requestEstimate.takeUnless { aiPickPending }

    val activeJob = ui.activeJob
    val hasCompletedResult = !ui.isJobActive &&
        activeJob != null &&
        activeJob.status == DistillJobStatus.COMPLETED &&
        (activeJob.candidateId != null || activeJob.appliedToStyle || !activeJob.outputText.isNullOrBlank())

    val modelUnavailableText = when (val res = ui.modelResolution) {
        is DistillModelResolution.Ready -> null
        is DistillModelResolution.Unavailable -> when (res.errorCode) {
            DistillErrorCodes.SIWC_PHONE_CHAT_ONLY -> stringResource(R.string.distill_mat_bar_model_siwc)
            DistillErrorCodes.PROVIDER_DISABLED -> stringResource(R.string.distill_mat_bar_provider_disabled)
            DistillErrorCodes.NO_MODEL -> stringResource(R.string.distill_mat_bar_model_missing)
            else -> stringResource(R.string.distill_mat_bar_model_unavailable)
        }
    }
    val modelShortLabel = when (val res = ui.modelResolution) {
        is DistillModelResolution.Ready ->
            res.target.selectionSnapshot.modelName?.takeIf { it.isNotBlank() }
                ?: stringResource(R.string.distill_mat_bar_switch_model)
        is DistillModelResolution.Unavailable -> stringResource(R.string.distill_mat_bar_switch_model)
    }

    val blockedHint = when {
        !ui.modelReady -> modelUnavailableText
        ui.hasMaterialConflicts -> stringResource(R.string.distill_mat_conflict_banner_title)
        ui.usingBook && (if (ui.isSeparateMode) !ui.anyActiveMaterialTextAvailable else !ui.allActiveMaterialsTextAvailable) ->
            stringResource(R.string.distill_book_text_unavailable)
        ui.blockedByRangeReview -> stringResource(R.string.distill_mat_sample_range_needs_check)
        ui.usingBook && !ui.hasValidAssignedBlocks -> stringResource(R.string.distill_mat_assigned_empty_hint)
        ui.usingBook && ui.activeMaterialEffectiveChars <= 0 && ui.anyActiveSamplingMode ->
            stringResource(R.string.distill_mat_sample_empty_start_hint)
        ui.usingBook && ui.activeMaterialEffectiveChars <= 0 -> stringResource(R.string.distill_book_no_chapters_selected_hint)
        ui.usingBook && !ui.hasValidBatchOptions -> stringResource(R.string.distill_batch_manual_require_one)
        !ui.usingBook && host.bookTabSelected && bookController.materials.isNotEmpty() ->
            stringResource(R.string.distill_mat_none_active_hint)
        !ui.usingBook && host.bookTabSelected -> stringResource(R.string.distill_book_choose_book_hint)
        !ui.hasValidSource -> stringResource(R.string.distill_source_empty_hint)
        !ui.hasValidScope -> stringResource(R.string.distill_source_selection_required_hint)
        !ui.hasValidTargetBlocks -> stringResource(R.string.distill_job_error_no_target_blocks)
        else -> null
    }

    fun handleBlockedClick() {
        when {
            !ui.modelReady -> host.openModelPicker()
            ui.blockedByRangeReview -> host.openSamplingSheet(DistillSamplingSheetTab.SAMPLES)
            !ui.hasValidTargetBlocks -> host.expandedSettingsRow = SOURCE_ROW_PARTS
            ui.usingBook && !ui.hasValidBatchOptions -> host.expandedSettingsRow = SOURCE_ROW_BATCHING
            !ui.usingBook && host.bookTabSelected && bookController.materials.isEmpty() -> host.launchMultiBookPicker()
            blockedHint != null -> host.latestCallbacks.onShowMessage(blockedHint, true, null, null)
        }
    }

    fun startOrExplain() {
        when {
            !ui.canStart -> handleBlockedClick()
            aiPickPending -> host.openAiSelection(initialWorkId = null)
            ui.isSeparateMode -> host.startSeparateExtraction()
            else -> host.startNewExtraction()
        }
    }

    val scopeSummaryText = remember(
        ui.usingBook,
        ui.anyActiveSamplingMode,
        aiPickPending,
        ui.activeMaterialEffectiveChars,
        session.sourceField.text,
        session.scopeMode,
        session.pinnedSelection,
        estimate,
    ) {
        val chars = if (ui.usingBook) {
            ui.activeMaterialEffectiveChars
        } else if (session.scopeMode == DistillExtractScopeMode.SELECTION) {
            session.pinnedSelection?.takeUnless { it.isEmpty }
                ?.let { DistillEditing.sliceSourceText(session.sourceField.text, it).length }
                ?: 0
        } else {
            session.sourceField.text.length
        }
        val scopePart = when {
            ui.usingBook && ui.anyActiveSamplingMode -> context.getString(R.string.distill_mat_scope_sampling_short)
            aiPickPending -> context.getString(R.string.distill_mat_scope_ai_short)
            !ui.usingBook && session.scopeMode == DistillExtractScopeMode.SELECTION ->
                context.getString(R.string.distill_source_scope_selection)
            else -> context.getString(R.string.distill_mat_scope_full)
        }
        val reqPart = when {
            estimate != null && estimate.reusedBatches > 0 -> context.getString(
                R.string.distill_mat_bar_requests_approx_reuse,
                estimate.totalRequests,
                estimate.reusedBatches,
            )
            estimate != null -> context.getString(
                R.string.distill_mat_bar_requests_approx,
                estimate.totalRequests,
            )
            ui.usingBook && !aiPickPending && bookController.batchMode == DistillBatchMode.AUTO ->
                context.getString(R.string.distill_mat_bar_auto_batch)
            else -> null
        }
        buildList {
            if (chars > 0) {
                add(scopePart)
                if (!aiPickPending) add(formatBookChars(context, chars))
            }
            if (reqPart != null) add(reqPart)
        }.joinToString(" · ")
    }

    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            modifier = modifier.fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .windowInsetsPadding(WindowInsets.navigationBars.exclude(WindowInsets.ime)),
            ) {
                HorizontalDivider(
                    thickness = 0.65.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.65f),
                )
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    // Row 1: Model + scope/chars/requests + Send Preview (or clickable model/blocked guidance)
                    if (!ui.isJobActive && !ui.modelReady && modelUnavailableText != null) {
                        Surface(
                            onClick = host::openModelPicker,
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                            modifier = Modifier.fillMaxWidth().testTag("distill_bar_model_warning"),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Alert02,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(15.dp),
                                )
                                Text(
                                    text = modelUnavailableText,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.error,
                                    maxLines = 2,
                                    modifier = Modifier.weight(1f),
                                )
                                Icon(
                                    imageVector = HugeIcons.ArrowRight01,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                        }
                    } else if (!ui.isJobActive) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Surface(
                                onClick = host::openModelPicker,
                                shape = MaterialTheme.shapes.extraSmall,
                                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                                modifier = Modifier.testTag("distill_bar_model_button"),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Text(
                                        text = modelShortLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Medium,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Icon(
                                        imageVector = HugeIcons.ArrowDown01,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(12.dp),
                                    )
                                }
                            }

                            Text(
                                text = scopeSummaryText.ifBlank { blockedHint.orEmpty() },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .weight(1f)
                                    .then(
                                        if (scopeSummaryText.isBlank() && blockedHint != null) {
                                            Modifier.clickable { handleBlockedClick() }
                                        } else Modifier,
                                    ),
                            )

                            TextButton(
                                onClick = { host.openPreview(DistillPreviewTab.TO_MODEL) },
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                                modifier = Modifier.testTag("distill_source_preview_model"),
                            ) {
                                Icon(HugeIcons.Eye, null, modifier = Modifier.size(14.dp))
                                Text(
                                    text = stringResource(R.string.distill_mat_bar_preview),
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(start = 3.dp),
                                )
                            }
                        }

                        if (ui.usingBook &&
                            !ui.anyActiveSamplingMode &&
                            !bookController.pendingSamplingOpen &&
                            (estimate?.totalRequests ?: 0) >= 6
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                TextButton(
                                    onClick = {
                                        bookController.pendingSamplingOpen = true
                                        host.onScrollToTopRequested()
                                    },
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                    modifier = Modifier.testTag("distill_bar_quick_sample_chip"),
                                ) {
                                    Text(
                                        text = stringResource(R.string.distill_mat_sample_too_long_chip),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        } else if (blockedHint != null && scopeSummaryText.isNotBlank()) {
                            Text(
                                text = blockedHint,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { handleBlockedClick() },
                            )
                        }
                    }

                    // Row 2: Running ticker+Stop/Pause OR Completed CTA OR Start Primary CTA
                    if (ui.isJobActive && activeJob != null) {
                        SourceRunningBottomRow(
                            job = activeJob,
                            actionBusy = host.jobActionBusy,
                            onPause = { host.pauseJob(activeJob) },
                            onStop = { host.stopJob(activeJob.id) },
                        )
                    } else if (hasCompletedResult && activeJob != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            OutlinedButton(
                                onClick = ::startOrExplain,
                                enabled = !host.jobActionBusy,
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                modifier = Modifier
                                    .alpha(if (ui.canStart) 1f else 0.55f)
                                    .testTag("distill_source_start"),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_source_restart),
                                    maxLines = 1,
                                )
                            }
                            Button(
                                onClick = host.latestCallbacks.onSwitchToStyle,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("distill_bar_view_style"),
                            ) {
                                Icon(HugeIcons.CheckmarkCircle02, null, modifier = Modifier.size(16.dp))
                                Text(
                                    text = stringResource(
                                        if (activeJob.candidateId != null) R.string.distill_mat_bar_view_candidate
                                        else R.string.distill_mat_bar_view_style,
                                    ),
                                    modifier = Modifier.padding(start = 6.dp),
                                    maxLines = 1,
                                )
                            }
                        }
                    } else {
                        val isReExtract = ui.matchedStyleDetail?.blocks?.any { it.content.isNotBlank() } == true
                        val primaryLabel = when {
                            ui.isSeparateMode -> stringResource(
                                R.string.distill_mat_start_separate,
                                ui.activeMaterials.size,
                            )
                            isReExtract && estimate != null && estimate.totalRequests > 1 -> stringResource(
                                R.string.distill_mat_bar_restart_with_count,
                                estimate.totalRequests,
                            )
                            !isReExtract && estimate != null && estimate.totalRequests > 1 -> stringResource(
                                R.string.distill_mat_bar_start_with_count,
                                estimate.totalRequests,
                            )
                            isReExtract -> stringResource(R.string.distill_source_restart)
                            else -> stringResource(R.string.distill_start)
                        }
                        Button(
                            onClick = ::startOrExplain,
                            enabled = !host.jobActionBusy,
                            modifier = Modifier
                                .fillMaxWidth()
                                .alpha(if (ui.canStart || host.jobActionBusy) 1f else 0.52f)
                                .testTag("distill_source_start"),
                        ) {
                            if (host.jobActionBusy) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = MaterialTheme.colorScheme.onPrimary,
                                )
                                Text(
                                    text = stringResource(R.string.distill_status_running),
                                    modifier = Modifier.padding(start = 6.dp),
                                    maxLines = 1,
                                )
                            } else {
                                Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(16.dp))
                                Text(
                                    text = primaryLabel,
                                    modifier = Modifier.padding(start = 6.dp),
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SourceRunningBottomRow(
    job: DistillJob,
    actionBusy: Boolean,
    onPause: () -> Unit,
    onStop: () -> Unit,
) {
    var elapsedSec by remember(job.id, job.attempt) {
        val base = if (job.createdAt > 0L) {
            ((System.currentTimeMillis() - job.createdAt) / 1000L).coerceAtLeast(0L).toInt()
        } else 0
        mutableIntStateOf(base)
    }
    LaunchedEffect(job.id, job.attempt, job.status) {
        while (job.status.isActive) {
            delay(1_000L)
            elapsedSec = if (job.createdAt > 0L) {
                ((System.currentTimeMillis() - job.createdAt) / 1000L).coerceAtLeast(0L).toInt()
            } else {
                elapsedSec + 1
            }
        }
    }

    val receivedChars = if (job.hasStreamingPreview) job.streamingPreviewText?.length ?: 0 else 0
    val statusText = if (receivedChars > 0) {
        stringResource(R.string.distill_mat_bar_running_chars_sec, receivedChars, elapsedSec)
    } else {
        stringResource(
            R.string.distill_mat_bar_running_sec,
            stringResource(distillJobStatusLabelRes(job.status)),
            elapsedSec,
        )
    }
    val isBatchJob = job.batches.isNotEmpty()

    Row(
        modifier = Modifier.fillMaxWidth().testTag("distill_bar_running_row"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(16.dp),
            strokeWidth = 2.dp,
        )
        Text(
            text = statusText,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (isBatchJob) {
            OutlinedButton(
                onClick = onPause,
                enabled = !actionBusy && !job.pauseRequested && job.status != DistillJobStatus.STOPPING,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                modifier = Modifier.testTag("distill_bar_pause"),
            ) {
                Icon(HugeIcons.Pause, null, modifier = Modifier.size(14.dp))
                Text(
                    text = stringResource(R.string.distill_pause),
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.padding(start = 4.dp),
                )
            }
        }
        OutlinedButton(
            onClick = onStop,
            enabled = !actionBusy && !job.stopRequested && job.status != DistillJobStatus.STOPPING,
            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
            modifier = Modifier.testTag("distill_bar_stop"),
        ) {
            Icon(HugeIcons.Stop, null, modifier = Modifier.size(14.dp))
            Text(
                text = stringResource(R.string.distill_stop),
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(start = 4.dp),
            )
        }
    }
}

@Composable
private fun SourcePaneOverlays(
    host: SourcePaneHost,
    ui: SourcePaneSnapshot,
) {
    SourcePreviewOverlay(host = host, ui = ui)
    SourceModelPickerOverlay(host = host, ui = ui)
    SourceMaterialOverlays(host = host, ui = ui)
    SourceTemplateEditorOverlay(host = host, ui = ui)
    SourceUnconfirmedBatchSheet(host = host)

    if (host.showSaveAsTemplateDialog) {
        val suggestedName = host.context.getString(
            R.string.distill_template_duplicate_name,
            ui.selectedRawTemplate.name,
        )
        SaveSupplementAsTemplateSheet(
            initialName = suggestedName,
            onConfirm = { newName ->
                host.saveSupplementAsTemplate(ui.boundTemplate, newName)
            },
            onDismiss = { host.showSaveAsTemplateDialog = false },
        )
    }
}

@Composable
private fun SourceModelPickerOverlay(
    host: SourcePaneHost,
    ui: SourcePaneSnapshot,
) {
    if (!host.showModelPickerSheet) return
    val session = host.session
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = { host.showModelPickerSheet = false },
        sheetState = sheetState,
    ) {
        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .imePadding()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = AppSpacing.md)
                    .padding(bottom = AppSpacing.md)
                    .testTag("distill_source_model_picker_sheet"),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_mat_model_picker_title),
                        style = MaterialTheme.typography.compactSheetTitle,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = { host.showModelPickerSheet = false },
                        modifier = Modifier.size(36.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.distill_close),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                SourceModelPickerContent(
                    settings = ui.input.settings,
                    selection = session.modelConfig,
                    configDefault = ui.input.state.config.defaultModel,
                    isSettingsDefaultMode = false,
                    onSelectionChange = { nextModel ->
                        val prevModel = session.modelConfig
                        session.modelConfig = nextModel
                        if (prevModel?.providerId != nextModel?.providerId ||
                            prevModel?.modelId != nextModel?.modelId ||
                            prevModel?.thinkingEffort != nextModel?.thinkingEffort
                        ) {
                            session.markRetryEdited(SourceRetryEditField.MODEL)
                        }
                        if (prevModel?.streamOverride != nextModel?.streamOverride) {
                            session.markRetryEdited(SourceRetryEditField.STREAM)
                        }
                        session.markDirty()
                    },
                    onOpenProviders = {
                        host.showModelPickerSheet = false
                        host.latestCallbacks.onOpenProviders()
                    },
                    inlineInSheet = true,
                    startModelListExpanded = true,
                )
            }
        }
    }
}

@Composable
private fun SourcePreviewOverlay(
    host: SourcePaneHost,
    ui: SourcePaneSnapshot,
) {
    val session = host.session
    val bookController = host.bookController
    var bookPreviewExcerpt by remember(host.draftId) { mutableStateOf<BookPreviewExcerpt?>(null) }
    var bookPreviewLoading by remember(host.draftId) { mutableStateOf(false) }

    LaunchedEffect(
        host.showPreviewSheet,
        ui.participatingMaterials,
        ui.anyActiveSamplingMode,
        bookController.selectionRevisionToken,
    ) {
        if (!host.showPreviewSheet || ui.participatingMaterials.isEmpty()) {
            bookPreviewExcerpt = null
            bookPreviewLoading = false
            return@LaunchedEffect
        }
        bookPreviewLoading = true
        bookPreviewExcerpt = runCatching {
            loadMaterialsPreviewExcerpt(
                materialService = host.services.materialService,
                activeMaterials = ui.participatingMaterials,
                selectedByMaterial = { bookController.selectedSetFor(it) },
                taskSamplingActive = ui.anyActiveSamplingMode,
            )
        }.getOrNull()
        bookPreviewLoading = false
    }

    if (!host.showPreviewSheet) return

    val previewEffectiveMaterials = ui.participatingMaterials.filter { mat ->
        effectiveRangesForMaterial(
            mat,
            bookController.selectedSetFor(mat),
            taskSamplingActive = ui.anyActiveSamplingMode,
        ).isNotEmpty()
    }
    val previewIsBookExcerpt = ui.activeMaterials.isNotEmpty() && (
        ui.anyActiveSamplingMode ||
            ui.participatingMaterials.any { mat ->
                val selSet = bookController.selectedSetFor(mat)
                mat.excluded.isNotEmpty() ||
                    mat.sections.withIndex().any { (idx, sec) ->
                        idx !in selSet && !sec.supplement && sec.end > sec.start
                    }
            }
        )
    val previewTitleSources = previewEffectiveMaterials.ifEmpty { ui.participatingMaterials }
    val previewBookTitle = when {
        previewTitleSources.size == 1 -> previewTitleSources.first().title.takeIf { it.isNotBlank() }
            ?: session.name.trim().takeIf { it.isNotEmpty() }
        previewTitleSources.size > 1 -> previewTitleSources.joinToString(" / ") { it.title.ifBlank { it.fileName } }
        else -> session.name.trim().takeIf { it.isNotEmpty() }
    }
    TemplateDualPreviewSheet(
        template = ui.boundTemplate,
        builtIns = host.services.builtIns,
        sourceText = if (ui.activeMaterials.isNotEmpty()) bookPreviewExcerpt?.text.orEmpty() else session.sourceField.text,
        sourceTitle = previewBookTitle,
        selection = if (ui.activeMaterials.isEmpty() && session.scopeMode == DistillExtractScopeMode.SELECTION) session.pinnedSelection else null,
        isSelectionScope = ui.activeMaterials.isEmpty() && session.scopeMode == DistillExtractScopeMode.SELECTION,
        isExcerpt = previewIsBookExcerpt,
        sourceBeginningOnly = ui.activeMaterials.isNotEmpty() && bookPreviewExcerpt?.truncated == true,
        sourceLoading = ui.activeMaterials.isNotEmpty() && bookPreviewLoading,
        selectedBlockIds = ui.effectiveSelectedBlockIds,
        outputFormatOverride = session.outputFormat,
        blockRunOverrides = session.blockRunOverrides,
        customInstruction = DistillPrompt.instructions(session.supplementText, ui.input.state.config.enabledHabitReference),
        currentStyleBlocks = ui.matchedStyleDetail?.blocks?.map { it.toFormatInput() }.orEmpty(),
        requiresReExtraction = ui.writingStyleChangedOnExisting,
        onTriggerReExtract = if (ui.canStart) {
            {
                host.showPreviewSheet = false
                if (ui.isSeparateMode) host.startSeparateExtraction() else host.startNewExtraction()
            }
        } else null,
        onCopyText = host.latestCallbacks.onCopyText,
        onDismiss = { host.showPreviewSheet = false },
        initialTab = host.previewInitialTab,
    )
}

@Composable
private fun SourceMaterialOverlays(
    host: SourcePaneHost,
    ui: SourcePaneSnapshot,
) {
    val bookController = host.bookController
    val session = host.session
    val callbacks = host.latestCallbacks

    val contentsMaterial = host.openContentsMaterialId?.let { bookController.findMaterial(it) }
    if (contentsMaterial != null) {
        BookContentsSheet(
            material = contentsMaterial,
            controller = bookController,
            initialFocusSection = host.openContentsFocusSection,
            onOpenPdfProofread = { matId, page ->
                host.openContentsMaterialId = null
                host.openContentsFocusSection = null
                host.pdfProofreadRequest = DistillPdfProofreadRequest(matId, page)
            },
            onOpenMarkdownRefine = { matId, mode ->
                host.openContentsMaterialId = null
                host.openContentsFocusSection = null
                host.scope.launch {
                    bookController.flushSelection(matId)
                    host.markdownRefineRequest = DistillMarkdownRefineRequest(matId, mode)
                }
            },
            onOpenSamplingSheet = { tab ->
                host.openContentsMaterialId = null
                host.openContentsFocusSection = null
                host.openSamplingSheetTab = tab
            },
            onDismiss = {
                host.openContentsMaterialId = null
                host.openContentsFocusSection = null
            },
        )
    }

    host.openSamplingSheetTab?.let { tab ->
        DistillSamplingSheet(
            activeMaterials = ui.activeMaterials,
            controller = bookController,
            initialTab = tab,
            onOpenBookForManualPick = { matId ->
                host.openSamplingSheetTab = null
                host.openContentsMaterialId = matId
                host.openContentsFocusSection = null
            },
            onDismiss = { host.openSamplingSheetTab = null },
        )
    }

    host.pdfProofreadRequest?.let { req ->
        val pdfMat = bookController.findMaterial(req.materialId)
        if (pdfMat != null) {
            DistillPdfProofreadSheet(
                material = pdfMat,
                initialPage = req.initialPage,
                onMaterialUpdated = { updated -> bookController.recordExternalUpdate(updated) },
                onPickOriginalFile = { onPicked ->
                    host.pendingPdfOriginalCallback = onPicked
                    host.launchPdfOriginalPicker()
                },
                onCopyText = callbacks.onCopyText,
                onShowMessage = { text, isError -> callbacks.onShowMessage(text, isError, null, null) },
                onDismiss = { host.pdfProofreadRequest = null },
            )
        } else {
            host.pdfProofreadRequest = null
        }
    }

    host.markdownRefineRequest?.let { req ->
        val refineMat = bookController.findMaterial(req.materialId)
        val styleIdForSheet = ui.observedStyleId
        if (refineMat != null && styleIdForSheet != null) {
            DistillMarkdownRefineSheet(
                styleId = styleIdForSheet,
                material = refineMat,
                selectedSectionIndices = bookController.selectedSetFor(refineMat),
                initialMode = req.initialMode,
                settings = ui.input.settings,
                defaultModel = session.modelConfig ?: ui.input.state.config.defaultModel,
                onSaveMarkdownDocument = host::launchSaveMarkdownDocument,
                onShareMarkdownDocument = host::launchShareMarkdownDocument,
                onMaterialUpdated = { updated -> bookController.recordExternalUpdate(updated) },
                onOpenProviders = callbacks.onOpenProviders,
                onCopyText = callbacks.onCopyText,
                onShowMessage = { text, isError -> callbacks.onShowMessage(text, isError, null, null) },
                onDismiss = { host.markdownRefineRequest = null },
            )
        } else {
            host.markdownRefineRequest = null
        }
    }

    host.aiSelectionRequest?.let { req ->
        val styleIdForSheet = ui.observedStyleId
        if (styleIdForSheet != null) {
            val hostMode = if (ui.activeMaterials.size >= 2) {
                bookController.multiMaterialMode.wireValue
            } else {
                "combined"
            }
            DistillAiSelectionSheet(
                styleId = styleIdForSheet,
                materials = ui.activeMaterials,
                materialMode = hostMode,
                targetBlocks = ui.effectiveTargetBlocks,
                extractionModel = session.modelConfig ?: ui.input.state.config.defaultModel,
                settings = ui.input.settings,
                initialWorkId = req.initialWorkId,
                onFlushBeforeStart = {
                    host.buildConfirmedStartContext(
                        opId = Uuid.random().toString(),
                        forceNonStream = false,
                        selectionWorkId = null,
                        forAiSelection = true,
                    )
                },
                onStartExtractionWithWork = { selectionWorkId ->
                    host.aiSelectionRequest = null
                    if (ui.isSeparateMode) {
                        host.startSeparateExtraction(selectionWorkId = selectionWorkId)
                    } else {
                        host.startNewExtraction(selectionWorkId = selectionWorkId)
                    }
                },
                onDownstreamJobStarted = { startedJobId, targetStyleId ->
                    host.aiSelectionRequest = null
                    if (targetStyleId == host.draftId) {
                        host.trackJob(startedJobId)
                        host.dismissedJobKey = null
                    } else {
                        callbacks.onOpenStyle(targetStyleId, DistillWorkspaceTab.SOURCE, startedJobId)
                    }
                },
                onOpenProviders = callbacks.onOpenProviders,
                onCopyText = callbacks.onCopyText,
                onShowMessage = { text, isError -> callbacks.onShowMessage(text, isError, null, null) },
                onDismiss = { host.aiSelectionRequest = null },
            )
        } else {
            host.aiSelectionRequest = null
        }
    }
}

@Composable
private fun SourceTemplateEditorOverlay(
    host: SourcePaneHost,
    ui: SourcePaneSnapshot,
) {
    if (!host.showTemplateEditor) return
    val session = host.session
    val selectedRawTemplate = ui.selectedRawTemplate

    TemplateEditorSheet(
        template = selectedRawTemplate,
        builtIns = host.services.builtIns,
        isDefault = selectedRawTemplate.id == ui.input.state.config.defaultTemplateId,
        saving = host.templateSaving,
        conflict = host.templateConflict,
        sourceTextForPreview = if (session.scopeMode == DistillExtractScopeMode.SELECTION &&
            session.pinnedSelection != null
        ) {
            DistillPrompt.sliceSourceText(session.sourceField.text, session.pinnedSelection)
        } else {
            session.sourceField.text
        },
        currentStyleBlocksForPreview = ui.matchedStyleDetail?.blocks?.map { it.toFormatInput() }.orEmpty(),
        onSave = host::saveTemplateFromEditor,
        onDuplicate = host::duplicateTemplateFromEditor,
        onDelete = host::deleteTemplateFromEditor,
        onSetDefault = host::setDefaultTemplateFromEditor,
        onClearConflict = { host.templateConflict = null },
        onCopyText = host.latestCallbacks.onCopyText,
        onDismiss = {
            host.templateConflict = null
            host.showTemplateEditor = false
        },
    )
}

@Composable
private fun SourceUnconfirmedBatchSheet(host: SourcePaneHost) {
    val prompt = host.unconfirmedBatchPrompt ?: return
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val isBatchJob = prompt.job.batches.isNotEmpty()
    val unconfirmedBatchCount = prompt.job.batches
        .count { it.status == DistillBatchStatus.UNCONFIRMED || it.status == DistillBatchStatus.RUNNING }
    val batches = if (prompt.job.templateSnapshot?.tier == DistillTier.PROFESSIONAL) {
        prompt.job.batches
    } else {
        prompt.job.batches.filter { it.level == 0 }
    }
    val doneCount = batches.count { it.status == DistillBatchStatus.DONE }
    val isSynthesisUnconfirmed = isBatchJob && unconfirmedBatchCount == 0

    val sheetTitle = when {
        !isBatchJob -> stringResource(R.string.distill_mat_job_unconfirmed_single_title)
        isSynthesisUnconfirmed -> stringResource(R.string.distill_mat_job_unconfirmed_synthesis_title)
        else -> stringResource(R.string.distill_batch_unconfirmed_title)
    }
    val sheetMessage = when {
        !isBatchJob -> stringResource(R.string.distill_mat_job_unconfirmed_single_message)
        isSynthesisUnconfirmed -> stringResource(
            R.string.distill_mat_job_unconfirmed_synthesis_message,
            doneCount,
        )
        else -> stringResource(
            R.string.distill_batch_unconfirmed_message,
            unconfirmedBatchCount.coerceAtLeast(1),
        )
    }
    val confirmButtonLabel = if (!isBatchJob || isSynthesisUnconfirmed) {
        stringResource(R.string.distill_mat_job_unconfirmed_resend_btn)
    } else {
        stringResource(R.string.distill_batch_resend_and_continue)
    }

    ModalBottomSheet(
        onDismissRequest = { host.unconfirmedBatchPrompt = null },
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = AppSpacing.md)
                .padding(bottom = AppSpacing.md),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = sheetTitle,
                style = MaterialTheme.typography.compactSheetTitle,
            )
            Text(
                text = sheetMessage,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Button(
                    onClick = {
                        host.unconfirmedBatchPrompt = null
                        host.launchRetryPriorJob(
                            priorJob = prompt.job,
                            forceNonStream = prompt.forceNonStream,
                            resendUnconfirmed = true,
                            useFinishedBatches = false,
                        )
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("distill_batch_unconfirmed_resend"),
                ) {
                    Text(confirmButtonLabel)
                }
                if (doneCount in 1 until batches.size) {
                    OutlinedButton(
                        onClick = {
                            host.unconfirmedBatchPrompt = null
                            host.launchRetryPriorJob(
                                priorJob = prompt.job,
                                forceNonStream = prompt.forceNonStream,
                                resendUnconfirmed = false,
                                useFinishedBatches = true,
                            )
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("distill_batch_unconfirmed_use_finished"),
                    ) {
                        Text(stringResource(R.string.distill_batch_use_finished))
                    }
                }
                TextButton(
                    onClick = { host.unconfirmedBatchPrompt = null },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("distill_batch_unconfirmed_cancel"),
                ) {
                    Text(stringResource(R.string.distill_cancel))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SourceSelectionRangeBox(
    sourceText: String,
    liveSelection: TextRange,
    pinnedSelection: DistillTextSelection?,
    onPinCurrent: () -> Unit,
    onClearSelection: () -> Unit,
) {
    val liveLength = if (liveSelection.collapsed) 0 else (liveSelection.max - liveSelection.min)
    val pinnedExcerpt = remember(sourceText, pinnedSelection) {
        pinnedSelection?.takeIf { !it.isEmpty }?.let { DistillEditing.sliceSourceText(sourceText, it) }.orEmpty()
    }

    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().testTag("distill_source_selection_box"),
    ) {
        Column(
            modifier = Modifier.padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (pinnedSelection != null && !pinnedSelection.isEmpty && pinnedExcerpt.isNotEmpty()) {
                Text(
                    text = stringResource(
                        R.string.distill_source_selection_range,
                        pinnedSelection.minOffset + 1,
                        pinnedSelection.maxOffset,
                        pinnedExcerpt.length,
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.testTag("distill_source_selection_range_text"),
                )
                Text(
                    text = pinnedExcerpt,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Text(
                    text = stringResource(R.string.distill_source_selection_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                CliChoiceChip(
                    label = if (liveLength > 0) {
                        stringResource(R.string.distill_source_pin_selection_count, liveLength)
                    } else {
                        stringResource(R.string.distill_source_pin_selection)
                    },
                    selected = liveLength > 0,
                    enabled = liveLength > 0,
                    onClick = onPinCurrent,
                    modifier = Modifier.testTag("distill_source_pin_selection"),
                )
                if (pinnedSelection != null) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_source_clear_selection),
                        selected = false,
                        onClick = onClearSelection,
                        modifier = Modifier.testTag("distill_source_clear_selection"),
                    )
                }
            }
        }
    }
}

internal data class UnconfirmedBatchPrompt(
    val job: DistillJob,
    val forceNonStream: Boolean,
)

internal data class PendingMarkdownSave(
    val plan: DistillMarkdownPlan,
    val onResult: (Boolean) -> Unit,
)

private class CountingOutputStream(
    private val delegate: OutputStream,
) : OutputStream() {
    var bytesWritten: Long = 0L
        private set

    override fun write(b: Int) {
        delegate.write(b)
        bytesWritten += 1L
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        delegate.write(b, off, len)
        bytesWritten += len.toLong()
    }

    override fun flush() {
        delegate.flush()
    }

    override fun close() {
        delegate.close()
    }
}

@Composable
private fun SeparateExtractionResultsPanel(
    summary: DistillSeparateRunSummary,
    actionBusy: Boolean,
    onOpenChildStyle: (styleId: String, jobId: String?) -> Unit,
    onRetryFailed: () -> Unit,
    onDismiss: () -> Unit,
) {
    val failedCount = summary.failedItems.size
    Card(
        modifier = Modifier.fillMaxWidth().testTag("distill_separate_results_panel"),
        border = if (failedCount > 0) {
            BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary.copy(alpha = 0.55f))
        } else {
            BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
        },
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(
                        R.string.distill_mat_separate_results_title,
                        summary.succeededCount,
                        summary.items.size,
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.Cancel01,
                        contentDescription = stringResource(R.string.distill_close),
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                summary.items.forEach { item ->
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        modifier = Modifier.fillMaxWidth().testTag("distill_separate_item_${item.materialId}"),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = if (item.succeeded) HugeIcons.CheckmarkCircle02 else HugeIcons.Alert02,
                                contentDescription = null,
                                tint = if (item.succeeded) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(16.dp),
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.title,
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = if (item.succeeded) {
                                        stringResource(R.string.distill_mat_separate_started)
                                    } else {
                                        stringResource(distillJobErrorLabelRes(item.errorCode))
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (item.succeeded) {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    } else {
                                        MaterialTheme.colorScheme.error
                                    },
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (item.succeeded && item.createdStyleId != null) {
                                OutlinedButton(
                                    onClick = { onOpenChildStyle(item.createdStyleId, item.jobId) },
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    modifier = Modifier.testTag("distill_separate_open_${item.materialId}"),
                                ) {
                                    Text(
                                        text = stringResource(R.string.distill_mat_separate_open_style),
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (failedCount > 0) {
                OutlinedButton(
                    onClick = onRetryFailed,
                    enabled = !actionBusy,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("distill_separate_retry_failed"),
                ) {
                    Icon(HugeIcons.Refresh01, null, modifier = Modifier.size(15.dp))
                    Text(
                        text = stringResource(R.string.distill_mat_separate_retry_failed, failedCount),
                        modifier = Modifier.padding(start = 5.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun SaveSupplementAsTemplateSheet(
    initialName: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var name by remember(initialName) { mutableStateOf(initialName) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = AppSpacing.md)
                .padding(bottom = AppSpacing.md),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_source_save_as_template),
                style = MaterialTheme.typography.compactSheetTitle,
            )
            Text(
                text = stringResource(R.string.distill_source_save_as_template_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text(stringResource(R.string.distill_meta_name)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("distill_save_as_template_name"),
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.distill_cancel))
                }
                Button(
                    onClick = { onConfirm(name) },
                    enabled = name.isNotBlank(),
                    modifier = Modifier
                        .padding(start = 8.dp)
                        .testTag("distill_save_as_template_confirm"),
                ) {
                    Text(stringResource(R.string.distill_save))
                }
            }
        }
    }
}
