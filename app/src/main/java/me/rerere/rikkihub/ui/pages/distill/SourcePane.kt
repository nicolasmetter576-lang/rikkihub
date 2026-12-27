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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.Clipboard
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.FloppyDisk
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Settings02
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.distill.DistillBatchStatus
import me.rerere.rikkihub.data.distill.DistillBlock
import me.rerere.rikkihub.data.distill.DistillBlockRunOverride
import me.rerere.rikkihub.data.distill.DistillBufferSelection
import me.rerere.rikkihub.data.distill.DistillBuiltInTemplates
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
import me.rerere.rikkihub.data.distill.DistillBatchMode
import me.rerere.rikkihub.data.distill.DistillBatchOptions
import me.rerere.rikkihub.data.distill.DistillTier
import me.rerere.rikkihub.data.distill.instantiateBlocksFromTemplate
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.SegmentedButton
import me.rerere.rikkihub.ui.components.ui.SingleChoiceSegmentedButtonRow
import me.rerere.rikkihub.ui.components.ui.inputSurface
import me.rerere.rikkihub.ui.components.ui.segmentShape
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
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
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SourcePaneContent(
    state: DistillUiState,
    settings: Settings,
    builtIns: DistillBuiltInTemplates,
    jobService: DistillJobService,
    materialService: DistillMaterialService,
    flushScope: CoroutineScope,
    styleId: String?,
    styleDetail: DistillStyleDetail?,
    focusBlockIds: Set<String>,
    initialJobId: String?,
    onCreateStyle: suspend (DistillCreateStyleRequest) -> DistillStyleDetail?,
    onUpdateStyle: suspend (DistillStyleUpdateRequest) -> DistillStyleUpdateResult,
    onSaveTemplate: suspend (DistillTemplateSaveRequest) -> DistillTemplateSaveResult,
    onDeleteTemplate: suspend (templateId: String) -> Boolean,
    onRestoreDeletedTemplate: suspend (templateId: String) -> Boolean,
    onSetDefaultTemplate: suspend (base: DistillConfig, templateId: String) -> DistillConfigUpdateResult?,
    onCopyText: (String) -> Unit,
    onShowMessage: (text: String, isError: Boolean, undoLabel: String?, onUndo: (() -> Unit)?) -> Unit,
    onOpenSettings: () -> Unit,
    onOpenProviders: () -> Unit,
    onSwitchToStyle: () -> Unit,
    onOpenStyle: (styleId: String, tab: DistillWorkspaceTab, jobId: String?) -> Unit = { _, _, _ -> },
    onDraftCreated: (String) -> Unit,
    modifier: Modifier = Modifier,
    onLoadDraftRecovery: (suspend (styleId: String) -> DistillDraftRecovery?)? = null,
    onSaveDraftRecovery: (suspend (styleId: String, baseRevision: Long, pendingOpId: String?, payloadJson: String) -> Unit)? = null,
    onClearDraftRecovery: (suspend (styleId: String) -> Unit)? = null,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val fallbackDraftId = remember(styleId) { styleId ?: Uuid.random().toString() }
    val draftId = state.draftId.ifBlank { fallbackDraftId }
    val matchedStyleDetail = styleDetail?.takeIf { it.id == draftId }

    val allTemplates = remember(builtIns, state.templates) {
        builtIns.all + state.templates.filterNot {
            it.builtIn || DistillTemplate.isBuiltInId(it.id)
        }
    }

    val session = remember(draftId) {
        SourceDraftRegistry.getOrCreate(
            draftId = draftId,
            persistedStyleId = styleId?.takeIf { it == draftId },
            defaultTemplateId = state.config.defaultTemplateId,
            defaultOutputFormat = state.config.defaultOutputFormat,
        )
    }

    var trackedJobId by remember(draftId, initialJobId) { mutableStateOf(initialJobId) }
    val observedStyleId = session.styleId ?: styleId?.takeIf { it == draftId }
    val activeJobSnapshot = rememberObservedDistillJobSnapshot(
        jobService = jobService,
        styleId = observedStyleId,
        preferredJobId = trackedJobId ?: initialJobId,
    )?.takeIf { it.job.styleId == draftId }
    val activeJob = activeJobSnapshot?.job

    LaunchedEffect(activeJob?.id, activeJob?.attempt) {
        session.syncRetryBaseJob(activeJob)
    }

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

    LaunchedEffect(matchedStyleDetail?.id, matchedStyleDetail?.revision) {
        if (matchedStyleDetail != null) {
            session.hydrateFromDetail(
                detail = matchedStyleDetail,
                fallbackFormat = state.config.defaultOutputFormat,
                currentRawTemplate = selectedRawTemplate,
            )
        }
    }

    // Pre-focus specific blocks when navigated from Style tab's "重提此块".
    LaunchedEffect(draftId, focusBlockIds) {
        if (focusBlockIds.isNotEmpty()) {
            session.targetMode = DistillExtractTargetMode.PARTIAL
            session.selectedBlockIds = focusBlockIds
            session.markRetryEdited(SourceRetryEditField.TARGET_BLOCKS)
            session.markDirty()
        }
    }

    // Bind template slots strictly by style block IDs first (using creation ID map if available),
    // then unique built-in key — never by title.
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

    // Keep partial selection initialized cleanly when entering PARTIAL mode.
    LaunchedEffect(session.targetMode, boundTemplate.blocks) {
        if (session.targetMode == DistillExtractTargetMode.PARTIAL && session.selectedBlockIds.isEmpty()) {
            val valid = focusBlockIds.filter { id -> boundTemplate.blocks.any { it.id == id } }.toSet()
            session.selectedBlockIds = valid.ifEmpty {
                boundTemplate.blocks.filter { it.enabled }.map { it.id }.toSet()
            }
        }
    }

    var recoveryCheckedFor by remember(draftId) { mutableStateOf<String?>(null) }
    LaunchedEffect(draftId, matchedStyleDetail?.id, onLoadDraftRecovery) {
        val loader = onLoadDraftRecovery ?: return@LaunchedEffect
        if (recoveryCheckedFor == draftId) return@LaunchedEffect
        recoveryCheckedFor = draftId
        if (session.dirty || session.conflictedFields.isNotEmpty()) return@LaunchedEffect
        val seqBeforeLoad = session.editSeq
        val recovered = runCatching { loader(draftId) }.getOrNull() ?: return@LaunchedEffect
        val payload = decodeSourceRecoveryPayloadJson(recovered.draftPayloadJson) ?: return@LaunchedEffect
        if (payload.draftId != draftId) return@LaunchedEffect
        if (session.editSeq != seqBeforeLoad || session.dirty || session.conflictedFields.isNotEmpty()) return@LaunchedEffect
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
            onClearDraftRecovery?.let { clear ->
                session.recoveryMutex.withLock {
                    if (session.editSeq == seqBeforeLoad && !session.dirty && session.conflictedFields.isEmpty()) {
                        runCatching { clear(draftId) }
                    }
                }
            }
        }
    }

    val latestOnCreate by rememberUpdatedState(onCreateStyle)
    val latestOnUpdate by rememberUpdatedState(onUpdateStyle)
    val latestOnDraftCreated by rememberUpdatedState(onDraftCreated)
    val latestOnShowMessage by rememberUpdatedState(onShowMessage)
    val latestOnSaveRecovery by rememberUpdatedState(onSaveDraftRecovery)
    val latestOnClearRecovery by rememberUpdatedState(onClearDraftRecovery)
    val latestSelectedRawTemplate by rememberUpdatedState(selectedRawTemplate)
    val latestDefaultOutputFormat by rememberUpdatedState(state.config.defaultOutputFormat)

    val bookController = remember(draftId, materialService) {
        BookSourceController(
            context = context,
            materialService = materialService,
            scope = scope,
            flushScope = flushScope,
            onShowMessage = { text, isError, undoLabelArg, onUndoArg ->
                latestOnShowMessage(text, isError, undoLabelArg, onUndoArg)
            },
        )
    }

    LaunchedEffect(observedStyleId, materialService) {
        if (observedStyleId == null) {
            bookController.updateObserved(emptyList())
            return@LaunchedEffect
        }
        materialService.observe(observedStyleId).collect { list ->
            bookController.updateObserved(list)
        }
    }

    val activeMaterial = bookController.activeMaterial
    var bookTabSelected by remember(draftId) { mutableStateOf(activeMaterial != null) }
    var lastActivatedMaterialId by remember(draftId) { mutableStateOf<String?>(activeMaterial?.id) }
    var openContentsMaterialId by remember(draftId) { mutableStateOf<String?>(null) }
    var openContentsFocusSection by remember(draftId) { mutableStateOf<Int?>(null) }

    LaunchedEffect(activeMaterial?.id) {
        if (activeMaterial != null) {
            bookTabSelected = true
            lastActivatedMaterialId = activeMaterial.id
        }
    }

    LaunchedEffect(
        observedStyleId,
        activeMaterial?.id,
        matchedStyleDetail?.revision,
        session.modelConfig,
        session.templateId,
        session.outputFormat,
        session.supplementText,
        state.config.defaultModel,
        settings.providers,
    ) {
        val id = observedStyleId
        if (id == null || activeMaterial == null) {
            bookController.capacity = null
            return@LaunchedEffect
        }
        bookController.capacity = runCatching {
            jobService.capacity(id, session.modelConfig)
        }.getOrNull()
    }

    var formatSectionExpanded by remember { mutableStateOf(false) }
    var showPreviewSheet by remember { mutableStateOf(false) }
    var previewInitialTab by remember { mutableStateOf(DistillPreviewTab.TO_MODEL) }
    var showTemplateEditor by remember { mutableStateOf(false) }
    var templateEditorOpenConfig by remember { mutableStateOf(state.config) }
    var templateSaving by remember { mutableStateOf(false) }
    var templateConflict by remember { mutableStateOf<DistillTemplateSaveResult.Conflict?>(null) }
    var showSaveAsTemplateDialog by remember { mutableStateOf(false) }
    var jobActionBusy by remember { mutableStateOf(false) }
    var dismissedJobKey by remember(draftId) { mutableStateOf<String?>(null) }
    var unconfirmedBatchPrompt by remember(draftId) { mutableStateOf<UnconfirmedBatchPrompt?>(null) }

    val savedToast = stringResource(R.string.distill_saved)
    val saveFailedToast = stringResource(R.string.distill_save_failed)
    val conflictToast = stringResource(R.string.distill_conflict_title)
    val untitledLabel = stringResource(R.string.distill_untitled)
    val undoLabel = stringResource(R.string.distill_undo)

    suspend fun persistRecoverySnapshot(
        targetSession: SourceDraftSession,
        snapshotSeq: Long,
        snapshotBaseRev: Long,
        snapshotPendingOp: String?,
        snapshotJson: String,
    ) {
        val saver = latestOnSaveRecovery ?: return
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
        val clearer = latestOnClearRecovery ?: return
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
        targetSession: SourceDraftSession,
        resolvedTemplateProvider: () -> DistillTemplate,
        forceOverwriteFields: Set<String> = emptySet(),
    ): DistillStyleDetail? {
        return targetSession.saveMutex.withLock {
            if (targetSession.conflictedFields.isNotEmpty() && forceOverwriteFields.isEmpty()) {
                // Never overwrite unresolved conflicts on passive flush; still allow non-conflicted
                // fields to commit if any were edited, while returning null to action callers.
                val nonConflicted = targetSession.buildUpdateRequest(
                    resolvedTemplate = resolvedTemplateProvider(),
                    forceOverwriteFields = emptySet(),
                    includeConflicted = false,
                )
                if (nonConflicted != null) {
                    targetSession.saveState = SourceSaveState.SAVING
                    try {
                        when (val res = latestOnUpdate(nonConflicted.request)) {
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

            // First-time draft creation using shared draftId and 1-to-1 mapped template block IDs.
            if (targetSession.styleId == null) {
                if (!targetSession.hasPersistableInput()) return@withLock null
                val templateNow = resolvedTemplateProvider()
                val preparedCreate = targetSession.buildCreateRequest(templateNow)
                targetSession.saveState = SourceSaveState.SAVING
                try {
                    val created = latestOnCreate(preparedCreate.request)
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
                    latestOnDraftCreated(targetSession.draftId)
                    if (reflectedOurCreate && !targetSession.dirty && targetSession.conflictedFields.isEmpty()) {
                        clearRecoveryIfStillClean(targetSession, preparedCreate.submittedEditSeq)
                        return@withLock targetSession.confirmedDetailIfClean(
                            created.templateSnapshot ?: templateNow,
                        )
                    }
                    // Otherwise fall through into the serial update loop to flush subsequent edits
                    // or Source edits onto a sibling-created style.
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
                    when (val result = latestOnUpdate(prepared.request)) {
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
                                // Converged with no further user input; stop without spinning.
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

    /**
     * Strict action-precondition flush: returns a matching [DistillStyleDetail] ONLY when the
     * latest Source edits are confirmed persisted with zero unresolved conflicts or pending diffs.
     */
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

    // Debounced serial auto-save while editing (never writes blank empty drafts, never overwrites conflicts).
    LaunchedEffect(session.editSeq, session.draftId) {
        if (session.editSeq == 0L || !session.dirty || !session.hasPersistableInput()) return@LaunchedEffect
        if (session.conflictedFields.isNotEmpty()) return@LaunchedEffect
        delay(650L)
        flushSession(
            targetSession = session,
            resolvedTemplateProvider = { latestSelectedRawTemplate },
            forceOverwriteFields = emptySet(),
        )
    }

    // Persist unconfirmed draft & deliver current snapshot to the original draftId on backgrounding.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) {
        bookController.flushAllPendingOnLeave()
        val capturedSession = session
        if ((capturedSession.dirty || capturedSession.conflictedFields.isNotEmpty()) &&
            capturedSession.hasPersistableInput()
        ) {
            val capturedTemplate = latestSelectedRawTemplate
            val snapshotSeq = capturedSession.editSeq
            val snapshotRev = capturedSession.syncedRevision
            val snapshotOp = capturedSession.pendingUpdateOperationId ?: capturedSession.pendingCreateOperationId
            val snapshotJson = encodeSourceRecoveryPayloadJson(capturedSession.exportRecoveryPayload())
            flushScope.launch {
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

    // Register pre-leave flusher with G1 so tab/style switch and Back deliver snapshot before teardown,
    // and keep onDispose fallback on flushScope for non-G1 disposal paths.
    val registerDraftFlusher = LocalRegisterDistillDraftFlusher.current
    DisposableEffect(registerDraftFlusher, session, bookController) {
        val capturedSession = session
        val unregister = registerDraftFlusher?.invoke(capturedSession.draftId) {
            bookController.flushAllPendingNow()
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
        onDispose {
            unregister?.invoke()
            bookController.cancelImport()
            bookController.flushAllPendingOnLeave()
            if ((capturedSession.dirty || capturedSession.conflictedFields.isNotEmpty()) &&
                capturedSession.hasPersistableInput()
            ) {
                val capturedTemplate = latestSelectedRawTemplate
                val snapshotSeq = capturedSession.editSeq
                val snapshotRev = capturedSession.syncedRevision
                val snapshotOp = capturedSession.pendingUpdateOperationId ?: capturedSession.pendingCreateOperationId
                val snapshotJson = encodeSourceRecoveryPayloadJson(capturedSession.exportRecoveryPayload())
                flushScope.launch {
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
    }

    var bookAutoName by remember(draftId) { mutableStateOf<String?>(null) }

    suspend fun ensureStyleReadyForMaterial(suggestedName: String): Pair<String, Boolean>? {
        val wasNameBlank = session.name.isBlank() || session.name == bookAutoName
        if (wasNameBlank) {
            session.name = suggestedName.substringBeforeLast('.').ifBlank { suggestedName }
            bookAutoName = session.name
            session.markDirty()
        }
        val existingId = session.styleId ?: observedStyleId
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

    // Page-level ActivityResult launchers (never registered inside modal sheets).
    val bookPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        bookTabSelected = true
        bookController.startImport(
            uri = uri,
            append = false,
            ensureStyleReady = ::ensureStyleReadyForMaterial,
            onImportSucceeded = ::onMaterialImportedOrPasted,
        )
    }

    val multiBookPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        bookTabSelected = true
        bookController.startMultiImport(
            uris = uris,
            append = bookController.materials.isNotEmpty(),
            ensureStyleReady = ::ensureStyleReadyForMaterial,
            onImportSucceeded = ::onMaterialImportedOrPasted,
        )
    }

    var pendingPdfOriginalCallback by remember(draftId) { mutableStateOf<((Uri) -> Unit)?>(null) }
    val pdfOriginalPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val cb = pendingPdfOriginalCallback
        pendingPdfOriginalCallback = null
        if (uri != null) cb?.invoke(uri)
    }

    val markdownService: DistillMarkdownService = koinInject()
    var pendingMarkdownSave by remember(draftId) { mutableStateOf<PendingMarkdownSave?>(null) }
    val markdownCreateLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument(DistillMarkdownService.MIME_TYPE),
    ) { uri ->
        val pending = pendingMarkdownSave
        pendingMarkdownSave = null
        if (pending == null) return@rememberLauncherForActivityResult
        if (uri == null) {
            pending.onResult(false)
            return@rememberLauncherForActivityResult
        }
        flushScope.launch(Dispatchers.IO) {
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
                    // Verify the saved document actually contains the streamed UTF-8 bytes.
                    context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                        afd.length < 0 || afd.length == counter.bytesWritten
                    } ?: true
                }.getOrDefault(false)
                withContext(Dispatchers.Main) {
                    pending.onResult(ok)
                    if (ok) {
                        latestOnShowMessage(
                            context.getString(R.string.distill_mat_export_saved_toast, pending.plan.fileName),
                            false,
                            null,
                            null,
                        )
                    } else {
                        latestOnShowMessage(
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
            markdownCreateLauncher.launch(plan.fileName)
        }.onFailure {
            pendingMarkdownSave = null
            onResult(false)
            latestOnShowMessage(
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
        flushScope.launch(Dispatchers.IO) {
            withContext(NonCancellable) {
                val sharedUri = runCatching {
                    val file = markdownService.exportToShareFile(plan)
                    if (!file.isFile || file.length() <= 0L) return@runCatching null
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
                }.getOrNull()
                withContext(Dispatchers.Main) {
                    if (sharedUri == null) {
                        onResult(false)
                        latestOnShowMessage(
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
                            latestOnShowMessage(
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

    var openSamplingSheetTab by remember(draftId) { mutableStateOf<DistillSamplingSheetTab?>(null) }
    var pdfProofreadRequest by remember(draftId) { mutableStateOf<DistillPdfProofreadRequest?>(null) }
    var markdownRefineRequest by remember(draftId) { mutableStateOf<DistillMarkdownRefineRequest?>(null) }
    var aiSelectionRequest by remember(draftId) { mutableStateOf<DistillAiSelectionRequest?>(null) }
    var separateRunSummary by remember(draftId) { mutableStateOf<DistillSeparateRunSummary?>(null) }
    var startConflictMessage by remember(draftId) { mutableStateOf<String?>(null) }
    var pendingSeparateOperationId by remember(draftId) { mutableStateOf<String?>(null) }

    val modelResolution = remember(settings, session.modelConfig, state.config.defaultModel) {
        DistillGeneration.resolveTarget(
            settings = settings,
            styleSelection = session.modelConfig,
            configDefaultSelection = state.config.defaultModel,
        )
    }
    val modelReady = modelResolution is DistillModelResolution.Ready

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
    var consolidate by androidx.compose.runtime.saveable.rememberSaveable(session.draftId) { mutableStateOf(true) }
    val activeMaterials = bookController.activeMaterials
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
        !bookTabSelected && session.sourceField.text.isNotBlank()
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

    val isJobActive = activeJob?.status?.isActive == true
    val canStart = modelReady &&
        hasValidSource &&
        hasValidScope &&
        hasValidTargetBlocks &&
        hasValidBatchOptions &&
        hasValidAssignedBlocks &&
        !blockedByRangeReview &&
        !hasMaterialConflicts &&
        !isJobActive &&
        !jobActionBusy

    val baselineFormat = matchedStyleDetail?.outputFormat ?: selectedRawTemplate.outputFormat
    val writingStyleChangedOnExisting = matchedStyleDetail != null &&
        matchedStyleDetail.blocks.any { it.content.isNotBlank() } &&
        session.outputFormat.requiresReExtractionComparedTo(baselineFormat)

    suspend fun buildConfirmedStartContext(
        opId: String,
        forceNonStream: Boolean,
        selectionWorkId: String?,
        overrideMaterials: List<DistillMaterial>? = null,
        forAiSelection: Boolean = false,
        allowPartialBookIssues: Boolean = false,
    ): DistillAiSelectionStartContext? {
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
                ?: (modelResolution as? DistillModelResolution.Ready)?.target?.selectionSnapshot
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
                defaultConfig = state.config,
                baseRevision = persisted.revision,
                sourceId = firstMat.id,
                sourceVersion = firstMat.revision,
                sourceText = null,
                batchOptions = bookController.effectiveBatchOptions().copy(consolidate = consolidate),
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
                defaultConfig = state.config,
                baseRevision = persisted.revision,
                sourceId = persistedSource!!.id,
                sourceVersion = persistedSource.version,
                sourceText = persistedSource.content,
                batchOptions = DistillBatchOptions(consolidate = consolidate),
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

    fun startNewExtraction(forceNonStream: Boolean = false, selectionWorkId: String? = null) {
        if (jobActionBusy || isJobActive) return
        if (selectionWorkId == null && (!hasValidSource || !hasValidScope || !hasValidTargetBlocks || !hasValidBatchOptions || !hasValidAssignedBlocks || blockedByRangeReview || !modelReady)) return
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

                when (val result = jobService.start(startCtx.startJobParams)) {
                    is DistillJobStartResult.Accepted -> {
                        trackedJobId = result.job.id
                        dismissedJobKey = null
                        session.pendingStartOperationId = null
                    }
                    is DistillJobStartResult.Rejected -> {
                        session.pendingStartOperationId = null
                        if (result.errorCode == DistillErrorCodes.SOURCE_MISMATCH ||
                            result.errorCode == DistillErrorCodes.STYLE_REVISION_CONFLICT
                        ) {
                            startConflictMessage = context.getString(R.string.distill_mat_conflict_start_blocked)
                            bookController.refreshMaterials(startCtx.styleId)
                        } else {
                            onShowMessage(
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
                onShowMessage(saveFailedToast, true, null, null)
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

                val results = jobService.startSeparate(startCtx.startJobParams)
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
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                onShowMessage(saveFailedToast, true, null, null)
            } finally {
                jobActionBusy = false
            }
        }
    }

    /**
     * Explicit user-initiated retry on [priorJob]: forwards ONLY fields actively changed by the
     * user relative to [priorJob] (plus `streamOverride = false` when [forceNonStream] is true),
     * letting C's `retry()` preserve the prior job's frozen source version, selection, blocks,
     * template, supplement, and model verbatim for everything untouched.
     */
    fun launchRetryPriorJob(
        priorJob: DistillJob,
        forceNonStream: Boolean,
        resendUnconfirmed: Boolean = false,
        useFinishedBatches: Boolean = false,
    ) {
        if (jobActionBusy || isJobActive) return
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
                ?: (modelResolution as? DistillModelResolution.Ready)?.target?.selectionSnapshot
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
            effectiveSelectedBlockIds?.takeIf { it.isNotEmpty() }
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
                val result = jobService.retry(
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
                        trackedJobId = result.job.id
                        dismissedJobKey = null
                        session.pendingRetryOperationId = null
                        session.pendingRetryOpSignature = null
                    }
                    is DistillJobStartResult.Rejected -> {
                        session.pendingRetryOperationId = null
                        session.pendingRetryOpSignature = null
                        if (result.errorCode == DistillErrorCodes.BATCH_UNCONFIRMED) {
                            unconfirmedBatchPrompt = UnconfirmedBatchPrompt(
                                job = priorJob,
                                forceNonStream = forceNonStream,
                            )
                        } else {
                            onShowMessage(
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
                onShowMessage(saveFailedToast, true, null, null)
            } finally {
                jobActionBusy = false
            }
        }
    }

    fun retryPriorJob(priorJob: DistillJob, forceNonStream: Boolean) {
        if (jobActionBusy || isJobActive) return
        val currentActives = bookController.activeMaterials
        if (priorJob.status == DistillJobStatus.NEEDS_VERIFICATION ||
            priorJob.sources.size > 1 ||
            currentActives.size > 1
        ) {
            // Unconfirmed or multi-material retries strictly stay on the prior job's frozen snapshot.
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
                    onShowMessage(saveFailedToast, true, null, null)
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
                        !confirmedBook.textAvailable -> onShowMessage(
                            context.getString(R.string.distill_book_text_unavailable),
                            true,
                            null,
                            null,
                        )
                        confirmedBook.rangesNeedReview -> onShowMessage(
                            context.getString(R.string.distill_mat_sample_range_needs_check),
                            true,
                            null,
                            null,
                        )
                        effectiveChars <= 0 -> onShowMessage(
                            context.getString(
                                if (confirmedBook.sampling.mode != DistillSampling.MODE_FULL) R.string.distill_mat_sample_empty_start_hint
                                else R.string.distill_book_no_chapters_selected_hint,
                            ),
                            true,
                            null,
                            null,
                        )
                        !bookController.hasValidBatchOptions() -> onShowMessage(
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
                                onShowMessage(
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
        if (bookController.materials.any { it.id == priorJob.sourceId } && hasValidSource) {
            startNewExtraction(forceNonStream = forceNonStream)
            return
        }
        launchRetryPriorJob(priorJob, forceNonStream)
    }

    fun saveDraftAsIndependentCopy(resolveConflictAfterCopy: Boolean) {
        scope.launch {
            try {
                val baseName = session.name.trim().ifBlank { untitledLabel }
                val copyName = context.getString(R.string.distill_template_duplicate_name, baseName)
                val created = latestOnCreate(
                    session.buildCopyCreateRequest(
                        resolvedTemplate = selectedRawTemplate,
                        copyName = copyName,
                    ),
                )
                if (created != null) {
                    if (resolveConflictAfterCopy && session.conflictedFields.isNotEmpty()) {
                        session.acceptLatestFromConflict(
                            fallbackFormat = state.config.defaultOutputFormat,
                            resolvedTemplate = selectedRawTemplate,
                        )
                        clearRecoveryIfStillClean(session, session.editSeq)
                    }
                    onShowMessage(
                        context.getString(
                            R.string.distill_duplicated_toast,
                            created.name.ifBlank { untitledLabel },
                        ),
                        false,
                        null,
                        null,
                    )
                } else {
                    onShowMessage(saveFailedToast, true, null, null)
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                onShowMessage(saveFailedToast, true, null, null)
            }
        }
    }

    val currentJobKey = activeJob?.let { "${it.id}:${it.attempt}:${it.seq}" }
    val showJobPanel = activeJobSnapshot != null && (activeJobSnapshot.job.status.isActive || currentJobKey != dismissedJobKey)

    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
        Column(modifier = modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // Active / recent job panel at the top when present
                if (showJobPanel && activeJobSnapshot != null) {
                    val snapshotJob = activeJobSnapshot.job
                    val bookChaptersChangedForJob = activeMaterial != null &&
                        snapshotJob.sources.size <= 1 &&
                        snapshotJob.batches.isNotEmpty() &&
                        activeMaterial.id == snapshotJob.sourceId &&
                        (activeMaterial.revision != snapshotJob.sourceVersion ||
                            bookController.hasPendingSelection(activeMaterial.id))
                    val jobBlockTitles = remember(boundTemplate.blocks) {
                        boundTemplate.blocks.associate { it.id to it.title }
                    }
                    JobStatusSnapshotPanel(
                        snapshot = activeJobSnapshot,
                        actionBusy = jobActionBusy,
                        onStop = {
                            if (jobActionBusy) return@JobStatusSnapshotPanel
                            jobActionBusy = true
                            scope.launch {
                                try {
                                    jobService.stop(snapshotJob.id)
                                } finally {
                                    jobActionBusy = false
                                }
                            }
                        },
                        onPause = {
                            if (jobActionBusy) return@JobStatusSnapshotPanel
                            jobActionBusy = true
                            scope.launch {
                                try {
                                    val control = jobService.pause(snapshotJob.id)
                                    if (control is DistillJobControlResult.Updated) {
                                        val pauseNoteRes = if (snapshotJob.batches.isNotEmpty()) {
                                            R.string.distill_batch_pause_note
                                        } else {
                                            R.string.distill_job_pause_single_batch_note
                                        }
                                        onShowMessage(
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
                        },
                        bookChaptersChangedForJob = bookChaptersChangedForJob,
                        isFullTextEligible = snapshotJob.fullTextCompleted,
                        blockTitles = jobBlockTitles,
                        onRetry = {
                            retryPriorJob(snapshotJob, forceNonStream = false)
                        },
                        onRetryNonStream = {
                            retryPriorJob(snapshotJob, forceNonStream = true)
                        },
                        onUseFinishedBatches = {
                            launchRetryPriorJob(
                                priorJob = snapshotJob,
                                forceNonStream = false,
                                resendUnconfirmed = false,
                                useFinishedBatches = true,
                            )
                        },
                        onOpenCandidate = onSwitchToStyle,
                        onCopyText = onCopyText,
                        onDismiss = if (!snapshotJob.status.isActive) {
                            { dismissedJobKey = currentJobKey }
                        } else null,
                    )
                }

                // AI selection live status & trace banner (direct host integration)
                if (observedStyleId != null) {
                    DistillAiSelectionStatusBanner(
                        styleId = observedStyleId,
                        onOpenSelection = { workId ->
                            aiSelectionRequest = DistillAiSelectionRequest(initialWorkId = workId)
                        },
                        onStartExtractionWithWork = { workId ->
                            if (isSeparateMode) {
                                startSeparateExtraction(selectionWorkId = workId)
                            } else {
                                startNewExtraction(selectionWorkId = workId)
                            }
                        },
                        onShowMessage = { text, isError -> onShowMessage(text, isError, null, null) },
                    )
                }

                // Separate extraction child results & partial retry panel
                separateRunSummary?.let { summary ->
                    SeparateExtractionResultsPanel(
                        summary = summary,
                        actionBusy = jobActionBusy,
                        onOpenChildStyle = { childStyleId, childJobId ->
                            onOpenStyle(childStyleId, DistillWorkspaceTab.SOURCE, childJobId)
                        },
                        onRetryFailed = {
                            startSeparateExtraction(retryOnlyFailed = summary)
                        },
                        onDismiss = { separateRunSummary = null },
                    )
                }

                // Stale page / cross-device start conflict banner (preserves edits, zero extra requests)
                startConflictMessage?.let { msg ->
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
                                        startConflictMessage = null
                                        observedStyleId?.let { id ->
                                            scope.launch { bookController.refreshMaterials(id) }
                                        }
                                    },
                                )
                                CliChoiceChip(
                                    label = stringResource(R.string.distill_close),
                                    selected = false,
                                    onClick = { startConflictMessage = null },
                                )
                            }
                        }
                    }
                }

                // Draft save error or conflict banner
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
                                    onClick = {
                                        scope.launch {
                                            flushSession(
                                                targetSession = session,
                                                resolvedTemplateProvider = { latestSelectedRawTemplate },
                                                forceOverwriteFields = emptySet(),
                                            )
                                        }
                                    },
                                )
                                CliChoiceChip(
                                    label = stringResource(R.string.distill_conflict_save_copy),
                                    selected = false,
                                    onClick = { saveDraftAsIndependentCopy(resolveConflictAfterCopy = false) },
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
                                        scope.launch {
                                            flushSession(
                                                targetSession = session,
                                                resolvedTemplateProvider = { latestSelectedRawTemplate },
                                                forceOverwriteFields = fieldsToForce,
                                            )
                                        }
                                    },
                                )
                                CliChoiceChip(
                                    label = stringResource(R.string.distill_conflict_keep_latest),
                                    selected = false,
                                    onClick = {
                                        session.acceptLatestFromConflict(
                                            fallbackFormat = state.config.defaultOutputFormat,
                                            resolvedTemplate = selectedRawTemplate,
                                        )
                                        scope.launch {
                                            clearRecoveryIfStillClean(session, session.editSeq)
                                        }
                                    },
                                )
                                CliChoiceChip(
                                    label = stringResource(R.string.distill_conflict_save_copy),
                                    selected = false,
                                    onClick = { saveDraftAsIndependentCopy(resolveConflictAfterCopy = true) },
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
                                onClick = {
                                    scope.launch {
                                        flushSession(
                                            targetSession = session,
                                            resolvedTemplateProvider = { latestSelectedRawTemplate },
                                            forceOverwriteFields = emptySet(),
                                        )
                                    }
                                },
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

                // 1. Style Name & Pasted Novel Source
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedTextField(
                            value = session.name,
                            onValueChange = {
                                session.name = it
                                session.markDirty()
                            },
                            label = { Text(stringResource(R.string.distill_meta_name)) },
                            placeholder = { Text(stringResource(R.string.distill_source_name_hint)) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth().testTag("distill_source_name"),
                        )

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = stringResource(R.string.distill_source_text_label),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            if (!bookTabSelected) {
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
                                        onClick = {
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
                                        },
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

                        SingleChoiceSegmentedButtonRow(
                            modifier = Modifier.fillMaxWidth().testTag("distill_source_input_mode"),
                        ) {
                            SegmentedButton(
                                selected = !bookTabSelected,
                                onClick = {
                                    if (!bookTabSelected) return@SegmentedButton
                                    bookTabSelected = false
                                    val id = observedStyleId
                                    val activeId = bookController.activeMaterial?.id
                                    if (id != null && activeId != null) {
                                        lastActivatedMaterialId = activeId
                                        scope.launch {
                                            val ok = bookController.activate(id, null)
                                            if (!ok) bookTabSelected = true
                                        }
                                    }
                                },
                                shape = segmentShape(0, 2),
                                modifier = Modifier.testTag("distill_source_mode_paste"),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_book_mode_paste),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            SegmentedButton(
                                selected = bookTabSelected,
                                onClick = {
                                    if (bookTabSelected) return@SegmentedButton
                                    bookTabSelected = true
                                    val id = observedStyleId
                                    val list = bookController.materials
                                    if (id != null && list.isNotEmpty() && bookController.activeMaterial == null) {
                                        val targetId = lastActivatedMaterialId?.takeIf { lid ->
                                            list.any { it.id == lid }
                                        } ?: list.first().id
                                        scope.launch {
                                            bookController.activate(id, targetId)
                                        }
                                    }
                                },
                                shape = segmentShape(1, 2),
                                modifier = Modifier.testTag("distill_source_mode_book"),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_book_mode_import),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        if (bookTabSelected) {
                            BookSourceSection(
                                controller = bookController,
                                targetBlocks = effectiveTargetBlocks,
                                hasLegacyPastedText = session.sourceField.text.isNotBlank(),
                                onPickSingleReplaceFile = { bookPicker.launch(arrayOf("*/*")) },
                                onPickMoreFiles = { multiBookPicker.launch(arrayOf("*/*")) },
                                onPasteNewMaterial = { pasteTitle, pasteContent ->
                                    bookController.pasteAsMaterial(
                                        title = pasteTitle,
                                        text = pasteContent,
                                        ensureStyleReady = ::ensureStyleReadyForMaterial,
                                        onPasted = ::onMaterialImportedOrPasted,
                                    )
                                },
                                onAddLegacyPasteAsMaterial = {
                                    val rawText = session.sourceField.text
                                    if (rawText.isNotBlank()) {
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
                                },
                                onOpenContents = { materialId, focusSection ->
                                    openContentsMaterialId = materialId
                                    openContentsFocusSection = focusSection
                                },
                                onRenameBook = { materialId, title ->
                                    scope.launch {
                                        bookController.renameBook(materialId, title)
                                    }
                                },
                                onChangeCharset = { materialId, charset ->
                                    scope.launch {
                                        bookController.changeCharset(materialId, charset)
                                    }
                                },
                                onOpenPdfProofread = { materialId, initialPage ->
                                    pdfProofreadRequest = DistillPdfProofreadRequest(materialId, initialPage)
                                },
                                onOpenMarkdownRefine = { materialId, mode ->
                                    scope.launch {
                                        bookController.flushSelection(materialId)
                                        markdownRefineRequest = DistillMarkdownRefineRequest(materialId, mode)
                                    }
                                },
                                onOpenSamplingSheet = { tab ->
                                    openSamplingSheetTab = tab
                                },
                                onOpenAiSelection = {
                                    scope.launch {
                                        val readyId = observedStyleId ?: run {
                                            val fallbackName = activeMaterial?.title?.ifBlank { activeMaterial.fileName }
                                                ?: untitledLabel
                                            ensureStyleReadyForMaterial(fallbackName)?.first
                                        }
                                        if (readyId != null) {
                                            aiSelectionRequest = DistillAiSelectionRequest(initialWorkId = null)
                                        }
                                    }
                                },
                                onBatchOptionsChanged = {
                                    session.pendingStartOperationId = null
                                    pendingSeparateOperationId = null
                                },
                            )
                        } else {
                            // BasicTextField preserves exact UTF-16 selection & IME composing ranges without caps or blacklists.
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 140.dp)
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
                                    onValueChange = session::applySourceFieldChange,
                                    textStyle = MaterialTheme.typography.bodyMedium.copy(
                                        color = MaterialTheme.colorScheme.onSurface,
                                    ),
                                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                                    minLines = 6,
                                    maxLines = 14,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("distill_source_input"),
                                )
                            }

                            // Explicit action to copy legacy pasted text into multi-material list while keeping the original draft
                            if (session.sourceField.text.isNotBlank()) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End,
                                ) {
                                    TextButton(
                                        onClick = {
                                            val rawText = session.sourceField.text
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
                                        },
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

                            // Scope selector: Full text vs Continuous Selection (independent from block selection)
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = stringResource(R.string.distill_source_scope_label),
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                                    SegmentedButton(
                                        selected = session.scopeMode == DistillExtractScopeMode.FULL,
                                        onClick = {
                                            session.scopeMode = DistillExtractScopeMode.FULL
                                            session.markRetryEdited(SourceRetryEditField.SELECTION)
                                            session.markDirty()
                                        },
                                        shape = segmentShape(0, 2),
                                        modifier = Modifier.testTag("distill_scope_full"),
                                    ) {
                                        Text(stringResource(R.string.distill_source_scope_full))
                                    }
                                    SegmentedButton(
                                        selected = session.scopeMode == DistillExtractScopeMode.SELECTION,
                                        onClick = {
                                            session.scopeMode = DistillExtractScopeMode.SELECTION
                                            if (!session.sourceField.selection.collapsed) {
                                                session.pinCurrentSelection()
                                            } else {
                                                session.markRetryEdited(SourceRetryEditField.SELECTION)
                                                session.markDirty()
                                            }
                                        },
                                        shape = segmentShape(1, 2),
                                        modifier = Modifier.testTag("distill_scope_selection"),
                                    ) {
                                        Text(stringResource(R.string.distill_source_scope_selection))
                                    }
                                }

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
                    }
                }

                // 2. Output Target Mode: Full vs Partial (independent from Scope)
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_source_target_label),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                            SegmentedButton(
                                selected = session.targetMode == DistillExtractTargetMode.FULL,
                                onClick = {
                                    session.targetMode = DistillExtractTargetMode.FULL
                                    session.markRetryEdited(SourceRetryEditField.TARGET_BLOCKS)
                                    session.markDirty()
                                },
                                shape = segmentShape(0, 2),
                                modifier = Modifier.testTag("distill_target_full"),
                            ) {
                                Text(stringResource(R.string.distill_source_target_full))
                            }
                            SegmentedButton(
                                selected = session.targetMode == DistillExtractTargetMode.PARTIAL,
                                onClick = {
                                    session.targetMode = DistillExtractTargetMode.PARTIAL
                                    if (session.selectedBlockIds.isEmpty()) {
                                        session.selectedBlockIds = boundTemplate.blocks
                                            .filter { it.enabled }
                                            .map { it.id }
                                            .toSet()
                                    }
                                    session.markRetryEdited(SourceRetryEditField.TARGET_BLOCKS)
                                    session.markDirty()
                                },
                                shape = segmentShape(1, 2),
                                modifier = Modifier.testTag("distill_target_partial"),
                            ) {
                                Text(stringResource(R.string.distill_source_target_partial))
                            }
                        }

                        if (session.targetMode == DistillExtractTargetMode.PARTIAL) {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Text(
                                        text = stringResource(
                                            R.string.distill_source_selected_blocks_count,
                                            session.selectedBlockIds.count { id -> boundTemplate.blocks.any { it.id == id } },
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

                                // Strictly keyed by immutable block.id so duplicate titles stay separate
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
                                                label = stringResource(
                                                    effectiveTier.labelRes,
                                                ),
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
                    }
                }

                // 3. Template, Output Format, Supplement & Dual Preview
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = stringResource(R.string.distill_source_template_label),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                TextButton(
                                    onClick = {
                                        templateConflict = null
                                        templateEditorOpenConfig = state.config
                                        showTemplateEditor = true
                                    },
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
                                TextButton(
                                    onClick = onOpenSettings,
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                    modifier = Modifier.testTag("distill_source_open_settings"),
                                ) {
                                    Icon(HugeIcons.Settings02, null, modifier = Modifier.size(14.dp))
                                    Text(
                                        text = stringResource(R.string.distill_settings_title),
                                        style = MaterialTheme.typography.labelSmall,
                                        modifier = Modifier.padding(start = 3.dp),
                                    )
                                }
                            }
                        }

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            allTemplates.forEach { tmpl ->
                                val label = when (tmpl.id) {
                                    DistillTemplate.BUILTIN_BRIEF_ID -> stringResource(R.string.distill_template_brief)
                                    DistillTemplate.BUILTIN_DETAILED_ID -> stringResource(R.string.distill_template_detailed)
                                    DistillTemplate.BUILTIN_PROFESSIONAL_ID -> stringResource(R.string.distill_template_professional)
                                    else -> tmpl.name
                                }
                                CliChoiceChip(
                                    label = label,
                                    selected = tmpl.id == selectedRawTemplate.id,
                                    onClick = {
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
                                    },
                                    modifier = Modifier.testTag("distill_source_template_${tmpl.id}"),
                                )
                            }
                        }

                        if (boundTemplate.tier == DistillTier.PROFESSIONAL) {
                            val targets = effectiveTargetBlocks.filter { session.targetMode == DistillExtractTargetMode.PARTIAL || it.enabled }
                            val options = bookController.effectiveBatchOptions()
                            val requests = remember(
                                targets, participatingMaterials, isAssignedMode, isSeparateMode, options,
                                bookController.capacity, bookController.selectionRevisionToken, consolidate,
                            ) {
                                val limit = bookController.capacity?.availableTokens?.takeIf { it > 0 }
                                val counts = participatingMaterials.associateWith { mat ->
                                    val selected = bookController.selectedSetFor(mat)
                                    val ranges = effectiveRangesForMaterial(mat, selected, taskSamplingActive = anyActiveSamplingMode)
                                    val tokens = estimateTokensForRanges(mat, ranges)
                                    val manual = estimateManualBatchCount(
                                        mat.sections, selected, options.tokensPerBatch, options.chaptersPerBatch, ranges,
                                    )
                                    tokens to (manual ?: 0)
                                }
                                val runs = if (isSeparateMode) participatingMaterials.map { listOf(it) } else listOf(participatingMaterials)
                                runs.sumOf { materials ->
                                    var covered = 0
                                    val calls = targets.sumOf { block ->
                                        val sources = if (isAssignedMode) materials.filter {
                                            block.id in bookController.effectiveBlockIdsFor(it)
                                        } else materials
                                        if (isAssignedMode && sources.isEmpty()) 0 else {
                                            covered++
                                            val tokens = sources.sumOf { counts.getValue(it).first.toLong() }
                                            val batches = when (options.mode) {
                                                DistillBatchMode.SINGLE -> 0
                                                DistillBatchMode.MANUAL -> sources.sumOf { counts.getValue(it).second }
                                                DistillBatchMode.AUTO -> if (limit != null && tokens > limit) {
                                                    ((tokens + limit - 1) / limit).toInt()
                                                } else 0
                                            }
                                            1 + if (batches > 1) batches else 0
                                        }
                                    }
                                    calls + if (covered > 1 && consolidate) 1 else 0
                                }
                            }
                            if (targets.size > 1) {
                                CliChoiceChip(
                                    label = stringResource(R.string.distill_consolidate),
                                    selected = consolidate,
                                    onClick = { consolidate = !consolidate },
                                )
                            }
                            Text(stringResource(R.string.distill_request_estimate, requests), style = MaterialTheme.typography.bodySmall)
                        }

                        // Compact output format toggle (local instant preview; never auto-runs model)
                        Surface(
                            onClick = { formatSectionExpanded = !formatSectionExpanded },
                            shape = MaterialTheme.shapes.small,
                            color = MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth().testTag("distill_source_toggle_format"),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = stringResource(R.string.distill_template_tab_format),
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Medium,
                                    )
                                    Text(
                                        text = distillFormatCompactSummary(session.outputFormat),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Text(
                                    text = stringResource(
                                        if (formatSectionExpanded) R.string.distill_collapse_card
                                        else R.string.distill_expand_card,
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }

                        if (formatSectionExpanded) {
                            TemplateFormatEditorSection(
                                format = session.outputFormat,
                                onFormatChange = { next ->
                                    session.outputFormat = next
                                    session.markDirty()
                                },
                                showReExtractionHint = writingStyleChangedOnExisting,
                                onRequestReExtract = if (canStart) {
                                    { startNewExtraction() }
                                } else null,
                            )
                        }

                        // Temporary supplement requirement + "Save as Template"
                        OutlinedTextField(
                            value = session.supplementText,
                            onValueChange = {
                                session.supplementText = it
                                session.markRetryEdited(SourceRetryEditField.SUPPLEMENT)
                                session.markDirty()
                            },
                            label = { Text(stringResource(R.string.distill_source_supplement_label)) },
                            placeholder = { Text(stringResource(R.string.distill_source_supplement_hint)) },
                            minLines = 2,
                            maxLines = 6,
                            modifier = Modifier.fillMaxWidth().testTag("distill_source_supplement"),
                        )

                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedButton(
                                onClick = {
                                    previewInitialTab = DistillPreviewTab.TO_MODEL
                                    showPreviewSheet = true
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                modifier = Modifier.testTag("distill_source_preview_model"),
                            ) {
                                Icon(HugeIcons.Eye, null, modifier = Modifier.size(15.dp))
                                Text(
                                    text = stringResource(R.string.distill_preview_to_distill_model),
                                    modifier = Modifier.padding(start = 5.dp),
                                )
                            }
                            OutlinedButton(
                                onClick = {
                                    previewInitialTab = DistillPreviewTab.TO_ASSISTANT
                                    showPreviewSheet = true
                                },
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                modifier = Modifier.testTag("distill_source_preview_assistant"),
                            ) {
                                Icon(HugeIcons.Eye, null, modifier = Modifier.size(15.dp))
                                Text(
                                    text = stringResource(R.string.distill_preview_to_assistant),
                                    modifier = Modifier.padding(start = 5.dp),
                                )
                            }
                            if (session.supplementText.isNotBlank() ||
                                session.outputFormat != selectedRawTemplate.outputFormat ||
                                session.blockRunOverrides.isNotEmpty()
                            ) {
                                OutlinedButton(
                                    onClick = { showSaveAsTemplateDialog = true },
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
                    }
                }

                // 4. Model, Provider, Thinking Effort & Stream Override
                Card(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_source_model_label),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                        SourceModelPickerContent(
                            settings = settings,
                            selection = session.modelConfig,
                            configDefault = state.config.defaultModel,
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
                            onOpenProviders = onOpenProviders,
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

            // Bottom action bar: manual style authoring shortcut + primary Start / Re-extract button
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                val blockedHint = when {
                    hasMaterialConflicts -> stringResource(R.string.distill_mat_conflict_banner_title)
                    usingBook && (if (isSeparateMode) !anyActiveMaterialTextAvailable else !allActiveMaterialsTextAvailable) ->
                        stringResource(R.string.distill_book_text_unavailable)
                    blockedByRangeReview -> stringResource(R.string.distill_mat_sample_range_needs_check)
                    usingBook && !hasValidAssignedBlocks -> stringResource(R.string.distill_mat_assigned_empty_hint)
                    usingBook && activeMaterialEffectiveChars <= 0 && anyActiveSamplingMode ->
                        stringResource(R.string.distill_mat_sample_empty_start_hint)
                    usingBook && activeMaterialEffectiveChars <= 0 -> stringResource(R.string.distill_book_no_chapters_selected_hint)
                    usingBook && !hasValidBatchOptions -> stringResource(R.string.distill_batch_manual_require_one)
                    !usingBook && bookTabSelected && bookController.materials.isNotEmpty() ->
                        stringResource(R.string.distill_mat_none_active_hint)
                    !usingBook && bookTabSelected -> stringResource(R.string.distill_book_choose_book_hint)
                    !hasValidSource -> stringResource(R.string.distill_source_empty_hint)
                    !hasValidScope -> stringResource(R.string.distill_source_selection_required_hint)
                    !hasValidTargetBlocks -> stringResource(R.string.distill_job_error_no_target_blocks)
                    else -> null
                }
                if (blockedHint != null && !isJobActive) {
                    Text(
                        text = blockedHint,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = {
                            scope.launch {
                                if (session.dirty && session.hasPersistableInput()) {
                                    flushSession(
                                        targetSession = session,
                                        resolvedTemplateProvider = { latestSelectedRawTemplate },
                                        forceOverwriteFields = emptySet(),
                                    )
                                }
                                onSwitchToStyle()
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier.testTag("distill_source_switch_manual"),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_source_go_manual),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }

                    val isReExtract = matchedStyleDetail?.blocks?.any { it.content.isNotBlank() } == true
                    Button(
                        onClick = {
                            if (isSeparateMode) {
                                startSeparateExtraction()
                            } else {
                                startNewExtraction()
                            }
                        },
                        enabled = canStart,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("distill_source_start"),
                    ) {
                        if (isJobActive || jobActionBusy) {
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
                                text = when {
                                    isSeparateMode -> stringResource(
                                        R.string.distill_mat_start_separate,
                                        activeMaterials.size,
                                    )
                                    isReExtract -> stringResource(R.string.distill_source_restart)
                                    else -> stringResource(R.string.distill_start)
                                },
                                modifier = Modifier.padding(start = 6.dp),
                                maxLines = 1,
                            )
                        }
                    }
                }
            }
        }
    }

    var bookPreviewExcerpt by remember(draftId) { mutableStateOf<BookPreviewExcerpt?>(null) }
    var bookPreviewLoading by remember(draftId) { mutableStateOf(false) }
    LaunchedEffect(
        showPreviewSheet,
        participatingMaterials,
        anyActiveSamplingMode,
        bookController.selectionRevisionToken,
    ) {
        if (!showPreviewSheet || participatingMaterials.isEmpty()) {
            bookPreviewExcerpt = null
            bookPreviewLoading = false
            return@LaunchedEffect
        }
        bookPreviewLoading = true
        bookPreviewExcerpt = runCatching {
            loadMaterialsPreviewExcerpt(
                materialService = materialService,
                activeMaterials = participatingMaterials,
                selectedByMaterial = { bookController.selectedSetFor(it) },
                taskSamplingActive = anyActiveSamplingMode,
            )
        }.getOrNull()
        bookPreviewLoading = false
    }

    if (showPreviewSheet) {
        val previewEffectiveMaterials = participatingMaterials.filter { mat ->
            effectiveRangesForMaterial(
                mat,
                bookController.selectedSetFor(mat),
                taskSamplingActive = anyActiveSamplingMode,
            ).isNotEmpty()
        }
        val previewIsBookExcerpt = activeMaterials.isNotEmpty() && (
            anyActiveSamplingMode ||
                participatingMaterials.any { mat ->
                    val selSet = bookController.selectedSetFor(mat)
                    mat.excluded.isNotEmpty() ||
                        mat.sections.withIndex().any { (idx, sec) ->
                            idx !in selSet && !sec.supplement && sec.end > sec.start
                        }
                }
            )
        val previewTitleSources = previewEffectiveMaterials.ifEmpty { participatingMaterials }
        val previewBookTitle = when {
            previewTitleSources.size == 1 -> previewTitleSources.first().title.takeIf { it.isNotBlank() }
                ?: session.name.trim().takeIf { it.isNotEmpty() }
            previewTitleSources.size > 1 -> previewTitleSources.joinToString(" / ") { it.title.ifBlank { it.fileName } }
            else -> session.name.trim().takeIf { it.isNotEmpty() }
        }
        TemplateDualPreviewSheet(
            template = boundTemplate,
            builtIns = builtIns,
            sourceText = if (activeMaterials.isNotEmpty()) bookPreviewExcerpt?.text.orEmpty() else session.sourceField.text,
            sourceTitle = previewBookTitle,
            selection = if (activeMaterials.isEmpty() && session.scopeMode == DistillExtractScopeMode.SELECTION) session.pinnedSelection else null,
            isSelectionScope = activeMaterials.isEmpty() && session.scopeMode == DistillExtractScopeMode.SELECTION,
            isExcerpt = previewIsBookExcerpt,
            sourceBeginningOnly = activeMaterials.isNotEmpty() && bookPreviewExcerpt?.truncated == true,
            sourceLoading = activeMaterials.isNotEmpty() && bookPreviewLoading,
            selectedBlockIds = effectiveSelectedBlockIds,
            outputFormatOverride = session.outputFormat,
            blockRunOverrides = session.blockRunOverrides,
            customInstruction = DistillPrompt.instructions(session.supplementText, state.config.enabledHabitReference),
            currentStyleBlocks = matchedStyleDetail?.blocks?.map { it.toFormatInput() }.orEmpty(),
            requiresReExtraction = writingStyleChangedOnExisting,
            onTriggerReExtract = if (canStart) {
                {
                    showPreviewSheet = false
                    if (isSeparateMode) startSeparateExtraction() else startNewExtraction()
                }
            } else null,
            onCopyText = onCopyText,
            onDismiss = { showPreviewSheet = false },
            initialTab = previewInitialTab,
        )
    }

    val contentsMaterial = openContentsMaterialId?.let { bookController.findMaterial(it) }
    if (contentsMaterial != null) {
        BookContentsSheet(
            material = contentsMaterial,
            controller = bookController,
            initialFocusSection = openContentsFocusSection,
            onOpenPdfProofread = { matId, page ->
                openContentsMaterialId = null
                openContentsFocusSection = null
                pdfProofreadRequest = DistillPdfProofreadRequest(matId, page)
            },
            onOpenMarkdownRefine = { matId, mode ->
                openContentsMaterialId = null
                openContentsFocusSection = null
                scope.launch {
                    bookController.flushSelection(matId)
                    markdownRefineRequest = DistillMarkdownRefineRequest(matId, mode)
                }
            },
            onOpenSamplingSheet = { tab ->
                openContentsMaterialId = null
                openContentsFocusSection = null
                openSamplingSheetTab = tab
            },
            onDismiss = {
                openContentsMaterialId = null
                openContentsFocusSection = null
            },
        )
    }

    openSamplingSheetTab?.let { tab ->
        DistillSamplingSheet(
            activeMaterials = activeMaterials,
            controller = bookController,
            initialTab = tab,
            onOpenBookForManualPick = { matId ->
                openSamplingSheetTab = null
                openContentsMaterialId = matId
                openContentsFocusSection = null
            },
            onDismiss = { openSamplingSheetTab = null },
        )
    }

    // Direct host mounts for the three independent feature sheets (see docs/提炼-2026-12-26/手机接入.md)
    pdfProofreadRequest?.let { req ->
        val pdfMat = bookController.findMaterial(req.materialId)
        if (pdfMat != null) {
            DistillPdfProofreadSheet(
                material = pdfMat,
                initialPage = req.initialPage,
                onMaterialUpdated = { updated -> bookController.recordExternalUpdate(updated) },
                onPickOriginalFile = { onPicked ->
                    pendingPdfOriginalCallback = onPicked
                    pdfOriginalPicker.launch(arrayOf("application/pdf", "*/*"))
                },
                onCopyText = onCopyText,
                onShowMessage = { text, isError -> onShowMessage(text, isError, null, null) },
                onDismiss = { pdfProofreadRequest = null },
            )
        } else {
            pdfProofreadRequest = null
        }
    }

    markdownRefineRequest?.let { req ->
        val refineMat = bookController.findMaterial(req.materialId)
        val styleIdForSheet = observedStyleId
        if (refineMat != null && styleIdForSheet != null) {
            DistillMarkdownRefineSheet(
                styleId = styleIdForSheet,
                material = refineMat,
                selectedSectionIndices = bookController.selectedSetFor(refineMat),
                initialMode = req.initialMode,
                settings = settings,
                defaultModel = session.modelConfig ?: state.config.defaultModel,
                onSaveMarkdownDocument = ::launchSaveMarkdownDocument,
                onShareMarkdownDocument = ::launchShareMarkdownDocument,
                onMaterialUpdated = { updated -> bookController.recordExternalUpdate(updated) },
                onOpenProviders = onOpenProviders,
                onCopyText = onCopyText,
                onShowMessage = { text, isError -> onShowMessage(text, isError, null, null) },
                onDismiss = { markdownRefineRequest = null },
            )
        } else {
            markdownRefineRequest = null
        }
    }

    aiSelectionRequest?.let { req ->
        val styleIdForSheet = observedStyleId
        if (styleIdForSheet != null) {
            val hostMode = if (activeMaterials.size >= 2) {
                bookController.multiMaterialMode.wireValue
            } else {
                "combined"
            }
            DistillAiSelectionSheet(
                styleId = styleIdForSheet,
                materials = activeMaterials,
                materialMode = hostMode,
                targetBlocks = effectiveTargetBlocks,
                extractionModel = session.modelConfig ?: state.config.defaultModel,
                settings = settings,
                initialWorkId = req.initialWorkId,
                onFlushBeforeStart = {
                    buildConfirmedStartContext(
                        opId = Uuid.random().toString(),
                        forceNonStream = false,
                        selectionWorkId = null,
                        forAiSelection = true,
                    )
                },
                onStartExtractionWithWork = { selectionWorkId ->
                    aiSelectionRequest = null
                    if (isSeparateMode) {
                        startSeparateExtraction(selectionWorkId = selectionWorkId)
                    } else {
                        startNewExtraction(selectionWorkId = selectionWorkId)
                    }
                },
                onDownstreamJobStarted = { startedJobId, targetStyleId ->
                    aiSelectionRequest = null
                    if (targetStyleId == draftId) {
                        trackedJobId = startedJobId
                        dismissedJobKey = null
                    } else {
                        onOpenStyle(targetStyleId, DistillWorkspaceTab.SOURCE, startedJobId)
                    }
                },
                onOpenProviders = onOpenProviders,
                onCopyText = onCopyText,
                onShowMessage = { text, isError -> onShowMessage(text, isError, null, null) },
                onDismiss = { aiSelectionRequest = null },
            )
        } else {
            aiSelectionRequest = null
        }
    }

    if (showTemplateEditor) {
        TemplateEditorSheet(
            template = selectedRawTemplate,
            builtIns = builtIns,
            isDefault = selectedRawTemplate.id == state.config.defaultTemplateId,
            saving = templateSaving,
            conflict = templateConflict,
            sourceTextForPreview = if (session.scopeMode == DistillExtractScopeMode.SELECTION &&
                session.pinnedSelection != null
            ) {
                DistillPrompt.sliceSourceText(session.sourceField.text, session.pinnedSelection)
            } else {
                session.sourceField.text
            },
            currentStyleBlocksForPreview = matchedStyleDetail?.blocks?.map { it.toFormatInput() }.orEmpty(),
            onSave = { draft, base, forceOverwrite ->
                if (templateSaving) return@TemplateEditorSheet
                templateSaving = true
                scope.launch {
                    try {
                        val req = DistillTemplateSaveRequest(
                            template = draft,
                            baseRevision = base.revision,
                            baseTemplate = base,
                            forceOverwrite = forceOverwrite,
                        )
                        when (val result = onSaveTemplate(req)) {
                            is DistillTemplateSaveResult.Saved -> {
                                templateConflict = null
                                showTemplateEditor = false
                                session.templateId = result.template.id
                                session.explicitTemplateChanged = true
                                session.outputFormat = result.template.outputFormat
                                session.invalidatePendingCreatePlan()
                                session.markDirty()
                                onShowMessage(savedToast, false, null, null)
                            }
                            is DistillTemplateSaveResult.Conflict -> {
                                templateConflict = result
                            }
                            is DistillTemplateSaveResult.BuiltInReadOnly -> {
                                onShowMessage(saveFailedToast, true, null, null)
                            }
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        onShowMessage(saveFailedToast, true, null, null)
                    } finally {
                        templateSaving = false
                    }
                }
            },
            onDuplicate = { duplicated ->
                if (templateSaving) return@TemplateEditorSheet
                templateSaving = true
                scope.launch {
                    try {
                        when (val result = onSaveTemplate(DistillTemplateSaveRequest(template = duplicated, baseRevision = null))) {
                            is DistillTemplateSaveResult.Saved -> {
                                templateConflict = null
                                session.templateId = result.template.id
                                session.explicitTemplateChanged = true
                                session.outputFormat = result.template.outputFormat
                                session.invalidatePendingCreatePlan()
                                session.markDirty()
                                onShowMessage(savedToast, false, null, null)
                            }
                            is DistillTemplateSaveResult.Conflict -> {
                                templateConflict = result
                            }
                            is DistillTemplateSaveResult.BuiltInReadOnly -> {
                                onShowMessage(saveFailedToast, true, null, null)
                            }
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        onShowMessage(saveFailedToast, true, null, null)
                    } finally {
                        templateSaving = false
                    }
                }
            },
            onDelete = { toDelete ->
                if (templateSaving) return@TemplateEditorSheet
                templateSaving = true
                scope.launch {
                    try {
                        if (onDeleteTemplate(toDelete.id)) {
                            showTemplateEditor = false
                            templateConflict = null
                            if (session.templateId == toDelete.id) {
                                session.templateId = DistillTemplate.BUILTIN_BRIEF_ID
                                session.explicitTemplateChanged = true
                                session.invalidatePendingCreatePlan()
                                session.markDirty()
                            }
                            onShowMessage(
                                context.getString(R.string.distill_deleted_toast, toDelete.name),
                                false,
                                undoLabel,
                            ) {
                                scope.launch { onRestoreDeletedTemplate(toDelete.id) }
                            }
                        } else {
                            onShowMessage(saveFailedToast, true, null, null)
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        onShowMessage(saveFailedToast, true, null, null)
                    } finally {
                        templateSaving = false
                    }
                }
            },
            onSetDefault = { id ->
                val baseConfig = templateEditorOpenConfig
                scope.launch {
                    try {
                        when (val res = onSetDefaultTemplate(baseConfig, id)) {
                            is DistillConfigUpdateResult.Applied -> {
                                templateEditorOpenConfig = res.config
                                onShowMessage(savedToast, false, null, null)
                            }
                            is DistillConfigUpdateResult.PartialConflict -> {
                                onShowMessage(conflictToast, true, null, null)
                            }
                            null -> {
                                onShowMessage(saveFailedToast, true, null, null)
                            }
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (_: Exception) {
                        onShowMessage(saveFailedToast, true, null, null)
                    }
                }
            },
            onClearConflict = { templateConflict = null },
            onCopyText = onCopyText,
            onDismiss = {
                templateConflict = null
                showTemplateEditor = false
            },
        )
    }

    unconfirmedBatchPrompt?.let { prompt ->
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

        val dialogTitle = when {
            !isBatchJob -> stringResource(R.string.distill_mat_job_unconfirmed_single_title)
            isSynthesisUnconfirmed -> stringResource(R.string.distill_mat_job_unconfirmed_synthesis_title)
            else -> stringResource(R.string.distill_batch_unconfirmed_title)
        }
        val dialogMessage = when {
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

        AlertDialog(
            onDismissRequest = { unconfirmedBatchPrompt = null },
            title = { Text(dialogTitle) },
            text = {
                Text(
                    text = dialogMessage,
                    style = MaterialTheme.typography.bodyMedium,
                )
            },
            confirmButton = {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(
                        onClick = {
                            unconfirmedBatchPrompt = null
                            launchRetryPriorJob(
                                priorJob = prompt.job,
                                forceNonStream = prompt.forceNonStream,
                                resendUnconfirmed = true,
                                useFinishedBatches = false,
                            )
                        },
                        modifier = Modifier.testTag("distill_batch_unconfirmed_resend"),
                    ) {
                        Text(confirmButtonLabel)
                    }
                    if (doneCount in 1 until batches.size) {
                        OutlinedButton(
                            onClick = {
                                unconfirmedBatchPrompt = null
                                launchRetryPriorJob(
                                    priorJob = prompt.job,
                                    forceNonStream = prompt.forceNonStream,
                                    resendUnconfirmed = false,
                                    useFinishedBatches = true,
                                )
                            },
                            modifier = Modifier.testTag("distill_batch_unconfirmed_use_finished"),
                        ) {
                            Text(stringResource(R.string.distill_batch_use_finished))
                        }
                    }
                    TextButton(
                        onClick = { unconfirmedBatchPrompt = null },
                        modifier = Modifier.testTag("distill_batch_unconfirmed_cancel"),
                    ) {
                        Text(stringResource(R.string.distill_cancel))
                    }
                }
            },
        )
    }

    if (showSaveAsTemplateDialog) {
        val suggestedName = context.getString(R.string.distill_template_duplicate_name, selectedRawTemplate.name)
        SaveSupplementAsTemplateDialog(
            initialName = suggestedName,
            onConfirm = { newName ->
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
                            candidate = candidate.withBlockTier(blockId, tier, builtIns)
                        }
                        runOverride.promptOverride?.let { prompt ->
                            candidate = candidate.withBlockPrompt(blockId, prompt)
                        }
                        runOverride.formatOverride?.let { fmt ->
                            candidate = candidate.withBlockFormatOverride(blockId, fmt)
                        }
                    }
                    when (val res = onSaveTemplate(DistillTemplateSaveRequest(template = candidate, baseRevision = null))) {
                        is DistillTemplateSaveResult.Saved -> {
                            session.templateId = res.template.id
                            session.explicitTemplateChanged = true
                            session.supplementText = ""
                            session.blockRunOverrides = emptyMap()
                            session.invalidatePendingCreatePlan()
                            session.markDirty()
                            onShowMessage(savedToast, false, null, null)
                        }
                        else -> onShowMessage(saveFailedToast, true, null, null)
                    }
                }
            },
            onDismiss = { showSaveAsTemplateDialog = false },
        )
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
        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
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

private data class UnconfirmedBatchPrompt(
    val job: DistillJob,
    val forceNonStream: Boolean,
)

private data class PendingMarkdownSave(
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
                    modifier = Modifier.size(28.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.Cancel01,
                        contentDescription = stringResource(R.string.distill_close),
                        modifier = Modifier.size(15.dp),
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
private fun SaveSupplementAsTemplateDialog(
    initialName: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var name by remember(initialName) { mutableStateOf(initialName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.distill_source_save_as_template)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.distill_source_save_as_template_desc),
                    style = MaterialTheme.typography.bodySmall,
                )
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.distill_meta_name)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("distill_save_as_template_name"),
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(name) },
                enabled = name.isNotBlank(),
                modifier = Modifier.testTag("distill_save_as_template_confirm"),
            ) {
                Text(stringResource(R.string.distill_save))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.distill_cancel))
            }
        },
    )
}
