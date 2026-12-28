package me.rerere.rikkihub.ui.pages.distill

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Alert02
import me.rerere.hugeicons.stroke.ArrowLeft01
import me.rerere.hugeicons.stroke.ArrowRight01
import me.rerere.hugeicons.stroke.Cancel01
import me.rerere.hugeicons.stroke.CheckmarkCircle02
import me.rerere.hugeicons.stroke.Copy01
import me.rerere.hugeicons.stroke.Download01
import me.rerere.hugeicons.stroke.FileImport
import me.rerere.hugeicons.stroke.Fullscreen
import me.rerere.hugeicons.stroke.InformationCircle
import me.rerere.hugeicons.stroke.MinusSign
import me.rerere.hugeicons.stroke.MoreVertical
import me.rerere.hugeicons.stroke.Pause
import me.rerere.hugeicons.stroke.Play
import me.rerere.hugeicons.stroke.PlusSign
import me.rerere.hugeicons.stroke.Refresh01
import me.rerere.hugeicons.stroke.Refresh03
import me.rerere.hugeicons.stroke.Stop
import me.rerere.hugeicons.stroke.Tick01
import me.rerere.hugeicons.stroke.View
import me.rerere.hugeicons.stroke.ViewOff
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.distill.DistillMaterial
import me.rerere.rikkihub.data.distill.DistillMaterialPage
import me.rerere.rikkihub.data.distill.DistillMaterialPageStatus
import me.rerere.rikkihub.data.distill.DistillPdfAttachOriginalResult
import me.rerere.rikkihub.data.distill.DistillPdfControlParams
import me.rerere.rikkihub.data.distill.DistillPdfControlResult
import me.rerere.rikkihub.data.distill.DistillPdfErrorCodes
import me.rerere.rikkihub.data.distill.DistillPdfLineBox
import me.rerere.rikkihub.data.distill.DistillPdfOcrModelStateKind
import me.rerere.rikkihub.data.distill.DistillPdfOcrModelStatus
import me.rerere.rikkihub.data.distill.DistillPdfPageDetail
import me.rerere.rikkihub.data.distill.DistillPdfPageSummary
import me.rerere.rikkihub.data.distill.DistillPdfProofreadParams
import me.rerere.rikkihub.data.distill.DistillPdfProofreadResult
import me.rerere.rikkihub.data.distill.DistillPdfRebuildResult
import me.rerere.rikkihub.data.distill.DistillPdfRunState
import me.rerere.rikkihub.data.distill.DistillPdfRunStatus
import me.rerere.rikkihub.data.distill.DistillPdfService
import me.rerere.rikkihub.data.distill.DistillPdfStartOcrParams
import me.rerere.rikkihub.data.distill.DistillPdfStartResult
import me.rerere.rikkihub.data.distill.DistillPdfState
import me.rerere.rikkihub.ui.components.ui.Button
import me.rerere.rikkihub.ui.components.ui.Card
import me.rerere.rikkihub.ui.components.ui.DropdownMenu
import me.rerere.rikkihub.ui.components.ui.FilledTonalButton
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet
import me.rerere.rikkihub.ui.components.ui.OutlinedButton
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.amoledOutline
import me.rerere.rikkihub.ui.theme.compactSheetTitle
import org.koin.compose.koinInject
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.uuid.Uuid

private enum class PdfPageFilter {
    ALL,
    LOW_CONFIDENCE,
    PENDING_OR_FAILED,
    CORRECTED,
}

private enum class PdfCompareLayout {
    SPLIT,
    IMAGE_ONLY,
    TEXT_ONLY,
}

private sealed interface PendingProofreadNavigation {
    data object BackToOverview : PendingProofreadNavigation
    data class GoToPage(val pageNumber: Int) : PendingProofreadNavigation
    data object DismissSheet : PendingProofreadNavigation
}

private data class PdfProofreadConflictState(
    val pageNumber: Int,
    val errorCode: String,
    val currentMaterial: DistillMaterial,
    val currentPage: DistillMaterialPage?,
    val draftText: String,
    val targetStatus: String,
)

private const val MAX_MISSING_PAGES_INLINE = 12

@Composable
internal fun DistillPdfProofreadSheet(
    material: DistillMaterial,
    initialPage: Int? = null,
    onMaterialUpdated: (DistillMaterial) -> Unit,
    onPickOriginalFile: (onPicked: (Uri) -> Unit) -> Unit,
    onCopyText: (String) -> Unit,
    onShowMessage: (text: String, isError: Boolean) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    pdfService: DistillPdfService = koinInject(),
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val observedState by remember(material.id, pdfService) {
        pdfService.observeState(material.id)
    }.collectAsStateWithLifecycle(initialValue = null)

    var bootstrappedState by remember(material.id) { mutableStateOf<DistillPdfState?>(null) }
    var initialLoading by remember(material.id) { mutableStateOf(true) }
    var refreshNonce by remember(material.id) { mutableIntStateOf(0) }

    // Initial bootstrap calls getState() so empty scan-page tables are probed on demand without auto-starting OCR.
    LaunchedEffect(material.id, refreshNonce) {
        initialLoading = bootstrappedState == null && observedState == null
        val loaded = runCatching { pdfService.getState(material.id) }.getOrNull()
        bootstrappedState = loaded
        initialLoading = false
    }

    val pdfState = observedState ?: bootstrappedState

    var selectedPage by remember(material.id, initialPage) {
        mutableStateOf(initialPage?.takeIf { it > 0 })
    }
    var pageFilter by remember(material.id) { mutableStateOf(PdfPageFilter.ALL) }
    var compareLayout by remember(material.id) { mutableStateOf(PdfCompareLayout.SPLIT) }
    var showLowConfBoxes by remember(material.id) { mutableStateOf(true) }

    // Page proofreading state
    var pageDetail by remember(material.id) { mutableStateOf<DistillPdfPageDetail?>(null) }
    var pageDetailLoading by remember(material.id) { mutableStateOf(false) }
    var pageReloadNonce by remember(material.id) { mutableIntStateOf(0) }
    var draftText by remember(material.id) { mutableStateOf("") }
    var loadedText by remember(material.id) { mutableStateOf("") }
    var loadedBaseRevision by remember(material.id) { mutableLongStateOf(material.revision) }
    var loadedBasePageRevision by remember(material.id) { mutableStateOf<Long?>(null) }
    var pendingSaveOpId by remember(material.id) { mutableStateOf(Uuid.random().toString()) }
    var focusedLowConfLine by remember(material.id) { mutableStateOf<Int?>(null) }

    // Page original bitmap (caller owns & recycles safely after composition swaps)
    var renderedBitmap by remember(material.id) { mutableStateOf<Bitmap?>(null) }
    var renderedImageBitmap by remember(material.id) { mutableStateOf<ImageBitmap?>(null) }
    var imageLoading by remember(material.id) { mutableStateOf(false) }
    var imageFailed by remember(material.id) { mutableStateOf(false) }
    var imageReloadNonce by remember(material.id) { mutableIntStateOf(0) }
    var showFullscreenImage by remember(material.id) { mutableStateOf(false) }

    // Operation busy flags & dialogs
    var controlBusy by remember(material.id) { mutableStateOf(false) }
    var savingProofread by remember(material.id) { mutableStateOf(false) }
    var rebuildingText by remember(material.id) { mutableStateOf(false) }
    var attachingOriginal by remember(material.id) { mutableStateOf(false) }
    var showModelDownloadConfirm by remember(material.id) { mutableStateOf(false) }
    var pendingReocrCorrectedPage by remember(material.id) { mutableStateOf<Int?>(null) }
    var pendingSkipPage by remember(material.id) { mutableStateOf<Int?>(null) }
    var pendingNavigation by remember(material.id) { mutableStateOf<PendingProofreadNavigation?>(null) }
    var conflictState by remember(material.id) { mutableStateOf<PdfProofreadConflictState?>(null) }

    val hasUnsavedChanges = selectedPage != null &&
        pageDetail?.page?.pageNumber == selectedPage &&
        draftText != loadedText

    val activePageSummary = remember(pdfState?.pages, selectedPage) {
        val pageNum = selectedPage ?: return@remember null
        pdfState?.pages?.firstOrNull { it.pageNumber == pageNum }
    }

    val hasExternalUpdateWhileEditing = hasUnsavedChanges && (
        (activePageSummary != null && loadedBasePageRevision != null && activePageSummary.revision != loadedBasePageRevision) ||
            (pdfState != null && pdfState.materialRevision != loadedBaseRevision)
        )

    // Safely recycle each previous bitmap only after Compose commits the new bitmap or leaves composition.
    DisposableEffect(renderedBitmap) {
        val owned = renderedBitmap
        onDispose {
            if (owned != null && !owned.isRecycled) {
                owned.recycle()
            }
        }
    }

    // Load or refresh single-page detail when switching pages or when clean and updated externally.
    LaunchedEffect(
        material.id,
        selectedPage,
        pageReloadNonce,
        activePageSummary?.revision,
        activePageSummary?.status,
        pdfState?.materialRevision,
        pdfState?.originalAvailable,
    ) {
        val pageNum = selectedPage
        if (pageNum == null) {
            pageDetail = null
            pageDetailLoading = false
            focusedLowConfLine = null
            return@LaunchedEffect
        }
        val samePageLoaded = pageDetail?.page?.pageNumber == pageNum
        if (samePageLoaded && hasUnsavedChanges) {
            // Preserve user's unsaved manual draft; conflict check will run explicitly on save.
            return@LaunchedEffect
        }
        if (!samePageLoaded) {
            pageDetail = null
            loadedText = ""
            draftText = ""
            focusedLowConfLine = null
            pendingSaveOpId = Uuid.random().toString()
        }
        pageDetailLoading = !samePageLoaded
        val detail = runCatching { pdfService.getPage(material.id, pageNum) }.getOrNull()
        pageDetail = detail
        pageDetailLoading = false
        if (detail != null) {
            loadedText = detail.page.text
            draftText = detail.page.text
            loadedBaseRevision = detail.materialRevision
            loadedBasePageRevision = detail.page.revision
            pendingSaveOpId = Uuid.random().toString()
            if (focusedLowConfLine != null && focusedLowConfLine !in detail.page.lowConfidenceLines) {
                focusedLowConfLine = null
            }
        }
    }

    // On-demand bounded-size original page bitmap rendering when comparing original image.
    val originalAvailable = pdfState?.originalAvailable ?: material.originalAvailable
    val shouldRenderImage = selectedPage != null &&
        originalAvailable &&
        (compareLayout != PdfCompareLayout.TEXT_ONLY || showFullscreenImage)

    LaunchedEffect(material.id, selectedPage, shouldRenderImage, imageReloadNonce) {
        val pageNum = selectedPage
        if (pageNum == null || !shouldRenderImage) {
            renderedImageBitmap = null
            renderedBitmap = null
            imageLoading = false
            imageFailed = false
            return@LaunchedEffect
        }
        imageLoading = true
        imageFailed = false
        val bmp = try {
            pdfService.renderPageBitmap(
                materialId = material.id,
                pageNumber = pageNum,
                maxWidth = 1080,
                maxHeight = 1600,
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
        if (!isActive) {
            if (bmp != null && !bmp.isRecycled) bmp.recycle()
            return@LaunchedEffect
        }
        imageLoading = false
        if (bmp == null) {
            renderedImageBitmap = null
            renderedBitmap = null
            imageFailed = true
        } else {
            renderedImageBitmap = bmp.asImageBitmap()
            renderedBitmap = bmp
            imageFailed = false
        }
    }

    fun executeNavigation(target: PendingProofreadNavigation) {
        conflictState = null
        when (target) {
            PendingProofreadNavigation.BackToOverview -> {
                showFullscreenImage = false
                selectedPage = null
            }
            is PendingProofreadNavigation.GoToPage -> {
                showFullscreenImage = false
                selectedPage = target.pageNumber
            }
            PendingProofreadNavigation.DismissSheet -> {
                showFullscreenImage = false
                onDismiss()
            }
        }
    }

    fun requestNavigation(target: PendingProofreadNavigation) {
        if (hasUnsavedChanges) {
            pendingNavigation = target
        } else {
            executeNavigation(target)
        }
    }

    fun handleAttachOriginal() {
        if (attachingOriginal) return
        val expectedRevision = pdfState?.materialRevision ?: material.revision
        onPickOriginalFile { uri ->
            scope.launch {
                attachingOriginal = true
                try {
                    val result = withContext(Dispatchers.IO) {
                        val stream = context.contentResolver.openInputStream(uri)
                            ?: return@withContext null
                        stream.use { input ->
                            pdfService.attachOriginal(material.id, expectedRevision, input)
                        }
                    }
                    when (result) {
                        null -> onShowMessage(
                            context.getString(R.string.distill_pdf_attach_original_read_failed),
                            true,
                        )
                        is DistillPdfAttachOriginalResult.Updated -> {
                            bootstrappedState = result.state
                            onMaterialUpdated(result.material)
                            if (selectedPage != null) {
                                pageReloadNonce++
                                imageReloadNonce++
                            }
                            onShowMessage(
                                context.getString(R.string.distill_pdf_attach_original_success),
                                false,
                            )
                        }
                        is DistillPdfAttachOriginalResult.Conflict -> {
                            onMaterialUpdated(result.currentMaterial)
                            refreshNonce++
                            onShowMessage(
                                context.getString(R.string.distill_pdf_attach_original_conflict),
                                true,
                            )
                        }
                        is DistillPdfAttachOriginalResult.Rejected -> {
                            onShowMessage(
                                distillPdfErrorMessage(context, result.errorCode, result.message),
                                true,
                            )
                        }
                        is DistillPdfAttachOriginalResult.NotFound -> {
                            onShowMessage(
                                context.getString(R.string.distill_pdf_err_material_not_found),
                                true,
                            )
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (_: Throwable) {
                    onShowMessage(
                        context.getString(R.string.distill_pdf_attach_original_read_failed),
                        true,
                    )
                } finally {
                    attachingOriginal = false
                }
            }
        }
    }

    fun triggerStartRecognition(params: DistillPdfStartOcrParams) {
        if (controlBusy) return
        val state = pdfState
        if (state != null) {
            if (!state.originalAvailable) {
                onShowMessage(context.getString(R.string.distill_pdf_err_original_missing), true)
                return
            }
            when (state.model.state) {
                DistillPdfOcrModelStateKind.READY -> Unit
                DistillPdfOcrModelStateKind.DOWNLOADING,
                DistillPdfOcrModelStateKind.VERIFYING,
                    -> {
                    onShowMessage(context.getString(R.string.distill_pdf_err_model_downloading), false)
                    return
                }
                DistillPdfOcrModelStateKind.NOT_INSTALLED,
                DistillPdfOcrModelStateKind.ERROR,
                    -> {
                    showModelDownloadConfirm = true
                    return
                }
            }
        }
        scope.launch {
            controlBusy = true
            try {
                when (val result = pdfService.startRecognition(material.id, params)) {
                    is DistillPdfStartResult.Accepted -> {
                        bootstrappedState = result.state
                        if (!result.started) {
                            onShowMessage(
                                context.getString(R.string.distill_pdf_run_nothing_pending),
                                false,
                            )
                        }
                    }
                    is DistillPdfStartResult.Rejected -> {
                        if (result.state != null) bootstrappedState = result.state
                        if (result.errorCode == DistillPdfErrorCodes.OCR_MODEL_NOT_INSTALLED) {
                            showModelDownloadConfirm = true
                        } else {
                            onShowMessage(
                                distillPdfErrorMessage(context, result.errorCode, result.message),
                                true,
                            )
                        }
                    }
                }
            } finally {
                controlBusy = false
            }
        }
    }

    fun triggerPauseRecognition() {
        if (controlBusy) return
        val currentSeq = pdfState?.run?.seq
        scope.launch {
            controlBusy = true
            try {
                when (
                    val result = pdfService.pauseRecognition(
                        material.id,
                        DistillPdfControlParams(expectedSeq = currentSeq),
                    )
                ) {
                    is DistillPdfControlResult.Updated -> bootstrappedState = result.state
                    is DistillPdfControlResult.Conflict -> {
                        bootstrappedState = result.state
                        onShowMessage(
                            distillPdfErrorMessage(context, result.errorCode, null),
                            true,
                        )
                    }
                    is DistillPdfControlResult.NotFound -> {
                        onShowMessage(
                            context.getString(R.string.distill_pdf_err_material_not_found),
                            true,
                        )
                    }
                }
            } finally {
                controlBusy = false
            }
        }
    }

    fun triggerStopRecognition() {
        if (controlBusy) return
        val currentSeq = pdfState?.run?.seq
        scope.launch {
            controlBusy = true
            try {
                when (
                    val result = pdfService.stopRecognition(
                        material.id,
                        DistillPdfControlParams(expectedSeq = currentSeq),
                    )
                ) {
                    is DistillPdfControlResult.Updated -> bootstrappedState = result.state
                    is DistillPdfControlResult.Conflict -> {
                        bootstrappedState = result.state
                        onShowMessage(
                            distillPdfErrorMessage(context, result.errorCode, null),
                            true,
                        )
                    }
                    is DistillPdfControlResult.NotFound -> {
                        onShowMessage(
                            context.getString(R.string.distill_pdf_err_material_not_found),
                            true,
                        )
                    }
                }
            } finally {
                controlBusy = false
            }
        }
    }

    fun triggerRebuildText() {
        if (rebuildingText) return
        scope.launch {
            rebuildingText = true
            try {
                when (val result = pdfService.rebuildMaterialText(material.id)) {
                    is DistillPdfRebuildResult.Updated -> {
                        bootstrappedState = result.state
                        onMaterialUpdated(result.material)
                        onShowMessage(
                            context.getString(
                                R.string.distill_pdf_unsynced_merged_toast,
                                result.appliedPages,
                            ),
                            false,
                        )
                    }
                    is DistillPdfRebuildResult.NoChanges -> {
                        bootstrappedState = result.state
                        onMaterialUpdated(result.material)
                        onShowMessage(
                            context.getString(R.string.distill_pdf_unsynced_no_changes),
                            false,
                        )
                    }
                    is DistillPdfRebuildResult.Conflict -> {
                        bootstrappedState = result.state
                        onMaterialUpdated(result.currentMaterial)
                        onShowMessage(
                            distillPdfErrorMessage(context, result.errorCode, null),
                            true,
                        )
                    }
                    is DistillPdfRebuildResult.Rejected -> {
                        onShowMessage(
                            distillPdfErrorMessage(context, result.errorCode, result.message),
                            true,
                        )
                    }
                    is DistillPdfRebuildResult.NotFound -> {
                        onShowMessage(
                            context.getString(R.string.distill_pdf_err_material_not_found),
                            true,
                        )
                    }
                }
            } finally {
                rebuildingText = false
            }
        }
    }

    fun triggerSaveProofread(
        pageNumber: Int,
        textToSave: String,
        targetStatus: String,
        baseRevision: Long,
        basePageRevision: Long?,
        operationId: String,
        onSavedSuccess: (() -> Unit)? = null,
    ) {
        if (savingProofread) return
        scope.launch {
            savingProofread = true
            try {
                val result = pdfService.savePageProofread(
                    materialId = material.id,
                    pageNumber = pageNumber,
                    params = DistillPdfProofreadParams(
                        operationId = operationId,
                        baseRevision = baseRevision,
                        basePageRevision = basePageRevision,
                        text = textToSave,
                        status = targetStatus,
                    ),
                )
                when (result) {
                    is DistillPdfProofreadResult.Updated -> {
                        conflictState = null
                        bootstrappedState = result.state
                        loadedText = result.page.text
                        draftText = result.page.text
                        loadedBaseRevision = result.material.revision
                        loadedBasePageRevision = result.page.revision
                        pendingSaveOpId = Uuid.random().toString()
                        pageDetail = pageDetail?.copy(
                            materialRevision = result.material.revision,
                            originalAvailable = result.state.originalAvailable,
                            page = result.page,
                            lowConfidenceBoxes = emptyList(),
                            needsTextSync = false,
                            run = result.state.run,
                        )
                        focusedLowConfLine = null
                        onMaterialUpdated(result.material)
                        val toastRes = if (targetStatus == DistillMaterialPageStatus.SKIPPED) {
                            R.string.distill_pdf_skipped_toast
                        } else {
                            R.string.distill_pdf_saved_toast
                        }
                        onShowMessage(context.getString(toastRes, pageNumber), false)
                        onSavedSuccess?.invoke()
                    }
                    is DistillPdfProofreadResult.Conflict -> {
                        bootstrappedState = result.state
                        pendingNavigation = null
                        conflictState = PdfProofreadConflictState(
                            pageNumber = pageNumber,
                            errorCode = result.errorCode,
                            currentMaterial = result.currentMaterial,
                            currentPage = result.currentPage,
                            draftText = textToSave,
                            targetStatus = targetStatus,
                        )
                    }
                    is DistillPdfProofreadResult.Rejected -> {
                        onShowMessage(
                            distillPdfErrorMessage(context, result.errorCode, result.message),
                            true,
                        )
                    }
                    is DistillPdfProofreadResult.NotFound -> {
                        onShowMessage(
                            context.getString(R.string.distill_pdf_err_material_not_found),
                            true,
                        )
                    }
                }
            } finally {
                savingProofread = false
            }
        }
    }

    val hasInSheetPrompt = conflictState != null ||
        showModelDownloadConfirm ||
        pendingNavigation != null ||
        pendingReocrCorrectedPage != null ||
        pendingSkipPage != null

    ModalBottomSheet(
        onDismissRequest = {
            when {
                conflictState != null -> {
                    conflictState = null
                    scope.launch { runCatching { sheetState.expand() } }
                }
                showModelDownloadConfirm -> {
                    showModelDownloadConfirm = false
                    scope.launch { runCatching { sheetState.expand() } }
                }
                pendingNavigation != null -> {
                    pendingNavigation = null
                    scope.launch { runCatching { sheetState.expand() } }
                }
                pendingReocrCorrectedPage != null -> {
                    pendingReocrCorrectedPage = null
                    scope.launch { runCatching { sheetState.expand() } }
                }
                pendingSkipPage != null -> {
                    pendingSkipPage = null
                    scope.launch { runCatching { sheetState.expand() } }
                }
                selectedPage != null -> {
                    requestNavigation(PendingProofreadNavigation.BackToOverview)
                    scope.launch { runCatching { sheetState.expand() } }
                }
                else -> requestNavigation(PendingProofreadNavigation.DismissSheet)
            }
        },
        modifier = modifier,
        sheetState = sheetState,
        sheetGesturesEnabled = selectedPage == null && !hasInSheetPrompt,
    ) {
        BackHandler(enabled = selectedPage != null || hasInSheetPrompt) {
            when {
                conflictState != null -> conflictState = null
                showModelDownloadConfirm -> showModelDownloadConfirm = false
                pendingNavigation != null -> pendingNavigation = null
                pendingReocrCorrectedPage != null -> pendingReocrCorrectedPage = null
                pendingSkipPage != null -> pendingSkipPage = null
                selectedPage != null -> requestNavigation(PendingProofreadNavigation.BackToOverview)
            }
        }

        CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .fillMaxHeight(0.94f)
                    .navigationBarsPadding()
                    .imePadding()
                    .testTag("distill_pdf_proofread_sheet"),
            ) {
                val activeConflict = conflictState
                val activeNavTarget = pendingNavigation
                val activePage = selectedPage
                val activeReocrPage = pendingReocrCorrectedPage
                val activeSkipPage = pendingSkipPage

                if (activeConflict != null) {
                    PdfProofreadConflictPanel(
                        conflict = activeConflict,
                        saving = savingProofread,
                        onCopyLatest = {
                            val latest = activeConflict.currentPage?.text.orEmpty()
                            if (latest.isNotEmpty()) {
                                onCopyText(latest)
                                onShowMessage(context.getString(R.string.distill_pdf_copied_toast), false)
                            }
                        },
                        onUseLatest = {
                            val latestText = activeConflict.currentPage?.text.orEmpty()
                            loadedText = latestText
                            draftText = latestText
                            loadedBaseRevision = activeConflict.currentMaterial.revision
                            loadedBasePageRevision = activeConflict.currentPage?.revision
                            pendingSaveOpId = Uuid.random().toString()
                            if (activeConflict.currentPage != null) {
                                pageDetail = pageDetail?.copy(
                                    materialRevision = activeConflict.currentMaterial.revision,
                                    page = activeConflict.currentPage,
                                )
                            }
                            conflictState = null
                            onMaterialUpdated(activeConflict.currentMaterial)
                        },
                        onKeepMineAndSave = {
                            triggerSaveProofread(
                                pageNumber = activeConflict.pageNumber,
                                textToSave = activeConflict.draftText,
                                targetStatus = activeConflict.targetStatus,
                                baseRevision = activeConflict.currentMaterial.revision,
                                basePageRevision = activeConflict.currentPage?.revision,
                                operationId = Uuid.random().toString(),
                            )
                        },
                        onDismiss = { conflictState = null },
                    )
                } else if (showModelDownloadConfirm) {
                    val downloadBytes = pdfState?.model?.expectedDownloadBytes
                        ?: pdfService.getModelStatus().expectedDownloadBytes
                    val sizeLabel = formatPdfMegabytes(downloadBytes)
                    PdfInSheetConfirmPanel(
                        title = stringResource(R.string.distill_pdf_model_confirm_title),
                        body = stringResource(R.string.distill_pdf_model_confirm_body, sizeLabel),
                        confirmLabel = stringResource(R.string.distill_pdf_model_confirm_action, sizeLabel),
                        confirmTag = "distill_pdf_confirm_model_download",
                        confirmEnabled = true,
                        onConfirm = {
                            showModelDownloadConfirm = false
                            pdfService.startModelDownload()
                        },
                        onDismiss = { showModelDownloadConfirm = false },
                    )
                } else if (activeNavTarget != null && activePage != null) {
                    PdfUnsavedNavigationPanel(
                        pageNumber = activePage,
                        saving = savingProofread,
                        onSaveAndLeave = {
                            pendingNavigation = null
                            triggerSaveProofread(
                                pageNumber = activePage,
                                textToSave = draftText,
                                targetStatus = DistillMaterialPageStatus.CORRECTED,
                                baseRevision = loadedBaseRevision,
                                basePageRevision = loadedBasePageRevision,
                                operationId = pendingSaveOpId,
                                onSavedSuccess = { executeNavigation(activeNavTarget) },
                            )
                        },
                        onDiscardAndLeave = {
                            pendingNavigation = null
                            draftText = loadedText
                            executeNavigation(activeNavTarget)
                        },
                        onStay = { pendingNavigation = null },
                    )
                } else if (activeReocrPage != null) {
                    PdfInSheetConfirmPanel(
                        title = stringResource(R.string.distill_pdf_reocr_corrected_title),
                        body = stringResource(R.string.distill_pdf_reocr_corrected_body, activeReocrPage),
                        confirmLabel = stringResource(R.string.distill_pdf_reocr_corrected_confirm),
                        confirmTag = "distill_pdf_confirm_reocr_corrected",
                        confirmEnabled = true,
                        onConfirm = {
                            pendingReocrCorrectedPage = null
                            triggerStartRecognition(
                                DistillPdfStartOcrParams(
                                    pageNumbers = listOf(activeReocrPage),
                                    includeRecognized = true,
                                    includeCorrected = true,
                                ),
                            )
                        },
                        onDismiss = { pendingReocrCorrectedPage = null },
                    )
                } else if (activeSkipPage != null) {
                    PdfInSheetConfirmPanel(
                        title = stringResource(R.string.distill_pdf_skip_confirm_title, activeSkipPage),
                        body = stringResource(R.string.distill_pdf_skip_confirm_body),
                        confirmLabel = stringResource(R.string.distill_pdf_skip_confirm_action),
                        confirmTag = "distill_pdf_confirm_skip_page",
                        confirmEnabled = !savingProofread,
                        onConfirm = {
                            pendingSkipPage = null
                            triggerSaveProofread(
                                pageNumber = activeSkipPage,
                                textToSave = "",
                                targetStatus = DistillMaterialPageStatus.SKIPPED,
                                baseRevision = loadedBaseRevision,
                                basePageRevision = loadedBasePageRevision,
                                operationId = Uuid.random().toString(),
                            )
                        },
                        onDismiss = { pendingSkipPage = null },
                    )
                } else if (activePage != null) {
                    val trackedPages = pdfState?.pages.orEmpty()
                    val currentPos = trackedPages.indexOfFirst { it.pageNumber == activePage }
                    val prevPageNumber = trackedPages.getOrNull(currentPos - 1)?.pageNumber
                    val nextPageNumber = trackedPages.getOrNull(currentPos + 1)?.pageNumber

                    PdfPageProofreadView(
                        pageNumber = activePage,
                        totalPdfPages = pdfState?.totalPdfPages,
                        pdfState = pdfState,
                        materialRangesNeedReview = material.rangesNeedReview,
                        detail = pageDetail,
                        detailLoading = pageDetailLoading,
                        draftText = draftText,
                        onDraftTextChange = { updated ->
                            draftText = updated
                            pendingSaveOpId = Uuid.random().toString()
                        },
                        hasUnsavedChanges = hasUnsavedChanges,
                        hasExternalUpdateWhileEditing = hasExternalUpdateWhileEditing,
                        compareLayout = compareLayout,
                        onCompareLayoutChange = { compareLayout = it },
                        showLowConfBoxes = showLowConfBoxes,
                        onToggleLowConfBoxes = { showLowConfBoxes = !showLowConfBoxes },
                        focusedLowConfLine = focusedLowConfLine,
                        onFocusLowConfLine = { lineIdx ->
                            focusedLowConfLine = if (focusedLowConfLine == lineIdx) null else lineIdx
                        },
                        imageBitmap = renderedImageBitmap,
                        imageLoading = imageLoading,
                        imageFailed = imageFailed,
                        onRetryImage = { imageReloadNonce++ },
                        onOpenFullscreenImage = { showFullscreenImage = true },
                        prevPageNumber = prevPageNumber,
                        nextPageNumber = nextPageNumber,
                        saving = savingProofread,
                        controlBusy = controlBusy,
                        attachingOriginal = attachingOriginal,
                        onBack = { requestNavigation(PendingProofreadNavigation.BackToOverview) },
                        onNavigatePage = { targetPage ->
                            requestNavigation(PendingProofreadNavigation.GoToPage(targetPage))
                        },
                        onCopyText = {
                            if (draftText.isNotEmpty()) {
                                onCopyText(draftText)
                                onShowMessage(context.getString(R.string.distill_pdf_copied_toast), false)
                            }
                        },
                        onCloseSheet = { requestNavigation(PendingProofreadNavigation.DismissSheet) },
                        onSaveProofread = {
                            triggerSaveProofread(
                                pageNumber = activePage,
                                textToSave = draftText,
                                targetStatus = DistillMaterialPageStatus.CORRECTED,
                                baseRevision = loadedBaseRevision,
                                basePageRevision = loadedBasePageRevision,
                                operationId = pendingSaveOpId,
                            )
                        },
                        onRequestSkipPage = {
                            if (draftText.isNotBlank()) {
                                pendingSkipPage = activePage
                            } else {
                                triggerSaveProofread(
                                    pageNumber = activePage,
                                    textToSave = "",
                                    targetStatus = DistillMaterialPageStatus.SKIPPED,
                                    baseRevision = loadedBaseRevision,
                                    basePageRevision = loadedBasePageRevision,
                                    operationId = Uuid.random().toString(),
                                )
                            }
                        },
                        onRequestOcrPage = { isCorrected ->
                            if (isCorrected) {
                                pendingReocrCorrectedPage = activePage
                            } else {
                                triggerStartRecognition(
                                    DistillPdfStartOcrParams(
                                        pageNumbers = listOf(activePage),
                                        includeRecognized = true,
                                    ),
                                )
                            }
                        },
                        onAttachOriginal = ::handleAttachOriginal,
                    )
                } else {
                    PdfOverviewView(
                        material = material,
                        pdfState = pdfState,
                        loading = initialLoading,
                        filter = pageFilter,
                        onFilterChange = { pageFilter = it },
                        controlBusy = controlBusy,
                        rebuildingText = rebuildingText,
                        attachingOriginal = attachingOriginal,
                        onRefresh = { refreshNonce++ },
                        onClose = { requestNavigation(PendingProofreadNavigation.DismissSheet) },
                        onDownloadModel = { pdfService.startModelDownload() },
                        onCancelDownload = { pdfService.cancelModelDownload() },
                        onStartOrResumeOcr = {
                            triggerStartRecognition(DistillPdfStartOcrParams())
                        },
                        onRetryFailedOcr = {
                            triggerStartRecognition(DistillPdfStartOcrParams(retryFailedOnly = true))
                        },
                        onPauseOcr = ::triggerPauseRecognition,
                        onStopOcr = ::triggerStopRecognition,
                        onRebuildText = ::triggerRebuildText,
                        onAttachOriginal = ::handleAttachOriginal,
                        onOpenPage = { pageNumber ->
                            selectedPage = pageNumber
                        },
                    )
                }
            }
        }
    }

    // Fullscreen zoomable original image dialog
    if (showFullscreenImage && selectedPage != null && originalAvailable) {
        PdfFullscreenImageDialog(
            pageNumber = selectedPage!!,
            imageBitmap = renderedImageBitmap,
            imageLoading = imageLoading,
            imageFailed = imageFailed,
            lowConfidenceBoxes = pageDetail?.lowConfidenceBoxes.orEmpty(),
            showBoxes = showLowConfBoxes,
            onToggleBoxes = { showLowConfBoxes = !showLowConfBoxes },
            focusedLineIndex = focusedLowConfLine,
            focusedLineText = focusedLowConfLine?.let { lineAt(draftText, it) },
            onRetryImage = { imageReloadNonce++ },
            onDismiss = { showFullscreenImage = false },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.PdfOverviewView(
    material: DistillMaterial,
    pdfState: DistillPdfState?,
    loading: Boolean,
    filter: PdfPageFilter,
    onFilterChange: (PdfPageFilter) -> Unit,
    controlBusy: Boolean,
    rebuildingText: Boolean,
    attachingOriginal: Boolean,
    onRefresh: () -> Unit,
    onClose: () -> Unit,
    onDownloadModel: () -> Unit,
    onCancelDownload: () -> Unit,
    onStartOrResumeOcr: () -> Unit,
    onRetryFailedOcr: () -> Unit,
    onPauseOcr: () -> Unit,
    onStopOcr: () -> Unit,
    onRebuildText: () -> Unit,
    onAttachOriginal: () -> Unit,
    onOpenPage: (Int) -> Unit,
) {
    // Top bar
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.sm, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.distill_pdf_title),
                style = MaterialTheme.typography.compactSheetTitle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = material.title.ifBlank { material.fileName },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(
            onClick = onRefresh,
            modifier = Modifier.size(36.dp),
        ) {
            Icon(
                imageVector = HugeIcons.Refresh03,
                contentDescription = stringResource(R.string.distill_pdf_refresh),
                modifier = Modifier.size(18.dp),
            )
        }
        IconButton(
            onClick = onClose,
            modifier = Modifier.size(36.dp),
        ) {
            Icon(
                imageVector = HugeIcons.Cancel01,
                contentDescription = stringResource(R.string.distill_pdf_close),
                modifier = Modifier.size(18.dp),
            )
        }
    }

    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

    if (loading && pdfState == null) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(AppSpacing.md),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.5.dp)
                Text(
                    text = stringResource(R.string.distill_pdf_loading),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        return
    }

    if (pdfState == null) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(AppSpacing.md),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = stringResource(R.string.distill_pdf_not_available),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }

    val allPages = pdfState.pages
    val lowConfCount = remember(allPages) { allPages.count { it.lowConfidenceCount > 0 } }
    val pendingOrFailedCount = remember(allPages) {
        allPages.count {
            it.status == DistillMaterialPageStatus.PENDING ||
                it.status == DistillMaterialPageStatus.RECOGNIZING ||
                it.status == DistillMaterialPageStatus.FAILED
        }
    }
    val correctedCount = remember(allPages) {
        allPages.count { it.status == DistillMaterialPageStatus.CORRECTED }
    }
    val filteredPages = remember(allPages, filter) {
        when (filter) {
            PdfPageFilter.ALL -> allPages
            PdfPageFilter.LOW_CONFIDENCE -> allPages.filter { it.lowConfidenceCount > 0 }
            PdfPageFilter.PENDING_OR_FAILED -> allPages.filter {
                it.status == DistillMaterialPageStatus.PENDING ||
                    it.status == DistillMaterialPageStatus.RECOGNIZING ||
                    it.status == DistillMaterialPageStatus.FAILED
            }
            PdfPageFilter.CORRECTED -> allPages.filter { it.status == DistillMaterialPageStatus.CORRECTED }
        }
    }
    val firstIssuePage = remember(allPages) {
        allPages.firstOrNull { it.lowConfidenceCount > 0 }
            ?: allPages.firstOrNull { it.status == DistillMaterialPageStatus.FAILED }
            ?: allPages.firstOrNull { it.status == DistillMaterialPageStatus.PENDING }
            ?: allPages.firstOrNull()
    }

    LazyColumn(
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .testTag("distill_pdf_overview_list"),
        contentPadding = PaddingValues(AppSpacing.sm),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (!pdfState.originalAvailable) {
            item(key = "missing_original_banner") {
                PdfMissingOriginalBanner(
                    attaching = attachingOriginal,
                    onAttachOriginal = onAttachOriginal,
                )
            }
        }

        if (pdfState.rangesNeedReview || material.rangesNeedReview) {
            item(key = "ranges_review_banner") {
                PdfRangesNeedReviewBanner()
            }
        }

        if (pdfState.unsyncedPageCount > 0 && !pdfState.run.status.isActive) {
            item(key = "unsynced_banner") {
                PdfUnsyncedPagesBanner(
                    unsyncedCount = pdfState.unsyncedPageCount,
                    rebuilding = rebuildingText,
                    onRebuild = onRebuildText,
                )
            }
        }

        item(key = "model_card") {
            PdfOcrModelCard(
                model = pdfState.model,
                onDownload = onDownloadModel,
                onCancelDownload = onCancelDownload,
            )
        }

        item(key = "summary_run_card") {
            PdfSummaryAndRunCard(
                state = pdfState,
                controlBusy = controlBusy,
                firstIssuePageNumber = firstIssuePage?.pageNumber,
                onStartOrResume = onStartOrResumeOcr,
                onRetryFailed = onRetryFailedOcr,
                onPause = onPauseOcr,
                onStop = onStopOcr,
                onOpenFirstIssue = { pageNum -> onOpenPage(pageNum) },
            )
        }

        if (allPages.isEmpty()) {
            item(key = "empty_scan_pages") {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                    ),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(AppSpacing.sm),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.distill_pdf_no_scan_pages_title),
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            text = stringResource(R.string.distill_pdf_no_scan_pages_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            item(key = "page_filters") {
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_pdf_filter_all, allPages.size),
                        selected = filter == PdfPageFilter.ALL,
                        onClick = { onFilterChange(PdfPageFilter.ALL) },
                    )
                    CliChoiceChip(
                        label = stringResource(R.string.distill_pdf_filter_low_conf, lowConfCount),
                        selected = filter == PdfPageFilter.LOW_CONFIDENCE,
                        onClick = { onFilterChange(PdfPageFilter.LOW_CONFIDENCE) },
                    )
                    CliChoiceChip(
                        label = stringResource(R.string.distill_pdf_filter_pending, pendingOrFailedCount),
                        selected = filter == PdfPageFilter.PENDING_OR_FAILED,
                        onClick = { onFilterChange(PdfPageFilter.PENDING_OR_FAILED) },
                    )
                    CliChoiceChip(
                        label = stringResource(R.string.distill_pdf_filter_corrected, correctedCount),
                        selected = filter == PdfPageFilter.CORRECTED,
                        onClick = { onFilterChange(PdfPageFilter.CORRECTED) },
                    )
                }
            }

            if (filteredPages.isEmpty()) {
                item(key = "filter_empty") {
                    Text(
                        text = stringResource(R.string.distill_pdf_filter_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 12.dp, horizontal = 4.dp),
                    )
                }
            } else {
                items(
                    items = filteredPages,
                    key = { it.pageNumber },
                ) { page ->
                    PdfPageSummaryRow(
                        page = page,
                        onClick = { onOpenPage(page.pageNumber) },
                    )
                }
            }
        }
    }
}

@Composable
private fun PdfMissingOriginalBanner(
    attaching: Boolean,
    onAttachOriginal: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("distill_pdf_missing_original_banner"),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.5f),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(8.dp),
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
                    text = stringResource(R.string.distill_pdf_original_missing_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
            }
            Text(
                text = stringResource(R.string.distill_pdf_original_missing_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
            )
            OutlinedButton(
                onClick = onAttachOriginal,
                enabled = !attaching,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.testTag("distill_pdf_attach_original_btn"),
            ) {
                if (attaching) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(14.dp),
                        strokeWidth = 2.dp,
                    )
                } else {
                    Icon(HugeIcons.FileImport, null, modifier = Modifier.size(15.dp))
                }
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(
                        if (attaching) R.string.distill_pdf_attaching_original
                        else R.string.distill_pdf_attach_original,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun PdfRangesNeedReviewBanner(
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("distill_pdf_ranges_review_banner"),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AppSpacing.sm),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = HugeIcons.InformationCircle,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary,
                modifier = Modifier
                    .padding(top = 2.dp)
                    .size(16.dp),
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_pdf_ranges_need_review_title),
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                )
                Text(
                    text = stringResource(R.string.distill_pdf_ranges_need_review_desc),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                )
            }
        }
    }
}

@Composable
private fun PdfUnsyncedPagesBanner(
    unsyncedCount: Int,
    rebuilding: Boolean,
    onRebuild: () -> Unit,
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("distill_pdf_unsynced_banner"),
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.6f),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_pdf_unsynced_title, unsyncedCount),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            Text(
                text = stringResource(R.string.distill_pdf_unsynced_desc),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
            )
            FilledTonalButton(
                onClick = onRebuild,
                enabled = !rebuilding,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                modifier = Modifier.testTag("distill_pdf_rebuild_btn"),
            ) {
                if (rebuilding) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(6.dp))
                }
                Text(
                    text = stringResource(
                        if (rebuilding) R.string.distill_pdf_unsynced_merging
                        else R.string.distill_pdf_unsynced_action,
                    ),
                )
            }
        }
    }
}

@Composable
private fun PdfOcrModelCard(
    model: DistillPdfOcrModelStatus,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
) {
    val expectedSizeText = remember(model.expectedDownloadBytes) {
        formatPdfMegabytes(model.expectedDownloadBytes)
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("distill_pdf_model_card"),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (model.isReady) {
                    Icon(
                        imageVector = HugeIcons.CheckmarkCircle02,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                }
                Text(
                    text = stringResource(R.string.distill_pdf_model_title),
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.weight(1f),
                )
                if (model.isReady) {
                    Text(
                        text = formatPdfMegabytes(model.installedBytes ?: model.expectedDownloadBytes),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Text(
                text = stringResource(R.string.distill_pdf_model_local_note),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            val statusText = when (model.state) {
                DistillPdfOcrModelStateKind.NOT_INSTALLED -> stringResource(
                    R.string.distill_pdf_model_not_installed,
                    expectedSizeText,
                )
                DistillPdfOcrModelStateKind.DOWNLOADING -> stringResource(
                    R.string.distill_pdf_model_downloading,
                    model.currentFileIndex.coerceAtLeast(1),
                    model.totalFiles.coerceAtLeast(1),
                    formatPdfMegabytes(model.downloadedBytes),
                    formatPdfMegabytes(model.totalBytes.coerceAtLeast(model.expectedDownloadBytes)),
                    (model.progress * 100f).roundToInt().coerceIn(0, 100),
                )
                DistillPdfOcrModelStateKind.VERIFYING -> stringResource(R.string.distill_pdf_model_verifying)
                DistillPdfOcrModelStateKind.READY -> stringResource(
                    R.string.distill_pdf_model_ready,
                    formatPdfMegabytes(model.installedBytes ?: model.expectedDownloadBytes),
                )
                DistillPdfOcrModelStateKind.ERROR -> when (model.errorReason) {
                    "network" -> stringResource(R.string.distill_pdf_model_error_network)
                    "checksum_mismatch" -> stringResource(R.string.distill_pdf_model_error_checksum)
                    "storage" -> stringResource(R.string.distill_pdf_model_error_storage)
                    "cancelled" -> stringResource(R.string.distill_pdf_model_error_cancelled, expectedSizeText)
                    else -> stringResource(R.string.distill_pdf_model_error_network)
                }
            }

            val isHardError = model.state == DistillPdfOcrModelStateKind.ERROR &&
                model.errorReason != "cancelled"

            Text(
                text = statusText,
                style = MaterialTheme.typography.bodySmall,
                color = if (isHardError) {
                    MaterialTheme.colorScheme.error
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                },
            )

            when (model.state) {
                DistillPdfOcrModelStateKind.DOWNLOADING -> {
                    LinearProgressIndicator(
                        progress = { model.progress.coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedButton(
                        onClick = onCancelDownload,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_pdf_model_cancel_btn"),
                    ) {
                        Icon(HugeIcons.Cancel01, null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.distill_pdf_model_cancel_btn))
                    }
                }
                DistillPdfOcrModelStateKind.VERIFYING -> {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                DistillPdfOcrModelStateKind.NOT_INSTALLED,
                DistillPdfOcrModelStateKind.ERROR,
                    -> {
                    val btnRes = if (model.state == DistillPdfOcrModelStateKind.ERROR && model.errorReason != "cancelled") {
                        R.string.distill_pdf_model_retry_btn
                    } else {
                        R.string.distill_pdf_model_download_btn
                    }
                    Button(
                        onClick = onDownload,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_pdf_model_download_btn"),
                    ) {
                        Icon(HugeIcons.Download01, null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(btnRes, expectedSizeText))
                    }
                }
                DistillPdfOcrModelStateKind.READY -> Unit
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PdfSummaryAndRunCard(
    state: DistillPdfState,
    controlBusy: Boolean,
    firstIssuePageNumber: Int?,
    onStartOrResume: () -> Unit,
    onRetryFailed: () -> Unit,
    onPause: () -> Unit,
    onStop: () -> Unit,
    onOpenFirstIssue: (Int) -> Unit,
) {
    val run = state.run
    val isActive = run.status.isActive
    val hasWorkRemaining = state.canResume || state.pendingCount > 0 || state.failedCount > 0
    val hasPriorProgress = state.recognizedCount > 0 ||
        state.correctedCount > 0 ||
        state.skippedCount > 0 ||
        run.status == DistillPdfRunStatus.PAUSED ||
        run.status == DistillPdfRunStatus.STOPPED

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("distill_pdf_run_card"),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(AppSpacing.sm),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Counts overview
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_pdf_summary_scan_pages, state.scanPageCount),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                state.totalPdfPages?.let { total ->
                    Text(
                        text = stringResource(R.string.distill_pdf_summary_total_pages, total),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }

            Text(
                text = stringResource(
                    R.string.distill_pdf_summary_counts,
                    state.recognizedCount,
                    state.correctedCount,
                    state.pendingCount,
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (state.failedCount > 0 || state.skippedCount > 0) {
                Text(
                    text = stringResource(
                        R.string.distill_pdf_summary_failed_skipped,
                        state.failedCount,
                        state.skippedCount,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = if (state.failedCount > 0) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                )
            }

            if (state.lowConfidencePageCount > 0) {
                Text(
                    text = stringResource(
                        R.string.distill_pdf_summary_low_conf_pages,
                        state.lowConfidencePageCount,
                    ),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }

            if (state.missingPages.isNotEmpty()) {
                val formattedPages = remember(state.missingPages) {
                    formatPageNumberList(state.missingPages)
                }
                Text(
                    text = stringResource(R.string.distill_pdf_missing_pages_hint, formattedPages),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Live run status & progress bar
            val runStatusLine = runStatusDescription(run)
            if (runStatusLine != null) {
                Text(
                    text = runStatusLine,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (run.status == DistillPdfRunStatus.FAILED) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.primary
                    },
                )
            }

            if (run.status == DistillPdfRunStatus.FAILED && run.errorCode != null) {
                val context = LocalContext.current
                Text(
                    text = distillPdfErrorMessage(context, run.errorCode, null),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }

            if (isActive) {
                val done = run.completedInRun + run.failedInRun + run.skippedInRun
                if (run.totalInRun > 0 && run.status == DistillPdfRunStatus.RUNNING) {
                    LinearProgressIndicator(
                        progress = { (done.toFloat() / run.totalInRun.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Text(
                    text = stringResource(R.string.distill_pdf_run_bg_note),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            // Action buttons (FlowRow wraps cleanly on narrow phones)
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isActive) {
                    OutlinedButton(
                        onClick = onPause,
                        enabled = !controlBusy && run.status == DistillPdfRunStatus.RUNNING,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_pdf_pause_btn"),
                    ) {
                        Icon(HugeIcons.Pause, null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.distill_pdf_run_pause))
                    }
                    OutlinedButton(
                        onClick = onStop,
                        enabled = !controlBusy && run.status != DistillPdfRunStatus.STOPPING,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_pdf_stop_btn"),
                    ) {
                        Icon(HugeIcons.Stop, null, modifier = Modifier.size(15.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.distill_pdf_run_stop))
                    }
                } else {
                    if (hasWorkRemaining) {
                        Button(
                            onClick = onStartOrResume,
                            enabled = !controlBusy && state.originalAvailable,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("distill_pdf_start_btn"),
                        ) {
                            Icon(HugeIcons.Play, null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = stringResource(
                                    if (hasPriorProgress) R.string.distill_pdf_run_resume
                                    else R.string.distill_pdf_run_start,
                                ),
                            )
                        }
                    }
                    if (state.failedCount > 0) {
                        OutlinedButton(
                            onClick = onRetryFailed,
                            enabled = !controlBusy && state.originalAvailable,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("distill_pdf_retry_failed_btn"),
                        ) {
                            Icon(HugeIcons.Refresh01, null, modifier = Modifier.size(15.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.distill_pdf_run_retry_failed, state.failedCount))
                        }
                    }
                }

                if (firstIssuePageNumber != null) {
                    FilledTonalButton(
                        onClick = { onOpenFirstIssue(firstIssuePageNumber) },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                        modifier = Modifier.testTag("distill_pdf_jump_review_btn"),
                    ) {
                        Text(stringResource(R.string.distill_pdf_run_jump_review))
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PdfPageSummaryRow(
    page: DistillPdfPageSummary,
    onClick: () -> Unit,
) {
    val statusColors = pageStatusPillColors(page.status)
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("distill_pdf_page_row_${page.pageNumber}"),
        onClick = onClick,
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.sm, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_pdf_page_title, page.pageNumber),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (page.charLength > 0) {
                    Text(
                        text = stringResource(R.string.distill_pdf_chars_count, page.charLength),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Icon(
                    imageVector = HugeIcons.ArrowRight01,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(15.dp),
                )
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                PdfPill(
                    text = stringResource(pageStatusLabelRes(page.status)),
                    containerColor = statusColors.first,
                    contentColor = statusColors.second,
                )
                if (page.lowConfidenceCount > 0) {
                    PdfPill(
                        text = stringResource(R.string.distill_pdf_low_conf_badge, page.lowConfidenceCount),
                        containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                    )
                }
                if (page.needsTextSync) {
                    PdfPill(
                        text = stringResource(R.string.distill_pdf_unsynced_badge),
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
            }

            if (page.status == DistillMaterialPageStatus.FAILED) {
                Text(
                    text = stringResource(R.string.distill_pdf_err_generic),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            } else {
                Text(
                    text = page.preview.ifBlank { stringResource(R.string.distill_pdf_empty_preview) },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (page.preview.isBlank()) {
                        MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.PdfPageProofreadView(
    pageNumber: Int,
    totalPdfPages: Int?,
    pdfState: DistillPdfState?,
    materialRangesNeedReview: Boolean,
    detail: DistillPdfPageDetail?,
    detailLoading: Boolean,
    draftText: String,
    onDraftTextChange: (String) -> Unit,
    hasUnsavedChanges: Boolean,
    hasExternalUpdateWhileEditing: Boolean,
    compareLayout: PdfCompareLayout,
    onCompareLayoutChange: (PdfCompareLayout) -> Unit,
    showLowConfBoxes: Boolean,
    onToggleLowConfBoxes: () -> Unit,
    focusedLowConfLine: Int?,
    onFocusLowConfLine: (Int) -> Unit,
    imageBitmap: ImageBitmap?,
    imageLoading: Boolean,
    imageFailed: Boolean,
    onRetryImage: () -> Unit,
    onOpenFullscreenImage: () -> Unit,
    prevPageNumber: Int?,
    nextPageNumber: Int?,
    saving: Boolean,
    controlBusy: Boolean,
    attachingOriginal: Boolean,
    onBack: () -> Unit,
    onNavigatePage: (Int) -> Unit,
    onCopyText: () -> Unit,
    onCloseSheet: () -> Unit,
    onSaveProofread: () -> Unit,
    onRequestSkipPage: () -> Unit,
    onRequestOcrPage: (isCorrected: Boolean) -> Unit,
    onAttachOriginal: () -> Unit,
) {
    val imeVisible = WindowInsets.isImeVisible
    val keyboardController = LocalSoftwareKeyboardController.current
    var imeOverflowExpanded by remember(pageNumber) { mutableStateOf(false) }
    val originalAvailable = detail?.originalAvailable ?: pdfState?.originalAvailable ?: false
    val runActive = (detail?.run?.status ?: pdfState?.run?.status)?.isActive == true
    val page = detail?.page
    val lowConfLines = page?.lowConfidenceLines.orEmpty()
    val lowConfBoxes = detail?.lowConfidenceBoxes.orEmpty()
    val confidenceByLine = remember(lowConfBoxes) {
        lowConfBoxes.associate { it.lineIndex to it.confidence }
    }

    // Header bar
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.xs, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        IconButton(
            onClick = onBack,
            modifier = Modifier.size(36.dp),
        ) {
            Icon(
                imageVector = HugeIcons.ArrowLeft01,
                contentDescription = stringResource(R.string.distill_pdf_back),
                modifier = Modifier.size(18.dp),
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = if (totalPdfPages != null && totalPdfPages > 0) {
                    stringResource(R.string.distill_pdf_page_title_of, pageNumber, totalPdfPages)
                } else {
                    stringResource(R.string.distill_pdf_page_title, pageNumber)
                },
                style = MaterialTheme.typography.compactSheetTitle,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        IconButton(
            onClick = { prevPageNumber?.let(onNavigatePage) },
            enabled = prevPageNumber != null,
            modifier = Modifier.size(36.dp),
        ) {
            Icon(
                imageVector = HugeIcons.ArrowLeft01,
                contentDescription = stringResource(R.string.distill_pdf_prev_page),
                modifier = Modifier.size(16.dp),
            )
        }
        IconButton(
            onClick = { nextPageNumber?.let(onNavigatePage) },
            enabled = nextPageNumber != null,
            modifier = Modifier.size(36.dp),
        ) {
            Icon(
                imageVector = HugeIcons.ArrowRight01,
                contentDescription = stringResource(R.string.distill_pdf_next_page),
                modifier = Modifier.size(16.dp),
            )
        }
        IconButton(
            onClick = onCopyText,
            enabled = draftText.isNotEmpty(),
            modifier = Modifier.size(36.dp),
        ) {
            Icon(
                imageVector = HugeIcons.Copy01,
                contentDescription = stringResource(R.string.distill_pdf_copy_text),
                modifier = Modifier.size(16.dp),
            )
        }
        IconButton(
            onClick = onCloseSheet,
            modifier = Modifier.size(36.dp),
        ) {
            Icon(
                imageVector = HugeIcons.Cancel01,
                contentDescription = stringResource(R.string.distill_pdf_close),
                modifier = Modifier.size(18.dp),
            )
        }
    }

    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

    if (detailLoading && page == null) {
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth(),
            contentAlignment = Alignment.Center,
        ) {
            CircularProgressIndicator(modifier = Modifier.size(28.dp), strokeWidth = 2.5.dp)
        }
        return
    }

    if (page == null) {
        // Requested page is not tracked in distill_material_page (e.g. text-layer page or out of range)
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(AppSpacing.md),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                text = stringResource(R.string.distill_pdf_page_not_tracked, pageNumber),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (!originalAvailable) {
                PdfMissingOriginalBanner(
                    attaching = attachingOriginal,
                    onAttachOriginal = onAttachOriginal,
                )
            } else if (totalPdfPages == null || pageNumber in 1..totalPdfPages) {
                Button(
                    onClick = { onRequestOcrPage(false) },
                    enabled = !controlBusy && !runActive,
                ) {
                    Icon(HugeIcons.Play, null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.distill_pdf_force_ocr_page, pageNumber))
                }
            }
            OutlinedButton(onClick = onBack) {
                Text(stringResource(R.string.distill_pdf_back))
            }
        }
        return
    }

    // Status + compare layout mode bar (collapses to compact single row while soft keyboard is open)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.sm, vertical = if (imeVisible) 3.dp else 6.dp),
        verticalArrangement = Arrangement.spacedBy(if (imeVisible) 4.dp else 6.dp),
    ) {
        if (imeVisible) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val colors = pageStatusPillColors(page.status)
                PdfPill(
                    text = stringResource(pageStatusLabelRes(page.status)),
                    containerColor = colors.first,
                    contentColor = colors.second,
                )
                if (originalAvailable) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_pdf_view_split),
                        selected = compareLayout == PdfCompareLayout.SPLIT,
                        onClick = { onCompareLayoutChange(PdfCompareLayout.SPLIT) },
                    )
                    CliChoiceChip(
                        label = stringResource(R.string.distill_pdf_view_image),
                        selected = compareLayout == PdfCompareLayout.IMAGE_ONLY,
                        onClick = {
                            keyboardController?.hide()
                            onCompareLayoutChange(PdfCompareLayout.IMAGE_ONLY)
                        },
                    )
                    CliChoiceChip(
                        label = stringResource(R.string.distill_pdf_view_text),
                        selected = compareLayout == PdfCompareLayout.TEXT_ONLY,
                        onClick = { onCompareLayoutChange(PdfCompareLayout.TEXT_ONLY) },
                    )
                }
            }
        } else {
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                val colors = pageStatusPillColors(page.status)
                PdfPill(
                    text = stringResource(pageStatusLabelRes(page.status)),
                    containerColor = colors.first,
                    contentColor = colors.second,
                )
                if (page.status == DistillMaterialPageStatus.CORRECTED) {
                    PdfPill(
                        text = stringResource(R.string.distill_pdf_manual_protected_badge),
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
                if (detail.needsTextSync) {
                    PdfPill(
                        text = stringResource(R.string.distill_pdf_unsynced_badge),
                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                }
                if (originalAvailable) {
                    CliChoiceChip(
                        label = stringResource(R.string.distill_pdf_view_split),
                        selected = compareLayout == PdfCompareLayout.SPLIT,
                        onClick = { onCompareLayoutChange(PdfCompareLayout.SPLIT) },
                    )
                    CliChoiceChip(
                        label = stringResource(R.string.distill_pdf_view_image),
                        selected = compareLayout == PdfCompareLayout.IMAGE_ONLY,
                        onClick = { onCompareLayoutChange(PdfCompareLayout.IMAGE_ONLY) },
                    )
                    CliChoiceChip(
                        label = stringResource(R.string.distill_pdf_view_text),
                        selected = compareLayout == PdfCompareLayout.TEXT_ONLY,
                        onClick = { onCompareLayoutChange(PdfCompareLayout.TEXT_ONLY) },
                    )
                }
            }

            if (hasExternalUpdateWhileEditing) {
                Surface(
                    shape = MaterialTheme.shapes.extraSmall,
                    color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.6f),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        text = stringResource(R.string.distill_pdf_external_update_notice),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onTertiaryContainer,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                    )
                }
            }

            if (pdfState?.rangesNeedReview == true || materialRangesNeedReview) {
                PdfRangesNeedReviewBanner()
            }
        }
    }

    // Main compare / image / editor body adapting gracefully to narrow and short (IME-open) screens
    BoxWithConstraints(
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.sm),
    ) {
        val availHeight = maxHeight
        val effectiveLayout = if (!originalAvailable) PdfCompareLayout.TEXT_ONLY else compareLayout

        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(if (imeVisible) 6.dp else 8.dp),
        ) {
            if (!originalAvailable && !imeVisible) {
                PdfMissingOriginalBanner(
                    attaching = attachingOriginal,
                    onAttachOriginal = onAttachOriginal,
                )
            }

            if (originalAvailable && effectiveLayout != PdfCompareLayout.TEXT_ONLY) {
                val imageModifier = if (effectiveLayout == PdfCompareLayout.IMAGE_ONLY) {
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                } else {
                    val splitHeight = if (imeVisible) {
                        (availHeight * 0.28f).coerceIn(72.dp, 96.dp)
                    } else if (availHeight >= 300.dp) {
                        (availHeight * 0.40f).coerceIn(136.dp, 260.dp)
                    } else {
                        116.dp
                    }
                    Modifier
                        .fillMaxWidth()
                        .height(splitHeight)
                }

                PdfZoomablePageImagePane(
                    pageNumber = pageNumber,
                    imageBitmap = imageBitmap,
                    loading = imageLoading,
                    failed = imageFailed,
                    lowConfidenceBoxes = lowConfBoxes,
                    showBoxes = showLowConfBoxes,
                    onToggleBoxes = onToggleLowConfBoxes,
                    focusedLineIndex = focusedLowConfLine,
                    onRetry = onRetryImage,
                    onOpenFullscreen = onOpenFullscreenImage,
                    modifier = imageModifier,
                )
            }

            if (effectiveLayout != PdfCompareLayout.IMAGE_ONLY) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(if (imeVisible) 4.dp else 6.dp),
                ) {
                    // Low-confidence line jump strip (1 compact chip while typing so editor keeps >= 4 lines)
                    if (lowConfLines.isNotEmpty()) {
                        if (imeVisible) {
                            CliChoiceChip(
                                label = stringResource(R.string.distill_mat_pdf_low_conf_compact, lowConfLines.size),
                                selected = focusedLowConfLine != null,
                                onClick = { keyboardController?.hide() },
                            )
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = stringResource(R.string.distill_pdf_low_conf_header, lowConfLines.size),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.tertiary,
                                )
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    lowConfLines.forEach { lineIdx ->
                                        val conf = confidenceByLine[lineIdx]
                                        val chipLabel = if (conf != null) {
                                            stringResource(
                                                R.string.distill_pdf_low_conf_line_chip_pct,
                                                lineIdx + 1,
                                                (conf * 100f).roundToInt().coerceIn(0, 100),
                                            )
                                        } else {
                                            stringResource(R.string.distill_pdf_low_conf_line_chip, lineIdx + 1)
                                        }
                                        CliChoiceChip(
                                            label = chipLabel,
                                            selected = focusedLowConfLine == lineIdx,
                                            onClick = { onFocusLowConfLine(lineIdx) },
                                        )
                                    }
                                }
                                if (focusedLowConfLine != null) {
                                    val snippet = remember(draftText, focusedLowConfLine) {
                                        lineAt(draftText, focusedLowConfLine)
                                    }
                                    Surface(
                                        shape = MaterialTheme.shapes.extraSmall,
                                        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.55f),
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text(
                                            text = "${stringResource(R.string.distill_pdf_low_conf_focused_label, focusedLowConfLine + 1)} ${snippet.orEmpty()}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }

                    val highlightBg = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.45f)
                    val focusedBg = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.72f)
                    val lineHighlightTransformation = remember(
                        lowConfLines,
                        focusedLowConfLine,
                        highlightBg,
                        focusedBg,
                    ) {
                        LowConfidenceLineTransformation(
                            lowConfidenceLines = lowConfLines.toSet(),
                            focusedLine = focusedLowConfLine,
                            highlightColor = highlightBg,
                            focusedColor = focusedBg,
                        )
                    }

                    OutlinedTextField(
                        value = draftText,
                        onValueChange = onDraftTextChange,
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .testTag("distill_pdf_editor_field"),
                        label = { Text(stringResource(R.string.distill_pdf_editor_label)) },
                        placeholder = { Text(stringResource(R.string.distill_pdf_editor_placeholder)) },
                        visualTransformation = lineHighlightTransformation,
                        minLines = 3,
                    )
                }
            }
        }
    }

    HorizontalDivider(
        modifier = Modifier.padding(top = if (imeVisible) 4.dp else 6.dp),
        color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
    )

    // Bottom action bar: single compact row while IME is open so Save stays reachable without wasting vertical space
    if (imeVisible) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.sm, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Button(
                onClick = {
                    keyboardController?.hide()
                    onSaveProofread()
                },
                enabled = !saving && (hasUnsavedChanges || page.status != DistillMaterialPageStatus.CORRECTED),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 7.dp),
                modifier = Modifier
                    .weight(1f)
                    .testTag("distill_pdf_save_proofread_btn"),
            ) {
                if (saving) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                } else {
                    Icon(HugeIcons.Tick01, null, modifier = Modifier.size(15.dp))
                }
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(
                        if (saving) R.string.distill_pdf_saving else R.string.distill_pdf_save_proofread,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(
                onClick = { keyboardController?.hide() },
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
            ) {
                Text(
                    text = stringResource(R.string.distill_mat_hide_keyboard),
                    style = MaterialTheme.typography.labelMedium,
                )
            }
            Box {
                IconButton(
                    onClick = { imeOverflowExpanded = true },
                    modifier = Modifier.size(36.dp),
                ) {
                    Icon(
                        imageVector = HugeIcons.MoreVertical,
                        contentDescription = stringResource(R.string.more_options),
                        modifier = Modifier.size(18.dp),
                    )
                }
                DropdownMenu(
                    expanded = imeOverflowExpanded,
                    onDismissRequest = { imeOverflowExpanded = false },
                ) {
                    if (page.status != DistillMaterialPageStatus.SKIPPED) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.distill_pdf_mark_skipped)) },
                            enabled = !saving && !controlBusy,
                            onClick = {
                                imeOverflowExpanded = false
                                keyboardController?.hide()
                                onRequestSkipPage()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = {
                            Text(
                                stringResource(
                                    if (page.status == DistillMaterialPageStatus.PENDING || page.status == DistillMaterialPageStatus.FAILED) {
                                        R.string.distill_pdf_ocr_this_page
                                    } else {
                                        R.string.distill_pdf_reocr_this_page
                                    },
                                ),
                            )
                        },
                        enabled = !saving && !controlBusy && !runActive && originalAvailable,
                        onClick = {
                            imeOverflowExpanded = false
                            keyboardController?.hide()
                            onRequestOcrPage(page.status == DistillMaterialPageStatus.CORRECTED)
                        },
                    )
                }
            }
        }
    } else {
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.sm, vertical = AppSpacing.xs),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Button(
                onClick = onSaveProofread,
                enabled = !saving && (hasUnsavedChanges || page.status != DistillMaterialPageStatus.CORRECTED),
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 7.dp),
                modifier = Modifier.testTag("distill_pdf_save_proofread_btn"),
            ) {
                if (saving) {
                    CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                } else {
                    Icon(HugeIcons.Tick01, null, modifier = Modifier.size(15.dp))
                }
                Spacer(Modifier.width(6.dp))
                Text(
                    text = stringResource(
                        if (saving) R.string.distill_pdf_saving else R.string.distill_pdf_save_proofread,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (page.status != DistillMaterialPageStatus.SKIPPED) {
                OutlinedButton(
                    onClick = onRequestSkipPage,
                    enabled = !saving && !controlBusy,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 7.dp),
                    modifier = Modifier.testTag("distill_pdf_skip_page_btn"),
                ) {
                    Text(
                        text = stringResource(R.string.distill_pdf_mark_skipped),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            OutlinedButton(
                onClick = { onRequestOcrPage(page.status == DistillMaterialPageStatus.CORRECTED) },
                enabled = !saving && !controlBusy && !runActive && originalAvailable,
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 7.dp),
                modifier = Modifier.testTag("distill_pdf_ocr_page_btn"),
            ) {
                Icon(HugeIcons.Refresh01, null, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(5.dp))
                Text(
                    text = stringResource(
                        if (page.status == DistillMaterialPageStatus.PENDING || page.status == DistillMaterialPageStatus.FAILED) {
                            R.string.distill_pdf_ocr_this_page
                        } else {
                            R.string.distill_pdf_reocr_this_page
                        },
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun PdfZoomablePageImagePane(
    pageNumber: Int,
    imageBitmap: ImageBitmap?,
    loading: Boolean,
    failed: Boolean,
    lowConfidenceBoxes: List<DistillPdfLineBox>,
    showBoxes: Boolean,
    onToggleBoxes: () -> Unit,
    focusedLineIndex: Int?,
    onRetry: () -> Unit,
    onOpenFullscreen: (() -> Unit)?,
    modifier: Modifier = Modifier,
) {
    var scale by remember(pageNumber) { mutableFloatStateOf(1f) }
    var pan by remember(pageNumber) { mutableStateOf(Offset.Zero) }
    var containerSize by remember(pageNumber) { mutableStateOf(IntSize.Zero) }

    fun clampPan(rawPan: Offset, targetScale: Float): Offset {
        if (targetScale <= 1.01f || containerSize.width <= 0 || containerSize.height <= 0) {
            return Offset.Zero
        }
        val maxX = containerSize.width * (targetScale - 1f) / 2f
        val maxY = containerSize.height * (targetScale - 1f) / 2f
        return Offset(
            x = rawPan.x.coerceIn(-maxX, maxX),
            y = rawPan.y.coerceIn(-maxY, maxY),
        )
    }

    val shape = MaterialTheme.shapes.small
    val boxStrokeColor = MaterialTheme.colorScheme.tertiary
    val focusedStrokeColor = MaterialTheme.colorScheme.error

    Box(
        modifier = modifier
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.65f))
            .border(0.75.dp, MaterialTheme.colorScheme.outlineVariant, shape)
            .clipToBounds()
            .onSizeChanged { containerSize = it }
            .testTag("distill_pdf_page_image_pane"),
        contentAlignment = Alignment.Center,
    ) {
        when {
            loading && imageBitmap == null -> {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp)
                    Text(
                        text = stringResource(R.string.distill_pdf_image_loading),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            failed && imageBitmap == null -> {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(AppSpacing.sm),
                ) {
                    Text(
                        text = stringResource(R.string.distill_pdf_image_failed),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                    OutlinedButton(
                        onClick = onRetry,
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    ) {
                        Text(stringResource(R.string.distill_pdf_image_retry))
                    }
                }
            }
            imageBitmap != null -> {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(pageNumber) {
                            detectTapGestures(
                                onDoubleTap = {
                                    if (scale > 1.15f) {
                                        scale = 1f
                                        pan = Offset.Zero
                                    } else {
                                        scale = 2.2f
                                        pan = Offset.Zero
                                    }
                                },
                            )
                        }
                        .pointerInput(pageNumber) {
                            detectTransformGestures { _, gesturePan, gestureZoom, _ ->
                                val nextScale = (scale * gestureZoom).coerceIn(1f, 4.5f)
                                scale = nextScale
                                pan = clampPan(pan + gesturePan, nextScale)
                            }
                        }
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = pan.x
                            translationY = pan.y
                        },
                ) {
                    Image(
                        bitmap = imageBitmap,
                        contentDescription = stringResource(R.string.distill_pdf_page_title, pageNumber),
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                    if (showBoxes && lowConfidenceBoxes.isNotEmpty()) {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            val bmpW = imageBitmap.width.toFloat().coerceAtLeast(1f)
                            val bmpH = imageBitmap.height.toFloat().coerceAtLeast(1f)
                            val fitScale = min(size.width / bmpW, size.height / bmpH)
                            val drawW = bmpW * fitScale
                            val drawH = bmpH * fitScale
                            val originX = (size.width - drawW) / 2f
                            val originY = (size.height - drawH) / 2f

                            for (box in lowConfidenceBoxes) {
                                val isFocused = focusedLineIndex == box.lineIndex
                                val left = originX + box.left.coerceIn(0f, 1f) * drawW
                                val top = originY + box.top.coerceIn(0f, 1f) * drawH
                                val right = originX + box.right.coerceIn(0f, 1f) * drawW
                                val bottom = originY + box.bottom.coerceIn(0f, 1f) * drawH
                                val rectW = (right - left).coerceAtLeast(2f)
                                val rectH = (bottom - top).coerceAtLeast(2f)
                                val strokeColor = if (isFocused) focusedStrokeColor else boxStrokeColor
                                drawRect(
                                    color = strokeColor.copy(alpha = if (isFocused) 0.28f else 0.14f),
                                    topLeft = Offset(left, top),
                                    size = Size(rectW, rectH),
                                )
                                drawRect(
                                    color = strokeColor.copy(alpha = if (isFocused) 0.95f else 0.7f),
                                    topLeft = Offset(left, top),
                                    size = Size(rectW, rectH),
                                    style = Stroke(width = if (isFocused) 2.5.dp.toPx() else 1.25.dp.toPx()),
                                )
                            }
                        }
                    }
                }

                // Compact overlay controls (top-end) for single-handed narrow-screen zoom & inspection
                Surface(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(6.dp),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.86f),
                    border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        modifier = Modifier.padding(horizontal = 3.dp, vertical = 2.dp),
                    ) {
                        if (lowConfidenceBoxes.isNotEmpty()) {
                            IconButton(
                                onClick = onToggleBoxes,
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    imageVector = if (showBoxes) HugeIcons.View else HugeIcons.ViewOff,
                                    contentDescription = stringResource(R.string.distill_pdf_image_boxes_toggle),
                                    tint = if (showBoxes) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                        IconButton(
                            onClick = {
                                val next = (scale - 0.5f).coerceAtLeast(1f)
                                scale = next
                                pan = clampPan(pan, next)
                            },
                            enabled = scale > 1.05f,
                            modifier = Modifier.size(34.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.MinusSign,
                                contentDescription = stringResource(R.string.distill_pdf_image_zoom_out),
                                modifier = Modifier.size(15.dp),
                            )
                        }
                        IconButton(
                            onClick = {
                                val next = (scale + 0.5f).coerceAtMost(4.5f)
                                scale = next
                                pan = clampPan(pan, next)
                            },
                            enabled = scale < 4.45f,
                            modifier = Modifier.size(34.dp),
                        ) {
                            Icon(
                                imageVector = HugeIcons.PlusSign,
                                contentDescription = stringResource(R.string.distill_pdf_image_zoom_in),
                                modifier = Modifier.size(15.dp),
                            )
                        }
                        if (scale > 1.05f) {
                            val resetZoomCd = stringResource(R.string.distill_pdf_image_zoom_reset)
                            Text(
                                text = "1:1",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier
                                    .clip(MaterialTheme.shapes.extraSmall)
                                    .semantics { contentDescription = resetZoomCd }
                                    .clickable {
                                        scale = 1f
                                        pan = Offset.Zero
                                    }
                                    .padding(horizontal = 6.dp, vertical = 5.dp),
                            )
                        }
                        if (onOpenFullscreen != null) {
                            IconButton(
                                onClick = onOpenFullscreen,
                                modifier = Modifier.size(34.dp),
                            ) {
                                Icon(
                                    imageVector = HugeIcons.Fullscreen,
                                    contentDescription = stringResource(R.string.distill_pdf_image_fullscreen),
                                    modifier = Modifier.size(15.dp),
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
private fun PdfFullscreenImageDialog(
    pageNumber: Int,
    imageBitmap: ImageBitmap?,
    imageLoading: Boolean,
    imageFailed: Boolean,
    lowConfidenceBoxes: List<DistillPdfLineBox>,
    showBoxes: Boolean,
    onToggleBoxes: () -> Unit,
    focusedLineIndex: Int?,
    focusedLineText: String?,
    onRetryImage: () -> Unit,
    onDismiss: () -> Unit,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.surface,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .navigationBarsPadding(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = AppSpacing.sm, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.distill_pdf_page_title, pageNumber),
                        style = MaterialTheme.typography.compactSheetTitle,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = onDismiss, modifier = Modifier.size(36.dp)) {
                        Icon(
                            imageVector = HugeIcons.Cancel01,
                            contentDescription = stringResource(R.string.distill_pdf_close),
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                PdfZoomablePageImagePane(
                    pageNumber = pageNumber,
                    imageBitmap = imageBitmap,
                    loading = imageLoading,
                    failed = imageFailed,
                    lowConfidenceBoxes = lowConfidenceBoxes,
                    showBoxes = showBoxes,
                    onToggleBoxes = onToggleBoxes,
                    focusedLineIndex = focusedLineIndex,
                    onRetry = onRetryImage,
                    onOpenFullscreen = null,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = AppSpacing.xs),
                )

                if (focusedLineIndex != null && !focusedLineText.isNullOrBlank()) {
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.65f),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(AppSpacing.sm),
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Text(
                            text = "${stringResource(R.string.distill_pdf_low_conf_focused_label, focusedLineIndex + 1)} $focusedLineText",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onTertiaryContainer,
                            modifier = Modifier.padding(AppSpacing.xs),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.PdfInSheetConfirmPanel(
    title: String,
    body: String,
    confirmLabel: String,
    confirmTag: String,
    confirmEnabled: Boolean,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.xs, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        IconButton(
            onClick = onDismiss,
            modifier = Modifier.size(36.dp),
        ) {
            Icon(
                imageVector = HugeIcons.ArrowLeft01,
                contentDescription = stringResource(R.string.distill_pdf_back),
                modifier = Modifier.size(18.dp),
            )
        }
        Text(
            text = title,
            style = MaterialTheme.typography.compactSheetTitle,
            modifier = Modifier.weight(1f),
        )
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    Column(
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(AppSpacing.md),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = body,
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.md, vertical = 10.dp),
        horizontalArrangement = Arrangement.End,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TextButton(onClick = onDismiss) {
            Text(stringResource(R.string.distill_pdf_cancel))
        }
        Button(
            onClick = onConfirm,
            enabled = confirmEnabled,
            modifier = Modifier
                .padding(start = 8.dp)
                .testTag(confirmTag),
        ) {
            Text(confirmLabel)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.PdfUnsavedNavigationPanel(
    pageNumber: Int,
    saving: Boolean,
    onSaveAndLeave: () -> Unit,
    onDiscardAndLeave: () -> Unit,
    onStay: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.xs, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        IconButton(
            onClick = onStay,
            enabled = !saving,
            modifier = Modifier.size(36.dp),
        ) {
            Icon(
                imageVector = HugeIcons.ArrowLeft01,
                contentDescription = stringResource(R.string.distill_pdf_back),
                modifier = Modifier.size(18.dp),
            )
        }
        Text(
            text = stringResource(R.string.distill_pdf_unsaved_title),
            style = MaterialTheme.typography.compactSheetTitle,
            modifier = Modifier.weight(1f),
        )
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    Column(
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(AppSpacing.md),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = stringResource(R.string.distill_pdf_unsaved_body, pageNumber),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.md, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TextButton(
            enabled = !saving,
            onClick = onStay,
        ) {
            Text(stringResource(R.string.distill_pdf_unsaved_stay))
        }
        TextButton(
            enabled = !saving,
            onClick = onDiscardAndLeave,
        ) {
            Text(
                text = stringResource(R.string.distill_pdf_unsaved_discard),
                color = MaterialTheme.colorScheme.error,
            )
        }
        Button(
            enabled = !saving,
            onClick = onSaveAndLeave,
        ) {
            Text(stringResource(R.string.distill_pdf_unsaved_save))
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ColumnScope.PdfProofreadConflictPanel(
    conflict: PdfProofreadConflictState,
    saving: Boolean,
    onCopyLatest: () -> Unit,
    onUseLatest: () -> Unit,
    onKeepMineAndSave: () -> Unit,
    onDismiss: () -> Unit,
) {
    val latestText = conflict.currentPage?.text.orEmpty()
    val descText = if (conflict.errorCode == DistillPdfErrorCodes.PAGE_REVISION_CONFLICT) {
        stringResource(R.string.distill_pdf_conflict_page_desc, conflict.pageNumber)
    } else {
        stringResource(R.string.distill_pdf_conflict_material_desc)
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.xs, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        IconButton(
            onClick = onDismiss,
            enabled = !saving,
            modifier = Modifier.size(36.dp),
        ) {
            Icon(
                imageVector = HugeIcons.ArrowLeft01,
                contentDescription = stringResource(R.string.distill_pdf_back),
                modifier = Modifier.size(18.dp),
            )
        }
        Text(
            text = stringResource(R.string.distill_pdf_conflict_title),
            style = MaterialTheme.typography.compactSheetTitle,
            modifier = Modifier.weight(1f),
        )
    }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

    Column(
        modifier = Modifier
            .weight(1f)
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(AppSpacing.md),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = descText,
            style = MaterialTheme.typography.bodySmall,
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = stringResource(R.string.distill_pdf_conflict_latest_label),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.weight(1f),
            )
            if (latestText.isNotEmpty()) {
                TextButton(onClick = onCopyLatest, contentPadding = PaddingValues(horizontal = 6.dp)) {
                    Text(
                        text = stringResource(R.string.distill_pdf_conflict_copy_latest),
                        style = MaterialTheme.typography.labelSmall,
                    )
                }
            }
        }
        Surface(
            shape = MaterialTheme.shapes.extraSmall,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier
                .fillMaxWidth()
                .amoledOutline(MaterialTheme.shapes.extraSmall),
        ) {
            Text(
                text = latestText.ifBlank { stringResource(R.string.distill_pdf_empty_preview) },
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(10.dp),
            )
        }

        Text(
            text = stringResource(R.string.distill_pdf_conflict_mine_label),
            style = MaterialTheme.typography.labelMedium,
        )
        Surface(
            shape = MaterialTheme.shapes.extraSmall,
            color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.4f),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                text = conflict.draftText.ifBlank { stringResource(R.string.distill_pdf_empty_preview) },
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(10.dp),
            )
        }
    }

    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    FlowRow(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.md, vertical = 10.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        TextButton(
            enabled = !saving,
            onClick = onDismiss,
        ) {
            Text(stringResource(R.string.distill_pdf_cancel))
        }
        OutlinedButton(
            enabled = !saving,
            onClick = onUseLatest,
            modifier = Modifier.testTag("distill_pdf_conflict_use_latest"),
        ) {
            Text(stringResource(R.string.distill_pdf_conflict_use_latest))
        }
        Button(
            enabled = !saving,
            onClick = onKeepMineAndSave,
            modifier = Modifier.testTag("distill_pdf_conflict_keep_mine"),
        ) {
            Text(stringResource(R.string.distill_pdf_conflict_keep_mine))
        }
    }
}

@Composable
private fun PdfPill(
    text: String,
    containerColor: Color,
    contentColor: Color,
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = containerColor,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

private class LowConfidenceLineTransformation(
    private val lowConfidenceLines: Set<Int>,
    private val focusedLine: Int?,
    private val highlightColor: Color,
    private val focusedColor: Color,
) : VisualTransformation {
    override fun filter(text: androidx.compose.ui.text.AnnotatedString): TransformedText {
        if (lowConfidenceLines.isEmpty() || text.isEmpty()) {
            return TransformedText(text, OffsetMapping.Identity)
        }
        val raw = text.text
        val annotated = buildAnnotatedString {
            append(raw)
            var lineIdx = 0
            var lineStart = 0
            var i = 0
            while (i <= raw.length) {
                if (i == raw.length || raw[i] == '\n') {
                    if (lineIdx in lowConfidenceLines && i > lineStart) {
                        val bg = if (lineIdx == focusedLine) focusedColor else highlightColor
                        addStyle(SpanStyle(background = bg), lineStart, i)
                    }
                    lineIdx++
                    lineStart = i + 1
                }
                i++
            }
        }
        return TransformedText(annotated, OffsetMapping.Identity)
    }
}

@Composable
private fun runStatusDescription(run: DistillPdfRunState): String? = when (run.status) {
    DistillPdfRunStatus.IDLE -> null
    DistillPdfRunStatus.RUNNING -> {
        val done = run.completedInRun + run.failedInRun + run.skippedInRun
        val page = run.currentPage
        if (page != null) {
            stringResource(R.string.distill_pdf_run_status_running, page, done, run.totalInRun)
        } else {
            stringResource(R.string.distill_pdf_run_status_running_generic, done, run.totalInRun)
        }
    }
    DistillPdfRunStatus.PAUSING -> stringResource(R.string.distill_pdf_run_status_pausing)
    DistillPdfRunStatus.PAUSED -> stringResource(R.string.distill_pdf_run_status_paused)
    DistillPdfRunStatus.STOPPING -> stringResource(R.string.distill_pdf_run_status_stopping)
    DistillPdfRunStatus.STOPPED -> stringResource(R.string.distill_pdf_run_status_stopped)
    DistillPdfRunStatus.COMPLETED -> stringResource(R.string.distill_pdf_run_status_completed)
    DistillPdfRunStatus.FAILED -> stringResource(R.string.distill_pdf_run_status_failed)
}

@StringRes
private fun pageStatusLabelRes(status: String): Int = when (status) {
    DistillMaterialPageStatus.PENDING -> R.string.distill_pdf_status_pending
    DistillMaterialPageStatus.RECOGNIZING -> R.string.distill_pdf_status_recognizing
    DistillMaterialPageStatus.RECOGNIZED -> R.string.distill_pdf_status_recognized
    DistillMaterialPageStatus.CORRECTED -> R.string.distill_pdf_status_corrected
    DistillMaterialPageStatus.FAILED -> R.string.distill_pdf_status_failed
    DistillMaterialPageStatus.SKIPPED -> R.string.distill_pdf_status_skipped
    else -> R.string.distill_pdf_status_pending
}

@Composable
private fun pageStatusPillColors(status: String): Pair<Color, Color> {
    val scheme = MaterialTheme.colorScheme
    return when (status) {
        DistillMaterialPageStatus.CORRECTED -> scheme.primaryContainer to scheme.onPrimaryContainer
        DistillMaterialPageStatus.RECOGNIZED -> scheme.secondaryContainer to scheme.onSecondaryContainer
        DistillMaterialPageStatus.RECOGNIZING -> scheme.tertiaryContainer to scheme.onTertiaryContainer
        DistillMaterialPageStatus.FAILED -> scheme.errorContainer to scheme.onErrorContainer
        DistillMaterialPageStatus.SKIPPED -> scheme.surfaceContainerHighest to scheme.onSurfaceVariant
        else -> scheme.surfaceContainerHigh to scheme.onSurfaceVariant
    }
}

private fun distillPdfErrorMessage(
    context: Context,
    errorCode: String?,
    fallback: String?,
): String {
    val res = when (errorCode) {
        DistillPdfErrorCodes.MATERIAL_NOT_FOUND -> R.string.distill_pdf_err_material_not_found
        DistillPdfErrorCodes.NOT_PDF_MATERIAL -> R.string.distill_pdf_err_not_pdf
        DistillPdfErrorCodes.PAGE_NOT_FOUND -> R.string.distill_pdf_err_page_not_found
        DistillPdfErrorCodes.ORIGINAL_MISSING -> R.string.distill_pdf_err_original_missing
        DistillPdfErrorCodes.ORIGINAL_INVALID -> R.string.distill_pdf_err_original_invalid
        DistillPdfErrorCodes.PDF_ENCRYPTED -> R.string.distill_pdf_err_encrypted
        DistillPdfErrorCodes.PDF_DAMAGED -> R.string.distill_pdf_err_damaged
        DistillPdfErrorCodes.OCR_MODEL_NOT_INSTALLED -> R.string.distill_pdf_err_model_not_installed
        DistillPdfErrorCodes.OCR_MODEL_DOWNLOADING -> R.string.distill_pdf_err_model_downloading
        DistillPdfErrorCodes.OCR_ALREADY_RUNNING -> R.string.distill_pdf_err_already_running
        DistillPdfErrorCodes.OCR_NOT_RUNNING -> R.string.distill_pdf_err_not_running
        DistillPdfErrorCodes.PROTECTED_BY_MANUAL_CORRECTION -> R.string.distill_pdf_err_protected_manual
        DistillPdfErrorCodes.TEXT_UNAVAILABLE -> R.string.distill_pdf_err_text_unavailable
        else -> null
    }
    return when {
        res != null -> context.getString(res)
        else -> context.getString(R.string.distill_pdf_err_generic)
    }
}

private fun formatPdfMegabytes(bytes: Long): String {
    val mb = bytes.coerceAtLeast(0L).toDouble() / (1024.0 * 1024.0)
    return String.format(Locale.US, "%.1f MB", mb)
}

private fun formatPageNumberList(pages: List<Int>): String {
    if (pages.isEmpty()) return ""
    val sorted = pages.distinct().sorted()
    val shown = sorted.take(MAX_MISSING_PAGES_INLINE).joinToString(", ")
    return if (sorted.size > MAX_MISSING_PAGES_INLINE) {
        "$shown … (+${sorted.size - MAX_MISSING_PAGES_INLINE})"
    } else {
        shown
    }
}

private fun lineAt(text: String, zeroBasedIndex: Int): String? {
    if (zeroBasedIndex < 0) return null
    val lines = text.split('\n')
    return lines.getOrNull(zeroBasedIndex)?.trim()
}
