package me.rerere.rikkihub.data.distill

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.rerere.ai.provider.GenerationTrace
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.service.DistillForegroundService
import me.rerere.rikkihub.service.compressionInputBudget
import me.rerere.rikkihub.service.knownContextWindow
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.encodeBuffered
import java.util.Locale
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.uuid.Uuid

@Serializable
internal data class DistillRefineActionReceipt(
    val operationId: String,
    val fingerprint: String,
)

/**
 * Durable checkpoint stored chunked inside `distill_work.payload_blob_id` via [DistillChunkCodec].
 * References immutable [baseTextFile] in [DistillMaterialStore] rather than duplicating book text.
 */
@Serializable
internal data class DistillRefineCheckpoint(
    val workId: String,
    val styleId: String,
    val materialId: String,
    val materialTitle: String,
    val baseRevision: Long,
    /** Immutable `.text` file before refine; never `originalFile`. */
    val baseTextFile: String,
    val baseCharLength: Int,
    val baseTextSha256: String,
    val baseSections: List<DistillMaterialSection>,
    val baseExcluded: List<DistillTextRange> = emptyList(),
    val appliedRevision: Long? = null,
    val appliedTextFile: String? = null,
    val restoredOriginal: Boolean = false,
    val mode: DistillRefineMode,
    val scope: DistillRefineScope,
    val status: DistillRefineStatus,
    val pauseRequested: Boolean = false,
    val stopRequested: Boolean = false,
    val processToken: String = "",
    val restoreGeneration: String = "",
    val requestFingerprint: String = "",
    val modelSelection: DistillModelSelection = DistillModelSelection(),
    val transport: DistillTransportMode? = null,
    val effectiveRanges: List<DistillTextRange> = emptyList(),
    val totalChars: Int = 0,
    val batches: List<DistillRefineBatchSpec> = emptyList(),
    val items: List<DistillRefineItem> = emptyList(),
    val rejectedItems: List<DistillRefineRejectedItem> = emptyList(),
    val rejectedCount: Int = 0,
    val rejectedReasonCounts: Map<String, Int> = emptyMap(),
    val usage: DistillJobUsage = DistillJobUsage(),
    val notices: DistillAgyNotices = DistillAgyNotices(),
    val errorCode: String? = null,
    val errorHttpStatus: Int? = null,
    val canRetryNonStream: Boolean = false,
    val recentActions: List<DistillRefineActionReceipt> = emptyList(),
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val finishedAt: Long? = null,
)

/**
 * Application-scoped resumable AI text refinement service shared by mobile Compose and Web API.
 *
 * Persists checkpoints in Room `distill_work` (`kind = "refine"`, `id = operationId`) via
 * [DistillChunkCodec], runs batch calls on [appScope] with `GenerationTrace(withoutPings = true,
 * sendOnce = true)` and `sensitiveContent = true`, never auto-resends unconfirmed calls, applies
 * accepted items back-to-front on the frozen pre-refine baseline, and protects subsequent edits
 * during one-click restore.
 */
class DistillRefineService(
    private val context: Context,
    private val appScope: CoroutineScope,
    private val database: AppDatabase,
    private val settingsStore: SettingsStore,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder?,
    private val materials: DistillMaterialService,
    private val materialStore: DistillMaterialStore,
    private val restoreGenerationProvider: () -> String = { distillStorageRestoreGeneration(context) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val foregroundKeepAlive: (workId: String, acquire: Boolean) -> Unit = { workId, acquire ->
        if (acquire) DistillForegroundService.acquire(context, "refine:$workId")
        else DistillForegroundService.release(context, "refine:$workId")
    },
) {
    private val dao: DistillDao get() = database.distillDao()
    val processToken: String = Uuid.random().toString()

    // Lock order: reconcileMutex -> perWorkMutex -> runsMutex (never reversed).
    private val reconcileMutex = Mutex()
    private val runsMutex = Mutex()
    private val workMutexes = ConcurrentHashMap<String, Mutex>()
    private val activeRuns = LinkedHashMap<String, ActiveRun>()
    private val versionTick = MutableStateFlow(0L)

    @Volatile
    private var reconciledGeneration: String? = null

    private class ActiveRun(
        val workId: String,
        val materialId: String,
        val restoreGeneration: String,
        val pauseRequested: AtomicBoolean = AtomicBoolean(false),
        val stopRequested: AtomicBoolean = AtomicBoolean(false),
        @Volatile var coroutineJob: Job? = null,
    )

    private fun mutexFor(workId: String): Mutex =
        workMutexes.computeIfAbsent(workId) { Mutex() }

    private fun bumpTick() {
        versionTick.update { it + 1L }
    }

    /** Estimates model resolution, local suspect count, batch plan, and input size without calling AI. */
    suspend fun estimate(params: DistillRefineEstimateParams): DistillRefineEstimate? =
        withContext(Dispatchers.IO) {
            val loaded = loadMaterialAndStyleModel(params.styleId, params.materialId) ?: return@withContext null
            val resolution = resolveTarget(
                requestSelection = params.modelOverride,
                styleSelection = loaded.styleModel,
                defaultSelection = loaded.defaultModel,
            )
            val (modelSelection, modelErrorCode, capacity) = when (resolution) {
                is DistillModelResolution.Ready -> {
                    val target = resolution.target
                    val cap = DistillCapacity(
                        modelName = target.model.displayName.ifBlank { target.model.modelId },
                        contextWindow = target.model.knownContextWindow(),
                        availableTokens = compressionInputBudget(target.model, target.params.maxTokens),
                    )
                    Triple(target.selectionSnapshot, null, cap)
                }
                is DistillModelResolution.Unavailable -> {
                    Triple(resolution.selectionSnapshot, resolution.errorCode, DistillCapacity())
                }
            }

            val text = readFullText(loaded.entity.textFile, loaded.entity.charLength)
                ?: return@withContext DistillRefineEstimate(
                    styleId = params.styleId,
                    materialId = params.materialId,
                    materialRevision = loaded.material.revision,
                    materialTitle = loaded.material.title,
                    mode = params.mode,
                    scope = params.scope,
                    modelSelection = modelSelection,
                    modelErrorCode = modelErrorCode ?: DistillErrorCodes.SOURCE_UNAVAILABLE,
                    capacity = capacity,
                    totalChars = loaded.entity.charLength,
                    nothingToCheck = true,
                )

            val plan = DistillRefineEngine.plan(
                text = text,
                bookTitle = loaded.material.title,
                sections = loaded.material.sections,
                issues = loaded.material.issues,
                excluded = loaded.material.excluded,
                mode = params.mode,
                scope = params.scope,
                availableTokens = capacity.availableTokens,
            )

            val reviewError = if (needsExclusionReview(loaded.material) || needsExclusionReview(loaded.entity)) {
                DistillErrorCodes.RANGES_NEED_REVIEW
            } else {
                null
            }

            DistillRefineEstimate(
                styleId = params.styleId,
                materialId = params.materialId,
                materialRevision = loaded.material.revision,
                materialTitle = loaded.material.title,
                mode = params.mode,
                scope = params.scope,
                modelSelection = modelSelection,
                modelErrorCode = modelErrorCode ?: reviewError,
                capacity = capacity,
                totalChars = text.length,
                scopedChars = plan.scopedChars,
                excludedChars = plan.excludedChars,
                effectiveRanges = plan.effectiveRanges,
                suspectSegmentCount = plan.suspectSegmentCount,
                suspectReasonCounts = plan.suspectReasonCounts,
                plannedBatchCount = plan.batches.size,
                plannedSegmentCount = plan.batches.sumOf { it.segments.size },
                estimatedInputChars = plan.estimatedInputChars,
                estimatedInputTokens = plan.estimatedInputTokens,
                nothingToCheck = plan.batches.isEmpty(),
            )
        }

    /** Starts a resumable refine work item, idempotent by [DistillRefineStartParams.operationId]. */
    suspend fun start(params: DistillRefineStartParams): DistillRefineStartResult =
        withContext(Dispatchers.IO) {
            if (params.operationId.isBlank()) {
                return@withContext DistillRefineStartResult.Rejected(DistillErrorCodes.OPERATION_CONFLICT)
            }
            ensureReconciled()
            val workId = params.operationId
            val currentGen = requireRestoreGeneration()

            mutexFor(workId).withLock {
                val fingerprint = startFingerprint(params)

                // Check idempotent replay by operationId.
                val existingLoaded = loadWork(workId)
                if (existingLoaded != null) {
                    val (row, cp) = existingLoaded
                    if (row.restoreGeneration == currentGen &&
                        cp.restoreGeneration == currentGen &&
                        cp.requestFingerprint == fingerprint
                    ) {
                        return@withLock DistillRefineStartResult.Accepted(
                            work = toPublicWork(cp, row.seq, includeItems = true),
                            reusedExisting = true,
                        )
                    }
                    return@withLock DistillRefineStartResult.Rejected(DistillErrorCodes.OPERATION_CONFLICT)
                }

                val loaded = loadMaterialAndStyleModel(params.styleId, params.materialId)
                    ?: return@withLock DistillRefineStartResult.Rejected(DistillRefineErrorCodes.MATERIAL_NOT_FOUND)

                if (params.baseRevision != null && params.baseRevision != loaded.material.revision) {
                    return@withLock DistillRefineStartResult.Rejected(
                        errorCode = DistillRefineErrorCodes.MATERIAL_REVISION_CONFLICT,
                        currentMaterialRevision = loaded.material.revision,
                    )
                }

                // Reject if another refine work is already active for this material.
                val existingForStyle = listInternal(params.styleId, params.materialId)
                val activeOther = existingForStyle.firstOrNull { (row, cp) ->
                    row.id != workId && cp.status.isActive
                }
                if (activeOther != null) {
                    return@withLock DistillRefineStartResult.Rejected(
                        errorCode = DistillErrorCodes.JOB_ALREADY_ACTIVE,
                        activeWork = toPublicWork(activeOther.second, activeOther.first.seq, includeItems = false),
                        currentMaterialRevision = loaded.material.revision,
                    )
                }

                if (loaded.entity.charLength <= 0) {
                    return@withLock DistillRefineStartResult.Rejected(
                        errorCode = DistillErrorCodes.EMPTY_SOURCE,
                        currentMaterialRevision = loaded.material.revision,
                    )
                }

                val baseText = readFullText(loaded.entity.textFile, loaded.entity.charLength)
                    ?: return@withLock DistillRefineStartResult.Rejected(
                        errorCode = DistillErrorCodes.SOURCE_UNAVAILABLE,
                        currentMaterialRevision = loaded.material.revision,
                    )

                if (needsExclusionReview(loaded.material) || needsExclusionReview(loaded.entity)) {
                    return@withLock DistillRefineStartResult.Rejected(
                        errorCode = DistillErrorCodes.RANGES_NEED_REVIEW,
                        currentMaterialRevision = loaded.material.revision,
                    )
                }

                val resolution = resolveTarget(
                    requestSelection = params.modelOverride,
                    styleSelection = loaded.styleModel,
                    defaultSelection = loaded.defaultModel,
                )
                val target = when (resolution) {
                    is DistillModelResolution.Ready -> resolution.target
                    is DistillModelResolution.Unavailable -> {
                        return@withLock DistillRefineStartResult.Rejected(
                            errorCode = resolution.errorCode,
                            selectionSnapshot = resolution.selectionSnapshot,
                            currentMaterialRevision = loaded.material.revision,
                        )
                    }
                }

                val strippedSections = loaded.material.sections.stripPreviewsForSnapshot()
                val availableTokens = compressionInputBudget(target.model, target.params.maxTokens)
                val plan = DistillRefineEngine.plan(
                    text = baseText,
                    bookTitle = loaded.material.title,
                    sections = strippedSections,
                    issues = loaded.material.issues,
                    excluded = loaded.material.excluded,
                    mode = params.mode,
                    scope = params.scope,
                    availableTokens = availableTokens,
                )

                if (plan.effectiveRanges.isEmpty()) {
                    return@withLock DistillRefineStartResult.Rejected(
                        errorCode = DistillErrorCodes.EMPTY_SELECTION,
                        selectionSnapshot = target.selectionSnapshot,
                        currentMaterialRevision = loaded.material.revision,
                    )
                }

                val now = clock()
                val baseSha = DistillEntityCodec.sha256Hex(baseText)
                val immediateComplete = plan.batches.isEmpty()

                val checkpoint = DistillRefineCheckpoint(
                    workId = workId,
                    styleId = params.styleId,
                    materialId = params.materialId,
                    materialTitle = loaded.material.title,
                    baseRevision = loaded.material.revision,
                    baseTextFile = loaded.entity.textFile,
                    baseCharLength = baseText.length,
                    baseTextSha256 = baseSha,
                    baseSections = strippedSections,
                    baseExcluded = loaded.material.excluded,
                    mode = params.mode,
                    scope = params.scope,
                    status = if (immediateComplete) DistillRefineStatus.COMPLETED else DistillRefineStatus.QUEUED,
                    processToken = processToken,
                    restoreGeneration = currentGen,
                    requestFingerprint = fingerprint,
                    modelSelection = target.selectionSnapshot,
                    transport = target.transport,
                    effectiveRanges = plan.effectiveRanges,
                    totalChars = baseText.length,
                    batches = plan.batches,
                    createdAt = now,
                    updatedAt = now,
                    finishedAt = if (immediateComplete) now else null,
                )

                val savedSeq = database.withTransaction {
                    val fresh = dao.getMaterial(params.materialId)
                    if (fresh == null || fresh.styleId != params.styleId || fresh.deletedAt != null) {
                        return@withTransaction -1L
                    }
                    if (needsExclusionReview(fresh)) return@withTransaction -3L
                    if (fresh.revision != loaded.material.revision ||
                        fresh.textFile != loaded.entity.textFile ||
                        fresh.excludedJson != loaded.entity.excludedJson
                    ) {
                        return@withTransaction -2L
                    }
                    saveCheckpointInTx(checkpoint, expectedSeq = null) ?: -1L
                }
                if (savedSeq == -3L) {
                    val latest = dao.getMaterial(params.materialId)?.revision
                    return@withLock DistillRefineStartResult.Rejected(
                        errorCode = DistillErrorCodes.RANGES_NEED_REVIEW,
                        currentMaterialRevision = latest,
                    )
                }
                if (savedSeq == -2L) {
                    val latest = dao.getMaterial(params.materialId)?.revision
                    return@withLock DistillRefineStartResult.Rejected(
                        errorCode = DistillRefineErrorCodes.MATERIAL_REVISION_CONFLICT,
                        currentMaterialRevision = latest,
                    )
                }
                if (savedSeq < 0L) {
                    return@withLock DistillRefineStartResult.Rejected(DistillRefineErrorCodes.MATERIAL_NOT_FOUND)
                }

                if (!immediateComplete) {
                    launchRunner(workId, params.materialId, currentGen, target)
                }
                bumpTick()
                DistillRefineStartResult.Accepted(
                    work = toPublicWork(checkpoint, savedSeq, includeItems = true),
                    reusedExisting = false,
                )
            }
        }

    suspend fun get(workId: String, includeItems: Boolean = true): DistillRefineWork? =
        withContext(Dispatchers.IO) {
            ensureReconciled()
            reconcileSingleIfOrphaned(workId)
            val (row, cp) = loadWork(workId) ?: return@withContext null
            toPublicWork(cp, row.seq, includeItems = includeItems)
        }

    fun observe(workId: String, includeItems: Boolean = true): Flow<DistillRefineWork?> =
        combine(versionTick, dao.observeWork(workId)) { _, _ -> Unit }
            .onStart { ensureReconciled() }
            .map { get(workId, includeItems) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)

    suspend fun list(
        styleId: String,
        materialId: String? = null,
        includeItems: Boolean = false,
    ): List<DistillRefineWork> = withContext(Dispatchers.IO) {
        ensureReconciled()
        reconcileStyleIfOrphaned(styleId)
        listInternal(styleId, materialId)
            .sortedByDescending { it.first.updatedAt }
            .map { (row, cp) -> toPublicWork(cp, row.seq, includeItems = includeItems) }
    }

    fun observeForStyle(
        styleId: String,
        materialId: String? = null,
        includeItems: Boolean = false,
    ): Flow<List<DistillRefineWork>> =
        combine(versionTick, dao.observeWorkForStyle(styleId)) { _, _ -> Unit }
            .onStart { ensureReconciled() }
            .map { list(styleId, materialId, includeItems) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)

    /** Graceful pause: lets the current in-flight request finish cleanly and pauses before the next batch. */
    suspend fun pause(
        workId: String,
        params: DistillRefineControlParams = DistillRefineControlParams(),
    ): DistillRefineActionResult = withContext(Dispatchers.IO) {
        ensureReconciled()
        reconcileSingleIfOrphaned(workId)
        mutexFor(workId).withLock {
            val (row, cp) = loadWork(workId) ?: return@withLock DistillRefineActionResult.NotFound(workId)
            val fp = "pause:$workId"
            if (isReplayedAction(cp, params.operationId, fp)) {
                return@withLock DistillRefineActionResult.Updated(
                    work = toPublicWork(cp, row.seq, includeItems = true),
                    reusedExisting = true,
                )
            }
            if (hasConflictingAction(cp, params.operationId, fp)) {
                return@withLock DistillRefineActionResult.Rejected(DistillErrorCodes.OPERATION_CONFLICT, toPublicWork(cp, row.seq, true))
            }
            if (params.expectedSeq != null && row.seq != params.expectedSeq) {
                return@withLock DistillRefineActionResult.Conflict(
                    errorCode = DistillRefineErrorCodes.SEQ_CONFLICT,
                    work = toPublicWork(cp, row.seq, includeItems = true),
                )
            }
            if (!cp.status.isActive || cp.status == DistillRefineStatus.STOPPING) {
                return@withLock DistillRefineActionResult.Updated(toPublicWork(cp, row.seq, includeItems = true))
            }

            val run = runsMutex.withLock { activeRuns[workId] }
            run?.pauseRequested?.set(true)

            val now = clock()
            val nextStatus = if (run == null) DistillRefineStatus.PAUSED else DistillRefineStatus.PAUSING
            val nextCp = cp.copy(
                status = nextStatus,
                pauseRequested = nextStatus == DistillRefineStatus.PAUSING,
                recentActions = appendActionReceipt(cp.recentActions, params.operationId, fp),
                updatedAt = now,
            )
            val newSeq = database.withTransaction { saveCheckpointInTx(nextCp, expectedSeq = row.seq) }
                ?: return@withLock DistillRefineActionResult.Conflict(
                    errorCode = DistillRefineErrorCodes.SEQ_CONFLICT,
                    work = get(workId, includeItems = true),
                )
            bumpTick()
            DistillRefineActionResult.Updated(toPublicWork(nextCp, newSeq, includeItems = true))
        }
    }

    /** Stops the work, cancels any in-flight request (marking its batch unconfirmed), and blocks further sends. */
    suspend fun stop(
        workId: String,
        params: DistillRefineControlParams = DistillRefineControlParams(),
    ): DistillRefineActionResult = withContext(Dispatchers.IO) {
        ensureReconciled()
        reconcileSingleIfOrphaned(workId)
        mutexFor(workId).withLock {
            val (row, cp) = loadWork(workId) ?: return@withLock DistillRefineActionResult.NotFound(workId)
            val fp = "stop:$workId"
            if (isReplayedAction(cp, params.operationId, fp)) {
                return@withLock DistillRefineActionResult.Updated(
                    work = toPublicWork(cp, row.seq, includeItems = true),
                    reusedExisting = true,
                )
            }
            if (hasConflictingAction(cp, params.operationId, fp)) {
                return@withLock DistillRefineActionResult.Rejected(DistillErrorCodes.OPERATION_CONFLICT, toPublicWork(cp, row.seq, true))
            }
            if (params.expectedSeq != null && row.seq != params.expectedSeq) {
                return@withLock DistillRefineActionResult.Conflict(
                    errorCode = DistillRefineErrorCodes.SEQ_CONFLICT,
                    work = toPublicWork(cp, row.seq, includeItems = true),
                )
            }
            if (cp.status == DistillRefineStatus.COMPLETED || cp.status == DistillRefineStatus.STOPPED) {
                return@withLock DistillRefineActionResult.Updated(toPublicWork(cp, row.seq, includeItems = true))
            }

            val run = runsMutex.withLock { activeRuns[workId] }
            val now = clock()
            if (run != null) {
                run.stopRequested.set(true)
                val nextCp = cp.copy(
                    status = DistillRefineStatus.STOPPING,
                    stopRequested = true,
                    pauseRequested = false,
                    recentActions = appendActionReceipt(cp.recentActions, params.operationId, fp),
                    updatedAt = now,
                )
                val newSeq = database.withTransaction { saveCheckpointInTx(nextCp, expectedSeq = row.seq) }
                    ?: return@withLock DistillRefineActionResult.Conflict(
                        errorCode = DistillRefineErrorCodes.SEQ_CONFLICT,
                        work = get(workId, includeItems = true),
                    )
                run.coroutineJob?.cancel()
                bumpTick()
                return@withLock DistillRefineActionResult.Updated(toPublicWork(nextCp, newSeq, includeItems = true))
            }

            val updatedBatches = cp.batches.map { b ->
                if (b.status == DistillBatchStatus.RUNNING) b.copy(status = DistillBatchStatus.UNCONFIRMED) else b
            }
            val nextCp = cp.copy(
                status = DistillRefineStatus.STOPPED,
                stopRequested = false,
                pauseRequested = false,
                batches = updatedBatches,
                errorCode = DistillErrorCodes.STOPPED_BY_USER,
                recentActions = appendActionReceipt(cp.recentActions, params.operationId, fp),
                updatedAt = now,
                finishedAt = now,
            )
            val newSeq = database.withTransaction { saveCheckpointInTx(nextCp, expectedSeq = row.seq) }
                ?: return@withLock DistillRefineActionResult.Conflict(
                    errorCode = DistillRefineErrorCodes.SEQ_CONFLICT,
                    work = get(workId, includeItems = true),
                )
            bumpTick()
            DistillRefineActionResult.Updated(toPublicWork(nextCp, newSeq, includeItems = true))
        }
    }

    /**
     * Resumes a paused, stopped, failed, or unconfirmed refine work.
     * Refuses to resend `UNCONFIRMED` batches unless [DistillRefineResumeParams.resendUnconfirmed] is true.
     * Supports in-place model replacement via [DistillRefineResumeParams.modelOverride] and manual
     * non-streaming retry via [DistillRefineResumeParams.streamOverride].
     */
    suspend fun resume(
        workId: String,
        params: DistillRefineResumeParams = DistillRefineResumeParams(),
    ): DistillRefineActionResult = withContext(Dispatchers.IO) {
        ensureReconciled()
        reconcileSingleIfOrphaned(workId)
        val currentGen = requireRestoreGeneration()

        mutexFor(workId).withLock {
            val (row, cp) = loadWork(workId) ?: return@withLock DistillRefineActionResult.NotFound(workId)
            val fp = resumeFingerprint(workId, params)
            if (isReplayedAction(cp, params.operationId, fp)) {
                return@withLock DistillRefineActionResult.Updated(
                    work = toPublicWork(cp, row.seq, includeItems = true),
                    reusedExisting = true,
                )
            }
            if (hasConflictingAction(cp, params.operationId, fp)) {
                return@withLock DistillRefineActionResult.Rejected(DistillErrorCodes.OPERATION_CONFLICT, toPublicWork(cp, row.seq, true))
            }
            if (params.expectedSeq != null && row.seq != params.expectedSeq) {
                return@withLock DistillRefineActionResult.Conflict(
                    errorCode = DistillRefineErrorCodes.SEQ_CONFLICT,
                    work = toPublicWork(cp, row.seq, includeItems = true),
                )
            }
            if (cp.status.isActive) {
                return@withLock DistillRefineActionResult.Rejected(
                    errorCode = DistillErrorCodes.JOB_ALREADY_ACTIVE,
                    work = toPublicWork(cp, row.seq, includeItems = true),
                )
            }
            if (cp.status == DistillRefineStatus.COMPLETED) {
                return@withLock DistillRefineActionResult.Rejected(
                    errorCode = DistillRefineErrorCodes.WORK_ALREADY_COMPLETED,
                    work = toPublicWork(cp, row.seq, includeItems = true),
                )
            }

            // Ensure no other refine work is active for this material.
            val activeOther = listInternal(cp.styleId, cp.materialId).firstOrNull { (otherRow, otherCp) ->
                otherRow.id != workId && otherCp.status.isActive
            }
            if (activeOther != null) {
                return@withLock DistillRefineActionResult.Rejected(
                    errorCode = DistillErrorCodes.JOB_ALREADY_ACTIVE,
                    work = toPublicWork(cp, row.seq, includeItems = true),
                )
            }

            // Verify material revision, exclusions, and review status before sending any batch.
            val currentMaterial = loadMaterial(cp.styleId, cp.materialId)
                ?: return@withLock DistillRefineActionResult.Rejected(
                    errorCode = DistillRefineErrorCodes.MATERIAL_NOT_FOUND,
                    work = toPublicWork(cp, row.seq, includeItems = true),
                )
            val currentEntity = dao.getMaterial(cp.materialId)
            when (val preflightError = validateLiveMaterialBeforeSend(cp, currentEntity)) {
                DistillRefineErrorCodes.MATERIAL_NOT_FOUND -> {
                    return@withLock DistillRefineActionResult.Rejected(
                        errorCode = DistillRefineErrorCodes.MATERIAL_NOT_FOUND,
                        work = toPublicWork(cp, row.seq, includeItems = true),
                    )
                }
                DistillErrorCodes.RANGES_NEED_REVIEW -> {
                    return@withLock DistillRefineActionResult.Rejected(
                        errorCode = DistillErrorCodes.RANGES_NEED_REVIEW,
                        work = toPublicWork(cp, row.seq, includeItems = true),
                    )
                }
                DistillErrorCodes.SOURCE_MISMATCH -> {
                    return@withLock DistillRefineActionResult.Conflict(
                        errorCode = DistillErrorCodes.SOURCE_MISMATCH,
                        work = toPublicWork(cp, row.seq, includeItems = true),
                        currentMaterial = currentMaterial,
                        hasSubsequentEdits = true,
                    )
                }
                else -> Unit
            }

            // Verify baseline text file is still available on disk.
            if (materialStore.resolve(cp.baseTextFile) == null) {
                return@withLock DistillRefineActionResult.Rejected(
                    errorCode = DistillErrorCodes.SOURCE_UNAVAILABLE,
                    work = toPublicWork(cp, row.seq, includeItems = true),
                )
            }

            // Unconfirmed batches require explicit user consent before resending.
            val hasUnconfirmed = cp.batches.any { it.status == DistillBatchStatus.UNCONFIRMED }
            if (hasUnconfirmed && !params.resendUnconfirmed) {
                return@withLock DistillRefineActionResult.Rejected(
                    errorCode = DistillErrorCodes.BATCH_UNCONFIRMED,
                    work = toPublicWork(cp, row.seq, includeItems = true),
                )
            }

            val baseSelection = params.modelOverride ?: cp.modelSelection
            val effectiveSelection = if (params.streamOverride != null) {
                baseSelection.copy(streamOverride = params.streamOverride)
            } else {
                baseSelection
            }
            val resolution = resolveTarget(
                requestSelection = effectiveSelection,
                styleSelection = null,
                defaultSelection = null,
            )
            val target = when (resolution) {
                is DistillModelResolution.Ready -> resolution.target
                is DistillModelResolution.Unavailable -> {
                    return@withLock DistillRefineActionResult.Rejected(
                        errorCode = resolution.errorCode,
                        work = toPublicWork(cp, row.seq, includeItems = true),
                        selectionSnapshot = resolution.selectionSnapshot,
                    )
                }
            }

            val nextBatches = cp.batches.map { batch ->
                when (batch.status) {
                    DistillBatchStatus.FAILED -> batch.copy(
                        status = DistillBatchStatus.PENDING,
                        errorCode = null,
                        errorHttpStatus = null,
                        canRetryNonStream = false,
                    )
                    DistillBatchStatus.UNCONFIRMED -> if (params.resendUnconfirmed) {
                        batch.copy(
                            status = DistillBatchStatus.PENDING,
                            errorCode = null,
                            errorHttpStatus = null,
                            canRetryNonStream = false,
                        )
                    } else {
                        batch
                    }
                    else -> batch
                }
            }

            val now = clock()
            val allDone = nextBatches.all { it.status == DistillBatchStatus.DONE }
            val nextCp = cp.copy(
                status = if (allDone) DistillRefineStatus.COMPLETED else DistillRefineStatus.QUEUED,
                pauseRequested = false,
                stopRequested = false,
                processToken = processToken,
                restoreGeneration = currentGen,
                modelSelection = target.selectionSnapshot,
                transport = target.transport,
                batches = nextBatches,
                errorCode = null,
                errorHttpStatus = null,
                canRetryNonStream = false,
                recentActions = appendActionReceipt(cp.recentActions, params.operationId, fp),
                updatedAt = now,
                finishedAt = if (allDone) now else null,
            )

            var txPreflightError: String? = null
            val newSeq = database.withTransaction {
                val fresh = dao.getMaterial(cp.materialId)
                val err = validateLiveMaterialBeforeSend(cp, fresh)
                if (err != null) {
                    txPreflightError = err
                    return@withTransaction null
                }
                saveCheckpointInTx(nextCp, expectedSeq = row.seq)
            }
            val commitPreflightError = txPreflightError
            if (commitPreflightError != null) {
                val latestMaterial = loadMaterial(cp.styleId, cp.materialId)
                return@withLock when (commitPreflightError) {
                    DistillErrorCodes.SOURCE_MISMATCH -> DistillRefineActionResult.Conflict(
                        errorCode = DistillErrorCodes.SOURCE_MISMATCH,
                        work = toPublicWork(cp, row.seq, includeItems = true),
                        currentMaterial = latestMaterial,
                        hasSubsequentEdits = true,
                    )
                    else -> DistillRefineActionResult.Rejected(
                        errorCode = commitPreflightError,
                        work = toPublicWork(cp, row.seq, includeItems = true),
                    )
                }
            }
            if (newSeq == null) {
                return@withLock DistillRefineActionResult.Conflict(
                    errorCode = DistillRefineErrorCodes.SEQ_CONFLICT,
                    work = get(workId, includeItems = true),
                )
            }

            if (!allDone) {
                launchRunner(workId, cp.materialId, currentGen, target)
            }
            bumpTick()
            DistillRefineActionResult.Updated(toPublicWork(nextCp, newSeq, includeItems = true))
        }
    }

    /** Accepts, ignores, or resets a single refine item; rebuilds text cleanly from the frozen baseline. */
    suspend fun applyItem(
        workId: String,
        params: DistillRefineItemActionParams,
    ): DistillRefineActionResult = withContext(Dispatchers.IO) {
        ensureReconciled()
        reconcileSingleIfOrphaned(workId)
        val fp = "item:$workId:${params.itemId}:${params.decision.name}"
        applyDecisionChange(
            workId = workId,
            operationId = params.operationId,
            fingerprint = fp,
            baseRevision = params.baseRevision,
            expectedSeq = params.expectedSeq,
        ) { items ->
            val idx = items.indexOfFirst { it.id == params.itemId }
            if (idx < 0) return@applyDecisionChange null
            items.mapIndexed { i, item ->
                if (i == idx) item.copy(decision = params.decision) else item
            }
        }
    }

    /** Accepts or ignores all pending (or all) refine items in a single back-to-front pass. */
    suspend fun applyAll(
        workId: String,
        params: DistillRefineBulkActionParams,
    ): DistillRefineActionResult = withContext(Dispatchers.IO) {
        ensureReconciled()
        reconcileSingleIfOrphaned(workId)
        val fp = "bulk:$workId:${params.decision.name}:${params.includeDecided}"
        applyDecisionChange(
            workId = workId,
            operationId = params.operationId,
            fingerprint = fp,
            baseRevision = params.baseRevision,
            expectedSeq = params.expectedSeq,
        ) { items ->
            items.map { item ->
                if (params.includeDecided || item.decision == DistillRefineItemDecision.PENDING) {
                    item.copy(decision = params.decision)
                } else {
                    item
                }
            }
        }
    }

    /**
     * One-click restore back to the pre-refine baseline text and sections.
     * Refuses to overwrite subsequent manual edits unless [DistillRefineRestoreParams.forceOverwrite]
     * is explicitly true. Never falls back to `originalFile`.
     */
    suspend fun restoreOriginal(
        workId: String,
        params: DistillRefineRestoreParams = DistillRefineRestoreParams(),
    ): DistillRefineActionResult = withContext(Dispatchers.IO) {
        ensureReconciled()
        reconcileSingleIfOrphaned(workId)

        mutexFor(workId).withLock {
            val (row, cp) = loadWork(workId) ?: return@withLock DistillRefineActionResult.NotFound(workId)
            val fp = "restore:$workId:${params.forceOverwrite}"
            if (isReplayedAction(cp, params.operationId, fp)) {
                val mat = loadMaterial(cp.styleId, cp.materialId)
                return@withLock DistillRefineActionResult.Updated(
                    work = toPublicWork(cp, row.seq, includeItems = true),
                    material = mat,
                    reusedExisting = true,
                )
            }
            if (hasConflictingAction(cp, params.operationId, fp)) {
                return@withLock DistillRefineActionResult.Rejected(DistillErrorCodes.OPERATION_CONFLICT, toPublicWork(cp, row.seq, true))
            }
            if (params.expectedSeq != null && row.seq != params.expectedSeq) {
                return@withLock DistillRefineActionResult.Conflict(
                    errorCode = DistillRefineErrorCodes.SEQ_CONFLICT,
                    work = toPublicWork(cp, row.seq, includeItems = true),
                )
            }
            if (cp.status.isActive) {
                return@withLock DistillRefineActionResult.Rejected(
                    errorCode = DistillRefineErrorCodes.WORK_ACTIVE,
                    work = toPublicWork(cp, row.seq, includeItems = true),
                )
            }
            if (!canRestore(cp)) {
                return@withLock DistillRefineActionResult.Rejected(
                    errorCode = DistillRefineErrorCodes.NOTHING_TO_RESTORE,
                    work = toPublicWork(cp, row.seq, includeItems = true),
                )
            }

            val currentMaterial = loadMaterial(cp.styleId, cp.materialId)
                ?: return@withLock DistillRefineActionResult.Rejected(
                    errorCode = DistillRefineErrorCodes.MATERIAL_NOT_FOUND,
                    work = toPublicWork(cp, row.seq, includeItems = true),
                )

            if (params.baseRevision != null && params.baseRevision != currentMaterial.revision) {
                if (!materials.hasPreRefineBackupForSession(cp.materialId, cp.workId)) {
                    return@withLock DistillRefineActionResult.Rejected(
                        errorCode = DistillRefineErrorCodes.NOTHING_TO_RESTORE,
                        work = toPublicWork(cp, row.seq, includeItems = true),
                    )
                }
                return@withLock DistillRefineActionResult.Conflict(
                    errorCode = DistillRefineErrorCodes.MATERIAL_REVISION_CONFLICT,
                    work = toPublicWork(cp, row.seq, includeItems = true),
                    currentMaterial = currentMaterial,
                    hasSubsequentEdits = currentMaterial.revision != cp.appliedRevision,
                )
            }

            // Atomically verify snapshot ownership (expectedRefineSessionId = cp.workId), detect
            // subsequent edits (revision, textFile, pages), restore material + pages (preserving
            // subsequent manual PDF proofreading when forceOverwrite = true), and commit the
            // checkpoint in a single Room transaction under materialStore.exclusive.
            var committedCp: DistillRefineCheckpoint? = null
            var committedSeq: Long? = null
            val restored = materials.restorePreRefineWithTransaction(
                materialId = cp.materialId,
                baseRevision = currentMaterial.revision,
                force = params.forceOverwrite,
                expectedRefineSessionId = cp.workId,
            ) { restoredMaterial, restoredTextFile ->
                val now = clock()
                val resetItems = cp.items.map { item ->
                    if (!item.markOnly && item.decision == DistillRefineItemDecision.ACCEPTED) {
                        item.copy(decision = DistillRefineItemDecision.PENDING)
                    } else {
                        item
                    }
                }
                val nextCp = cp.copy(
                    appliedRevision = restoredMaterial.revision,
                    appliedTextFile = restoredTextFile,
                    restoredOriginal = true,
                    items = resetItems,
                    recentActions = appendActionReceipt(cp.recentActions, params.operationId, fp),
                    updatedAt = now,
                )
                val savedSeq = saveCheckpointInTx(nextCp, expectedSeq = row.seq)
                    ?: return@restorePreRefineWithTransaction false
                committedCp = nextCp
                committedSeq = savedSeq
                true
            }

            when (restored) {
                null -> DistillRefineActionResult.Conflict(
                    errorCode = DistillRefineErrorCodes.SEQ_CONFLICT,
                    work = get(workId, includeItems = true),
                )
                is DistillMaterialRestoreResult.Restored -> {
                    bumpTick()
                    DistillRefineActionResult.Updated(
                        work = toPublicWork(committedCp!!, committedSeq!!, includeItems = true),
                        material = restored.material,
                    )
                }
                is DistillMaterialRestoreResult.Conflict -> DistillRefineActionResult.Conflict(
                    errorCode = if (restored.hasSubsequentEdits) {
                        DistillRefineErrorCodes.SUBSEQUENT_EDITS_CONFLICT
                    } else {
                        DistillRefineErrorCodes.MATERIAL_REVISION_CONFLICT
                    },
                    work = toPublicWork(cp, row.seq, includeItems = true),
                    currentMaterial = restored.current,
                    hasSubsequentEdits = restored.hasSubsequentEdits,
                )
                DistillMaterialRestoreResult.BackupFileMissing -> DistillRefineActionResult.Rejected(
                    errorCode = DistillErrorCodes.SOURCE_UNAVAILABLE,
                    work = toPublicWork(cp, row.seq, includeItems = true),
                )
                DistillMaterialRestoreResult.NotFound -> DistillRefineActionResult.Rejected(
                    errorCode = DistillRefineErrorCodes.MATERIAL_NOT_FOUND,
                    work = toPublicWork(cp, row.seq, includeItems = true),
                )
                DistillMaterialRestoreResult.NoBackup -> DistillRefineActionResult.Rejected(
                    errorCode = DistillRefineErrorCodes.NOTHING_TO_RESTORE,
                    work = toPublicWork(cp, row.seq, includeItems = true),
                )
            }
        }
    }

    /**
     * Reconciles orphaned active refine works after process restart or backup restore.
     * Marks any in-flight batch `UNCONFIRMED` and work `NEEDS_VERIFICATION`; never auto-resends.
     */
    suspend fun reconcileOrphanedWork(): List<DistillRefineWork> = withContext(Dispatchers.IO) {
        reconcileMutex.withLock {
            val currentGen = requireRestoreGeneration()
            val updated = ArrayList<DistillRefineWork>()

            val styles = dao.listActiveStyles()
            for (style in styles) {
                val rows = dao.listWorkByKind(style.id, DISTILL_WORK_KIND_REFINE)
                for (row in rows) {
                    reconcileRowIfNeeded(row.id, currentGen)?.let { updated.add(it) }
                }
            }
            reconciledGeneration = currentGen
            if (updated.isNotEmpty()) bumpTick()
            updated
        }
    }

    // ---- Internal execution & helpers ----

    private suspend fun ensureReconciled() {
        val currentGen = requireRestoreGeneration()
        if (reconciledGeneration == currentGen) return
        reconcileOrphanedWork()
    }

    private suspend fun reconcileSingleIfOrphaned(workId: String) {
        val currentGen = requireRestoreGeneration()
        if (reconcileRowIfNeeded(workId, currentGen) != null) {
            bumpTick()
        }
    }

    private suspend fun reconcileStyleIfOrphaned(styleId: String) {
        val currentGen = requireRestoreGeneration()
        var changed = false
        for (row in dao.listWorkByKind(styleId, DISTILL_WORK_KIND_REFINE)) {
            if (reconcileRowIfNeeded(row.id, currentGen) != null) changed = true
        }
        if (changed) bumpTick()
    }

    private suspend fun reconcileRowIfNeeded(
        workId: String,
        currentGen: String,
    ): DistillRefineWork? = mutexFor(workId).withLock {
        val row = dao.getWork(workId)?.takeIf { it.kind == DISTILL_WORK_KIND_REFINE } ?: return@withLock null
        val cp = decodeCheckpoint(row) ?: return@withLock null
        val activeRun = runsMutex.withLock { activeRuns[row.id] }
        val ownedHere = cp.status.isActive &&
            activeRun != null &&
            activeRun.restoreGeneration == currentGen &&
            row.processToken == processToken &&
            row.restoreGeneration == currentGen &&
            cp.processToken == processToken &&
            cp.restoreGeneration == currentGen
        if (ownedHere) return@withLock null

        val rowActive = row.status.uppercase(Locale.ROOT) in ACTIVE_WORK_STATUSES
        val hasRunningBatch = cp.batches.any { it.status == DistillBatchStatus.RUNNING }
        if (!cp.status.isActive && !rowActive && !hasRunningBatch) return@withLock null

        val now = clock()
        val reconciledBatches = cp.batches.map { b ->
            if (b.status == DistillBatchStatus.RUNNING) {
                b.copy(
                    status = DistillBatchStatus.UNCONFIRMED,
                    errorCode = b.errorCode?.takeIf { it.isNotBlank() } ?: DistillErrorCodes.PROCESS_INTERRUPTED,
                )
            } else {
                b
            }
        }
        val hadInFlight = reconciledBatches.any { it.status == DistillBatchStatus.UNCONFIRMED }
        val genChanged = row.restoreGeneration != currentGen || cp.restoreGeneration != currentGen
        val nextStatus = if (hadInFlight || genChanged || cp.status != DistillRefineStatus.PAUSING) {
            DistillRefineStatus.NEEDS_VERIFICATION
        } else {
            DistillRefineStatus.PAUSED
        }
        val nextError = when {
            genChanged -> DistillErrorCodes.RESTORE_GENERATION_CHANGED
            hadInFlight -> DistillErrorCodes.BATCH_UNCONFIRMED
            else -> DistillErrorCodes.PROCESS_INTERRUPTED
        }
        val nextCp = cp.copy(
            status = nextStatus,
            pauseRequested = false,
            stopRequested = false,
            processToken = "",
            batches = reconciledBatches,
            errorCode = nextError,
            updatedAt = now,
        )
        val newSeq = database.withTransaction { saveCheckpointInTx(nextCp, expectedSeq = row.seq) }
            ?: return@withLock null
        toPublicWork(nextCp, newSeq, includeItems = false)
    }

    private suspend fun applyDecisionChange(
        workId: String,
        operationId: String,
        fingerprint: String,
        baseRevision: Long?,
        expectedSeq: Long?,
        transform: (List<DistillRefineItem>) -> List<DistillRefineItem>?,
    ): DistillRefineActionResult = mutexFor(workId).withLock {
        val (row, cp) = loadWork(workId) ?: return@withLock DistillRefineActionResult.NotFound(workId)
        if (isReplayedAction(cp, operationId, fingerprint)) {
            val mat = loadMaterial(cp.styleId, cp.materialId)
            return@withLock DistillRefineActionResult.Updated(
                work = toPublicWork(cp, row.seq, includeItems = true),
                material = mat,
                reusedExisting = true,
            )
        }
        if (hasConflictingAction(cp, operationId, fingerprint)) {
            return@withLock DistillRefineActionResult.Rejected(DistillErrorCodes.OPERATION_CONFLICT, toPublicWork(cp, row.seq, true))
        }
        if (expectedSeq != null && row.seq != expectedSeq) {
            return@withLock DistillRefineActionResult.Conflict(
                errorCode = DistillRefineErrorCodes.SEQ_CONFLICT,
                work = toPublicWork(cp, row.seq, includeItems = true),
            )
        }
        if (!cp.status.canApplyItems) {
            return@withLock DistillRefineActionResult.Rejected(
                errorCode = DistillRefineErrorCodes.WORK_ACTIVE,
                work = toPublicWork(cp, row.seq, includeItems = true),
            )
        }

        val nextItems = transform(cp.items)
            ?: return@withLock DistillRefineActionResult.Rejected(
                errorCode = DistillRefineErrorCodes.ITEM_NOT_FOUND,
                work = toPublicWork(cp, row.seq, includeItems = true),
            )

        val oldEditableIds = cp.items
            .filter { !it.markOnly && it.decision == DistillRefineItemDecision.ACCEPTED }
            .map { it.id }
            .toSet()
        val newEditableIds = nextItems
            .filter { !it.markOnly && it.decision == DistillRefineItemDecision.ACCEPTED }
            .map { it.id }
            .toSet()

        // Pure ignore / mark-only acknowledgement never mutates the material text file.
        if (oldEditableIds == newEditableIds) {
            val now = clock()
            val nextCp = cp.copy(
                items = nextItems,
                recentActions = appendActionReceipt(cp.recentActions, operationId, fingerprint),
                updatedAt = now,
            )
            val newSeq = database.withTransaction { saveCheckpointInTx(nextCp, expectedSeq = row.seq) }
                ?: return@withLock DistillRefineActionResult.Conflict(
                    errorCode = DistillRefineErrorCodes.SEQ_CONFLICT,
                    work = get(workId, includeItems = true),
                )
            bumpTick()
            return@withLock DistillRefineActionResult.Updated(
                work = toPublicWork(nextCp, newSeq, includeItems = true),
                material = null,
            )
        }

        val currentMaterial = loadMaterial(cp.styleId, cp.materialId)
            ?: return@withLock DistillRefineActionResult.Rejected(
                errorCode = DistillRefineErrorCodes.MATERIAL_NOT_FOUND,
                work = toPublicWork(cp, row.seq, includeItems = true),
            )

        val expectedMaterialRev = cp.appliedRevision ?: cp.baseRevision
        if (baseRevision != null && baseRevision != currentMaterial.revision) {
            return@withLock DistillRefineActionResult.Conflict(
                errorCode = DistillRefineErrorCodes.MATERIAL_REVISION_CONFLICT,
                work = toPublicWork(cp, row.seq, includeItems = true),
                currentMaterial = currentMaterial,
                hasSubsequentEdits = currentMaterial.revision != expectedMaterialRev,
            )
        }
        if (currentMaterial.revision != expectedMaterialRev) {
            return@withLock DistillRefineActionResult.Conflict(
                errorCode = DistillRefineErrorCodes.SUBSEQUENT_EDITS_CONFLICT,
                work = toPublicWork(cp, row.seq, includeItems = true),
                currentMaterial = currentMaterial,
                hasSubsequentEdits = true,
            )
        }
        if (cp.restoredOriginal && cp.appliedTextFile != null && cp.appliedTextFile != cp.baseTextFile) {
            return@withLock DistillRefineActionResult.Conflict(
                errorCode = DistillRefineErrorCodes.SUBSEQUENT_EDITS_CONFLICT,
                work = toPublicWork(cp, row.seq, includeItems = true),
                currentMaterial = currentMaterial,
                hasSubsequentEdits = true,
            )
        }

        // Un-accepting the last editable item restores the frozen pre-refine snapshot directly without
        // loading/duplicating the full book text, committing material + checkpoint in one transaction.
        if (newEditableIds.isEmpty()) {
            var committedCp: DistillRefineCheckpoint? = null
            var committedSeq: Long? = null
            val restored = materials.restorePreRefineWithTransaction(
                materialId = cp.materialId,
                baseRevision = currentMaterial.revision,
                force = false,
                expectedRefineSessionId = cp.workId,
            ) { restoredMaterial, restoredTextFile ->
                val now = clock()
                val nextCp = cp.copy(
                    appliedRevision = restoredMaterial.revision,
                    appliedTextFile = restoredTextFile,
                    restoredOriginal = true,
                    items = nextItems,
                    recentActions = appendActionReceipt(cp.recentActions, operationId, fingerprint),
                    updatedAt = now,
                )
                val savedSeq = saveCheckpointInTx(nextCp, expectedSeq = row.seq)
                    ?: return@restorePreRefineWithTransaction false
                committedCp = nextCp
                committedSeq = savedSeq
                true
            }
            return@withLock when (restored) {
                null -> DistillRefineActionResult.Conflict(
                    errorCode = DistillRefineErrorCodes.SEQ_CONFLICT,
                    work = get(workId, includeItems = true),
                )
                is DistillMaterialRestoreResult.Restored -> {
                    bumpTick()
                    DistillRefineActionResult.Updated(
                        work = toPublicWork(committedCp!!, committedSeq!!, includeItems = true),
                        material = restored.material,
                    )
                }
                is DistillMaterialRestoreResult.Conflict -> DistillRefineActionResult.Conflict(
                    errorCode = if (restored.hasSubsequentEdits) {
                        DistillRefineErrorCodes.SUBSEQUENT_EDITS_CONFLICT
                    } else {
                        DistillRefineErrorCodes.MATERIAL_REVISION_CONFLICT
                    },
                    work = toPublicWork(cp, row.seq, includeItems = true),
                    currentMaterial = restored.current,
                    hasSubsequentEdits = restored.hasSubsequentEdits,
                )
                DistillMaterialRestoreResult.BackupFileMissing -> DistillRefineActionResult.Rejected(
                    errorCode = DistillErrorCodes.SOURCE_UNAVAILABLE,
                    work = toPublicWork(cp, row.seq, includeItems = true),
                )
                DistillMaterialRestoreResult.NotFound -> DistillRefineActionResult.Rejected(
                    errorCode = DistillRefineErrorCodes.MATERIAL_NOT_FOUND,
                    work = toPublicWork(cp, row.seq, includeItems = true),
                )
                DistillMaterialRestoreResult.NoBackup -> DistillRefineActionResult.Rejected(
                    errorCode = DistillRefineErrorCodes.NOTHING_TO_RESTORE,
                    work = toPublicWork(cp, row.seq, includeItems = true),
                )
            }
        }

        // Scope baseText inside a helper so it can be reclaimed before publishing and DB commit,
        // and verify SHA-256 via a fixed 64 KB buffer instead of copying the full book to UTF-8 bytes.
        val applied = buildAppliedResultFromBaseline(cp, nextItems)
            ?: return@withLock DistillRefineActionResult.Rejected(
                errorCode = DistillErrorCodes.SOURCE_UNAVAILABLE,
                work = toPublicWork(cp, row.seq, includeItems = true),
            )

        val oldAcceptedEditable = cp.items.filter { !it.markOnly && it.decision == DistillRefineItemDecision.ACCEPTED }
        val newAcceptedEditable = nextItems.filter { !it.markOnly && it.decision == DistillRefineItemDecision.ACCEPTED }
        val replacements = DistillRefineEngine.computeCurrentReplacements(oldAcceptedEditable, newAcceptedEditable)

        var committedCp: DistillRefineCheckpoint? = null
        var committedSeq: Long? = null
        val replaced = materials.replaceTextWithTransaction(
            materialId = cp.materialId,
            baseRevision = currentMaterial.revision,
            text = applied.text,
            sections = applied.sections,
            replacements = replacements,
            savePreRefineBackup = true,
            refineSessionId = cp.workId,
        ) { updatedMaterial, newTextFile ->
            val now = clock()
            val nextCp = cp.copy(
                appliedRevision = updatedMaterial.revision,
                appliedTextFile = newTextFile,
                restoredOriginal = false,
                items = nextItems,
                recentActions = appendActionReceipt(cp.recentActions, operationId, fingerprint),
                updatedAt = now,
            )
            val savedSeq = saveCheckpointInTx(nextCp, expectedSeq = row.seq)
                ?: return@replaceTextWithTransaction false
            committedCp = nextCp
            committedSeq = savedSeq
            true
        }

        when (replaced) {
            null -> DistillRefineActionResult.Conflict(
                errorCode = DistillRefineErrorCodes.SEQ_CONFLICT,
                work = get(workId, includeItems = true),
            )
            DistillMaterialResult.NotFound -> DistillRefineActionResult.Rejected(
                errorCode = DistillRefineErrorCodes.MATERIAL_NOT_FOUND,
                work = toPublicWork(cp, row.seq, includeItems = true),
            )
            is DistillMaterialResult.Conflict -> DistillRefineActionResult.Conflict(
                errorCode = DistillRefineErrorCodes.MATERIAL_REVISION_CONFLICT,
                work = toPublicWork(cp, row.seq, includeItems = true),
                currentMaterial = replaced.current,
                hasSubsequentEdits = replaced.current.revision != expectedMaterialRev,
            )
            is DistillMaterialResult.Updated -> {
                bumpTick()
                DistillRefineActionResult.Updated(
                    work = toPublicWork(committedCp!!, committedSeq!!, includeItems = true),
                    material = replaced.material,
                )
            }
        }
    }

    private fun buildAppliedResultFromBaseline(
        cp: DistillRefineCheckpoint,
        nextItems: List<DistillRefineItem>,
    ): DistillRefineAppliedResult? {
        val baseText = readFullText(cp.baseTextFile, cp.baseCharLength)
            ?.takeIf { sha256HexChunked(it) == cp.baseTextSha256 }
            ?: return null
        return DistillRefineEngine.applyAcceptedItems(baseText, cp.baseSections, nextItems)
    }

    /** Computes UTF-8 SHA-256 matching `DistillEntityCodec.sha256Hex` without copying full text to a ByteArray. */
    private fun sha256HexChunked(text: String): String {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        if (text.isEmpty()) {
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
        val encoder = Charsets.UTF_8.newEncoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPLACE)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPLACE)
        val chunkChars = 16 * 1024
        val byteBuf = java.nio.ByteBuffer.allocate(chunkChars * 4)
        var offset = 0
        while (offset < text.length) {
            var end = minOf(offset + chunkChars, text.length)
            if (end < text.length && text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) {
                end--
            }
            val charBuf = java.nio.CharBuffer.wrap(text, offset, end)
            val isLast = end >= text.length
            byteBuf.clear()
            encoder.encode(charBuf, byteBuf, isLast)
            if (isLast) {
                encoder.flush(byteBuf)
            }
            byteBuf.flip()
            if (byteBuf.hasRemaining()) {
                digest.update(byteBuf.array(), byteBuf.arrayOffset() + byteBuf.position(), byteBuf.remaining())
            }
            offset = end
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private suspend fun launchRunner(
        workId: String,
        materialId: String,
        restoreGen: String,
        target: DistillResolvedTarget,
    ) {
        val run = ActiveRun(workId = workId, materialId = materialId, restoreGeneration = restoreGen)
        runsMutex.withLock {
            activeRuns[workId] = run
        }
        val job = appScope.launch(Dispatchers.IO) {
            runWorkLoop(run, target)
        }
        run.coroutineJob = job
    }

    private suspend fun runWorkLoop(run: ActiveRun, target: DistillResolvedTarget) {
        foregroundKeepAlive(run.workId, true)
        try {
            val initial = loadWork(run.workId)?.second ?: return
            val baseText = readFullText(initial.baseTextFile, initial.baseCharLength)
                ?.takeIf { DistillEntityCodec.sha256Hex(it) == initial.baseTextSha256 }
            if (baseText == null) {
                finishFailedIfCurrent(run, null, DistillErrorCodes.SOURCE_UNAVAILABLE, null, false)
                return
            }
            val repeatedIndex = DistillRefineEngine.buildRepeatedLineIndex(
                text = baseText,
                bookTitle = initial.materialTitle,
                sections = initial.baseSections,
            )

            while (true) {
                // Step 1: Select next batch and persist RUNNING BEFORE any network call leaves.
                val prepared: Pair<DistillRefineCheckpoint, DistillRefineBatchSpec>? =
                    mutexFor(run.workId).withLock {
                        if (!isCurrent(run)) return@withLock null
                        val (row, cp) = loadWork(run.workId) ?: return@withLock null
                        if (run.stopRequested.get() || cp.stopRequested) {
                            val now = clock()
                            val stopped = cp.copy(
                                status = DistillRefineStatus.STOPPED,
                                stopRequested = false,
                                pauseRequested = false,
                                errorCode = DistillErrorCodes.STOPPED_BY_USER,
                                updatedAt = now,
                                finishedAt = now,
                            )
                            database.withTransaction { saveCheckpointInTx(stopped, expectedSeq = row.seq) }
                            bumpTick()
                            return@withLock null
                        }
                        if (run.pauseRequested.get() || cp.pauseRequested) {
                            val now = clock()
                            val paused = cp.copy(
                                status = DistillRefineStatus.PAUSED,
                                pauseRequested = false,
                                updatedAt = now,
                            )
                            database.withTransaction { saveCheckpointInTx(paused, expectedSeq = row.seq) }
                            bumpTick()
                            return@withLock null
                        }
                        if (cp.batches.any { it.status == DistillBatchStatus.UNCONFIRMED }) {
                            val now = clock()
                            val unconfirmed = cp.copy(
                                status = DistillRefineStatus.NEEDS_VERIFICATION,
                                errorCode = DistillErrorCodes.BATCH_UNCONFIRMED,
                                updatedAt = now,
                            )
                            database.withTransaction { saveCheckpointInTx(unconfirmed, expectedSeq = row.seq) }
                            bumpTick()
                            return@withLock null
                        }
                        val nextBatch = cp.batches.firstOrNull { it.status != DistillBatchStatus.DONE }
                        if (nextBatch == null) {
                            val now = clock()
                            val done = cp.copy(
                                status = DistillRefineStatus.COMPLETED,
                                pauseRequested = false,
                                stopRequested = false,
                                errorCode = null,
                                errorHttpStatus = null,
                                canRetryNonStream = false,
                                updatedAt = now,
                                finishedAt = now,
                            )
                            database.withTransaction { saveCheckpointInTx(done, expectedSeq = row.seq) }
                            bumpTick()
                            return@withLock null
                        }

                        val now = clock()
                        val markedBatch = nextBatch.copy(
                            status = DistillBatchStatus.RUNNING,
                            errorCode = null,
                            errorHttpStatus = null,
                            canRetryNonStream = false,
                        )
                        val runningCp = cp.copy(
                            status = if (cp.pauseRequested) DistillRefineStatus.PAUSING else DistillRefineStatus.RUNNING,
                            batches = cp.batches.map { if (it.id == markedBatch.id) markedBatch else it },
                            errorCode = null,
                            errorHttpStatus = null,
                            updatedAt = now,
                        )
                        val committed = database.withTransaction {
                            val fresh = dao.getMaterial(cp.materialId)
                            val preflightError = validateLiveMaterialBeforeSend(cp, fresh)
                            if (preflightError != null) {
                                val failedCp = cp.copy(
                                    status = DistillRefineStatus.FAILED,
                                    pauseRequested = false,
                                    stopRequested = false,
                                    errorCode = preflightError,
                                    errorHttpStatus = null,
                                    canRetryNonStream = false,
                                    updatedAt = now,
                                )
                                saveCheckpointInTx(failedCp, expectedSeq = row.seq)
                                return@withTransaction false
                            }
                            saveCheckpointInTx(runningCp, expectedSeq = row.seq) != null
                        }
                        if (!committed) {
                            bumpTick()
                            return@withLock null
                        }
                        bumpTick()
                        runningCp to markedBatch
                    }

                if (prepared == null) return
                val (runningCp, batch) = prepared

                // Re-verify every segment stays strictly within frozen allowed ranges before sending.
                val sentSegments = batch.segments.mapNotNull { seg ->
                    val inside = runningCp.effectiveRanges.any { it.start <= seg.start && it.end >= seg.end }
                    if (!inside || seg.start < 0 || seg.end > baseText.length || seg.end <= seg.start) {
                        null
                    } else {
                        DistillRefineResolvedSegment(seg, baseText.substring(seg.start, seg.end))
                    }
                }
                if (sentSegments.isEmpty()) {
                    markBatchDoneEmpty(run, batch.id)
                    continue
                }

                // Step 2: Execute exactly one model attempt with sendOnce = true and withoutPings = true.
                val assembled = DistillRefineEngine.assembleAttemptPrompt(sentSegments)
                val capture = DistillAttemptCapture()
                val trace = GenerationTrace(withoutPings = true, sendOnce = true)

                val outcome = try {
                    withContext(trace) {
                        DistillGeneration.executeSingleAttempt(
                            target = target,
                            assembled = assembled,
                            providerManager = providerManager,
                            usageRecorder = usageRecorder,
                            capture = capture,
                        )
                    }
                } catch (cancel: CancellationException) {
                    withContext(NonCancellable) {
                        handleCancelledBatch(run, batch.id, capture)
                    }
                    throw cancel
                } catch (error: Exception) {
                    val classified = DistillGeneration.classifyError(
                        error = error,
                        transport = target.transport,
                        notices = capture.notices,
                        hasPartialText = capture.visibleText.isNotBlank(),
                        exchange = trace.exchange,
                    )
                    val lostAfterSend = isAnswerLost(error, classified.errorCode, trace.exchange)
                    val isUnconfirmed = classified.isUnconfirmed || lostAfterSend
                    val canRetryNonStream = classified.canRetryNonStream ||
                        (isUnconfirmed && target.transport == DistillTransportMode.API_STREAM)
                    DistillGenerationOutcome(
                        status = if (isUnconfirmed) DistillJobStatus.NEEDS_VERIFICATION else DistillJobStatus.FAILED,
                        visibleText = capture.visibleText,
                        finishReasonRaw = capture.finishReasonRaw,
                        stopReason = null,
                        outputConfirmed = false,
                        usage = capture.usage,
                        receipt = capture.receipt,
                        notices = capture.notices,
                        transport = target.transport,
                        errorCode = classified.errorCode,
                        errorHttpStatus = classified.httpStatus,
                        canRetryNonStream = canRetryNonStream,
                    )
                }

                // Step 3: Classify, validate, and persist batch result before moving on.
                val shouldContinue = persistBatchOutcome(
                    run = run,
                    batch = batch,
                    sentSegments = sentSegments,
                    baseText = baseText,
                    repeatedIndex = repeatedIndex,
                    outcome = outcome,
                    capture = capture,
                    trace = trace,
                )
                if (!shouldContinue) return
            }
        } finally {
            withContext(NonCancellable) {
                runsMutex.withLock {
                    if (activeRuns[run.workId] === run) {
                        activeRuns.remove(run.workId)
                    }
                }
                foregroundKeepAlive(run.workId, false)
                bumpTick()
            }
        }
    }

    private suspend fun markBatchDoneEmpty(run: ActiveRun, batchId: String) {
        mutexFor(run.workId).withLock {
            if (!isCurrent(run)) return
            val (row, cp) = loadWork(run.workId) ?: return
            val nextCp = cp.copy(
                batches = cp.batches.map {
                    if (it.id == batchId) it.copy(status = DistillBatchStatus.DONE) else it
                },
                updatedAt = clock(),
            )
            database.withTransaction { saveCheckpointInTx(nextCp, expectedSeq = row.seq) }
            bumpTick()
        }
    }

    private suspend fun handleCancelledBatch(
        run: ActiveRun,
        batchId: String,
        capture: DistillAttemptCapture,
    ) {
        mutexFor(run.workId).withLock {
            if (!isCurrent(run)) return
            val (row, cp) = loadWork(run.workId) ?: return
            val now = clock()
            val nextBatches = cp.batches.map { b ->
                if (b.id == batchId) {
                    b.copy(
                        status = DistillBatchStatus.UNCONFIRMED,
                        usage = mergeUsage(b.usage, capture.usage),
                        errorCode = if (run.stopRequested.get()) DistillErrorCodes.STOPPED_BY_USER else DistillErrorCodes.UNCONFIRMED_RESULT,
                        inputReceiptStatus = capture.receipt.status,
                        notices = mergeNotices(b.notices, capture.notices),
                    )
                } else {
                    b
                }
            }
            val stopped = run.stopRequested.get() || cp.stopRequested
            val nextCp = cp.copy(
                status = if (stopped) DistillRefineStatus.STOPPED else DistillRefineStatus.NEEDS_VERIFICATION,
                stopRequested = false,
                pauseRequested = false,
                batches = nextBatches,
                usage = mergeUsage(cp.usage, capture.usage),
                notices = mergeNotices(cp.notices, capture.notices),
                errorCode = if (stopped) DistillErrorCodes.STOPPED_BY_USER else DistillErrorCodes.BATCH_UNCONFIRMED,
                updatedAt = now,
                finishedAt = if (stopped) now else null,
            )
            database.withTransaction { saveCheckpointInTx(nextCp, expectedSeq = row.seq) }
            bumpTick()
        }
    }

    private suspend fun persistBatchOutcome(
        run: ActiveRun,
        batch: DistillRefineBatchSpec,
        sentSegments: List<DistillRefineResolvedSegment>,
        baseText: String,
        repeatedIndex: DistillRefineEngine.RepeatedLineIndex,
        outcome: DistillGenerationOutcome,
        capture: DistillAttemptCapture,
        trace: GenerationTrace,
    ): Boolean = mutexFor(run.workId).withLock {
        if (!isCurrent(run)) return@withLock false
        val (row, cp) = loadWork(run.workId) ?: return@withLock false
        val now = clock()

        val answerLost = capture.error?.let { isAnswerLost(it, outcome.errorCode, trace.exchange) } == true
        val complete = outcome.status == DistillJobStatus.COMPLETED &&
            !outcome.receipt.isVerifiedIncomplete &&
            outcome.visibleText.isNotBlank()
        val combinedUsage = mergeUsage(cp.usage, outcome.usage)
        val combinedNotices = mergeNotices(cp.notices, outcome.notices)

        // 1. Unknown/lost delivery -> UNCONFIRMED; never auto-resend.
        if (!complete && (answerLost || outcome.status == DistillJobStatus.NEEDS_VERIFICATION)) {
            val batchErr = when {
                answerLost && trace.exchange.let { it != null && it.status == null } ->
                    outcome.errorCode ?: DistillErrorCodes.NETWORK_ERROR
                else -> outcome.errorCode ?: DistillErrorCodes.UNCONFIRMED_RESULT
            }
            val canRetryNonStream = outcome.canRetryNonStream ||
                outcome.transport == DistillTransportMode.API_STREAM
            val updatedBatch = batch.copy(
                status = DistillBatchStatus.UNCONFIRMED,
                usage = mergeUsage(batch.usage, outcome.usage),
                errorCode = batchErr,
                errorHttpStatus = outcome.errorHttpStatus,
                canRetryNonStream = canRetryNonStream,
                inputReceiptStatus = outcome.receipt.status,
                notices = mergeNotices(batch.notices, outcome.notices),
            )
            val nextCp = cp.copy(
                status = DistillRefineStatus.NEEDS_VERIFICATION,
                pauseRequested = false,
                stopRequested = false,
                batches = cp.batches.map { if (it.id == batch.id) updatedBatch else it },
                usage = combinedUsage,
                notices = combinedNotices,
                errorCode = DistillErrorCodes.BATCH_UNCONFIRMED,
                errorHttpStatus = outcome.errorHttpStatus,
                canRetryNonStream = canRetryNonStream,
                updatedAt = now,
            )
            database.withTransaction { saveCheckpointInTx(nextCp, expectedSeq = row.seq) }
            bumpTick()
            return@withLock false
        }

        // 2. Complete answer -> strict JSON parse + strict whitelist & literal match verification.
        if (complete) {
            when (val parsed = DistillRefineEngine.parseRawProposals(outcome.visibleText)) {
                DistillRefineRawParseResult.Invalid -> {
                    val failedBatch = batch.copy(
                        status = DistillBatchStatus.FAILED,
                        usage = mergeUsage(batch.usage, outcome.usage),
                        errorCode = DistillRefineErrorCodes.INVALID_RESPONSE,
                        errorHttpStatus = outcome.errorHttpStatus,
                        canRetryNonStream = outcome.canRetryNonStream,
                        inputReceiptStatus = outcome.receipt.status,
                        notices = mergeNotices(batch.notices, outcome.notices),
                    )
                    val nextCp = cp.copy(
                        status = DistillRefineStatus.FAILED,
                        pauseRequested = false,
                        batches = cp.batches.map { if (it.id == batch.id) failedBatch else it },
                        usage = combinedUsage,
                        notices = combinedNotices,
                        errorCode = DistillRefineErrorCodes.INVALID_RESPONSE,
                        errorHttpStatus = outcome.errorHttpStatus,
                        canRetryNonStream = outcome.canRetryNonStream,
                        updatedAt = now,
                    )
                    database.withTransaction { saveCheckpointInTx(nextCp, expectedSeq = row.seq) }
                    bumpTick()
                    return@withLock false
                }
                is DistillRefineRawParseResult.Parsed -> {
                    val validation = DistillRefineEngine.validateBatchProposals(
                        batchId = batch.id,
                        proposals = parsed.proposals,
                        sentSegments = sentSegments,
                        baseText = baseText,
                        sections = cp.baseSections,
                        effectiveRanges = cp.effectiveRanges,
                        repeatedIndex = repeatedIndex,
                        existingItems = cp.items,
                    )
                    val updatedBatch = batch.copy(
                        status = DistillBatchStatus.DONE,
                        itemCount = validation.accepted.size,
                        rejectedCount = validation.rejected.size,
                        usage = mergeUsage(batch.usage, outcome.usage),
                        errorCode = null,
                        errorHttpStatus = null,
                        canRetryNonStream = false,
                        inputReceiptStatus = outcome.receipt.status,
                        notices = mergeNotices(batch.notices, outcome.notices),
                    )
                    val mergedItems = (cp.items + validation.accepted).sortedBy { it.start }
                    val nextReasonCounts = LinkedHashMap(cp.rejectedReasonCounts)
                    for (rej in validation.rejected) {
                        val key = rej.reason.name.lowercase()
                        nextReasonCounts[key] = (nextReasonCounts[key] ?: 0) + 1
                    }
                    val nextRejectedList = (cp.rejectedItems + validation.rejected).takeLast(MAX_STORED_REJECTED_ITEMS)
                    val nextCp = cp.copy(
                        batches = cp.batches.map { if (it.id == batch.id) updatedBatch else it },
                        items = mergedItems,
                        rejectedItems = nextRejectedList,
                        rejectedCount = cp.rejectedCount + validation.rejected.size,
                        rejectedReasonCounts = nextReasonCounts,
                        usage = combinedUsage,
                        notices = combinedNotices,
                        updatedAt = now,
                    )
                    database.withTransaction { saveCheckpointInTx(nextCp, expectedSeq = row.seq) }
                    bumpTick()
                    return@withLock true
                }
            }
        }

        // 3. Explicit context-too-large failure (NOT timeout / disconnect) -> shrink batch if possible.
        val effectiveErrorCode = when {
            outcome.receipt.status == DistillReceiptStatus.PARTIAL -> DistillErrorCodes.INPUT_PARTIAL
            else -> outcome.errorCode ?: DistillErrorCodes.OUTPUT_INCOMPLETE
        }
        if (effectiveErrorCode in DistillBatchExecutor.TOO_LARGE) {
            val halves = DistillRefineEngine.splitBatch(batch, baseText)
            if (halves != null) {
                val expanded = cp.batches.flatMap { existing ->
                    if (existing.id == batch.id) halves else listOf(existing)
                }.mapIndexed { idx, b -> b.copy(orderIndex = idx) }
                val nextCp = cp.copy(
                    batches = expanded,
                    usage = combinedUsage,
                    notices = combinedNotices,
                    updatedAt = now,
                )
                database.withTransaction { saveCheckpointInTx(nextCp, expectedSeq = row.seq) }
                bumpTick()
                return@withLock true
            }
        }

        // 4. All other failures -> mark batch & work FAILED, preserving finished batches and items.
        val failedBatch = batch.copy(
            status = DistillBatchStatus.FAILED,
            usage = mergeUsage(batch.usage, outcome.usage),
            errorCode = effectiveErrorCode,
            errorHttpStatus = outcome.errorHttpStatus,
            canRetryNonStream = outcome.canRetryNonStream,
            inputReceiptStatus = outcome.receipt.status,
            notices = mergeNotices(batch.notices, outcome.notices),
        )
        val nextCp = cp.copy(
            status = DistillRefineStatus.FAILED,
            pauseRequested = false,
            batches = cp.batches.map { if (it.id == batch.id) failedBatch else it },
            usage = combinedUsage,
            notices = combinedNotices,
            errorCode = effectiveErrorCode,
            errorHttpStatus = outcome.errorHttpStatus,
            canRetryNonStream = outcome.canRetryNonStream,
            updatedAt = now,
        )
        database.withTransaction { saveCheckpointInTx(nextCp, expectedSeq = row.seq) }
        bumpTick()
        return@withLock false
    }

    private suspend fun finishFailedIfCurrent(
        run: ActiveRun,
        batchId: String?,
        errorCode: String,
        httpStatus: Int?,
        canRetryNonStream: Boolean,
    ) {
        mutexFor(run.workId).withLock {
            if (!isCurrent(run)) return
            val (row, cp) = loadWork(run.workId) ?: return
            val now = clock()
            val nextBatches = if (batchId == null) {
                cp.batches
            } else {
                cp.batches.map {
                    if (it.id == batchId) {
                        it.copy(
                            status = DistillBatchStatus.FAILED,
                            errorCode = errorCode,
                            errorHttpStatus = httpStatus,
                            canRetryNonStream = canRetryNonStream,
                        )
                    } else {
                        it
                    }
                }
            }
            val nextCp = cp.copy(
                status = DistillRefineStatus.FAILED,
                pauseRequested = false,
                stopRequested = false,
                batches = nextBatches,
                errorCode = errorCode,
                errorHttpStatus = httpStatus,
                canRetryNonStream = canRetryNonStream,
                updatedAt = now,
            )
            database.withTransaction { saveCheckpointInTx(nextCp, expectedSeq = row.seq) }
            bumpTick()
        }
    }

    private fun hasInvalidExcludedRanges(excluded: List<DistillTextRange>, charLength: Int): Boolean =
        excluded.any { it.start < 0 || it.end > charLength || it.start >= it.end }

    private fun needsExclusionReview(material: DistillMaterial): Boolean =
        material.rangesNeedReview || hasInvalidExcludedRanges(material.excluded, material.charLength)

    private fun needsExclusionReview(entity: DistillMaterialEntity): Boolean =
        entity.rangesNeedReview ||
            hasInvalidExcludedRanges(DistillEntityCodec.decodeTextRanges(entity.excludedJson), entity.charLength)

    private fun expectedCurrentExcluded(cp: DistillRefineCheckpoint): List<DistillTextRange> {
        val baseExcluded = DistillMaterialService.normalizeRanges(cp.baseExcluded)
        if (baseExcluded.isEmpty() || cp.appliedRevision == null) return baseExcluded
        val acceptedEdits = cp.items
            .filter { !it.markOnly && it.decision == DistillRefineItemDecision.ACCEPTED && it.replacement != null }
            .sortedBy { it.start }
        if (acceptedEdits.isEmpty()) return baseExcluded
        return DistillMaterialService.normalizeRanges(
            baseExcluded.map { range ->
                var shift = 0
                for (edit in acceptedEdits) {
                    val replacement = edit.replacement ?: continue
                    if (edit.end <= range.start) {
                        shift += replacement.length - (edit.end - edit.start)
                    } else if (edit.start >= range.end) {
                        break
                    }
                }
                DistillTextRange(range.start + shift, range.end + shift)
            },
        )
    }

    private fun validateLiveMaterialBeforeSend(
        cp: DistillRefineCheckpoint,
        fresh: DistillMaterialEntity?,
    ): String? {
        if (fresh == null || fresh.styleId != cp.styleId || fresh.deletedAt != null) {
            return DistillRefineErrorCodes.MATERIAL_NOT_FOUND
        }
        if (needsExclusionReview(fresh)) {
            return DistillErrorCodes.RANGES_NEED_REVIEW
        }
        val expectedMaterialRev = cp.appliedRevision ?: cp.baseRevision
        if (fresh.revision != expectedMaterialRev) {
            return DistillErrorCodes.SOURCE_MISMATCH
        }
        if (cp.restoredOriginal && cp.appliedTextFile != null && cp.appliedTextFile != cp.baseTextFile) {
            return DistillErrorCodes.SOURCE_MISMATCH
        }
        val expectedTextFile = if (cp.appliedRevision != null) cp.appliedTextFile else cp.baseTextFile
        if (expectedTextFile != null && fresh.textFile != expectedTextFile) {
            return DistillErrorCodes.SOURCE_MISMATCH
        }
        val currentExcluded = DistillMaterialService.normalizeRanges(
            DistillEntityCodec.decodeTextRanges(fresh.excludedJson),
        )
        if (currentExcluded != expectedCurrentExcluded(cp)) {
            return DistillErrorCodes.SOURCE_MISMATCH
        }
        return null
    }

    private fun isAnswerLost(error: Throwable, errorCode: String?, exchange: GenerationTrace.Exchange?): Boolean {
        if (DistillGeneration.isAnswerLost(error, errorCode, exchange)) return true
        if (exchange == null || !exchange.sent) return false
        val hasIoFailure = exchange.failure != null ||
            generateSequence(error) { it.cause }.take(16).any { it is IOException }
        return when (exchange.status) {
            null -> hasIoFailure
            in 200..299 -> when (errorCode) {
                DistillErrorCodes.STREAM_INCOMPATIBLE,
                DistillErrorCodes.UNCONFIRMED_RESULT,
                -> true
                null,
                DistillErrorCodes.NETWORK_ERROR,
                DistillErrorCodes.NETWORK_TIMEOUT,
                -> hasIoFailure
                else -> false
            }
            else -> false
        }
    }

    private fun isCurrent(run: ActiveRun): Boolean =
        readRestoreGenerationOrNull() == run.restoreGeneration

    private fun requireRestoreGeneration(): String =
        restoreGenerationProvider()

    /**
     * Reads current storage restore generation without ever mapping read errors to `""`
     * (the valid initial generation). Returns `null` on failure so any generation equality
     * check fails closed.
     */
    private fun readRestoreGenerationOrNull(): String? =
        runCatching { restoreGenerationProvider() }.getOrNull()

    private fun resolveTarget(
        requestSelection: DistillModelSelection?,
        styleSelection: DistillModelSelection?,
        defaultSelection: DistillModelSelection?,
    ): DistillModelResolution = DistillGeneration.resolveTarget(
        settings = settingsStore.settingsFlow.value,
        requestSelection = requestSelection,
        styleSelection = styleSelection,
        configDefaultSelection = defaultSelection,
    )

    private data class LoadedMaterialContext(
        val entity: DistillMaterialEntity,
        val material: DistillMaterial,
        val styleModel: DistillModelSelection?,
        val defaultModel: DistillModelSelection?,
    )

    private suspend fun loadMaterialAndStyleModel(
        styleId: String,
        materialId: String,
    ): LoadedMaterialContext? {
        val material = loadMaterial(styleId, materialId) ?: return null
        return database.withTransaction {
            val style = dao.getStyle(styleId)?.takeIf { it.deletedAt == null } ?: return@withTransaction null
            val entity = dao.getMaterial(materialId)?.takeIf { it.styleId == styleId } ?: return@withTransaction null
            val defaultConfig = DistillEntityCodec.decodeConfigEntity(dao.getConfig(DISTILL_DEFAULT_CONFIG_KEY))
            LoadedMaterialContext(
                entity = entity,
                material = material,
                styleModel = DistillEntityCodec.decodeModelSelection(style.modelConfigJson),
                defaultModel = defaultConfig.defaultModel,
            )
        }
    }

    private suspend fun loadMaterial(styleId: String, materialId: String): DistillMaterial? =
        materials.get(materialId)?.takeIf { it.styleId == styleId }

    private fun readFullText(textFile: String, charLength: Int): String? {
        if (charLength <= 0) return ""
        return materialStore.readText(textFile, listOf(DistillTextRange(0, charLength)))?.single()
    }

    private suspend fun loadWork(workId: String): Pair<DistillWorkEntity, DistillRefineCheckpoint>? =
        database.withTransaction {
            val row = dao.getWork(workId)?.takeIf { it.kind == DISTILL_WORK_KIND_REFINE } ?: return@withTransaction null
            val cp = decodeCheckpoint(row) ?: return@withTransaction null
            row to cp
        }

    private suspend fun listInternal(
        styleId: String,
        materialId: String?,
    ): List<Pair<DistillWorkEntity, DistillRefineCheckpoint>> = database.withTransaction {
        dao.listWorkByKind(styleId, DISTILL_WORK_KIND_REFINE)
            .mapNotNull { row ->
                val cp = decodeCheckpoint(row) ?: return@mapNotNull null
                if (materialId != null && cp.materialId != materialId) return@mapNotNull null
                row to cp
            }
    }

    private suspend fun decodeCheckpoint(row: DistillWorkEntity): DistillRefineCheckpoint? {
        val raw = DistillChunkCodec.readBlob(dao, row.payloadBlobId)
        if (raw.isBlank()) return null
        return runCatching { JsonInstant.decodeFromString<DistillRefineCheckpoint>(raw) }.getOrNull()
    }

    private suspend fun saveCheckpointInTx(
        checkpoint: DistillRefineCheckpoint,
        expectedSeq: Long?,
    ): Long? {
        val existing = dao.getWork(checkpoint.workId)
        if (expectedSeq != null && (existing == null || existing.seq != expectedSeq)) {
            return null
        }
        val nextSeq = (existing?.seq ?: 0L) + 1L
        val sanitized = if (checkpoint.baseSections.any { it.preview.isNotEmpty() }) {
            checkpoint.copy(baseSections = checkpoint.baseSections.stripPreviewsForSnapshot())
        } else {
            checkpoint
        }
        val json = JsonInstant.encodeBuffered(DistillRefineCheckpoint.serializer(), sanitized)
        val newBlobId = DistillChunkCodec.writeBlob(dao, json)
        val pinnedFiles = buildList {
            if (checkpoint.baseTextFile.isNotBlank()) add(checkpoint.baseTextFile)
            checkpoint.appliedTextFile?.takeIf { it.isNotBlank() && it != checkpoint.baseTextFile }?.let(::add)
        }
        val row = DistillWorkEntity(
            id = checkpoint.workId,
            styleId = checkpoint.styleId,
            kind = DISTILL_WORK_KIND_REFINE,
            status = checkpoint.status.name,
            seq = nextSeq,
            payloadBlobId = newBlobId,
            updatedAt = checkpoint.updatedAt,
            processToken = checkpoint.processToken,
            restoreGeneration = checkpoint.restoreGeneration,
            referencedFilesJson = JsonInstant.encodeToString(pinnedFiles),
        )
        dao.upsertWork(row)
        if (existing != null && existing.payloadBlobId != newBlobId) {
            DistillChunkCodec.deleteBlobIfUnreferenced(dao, existing.payloadBlobId)
        }
        return nextSeq
    }

    private suspend fun toPublicWork(
        cp: DistillRefineCheckpoint,
        seq: Long,
        includeItems: Boolean,
    ): DistillRefineWork {
        val inCurrentProcess = runsMutex.withLock {
            val run = activeRuns[cp.workId]
            run != null &&
                cp.status.isActive &&
                cp.processToken == processToken &&
                run.restoreGeneration == readRestoreGenerationOrNull()
        }
        val scannedChars = cp.batches
            .filter { it.status == DistillBatchStatus.DONE }
            .sumOf { it.charLength }
        var pendingCount = 0
        var acceptedCount = 0
        var ignoredCount = 0
        var markOnlyCount = 0
        for (item in cp.items) {
            if (item.markOnly) markOnlyCount++
            when (item.decision) {
                DistillRefineItemDecision.PENDING -> pendingCount++
                DistillRefineItemDecision.ACCEPTED -> acceptedCount++
                DistillRefineItemDecision.IGNORED -> ignoredCount++
            }
        }
        return DistillRefineWork(
            id = cp.workId,
            styleId = cp.styleId,
            materialId = cp.materialId,
            materialTitle = cp.materialTitle,
            baseRevision = cp.baseRevision,
            appliedRevision = cp.appliedRevision,
            seq = seq,
            mode = cp.mode,
            scope = cp.scope,
            status = cp.status,
            pauseRequested = cp.pauseRequested,
            stopRequested = cp.stopRequested,
            modelSelection = cp.modelSelection,
            transport = cp.transport,
            effectiveRanges = cp.effectiveRanges,
            totalChars = cp.totalChars,
            scannedChars = scannedChars,
            batches = cp.batches.map { it.toPublic() },
            items = if (includeItems) cp.items else emptyList(),
            totalItemCount = cp.items.size,
            pendingItemCount = pendingCount,
            acceptedItemCount = acceptedCount,
            ignoredItemCount = ignoredCount,
            markOnlyItemCount = markOnlyCount,
            rejectedCount = cp.rejectedCount,
            rejectedReasonCounts = cp.rejectedReasonCounts,
            usage = cp.usage,
            notices = cp.notices,
            errorCode = cp.errorCode,
            errorHttpStatus = cp.errorHttpStatus,
            canRetryNonStream = cp.canRetryNonStream,
            hasUnconfirmedBatch = cp.batches.any { it.status == DistillBatchStatus.UNCONFIRMED },
            canRestoreOriginal = canRestore(cp) && materials.hasPreRefineBackupForSession(cp.materialId, cp.workId),
            restoredOriginal = cp.restoredOriginal,
            inCurrentProcess = inCurrentProcess,
            createdAt = cp.createdAt,
            updatedAt = cp.updatedAt,
            finishedAt = cp.finishedAt,
        )
    }

    private fun canRestore(cp: DistillRefineCheckpoint): Boolean =
        cp.appliedRevision != null &&
            !cp.restoredOriginal &&
            cp.items.any { !it.markOnly && it.decision == DistillRefineItemDecision.ACCEPTED }

    private fun startFingerprint(params: DistillRefineStartParams): String = DistillEntityCodec.sha256Hex(
        listOf(
            params.styleId,
            params.materialId,
            params.baseRevision?.toString().orEmpty(),
            params.mode.name,
            params.scope.name,
            params.modelOverride?.let { JsonInstant.encodeToString(it) }.orEmpty(),
        ).joinToString("|"),
    )

    private fun resumeFingerprint(workId: String, params: DistillRefineResumeParams): String = DistillEntityCodec.sha256Hex(
        listOf(
            "resume",
            workId,
            params.resendUnconfirmed.toString(),
            params.streamOverride?.toString().orEmpty(),
            params.modelOverride?.let { JsonInstant.encodeToString(it) }.orEmpty(),
        ).joinToString("|"),
    )

    private fun isReplayedAction(cp: DistillRefineCheckpoint, operationId: String, fingerprint: String): Boolean =
        operationId.isNotBlank() && cp.recentActions.any { it.operationId == operationId && it.fingerprint == fingerprint }

    private fun hasConflictingAction(cp: DistillRefineCheckpoint, operationId: String, fingerprint: String): Boolean =
        operationId.isNotBlank() && cp.recentActions.any { it.operationId == operationId && it.fingerprint != fingerprint }

    private fun appendActionReceipt(
        existing: List<DistillRefineActionReceipt>,
        operationId: String,
        fingerprint: String,
    ): List<DistillRefineActionReceipt> {
        if (operationId.isBlank()) return existing
        val filtered = existing.filterNot { it.operationId == operationId }
        return (filtered + DistillRefineActionReceipt(operationId, fingerprint)).takeLast(MAX_ACTION_RECEIPTS)
    }

    private fun mergeUsage(a: DistillJobUsage, b: DistillJobUsage): DistillJobUsage = when {
        a.state == DistillUsageState.UNKNOWN && a.promptTokens == null && a.completionTokens == null && a.totalTokens == null -> b
        b.state == DistillUsageState.UNKNOWN && b.promptTokens == null && b.completionTokens == null && b.totalTokens == null -> a
        else -> a + b
    }

    private fun mergeNotices(a: DistillAgyNotices, b: DistillAgyNotices): DistillAgyNotices = DistillAgyNotices(
        compacted = a.compacted || b.compacted,
        currentSummary = a.currentSummary || b.currentSummary,
        historySummary = a.historySummary || b.historySummary,
        budgetError = a.budgetError || b.budgetError,
        noAnswerRequest = a.noAnswerRequest || b.noAnswerRequest,
    )

    companion object {
        private const val MAX_STORED_REJECTED_ITEMS = 200
        private const val MAX_ACTION_RECEIPTS = 64
        private val ACTIVE_WORK_STATUSES = setOf("QUEUED", "RUNNING", "PAUSING", "STOPPING")

        /** Extracts material `.text` file names pinned by a serialized refine checkpoint for GC. */
        fun extractReferencedMaterialFiles(payloadJson: String): Set<String> {
            if (payloadJson.isBlank()) return emptySet()
            val cp = runCatching { JsonInstant.decodeFromString<DistillRefineCheckpoint>(payloadJson) }.getOrNull()
                ?: return emptySet()
            return buildSet {
                if (cp.baseTextFile.isNotBlank()) add(cp.baseTextFile)
                cp.appliedTextFile?.takeIf { it.isNotBlank() }?.let(::add)
            }
        }
    }
}
