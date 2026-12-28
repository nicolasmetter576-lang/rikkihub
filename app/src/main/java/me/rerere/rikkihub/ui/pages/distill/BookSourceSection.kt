package me.rerere.rikkihub.ui.pages.distill

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.document.book.BookReadException
import me.rerere.document.book.BookReadFailure
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowDown01
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Book02
import me.rerere.hugeicons.stroke.BookOpen01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Clipboard
import me.rerere.hugeicons.stroke.Delete02
import me.rerere.hugeicons.stroke.Eye
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.FloppyDisk
import me.rerere.hugeicons.stroke.LanguageCircle
import me.rerere.hugeicons.stroke.MinusSign
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.PencilEdit01
import me.rerere.hugeicons.stroke.Sparkles
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.Tick02
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillBatchMode
import me.rerere.rikkihub.data.distill.DistillBatchOptions
import me.rerere.rikkihub.data.distill.DistillCapacity
import me.rerere.rikkihub.data.distill.DistillMaterial
import me.rerere.rikkihub.data.distill.DistillMaterialEdit
import me.rerere.rikkihub.data.distill.DistillMaterialIssue
import me.rerere.rikkihub.data.distill.DistillMaterialIssueKind
import me.rerere.rikkihub.data.distill.DistillMaterialResult
import me.rerere.rikkihub.data.distill.DistillMaterialSection
import me.rerere.rikkihub.data.distill.DistillMaterialService
import me.rerere.rikkihub.data.distill.DistillPdfService
import me.rerere.rikkihub.data.distill.DistillSampling
import me.rerere.rikkihub.data.distill.DistillTemplateBlock
import me.rerere.rikkihub.data.distill.DistillTextRange
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.inputSurface
import me.rerere.rikkihub.ui.components.ui.keySurface
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.LocalFinishes
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import org.koin.compose.koinInject
import java.text.NumberFormat
import java.util.Locale
import kotlin.uuid.Uuid

internal const val BOOK_PREVIEW_MAX_CHARS = 20_000
private const val SELECTION_DEBOUNCE_MS = 300L

internal sealed interface BookImportState {
    data object Idle : BookImportState
    data class Importing(
        val fileName: String,
        val currentIndex: Int = 1,
        val totalCount: Int = 1,
    ) : BookImportState
}

internal data class BookImportFailureItem(
    val id: String = Uuid.random().toString(),
    val fileName: String,
    val failure: BookReadFailure?,
)

internal data class BookMaterialConflict(
    val materialId: String,
    val serverLatest: DistillMaterial,
    val pendingEdit: DistillMaterialEdit? = null,
    val pendingSelection: Set<Int>? = null,
)

internal data class BookPreviewExcerpt(
    val text: String,
    val truncated: Boolean,
)

internal class BookSourceUiState {
    var multiMaterialMode: DistillMultiMaterialMode by mutableStateOf(DistillMultiMaterialMode.COMBINED)
    var batchMode: DistillBatchMode by mutableStateOf(DistillBatchMode.AUTO)
    var manualTokensInput: String by mutableStateOf("")
    var manualChaptersInput: String by mutableStateOf("")
    var pendingSamplingOpen: Boolean by mutableStateOf(false)
    /** The user picked "full text" even though an AI pick is still waiting. */
    var fullScopeChosen: Boolean by mutableStateOf(false)
    var pendingSamplingMode: String by mutableStateOf(DistillSampling.MODE_UNIFORM)
    var pendingSamplingCountInput: String by mutableStateOf(DEFAULT_SAMPLING_COUNT.toString())
    var pendingSamplingLengthInput: String by mutableStateOf(DEFAULT_SAMPLING_LENGTH.toString())
}

internal class BookSourceController(
    private val context: Context,
    val materialService: DistillMaterialService,
    private val scope: CoroutineScope,
    private val flushScope: CoroutineScope,
    private val onShowMessage: (text: String, isError: Boolean, undoLabel: String?, onUndo: (() -> Unit)?) -> Unit,
    val uiState: BookSourceUiState = BookSourceUiState(),
) {
    private var observedMaterials: List<DistillMaterial> by mutableStateOf(emptyList())
    private var confirmedById: Map<String, DistillMaterial> by mutableStateOf(emptyMap())
    private var optimisticSelections: Map<String, Set<Int>> by mutableStateOf(emptyMap())
    private var optimisticBlockIds: Map<String, List<String>> by mutableStateOf(emptyMap())

    var selectionRevisionToken: Long by mutableLongStateOf(0L)
        private set

    var importState: BookImportState by mutableStateOf(BookImportState.Idle)
        private set
    var importFailures: List<BookImportFailureItem> by mutableStateOf(emptyList())
        private set
    var conflictedMaterials: Map<String, BookMaterialConflict> by mutableStateOf(emptyMap())
        private set
    var capacity: DistillCapacity? by mutableStateOf(null)
    var busyMaterialId: String? by mutableStateOf(null)
        private set

    var multiMaterialMode: DistillMultiMaterialMode
        get() = uiState.multiMaterialMode
        set(value) { uiState.multiMaterialMode = value }
    var batchMode: DistillBatchMode
        get() = uiState.batchMode
        set(value) { uiState.batchMode = value }
    var manualTokensInput: String
        get() = uiState.manualTokensInput
        set(value) { uiState.manualTokensInput = value }
    var manualChaptersInput: String
        get() = uiState.manualChaptersInput
        set(value) { uiState.manualChaptersInput = value }
    var pendingSamplingOpen: Boolean
        get() = uiState.pendingSamplingOpen
        set(value) { uiState.pendingSamplingOpen = value }
    var fullScopeChosen: Boolean
        get() = uiState.fullScopeChosen
        set(value) { uiState.fullScopeChosen = value }
    var pendingSamplingMode: String
        get() = uiState.pendingSamplingMode
        set(value) { uiState.pendingSamplingMode = value }
    var pendingSamplingCountInput: String
        get() = uiState.pendingSamplingCountInput
        set(value) { uiState.pendingSamplingCountInput = value }
    var pendingSamplingLengthInput: String
        get() = uiState.pendingSamplingLengthInput
        set(value) { uiState.pendingSamplingLengthInput = value }

    val manualTokensPerBatch: Int?
        get() = manualTokensInput.toIntOrNull()?.takeIf { it > 0 }

    val manualChaptersPerBatch: Int?
        get() = manualChaptersInput.toIntOrNull()?.takeIf { it > 0 }

    fun hasValidBatchOptions(): Boolean =
        batchMode != DistillBatchMode.MANUAL || manualTokensPerBatch != null || manualChaptersPerBatch != null

    fun effectiveBatchOptions(): DistillBatchOptions = when (batchMode) {
        DistillBatchMode.MANUAL -> DistillBatchOptions(
            mode = DistillBatchMode.MANUAL,
            tokensPerBatch = manualTokensPerBatch,
            chaptersPerBatch = manualChaptersPerBatch,
        )
        else -> DistillBatchOptions(mode = batchMode)
    }

    private val pendingSelectionIds = LinkedHashSet<String>()
    private val selectionSeqById = HashMap<String, Long>()
    private val debounceJobs = HashMap<String, Job>()
    private val editMutex = Mutex()
    private var importJob: Job? = null

    val materials: List<DistillMaterial>
        get() = observedMaterials.map { observed ->
            val resolved = confirmedById[observed.id]
                ?.takeIf { it.revision > observed.revision }
                ?: observed
            val blockOverride = optimisticBlockIds[resolved.id]
            if (blockOverride != null) resolved.copy(blockIds = blockOverride) else resolved
        }

    val activeMaterials: List<DistillMaterial>
        get() = materials.filter { it.active }

    val activeMaterial: DistillMaterial?
        get() = activeMaterials.firstOrNull()

    fun findMaterial(materialId: String): DistillMaterial? =
        materials.firstOrNull { it.id == materialId } ?: confirmedById[materialId]

    fun selectedSetFor(material: DistillMaterial): Set<Int> {
        val override = optimisticSelections[material.id]
        if (override != null) return override
        return material.sections.indices.filterTo(HashSet(material.sections.size)) {
            material.sections[it].selected
        }
    }

    fun effectiveBlockIdsFor(material: DistillMaterial): List<String> =
        optimisticBlockIds[material.id] ?: material.blockIds

    fun hasPendingSelection(materialId: String): Boolean = materialId in pendingSelectionIds

    fun hasUnresolvedMaterialConflicts(): Boolean = conflictedMaterials.isNotEmpty()

    fun updateObserved(list: List<DistillMaterial>) {
        observedMaterials = list
        if (confirmedById.isNotEmpty()) {
            val observedMap = list.associateBy { it.id }
            val nextConfirmed = confirmedById.filter { (id, cached) ->
                val obs = observedMap[id]
                obs != null && cached.revision > obs.revision
            }
            if (nextConfirmed.size != confirmedById.size) {
                confirmedById = nextConfirmed
            }
        }
        val validIds = list.mapTo(HashSet(list.size)) { it.id }
        if (conflictedMaterials.keys.any { it !in validIds }) {
            conflictedMaterials = conflictedMaterials.filterKeys { it in validIds }
        }
        if (optimisticBlockIds.keys.any { it !in validIds }) {
            optimisticBlockIds = optimisticBlockIds.filterKeys { it in validIds }
        }
        // Automatically switch back to COMBINED if active materials drop below 2.
        val activeCount = list.count { it.active }
        if (activeCount < 2 && multiMaterialMode != DistillMultiMaterialMode.COMBINED) {
            multiMaterialMode = DistillMultiMaterialMode.COMBINED
        }
    }

    suspend fun refreshMaterials(styleId: String) {
        val fresh = runCatching { materialService.list(styleId) }.getOrNull() ?: return
        updateObserved(fresh)
    }

    /** Called by sibling sheets (PDF proofread, AI refine) after updating a material's text/revision. */
    fun recordExternalUpdate(updated: DistillMaterial) {
        confirmedById = confirmedById + (updated.id to updated)
        pendingSelectionIds.remove(updated.id)
        optimisticSelections = optimisticSelections - updated.id
        optimisticBlockIds = optimisticBlockIds - updated.id
        conflictedMaterials = conflictedMaterials - updated.id
        selectionRevisionToken++
    }

    fun setSelection(material: DistillMaterial, nextSelected: Set<Int>) {
        val clamped = nextSelected.filterTo(HashSet(nextSelected.size)) { it in material.sections.indices }
        optimisticSelections = optimisticSelections + (material.id to clamped)
        pendingSelectionIds.add(material.id)
        selectionSeqById[material.id] = (selectionSeqById[material.id] ?: 0L) + 1L
        selectionRevisionToken++
        debounceJobs.remove(material.id)?.cancel()
        debounceJobs[material.id] = scope.launch {
            delay(SELECTION_DEBOUNCE_MS)
            debounceJobs.remove(material.id)
            flushSelection(material.id)
        }
    }

    fun toggleSection(material: DistillMaterial, sectionIndex: Int) {
        if (sectionIndex !in material.sections.indices) return
        val subtreeEnds = computeSubtreeEnds(material.sections)
        val current = selectedSetFor(material)
        setSelection(material, toggledSelection(material.sections, subtreeEnds, current, sectionIndex))
    }

    fun selectAll(material: DistillMaterial) {
        setSelection(material, material.sections.indices.toSet())
    }

    fun selectBodyOnly(material: DistillMaterial) {
        val body = material.sections.indices.filterTo(HashSet()) { !material.sections[it].supplement }
        setSelection(material, body)
    }

    fun selectNone(material: DistillMaterial) {
        setSelection(material, emptySet())
    }

    suspend fun flushSelection(materialId: String): DistillMaterial? = editMutex.withLock {
        debounceJobs.remove(materialId)?.cancel()
        flushSelectionLocked(materialId)
    }

    suspend fun flushAllActiveMaterials(): List<DistillMaterial>? = editMutex.withLock {
        if (conflictedMaterials.isNotEmpty()) return@withLock null
        val actives = activeMaterials
        val confirmed = ArrayList<DistillMaterial>(actives.size)
        for (mat in actives) {
            debounceJobs.remove(mat.id)?.cancel()
            val flushed = if (mat.id in pendingSelectionIds) {
                flushSelectionLocked(mat.id) ?: return@withLock null
            } else {
                findMaterial(mat.id) ?: return@withLock null
            }
            if (flushed.active) confirmed.add(flushed)
        }
        confirmed
    }

    suspend fun flushAllPendingNow() {
        val ids = pendingSelectionIds.toList()
        if (ids.isEmpty()) return
        ids.forEach { debounceJobs.remove(it)?.cancel() }
        withContext(NonCancellable) {
            for (id in ids) {
                runCatching { flushSelection(id) }
            }
        }
    }

    fun flushAllPendingOnLeave() {
        val ids = pendingSelectionIds.toList()
        if (ids.isEmpty()) return
        ids.forEach { debounceJobs.remove(it)?.cancel() }
        flushScope.launch {
            withContext(NonCancellable) {
                for (id in ids) {
                    runCatching { flushSelection(id) }
                }
            }
        }
    }

    suspend fun renameBook(materialId: String, newTitle: String): DistillMaterial? =
        applyStructuralEdit(materialId, DistillMaterialEdit.Rename(newTitle))

    suspend fun renameSection(materialId: String, sectionIndex: Int, newTitle: String): DistillMaterial? =
        applyStructuralEdit(materialId, DistillMaterialEdit.RenameSection(sectionIndex, newTitle))

    suspend fun splitSection(materialId: String, offset: Int, title: String): DistillMaterial? =
        applyStructuralEdit(materialId, DistillMaterialEdit.Split(offset = offset, title = title))

    suspend fun mergeSectionUp(materialId: String, sectionIndex: Int): DistillMaterial? =
        applyStructuralEdit(materialId, DistillMaterialEdit.MergeUp(sectionIndex))

    fun toggleMaterialActive(materialId: String) {
        scope.launch {
            val current = findMaterial(materialId) ?: return@launch
            applyStructuralEdit(materialId, DistillMaterialEdit.Active(!current.active))
        }
    }

    fun moveMaterial(materialId: String, targetIndex: Int) {
        scope.launch {
            val list = materials
            if (targetIndex !in list.indices) return@launch
            applyStructuralEdit(materialId, DistillMaterialEdit.Move(targetIndex))
        }
    }

    fun setMaterialBlockIds(materialId: String, nextBlockIds: List<String>) {
        val distinct = nextBlockIds.distinct()
        optimisticBlockIds = optimisticBlockIds + (materialId to distinct)
        selectionRevisionToken++
        scope.launch {
            val updated = applyStructuralEdit(materialId, DistillMaterialEdit.Blocks(distinct))
            if (updated != null && optimisticBlockIds[materialId] == distinct) {
                optimisticBlockIds = optimisticBlockIds - materialId
            }
        }
    }

    fun setReadingScopeFull() {
        scope.launch {
            val targets = activeMaterials.filter { it.sampling.mode != DistillSampling.MODE_FULL }
            for (mat in targets) {
                applyStructuralEdit(
                    mat.id,
                    DistillMaterialEdit.Sampling(
                        mat.sampling.copy(
                            mode = DistillSampling.MODE_FULL,
                            ranges = emptyList(),
                        ),
                    ),
                )
            }
        }
    }

    fun switchSamplingToManual() {
        scope.launch {
            val actives = flushAllActiveMaterials() ?: return@launch
            val taskSampling = isTaskSamplingActive(actives)
            for (mat in actives) {
                val keptRanges = if (mat.sampling.mode == DistillSampling.MODE_FULL) {
                    emptyList()
                } else {
                    effectiveRangesForMaterial(
                        mat,
                        selectedSetFor(mat),
                        taskSamplingActive = taskSampling,
                    )
                }
                applyStructuralEdit(
                    mat.id,
                    DistillMaterialEdit.Sampling(
                        mat.sampling.copy(
                            mode = DistillSampling.MODE_MANUAL,
                            ranges = keptRanges,
                        ),
                    ),
                )
            }
        }
    }

    fun applyAutoSampling(
        mode: String,
        count: Int,
        length: Int,
        forceNewSeed: Boolean,
    ) {
        scope.launch {
            val actives = flushAllActiveMaterials() ?: return@launch
            if (actives.isEmpty()) return@launch
            val existingSeed = actives
                .firstOrNull { it.sampling.seed in 1L..Int.MAX_VALUE.toLong() }
                ?.sampling?.seed ?: 0L
            val seed = if (mode == DistillSampling.MODE_RANDOM) {
                if (forceNewSeed || existingSeed == 0L) {
                    createRandomSamplingSeed(existingSeed)
                } else {
                    existingSeed
                }
            } else {
                0L
            }
            val rawByMaterial = computeMultiMaterialSampleRanges(
                activeMaterials = actives,
                selectedByMaterialId = { selectedSetFor(it) },
                mode = mode,
                count = count,
                length = length,
                seed = seed,
            )
            for (mat in actives) {
                val raw = rawByMaterial[mat.id].orEmpty()
                val snapped = withContext(Dispatchers.IO) {
                    snapRangesToSurrogateBoundaries(materialService, mat, raw)
                }
                applyStructuralEdit(
                    mat.id,
                    DistillMaterialEdit.Sampling(
                        DistillSampling(
                            mode = mode,
                            count = count,
                            length = length,
                            seed = seed,
                            ranges = snapped,
                        ),
                    ),
                )
            }
        }
    }

    suspend fun addManualSampleRange(materialId: String, range: DistillTextRange): DistillMaterial? {
        val norm = range.normalized()
        if (norm.isEmpty) return null
        val current = flushSelection(materialId) ?: findMaterial(materialId) ?: return null
        val allowed = allowedRangesForMaterial(current, selectedSetFor(current))
        val cleanAdd = DistillMaterialService.intersectRanges(listOf(norm), allowed)
        if (cleanAdd.isEmpty()) {
            onShowMessage(
                context.getString(R.string.distill_mat_sample_excluded_rejected),
                true,
                null,
                null,
            )
            return null
        }
        val existingRanges = if (current.sampling.mode == DistillSampling.MODE_FULL) {
            emptyList()
        } else {
            DistillMaterialService.intersectRanges(current.sampling.ranges, allowed)
        }
        val merged = mergeNormalizedRanges(existingRanges + cleanAdd)
        val addedChars = cleanAdd.sumOf { it.length }
        val nextSampling = current.sampling.copy(
            mode = DistillSampling.MODE_MANUAL,
            ranges = merged,
        )
        val updated = applyStructuralEdit(materialId, DistillMaterialEdit.Sampling(nextSampling))
        if (updated != null) {
            onShowMessage(
                context.getString(R.string.distill_mat_sample_added_toast, formatBookChars(context, addedChars)),
                false,
                null,
                null,
            )
        }
        return updated
    }

    fun removeSampleRange(materialId: String, target: DistillTextRange) {
        val normTarget = target.normalized()
        if (normTarget.isEmpty) return
        scope.launch {
            val current = findMaterial(materialId) ?: return@launch
            val nextRanges = DistillMaterialService.subtractRanges(
                current.sampling.ranges,
                listOf(normTarget),
            )
            // Never reset mode back to "full" even when removing the last segment.
            applyStructuralEdit(
                materialId,
                DistillMaterialEdit.Sampling(current.sampling.copy(ranges = nextRanges)),
            )
        }
    }

    suspend fun addExcludedRange(materialId: String, range: DistillTextRange): DistillMaterial? {
        val norm = range.normalized()
        if (norm.isEmpty) return null
        val current = findMaterial(materialId) ?: return null
        val nextExcluded = mergeNormalizedRanges(current.excluded + norm)
        val afterExclude = applyStructuralEdit(materialId, DistillMaterialEdit.Exclude(nextExcluded))
            ?: return null
        if (afterExclude.sampling.mode != DistillSampling.MODE_FULL && afterExclude.sampling.ranges.isNotEmpty()) {
            val trimmedSamples = DistillMaterialService.subtractRanges(afterExclude.sampling.ranges, listOf(norm))
            if (trimmedSamples != afterExclude.sampling.ranges) {
                applyStructuralEdit(
                    materialId,
                    DistillMaterialEdit.Sampling(afterExclude.sampling.copy(ranges = trimmedSamples)),
                )
            }
        }
        onShowMessage(
            context.getString(R.string.distill_mat_excluded_added_toast, formatBookChars(context, norm.length)),
            false,
            null,
            null,
        )
        return findMaterial(materialId)
    }

    fun removeExcludedRange(materialId: String, target: DistillTextRange) {
        val normTarget = target.normalized()
        if (normTarget.isEmpty) return
        scope.launch {
            val current = findMaterial(materialId) ?: return@launch
            val nextExcluded = DistillMaterialService.subtractRanges(
                current.excluded,
                listOf(normTarget),
            )
            applyStructuralEdit(materialId, DistillMaterialEdit.Exclude(nextExcluded))
        }
    }

    fun clearAllExclusions() {
        scope.launch {
            for (mat in activeMaterials) {
                if (mat.excluded.isNotEmpty()) {
                    applyStructuralEdit(mat.id, DistillMaterialEdit.Exclude(emptyList()))
                }
            }
        }
    }

    fun confirmReviewedRanges(materialId: String? = null) {
        scope.launch {
            val targets = if (materialId != null) {
                listOfNotNull(findMaterial(materialId)?.takeIf { it.rangesNeedReview })
            } else {
                activeMaterials.filter { it.rangesNeedReview }
            }
            for (mat in targets) {
                applyStructuralEdit(mat.id, DistillMaterialEdit.ConfirmRanges)
            }
        }
    }

    suspend fun changeCharset(materialId: String, charset: String): DistillMaterial? = editMutex.withLock {
        debounceJobs.remove(materialId)?.cancel()
        pendingSelectionIds.remove(materialId)
        optimisticSelections = optimisticSelections - materialId
        val current = findMaterial(materialId) ?: return@withLock null
        busyMaterialId = materialId
        try {
            val result = materialService.changeCharset(materialId, current.revision, charset)
            handleMaterialResultLocked(materialId, result, pendingEdit = null)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: BookReadException) {
            onShowMessage(context.getString(bookReadErrorRes(error.failure)), true, null, null)
            null
        } catch (_: Exception) {
            onShowMessage(context.getString(R.string.distill_book_error_generic), true, null, null)
            null
        } finally {
            if (busyMaterialId == materialId) busyMaterialId = null
        }
    }

    suspend fun activate(styleId: String, materialId: String?): Boolean {
        return try {
            val updated = materialService.activate(styleId, materialId)
            updateObserved(updated)
            true
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            onShowMessage(context.getString(R.string.distill_save_failed), true, null, null)
            false
        }
    }

    fun removeBook(material: DistillMaterial) {
        scope.launch {
            editMutex.withLock {
                debounceJobs.remove(material.id)?.cancel()
                pendingSelectionIds.remove(material.id)
                optimisticSelections = optimisticSelections - material.id
                optimisticBlockIds = optimisticBlockIds - material.id
                conflictedMaterials = conflictedMaterials - material.id
            }
            val removed = runCatching { materialService.remove(material.id) }.getOrDefault(false)
            if (removed) {
                confirmedById = confirmedById - material.id
                onShowMessage(
                    context.getString(R.string.distill_book_removed_toast, material.title.ifBlank { material.fileName }),
                    false,
                    context.getString(R.string.distill_undo),
                ) {
                    flushScope.launch {
                        runCatching { materialService.restore(material.id, keepOtherActive = true) }
                    }
                }
            } else {
                onShowMessage(context.getString(R.string.distill_save_failed), true, null, null)
            }
        }
    }

    fun startImport(
        uri: Uri,
        append: Boolean = false,
        ensureStyleReady: suspend (fileName: String) -> Pair<String, Boolean>?,
        onImportSucceeded: (material: DistillMaterial, autoNamed: Boolean) -> Unit,
    ) {
        startMultiImport(
            uris = listOf(uri),
            append = append,
            ensureStyleReady = ensureStyleReady,
            onImportSucceeded = onImportSucceeded,
        )
    }

    fun startMultiImport(
        uris: List<Uri>,
        append: Boolean = true,
        ensureStyleReady: suspend (fileName: String) -> Pair<String, Boolean>?,
        onImportSucceeded: (material: DistillMaterial, autoNamed: Boolean) -> Unit,
    ) {
        if (uris.isEmpty()) return
        importJob?.cancel()
        importJob = scope.launch {
            var resolvedStyleId: String? = null
            var autoNamedFirst = false
            try {
                uris.forEachIndexed { index, uri ->
                    val fileName = withContext(Dispatchers.IO) { resolveDocumentDisplayName(context, uri) }
                    importState = BookImportState.Importing(
                        fileName = fileName,
                        currentIndex = index + 1,
                        totalCount = uris.size,
                    )
                    try {
                        val styleId = resolvedStyleId ?: run {
                            val ready = ensureStyleReady(fileName)
                            if (ready == null) {
                                importFailures = importFailures + BookImportFailureItem(
                                    fileName = fileName,
                                    failure = null,
                                )
                                return@forEachIndexed
                            }
                            autoNamedFirst = ready.second
                            ready.first.also { resolvedStyleId = it }
                        }
                        val materialId = Uuid.random().toString()
                        val shouldAppend = append || index > 0
                        val imported = withContext(Dispatchers.IO) {
                            val stream = context.contentResolver.openInputStream(uri)
                                ?: throw BookReadException(BookReadFailure.DAMAGED)
                            stream.use { input ->
                                materialService.import(
                                    styleId = styleId,
                                    materialId = materialId,
                                    fileName = fileName,
                                    input = input,
                                    append = shouldAppend,
                                )
                            }
                        }
                        if (imported == null) {
                            importFailures = importFailures + BookImportFailureItem(
                                fileName = fileName,
                                failure = null,
                            )
                        } else {
                            confirmedById = confirmedById + (imported.id to imported)
                            onImportSucceeded(imported, index == 0 && autoNamedFirst)
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (error: BookReadException) {
                        importFailures = importFailures + BookImportFailureItem(
                            fileName = fileName,
                            failure = error.failure,
                        )
                    } catch (_: Exception) {
                        importFailures = importFailures + BookImportFailureItem(
                            fileName = fileName,
                            failure = null,
                        )
                    }
                }
                importState = BookImportState.Idle
            } catch (cancel: CancellationException) {
                throw cancel
            } finally {
                if (importJob == coroutineContext[Job]) {
                    importJob = null
                    if (importState is BookImportState.Importing) {
                        importState = BookImportState.Idle
                    }
                }
            }
        }
    }

    fun pasteAsMaterial(
        title: String,
        text: String,
        ensureStyleReady: suspend (suggestedName: String) -> Pair<String, Boolean>?,
        onPasted: (material: DistillMaterial, autoNamed: Boolean) -> Unit,
    ) {
        if (text.isBlank()) return
        val cleanTitle = title.trim().ifBlank {
            context.getString(R.string.distill_mat_paste_default_name, materials.size + 1)
        }
        scope.launch {
            val ready = ensureStyleReady(cleanTitle)
            if (ready == null) {
                onShowMessage(context.getString(R.string.distill_save_failed), true, null, null)
                return@launch
            }
            val (styleId, autoNamed) = ready
            val materialId = Uuid.random().toString()
            val pasted = runCatching {
                materialService.paste(
                    styleId = styleId,
                    materialId = materialId,
                    title = cleanTitle,
                    text = text,
                )
            }.getOrNull()
            if (pasted != null) {
                confirmedById = confirmedById + (pasted.id to pasted)
                onPasted(pasted, autoNamed)
                onShowMessage(
                    context.getString(R.string.distill_mat_added_toast, pasted.title.ifBlank { cleanTitle }),
                    false,
                    null,
                    null,
                )
            } else {
                onShowMessage(context.getString(R.string.distill_save_failed), true, null, null)
            }
        }
    }

    fun cancelImport() {
        importJob?.cancel()
        importJob = null
        if (importState is BookImportState.Importing) {
            importState = BookImportState.Idle
        }
    }

    fun dismissImportFailure(failureId: String) {
        importFailures = importFailures.filterNot { it.id == failureId }
    }

    fun clearAllImportFailures() {
        importFailures = emptyList()
    }

    fun acceptConflictLatest(materialId: String) {
        val conflict = conflictedMaterials[materialId] ?: return
        debounceJobs.remove(materialId)?.cancel()
        pendingSelectionIds.remove(materialId)
        optimisticSelections = optimisticSelections - materialId
        optimisticBlockIds = optimisticBlockIds - materialId
        confirmedById = confirmedById + (materialId to conflict.serverLatest)
        conflictedMaterials = conflictedMaterials - materialId
        selectionRevisionToken++
    }

    fun acceptAllConflictsLatest() {
        conflictedMaterials.keys.toList().forEach(::acceptConflictLatest)
    }

    fun retryConflictKeepMine(materialId: String) {
        val conflict = conflictedMaterials[materialId] ?: return
        scope.launch {
            editMutex.withLock {
                busyMaterialId = materialId
                try {
                    var base = conflict.serverLatest
                    if (conflict.pendingSelection != null) {
                        val sorted = conflict.pendingSelection.filter { it in base.sections.indices }.sorted()
                        when (val res = materialService.edit(materialId, base.revision, DistillMaterialEdit.Select(sorted))) {
                            is DistillMaterialResult.Updated -> {
                                base = res.material
                                confirmedById = confirmedById + (materialId to base)
                                pendingSelectionIds.remove(materialId)
                                optimisticSelections = optimisticSelections - materialId
                            }
                            is DistillMaterialResult.Conflict -> {
                                recordConflictLocked(materialId, res.current, conflict.pendingEdit, conflict.pendingSelection)
                                return@withLock
                            }
                            DistillMaterialResult.NotFound -> {
                                clearRemovedMaterialLocked(materialId)
                                return@withLock
                            }
                        }
                    }
                    if (conflict.pendingEdit != null) {
                        when (val res = materialService.edit(materialId, base.revision, conflict.pendingEdit)) {
                            is DistillMaterialResult.Updated -> {
                                confirmedById = confirmedById + (materialId to res.material)
                                optimisticBlockIds = optimisticBlockIds - materialId
                            }
                            is DistillMaterialResult.Conflict -> {
                                recordConflictLocked(materialId, res.current, conflict.pendingEdit, null)
                                return@withLock
                            }
                            DistillMaterialResult.NotFound -> {
                                clearRemovedMaterialLocked(materialId)
                                return@withLock
                            }
                        }
                    }
                    conflictedMaterials = conflictedMaterials - materialId
                    selectionRevisionToken++
                } finally {
                    if (busyMaterialId == materialId) busyMaterialId = null
                }
            }
        }
    }

    fun retryAllConflictsKeepMine() {
        conflictedMaterials.keys.toList().forEach(::retryConflictKeepMine)
    }

    private suspend fun applyStructuralEdit(
        materialId: String,
        edit: DistillMaterialEdit,
    ): DistillMaterial? = editMutex.withLock {
        debounceJobs.remove(materialId)?.cancel()
        val base = if (materialId in pendingSelectionIds) {
            flushSelectionLocked(materialId) ?: return@withLock null
        } else {
            findMaterial(materialId) ?: return@withLock null
        }
        busyMaterialId = materialId
        try {
            val result = materialService.edit(materialId, base.revision, edit)
            handleMaterialResultLocked(materialId, result, pendingEdit = edit)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            onShowMessage(context.getString(R.string.distill_save_failed), true, null, null)
            null
        } finally {
            if (busyMaterialId == materialId) busyMaterialId = null
        }
    }

    private suspend fun flushSelectionLocked(materialId: String): DistillMaterial? {
        if (materialId !in pendingSelectionIds) {
            return findMaterial(materialId)
        }
        var latest = findMaterial(materialId)
        while (materialId in pendingSelectionIds) {
            val base = latest ?: return null
            val seq = selectionSeqById[materialId] ?: 0L
            val targetSet = optimisticSelections[materialId] ?: break
            val sorted = targetSet.filter { it in base.sections.indices }.sorted()
            val result = try {
                materialService.edit(materialId, base.revision, DistillMaterialEdit.Select(sorted))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                onShowMessage(context.getString(R.string.distill_save_failed), true, null, null)
                return null
            }
            when (result) {
                is DistillMaterialResult.Updated -> {
                    latest = result.material
                    confirmedById = confirmedById + (materialId to result.material)
                    conflictedMaterials = conflictedMaterials - materialId
                    if (selectionSeqById[materialId] == seq) {
                        pendingSelectionIds.remove(materialId)
                        optimisticSelections = optimisticSelections - materialId
                    }
                }
                is DistillMaterialResult.Conflict -> {
                    recordConflictLocked(
                        materialId = materialId,
                        current = result.current,
                        pendingEdit = null,
                        pendingSelection = targetSet,
                    )
                    return null
                }
                DistillMaterialResult.NotFound -> {
                    clearRemovedMaterialLocked(materialId)
                    return null
                }
            }
        }
        return latest
    }

    private fun handleMaterialResultLocked(
        materialId: String,
        result: DistillMaterialResult,
        pendingEdit: DistillMaterialEdit?,
    ): DistillMaterial? = when (result) {
        is DistillMaterialResult.Updated -> {
            confirmedById = confirmedById + (materialId to result.material)
            conflictedMaterials = conflictedMaterials - materialId
            selectionRevisionToken++
            result.material
        }
        is DistillMaterialResult.Conflict -> {
            recordConflictLocked(
                materialId = materialId,
                current = result.current,
                pendingEdit = pendingEdit,
                pendingSelection = optimisticSelections[materialId],
            )
            null
        }
        DistillMaterialResult.NotFound -> {
            clearRemovedMaterialLocked(materialId)
            null
        }
    }

    private fun recordConflictLocked(
        materialId: String,
        current: DistillMaterial,
        pendingEdit: DistillMaterialEdit?,
        pendingSelection: Set<Int>?,
    ) {
        debounceJobs.remove(materialId)?.cancel()
        conflictedMaterials = conflictedMaterials + (
            materialId to BookMaterialConflict(
                materialId = materialId,
                serverLatest = current,
                pendingEdit = pendingEdit,
                pendingSelection = pendingSelection,
            )
            )
        onShowMessage(
            context.getString(R.string.distill_mat_conflict_banner_title),
            true,
            null,
            null,
        )
    }

    private fun clearRemovedMaterialLocked(materialId: String) {
        pendingSelectionIds.remove(materialId)
        optimisticSelections = optimisticSelections - materialId
        optimisticBlockIds = optimisticBlockIds - materialId
        confirmedById = confirmedById - materialId
        conflictedMaterials = conflictedMaterials - materialId
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BookSourceSection(
    controller: BookSourceController,
    targetBlocks: List<DistillTemplateBlock>,
    hasLegacyPastedText: Boolean,
    onPickSingleReplaceFile: () -> Unit,
    onPickMoreFiles: () -> Unit,
    onPasteNewMaterial: (title: String, text: String) -> Unit,
    onAddLegacyPasteAsMaterial: () -> Unit,
    onOpenContents: (materialId: String, focusSectionIndex: Int?) -> Unit,
    onRenameBook: (materialId: String, title: String) -> Unit,
    onChangeCharset: (materialId: String, charset: String) -> Unit,
    onOpenPdfProofread: (materialId: String, initialPage: Int?) -> Unit,
    onOpenMarkdownRefine: (materialId: String, mode: DistillMarkdownRefineMode) -> Unit,
    onOpenSamplingSheet: (DistillSamplingSheetTab) -> Unit,
    onOpenAiSelection: () -> Unit,
    onBatchOptionsChanged: () -> Unit = {},
    hasActiveAiSelection: Boolean = false,
    showBatchOptions: Boolean = false,
    showUsageLine: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val materials = controller.materials
    val activeMaterials = controller.activeMaterials
    val importState = controller.importState
    val importFailures = controller.importFailures
    val conflicts = controller.conflictedMaterials

    var renameTarget by remember { mutableStateOf<DistillMaterial?>(null) }
    var showPasteDialog by remember { mutableStateOf(false) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        when (importState) {
            is BookImportState.Importing -> {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth().testTag("distill_book_importing"),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                        )
                        Text(
                            text = if (importState.totalCount > 1) {
                                stringResource(
                                    R.string.distill_mat_importing_multi,
                                    importState.currentIndex,
                                    importState.totalCount,
                                    importState.fileName,
                                )
                            } else {
                                stringResource(R.string.distill_book_importing, importState.fileName)
                            },
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = controller::cancelImport,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.testTag("distill_book_import_cancel"),
                        ) {
                            Text(stringResource(R.string.distill_cancel))
                        }
                    }
                }
            }
            BookImportState.Idle -> Unit
        }

        // Independent per-file import errors
        if (importFailures.isNotEmpty()) {
            Column(
                modifier = Modifier.fillMaxWidth().testTag("distill_book_import_error"),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                importFailures.forEach { failureItem ->
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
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
                                text = stringResource(
                                    R.string.distill_mat_import_failed_item,
                                    failureItem.fileName,
                                    stringResource(bookReadErrorRes(failureItem.failure)),
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                onClick = { controller.dismissImportFailure(failureItem.id) },
                                modifier = Modifier.size(36.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Cancel01,
                                    contentDescription = stringResource(R.string.distill_close),
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
                OutlinedButton(
                    onClick = onPickMoreFiles,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("distill_book_reselect"),
                ) {
                    Text(stringResource(R.string.distill_book_reselect))
                }
            }
        }

        // Cross-device material edit conflict banner (preserves local edits until resolved)
        if (conflicts.isNotEmpty()) {
            val conflictNames = conflicts.values.joinToString("、") {
                it.serverLatest.title.ifBlank { it.serverLatest.fileName }
            }
            Surface(
                shape = MaterialTheme.shapes.small,
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                modifier = Modifier.fillMaxWidth().testTag("distill_material_conflict_banner"),
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.distill_mat_conflict_banner_title),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.error,
                    )
                    Text(
                        text = stringResource(R.string.distill_mat_conflict_banner_desc, conflictNames),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        CliChoiceChip(
                            label = stringResource(R.string.distill_mat_conflict_use_latest),
                            selected = false,
                            onClick = controller::acceptAllConflictsLatest,
                            modifier = Modifier.testTag("distill_material_conflict_use_latest"),
                        )
                        CliChoiceChip(
                            label = stringResource(R.string.distill_mat_conflict_keep_mine),
                            selected = false,
                            onClick = controller::retryAllConflictsKeepMine,
                            modifier = Modifier.testTag("distill_material_conflict_keep_mine"),
                        )
                    }
                }
            }
        }

        if (materials.isEmpty()) {
            if (importState is BookImportState.Idle) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth().testTag("distill_book_empty"),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            OutlinedButton(
                                onClick = onPickMoreFiles,
                                modifier = Modifier.testTag("distill_book_choose_file"),
                            ) {
                                Icon(HugeIcons.FileImport, null, modifier = Modifier.size(16.dp))
                                Text(
                                    text = stringResource(R.string.distill_book_choose_file),
                                    modifier = Modifier.padding(start = 6.dp),
                                )
                            }
                            OutlinedButton(
                                onClick = { showPasteDialog = true },
                                modifier = Modifier.testTag("distill_mat_paste_new_empty"),
                            ) {
                                Icon(HugeIcons.Clipboard, null, modifier = Modifier.size(15.dp))
                                Text(
                                    text = stringResource(R.string.distill_mat_paste_new),
                                    modifier = Modifier.padding(start = 5.dp),
                                )
                            }
                        }
                        Text(
                            text = stringResource(R.string.distill_mat_supported_formats),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            val isMulti = materials.size > 1
            val taskSamplingActive = isTaskSamplingActive(activeMaterials)
            val showAssignedPerMaterial = activeMaterials.size >= 2 &&
                controller.multiMaterialMode == DistillMultiMaterialMode.ASSIGNED

            Column(modifier = Modifier.fillMaxWidth()) {
                materials.forEachIndexed { index, material ->
                    if (index > 0) {
                        HorizontalDivider(
                            thickness = 0.65.dp,
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f),
                        )
                    }
                    val selectedSet = controller.selectedSetFor(material)
                    val matTaskSampling = if (material.active) {
                        taskSamplingActive
                    } else {
                        material.sampling.mode != DistillSampling.MODE_FULL
                    }
                    val effectiveRanges = remember(material, selectedSet, matTaskSampling, controller.selectionRevisionToken) {
                        effectiveRangesForMaterial(
                            material,
                            selectedSet,
                            taskSamplingActive = matTaskSampling,
                        )
                    }
                    val effectiveChars = remember(effectiveRanges) {
                        effectiveRanges.sumOf { it.length }
                    }
                    val isUnsampledInTaskSampling = taskSamplingActive &&
                        material.active &&
                        material.sampling.mode == DistillSampling.MODE_FULL
                    val chapters = remember(material.sections) { chapterIndices(material.sections) }
                    val assignedIds = controller.effectiveBlockIdsFor(material).toSet()

                    BookItemCard(
                        material = material,
                        index = index,
                        totalCount = materials.size,
                        selectedChapterCount = chapters.count { it in selectedSet },
                        chapterCount = chapters.size,
                        effectiveChars = effectiveChars,
                        isUnsampledInTaskSampling = isUnsampledInTaskSampling,
                        showMultiControls = isMulti,
                        showAssignedBlockPicker = showAssignedPerMaterial && material.active,
                        targetBlocks = targetBlocks,
                        assignedBlockIds = assignedIds,
                        busy = controller.busyMaterialId == material.id,
                        onToggleActive = { controller.toggleMaterialActive(material.id) },
                        onMoveUp = if (index > 0) {
                            { controller.moveMaterial(material.id, index - 1) }
                        } else null,
                        onMoveDown = if (index < materials.lastIndex) {
                            { controller.moveMaterial(material.id, index + 1) }
                        } else null,
                        onOpenContents = { focusSection -> onOpenContents(material.id, focusSection) },
                        onRename = { renameTarget = material },
                        onReplaceSingle = if (!isMulti) onPickSingleReplaceFile else null,
                        onChangeCharset = { charset -> onChangeCharset(material.id, charset) },
                        onOpenPdfProofread = { page -> onOpenPdfProofread(material.id, page) },
                        onOpenMarkdownRefine = { mode -> onOpenMarkdownRefine(material.id, mode) },
                        onToggleAssignedBlock = { blockId ->
                            val next = if (blockId in assignedIds) assignedIds - blockId else assignedIds + blockId
                            val ordered = targetBlocks.map { it.id }.filter { it in next }
                            controller.setMaterialBlockIds(material.id, ordered)
                        },
                        onSelectAllAssignedBlocks = {
                            controller.setMaterialBlockIds(material.id, targetBlocks.map { it.id })
                        },
                        onClearAssignedBlocks = {
                            controller.setMaterialBlockIds(material.id, emptyList())
                        },
                        onRemove = { controller.removeBook(material) },
                    )
                }
            }

            // Add more / Paste as material / Replace book (single)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                OutlinedButton(
                    onClick = onPickMoreFiles,
                    enabled = importState !is BookImportState.Importing,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("distill_mat_add_more"),
                ) {
                    Icon(HugeIcons.Add01, null, modifier = Modifier.size(15.dp))
                    Text(
                        text = stringResource(R.string.distill_mat_add_more),
                        modifier = Modifier.padding(start = 5.dp),
                    )
                }
                OutlinedButton(
                    onClick = { showPasteDialog = true },
                    enabled = importState !is BookImportState.Importing,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("distill_mat_paste_new"),
                ) {
                    Icon(HugeIcons.Clipboard, null, modifier = Modifier.size(15.dp))
                    Text(
                        text = stringResource(R.string.distill_mat_paste_new),
                        modifier = Modifier.padding(start = 5.dp),
                    )
                }
                if (materials.size == 1) {
                    OutlinedButton(
                        onClick = onPickSingleReplaceFile,
                        enabled = importState !is BookImportState.Importing,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_book_import_another"),
                    ) {
                        Icon(HugeIcons.FileImport, null, modifier = Modifier.size(15.dp))
                        Text(
                            text = stringResource(R.string.distill_mat_replace_file),
                            modifier = Modifier.padding(start = 5.dp),
                        )
                    }
                }
            }

            // Explicit opt-in banner if legacy pasted text also exists (never silently sent together)
            if (hasLegacyPastedText) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.45f),
                    modifier = Modifier.fillMaxWidth().testTag("distill_legacy_paste_unlinked_banner"),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_mat_legacy_paste_unlinked_hint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                        )
                        OutlinedButton(
                            onClick = onAddLegacyPasteAsMaterial,
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            modifier = Modifier.testTag("distill_mat_add_legacy_paste_btn"),
                        ) {
                            Icon(HugeIcons.Add01, null, modifier = Modifier.size(14.dp))
                            Text(
                                text = stringResource(R.string.distill_mat_add_legacy_paste),
                                modifier = Modifier.padding(start = 4.dp),
                            )
                        }
                    }
                }
            }

            // Multi-material handling mode (ONLY when 2+ active materials)
            if (activeMaterials.size >= 2) {
                MultiMaterialModeSection(
                    mode = controller.multiMaterialMode,
                    activeMaterials = activeMaterials,
                    targetBlocks = targetBlocks,
                    controller = controller,
                    onModeChange = { next ->
                        if (controller.multiMaterialMode != next) {
                            controller.multiMaterialMode = next
                            onBatchOptionsChanged()
                        }
                    },
                )
            }

            // Active materials: Reading Scope + optional Usage / Batch options
            if (activeMaterials.isNotEmpty()) {
                HorizontalDivider(
                    thickness = 0.65.dp,
                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.55f),
                    modifier = Modifier.padding(vertical = 4.dp),
                )
                DistillReadingScopeSection(
                    activeMaterials = activeMaterials,
                    controller = controller,
                    onOpenSamplingSheet = onOpenSamplingSheet,
                    onOpenAiSelection = onOpenAiSelection,
                    onOpenBookForManualPick = { matId -> onOpenContents(matId, null) },
                    hasActiveAiSelection = hasActiveAiSelection,
                )

                val participatingMaterials = remember(
                    activeMaterials,
                    showAssignedPerMaterial,
                    targetBlocks,
                    controller.selectionRevisionToken,
                ) {
                    if (showAssignedPerMaterial) {
                        activeMaterials.filter { mat ->
                            isMaterialAssignedToTargetBlocks(
                                controller.effectiveBlockIdsFor(mat),
                                targetBlocks,
                            )
                        }
                    } else {
                        activeMaterials
                    }
                }

                val selectedTokens = remember(
                    participatingMaterials,
                    taskSamplingActive,
                    controller.selectionRevisionToken,
                ) {
                    participatingMaterials.sumOf { mat ->
                        val ranges = effectiveRangesForMaterial(
                            mat,
                            controller.selectedSetFor(mat),
                            taskSamplingActive = taskSamplingActive,
                        )
                        estimateTokensForRanges(mat, ranges)
                    }
                }

                val batchOptions = controller.effectiveBatchOptions()
                val singleOverWarning = batchOptions.mode == DistillBatchMode.SINGLE &&
                    controller.capacity?.availableTokens?.let { selectedTokens > it } == true

                if (showUsageLine || singleOverWarning) {
                    val estimatedManualBatches = remember(
                        participatingMaterials,
                        taskSamplingActive,
                        controller.selectionRevisionToken,
                        batchOptions,
                    ) {
                        if (batchOptions.mode == DistillBatchMode.MANUAL) {
                            participatingMaterials.sumOf { mat ->
                                val selSet = controller.selectedSetFor(mat)
                                val ranges = effectiveRangesForMaterial(
                                    mat,
                                    selSet,
                                    taskSamplingActive = taskSamplingActive,
                                )
                                estimateManualBatchCount(
                                    sections = mat.sections,
                                    selectedIndices = selSet,
                                    maxTokens = batchOptions.tokensPerBatch,
                                    maxChapters = batchOptions.chaptersPerBatch,
                                    effectiveRanges = ranges,
                                ) ?: 0
                            }.takeIf { it > 0 }
                        } else {
                            null
                        }
                    }

                    BookUsageLine(
                        selectedTokens = selectedTokens,
                        capacity = controller.capacity,
                        batchOptions = batchOptions,
                        estimatedManualBatches = estimatedManualBatches,
                    )
                }

                if (showBatchOptions) {
                    BookBatchOptionsRow(
                        mode = controller.batchMode,
                        manualTokensInput = controller.manualTokensInput,
                        manualChaptersInput = controller.manualChaptersInput,
                        onModeChange = { next ->
                            if (controller.batchMode != next) {
                                controller.batchMode = next
                                onBatchOptionsChanged()
                            }
                        },
                        onManualTokensChange = { raw ->
                            val cleaned = raw.filter { it.isDigit() }.take(9)
                            if (controller.manualTokensInput != cleaned) {
                                controller.manualTokensInput = cleaned
                                onBatchOptionsChanged()
                            }
                        },
                        onManualChaptersChange = { raw ->
                            val cleaned = raw.filter { it.isDigit() }.take(9)
                            if (controller.manualChaptersInput != cleaned) {
                                controller.manualChaptersInput = cleaned
                                onBatchOptionsChanged()
                            }
                        },
                    )
                }
            }
        }
    }

    renameTarget?.let { target ->
        BookRenameDialog(
            titleRes = R.string.distill_book_rename,
            labelRes = R.string.distill_book_rename_hint,
            initialValue = target.title,
            onConfirm = { newName ->
                renameTarget = null
                onRenameBook(target.id, newName)
            },
            onDismiss = { renameTarget = null },
        )
    }

    if (showPasteDialog) {
        PasteMaterialDialog(
            defaultTitle = stringResource(R.string.distill_mat_paste_default_name, materials.size + 1),
            onConfirm = { title, text ->
                showPasteDialog = false
                onPasteNewMaterial(title, text)
            },
            onDismiss = { showPasteDialog = false },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MultiMaterialModeSection(
    mode: DistillMultiMaterialMode,
    activeMaterials: List<DistillMaterial>,
    targetBlocks: List<DistillTemplateBlock>,
    controller: BookSourceController,
    onModeChange: (DistillMultiMaterialMode) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().testTag("distill_multi_material_mode_section"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = stringResource(R.string.distill_mat_mode_label),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        val options = listOf(
            DistillMultiMaterialMode.COMBINED to R.string.distill_mat_mode_combined,
            DistillMultiMaterialMode.SEPARATE to R.string.distill_mat_mode_separate,
            DistillMultiMaterialMode.ASSIGNED to R.string.distill_mat_mode_assigned,
        )
        DistillFlatSegmentedBar(
            labels = options.map { stringResource(it.second) },
            selectedIndex = options.indexOfFirst { it.first == mode }.coerceAtLeast(0),
            itemTestTags = options.map { "distill_multi_mode_${it.first.wireValue}" },
            onSelect = { idx -> onModeChange(options[idx].first) },
            modifier = Modifier.testTag("distill_multi_material_mode_row"),
        )

        if (mode == DistillMultiMaterialMode.SEPARATE) {
            Text(
                text = stringResource(R.string.distill_mat_mode_separate_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.testTag("distill_multi_mode_separate_desc"),
            )
        } else if (mode == DistillMultiMaterialMode.ASSIGNED) {
            val coveredIds = remember(activeMaterials, controller.selectionRevisionToken) {
                activeMaterials.flatMapTo(HashSet()) { controller.effectiveBlockIdsFor(it) }
            }
            val missingBlocks = remember(targetBlocks, coveredIds) {
                targetBlocks.filter { it.id !in coveredIds }
            }
            if (missingBlocks.isNotEmpty()) {
                val names = missingBlocks.joinToString("、") { it.title }
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f),
                    modifier = Modifier.fillMaxWidth().testTag("distill_assigned_missing_blocks_notice"),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = HugeIcons.Alert02,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            text = stringResource(R.string.distill_mat_missing_blocks_notice, names),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun BookItemCard(
    material: DistillMaterial,
    index: Int,
    totalCount: Int,
    selectedChapterCount: Int,
    chapterCount: Int,
    effectiveChars: Int,
    isUnsampledInTaskSampling: Boolean,
    showMultiControls: Boolean,
    showAssignedBlockPicker: Boolean,
    targetBlocks: List<DistillTemplateBlock>,
    assignedBlockIds: Set<String>,
    busy: Boolean,
    onToggleActive: () -> Unit,
    onMoveUp: (() -> Unit)?,
    onMoveDown: (() -> Unit)?,
    onOpenContents: (focusSection: Int?) -> Unit,
    onRename: () -> Unit,
    onReplaceSingle: (() -> Unit)?,
    onChangeCharset: (String) -> Unit,
    onOpenPdfProofread: (initialPage: Int?) -> Unit,
    onOpenMarkdownRefine: (DistillMarkdownRefineMode) -> Unit,
    onToggleAssignedBlock: (blockId: String) -> Unit,
    onSelectAllAssignedBlocks: () -> Unit,
    onClearAssignedBlocks: () -> Unit,
    onRemove: () -> Unit,
) {
    val context = LocalContext.current
    val pdfService = koinInject<DistillPdfService>()
    var menuExpanded by remember { mutableStateOf(false) }
    var issuesExpanded by remember(material.id) { mutableStateOf(false) }
    var charsetMenuExpanded by remember(material.id) { mutableStateOf(false) }

    val isPdf = material.format.equals("pdf", ignoreCase = true)
    val pdfStateFlow = remember(pdfService, material.id, isPdf) {
        if (isPdf) pdfService.observeState(material.id) else flowOf(null)
    }
    val pdfState by pdfStateFlow.collectAsStateWithLifecycle(initialValue = null)
    val activePdfRun = pdfState?.run?.takeIf { it.status.isActive && it.totalInRun > 0 }
    val showCharsetChoices = !isPdf && material.charsetChoices.isNotEmpty()
    val displayTitle = material.title.ifBlank { material.fileName }
    val summaryText = stringResource(
        R.string.distill_book_selected_summary,
        selectedChapterCount,
        chapterCount,
        formatBookChars(context, effectiveChars),
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (material.active) 1f else 0.62f)
            .padding(vertical = 8.dp)
            .testTag("distill_book_row_${material.id}"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (showMultiControls) {
                    val toggleCd = stringResource(
                        if (material.active) R.string.distill_mat_disable else R.string.distill_mat_enable,
                    )
                    BookTriStateCheckbox(
                        state = if (material.active) ToggleableState.On else ToggleableState.Off,
                        onClick = onToggleActive,
                        contentDescriptionLabel = "$toggleCd $displayTitle",
                        enabled = !busy,
                        modifier = Modifier.testTag("distill_book_active_toggle_${material.id}"),
                    )
                } else {
                    Icon(
                        imageVector = HugeIcons.Book02,
                        contentDescription = null,
                        tint = if (material.active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }

                val openContentsCd = stringResource(R.string.distill_book_open_contents_cd)
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .clip(MaterialTheme.shapes.extraSmall)
                        .clickable(onClickLabel = openContentsCd) { onOpenContents(null) }
                        .padding(vertical = 2.dp, horizontal = 2.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = displayTitle,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (!material.active) {
                            Text(
                                text = stringResource(R.string.distill_mat_inactive_badge),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else if (isUnsampledInTaskSampling) {
                            Text(
                                text = stringResource(R.string.distill_mat_sample_not_sampled_badge),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary,
                                modifier = Modifier.testTag("distill_book_not_sampled_${material.id}"),
                            )
                        }
                    }
                    if (material.author.isNotBlank()) {
                        Text(
                            text = material.author,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        text = summaryText,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (busy) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp).padding(end = 2.dp),
                        strokeWidth = 2.dp,
                    )
                }

                if (showMultiControls && totalCount > 1) {
                    if (onMoveUp != null) {
                        IconButton(
                            onClick = onMoveUp,
                            enabled = !busy,
                            modifier = Modifier.size(36.dp).testTag("distill_book_move_up_${material.id}"),
                        ) {
                            Icon(
                                imageVector = HugeIcons.ArrowUp01,
                                contentDescription = stringResource(R.string.distill_mat_move_up),
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                    if (onMoveDown != null) {
                        IconButton(
                            onClick = onMoveDown,
                            enabled = !busy,
                            modifier = Modifier.size(36.dp).testTag("distill_book_move_down_${material.id}"),
                        ) {
                            Icon(
                                imageVector = HugeIcons.ArrowDown01,
                                contentDescription = stringResource(R.string.distill_mat_move_down),
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }

                Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier.size(36.dp).testTag("distill_book_menu_${material.id}"),
                    ) {
                        Icon(
                            imageVector = HugeIcons.MoreVertical,
                            contentDescription = stringResource(R.string.more_options),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_mat_open_contents)) },
                            leadingIcon = { Icon(HugeIcons.BookOpen01, null, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                menuExpanded = false
                                onOpenContents(null)
                            },
                        )
                        DropdownMenuItem(
                            text = {
                                Text(
                                    stringResource(
                                        if (material.active) R.string.distill_mat_disable else R.string.distill_mat_enable,
                                    ),
                                )
                            },
                            leadingIcon = { Icon(HugeIcons.Tick01, null, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                menuExpanded = false
                                onToggleActive()
                            },
                        )
                        if (onMoveUp != null && !(showMultiControls && totalCount > 1)) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.distill_mat_move_up)) },
                                leadingIcon = { Icon(HugeIcons.ArrowUp01, null, modifier = Modifier.size(16.dp)) },
                                onClick = {
                                    menuExpanded = false
                                    onMoveUp()
                                },
                            )
                        }
                        if (onMoveDown != null && !(showMultiControls && totalCount > 1)) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.distill_mat_move_down)) },
                                leadingIcon = { Icon(HugeIcons.ArrowDown01, null, modifier = Modifier.size(16.dp)) },
                                onClick = {
                                    menuExpanded = false
                                    onMoveDown()
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_book_rename)) },
                            leadingIcon = { Icon(HugeIcons.PencilEdit01, null, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                menuExpanded = false
                                onRename()
                            },
                        )
                        if (onReplaceSingle != null) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.distill_mat_replace_file)) },
                                leadingIcon = { Icon(HugeIcons.FileImport, null, modifier = Modifier.size(16.dp)) },
                                onClick = {
                                    menuExpanded = false
                                    onReplaceSingle()
                                },
                            )
                        }
                        if (isPdf) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.distill_mat_pdf_proofread_menu)) },
                                leadingIcon = { Icon(HugeIcons.Eye, null, modifier = Modifier.size(16.dp)) },
                                onClick = {
                                    menuExpanded = false
                                    onOpenPdfProofread(null)
                                },
                            )
                        }
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_mat_export_markdown)) },
                            leadingIcon = { Icon(HugeIcons.FloppyDisk, null, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                menuExpanded = false
                                onOpenMarkdownRefine(DistillMarkdownRefineMode.EXPORT)
                            },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_mat_ai_refine)) },
                            leadingIcon = { Icon(HugeIcons.Sparkles, null, modifier = Modifier.size(16.dp)) },
                            onClick = {
                                menuExpanded = false
                                onOpenMarkdownRefine(DistillMarkdownRefineMode.REFINE)
                            },
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = stringResource(R.string.distill_book_remove),
                                    color = MaterialTheme.colorScheme.error,
                                )
                            },
                            leadingIcon = {
                                Icon(
                                    imageVector = HugeIcons.Delete02,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(16.dp),
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onRemove()
                            },
                        )
                    }
                }
            }

            if (!material.textAvailable && material.active) {
                Surface(
                    shape = MaterialTheme.shapes.extraSmall,
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                    modifier = Modifier.fillMaxWidth().testTag("distill_book_unavailable"),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp),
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
                            text = stringResource(R.string.distill_book_text_unavailable),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            if (isPdf || material.issues.isNotEmpty() || showCharsetChoices) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (isPdf) {
                        val pdfChipLabel = when {
                            activePdfRun != null -> stringResource(
                                R.string.distill_mat_pdf_ocr_running_chip,
                                activePdfRun.completedInRun,
                                activePdfRun.totalInRun,
                            )
                            material.pendingScanPages > 0 ->
                                "${stringResource(R.string.distill_mat_pdf_proofread)} (${material.pendingScanPages})"
                            else -> stringResource(R.string.distill_mat_pdf_proofread)
                        }
                        CliChoiceChip(
                            label = pdfChipLabel,
                            selected = activePdfRun != null || material.pendingScanPages > 0,
                            onClick = { onOpenPdfProofread(null) },
                            modifier = Modifier.testTag("distill_pdf_proofread_btn_${material.id}"),
                        )
                    }
                    if (material.issues.isNotEmpty()) {
                        CliChoiceChip(
                            label = stringResource(R.string.distill_book_issues_count, material.issues.size),
                            selected = issuesExpanded,
                            onClick = { issuesExpanded = !issuesExpanded },
                            modifier = Modifier.testTag("distill_book_issues_toggle"),
                        )
                    }
                    if (showCharsetChoices) {
                        Box {
                            val currentCharset = material.charset ?: material.charsetChoices.first()
                            CliChoiceChip(
                                label = stringResource(R.string.distill_book_charset_label, currentCharset),
                                selected = charsetMenuExpanded,
                                enabled = !busy,
                                onClick = { charsetMenuExpanded = true },
                                modifier = Modifier.testTag("distill_book_charset_button"),
                            )
                            DropdownMenu(
                                expanded = charsetMenuExpanded,
                                onDismissRequest = { charsetMenuExpanded = false },
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.LanguageCircle,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(15.dp),
                                    )
                                    Text(
                                        text = stringResource(R.string.distill_book_charset_hint),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                HorizontalDivider(
                                    color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                                )
                                material.charsetChoices.forEach { choice ->
                                    val isCurrent = choice.equals(material.charset, ignoreCase = true)
                                    DropdownMenuItem(
                                        text = { Text(choice) },
                                        trailingIcon = {
                                            if (isCurrent) {
                                                Icon(HugeIcons.Tick01, null, modifier = Modifier.size(16.dp))
                                            }
                                        },
                                        onClick = {
                                            charsetMenuExpanded = false
                                            if (!isCurrent) onChangeCharset(choice)
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (issuesExpanded && material.issues.isNotEmpty()) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    modifier = Modifier.fillMaxWidth().testTag("distill_book_issues_list"),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        material.issues.forEachIndexed { idx, issue ->
                            if (idx > 0) {
                                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                            }
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        if (isPdf && issue.kind == DistillMaterialIssueKind.UNREADABLE) {
                                            val pageNum = issue.detail.filter { it.isDigit() }.toIntOrNull()
                                            onOpenPdfProofread(pageNum)
                                        } else {
                                            val targetIndex = findSectionIndexForOffset(material.sections, issue.offset)
                                            onOpenContents(targetIndex)
                                        }
                                    }
                                    .padding(horizontal = 8.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Alert02,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.tertiary,
                                    modifier = Modifier.size(15.dp),
                                )
                                Text(
                                    text = formatBookIssue(context, material, issue),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                }
            }

            // Per-material target block assignment (only in ASSIGNED mode when active)
            if (showAssignedBlockPicker) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f))
                Column(
                    modifier = Modifier.fillMaxWidth().testTag("distill_material_assign_blocks_${material.id}"),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = stringResource(R.string.distill_mat_mode_assigned_label),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            TextButton(
                                onClick = onSelectAllAssignedBlocks,
                                enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_mat_assigned_all),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            TextButton(
                                onClick = onClearAssignedBlocks,
                                enabled = !busy,
                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.distill_mat_assigned_clear),
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                    }
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        targetBlocks.forEach { block ->
                            val picked = block.id in assignedBlockIds
                            CliChoiceChip(
                                label = block.title,
                                selected = picked,
                                enabled = !busy,
                                onClick = { onToggleAssignedBlock(block.id) },
                                modifier = Modifier.testTag("distill_assign_${material.id}_${block.id}"),
                            )
                        }
                    }
                    if (assignedBlockIds.none { id -> targetBlocks.any { it.id == id } }) {
                        Text(
                            text = stringResource(R.string.distill_mat_assigned_none_on_material),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary,
                        )
                    }
                }
            }
    }
}

@Composable
internal fun PasteMaterialDialog(
    defaultTitle: String,
    initialText: String = "",
    onConfirm: (title: String, text: String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var title by remember(defaultTitle) { mutableStateOf(defaultTitle) }
    val contentDraft = rememberSheetTextDraft("paste_material", initialText)
    var content by contentDraft::value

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
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_mat_paste_dialog_title),
                    style = MaterialTheme.typography.compactSheetTitle,
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.Cancel01,
                        contentDescription = stringResource(R.string.distill_close),
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text(stringResource(R.string.distill_mat_paste_title_label)) },
                    placeholder = { Text(stringResource(R.string.distill_mat_paste_title_placeholder)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth().testTag("distill_paste_material_title"),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = stringResource(R.string.distill_mat_paste_content_label),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    TextButton(
                        onClick = {
                            val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            val clipText = clipboard?.primaryClip
                                ?.takeIf { it.itemCount > 0 }
                                ?.getItemAt(0)
                                ?.coerceToText(context)
                                ?.toString()
                            if (!clipText.isNullOrEmpty()) {
                                content = if (content.isEmpty()) clipText else "$content\n$clipText"
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    ) {
                        Icon(HugeIcons.Clipboard, null, modifier = Modifier.size(14.dp))
                        Text(
                            text = stringResource(R.string.distill_source_paste),
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(start = 3.dp),
                        )
                    }
                }
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    placeholder = { Text(stringResource(R.string.distill_mat_paste_content_placeholder)) },
                    minLines = 4,
                    maxLines = 8,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 220.dp)
                        .testTag("distill_paste_material_content"),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(
                    onClick = {
                        contentDraft.discard()
                        onDismiss()
                    },
                ) {
                    Text(stringResource(R.string.distill_cancel))
                }
                Button(
                    onClick = {
                        val pasted = content
                        contentDraft.discard()
                        onConfirm(title.trim().ifBlank { defaultTitle }, pasted)
                    },
                    enabled = content.isNotBlank(),
                    modifier = Modifier
                        .padding(start = 8.dp)
                        .testTag("distill_paste_material_confirm"),
                ) {
                    Text(stringResource(R.string.distill_save))
                }
            }
        }
    }
}

@Composable
internal fun BookBatchOptionsRow(
    mode: DistillBatchMode,
    manualTokensInput: String,
    manualChaptersInput: String,
    onModeChange: (DistillBatchMode) -> Unit,
    onManualTokensChange: (String) -> Unit,
    onManualChaptersChange: (String) -> Unit,
    showLabel: Boolean = true,
) {
    Column(
        modifier = Modifier.fillMaxWidth().testTag("distill_batch_options"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        if (showLabel) {
            Text(
                text = stringResource(R.string.distill_batch_label),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        val modes = listOf(
            DistillBatchMode.AUTO to R.string.distill_batch_mode_auto,
            DistillBatchMode.SINGLE to R.string.distill_batch_mode_single,
            DistillBatchMode.MANUAL to R.string.distill_batch_mode_manual,
        )
        DistillFlatSegmentedBar(
            labels = modes.map { stringResource(it.second) },
            selectedIndex = modes.indexOfFirst { it.first == mode }.coerceAtLeast(0),
            itemTestTags = modes.map { "distill_batch_mode_${it.first.name.lowercase()}" },
            onSelect = { idx -> onModeChange(modes[idx].first) },
            modifier = Modifier.testTag("distill_batch_mode_row"),
        )

        if (mode == DistillBatchMode.MANUAL) {
            val hasAtLeastOne = (manualTokensInput.toIntOrNull()?.takeIf { it > 0 } != null) ||
                (manualChaptersInput.toIntOrNull()?.takeIf { it > 0 } != null)
            OutlinedTextField(
                value = manualTokensInput,
                onValueChange = onManualTokensChange,
                label = { Text(stringResource(R.string.distill_batch_manual_tokens_label)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth().testTag("distill_batch_manual_tokens"),
            )
            OutlinedTextField(
                value = manualChaptersInput,
                onValueChange = onManualChaptersChange,
                label = { Text(stringResource(R.string.distill_batch_manual_chapters_label)) },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth().testTag("distill_batch_manual_chapters"),
            )
            if (!hasAtLeastOne) {
                Text(
                    text = stringResource(R.string.distill_batch_manual_require_one),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.testTag("distill_batch_manual_require_one"),
                )
            }
        }
    }
}

internal fun estimateManualBatchCount(
    sections: List<DistillMaterialSection>,
    selectedIndices: Set<Int>,
    maxTokens: Int?,
    maxChapters: Int?,
    effectiveRanges: List<DistillTextRange>? = null,
): Int? {
    if (maxTokens == null && maxChapters == null) return null
    if (effectiveRanges != null && effectiveRanges.isEmpty()) return 0
    var count = 0
    var openTokens = 0L
    var openChapters = 0
    for (index in sections.indices) {
        if (index !in selectedIndices) continue
        val section = sections[index]
        val secLen = section.end - section.start
        if (secLen <= 0) continue
        val secTokens = if (effectiveRanges != null) {
            val overlap = DistillMaterialService.intersectRanges(
                listOf(DistillTextRange(section.start, section.end)),
                effectiveRanges,
            )
            val covered = overlap.sumOf { it.length }
            if (covered <= 0) continue
            ((section.tokens.toLong() * covered + secLen / 2L) / secLen.toLong()).coerceAtLeast(1L)
        } else {
            section.tokens.toLong()
        }
        val tooManyTokens = maxTokens != null && openChapters > 0 && openTokens + secTokens > maxTokens.toLong()
        val tooManyChapters = maxChapters != null && openChapters >= maxChapters
        if (tooManyTokens || tooManyChapters) {
            count++
            openTokens = 0L
            openChapters = 0
        }
        if (maxTokens != null && secTokens > maxTokens.toLong()) {
            count += ((secTokens + maxTokens - 1L) / maxTokens).toInt()
        } else {
            openTokens += secTokens
            openChapters++
        }
    }
    if (openChapters > 0) count++
    return count
}

@Composable
internal fun BookUsageLine(
    selectedTokens: Int,
    capacity: DistillCapacity?,
    batchOptions: DistillBatchOptions = DistillBatchOptions(),
    estimatedManualBatches: Int? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val available = capacity?.availableTokens
    val isSingle = batchOptions.mode == DistillBatchMode.SINGLE
    val isManual = batchOptions.mode == DistillBatchMode.MANUAL
    val isOver = available != null && selectedTokens > available
    val showOverWarning = isSingle && isOver

    val usageText = when {
        showOverWarning -> {
            val overflow = selectedTokens - available!!
            val modelName = capacity?.modelName?.takeIf { it.isNotBlank() }
            if (modelName != null) {
                stringResource(
                    R.string.distill_book_usage_over,
                    formatBookCount(context, selectedTokens),
                    modelName,
                    formatBookCount(context, overflow),
                )
            } else {
                stringResource(
                    R.string.distill_book_usage_over_unnamed,
                    formatBookCount(context, selectedTokens),
                    formatBookCount(context, overflow),
                )
            }
        }
        isManual && estimatedManualBatches != null && estimatedManualBatches > 0 -> {
            stringResource(
                R.string.distill_batch_usage_estimated,
                formatBookCount(context, selectedTokens),
                estimatedManualBatches,
            )
        }
        !isSingle && !isManual && isOver -> {
            val denom = available!!.takeIf { it > 0 } ?: 2_000
            val estimated = ((selectedTokens.toLong() + denom - 1L) / denom).coerceAtLeast(2L).toInt()
            stringResource(
                R.string.distill_batch_usage_estimated,
                formatBookCount(context, selectedTokens),
                estimated,
            )
        }
        !isSingle && !isManual && available == null && capacity != null && !capacity.modelName.isNullOrBlank() && selectedTokens > 0 -> {
            stringResource(
                R.string.distill_batch_usage_unknown_window,
                formatBookCount(context, selectedTokens),
            )
        }
        else -> {
            stringResource(R.string.distill_book_usage_normal, formatBookCount(context, selectedTokens))
        }
    }

    Text(
        text = usageText,
        style = MaterialTheme.typography.bodySmall,
        color = if (showOverWarning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.fillMaxWidth().testTag("distill_book_usage_line"),
    )
}

@Composable
internal fun BookTriStateCheckbox(
    state: ToggleableState,
    onClick: () -> Unit,
    contentDescriptionLabel: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val face = LocalFinishes.current
    val shape = RoundedCornerShape(4.dp)
    val partialDesc = stringResource(R.string.distill_book_state_partial)
    val filled = state != ToggleableState.Off
    Box(
        modifier = modifier
            .minimumInteractiveComponentSize()
            .semantics {
                contentDescription = contentDescriptionLabel
                if (state == ToggleableState.Indeterminate) {
                    stateDescription = partialDesc
                }
            }
            .triStateToggleable(
                state = state,
                enabled = enabled,
                role = Role.Checkbox,
                onClick = onClick,
            )
            .padding(2.dp)
            .size(20.dp)
            .alpha(if (enabled) 1f else 0.42f)
            .then(
                if (filled) Modifier.keySurface(face.action, shape, false)
                else Modifier.inputSurface(shape),
            ),
        contentAlignment = Alignment.Center,
    ) {
        when (state) {
            ToggleableState.On -> Icon(HugeIcons.Tick02, null, Modifier.size(16.dp), tint = face.actionInk)
            ToggleableState.Indeterminate -> Icon(HugeIcons.MinusSign, null, Modifier.size(14.dp), tint = face.actionInk)
            ToggleableState.Off -> Unit
        }
    }
}

@Composable
internal fun BookRenameContent(
    @StringRes titleRes: Int,
    @StringRes labelRes: Int,
    initialValue: String,
    allowBlank: Boolean = false,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var value by remember(initialValue) { mutableStateOf(initialValue) }
    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = stringResource(titleRes),
            style = MaterialTheme.typography.compactSheetTitle,
        )
        OutlinedTextField(
            value = value,
            onValueChange = { value = it },
            label = { Text(stringResource(labelRes)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("distill_book_rename_input"),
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
                onClick = { onConfirm(value.trim()) },
                enabled = allowBlank || value.isNotBlank(),
                modifier = Modifier
                    .padding(start = 8.dp)
                    .testTag("distill_book_rename_confirm"),
            ) {
                Text(stringResource(R.string.distill_save))
            }
        }
    }
}

@Composable
internal fun BookRenameDialog(
    @StringRes titleRes: Int,
    @StringRes labelRes: Int,
    initialValue: String,
    allowBlank: Boolean = false,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
    ) {
        BookRenameContent(
            titleRes = titleRes,
            labelRes = labelRes,
            initialValue = initialValue,
            allowBlank = allowBlank,
            onConfirm = onConfirm,
            onDismiss = onDismiss,
            modifier = Modifier
                .navigationBarsPadding()
                .imePadding()
                .padding(horizontal = AppSpacing.md)
                .padding(bottom = AppSpacing.md),
        )
    }
}

/** Indexes that count as chapters: a volume title without text of its own is only a heading. */
internal fun chapterIndices(sections: List<DistillMaterialSection>): List<Int> = sections.indices.filterNot { index ->
    val section = sections[index]
    section.start == section.end && (sections.getOrNull(index + 1)?.level ?: 0) > section.level
}

internal fun computeSubtreeEnds(sections: List<DistillMaterialSection>): IntArray {
    val n = sections.size
    val ends = IntArray(n)
    val stack = ArrayList<Int>()
    for (i in n - 1 downTo 0) {
        val level = sections[i].level
        while (stack.isNotEmpty() && sections[stack.last()].level > level) {
            stack.removeAt(stack.lastIndex)
        }
        ends[i] = (stack.lastOrNull() ?: n) - 1
        stack.add(i)
    }
    return ends
}

internal fun computeSectionToggleStates(
    sections: List<DistillMaterialSection>,
    subtreeEnds: IntArray,
    selected: Set<Int>,
): List<ToggleableState> {
    val n = sections.size
    val prefix = IntArray(n + 1)
    for (i in 0 until n) {
        prefix[i + 1] = prefix[i] + if (i in selected) 1 else 0
    }
    return List(n) { i ->
        val end = subtreeEnds[i]
        if (end <= i) {
            if (i in selected) ToggleableState.On else ToggleableState.Off
        } else {
            val rangeStart = if (sections[i].end > sections[i].start) i else i + 1
            val total = end - rangeStart + 1
            val chosen = prefix[end + 1] - prefix[rangeStart]
            when {
                chosen <= 0 -> ToggleableState.Off
                chosen >= total -> ToggleableState.On
                else -> ToggleableState.Indeterminate
            }
        }
    }
}

internal fun toggledSelection(
    sections: List<DistillMaterialSection>,
    subtreeEnds: IntArray,
    currentSelected: Set<Int>,
    index: Int,
): Set<Int> {
    val end = subtreeEnds[index]
    val next = HashSet(currentSelected)
    if (end <= index) {
        if (index in next) next.remove(index) else next.add(index)
        return next
    }
    val rangeStart = if (sections[index].end > sections[index].start) index else index + 1
    val allSelected = (rangeStart..end).all { it in currentSelected }
    if (allSelected) {
        for (i in index..end) next.remove(i)
    } else {
        for (i in index..end) next.add(i)
    }
    return next
}

internal fun findSectionIndexForOffset(sections: List<DistillMaterialSection>, offset: Int): Int {
    if (sections.isEmpty()) return 0
    val exactEmpty = sections.indexOfFirst { it.start == offset && it.end == offset }
    if (exactEmpty >= 0) return exactEmpty
    val containing = sections.indexOfFirst { offset >= it.start && offset < it.end }
    if (containing >= 0) return containing
    val lastBefore = sections.indexOfLast { it.start <= offset }
    return if (lastBefore >= 0) lastBefore else 0
}

internal fun sectionDisplayName(
    context: Context,
    sections: List<DistillMaterialSection>,
    index: Int,
): String {
    val section = sections.getOrNull(index) ?: return context.getString(R.string.distill_book_section_fallback, index + 1)
    return section.title.ifBlank {
        section.preview.ifBlank { context.getString(R.string.distill_book_section_fallback, index + 1) }
    }
}

internal fun formatBookIssue(
    context: Context,
    material: DistillMaterial,
    issue: DistillMaterialIssue,
): String {
    val fallbackSection = sectionDisplayName(
        context = context,
        sections = material.sections,
        index = findSectionIndexForOffset(material.sections, issue.offset),
    )
    return when (issue.kind) {
        DistillMaterialIssueKind.MISSING_FILE ->
            context.getString(R.string.distill_book_issue_missing_file, issue.detail)
        DistillMaterialIssueKind.UNREADABLE ->
            context.getString(R.string.distill_book_issue_unreadable, issue.detail)
        DistillMaterialIssueKind.EMPTY_SECTION ->
            context.getString(R.string.distill_book_issue_empty_section, issue.detail.ifBlank { fallbackSection })
        DistillMaterialIssueKind.GARBLED ->
            context.getString(R.string.distill_book_issue_garbled, issue.detail.ifBlank { fallbackSection }, issue.count)
    }
}

@StringRes
internal fun bookReadErrorRes(failure: BookReadFailure?): Int = when (failure) {
    BookReadFailure.ENCRYPTED -> R.string.distill_book_error_encrypted
    BookReadFailure.UNSUPPORTED -> R.string.distill_mat_error_unsupported
    BookReadFailure.TOO_LARGE -> R.string.distill_book_error_too_large
    BookReadFailure.DAMAGED -> R.string.distill_book_error_damaged
    BookReadFailure.EMPTY -> R.string.distill_book_error_empty
    null -> R.string.distill_book_error_generic
}

internal fun formatBookChars(context: Context, chars: Int): String {
    val safe = chars.coerceAtLeast(0)
    if (isCjkTenThousandLocale(context)) {
        if (safe >= 10_000) {
            return context.getString(R.string.distill_book_chars_wan, formatOneDecimal(safe / 10_000.0))
        }
        return context.getString(R.string.distill_book_chars_exact, NumberFormat.getIntegerInstance().format(safe))
    }
    return context.getString(R.string.distill_book_chars_exact, formatShortWestern(safe))
}

internal fun formatBookCount(context: Context, count: Int): String {
    val safe = count.coerceAtLeast(0)
    if (isCjkTenThousandLocale(context)) {
        if (safe >= 10_000) {
            return context.getString(R.string.distill_book_count_wan, formatOneDecimal(safe / 10_000.0))
        }
        return NumberFormat.getIntegerInstance().format(safe)
    }
    return formatShortWestern(safe)
}

private fun isCjkTenThousandLocale(context: Context): Boolean {
    val lang = context.resources.configuration.locales.get(0)?.language ?: Locale.getDefault().language
    return lang == "zh" || lang == "ja" || lang == "ko"
}

private fun formatOneDecimal(value: Double): String {
    val roundedTenths = kotlin.math.round(value * 10.0).toLong()
    return if (roundedTenths % 10L == 0L) {
        (roundedTenths / 10L).toString()
    } else {
        "${roundedTenths / 10L}.${roundedTenths % 10L}"
    }
}

private fun formatShortWestern(value: Int): String = when {
    value >= 1_000_000 -> "${formatOneDecimal(value / 1_000_000.0)}M"
    value >= 100_000 -> "${kotlin.math.round(value / 1_000.0).toLong()}k"
    value >= 1_000 -> "${formatOneDecimal(value / 1_000.0)}k"
    else -> NumberFormat.getIntegerInstance().format(value)
}

internal fun resolveDocumentDisplayName(context: Context, uri: Uri): String {
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (idx >= 0 && cursor.moveToFirst()) {
                val name = cursor.getString(idx)
                if (!name.isNullOrBlank()) return name
            }
        }
    }
    return uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "book"
}

internal fun buildSelectedRanges(
    sections: List<DistillMaterialSection>,
    selectedIndices: Set<Int>,
): List<DistillTextRange> {
    val ranges = ArrayList<DistillTextRange>()
    for (i in sections.indices) {
        if (i !in selectedIndices) continue
        val section = sections[i]
        if (section.start >= section.end) continue
        val last = ranges.lastOrNull()
        if (last != null && last.end == section.start) {
            ranges[ranges.lastIndex] = DistillTextRange(last.start, section.end)
        } else {
            ranges.add(DistillTextRange(section.start, section.end))
        }
    }
    return ranges
}

internal suspend fun loadMaterialsPreviewExcerpt(
    materialService: DistillMaterialService,
    activeMaterials: List<DistillMaterial>,
    selectedByMaterial: (DistillMaterial) -> Set<Int>,
    taskSamplingActive: Boolean = isTaskSamplingActive(activeMaterials),
    maxChars: Int = BOOK_PREVIEW_MAX_CHARS,
): BookPreviewExcerpt {
    val out = StringBuilder()
    var truncated = false
    val readableEntries = activeMaterials.mapNotNull { material ->
        if (!material.textAvailable) return@mapNotNull null
        val ranges = effectiveRangesForMaterial(
            material,
            selectedByMaterial(material),
            taskSamplingActive = taskSamplingActive,
        )
        if (ranges.isEmpty()) null else material to ranges
    }
    val multi = readableEntries.size > 1
    for ((material, ranges) in readableEntries) {
        if (multi) {
            val header = "${if (out.isNotEmpty()) "\n\n" else ""}=== ${material.title.ifBlank { material.fileName }} ==="
            if (out.length + header.length >= maxChars) {
                truncated = true
                break
            }
            out.append(header)
        }
        for (range in ranges) {
            val separator = if (out.isNotEmpty()) "\n\n" else ""
            val remaining = maxChars - out.length - separator.length
            if (remaining <= 0) {
                truncated = true
                break
            }
            val rangeLen = range.end - range.start
            val toRead = minOf(rangeLen, remaining)
            val raw = materialService.readText(material.id, range.start, range.start + toRead) ?: break
            val safeChunk = if (toRead < rangeLen && raw.isNotEmpty() && raw.last().isHighSurrogate()) {
                raw.dropLast(1)
            } else {
                raw
            }
            val trimmed = safeChunk.trim('\n')
            if (trimmed.isNotEmpty()) {
                out.append(separator)
                out.append(trimmed)
            }
            if (toRead < rangeLen) {
                truncated = true
                break
            }
        }
        if (truncated) break
    }
    return BookPreviewExcerpt(text = out.toString(), truncated = truncated)
}
