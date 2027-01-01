package me.rerere.rikkihub.data.distill

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.util.Log
import androidx.room.withTransaction
import com.artifex.mupdf.fitz.Context as FitzContext
import com.artifex.mupdf.fitz.Document as FitzDocument
import com.artifex.mupdf.fitz.FileStream
import com.artifex.mupdf.fitz.Rect
import com.artifex.mupdf.fitz.android.AndroidDrawDevice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExecutorCoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.ocr.BoxSorter
import me.rerere.rikkihub.data.ocr.OcrRecognitionResult
import me.rerere.rikkihub.data.ocr.OcrTextBlock
import me.rerere.rikkihub.data.ocr.OfflineOcrErrorReason
import me.rerere.rikkihub.data.ocr.OfflineOcrModelSpec
import me.rerere.rikkihub.data.ocr.OfflineOcrModelState
import me.rerere.rikkihub.data.ocr.OfflineOcrNotInstalledException
import me.rerere.rikkihub.data.ocr.PaddleOcrRuntime
import me.rerere.rikkihub.service.DistillForegroundService
import me.rerere.rikkihub.utils.JsonInstant
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sqrt

private const val TAG = "DistillPdfService"

/**
 * Application-scoped local OCR and proofreading backend for PDF distillation materials.
 *
 * - Runs strictly on-device via [PaddleOcrRuntime] without altering Screenshot Translate leases.
 * - Renders one page at a time at bounded dimensions via [AndroidDrawDevice.drawPageFit] and
 *   recycles bitmaps and native MuPDF objects immediately.
 * - Persists each recognized page row individually (`distill_material_page`) so progress survives
 *   pauses and process restarts without rewriting the whole book `.text` file on every page.
 * - Rebuilds `.text` once on pause/stop/completion or single-page proofreading via
 *   [DistillMaterialService], preserving section titles, selections, splits/merges, and exclusions.
 */
class DistillPdfService(
    context: Context,
    private val appScope: CoroutineScope,
    private val database: AppDatabase,
    private val materials: DistillMaterialService,
    private val materialStore: DistillMaterialStore,
    private val ocrRuntime: PaddleOcrRuntime,
    private val importDirectory: File = File(context.cacheDir, "distill-pdf"),
    private val clock: () -> Long = System::currentTimeMillis,
    private val foregroundKeepAlive: (materialId: String, acquire: Boolean) -> Unit = { materialId, acquire ->
        if (acquire) DistillForegroundService.acquire(context, "pdf:$materialId")
        else DistillForegroundService.release(context, "pdf:$materialId")
    },
    private val restoreGenerationProvider: () -> String = { distillStorageRestoreGeneration(context) },
) {
    private val dao: DistillDao get() = database.distillDao()

    private val runLock = Any()
    private val activeRuns = HashMap<String, ActivePdfRun>()
    private val runStates = MutableStateFlow<Map<String, DistillPdfRunState>>(emptyMap())
    private val stateVersion = MutableStateFlow(0L)
    private val materialMutexes = ConcurrentHashMap<String, Mutex>()

    // Serialize heavy OCR page renders so concurrent materials never allocate multiple full-size bitmaps.
    private val ocrRenderSemaphore = Semaphore(1)
    private val previewRenderSemaphore = Semaphore(2)

    private val totalPageCountCache = ConcurrentHashMap<PageCountCacheKey, Int>()
    private val lineBoxCache = ConcurrentHashMap<LineBoxCacheKey, List<DistillPdfLineBox>>()
    private val pageSyncCache = PdfPageSyncCache()
    private val previewDocumentPool = PdfPreviewDocumentPool<FitzPreviewHandle>(
        maxSlots = MAX_PREVIEW_POOL_SLOTS,
        open = { file -> openFitzPreviewHandle(file) },
        close = { handle -> closeFitzPreviewHandle(handle) },
        onRetiredClosed = { runCatching { FitzContext.emptyStore() } },
    )

    init {
        materialStore.addOnSweepListener { evictAll() }
    }

    private class FitzPreviewHandle(
        val stream: FileStream,
        val document: FitzDocument,
    )

    private fun openFitzPreviewHandle(file: File): FitzPreviewHandle {
        val stream = try {
            FileStream(file, "r")
        } catch (t: Throwable) {
            throw PdfOpenException(DistillPdfErrorCodes.PDF_DAMAGED, "Cannot open PDF file", t)
        }
        var doc: FitzDocument? = null
        return try {
            doc = try {
                FitzDocument.openDocument(stream, "application/pdf")
            } catch (t: Throwable) {
                throw PdfOpenException(DistillPdfErrorCodes.PDF_DAMAGED, "PDF file is damaged or unreadable", t)
            }
            if (doc.needsPassword()) {
                throw PdfOpenException(DistillPdfErrorCodes.PDF_ENCRYPTED, "PDF requires a password")
            }
            FitzPreviewHandle(stream = stream, document = doc)
        } catch (t: Throwable) {
            try { doc?.destroy() } catch (_: Throwable) {}
            try { stream.close() } catch (_: Throwable) {}
            throw t
        }
    }

    private fun closeFitzPreviewHandle(handle: FitzPreviewHandle) {
        try { handle.document.destroy() } catch (_: Throwable) {}
        try { handle.stream.close() } catch (_: Throwable) {}
    }

    private fun currentRestoreGenerationSafe(): String =
        runCatching { restoreGenerationProvider() }.getOrDefault("")

    /** Evicts cached preview document handles and sync metadata for a single material. */
    fun evict(materialId: String) {
        previewDocumentPool.evict(materialId)
        pageSyncCache.invalidate(materialId)
        totalPageCountCache.keys.removeIf { it.materialId == materialId }
    }

    /** Evicts all cached preview document handles and sync metadata. */
    fun evictAll() {
        previewDocumentPool.evictAll()
        pageSyncCache.clearAll()
        totalPageCountCache.clear()
        runCatching { FitzContext.emptyStore() }
    }

    /** Memory-pressure hook (invoked by `RikkihubApp` on `ComponentCallbacks2.onTrimMemory`). */
    internal fun onTrimMemory() {
        previewDocumentPool.evictAll()
        lineBoxCache.clear()
        runCatching { FitzContext.emptyStore() }
    }

    private class ActivePdfRun(
        val materialId: String,
        val operationId: String,
        val job: Job,
        val pauseRequested: AtomicBoolean = AtomicBoolean(false),
        val stopRequested: AtomicBoolean = AtomicBoolean(false),
    )

    private data class PageCountCacheKey(
        val materialId: String,
        val originalFile: String,
    )

    private data class LineBoxCacheKey(
        val materialId: String,
        val pageNumber: Int,
        val pageRevision: Long,
    )

    // ---- Offline OCR model state & user-initiated download ----

    fun getModelStatus(): DistillPdfOcrModelStatus = toModelStatus(ocrRuntime.modelState.value)

    fun observeModelStatus(): Flow<DistillPdfOcrModelStatus> = ocrRuntime.modelState
        .map(::toModelStatus)
        .distinctUntilChanged()

    fun startModelDownload(): DistillPdfOcrModelStatus {
        ocrRuntime.startDownload()
        return getModelStatus()
    }

    fun cancelModelDownload(): DistillPdfOcrModelStatus {
        ocrRuntime.cancelDownload()
        return getModelStatus()
    }

    // ---- PDF overview & single-page inspection ----

    suspend fun getState(materialId: String): DistillPdfState? = withContext(Dispatchers.IO) {
        val row = dao.getMaterial(materialId) ?: return@withContext null
        if (!row.format.equals(PDF_FORMAT, ignoreCase = true)) return@withContext null
        buildStateLocked(row, dao.listMaterialPages(materialId))
    }

    fun observeState(materialId: String): Flow<DistillPdfState?> = combine(
        dao.observeMaterialPages(materialId),
        database.invalidationTracker.createFlow("distill_material").conflate(),
        ocrRuntime.modelState,
        runStates.map { it[materialId] }.distinctUntilChanged(),
        stateVersion,
    ) { pageRows, _, modelState, liveRun, _ ->
        val row = dao.getMaterial(materialId) ?: return@combine null
        if (!row.format.equals(PDF_FORMAT, ignoreCase = true)) return@combine null
        buildStateLocked(
            row = row,
            pageRows = pageRows,
            modelStatus = toModelStatus(modelState),
            liveRun = liveRun,
        )
    }.distinctUntilChanged().flowOn(Dispatchers.IO)

    suspend fun getPage(materialId: String, pageNumber: Int): DistillPdfPageDetail? = withContext(Dispatchers.IO) {
        if (pageNumber <= 0) return@withContext null
        val row = dao.getMaterial(materialId) ?: return@withContext null
        if (!row.format.equals(PDF_FORMAT, ignoreCase = true)) return@withContext null
        val pageRow = dao.getMaterialPage(materialId, pageNumber) ?: return@withContext null
        val run = currentRunState(materialId)
        val effectiveStatus = effectivePageStatus(pageRow, run)
        val page = toMaterialPage(pageRow).copy(status = effectiveStatus)
        val boxes = lineBoxCache[LineBoxCacheKey(materialId, pageNumber, pageRow.revision)].orEmpty()
        DistillPdfPageDetail(
            materialId = materialId,
            materialRevision = row.revision,
            originalAvailable = materialStore.resolve(row.originalFile) != null,
            page = page,
            lowConfidenceBoxes = boxes,
            needsTextSync = isPageUnsynced(row, pageRow),
            run = run,
        )
    }

    // ---- User-initiated OCR lifecycle ----

    suspend fun startRecognition(
        materialId: String,
        params: DistillPdfStartOcrParams = DistillPdfStartOcrParams(),
    ): DistillPdfStartResult = withContext(Dispatchers.IO) {
        val row = dao.getMaterial(materialId)
            ?: return@withContext DistillPdfStartResult.Rejected(
                errorCode = DistillPdfErrorCodes.MATERIAL_NOT_FOUND,
                message = "Material not found",
            )
        if (!row.format.equals(PDF_FORMAT, ignoreCase = true)) {
            return@withContext DistillPdfStartResult.Rejected(
                errorCode = DistillPdfErrorCodes.NOT_PDF_MATERIAL,
                message = "Material is not a PDF",
            )
        }

        // Idempotency check if the exact same operationId is already running.
        val existingRunCheck: Int = synchronized(runLock) {
            val existing = activeRuns[materialId]
            if (existing != null && existing.job.isActive) {
                if (existing.operationId == params.operationId) 1 else 2
            } else {
                0
            }
        }
        if (existingRunCheck == 1) {
            return@withContext DistillPdfStartResult.Accepted(
                state = buildStateSyncFallback(row),
                started = true,
                reusedExisting = true,
            )
        } else if (existingRunCheck == 2) {
            return@withContext DistillPdfStartResult.Rejected(
                errorCode = DistillPdfErrorCodes.OCR_ALREADY_RUNNING,
                state = buildStateSyncFallback(row),
                model = getModelStatus(),
                message = "OCR is already running for this material",
            )
        }

        val modelStatus = getModelStatus()
        if (!ocrRuntime.isInstalled()) {
            val errorCode = if (modelStatus.state == DistillPdfOcrModelStateKind.DOWNLOADING ||
                modelStatus.state == DistillPdfOcrModelStateKind.VERIFYING
            ) {
                DistillPdfErrorCodes.OCR_MODEL_DOWNLOADING
            } else {
                DistillPdfErrorCodes.OCR_MODEL_NOT_INSTALLED
            }
            return@withContext DistillPdfStartResult.Rejected(
                errorCode = errorCode,
                state = buildStateLocked(row, dao.listMaterialPages(materialId)),
                model = modelStatus,
                message = "Offline OCR model must be downloaded first",
            )
        }

        val original = materialStore.resolve(row.originalFile)
        if (original == null) {
            return@withContext DistillPdfStartResult.Rejected(
                errorCode = DistillPdfErrorCodes.ORIGINAL_MISSING,
                state = buildStateLocked(row, dao.listMaterialPages(materialId)),
                model = modelStatus,
                message = "Original PDF file is missing on this device",
            )
        }

        // Validate PDF readability before resolving tracked scan pages.
        val totalPages = try {
            probePdfPageCount(row, original)
        } catch (pdfError: PdfOpenException) {
            return@withContext DistillPdfStartResult.Rejected(
                errorCode = pdfError.errorCode,
                state = buildStateLocked(row, dao.listMaterialPages(materialId)),
                model = modelStatus,
                message = pdfError.message,
            )
        }
        if (!params.pageNumbers.isNullOrEmpty() && params.pageNumbers.none { it in 1..totalPages }) {
            return@withContext DistillPdfStartResult.Rejected(
                errorCode = DistillPdfErrorCodes.PAGE_NOT_FOUND,
                state = buildStateLocked(row, dao.listMaterialPages(materialId)),
                model = modelStatus,
                message = "Requested page numbers are outside 1..$totalPages",
            )
        }

        val currentPages = dao.listMaterialPages(materialId)
        val pagesByNumber = currentPages.associateBy { it.pageNumber }
        val targetPages = resolveTargetPages(
            pages = currentPages,
            pagesByNumber = pagesByNumber,
            totalPdfPages = totalPages,
            params = params,
        )

        if (targetPages.isEmpty()) {
            // Flush any previously persisted unsynced pages before reporting already complete.
            if (hasAnyUnsyncedPage(row, currentPages)) {
                rebuildMaterialTextInternal(materialId, baseRevision = null)
            }
            val latestRow = dao.getMaterial(materialId) ?: row
            val latestState = buildStateLocked(latestRow, dao.listMaterialPages(materialId))
            return@withContext DistillPdfStartResult.Accepted(
                state = latestState,
                started = false,
                reusedExisting = false,
            )
        }

        // Ensure any explicitly requested page numbers exist as tracked page rows.
        val missingRows = targetPages.filter { it !in pagesByNumber }
        if (missingRows.isNotEmpty()) {
            val now = clock()
            val defaultAnchor = if (row.charLength == 0) 0 else -1
            dao.upsertMaterialPages(
                missingRows.map { pageNum ->
                    DistillMaterialPageEntity(
                        materialId = materialId,
                        pageNumber = pageNum,
                        status = DistillMaterialPageStatus.PENDING,
                        startOffset = defaultAnchor,
                        endOffset = defaultAnchor,
                        updatedAt = now,
                    )
                },
            )
        }

        val threshold = params.lowConfidenceThreshold.coerceIn(0.1f, 0.99f)
        var launchedRun: DistillPdfRunState? = null
        var launchedJob: Job? = null
        var raceOutcome = 0
        synchronized(runLock) {
            val existing = activeRuns[materialId]
            if (existing != null && existing.job.isActive) {
                raceOutcome = if (existing.operationId == params.operationId) 1 else 2
            } else {
                val prevSeq = runStates.value[materialId]?.seq ?: 0L
                val initialRun = DistillPdfRunState(
                    materialId = materialId,
                    operationId = params.operationId,
                    seq = prevSeq + 1L,
                    status = DistillPdfRunStatus.RUNNING,
                    pauseRequested = false,
                    stopRequested = false,
                    currentPage = targetPages.first(),
                    targetPages = targetPages,
                    completedInRun = 0,
                    failedInRun = 0,
                    skippedInRun = 0,
                    totalInRun = targetPages.size,
                    updatedAt = clock(),
                )
                publishRunStateLocked(initialRun)

                val pauseFlag = AtomicBoolean(false)
                val stopFlag = AtomicBoolean(false)
                val job = appScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                    runRecognitionLoop(
                        materialId = materialId,
                        operationId = params.operationId,
                        targetPages = targetPages,
                        includeCorrected = params.includeCorrected,
                        lowConfidenceThreshold = threshold,
                        pauseFlag = pauseFlag,
                        stopFlag = stopFlag,
                    )
                }
                activeRuns[materialId] = ActivePdfRun(
                    materialId = materialId,
                    operationId = params.operationId,
                    job = job,
                    pauseRequested = pauseFlag,
                    stopRequested = stopFlag,
                )
                launchedRun = initialRun
                launchedJob = job
            }
        }
        launchedJob?.start()

        if (raceOutcome == 1) {
            return@withContext DistillPdfStartResult.Accepted(
                state = buildStateLocked(row, dao.listMaterialPages(materialId)),
                started = true,
                reusedExisting = true,
            )
        } else if (raceOutcome == 2) {
            return@withContext DistillPdfStartResult.Rejected(
                errorCode = DistillPdfErrorCodes.OCR_ALREADY_RUNNING,
                state = buildStateLocked(row, dao.listMaterialPages(materialId)),
                model = modelStatus,
                message = "OCR is already running for this material",
            )
        }

        val updatedRow = dao.getMaterial(materialId) ?: row
        val state = buildStateLocked(
            row = updatedRow,
            pageRows = dao.listMaterialPages(materialId),
            liveRun = launchedRun,
        )
        DistillPdfStartResult.Accepted(state = state, started = true, reusedExisting = false)
    }

    suspend fun pauseRecognition(
        materialId: String,
        params: DistillPdfControlParams = DistillPdfControlParams(),
    ): DistillPdfControlResult = withContext(Dispatchers.IO) {
        val row = dao.getMaterial(materialId)
            ?: return@withContext DistillPdfControlResult.NotFound(materialId)
        var conflictCode: String? = null
        var updatedRun: DistillPdfRunState? = null
        synchronized(runLock) {
            val active = activeRuns[materialId]
            val current = runStates.value[materialId]
            if (active == null || !active.job.isActive || current == null || !current.status.isActive) {
                conflictCode = DistillPdfErrorCodes.OCR_NOT_RUNNING
            } else if (params.expectedSeq != null && current.seq != params.expectedSeq) {
                conflictCode = DistillPdfErrorCodes.REVISION_CONFLICT
            } else {
                active.pauseRequested.set(true)
                val next = current.copy(
                    seq = current.seq + 1L,
                    status = if (current.stopRequested) DistillPdfRunStatus.STOPPING else DistillPdfRunStatus.PAUSING,
                    pauseRequested = true,
                    updatedAt = clock(),
                )
                publishRunStateLocked(next)
                updatedRun = next
            }
        }
        val err = conflictCode
        if (err != null) {
            return@withContext DistillPdfControlResult.Conflict(
                errorCode = err,
                state = buildStateLocked(row, dao.listMaterialPages(materialId)),
            )
        }
        DistillPdfControlResult.Updated(
            buildStateLocked(row, dao.listMaterialPages(materialId), liveRun = updatedRun),
        )
    }

    suspend fun stopRecognition(
        materialId: String,
        params: DistillPdfControlParams = DistillPdfControlParams(),
    ): DistillPdfControlResult = withContext(Dispatchers.IO) {
        val row = dao.getMaterial(materialId)
            ?: return@withContext DistillPdfControlResult.NotFound(materialId)
        var conflictCode: String? = null
        var updatedRun: DistillPdfRunState? = null
        var jobToCancel: Job? = null
        synchronized(runLock) {
            val active = activeRuns[materialId]
            val current = runStates.value[materialId]
            if (active == null || !active.job.isActive || current == null || !current.status.isActive) {
                conflictCode = DistillPdfErrorCodes.OCR_NOT_RUNNING
            } else if (params.expectedSeq != null && current.seq != params.expectedSeq) {
                conflictCode = DistillPdfErrorCodes.REVISION_CONFLICT
            } else {
                active.stopRequested.set(true)
                jobToCancel = active.job
                val next = current.copy(
                    seq = current.seq + 1L,
                    status = DistillPdfRunStatus.STOPPING,
                    stopRequested = true,
                    updatedAt = clock(),
                )
                publishRunStateLocked(next)
                updatedRun = next
            }
        }
        val err = conflictCode
        if (err != null) {
            return@withContext DistillPdfControlResult.Conflict(
                errorCode = err,
                state = buildStateLocked(row, dao.listMaterialPages(materialId)),
            )
        }
        jobToCancel?.cancel()
        DistillPdfControlResult.Updated(
            buildStateLocked(row, dao.listMaterialPages(materialId), liveRun = updatedRun),
        )
    }

    // ---- On-demand controlled-size page image & bitmap rendering ----

    suspend fun renderPageImage(
        materialId: String,
        pageNumber: Int,
        maxWidth: Int = DEFAULT_PREVIEW_MAX_WIDTH,
        maxHeight: Int = DEFAULT_PREVIEW_MAX_HEIGHT,
        format: DistillPdfImageFormat = DistillPdfImageFormat.JPEG,
        quality: Int = DEFAULT_IMAGE_QUALITY,
    ): DistillPdfImageResult = withContext(Dispatchers.IO) {
        val row = dao.getMaterial(materialId)
            ?: return@withContext DistillPdfImageResult.NotFound(materialId)
        if (!row.format.equals(PDF_FORMAT, ignoreCase = true)) {
            return@withContext DistillPdfImageResult.Failed(
                errorCode = DistillPdfErrorCodes.NOT_PDF_MATERIAL,
                message = "Material is not a PDF",
            )
        }
        val original = materialStore.resolve(row.originalFile)
            ?: return@withContext DistillPdfImageResult.OriginalMissing(materialId)
        if (pageNumber <= 0) {
            val total = runCatching { probePdfPageCount(row, original) }.getOrDefault(0)
            return@withContext DistillPdfImageResult.InvalidPage(materialId, pageNumber, total)
        }

        val clampedW = maxWidth.coerceIn(MIN_IMAGE_DIM, MAX_IMAGE_DIM)
        val clampedH = maxHeight.coerceIn(MIN_IMAGE_DIM, MAX_IMAGE_DIM)
        val clampedQuality = quality.coerceIn(MIN_IMAGE_QUALITY, MAX_IMAGE_QUALITY)

        val origFileName = row.originalFile ?: return@withContext DistillPdfImageResult.OriginalMissing(materialId)
        val docKey = PdfPreviewDocKey(
            restoreGeneration = currentRestoreGenerationSafe(),
            materialId = materialId,
            originalFile = origFileName,
        )
        previewRenderSemaphore.withPermit {
            try {
                previewDocumentPool.withDocument(docKey, original) { handle ->
                    val doc = handle.document
                    val total = doc.countPages()
                    totalPageCountCache[PageCountCacheKey(materialId, origFileName)] = total
                    if (pageNumber !in 1..total) {
                        return@withDocument DistillPdfImageResult.InvalidPage(materialId, pageNumber, total)
                    }
                    val rendered = renderSinglePageBitmap(
                        doc = doc,
                        pageNumber = pageNumber,
                        maxWidth = clampedW,
                        maxHeight = clampedH,
                        maxPixels = PREVIEW_MAX_PIXELS,
                    ) ?: return@withDocument DistillPdfImageResult.Failed(
                        errorCode = DistillPdfErrorCodes.PAGE_RENDER_FAILED,
                        message = "Page has empty bounds",
                    )
                    try {
                        val out = ByteArrayOutputStream()
                        val compressFormat = when (format) {
                            DistillPdfImageFormat.JPEG -> Bitmap.CompressFormat.JPEG
                            DistillPdfImageFormat.PNG -> Bitmap.CompressFormat.PNG
                            DistillPdfImageFormat.WEBP -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                                Bitmap.CompressFormat.WEBP_LOSSY
                            } else {
                                @Suppress("DEPRECATION")
                                Bitmap.CompressFormat.WEBP
                            }
                        }
                        val ok = rendered.bitmap.compress(compressFormat, clampedQuality, out)
                        if (!ok) {
                            return@withDocument DistillPdfImageResult.Failed(
                                errorCode = DistillPdfErrorCodes.PAGE_RENDER_FAILED,
                                message = "Failed to encode rendered page",
                            )
                        }
                        DistillPdfImageResult.Ready(
                            DistillPdfPageImage(
                                materialId = materialId,
                                pageNumber = pageNumber,
                                mimeType = format.mimeType,
                                width = rendered.bitmap.width,
                                height = rendered.bitmap.height,
                                pageWidthPt = rendered.pageWidthPt,
                                pageHeightPt = rendered.pageHeightPt,
                                bytes = out.toByteArray(),
                            ),
                        )
                    } finally {
                        rendered.bitmap.recycle()
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (pdfError: PdfOpenException) {
                DistillPdfImageResult.Failed(pdfError.errorCode, pdfError.message)
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to render page $pageNumber for $materialId: ${t.javaClass.simpleName}")
                DistillPdfImageResult.Failed(
                    errorCode = DistillPdfErrorCodes.PAGE_RENDER_FAILED,
                    message = t.message?.take(200),
                )
            }
        }
    }

    /**
     * Renders a single PDF page directly to a [Bitmap] for mobile side-by-side proofreading without
     * JPEG/WebP round-tripping. Caller owns and must recycle the returned [Bitmap].
     */
    suspend fun renderPageBitmap(
        materialId: String,
        pageNumber: Int,
        maxWidth: Int = DEFAULT_MOBILE_PREVIEW_MAX_WIDTH,
        maxHeight: Int = DEFAULT_MOBILE_PREVIEW_MAX_HEIGHT,
    ): Bitmap? = withContext(Dispatchers.IO) {
        if (pageNumber <= 0) return@withContext null
        val row = dao.getMaterial(materialId) ?: return@withContext null
        if (!row.format.equals(PDF_FORMAT, ignoreCase = true)) return@withContext null
        val origFileName = row.originalFile ?: return@withContext null
        val original = materialStore.resolve(origFileName) ?: return@withContext null
        val clampedW = maxWidth.coerceIn(MIN_IMAGE_DIM, MAX_IMAGE_DIM)
        val clampedH = maxHeight.coerceIn(MIN_IMAGE_DIM, MAX_IMAGE_DIM)
        val docKey = PdfPreviewDocKey(
            restoreGeneration = currentRestoreGenerationSafe(),
            materialId = materialId,
            originalFile = origFileName,
        )

        previewRenderSemaphore.withPermit {
            runCatching {
                previewDocumentPool.withDocument(docKey, original) { handle ->
                    val doc = handle.document
                    val total = doc.countPages()
                    totalPageCountCache[PageCountCacheKey(materialId, origFileName)] = total
                    if (pageNumber !in 1..total) return@withDocument null
                    renderSinglePageBitmap(
                        doc = doc,
                        pageNumber = pageNumber,
                        maxWidth = clampedW,
                        maxHeight = clampedH,
                        maxPixels = PREVIEW_MAX_PIXELS,
                    )?.bitmap
                }
            }.getOrNull()
        }
    }

    // ---- Single-page manual proofreading & explicit text rebuild ----

    suspend fun savePageProofread(
        materialId: String,
        pageNumber: Int,
        params: DistillPdfProofreadParams,
    ): DistillPdfProofreadResult = withContext(Dispatchers.IO) {
        if (pageNumber <= 0) {
            return@withContext DistillPdfProofreadResult.Rejected(
                errorCode = DistillPdfErrorCodes.PAGE_NOT_FOUND,
                message = "Invalid page number",
            )
        }
        val targetStatus = params.status.trim().lowercase()
        if (targetStatus != DistillMaterialPageStatus.CORRECTED &&
            targetStatus != DistillMaterialPageStatus.SKIPPED
        ) {
            return@withContext DistillPdfProofreadResult.Rejected(
                errorCode = DistillPdfErrorCodes.INVALID_STATUS,
                message = "Proofread status must be 'corrected' or 'skipped'",
            )
        }

        val normalizedText = if (targetStatus == DistillMaterialPageStatus.SKIPPED) {
            ""
        } else {
            normalizePageText(params.text)
        }

        materialMutex(materialId).withLock {
            // Replay idempotent receipt if the exact same operationId already succeeded.
            val opKey = "$OP_DOMAIN_PROOFREAD:${params.operationId}"
            if (params.operationId.isNotBlank()) {
                dao.getOperation(opKey)?.takeIf {
                    it.domain == OP_DOMAIN_PROOFREAD &&
                        it.targetId == materialId &&
                        it.status == DistillOperationStatus.APPLIED.name &&
                        it.fingerprint.startsWith("$pageNumber:")
                }?.let { _ ->
                    val currentMaterial = materials.get(materialId)
                    val currentPage = materials.getPage(materialId, pageNumber)
                    val currentRow = dao.getMaterial(materialId)
                    if (currentMaterial != null && currentPage != null && currentRow != null) {
                        val state = buildStateLocked(currentRow, dao.listMaterialPages(materialId))
                        return@withLock DistillPdfProofreadResult.Updated(
                            material = currentMaterial,
                            page = currentPage,
                            state = state,
                            reusedExisting = true,
                        )
                    }
                }
            }

            val row = dao.getMaterial(materialId)
                ?: return@withLock DistillPdfProofreadResult.NotFound(materialId)
            if (!row.format.equals(PDF_FORMAT, ignoreCase = true)) {
                return@withLock DistillPdfProofreadResult.Rejected(
                    errorCode = DistillPdfErrorCodes.NOT_PDF_MATERIAL,
                    message = "Material is not a PDF",
                )
            }

            val allPages = dao.listMaterialPages(materialId)
            val currentPage = allPages.firstOrNull { it.pageNumber == pageNumber }
                ?: return@withLock DistillPdfProofreadResult.Rejected(
                    errorCode = DistillPdfErrorCodes.PAGE_NOT_FOUND,
                    message = "Page $pageNumber is not tracked for this material",
                )

            if (row.revision != params.baseRevision) {
                val latestMaterial = materials.get(materialId)
                    ?: return@withLock DistillPdfProofreadResult.NotFound(materialId)
                val state = buildStateLocked(row, allPages)
                return@withLock DistillPdfProofreadResult.Conflict(
                    errorCode = DistillPdfErrorCodes.REVISION_CONFLICT,
                    currentMaterial = latestMaterial,
                    currentPage = toMaterialPage(currentPage),
                    state = state,
                )
            }
            if (params.basePageRevision != null && currentPage.revision != params.basePageRevision) {
                val latestMaterial = materials.get(materialId)
                    ?: return@withLock DistillPdfProofreadResult.NotFound(materialId)
                val state = buildStateLocked(row, allPages)
                return@withLock DistillPdfProofreadResult.Conflict(
                    errorCode = DistillPdfErrorCodes.PAGE_REVISION_CONFLICT,
                    currentMaterial = latestMaterial,
                    currentPage = toMaterialPage(currentPage),
                    state = state,
                )
            }

            val oldText = readFullMaterialText(row)
                ?: return@withLock DistillPdfProofreadResult.Rejected(
                    errorCode = DistillPdfErrorCodes.TEXT_UNAVAILABLE,
                    message = "Material text file is unavailable on this device",
                )

            val otherUnsynced = allPages.any { it.pageNumber != pageNumber && isPageUnsyncedWithText(oldText, it) }
            val anchored = currentPage.startOffset in 0..oldText.length &&
                currentPage.endOffset in currentPage.startOffset..oldText.length
            val canUseDirectSavePageResult = targetStatus == DistillMaterialPageStatus.CORRECTED &&
                anchored &&
                !otherUnsynced &&
                canSpliceDirectlyWithoutSeparatorPadding(
                    oldText = oldText,
                    pStart = currentPage.startOffset,
                    pEnd = currentPage.endOffset,
                    newPageText = normalizedText,
                )

            val outcome: DistillPdfProofreadResult = if (canUseDirectSavePageResult) {
                when (
                    val writeResult = materials.savePageResult(
                        materialId = materialId,
                        baseRevision = params.baseRevision,
                        pageNumber = pageNumber,
                        text = normalizedText,
                        lowConfidenceLines = emptyList(),
                        isManualCorrection = true,
                        expectedPageRevision = params.basePageRevision ?: currentPage.revision,
                    )
                ) {
                    is DistillMaterialPageWriteResult.Updated -> {
                        clearLineBoxes(materialId, pageNumber)
                        val updatedRow = dao.getMaterial(materialId) ?: row
                        val state = buildStateLocked(updatedRow, dao.listMaterialPages(materialId))
                        DistillPdfProofreadResult.Updated(
                            material = writeResult.material,
                            page = writeResult.page,
                            state = state,
                        )
                    }
                    is DistillMaterialPageWriteResult.Conflict -> {
                        val latestRow = dao.getMaterial(materialId) ?: row
                        val state = buildStateLocked(latestRow, dao.listMaterialPages(materialId))
                        val errCode = if (writeResult.material.revision != params.baseRevision) {
                            DistillPdfErrorCodes.REVISION_CONFLICT
                        } else {
                            DistillPdfErrorCodes.PAGE_REVISION_CONFLICT
                        }
                        DistillPdfProofreadResult.Conflict(
                            errorCode = errCode,
                            currentMaterial = writeResult.material,
                            currentPage = writeResult.page,
                            state = state,
                        )
                    }
                    is DistillMaterialPageWriteResult.ProtectedByManualCorrection -> {
                        val latestRow = dao.getMaterial(materialId) ?: row
                        val state = buildStateLocked(latestRow, dao.listMaterialPages(materialId))
                        DistillPdfProofreadResult.Conflict(
                            errorCode = DistillPdfErrorCodes.PROTECTED_BY_MANUAL_CORRECTION,
                            currentMaterial = writeResult.material,
                            currentPage = writeResult.page,
                            state = state,
                        )
                    }
                    DistillMaterialPageWriteResult.TextUnavailable -> DistillPdfProofreadResult.Rejected(
                        errorCode = DistillPdfErrorCodes.TEXT_UNAVAILABLE,
                        message = "Material text file is unavailable on this device",
                    )
                    DistillMaterialPageWriteResult.NotFound -> DistillPdfProofreadResult.NotFound(materialId)
                }
            } else {
                applyProofreadViaRebuild(
                    row = row,
                    oldText = oldText,
                    allPages = allPages,
                    targetPage = currentPage,
                    targetStatus = targetStatus,
                    normalizedText = normalizedText,
                    baseRevision = params.baseRevision,
                )
            }

            if (outcome is DistillPdfProofreadResult.Updated) {
                if (params.operationId.isNotBlank()) {
                    recordProofreadReceipt(
                        opKey = opKey,
                        materialId = materialId,
                        pageNumber = pageNumber,
                        materialRevision = outcome.material.revision,
                        pageRevision = outcome.page.revision,
                    )
                }
                bumpStateVersion()
            }
            outcome
        }
    }

    suspend fun rebuildMaterialText(
        materialId: String,
        params: DistillPdfRebuildParams = DistillPdfRebuildParams(),
    ): DistillPdfRebuildResult = withContext(Dispatchers.IO) {
        materialMutex(materialId).withLock {
            rebuildMaterialTextLocked(materialId, params.baseRevision)
        }
    }

    // ---- Re-attaching a missing original PDF ----

    suspend fun attachOriginal(
        materialId: String,
        baseRevision: Long,
        input: InputStream,
    ): DistillPdfAttachOriginalResult = withContext(Dispatchers.IO) {
        val existingRow = dao.getMaterial(materialId)
            ?: return@withContext DistillPdfAttachOriginalResult.NotFound(materialId)
        if (!existingRow.format.equals(PDF_FORMAT, ignoreCase = true)) {
            return@withContext DistillPdfAttachOriginalResult.Rejected(
                errorCode = DistillPdfErrorCodes.NOT_PDF_MATERIAL,
                message = "Material is not a PDF",
            )
        }

        importDirectory.mkdirs()
        val temp = File.createTempFile("pdf-orig-", ".tmp", importDirectory)
        try {
            copyStreamWithLimit(input, temp, MAX_PDF_ORIGINAL_BYTES)
            if (!hasPdfMagicHeader(temp)) {
                return@withContext DistillPdfAttachOriginalResult.Rejected(
                    errorCode = DistillPdfErrorCodes.ORIGINAL_INVALID,
                    message = "Selected file is not a valid PDF",
                )
            }
            val totalPages = try {
                withPdfDocument(temp) { doc -> doc.countPages() }
            } catch (pdfError: PdfOpenException) {
                return@withContext DistillPdfAttachOriginalResult.Rejected(
                    errorCode = pdfError.errorCode,
                    message = pdfError.message,
                )
            } catch (t: Throwable) {
                return@withContext DistillPdfAttachOriginalResult.Rejected(
                    errorCode = DistillPdfErrorCodes.PDF_DAMAGED,
                    message = t.message?.take(200),
                )
            }
            if (totalPages <= 0) {
                return@withContext DistillPdfAttachOriginalResult.Rejected(
                    errorCode = DistillPdfErrorCodes.ORIGINAL_INVALID,
                    message = "PDF contains no pages",
                )
            }

            materialMutex(materialId).withLock {
                val maxTracked = dao.listMaterialPages(materialId).maxOfOrNull { it.pageNumber } ?: 0
                if (maxTracked > totalPages) {
                    return@withLock DistillPdfAttachOriginalResult.Rejected(
                        errorCode = DistillPdfErrorCodes.ORIGINAL_INVALID,
                        message = "PDF has $totalPages pages, fewer than tracked page $maxTracked",
                    )
                }

                materialStore.exclusive {
                    val publishedOriginal = materialStore.publishOriginal(temp)
                    var committed = false
                    try {
                        val result = database.withTransaction {
                            val current = dao.getMaterial(materialId)
                                ?: return@withTransaction null to null
                            if (current.revision != baseRevision) {
                                return@withTransaction current to false
                            }
                            val nextRow = current.copy(
                                originalFile = publishedOriginal,
                                revision = current.revision + 1L,
                                updatedAt = clock(),
                            )
                            dao.updateMaterial(nextRow)
                            committed = true
                            nextRow to true
                        }
                        val (rowAfter, updated) = result
                        if (rowAfter == null) {
                            DistillPdfAttachOriginalResult.NotFound(materialId)
                        } else if (updated != true) {
                            val currentMaterial = materials.get(materialId)
                                ?: return@exclusive DistillPdfAttachOriginalResult.NotFound(materialId)
                            DistillPdfAttachOriginalResult.Conflict(currentMaterial)
                        } else {
                            // Retire any preview pool handles pointing to the replaced original PDF.
                            evict(materialId)
                            totalPageCountCache[PageCountCacheKey(materialId, publishedOriginal)] = totalPages
                            val updatedMaterial = materials.get(materialId)
                                ?: return@exclusive DistillPdfAttachOriginalResult.NotFound(materialId)
                            val state = buildStateLocked(rowAfter, dao.listMaterialPages(materialId))
                            bumpStateVersion()
                            DistillPdfAttachOriginalResult.Updated(updatedMaterial, state)
                        }
                    } finally {
                        if (!committed) {
                            materialStore.deleteUncommitted(publishedOriginal)
                        }
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: OriginalTooLargeException) {
            DistillPdfAttachOriginalResult.Rejected(
                errorCode = DistillPdfErrorCodes.ORIGINAL_INVALID,
                message = "PDF file exceeds size limit",
            )
        } finally {
            temp.delete()
        }
    }

    // ---- Startup reconciliation (never auto-starts OCR) ----

    suspend fun reconcileInterruptedPages(): Int = withContext(Dispatchers.IO) {
        var resetCount = 0
        val styles = dao.listActiveStyles()
        val now = clock()
        for (style in styles) {
            val mats = dao.listMaterials(style.id)
            for (mat in mats) {
                if (!mat.format.equals(PDF_FORMAT, ignoreCase = true)) continue
                val isActive = synchronized(runLock) { activeRuns[mat.id]?.job?.isActive == true }
                if (isActive) continue
                val stuck = dao.listMaterialPages(mat.id)
                    .filter { it.status == DistillMaterialPageStatus.RECOGNIZING }
                if (stuck.isNotEmpty()) {
                    database.withTransaction {
                        val current = dao.listMaterialPages(mat.id)
                            .filter { it.status == DistillMaterialPageStatus.RECOGNIZING }
                        if (current.isNotEmpty()) {
                            dao.upsertMaterialPages(
                                current.map {
                                    it.copy(
                                        status = DistillMaterialPageStatus.PENDING,
                                        updatedAt = now,
                                    )
                                },
                            )
                            resetCount += current.size
                        }
                    }
                }
            }
        }
        if (resetCount > 0) bumpStateVersion()
        resetCount
    }

    // ---- Background OCR loop (page-by-page persistence, single rebuild on exit) ----

    private suspend fun runRecognitionLoop(
        materialId: String,
        operationId: String,
        targetPages: List<Int>,
        includeCorrected: Boolean,
        lowConfidenceThreshold: Float,
        pauseFlag: AtomicBoolean,
        stopFlag: AtomicBoolean,
    ) {
        var completed = 0
        var failed = 0
        var skipped = 0
        var dirtyPages = 0
        var fatalErrorCode: String? = null
        var fatalErrorMessage: String? = null

        foregroundKeepAlive(materialId, true)
        try {
            val initialRow = dao.getMaterial(materialId)
            val original = initialRow?.originalFile?.let { materialStore.resolve(it) }
            if (initialRow == null || original == null) {
                fatalErrorCode = if (initialRow == null) {
                    DistillPdfErrorCodes.MATERIAL_NOT_FOUND
                } else {
                    DistillPdfErrorCodes.ORIGINAL_MISSING
                }
                fatalErrorMessage = "PDF original file is unavailable"
                return
            }

            withPdfDocument(original) { doc ->
                val totalPages = doc.countPages()
                initialRow.originalFile?.let {
                    totalPageCountCache[PageCountCacheKey(materialId, it)] = totalPages
                }

                var renderedSincePurge = 0
                for (pageNumber in targetPages) {
                    if (stopFlag.get() || !currentCoroutineContext().isActive) break
                    if (pauseFlag.get()) break

                    val materialRow = dao.getMaterial(materialId)
                    if (materialRow == null || !materialRow.format.equals(PDF_FORMAT, ignoreCase = true)) {
                        fatalErrorCode = DistillPdfErrorCodes.MATERIAL_NOT_FOUND
                        break
                    }
                    if (pageNumber !in 1..totalPages) {
                        skipped++
                        updateRunProgress(materialId, operationId, pageNumber, completed, failed, skipped)
                        continue
                    }

                    val prePage = dao.getMaterialPage(materialId, pageNumber)
                    if (prePage == null) {
                        skipped++
                        updateRunProgress(materialId, operationId, pageNumber, completed, failed, skipped)
                        continue
                    }
                    if (prePage.status == DistillMaterialPageStatus.CORRECTED && !includeCorrected) {
                        skipped++
                        updateRunProgress(materialId, operationId, pageNumber, completed, failed, skipped)
                        continue
                    }
                    val expectedPageRevision = prePage.revision

                    updateRunProgress(materialId, operationId, pageNumber, completed, failed, skipped)

                    val ocrOutcome = try {
                        ocrRenderSemaphore.withPermit {
                            val rendered = renderSinglePageBitmap(
                                doc = doc,
                                pageNumber = pageNumber,
                                maxWidth = OCR_MAX_WIDTH,
                                maxHeight = OCR_MAX_HEIGHT,
                                maxPixels = OCR_MAX_PIXELS,
                            )
                            renderedSincePurge++
                            if (renderedSincePurge >= MUPDF_STORE_PURGE_INTERVAL) {
                                renderedSincePurge = 0
                                runCatching { FitzContext.emptyStore() }
                            }
                            if (rendered == null) {
                                PageOcrExtraction(text = "", lowConfidenceLines = emptyList(), boxes = emptyList())
                            } else {
                                val bmp = rendered.bitmap
                                try {
                                    // Calls PaddleOcrRuntime with default MANUAL_OWNER_TOKEN so Screenshot Translate is untouched.
                                    val result = ocrRuntime.recognize(bmp)
                                    extractOcrLines(
                                        result = result,
                                        bitmapWidth = bmp.width,
                                        bitmapHeight = bmp.height,
                                        threshold = lowConfidenceThreshold,
                                    )
                                } finally {
                                    bmp.recycle()
                                }
                            }
                        }
                    } catch (_: OfflineOcrNotInstalledException) {
                        fatalErrorCode = DistillPdfErrorCodes.OCR_MODEL_NOT_INSTALLED
                        fatalErrorMessage = "Offline OCR model is no longer installed"
                        break
                    } catch (ce: CancellationException) {
                        if (stopFlag.get()) throw ce
                        break
                    } catch (t: Throwable) {
                        Log.w(TAG, "OCR failed on $materialId page $pageNumber: ${t.javaClass.simpleName}")
                        persistPageFailure(
                            materialId = materialId,
                            pageNumber = pageNumber,
                            expectedPageRevision = expectedPageRevision,
                            includeCorrected = includeCorrected,
                            errorMessage = t.message?.take(200) ?: t.javaClass.simpleName,
                        )
                        failed++
                        updateRunProgress(materialId, operationId, pageNumber, completed, failed, skipped)
                        yield()
                        continue
                    }

                    // Persist ONLY this single page row (never rewriting the whole book `.text` on each page).
                    val persisted = persistRecognizedPage(
                        materialId = materialId,
                        pageNumber = pageNumber,
                        expectedPageRevision = expectedPageRevision,
                        includeCorrected = includeCorrected,
                        extraction = ocrOutcome,
                    )
                    when (persisted) {
                        PagePersistOutcome.SAVED -> {
                            completed++
                            dirtyPages++
                        }
                        PagePersistOutcome.FAILED_PRESERVED -> {
                            failed++
                        }
                        PagePersistOutcome.SKIPPED_PROTECTED -> {
                            skipped++
                        }
                        PagePersistOutcome.MATERIAL_GONE -> {
                            fatalErrorCode = DistillPdfErrorCodes.MATERIAL_NOT_FOUND
                            break
                        }
                    }
                    updateRunProgress(materialId, operationId, pageNumber, completed, failed, skipped)

                    // Yield between pages so concurrent Screenshot Translate requests can acquire PaddleOcrRuntime promptly.
                    yield()
                }
            }
        } catch (ce: CancellationException) {
            if (!stopFlag.get() && !pauseFlag.get()) {
                stopFlag.set(true)
            }
        } catch (pdfError: PdfOpenException) {
            fatalErrorCode = pdfError.errorCode
            fatalErrorMessage = pdfError.message
        } catch (t: Throwable) {
            Log.w(TAG, "PDF OCR run failed for $materialId: ${t.javaClass.simpleName}")
            fatalErrorCode = DistillPdfErrorCodes.OCR_FAILED
            fatalErrorMessage = t.message?.take(200)
        } finally {
            withContext(NonCancellable) {
                try {
                    if (dirtyPages > 0) {
                        flushRecognizedPagesWithRetry(materialId)
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "Deferred text rebuild failed for $materialId: ${t.javaClass.simpleName}")
                } finally {
                    val finalStatus = when {
                        stopFlag.get() -> DistillPdfRunStatus.STOPPED
                        pauseFlag.get() -> DistillPdfRunStatus.PAUSED
                        fatalErrorCode != null -> DistillPdfRunStatus.FAILED
                        else -> DistillPdfRunStatus.COMPLETED
                    }
                    synchronized(runLock) {
                        if (activeRuns[materialId]?.operationId == operationId) {
                            activeRuns.remove(materialId)
                        }
                        val prev = runStates.value[materialId]
                        if (prev == null || prev.operationId == operationId) {
                            publishRunStateLocked(
                                (prev ?: DistillPdfRunState(materialId = materialId, operationId = operationId)).copy(
                                    seq = (prev?.seq ?: 0L) + 1L,
                                    status = finalStatus,
                                    pauseRequested = pauseFlag.get(),
                                    stopRequested = stopFlag.get(),
                                    currentPage = null,
                                    completedInRun = completed,
                                    failedInRun = failed,
                                    skippedInRun = skipped,
                                    errorCode = fatalErrorCode,
                                    errorMessage = fatalErrorMessage,
                                    updatedAt = clock(),
                                ),
                            )
                        }
                    }
                    foregroundKeepAlive(materialId, false)
                    bumpStateVersion()
                }
            }
        }
    }

    private enum class PagePersistOutcome {
        SAVED,
        FAILED_PRESERVED,
        SKIPPED_PROTECTED,
        MATERIAL_GONE,
    }

    private sealed interface ExistingTextOcrOutcome {
        data class FailedPreserve(val errorMessage: String) : ExistingTextOcrOutcome

        data class Save(
            val text: String,
            val lowConfidenceLinesJson: String,
            val boxes: List<DistillPdfLineBox>,
        ) : ExistingTextOcrOutcome
    }

    private data class ExistingTextStats(
        val garbledChars: Int,
        val isGarbled: Boolean,
    )

    private class ComparisonTextIndex(
        private val text: String,
        private val bigrams: HashSet<Int>,
        private val fourGrams: HashSet<Long>,
    ) {
        fun coverageOf(target: String): Float {
            val len = target.length
            if (len == 0) return 1f
            if (text.contains(target)) return 1f
            if (len == 1) return 0f

            val matched = BooleanArray(len)
            for (i in 0 until len - 1) {
                val c0 = target[i]
                val c1 = target[i + 1]
                if (c0.code > 0x7F || c1.code > 0x7F) {
                    if (((c0.code shl 16) or c1.code) in bigrams) {
                        matched[i] = true
                        matched[i + 1] = true
                    }
                }
            }
            if (len >= 4) {
                for (i in 0 until len - 3) {
                    val c0 = target[i]
                    val c1 = target[i + 1]
                    val c2 = target[i + 2]
                    val c3 = target[i + 3]
                    if (c0.code <= 0x7F && c1.code <= 0x7F && c2.code <= 0x7F && c3.code <= 0x7F) {
                        val key = (c0.code.toLong() shl 48) or
                            (c1.code.toLong() shl 32) or
                            (c2.code.toLong() shl 16) or
                            c3.code.toLong()
                        if (key in fourGrams) {
                            matched[i] = true
                            matched[i + 1] = true
                            matched[i + 2] = true
                            matched[i + 3] = true
                        }
                    }
                }
            }
            var hits = 0
            for (flag in matched) {
                if (flag) hits++
            }
            return hits.toFloat() / len.toFloat()
        }
    }

    private suspend fun persistRecognizedPage(
        materialId: String,
        pageNumber: Int,
        expectedPageRevision: Long,
        includeCorrected: Boolean,
        extraction: PageOcrExtraction,
    ): PagePersistOutcome = database.withTransaction {
        if (dao.getMaterial(materialId) == null) return@withTransaction PagePersistOutcome.MATERIAL_GONE
        val current = dao.getMaterialPage(materialId, pageNumber)
            ?: return@withTransaction PagePersistOutcome.SKIPPED_PROTECTED

        // Protect manual proofreading and concurrent single-page edits from late OCR writebacks.
        if (current.status == DistillMaterialPageStatus.CORRECTED && !includeCorrected) {
            return@withTransaction PagePersistOutcome.SKIPPED_PROTECTED
        }
        if (current.revision != expectedPageRevision) {
            return@withTransaction PagePersistOutcome.SKIPPED_PROTECTED
        }

        val now = clock()
        val nextRevision = current.revision + 1L
        val existingText = normalizePageText(current.text)
        if (existingText.isEmpty()) {
            val updated = current.copy(
                status = DistillMaterialPageStatus.RECOGNIZED,
                text = extraction.text,
                lowConfidenceLinesJson = JsonInstant.encodeToString(extraction.lowConfidenceLines),
                errorMessage = null,
                revision = nextRevision,
                updatedAt = now,
            )
            dao.upsertMaterialPage(updated)
            if (extraction.boxes.isNotEmpty()) {
                putLineBoxes(materialId, pageNumber, nextRevision, extraction.boxes)
            } else {
                clearLineBoxes(materialId, pageNumber)
            }
            return@withTransaction PagePersistOutcome.SAVED
        }

        when (val reconciled = reconcileOcrWithExistingText(existingText, current, extraction)) {
            is ExistingTextOcrOutcome.FailedPreserve -> {
                val failed = current.copy(
                    status = DistillMaterialPageStatus.FAILED,
                    errorMessage = reconciled.errorMessage,
                    revision = nextRevision,
                    updatedAt = now,
                )
                dao.upsertMaterialPage(failed)
                clearLineBoxes(materialId, pageNumber)
                PagePersistOutcome.FAILED_PRESERVED
            }
            is ExistingTextOcrOutcome.Save -> {
                val updated = current.copy(
                    status = DistillMaterialPageStatus.RECOGNIZED,
                    text = reconciled.text,
                    lowConfidenceLinesJson = reconciled.lowConfidenceLinesJson,
                    errorMessage = null,
                    revision = nextRevision,
                    updatedAt = now,
                )
                dao.upsertMaterialPage(updated)
                if (reconciled.boxes.isNotEmpty()) {
                    putLineBoxes(materialId, pageNumber, nextRevision, reconciled.boxes)
                } else {
                    clearLineBoxes(materialId, pageNumber)
                }
                PagePersistOutcome.SAVED
            }
        }
    }

    /**
     * Reconciles OCR output against a page that already carries an extracted PDF text layer
     * (`MIXED` or partially-readable `GARBLED`). Empty or degraded OCR never swallows the existing
     * text layer and reports failure; clean `MIXED` pages preserve original text verbatim and
     * append only non-duplicate incremental OCR lines flagged for proofreading.
     */
    private fun reconcileOcrWithExistingText(
        existingText: String,
        current: DistillMaterialPageEntity,
        extraction: PageOcrExtraction,
    ): ExistingTextOcrOutcome {
        val ocrLines = if (extraction.text.isEmpty()) emptyList() else extraction.text.split('\n')
        val ocrNorm = normalizeForComparison(extraction.text)
        if (extraction.text.isBlank() || ocrNorm.isEmpty()) {
            return ExistingTextOcrOutcome.FailedPreserve(
                "OCR returned empty text; existing PDF text layer preserved for proofreading",
            )
        }

        val existingStats = analyzeExistingText(existingText)
        val existingNorm = normalizeForComparison(existingText)
        val ocrGarbled = countGarbledChars(extraction.text)
        val ocrLowConfSet = extraction.lowConfidenceLines.toHashSet()
        val lowConfidenceLineRatio = if (ocrLines.isEmpty()) {
            1f
        } else {
            ocrLowConfSet.size.toFloat() / ocrLines.size.toFloat()
        }

        if (existingStats.isGarbled) {
            val minRequiredChars = (existingNorm.length * 0.55f).roundToInt().coerceAtLeast(1)
            val degraded = ocrNorm.length < minRequiredChars ||
                ocrGarbled >= existingStats.garbledChars ||
                (ocrLines.isNotEmpty() && ocrLowConfSet.size >= ocrLines.size && ocrNorm.length < existingNorm.length)
            if (degraded) {
                return ExistingTextOcrOutcome.FailedPreserve(
                    "OCR output degraded compared to existing text; existing text preserved for proofreading",
                )
            }
            return ExistingTextOcrOutcome.Save(
                text = extraction.text,
                lowConfidenceLinesJson = JsonInstant.encodeToString(extraction.lowConfidenceLines),
                boxes = extraction.boxes,
            )
        }

        if (existingNorm.isNotEmpty()) {
            val ocrIndex = buildComparisonIndex(ocrNorm)
            val existingCoverage = ocrIndex.coverageOf(existingNorm)
            val isSubstantialConfidentScan = ocrNorm.length >= maxOf(12, existingNorm.length * 2) &&
                lowConfidenceLineRatio < 0.50f
            val degraded = if (existingNorm.length >= 10) {
                (ocrNorm.length < existingNorm.length * 0.65f && existingCoverage < 0.70f) ||
                    (existingCoverage < 0.55f && !isSubstantialConfidentScan) ||
                    (ocrLowConfSet.size >= ocrLines.size && existingCoverage < 0.70f)
            } else {
                (ocrNorm.length < existingNorm.length && existingCoverage < 0.60f) ||
                    (existingCoverage < 0.50f && !isSubstantialConfidentScan)
            }
            if (degraded) {
                return ExistingTextOcrOutcome.FailedPreserve(
                    "OCR output degraded compared to existing PDF text layer; original text preserved for proofreading",
                )
            }
        }

        val existingIndex = buildComparisonIndex(existingNorm)
        val incrementalEntries = ArrayList<Pair<Int, String>>()
        for ((origIdx, rawLine) in ocrLines.withIndex()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue
            val lineNorm = normalizeForComparison(trimmed)
            if (lineNorm.isEmpty()) continue
            val isLowConf = origIdx in ocrLowConfSet
            if (lineNorm.length == 1 && (lineNorm[0].code <= 0x7F || isLowConf)) continue
            if (existingNorm.isNotEmpty() && existingIndex.coverageOf(lineNorm) >= 0.60f) continue
            incrementalEntries.add(origIdx to trimmed)
        }

        if (existingNorm.isEmpty() && incrementalEntries.isEmpty()) {
            return ExistingTextOcrOutcome.FailedPreserve(
                "OCR returned no usable incremental text; existing PDF text layer preserved for proofreading",
            )
        }

        val existingLineCount = existingText.count { it == '\n' } + 1
        if (incrementalEntries.isEmpty()) {
            val lowLinesJson = if (current.status == DistillMaterialPageStatus.RECOGNIZED) {
                current.lowConfidenceLinesJson
            } else {
                "[]"
            }
            return ExistingTextOcrOutcome.Save(
                text = existingText,
                lowConfidenceLinesJson = lowLinesJson,
                boxes = emptyList(),
            )
        }

        val mergedText = buildString(existingText.length + 2 + incrementalEntries.sumOf { it.second.length + 1 }) {
            append(existingText)
            append("\n\n")
            incrementalEntries.forEachIndexed { idx, (_, line) ->
                if (idx > 0) append('\n')
                append(line)
            }
        }
        val origToMerged = HashMap<Int, Int>(incrementalEntries.size)
        val mergedLowLines = ArrayList<Int>(incrementalEntries.size)
        if (current.status == DistillMaterialPageStatus.RECOGNIZED) {
            for (prevIdx in decodeIntList(current.lowConfidenceLinesJson)) {
                if (prevIdx in 0 until existingLineCount) mergedLowLines.add(prevIdx)
            }
        }
        incrementalEntries.forEachIndexed { idx, (origIdx, _) ->
            val mergedIdx = existingLineCount + 1 + idx
            origToMerged[origIdx] = mergedIdx
            mergedLowLines.add(mergedIdx)
        }
        val mergedBoxes = extraction.boxes.mapNotNull { box ->
            origToMerged[box.lineIndex]?.let { mappedLine -> box.copy(lineIndex = mappedLine) }
        }
        return ExistingTextOcrOutcome.Save(
            text = mergedText,
            lowConfidenceLinesJson = JsonInstant.encodeToString(mergedLowLines.distinct().sorted()),
            boxes = mergedBoxes,
        )
    }

    private fun analyzeExistingText(text: String): ExistingTextStats {
        var usable = 0
        var garbled = 0
        for (ch in text) {
            if (ch.isWhitespace()) continue
            if (isGarbledChar(ch)) garbled++ else usable++
        }
        val total = (usable + garbled).coerceAtLeast(1)
        val isGarbled = garbled >= 3 && garbled.toFloat() / total.toFloat() >= 0.12f
        return ExistingTextStats(garbledChars = garbled, isGarbled = isGarbled)
    }

    private fun countGarbledChars(text: String): Int {
        var count = 0
        for (ch in text) {
            if (isGarbledChar(ch)) count++
        }
        return count
    }

    private fun isGarbledChar(ch: Char): Boolean {
        val code = ch.code
        return ch == '\uFFFD' ||
            code in 0xE000..0xF8FF ||
            (code < 0x20 && ch != '\n' && ch != '\t') ||
            code == 0x7F
    }

    private fun isComparableContentChar(ch: Char): Boolean {
        if (ch.isWhitespace() || isGarbledChar(ch)) return false
        return Character.isLetterOrDigit(ch) ||
            ch.code in 0x2E80..0x9FFF ||
            ch.code in 0xF900..0xFAFF ||
            ch.isSurrogate()
    }

    private fun normalizeForComparison(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            if (!isComparableContentChar(ch)) continue
            val folded = when (ch.code) {
                in 0xFF10..0xFF19 -> (ch.code - 0xFF10 + '0'.code).toChar()
                in 0xFF21..0xFF3A -> (ch.code - 0xFF21 + 'a'.code).toChar()
                in 0xFF41..0xFF5A -> (ch.code - 0xFF41 + 'a'.code).toChar()
                else -> ch.lowercaseChar()
            }
            sb.append(folded)
        }
        return sb.toString()
    }

    private fun buildComparisonIndex(text: String): ComparisonTextIndex {
        val len = text.length
        val bigrams = HashSet<Int>(len)
        for (i in 0 until len - 1) {
            val c0 = text[i]
            val c1 = text[i + 1]
            if (c0.code > 0x7F || c1.code > 0x7F) {
                bigrams.add((c0.code shl 16) or c1.code)
            }
        }
        val fourGrams = HashSet<Long>(len)
        if (len >= 4) {
            for (i in 0 until len - 3) {
                val c0 = text[i]
                val c1 = text[i + 1]
                val c2 = text[i + 2]
                val c3 = text[i + 3]
                if (c0.code <= 0x7F && c1.code <= 0x7F && c2.code <= 0x7F && c3.code <= 0x7F) {
                    fourGrams.add(
                        (c0.code.toLong() shl 48) or
                            (c1.code.toLong() shl 32) or
                            (c2.code.toLong() shl 16) or
                            c3.code.toLong(),
                    )
                }
            }
        }
        return ComparisonTextIndex(text, bigrams, fourGrams)
    }

    private suspend fun persistPageFailure(
        materialId: String,
        pageNumber: Int,
        expectedPageRevision: Long,
        includeCorrected: Boolean,
        errorMessage: String,
    ) {
        database.withTransaction {
            val current = dao.getMaterialPage(materialId, pageNumber) ?: return@withTransaction
            if (current.status == DistillMaterialPageStatus.CORRECTED && !includeCorrected) return@withTransaction
            if (current.revision != expectedPageRevision) return@withTransaction
            dao.upsertMaterialPage(
                current.copy(
                    status = DistillMaterialPageStatus.FAILED,
                    errorMessage = errorMessage,
                    updatedAt = clock(),
                ),
            )
        }
    }

    private suspend fun flushRecognizedPagesWithRetry(materialId: String) {
        materialMutex(materialId).withLock {
            repeat(AUTO_FLUSH_MAX_ATTEMPTS) {
                when (rebuildMaterialTextLocked(materialId, baseRevision = null)) {
                    is DistillPdfRebuildResult.Updated,
                    is DistillPdfRebuildResult.NoChanges,
                    is DistillPdfRebuildResult.NotFound,
                    is DistillPdfRebuildResult.Rejected,
                        -> return@withLock
                    is DistillPdfRebuildResult.Conflict -> Unit
                }
            }
        }
    }

    // ---- Incremental page-anchored text rebuild & section remapping ----

    private suspend fun applyProofreadViaRebuild(
        row: DistillMaterialEntity,
        oldText: String,
        allPages: List<DistillMaterialPageEntity>,
        targetPage: DistillMaterialPageEntity,
        targetStatus: String,
        normalizedText: String,
        baseRevision: Long,
    ): DistillPdfProofreadResult {
        val oldSections = dao.listMaterialSections(row.id).map { it.section }
        val overrides = mapOf(
            targetPage.pageNumber to PageTextOverride(
                status = targetStatus,
                text = normalizedText,
            ),
        )
        val plan = computeTextRebuild(
            oldText = oldText,
            oldSections = oldSections,
            pages = allPages,
            overrides = overrides,
        )

        val now = clock()
        if (!plan.hasTextChanges) {
            // Text itself did not change (e.g. user confirmed OCR text without edits -> mark corrected).
            val updatedPageEntity = database.withTransaction {
                val latestRow = dao.getMaterial(row.id) ?: return@withTransaction null
                if (latestRow.revision != baseRevision) return@withTransaction null
                val latestPage = dao.getMaterialPage(row.id, targetPage.pageNumber) ?: return@withTransaction null
                if (latestPage.revision != targetPage.revision) return@withTransaction null
                val nextPage = latestPage.copy(
                    status = targetStatus,
                    text = normalizedText,
                    lowConfidenceLinesJson = "[]",
                    startOffset = plan.pageAnchors[targetPage.pageNumber]?.first ?: latestPage.startOffset,
                    endOffset = plan.pageAnchors[targetPage.pageNumber]?.second ?: latestPage.endOffset,
                    errorMessage = null,
                    revision = latestPage.revision + 1L,
                    updatedAt = now,
                )
                dao.upsertMaterialPage(nextPage)
                dao.updateMaterial(latestRow.copy(revision = latestRow.revision + 1L, updatedAt = now))
                nextPage
            }
            if (updatedPageEntity == null) {
                val currentMaterial = materials.get(row.id)
                    ?: return DistillPdfProofreadResult.NotFound(row.id)
                val latestRow = dao.getMaterial(row.id) ?: row
                return DistillPdfProofreadResult.Conflict(
                    errorCode = DistillPdfErrorCodes.REVISION_CONFLICT,
                    currentMaterial = currentMaterial,
                    currentPage = materials.getPage(row.id, targetPage.pageNumber),
                    state = buildStateLocked(latestRow, dao.listMaterialPages(row.id)),
                )
            }
            clearLineBoxes(row.id, targetPage.pageNumber)
            val updatedMaterial = materials.get(row.id) ?: return DistillPdfProofreadResult.NotFound(row.id)
            val updatedRow = dao.getMaterial(row.id) ?: row
            return DistillPdfProofreadResult.Updated(
                material = updatedMaterial,
                page = toMaterialPage(updatedPageEntity),
                state = buildStateLocked(updatedRow, dao.listMaterialPages(row.id)),
            )
        }

        val replaceResult = materials.replaceText(
            materialId = row.id,
            baseRevision = baseRevision,
            text = plan.newText,
            sections = plan.sections,
            replacements = plan.replacements,
        )
        return when (replaceResult) {
            is DistillMaterialResult.Updated -> {
                val updatedTargetPage = commitRebuiltPageAnchors(
                    materialId = row.id,
                    expectedMaterialRevision = replaceResult.material.revision,
                    expectedPages = allPages,
                    anchors = plan.pageAnchors,
                    proofreadPageNumber = targetPage.pageNumber,
                    proofreadStatus = targetStatus,
                    proofreadText = normalizedText,
                    now = now,
                )
                clearLineBoxes(row.id, targetPage.pageNumber)
                val updatedRow = dao.getMaterial(row.id) ?: row
                val refreshedMaterial = materials.get(row.id) ?: replaceResult.material
                val state = buildStateLocked(updatedRow, dao.listMaterialPages(row.id))
                DistillPdfProofreadResult.Updated(
                    material = refreshedMaterial,
                    page = updatedTargetPage ?: toMaterialPage(targetPage),
                    state = state,
                )
            }
            is DistillMaterialResult.Conflict -> {
                val latestRow = dao.getMaterial(row.id) ?: row
                val latestPages = dao.listMaterialPages(row.id)
                DistillPdfProofreadResult.Conflict(
                    errorCode = DistillPdfErrorCodes.REVISION_CONFLICT,
                    currentMaterial = replaceResult.current,
                    currentPage = latestPages.firstOrNull { it.pageNumber == targetPage.pageNumber }?.let(::toMaterialPage),
                    state = buildStateLocked(latestRow, latestPages),
                )
            }
            DistillMaterialResult.NotFound -> DistillPdfProofreadResult.NotFound(row.id)
        }
    }

    private suspend fun rebuildMaterialTextInternal(
        materialId: String,
        baseRevision: Long?,
    ): DistillPdfRebuildResult = materialMutex(materialId).withLock {
        rebuildMaterialTextLocked(materialId, baseRevision)
    }

    private suspend fun rebuildMaterialTextLocked(
        materialId: String,
        baseRevision: Long?,
    ): DistillPdfRebuildResult {
        val row = dao.getMaterial(materialId)
            ?: return DistillPdfRebuildResult.NotFound(materialId)
        if (!row.format.equals(PDF_FORMAT, ignoreCase = true)) {
            return DistillPdfRebuildResult.Rejected(
                errorCode = DistillPdfErrorCodes.NOT_PDF_MATERIAL,
                message = "Material is not a PDF",
            )
        }
        val expectedRevision = baseRevision ?: row.revision
        if (row.revision != expectedRevision) {
            val currentMaterial = materials.get(materialId)
                ?: return DistillPdfRebuildResult.NotFound(materialId)
            return DistillPdfRebuildResult.Conflict(
                errorCode = DistillPdfErrorCodes.REVISION_CONFLICT,
                currentMaterial = currentMaterial,
                state = buildStateLocked(row, dao.listMaterialPages(materialId)),
            )
        }

        val allPages = dao.listMaterialPages(materialId)
        val oldText = readFullMaterialText(row)
            ?: return DistillPdfRebuildResult.Rejected(
                errorCode = DistillPdfErrorCodes.TEXT_UNAVAILABLE,
                message = "Material text file is unavailable on this device",
            )
        val oldSections = dao.listMaterialSections(materialId).map { it.section }
        val plan = computeTextRebuild(
            oldText = oldText,
            oldSections = oldSections,
            pages = allPages,
            overrides = emptyMap(),
        )

        if (!plan.hasTextChanges) {
            val currentMaterial = materials.get(materialId)
                ?: return DistillPdfRebuildResult.NotFound(materialId)
            return DistillPdfRebuildResult.NoChanges(
                material = currentMaterial,
                state = buildStateLocked(row, allPages),
            )
        }

        val replaceResult = materials.replaceText(
            materialId = materialId,
            baseRevision = expectedRevision,
            text = plan.newText,
            sections = plan.sections,
            replacements = plan.replacements,
        )
        return when (replaceResult) {
            is DistillMaterialResult.Updated -> {
                commitRebuiltPageAnchors(
                    materialId = materialId,
                    expectedMaterialRevision = replaceResult.material.revision,
                    expectedPages = allPages,
                    anchors = plan.pageAnchors,
                    proofreadPageNumber = null,
                    proofreadStatus = null,
                    proofreadText = null,
                    now = clock(),
                )
                bumpStateVersion()
                val updatedRow = dao.getMaterial(materialId) ?: row
                val refreshedMaterial = materials.get(materialId) ?: replaceResult.material
                DistillPdfRebuildResult.Updated(
                    material = refreshedMaterial,
                    state = buildStateLocked(updatedRow, dao.listMaterialPages(materialId)),
                    appliedPages = plan.appliedPageCount,
                )
            }
            is DistillMaterialResult.Conflict -> {
                val latestRow = dao.getMaterial(materialId) ?: row
                DistillPdfRebuildResult.Conflict(
                    errorCode = DistillPdfErrorCodes.REVISION_CONFLICT,
                    currentMaterial = replaceResult.current,
                    state = buildStateLocked(latestRow, dao.listMaterialPages(materialId)),
                )
            }
            DistillMaterialResult.NotFound -> DistillPdfRebuildResult.NotFound(materialId)
        }
    }

    private suspend fun commitRebuiltPageAnchors(
        materialId: String,
        expectedMaterialRevision: Long,
        expectedPages: List<DistillMaterialPageEntity>,
        anchors: Map<Int, Pair<Int, Int>>,
        proofreadPageNumber: Int?,
        proofreadStatus: String?,
        proofreadText: String?,
        now: Long,
    ): DistillMaterialPage? = database.withTransaction {
        val sameRevision = dao.getMaterial(materialId)?.revision == expectedMaterialRevision
        val currentPages = dao.listMaterialPages(materialId)
        val expectedByPage = expectedPages.associateBy { it.pageNumber }
        var updatedProofread: DistillMaterialPageEntity? = null
        val toWrite = ArrayList<DistillMaterialPageEntity>(currentPages.size)
        for (current in currentPages) {
            val anchor = anchors[current.pageNumber]
            if (current.pageNumber == proofreadPageNumber && proofreadStatus != null && proofreadText != null) {
                val next = current.copy(
                    status = proofreadStatus,
                    text = proofreadText,
                    lowConfidenceLinesJson = "[]",
                    startOffset = anchor?.first ?: current.startOffset,
                    endOffset = anchor?.second ?: current.endOffset,
                    errorMessage = null,
                    revision = current.revision + 1L,
                    updatedAt = now,
                )
                updatedProofread = next
                toWrite.add(next)
            } else if (anchor != null && (current.startOffset != anchor.first || current.endOffset != anchor.second)) {
                // Only update anchors; never overwrite concurrent text/status updates on sibling pages.
                val prev = expectedByPage[current.pageNumber]
                if (sameRevision || prev == null || (current.startOffset == prev.startOffset && current.endOffset == prev.endOffset)) {
                    toWrite.add(
                        current.copy(
                            startOffset = anchor.first,
                            endOffset = anchor.second,
                        ),
                    )
                }
            }
        }
        if (toWrite.isNotEmpty()) {
            dao.upsertMaterialPages(toWrite)
        }
        updatedProofread?.let(::toMaterialPage)
    }

    // ---- Pure single-pass text rebuild & section coordinate remapping ----

    private data class PageTextOverride(
        val status: String,
        val text: String,
    )

    private data class EditSpan(
        val pageNumber: Int,
        val oldStart: Int,
        val oldEnd: Int,
        val newStart: Int,
        val newEnd: Int,
        val oldSlice: String,
        val newSlice: String,
    )

    private data class TextRebuildPlan(
        val hasTextChanges: Boolean,
        val appliedPageCount: Int,
        val newText: String,
        val sections: List<DistillMaterialSection>,
        val replacements: List<DistillTextReplacement>,
        val pageAnchors: Map<Int, Pair<Int, Int>>,
    )

    private fun computeTextRebuild(
        oldText: String,
        oldSections: List<DistillMaterialSection>,
        pages: List<DistillMaterialPageEntity>,
        overrides: Map<Int, PageTextOverride>,
    ): TextRebuildPlan {
        if (pages.isEmpty()) {
            return TextRebuildPlan(
                hasTextChanges = false,
                appliedPageCount = 0,
                newText = oldText,
                sections = oldSections,
                replacements = emptyList(),
                pageAnchors = emptyMap(),
            )
        }

        val sortedPages = pages.sortedBy { it.pageNumber }
        val validAnchored = BooleanArray(sortedPages.size)
        var lastAnchoredEnd = 0
        for (i in sortedPages.indices) {
            val p = sortedPages[i]
            val ok = p.startOffset in lastAnchoredEnd..oldText.length &&
                p.endOffset in p.startOffset..oldText.length
            validAnchored[i] = ok
            if (ok) {
                lastAnchoredEnd = p.endOffset
            }
        }

        // Resolve insertion anchors for any unanchored page based on neighboring anchored pages.
        val resolvedStarts = IntArray(sortedPages.size)
        val resolvedEnds = IntArray(sortedPages.size)
        for (i in sortedPages.indices) {
            val p = sortedPages[i]
            if (validAnchored[i]) {
                resolvedStarts[i] = p.startOffset
                resolvedEnds[i] = p.endOffset
            } else {
                var pos: Int? = null
                for (prev in i - 1 downTo 0) {
                    if (validAnchored[prev]) {
                        pos = sortedPages[prev].endOffset
                        break
                    }
                }
                if (pos == null) {
                    for (next in i + 1 until sortedPages.size) {
                        if (validAnchored[next]) {
                            pos = sortedPages[next].startOffset
                            break
                        }
                    }
                }
                val anchor = pos ?: oldText.length
                resolvedStarts[i] = anchor
                resolvedEnds[i] = anchor
            }
        }

        val desiredTexts = arrayOfNulls<String>(sortedPages.size)
        val pageNeedsChange = BooleanArray(sortedPages.size)
        var appliedCount = 0
        for (i in sortedPages.indices) {
            val p = sortedPages[i]
            val override = overrides[p.pageNumber]
            val effStatus = override?.status ?: p.status
            val effText = override?.text ?: p.text
            val desired: String? = when (effStatus) {
                DistillMaterialPageStatus.RECOGNIZED,
                DistillMaterialPageStatus.CORRECTED,
                    -> effText
                DistillMaterialPageStatus.SKIPPED -> ""
                else -> null
            }
            desiredTexts[i] = desired
            if (desired != null) {
                val aStart = resolvedStarts[i]
                val aEnd = resolvedEnds[i]
                val currentSlice = if (aStart < aEnd) oldText.substring(aStart, aEnd) else ""
                if (currentSlice != desired) {
                    pageNeedsChange[i] = true
                    appliedCount++
                }
            }
        }

        if (appliedCount == 0) {
            val anchors = LinkedHashMap<Int, Pair<Int, Int>>(sortedPages.size)
            for (i in sortedPages.indices) {
                anchors[sortedPages[i].pageNumber] = resolvedStarts[i] to resolvedEnds[i]
            }
            return TextRebuildPlan(
                hasTextChanges = false,
                appliedPageCount = 0,
                newText = oldText,
                sections = oldSections,
                replacements = emptyList(),
                pageAnchors = anchors,
            )
        }

        val sb = StringBuilder(oldText.length + appliedCount * 512)
        val oldPageAnchors = LinkedHashMap<Int, Pair<Int, Int>>(sortedPages.size)
        for (i in sortedPages.indices) {
            oldPageAnchors[sortedPages[i].pageNumber] = resolvedStarts[i] to resolvedEnds[i]
        }
        val pageAnchors = LinkedHashMap<Int, Pair<Int, Int>>(sortedPages.size)
        val pendingEmptyPages = ArrayList<Int>()
        val edits = ArrayList<EditSpan>()
        var oldCursor = 0

        fun flushPendingEmpty(anchor: Int) {
            if (pendingEmptyPages.isEmpty()) return
            for (emptyPage in pendingEmptyPages) {
                pageAnchors[emptyPage] = anchor to anchor
            }
            pendingEmptyPages.clear()
        }

        for (i in sortedPages.indices) {
            val p = sortedPages[i]
            val aStart = resolvedStarts[i]
            val aEnd = resolvedEnds[i]

            if (aStart > oldCursor) {
                flushPendingEmpty(sb.length)
                sb.append(oldText, oldCursor, aStart)
                oldCursor = aStart
            }

            if (!pageNeedsChange[i]) {
                if (aEnd > oldCursor) {
                    val newStart = sb.length
                    flushPendingEmpty(newStart)
                    sb.append(oldText, oldCursor, aEnd)
                    oldCursor = aEnd
                    pageAnchors[p.pageNumber] = newStart to sb.length
                } else {
                    pendingEmptyPages.add(p.pageNumber)
                }
                continue
            }

            val desired = desiredTexts[i].orEmpty()
            var editOldStart = oldCursor
            var editOldEnd = maxOf(oldCursor, aEnd)
            var editNewStart = sb.length

            if (desired.isNotEmpty()) {
                if (sb.isNotEmpty() && sb[sb.length - 1] != '\n') {
                    sb.append("\n\n")
                }
                val pageNewStart = sb.length
                flushPendingEmpty(pageNewStart)
                sb.append(desired)
                val pageNewEnd = sb.length
                pageAnchors[p.pageNumber] = pageNewStart to pageNewEnd
                oldCursor = editOldEnd

                if (needsTrailingSeparatorAfterInsert(
                        index = i,
                        anchor = editOldEnd,
                        oldText = oldText,
                        resolvedStarts = resolvedStarts,
                        resolvedEnds = resolvedEnds,
                        pageNeedsChange = pageNeedsChange,
                        desiredTexts = desiredTexts,
                    )
                ) {
                    val singleNewlineBefore = editNewStart > 0 &&
                        sb[editNewStart - 1] == '\n' &&
                        (editNewStart < 2 || sb[editNewStart - 2] != '\n')
                    sb.append(if (singleNewlineBefore) "\n" else "\n\n")
                }
            } else {
                // Emptying/skipping a page: collapse duplicate or dangling separator left behind.
                oldCursor = editOldEnd
                if (sb.isEmpty()) {
                    var consumed = 0
                    while (oldCursor < oldText.length && oldText[oldCursor] == '\n' && consumed < 2) {
                        oldCursor++
                        consumed++
                    }
                    editOldEnd = oldCursor
                } else if (oldCursor < oldText.length && sb[sb.length - 1] == '\n') {
                    var consumed = 0
                    while (oldCursor < oldText.length && oldText[oldCursor] == '\n' && consumed < 2) {
                        oldCursor++
                        consumed++
                    }
                    editOldEnd = oldCursor
                } else if (oldCursor == oldText.length) {
                    val minAllowedStart = maxOf(
                        edits.lastOrNull()?.oldEnd ?: 0,
                        if (i > 0) resolvedEnds[i - 1] else 0,
                    )
                    var trimmed = 0
                    while (editOldStart > minAllowedStart &&
                        sb.isNotEmpty() &&
                        sb[sb.length - 1] == '\n' &&
                        oldText[editOldStart - 1] == '\n' &&
                        trimmed < 2
                    ) {
                        editOldStart--
                        editNewStart--
                        sb.setLength(sb.length - 1)
                        trimmed++
                    }
                }
                pendingEmptyPages.add(p.pageNumber)
            }

            edits.add(
                EditSpan(
                    pageNumber = p.pageNumber,
                    oldStart = editOldStart,
                    oldEnd = editOldEnd,
                    newStart = editNewStart,
                    newEnd = sb.length,
                    oldSlice = oldText.substring(editOldStart, editOldEnd),
                    newSlice = sb.substring(editNewStart, sb.length),
                ),
            )
        }

        flushPendingEmpty(sb.length)
        if (oldCursor < oldText.length) {
            sb.append(oldText, oldCursor, oldText.length)
        }

        val newText = sb.toString()
        val mergedReplacements = mergeReplacements(edits)
        val remappedSections = remapSections(
            oldText = oldText,
            newText = newText,
            oldSections = oldSections,
            oldPageAnchors = oldPageAnchors,
            newPageAnchors = pageAnchors,
            edits = edits,
        )

        return TextRebuildPlan(
            hasTextChanges = newText != oldText,
            appliedPageCount = appliedCount,
            newText = newText,
            sections = remappedSections,
            replacements = mergedReplacements,
            pageAnchors = pageAnchors,
        )
    }

    private fun needsTrailingSeparatorAfterInsert(
        index: Int,
        anchor: Int,
        oldText: String,
        resolvedStarts: IntArray,
        resolvedEnds: IntArray,
        pageNeedsChange: BooleanArray,
        desiredTexts: Array<String?>,
    ): Boolean {
        var cursor = anchor
        var j = index + 1
        while (j < resolvedStarts.size && resolvedStarts[j] <= cursor) {
            if (pageNeedsChange[j]) {
                if (!desiredTexts[j].isNullOrEmpty()) {
                    // Subsequent changing page at this position will insert its own leading separator.
                    return false
                }
                if (resolvedEnds[j] > cursor) {
                    cursor = resolvedEnds[j]
                }
            } else if (resolvedEnds[j] > cursor) {
                return cursor < oldText.length && oldText[cursor] != '\n'
            }
            j++
        }
        return cursor < oldText.length && oldText[cursor] != '\n'
    }

    private fun mergeReplacements(edits: List<EditSpan>): List<DistillTextReplacement> {
        if (edits.isEmpty()) return emptyList()
        val merged = ArrayList<DistillTextReplacement>(edits.size)
        for (edit in edits) {
            val newLen = edit.newEnd - edit.newStart
            val last = merged.lastOrNull()
            if (last != null && last.end == edit.oldStart) {
                merged[merged.lastIndex] = DistillTextReplacement(
                    start = last.start,
                    end = edit.oldEnd,
                    newLength = last.newLength + newLen,
                )
            } else {
                merged.add(
                    DistillTextReplacement(
                        start = edit.oldStart,
                        end = edit.oldEnd,
                        newLength = newLen,
                    ),
                )
            }
        }
        return merged
    }

    /**
     * Remaps section boundaries across multi-page replacements while preserving every section's
     * title, level, supplement flag, selected state, and PDF starting page. Sections carrying
     * [DistillMaterialSection.startPage] expand onto their original page anchors across partial/resumed
     * OCR runs; manual splits (which clear `startPage`) and legacy rows fall back to offset mapping
     * with common prefix/suffix anchoring inside edited pages.
     */
    private fun remapSections(
        oldText: String,
        newText: String,
        oldSections: List<DistillMaterialSection>,
        oldPageAnchors: LinkedHashMap<Int, Pair<Int, Int>>,
        newPageAnchors: Map<Int, Pair<Int, Int>>,
        edits: List<EditSpan>,
    ): List<DistillMaterialSection> {
        if (newText.isEmpty()) {
            return oldSections.map { it.copy(start = 0, end = 0, preview = "", tokens = 0) }
        }
        if (oldSections.isEmpty()) {
            return listOf(
                DistillMaterialSection(
                    title = "",
                    preview = "",
                    level = 1,
                    start = 0,
                    end = newText.length,
                    tokens = 0,
                    supplement = false,
                    selected = true,
                ),
            )
        }

        fun mapBoundary(pos: Int, startPage: Int?): Int {
            var delta = 0
            for (edit in edits) {
                if (edit.oldEnd < pos) {
                    delta += (edit.newEnd - edit.newStart) - (edit.oldEnd - edit.oldStart)
                } else if (edit.oldStart > pos) {
                    break
                } else if (edit.oldStart == edit.oldEnd && edit.oldStart == pos) {
                    if (startPage != null && edit.pageNumber >= startPage) {
                        return newPageAnchors[edit.pageNumber]?.first ?: (pos + delta).coerceIn(0, newText.length)
                    }
                    delta += (edit.newEnd - edit.newStart)
                } else if (pos == edit.oldStart) {
                    return edit.newStart
                } else if (pos == edit.oldEnd) {
                    delta += (edit.newEnd - edit.newStart) - (edit.oldEnd - edit.oldStart)
                } else {
                    // Strictly inside a replaced non-empty page span: preserve local offset via common prefix/suffix.
                    return mapLocalOffsetInsideEdit(pos, edit)
                }
            }
            return (pos + delta).coerceIn(0, newText.length)
        }

        val orderedOldPages = oldPageAnchors.entries.toList()

        fun mapSectionStart(sec: DistillMaterialSection): Int {
            val pos = sec.start.coerceIn(0, oldText.length)
            val sp = sec.startPage?.takeIf { it > 0 }
            if (sp != null) {
                val oldAnchor = oldPageAnchors[sp]
                val newAnchor = newPageAnchors[sp]
                if (oldAnchor != null && newAnchor != null) {
                    if (pos == oldAnchor.first || sec.start == sec.end) {
                        return newAnchor.first
                    }
                } else {
                    val firstGe = orderedOldPages.firstOrNull { (pageNum, anchor) ->
                        pageNum >= sp && (anchor.first == pos || (sec.start == sec.end && oldText.isEmpty()))
                    }
                    if (firstGe != null) {
                        newPageAnchors[firstGe.key]?.let { return it.first }
                    }
                }
            }
            return mapBoundary(pos, sp)
        }

        val newStarts = IntArray(oldSections.size)
        newStarts[0] = 0
        for (index in 1 until oldSections.size) {
            val rawStart = mapSectionStart(oldSections[index])
            newStarts[index] = DistillEditing.snapSurrogateOffset(
                newText,
                rawStart.coerceIn(newStarts[index - 1], newText.length),
            )
        }
        return oldSections.mapIndexed { index, sec ->
            val start = newStarts[index]
            val end = if (index == oldSections.lastIndex) newText.length else newStarts[index + 1]
            sec.copy(start = start, end = end)
        }
    }

    private fun mapLocalOffsetInsideEdit(pos: Int, edit: EditSpan): Int {
        val oldSlice = edit.oldSlice
        val newSlice = edit.newSlice
        val local = (pos - edit.oldStart).coerceIn(0, oldSlice.length)
        val minLen = minOf(oldSlice.length, newSlice.length)

        var prefix = 0
        while (prefix < minLen && oldSlice[prefix] == newSlice[prefix]) {
            prefix++
        }
        if (local <= prefix) {
            return (edit.newStart + local).coerceIn(edit.newStart, edit.newEnd)
        }

        var suffix = 0
        val maxSuffix = minLen - prefix
        while (suffix < maxSuffix &&
            oldSlice[oldSlice.length - 1 - suffix] == newSlice[newSlice.length - 1 - suffix]
        ) {
            suffix++
        }
        val oldSuffixStart = oldSlice.length - suffix
        val newSuffixStart = newSlice.length - suffix
        if (local >= oldSuffixStart) {
            val tailOffset = oldSlice.length - local
            return (edit.newEnd - tailOffset).coerceIn(edit.newStart, edit.newEnd)
        }

        val oldMiddle = (oldSuffixStart - prefix).coerceAtLeast(1)
        val newMiddle = (newSuffixStart - prefix).coerceAtLeast(0)
        val ratio = (local - prefix).toDouble() / oldMiddle.toDouble()
        val mappedLocal = prefix + (ratio * newMiddle).roundToInt()
        return (edit.newStart + mappedLocal).coerceIn(edit.newStart, edit.newEnd)
    }

    private fun canSpliceDirectlyWithoutSeparatorPadding(
        oldText: String,
        pStart: Int,
        pEnd: Int,
        newPageText: String,
    ): Boolean {
        if (pStart < pEnd && newPageText.isNotEmpty()) return true
        if (oldText.isEmpty()) return true
        if (newPageText.isEmpty()) return pStart == pEnd
        val beforeOk = pStart == 0 || oldText[pStart - 1] == '\n'
        val afterOk = pEnd == oldText.length || oldText[pEnd] == '\n'
        return beforeOk && afterOk
    }

    // ---- OCR line extraction & low-confidence detection ----

    private data class PageOcrExtraction(
        val text: String,
        val lowConfidenceLines: List<Int>,
        val boxes: List<DistillPdfLineBox>,
    )

    private fun extractOcrLines(
        result: OcrRecognitionResult,
        bitmapWidth: Int,
        bitmapHeight: Int,
        threshold: Float,
    ): PageOcrExtraction {
        val sorted = BoxSorter.sortBlocks(result.blocks).filter { it.text.isNotBlank() }
        if (sorted.isEmpty()) {
            return PageOcrExtraction(text = "", lowConfidenceLines = emptyList(), boxes = emptyList())
        }

        val groupedLines = ArrayList<MutableList<OcrTextBlock>>()
        var currentLine = mutableListOf(sorted[0])
        groupedLines.add(currentLine)
        for (i in 1 until sorted.size) {
            val curr = sorted[i]
            if (isSameOcrRow(currentLine.last(), curr)) {
                currentLine.add(curr)
            } else {
                currentLine = mutableListOf(curr)
                groupedLines.add(currentLine)
            }
        }

        val safeW = bitmapWidth.coerceAtLeast(1).toFloat()
        val safeH = bitmapHeight.coerceAtLeast(1).toFloat()
        val sb = StringBuilder()
        val lowLines = ArrayList<Int>()
        val lowBoxes = ArrayList<DistillPdfLineBox>()

        for (lineIndex in groupedLines.indices) {
            val lineBlocks = groupedLines[lineIndex]
            if (lineIndex > 0) sb.append('\n')
            for (bIdx in lineBlocks.indices) {
                if (bIdx > 0) sb.append(' ')
                sb.append(lineBlocks[bIdx].text.trim())
            }
            val minConfidence = lineBlocks.minOf { it.confidence }
            if (minConfidence < threshold) {
                lowLines.add(lineIndex)
                val left = (lineBlocks.minOf { it.left } / safeW).coerceIn(0f, 1f)
                val top = (lineBlocks.minOf { it.top } / safeH).coerceIn(0f, 1f)
                val right = (lineBlocks.maxOf { it.right } / safeW).coerceIn(left, 1f)
                val bottom = (lineBlocks.maxOf { it.bottom } / safeH).coerceIn(top, 1f)
                lowBoxes.add(
                    DistillPdfLineBox(
                        lineIndex = lineIndex,
                        confidence = minConfidence,
                        left = left,
                        top = top,
                        right = right,
                        bottom = bottom,
                    ),
                )
            }
        }

        return PageOcrExtraction(
            text = sb.toString(),
            lowConfidenceLines = lowLines,
            boxes = lowBoxes,
        )
    }

    /** Matches [BoxSorter.joinOcrLines] row grouping so [DistillPdfLineBox.lineIndex] aligns 1:1 with lines. */
    private fun isSameOcrRow(prev: OcrTextBlock, next: OcrTextBlock): Boolean {
        if (next.left < prev.left) return false
        val prevH = prev.bottom - prev.top
        val nextH = next.bottom - next.top
        if (prevH <= 0f || nextH <= 0f) {
            return abs(next.top - prev.top) < BoxSorter.ROW_THRESHOLD_Y
        }
        val overlap = minOf(prev.bottom, next.bottom) - maxOf(prev.top, next.top)
        if (overlap <= 0f) return false
        val minH = minOf(prevH, nextH)
        val maxH = maxOf(prevH, nextH)
        val centerDiff = abs((prev.top + prev.bottom) * 0.5f - (next.top + next.bottom) * 0.5f)
        return overlap >= 0.45f * minH || centerDiff <= 0.5f * maxH
    }

    // ---- MuPDF helpers (controlled-size rendering & lazy scan bootstrap) ----

    private class PdfOpenException(
        val errorCode: String,
        message: String,
        cause: Throwable? = null,
    ) : Exception(message, cause)

    private class OriginalTooLargeException : Exception("PDF exceeds maximum allowed size")

    private data class RenderedPageBitmap(
        val bitmap: Bitmap,
        val pageWidthPt: Float,
        val pageHeightPt: Float,
    )

    private inline fun <T> withPdfDocument(file: File, block: (FitzDocument) -> T): T {
        val stream = try {
            FileStream(file, "r")
        } catch (t: Throwable) {
            throw PdfOpenException(DistillPdfErrorCodes.PDF_DAMAGED, "Cannot open PDF file", t)
        }
        var doc: FitzDocument? = null
        try {
            doc = try {
                FitzDocument.openDocument(stream, "application/pdf")
            } catch (t: Throwable) {
                throw PdfOpenException(DistillPdfErrorCodes.PDF_DAMAGED, "PDF file is damaged or unreadable", t)
            }
            if (doc.needsPassword()) {
                throw PdfOpenException(DistillPdfErrorCodes.PDF_ENCRYPTED, "PDF requires a password")
            }
            return block(doc)
        } finally {
            try {
                doc?.destroy()
            } catch (_: Throwable) {
            }
            try {
                stream.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun renderSinglePageBitmap(
        doc: FitzDocument,
        pageNumber: Int,
        maxWidth: Int,
        maxHeight: Int,
        maxPixels: Int,
    ): RenderedPageBitmap? {
        val page = doc.loadPage(pageNumber - 1)
        return try {
            val bounds = page.bounds
            val fit = computeFitDimensions(bounds, maxWidth, maxHeight, maxPixels) ?: return null
            val bitmap = AndroidDrawDevice.drawPageFit(page, fit.first, fit.second)
            RenderedPageBitmap(
                bitmap = bitmap,
                pageWidthPt = bounds.x1 - bounds.x0,
                pageHeightPt = bounds.y1 - bounds.y0,
            )
        } finally {
            page.destroy()
        }
    }

    private fun computeFitDimensions(
        bounds: Rect,
        maxWidth: Int,
        maxHeight: Int,
        maxPixels: Int,
    ): Pair<Int, Int>? {
        val pageW = bounds.x1 - bounds.x0
        val pageH = bounds.y1 - bounds.y0
        if (!pageW.isFinite() || !pageH.isFinite() || pageW <= 0f || pageH <= 0f) return null

        var fitW = maxWidth.coerceIn(MIN_IMAGE_DIM, MAX_IMAGE_DIM)
        var fitH = maxHeight.coerceIn(MIN_IMAGE_DIM, MAX_IMAGE_DIM)
        var scale = minOf(fitW / pageW, fitH / pageH)
        var outW = floor(pageW * scale).toInt()
        var outH = floor(pageH * scale).toInt()

        val area = outW.toLong() * outH.toLong()
        if (area > maxPixels.toLong() && area > 0L) {
            val shrink = sqrt(maxPixels.toDouble() / area.toDouble())
            fitW = maxOf(1, floor(fitW * shrink).toInt())
            fitH = maxOf(1, floor(fitH * shrink).toInt())
            scale = minOf(fitW / pageW, fitH / pageH)
            outW = floor(pageW * scale).toInt()
            outH = floor(pageH * scale).toInt()
        }

        if (outW < 1 || outH < 1) {
            val minScale = maxOf(1f / pageW, 1f / pageH)
            fitW = maxOf(1, ceil(pageW * minScale).toInt())
            fitH = maxOf(1, ceil(pageH * minScale).toInt())
            if (fitW.toLong() * fitH.toLong() > maxPixels.toLong()) return null
        }
        return fitW to fitH
    }

    private fun probePdfPageCount(row: DistillMaterialEntity, original: File): Int {
        val origName = row.originalFile
        if (origName != null) {
            totalPageCountCache[PageCountCacheKey(row.id, origName)]?.let { return it }
        }
        val count = withPdfDocument(original) { it.countPages() }
        if (origName != null) {
            totalPageCountCache[PageCountCacheKey(row.id, origName)] = count
        }
        return count
    }

    // ---- Projection & state helpers ----

    private suspend fun buildStateSyncFallback(row: DistillMaterialEntity): DistillPdfState =
        buildStateLocked(row, dao.listMaterialPages(row.id))

    private fun buildStateLocked(
        row: DistillMaterialEntity,
        pageRows: List<DistillMaterialPageEntity>,
        modelStatus: DistillPdfOcrModelStatus = getModelStatus(),
        liveRun: DistillPdfRunState? = null,
    ): DistillPdfState {
        val run = liveRun ?: currentRunState(row.id)
        val originalAvailable = materialStore.resolve(row.originalFile) != null
        val textAvailable = row.charLength == 0 || materialStore.resolve(row.textFile) != null
        val totalPdfPages = row.originalFile?.let {
            totalPageCountCache[PageCountCacheKey(row.id, it)]
        }

        val unsyncedSet = computeUnsyncedPageNumbers(row, pageRows)
        var pending = 0
        var recognized = 0
        var corrected = 0
        var failed = 0
        var skipped = 0
        var lowConfidencePages = 0
        val missingPages = ArrayList<Int>()
        val summaries = ArrayList<DistillPdfPageSummary>(pageRows.size)

        for (page in pageRows) {
            val status = effectivePageStatus(page, run)
            val lowLines = decodeIntList(page.lowConfidenceLinesJson)
            if (lowLines.isNotEmpty() && status != DistillMaterialPageStatus.CORRECTED && status != DistillMaterialPageStatus.SKIPPED) {
                lowConfidencePages++
            }
            when (status) {
                DistillMaterialPageStatus.PENDING,
                DistillMaterialPageStatus.RECOGNIZING,
                    -> {
                    pending++
                    missingPages.add(page.pageNumber)
                }
                DistillMaterialPageStatus.RECOGNIZED -> recognized++
                DistillMaterialPageStatus.CORRECTED -> corrected++
                DistillMaterialPageStatus.FAILED -> {
                    failed++
                    missingPages.add(page.pageNumber)
                }
                DistillMaterialPageStatus.SKIPPED -> skipped++
            }
            val preview = buildPreview(page.text)
            summaries.add(
                DistillPdfPageSummary(
                    pageNumber = page.pageNumber,
                    status = status,
                    charLength = page.text.length,
                    preview = preview,
                    lowConfidenceCount = lowLines.size,
                    lowConfidenceLines = lowLines,
                    hasAnchor = page.startOffset in 0..row.charLength && page.endOffset in page.startOffset..row.charLength,
                    startOffset = page.startOffset,
                    endOffset = page.endOffset,
                    needsTextSync = page.pageNumber in unsyncedSet,
                    errorMessage = page.errorMessage,
                    revision = page.revision,
                    updatedAt = page.updatedAt,
                ),
            )
        }

        return DistillPdfState(
            materialId = row.id,
            styleId = row.styleId,
            materialRevision = row.revision,
            materialTitle = row.title,
            originalAvailable = originalAvailable,
            textAvailable = textAvailable,
            rangesNeedReview = row.rangesNeedReview,
            totalPdfPages = totalPdfPages,
            scanPageCount = pageRows.size,
            pendingCount = pending,
            recognizedCount = recognized,
            correctedCount = corrected,
            failedCount = failed,
            skippedCount = skipped,
            lowConfidencePageCount = lowConfidencePages,
            unsyncedPageCount = unsyncedSet.size,
            missingPages = missingPages,
            canResume = pending + failed > 0,
            model = modelStatus,
            run = run,
            pages = summaries,
        )
    }

    private fun resolveTargetPages(
        pages: List<DistillMaterialPageEntity>,
        pagesByNumber: Map<Int, DistillMaterialPageEntity>,
        totalPdfPages: Int,
        params: DistillPdfStartOcrParams,
    ): List<Int> {
        if (!params.pageNumbers.isNullOrEmpty()) {
            val explicit = params.pageNumbers.filter { it in 1..totalPdfPages }.distinct().sorted()
            return explicit.filter { pageNum ->
                val row = pagesByNumber[pageNum] ?: return@filter true
                when (row.status) {
                    DistillMaterialPageStatus.CORRECTED -> params.includeCorrected
                    else -> true
                }
            }
        }
        return pages.filter { page ->
            if (page.pageNumber !in 1..totalPdfPages) return@filter false
            when (page.status) {
                DistillMaterialPageStatus.FAILED -> true
                DistillMaterialPageStatus.PENDING,
                DistillMaterialPageStatus.RECOGNIZING,
                    -> !params.retryFailedOnly
                DistillMaterialPageStatus.RECOGNIZED -> !params.retryFailedOnly && params.includeRecognized
                DistillMaterialPageStatus.CORRECTED -> !params.retryFailedOnly && params.includeCorrected
                DistillMaterialPageStatus.SKIPPED -> false
                else -> false
            }
        }.map { it.pageNumber }
    }

    private fun effectivePageStatus(page: DistillMaterialPageEntity, run: DistillPdfRunState): String {
        if (run.status.isActive && run.currentPage == page.pageNumber) {
            return DistillMaterialPageStatus.RECOGNIZING
        }
        // A persisted "recognizing" row with no active in-memory run is treated as resumable pending.
        if (page.status == DistillMaterialPageStatus.RECOGNIZING && !run.status.isActive) {
            return DistillMaterialPageStatus.PENDING
        }
        return page.status
    }

    private fun computeUnsyncedPageNumbers(
        row: DistillMaterialEntity,
        pages: List<DistillMaterialPageEntity>,
        isFullPageList: Boolean = true,
    ): Set<Int> = pageSyncCache.computeUnsynced(
        restoreGeneration = currentRestoreGenerationSafe(),
        row = row,
        pages = pages,
        isFullPageList = isFullPageList,
        readSlices = materialStore::readText,
    )

    private fun isPageUnsynced(row: DistillMaterialEntity, page: DistillMaterialPageEntity): Boolean =
        page.pageNumber in computeUnsyncedPageNumbers(row, listOf(page), isFullPageList = false)

    private fun hasAnyUnsyncedPage(row: DistillMaterialEntity, pages: List<DistillMaterialPageEntity>): Boolean =
        computeUnsyncedPageNumbers(row, pages, isFullPageList = true).isNotEmpty()

    private fun isPageUnsyncedWithText(fullText: String, page: DistillMaterialPageEntity): Boolean {
        val expected = when (page.status) {
            DistillMaterialPageStatus.RECOGNIZED,
            DistillMaterialPageStatus.CORRECTED,
                -> page.text
            DistillMaterialPageStatus.SKIPPED -> ""
            else -> return false
        }
        val anchored = page.startOffset in 0..fullText.length && page.endOffset in page.startOffset..fullText.length
        if (!anchored) return expected.isNotEmpty()
        return fullText.substring(page.startOffset, page.endOffset) != expected
    }

    private fun readFullMaterialText(row: DistillMaterialEntity): String? {
        if (row.charLength <= 0) return ""
        return materialStore.readText(row.textFile, listOf(DistillTextRange(0, row.charLength)))?.single()
    }

    private fun toModelStatus(state: OfflineOcrModelState): DistillPdfOcrModelStatus = when (state) {
        OfflineOcrModelState.NotInstalled -> DistillPdfOcrModelStatus(
            state = DistillPdfOcrModelStateKind.NOT_INSTALLED,
        )
        is OfflineOcrModelState.Downloading -> DistillPdfOcrModelStatus(
            state = DistillPdfOcrModelStateKind.DOWNLOADING,
            progress = state.progress.coerceIn(0f, 1f),
            currentFileIndex = state.currentFileIndex,
            totalFiles = state.totalFiles,
            downloadedBytes = state.downloadedBytes,
            totalBytes = state.totalBytes,
        )
        OfflineOcrModelState.Verifying -> DistillPdfOcrModelStatus(
            state = DistillPdfOcrModelStateKind.VERIFYING,
            progress = 1f,
            currentFileIndex = OfflineOcrModelSpec.FILES.size,
            totalFiles = OfflineOcrModelSpec.FILES.size,
            downloadedBytes = OfflineOcrModelSpec.totalExpectedBytes,
            totalBytes = OfflineOcrModelSpec.totalExpectedBytes,
        )
        is OfflineOcrModelState.Ready -> DistillPdfOcrModelStatus(
            state = DistillPdfOcrModelStateKind.READY,
            installedBytes = state.sizeBytes,
            progress = 1f,
            currentFileIndex = OfflineOcrModelSpec.FILES.size,
            totalFiles = OfflineOcrModelSpec.FILES.size,
            downloadedBytes = state.sizeBytes,
            totalBytes = state.sizeBytes,
        )
        is OfflineOcrModelState.Error -> DistillPdfOcrModelStatus(
            state = DistillPdfOcrModelStateKind.ERROR,
            errorReason = when (state.reason) {
                OfflineOcrErrorReason.NETWORK -> "network"
                OfflineOcrErrorReason.CHECKSUM_MISMATCH -> "checksum_mismatch"
                OfflineOcrErrorReason.STORAGE -> "storage"
                OfflineOcrErrorReason.CANCELLED -> "cancelled"
            },
            errorDetail = state.detail,
        )
    }

    private fun toMaterialPage(row: DistillMaterialPageEntity): DistillMaterialPage = DistillMaterialPage(
        materialId = row.materialId,
        pageNumber = row.pageNumber,
        status = row.status,
        text = row.text,
        lowConfidenceLines = decodeIntList(row.lowConfidenceLinesJson),
        startOffset = row.startOffset,
        endOffset = row.endOffset,
        errorMessage = row.errorMessage,
        revision = row.revision,
        updatedAt = row.updatedAt,
    )

    private fun currentRunState(materialId: String): DistillPdfRunState =
        runStates.value[materialId] ?: DistillPdfRunState(materialId = materialId)

    private fun updateRunProgress(
        materialId: String,
        operationId: String,
        currentPage: Int,
        completed: Int,
        failed: Int,
        skipped: Int,
    ) {
        synchronized(runLock) {
            val prev = runStates.value[materialId] ?: return
            if (prev.operationId != operationId) return
            publishRunStateLocked(
                prev.copy(
                    seq = prev.seq + 1L,
                    currentPage = currentPage,
                    completedInRun = completed,
                    failedInRun = failed,
                    skippedInRun = skipped,
                    updatedAt = clock(),
                ),
            )
        }
    }

    private fun publishRunStateLocked(state: DistillPdfRunState) {
        runStates.update { current -> current + (state.materialId to state) }
    }

    private fun bumpStateVersion() {
        stateVersion.update { it + 1L }
    }

    private fun materialMutex(materialId: String): Mutex =
        materialMutexes.computeIfAbsent(materialId) { Mutex() }

    private fun putLineBoxes(
        materialId: String,
        pageNumber: Int,
        pageRevision: Long,
        boxes: List<DistillPdfLineBox>,
    ) {
        clearLineBoxes(materialId, pageNumber)
        if (lineBoxCache.size >= MAX_LINE_BOX_CACHE_ENTRIES) {
            lineBoxCache.clear()
        }
        lineBoxCache[LineBoxCacheKey(materialId, pageNumber, pageRevision)] = boxes
    }

    private fun clearLineBoxes(materialId: String, pageNumber: Int) {
        val it = lineBoxCache.keys.iterator()
        while (it.hasNext()) {
            val key = it.next()
            if (key.materialId == materialId && key.pageNumber == pageNumber) {
                it.remove()
            }
        }
    }

    private suspend fun recordProofreadReceipt(
        opKey: String,
        materialId: String,
        pageNumber: Int,
        materialRevision: Long,
        pageRevision: Long,
    ) {
        val now = clock()
        runCatching {
            dao.upsertOperation(
                DistillOperationEntity(
                    operationId = opKey,
                    domain = OP_DOMAIN_PROOFREAD,
                    targetId = materialId,
                    fingerprint = "$pageNumber:$materialRevision:$pageRevision",
                    status = DistillOperationStatus.APPLIED.name,
                    payloadBlobId = "",
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }
    }

    private fun decodeIntList(raw: String): List<Int> =
        raw.takeIf { it.isNotBlank() && it != "[]" }?.let {
            runCatching { JsonInstant.decodeFromString<List<Int>>(it) }.getOrNull()
        }.orEmpty()

    private fun buildPreview(text: String): String {
        val collapsed = text.trim().replace(PREVIEW_WHITESPACE, " ")
        if (collapsed.length <= PREVIEW_MAX_CHARS) return collapsed
        val cut = DistillEditing.snapSurrogateOffset(collapsed, PREVIEW_MAX_CHARS)
        return collapsed.substring(0, cut)
    }

    private fun normalizePageText(text: String): String =
        text.replace("\r\n", "\n").replace('\r', '\n').trim('\n')

    private suspend fun copyStreamWithLimit(input: InputStream, target: File, maxBytes: Long) {
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        target.outputStream().use { out ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > maxBytes) throw OriginalTooLargeException()
                out.write(buffer, 0, read)
            }
        }
    }

    private fun hasPdfMagicHeader(file: File): Boolean {
        val head = ByteArray(1024)
        val count = file.inputStream().use { it.read(head) }
        if (count < PDF_MAGIC.size) return false
        val limit = count - PDF_MAGIC.size
        for (offset in 0..limit) {
            var match = true
            for (j in PDF_MAGIC.indices) {
                if (head[offset + j] != PDF_MAGIC[j]) {
                    match = false
                    break
                }
            }
            if (match) return true
        }
        return false
    }

    companion object {
        private const val PDF_FORMAT = "pdf"
        private const val OP_DOMAIN_PROOFREAD = "pdf_proofread"

        const val DEFAULT_PREVIEW_MAX_WIDTH = 720
        const val DEFAULT_PREVIEW_MAX_HEIGHT = 1024
        const val DEFAULT_MOBILE_PREVIEW_MAX_WIDTH = 1080
        const val DEFAULT_MOBILE_PREVIEW_MAX_HEIGHT = 1600
        const val DEFAULT_IMAGE_QUALITY = 82

        private const val MIN_IMAGE_DIM = 64
        private const val MAX_IMAGE_DIM = 2048
        private const val MIN_IMAGE_QUALITY = 40
        private const val MAX_IMAGE_QUALITY = 95

        // Bounded render dimensions for on-device PP-OCRv6 (REC_FIXED_HEIGHT=48).
        private const val OCR_MAX_WIDTH = 1800
        private const val OCR_MAX_HEIGHT = 2400
        private const val OCR_MAX_PIXELS = 4_500_000
        private const val PREVIEW_MAX_PIXELS = 4_200_000

        private const val MUPDF_STORE_PURGE_INTERVAL = 16
        private const val MAX_PREVIEW_POOL_SLOTS = 2
        private const val AUTO_FLUSH_MAX_ATTEMPTS = 3
        private const val PREVIEW_MAX_CHARS = 80
        private const val MAX_LINE_BOX_CACHE_ENTRIES = 512
        private const val MAX_PDF_ORIGINAL_BYTES = 512L * 1024L * 1024L

        private val PREVIEW_WHITESPACE = Regex("""\s+""")
        private val PDF_MAGIC = byteArrayOf(0x25, 0x50, 0x44, 0x46, 0x2D) // "%PDF-"
    }
}

internal data class PdfSyncGenerationKey(
    val restoreGeneration: String,
    val materialId: String,
    val textFile: String,
    val charLength: Int,
)

internal data class PdfSyncPageKey(
    val pageNumber: Int,
    val revision: Long,
    val status: String,
    val startOffset: Int,
    val endOffset: Int,
    val textLength: Int,
    val text: String,
)

/**
 * Per-material SINGLE-GENERATION PDF page sync cache (R-Beta B-5).
 *
 * Keeps at most one active generation `(restoreGeneration, materialId, textFile, charLength)` per
 * `materialId`. Any change to `textFile` (including `restorePreRefine` switching back to an older
 * UUID!) or `restoreGeneration` discards the entire prior generation immediately. Within the same
 * generation, pages whose full `(pageNumber, revision, status, startOffset, endOffset, textLength,
 * text)` key did not change require zero `.text` file reads.
 */
internal class PdfPageSyncCache {
    private data class CachedPage(
        val key: PdfSyncPageKey,
        val unsynced: Boolean,
    )

    private data class MaterialEntry(
        val genKey: PdfSyncGenerationKey,
        val pages: HashMap<Int, CachedPage>,
    )

    private val lock = Any()
    private val byMaterial = HashMap<String, MaterialEntry>()

    fun invalidate(materialId: String) {
        synchronized(lock) {
            byMaterial.remove(materialId)
        }
    }

    fun clearAll() {
        synchronized(lock) {
            byMaterial.clear()
        }
    }

    fun computeUnsynced(
        restoreGeneration: String,
        row: DistillMaterialEntity,
        pages: List<DistillMaterialPageEntity>,
        isFullPageList: Boolean,
        readSlices: (textFile: String, ranges: List<DistillTextRange>) -> List<String>?,
    ): Set<Int> {
        val genKey = PdfSyncGenerationKey(
            restoreGeneration = restoreGeneration,
            materialId = row.id,
            textFile = row.textFile,
            charLength = row.charLength,
        )

        val existingPages: Map<Int, CachedPage> = synchronized(lock) {
            val current = byMaterial[row.id]
            if (current != null && current.genKey != genKey) {
                // Entire generation changed (including textFile rollback via restorePreRefine): drop immediately.
                byMaterial.remove(row.id)
                emptyMap()
            } else {
                current?.pages?.toMap().orEmpty()
            }
        }

        if (pages.isEmpty()) {
            if (isFullPageList) {
                synchronized(lock) {
                    byMaterial[row.id] = MaterialEntry(genKey, HashMap())
                }
            }
            return emptySet()
        }

        val unsynced = HashSet<Int>()
        val resolvedThisCall = HashMap<Int, CachedPage>(pages.size)
        val sliceCheck = ArrayList<Pair<DistillMaterialPageEntity, PdfSyncPageKey>>()

        for (page in pages) {
            val pageKey = PdfSyncPageKey(
                pageNumber = page.pageNumber,
                revision = page.revision,
                status = page.status,
                startOffset = page.startOffset,
                endOffset = page.endOffset,
                textLength = page.text.length,
                text = page.text,
            )
            val cached = existingPages[page.pageNumber]
            if (cached != null && cached.key == pageKey) {
                resolvedThisCall[page.pageNumber] = cached
                if (cached.unsynced) unsynced.add(page.pageNumber)
                continue
            }

            val isCandidate = page.status == DistillMaterialPageStatus.RECOGNIZED ||
                page.status == DistillMaterialPageStatus.CORRECTED ||
                page.status == DistillMaterialPageStatus.SKIPPED
            if (!isCandidate) {
                resolvedThisCall[page.pageNumber] = CachedPage(pageKey, unsynced = false)
                continue
            }

            val expected = if (page.status == DistillMaterialPageStatus.SKIPPED) "" else page.text
            val anchored = page.startOffset in 0..row.charLength && page.endOffset in page.startOffset..row.charLength
            if (!anchored) {
                val dirty = expected.isNotEmpty()
                resolvedThisCall[page.pageNumber] = CachedPage(pageKey, unsynced = dirty)
                if (dirty) unsynced.add(page.pageNumber)
            } else {
                val anchorLen = page.endOffset - page.startOffset
                if (anchorLen != expected.length) {
                    resolvedThisCall[page.pageNumber] = CachedPage(pageKey, unsynced = true)
                    unsynced.add(page.pageNumber)
                } else if (expected.isEmpty()) {
                    resolvedThisCall[page.pageNumber] = CachedPage(pageKey, unsynced = false)
                } else if (row.charLength > 0) {
                    sliceCheck.add(page to pageKey)
                } else {
                    resolvedThisCall[page.pageNumber] = CachedPage(pageKey, unsynced = false)
                }
            }
        }

        var slicesReadable = true
        if (sliceCheck.isNotEmpty()) {
            val ranges = sliceCheck.map { (p, _) -> DistillTextRange(p.startOffset, p.endOffset) }
            val actualSlices = readSlices(row.textFile, ranges)
            if (actualSlices == null || actualSlices.size != sliceCheck.size) {
                // Missing/unreadable file: never cache success for these pages.
                slicesReadable = false
            } else {
                for (i in sliceCheck.indices) {
                    val (page, pageKey) = sliceCheck[i]
                    val expected = if (page.status == DistillMaterialPageStatus.SKIPPED) "" else page.text
                    val dirty = actualSlices[i] != expected
                    resolvedThisCall[page.pageNumber] = CachedPage(pageKey, unsynced = dirty)
                    if (dirty) unsynced.add(page.pageNumber)
                }
            }
        }

        if (slicesReadable) {
            synchronized(lock) {
                val cur = byMaterial[row.id]
                val nextMap = if (isFullPageList || cur == null || cur.genKey != genKey) {
                    HashMap<Int, CachedPage>(resolvedThisCall.size).apply { putAll(resolvedThisCall) }
                } else {
                    HashMap(cur.pages).apply { putAll(resolvedThisCall) }
                }
                byMaterial[row.id] = MaterialEntry(genKey, nextMap)
            }
        }
        return unsynced
    }
}

internal data class PdfPreviewDocKey(
    val restoreGeneration: String,
    val materialId: String,
    val originalFile: String,
)

/**
 * Bounded 2-slot preview document pool keyed by `(restoreGeneration, materialId, originalFile)`.
 *
 * Each slot owns a dedicated single-threaded dispatcher that exclusively performs `open`,
 * page operations, and `close` (MuPDF `FitzDocument` + `FileStream` are never shared across
 * threads). On generation switch, `evict(materialId)`, `evictAll()`, `onTrimMemory()`, or any
 * error/cancellation/timeout, slots are retired immediately and closed upon return.
 */
internal class PdfPreviewDocumentPool<D : Any>(
    private val maxSlots: Int = 2,
    private val open: (File) -> D,
    private val close: (D) -> Unit,
    private val onRetiredClosed: () -> Unit = {},
) {
    private class Slot<D : Any>(
        val key: PdfPreviewDocKey,
        val dispatcher: ExecutorCoroutineDispatcher,
        var handle: D? = null,
        var inUse: Boolean = false,
        var retired: Boolean = false,
        var lastUsedSeq: Long = 0L,
    )

    private val lock = Any()
    private val borrowSemaphore = Semaphore(maxSlots)
    private val activeSlots = ArrayList<Slot<D>>(maxSlots)
    private val useSeq = AtomicLong(0L)
    private val threadSeq = AtomicLong(0L)
    private var activeGeneration: String? = null

    suspend fun <R> withDocument(
        key: PdfPreviewDocKey,
        file: File,
        block: (D) -> R,
    ): R = borrowSemaphore.withPermit {
        val toCloseIdle = ArrayList<Slot<D>>()
        val slot: Slot<D> = synchronized(lock) {
            if (activeGeneration != null && activeGeneration != key.restoreGeneration) {
                retireAllLocked(toCloseIdle)
            }
            activeGeneration = key.restoreGeneration

            val reusable = activeSlots.firstOrNull { !it.inUse && !it.retired && it.key == key }
            if (reusable != null) {
                reusable.inUse = true
                reusable.lastUsedSeq = useSeq.incrementAndGet()
                reusable
            } else {
                if (activeSlots.size >= maxSlots) {
                    val lruIdle = activeSlots.filter { !it.inUse }.minByOrNull { it.lastUsedSeq }
                    if (lruIdle != null) {
                        lruIdle.retired = true
                        activeSlots.remove(lruIdle)
                        toCloseIdle.add(lruIdle)
                    }
                }
                val id = threadSeq.incrementAndGet()
                val exec = Executors.newSingleThreadExecutor { r ->
                    Thread(r, "distill-pdf-preview-$id").apply { isDaemon = true }
                }.asCoroutineDispatcher()
                val created = Slot<D>(
                    key = key,
                    dispatcher = exec,
                    inUse = true,
                    lastUsedSeq = useSeq.incrementAndGet(),
                )
                activeSlots.add(created)
                created
            }
        }

        for (evicted in toCloseIdle) {
            closeRetiredSlotAsync(evicted)
        }

        var failed = false
        try {
            withContext(slot.dispatcher) {
                val handle = slot.handle ?: open(file).also { slot.handle = it }
                block(handle)
            }
        } catch (cancel: CancellationException) {
            failed = true
            throw cancel
        } catch (t: Throwable) {
            failed = true
            throw t
        } finally {
            val shouldCloseNow: Boolean = synchronized(lock) {
                slot.inUse = false
                if (failed) {
                    slot.retired = true
                }
                if (slot.retired) {
                    activeSlots.remove(slot)
                    true
                } else {
                    slot.lastUsedSeq = useSeq.incrementAndGet()
                    false
                }
            }
            if (shouldCloseNow) {
                withContext(NonCancellable) {
                    closeRetiredSlotNow(slot)
                }
            }
        }
    }

    fun evict(materialId: String) {
        val toCloseIdle = ArrayList<Slot<D>>()
        synchronized(lock) {
            val iterator = activeSlots.iterator()
            while (iterator.hasNext()) {
                val slot = iterator.next()
                if (slot.key.materialId == materialId) {
                    slot.retired = true
                    iterator.remove()
                    if (!slot.inUse) {
                        toCloseIdle.add(slot)
                    }
                }
            }
        }
        for (slot in toCloseIdle) {
            closeRetiredSlotAsync(slot)
        }
    }

    fun evictAll() {
        val toCloseIdle = ArrayList<Slot<D>>()
        synchronized(lock) {
            retireAllLocked(toCloseIdle)
        }
        for (slot in toCloseIdle) {
            closeRetiredSlotAsync(slot)
        }
    }

    internal fun activeSlotCount(): Int = synchronized(lock) { activeSlots.size }

    private fun retireAllLocked(toCloseIdle: MutableList<Slot<D>>) {
        val iterator = activeSlots.iterator()
        while (iterator.hasNext()) {
            val slot = iterator.next()
            slot.retired = true
            iterator.remove()
            if (!slot.inUse) {
                toCloseIdle.add(slot)
            }
        }
    }

    private suspend fun closeRetiredSlotNow(slot: Slot<D>) {
        try {
            withContext(slot.dispatcher) {
                slot.handle?.let { h ->
                    slot.handle = null
                    runCatching { close(h) }
                }
            }
        } finally {
            runCatching { slot.dispatcher.close() }
            runCatching { onRetiredClosed() }
        }
    }

    private fun closeRetiredSlotAsync(slot: Slot<D>) {
        try {
            slot.dispatcher.executor.execute {
                try {
                    slot.handle?.let { h ->
                        slot.handle = null
                        runCatching { close(h) }
                    }
                } finally {
                    runCatching { slot.dispatcher.close() }
                    runCatching { onRetiredClosed() }
                }
            }
        } catch (_: Throwable) {
            runCatching { slot.dispatcher.close() }
        }
    }
}
