package me.rerere.rikkihub.ui.pages.distill

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.triStateToggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.document.book.BookReadException
import me.rerere.document.book.BookReadFailure
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.Book02
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.Delete02
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.LanguageCircle
import me.rerere.hugeicons.stroke.MinusSign
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.PencilEdit01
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
import me.rerere.rikkihub.data.distill.DistillTextRange
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.components.ui.RadioButton
import me.rerere.rikkihub.ui.components.ui.SegmentedButton
import me.rerere.rikkihub.ui.components.ui.SingleChoiceSegmentedButtonRow
import me.rerere.rikkihub.ui.components.ui.inputSurface
import me.rerere.rikkihub.ui.components.ui.keySurface
import me.rerere.rikkihub.ui.components.ui.segmentShape
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.LocalFinishes
import java.text.NumberFormat
import java.util.Locale
import kotlin.uuid.Uuid

internal const val BOOK_PREVIEW_MAX_CHARS = 20_000
private const val SELECTION_DEBOUNCE_MS = 300L

internal sealed interface BookImportState {
    data object Idle : BookImportState
    data class Importing(val fileName: String) : BookImportState
    data class Failed(val fileName: String?, val failure: BookReadFailure?) : BookImportState
}

internal data class BookPreviewExcerpt(
    val text: String,
    val truncated: Boolean,
)

internal class BookSourceController(
    private val context: Context,
    val materialService: DistillMaterialService,
    private val scope: CoroutineScope,
    private val flushScope: CoroutineScope,
    private val onShowMessage: (text: String, isError: Boolean, undoLabel: String?, onUndo: (() -> Unit)?) -> Unit,
) {
    private var observedMaterials: List<DistillMaterial> by mutableStateOf(emptyList())
    private var confirmedById: Map<String, DistillMaterial> by mutableStateOf(emptyMap())
    private var optimisticSelections: Map<String, Set<Int>> by mutableStateOf(emptyMap())

    var importState: BookImportState by mutableStateOf(BookImportState.Idle)
        private set
    var capacity: DistillCapacity? by mutableStateOf(null)
    var busyMaterialId: String? by mutableStateOf(null)
        private set
    var batchMode: DistillBatchMode by mutableStateOf(DistillBatchMode.AUTO)
    var manualTokensInput: String by mutableStateOf("")
    var manualChaptersInput: String by mutableStateOf("")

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
            confirmedById[observed.id]
                ?.takeIf { it.revision > observed.revision }
                ?.copy(active = observed.active)
                ?: observed
        }

    val activeMaterial: DistillMaterial?
        get() = materials.firstOrNull { it.active }

    fun findMaterial(materialId: String): DistillMaterial? =
        materials.firstOrNull { it.id == materialId } ?: confirmedById[materialId]

    fun selectedSetFor(material: DistillMaterial): Set<Int> {
        val override = optimisticSelections[material.id]
        if (override != null) return override
        return material.sections.indices.filterTo(HashSet(material.sections.size)) {
            material.sections[it].selected
        }
    }

    fun hasPendingSelection(materialId: String): Boolean = materialId in pendingSelectionIds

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
    }

    fun setSelection(material: DistillMaterial, nextSelected: Set<Int>) {
        val clamped = nextSelected.filterTo(HashSet(nextSelected.size)) { it in material.sections.indices }
        optimisticSelections = optimisticSelections + (material.id to clamped)
        pendingSelectionIds.add(material.id)
        selectionSeqById[material.id] = (selectionSeqById[material.id] ?: 0L) + 1L
        debounceJobs.remove(material.id)?.cancel()
        debounceJobs[material.id] = scope.launch {
            delay(SELECTION_DEBOUNCE_MS)
            // The wait is over: flushing cancels the pending wait, which must not be this coroutine.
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

    suspend fun changeCharset(materialId: String, charset: String): DistillMaterial? = editMutex.withLock {
        debounceJobs.remove(materialId)?.cancel()
        pendingSelectionIds.remove(materialId)
        optimisticSelections = optimisticSelections - materialId
        val current = findMaterial(materialId) ?: return@withLock null
        busyMaterialId = materialId
        try {
            val result = materialService.changeCharset(materialId, current.revision, charset)
            handleMaterialResultLocked(materialId, result)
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
                        runCatching { materialService.restore(material.id) }
                    }
                }
            } else {
                onShowMessage(context.getString(R.string.distill_save_failed), true, null, null)
            }
        }
    }

    fun startImport(
        uri: Uri,
        ensureStyleReady: suspend (fileName: String) -> Pair<String, Boolean>?,
        onImportSucceeded: (material: DistillMaterial, autoNamed: Boolean) -> Unit,
    ) {
        importJob?.cancel()
        importJob = scope.launch {
            val fileName = withContext(Dispatchers.IO) { resolveDocumentDisplayName(context, uri) }
            importState = BookImportState.Importing(fileName)
            try {
                val ready = ensureStyleReady(fileName)
                if (ready == null) {
                    importState = BookImportState.Failed(fileName, null)
                    return@launch
                }
                val (styleId, autoNamed) = ready
                val materialId = Uuid.random().toString()
                val imported = withContext(Dispatchers.IO) {
                    val stream = context.contentResolver.openInputStream(uri)
                        ?: throw BookReadException(BookReadFailure.DAMAGED)
                    stream.use { input ->
                        materialService.import(
                            styleId = styleId,
                            materialId = materialId,
                            fileName = fileName,
                            input = input,
                        )
                    }
                }
                if (imported == null) {
                    importState = BookImportState.Failed(fileName, null)
                    return@launch
                }
                confirmedById = confirmedById + (imported.id to imported)
                importState = BookImportState.Idle
                onImportSucceeded(imported, autoNamed)
            } catch (cancel: CancellationException) {
                // Whoever cancelled already set the state, possibly for the import that replaced this one.
                throw cancel
            } catch (error: BookReadException) {
                importState = BookImportState.Failed(fileName, error.failure)
            } catch (_: Exception) {
                importState = BookImportState.Failed(fileName, null)
            } finally {
                if (importJob == coroutineContext[Job]) {
                    importJob = null
                }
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

    fun clearImportError() {
        if (importState is BookImportState.Failed) {
            importState = BookImportState.Idle
        }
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
            handleMaterialResultLocked(materialId, result)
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
                    if (selectionSeqById[materialId] == seq) {
                        pendingSelectionIds.remove(materialId)
                        optimisticSelections = optimisticSelections - materialId
                    }
                }
                is DistillMaterialResult.Conflict -> {
                    adoptConflictLocked(materialId, result.current)
                    return null
                }
                DistillMaterialResult.NotFound -> {
                    pendingSelectionIds.remove(materialId)
                    optimisticSelections = optimisticSelections - materialId
                    confirmedById = confirmedById - materialId
                    return null
                }
            }
        }
        return latest
    }

    private fun handleMaterialResultLocked(
        materialId: String,
        result: DistillMaterialResult,
    ): DistillMaterial? = when (result) {
        is DistillMaterialResult.Updated -> {
            confirmedById = confirmedById + (materialId to result.material)
            result.material
        }
        is DistillMaterialResult.Conflict -> {
            adoptConflictLocked(materialId, result.current)
            null
        }
        DistillMaterialResult.NotFound -> {
            pendingSelectionIds.remove(materialId)
            optimisticSelections = optimisticSelections - materialId
            confirmedById = confirmedById - materialId
            null
        }
    }

    private fun adoptConflictLocked(materialId: String, current: DistillMaterial) {
        debounceJobs.remove(materialId)?.cancel()
        pendingSelectionIds.remove(materialId)
        optimisticSelections = optimisticSelections - materialId
        confirmedById = confirmedById + (materialId to current)
        onShowMessage(context.getString(R.string.distill_book_conflict_refreshed), false, null, null)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BookSourceSection(
    controller: BookSourceController,
    onPickFile: () -> Unit,
    onActivateBook: (String) -> Unit,
    onOpenContents: (materialId: String, focusSectionIndex: Int?) -> Unit,
    onRenameBook: (materialId: String, title: String) -> Unit,
    onChangeCharset: (materialId: String, charset: String) -> Unit,
    onBatchOptionsChanged: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val materials = controller.materials
    val activeMaterial = controller.activeMaterial
    val importState = controller.importState

    var renameTarget by remember { mutableStateOf<DistillMaterial?>(null) }
    var issuesExpanded by remember(activeMaterial?.id) { mutableStateOf(false) }
    var charsetMenuExpanded by remember(activeMaterial?.id) { mutableStateOf(false) }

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
                            text = stringResource(R.string.distill_book_importing, importState.fileName),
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
            is BookImportState.Failed -> {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                    modifier = Modifier.fillMaxWidth().testTag("distill_book_import_error"),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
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
                                text = stringResource(bookReadErrorRes(importState.failure)),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.weight(1f),
                            )
                            if (materials.isNotEmpty()) {
                                IconButton(
                                    onClick = controller::clearImportError,
                                    modifier = Modifier.size(28.dp),
                                ) {
                                    Icon(
                                        imageVector = HugeIcons.Cancel01,
                                        contentDescription = stringResource(R.string.distill_close),
                                        modifier = Modifier.size(15.dp),
                                    )
                                }
                            }
                        }
                        OutlinedButton(
                            onClick = onPickFile,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("distill_book_reselect"),
                        ) {
                            Text(stringResource(R.string.distill_book_reselect))
                        }
                    }
                }
            }
            BookImportState.Idle -> Unit
        }

        if (materials.isEmpty()) {
            if (importState is BookImportState.Idle) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                    modifier = Modifier.fillMaxWidth().testTag("distill_book_empty"),
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 16.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        OutlinedButton(
                            onClick = onPickFile,
                            modifier = Modifier.testTag("distill_book_choose_file"),
                        ) {
                            Icon(HugeIcons.FileImport, null, modifier = Modifier.size(16.dp))
                            Text(
                                text = stringResource(R.string.distill_book_choose_file),
                                modifier = Modifier.padding(start = 6.dp),
                            )
                        }
                        Text(
                            text = stringResource(R.string.distill_book_supported_formats),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            val showRadio = materials.size > 1
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                materials.forEach { material ->
                    val selectedSet = controller.selectedSetFor(material)
                    val selectedChars = remember(material.sections, selectedSet) {
                        material.sections.withIndex().sumOf { (idx, sec) ->
                            if (idx in selectedSet) (sec.end - sec.start).coerceAtLeast(0) else 0
                        }
                    }
                    val chapters = remember(material.sections) { chapterIndices(material.sections) }
                    BookItemRow(
                        material = material,
                        selectedChapterCount = chapters.count { it in selectedSet },
                        chapterCount = chapters.size,
                        selectedChars = selectedChars,
                        showRadio = showRadio,
                        busy = controller.busyMaterialId == material.id,
                        onSelectBook = { onActivateBook(material.id) },
                        onOpenContents = { onOpenContents(material.id, null) },
                        onRename = { renameTarget = material },
                        onRemove = { controller.removeBook(material) },
                    )
                }
            }

            if (activeMaterial != null) {
                val activeSelected = controller.selectedSetFor(activeMaterial)
                val selectedTokens = remember(activeMaterial.sections, activeSelected) {
                    activeMaterial.sections.withIndex().sumOf { (idx, sec) ->
                        if (idx in activeSelected) sec.tokens else 0
                    }
                }

                if (!activeMaterial.textAvailable) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.55f),
                        modifier = Modifier.fillMaxWidth().testTag("distill_book_unavailable"),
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
                                text = stringResource(R.string.distill_book_text_unavailable),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }

                val batchOptions = controller.effectiveBatchOptions()
                val estimatedManualBatches = remember(activeMaterial.sections, activeSelected, batchOptions) {
                    if (batchOptions.mode == DistillBatchMode.MANUAL) {
                        estimateManualBatchCount(
                            sections = activeMaterial.sections,
                            selectedIndices = activeSelected,
                            maxTokens = batchOptions.tokensPerBatch,
                            maxChapters = batchOptions.chaptersPerBatch,
                        )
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

                if (activeMaterial.issues.isNotEmpty() || activeMaterial.charsetChoices.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (activeMaterial.issues.isNotEmpty()) {
                            CliChoiceChip(
                                label = stringResource(R.string.distill_book_issues_count, activeMaterial.issues.size),
                                selected = issuesExpanded,
                                onClick = { issuesExpanded = !issuesExpanded },
                                modifier = Modifier.testTag("distill_book_issues_toggle"),
                            )
                        }
                        if (activeMaterial.charsetChoices.isNotEmpty()) {
                            Box {
                                val currentCharset = activeMaterial.charset ?: activeMaterial.charsetChoices.first()
                                CliChoiceChip(
                                    label = stringResource(R.string.distill_book_charset_label, currentCharset),
                                    selected = charsetMenuExpanded,
                                    enabled = controller.busyMaterialId != activeMaterial.id,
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
                                    activeMaterial.charsetChoices.forEach { choice ->
                                        val isCurrent = choice.equals(activeMaterial.charset, ignoreCase = true)
                                        DropdownMenuItem(
                                            text = { Text(choice) },
                                            trailingIcon = {
                                                if (isCurrent) {
                                                    Icon(HugeIcons.Tick01, null, modifier = Modifier.size(16.dp))
                                                }
                                            },
                                            onClick = {
                                                charsetMenuExpanded = false
                                                if (!isCurrent) {
                                                    onChangeCharset(activeMaterial.id, choice)
                                                }
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                if (issuesExpanded && activeMaterial.issues.isNotEmpty()) {
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(0.75.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                        modifier = Modifier.fillMaxWidth().testTag("distill_book_issues_list"),
                    ) {
                        Column(modifier = Modifier.fillMaxWidth()) {
                            activeMaterial.issues.forEachIndexed { idx, issue ->
                                if (idx > 0) {
                                    HorizontalDivider(
                                        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.4f),
                                    )
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            val targetIndex = findSectionIndexForOffset(
                                                activeMaterial.sections,
                                                issue.offset,
                                            )
                                            onOpenContents(activeMaterial.id, targetIndex)
                                        }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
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
                                        text = formatBookIssue(context, activeMaterial, issue),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Start,
            ) {
                OutlinedButton(
                    onClick = onPickFile,
                    enabled = importState !is BookImportState.Importing,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.testTag("distill_book_import_another"),
                ) {
                    Icon(HugeIcons.FileImport, null, modifier = Modifier.size(15.dp))
                    Text(
                        text = stringResource(R.string.distill_book_import_another),
                        modifier = Modifier.padding(start = 5.dp),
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
}

@Composable
private fun BookItemRow(
    material: DistillMaterial,
    selectedChapterCount: Int,
    chapterCount: Int,
    selectedChars: Int,
    showRadio: Boolean,
    busy: Boolean,
    onSelectBook: () -> Unit,
    onOpenContents: () -> Unit,
    onRename: () -> Unit,
    onRemove: () -> Unit,
) {
    val context = LocalContext.current
    var menuExpanded by remember { mutableStateOf(false) }
    val displayTitle = material.title.ifBlank { material.fileName }
    val summaryText = stringResource(
        R.string.distill_book_selected_summary,
        selectedChapterCount,
        chapterCount,
        formatBookChars(context, selectedChars),
    )

    Surface(
        shape = MaterialTheme.shapes.small,
        color = if (material.active) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLow
        },
        border = BorderStroke(
            width = if (material.active) 1.dp else 0.75.dp,
            color = if (material.active) {
                MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
            } else {
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)
            },
        ),
        modifier = Modifier.fillMaxWidth().testTag("distill_book_row_${material.id}"),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = if (showRadio) 4.dp else 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            if (showRadio) {
                val selectBookCd = stringResource(R.string.distill_book_select_book_cd, displayTitle)
                RadioButton(
                    selected = material.active,
                    onClick = onSelectBook,
                    modifier = Modifier.semantics { contentDescription = selectBookCd },
                )
            } else {
                Icon(
                    imageVector = HugeIcons.Book02,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(18.dp),
                )
            }

            val openContentsCd = stringResource(R.string.distill_book_open_contents_cd)
            Column(
                modifier = Modifier
                    .weight(1f)
                    .clip(MaterialTheme.shapes.extraSmall)
                    .clickable(onClickLabel = openContentsCd, onClick = onOpenContents)
                    .padding(vertical = 2.dp, horizontal = 2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Text(
                    text = displayTitle,
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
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

            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.size(34.dp).testTag("distill_book_menu_${material.id}"),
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
                        text = { Text(stringResource(R.string.distill_book_rename)) },
                        leadingIcon = { Icon(HugeIcons.PencilEdit01, null, modifier = Modifier.size(16.dp)) },
                        onClick = {
                            menuExpanded = false
                            onRename()
                        },
                    )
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
    }
}

@Composable
private fun BookBatchOptionsRow(
    mode: DistillBatchMode,
    manualTokensInput: String,
    manualChaptersInput: String,
    onModeChange: (DistillBatchMode) -> Unit,
    onManualTokensChange: (String) -> Unit,
    onManualChaptersChange: (String) -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth().testTag("distill_batch_options"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(
            text = stringResource(R.string.distill_batch_label),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        SingleChoiceSegmentedButtonRow(
            modifier = Modifier.fillMaxWidth().testTag("distill_batch_mode_row"),
        ) {
            val modes = listOf(
                DistillBatchMode.AUTO to R.string.distill_batch_mode_auto,
                DistillBatchMode.SINGLE to R.string.distill_batch_mode_single,
                DistillBatchMode.MANUAL to R.string.distill_batch_mode_manual,
            )
            modes.forEachIndexed { index, (option, labelRes) ->
                SegmentedButton(
                    selected = mode == option,
                    onClick = { onModeChange(option) },
                    shape = segmentShape(index, modes.size),
                    modifier = Modifier.testTag("distill_batch_mode_${option.name.lowercase()}"),
                ) {
                    Text(
                        text = stringResource(labelRes),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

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
): Int? {
    if (maxTokens == null && maxChapters == null) return null
    var count = 0
    var openTokens = 0L
    var openChapters = 0
    for (index in sections.indices) {
        if (index !in selectedIndices) continue
        val section = sections[index]
        if (section.start >= section.end) continue
        val tooManyTokens = maxTokens != null && openChapters > 0 && openTokens + section.tokens > maxTokens.toLong()
        val tooManyChapters = maxChapters != null && openChapters >= maxChapters
        if (tooManyTokens || tooManyChapters) {
            count++
            openTokens = 0L
            openChapters = 0
        }
        if (maxTokens != null && section.tokens > maxTokens) {
            count += ((section.tokens.toLong() + maxTokens - 1L) / maxTokens).toInt()
        } else {
            openTokens += section.tokens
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
internal fun BookRenameDialog(
    @StringRes titleRes: Int,
    @StringRes labelRes: Int,
    initialValue: String,
    allowBlank: Boolean = false,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var value by remember(initialValue) { mutableStateOf(initialValue) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(titleRes)) },
        text = {
            OutlinedTextField(
                value = value,
                onValueChange = { value = it },
                label = { Text(stringResource(labelRes)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("distill_book_rename_input"),
            )
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(value.trim()) },
                enabled = allowBlank || value.isNotBlank(),
                modifier = Modifier.testTag("distill_book_rename_confirm"),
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
    BookReadFailure.UNSUPPORTED -> R.string.distill_book_error_unsupported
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

internal suspend fun loadBookPreviewExcerpt(
    materialService: DistillMaterialService,
    material: DistillMaterial,
    selectedIndices: Set<Int>,
    maxChars: Int = BOOK_PREVIEW_MAX_CHARS,
): BookPreviewExcerpt {
    if (!material.textAvailable) return BookPreviewExcerpt(text = "", truncated = false)
    val ranges = buildSelectedRanges(material.sections, selectedIndices)
    if (ranges.isEmpty()) return BookPreviewExcerpt(text = "", truncated = false)
    val out = StringBuilder()
    var truncated = false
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
    return BookPreviewExcerpt(text = out.toString(), truncated = truncated)
}
