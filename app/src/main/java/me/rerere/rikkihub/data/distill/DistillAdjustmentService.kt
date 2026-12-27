package me.rerere.rikkihub.data.distill

import android.content.Context
import android.util.Log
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
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import me.rerere.ai.provider.GenerationTrace
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.service.DistillForegroundService
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.encodeBuffered
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.uuid.Uuid

private const val TAG = "DistillAdjustService"
private const val DISTILL_OP_ADJUSTMENT = "distill_adjust"
private const val DISTILL_OP_ADJUSTMENT_PREFIX = "distill_adjust:"
private const val MAX_REFERENCE_SOURCE_CHARS = 12_000
private const val STREAM_PERSIST_INTERVAL_MS = 350L

/**
 * Application-scoped AI style adjustment service for selection, single-block, whole-style, and
 * candidate continue-adjust runs.
 *
 * Persists durable checkpoints in `distill_work` (`kind = "adjustment"`), freezes full effective
 * style blocks and output format at start time (never reading mutable live drafts or unconfirmed
 * candidate IDs later), verifies material revisions / exclusions / availability before reading any
 * original book text, runs single-attempt execution via [DistillGeneration], and writes the parsed
 * [DistillCandidate] atomically with the terminal work update.
 */
class DistillAdjustmentService(
    private val context: Context,
    private val appScope: CoroutineScope,
    private val database: AppDatabase,
    private val repository: DistillRepository,
    private val settingsStore: SettingsStore,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder?,
    private val materialStore: DistillMaterialStore,
    private val restoreGenerationProvider: () -> String = { distillStorageRestoreGeneration(context) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val foregroundKeepAlive: (workId: String, acquire: Boolean) -> Unit = { workId, acquire ->
        if (acquire) DistillForegroundService.acquire(context, "adjust:$workId")
        else DistillForegroundService.release(context, "adjust:$workId")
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
        val restoreGeneration: String,
        val stopRequested: AtomicBoolean = AtomicBoolean(false),
        @Volatile var coroutineJob: Job? = null,
    )

    private fun mutexFor(workId: String): Mutex =
        workMutexes.computeIfAbsent(workId) { Mutex() }

    private fun notifyChanged() {
        versionTick.update { it + 1L }
    }

    // ---- Observation & queries ----

    fun observeWorks(styleId: String): Flow<List<DistillAdjustmentWork>> =
        combine(dao.observeWorkForStyle(styleId), versionTick) { rows, _ -> rows }
            .onStart { ensureReconciled() }
            .combine(MutableStateFlow(Unit)) { rows, _ ->
                if (rows.none { it.kind == DistillWorkKind.ADJUSTMENT }) return@combine emptyList()
                listWorks(styleId)
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)

    fun observeWork(workId: String): Flow<DistillAdjustmentWork?> =
        combine(dao.observeWork(workId), versionTick) { row, _ -> row }
            .onStart { ensureReconciled() }
            .combine(MutableStateFlow(Unit)) { row, _ ->
                if (row == null || row.kind != DistillWorkKind.ADJUSTMENT) return@combine null
                getWork(workId)
            }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)

    suspend fun listWorks(styleId: String): List<DistillAdjustmentWork> = withContext(Dispatchers.IO) {
        ensureReconciled()
        database.withTransaction {
            dao.listWorkByKind(styleId, DistillWorkKind.ADJUSTMENT).mapNotNull { row ->
                decodeCheckpointInTx(row)?.toPublicWork()
            }
        }
    }

    suspend fun getWork(workId: String): DistillAdjustmentWork? = withContext(Dispatchers.IO) {
        ensureReconciled()
        database.withTransaction {
            val row = dao.getWork(workId)?.takeIf { it.kind == DistillWorkKind.ADJUSTMENT }
                ?: return@withTransaction null
            decodeCheckpointInTx(row)?.toPublicWork()
        }
    }

    // ---- Startup & restore-generation reconciliation ----

    suspend fun reconcileOrphanedWorks() = withContext(Dispatchers.IO) {
        val currentGen = restoreGenerationProvider()
        reconcileMutex.withLock {
            val now = clock()
            val orphanedIds = database.withTransaction {
                val rows = dao.listAllWorkByKind(DistillWorkKind.ADJUSTMENT)
                val updatedIds = ArrayList<String>()
                for (row in rows) {
                    val status = DistillAdjustmentWorkStatus.fromWire(row.status)
                    val staleProcess = row.processToken != processToken || row.restoreGeneration != currentGen
                    if (!staleProcess) continue
                    val cp = decodeCheckpointInTx(row)
                    // 备份冻结只改了行状态，正文里仍是进行中，恢复后会一直显示运行中。
                    if (status.isActive || cp?.status?.isActive == true) {
                        val nextSeq = row.seq + 1L
                        val nextStatus = DistillAdjustmentWorkStatus.NEEDS_VERIFICATION
                        val updatedBlob = if (cp != null) {
                            val nextCp = cp.copy(
                                seq = nextSeq,
                                status = nextStatus,
                                errorCode = cp.errorCode ?: DistillErrorCodes.PROCESS_INTERRUPTED,
                                updatedAt = now,
                                finishedAt = now,
                            )
                            DistillChunkCodec.writeBlob(dao, encodeCheckpoint(nextCp))
                        } else {
                            row.payloadBlobId
                        }
                        dao.upsertWork(
                            row.copy(
                                status = nextStatus.wireValue,
                                seq = nextSeq,
                                payloadBlobId = updatedBlob,
                                processToken = "",
                                updatedAt = now,
                            ),
                        )
                        if (updatedBlob != row.payloadBlobId) {
                            DistillChunkCodec.deleteBlobIfUnreferenced(dao, row.payloadBlobId)
                        }
                        updatedIds.add(row.id)
                    }
                }
                updatedIds
            }
            reconciledGeneration = currentGen
            if (orphanedIds.isNotEmpty()) {
                notifyChanged()
            }
        }
    }

    private suspend fun ensureReconciled() {
        val currentGen = restoreGenerationProvider()
        if (reconciledGeneration == currentGen) return
        reconcileOrphanedWorks()
    }

    // ---- Preview ----

    suspend fun previewAdjustment(request: DistillAdjustmentStartRequest): DistillAdjustmentPreview =
        withContext(Dispatchers.IO) {
            ensureReconciled()
            val settings = settingsStore.settingsFlow.value
            val prepared = database.withTransaction {
                preparePlanInTx(request = request, settings = settings, loadSourceText = false)
            }
            DistillAdjustmentPreview(
                styleId = request.styleId,
                styleRevision = prepared.styleRevision,
                scopeMode = request.scopeMode,
                requestedSourceMode = request.sourceMode,
                effectiveSourceMode = prepared.effectiveSourceMode,
                targets = prepared.targets,
                lockedBlockIds = prepared.lockedBlockIds,
                modelSelection = prepared.modelSelection,
                modelErrorCode = prepared.modelErrorCode,
                sources = prepared.sources.map { it.copy(textFile = null) },
                sourceNotice = prepared.sourceNotice,
                blockingErrorCode = prepared.blockingErrorCode,
                canFallbackPromptOnly = prepared.canFallbackPromptOnly,
            )
        }

    // ---- Start adjustment ----

    suspend fun startAdjustment(request: DistillAdjustmentStartRequest): DistillAdjustmentStartResult =
        withContext(Dispatchers.IO) {
            ensureReconciled()
            val opId = request.operationId.ifBlank { Uuid.random().toString() }
            val normalizedRequest = request.copy(operationId = opId)
            val gen = restoreGenerationProvider()
            val opKey = "$DISTILL_OP_ADJUSTMENT_PREFIX$opId"
            val fingerprint = computeStartFingerprint(normalizedRequest)
            val settings = settingsStore.settingsFlow.value
            val now = clock()

            val creation = database.withTransaction {
                val existingOp = dao.getOperation(opKey)
                if (existingOp != null &&
                    existingOp.restoreGeneration == gen &&
                    existingOp.domain == DISTILL_OP_ADJUSTMENT &&
                    existingOp.targetId == normalizedRequest.styleId
                ) {
                    if (existingOp.fingerprint.isNotBlank() && existingOp.fingerprint != fingerprint) {
                        return@withTransaction StartTxOutcome.Rejected(
                            DistillAdjustmentStartResult.Rejected(
                                errorCode = DistillErrorCodes.OPERATION_CONFLICT,
                            ),
                        )
                    }
                    val existingWorkId = existingOp.payloadBlobId
                        .takeIf { it.isNotBlank() }
                        ?.let { DistillChunkCodec.readBlob(dao, it) }
                        ?.trim()
                    if (!existingWorkId.isNullOrBlank()) {
                        val workRow = dao.getWork(existingWorkId)
                            ?.takeIf { it.kind == DistillWorkKind.ADJUSTMENT && it.styleId == normalizedRequest.styleId }
                        val cp = workRow?.let { decodeCheckpointInTx(it) }
                        if (cp != null) {
                            return@withTransaction StartTxOutcome.Reused(cp.toPublicWork())
                        }
                    }
                }

                if (normalizedRequest.instruction.isBlank()) {
                    return@withTransaction StartTxOutcome.Rejected(
                        DistillAdjustmentStartResult.Rejected(
                            errorCode = DistillAdjustmentErrorCodes.EMPTY_INSTRUCTION,
                        ),
                    )
                }

                val plan = preparePlanInTx(
                    request = normalizedRequest,
                    settings = settings,
                    loadSourceText = true,
                )
                if (plan.blockingErrorCode != null) {
                    return@withTransaction StartTxOutcome.Rejected(
                        DistillAdjustmentStartResult.Rejected(
                            errorCode = plan.blockingErrorCode,
                            currentStyleRevision = plan.styleRevision.takeIf { it > 0L },
                            modelSelection = plan.modelSelection,
                            sources = plan.sources.map { it.copy(textFile = null) },
                            canFallbackPromptOnly = plan.canFallbackPromptOnly,
                            currentCandidate = plan.currentCandidate,
                        ),
                    )
                }
                val resolvedTarget = plan.resolvedModelTarget ?: return@withTransaction StartTxOutcome.Rejected(
                    DistillAdjustmentStartResult.Rejected(
                        errorCode = plan.modelErrorCode ?: DistillErrorCodes.NO_MODEL,
                        currentStyleRevision = plan.styleRevision,
                        modelSelection = plan.modelSelection,
                    ),
                )

                val workId = Uuid.random().toString()
                val checkpoint = DistillAdjustmentCheckpoint(
                    workId = workId,
                    styleId = normalizedRequest.styleId,
                    operationId = opId,
                    seq = 1L,
                    status = DistillAdjustmentWorkStatus.QUEUED,
                    baseStyleRevision = plan.styleRevision,
                    scopeMode = normalizedRequest.scopeMode,
                    requestedSourceMode = normalizedRequest.sourceMode,
                    effectiveSourceMode = plan.effectiveSourceMode,
                    instruction = normalizedRequest.instruction.trim(),
                    lockedBlockIds = plan.lockedBlockIds,
                    frozenBlocks = plan.frozenBlocks,
                    frozenOutputFormat = plan.frozenOutputFormat,
                    frozenTemplateSnapshot = plan.frozenTemplateSnapshot,
                    targets = plan.targets,
                    modelSelection = resolvedTarget.selectionSnapshot,
                    sources = plan.sources,
                    sourceNotice = plan.sourceNotice,
                    sourceExcerptsText = plan.sourceExcerptsText,
                    sourceCandidateId = normalizedRequest.sourceCandidateId,
                    sourceCandidateRevision = plan.sourceCandidateRevision,
                    createdAt = now,
                    updatedAt = now,
                )
                val payloadBlob = DistillChunkCodec.writeBlob(dao, encodeCheckpoint(checkpoint))
                val referencedFiles = plan.sources
                    .mapNotNull { it.textFile?.takeIf(DistillMaterialFiles::isValidName) }
                    .distinct()
                dao.upsertWork(
                    DistillWorkEntity(
                        id = workId,
                        styleId = normalizedRequest.styleId,
                        kind = DistillWorkKind.ADJUSTMENT,
                        status = DistillAdjustmentWorkStatus.QUEUED.wireValue,
                        seq = 1L,
                        payloadBlobId = payloadBlob,
                        updatedAt = now,
                        processToken = processToken,
                        restoreGeneration = gen,
                        referencedFilesJson = JsonInstant.encodeToString(referencedFiles),
                    ),
                )
                val opBlob = DistillChunkCodec.writeBlob(dao, workId)
                dao.upsertOperation(
                    DistillOperationEntity(
                        operationId = opKey,
                        domain = DISTILL_OP_ADJUSTMENT,
                        targetId = normalizedRequest.styleId,
                        restoreGeneration = gen,
                        fingerprint = fingerprint,
                        status = DistillOperationStatus.APPLIED.name,
                        payloadBlobId = opBlob,
                        createdAt = now,
                        updatedAt = now,
                    ),
                )
                StartTxOutcome.Created(
                    checkpoint = checkpoint,
                    resolvedTarget = resolvedTarget,
                    restoreGeneration = gen,
                )
            }

            when (creation) {
                is StartTxOutcome.Rejected -> creation.result
                is StartTxOutcome.Reused -> DistillAdjustmentStartResult.Accepted(
                    work = creation.work,
                    reusedExisting = true,
                )
                is StartTxOutcome.Created -> {
                    notifyChanged()
                    launchExecution(
                        workId = creation.checkpoint.workId,
                        resolvedTarget = creation.resolvedTarget,
                        restoreGeneration = creation.restoreGeneration,
                    )
                    DistillAdjustmentStartResult.Accepted(
                        work = creation.checkpoint.toPublicWork(),
                        reusedExisting = false,
                    )
                }
            }
        }

    // ---- Control: stop / explicit retry ----

    suspend fun stopWork(workId: String): DistillAdjustmentControlResult = withContext(Dispatchers.IO) {
        ensureReconciled()
        mutexFor(workId).withLock {
            val active = runsMutex.withLock { activeRuns[workId] }
            active?.stopRequested?.set(true)
            val now = clock()
            val updated = database.withTransaction {
                val row = dao.getWork(workId)?.takeIf { it.kind == DistillWorkKind.ADJUSTMENT }
                    ?: return@withTransaction null
                val cp = decodeCheckpointInTx(row) ?: return@withTransaction null
                if (!cp.status.isActive) {
                    return@withTransaction StopTxResult.NotStoppable(cp.toPublicWork())
                }
                val nextStatus = if (active != null) {
                    DistillAdjustmentWorkStatus.STOPPING
                } else {
                    DistillAdjustmentWorkStatus.STOPPED
                }
                val nextSeq = row.seq + 1L
                val nextCp = cp.copy(
                    seq = nextSeq,
                    status = nextStatus,
                    errorCode = DistillErrorCodes.STOPPED_BY_USER,
                    updatedAt = now,
                    finishedAt = if (nextStatus.isTerminal) now else null,
                )
                val blob = DistillChunkCodec.writeBlob(dao, encodeCheckpoint(nextCp))
                dao.upsertWork(
                    row.copy(
                        status = nextStatus.wireValue,
                        seq = nextSeq,
                        payloadBlobId = blob,
                        processToken = if (nextStatus.isTerminal) "" else row.processToken,
                        updatedAt = now,
                    ),
                )
                if (blob != row.payloadBlobId) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, row.payloadBlobId)
                }
                StopTxResult.Updated(nextCp.toPublicWork())
            }
            active?.coroutineJob?.cancel()
            notifyChanged()
            when (updated) {
                null -> DistillAdjustmentControlResult.NotFound
                is StopTxResult.NotStoppable -> DistillAdjustmentControlResult.Rejected(
                    errorCode = DistillAdjustmentErrorCodes.WORK_NOT_STOPPABLE,
                    work = updated.work,
                )
                is StopTxResult.Updated -> DistillAdjustmentControlResult.Updated(updated.work)
            }
        }
    }

    /**
     * Explicit user-initiated retry for a failed, stopped, or unverified adjustment work, reusing
     * the frozen targets/blocks/source excerpts without silently changing models.
     */
    suspend fun retryWork(
        workId: String,
        streamOverride: Boolean? = null,
    ): DistillAdjustmentControlResult = withContext(Dispatchers.IO) {
        ensureReconciled()
        val settings = settingsStore.settingsFlow.value
        val gen = restoreGenerationProvider()
        mutexFor(workId).withLock {
            val now = clock()
            val prepared = database.withTransaction {
                val row = dao.getWork(workId)?.takeIf { it.kind == DistillWorkKind.ADJUSTMENT }
                    ?: return@withTransaction null
                val cp = decodeCheckpointInTx(row) ?: return@withTransaction null
                if (!cp.status.canRetry) {
                    return@withTransaction RetryTxResult.Rejected(
                        DistillAdjustmentErrorCodes.WORK_NOT_RETRYABLE,
                        cp.toPublicWork(),
                    )
                }
                val requestedModel = cp.modelSelection?.let { sel ->
                    if (streamOverride != null) sel.copy(streamOverride = streamOverride) else sel
                }
                val resolution = DistillGeneration.resolveTarget(
                    settings = settings,
                    requestSelection = requestedModel,
                )
                val target = when (resolution) {
                    is DistillModelResolution.Ready -> resolution.target
                    is DistillModelResolution.Unavailable -> {
                        return@withTransaction RetryTxResult.Rejected(
                            resolution.errorCode,
                            cp.toPublicWork(),
                        )
                    }
                }
                val nextSeq = row.seq + 1L
                val nextCp = cp.copy(
                    seq = nextSeq,
                    status = DistillAdjustmentWorkStatus.QUEUED,
                    modelSelection = target.selectionSnapshot,
                    streamingPreviewText = null,
                    errorCode = null,
                    errorHttpStatus = null,
                    canRetryNonStream = false,
                    updatedAt = now,
                    finishedAt = null,
                )
                val blob = DistillChunkCodec.writeBlob(dao, encodeCheckpoint(nextCp))
                dao.upsertWork(
                    row.copy(
                        status = DistillAdjustmentWorkStatus.QUEUED.wireValue,
                        seq = nextSeq,
                        payloadBlobId = blob,
                        processToken = processToken,
                        restoreGeneration = gen,
                        updatedAt = now,
                    ),
                )
                if (blob != row.payloadBlobId) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, row.payloadBlobId)
                }
                RetryTxResult.Ready(nextCp, target)
            }
            when (prepared) {
                null -> DistillAdjustmentControlResult.NotFound
                is RetryTxResult.Rejected -> DistillAdjustmentControlResult.Rejected(
                    errorCode = prepared.errorCode,
                    work = prepared.work,
                )
                is RetryTxResult.Ready -> {
                    notifyChanged()
                    launchExecution(
                        workId = prepared.checkpoint.workId,
                        resolvedTarget = prepared.target,
                        restoreGeneration = gen,
                    )
                    DistillAdjustmentControlResult.Updated(prepared.checkpoint.toPublicWork())
                }
            }
        }
    }

    // ---- Background execution ----

    private fun launchExecution(
        workId: String,
        resolvedTarget: DistillResolvedTarget,
        restoreGeneration: String,
    ) {
        val run = ActiveRun(workId = workId, restoreGeneration = restoreGeneration)
        val job = appScope.launch(Dispatchers.IO) {
            runsMutex.withLock { activeRuns[workId] = run }
            foregroundKeepAlive(workId, true)
            try {
                runSingleAdjustmentAttempt(run, resolvedTarget)
            } catch (cancel: CancellationException) {
                finalizeCancelledRun(run)
                throw cancel
            } catch (error: Throwable) {
                Log.w(TAG, "Unexpected error in adjustment work $workId", error)
                finalizeErrorRun(run, DistillErrorCodes.UNKNOWN_ERROR)
            } finally {
                withContext(NonCancellable) {
                    runsMutex.withLock {
                        if (activeRuns[workId] === run) {
                            activeRuns.remove(workId)
                        }
                    }
                    foregroundKeepAlive(workId, false)
                    notifyChanged()
                }
            }
        }
        run.coroutineJob = job
    }

    private suspend fun runSingleAdjustmentAttempt(
        run: ActiveRun,
        resolvedTarget: DistillResolvedTarget,
    ) {
        val checkpoint = markRunningAndLoad(run) ?: return
        val assembled = DistillAdjustmentEngine.assemblePrompt(
            scopeMode = checkpoint.scopeMode,
            instruction = checkpoint.instruction,
            frozenBlocks = checkpoint.frozenBlocks,
            targets = checkpoint.targets,
            lockedBlockIds = checkpoint.lockedBlockIds.toSet(),
            sourceExcerptsText = checkpoint.sourceExcerptsText,
        )

        var lastPersistMs = 0L
        val capture = DistillAttemptCapture()
        val callbacks = object : DistillStreamCallbacks {
            override suspend fun onTextDelta(fullText: String, usage: DistillJobUsage) {
                val now = clock()
                if (now - lastPersistMs < STREAM_PERSIST_INTERVAL_MS) return
                lastPersistMs = now
                persistStreamingPreview(run, fullText, usage)
            }

            override suspend fun onReset(usage: DistillJobUsage) {
                lastPersistMs = 0L
                persistStreamingPreview(run, "", usage)
            }
        }

        val outcome = withContext(GenerationTrace(withoutPings = true, sendOnce = true)) {
            DistillGeneration.executeSingleAttempt(
                target = resolvedTarget,
                assembled = assembled,
                providerManager = providerManager,
                usageRecorder = usageRecorder,
                capture = capture,
                callbacks = callbacks,
            )
        }

        persistTerminalOutcome(run, checkpoint, outcome)
    }

    private suspend fun markRunningAndLoad(run: ActiveRun): DistillAdjustmentCheckpoint? =
        mutexFor(run.workId).withLock {
            if (run.stopRequested.get()) return@withLock null
            val now = clock()
            val cp = database.withTransaction {
                val row = dao.getWork(run.workId)?.takeIf {
                    it.kind == DistillWorkKind.ADJUSTMENT &&
                        it.processToken == processToken &&
                        it.restoreGeneration == run.restoreGeneration
                } ?: return@withTransaction null
                val loaded = decodeCheckpointInTx(row) ?: return@withTransaction null
                if (!loaded.status.isActive || loaded.status == DistillAdjustmentWorkStatus.STOPPING) {
                    return@withTransaction null
                }
                val nextSeq = row.seq + 1L
                val nextCp = loaded.copy(
                    seq = nextSeq,
                    status = DistillAdjustmentWorkStatus.RUNNING,
                    updatedAt = now,
                )
                val blob = DistillChunkCodec.writeBlob(dao, encodeCheckpoint(nextCp))
                dao.upsertWork(
                    row.copy(
                        status = DistillAdjustmentWorkStatus.RUNNING.wireValue,
                        seq = nextSeq,
                        payloadBlobId = blob,
                        updatedAt = now,
                    ),
                )
                if (blob != row.payloadBlobId) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, row.payloadBlobId)
                }
                nextCp
            }
            if (cp != null) notifyChanged()
            cp
        }

    private suspend fun persistStreamingPreview(
        run: ActiveRun,
        fullText: String,
        usage: DistillJobUsage,
    ) {
        mutexFor(run.workId).withLock {
            if (run.stopRequested.get()) return
            val now = clock()
            val updated = database.withTransaction {
                val row = dao.getWork(run.workId)?.takeIf {
                    it.kind == DistillWorkKind.ADJUSTMENT &&
                        it.processToken == processToken &&
                        it.restoreGeneration == run.restoreGeneration
                } ?: return@withTransaction false
                val cp = decodeCheckpointInTx(row) ?: return@withTransaction false
                if (cp.status != DistillAdjustmentWorkStatus.RUNNING) return@withTransaction false
                val nextSeq = row.seq + 1L
                val nextCp = cp.copy(
                    seq = nextSeq,
                    streamingPreviewText = fullText,
                    usage = usage,
                    updatedAt = now,
                )
                val blob = DistillChunkCodec.writeBlob(dao, encodeCheckpoint(nextCp))
                dao.upsertWork(
                    row.copy(
                        seq = nextSeq,
                        payloadBlobId = blob,
                        updatedAt = now,
                    ),
                )
                if (blob != row.payloadBlobId) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, row.payloadBlobId)
                }
                true
            }
            if (updated) notifyChanged()
        }
    }

    private suspend fun persistTerminalOutcome(
        run: ActiveRun,
        frozenCheckpoint: DistillAdjustmentCheckpoint,
        outcome: DistillGenerationOutcome,
    ) {
        mutexFor(run.workId).withLock {
            val now = clock()
            val currentGen = restoreGenerationProvider()
            if (currentGen != run.restoreGeneration) return
            val lockedSet = frozenCheckpoint.lockedBlockIds.toSet()
            val hasUsableText = outcome.visibleText.isNotBlank()
            val parsed = if (hasUsableText) {
                DistillAdjustmentEngine.parseAdjustmentResponse(
                    rawText = outcome.visibleText,
                    scopeMode = frozenCheckpoint.scopeMode,
                    frozenBlocks = frozenCheckpoint.frozenBlocks,
                    targets = frozenCheckpoint.targets,
                    lockedBlockIds = lockedSet,
                )
            } else {
                null
            }

            val terminalStatus = when {
                run.stopRequested.get() -> DistillAdjustmentWorkStatus.STOPPED
                outcome.status == DistillJobStatus.COMPLETED -> DistillAdjustmentWorkStatus.COMPLETED
                outcome.status == DistillJobStatus.NEEDS_VERIFICATION -> DistillAdjustmentWorkStatus.NEEDS_VERIFICATION
                outcome.status == DistillJobStatus.PARTIAL || outcome.status == DistillJobStatus.TRUNCATED ->
                    if (hasUsableText) DistillAdjustmentWorkStatus.COMPLETED else DistillAdjustmentWorkStatus.FAILED
                else -> DistillAdjustmentWorkStatus.FAILED
            }

            database.withTransaction {
                val row = dao.getWork(run.workId)?.takeIf {
                    it.kind == DistillWorkKind.ADJUSTMENT &&
                        it.processToken == processToken &&
                        it.restoreGeneration == run.restoreGeneration
                } ?: return@withTransaction
                val latestCp = decodeCheckpointInTx(row) ?: return@withTransaction
                val styleAlive = dao.getStyle(latestCp.styleId)?.deletedAt == null

                var createdCandidateId: String? = null
                if (styleAlive && parsed != null && (terminalStatus == DistillAdjustmentWorkStatus.COMPLETED || hasUsableText)) {
                    val completeOutput = outcome.status == DistillJobStatus.COMPLETED &&
                        outcome.outputConfirmed &&
                        !parsed.parseFailed
                    val candidateStatus = if (completeOutput && parsed.items.isNotEmpty()) {
                        DistillCandidateStatus.PENDING
                    } else {
                        DistillCandidateStatus.INCOMPLETE
                    }
                    val meta = DistillCandidateAdjustmentMeta(
                        workId = latestCp.workId,
                        scopeMode = latestCp.scopeMode,
                        sourceMode = latestCp.effectiveSourceMode,
                        instruction = latestCp.instruction,
                        lockedBlockIds = latestCp.lockedBlockIds,
                        referencedSources = latestCp.sources
                            .filter { it.status == DistillAdjustmentSourceStatus.READY }
                            .map { ref ->
                                if (ref.rangeSummary.isNotBlank()) "${ref.title} (${ref.rangeSummary})"
                                else ref.title
                            },
                        sourceNotice = latestCp.sourceNotice,
                        modelSelection = latestCp.modelSelection,
                        sourceCandidateId = latestCp.sourceCandidateId,
                        sourceCandidateRevision = latestCp.sourceCandidateRevision,
                        parsePartial = parsed.parsePartial,
                        parseWarnings = parsed.warnings,
                    )
                    val candidateId = Uuid.random().toString()
                    val payload = DistillCandidatePayload(
                        items = parsed.items,
                        missingBlockIds = emptyList(),
                        templateSnapshot = latestCp.frozenTemplateSnapshot,
                        baseBlocks = latestCp.frozenBlocks,
                        baseOutputFormat = latestCp.frozenOutputFormat,
                        revision = 1L,
                        scopeMode = latestCp.scopeMode,
                        adjustmentMeta = meta,
                    )
                    val rawBlob = DistillChunkCodec.writeBlob(dao, outcome.visibleText)
                    val payloadBlob = DistillChunkCodec.writeBlob(
                        dao,
                        DistillEntityCodec.encodeCandidatePayloadJson(payload),
                    )
                    dao.upsertCandidate(
                        DistillCandidateEntity(
                            id = candidateId,
                            styleId = latestCp.styleId,
                            jobId = null,
                            attempt = 1,
                            baseStyleRevision = latestCp.baseStyleRevision,
                            status = candidateStatus.name,
                            isCompleteOutput = completeOutput,
                            rawTextBlobId = rawBlob,
                            payloadBlobId = payloadBlob,
                            createdAt = now,
                            updatedAt = now,
                        ),
                    )
                    createdCandidateId = candidateId
                }

                val nextSeq = row.seq + 1L
                val nextCp = latestCp.copy(
                    seq = nextSeq,
                    status = terminalStatus,
                    streamingPreviewText = outcome.visibleText.takeIf { it.isNotBlank() },
                    candidateId = createdCandidateId,
                    usage = outcome.usage,
                    inputReceiptStatus = outcome.receipt.status,
                    agyNotices = outcome.notices,
                    errorCode = if (terminalStatus == DistillAdjustmentWorkStatus.COMPLETED) null else outcome.errorCode,
                    errorHttpStatus = outcome.errorHttpStatus,
                    canRetryNonStream = outcome.canRetryNonStream,
                    updatedAt = now,
                    finishedAt = now,
                )
                val nextBlob = DistillChunkCodec.writeBlob(dao, encodeCheckpoint(nextCp))
                dao.upsertWork(
                    row.copy(
                        status = terminalStatus.wireValue,
                        seq = nextSeq,
                        payloadBlobId = nextBlob,
                        processToken = "",
                        updatedAt = now,
                    ),
                )
                if (nextBlob != row.payloadBlobId) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, row.payloadBlobId)
                }
            }
            notifyChanged()
        }
    }

    private suspend fun finalizeCancelledRun(run: ActiveRun) = withContext(NonCancellable) {
        mutexFor(run.workId).withLock {
            val now = clock()
            database.withTransaction {
                val row = dao.getWork(run.workId)?.takeIf {
                    it.kind == DistillWorkKind.ADJUSTMENT &&
                        it.processToken == processToken &&
                        it.restoreGeneration == run.restoreGeneration
                } ?: return@withTransaction
                val cp = decodeCheckpointInTx(row) ?: return@withTransaction
                if (cp.status.isTerminal) return@withTransaction
                val nextSeq = row.seq + 1L
                val nextCp = cp.copy(
                    seq = nextSeq,
                    status = DistillAdjustmentWorkStatus.STOPPED,
                    errorCode = DistillErrorCodes.STOPPED_BY_USER,
                    updatedAt = now,
                    finishedAt = now,
                )
                val blob = DistillChunkCodec.writeBlob(dao, encodeCheckpoint(nextCp))
                dao.upsertWork(
                    row.copy(
                        status = DistillAdjustmentWorkStatus.STOPPED.wireValue,
                        seq = nextSeq,
                        payloadBlobId = blob,
                        processToken = "",
                        updatedAt = now,
                    ),
                )
                if (blob != row.payloadBlobId) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, row.payloadBlobId)
                }
            }
        }
    }

    private suspend fun finalizeErrorRun(run: ActiveRun, errorCode: String) = withContext(NonCancellable) {
        mutexFor(run.workId).withLock {
            val now = clock()
            database.withTransaction {
                val row = dao.getWork(run.workId)?.takeIf {
                    it.kind == DistillWorkKind.ADJUSTMENT &&
                        it.processToken == processToken &&
                        it.restoreGeneration == run.restoreGeneration
                } ?: return@withTransaction
                val cp = decodeCheckpointInTx(row) ?: return@withTransaction
                if (cp.status.isTerminal) return@withTransaction
                val nextSeq = row.seq + 1L
                val nextCp = cp.copy(
                    seq = nextSeq,
                    status = DistillAdjustmentWorkStatus.FAILED,
                    errorCode = errorCode,
                    updatedAt = now,
                    finishedAt = now,
                )
                val blob = DistillChunkCodec.writeBlob(dao, encodeCheckpoint(nextCp))
                dao.upsertWork(
                    row.copy(
                        status = DistillAdjustmentWorkStatus.FAILED.wireValue,
                        seq = nextSeq,
                        payloadBlobId = blob,
                        processToken = "",
                        updatedAt = now,
                    ),
                )
                if (blob != row.payloadBlobId) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, row.payloadBlobId)
                }
            }
        }
    }

    // ---- Plan preparation (target resolution, revision checks, model & source references) ----

    private data class PreparedAdjustmentPlan(
        val styleRevision: Long = 0L,
        val frozenBlocks: List<DistillBlock> = emptyList(),
        val frozenOutputFormat: DistillOutputFormat? = null,
        val frozenTemplateSnapshot: DistillTemplate? = null,
        val targets: List<DistillAdjustmentPartTarget> = emptyList(),
        val lockedBlockIds: List<String> = emptyList(),
        val effectiveSourceMode: DistillCandidateSourceMode = DistillCandidateSourceMode.PROMPT_ONLY,
        val sources: List<DistillAdjustmentSourceRef> = emptyList(),
        val sourceNotice: String? = null,
        val sourceExcerptsText: String = "",
        val resolvedModelTarget: DistillResolvedTarget? = null,
        val modelSelection: DistillModelSelection? = null,
        val modelErrorCode: String? = null,
        val blockingErrorCode: String? = null,
        val canFallbackPromptOnly: Boolean = false,
        val sourceCandidateRevision: Long? = null,
        val currentCandidate: DistillCandidate? = null,
    )

    private suspend fun preparePlanInTx(
        request: DistillAdjustmentStartRequest,
        settings: me.rerere.rikkihub.data.datastore.Settings,
        loadSourceText: Boolean,
    ): PreparedAdjustmentPlan {
        val styleRow = dao.getStyle(request.styleId)?.takeIf { it.deletedAt == null }
            ?: return PreparedAdjustmentPlan(blockingErrorCode = DistillErrorCodes.STYLE_NOT_FOUND)

        val liveBlocks = dao.listBlocks(request.styleId).map { entity ->
            DistillBlock(
                id = entity.id,
                key = entity.blockKey,
                title = entity.title,
                content = DistillChunkCodec.readBlob(dao, entity.contentBlobId),
                enabled = entity.enabled,
                orderIndex = entity.orderIndex,
                formatOverride = DistillEntityCodec.decodeBlockFormatOverride(entity.formatOverrideJson),
                origin = DistillEntityCodec.decodeBlockOrigin(entity.originJson),
                revision = entity.revision,
                updatedAt = entity.updatedAt,
            )
        }
        val styleOutputFormat = DistillEntityCodec.decodeOutputFormat(styleRow.outputFormatJson)
        val styleTemplateSnapshot = styleRow.templateSnapshotBlobId
            ?.takeIf { it.isNotBlank() }
            ?.let { DistillEntityCodec.decodeTemplateJson(DistillChunkCodec.readBlob(dao, it)) }
        val styleModelConfig = DistillEntityCodec.decodeModelSelection(styleRow.modelConfigJson)
        val configModel = DistillEntityCodec.decodeConfigEntity(dao.getConfig(DISTILL_DEFAULT_CONFIG_KEY)).defaultModel

        val modelResolution = DistillGeneration.resolveTarget(
            settings = settings,
            requestSelection = request.modelSelection,
            styleSelection = styleModelConfig,
            configDefaultSelection = configModel,
        )
        val resolvedModelTarget = (modelResolution as? DistillModelResolution.Ready)?.target
        val modelSelection = when (modelResolution) {
            is DistillModelResolution.Ready -> modelResolution.target.selectionSnapshot
            is DistillModelResolution.Unavailable -> modelResolution.selectionSnapshot
        }
        val modelErrorCode = (modelResolution as? DistillModelResolution.Unavailable)?.errorCode

        // Determine authoritative base blocks: either frozen candidate content or live style blocks.
        var sourceCandidateRevision: Long? = null
        val frozenBlocks: List<DistillBlock>
        val frozenOutputFormat: DistillOutputFormat?
        val frozenTemplateSnapshot: DistillTemplate?

        if (!request.sourceCandidateId.isNullOrBlank()) {
            val candRow = dao.getCandidate(request.sourceCandidateId)?.takeIf { it.styleId == request.styleId }
                ?: return PreparedAdjustmentPlan(
                    styleRevision = styleRow.revision,
                    modelSelection = modelSelection,
                    modelErrorCode = modelErrorCode,
                    blockingErrorCode = DistillAdjustmentErrorCodes.CANDIDATE_NOT_FOUND,
                )
            val candPayload = DistillEntityCodec.decodeCandidatePayloadJson(
                DistillChunkCodec.readBlob(dao, candRow.payloadBlobId),
            )
            val candRaw = DistillChunkCodec.readBlob(dao, candRow.rawTextBlobId)
            val candidate = DistillCandidate(
                id = candRow.id,
                styleId = candRow.styleId,
                jobId = candRow.jobId,
                attempt = candRow.attempt,
                baseStyleRevision = candRow.baseStyleRevision,
                status = DistillEntityCodec.parseCandidateStatus(candRow.status),
                isCompleteOutput = candRow.isCompleteOutput,
                rawText = candRaw,
                items = candPayload.items,
                missingBlockIds = candPayload.missingBlockIds,
                templateSnapshot = candPayload.templateSnapshot,
                baseBlocks = candPayload.baseBlocks,
                baseOutputFormat = candPayload.baseOutputFormat,
                revision = candPayload.revision.coerceAtLeast(1L),
                scopeMode = candPayload.scopeMode,
                adjustmentMeta = candPayload.adjustmentMeta,
                createdAt = candRow.createdAt,
                updatedAt = candRow.updatedAt,
            )
            if (request.expectedSourceCandidateRevision != null &&
                candidate.revision != request.expectedSourceCandidateRevision
            ) {
                return PreparedAdjustmentPlan(
                    styleRevision = styleRow.revision,
                    modelSelection = modelSelection,
                    modelErrorCode = modelErrorCode,
                    blockingErrorCode = DistillAdjustmentErrorCodes.CANDIDATE_REVISION_CONFLICT,
                    currentCandidate = candidate,
                )
            }
            sourceCandidateRevision = candidate.revision
            frozenBlocks = DistillAdjustmentEngine.resolveCandidateEffectiveBlocks(candidate, liveBlocks)
            frozenOutputFormat = candidate.baseOutputFormat ?: styleOutputFormat
            frozenTemplateSnapshot = candidate.templateSnapshot ?: styleTemplateSnapshot
        } else {
            if (request.baseStyleRevision > 0L && request.baseStyleRevision != styleRow.revision) {
                return PreparedAdjustmentPlan(
                    styleRevision = styleRow.revision,
                    modelSelection = modelSelection,
                    modelErrorCode = modelErrorCode,
                    blockingErrorCode = DistillErrorCodes.STYLE_REVISION_CONFLICT,
                )
            }
            if (request.expectedBlockRevisions.isNotEmpty()) {
                val liveById = liveBlocks.associateBy { it.id }
                for ((bid, expectedRev) in request.expectedBlockRevisions) {
                    val actual = liveById[bid]
                    if (actual == null || actual.revision != expectedRev) {
                        return PreparedAdjustmentPlan(
                            styleRevision = styleRow.revision,
                            modelSelection = modelSelection,
                            modelErrorCode = modelErrorCode,
                            blockingErrorCode = DistillAdjustmentErrorCodes.BLOCK_REVISION_CONFLICT,
                        )
                    }
                }
            }
            frozenBlocks = liveBlocks
            frozenOutputFormat = styleOutputFormat
            frozenTemplateSnapshot = styleTemplateSnapshot
        }

        val lockedSet = request.lockedBlockIds.filterTo(LinkedHashSet()) { id ->
            frozenBlocks.any { it.id == id }
        }

        // Resolve editable targets according to scopeMode.
        val targets: List<DistillAdjustmentPartTarget>
        when (request.scopeMode) {
            DistillCandidateScopeMode.SELECTION -> {
                val sliceResult = when {
                    request.segments.isNotEmpty() -> {
                        // Verify per-segment baseBlockRevision when targeting live style.
                        if (request.sourceCandidateId.isNullOrBlank()) {
                            val blockById = frozenBlocks.associateBy { it.id }
                            for (seg in request.segments) {
                                if (seg.baseBlockRevision > 0L) {
                                    val live = blockById[seg.blockId]
                                    if (live == null || live.revision != seg.baseBlockRevision) {
                                        return PreparedAdjustmentPlan(
                                            styleRevision = styleRow.revision,
                                            lockedBlockIds = lockedSet.toList(),
                                            modelSelection = modelSelection,
                                            modelErrorCode = modelErrorCode,
                                            blockingErrorCode = DistillAdjustmentErrorCodes.BLOCK_REVISION_CONFLICT,
                                        )
                                    }
                                }
                            }
                        }
                        DistillAdjustmentEngine.resolveExplicitSegments(frozenBlocks, request.segments, lockedSet)
                    }
                    request.selection != null ->
                        DistillAdjustmentEngine.sliceSelection(frozenBlocks, request.selection, lockedSet)
                    else -> DistillAdjustmentEngine.SelectionSliceResult.Empty
                }
                when (sliceResult) {
                    is DistillAdjustmentEngine.SelectionSliceResult.Ready -> targets = sliceResult.targets
                    DistillAdjustmentEngine.SelectionSliceResult.Empty -> {
                        return PreparedAdjustmentPlan(
                            styleRevision = styleRow.revision,
                            lockedBlockIds = lockedSet.toList(),
                            modelSelection = modelSelection,
                            modelErrorCode = modelErrorCode,
                            blockingErrorCode = DistillAdjustmentErrorCodes.EMPTY_SELECTION,
                        )
                    }
                    DistillAdjustmentEngine.SelectionSliceResult.BoundaryOnly -> {
                        return PreparedAdjustmentPlan(
                            styleRevision = styleRow.revision,
                            lockedBlockIds = lockedSet.toList(),
                            modelSelection = modelSelection,
                            modelErrorCode = modelErrorCode,
                            blockingErrorCode = DistillAdjustmentErrorCodes.BOUNDARY_ONLY_SELECTION,
                        )
                    }
                    DistillAdjustmentEngine.SelectionSliceResult.AllLocked -> {
                        return PreparedAdjustmentPlan(
                            styleRevision = styleRow.revision,
                            lockedBlockIds = lockedSet.toList(),
                            modelSelection = modelSelection,
                            modelErrorCode = modelErrorCode,
                            blockingErrorCode = DistillAdjustmentErrorCodes.ALL_TARGETS_LOCKED,
                        )
                    }
                }
            }
            DistillCandidateScopeMode.BLOCK, DistillCandidateScopeMode.FULL -> {
                targets = DistillAdjustmentEngine.buildBlockTargets(
                    blocks = frozenBlocks,
                    scopeMode = request.scopeMode,
                    targetBlockIds = request.targetBlockIds,
                    lockedBlockIds = lockedSet,
                )
                if (targets.isEmpty()) {
                    val requestedIds = request.targetBlockIds.filter { it.isNotBlank() }
                    val allLocked = if (requestedIds.isNotEmpty()) {
                        requestedIds.all { it in lockedSet }
                    } else {
                        frozenBlocks.isNotEmpty() && frozenBlocks.all { !it.enabled || it.id in lockedSet }
                    }
                    return PreparedAdjustmentPlan(
                        styleRevision = styleRow.revision,
                        lockedBlockIds = lockedSet.toList(),
                        modelSelection = modelSelection,
                        modelErrorCode = modelErrorCode,
                        blockingErrorCode = if (allLocked) {
                            DistillAdjustmentErrorCodes.ALL_TARGETS_LOCKED
                        } else {
                            DistillAdjustmentErrorCodes.NO_TARGET_BLOCKS
                        },
                    )
                }
            }
        }

        // Resolve original-book source references strictly respecting PROMPT_ONLY / AUTO / WITH_SOURCE.
        val sourcePlan = prepareSourcePlanInTx(
            styleId = request.styleId,
            sourceMode = request.sourceMode,
            instruction = request.instruction,
            targetBlockIds = targets.mapTo(LinkedHashSet()) { it.blockId },
            requestedMaterialIds = request.sourceMaterialIds,
            loadSourceText = loadSourceText,
        )

        val blockingError = sourcePlan.blockingErrorCode ?: modelErrorCode

        return PreparedAdjustmentPlan(
            styleRevision = styleRow.revision,
            frozenBlocks = frozenBlocks,
            frozenOutputFormat = frozenOutputFormat,
            frozenTemplateSnapshot = frozenTemplateSnapshot,
            targets = targets,
            lockedBlockIds = lockedSet.toList(),
            effectiveSourceMode = sourcePlan.effectiveSourceMode,
            sources = sourcePlan.sources,
            sourceNotice = sourcePlan.sourceNotice,
            sourceExcerptsText = sourcePlan.excerptsText,
            resolvedModelTarget = resolvedModelTarget,
            modelSelection = modelSelection,
            modelErrorCode = modelErrorCode,
            blockingErrorCode = blockingError,
            canFallbackPromptOnly = sourcePlan.canFallbackPromptOnly,
            sourceCandidateRevision = sourceCandidateRevision,
        )
    }

    private data class SourcePlanOutcome(
        val effectiveSourceMode: DistillCandidateSourceMode,
        val sources: List<DistillAdjustmentSourceRef> = emptyList(),
        val sourceNotice: String? = null,
        val excerptsText: String = "",
        val blockingErrorCode: String? = null,
        val canFallbackPromptOnly: Boolean = false,
    )

    private suspend fun prepareSourcePlanInTx(
        styleId: String,
        sourceMode: DistillCandidateSourceMode,
        instruction: String,
        targetBlockIds: Set<String>,
        requestedMaterialIds: List<String>,
        loadSourceText: Boolean,
    ): SourcePlanOutcome {
        // Prompt-only NEVER reads or sends any original material.
        if (sourceMode == DistillCandidateSourceMode.PROMPT_ONLY) {
            return SourcePlanOutcome(effectiveSourceMode = DistillCandidateSourceMode.PROMPT_ONLY)
        }

        // Auto prefers prompt-only unless instruction asks to verify/quote original text.
        if (sourceMode == DistillCandidateSourceMode.AUTO &&
            requestedMaterialIds.isEmpty() &&
            !DistillAdjustmentEngine.instructionNeedsOriginalSource(instruction)
        ) {
            return SourcePlanOutcome(
                effectiveSourceMode = DistillCandidateSourceMode.PROMPT_ONLY,
                sourceNotice = "auto_prompt_only_sufficient",
            )
        }

        val liveMaterials = dao.listMaterials(styleId)
        val liveById = liveMaterials.associateBy { it.id }

        // Check prior job sources for reliable per-block reading scopes.
        val latestJobs = dao.listJobsForStyle(styleId)
        val latestJobWithSources = latestJobs.firstOrNull { job ->
            val st = DistillEntityCodec.parseJobStatus(job.status)
            (st == DistillJobStatus.COMPLETED || st == DistillJobStatus.PARTIAL) &&
                dao.listJobSources(job.id).isNotEmpty()
        }
        val priorJobSources = latestJobWithSources?.let { dao.listJobSources(it.id) }.orEmpty()
        val priorByMaterialId = priorJobSources.associateBy { it.materialId }

        val candidateMaterialIds: List<String> = when {
            requestedMaterialIds.isNotEmpty() -> requestedMaterialIds.distinct()
            priorJobSources.isNotEmpty() -> {
                val matched = priorJobSources.filter { js ->
                    val assigned = DistillEntityCodec.decodeStringList(js.blockIdsJson)
                    val perBlock = DistillEntityCodec.decodeBlockRangesMap(js.blockRangesJson)
                    (assigned.isEmpty() && perBlock.isEmpty()) ||
                        assigned.any { it in targetBlockIds } ||
                        perBlock.keys.any { it in targetBlockIds }
                }
                (matched.ifEmpty { priorJobSources }).map { it.materialId }.distinct()
            }
            else -> {
                val active = liveMaterials.filter { it.active }
                val assigned = active.filter { mat ->
                    val bids = DistillEntityCodec.decodeStringList(mat.blockIdsJson)
                    bids.isEmpty() || bids.any { it in targetBlockIds }
                }
                assigned.map { it.id }
            }
        }

        // Fallback to pasted DistillSource when no imported materials exist.
        if (candidateMaterialIds.isEmpty()) {
            val pasted = dao.getLatestSourceForStyle(styleId)?.takeIf { it.charLength > 0 }
            if (pasted != null) {
                val pastedText = if (loadSourceText) {
                    DistillChunkCodec.readBlobSlice(
                        dao,
                        pasted.contentBlobId,
                        0,
                        minOf(pasted.charLength, MAX_REFERENCE_SOURCE_CHARS),
                    )
                } else {
                    ""
                }
                val charCount = minOf(pasted.charLength, MAX_REFERENCE_SOURCE_CHARS)
                return SourcePlanOutcome(
                    effectiveSourceMode = DistillCandidateSourceMode.WITH_SOURCE,
                    sources = listOf(
                        DistillAdjustmentSourceRef(
                            materialId = null,
                            materialRevision = pasted.version,
                            title = pasted.title.ifBlank { "Pasted source" },
                            status = DistillAdjustmentSourceStatus.READY,
                            rangeSummary = if (pasted.charLength > charCount) "0..$charCount / ${pasted.charLength}" else "full",
                            charCount = charCount,
                            ranges = listOf(DistillTextRange(0, charCount)),
                        ),
                    ),
                    excerptsText = pastedText,
                )
            }
            return if (sourceMode == DistillCandidateSourceMode.AUTO) {
                SourcePlanOutcome(
                    effectiveSourceMode = DistillCandidateSourceMode.PROMPT_ONLY,
                    sourceNotice = DistillAdjustmentErrorCodes.NO_RELIABLE_SOURCE_SCOPE,
                )
            } else {
                SourcePlanOutcome(
                    effectiveSourceMode = DistillCandidateSourceMode.WITH_SOURCE,
                    sourceNotice = DistillAdjustmentErrorCodes.NO_RELIABLE_SOURCE_SCOPE,
                    blockingErrorCode = DistillAdjustmentErrorCodes.NO_RELIABLE_SOURCE_SCOPE,
                    canFallbackPromptOnly = true,
                )
            }
        }

        val refs = ArrayList<DistillAdjustmentSourceRef>(candidateMaterialIds.size)
        val excerptBuilder = StringBuilder()
        var remainingBudget = MAX_REFERENCE_SOURCE_CHARS

        for (matId in candidateMaterialIds) {
            val live = liveById[matId]
            val prior = priorByMaterialId[matId]
            if (live == null) {
                val deleted = dao.getDeletedMaterial(matId)
                refs.add(
                    DistillAdjustmentSourceRef(
                        materialId = matId,
                        materialRevision = deleted?.revision ?: prior?.materialRevision ?: 0L,
                        title = deleted?.title ?: prior?.title ?: matId,
                        status = DistillAdjustmentSourceStatus.DELETED,
                    ),
                )
                continue
            }
            if (live.rangesNeedReview) {
                refs.add(
                    DistillAdjustmentSourceRef(
                        materialId = live.id,
                        materialRevision = live.revision,
                        title = live.title,
                        status = DistillAdjustmentSourceStatus.RANGES_NEED_REVIEW,
                    ),
                )
                continue
            }
            if (materialStore.resolve(live.textFile) == null) {
                refs.add(
                    DistillAdjustmentSourceRef(
                        materialId = live.id,
                        materialRevision = live.revision,
                        title = live.title,
                        status = DistillAdjustmentSourceStatus.TEXT_UNAVAILABLE,
                    ),
                )
                continue
            }

            val sections = dao.listMaterialSections(live.id).map { it.section }
            val excluded = DistillEntityCodec.decodeTextRanges(live.excludedJson)
            val sampling = DistillEntityCodec.decodeSampling(live.samplingJson)

            // Recompute effective allowed sections minus current exclusions.
            val remainingSections = DistillBatching.remaining(sections, excluded)
            val allowedRanges = remainingSections.map { DistillTextRange(it.start, it.end) }

            val chosenRanges: List<DistillTextRange> = when {
                prior != null && prior.materialRevision == live.revision -> {
                    val perBlockMap = DistillEntityCodec.decodeBlockRangesMap(prior.blockRangesJson)
                    val matchedBlockRanges = targetBlockIds.flatMap { perBlockMap[it].orEmpty() }
                    val raw = matchedBlockRanges.ifEmpty {
                        DistillEntityCodec.decodeTextRanges(prior.rangesJson)
                    }
                    intersectRanges(raw, allowedRanges)
                }
                sampling.mode != DistillSampling.MODE_FULL && sampling.ranges.isNotEmpty() -> {
                    intersectRanges(sampling.ranges, allowedRanges)
                }
                requestedMaterialIds.isNotEmpty() || live.charLength <= MAX_REFERENCE_SOURCE_CHARS -> {
                    allowedRanges
                }
                else -> emptyList()
            }

            if (chosenRanges.isEmpty()) {
                refs.add(
                    DistillAdjustmentSourceRef(
                        materialId = live.id,
                        materialRevision = live.revision,
                        title = live.title,
                        status = DistillAdjustmentSourceStatus.NO_RELIABLE_SCOPE,
                    ),
                )
                continue
            }

            val cappedRanges = capRangesToBudget(chosenRanges, remainingBudget)
            val totalChars = cappedRanges.sumOf { it.length }
            if (totalChars <= 0) {
                refs.add(
                    DistillAdjustmentSourceRef(
                        materialId = live.id,
                        materialRevision = live.revision,
                        title = live.title,
                        status = DistillAdjustmentSourceStatus.NO_RELIABLE_SCOPE,
                    ),
                )
                continue
            }

            val summaryLabel = buildRangeSummary(sections, cappedRanges)
            if (loadSourceText) {
                val slices = materialStore.readText(live.textFile, cappedRanges)
                if (slices == null) {
                    refs.add(
                        DistillAdjustmentSourceRef(
                            materialId = live.id,
                            materialRevision = live.revision,
                            title = live.title,
                            status = DistillAdjustmentSourceStatus.TEXT_UNAVAILABLE,
                        ),
                    )
                    continue
                }
                if (excerptBuilder.isNotEmpty()) excerptBuilder.appendLine()
                excerptBuilder.appendLine("《${live.title}》")
                for (slice in slices) {
                    if (slice.isNotBlank()) {
                        excerptBuilder.appendLine(slice.trim())
                    }
                }
            }
            remainingBudget = (remainingBudget - totalChars).coerceAtLeast(0)
            refs.add(
                DistillAdjustmentSourceRef(
                    materialId = live.id,
                    materialRevision = live.revision,
                    title = live.title,
                    status = DistillAdjustmentSourceStatus.READY,
                    rangeSummary = summaryLabel,
                    charCount = totalChars,
                    ranges = cappedRanges,
                    textFile = live.textFile,
                ),
            )
        }

        val readyRefs = refs.filter { it.status == DistillAdjustmentSourceStatus.READY }
        if (readyRefs.isNotEmpty()) {
            val partialNotice = if (readyRefs.size < refs.size) "partial_sources_unavailable" else null
            return SourcePlanOutcome(
                effectiveSourceMode = DistillCandidateSourceMode.WITH_SOURCE,
                sources = refs,
                sourceNotice = partialNotice,
                excerptsText = excerptBuilder.toString().trim(),
            )
        }

        val primaryIssue = when {
            refs.any { it.status == DistillAdjustmentSourceStatus.RANGES_NEED_REVIEW } ->
                DistillAdjustmentErrorCodes.SOURCE_NEEDS_REVIEW
            refs.any { it.status == DistillAdjustmentSourceStatus.TEXT_UNAVAILABLE } ->
                DistillAdjustmentErrorCodes.SOURCE_TEXT_UNAVAILABLE
            refs.any { it.status == DistillAdjustmentSourceStatus.DELETED } ->
                DistillAdjustmentErrorCodes.SOURCE_DELETED
            else -> DistillAdjustmentErrorCodes.NO_RELIABLE_SOURCE_SCOPE
        }

        return if (sourceMode == DistillCandidateSourceMode.AUTO) {
            SourcePlanOutcome(
                effectiveSourceMode = DistillCandidateSourceMode.PROMPT_ONLY,
                sources = refs,
                sourceNotice = primaryIssue,
            )
        } else {
            SourcePlanOutcome(
                effectiveSourceMode = DistillCandidateSourceMode.WITH_SOURCE,
                sources = refs,
                sourceNotice = primaryIssue,
                blockingErrorCode = primaryIssue,
                canFallbackPromptOnly = true,
            )
        }
    }

    private fun intersectRanges(
        requested: List<DistillTextRange>,
        allowed: List<DistillTextRange>,
    ): List<DistillTextRange> {
        if (requested.isEmpty() || allowed.isEmpty()) return emptyList()
        val normReq = requested.map { it.normalized() }.filter { !it.isEmpty }.sortedBy { it.start }
        val normAllow = allowed.map { it.normalized() }.filter { !it.isEmpty }.sortedBy { it.start }
        val result = ArrayList<DistillTextRange>()
        var i = 0
        var j = 0
        while (i < normReq.size && j < normAllow.size) {
            val a = normReq[i]
            val b = normAllow[j]
            val start = maxOf(a.start, b.start)
            val end = minOf(a.end, b.end)
            if (start < end) {
                if (result.isNotEmpty() && result.last().end >= start) {
                    val prev = result.removeAt(result.lastIndex)
                    result.add(DistillTextRange(prev.start, maxOf(prev.end, end)))
                } else {
                    result.add(DistillTextRange(start, end))
                }
            }
            if (a.end < b.end) i++ else j++
        }
        return result
    }

    private fun capRangesToBudget(
        ranges: List<DistillTextRange>,
        budget: Int,
    ): List<DistillTextRange> {
        if (budget <= 0) return emptyList()
        val result = ArrayList<DistillTextRange>()
        var left = budget
        for (range in ranges) {
            if (left <= 0) break
            val norm = range.normalized()
            if (norm.isEmpty) continue
            if (norm.length <= left) {
                result.add(norm)
                left -= norm.length
            } else {
                result.add(DistillTextRange(norm.start, norm.start + left))
                left = 0
            }
        }
        return result
    }

    private fun buildRangeSummary(
        sections: List<DistillMaterialSection>,
        ranges: List<DistillTextRange>,
    ): String {
        if (ranges.isEmpty()) return ""
        val first = DistillBatching.rangeChapterLabel(sections, ranges.first())
        val last = DistillBatching.rangeChapterLabel(sections, ranges.last())
        val chapterPart = when {
            first.isNotBlank() && last.isNotBlank() && first != last -> "$first – $last"
            first.isNotBlank() -> first
            else -> ""
        }
        val chars = ranges.sumOf { it.length }
        return if (chapterPart.isNotBlank()) "$chapterPart · $chars chars" else "$chars chars"
    }

    private fun computeStartFingerprint(request: DistillAdjustmentStartRequest): String {
        val canonical = buildString {
            append(request.styleId).append('\u0000')
            append(request.baseStyleRevision).append('\u0000')
            append(request.scopeMode.name).append('\u0000')
            append(request.sourceMode.name).append('\u0000')
            append(request.instruction.trim()).append('\u0000')
            append(request.targetBlockIds.joinToString(",")).append('\u0000')
            append(request.lockedBlockIds.sorted().joinToString(",")).append('\u0000')
            append(request.sourceMaterialIds.sorted().joinToString(",")).append('\u0000')
            append(request.sourceCandidateId.orEmpty()).append('\u0000')
            append(request.expectedSourceCandidateRevision?.toString().orEmpty()).append('\u0000')
            if (request.selection != null) {
                append(JsonInstant.encodeToString(request.selection)).append('\u0000')
            }
            if (request.segments.isNotEmpty()) {
                append(JsonInstant.encodeToString(request.segments)).append('\u0000')
            }
            if (request.modelSelection != null) {
                append(JsonInstant.encodeToString(request.modelSelection)).append('\u0000')
            }
        }
        return DistillEntityCodec.sha256Hex(canonical)
    }

    private suspend fun decodeCheckpointInTx(row: DistillWorkEntity): DistillAdjustmentCheckpoint? {
        if (row.payloadBlobId.isBlank()) return null
        val raw = DistillChunkCodec.readBlob(dao, row.payloadBlobId)
        if (raw.isBlank()) return null
        return runCatching {
            JsonInstant.decodeFromString<DistillAdjustmentCheckpoint>(raw)
        }.getOrNull()
    }

    private fun encodeCheckpoint(cp: DistillAdjustmentCheckpoint): String =
        JsonInstant.encodeBuffered(DistillAdjustmentCheckpoint.serializer(), cp)

    private sealed interface StartTxOutcome {
        data class Created(
            val checkpoint: DistillAdjustmentCheckpoint,
            val resolvedTarget: DistillResolvedTarget,
            val restoreGeneration: String,
        ) : StartTxOutcome

        data class Reused(val work: DistillAdjustmentWork) : StartTxOutcome
        data class Rejected(val result: DistillAdjustmentStartResult.Rejected) : StartTxOutcome
    }

    private sealed interface StopTxResult {
        data class Updated(val work: DistillAdjustmentWork) : StopTxResult
        data class NotStoppable(val work: DistillAdjustmentWork) : StopTxResult
    }

    private sealed interface RetryTxResult {
        data class Ready(
            val checkpoint: DistillAdjustmentCheckpoint,
            val target: DistillResolvedTarget,
        ) : RetryTxResult

        data class Rejected(
            val errorCode: String,
            val work: DistillAdjustmentWork,
        ) : RetryTxResult
    }
}
