package me.rerere.rikkihub.data.distill

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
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
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.GenerationTrace
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.service.DistillForegroundService
import me.rerere.rikkihub.service.compressionInputBudget
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.encodeBuffered
import java.io.IOException
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid

private const val TAG = "DistillSelectionService"

private fun assignedBlockIdsForSource(
    materialMode: String,
    sourceBlockIds: List<String>,
    expectedBlocks: List<DistillExpectedBlock>,
): List<String> {
    if (materialMode != DistillSelectionService.MODE_ASSIGNED) return emptyList()
    if (sourceBlockIds.isEmpty()) return emptyList()
    val targetIds = expectedBlocks.mapTo(HashSet()) { it.blockId }
    return if (targetIds.isEmpty()) {
        sourceBlockIds.distinct()
    } else {
        sourceBlockIds.filter { it in targetIds }.distinct()
    }
}

/**
 * Authoritative lookup consumed by [DistillJobService] inside its start transaction.
 *
 * Returns frozen, exclusion-scrubbed UTF-16 ranges keyed by `materialId`:
 * - Only accepts `kind == "selection"`, matching [styleId], confirmed completion
 *   (`ready` / `handing_off` / `handed_off`), and matching material revisions for all
 *   requested [materials] present in the work.
 * - When [blockId] is null, returns the union across all purposes.
 * - When [blockId] is non-null, returns only ranges belonging to that [blockId] and general
 *   (`blockId == null`) readings (in `assigned` mode, unassigned books with empty `blockIds`
 *   never return ranges and `null`-block entries never cross purposes).
 * - Omitted materials have zero hits and must NEVER fall back to full text.
 */
internal suspend fun DistillDao.selectedRangesForWork(
    workId: String,
    styleId: String,
    materials: List<DistillMaterialRef>,
    blockId: String? = null,
): Map<String, List<DistillTextRange>> {
    if (workId.isBlank() || styleId.isBlank() || materials.isEmpty()) return emptyMap()
    val row = getWork(workId) ?: return emptyMap()
    if (row.kind != DistillWorkKind.SELECTION || row.styleId != styleId) return emptyMap()

    val raw = DistillChunkCodec.readBlob(this, row.payloadBlobId)
    val checkpoint = raw.takeIf { it.isNotBlank() }?.let {
        runCatching { JsonInstant.decodeFromString<DistillSelectionCheckpoint>(it) }.getOrNull()
    } ?: return emptyMap()

    if (checkpoint.workId != workId || checkpoint.styleId != styleId) return emptyMap()
    if (!checkpoint.status.isConfirmedReadyForDistill) return emptyMap()

    val frozenById = checkpoint.sources.associateBy { it.materialId }
    // Reject immediately if any requested material's revision differs from the frozen snapshot.
    for (ref in materials) {
        val frozen = frozenById[ref.id]
        if (frozen != null && frozen.revision != ref.revision) {
            return emptyMap()
        }
    }

    val isAssigned = checkpoint.materialMode == DistillSelectionService.MODE_ASSIGNED
    val expectedBlocks = checkpoint.frozenJobParams.expectedBlocks
    val result = LinkedHashMap<String, List<DistillTextRange>>(materials.size)
    for (ref in materials) {
        val frozen = frozenById[ref.id] ?: continue
        val assignedBlocks = if (isAssigned) {
            assignedBlockIdsForSource(checkpoint.materialMode, frozen.blockIds, expectedBlocks).toSet()
        } else {
            null
        }
        if (isAssigned) {
            if (assignedBlocks.isNullOrEmpty()) continue
            if (blockId != null && blockId !in assignedBlocks) continue
        }
        val rawRanges = checkpoint.finalRanges
            .asSequence()
            .filter { entry ->
                if (entry.materialId != ref.id) return@filter false
                if (isAssigned) {
                    val entryBid = entry.blockId ?: return@filter false
                    entryBid in assignedBlocks!! && (blockId == null || entryBid == blockId)
                } else {
                    blockId == null || entry.blockId == null || entry.blockId == blockId
                }
            }
            .flatMap { it.ranges.asSequence() }
            .toList()
        if (rawRanges.isEmpty()) continue
        // Always re-apply frozen allowed bounds and latest exclusions before handing off.
        val clamped = DistillSelectionProtocol.clampToAuthorized(rawRanges, frozen, checkpoint.exclusions)
        if (clamped.isNotEmpty()) {
            result[ref.id] = clamped
        }
    }
    return result
}

private const val SEPARATE_OPERATION_DOMAIN = "distill_separate"
private const val SEPARATE_OPERATION_PREFIX = "distill_sep:"
private const val SEPARATE_JOB_OPERATION_PREFIX = "distill_sep_job:"

internal data class SelectionDownstreamReceipts(
    val allHandedOff: Boolean,
    val items: List<DistillSelectionHandoffItem> = emptyList(),
    val hasGenerationMismatch: Boolean = false,
    val hasSoftDeletedStyle: Boolean = false,
)

private data class DecodedSeparateReceipt(
    val parentStyleId: String,
    val parentMaterialId: String,
    val childStyleId: String,
    val childJobOperationId: String,
)

private fun selectionSeparateReceiptOpId(parentOperationId: String, materialId: String): String =
    "$SEPARATE_OPERATION_PREFIX${DistillEntityCodec.sha256Hex("$parentOperationId\u0000$materialId")}"

private fun selectionSeparateChildJobOpId(parentOperationId: String, materialId: String): String =
    "$SEPARATE_JOB_OPERATION_PREFIX${DistillEntityCodec.sha256Hex("$parentOperationId\u0000$materialId")}"

private suspend fun decodeSeparateReceiptInTx(
    dao: DistillDao,
    payloadBlobId: String,
): DecodedSeparateReceipt? {
    if (payloadBlobId.isBlank()) return null
    val raw = DistillChunkCodec.readBlob(dao, payloadBlobId)
    if (raw.isBlank()) return null
    val obj = runCatching { JsonInstant.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return null
    fun field(name: String): String? = (obj[name] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
    val parentStyleId = field("parentStyleId") ?: return null
    val parentMaterialId = field("parentMaterialId") ?: return null
    val childStyleId = field("childStyleId") ?: return null
    val childJobOperationId = field("childJobOperationId") ?: return null
    return DecodedSeparateReceipt(
        parentStyleId = parentStyleId,
        parentMaterialId = parentMaterialId,
        childStyleId = childStyleId,
        childJobOperationId = childJobOperationId,
    )
}

/**
 * Verifies actual persisted downstream distillation receipts for a selection work inside a DB
 * transaction, covering both single-job (`combined`/`assigned`) and multi-style (`separate`)
 * handoffs, rejecting soft-deleted styles and restore-generation mismatches.
 */
internal suspend fun inspectSelectionDownstreamReceiptsInTx(
    dao: DistillDao,
    checkpoint: DistillSelectionCheckpoint,
    expectedGeneration: String,
): SelectionDownstreamReceipts {
    if (checkpoint.downstreamOperationId.isBlank() || checkpoint.sources.isEmpty()) {
        return SelectionDownstreamReceipts(allHandedOff = false)
    }

    if (checkpoint.materialMode != DistillSelectionService.MODE_SEPARATE) {
        val job = dao.getJobByOperationId(checkpoint.downstreamOperationId)
            ?: return SelectionDownstreamReceipts(allHandedOff = false)
        if (job.restoreGeneration != expectedGeneration) {
            return SelectionDownstreamReceipts(allHandedOff = false, hasGenerationMismatch = true)
        }
        if (job.styleId != checkpoint.styleId) {
            return SelectionDownstreamReceipts(allHandedOff = false)
        }
        val style = dao.getStyle(job.styleId)
        if (style == null || style.deletedAt != null) {
            return SelectionDownstreamReceipts(allHandedOff = false, hasSoftDeletedStyle = true)
        }
        val items = checkpoint.sources.map { src ->
            DistillSelectionHandoffItem(
                materialId = src.materialId,
                styleId = job.styleId,
                jobId = job.id,
                reusedExisting = true,
            )
        }
        return SelectionDownstreamReceipts(allHandedOff = true, items = items)
    }

    val validByMaterialId = LinkedHashMap<String, DistillSelectionHandoffItem>(checkpoint.sources.size)
    val errorByMaterialId = LinkedHashMap<String, String>()
    var hasGenerationMismatch = false
    var hasSoftDeletedStyle = false

    for (src in checkpoint.sources) {
        val receiptKey = selectionSeparateReceiptOpId(checkpoint.downstreamOperationId, src.materialId)
        val defaultChildJobOpId = selectionSeparateChildJobOpId(checkpoint.downstreamOperationId, src.materialId)

        val op = dao.getOperation(receiptKey)
        if (op != null && op.restoreGeneration != expectedGeneration) {
            hasGenerationMismatch = true
            errorByMaterialId[src.materialId] = DistillErrorCodes.RESTORE_GENERATION_CHANGED
            continue
        }
        val decodedReceipt = op
            ?.takeIf { it.domain == SEPARATE_OPERATION_DOMAIN && it.targetId == checkpoint.styleId }
            ?.let { decodeSeparateReceiptInTx(dao, it.payloadBlobId) }
            ?.takeIf { it.parentStyleId == checkpoint.styleId && it.parentMaterialId == src.materialId }

        val jobOpId = decodedReceipt?.childJobOperationId ?: defaultChildJobOpId
        val job = dao.getJobByOperationId(jobOpId) ?: continue
        if (job.restoreGeneration != expectedGeneration) {
            hasGenerationMismatch = true
            errorByMaterialId[src.materialId] = DistillErrorCodes.RESTORE_GENERATION_CHANGED
            continue
        }
        if (decodedReceipt != null && job.styleId != decodedReceipt.childStyleId) {
            continue
        }
        val childStyle = dao.getStyle(job.styleId)
        if (childStyle == null || childStyle.deletedAt != null) {
            hasSoftDeletedStyle = true
            continue
        }
        validByMaterialId[src.materialId] = DistillSelectionHandoffItem(
            materialId = src.materialId,
            styleId = job.styleId,
            jobId = job.id,
            reusedExisting = true,
        )
    }

    val allHandedOff = validByMaterialId.size == checkpoint.sources.size &&
        !hasGenerationMismatch &&
        !hasSoftDeletedStyle
    val items = when {
        allHandedOff -> checkpoint.sources.map { validByMaterialId.getValue(it.materialId) }
        validByMaterialId.isNotEmpty() -> checkpoint.sources.map { src ->
            validByMaterialId[src.materialId] ?: DistillSelectionHandoffItem(
                materialId = src.materialId,
                errorCode = errorByMaterialId[src.materialId] ?: DistillSelectionErrorCodes.HANDOFF_FAILED,
            )
        }
        else -> emptyList()
    }
    return SelectionDownstreamReceipts(
        allHandedOff = allHandedOff,
        items = items,
        hasGenerationMismatch = hasGenerationMismatch,
        hasSoftDeletedStyle = hasSoftDeletedStyle,
    )
}

/**
 * Application-scoped persistent business service for Phase 4 AI material selection & autonomous
 * reading.
 *
 * Shared by mobile Compose and embedded Ktor Web API:
 * - Freezes style revision, ordered material revisions, allowed ranges, focus ranges, exclusions,
 *   dual model selections, queries, review mode, and downstream distillation parameters atomically.
 * - Executes plain-text dual-model search -> optional 3-tier review -> autonomous paginated catalog
 *   reading / paragraph expansion / follow-up search -> dedup finalization -> automatic handoff to
 *   [DistillJobService.start] or [DistillJobService.startSeparate].
 * - Guarantees zero full-text fallback, zero exclusion leakage (across search, review shrinkage,
 *   expand-read, catalog descriptions, and rebuilt prompts), and zero automatic resend on disconnect.
 */
class DistillSelectionService(
    private val context: Context,
    private val appScope: CoroutineScope,
    private val database: AppDatabase,
    private val settingsStore: SettingsStore,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder?,
    private val materials: DistillMaterialService,
    private val materialStore: DistillMaterialStore,
    private val jobService: DistillJobService,
    private val templateLoader: DistillTemplateLoader = DistillTemplateLoader(context),
    private val restoreGenerationProvider: () -> String = { distillStorageRestoreGeneration(context) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val foregroundKeepAlive: (workId: String, acquire: Boolean) -> Unit = { workId, acquire ->
        if (acquire) DistillForegroundService.acquire(context, "selection:$workId")
        else DistillForegroundService.release(context, "selection:$workId")
    },
) {
    private val dao: DistillDao get() = database.distillDao()
    val processToken: String = Uuid.random().toString()

    // Lock ordering: reconcileMutex -> shards[0..31] ascending -> Room (never reversed).
    // Normal single-style requests: ensureReconciled() returns -> shardForStyle(styleId).mutex -> Room.
    private val reconcileMutex = Mutex()
    private val shards = Array(SELECTION_SHARD_COUNT) { StyleShard(it) }
    @Volatile
    private var reconciledGeneration: String? = null

    private val activeRunIds = ConcurrentHashMap.newKeySet<String>()
    private val liveStates = MutableStateFlow<Map<String, DistillSelectionState>>(emptyMap())

    private class StyleShard(val index: Int) {
        val mutex = Mutex()
        val activeRuns = LinkedHashMap<String, ActiveRun>()
        val activeHandoffs = LinkedHashMap<String, ActiveHandoff>()
    }

    private fun shardForStyle(styleId: String): StyleShard = shards[selectionShardIndex(styleId)]

    private suspend fun <T> withAllShardsLocked(block: suspend () -> T): T {
        var acquired = 0
        try {
            while (acquired < shards.size) {
                shards[acquired].mutex.lock()
                acquired++
            }
            return block()
        } finally {
            for (i in acquired - 1 downTo 0) {
                shards[i].mutex.unlock()
            }
        }
    }

    private suspend fun resolveStyleIdForWork(workId: String): String? =
        dao.getWork(workId)?.takeIf { it.kind == DistillWorkKind.SELECTION }?.styleId

    private suspend fun resolveStyleIdForReuse(operationId: String, sourceWorkId: String): String? {
        dao.getWork(operationId)?.takeIf { it.kind == DistillWorkKind.SELECTION }?.styleId?.let { return it }
        return dao.getWork(sourceWorkId)?.takeIf { it.kind == DistillWorkKind.SELECTION }?.styleId
    }

    private class ActiveRun(
        val workId: String,
        val styleId: String,
        val restoreGeneration: String,
        val expectedSeq: AtomicLong,
        val pauseRequested: AtomicBoolean = AtomicBoolean(false),
        val stopRequested: AtomicBoolean = AtomicBoolean(false),
        val proceedRequested: AtomicBoolean = AtomicBoolean(false),
        val handoffStarted: AtomicBoolean = AtomicBoolean(false),
        val cancelPersisted: AtomicBoolean = AtomicBoolean(false),
        @Volatile var latestCheckpoint: DistillSelectionCheckpoint? = null,
        @Volatile var coroutineJob: Job? = null,
    )

    private class ActiveHandoff(
        val workId: String,
        val styleId: String,
        val restoreGeneration: String,
        val expectedSeq: Long,
    )

    private class RunAbortedException : CancellationException("distill_selection_run_aborted")

    private data class LoadedTxMaterial(
        val entity: DistillMaterialEntity,
        val source: DistillMaterialSource,
        val excluded: List<DistillTextRange>,
    )

    @Serializable
    private data class StartFingerprintPayload(
        val styleId: String,
        val baseStyleRevision: Long? = null,
        val materials: List<DistillMaterialRef>,
        val materialMode: String,
        val generalQuery: String,
        val blockQueries: List<Pair<String, String>>,
        val selectorModel: DistillModelSelection? = null,
        val distillModel: DistillModelSelection? = null,
        val reviewMode: DistillSelectionReviewMode,
        val focusRanges: List<Pair<String, List<DistillTextRange>>>,
        val includeManualSamplingAsFocus: Boolean,
        val targetMode: DistillExtractTargetMode? = null,
        val selectedBlockIds: List<String>? = null,
        val templateIdOverride: String? = null,
        val templateOverride: DistillTemplate? = null,
        val outputFormatOverride: DistillOutputFormat? = null,
        val blockOverrides: List<Pair<String, DistillBlockRunOverride>> = emptyList(),
        val supplementOverride: String? = null,
        val batchOptions: DistillBatchOptions = DistillBatchOptions(),
        val autoHandoff: Boolean,
    )

    @Serializable
    private data class ReuseFingerprintPayload(
        val kind: String = "reuse",
        val sourceWorkId: String,
        val baseStyleRevision: Long? = null,
        val materials: List<DistillMaterialRef>,
        val selectorModel: DistillModelSelection? = null,
        val distillModel: DistillModelSelection? = null,
        val reviewMode: DistillSelectionReviewMode? = null,
        val autoHandoff: Boolean,
    )

    // ---- Observation & queries ----

    private fun liveStateIfCurrent(
        liveMap: Map<String, DistillSelectionState>,
        workId: String,
        dbState: DistillSelectionState,
    ): DistillSelectionState {
        val currentGen = readRestoreGenerationOrNull()
        if (currentGen == null || reconciledGeneration != currentGen) return dbState
        val live = liveMap[workId] ?: return dbState
        return if (live.seq >= dbState.seq) live else dbState
    }

    fun observeWork(workId: String): Flow<DistillSelectionState?> = dao.observeWork(workId)
        .onStart { ensureReconciledForObservation() }
        .combine(liveStates) { row, liveMap ->
            if (row == null || row.kind != DistillWorkKind.SELECTION) return@combine null
            val dbState = loadWorkState(workId) ?: return@combine null
            liveStateIfCurrent(liveMap, workId, dbState)
        }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)

    fun observeWorksForStyle(styleId: String): Flow<List<DistillSelectionState>> = dao.observeWorkForStyle(styleId)
        .onStart { ensureReconciledForObservation() }
        .combine(liveStates) { rows, liveMap ->
            if (rows.none { it.kind == DistillWorkKind.SELECTION }) return@combine emptyList()
            loadWorkStatesForStyle(styleId).map { dbState ->
                liveStateIfCurrent(liveMap, dbState.workId, dbState)
            }
        }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)

    suspend fun getWork(workId: String): DistillSelectionState? = withContext(Dispatchers.IO) {
        ensureReconciledForObservation()
        val dbState = loadWorkState(workId) ?: return@withContext null
        liveStateIfCurrent(liveStates.value, workId, dbState)
    }

    suspend fun listWorksForStyle(styleId: String): List<DistillSelectionState> = withContext(Dispatchers.IO) {
        ensureReconciledForObservation()
        val liveMap = liveStates.value
        loadWorkStatesForStyle(styleId).map { dbState ->
            liveStateIfCurrent(liveMap, dbState.workId, dbState)
        }
    }

    // ---- Pre-start preview ----

    /**
     * Resolves both models, active books, authorized character counts, queries, and validation
     * errors before starting, without dispatching any provider request.
     */
    suspend fun preview(request: DistillSelectionStartRequest): DistillSelectionPreview = withContext(Dispatchers.IO) {
        val settings = settingsStore.settingsFlow.value
        val builtIns = templateLoader.loadBuiltIns()
        val activeSources = materials.activeSources(request.styleId)
        val sourceById = activeSources.associateBy { it.materialId }

        database.withTransaction {
            val styleRow = dao.getStyle(request.styleId)?.takeIf { it.deletedAt == null }
            val styleModel = styleRow?.let { DistillEntityCodec.decodeModelSelection(it.modelConfigJson) }
            val configModel = loadDefaultConfigInTx()?.defaultModel

            val distillRes = DistillGeneration.resolveTarget(
                settings = settings,
                requestSelection = request.distillModel,
                styleSelection = styleModel,
                configDefaultSelection = configModel,
            )
            val effectiveSelectorSelection = request.selectorModel?.takeIf { !it.modelId.isNullOrBlank() }
                ?: when (distillRes) {
                    is DistillModelResolution.Ready -> distillRes.target.selectionSnapshot
                    is DistillModelResolution.Unavailable -> distillRes.selectionSnapshot
                }
            val selectorRes = DistillGeneration.resolveTarget(
                settings = settings,
                requestSelection = effectiveSelectorSelection,
                styleSelection = null,
                configDefaultSelection = null,
            )

            val expectedBlocks = if (styleRow != null) {
                resolveExpectedBlocksInTx(styleRow, request, builtIns)
            } else {
                emptyList()
            }

            val previewSources = request.materials.mapNotNull { ref ->
                val src = sourceById[ref.id] ?: return@mapNotNull null
                val textAvailable = materialStore.resolve(src.textFile) != null
                val assignedInMode = request.materialMode != MODE_ASSIGNED ||
                    assignedBlockIdsForSource(request.materialMode, src.blockIds, expectedBlocks).isNotEmpty()
                val authorizedAllowed = if (assignedInMode) src.allowed else emptyList()
                val focus = resolveFocusRangesForSource(src, request, expectedBlocks)
                val excludedCount = dao.getMaterial(ref.id)?.let { decodeExcluded(it.excludedJson).size } ?: 0
                DistillSelectionPreviewSource(
                    materialId = src.materialId,
                    revision = src.revision,
                    title = src.title,
                    allowedChars = DistillSelectionProtocol.totalChars(authorizedAllowed),
                    excludedRangeCount = excludedCount,
                    focusChars = DistillSelectionProtocol.totalChars(focus),
                    blockIds = src.blockIds,
                    textAvailable = textAvailable,
                )
            }

            val uncoveredBlocks = if (request.materialMode == MODE_ASSIGNED) {
                val covered = previewSources.flatMapTo(HashSet()) { it.blockIds }
                expectedBlocks.map { it.blockId }.filter { it !in covered }
            } else {
                emptyList()
            }

            val hasRangesNeedReview = request.materials.any { ref ->
                dao.getMaterial(ref.id)?.rangesNeedReview == true
            }
            val validationError = when {
                styleRow == null -> DistillErrorCodes.STYLE_NOT_FOUND
                request.materialMode !in VALID_MATERIAL_MODES -> DistillSelectionErrorCodes.INVALID_MATERIAL_MODE
                request.materials.isEmpty() -> DistillErrorCodes.EMPTY_SOURCE
                !materialsMatchActive(request.materials, activeSources) -> DistillErrorCodes.SOURCE_MISMATCH
                hasRangesNeedReview -> DistillErrorCodes.RANGES_NEED_REVIEW
                previewSources.any { !it.textAvailable } -> DistillErrorCodes.SOURCE_UNAVAILABLE
                previewSources.all { it.allowedChars == 0 } -> DistillErrorCodes.EMPTY_SELECTION
                !hasEffectiveQuery(request.generalQuery, request.blockQueries) -> DistillSelectionErrorCodes.EMPTY_QUERY
                selectorRes is DistillModelResolution.Unavailable -> selectorRes.errorCode
                distillRes is DistillModelResolution.Unavailable -> distillRes.errorCode
                else -> null
            }

            DistillSelectionPreview(
                styleId = request.styleId,
                materialMode = request.materialMode,
                reviewMode = request.reviewMode,
                selectorModel = when (selectorRes) {
                    is DistillModelResolution.Ready -> selectorRes.target.selectionSnapshot
                    is DistillModelResolution.Unavailable -> selectorRes.selectionSnapshot
                },
                selectorModelReady = selectorRes is DistillModelResolution.Ready,
                selectorErrorCode = (selectorRes as? DistillModelResolution.Unavailable)?.errorCode,
                distillModel = when (distillRes) {
                    is DistillModelResolution.Ready -> distillRes.target.selectionSnapshot
                    is DistillModelResolution.Unavailable -> distillRes.selectionSnapshot
                },
                distillModelReady = distillRes is DistillModelResolution.Ready,
                distillErrorCode = (distillRes as? DistillModelResolution.Unavailable)?.errorCode,
                generalQuery = request.generalQuery.trim(),
                blockQueries = request.blockQueries.mapValues { it.value.trim() }.filterValues { it.isNotEmpty() },
                sources = previewSources,
                uncoveredBlockIds = uncoveredBlocks,
                validationErrorCode = validationError,
            )
        }
    }

    // ---- Start ----

    suspend fun start(request: DistillSelectionStartRequest): DistillSelectionStartResult = withContext(Dispatchers.IO) {
        if (request.operationId.isBlank()) {
            return@withContext DistillSelectionStartResult.Rejected(DistillErrorCodes.OPERATION_CONFLICT)
        }
        if (request.materialMode !in VALID_MATERIAL_MODES) {
            return@withContext DistillSelectionStartResult.Rejected(DistillSelectionErrorCodes.INVALID_MATERIAL_MODE)
        }
        if (!hasEffectiveQuery(request.generalQuery, request.blockQueries)) {
            return@withContext DistillSelectionStartResult.Rejected(DistillSelectionErrorCodes.EMPTY_QUERY)
        }

        val settings = settingsStore.settingsFlow.value
        val builtIns = templateLoader.loadBuiltIns()
        val fingerprint = computeStartFingerprint(request)

        val shard = shardForStyle(request.styleId)
        var outcome: DistillSelectionStartResult? = null
        while (outcome == null) {
            currentCoroutineContext().ensureActive()
            ensureReconciled()
            outcome = shard.mutex.withLock {
                val currentGen = requireRestoreGeneration()
                if (reconciledGeneration != currentGen) return@withLock null
                val now = clock()

                val txResult = database.withTransaction {
                    acceptStartInTx(
                        request = request,
                        fingerprint = fingerprint,
                        builtIns = builtIns,
                        settings = settings,
                        currentGen = currentGen,
                        now = now,
                    )
                }

                when (txResult) {
                    is TxStartOutcome.Rejected -> txResult.rejection
                    is TxStartOutcome.Replayed -> {
                        val state = toPublicState(txResult.checkpoint, txResult.seq, inCurrentProcess = txResult.checkpoint.workId in activeRunIds)
                        publishState(state)
                        DistillSelectionStartResult.Accepted(state, reusedExisting = true)
                    }
                    is TxStartOutcome.Created -> {
                        val state = launchRunLocked(shard, txResult.checkpoint, txResult.seq)
                        DistillSelectionStartResult.Accepted(state, reusedExisting = false)
                    }
                }
            }
        }
        outcome
    }

    // ---- Review ----

    suspend fun review(
        workId: String,
        action: DistillSelectionReviewAction,
    ): DistillSelectionActionResult = withContext(Dispatchers.IO) {
        var outcome: DistillSelectionActionResult? = null
        while (outcome == null) {
            currentCoroutineContext().ensureActive()
            ensureReconciled()
            val styleId = resolveStyleIdForWork(workId)
                ?: return@withContext DistillSelectionActionResult.NotFound(workId)
            val shard = shardForStyle(styleId)
            outcome = shard.mutex.withLock {
                val currentGen = requireRestoreGeneration()
                if (reconciledGeneration != currentGen) return@withLock null
                val now = clock()
                val tx = database.withTransaction {
                    val row = dao.getWork(workId)?.takeIf { it.kind == DistillWorkKind.SELECTION && it.styleId == styleId }
                        ?: return@withTransaction TxActionOutcome.NotFound
                    val checkpoint = decodeCheckpointInTx(row) ?: return@withTransaction TxActionOutcome.NotFound

                    if (action.operationId.isNotBlank() && action.operationId in checkpoint.appliedOperationIds) {
                        return@withTransaction TxActionOutcome.Replayed(checkpoint, row.seq)
                    }
                    if (action.expectedSeq != null && row.seq != action.expectedSeq) {
                        return@withTransaction TxActionOutcome.Conflict(checkpoint, row.seq)
                    }
                    if (checkpoint.status !in setOf(
                            DistillSelectionStatus.AWAITING_REVIEW,
                            DistillSelectionStatus.PAUSED,
                            DistillSelectionStatus.NEEDS_INPUT,
                        )
                    ) {
                        return@withTransaction TxActionOutcome.Rejected(DistillSelectionErrorCodes.INVALID_STATE, checkpoint, row.seq)
                    }

                    val mutated = applyReviewAction(checkpoint, action, now)
                    if (mutated is ReviewApplyResult.Error) {
                        return@withTransaction TxActionOutcome.Rejected(mutated.errorCode, checkpoint, row.seq)
                    }
                    var next = (mutated as ReviewApplyResult.Success).checkpoint
                        .withAppliedOp(action.operationId)
                        .copy(restoreGeneration = currentGen, updatedAt = now)

                    val shouldLaunch = action.confirmAndContinue
                    if (shouldLaunch) {
                        val pendingRoundIndices = next.searchBatches
                            .filter { it.status == DistillSelectionBatchStatus.PENDING }
                            .mapTo(HashSet()) { it.roundIndex }
                        val hasRemainingSearch = pendingRoundIndices.isNotEmpty()
                        val hasRemainingInitialSearch = pendingRoundIndices.any { roundIdx ->
                            next.searchRounds.firstOrNull { it.roundIndex == roundIdx }?.requestedByDistill != true
                        }
                        val hasPendingFollowup = next.searchRounds.any {
                            it.roundIndex in pendingRoundIndices && it.origin == DistillSelectionCandidateOrigin.FOLLOWUP_SEARCH
                        }
                        next = next.copy(
                            initialReviewCompleted = next.initialReviewCompleted || !hasRemainingInitialSearch,
                            pauseRequested = false,
                            stopRequested = false,
                            consecutiveNoProgressTurns = 0,
                            errorCode = null,
                            errorHttpStatus = null,
                            canRetryNonStream = false,
                        )
                        val hasApprovedOrFocus = next.candidates.any { it.status == DistillSelectionCandidateStatus.APPROVED } ||
                            next.sources.any { src ->
                                hasAuthorizedPurposeForSource(next, src) &&
                                    DistillSelectionProtocol.clampToAuthorized(src.focusRanges, src, next.exclusions).isNotEmpty()
                            }
                        next = when {
                            hasRemainingSearch -> next.copy(
                                status = DistillSelectionStatus.RUNNING,
                                phase = if (hasPendingFollowup) DistillSelectionPhase.FOLLOWUP_SEARCH else DistillSelectionPhase.SEARCHING,
                                processToken = processToken,
                            )
                            hasApprovedOrFocus -> next.copy(
                                status = DistillSelectionStatus.RUNNING,
                                phase = DistillSelectionPhase.READING,
                                processToken = processToken,
                            )
                            else -> next.copy(
                                status = DistillSelectionStatus.NEEDS_INPUT,
                                phase = DistillSelectionPhase.REVIEWING,
                                errorCode = DistillSelectionErrorCodes.NO_USABLE_TEXT,
                                processToken = "",
                            )
                        }
                        if (next.status == DistillSelectionStatus.RUNNING) {
                            val activeConflict = findActiveSelectionConflictInTx(
                                styleId = checkpoint.styleId,
                                excludeWorkId = workId,
                                currentGen = currentGen,
                            )
                            if (activeConflict != null) {
                                return@withTransaction TxActionOutcome.Rejected(activeConflict.first, checkpoint, row.seq)
                            }
                        }
                    }

                    val savedSeq = saveCheckpointInTx(row, next, now)
                    TxActionOutcome.Saved(next, savedSeq, launchAfter = next.status == DistillSelectionStatus.RUNNING)
                }
                finalizeActionLocked(shard, workId, tx)
            }
        }
        outcome
    }

    // ---- Pause & Stop ----

    suspend fun pause(
        workId: String,
        expectedSeq: Long? = null,
        operationId: String = "",
    ): DistillSelectionActionResult = withContext(Dispatchers.IO) {
        var outcome: DistillSelectionActionResult? = null
        while (outcome == null) {
            currentCoroutineContext().ensureActive()
            ensureReconciled()
            val styleId = resolveStyleIdForWork(workId)
                ?: return@withContext DistillSelectionActionResult.NotFound(workId)
            val shard = shardForStyle(styleId)
            outcome = shard.mutex.withLock {
                val currentGen = requireRestoreGeneration()
                if (reconciledGeneration != currentGen) return@withLock null
                val now = clock()
                val activeRun = shard.activeRuns[workId]?.takeIf { it.restoreGeneration == currentGen }
                val tx = database.withTransaction {
                    val row = dao.getWork(workId)?.takeIf { it.kind == DistillWorkKind.SELECTION && it.styleId == styleId }
                        ?: return@withTransaction TxActionOutcome.NotFound
                    val checkpoint = decodeCheckpointInTx(row) ?: return@withTransaction TxActionOutcome.NotFound
                    if (operationId.isNotBlank() && operationId in checkpoint.appliedOperationIds) {
                        return@withTransaction TxActionOutcome.Replayed(checkpoint, row.seq)
                    }
                    if (expectedSeq != null && row.seq != expectedSeq) {
                        return@withTransaction TxActionOutcome.Conflict(checkpoint, row.seq)
                    }
                    if (checkpoint.status == DistillSelectionStatus.HANDING_OFF ||
                        workId in shard.activeHandoffs ||
                        activeRun?.handoffStarted?.get() == true ||
                        activeRun?.proceedRequested?.get() == true
                    ) {
                        return@withTransaction TxActionOutcome.Rejected(DistillSelectionErrorCodes.INVALID_STATE, checkpoint, row.seq)
                    }
                    if (!checkpoint.status.isActive || activeRun?.stopRequested?.get() == true) {
                        return@withTransaction TxActionOutcome.Saved(checkpoint, row.seq, launchAfter = false)
                    }
                    activeRun?.pauseRequested?.set(true)
                    val nextStatus = if (activeRun != null && activeRun.coroutineJob?.isActive == true) {
                        DistillSelectionStatus.PAUSING
                    } else {
                        DistillSelectionStatus.PAUSED
                    }
                    val next = checkpoint.copy(
                        status = nextStatus,
                        pauseRequested = nextStatus == DistillSelectionStatus.PAUSING,
                        processToken = if (nextStatus.isActive) processToken else "",
                        updatedAt = now,
                    ).withAppliedOp(operationId)
                    val savedSeq = saveCheckpointInTx(row, next, now)
                    if (activeRun != null) {
                        activeRun.expectedSeq.set(savedSeq)
                        activeRun.latestCheckpoint = next
                    }
                    TxActionOutcome.Saved(next, savedSeq, launchAfter = false)
                }
                finalizeActionLocked(shard, workId, tx)
            }
        }
        outcome
    }

    suspend fun stop(
        workId: String,
        expectedSeq: Long? = null,
        operationId: String = "",
    ): DistillSelectionActionResult = withContext(Dispatchers.IO) {
        var outcome: DistillSelectionActionResult? = null
        var toCancel: Job? = null
        while (outcome == null) {
            currentCoroutineContext().ensureActive()
            ensureReconciled()
            val styleId = resolveStyleIdForWork(workId)
                ?: return@withContext DistillSelectionActionResult.NotFound(workId)
            val shard = shardForStyle(styleId)
            toCancel = null
            outcome = shard.mutex.withLock {
                val currentGen = requireRestoreGeneration()
                if (reconciledGeneration != currentGen) return@withLock null
                val now = clock()
                val activeRun = shard.activeRuns[workId]?.takeIf { it.restoreGeneration == currentGen }
                val tx = database.withTransaction {
                    val row = dao.getWork(workId)?.takeIf { it.kind == DistillWorkKind.SELECTION && it.styleId == styleId }
                        ?: return@withTransaction TxActionOutcome.NotFound
                    val checkpoint = decodeCheckpointInTx(row) ?: return@withTransaction TxActionOutcome.NotFound
                    if (operationId.isNotBlank() && operationId in checkpoint.appliedOperationIds) {
                        return@withTransaction TxActionOutcome.Replayed(checkpoint, row.seq)
                    }
                    if (expectedSeq != null && row.seq != expectedSeq) {
                        return@withTransaction TxActionOutcome.Conflict(checkpoint, row.seq)
                    }
                    if (checkpoint.status == DistillSelectionStatus.HANDED_OFF || checkpoint.status == DistillSelectionStatus.STOPPED) {
                        return@withTransaction TxActionOutcome.Saved(checkpoint, row.seq, launchAfter = false)
                    }
                    if (checkpoint.status == DistillSelectionStatus.HANDING_OFF ||
                        workId in shard.activeHandoffs ||
                        activeRun?.handoffStarted?.get() == true ||
                        activeRun?.proceedRequested?.get() == true
                    ) {
                        return@withTransaction TxActionOutcome.Rejected(DistillSelectionErrorCodes.INVALID_STATE, checkpoint, row.seq)
                    }
                    if (activeRun != null && checkpoint.status.isActive && activeRun.coroutineJob?.isActive == true) {
                        activeRun.stopRequested.set(true)
                        toCancel = activeRun.coroutineJob
                        val next = checkpoint.copy(
                            status = DistillSelectionStatus.STOPPING,
                            stopRequested = true,
                            pauseRequested = false,
                            processToken = processToken,
                            updatedAt = now,
                        ).withAppliedOp(operationId)
                        val savedSeq = saveCheckpointInTx(row, next, now)
                        activeRun.expectedSeq.set(savedSeq)
                        activeRun.latestCheckpoint = next
                        TxActionOutcome.Saved(next, savedSeq, launchAfter = false)
                    } else {
                        val next = markInFlightUnconfirmedOnStop(checkpoint, stoppedByUser = true)
                            .copy(updatedAt = now)
                            .withAppliedOp(operationId)
                        val savedSeq = saveCheckpointInTx(row, next, now)
                        TxActionOutcome.Saved(next, savedSeq, launchAfter = false)
                    }
                }
                finalizeActionLocked(shard, workId, tx)
            }
        }
        toCancel?.cancel(CancellationException("distill_selection_stopped"))
        outcome
    }

    // ---- Resume & In-place Model Replacement ----

    suspend fun resume(
        workId: String,
        request: DistillSelectionResumeRequest = DistillSelectionResumeRequest(),
    ): DistillSelectionActionResult = withContext(Dispatchers.IO) {
        val settings = settingsStore.settingsFlow.value
        var outcome: DistillSelectionActionResult? = null
        while (outcome == null) {
            currentCoroutineContext().ensureActive()
            ensureReconciled()
            val styleId = resolveStyleIdForWork(workId)
                ?: return@withContext DistillSelectionActionResult.NotFound(workId)
            val shard = shardForStyle(styleId)
            outcome = shard.mutex.withLock {
                val currentGen = requireRestoreGeneration()
                if (reconciledGeneration != currentGen) return@withLock null
                val now = clock()
                val tx = database.withTransaction {
                    val row = dao.getWork(workId)?.takeIf { it.kind == DistillWorkKind.SELECTION && it.styleId == styleId }
                        ?: return@withTransaction TxActionOutcome.NotFound
                    val checkpoint = decodeCheckpointInTx(row) ?: return@withTransaction TxActionOutcome.NotFound
                    if (request.operationId.isNotBlank() && request.operationId in checkpoint.appliedOperationIds) {
                        return@withTransaction TxActionOutcome.Replayed(checkpoint, row.seq)
                    }
                    if (request.expectedSeq != null && row.seq != request.expectedSeq) {
                        return@withTransaction TxActionOutcome.Conflict(checkpoint, row.seq)
                    }
                    if (checkpoint.status.isActive ||
                        checkpoint.status == DistillSelectionStatus.HANDED_OFF ||
                        checkpoint.status == DistillSelectionStatus.READY
                    ) {
                        return@withTransaction TxActionOutcome.Saved(checkpoint, row.seq, launchAfter = false)
                    }

                    if (request.resendUnconfirmed && request.skipUnconfirmed) {
                        return@withTransaction TxActionOutcome.Rejected(
                            DistillSelectionErrorCodes.INVALID_STATE,
                            checkpoint,
                            row.seq,
                        )
                    }

                    val activeConflict = findActiveSelectionConflictInTx(
                        styleId = checkpoint.styleId,
                        excludeWorkId = workId,
                        currentGen = currentGen,
                    )
                    if (activeConflict != null) {
                        return@withTransaction TxActionOutcome.Rejected(activeConflict.first, checkpoint, row.seq)
                    }

                    // Guard unconfirmed steps: never resend unless the user explicitly consented.
                    val hasUnconfirmed = checkpoint.unconfirmedStep != null ||
                        checkpoint.searchBatches.any {
                            it.status == DistillSelectionBatchStatus.UNCONFIRMED ||
                                it.clarifyStatus == DistillSelectionBatchStatus.UNCONFIRMED
                        } ||
                        checkpoint.distillTurns.any { it.status == DistillSelectionBatchStatus.UNCONFIRMED }
                    if (hasUnconfirmed && !request.resendUnconfirmed && !request.skipUnconfirmed) {
                        return@withTransaction TxActionOutcome.Rejected(
                            DistillSelectionErrorCodes.UNCONFIRMED_STEP_PENDING,
                            checkpoint,
                            row.seq,
                        )
                    }

                    // In-place model replacement validation (never silently fall back).
                    var selectorModel = checkpoint.selectorModel
                    var distillModel = checkpoint.distillModel
                    if (request.selectorModelOverride != null) {
                        val res = DistillGeneration.resolveTarget(settings, requestSelection = request.selectorModelOverride)
                        if (res is DistillModelResolution.Unavailable) {
                            return@withTransaction TxActionOutcome.Rejected(res.errorCode, checkpoint, row.seq)
                        }
                        selectorModel = (res as DistillModelResolution.Ready).target.selectionSnapshot
                    }
                    if (request.distillModelOverride != null) {
                        val res = DistillGeneration.resolveTarget(settings, requestSelection = request.distillModelOverride)
                        if (res is DistillModelResolution.Unavailable) {
                            return@withTransaction TxActionOutcome.Rejected(res.errorCode, checkpoint, row.seq)
                        }
                        distillModel = (res as DistillModelResolution.Ready).target.selectionSnapshot
                    }

                    val updatedBatches = checkpoint.searchBatches.map { batch ->
                        val isClarifyUnconfirmed = batch.mainSearchDone && (
                            batch.status == DistillSelectionBatchStatus.UNCONFIRMED ||
                                batch.clarifyStatus == DistillSelectionBatchStatus.UNCONFIRMED
                            )
                        val isClarifyFailed = batch.mainSearchDone && (
                            batch.status == DistillSelectionBatchStatus.FAILED ||
                                batch.clarifyStatus == DistillSelectionBatchStatus.FAILED
                            )
                        when {
                            isClarifyUnconfirmed && request.skipUnconfirmed -> {
                                val skippedKeys = batch.pendingClarifyItems.map { it.key }
                                batch.copy(
                                    status = DistillSelectionBatchStatus.DONE,
                                    clarifyStatus = DistillSelectionBatchStatus.SKIPPED,
                                    pendingClarifyItems = emptyList(),
                                    clarifiedInvalidIds = (batch.clarifiedInvalidIds + skippedKeys).distinct(),
                                    errorCode = null,
                                    errorHttpStatus = null,
                                )
                            }
                            isClarifyUnconfirmed || isClarifyFailed -> batch.copy(
                                status = DistillSelectionBatchStatus.PENDING,
                                clarifyStatus = DistillSelectionBatchStatus.PENDING,
                                errorCode = null,
                                errorHttpStatus = null,
                            )
                            batch.status == DistillSelectionBatchStatus.UNCONFIRMED -> batch.copy(
                                status = if (request.skipUnconfirmed) {
                                    DistillSelectionBatchStatus.SKIPPED
                                } else {
                                    DistillSelectionBatchStatus.PENDING
                                },
                                errorCode = null,
                                errorHttpStatus = null,
                            )
                            batch.status == DistillSelectionBatchStatus.FAILED -> batch.copy(
                                status = DistillSelectionBatchStatus.PENDING,
                                errorCode = null,
                                errorHttpStatus = null,
                            )
                            else -> batch
                        }
                    }
                    val updatedTurns = checkpoint.distillTurns.map { turn ->
                        when (turn.status) {
                            DistillSelectionBatchStatus.UNCONFIRMED -> turn.copy(
                                status = if (request.skipUnconfirmed) DistillSelectionBatchStatus.SKIPPED else DistillSelectionBatchStatus.PENDING,
                                errorCode = null,
                                errorHttpStatus = null,
                            )
                            DistillSelectionBatchStatus.FAILED -> turn.copy(
                                status = DistillSelectionBatchStatus.PENDING,
                                errorCode = null,
                                errorHttpStatus = null,
                            )
                            else -> turn
                        }
                    }

                    val next = checkpoint.copy(
                        restoreGeneration = currentGen,
                        processToken = processToken,
                        status = DistillSelectionStatus.RUNNING,
                        pauseRequested = false,
                        stopRequested = false,
                        selectorModel = selectorModel,
                        distillModel = distillModel,
                        searchBatches = updatedBatches,
                        distillTurns = updatedTurns,
                        unconfirmedStep = null,
                        errorCode = null,
                        errorHttpStatus = null,
                        canRetryNonStream = false,
                        updatedAt = now,
                    ).withAppliedOp(request.operationId)

                    val savedSeq = saveCheckpointInTx(row, next, now)
                    TxActionOutcome.Saved(next, savedSeq, launchAfter = true)
                }
                finalizeActionLocked(shard, workId, tx)
            }
        }
        outcome
    }

    // ---- Refine query & search more (e.g. from NEEDS_INPUT or PAUSED) ----

    suspend fun updateQueryAndSearch(
        workId: String,
        request: DistillSelectionUpdateQueryRequest,
    ): DistillSelectionActionResult = withContext(Dispatchers.IO) {
        val settings = settingsStore.settingsFlow.value
        var outcome: DistillSelectionActionResult? = null
        while (outcome == null) {
            currentCoroutineContext().ensureActive()
            ensureReconciled()
            val styleId = resolveStyleIdForWork(workId)
                ?: return@withContext DistillSelectionActionResult.NotFound(workId)
            val shard = shardForStyle(styleId)
            outcome = shard.mutex.withLock {
                val currentGen = requireRestoreGeneration()
                if (reconciledGeneration != currentGen) return@withLock null
                val now = clock()
                val tx = database.withTransaction {
                    val row = dao.getWork(workId)?.takeIf { it.kind == DistillWorkKind.SELECTION && it.styleId == styleId }
                        ?: return@withTransaction TxActionOutcome.NotFound
                    val checkpoint = decodeCheckpointInTx(row) ?: return@withTransaction TxActionOutcome.NotFound
                    if (request.operationId.isNotBlank() && request.operationId in checkpoint.appliedOperationIds) {
                        return@withTransaction TxActionOutcome.Replayed(checkpoint, row.seq)
                    }
                    if (request.expectedSeq != null && row.seq != request.expectedSeq) {
                        return@withTransaction TxActionOutcome.Conflict(checkpoint, row.seq)
                    }
                    if (checkpoint.status.isActive || checkpoint.status == DistillSelectionStatus.HANDED_OFF) {
                        return@withTransaction TxActionOutcome.Rejected(DistillSelectionErrorCodes.INVALID_STATE, checkpoint, row.seq)
                    }

                    val activeConflict = findActiveSelectionConflictInTx(
                        styleId = checkpoint.styleId,
                        excludeWorkId = workId,
                        currentGen = currentGen,
                    )
                    if (activeConflict != null) {
                        return@withTransaction TxActionOutcome.Rejected(activeConflict.first, checkpoint, row.seq)
                    }

                    var next = checkpoint
                    if (request.manualAdditions.isNotEmpty()) {
                        val manualRes = applyManualAdditions(next, request.manualAdditions)
                        if (manualRes is ReviewApplyResult.Error) {
                            return@withTransaction TxActionOutcome.Rejected(manualRes.errorCode, checkpoint, row.seq)
                        }
                        next = (manualRes as ReviewApplyResult.Success).checkpoint
                    }

                    val newGeneral = request.generalQuery?.trim() ?: next.generalQuery
                    val newBlockQueries = request.blockQueries
                        ?.mapValues { it.value.trim() }
                        ?.filterValues { it.isNotEmpty() }
                        ?: next.blockQueries

                    if (!hasEffectiveQuery(newGeneral, newBlockQueries) && request.manualAdditions.isEmpty()) {
                        return@withTransaction TxActionOutcome.Rejected(DistillSelectionErrorCodes.EMPTY_QUERY, checkpoint, row.seq)
                    }

                    val selectorRes = DistillGeneration.resolveTarget(settings, requestSelection = next.selectorModel)
                    val selectorBudget = (selectorRes as? DistillModelResolution.Ready)?.target?.let { computeSearchBudget(it) }
                        ?: DistillSelectionProtocol.DEFAULT_SEARCH_BUDGET_TOKENS

                    val planned = planSearchRoundsForQueries(
                        checkpoint = next.copy(generalQuery = newGeneral, blockQueries = newBlockQueries),
                        generalQuery = newGeneral,
                        blockQueries = newBlockQueries,
                        origin = DistillSelectionCandidateOrigin.FOLLOWUP_SEARCH,
                        requestedByDistill = false,
                        maxInputTokens = selectorBudget,
                    ) ?: return@withTransaction TxActionOutcome.Rejected(DistillErrorCodes.SOURCE_UNAVAILABLE, checkpoint, row.seq)

                    next = planned.copy(
                        restoreGeneration = currentGen,
                        processToken = processToken,
                        status = DistillSelectionStatus.RUNNING,
                        phase = if (planned.searchBatches.any { it.status == DistillSelectionBatchStatus.PENDING }) {
                            DistillSelectionPhase.FOLLOWUP_SEARCH
                        } else {
                            DistillSelectionPhase.READING
                        },
                        pauseRequested = false,
                        stopRequested = false,
                        errorCode = null,
                        errorHttpStatus = null,
                        canRetryNonStream = false,
                        updatedAt = now,
                    ).withAppliedOp(request.operationId)

                    val savedSeq = saveCheckpointInTx(row, next, now)
                    TxActionOutcome.Saved(next, savedSeq, launchAfter = true)
                }
                finalizeActionLocked(shard, workId, tx)
            }
        }
        outcome
    }

    // ---- "用已有材料提炼" / Explicit Handoff ----

    private sealed interface ProceedStep1 {
        data class Done(val result: DistillSelectionActionResult) : ProceedStep1
        data class Ready(
            val styleId: String,
            val toCancel: Job?,
            val cancelledRun: ActiveRun?,
            val preCancelSeq: Long,
            val generation: String,
        ) : ProceedStep1
    }

    private data class PreparedHandoff(
        val checkpoint: DistillSelectionCheckpoint,
        val token: ActiveHandoff,
    )

    suspend fun proceedWithCurrent(
        workId: String,
        request: DistillSelectionProceedRequest = DistillSelectionProceedRequest(),
    ): DistillSelectionActionResult = withContext(Dispatchers.IO) {
        // Step 1: Validate seq/replay and claim proceed ownership before cancelling any active run.
        var step1: ProceedStep1? = null
        while (step1 == null) {
            currentCoroutineContext().ensureActive()
            ensureReconciled()
            val styleId = resolveStyleIdForWork(workId)
                ?: return@withContext DistillSelectionActionResult.NotFound(workId)
            val shard = shardForStyle(styleId)
            step1 = shard.mutex.withLock {
                val currentGen = requireRestoreGeneration()
                if (reconciledGeneration != currentGen) return@withLock null
                val (row, checkpoint) = loadWorkPair(workId)
                    ?: return@withLock ProceedStep1.Done(DistillSelectionActionResult.NotFound(workId))
                if (row.styleId != styleId) {
                    return@withLock ProceedStep1.Done(DistillSelectionActionResult.NotFound(workId))
                }
                if (request.operationId.isNotBlank() && request.operationId in checkpoint.appliedOperationIds) {
                    val state = toPublicState(checkpoint, row.seq, inCurrentProcess = workId in activeRunIds)
                    publishState(state)
                    return@withLock ProceedStep1.Done(DistillSelectionActionResult.Updated(state, reusedExisting = true))
                }
                if (request.expectedSeq != null && row.seq != request.expectedSeq) {
                    val state = toPublicState(checkpoint, row.seq, inCurrentProcess = workId in activeRunIds)
                    publishState(state)
                    return@withLock ProceedStep1.Done(DistillSelectionActionResult.Conflict(state))
                }
                if (checkpoint.status == DistillSelectionStatus.HANDED_OFF) {
                    val state = toPublicState(checkpoint, row.seq, inCurrentProcess = false)
                    publishState(state)
                    return@withLock ProceedStep1.Done(DistillSelectionActionResult.Updated(state, reusedExisting = false))
                }
                if (checkpoint.status == DistillSelectionStatus.HANDING_OFF || workId in shard.activeHandoffs) {
                    val state = toPublicState(checkpoint, row.seq, inCurrentProcess = workId in activeRunIds)
                    publishState(state)
                    return@withLock ProceedStep1.Done(
                        DistillSelectionActionResult.Rejected(DistillSelectionErrorCodes.INVALID_STATE, state),
                    )
                }
                val activeRun = shard.activeRuns[workId]?.takeIf { it.restoreGeneration == currentGen }
                if (activeRun != null) {
                    if (activeRun.handoffStarted.get()) {
                        val state = toPublicState(checkpoint, row.seq, inCurrentProcess = true)
                        publishState(state)
                        return@withLock ProceedStep1.Done(
                            DistillSelectionActionResult.Rejected(DistillSelectionErrorCodes.INVALID_STATE, state),
                        )
                    }
                    if (activeRun.stopRequested.get() ||
                        activeRun.proceedRequested.get() ||
                        checkpoint.status == DistillSelectionStatus.STOPPING
                    ) {
                        val state = toPublicState(checkpoint, row.seq, inCurrentProcess = true)
                        publishState(state)
                        return@withLock ProceedStep1.Done(DistillSelectionActionResult.Conflict(state))
                    }
                    // Setting proceedRequested BEFORE cancel prevents executeRun from writing
                    // STOPPED or bumping seq, avoiding STOPPED/seq conflict across join().
                    activeRun.proceedRequested.set(true)
                    activeRun.stopRequested.set(true)
                    ProceedStep1.Ready(
                        styleId = styleId,
                        toCancel = activeRun.coroutineJob,
                        cancelledRun = activeRun,
                        preCancelSeq = row.seq,
                        generation = currentGen,
                    )
                } else {
                    if (checkpoint.status == DistillSelectionStatus.STOPPING) {
                        val state = toPublicState(checkpoint, row.seq, inCurrentProcess = false)
                        publishState(state)
                        return@withLock ProceedStep1.Done(DistillSelectionActionResult.Conflict(state))
                    }
                    ProceedStep1.Ready(
                        styleId = styleId,
                        toCancel = null,
                        cancelledRun = null,
                        preCancelSeq = row.seq,
                        generation = currentGen,
                    )
                }
            }
        }
        if (step1 is ProceedStep1.Done) return@withContext step1.result
        val readyStep1 = step1 as ProceedStep1.Ready

        // Step 2: Cancel and join OUTSIDE shard.mutex so persistTransition/finally never deadlock.
        if (readyStep1.toCancel != null) {
            try {
                readyStep1.toCancel.cancel(CancellationException("distill_selection_proceed_now"))
                readyStep1.toCancel.join()
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) {
                    readyStep1.cancelledRun?.let { settleAbandonedProceedRun(it) }
                }
                throw cancel
            }
        }

        // Step 3: Re-verify generation/seq/status and freeze latest usable ranges atomically.
        var preparedHandoff: PreparedHandoff? = null
        val shard = shardForStyle(readyStep1.styleId)
        val step3Result: DistillSelectionActionResult = shard.mutex.withLock {
            val currentGen = requireRestoreGeneration()
            if (currentGen != readyStep1.generation || reconciledGeneration != currentGen) {
                val current = loadWorkState(workId)
                return@withLock DistillSelectionActionResult.Rejected(
                    DistillErrorCodes.RESTORE_GENERATION_CHANGED,
                    current,
                )
            }
            if (shard.activeRuns[workId] != null || workId in shard.activeHandoffs) {
                val current = loadWorkState(workId)
                    ?: return@withLock DistillSelectionActionResult.NotFound(workId)
                return@withLock DistillSelectionActionResult.Conflict(current)
            }
            val now = clock()
            val tx = database.withTransaction {
                val row = dao.getWork(workId)?.takeIf { it.kind == DistillWorkKind.SELECTION && it.styleId == readyStep1.styleId }
                    ?: return@withTransaction TxActionOutcome.NotFound
                val checkpoint = decodeCheckpointInTx(row) ?: return@withTransaction TxActionOutcome.NotFound
                if (request.operationId.isNotBlank() && request.operationId in checkpoint.appliedOperationIds) {
                    return@withTransaction TxActionOutcome.Replayed(checkpoint, row.seq)
                }
                if (row.seq != readyStep1.preCancelSeq || (request.expectedSeq != null && row.seq != request.expectedSeq)) {
                    if (checkpoint.status == DistillSelectionStatus.STOPPING) {
                        val settled = markInFlightUnconfirmedOnStop(checkpoint, stoppedByUser = true)
                            .copy(updatedAt = now)
                        val settledSeq = saveCheckpointInTx(row, settled, now)
                        return@withTransaction TxActionOutcome.Conflict(settled, settledSeq)
                    }
                    return@withTransaction TxActionOutcome.Conflict(checkpoint, row.seq)
                }
                if (checkpoint.status == DistillSelectionStatus.HANDED_OFF) {
                    return@withTransaction TxActionOutcome.Saved(checkpoint, row.seq, launchAfter = false)
                }
                if (checkpoint.status == DistillSelectionStatus.HANDING_OFF) {
                    return@withTransaction TxActionOutcome.Rejected(DistillSelectionErrorCodes.INVALID_STATE, checkpoint, row.seq)
                }
                if (checkpoint.status == DistillSelectionStatus.STOPPING) {
                    val settled = markInFlightUnconfirmedOnStop(checkpoint, stoppedByUser = true)
                        .copy(updatedAt = now)
                    val settledSeq = saveCheckpointInTx(row, settled, now)
                    return@withTransaction TxActionOutcome.Conflict(settled, settledSeq)
                }

                // Clear any dangling RUNNING step left by the cancelled run before freezing ranges.
                val cleaned = markRunningStepsUnconfirmedOnly(checkpoint)
                val finalized = computeFinalizedCheckpoint(
                    checkpoint = cleaned.copy(
                        targetStyleRevision = request.baseStyleRevision ?: cleaned.targetStyleRevision,
                        autoHandoff = request.autoHandoff,
                    ),
                    fallbackToApprovedIfNoReads = true,
                )
                if (finalized.finalRanges.isEmpty()) {
                    val emptyNext = finalized.copy(
                        status = DistillSelectionStatus.NEEDS_INPUT,
                        phase = DistillSelectionPhase.REVIEWING,
                        errorCode = DistillSelectionErrorCodes.NO_USABLE_TEXT,
                        pauseRequested = false,
                        stopRequested = false,
                        processToken = "",
                        updatedAt = now,
                    ).withAppliedOp(request.operationId)
                    val savedSeq = saveCheckpointInTx(row, emptyNext, now)
                    return@withTransaction TxActionOutcome.Saved(emptyNext, savedSeq, launchAfter = false)
                }

                val nextStatus = if (request.autoHandoff) DistillSelectionStatus.HANDING_OFF else DistillSelectionStatus.READY
                val next = finalized.copy(
                    restoreGeneration = currentGen,
                    status = nextStatus,
                    phase = if (request.autoHandoff) DistillSelectionPhase.FINALIZING else DistillSelectionPhase.DONE,
                    processToken = if (request.autoHandoff) processToken else "",
                    pauseRequested = false,
                    stopRequested = false,
                    unconfirmedStep = null,
                    errorCode = null,
                    errorHttpStatus = null,
                    updatedAt = now,
                ).withAppliedOp(request.operationId)
                val savedSeq = saveCheckpointInTx(row, next, now)
                if (nextStatus == DistillSelectionStatus.HANDING_OFF) {
                    val handoffToken = ActiveHandoff(
                        workId = workId,
                        styleId = next.styleId,
                        restoreGeneration = currentGen,
                        expectedSeq = savedSeq,
                    )
                    shard.activeHandoffs[workId] = handoffToken
                    activeRunIds.add(workId)
                    preparedHandoff = PreparedHandoff(next, handoffToken)
                }
                TxActionOutcome.Saved(next, savedSeq, launchAfter = false)
            }
            finalizeActionLocked(shard, workId, tx)
        }

        // Step 4: Execute downstream handoff outside shard.mutex if HANDING_OFF was claimed.
        val handoff = preparedHandoff
        if (handoff != null) {
            val handedOff = executeHandoff(handoff.checkpoint, handoff.token)
            return@withContext DistillSelectionActionResult.Updated(handedOff)
        }
        step3Result
    }

    // ---- Reuse inspection & partial re-selection ----

    /**
     * Checks whether a completed selection work can be reused on the current style materials.
     * Reports stale reasons ONLY for affected materials so unchanged books can be reused intact.
     */
    suspend fun inspectReuse(workId: String): DistillSelectionReuseReport? = withContext(Dispatchers.IO) {
        database.withTransaction {
            val row = dao.getWork(workId)?.takeIf { it.kind == DistillWorkKind.SELECTION } ?: return@withTransaction null
            val checkpoint = decodeCheckpointInTx(row) ?: return@withTransaction null
            val currentSources = loadActiveMaterialsInTx(checkpoint.styleId).associateBy { it.entity.id }
            val validIds = ArrayList<String>()
            val stale = ArrayList<DistillSelectionStaleSource>()

            for (frozen in checkpoint.sources) {
                val reasons = ArrayList<DistillSelectionStaleReason>()
                val liveRow = dao.getMaterial(frozen.materialId)
                val loaded = currentSources[frozen.materialId]
                val liveSrc = loaded?.source
                when {
                    liveRow == null -> reasons.add(DistillSelectionStaleReason.MISSING)
                    !liveRow.active -> reasons.add(DistillSelectionStaleReason.INACTIVE)
                }
                if (liveRow != null && liveRow.revision != frozen.revision) {
                    reasons.add(DistillSelectionStaleReason.REVISION_CHANGED)
                }
                if (liveSrc != null) {
                    if (materialStore.resolve(liveSrc.textFile) == null) {
                        reasons.add(DistillSelectionStaleReason.TEXT_UNAVAILABLE)
                    }
                    if (liveSrc.allowed != frozen.allowed) {
                        reasons.add(DistillSelectionStaleReason.ALLOWED_CHANGED)
                    }
                    if (loaded.excluded != frozen.initialExcluded) {
                        reasons.add(DistillSelectionStaleReason.EXCLUDED_CHANGED)
                    }
                    if (checkpoint.materialMode == MODE_ASSIGNED && liveSrc.blockIds != frozen.blockIds) {
                        reasons.add(DistillSelectionStaleReason.PURPOSE_CHANGED)
                    }
                }
                if (reasons.isEmpty()) {
                    validIds.add(frozen.materialId)
                } else {
                    stale.add(
                        DistillSelectionStaleSource(
                            materialId = frozen.materialId,
                            title = frozen.title,
                            frozenRevision = frozen.revision,
                            currentRevision = liveRow?.revision,
                            reasons = reasons,
                        ),
                    )
                }
            }

            DistillSelectionReuseReport(
                workId = workId,
                styleId = checkpoint.styleId,
                reusable = validIds.isNotEmpty() && checkpoint.status.isConfirmedReadyForDistill,
                validMaterialIds = validIds,
                staleSources = stale,
            )
        }
    }

    /**
     * Reuses a prior selection work's valid sources (re-applying latest exclusions and purging any
     * excluded descriptions/history) and re-runs selection ONLY for stale or newly added sources.
     */
    suspend fun reuse(request: DistillSelectionReuseRequest): DistillSelectionStartResult = withContext(Dispatchers.IO) {
        if (request.operationId.isBlank()) {
            return@withContext DistillSelectionStartResult.Rejected(DistillErrorCodes.OPERATION_CONFLICT)
        }
        val settings = settingsStore.settingsFlow.value
        val fingerprint = computeReuseFingerprint(request)

        var outcome: DistillSelectionStartResult? = null
        while (outcome == null) {
            currentCoroutineContext().ensureActive()
            ensureReconciled()
            val styleId = resolveStyleIdForReuse(request.operationId, request.sourceWorkId)
            if (styleId == null) {
                val existing = dao.getWork(request.operationId)
                val code = if (existing != null && existing.kind != DistillWorkKind.SELECTION) {
                    DistillErrorCodes.OPERATION_CONFLICT
                } else {
                    DistillSelectionErrorCodes.WORK_NOT_FOUND
                }
                return@withContext DistillSelectionStartResult.Rejected(code)
            }
            val shard = shardForStyle(styleId)
            outcome = shard.mutex.withLock {
                val currentGen = requireRestoreGeneration()
                if (reconciledGeneration != currentGen) return@withLock null
                val now = clock()

                val txResult = database.withTransaction {
                    acceptReuseInTx(
                        request = request,
                        fingerprint = fingerprint,
                        settings = settings,
                        currentGen = currentGen,
                        now = now,
                    )
                }

                when (txResult) {
                    is TxStartOutcome.Rejected -> txResult.rejection
                    is TxStartOutcome.Replayed -> {
                        val state = toPublicState(txResult.checkpoint, txResult.seq, inCurrentProcess = txResult.checkpoint.workId in activeRunIds)
                        publishState(state)
                        DistillSelectionStartResult.Accepted(state, reusedExisting = true)
                    }
                    is TxStartOutcome.Created -> {
                        val state = launchRunLocked(shard, txResult.checkpoint, txResult.seq)
                        DistillSelectionStartResult.Accepted(state, reusedExisting = false)
                    }
                }
            }
        }
        outcome
    }

    // ---- On-demand authorized text reads (no full book in polling DTO) ----

    suspend fun readCandidateText(
        workId: String,
        candidateId: String,
        contextChars: Int = 0,
    ): DistillSelectionTextSlice? = withContext(Dispatchers.IO) {
        val (_, checkpoint) = loadWorkPair(workId) ?: return@withContext null
        val candidate = checkpoint.candidates.firstOrNull { it.id == candidateId } ?: return@withContext null
        val source = checkpoint.sources.firstOrNull { it.materialId == candidate.materialId } ?: return@withContext null

        val extra = contextChars.coerceIn(0, MAX_PREVIEW_CONTEXT_CHARS)
        val range = DistillTextRange(
            start = (candidate.range.start - extra).coerceAtLeast(0),
            end = (candidate.range.end + extra).coerceAtMost(source.charLength),
        )
        // Excluded candidates may still be inspected by the user only against initial allowed bounds;
        // active/pending candidates strictly respect latest exclusions.
        val exclusionsToApply = if (candidate.status == DistillSelectionCandidateStatus.EXCLUDED) {
            checkpoint.exclusions.filter { it.origin == DistillSelectionExclusionOrigin.INITIAL }
        } else {
            checkpoint.exclusions
        }
        val (segments, hasGaps) = DistillSelectionProtocol.readAuthorizedSegments(
            source = source,
            ranges = listOf(range),
            exclusions = exclusionsToApply,
            store = materialStore,
        ) ?: return@withContext null

        DistillSelectionTextSlice(
            workId = workId,
            materialId = source.materialId,
            candidateId = candidateId,
            segments = segments,
            hasGaps = hasGaps,
        )
    }

    suspend fun readAllowedText(
        workId: String,
        materialId: String,
        start: Int,
        end: Int,
    ): DistillSelectionTextSlice? = withContext(Dispatchers.IO) {
        val (_, checkpoint) = loadWorkPair(workId) ?: return@withContext null
        val source = checkpoint.sources.firstOrNull { it.materialId == materialId } ?: return@withContext null
        val clampedStart = minOf(start, end).coerceIn(0, source.charLength)
        val clampedEnd = maxOf(start, end).coerceIn(clampedStart, minOf(source.charLength, clampedStart + MAX_ALLOWED_READ_CHARS))
        if (!hasAuthorizedPurposeForSource(checkpoint, source)) {
            return@withContext DistillSelectionTextSlice(
                workId = workId,
                materialId = materialId,
                candidateId = null,
                segments = emptyList(),
                hasGaps = clampedEnd > clampedStart,
            )
        }
        val (segments, hasGaps) = DistillSelectionProtocol.readAuthorizedSegments(
            source = source,
            ranges = listOf(DistillTextRange(clampedStart, clampedEnd)),
            exclusions = checkpoint.exclusions,
            store = materialStore,
        ) ?: return@withContext null

        DistillSelectionTextSlice(
            workId = workId,
            materialId = materialId,
            candidateId = null,
            segments = segments,
            hasGaps = hasGaps,
        )
    }

    // ---- Startup / Restore Reconciliation (never auto-resends or auto-starts downstream) ----

    suspend fun reconcileOrphanedWorks(): List<DistillSelectionState> = withContext(Dispatchers.IO) {
        reconcileMutex.withLock {
            val currentGen = requireRestoreGeneration()
            val now = clock()
            val staleJobsToCancel = ArrayList<Job>()
            val updated = withAllShardsLocked {
                val generationRotated = reconciledGeneration != null && reconciledGeneration != currentGen
                val heldRuns = HashSet<String>()
                val heldHandoffs = HashSet<String>()
                for (shard in shards) {
                    val staleRunKeys = shard.activeRuns.entries
                        .filter { it.value.restoreGeneration != currentGen }
                        .map { it.key }
                    for (key in staleRunKeys) {
                        shard.activeRuns.remove(key)?.let { stale ->
                            stale.coroutineJob?.let { staleJobsToCancel.add(it) }
                        }
                        if (key !in shard.activeHandoffs) activeRunIds.remove(key)
                    }
                    val staleHandoffKeys = shard.activeHandoffs.entries
                        .filter { it.value.restoreGeneration != currentGen }
                        .map { it.key }
                    for (key in staleHandoffKeys) {
                        shard.activeHandoffs.remove(key)
                        if (key !in shard.activeRuns) activeRunIds.remove(key)
                    }
                    heldRuns.addAll(shard.activeRuns.keys)
                    heldHandoffs.addAll(shard.activeHandoffs.keys)
                }
                if (generationRotated || reconciledGeneration != currentGen) {
                    // Evict all in-memory state from prior generations before re-reading DB.
                    liveStates.value = emptyMap()
                }
                val reconciled = database.withTransaction {
                    val rows = dao.listAllWorkByKind(DistillWorkKind.SELECTION)
                    val results = ArrayList<DistillSelectionState>()
                    for (row in rows) {
                        val checkpoint = decodeCheckpointInTx(row) ?: continue
                        val expectedRowStatus = checkpoint.status.name.lowercase(Locale.ROOT)
                        val sqlMismatch = row.status != expectedRowStatus
                        val ownedHere = checkpoint.status.isActive &&
                            (row.id in heldRuns || (checkpoint.status == DistillSelectionStatus.HANDING_OFF && row.id in heldHandoffs)) &&
                            row.processToken == processToken &&
                            checkpoint.processToken == processToken &&
                            row.restoreGeneration == currentGen &&
                            checkpoint.restoreGeneration == currentGen &&
                            !sqlMismatch
                        if (ownedHere) continue

                        val hasRunningStep = checkpoint.searchBatches.any {
                            it.status == DistillSelectionBatchStatus.RUNNING ||
                                it.clarifyStatus == DistillSelectionBatchStatus.RUNNING
                        } || checkpoint.distillTurns.any { it.status == DistillSelectionBatchStatus.RUNNING }

                        val needsReconcile = checkpoint.status.isActive ||
                            hasRunningStep ||
                            row.processToken.isNotEmpty() ||
                            checkpoint.processToken.isNotEmpty() ||
                            sqlMismatch ||
                            (checkpoint.status == DistillSelectionStatus.READY && checkpoint.downstreamOperationId.isNotBlank())
                        if (!needsReconcile) continue

                        val next = reconcileSingleCheckpointInTx(row, checkpoint, currentGen, now)
                        if (next != null) {
                            val savedSeq = saveCheckpointInTx(row, next, now)
                            results.add(toPublicState(next, savedSeq, inCurrentProcess = false))
                        }
                    }
                    results
                }
                reconciledGeneration = currentGen
                if (readRestoreGenerationOrNull() == currentGen) {
                    for (state in reconciled) {
                        publishState(state)
                    }
                }
                reconciled
            }
            for (job in staleJobsToCancel) {
                job.cancel(CancellationException("distill_selection_restore_generation_changed"))
            }
            updated
        }
    }

    private suspend fun reconcileSingleCheckpointInTx(
        row: DistillWorkEntity,
        checkpoint: DistillSelectionCheckpoint,
        currentGen: String,
        now: Long,
    ): DistillSelectionCheckpoint? {
        val expectedRowStatus = checkpoint.status.name.lowercase(Locale.ROOT)
        val sqlMismatch = row.status != expectedRowStatus
        val hasRunningStep = checkpoint.searchBatches.any {
            it.status == DistillSelectionBatchStatus.RUNNING ||
                it.clarifyStatus == DistillSelectionBatchStatus.RUNNING
        } || checkpoint.distillTurns.any { it.status == DistillSelectionBatchStatus.RUNNING }

        // Reconcile HANDING_OFF / READY using actual persisted downstream receipts (single & separate,
        // non-soft-deleted styles, matching restoreGeneration). Never pretend model receipt was lost
        // and never auto-start a downstream job on startup or restore.
        if ((checkpoint.status == DistillSelectionStatus.HANDING_OFF || checkpoint.status == DistillSelectionStatus.READY) &&
            !hasRunningStep
        ) {
            val receiptGen = row.restoreGeneration.takeIf { it == checkpoint.restoreGeneration }
            val receipts = if (receiptGen != null && checkpoint.downstreamOperationId.isNotBlank()) {
                inspectSelectionDownstreamReceiptsInTx(dao, checkpoint, receiptGen)
            } else {
                null
            }
            if (receipts?.allHandedOff == true) {
                return checkpoint.copy(
                    restoreGeneration = currentGen,
                    processToken = "",
                    status = DistillSelectionStatus.HANDED_OFF,
                    phase = DistillSelectionPhase.DONE,
                    pauseRequested = false,
                    stopRequested = false,
                    unconfirmedStep = null,
                    downstreamJobs = receipts.items,
                    errorCode = null,
                    errorHttpStatus = null,
                    updatedAt = now,
                )
            }
            if (checkpoint.status == DistillSelectionStatus.HANDING_OFF) {
                val nextItems = receipts?.items.orEmpty()
                val nextError = when {
                    receipts?.hasGenerationMismatch == true -> DistillErrorCodes.RESTORE_GENERATION_CHANGED
                    nextItems.any { it.errorCode != null } -> DistillSelectionErrorCodes.HANDOFF_FAILED
                    else -> null
                }
                return checkpoint.copy(
                    restoreGeneration = currentGen,
                    processToken = "",
                    status = DistillSelectionStatus.READY,
                    phase = DistillSelectionPhase.DONE,
                    pauseRequested = false,
                    stopRequested = false,
                    unconfirmedStep = null,
                    downstreamJobs = nextItems,
                    errorCode = nextError,
                    errorHttpStatus = null,
                    updatedAt = now,
                )
            }
            return if (row.processToken.isNotEmpty() || checkpoint.processToken.isNotEmpty() || sqlMismatch) {
                checkpoint.copy(processToken = "", updatedAt = now)
            } else {
                null
            }
        }

        if (!checkpoint.status.isActive && !hasRunningStep) {
            return if (row.processToken.isNotEmpty() || checkpoint.processToken.isNotEmpty() || sqlMismatch) {
                checkpoint.copy(processToken = "", updatedAt = now)
            } else {
                null
            }
        }

        // Convert any in-flight search batch (or clarify) or distill turn into UNCONFIRMED so we never auto-resend.
        var unconfirmedStep: DistillSelectionUnconfirmedStep? = checkpoint.unconfirmedStep
        val fixedBatches = checkpoint.searchBatches.map { batch ->
            if (batch.status == DistillSelectionBatchStatus.RUNNING ||
                batch.clarifyStatus == DistillSelectionBatchStatus.RUNNING
            ) {
                val srcTitle = checkpoint.sources.firstOrNull { it.materialId == batch.materialId }?.title
                val isClarify = batch.mainSearchDone
                if (unconfirmedStep == null) {
                    unconfirmedStep = DistillSelectionUnconfirmedStep(
                        kind = if (isClarify) {
                            DistillSelectionUnconfirmedKind.SEARCH_CLARIFY
                        } else {
                            DistillSelectionUnconfirmedKind.SEARCH_BATCH
                        },
                        stepId = batch.id,
                        materialId = batch.materialId,
                        materialTitle = srcTitle,
                        blockId = batch.blockId,
                        label = batch.query,
                        errorCode = DistillErrorCodes.PROCESS_INTERRUPTED,
                    )
                }
                batch.copy(
                    status = DistillSelectionBatchStatus.UNCONFIRMED,
                    clarifyStatus = if (isClarify) DistillSelectionBatchStatus.UNCONFIRMED else batch.clarifyStatus,
                    errorCode = DistillErrorCodes.PROCESS_INTERRUPTED,
                )
            } else {
                batch
            }
        }
        val fixedTurns = checkpoint.distillTurns.map { turn ->
            if (turn.status == DistillSelectionBatchStatus.RUNNING) {
                if (unconfirmedStep == null) {
                    unconfirmedStep = DistillSelectionUnconfirmedStep(
                        kind = DistillSelectionUnconfirmedKind.DISTILL_TURN,
                        stepId = "turn-${turn.turnIndex}",
                        label = "第 ${turn.turnIndex} 轮取阅",
                        errorCode = DistillErrorCodes.PROCESS_INTERRUPTED,
                    )
                }
                turn.copy(status = DistillSelectionBatchStatus.UNCONFIRMED, errorCode = DistillErrorCodes.PROCESS_INTERRUPTED)
            } else {
                turn
            }
        }

        val nextStatus = when {
            !checkpoint.status.isActive -> checkpoint.status
            checkpoint.stopRequested -> DistillSelectionStatus.STOPPED
            unconfirmedStep != null -> DistillSelectionStatus.NEEDS_VERIFICATION
            else -> DistillSelectionStatus.PAUSED
        }
        return checkpoint.copy(
            restoreGeneration = currentGen,
            processToken = "",
            status = nextStatus,
            pauseRequested = false,
            searchBatches = fixedBatches,
            distillTurns = fixedTurns,
            unconfirmedStep = unconfirmedStep,
            errorCode = if (nextStatus == DistillSelectionStatus.NEEDS_VERIFICATION) DistillErrorCodes.PROCESS_INTERRUPTED else checkpoint.errorCode,
            updatedAt = now,
        )
    }

    // ---- Background execution loop ----

    private fun launchRunLocked(
        shard: StyleShard,
        checkpoint: DistillSelectionCheckpoint,
        seq: Long,
    ): DistillSelectionState {
        val run = ActiveRun(
            workId = checkpoint.workId,
            styleId = checkpoint.styleId,
            restoreGeneration = checkpoint.restoreGeneration,
            expectedSeq = AtomicLong(seq),
            latestCheckpoint = checkpoint,
        )
        shard.activeRuns[checkpoint.workId] = run
        activeRunIds.add(checkpoint.workId)

        val state = toPublicState(checkpoint, seq, inCurrentProcess = true)
        publishState(state)

        run.coroutineJob = appScope.launch(Dispatchers.IO) {
            executeRun(run, checkpoint)
        }
        return state
    }

    private suspend fun executeRun(run: ActiveRun, initial: DistillSelectionCheckpoint) {
        foregroundKeepAlive(run.workId, true)
        var checkpoint = initial
        run.latestCheckpoint = initial
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                if (!isCurrentGeneration(run) || run.proceedRequested.get()) return
                if (run.stopRequested.get()) {
                    persistStoppedFromDb(run)
                    return
                }
                if (run.pauseRequested.get()) {
                    checkpoint = persistTransition(run, checkpoint.copy(status = DistillSelectionStatus.PAUSED, pauseRequested = false, processToken = ""))
                    return
                }

                // 1. Search batches (initial or follow-up)
                val unconfirmedBatch = checkpoint.searchBatches.firstOrNull {
                    it.status == DistillSelectionBatchStatus.UNCONFIRMED ||
                        it.clarifyStatus == DistillSelectionBatchStatus.UNCONFIRMED
                }
                if (unconfirmedBatch != null) {
                    val srcTitle = checkpoint.sources.firstOrNull { it.materialId == unconfirmedBatch.materialId }?.title
                    val unconfirmedKind = if (unconfirmedBatch.mainSearchDone) {
                        DistillSelectionUnconfirmedKind.SEARCH_CLARIFY
                    } else {
                        DistillSelectionUnconfirmedKind.SEARCH_BATCH
                    }
                    checkpoint = persistTransition(
                        run,
                        checkpoint.copy(
                            status = DistillSelectionStatus.NEEDS_VERIFICATION,
                            processToken = "",
                            unconfirmedStep = DistillSelectionUnconfirmedStep(
                                kind = unconfirmedKind,
                                stepId = unconfirmedBatch.id,
                                materialId = unconfirmedBatch.materialId,
                                materialTitle = srcTitle,
                                blockId = unconfirmedBatch.blockId,
                                label = unconfirmedBatch.query,
                                errorCode = unconfirmedBatch.errorCode ?: DistillErrorCodes.UNCONFIRMED_RESULT,
                            ),
                            errorCode = unconfirmedBatch.errorCode ?: DistillErrorCodes.UNCONFIRMED_RESULT,
                        ),
                    )
                    return
                }

                val pendingBatch = checkpoint.searchBatches.firstOrNull {
                    it.status == DistillSelectionBatchStatus.PENDING ||
                        (it.mainSearchDone && it.clarifyStatus == DistillSelectionBatchStatus.PENDING)
                }
                if (pendingBatch != null) {
                    val stepResult = executeSearchBatch(run, checkpoint, pendingBatch)
                    checkpoint = stepResult.checkpoint
                    if (!stepResult.shouldContinue) return
                    continue
                }

                // 2. Review gate after all currently planned search batches complete
                if (checkpoint.candidates.any { it.status == DistillSelectionCandidateStatus.PENDING_REVIEW }) {
                    checkpoint = persistTransition(
                        run,
                        checkpoint.copy(
                            status = DistillSelectionStatus.AWAITING_REVIEW,
                            phase = DistillSelectionPhase.REVIEWING,
                            processToken = "",
                            pauseRequested = false,
                        ),
                    )
                    return
                }

                // Ensure explicit user focus ranges are materialized as APPROVED focus candidates.
                checkpoint = ensureFocusCandidatesMaterialized(checkpoint)

                // If no approved candidates or focus ranges exist at all -> stay on NEEDS_INPUT, never full text.
                val hasUsable = checkpoint.candidates.any { it.status == DistillSelectionCandidateStatus.APPROVED }
                if (!hasUsable) {
                    checkpoint = persistTransition(
                        run,
                        checkpoint.copy(
                            status = DistillSelectionStatus.NEEDS_INPUT,
                            phase = DistillSelectionPhase.REVIEWING,
                            errorCode = DistillSelectionErrorCodes.NO_USABLE_TEXT,
                            processToken = "",
                        ),
                    )
                    return
                }

                // 3. Autonomous reading phase (distill model)
                if (checkpoint.phase != DistillSelectionPhase.FINALIZING && checkpoint.phase != DistillSelectionPhase.DONE) {
                    if (checkpoint.phase != DistillSelectionPhase.READING) {
                        checkpoint = persistTransition(run, checkpoint.copy(phase = DistillSelectionPhase.READING))
                    }
                    val unconfirmedTurn = checkpoint.distillTurns.firstOrNull { it.status == DistillSelectionBatchStatus.UNCONFIRMED }
                    if (unconfirmedTurn != null) {
                        checkpoint = persistTransition(
                            run,
                            checkpoint.copy(
                                status = DistillSelectionStatus.NEEDS_VERIFICATION,
                                processToken = "",
                                unconfirmedStep = DistillSelectionUnconfirmedStep(
                                    kind = DistillSelectionUnconfirmedKind.DISTILL_TURN,
                                    stepId = "turn-${unconfirmedTurn.turnIndex}",
                                    label = "第 ${unconfirmedTurn.turnIndex} 轮取阅",
                                    errorCode = unconfirmedTurn.errorCode ?: DistillErrorCodes.UNCONFIRMED_RESULT,
                                ),
                                errorCode = unconfirmedTurn.errorCode ?: DistillErrorCodes.UNCONFIRMED_RESULT,
                            ),
                        )
                        return
                    }

                    val completedTurns = checkpoint.distillTurns.count { it.status == DistillSelectionBatchStatus.DONE }
                    if (completedTurns < MAX_READ_TURNS) {
                        val turnResult = executeDistillReadTurn(run, checkpoint)
                        checkpoint = turnResult.checkpoint
                        if (!turnResult.shouldContinue) return
                        continue
                    } else {
                        checkpoint = checkpoint.copy(phase = DistillSelectionPhase.FINALIZING)
                    }
                }

                // 4. Finalize frozen ranges & auto handoff (re-check stop/pause/proceed before freezing).
                if (!isCurrentGeneration(run) || run.proceedRequested.get()) return
                if (run.stopRequested.get()) {
                    persistStoppedFromDb(run)
                    return
                }
                if (run.pauseRequested.get()) {
                    persistTransition(run, checkpoint.copy(status = DistillSelectionStatus.PAUSED, pauseRequested = false, processToken = ""))
                    return
                }

                val finalized = computeFinalizedCheckpoint(checkpoint, fallbackToApprovedIfNoReads = false)
                if (finalized.finalRanges.isEmpty()) {
                    checkpoint = persistTransition(
                        run,
                        finalized.copy(
                            status = DistillSelectionStatus.NEEDS_INPUT,
                            phase = DistillSelectionPhase.REVIEWING,
                            errorCode = DistillSelectionErrorCodes.NO_USABLE_TEXT,
                            processToken = "",
                        ),
                    )
                    return
                }

                if (!finalized.autoHandoff) {
                    persistTransition(
                        run,
                        finalized.copy(
                            status = DistillSelectionStatus.READY,
                            phase = DistillSelectionPhase.DONE,
                            processToken = "",
                        ),
                    )
                    return
                }

                val handoff = persistTransitionForHandoff(run, finalized) ?: return
                executeHandoff(handoff.checkpoint, handoff.token)
                return
            }
        } catch (_: RunAbortedException) {
            withContext(NonCancellable) {
                if (run.stopRequested.get() &&
                    !run.proceedRequested.get() &&
                    !run.cancelPersisted.get() &&
                    isCurrentGeneration(run)
                ) {
                    persistStoppedFromDb(run)
                }
            }
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                if (!run.proceedRequested.get() && !run.cancelPersisted.get() && isCurrentGeneration(run)) {
                    if (run.stopRequested.get()) {
                        persistStoppedFromDb(run)
                    } else {
                        val latest = run.latestCheckpoint ?: checkpoint
                        val stopped = markInFlightUnconfirmedOnStop(
                            checkpoint = latest,
                            stoppedByUser = false,
                        )
                        runCatching { persistTransition(run, stopped) }
                        run.cancelPersisted.set(true)
                    }
                }
            }
            throw cancel
        } catch (error: Throwable) {
            Log.w(TAG, "Selection run failed (${error.javaClass.simpleName})")
            withContext(NonCancellable) {
                if (!run.proceedRequested.get() && !run.stopRequested.get() && isCurrentGeneration(run)) {
                    val latest = run.latestCheckpoint ?: checkpoint
                    runCatching {
                        persistTransition(
                            run,
                            latest.copy(
                                status = DistillSelectionStatus.FAILED,
                                processToken = "",
                                errorCode = DistillErrorCodes.UNKNOWN_ERROR,
                            ),
                        )
                    }
                }
            }
        } finally {
            foregroundKeepAlive(run.workId, false)
            withContext(NonCancellable) {
                var removedRun = false
                var stillInHandoff = false
                val shard = shardForStyle(run.styleId)
                shard.mutex.withLock {
                    if (shard.activeRuns[run.workId] === run) {
                        shard.activeRuns.remove(run.workId)
                        removedRun = true
                        stillInHandoff = run.workId in shard.activeHandoffs
                        if (!stillInHandoff) {
                            activeRunIds.remove(run.workId)
                        }
                    }
                }
                if (removedRun && !stillInHandoff) {
                    liveStates.update { current ->
                        val existing = current[run.workId] ?: return@update current
                        if (!existing.inCurrentProcess) current else current + (run.workId to existing.copy(inCurrentProcess = false))
                    }
                }
            }
        }
    }

    private data class StepOutcome(
        val checkpoint: DistillSelectionCheckpoint,
        val shouldContinue: Boolean,
    )

    private suspend fun executeSearchBatch(
        run: ActiveRun,
        initial: DistillSelectionCheckpoint,
        batch: DistillSelectionSearchBatch,
    ): StepOutcome {
        var checkpoint = initial
        val source = checkpoint.sources.firstOrNull { it.materialId == batch.materialId }
            ?: return StepOutcome(
                persistTransition(
                    run,
                    checkpoint.copy(
                        status = DistillSelectionStatus.FAILED,
                        processToken = "",
                        errorCode = DistillErrorCodes.SOURCE_UNAVAILABLE,
                    ),
                ),
                shouldContinue = false,
            )

        val settings = settingsStore.settingsFlow.value
        val resolution = DistillGeneration.resolveTarget(settings, requestSelection = checkpoint.selectorModel)
        if (resolution is DistillModelResolution.Unavailable) {
            val failedBatch = batch.copy(
                status = DistillSelectionBatchStatus.FAILED,
                clarifyStatus = if (batch.mainSearchDone) DistillSelectionBatchStatus.FAILED else batch.clarifyStatus,
                errorCode = resolution.errorCode,
            )
            return StepOutcome(
                persistTransition(
                    run,
                    checkpoint.replaceSearchBatch(failedBatch).copy(
                        status = DistillSelectionStatus.FAILED,
                        processToken = "",
                        errorCode = resolution.errorCode,
                    ),
                ),
                shouldContinue = false,
            )
        }
        val target = (resolution as DistillModelResolution.Ready).target

        // Independent clarify checkpoint: once the main search succeeded, never resend the whole batch.
        if (batch.mainSearchDone) {
            return executeSearchClarify(
                run = run,
                initial = checkpoint,
                source = source,
                target = target,
                batch = batch,
            )
        }

        val blockTitle = batch.blockId?.let { bid ->
            checkpoint.frozenJobParams.expectedBlocks.firstOrNull { it.blockId == bid }?.title
        }

        // Re-authorize segments against latest exclusions right before reading & sending.
        val built = DistillSelectionProtocol.buildSelectorSearchPrompt(
            source = source,
            batch = batch,
            blockTitle = blockTitle,
            exclusions = checkpoint.exclusions,
            store = materialStore,
        ) ?: run {
            val failedBatch = batch.copy(status = DistillSelectionBatchStatus.FAILED, errorCode = DistillErrorCodes.SOURCE_UNAVAILABLE)
            return StepOutcome(
                persistTransition(
                    run,
                    checkpoint.replaceSearchBatch(failedBatch).copy(
                        status = DistillSelectionStatus.FAILED,
                        processToken = "",
                        errorCode = DistillErrorCodes.SOURCE_UNAVAILABLE,
                    ),
                ),
                shouldContinue = false,
            )
        }

        val (assembled, numberedSegments) = built
        if (numberedSegments.isEmpty()) {
            val doneBatch = batch.copy(
                status = DistillSelectionBatchStatus.DONE,
                mainSearchDone = true,
                clarifyStatus = null,
                pendingClarifyItems = emptyList(),
                hitCount = 0,
                newHitCount = 0,
            )
            return StepOutcome(persistTransition(run, checkpoint.replaceSearchBatch(doneBatch)), shouldContinue = true)
        }

        // Mark RUNNING in DB BEFORE sending so kill/crash/disconnect never auto-resends.
        val runningBatch = batch.copy(
            segments = numberedSegments,
            status = DistillSelectionBatchStatus.RUNNING,
            mainSearchDone = false,
            clarifyStatus = null,
            pendingClarifyItems = emptyList(),
            errorCode = null,
            errorHttpStatus = null,
        )
        checkpoint = persistTransition(run, checkpoint.replaceSearchBatch(runningBatch))

        val capture = DistillAttemptCapture()
        val call = try {
            runSingleModelCall(target, assembled, capture)
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                if (isCurrentGeneration(run)) {
                    val stopped = markInFlightUnconfirmedOnStop(
                        checkpoint = checkpoint.replaceSearchBatch(
                            runningBatch.copy(usage = runningBatch.usage + capture.usage),
                        ).copy(
                            selectorUsage = checkpoint.selectorUsage + capture.usage,
                        ),
                        stoppedByUser = run.stopRequested.get(),
                        canRetryNonStream = target.transport == DistillTransportMode.API_STREAM,
                    )
                    persistTransition(run, stopped)
                    run.cancelPersisted.set(true)
                }
            }
            throw cancel
        }
        val outcome = call.outcome
        val answerLost = call.answerLost
        val batchUsage = runningBatch.usage + outcome.usage
        checkpoint = checkpoint.copy(selectorUsage = checkpoint.selectorUsage + outcome.usage)

        val complete = outcome.status == DistillJobStatus.COMPLETED &&
            outcome.outputConfirmed &&
            !outcome.receipt.isVerifiedIncomplete &&
            outcome.visibleText.isNotBlank()

        if (!complete) {
            if (answerLost || outcome.status == DistillJobStatus.NEEDS_VERIFICATION) {
                val code = outcome.errorCode ?: DistillErrorCodes.UNCONFIRMED_RESULT
                val canRetryNonStream = outcome.canRetryNonStream ||
                    target.transport == DistillTransportMode.API_STREAM
                val unconfirmed = runningBatch.copy(
                    status = DistillSelectionBatchStatus.UNCONFIRMED,
                    usage = batchUsage,
                    errorCode = code,
                    errorHttpStatus = outcome.errorHttpStatus,
                )
                return StepOutcome(
                    persistTransition(
                        run,
                        checkpoint.replaceSearchBatch(unconfirmed).copy(
                            status = DistillSelectionStatus.NEEDS_VERIFICATION,
                            processToken = "",
                            unconfirmedStep = DistillSelectionUnconfirmedStep(
                                kind = DistillSelectionUnconfirmedKind.SEARCH_BATCH,
                                stepId = unconfirmed.id,
                                materialId = source.materialId,
                                materialTitle = source.title,
                                blockId = unconfirmed.blockId,
                                label = unconfirmed.query,
                                errorCode = code,
                            ),
                            errorCode = code,
                            errorHttpStatus = outcome.errorHttpStatus,
                            canRetryNonStream = canRetryNonStream,
                        ),
                    ),
                    shouldContinue = false,
                )
            }

            val code = when {
                outcome.receipt.status == DistillReceiptStatus.ZERO -> DistillErrorCodes.INPUT_ZERO
                outcome.receipt.status == DistillReceiptStatus.PARTIAL -> DistillErrorCodes.INPUT_PARTIAL
                else -> outcome.errorCode ?: DistillErrorCodes.OUTPUT_INCOMPLETE
            }

            // Only explicit context-length / verified-partial-input errors may shrink the batch (never timeouts or disconnects).
            if (code in TOO_LARGE_CODES) {
                val halves = DistillSelectionProtocol.splitSearchBatch(runningBatch.copy(usage = batchUsage))
                if (halves != null) {
                    checkpoint = persistTransition(run, checkpoint.replaceSearchBatchWithList(runningBatch.id, halves))
                    return StepOutcome(checkpoint, shouldContinue = true)
                }
            }

            val failedBatch = runningBatch.copy(
                status = DistillSelectionBatchStatus.FAILED,
                usage = batchUsage,
                errorCode = code,
                errorHttpStatus = outcome.errorHttpStatus,
            )
            return StepOutcome(
                persistTransition(
                    run,
                    checkpoint.replaceSearchBatch(failedBatch).copy(
                        status = DistillSelectionStatus.FAILED,
                        processToken = "",
                        errorCode = code,
                        errorHttpStatus = outcome.errorHttpStatus,
                        canRetryNonStream = outcome.canRetryNonStream,
                    ),
                ),
                shouldContinue = false,
            )
        }

        val validSegIds = numberedSegments.mapTo(HashSet()) { it.segId }
        val parsed = DistillSelectionProtocol.parseSelectorResponse(outcome.visibleText, validSegIds)
        if (parsed is SelectorParseResult.Invalid) {
            val failedBatch = runningBatch.copy(
                status = DistillSelectionBatchStatus.FAILED,
                usage = batchUsage,
                errorCode = DistillSelectionErrorCodes.INVALID_SELECTOR_RESPONSE,
            )
            return StepOutcome(
                persistTransition(
                    run,
                    checkpoint.replaceSearchBatch(failedBatch).copy(
                        status = DistillSelectionStatus.FAILED,
                        processToken = "",
                        errorCode = DistillSelectionErrorCodes.INVALID_SELECTOR_RESPONSE,
                        canRetryNonStream = outcome.canRetryNonStream,
                    ),
                ),
                shouldContinue = false,
            )
        }

        val result = parsed as SelectorParseResult.Parsed
        val roundOrigin = checkpoint.searchRounds
            .firstOrNull { it.roundIndex == batch.roundIndex }
            ?.origin ?: DistillSelectionCandidateOrigin.SEARCH

        val totalHits = result.validHits.size
        var totalNewHits = 0
        if (result.validHits.isNotEmpty()) {
            val (ingested, addedCount) = ingestSearchHits(
                checkpoint = checkpoint,
                source = source,
                blockId = batch.blockId,
                roundIndex = batch.roundIndex,
                origin = roundOrigin,
                hits = result.validHits,
                segments = numberedSegments,
            )
            checkpoint = ingested
            totalNewHits += addedCount
        }

        val unclarifiedOob = result.outOfBoundsHits.filter { it.key !in runningBatch.clarifiedInvalidIds }
        if (unclarifiedOob.isEmpty()) {
            val doneBatch = runningBatch.copy(
                status = DistillSelectionBatchStatus.DONE,
                mainSearchDone = true,
                clarifyStatus = null,
                pendingClarifyItems = emptyList(),
                hitCount = totalHits,
                newHitCount = totalNewHits,
                usage = batchUsage,
                errorCode = null,
                errorHttpStatus = null,
            )
            checkpoint = persistTransition(run, checkpoint.replaceSearchBatch(doneBatch))
            return StepOutcome(checkpoint, shouldContinue = true)
        }

        // Persist valid hits and independent clarify checkpoint BEFORE starting clarifyPrompt.
        val pendingClarify = unclarifiedOob.map {
            DistillSelectionPendingClarifyItem(
                rawFirst = it.rawFirst,
                rawLast = it.rawLast,
                description = it.description,
                reason = it.reason,
            )
        }
        val mainDoneBatch = runningBatch.copy(
            status = DistillSelectionBatchStatus.PENDING,
            mainSearchDone = true,
            clarifyStatus = DistillSelectionBatchStatus.PENDING,
            pendingClarifyItems = pendingClarify,
            hitCount = totalHits,
            newHitCount = totalNewHits,
            usage = batchUsage,
            errorCode = null,
            errorHttpStatus = null,
        )
        checkpoint = persistTransition(run, checkpoint.replaceSearchBatch(mainDoneBatch))

        if (run.stopRequested.get() || run.pauseRequested.get()) {
            return StepOutcome(checkpoint, shouldContinue = true)
        }

        return executeSearchClarify(
            run = run,
            initial = checkpoint,
            source = source,
            target = target,
            batch = mainDoneBatch,
        )
    }

    private suspend fun executeSearchClarify(
        run: ActiveRun,
        initial: DistillSelectionCheckpoint,
        source: DistillSelectionFrozenSource,
        target: DistillResolvedTarget,
        batch: DistillSelectionSearchBatch,
    ): StepOutcome {
        var checkpoint = initial
        val numberedSegments = batch.segments
        val remainingItems = batch.pendingClarifyItems.filter { it.key !in batch.clarifiedInvalidIds }
        if (numberedSegments.isEmpty() || remainingItems.isEmpty()) {
            val doneBatch = batch.copy(
                status = DistillSelectionBatchStatus.DONE,
                mainSearchDone = true,
                clarifyStatus = DistillSelectionBatchStatus.DONE,
                pendingClarifyItems = emptyList(),
                errorCode = null,
                errorHttpStatus = null,
            )
            checkpoint = persistTransition(run, checkpoint.replaceSearchBatch(doneBatch))
            return StepOutcome(checkpoint, shouldContinue = true)
        }

        val validSegIds = numberedSegments.mapTo(HashSet()) { it.segId }
        val minSegId = numberedSegments.minOf { it.segId }
        val maxSegId = numberedSegments.maxOf { it.segId }
        val oobHits = remainingItems.map {
            SelectorOutOfBoundsHit(
                rawFirst = it.rawFirst,
                rawLast = it.rawLast,
                description = it.description,
                reason = it.reason,
            )
        }
        val clarifyPrompt = DistillSelectionProtocol.buildSelectorClarifyPrompt(
            sourceTitle = source.title,
            query = batch.query,
            minSegId = minSegId,
            maxSegId = maxSegId,
            outOfBounds = oobHits,
        )

        // Mark clarify RUNNING in DB BEFORE sending so kill/crash/stop/disconnect never resends silently.
        val runningClarifyBatch = batch.copy(
            status = DistillSelectionBatchStatus.RUNNING,
            mainSearchDone = true,
            clarifyStatus = DistillSelectionBatchStatus.RUNNING,
            pendingClarifyItems = remainingItems,
            errorCode = null,
            errorHttpStatus = null,
        )
        checkpoint = persistTransition(run, checkpoint.replaceSearchBatch(runningClarifyBatch))

        val capture = DistillAttemptCapture()
        val call = try {
            runSingleModelCall(target, clarifyPrompt, capture)
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                if (isCurrentGeneration(run)) {
                    val stopped = markInFlightUnconfirmedOnStop(
                        checkpoint = checkpoint.replaceSearchBatch(
                            runningClarifyBatch.copy(usage = runningClarifyBatch.usage + capture.usage),
                        ).copy(
                            selectorUsage = checkpoint.selectorUsage + capture.usage,
                        ),
                        stoppedByUser = run.stopRequested.get(),
                        canRetryNonStream = target.transport == DistillTransportMode.API_STREAM,
                    )
                    persistTransition(run, stopped)
                    run.cancelPersisted.set(true)
                }
            }
            throw cancel
        }
        val clarifyOutcome = call.outcome
        val clarifyLost = call.answerLost
        val finalUsage = runningClarifyBatch.usage + clarifyOutcome.usage
        checkpoint = checkpoint.copy(selectorUsage = checkpoint.selectorUsage + clarifyOutcome.usage)

        val clarifyComplete = clarifyOutcome.status == DistillJobStatus.COMPLETED &&
            clarifyOutcome.outputConfirmed &&
            !clarifyOutcome.receipt.isVerifiedIncomplete &&
            clarifyOutcome.visibleText.isNotBlank()

        if (!clarifyComplete) {
            if (clarifyLost || clarifyOutcome.status == DistillJobStatus.NEEDS_VERIFICATION) {
                val code = clarifyOutcome.errorCode ?: DistillErrorCodes.UNCONFIRMED_RESULT
                val canRetryNonStream = clarifyOutcome.canRetryNonStream ||
                    target.transport == DistillTransportMode.API_STREAM
                val unconfirmed = runningClarifyBatch.copy(
                    status = DistillSelectionBatchStatus.UNCONFIRMED,
                    mainSearchDone = true,
                    clarifyStatus = DistillSelectionBatchStatus.UNCONFIRMED,
                    pendingClarifyItems = remainingItems,
                    usage = finalUsage,
                    errorCode = code,
                    errorHttpStatus = clarifyOutcome.errorHttpStatus,
                )
                return StepOutcome(
                    persistTransition(
                        run,
                        checkpoint.replaceSearchBatch(unconfirmed).copy(
                            status = DistillSelectionStatus.NEEDS_VERIFICATION,
                            processToken = "",
                            unconfirmedStep = DistillSelectionUnconfirmedStep(
                                kind = DistillSelectionUnconfirmedKind.SEARCH_CLARIFY,
                                stepId = unconfirmed.id,
                                materialId = source.materialId,
                                materialTitle = source.title,
                                blockId = unconfirmed.blockId,
                                label = unconfirmed.query,
                                errorCode = code,
                            ),
                            errorCode = code,
                            errorHttpStatus = clarifyOutcome.errorHttpStatus,
                            canRetryNonStream = canRetryNonStream,
                        ),
                    ),
                    shouldContinue = false,
                )
            }

            val code = when {
                clarifyOutcome.receipt.status == DistillReceiptStatus.ZERO -> DistillErrorCodes.INPUT_ZERO
                clarifyOutcome.receipt.status == DistillReceiptStatus.PARTIAL -> DistillErrorCodes.INPUT_PARTIAL
                else -> clarifyOutcome.errorCode ?: DistillErrorCodes.OUTPUT_INCOMPLETE
            }
            val failedClarify = runningClarifyBatch.copy(
                status = DistillSelectionBatchStatus.FAILED,
                mainSearchDone = true,
                clarifyStatus = DistillSelectionBatchStatus.FAILED,
                pendingClarifyItems = remainingItems,
                usage = finalUsage,
                errorCode = code,
                errorHttpStatus = clarifyOutcome.errorHttpStatus,
            )
            return StepOutcome(
                persistTransition(
                    run,
                    checkpoint.replaceSearchBatch(failedClarify).copy(
                        status = DistillSelectionStatus.FAILED,
                        processToken = "",
                        errorCode = code,
                        errorHttpStatus = clarifyOutcome.errorHttpStatus,
                        canRetryNonStream = clarifyOutcome.canRetryNonStream,
                    ),
                ),
                shouldContinue = false,
            )
        }

        val clarifyParsed = DistillSelectionProtocol.parseSelectorResponse(clarifyOutcome.visibleText, validSegIds)
        if (clarifyParsed is SelectorParseResult.Invalid) {
            val failedClarify = runningClarifyBatch.copy(
                status = DistillSelectionBatchStatus.FAILED,
                mainSearchDone = true,
                clarifyStatus = DistillSelectionBatchStatus.FAILED,
                pendingClarifyItems = remainingItems,
                usage = finalUsage,
                errorCode = DistillSelectionErrorCodes.INVALID_SELECTOR_RESPONSE,
            )
            return StepOutcome(
                persistTransition(
                    run,
                    checkpoint.replaceSearchBatch(failedClarify).copy(
                        status = DistillSelectionStatus.FAILED,
                        processToken = "",
                        errorCode = DistillSelectionErrorCodes.INVALID_SELECTOR_RESPONSE,
                        canRetryNonStream = clarifyOutcome.canRetryNonStream,
                    ),
                ),
                shouldContinue = false,
            )
        }

        val parsed = clarifyParsed as SelectorParseResult.Parsed
        val roundOrigin = checkpoint.searchRounds
            .firstOrNull { it.roundIndex == batch.roundIndex }
            ?.origin ?: DistillSelectionCandidateOrigin.SEARCH
        var totalHits = runningClarifyBatch.hitCount
        var totalNewHits = runningClarifyBatch.newHitCount
        if (parsed.validHits.isNotEmpty()) {
            totalHits += parsed.validHits.size
            val (ingested, addedCount) = ingestSearchHits(
                checkpoint = checkpoint,
                source = source,
                blockId = batch.blockId,
                roundIndex = batch.roundIndex,
                origin = roundOrigin,
                hits = parsed.validHits,
                segments = numberedSegments,
            )
            checkpoint = ingested
            totalNewHits += addedCount
        }

        val clarifiedKeys = (runningClarifyBatch.clarifiedInvalidIds + remainingItems.map { it.key }).distinct()
        val doneBatch = runningClarifyBatch.copy(
            status = DistillSelectionBatchStatus.DONE,
            mainSearchDone = true,
            clarifyStatus = DistillSelectionBatchStatus.DONE,
            pendingClarifyItems = emptyList(),
            hitCount = totalHits,
            newHitCount = totalNewHits,
            clarifiedInvalidIds = clarifiedKeys,
            usage = finalUsage,
            errorCode = null,
            errorHttpStatus = null,
        )
        checkpoint = persistTransition(run, checkpoint.replaceSearchBatch(doneBatch))
        return StepOutcome(checkpoint, shouldContinue = true)
    }

    private suspend fun executeDistillReadTurn(
        run: ActiveRun,
        initial: DistillSelectionCheckpoint,
    ): StepOutcome {
        var checkpoint = initial
        val settings = settingsStore.settingsFlow.value
        val resolution = DistillGeneration.resolveTarget(settings, requestSelection = checkpoint.distillModel)
        if (resolution is DistillModelResolution.Unavailable) {
            return StepOutcome(
                persistTransition(
                    run,
                    checkpoint.copy(
                        status = DistillSelectionStatus.FAILED,
                        processToken = "",
                        errorCode = resolution.errorCode,
                    ),
                ),
                shouldContinue = false,
            )
        }
        val target = (resolution as DistillModelResolution.Ready).target
        val deliveryBudget = computeDeliveryBudget(target)

        // Reuse an existing PENDING turn if resuming after a retryable failure, else create a new turn.
        val existingPendingTurn = checkpoint.distillTurns.firstOrNull { it.status == DistillSelectionBatchStatus.PENDING }

        // Proactively queue user-confirmed focus passages on first reading turn without duplicating already-assigned turns.
        if (existingPendingTurn == null && !checkpoint.focusDelivered) {
            val focusDeliveries = buildFocusPendingDeliveries(checkpoint)
            if (focusDeliveries.isNotEmpty()) {
                val alreadyQueuedByKey = (checkpoint.pendingDeliveries + checkpoint.distillTurns.flatMap { it.deliveries })
                    .groupBy { it.materialId to it.blockId }
                    .mapValues { (_, list) -> DistillSelectionProtocol.normalizeUnion(list.flatMap { it.ranges }) }
                val newFocus = focusDeliveries.mapNotNull { del ->
                    val queued = alreadyQueuedByKey[del.materialId to del.blockId].orEmpty()
                    val remaining = DistillMaterialService.subtractRanges(del.ranges, queued)
                    if (remaining.isEmpty()) null else del.copy(ranges = remaining)
                }
                if (newFocus.isNotEmpty()) {
                    checkpoint = checkpoint.copy(pendingDeliveries = newFocus + checkpoint.pendingDeliveries)
                }
            }
        }

        val (turnDeliveries, remainingDeliveries, deliveredBlocks) = if (existingPendingTurn != null) {
            val blocks = materializeDeliveryBlocks(checkpoint, existingPendingTurn.deliveries)
                ?: return StepOutcome(
                    persistTransition(run, checkpoint.copy(status = DistillSelectionStatus.FAILED, processToken = "", errorCode = DistillErrorCodes.SOURCE_UNAVAILABLE)),
                    shouldContinue = false,
                )
            Triple(existingPendingTurn.deliveries, checkpoint.pendingDeliveries, blocks)
        } else {
            takeDeliveriesFittingBudget(checkpoint, deliveryBudget)
                ?: return StepOutcome(
                    persistTransition(run, checkpoint.copy(status = DistillSelectionStatus.FAILED, processToken = "", errorCode = DistillErrorCodes.SOURCE_UNAVAILABLE)),
                    shouldContinue = false,
                )
        }

        val turn = existingPendingTurn?.copy(
            deliveries = turnDeliveries,
            status = DistillSelectionBatchStatus.RUNNING,
            errorCode = null,
            errorHttpStatus = null,
        ) ?: DistillSelectionDistillTurn(
            turnIndex = checkpoint.nextTurnIndex,
            catalogPage = checkpoint.currentCatalogPage,
            deliveries = turnDeliveries,
            status = DistillSelectionBatchStatus.RUNNING,
        )
        checkpoint = checkpoint.copy(pendingDeliveries = remainingDeliveries)
            .upsertDistillTurn(
                turn = turn,
                advanceTurnCounter = existingPendingTurn == null,
            )
        // Persist RUNNING & dequeued deliveries before sending so disconnect/skip/retry never duplicates deliveries.
        checkpoint = persistTransition(run, checkpoint)

        val assembled = DistillSelectionProtocol.buildDistillCatalogPrompt(
            checkpoint = checkpoint,
            catalogPage = turn.catalogPage,
            deliveredBlocks = deliveredBlocks,
        )
        val capture = DistillAttemptCapture()
        val call = try {
            runSingleModelCall(target, assembled, capture)
        } catch (cancel: CancellationException) {
            withContext(NonCancellable) {
                if (isCurrentGeneration(run)) {
                    val stopped = markInFlightUnconfirmedOnStop(
                        checkpoint = checkpoint.upsertDistillTurn(
                            turn.copy(usage = turn.usage + capture.usage),
                            advanceTurnCounter = false,
                        ).copy(
                            distillUsage = checkpoint.distillUsage + capture.usage,
                        ),
                        stoppedByUser = run.stopRequested.get(),
                        canRetryNonStream = target.transport == DistillTransportMode.API_STREAM,
                    )
                    persistTransition(run, stopped)
                    run.cancelPersisted.set(true)
                }
            }
            throw cancel
        }
        val outcome = call.outcome
        val answerLost = call.answerLost
        val turnUsage = turn.usage + outcome.usage
        checkpoint = checkpoint.copy(distillUsage = checkpoint.distillUsage + outcome.usage)

        val complete = outcome.status == DistillJobStatus.COMPLETED &&
            outcome.outputConfirmed &&
            !outcome.receipt.isVerifiedIncomplete &&
            outcome.visibleText.isNotBlank()

        if (!complete) {
            if (answerLost || outcome.status == DistillJobStatus.NEEDS_VERIFICATION) {
                val code = outcome.errorCode ?: DistillErrorCodes.UNCONFIRMED_RESULT
                val canRetryNonStream = outcome.canRetryNonStream ||
                    target.transport == DistillTransportMode.API_STREAM
                val unconfirmed = turn.copy(
                    status = DistillSelectionBatchStatus.UNCONFIRMED,
                    usage = turnUsage,
                    errorCode = code,
                    errorHttpStatus = outcome.errorHttpStatus,
                )
                return StepOutcome(
                    persistTransition(
                        run,
                        checkpoint.upsertDistillTurn(unconfirmed, advanceTurnCounter = false).copy(
                            status = DistillSelectionStatus.NEEDS_VERIFICATION,
                            processToken = "",
                            unconfirmedStep = DistillSelectionUnconfirmedStep(
                                kind = DistillSelectionUnconfirmedKind.DISTILL_TURN,
                                stepId = "turn-${unconfirmed.turnIndex}",
                                label = "第 ${unconfirmed.turnIndex} 轮取阅",
                                errorCode = code,
                            ),
                            errorCode = code,
                            errorHttpStatus = outcome.errorHttpStatus,
                            canRetryNonStream = canRetryNonStream,
                        ),
                    ),
                    shouldContinue = false,
                )
            }

            val code = when {
                outcome.receipt.status == DistillReceiptStatus.ZERO -> DistillErrorCodes.INPUT_ZERO
                outcome.receipt.status == DistillReceiptStatus.PARTIAL -> DistillErrorCodes.INPUT_PARTIAL
                else -> outcome.errorCode ?: DistillErrorCodes.OUTPUT_INCOMPLETE
            }

            // Explicit context-length / verified-partial-input error: shrink delivered passages in half if multiple were packed.
            if (code in TOO_LARGE_CODES && turnDeliveries.size > 1) {
                val mid = turnDeliveries.size / 2
                val firstHalf = turnDeliveries.subList(0, mid)
                val secondHalf = turnDeliveries.subList(mid, turnDeliveries.size)
                val retriedTurn = turn.copy(
                    deliveries = firstHalf,
                    status = DistillSelectionBatchStatus.PENDING,
                    usage = turnUsage,
                )
                checkpoint = persistTransition(
                    run,
                    checkpoint.upsertDistillTurn(retriedTurn, advanceTurnCounter = false)
                        .copy(pendingDeliveries = secondHalf + remainingDeliveries),
                )
                return StepOutcome(checkpoint, shouldContinue = true)
            }

            val failedTurn = turn.copy(
                status = DistillSelectionBatchStatus.FAILED,
                usage = turnUsage,
                errorCode = code,
                errorHttpStatus = outcome.errorHttpStatus,
            )
            return StepOutcome(
                persistTransition(
                    run,
                    checkpoint.upsertDistillTurn(failedTurn, advanceTurnCounter = false).copy(
                        status = DistillSelectionStatus.FAILED,
                        processToken = "",
                        errorCode = code,
                        errorHttpStatus = outcome.errorHttpStatus,
                        canRetryNonStream = outcome.canRetryNonStream,
                    ),
                ),
                shouldContinue = false,
            )
        }

        val allowedBlockIds = checkpoint.frozenJobParams.expectedBlocks.mapTo(HashSet()) { it.blockId }
        val parsed = DistillSelectionProtocol.parseDistillTurnResponse(outcome.visibleText, allowedBlockIds)
        if (parsed is DistillTurnParseResult.Invalid) {
            val failedTurn = turn.copy(
                status = DistillSelectionBatchStatus.FAILED,
                usage = turnUsage,
                errorCode = DistillSelectionErrorCodes.INVALID_DISTILL_RESPONSE,
            )
            return StepOutcome(
                persistTransition(
                    run,
                    checkpoint.upsertDistillTurn(failedTurn, advanceTurnCounter = false).copy(
                        status = DistillSelectionStatus.FAILED,
                        processToken = "",
                        errorCode = DistillSelectionErrorCodes.INVALID_DISTILL_RESPONSE,
                        canRetryNonStream = outcome.canRetryNonStream,
                    ),
                ),
                shouldContinue = false,
            )
        }

        // Delivery confirmed & validly processed: record actual read passages (catalog alone never counts!).
        val verification = if (outcome.receipt.status == DistillReceiptStatus.UNVERIFIED) {
            DistillSelectionReadVerification.UNVERIFIED
        } else {
            DistillSelectionReadVerification.VERIFIED
        }
        if (deliveredBlocks.isNotEmpty()) {
            checkpoint = recordDeliveredReads(checkpoint, turn.turnIndex, deliveredBlocks, outcome.receipt.status, verification)
        }
        val focusNowDelivered = checkpoint.focusDelivered ||
            turnDeliveries.any { it.isFocus } ||
            checkpoint.candidates.none { it.status == DistillSelectionCandidateStatus.APPROVED && it.isFocus }
        checkpoint = checkpoint.copy(
            pendingDeliveries = remainingDeliveries,
            focusDelivered = focusNowDelivered,
        ).upsertDistillTurn(
            turn.copy(
                status = DistillSelectionBatchStatus.DONE,
                receiptStatus = outcome.receipt.status,
                usage = turnUsage,
            ),
            advanceTurnCounter = false,
        )

        val decision = parsed as DistillTurnParseResult.Parsed
        var madeProgress = false
        var triggeredExpandReview = false
        var queuedFollowupSearch = false

        // 1. Handle read & expand directives (merge same-turn duplicates and deduplicate against read & queued ranges).
        if (decision.read.isNotEmpty()) {
            val mergedReadDirs = LinkedHashMap<String, DistillReadDirective>(decision.read.size)
            for (dir in decision.read) {
                val prev = mergedReadDirs[dir.candidateId]
                mergedReadDirs[dir.candidateId] = if (prev == null) {
                    dir
                } else {
                    prev.copy(before = maxOf(prev.before, dir.before), after = maxOf(prev.after, dir.after))
                }
            }
            val approvedById = checkpoint.candidates
                .filter { it.status == DistillSelectionCandidateStatus.APPROVED }
                .associateBy { it.id }

            for (dir in mergedReadDirs.values) {
                val candidate = approvedById[dir.candidateId]
                if (candidate == null) {
                    if (dir.candidateId !in checkpoint.rejectedInvalidCandidateIds) {
                        checkpoint = checkpoint.copy(
                            rejectedInvalidCandidateIds = checkpoint.rejectedInvalidCandidateIds + dir.candidateId,
                        )
                    }
                    continue
                }
                val source = checkpoint.sources.firstOrNull { it.materialId == candidate.materialId } ?: continue
                if (!isAuthorizedPurpose(checkpoint, source, candidate.blockId)) continue
                val expandedRanges = DistillSelectionProtocol.expandRangeByParagraphs(
                    source = source,
                    baseRange = candidate.range,
                    before = dir.before,
                    after = dir.after,
                    exclusions = checkpoint.exclusions,
                    store = materialStore,
                ) ?: return StepOutcome(
                    persistTransition(run, checkpoint.copy(status = DistillSelectionStatus.FAILED, processToken = "", errorCode = DistillErrorCodes.SOURCE_UNAVAILABLE)),
                    shouldContinue = false,
                )
                if (expandedRanges.isEmpty()) continue

                val approvedRangesSamePurpose = DistillSelectionProtocol.normalizeUnion(
                    checkpoint.candidates
                        .filter {
                            it.status == DistillSelectionCandidateStatus.APPROVED &&
                                it.materialId == candidate.materialId &&
                                it.blockId == candidate.blockId
                        }
                        .map { it.range },
                )
                val pendingRangesSamePurpose = DistillSelectionProtocol.normalizeUnion(
                    checkpoint.candidates
                        .filter {
                            it.status == DistillSelectionCandidateStatus.PENDING_REVIEW &&
                                it.materialId == candidate.materialId &&
                                it.blockId == candidate.blockId
                        }
                        .map { it.range },
                )
                val unapprovedExpanded = DistillMaterialService.subtractRanges(expandedRanges, approvedRangesSamePurpose)
                val brandNewExpanded = DistillMaterialService.subtractRanges(unapprovedExpanded, pendingRangesSamePurpose)
                val blockedByReview = if (unapprovedExpanded.isNotEmpty()) {
                    if (checkpoint.reviewMode == DistillSelectionReviewMode.EVERY_TIME) {
                        if (brandNewExpanded.isNotEmpty()) {
                            checkpoint = addExpandCandidates(
                                checkpoint = checkpoint,
                                source = source,
                                parent = candidate,
                                ranges = brandNewExpanded,
                                status = DistillSelectionCandidateStatus.PENDING_REVIEW,
                            )
                        }
                        triggeredExpandReview = true
                        unapprovedExpanded
                    } else {
                        if (brandNewExpanded.isNotEmpty()) {
                            checkpoint = addExpandCandidates(
                                checkpoint = checkpoint,
                                source = source,
                                parent = candidate,
                                ranges = brandNewExpanded,
                                status = DistillSelectionCandidateStatus.APPROVED,
                            )
                        }
                        pendingRangesSamePurpose.takeIf { it.isNotEmpty() }
                            ?.let { DistillMaterialService.intersectRanges(expandedRanges, it) }
                            .orEmpty()
                    }
                } else {
                    emptyList()
                }

                val deliverableBase = if (blockedByReview.isNotEmpty()) {
                    DistillMaterialService.subtractRanges(expandedRanges, blockedByReview)
                } else {
                    expandedRanges
                }
                if (deliverableBase.isNotEmpty()) {
                    val (mergedDeliveries, addedNew) = enqueuePendingDeliveries(
                        existing = checkpoint.pendingDeliveries,
                        additions = listOf(
                            DistillSelectionPendingDelivery(
                                materialId = candidate.materialId,
                                blockId = candidate.blockId,
                                candidateIds = listOf(candidate.id),
                                ranges = deliverableBase,
                                isFocus = candidate.isFocus,
                            ),
                        ),
                        checkpoint = checkpoint,
                    )
                    if (addedNew) {
                        checkpoint = checkpoint.copy(pendingDeliveries = mergedDeliveries)
                        madeProgress = true
                    }
                }
            }
        }

        // 2. Handle follow-up search directives under the same frozen authorization & purpose (deduped within turn & across turns).
        val existingFollowups = checkpoint.searchRounds.count { it.requestedByDistill }
        if (decision.search.isNotEmpty() && existingFollowups < MAX_FOLLOWUP_SEARCH_ROUNDS) {
            val selectorRes = DistillGeneration.resolveTarget(settings, requestSelection = checkpoint.selectorModel)
            val selectorBudget = (selectorRes as? DistillModelResolution.Ready)?.target?.let { computeSearchBudget(it) }
                ?: DistillSelectionProtocol.DEFAULT_SEARCH_BUDGET_TOKENS
            var remainingBudget = MAX_FOLLOWUP_SEARCH_ROUNDS - existingFollowups
            val seenTurnSearches = HashSet<String>()

            for (sDir in decision.search) {
                if (remainingBudget <= 0) break
                val key = searchDedupKey(sDir.blockId, sDir.query)
                if (!seenTurnSearches.add(key) || key in checkpoint.executedSearchKeys) continue

                val planned = planSingleFollowupSearch(
                    checkpoint = checkpoint,
                    blockId = sDir.blockId,
                    query = sDir.query,
                    maxInputTokens = selectorBudget,
                ) ?: return StepOutcome(
                    persistTransition(run, checkpoint.copy(status = DistillSelectionStatus.FAILED, processToken = "", errorCode = DistillErrorCodes.SOURCE_UNAVAILABLE)),
                    shouldContinue = false,
                )
                val addedBatches = planned.searchBatches.size > checkpoint.searchBatches.size
                checkpoint = planned
                if (addedBatches) {
                    remainingBudget--
                    madeProgress = true
                    queuedFollowupSearch = true
                }
            }
        }

        // 3. Handle catalog pagination so later pages / second half of book are reachable.
        // Only visiting a previously unvisited page counts as progress (prevents 1 <-> 2 ping-pong idle spins).
        if (decision.catalogPage != null) {
            val approvedCount = checkpoint.candidates.count { it.status == DistillSelectionCandidateStatus.APPROVED }
            val totalPages = ((approvedCount + DistillSelectionProtocol.CATALOG_PAGE_SIZE - 1) / DistillSelectionProtocol.CATALOG_PAGE_SIZE).coerceAtLeast(1)
            val targetPage = decision.catalogPage.coerceIn(1, totalPages)
            val visitedPages = checkpoint.distillTurns
                .filter { it.status == DistillSelectionBatchStatus.DONE }
                .mapTo(HashSet()) { it.catalogPage }
            if (targetPage != checkpoint.currentCatalogPage) {
                checkpoint = checkpoint.copy(currentCatalogPage = targetPage)
                if (targetPage !in visitedPages) {
                    madeProgress = true
                }
            }
        }

        // Decide next state cleanly without ever looping indefinitely.
        if (triggeredExpandReview) {
            checkpoint = persistTransition(
                run,
                checkpoint.copy(
                    status = DistillSelectionStatus.AWAITING_REVIEW,
                    phase = DistillSelectionPhase.REVIEWING,
                    consecutiveNoProgressTurns = 0,
                    processToken = "",
                ),
            )
            return StepOutcome(checkpoint, shouldContinue = false)
        }

        if (queuedFollowupSearch) {
            checkpoint = persistTransition(
                run,
                checkpoint.copy(
                    phase = DistillSelectionPhase.FOLLOWUP_SEARCH,
                    consecutiveNoProgressTurns = 0,
                ),
            )
            return StepOutcome(checkpoint, shouldContinue = true)
        }

        if (checkpoint.pendingDeliveries.isNotEmpty()) {
            checkpoint = persistTransition(run, checkpoint.copy(consecutiveNoProgressTurns = 0))
            return StepOutcome(checkpoint, shouldContinue = true)
        }

        if (decision.done) {
            checkpoint = persistTransition(run, checkpoint.copy(phase = DistillSelectionPhase.FINALIZING))
            return StepOutcome(checkpoint, shouldContinue = true)
        }

        if (madeProgress) {
            checkpoint = persistTransition(run, checkpoint.copy(consecutiveNoProgressTurns = 0))
            return StepOutcome(checkpoint, shouldContinue = true)
        }

        val noProgress = checkpoint.consecutiveNoProgressTurns + 1
        checkpoint = if (noProgress >= MAX_CONSECUTIVE_NO_PROGRESS_TURNS) {
            persistTransition(run, checkpoint.copy(consecutiveNoProgressTurns = noProgress, phase = DistillSelectionPhase.FINALIZING))
        } else {
            persistTransition(run, checkpoint.copy(consecutiveNoProgressTurns = noProgress))
        }
        return StepOutcome(checkpoint, shouldContinue = true)
    }

    // ---- Automatic Handoff to DistillJobService.start / startSeparate ----

    private suspend fun executeHandoff(
        checkpoint: DistillSelectionCheckpoint,
        token: ActiveHandoff,
    ): DistillSelectionState {
        try {
            // Fail closed if restoreGeneration cannot be read or rotated before downstream dispatch.
            if (readRestoreGenerationOrNull() != token.restoreGeneration) {
                return loadLatestPublicStateOrFallback(checkpoint, token.expectedSeq)
            }

            // Verify actual persisted receipts (single & separate, alive styles, current generation) first.
            val existingReceipts = database.withTransaction {
                inspectSelectionDownstreamReceiptsInTx(dao, checkpoint, token.restoreGeneration)
            }
            if (existingReceipts.allHandedOff) {
                return persistHandoffResult(
                    checkpoint = checkpoint.copy(
                        status = DistillSelectionStatus.HANDED_OFF,
                        phase = DistillSelectionPhase.DONE,
                        processToken = "",
                        downstreamJobs = existingReceipts.items,
                        errorCode = null,
                        updatedAt = clock(),
                    ),
                    token = token,
                )
            }
            if (existingReceipts.hasGenerationMismatch) {
                return persistHandoffResult(
                    checkpoint = checkpoint.copy(
                        status = DistillSelectionStatus.READY,
                        phase = DistillSelectionPhase.DONE,
                        processToken = "",
                        downstreamJobs = existingReceipts.items,
                        errorCode = DistillErrorCodes.RESTORE_GENERATION_CHANGED,
                        updatedAt = clock(),
                    ),
                    token = token,
                )
            }

            // Re-verify generation immediately prior to dispatching downstream jobService call.
            if (readRestoreGenerationOrNull() != token.restoreGeneration) {
                return loadLatestPublicStateOrFallback(checkpoint, token.expectedSeq)
            }

            val materialRefs = checkpoint.sources.map { DistillMaterialRef(it.materialId, it.revision) }
            val params = DistillStartJobParams(
                operationId = checkpoint.downstreamOperationId,
                styleId = checkpoint.styleId,
                scopeMode = DistillExtractScopeMode.FULL,
                targetMode = checkpoint.frozenJobParams.targetMode,
                selectedBlockIds = checkpoint.frozenJobParams.selectedBlockIds,
                templateIdOverride = checkpoint.frozenJobParams.templateIdOverride,
                templateOverride = checkpoint.frozenJobParams.templateOverride,
                outputFormatOverride = checkpoint.frozenJobParams.outputFormatOverride,
                blockOverrides = checkpoint.frozenJobParams.blockOverrides,
                supplementOverride = checkpoint.frozenJobParams.supplementOverride,
                modelOverride = checkpoint.distillModel,
                baseRevision = checkpoint.targetStyleRevision,
                batchOptions = checkpoint.frozenJobParams.batchOptions,
                materials = materialRefs,
                materialMode = if (checkpoint.materialMode == MODE_SEPARATE) MODE_COMBINED else checkpoint.materialMode,
                selectionWorkId = checkpoint.workId,
            )

            val updatedCheckpoint = try {
                if (checkpoint.materialMode == MODE_SEPARATE) {
                    val results = jobService.startSeparate(params)
                    val items = checkpoint.sources.mapIndexed { idx, src ->
                        when (val res = results.getOrNull(idx)) {
                            is DistillJobStartResult.Accepted -> DistillSelectionHandoffItem(
                                materialId = src.materialId,
                                styleId = res.job.styleId,
                                jobId = res.job.id,
                                reusedExisting = res.reusedExisting,
                            )
                            is DistillJobStartResult.Rejected -> DistillSelectionHandoffItem(
                                materialId = src.materialId,
                                errorCode = res.errorCode,
                            )
                            null -> DistillSelectionHandoffItem(
                                materialId = src.materialId,
                                errorCode = DistillSelectionErrorCodes.HANDOFF_FAILED,
                            )
                        }
                    }
                    val allSucceeded = items.isNotEmpty() && items.all { it.jobId != null }
                    val firstError = items.firstOrNull { it.errorCode != null }?.errorCode
                    checkpoint.copy(
                        status = if (allSucceeded) DistillSelectionStatus.HANDED_OFF else DistillSelectionStatus.READY,
                        phase = DistillSelectionPhase.DONE,
                        processToken = "",
                        downstreamJobs = items,
                        errorCode = if (allSucceeded) null else (firstError ?: DistillSelectionErrorCodes.HANDOFF_FAILED),
                        updatedAt = clock(),
                    )
                } else {
                    when (val res = jobService.start(params)) {
                        is DistillJobStartResult.Accepted -> {
                            val items = checkpoint.sources.map { src ->
                                DistillSelectionHandoffItem(
                                    materialId = src.materialId,
                                    styleId = res.job.styleId,
                                    jobId = res.job.id,
                                    reusedExisting = res.reusedExisting,
                                )
                            }
                            checkpoint.copy(
                                status = DistillSelectionStatus.HANDED_OFF,
                                phase = DistillSelectionPhase.DONE,
                                processToken = "",
                                downstreamJobs = items,
                                errorCode = null,
                                updatedAt = clock(),
                            )
                        }
                        is DistillJobStartResult.Rejected -> checkpoint.copy(
                            status = DistillSelectionStatus.READY,
                            phase = DistillSelectionPhase.DONE,
                            processToken = "",
                            errorCode = res.errorCode,
                            updatedAt = clock(),
                        )
                    }
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                Log.w(TAG, "Downstream handoff failed (${error.javaClass.simpleName})")
                val postReceipts = runCatching {
                    database.withTransaction {
                        inspectSelectionDownstreamReceiptsInTx(dao, checkpoint, token.restoreGeneration)
                    }
                }.getOrNull()
                if (postReceipts?.allHandedOff == true) {
                    checkpoint.copy(
                        status = DistillSelectionStatus.HANDED_OFF,
                        phase = DistillSelectionPhase.DONE,
                        processToken = "",
                        downstreamJobs = postReceipts.items,
                        errorCode = null,
                        updatedAt = clock(),
                    )
                } else {
                    checkpoint.copy(
                        status = DistillSelectionStatus.READY,
                        phase = DistillSelectionPhase.DONE,
                        processToken = "",
                        downstreamJobs = postReceipts?.items.orEmpty(),
                        errorCode = DistillSelectionErrorCodes.HANDOFF_FAILED,
                        updatedAt = clock(),
                    )
                }
            }
            return persistHandoffResult(updatedCheckpoint, token)
        } finally {
            withContext(NonCancellable) {
                var removedHandoff = false
                var stillRunning = false
                val shard = shardForStyle(token.styleId)
                shard.mutex.withLock {
                    if (shard.activeHandoffs[token.workId] === token) {
                        shard.activeHandoffs.remove(token.workId)
                        removedHandoff = true
                        stillRunning = token.workId in shard.activeRuns
                        if (!stillRunning) {
                            activeRunIds.remove(token.workId)
                        }
                    }
                }
                if (removedHandoff && !stillRunning) {
                    liveStates.update { current ->
                        val existing = current[token.workId] ?: return@update current
                        if (!existing.inCurrentProcess) current else current + (token.workId to existing.copy(inCurrentProcess = false))
                    }
                }
            }
        }
    }

    private suspend fun persistHandoffResult(
        checkpoint: DistillSelectionCheckpoint,
        token: ActiveHandoff,
    ): DistillSelectionState {
        val shard = shardForStyle(token.styleId)
        return shard.mutex.withLock {
            if (readRestoreGenerationOrNull() != token.restoreGeneration || shard.activeHandoffs[token.workId] !== token) {
                return@withLock loadLatestPublicStateOrFallback(checkpoint, token.expectedSeq)
            }
            val now = clock()
            val persisted: Pair<DistillSelectionCheckpoint, Long>? = database.withTransaction {
                val row = dao.getWork(checkpoint.workId)?.takeIf { it.kind == DistillWorkKind.SELECTION }
                    ?: return@withTransaction null
                if (row.processToken != processToken ||
                    row.restoreGeneration != token.restoreGeneration ||
                    row.seq != token.expectedSeq ||
                    row.status.lowercase(Locale.ROOT) != "handing_off"
                ) {
                    return@withTransaction null
                }
                val dbCp = decodeCheckpointInTx(row)
                val merged = checkpoint.copy(
                    appliedOperationIds = mergeAppliedOps(dbCp?.appliedOperationIds.orEmpty(), checkpoint.appliedOperationIds),
                    updatedAt = now,
                )
                val seq = saveCheckpointInTx(row, merged, now)
                merged to seq
            }
            if (persisted == null) {
                return@withLock loadLatestPublicStateOrFallback(checkpoint, token.expectedSeq)
            }
            val state = toPublicState(persisted.first, persisted.second, inCurrentProcess = false)
            if (readRestoreGenerationOrNull() == token.restoreGeneration) {
                publishState(state)
            }
            state
        }
    }

    private suspend fun loadLatestPublicStateOrFallback(
        fallbackCheckpoint: DistillSelectionCheckpoint,
        fallbackSeq: Long,
    ): DistillSelectionState {
        val fromDb = runCatching { loadWorkState(fallbackCheckpoint.workId) }.getOrNull()
        return fromDb ?: toPublicState(fallbackCheckpoint, fallbackSeq, inCurrentProcess = false)
    }

    // ---- Model call wrapper (strict sendOnce = true, withoutPings = true) ----

    private data class ModelCallResult(
        val outcome: DistillGenerationOutcome,
        val answerLost: Boolean,
    )

    private suspend fun runSingleModelCall(
        target: DistillResolvedTarget,
        assembled: DistillAssembledPrompt,
        capture: DistillAttemptCapture = DistillAttemptCapture(),
    ): ModelCallResult {
        val trace = GenerationTrace(withoutPings = true, sendOnce = true)
        val outcome = withContext(trace) {
            DistillGeneration.executeSingleAttempt(
                target = target,
                assembled = assembled,
                providerManager = providerManager,
                usageRecorder = usageRecorder,
                capture = capture,
            )
        }
        val lost = isAnswerLost(
            error = capture.error,
            outcome = outcome,
            exchange = trace.exchange,
        )
        return ModelCallResult(outcome = outcome, answerLost = lost)
    }

    private fun isAnswerLost(
        error: Throwable?,
        outcome: DistillGenerationOutcome,
        exchange: GenerationTrace.Exchange?,
    ): Boolean {
        if (outcome.status == DistillJobStatus.NEEDS_VERIFICATION) return true
        if (error != null && DistillGeneration.isAnswerLost(error, outcome.errorCode, exchange)) return true

        // AGY CLI does not traverse OkHttp GenerationTrace; receipt.attempted records prompt dispatch.
        if (outcome.transport == DistillTransportMode.AGY_STREAM && outcome.receipt.attempted) {
            if (error != null && outcome.errorCode in AGY_UNCONFIRMED_ERROR_CODES) return true
            if (!outcome.outputConfirmed &&
                outcome.stopReason == null &&
                !outcome.notices.budgetError &&
                !outcome.receipt.isVerifiedIncomplete
            ) {
                return true
            }
        }

        if (exchange == null || !exchange.sent) return false
        val chain = error?.let { err -> generateSequence(err) { it.cause }.take(16).toList() }.orEmpty()
        val hasIoFailure = exchange.failure != null || chain.any { it is IOException }
        val isExplicitUpstream = chain.any { it is GenerationTrace.UpstreamFailure }

        return when (exchange.status) {
            null -> hasIoFailure ||
                outcome.errorCode == DistillErrorCodes.UNCONFIRMED_RESULT ||
                outcome.errorCode == DistillErrorCodes.STREAM_INCOMPATIBLE
            in 200..299 -> when (outcome.errorCode) {
                DistillErrorCodes.STREAM_INCOMPATIBLE,
                DistillErrorCodes.UNCONFIRMED_RESULT,
                -> true
                null -> hasIoFailure || (
                    !outcome.outputConfirmed &&
                        outcome.stopReason == null &&
                        !outcome.notices.budgetError &&
                        !outcome.receipt.isVerifiedIncomplete
                    )
                DistillErrorCodes.NETWORK_ERROR,
                DistillErrorCodes.NETWORK_TIMEOUT,
                -> hasIoFailure
                DistillErrorCodes.HTTP_ERROR -> outcome.errorHttpStatus == null && !isExplicitUpstream
                DistillErrorCodes.UNKNOWN_ERROR -> hasIoFailure || chain.any { it is SerializationException }
                else -> false
            }
            else -> false
        }
    }

    // ---- Transaction acceptance helpers ----

    private sealed interface TxStartOutcome {
        data class Created(val checkpoint: DistillSelectionCheckpoint, val seq: Long) : TxStartOutcome
        data class Replayed(val checkpoint: DistillSelectionCheckpoint, val seq: Long) : TxStartOutcome
        data class Rejected(val rejection: DistillSelectionStartResult.Rejected) : TxStartOutcome
    }

    private sealed interface TxActionOutcome {
        data class Saved(val checkpoint: DistillSelectionCheckpoint, val seq: Long, val launchAfter: Boolean) : TxActionOutcome
        data class Replayed(val checkpoint: DistillSelectionCheckpoint, val seq: Long) : TxActionOutcome
        data class Conflict(val checkpoint: DistillSelectionCheckpoint, val seq: Long) : TxActionOutcome
        data class Rejected(val errorCode: String, val checkpoint: DistillSelectionCheckpoint, val seq: Long) : TxActionOutcome
        data object NotFound : TxActionOutcome
    }

    private suspend fun acceptStartInTx(
        request: DistillSelectionStartRequest,
        fingerprint: String,
        builtIns: DistillBuiltInTemplates,
        settings: Settings,
        currentGen: String,
        now: Long,
    ): TxStartOutcome {
        // 1. Strict idempotent operation replay check inside transaction.
        dao.getWork(request.operationId)?.let { existingRow ->
            if (existingRow.kind != DistillWorkKind.SELECTION) {
                return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillErrorCodes.OPERATION_CONFLICT))
            }
            if (existingRow.restoreGeneration != currentGen) {
                return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillErrorCodes.RESTORE_GENERATION_CHANGED))
            }
            val existingCp = decodeCheckpointInTx(existingRow)
                ?: return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillErrorCodes.OPERATION_CONFLICT))
            if (existingCp.restoreGeneration != currentGen) {
                return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillErrorCodes.RESTORE_GENERATION_CHANGED))
            }
            if (existingCp.styleId == request.styleId && existingCp.requestFingerprint == fingerprint) {
                return TxStartOutcome.Replayed(existingCp, existingRow.seq)
            }
            return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillErrorCodes.OPERATION_CONFLICT))
        }

        val styleRow = dao.getStyle(request.styleId)?.takeIf { it.deletedAt == null }
            ?: return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillErrorCodes.STYLE_NOT_FOUND))

        if (request.baseStyleRevision != null && styleRow.revision != request.baseStyleRevision) {
            return TxStartOutcome.Rejected(
                DistillSelectionStartResult.Rejected(
                    errorCode = DistillErrorCodes.STYLE_REVISION_CONFLICT,
                    currentStyleRevision = styleRow.revision,
                ),
            )
        }

        // Guard against a second concurrent active selection on the same style.
        findActiveSelectionConflictInTx(request.styleId, excludeWorkId = null, currentGen = currentGen)?.let { (code, activeId) ->
            return TxStartOutcome.Rejected(
                DistillSelectionStartResult.Rejected(
                    errorCode = code,
                    activeWorkId = activeId,
                    currentStyleRevision = styleRow.revision,
                ),
            )
        }

        // Load ALL active materials and verify exact ordered IDs & revisions strictly inside transaction.
        val loadedMaterials = loadActiveMaterialsInTx(request.styleId)
        val currentRefs = loadedMaterials.map { DistillMaterialRef(it.entity.id, it.entity.revision) }
        if (request.materials.isEmpty()) {
            return TxStartOutcome.Rejected(
                DistillSelectionStartResult.Rejected(
                    errorCode = DistillErrorCodes.EMPTY_SOURCE,
                    currentStyleRevision = styleRow.revision,
                    currentMaterials = currentRefs,
                ),
            )
        }
        if (!hasValidDistinctMaterialRefs(request.materials)) {
            return TxStartOutcome.Rejected(
                DistillSelectionStartResult.Rejected(
                    errorCode = DistillErrorCodes.OPERATION_CONFLICT,
                    currentStyleRevision = styleRow.revision,
                    currentMaterials = currentRefs,
                ),
            )
        }
        if (currentRefs != request.materials) {
            return TxStartOutcome.Rejected(
                DistillSelectionStartResult.Rejected(
                    errorCode = DistillErrorCodes.SOURCE_MISMATCH,
                    currentStyleRevision = styleRow.revision,
                    currentMaterials = currentRefs,
                ),
            )
        }

        // Resolve both models (selector defaults to distill when omitted).
        val styleModel = DistillEntityCodec.decodeModelSelection(styleRow.modelConfigJson)
        val configModel = loadDefaultConfigInTx()?.defaultModel
        val distillRes = DistillGeneration.resolveTarget(
            settings = settings,
            requestSelection = request.distillModel,
            styleSelection = styleModel,
            configDefaultSelection = configModel,
        )
        if (distillRes is DistillModelResolution.Unavailable) {
            return TxStartOutcome.Rejected(
                DistillSelectionStartResult.Rejected(
                    errorCode = distillRes.errorCode,
                    distillModel = distillRes.selectionSnapshot,
                ),
            )
        }
        val distillTarget = (distillRes as DistillModelResolution.Ready).target
        val selectorRequest = request.selectorModel?.takeIf { !it.modelId.isNullOrBlank() }
            ?: distillTarget.selectionSnapshot
        val selectorRes = DistillGeneration.resolveTarget(
            settings = settings,
            requestSelection = selectorRequest,
            styleSelection = null,
            configDefaultSelection = null,
        )
        if (selectorRes is DistillModelResolution.Unavailable) {
            return TxStartOutcome.Rejected(
                DistillSelectionStartResult.Rejected(
                    errorCode = selectorRes.errorCode,
                    selectorModel = selectorRes.selectionSnapshot,
                    distillModel = distillTarget.selectionSnapshot,
                ),
            )
        }
        val selectorTarget = (selectorRes as DistillModelResolution.Ready).target

        val expectedBlocks = resolveExpectedBlocksInTx(styleRow, request, builtIns)

        // Freeze every source's metadata, allowed ranges, initial exclusions, and explicit focus ranges.
        val frozenSources = ArrayList<DistillSelectionFrozenSource>(loadedMaterials.size)
        val initialExclusions = ArrayList<DistillSelectionExclusion>()
        for (loaded in loadedMaterials) {
            val matRow = loaded.entity
            val src = loaded.source
            if (matRow.rangesNeedReview) {
                return TxStartOutcome.Rejected(
                    DistillSelectionStartResult.Rejected(
                        errorCode = DistillErrorCodes.RANGES_NEED_REVIEW,
                        currentStyleRevision = styleRow.revision,
                        currentMaterials = currentRefs,
                    ),
                )
            }
            if (materialStore.resolve(src.textFile) == null) {
                return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillErrorCodes.SOURCE_UNAVAILABLE))
            }
            val initialExcluded = loaded.excluded
            val focus = resolveFocusRangesForSource(src, request, expectedBlocks)
            frozenSources.add(
                DistillSelectionFrozenSource(
                    materialId = src.materialId,
                    revision = src.revision,
                    title = src.title,
                    textFile = src.textFile,
                    charLength = matRow.charLength,
                    sections = src.sections.stripPreviewsForSnapshot(),
                    blockIds = src.blockIds,
                    allowed = src.allowed,
                    initialExcluded = initialExcluded,
                    focusRanges = focus,
                ),
            )
            for (ex in initialExcluded) {
                initialExclusions.add(
                    DistillSelectionExclusion(
                        materialId = src.materialId,
                        range = ex,
                        origin = DistillSelectionExclusionOrigin.INITIAL,
                    ),
                )
            }
        }
        if (frozenSources.all { it.allowed.isEmpty() }) {
            return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillErrorCodes.EMPTY_SELECTION))
        }
        if (request.materialMode == MODE_ASSIGNED &&
            frozenSources.none {
                it.allowed.isNotEmpty() &&
                    assignedBlockIdsForSource(MODE_ASSIGNED, it.blockIds, expectedBlocks).isNotEmpty()
            }
        ) {
            return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillErrorCodes.EMPTY_SELECTION))
        }
        val frozenJobParams = DistillSelectionFrozenJobParams(
            targetMode = request.targetMode,
            selectedBlockIds = request.selectedBlockIds,
            expectedBlocks = expectedBlocks,
            templateIdOverride = request.templateIdOverride,
            templateOverride = request.templateOverride,
            outputFormatOverride = request.outputFormatOverride,
            blockOverrides = request.blockOverrides,
            supplementOverride = request.supplementOverride,
            batchOptions = request.batchOptions,
        )

        val generalQuery = request.generalQuery.trim()
        val blockQueries = request.blockQueries.mapValues { it.value.trim() }.filterValues { it.isNotEmpty() }

        var checkpoint = DistillSelectionCheckpoint(
            workId = request.operationId,
            styleId = request.styleId,
            targetStyleRevision = styleRow.revision,
            restoreGeneration = currentGen,
            processToken = processToken,
            requestFingerprint = fingerprint,
            status = DistillSelectionStatus.RUNNING,
            phase = DistillSelectionPhase.SEARCHING,
            reviewMode = request.reviewMode,
            materialMode = request.materialMode,
            generalQuery = generalQuery,
            blockQueries = blockQueries,
            selectorModel = selectorTarget.selectionSnapshot,
            distillModel = distillTarget.selectionSnapshot,
            autoHandoff = request.autoHandoff,
            nextRoundIndex = 0,
            sources = frozenSources,
            frozenJobParams = frozenJobParams,
            exclusions = initialExclusions,
            downstreamOperationId = "sel-handoff-${request.operationId}",
            createdAt = now,
            updatedAt = now,
        )

        checkpoint = ensureFocusCandidatesMaterialized(checkpoint)
        val searchBudget = computeSearchBudget(selectorTarget)
        checkpoint = planSearchRoundsForQueries(
            checkpoint = checkpoint,
            generalQuery = generalQuery,
            blockQueries = blockQueries,
            origin = DistillSelectionCandidateOrigin.SEARCH,
            requestedByDistill = false,
            maxInputTokens = searchBudget,
        ) ?: return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillErrorCodes.SOURCE_UNAVAILABLE))

        val seq = saveCheckpointInTx(existingRow = null, checkpoint = checkpoint, now = now)
        return TxStartOutcome.Created(checkpoint, seq)
    }

    private suspend fun acceptReuseInTx(
        request: DistillSelectionReuseRequest,
        fingerprint: String,
        settings: Settings,
        currentGen: String,
        now: Long,
    ): TxStartOutcome {
        // 1. Strict idempotent operation replay check inside transaction.
        dao.getWork(request.operationId)?.let { existingRow ->
            if (existingRow.kind != DistillWorkKind.SELECTION) {
                return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillErrorCodes.OPERATION_CONFLICT))
            }
            if (existingRow.restoreGeneration != currentGen) {
                return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillErrorCodes.RESTORE_GENERATION_CHANGED))
            }
            val cp = decodeCheckpointInTx(existingRow)
                ?: return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillErrorCodes.OPERATION_CONFLICT))
            if (cp.restoreGeneration != currentGen) {
                return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillErrorCodes.RESTORE_GENERATION_CHANGED))
            }
            if (cp.requestFingerprint == fingerprint) {
                return TxStartOutcome.Replayed(cp, existingRow.seq)
            }
            return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillErrorCodes.OPERATION_CONFLICT))
        }

        // 2. Load prior selection work inside transaction and verify confirmed status.
        val sourceRow = dao.getWork(request.sourceWorkId)?.takeIf { it.kind == DistillWorkKind.SELECTION }
            ?: return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillSelectionErrorCodes.WORK_NOT_FOUND))
        val prior = decodeCheckpointInTx(sourceRow)
            ?: return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillSelectionErrorCodes.WORK_NOT_FOUND))
        if (!prior.status.isConfirmedReadyForDistill) {
            return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillSelectionErrorCodes.INVALID_STATE))
        }

        val styleRow = dao.getStyle(prior.styleId)?.takeIf { it.deletedAt == null }
            ?: return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillErrorCodes.STYLE_NOT_FOUND))
        if (request.baseStyleRevision != null && styleRow.revision != request.baseStyleRevision) {
            return TxStartOutcome.Rejected(
                DistillSelectionStartResult.Rejected(
                    errorCode = DistillErrorCodes.STYLE_REVISION_CONFLICT,
                    currentStyleRevision = styleRow.revision,
                ),
            )
        }

        // 3. Guard against a second concurrent active selection on the same style.
        findActiveSelectionConflictInTx(prior.styleId, excludeWorkId = null, currentGen = currentGen)?.let { (code, activeId) ->
            return TxStartOutcome.Rejected(
                DistillSelectionStartResult.Rejected(
                    errorCode = code,
                    activeWorkId = activeId,
                    currentStyleRevision = styleRow.revision,
                ),
            )
        }

        // 4. Load ALL active materials inside transaction and verify exact ordered IDs & revisions.
        val loadedMaterials = loadActiveMaterialsInTx(prior.styleId)
        val currentRefs = loadedMaterials.map { DistillMaterialRef(it.entity.id, it.entity.revision) }
        if (request.materials.isEmpty()) {
            return TxStartOutcome.Rejected(
                DistillSelectionStartResult.Rejected(
                    errorCode = DistillErrorCodes.EMPTY_SOURCE,
                    currentStyleRevision = styleRow.revision,
                    currentMaterials = currentRefs,
                ),
            )
        }
        if (!hasValidDistinctMaterialRefs(request.materials)) {
            return TxStartOutcome.Rejected(
                DistillSelectionStartResult.Rejected(
                    errorCode = DistillErrorCodes.OPERATION_CONFLICT,
                    currentStyleRevision = styleRow.revision,
                    currentMaterials = currentRefs,
                ),
            )
        }
        if (currentRefs != request.materials) {
            return TxStartOutcome.Rejected(
                DistillSelectionStartResult.Rejected(
                    errorCode = DistillErrorCodes.SOURCE_MISMATCH,
                    currentStyleRevision = styleRow.revision,
                    currentMaterials = currentRefs,
                ),
            )
        }

        val distillSelection = request.distillModel ?: prior.distillModel
        val distillRes = DistillGeneration.resolveTarget(settings, requestSelection = distillSelection)
        if (distillRes is DistillModelResolution.Unavailable) {
            return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(distillRes.errorCode, distillModel = distillRes.selectionSnapshot))
        }
        val distillTarget = (distillRes as DistillModelResolution.Ready).target
        val selectorSelection = request.selectorModel ?: prior.selectorModel
        val selectorRes = DistillGeneration.resolveTarget(settings, requestSelection = selectorSelection)
        if (selectorRes is DistillModelResolution.Unavailable) {
            return TxStartOutcome.Rejected(
                DistillSelectionStartResult.Rejected(
                    selectorRes.errorCode,
                    selectorModel = selectorRes.selectionSnapshot,
                    distillModel = distillTarget.selectionSnapshot,
                ),
            )
        }
        val selectorTarget = (selectorRes as DistillModelResolution.Ready).target

        // 5. Compute reusable vs stale sources atomically against fresh transaction rows.
        val loadedById = loadedMaterials.associateBy { it.entity.id }
        val validMaterialIds = HashSet<String>()
        for (frozen in prior.sources) {
            val loaded = loadedById[frozen.materialId] ?: continue
            val liveRow = loaded.entity
            val liveSrc = loaded.source
            val stillValid = liveRow.active &&
                liveRow.revision == frozen.revision &&
                !liveRow.rangesNeedReview &&
                materialStore.resolve(liveSrc.textFile) != null &&
                liveSrc.allowed == frozen.allowed &&
                loaded.excluded == frozen.initialExcluded &&
                (prior.materialMode != MODE_ASSIGNED || liveSrc.blockIds == frozen.blockIds)
            if (stillValid) {
                validMaterialIds.add(frozen.materialId)
            }
        }

        val frozenSources = ArrayList<DistillSelectionFrozenSource>(loadedMaterials.size)
        val newExclusions = ArrayList<DistillSelectionExclusion>()
        val staleSourceIds = HashSet<String>()

        for (loaded in loadedMaterials) {
            val matRow = loaded.entity
            val src = loaded.source
            if (matRow.rangesNeedReview) {
                return TxStartOutcome.Rejected(
                    DistillSelectionStartResult.Rejected(
                        errorCode = DistillErrorCodes.RANGES_NEED_REVIEW,
                        currentStyleRevision = styleRow.revision,
                        currentMaterials = currentRefs,
                    ),
                )
            }
            if (materialStore.resolve(src.textFile) == null) {
                return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillErrorCodes.SOURCE_UNAVAILABLE))
            }
            val currentExcluded = loaded.excluded
            val priorFrozen = prior.sources.firstOrNull { it.materialId == src.materialId }
            val isReusableSource = src.materialId in validMaterialIds && priorFrozen != null
            if (!isReusableSource) staleSourceIds.add(src.materialId)

            frozenSources.add(
                DistillSelectionFrozenSource(
                    materialId = src.materialId,
                    revision = src.revision,
                    title = src.title,
                    textFile = src.textFile,
                    charLength = matRow.charLength,
                    sections = src.sections.stripPreviewsForSnapshot(),
                    blockIds = src.blockIds,
                    allowed = src.allowed,
                    initialExcluded = currentExcluded,
                    focusRanges = if (isReusableSource) priorFrozen!!.focusRanges else emptyList(),
                ),
            )
            for (ex in currentExcluded) {
                newExclusions.add(DistillSelectionExclusion(src.materialId, ex, DistillSelectionExclusionOrigin.INITIAL))
            }
            if (isReusableSource) {
                // Carry forward all prior work exclusions on unchanged sources so rejected/shrunk ranges stay excluded.
                for (ex in prior.exclusions) {
                    if (ex.materialId == src.materialId && ex.origin != DistillSelectionExclusionOrigin.INITIAL) {
                        newExclusions.add(ex)
                    }
                }
            }
        }
        if (frozenSources.all { it.allowed.isEmpty() }) {
            return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillErrorCodes.EMPTY_SELECTION))
        }
        if (prior.materialMode == MODE_ASSIGNED &&
            frozenSources.none {
                it.allowed.isNotEmpty() &&
                    assignedBlockIdsForSource(MODE_ASSIGNED, it.blockIds, prior.frozenJobParams.expectedBlocks).isNotEmpty()
            }
        ) {
            return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillErrorCodes.EMPTY_SELECTION))
        }

        // Carry forward ONLY non-excluded approved candidates and read records of valid sources (scrubbed!).
        val carriedCandidates = prior.candidates
            .filter { it.materialId in validMaterialIds && it.status == DistillSelectionCandidateStatus.APPROVED }
        val carriedReads = prior.readRecords.filter { it.materialId in validMaterialIds }

        var checkpoint = DistillSelectionCheckpoint(
            workId = request.operationId,
            styleId = prior.styleId,
            targetStyleRevision = styleRow.revision,
            restoreGeneration = currentGen,
            processToken = processToken,
            requestFingerprint = fingerprint,
            status = DistillSelectionStatus.RUNNING,
            phase = if (staleSourceIds.isEmpty()) DistillSelectionPhase.FINALIZING else DistillSelectionPhase.SEARCHING,
            reviewMode = request.reviewMode ?: prior.reviewMode,
            materialMode = prior.materialMode,
            generalQuery = prior.generalQuery,
            blockQueries = prior.blockQueries,
            selectorModel = selectorTarget.selectionSnapshot,
            distillModel = distillTarget.selectionSnapshot,
            autoHandoff = request.autoHandoff,
            nextCandidateNumber = prior.nextCandidateNumber,
            nextRoundIndex = 0,
            sources = frozenSources,
            frozenJobParams = prior.frozenJobParams,
            candidates = carriedCandidates,
            exclusions = newExclusions,
            readRecords = carriedReads,
            downstreamOperationId = "sel-handoff-${request.operationId}",
            createdAt = now,
            updatedAt = now,
        )
        // Re-scrub carried candidates & read records against all exclusions.
        checkpoint = applyExclusions(checkpoint, emptyList())

        if (staleSourceIds.isNotEmpty()) {
            checkpoint = planSearchRoundsForQueries(
                checkpoint = checkpoint,
                generalQuery = checkpoint.generalQuery,
                blockQueries = checkpoint.blockQueries,
                origin = DistillSelectionCandidateOrigin.SEARCH,
                requestedByDistill = false,
                maxInputTokens = computeSearchBudget(selectorTarget),
                restrictToMaterialIds = staleSourceIds,
            ) ?: return TxStartOutcome.Rejected(DistillSelectionStartResult.Rejected(DistillErrorCodes.SOURCE_UNAVAILABLE))
        }

        val seq = saveCheckpointInTx(existingRow = null, checkpoint = checkpoint, now = now)
        return TxStartOutcome.Created(checkpoint, seq)
    }

    private suspend fun findActiveSelectionConflictInTx(
        styleId: String,
        excludeWorkId: String?,
        currentGen: String,
    ): Pair<String, String>? {
        for (existing in dao.listWorkByKind(styleId, DistillWorkKind.SELECTION)) {
            if (existing.id == excludeWorkId) continue
            val rowActive = existing.status.lowercase(Locale.ROOT) in ACTIVE_WORK_STATUSES
            val cp = decodeCheckpointInTx(existing)
            if (rowActive || cp?.status?.isActive == true) {
                val code = if (existing.restoreGeneration != currentGen || (cp != null && cp.restoreGeneration != currentGen)) {
                    DistillErrorCodes.RESTORE_GENERATION_CHANGED
                } else {
                    DistillSelectionErrorCodes.SELECTION_ALREADY_ACTIVE
                }
                return code to existing.id
            }
        }
        val shard = shardForStyle(styleId)
        shard.activeRuns.values.firstOrNull {
            it.styleId == styleId && it.workId != excludeWorkId && it.restoreGeneration == currentGen
        }?.let { return DistillSelectionErrorCodes.SELECTION_ALREADY_ACTIVE to it.workId }
        shard.activeHandoffs.values.firstOrNull {
            it.styleId == styleId && it.workId != excludeWorkId && it.restoreGeneration == currentGen
        }?.let { return DistillSelectionErrorCodes.SELECTION_ALREADY_ACTIVE to it.workId }
        return null
    }

    private suspend fun loadActiveMaterialsInTx(styleId: String): List<LoadedTxMaterial> {
        val rows = dao.listActiveMaterials(styleId)
        return rows.map { row ->
            val sections = dao.listMaterialSections(row.id).map { it.section }
            val excluded = decodeExcluded(row.excludedJson)
            val sampling = DistillEntityCodec.decodeSampling(row.samplingJson)
            val blockIds = DistillEntityCodec.decodeStringList(row.blockIdsJson)
            val selected = DistillMaterialService.selectedRanges(sections)
            val allowed = if (row.rangesNeedReview) {
                emptyList()
            } else {
                allowedRangesOnFileInTx(row.textFile, sections, excluded, row.charLength)
            }
            val hasSkippedBodySection = sections.any { !it.selected && !it.supplement && it.end > it.start }
            val source = DistillMaterialSource(
                materialId = row.id,
                revision = row.revision,
                title = row.title,
                text = null,
                isExcerpt = row.rangesNeedReview || hasSkippedBodySection || allowed != selected,
                textFile = row.textFile,
                sections = sections,
                ranges = allowed,
                blockIds = blockIds,
                allowed = allowed,
                sampling = sampling,
                rangesNeedReview = row.rangesNeedReview,
            )
            LoadedTxMaterial(entity = row, source = source, excluded = excluded)
        }
    }

    private fun allowedRangesOnFileInTx(
        textFile: String,
        sections: List<DistillMaterialSection>,
        excluded: List<DistillTextRange>,
        charLength: Int,
    ): List<DistillTextRange> {
        val selected = DistillMaterialService.selectedRanges(sections)
        if (selected.isEmpty() || charLength <= 0) return emptyList()
        return materialStore.withSurrogateSnapper(textFile) { snap ->
            val snappedSelected = DistillMaterialService.normalizeRanges(
                selected.mapNotNull { r ->
                    val s = snap(r.start.coerceIn(0, charLength), true).coerceIn(0, charLength)
                    val e = snap(r.end.coerceIn(0, charLength), false).coerceIn(0, charLength)
                    if (e > s) DistillTextRange(s, e) else null
                },
            )
            val snappedExcluded = DistillMaterialService.normalizeRanges(
                excluded.mapNotNull { r ->
                    val lo = minOf(r.start, r.end).coerceIn(0, charLength)
                    val hi = maxOf(r.start, r.end).coerceIn(lo, charLength)
                    if (hi <= lo) return@mapNotNull null
                    val s = snap(lo, false).coerceIn(0, charLength)
                    val e = snap(hi, true).coerceIn(0, charLength)
                    if (e > s) DistillTextRange(s, e) else null
                },
            )
            DistillMaterialService.subtractRanges(snappedSelected, snappedExcluded)
        }
    }

    private fun hasValidDistinctMaterialRefs(refs: List<DistillMaterialRef>): Boolean {
        val seen = HashSet<String>(refs.size)
        return refs.all { it.id.isNotBlank() && it.revision >= 1L && seen.add(it.id) }
    }

    // ---- Planning, candidate ingestion, review & exclusion scrubbing ----

    private fun planSearchRoundsForQueries(
        checkpoint: DistillSelectionCheckpoint,
        generalQuery: String,
        blockQueries: Map<String, String>,
        origin: DistillSelectionCandidateOrigin,
        requestedByDistill: Boolean,
        maxInputTokens: Int,
        restrictToMaterialIds: Set<String>? = null,
    ): DistillSelectionCheckpoint? {
        var next = checkpoint
        val targetSources = next.sources.filter { restrictToMaterialIds == null || it.materialId in restrictToMaterialIds }
        val newRounds = ArrayList<DistillSelectionSearchRound>()
        val newBatches = ArrayList<DistillSelectionSearchBatch>()
        val newKeys = ArrayList<String>()

        fun addRound(blockId: String?, query: String, eligibleSources: List<DistillSelectionFrozenSource>): Boolean {
            val trimmed = query.trim()
            if (trimmed.isEmpty() || eligibleSources.isEmpty()) return true
            val roundIndex = next.nextRoundIndex
            val roundBatches = ArrayList<DistillSelectionSearchBatch>()
            for (src in eligibleSources) {
                val allowed = DistillSelectionProtocol.effectiveAllowed(src, next.exclusions)
                if (allowed.isEmpty()) continue
                val segs = DistillSelectionProtocol.segmentAllowedRanges(src, allowed, materialStore) ?: return false
                roundBatches.addAll(
                    DistillSelectionProtocol.packSearchBatches(
                        roundIndex = roundIndex,
                        materialId = src.materialId,
                        blockId = blockId,
                        query = trimmed,
                        segments = segs,
                        maxInputTokens = maxInputTokens,
                    ),
                )
            }
            if (roundBatches.isNotEmpty()) {
                newRounds.add(
                    DistillSelectionSearchRound(
                        roundIndex = roundIndex,
                        origin = origin,
                        blockId = blockId,
                        query = trimmed,
                        requestedByDistill = requestedByDistill,
                    ),
                )
                newBatches.addAll(roundBatches)
                newKeys.add(searchDedupKey(blockId, trimmed))
                next = next.copy(nextRoundIndex = roundIndex + 1)
            }
            return true
        }

        if (next.materialMode == MODE_ASSIGNED) {
            val expectedBlocks = next.frozenJobParams.expectedBlocks
            val targetBlockIds = expectedBlocks.map { it.blockId }
                .ifEmpty { targetSources.flatMap { it.blockIds }.distinct() }
            for (bid in targetBlockIds) {
                val assignedSources = targetSources.filter {
                    bid in assignedBlockIdsForSource(MODE_ASSIGNED, it.blockIds, expectedBlocks)
                }
                if (assignedSources.isEmpty()) continue
                val specificQuery = blockQueries[bid].orEmpty().trim()
                val effectiveQuery = when {
                    generalQuery.isNotBlank() && specificQuery.isNotBlank() -> "$generalQuery\n$specificQuery"
                    specificQuery.isNotBlank() -> specificQuery
                    else -> generalQuery
                }
                if (!addRound(bid, effectiveQuery, assignedSources)) return null
            }
        } else {
            val allowedBlockIds = next.frozenJobParams.expectedBlocks.mapTo(HashSet()) { it.blockId }
            if (generalQuery.isNotBlank()) {
                if (!addRound(null, generalQuery, targetSources)) return null
            }
            for ((bid, q) in blockQueries) {
                if (q.isNotBlank() && (allowedBlockIds.isEmpty() || bid in allowedBlockIds)) {
                    if (!addRound(bid, q, targetSources)) return null
                }
            }
        }

        return next.copy(
            searchRounds = next.searchRounds + newRounds,
            searchBatches = next.searchBatches + newBatches,
            executedSearchKeys = (next.executedSearchKeys + newKeys).distinct(),
        )
    }

    private fun planSingleFollowupSearch(
        checkpoint: DistillSelectionCheckpoint,
        blockId: String?,
        query: String,
        maxInputTokens: Int,
    ): DistillSelectionCheckpoint? {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) return checkpoint

        if (checkpoint.materialMode == MODE_ASSIGNED) {
            val expectedBlocks = checkpoint.frozenJobParams.expectedBlocks
            val targetBlockIds = expectedBlocks.map { it.blockId }
                .ifEmpty { checkpoint.sources.flatMap { it.blockIds }.distinct() }
            val candidateBlockIds = if (blockId != null) {
                if (targetBlockIds.isNotEmpty() && blockId !in targetBlockIds) return checkpoint
                listOf(blockId)
            } else {
                // Never create a null-block follow-up in assigned mode; scope separately to each assigned block.
                targetBlockIds
            }

            var next = checkpoint
            val addedRounds = ArrayList<DistillSelectionSearchRound>()
            val addedBatches = ArrayList<DistillSelectionSearchBatch>()
            val addedKeys = ArrayList<String>()
            val existingKeys = checkpoint.executedSearchKeys.toMutableSet()

            for (bid in candidateBlockIds) {
                val perBlockKey = searchDedupKey(bid, trimmed)
                if (perBlockKey in existingKeys) continue
                val eligible = checkpoint.sources.filter {
                    bid in assignedBlockIdsForSource(MODE_ASSIGNED, it.blockIds, expectedBlocks)
                }
                if (eligible.isEmpty()) continue
                val roundIndex = next.nextRoundIndex
                val batches = ArrayList<DistillSelectionSearchBatch>()
                for (src in eligible) {
                    val allowed = DistillSelectionProtocol.effectiveAllowed(src, checkpoint.exclusions)
                    if (allowed.isEmpty()) continue
                    val segs = DistillSelectionProtocol.segmentAllowedRanges(src, allowed, materialStore) ?: return null
                    batches.addAll(
                        DistillSelectionProtocol.packSearchBatches(
                            roundIndex = roundIndex,
                            materialId = src.materialId,
                            blockId = bid,
                            query = trimmed,
                            segments = segs,
                            maxInputTokens = maxInputTokens,
                        ),
                    )
                }
                if (batches.isNotEmpty()) {
                    addedRounds.add(
                        DistillSelectionSearchRound(
                            roundIndex = roundIndex,
                            origin = DistillSelectionCandidateOrigin.FOLLOWUP_SEARCH,
                            blockId = bid,
                            query = trimmed,
                            requestedByDistill = true,
                        ),
                    )
                    addedBatches.addAll(batches)
                    addedKeys.add(perBlockKey)
                    existingKeys.add(perBlockKey)
                    next = next.copy(nextRoundIndex = roundIndex + 1)
                }
            }
            if (blockId == null) {
                addedKeys.add(searchDedupKey(null, trimmed))
            }
            return if (addedBatches.isEmpty()) {
                checkpoint.copy(executedSearchKeys = (checkpoint.executedSearchKeys + addedKeys).distinct())
            } else {
                next.copy(
                    searchRounds = next.searchRounds + addedRounds,
                    searchBatches = next.searchBatches + addedBatches,
                    executedSearchKeys = (next.executedSearchKeys + addedKeys).distinct(),
                )
            }
        }

        val eligible = checkpoint.sources
        if (eligible.isEmpty()) return checkpoint

        val roundIndex = checkpoint.nextRoundIndex
        val batches = ArrayList<DistillSelectionSearchBatch>()
        for (src in eligible) {
            val allowed = DistillSelectionProtocol.effectiveAllowed(src, checkpoint.exclusions)
            if (allowed.isEmpty()) continue
            val segs = DistillSelectionProtocol.segmentAllowedRanges(src, allowed, materialStore) ?: return null
            batches.addAll(
                DistillSelectionProtocol.packSearchBatches(
                    roundIndex = roundIndex,
                    materialId = src.materialId,
                    blockId = blockId,
                    query = trimmed,
                    segments = segs,
                    maxInputTokens = maxInputTokens,
                ),
            )
        }
        val key = searchDedupKey(blockId, trimmed)
        if (batches.isEmpty()) {
            return checkpoint.copy(executedSearchKeys = (checkpoint.executedSearchKeys + key).distinct())
        }
        return checkpoint.copy(
            nextRoundIndex = roundIndex + 1,
            searchRounds = checkpoint.searchRounds + DistillSelectionSearchRound(
                roundIndex = roundIndex,
                origin = DistillSelectionCandidateOrigin.FOLLOWUP_SEARCH,
                blockId = blockId,
                query = trimmed,
                requestedByDistill = true,
            ),
            searchBatches = checkpoint.searchBatches + batches,
            executedSearchKeys = (checkpoint.executedSearchKeys + key).distinct(),
        )
    }

    /**
     * Ingests validated selector hits:
     * - Clips against `allowed - exclusions` (automatically splitting hits that bridge an exclusion gap).
     * - Merges hits fully covered by already-approved same-purpose candidates without re-review.
     * - Merges overlapping same-status same-purpose candidates while preserving distinct reasons.
     */
    internal fun ingestSearchHits(
        checkpoint: DistillSelectionCheckpoint,
        source: DistillSelectionFrozenSource,
        blockId: String?,
        roundIndex: Int,
        origin: DistillSelectionCandidateOrigin,
        hits: List<SelectorHitSpec>,
        segments: List<DistillSelectionSegmentRef>,
    ): Pair<DistillSelectionCheckpoint, Int> = ingestSelectionSearchHits(
        checkpoint = checkpoint,
        source = source,
        blockId = blockId,
        roundIndex = roundIndex,
        origin = origin,
        hits = hits,
        segments = segments,
    )

    private fun mergeHitMetadata(
        existing: DistillSelectionCandidate,
        description: String,
        reason: String,
    ): DistillSelectionCandidate {
        val nextReasons = buildList {
            addAll(existing.reasons)
            if (reason.isNotBlank() && reason !in existing.reasons) add(reason)
        }
        val nextDesc = when {
            existing.description.isBlank() -> description
            description.isBlank() || description in existing.description -> existing.description
            else -> "${existing.description} / $description"
        }
        return existing.copy(description = nextDesc, reasons = nextReasons)
    }

    private sealed interface ReviewApplyResult {
        data class Success(val checkpoint: DistillSelectionCheckpoint) : ReviewApplyResult
        data class Error(val errorCode: String) : ReviewApplyResult
    }

    private fun applyReviewAction(
        initial: DistillSelectionCheckpoint,
        action: DistillSelectionReviewAction,
        now: Long,
    ): ReviewApplyResult {
        var checkpoint = initial
        val sourceById = checkpoint.sources.associateBy { it.materialId }
        val newExclusions = ArrayList<DistillSelectionExclusion>()
        val splitSiblingsByOriginalId = HashMap<String, MutableList<String>>()
        val adjustedApprovedExpandIds = HashSet<String>()
        val newlyFocusedIds = HashSet<String>()

        fun expandWithSplitSiblings(ids: List<String>): Set<String> = buildSet(ids.size) {
            for (id in ids) {
                add(id)
                splitSiblingsByOriginalId[id]?.let(::addAll)
            }
        }

        // 1. Apply boundary adjustments; trimmed-off portions become work exclusions so expand-read never resurrects them.
        if (action.adjustments.isNotEmpty()) {
            val candidates = checkpoint.candidates.toMutableList()
            for (adj in action.adjustments) {
                val idx = candidates.indexOfFirst { it.id == adj.candidateId }
                if (idx < 0) return ReviewApplyResult.Error(DistillSelectionErrorCodes.CANDIDATE_NOT_FOUND)
                val old = candidates[idx]
                if (old.status == DistillSelectionCandidateStatus.EXCLUDED) {
                    return ReviewApplyResult.Error(DistillSelectionErrorCodes.INVALID_STATE)
                }
                val source = sourceById[old.materialId] ?: return ReviewApplyResult.Error(DistillErrorCodes.SOURCE_UNAVAILABLE)
                val requested = DistillTextRange(adj.start, adj.end).normalized()
                if (requested.isEmpty) {
                    return ReviewApplyResult.Error(DistillSelectionErrorCodes.RANGE_OUTSIDE_ALLOWED)
                }
                val clipped = DistillSelectionProtocol.clampToAuthorized(
                    listOf(requested),
                    source,
                    checkpoint.exclusions + newExclusions,
                )
                if (clipped.isEmpty()) {
                    return ReviewApplyResult.Error(DistillSelectionErrorCodes.RANGE_OUTSIDE_ALLOWED)
                }
                // Any portion shrunk away from the old range is permanently excluded for this work.
                val shrunkOut = DistillMaterialService.subtractRanges(listOf(old.range), clipped)
                for (trimmed in shrunkOut) {
                    newExclusions.add(
                        DistillSelectionExclusion(
                            materialId = old.materialId,
                            range = trimmed,
                            origin = DistillSelectionExclusionOrigin.SHRUNK,
                        ),
                    )
                }
                val primary = clipped.first()
                val (secIdx, secTitle) = DistillSelectionProtocol.sectionForOffset(source.sections, primary.start)
                // If any part was shrunk out, scrub old description/reasons so excluded text never leaks through summaries.
                val scrubbed = shrunkOut.isNotEmpty()
                candidates[idx] = old.copy(
                    range = primary,
                    charLength = primary.length,
                    sectionIndex = secIdx,
                    sectionTitle = secTitle,
                    description = if (scrubbed) "" else old.description,
                    reasons = if (scrubbed) emptyList() else old.reasons,
                )
                if (old.origin == DistillSelectionCandidateOrigin.EXPAND && old.status == DistillSelectionCandidateStatus.APPROVED) {
                    adjustedApprovedExpandIds.add(old.id)
                }
                // If adjustment spanned across a gap, add remaining contiguous parts as sibling candidates.
                var nextNum = checkpoint.nextCandidateNumber
                for (extra in clipped.drop(1)) {
                    val (eIdx, eTitle) = DistillSelectionProtocol.sectionForOffset(source.sections, extra.start)
                    val siblingId = "c${nextNum++}"
                    splitSiblingsByOriginalId.getOrPut(old.id) { ArrayList() }.add(siblingId)
                    candidates.add(
                        old.copy(
                            id = siblingId,
                            range = extra,
                            charLength = extra.length,
                            sectionIndex = eIdx,
                            sectionTitle = eTitle,
                            description = "",
                            reasons = emptyList(),
                        ),
                    )
                    if (old.origin == DistillSelectionCandidateOrigin.EXPAND && old.status == DistillSelectionCandidateStatus.APPROVED) {
                        adjustedApprovedExpandIds.add(siblingId)
                    }
                }
                checkpoint = checkpoint.copy(nextCandidateNumber = nextNum)
            }
            checkpoint = checkpoint.copy(candidates = candidates)
        }

        // 2. Apply explicit exclusions.
        if (action.excludeIds.isNotEmpty()) {
            val excludeSet = expandWithSplitSiblings(action.excludeIds)
            val updated = checkpoint.candidates.map { c ->
                if (c.id in excludeSet) {
                    newExclusions.add(
                        DistillSelectionExclusion(
                            materialId = c.materialId,
                            range = c.range,
                            origin = DistillSelectionExclusionOrigin.REJECTED,
                        ),
                    )
                    c.copy(status = DistillSelectionCandidateStatus.EXCLUDED, isFocus = false)
                } else {
                    c
                }
            }
            checkpoint = checkpoint.copy(candidates = updated)
        }

        // 3. Apply focus toggles.
        if (action.focusIds.isNotEmpty() || action.unfocusIds.isNotEmpty()) {
            val focusSet = expandWithSplitSiblings(action.focusIds)
            val unfocusSet = expandWithSplitSiblings(action.unfocusIds)
            checkpoint = checkpoint.copy(
                candidates = checkpoint.candidates.map { c ->
                    when {
                        c.status == DistillSelectionCandidateStatus.EXCLUDED -> c
                        c.id in focusSet -> {
                            newlyFocusedIds.add(c.id)
                            c.copy(isFocus = true)
                        }
                        c.id in unfocusSet -> c.copy(isFocus = false)
                        else -> c
                    }
                },
            )
        }

        // 4. Scrub all surviving candidates, focus ranges, read records, and pending deliveries with new exclusions.
        if (newExclusions.isNotEmpty()) {
            checkpoint = applyExclusions(checkpoint, newExclusions)
        }

        // 5. Apply manual additions (bounded by allowed minus exclusions).
        if (action.manualAdditions.isNotEmpty()) {
            val manualRes = applyManualAdditions(checkpoint, action.manualAdditions)
            if (manualRes is ReviewApplyResult.Error) return manualRes
            checkpoint = (manualRes as ReviewApplyResult.Success).checkpoint
        }

        // 6. Approve items if confirming or explicitly approving IDs; queue approved EXPAND & newly focused passages for delivery.
        val approveSet = action.approveIds?.let { expandWithSplitSiblings(it) }
        val passagesToDeliver = ArrayList<DistillSelectionCandidate>()
        if (approveSet != null || action.confirmAndContinue) {
            checkpoint = checkpoint.copy(
                candidates = checkpoint.candidates.map { c ->
                    if (c.status == DistillSelectionCandidateStatus.PENDING_REVIEW) {
                        if (approveSet == null || c.id in approveSet) {
                            val approved = c.copy(status = DistillSelectionCandidateStatus.APPROVED)
                            if (approved.origin == DistillSelectionCandidateOrigin.EXPAND || approved.isFocus) {
                                passagesToDeliver.add(approved)
                            }
                            approved
                        } else {
                            c
                        }
                    } else {
                        c
                    }
                },
            )
        }
        if (adjustedApprovedExpandIds.isNotEmpty() || newlyFocusedIds.isNotEmpty()) {
            for (c in checkpoint.candidates) {
                if (c.status == DistillSelectionCandidateStatus.APPROVED &&
                    (c.id in adjustedApprovedExpandIds || (c.id in newlyFocusedIds && c.isFocus))
                ) {
                    passagesToDeliver.add(c)
                }
            }
        }
        if (passagesToDeliver.isNotEmpty()) {
            val deliveries = passagesToDeliver.map { c ->
                DistillSelectionPendingDelivery(
                    materialId = c.materialId,
                    blockId = c.blockId,
                    candidateIds = listOf(c.id),
                    ranges = listOf(c.range),
                    isFocus = c.isFocus,
                )
            }
            val (mergedDeliveries, _) = enqueuePendingDeliveries(
                existing = checkpoint.pendingDeliveries,
                additions = deliveries,
                checkpoint = checkpoint,
            )
            checkpoint = checkpoint.copy(pendingDeliveries = mergedDeliveries)
        }

        // 7. Optional switch to AUTO for future rounds (never reverses existing exclusions).
        if (action.switchToAuto) {
            checkpoint = checkpoint.copy(reviewMode = DistillSelectionReviewMode.AUTO)
        }

        return ReviewApplyResult.Success(checkpoint.copy(updatedAt = now))
    }

    private fun applyManualAdditions(
        initial: DistillSelectionCheckpoint,
        additions: List<DistillSelectionManualAdd>,
    ): ReviewApplyResult {
        val sourceById = initial.sources.associateBy { it.materialId }
        val isAssigned = initial.materialMode == MODE_ASSIGNED
        val expectedBlocks = initial.frozenJobParams.expectedBlocks
        val candidates = initial.candidates.toMutableList()
        var nextNum = initial.nextCandidateNumber
        val addedFocusDeliveries = ArrayList<DistillSelectionPendingDelivery>()

        for (add in additions) {
            val source = sourceById[add.materialId]
                ?: return ReviewApplyResult.Error(DistillErrorCodes.SOURCE_MISMATCH)
            val requestedBlockId = add.blockId?.takeIf { it.isNotBlank() }
            val targetBlockIds: List<String?> = if (isAssigned) {
                val assigned = assignedBlockIdsForSource(MODE_ASSIGNED, source.blockIds, expectedBlocks)
                if (assigned.isEmpty()) {
                    return ReviewApplyResult.Error(DistillSelectionErrorCodes.RANGE_OUTSIDE_ALLOWED)
                }
                if (requestedBlockId != null) {
                    if (requestedBlockId !in assigned) {
                        return ReviewApplyResult.Error(DistillSelectionErrorCodes.RANGE_OUTSIDE_ALLOWED)
                    }
                    listOf(requestedBlockId)
                } else {
                    // Never attach null-block manual additions in assigned mode; scope strictly to this book's assigned blocks.
                    assigned
                }
            } else {
                listOf(requestedBlockId)
            }
            val raw = DistillTextRange(add.start, add.end).normalized()
            if (raw.isEmpty) return ReviewApplyResult.Error(DistillSelectionErrorCodes.RANGE_OUTSIDE_ALLOWED)
            val clipped = DistillSelectionProtocol.clampToAuthorized(listOf(raw), source, initial.exclusions)
            if (clipped.isEmpty()) return ReviewApplyResult.Error(DistillSelectionErrorCodes.RANGE_OUTSIDE_ALLOWED)

            for (bid in targetBlockIds) {
                for (part in clipped) {
                    val (secIdx, secTitle) = DistillSelectionProtocol.sectionForOffset(source.sections, part.start)
                    val id = "c${nextNum++}"
                    candidates.add(
                        DistillSelectionCandidate(
                            id = id,
                            materialId = source.materialId,
                            materialTitle = source.title,
                            blockId = bid,
                            sectionIndex = secIdx,
                            sectionTitle = secTitle,
                            range = part,
                            charLength = part.length,
                            description = add.note.trim(),
                            reasons = listOfNotNull(add.note.trim().takeIf { it.isNotBlank() }),
                            origin = DistillSelectionCandidateOrigin.MANUAL_ADDED,
                            status = DistillSelectionCandidateStatus.APPROVED,
                            isFocus = add.isFocus,
                            roundIndex = (initial.nextRoundIndex - 1).coerceAtLeast(0),
                        ),
                    )
                    if (add.isFocus) {
                        addedFocusDeliveries.add(
                            DistillSelectionPendingDelivery(
                                materialId = source.materialId,
                                blockId = bid,
                                candidateIds = listOf(id),
                                ranges = listOf(part),
                                isFocus = true,
                            ),
                        )
                    }
                }
            }
        }
        val (mergedDeliveries, _) = enqueuePendingDeliveries(
            existing = initial.pendingDeliveries,
            additions = addedFocusDeliveries,
            checkpoint = initial,
        )
        return ReviewApplyResult.Success(
            initial.copy(
                candidates = candidates,
                nextCandidateNumber = nextNum,
                pendingDeliveries = mergedDeliveries,
            ),
        )
    }

    /**
     * Enforces the strict anti-leak invariant: whenever exclusions are added or re-applied,
     * every surviving candidate, focus range, read record, pending delivery, and final range is
     * re-clipped, and any candidate whose range was partially clipped has its old description and
     * reasons scrubbed so excluded text can never leak via summaries or old context.
     */
    private fun applyExclusions(
        checkpoint: DistillSelectionCheckpoint,
        added: List<DistillSelectionExclusion>,
    ): DistillSelectionCheckpoint {
        val allExclusions = checkpoint.exclusions + added
        val sourceById = checkpoint.sources.associateBy { it.materialId }
        val updatedSources = checkpoint.sources.map { src ->
            src.copy(focusRanges = DistillSelectionProtocol.clampToAuthorized(src.focusRanges, src, allExclusions))
        }

        val updatedCandidates = ArrayList<DistillSelectionCandidate>(checkpoint.candidates.size)
        var nextNum = checkpoint.nextCandidateNumber
        for (c in checkpoint.candidates) {
            if (c.status == DistillSelectionCandidateStatus.EXCLUDED) {
                updatedCandidates.add(c)
                continue
            }
            val src = sourceById[c.materialId] ?: continue
            val clipped = DistillSelectionProtocol.clampToAuthorized(listOf(c.range), src, allExclusions)
            if (clipped.isEmpty()) {
                updatedCandidates.add(c.copy(status = DistillSelectionCandidateStatus.EXCLUDED, isFocus = false))
            } else if (clipped.size == 1 && clipped.single() == c.range) {
                updatedCandidates.add(c)
            } else {
                // Partially overlapped an exclusion: split & scrub old description/reasons to prevent summary leakage.
                clipped.forEachIndexed { idx, part ->
                    val (secIdx, secTitle) = DistillSelectionProtocol.sectionForOffset(src.sections, part.start)
                    updatedCandidates.add(
                        c.copy(
                            id = if (idx == 0) c.id else "c${nextNum++}",
                            range = part,
                            charLength = part.length,
                            sectionIndex = secIdx,
                            sectionTitle = secTitle,
                            description = "",
                            reasons = emptyList(),
                        ),
                    )
                }
            }
        }

        val updatedReads = checkpoint.readRecords.mapNotNull { rec ->
            val src = sourceById[rec.materialId] ?: return@mapNotNull null
            val clipped = DistillSelectionProtocol.clampToAuthorized(rec.ranges, src, allExclusions)
            if (clipped.isEmpty()) null else rec.copy(ranges = clipped, charLength = DistillSelectionProtocol.totalChars(clipped))
        }

        val updatedDeliveries = checkpoint.pendingDeliveries.mapNotNull { del ->
            val src = sourceById[del.materialId] ?: return@mapNotNull null
            val clipped = DistillSelectionProtocol.clampToAuthorized(del.ranges, src, allExclusions)
            if (clipped.isEmpty()) null else del.copy(ranges = clipped)
        }

        return checkpoint.copy(
            sources = updatedSources,
            exclusions = allExclusions,
            candidates = updatedCandidates,
            nextCandidateNumber = nextNum,
            readRecords = updatedReads,
            pendingDeliveries = updatedDeliveries,
            finalRanges = emptyList(),
        )
    }

    private fun ensureFocusCandidatesMaterialized(checkpoint: DistillSelectionCheckpoint): DistillSelectionCheckpoint {
        val candidates = checkpoint.candidates.toMutableList()
        var nextNum = checkpoint.nextCandidateNumber
        var changed = false
        val isAssigned = checkpoint.materialMode == MODE_ASSIGNED
        val expectedBlocks = checkpoint.frozenJobParams.expectedBlocks

        for (src in checkpoint.sources) {
            val targetBlockIds: List<String?> = if (isAssigned) {
                val assigned = assignedBlockIdsForSource(MODE_ASSIGNED, src.blockIds, expectedBlocks)
                if (assigned.isEmpty()) continue
                // Never materialize null-block focus candidates in assigned mode.
                assigned
            } else {
                listOf(null)
            }
            val authorizedFocus = DistillSelectionProtocol.clampToAuthorized(src.focusRanges, src, checkpoint.exclusions)
            if (authorizedFocus.isEmpty()) continue

            for (bid in targetBlockIds) {
                val existingFocusRanges = DistillSelectionProtocol.normalizeUnion(
                    candidates
                        .filter {
                            it.materialId == src.materialId &&
                                it.blockId == bid &&
                                it.status == DistillSelectionCandidateStatus.APPROVED &&
                                it.isFocus
                        }
                        .map { it.range },
                )
                val missing = DistillMaterialService.subtractRanges(authorizedFocus, existingFocusRanges)
                for (part in missing) {
                    val (secIdx, secTitle) = DistillSelectionProtocol.sectionForOffset(src.sections, part.start)
                    candidates.add(
                        DistillSelectionCandidate(
                            id = "c${nextNum++}",
                            materialId = src.materialId,
                            materialTitle = src.title,
                            blockId = bid,
                            sectionIndex = secIdx,
                            sectionTitle = secTitle,
                            range = part,
                            charLength = part.length,
                            description = "用户指定重点",
                            reasons = listOf("用户显式手选重点"),
                            origin = DistillSelectionCandidateOrigin.MANUAL_FOCUS,
                            status = DistillSelectionCandidateStatus.APPROVED,
                            isFocus = true,
                            roundIndex = 0,
                        ),
                    )
                    changed = true
                }
            }
        }
        return if (changed) checkpoint.copy(candidates = candidates, nextCandidateNumber = nextNum) else checkpoint
    }

    private fun addExpandCandidates(
        checkpoint: DistillSelectionCheckpoint,
        source: DistillSelectionFrozenSource,
        parent: DistillSelectionCandidate,
        ranges: List<DistillTextRange>,
        status: DistillSelectionCandidateStatus,
    ): DistillSelectionCheckpoint {
        val candidates = checkpoint.candidates.toMutableList()
        var nextNum = checkpoint.nextCandidateNumber
        for (part in ranges) {
            val (secIdx, secTitle) = DistillSelectionProtocol.sectionForOffset(source.sections, part.start)
            candidates.add(
                DistillSelectionCandidate(
                    id = "c${nextNum++}",
                    materialId = source.materialId,
                    materialTitle = source.title,
                    blockId = parent.blockId,
                    sectionIndex = secIdx,
                    sectionTitle = secTitle,
                    range = part,
                    charLength = part.length,
                    description = "扩读自 ${parent.id}",
                    reasons = listOf("提炼模型扩读前后文"),
                    origin = DistillSelectionCandidateOrigin.EXPAND,
                    status = status,
                    isFocus = parent.isFocus,
                    roundIndex = (checkpoint.nextRoundIndex - 1).coerceAtLeast(0),
                ),
            )
        }
        return checkpoint.copy(candidates = candidates, nextCandidateNumber = nextNum)
    }

    private fun buildFocusPendingDeliveries(checkpoint: DistillSelectionCheckpoint): List<DistillSelectionPendingDelivery> {
        val sourceById = checkpoint.sources.associateBy { it.materialId }
        val alreadyReadByKey = checkpoint.readRecords
            .groupBy { it.materialId to it.blockId }
            .mapValues { (_, list) -> DistillSelectionProtocol.normalizeUnion(list.flatMap { it.ranges }) }

        return checkpoint.candidates
            .filter { it.status == DistillSelectionCandidateStatus.APPROVED && it.isFocus }
            .mapNotNull { c ->
                val src = sourceById[c.materialId] ?: return@mapNotNull null
                if (!isAuthorizedPurpose(checkpoint, src, c.blockId)) return@mapNotNull null
                val alreadyRead = alreadyReadByKey[c.materialId to c.blockId].orEmpty()
                val unread = DistillMaterialService.subtractRanges(listOf(c.range), alreadyRead)
                if (unread.isEmpty()) null else DistillSelectionPendingDelivery(
                    materialId = c.materialId,
                    blockId = c.blockId,
                    candidateIds = listOf(c.id),
                    ranges = unread,
                    isFocus = true,
                )
            }
    }

    private fun enqueuePendingDeliveries(
        existing: List<DistillSelectionPendingDelivery>,
        additions: List<DistillSelectionPendingDelivery>,
        checkpoint: DistillSelectionCheckpoint,
        prepend: Boolean = false,
    ): Pair<List<DistillSelectionPendingDelivery>, Boolean> {
        if (additions.isEmpty()) return existing to false
        val sourceById = checkpoint.sources.associateBy { it.materialId }
        val alreadyReadByKey = checkpoint.readRecords
            .groupBy { it.materialId to it.blockId }
            .mapValues { (_, list) -> DistillSelectionProtocol.normalizeUnion(list.flatMap { it.ranges }) }

        val merged = existing.toMutableList()
        val queuedByKey = merged
            .groupBy { it.materialId to it.blockId }
            .mapValuesTo(HashMap()) { (_, list) -> DistillSelectionProtocol.normalizeUnion(list.flatMap { it.ranges }) }

        var addedAny = false
        val toPrepend = ArrayList<DistillSelectionPendingDelivery>()

        for (raw in additions) {
            val src = sourceById[raw.materialId] ?: continue
            if (!isAuthorizedPurpose(checkpoint, src, raw.blockId)) continue
            val authorized = DistillSelectionProtocol.clampToAuthorized(raw.ranges, src, checkpoint.exclusions)
            if (authorized.isEmpty()) continue

            val key = raw.materialId to raw.blockId
            val afterRead = DistillMaterialService.subtractRanges(authorized, alreadyReadByKey[key].orEmpty())
            if (afterRead.isEmpty()) continue

            val alreadyQueued = queuedByKey[key].orEmpty()
            val brandNew = DistillMaterialService.subtractRanges(afterRead, alreadyQueued)
            if (brandNew.isEmpty()) continue

            addedAny = true
            queuedByKey[key] = DistillSelectionProtocol.normalizeUnion(alreadyQueued + brandNew)

            val existingIdx = merged.indexOfFirst { it.materialId == raw.materialId && it.blockId == raw.blockId }
            if (existingIdx >= 0) {
                val prev = merged[existingIdx]
                merged[existingIdx] = prev.copy(
                    candidateIds = (prev.candidateIds + raw.candidateIds).distinct(),
                    ranges = DistillSelectionProtocol.normalizeUnion(prev.ranges + brandNew),
                    isFocus = prev.isFocus || raw.isFocus,
                )
            } else {
                val targetList = if (prepend) toPrepend else merged
                val preIdx = targetList.indexOfFirst { it.materialId == raw.materialId && it.blockId == raw.blockId }
                if (preIdx >= 0) {
                    val prev = targetList[preIdx]
                    targetList[preIdx] = prev.copy(
                        candidateIds = (prev.candidateIds + raw.candidateIds).distinct(),
                        ranges = DistillSelectionProtocol.normalizeUnion(prev.ranges + brandNew),
                        isFocus = prev.isFocus || raw.isFocus,
                    )
                } else {
                    targetList.add(
                        DistillSelectionPendingDelivery(
                            materialId = raw.materialId,
                            blockId = raw.blockId,
                            candidateIds = raw.candidateIds.distinct(),
                            ranges = brandNew,
                            isFocus = raw.isFocus,
                        ),
                    )
                }
            }
        }
        val result = if (toPrepend.isEmpty()) merged else (toPrepend + merged)
        return result to addedAny
    }

    private fun takeDeliveriesFittingBudget(
        checkpoint: DistillSelectionCheckpoint,
        maxTokens: Int,
    ): Triple<List<DistillSelectionPendingDelivery>, List<DistillSelectionPendingDelivery>, List<DeliveredTextBlock>>? {
        if (checkpoint.pendingDeliveries.isEmpty()) {
            return Triple(emptyList(), emptyList(), emptyList())
        }
        val taken = ArrayList<DistillSelectionPendingDelivery>()
        val blocks = ArrayList<DeliveredTextBlock>()
        var usedTokens = 0
        var index = 0
        val blockTitleById = checkpoint.frozenJobParams.expectedBlocks.associate { it.blockId to it.title }

        while (index < checkpoint.pendingDeliveries.size) {
            val del = checkpoint.pendingDeliveries[index]
            val src = checkpoint.sources.firstOrNull { it.materialId == del.materialId }
            if (src == null) {
                index++
                continue
            }
            val (segments, hasGaps) = DistillSelectionProtocol.readAuthorizedSegments(
                source = src,
                ranges = del.ranges,
                exclusions = checkpoint.exclusions,
                store = materialStore,
            ) ?: return null
            if (segments.isEmpty()) {
                index++
                continue
            }
            val block = DeliveredTextBlock(
                materialId = src.materialId,
                materialTitle = src.title,
                blockId = del.blockId,
                blockTitle = del.blockId?.let { blockTitleById[it] },
                candidateIds = del.candidateIds,
                isFocus = del.isFocus,
                segments = segments,
                hasGaps = hasGaps,
            )
            val estTokens = DistillSelectionProtocol.estimateDeliveryTokens(listOf(block))
            if (taken.isNotEmpty() && usedTokens + estTokens > maxTokens) {
                break
            }
            taken.add(del.copy(ranges = segments.map { it.range }))
            blocks.add(block)
            usedTokens += estTokens
            index++
        }
        val remaining = checkpoint.pendingDeliveries.drop(index)
        return Triple(taken, remaining, blocks)
    }

    private fun materializeDeliveryBlocks(
        checkpoint: DistillSelectionCheckpoint,
        deliveries: List<DistillSelectionPendingDelivery>,
    ): List<DeliveredTextBlock>? {
        val blockTitleById = checkpoint.frozenJobParams.expectedBlocks.associate { it.blockId to it.title }
        val blocks = ArrayList<DeliveredTextBlock>(deliveries.size)
        for (del in deliveries) {
            val src = checkpoint.sources.firstOrNull { it.materialId == del.materialId } ?: continue
            val (segments, hasGaps) = DistillSelectionProtocol.readAuthorizedSegments(
                source = src,
                ranges = del.ranges,
                exclusions = checkpoint.exclusions,
                store = materialStore,
            ) ?: return null
            if (segments.isEmpty()) continue
            blocks.add(
                DeliveredTextBlock(
                    materialId = src.materialId,
                    materialTitle = src.title,
                    blockId = del.blockId,
                    blockTitle = del.blockId?.let { blockTitleById[it] },
                    candidateIds = del.candidateIds,
                    isFocus = del.isFocus,
                    segments = segments,
                    hasGaps = hasGaps,
                ),
            )
        }
        return blocks
    }

    private fun recordDeliveredReads(
        checkpoint: DistillSelectionCheckpoint,
        turnIndex: Int,
        blocks: List<DeliveredTextBlock>,
        receiptStatus: DistillReceiptStatus,
        verification: DistillSelectionReadVerification,
    ): DistillSelectionCheckpoint {
        val addedRecords = blocks.mapNotNull { block ->
            val ranges = DistillSelectionProtocol.normalizeUnion(block.segments.map { it.range })
            if (ranges.isEmpty()) null else DistillSelectionReadRecord(
                turnIndex = turnIndex,
                materialId = block.materialId,
                blockId = block.blockId,
                candidateIds = block.candidateIds,
                ranges = ranges,
                charLength = DistillSelectionProtocol.totalChars(ranges),
                receiptStatus = receiptStatus,
                verification = verification,
            )
        }
        val allReads = checkpoint.readRecords + addedRecords
        val isAssigned = checkpoint.materialMode == MODE_ASSIGNED
        val verifiedByKey = allReads
            .filter { it.verification == DistillSelectionReadVerification.VERIFIED }
            .groupBy { it.materialId to it.blockId }
            .mapValues { (_, list) -> DistillSelectionProtocol.normalizeUnion(list.flatMap { it.ranges }) }
        val unverifiedByKey = allReads
            .filter { it.verification == DistillSelectionReadVerification.UNVERIFIED }
            .groupBy { it.materialId to it.blockId }
            .mapValues { (_, list) -> DistillSelectionProtocol.normalizeUnion(list.flatMap { it.ranges }) }

        fun matchesReadMap(
            byKey: Map<Pair<String, String?>, List<DistillTextRange>>,
            c: DistillSelectionCandidate,
        ): Boolean {
            if (byKey[c.materialId to c.blockId]?.any { DistillSelectionProtocol.overlaps(it, c.range) } == true) {
                return true
            }
            if (!isAssigned && c.blockId != null) {
                if (byKey[c.materialId to null]?.any { DistillSelectionProtocol.overlaps(it, c.range) } == true) {
                    return true
                }
            }
            return false
        }

        val updatedCandidates = checkpoint.candidates.map { c ->
            if (c.status != DistillSelectionCandidateStatus.APPROVED) return@map c
            val isVerified = matchesReadMap(verifiedByKey, c)
            val isUnverified = matchesReadMap(unverifiedByKey, c)
            val nextVer = when {
                isVerified -> DistillSelectionReadVerification.VERIFIED
                isUnverified -> maxVerification(c.readVerification, DistillSelectionReadVerification.UNVERIFIED)
                else -> c.readVerification
            }
            if (nextVer == c.readVerification) c else c.copy(readVerification = nextVer)
        }
        return checkpoint.copy(readRecords = allReads, candidates = updatedCandidates)
    }

    private fun computeFinalizedCheckpoint(
        checkpoint: DistillSelectionCheckpoint,
        fallbackToApprovedIfNoReads: Boolean,
    ): DistillSelectionCheckpoint {
        val sourceById = checkpoint.sources.associateBy { it.materialId }
        val grouped = LinkedHashMap<Pair<String, String?>, MutableList<DistillTextRange>>()

        fun addRanges(materialId: String, blockId: String?, ranges: List<DistillTextRange>) {
            if (ranges.isEmpty()) return
            val src = sourceById[materialId] ?: return
            if (!isAuthorizedPurpose(checkpoint, src, blockId)) return
            grouped.getOrPut(materialId to blockId) { ArrayList() }.addAll(ranges)
        }

        // 1. All actually read passages.
        for (rec in checkpoint.readRecords) {
            addRanges(rec.materialId, rec.blockId, rec.ranges)
        }
        // 2. All user-confirmed focus passages (guaranteed delivered & included even if model didn't name them).
        for (c in checkpoint.candidates) {
            if (c.status == DistillSelectionCandidateStatus.APPROVED && c.isFocus) {
                addRanges(c.materialId, c.blockId, listOf(c.range))
            }
        }
        // 3. If user explicitly clicked "用已有材料提炼" before any read occurred, fall back to approved candidates.
        if (grouped.isEmpty() && fallbackToApprovedIfNoReads) {
            for (c in checkpoint.candidates) {
                if (c.status == DistillSelectionCandidateStatus.APPROVED) {
                    addRanges(c.materialId, c.blockId, listOf(c.range))
                }
            }
        }

        val finalRanges = ArrayList<DistillSelectionFinalRange>()
        for ((key, rawList) in grouped) {
            val (materialId, blockId) = key
            val src = sourceById[materialId] ?: continue
            val clamped = DistillSelectionProtocol.clampToAuthorized(rawList, src, checkpoint.exclusions)
            if (clamped.isNotEmpty()) {
                finalRanges.add(
                    DistillSelectionFinalRange(
                        materialId = materialId,
                        blockId = blockId,
                        ranges = clamped,
                        charLength = DistillSelectionProtocol.totalChars(clamped),
                    ),
                )
            }
        }

        // Identify target blocks lacking usable material.
        val insufficientBlocks = computeInsufficientBlockIds(checkpoint, finalRanges)
        return checkpoint.copy(
            finalRanges = finalRanges,
            insufficientBlockIds = insufficientBlocks,
        )
    }

    private fun computeInsufficientBlockIds(
        checkpoint: DistillSelectionCheckpoint,
        finalRanges: List<DistillSelectionFinalRange>,
    ): List<String> {
        val targetBlockIds = checkpoint.frozenJobParams.expectedBlocks.map { it.blockId }
        if (targetBlockIds.isEmpty()) return emptyList()
        val hasGeneral = finalRanges.any { it.blockId == null }

        return targetBlockIds.filter { bid ->
            if (checkpoint.materialMode == MODE_ASSIGNED) {
                val allowedMats = checkpoint.sources.filter { bid in it.blockIds }.mapTo(HashSet()) { it.materialId }
                finalRanges.none { it.materialId in allowedMats && it.blockId == bid }
            } else {
                val hasSpecific = finalRanges.any { it.blockId == bid }
                !hasSpecific && !hasGeneral
            }
        }
    }

    private fun markInFlightUnconfirmedOnStop(
        checkpoint: DistillSelectionCheckpoint,
        stoppedByUser: Boolean = true,
        canRetryNonStream: Boolean = checkpoint.canRetryNonStream,
    ): DistillSelectionCheckpoint {
        val reasonCode = if (stoppedByUser) {
            DistillErrorCodes.STOPPED_BY_USER
        } else {
            DistillErrorCodes.PROCESS_INTERRUPTED
        }
        var unconfirmedStep = checkpoint.unconfirmedStep
        var markedInFlight = false
        val fixedBatches = checkpoint.searchBatches.map { b ->
            if (b.status == DistillSelectionBatchStatus.RUNNING) {
                markedInFlight = true
                val title = checkpoint.sources.firstOrNull { it.materialId == b.materialId }?.title
                val isClarify = b.mainSearchDone
                if (unconfirmedStep == null) {
                    unconfirmedStep = DistillSelectionUnconfirmedStep(
                        kind = if (isClarify) {
                            DistillSelectionUnconfirmedKind.SEARCH_CLARIFY
                        } else {
                            DistillSelectionUnconfirmedKind.SEARCH_BATCH
                        },
                        stepId = b.id,
                        materialId = b.materialId,
                        materialTitle = title,
                        blockId = b.blockId,
                        label = b.query,
                        errorCode = reasonCode,
                    )
                }
                b.copy(
                    status = DistillSelectionBatchStatus.UNCONFIRMED,
                    clarifyStatus = if (isClarify) DistillSelectionBatchStatus.UNCONFIRMED else b.clarifyStatus,
                    errorCode = reasonCode,
                )
            } else {
                b
            }
        }
        val fixedTurns = checkpoint.distillTurns.map { t ->
            if (t.status == DistillSelectionBatchStatus.RUNNING) {
                markedInFlight = true
                if (unconfirmedStep == null) {
                    unconfirmedStep = DistillSelectionUnconfirmedStep(
                        kind = DistillSelectionUnconfirmedKind.DISTILL_TURN,
                        stepId = "turn-${t.turnIndex}",
                        label = "第 ${t.turnIndex} 轮取阅",
                        errorCode = reasonCode,
                    )
                }
                t.copy(status = DistillSelectionBatchStatus.UNCONFIRMED, errorCode = reasonCode)
            } else {
                t
            }
        }
        val nextStatus = when {
            stoppedByUser -> DistillSelectionStatus.STOPPED
            unconfirmedStep != null -> DistillSelectionStatus.NEEDS_VERIFICATION
            else -> DistillSelectionStatus.PAUSED
        }
        return checkpoint.copy(
            status = nextStatus,
            stopRequested = stoppedByUser,
            pauseRequested = false,
            processToken = "",
            searchBatches = fixedBatches,
            distillTurns = fixedTurns,
            unconfirmedStep = unconfirmedStep,
            errorCode = when {
                stoppedByUser -> if (markedInFlight || unconfirmedStep != null) reasonCode else checkpoint.errorCode
                unconfirmedStep != null -> reasonCode
                else -> checkpoint.errorCode
            },
            canRetryNonStream = if (markedInFlight) canRetryNonStream else checkpoint.canRetryNonStream,
        )
    }

    // ---- Persistence & state projection ----

    private fun markRunningStepsUnconfirmedOnly(
        checkpoint: DistillSelectionCheckpoint,
    ): DistillSelectionCheckpoint {
        val fixedBatches = checkpoint.searchBatches.map { b ->
            if (b.status == DistillSelectionBatchStatus.RUNNING ||
                b.clarifyStatus == DistillSelectionBatchStatus.RUNNING
            ) {
                val isClarify = b.mainSearchDone
                b.copy(
                    status = DistillSelectionBatchStatus.UNCONFIRMED,
                    clarifyStatus = if (isClarify) DistillSelectionBatchStatus.UNCONFIRMED else b.clarifyStatus,
                    errorCode = b.errorCode ?: DistillErrorCodes.STOPPED_BY_USER,
                )
            } else {
                b
            }
        }
        val fixedTurns = checkpoint.distillTurns.map { t ->
            if (t.status == DistillSelectionBatchStatus.RUNNING) {
                t.copy(
                    status = DistillSelectionBatchStatus.UNCONFIRMED,
                    errorCode = t.errorCode ?: DistillErrorCodes.STOPPED_BY_USER,
                )
            } else {
                t
            }
        }
        return checkpoint.copy(searchBatches = fixedBatches, distillTurns = fixedTurns)
    }

    private suspend fun persistTransition(
        run: ActiveRun,
        checkpoint: DistillSelectionCheckpoint,
    ): DistillSelectionCheckpoint {
        val shard = shardForStyle(run.styleId)
        return shard.mutex.withLock {
            if (readRestoreGenerationOrNull() != run.restoreGeneration) {
                throw RunAbortedException()
            }
            if (shard.activeRuns[run.workId] !== run) {
                throw RunAbortedException()
            }
            if (run.proceedRequested.get()) {
                throw RunAbortedException()
            }
            if (run.stopRequested.get() && checkpoint.status != DistillSelectionStatus.STOPPED) {
                throw RunAbortedException()
            }

            val now = clock()
            val persisted: Pair<DistillSelectionCheckpoint, Long> = database.withTransaction {
                val row = dao.getWork(run.workId)?.takeIf { it.kind == DistillWorkKind.SELECTION }
                    ?: throw RunAbortedException()
                val rowStatusLower = row.status.lowercase(Locale.ROOT)
                if (row.processToken != processToken ||
                    row.restoreGeneration != run.restoreGeneration ||
                    row.seq != run.expectedSeq.get() ||
                    rowStatusLower !in ACTIVE_PRE_HANDOFF_STATUSES
                ) {
                    throw RunAbortedException()
                }
                val dbCp = decodeCheckpointInTx(row) ?: throw RunAbortedException()
                if (!dbCp.status.isActive || dbCp.status == DistillSelectionStatus.HANDING_OFF) {
                    throw RunAbortedException()
                }

                val effective = if (checkpoint.status == DistillSelectionStatus.RUNNING && run.pauseRequested.get()) {
                    checkpoint.copy(status = DistillSelectionStatus.PAUSING, pauseRequested = true)
                } else {
                    checkpoint
                }
                val stamped = effective.copy(
                    appliedOperationIds = mergeAppliedOps(dbCp.appliedOperationIds, effective.appliedOperationIds),
                    updatedAt = now,
                )
                val nextSeq = saveCheckpointInTx(row, stamped, now)
                stamped to nextSeq
            }
            run.expectedSeq.set(persisted.second)
            run.latestCheckpoint = persisted.first
            if (readRestoreGenerationOrNull() == run.restoreGeneration) {
                publishState(toPublicState(persisted.first, persisted.second, inCurrentProcess = persisted.first.status.isActive))
            }
            persisted.first
        }
    }

    private suspend fun persistStoppedFromDb(run: ActiveRun) {
        val shard = shardForStyle(run.styleId)
        shard.mutex.withLock {
            if (readRestoreGenerationOrNull() != run.restoreGeneration) return
            if (shard.activeRuns[run.workId] !== run || run.proceedRequested.get() || run.cancelPersisted.get()) return
            val now = clock()
            val persisted: Pair<DistillSelectionCheckpoint, Long>? = database.withTransaction {
                val row = dao.getWork(run.workId)?.takeIf { it.kind == DistillWorkKind.SELECTION }
                    ?: return@withTransaction null
                val rowStatusLower = row.status.lowercase(Locale.ROOT)
                if (row.processToken != processToken ||
                    row.restoreGeneration != run.restoreGeneration ||
                    row.seq != run.expectedSeq.get() ||
                    rowStatusLower !in ACTIVE_PRE_HANDOFF_STATUSES
                ) {
                    return@withTransaction null
                }
                val dbCp = decodeCheckpointInTx(row) ?: return@withTransaction null
                if (!dbCp.status.isActive || dbCp.status == DistillSelectionStatus.HANDING_OFF) {
                    return@withTransaction null
                }
                val stopped = markInFlightUnconfirmedOnStop(dbCp, stoppedByUser = true).copy(updatedAt = now)
                val nextSeq = saveCheckpointInTx(row, stopped, now)
                stopped to nextSeq
            }
            if (persisted != null) {
                run.expectedSeq.set(persisted.second)
                run.latestCheckpoint = persisted.first
                run.cancelPersisted.set(true)
                if (readRestoreGenerationOrNull() == run.restoreGeneration) {
                    publishState(toPublicState(persisted.first, persisted.second, inCurrentProcess = false))
                }
            }
        }
    }

    private suspend fun settleAbandonedProceedRun(run: ActiveRun) {
        val shard = shardForStyle(run.styleId)
        shard.mutex.withLock {
            if (readRestoreGenerationOrNull() != run.restoreGeneration) return
            if (shard.activeRuns[run.workId] != null || run.workId in shard.activeHandoffs) return
            val now = clock()
            val persisted: Pair<DistillSelectionCheckpoint, Long>? = database.withTransaction {
                val row = dao.getWork(run.workId)?.takeIf { it.kind == DistillWorkKind.SELECTION }
                    ?: return@withTransaction null
                val rowStatusLower = row.status.lowercase(Locale.ROOT)
                if (row.processToken != processToken ||
                    row.restoreGeneration != run.restoreGeneration ||
                    row.seq != run.expectedSeq.get() ||
                    rowStatusLower !in ACTIVE_PRE_HANDOFF_STATUSES
                ) {
                    return@withTransaction null
                }
                val dbCp = decodeCheckpointInTx(row) ?: return@withTransaction null
                if (!dbCp.status.isActive || dbCp.status == DistillSelectionStatus.HANDING_OFF) {
                    return@withTransaction null
                }
                val stopped = markInFlightUnconfirmedOnStop(dbCp, stoppedByUser = true).copy(updatedAt = now)
                val nextSeq = saveCheckpointInTx(row, stopped, now)
                stopped to nextSeq
            }
            if (persisted != null && readRestoreGenerationOrNull() == run.restoreGeneration) {
                publishState(toPublicState(persisted.first, persisted.second, inCurrentProcess = false))
            }
        }
    }

    private suspend fun persistTransitionForHandoff(
        run: ActiveRun,
        finalized: DistillSelectionCheckpoint,
    ): PreparedHandoff? {
        val shard = shardForStyle(run.styleId)
        return shard.mutex.withLock {
            if (readRestoreGenerationOrNull() != run.restoreGeneration) {
                throw RunAbortedException()
            }
            if (shard.activeRuns[run.workId] !== run || run.stopRequested.get() || run.proceedRequested.get()) {
                throw RunAbortedException()
            }
            val now = clock()
            var handoff: PreparedHandoff? = null
            val persisted: Pair<DistillSelectionCheckpoint, Long> = database.withTransaction {
                val row = dao.getWork(run.workId)?.takeIf { it.kind == DistillWorkKind.SELECTION }
                    ?: throw RunAbortedException()
                val rowStatusLower = row.status.lowercase(Locale.ROOT)
                if (row.processToken != processToken ||
                    row.restoreGeneration != run.restoreGeneration ||
                    row.seq != run.expectedSeq.get() ||
                    rowStatusLower !in ACTIVE_PRE_HANDOFF_STATUSES
                ) {
                    throw RunAbortedException()
                }
                val dbCp = decodeCheckpointInTx(row) ?: throw RunAbortedException()
                if (!dbCp.status.isActive || dbCp.status == DistillSelectionStatus.HANDING_OFF) {
                    throw RunAbortedException()
                }
                if (run.pauseRequested.get()) {
                    val paused = dbCp.copy(
                        status = DistillSelectionStatus.PAUSED,
                        pauseRequested = false,
                        processToken = "",
                        updatedAt = now,
                    )
                    val nextSeq = saveCheckpointInTx(row, paused, now)
                    return@withTransaction paused to nextSeq
                }
                val readyForHandoff = finalized.copy(
                    restoreGeneration = run.restoreGeneration,
                    status = DistillSelectionStatus.HANDING_OFF,
                    phase = DistillSelectionPhase.FINALIZING,
                    processToken = processToken,
                    pauseRequested = false,
                    stopRequested = false,
                    appliedOperationIds = mergeAppliedOps(dbCp.appliedOperationIds, finalized.appliedOperationIds),
                    updatedAt = now,
                )
                val nextSeq = saveCheckpointInTx(row, readyForHandoff, now)
                val token = ActiveHandoff(
                    workId = run.workId,
                    styleId = readyForHandoff.styleId,
                    restoreGeneration = run.restoreGeneration,
                    expectedSeq = nextSeq,
                )
                run.handoffStarted.set(true)
                shard.activeHandoffs[run.workId] = token
                activeRunIds.add(run.workId)
                handoff = PreparedHandoff(readyForHandoff, token)
                readyForHandoff to nextSeq
            }
            run.expectedSeq.set(persisted.second)
            run.latestCheckpoint = persisted.first
            if (readRestoreGenerationOrNull() == run.restoreGeneration) {
                publishState(toPublicState(persisted.first, persisted.second, inCurrentProcess = persisted.first.status.isActive))
            }
            handoff
        }
    }

    private suspend fun saveCheckpointInTx(
        existingRow: DistillWorkEntity?,
        checkpoint: DistillSelectionCheckpoint,
        now: Long,
    ): Long {
        val nextSeq = (existingRow?.seq ?: 0L) + 1L
        val sanitized = if (checkpoint.sources.any { source -> source.sections.any { it.preview.isNotEmpty() } }) {
            checkpoint.copy(
                sources = checkpoint.sources.map { source ->
                    source.copy(sections = source.sections.stripPreviewsForSnapshot())
                },
            )
        } else {
            checkpoint
        }
        val json = JsonInstant.encodeBuffered(DistillSelectionCheckpoint.serializer(), sanitized)
        val newBlobId = DistillChunkCodec.writeBlob(dao, json)
        val pinnedFiles = checkpoint.sources.map { it.textFile }.filter { it.isNotBlank() }.distinct()
        val row = DistillWorkEntity(
            id = checkpoint.workId,
            styleId = checkpoint.styleId,
            kind = DistillWorkKind.SELECTION,
            status = checkpoint.status.name.lowercase(Locale.ROOT),
            seq = nextSeq,
            payloadBlobId = newBlobId,
            updatedAt = now,
            processToken = if (checkpoint.status.isActive) checkpoint.processToken else "",
            restoreGeneration = checkpoint.restoreGeneration,
            referencedFilesJson = JsonInstant.encodeToString(pinnedFiles),
        )
        dao.upsertWork(row)
        val oldBlobId = existingRow?.payloadBlobId
        if (!oldBlobId.isNullOrBlank() && oldBlobId != newBlobId) {
            DistillChunkCodec.deleteBlobIfUnreferenced(dao, oldBlobId)
        }
        return nextSeq
    }

    private suspend fun decodeCheckpointInTx(row: DistillWorkEntity): DistillSelectionCheckpoint? {
        val raw = DistillChunkCodec.readBlob(dao, row.payloadBlobId)
        if (raw.isBlank()) return null
        return runCatching { JsonInstant.decodeFromString<DistillSelectionCheckpoint>(raw) }.getOrNull()
    }

    private suspend fun loadWorkPair(workId: String): Pair<DistillWorkEntity, DistillSelectionCheckpoint>? {
        val rawPair = database.withTransaction {
            val row = dao.getWork(workId)?.takeIf { it.kind == DistillWorkKind.SELECTION }
                ?: return@withTransaction null
            val raw = DistillChunkCodec.readBlob(dao, row.payloadBlobId)
            if (raw.isBlank()) return@withTransaction null
            row to raw
        } ?: return null
        val checkpoint = runCatching {
            JsonInstant.decodeFromString<DistillSelectionCheckpoint>(rawPair.second)
        }.getOrNull() ?: return null
        return rawPair.first to checkpoint
    }

    private suspend fun loadWorkPairsForStyle(
        styleId: String,
    ): List<Pair<DistillWorkEntity, DistillSelectionCheckpoint>> {
        val rawPairs = database.withTransaction {
            dao.listWorkByKind(styleId, DistillWorkKind.SELECTION).mapNotNull { row ->
                val raw = DistillChunkCodec.readBlob(dao, row.payloadBlobId)
                if (raw.isBlank()) return@mapNotNull null
                row to raw
            }
        }
        return rawPairs.mapNotNull { (row, raw) ->
            val checkpoint = runCatching {
                JsonInstant.decodeFromString<DistillSelectionCheckpoint>(raw)
            }.getOrNull() ?: return@mapNotNull null
            row to checkpoint
        }
    }

    private fun toDbPublicState(
        row: DistillWorkEntity,
        checkpoint: DistillSelectionCheckpoint,
    ): DistillSelectionState {
        val currentGen = readRestoreGenerationOrNull()
        val ownedHere = checkpoint.status.isActive &&
            row.id in activeRunIds &&
            row.processToken == processToken &&
            currentGen != null &&
            row.restoreGeneration == currentGen
        return toPublicState(checkpoint, row.seq, inCurrentProcess = ownedHere)
    }

    private suspend fun loadWorkState(workId: String): DistillSelectionState? {
        val (row, checkpoint) = loadWorkPair(workId) ?: return null
        return toDbPublicState(row, checkpoint)
    }

    private suspend fun loadWorkStatesForStyle(styleId: String): List<DistillSelectionState> =
        loadWorkPairsForStyle(styleId).map { (row, checkpoint) -> toDbPublicState(row, checkpoint) }

    private fun toPublicState(
        cp: DistillSelectionCheckpoint,
        seq: Long,
        inCurrentProcess: Boolean,
    ): DistillSelectionState {
        val sourceSummaries = cp.sources.map { src ->
            val matBatches = cp.searchBatches.filter { it.materialId == src.materialId && it.status == DistillSelectionBatchStatus.DONE }
            val searchedRanges = DistillSelectionProtocol.normalizeUnion(
                matBatches.flatMap { b -> b.segments.map { DistillTextRange(it.start, it.end) } },
            )
            val matCandidates = cp.candidates.filter { it.materialId == src.materialId }
            val matExclusions = DistillSelectionProtocol.excludedRangesFor(src.materialId, cp.exclusions)
            val verifiedRanges = DistillSelectionProtocol.normalizeUnion(
                cp.readRecords
                    .filter { it.materialId == src.materialId && it.verification == DistillSelectionReadVerification.VERIFIED }
                    .flatMap { it.ranges },
            )
            val unverifiedRanges = DistillMaterialService.subtractRanges(
                DistillSelectionProtocol.normalizeUnion(
                    cp.readRecords
                        .filter { it.materialId == src.materialId && it.verification == DistillSelectionReadVerification.UNVERIFIED }
                        .flatMap { it.ranges },
                ),
                verifiedRanges,
            )
            val matFinalRanges = DistillSelectionProtocol.normalizeUnion(
                cp.finalRanges.filter { it.materialId == src.materialId }.flatMap { it.ranges },
            )
            val authorizedInMode = hasAuthorizedPurposeForSource(cp, src)
            val authorizedAllowed = if (authorizedInMode) src.allowed else emptyList()
            val authorizedFocus = if (authorizedInMode) src.focusRanges else emptyList()
            DistillSelectionSourceSummary(
                materialId = src.materialId,
                revision = src.revision,
                title = src.title,
                charLength = src.charLength,
                allowedChars = DistillSelectionProtocol.totalChars(authorizedAllowed),
                excludedChars = DistillSelectionProtocol.totalChars(matExclusions),
                focusChars = DistillSelectionProtocol.totalChars(authorizedFocus),
                searchedChars = DistillSelectionProtocol.totalChars(searchedRanges),
                candidateCount = matCandidates.size,
                approvedCount = matCandidates.count { it.status == DistillSelectionCandidateStatus.APPROVED },
                excludedCount = matCandidates.count { it.status == DistillSelectionCandidateStatus.EXCLUDED },
                verifiedReadChars = DistillSelectionProtocol.totalChars(verifiedRanges),
                unverifiedReadChars = DistillSelectionProtocol.totalChars(unverifiedRanges),
                finalChars = DistillSelectionProtocol.totalChars(matFinalRanges),
                blockIds = src.blockIds,
            )
        }

        val roundSummaries = cp.searchRounds.map { round ->
            val rBatches = cp.searchBatches.filter { it.roundIndex == round.roundIndex }
            val usage = rBatches.fold(DistillJobUsage()) { acc, b -> acc + b.usage }
            DistillSelectionSearchRoundSummary(
                roundIndex = round.roundIndex,
                origin = round.origin,
                blockId = round.blockId,
                query = round.query,
                totalBatches = rBatches.size,
                completedBatches = rBatches.count { it.status == DistillSelectionBatchStatus.DONE },
                failedBatches = rBatches.count { it.status == DistillSelectionBatchStatus.FAILED },
                unconfirmedBatches = rBatches.count { it.status == DistillSelectionBatchStatus.UNCONFIRMED },
                hitCount = rBatches.sumOf { it.hitCount },
                newHitCount = rBatches.sumOf { it.newHitCount },
                usage = usage,
            )
        }

        val totalChapters = cp.sources.sumOf { s -> s.sections.count { it.selected && it.end > it.start } }
        val searchedChapterKeys = HashSet<Pair<String, Int>>()
        for (b in cp.searchBatches) {
            if (b.status == DistillSelectionBatchStatus.DONE) {
                for (seg in b.segments) searchedChapterKeys.add(b.materialId to seg.sectionIndex)
            }
        }

        val progress = DistillSelectionProgress(
            totalSearchBatches = cp.searchBatches.size,
            completedSearchBatches = cp.searchBatches.count { it.status == DistillSelectionBatchStatus.DONE },
            searchedChapters = searchedChapterKeys.size.coerceAtMost(totalChapters),
            totalChapters = totalChapters,
            candidateCount = cp.candidates.size,
            pendingReviewCount = cp.candidates.count { it.status == DistillSelectionCandidateStatus.PENDING_REVIEW },
            approvedCount = cp.candidates.count { it.status == DistillSelectionCandidateStatus.APPROVED },
            excludedCount = cp.candidates.count { it.status == DistillSelectionCandidateStatus.EXCLUDED },
            readPassageCount = cp.candidates.count { it.readVerification != DistillSelectionReadVerification.UNREAD },
            verifiedReadChars = sourceSummaries.sumOf { it.verifiedReadChars },
            unverifiedReadChars = sourceSummaries.sumOf { it.unverifiedReadChars },
            finalChars = sourceSummaries.sumOf { it.finalChars },
            readTurnsCompleted = cp.distillTurns.count { it.status == DistillSelectionBatchStatus.DONE },
            followupSearchRounds = cp.searchRounds.count { it.requestedByDistill },
        )

        return DistillSelectionState(
            workId = cp.workId,
            styleId = cp.styleId,
            seq = seq,
            status = cp.status,
            phase = cp.phase,
            reviewMode = cp.reviewMode,
            materialMode = cp.materialMode,
            generalQuery = cp.generalQuery,
            blockQueries = cp.blockQueries,
            selectorModel = cp.selectorModel,
            distillModel = cp.distillModel,
            pauseRequested = cp.pauseRequested,
            stopRequested = cp.stopRequested,
            autoHandoff = cp.autoHandoff,
            inCurrentProcess = inCurrentProcess,
            sources = sourceSummaries,
            searchRounds = roundSummaries,
            candidates = cp.candidates,
            exclusions = cp.exclusions,
            readRecords = cp.readRecords,
            finalRanges = cp.finalRanges,
            insufficientBlockIds = cp.insufficientBlockIds,
            progress = progress,
            selectorUsage = cp.selectorUsage,
            distillUsage = cp.distillUsage,
            totalUsage = cp.selectorUsage + cp.distillUsage,
            unconfirmedStep = cp.unconfirmedStep,
            errorCode = cp.errorCode,
            errorHttpStatus = cp.errorHttpStatus,
            canRetryNonStream = cp.canRetryNonStream,
            downstreamOperationId = cp.downstreamOperationId.takeIf { it.isNotBlank() },
            downstreamJobs = cp.downstreamJobs,
            createdAt = cp.createdAt,
            updatedAt = cp.updatedAt,
        )
    }

    private fun finalizeActionLocked(
        shard: StyleShard,
        workId: String,
        outcome: TxActionOutcome,
    ): DistillSelectionActionResult =
        when (outcome) {
            TxActionOutcome.NotFound -> DistillSelectionActionResult.NotFound(workId)
            is TxActionOutcome.Conflict -> {
                val state = toPublicState(outcome.checkpoint, outcome.seq, inCurrentProcess = workId in activeRunIds)
                publishState(state)
                DistillSelectionActionResult.Conflict(state)
            }
            is TxActionOutcome.Rejected -> {
                val state = toPublicState(outcome.checkpoint, outcome.seq, inCurrentProcess = workId in activeRunIds)
                DistillSelectionActionResult.Rejected(outcome.errorCode, state)
            }
            is TxActionOutcome.Replayed -> {
                val state = toPublicState(outcome.checkpoint, outcome.seq, inCurrentProcess = workId in activeRunIds)
                publishState(state)
                DistillSelectionActionResult.Updated(state, reusedExisting = true)
            }
            is TxActionOutcome.Saved -> {
                val state = if (outcome.launchAfter) {
                    launchRunLocked(shard, outcome.checkpoint, outcome.seq)
                } else {
                    toPublicState(outcome.checkpoint, outcome.seq, inCurrentProcess = workId in activeRunIds)
                        .also { publishState(it) }
                }
                DistillSelectionActionResult.Updated(state, reusedExisting = false)
            }
        }

    private fun publishState(state: DistillSelectionState) {
        liveStates.update { it + (state.workId to state) }
    }

    // ---- Small internal helpers ----

    private suspend fun ensureReconciled() {
        val currentGen = requireRestoreGeneration()
        if (reconciledGeneration != currentGen) {
            reconcileOrphanedWorks()
        }
    }

    private suspend fun ensureReconciledForObservation() {
        try {
            ensureReconciled()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            Log.w(TAG, "Selection reconciliation deferred (${error.javaClass.simpleName})")
        }
    }

    private fun requireRestoreGeneration(): String = restoreGenerationProvider()

    /**
     * Reads current storage restore generation without mapping read failures to `""` (the valid
     * initial generation). Returns `null` on failure so equality checks fail closed.
     */
    private fun readRestoreGenerationOrNull(): String? =
        runCatching { restoreGenerationProvider() }.getOrNull()

    private fun isCurrentGeneration(run: ActiveRun): Boolean =
        readRestoreGenerationOrNull() == run.restoreGeneration

    private suspend fun loadDefaultConfigInTx(): DistillConfig? =
        dao.getConfig(DISTILL_DEFAULT_CONFIG_KEY)?.let { DistillEntityCodec.decodeConfigEntity(it) }

    private suspend fun resolveExpectedBlocksInTx(
        styleRow: DistillStyleEntity,
        request: DistillSelectionStartRequest,
        builtIns: DistillBuiltInTemplates,
    ): List<DistillExpectedBlock> {
        val styleBlocks = dao.listBlocks(styleRow.id).map { entity ->
            DistillBlock(
                id = entity.id,
                key = entity.blockKey,
                title = entity.title,
                content = "",
                enabled = entity.enabled,
                orderIndex = entity.orderIndex,
                formatOverride = DistillEntityCodec.decodeBlockFormatOverride(entity.formatOverrideJson),
                origin = DistillEntityCodec.decodeBlockOrigin(entity.originJson),
                revision = entity.revision,
                updatedAt = entity.updatedAt,
            )
        }
        val userTemplates = dao.listUserTemplates().mapNotNull { row ->
            DistillEntityCodec.decodeTemplateJson(DistillChunkCodec.readBlob(dao, row.payloadBlobId))
        }
        val baseTemplate = request.templateOverride
            ?: request.templateIdOverride?.let { templateLoader.resolveTemplate(it, userTemplates) }
            ?: styleRow.templateSnapshotBlobId?.let { DistillEntityCodec.decodeTemplateJson(DistillChunkCodec.readBlob(dao, it)) }
            ?: templateLoader.resolveTemplate(styleRow.templateId, userTemplates)
        val bound = DistillPrompt.bindTemplateToStyle(baseTemplate, styleBlocks)
        val effectiveTargetMode = request.targetMode ?: DistillEntityCodec.parseTargetMode(styleRow.extractTargetMode)
        val effectiveSelectedBlockIds = if (effectiveTargetMode == DistillExtractTargetMode.PARTIAL) {
            request.selectedBlockIds ?: DistillEntityCodec.decodeNullableStringList(styleRow.selectedBlockIdsJson)
        } else {
            null
        }
        return DistillPrompt.resolveSlots(
            DistillPromptRequest(
                template = bound,
                sourceText = "",
                selectedBlockIds = effectiveSelectedBlockIds,
                outputFormatOverride = request.outputFormatOverride ?: DistillEntityCodec.decodeOutputFormat(styleRow.outputFormatJson),
                blockOverrides = request.blockOverrides,
            ),
            builtIns = builtIns,
        ).map { it.toExpectedBlock() }
    }

    private fun hasAuthorizedPurposeForSource(
        checkpoint: DistillSelectionCheckpoint,
        source: DistillSelectionFrozenSource,
    ): Boolean = checkpoint.materialMode != MODE_ASSIGNED ||
        assignedBlockIdsForSource(MODE_ASSIGNED, source.blockIds, checkpoint.frozenJobParams.expectedBlocks).isNotEmpty()

    private fun isAuthorizedPurpose(
        checkpoint: DistillSelectionCheckpoint,
        source: DistillSelectionFrozenSource,
        blockId: String?,
    ): Boolean {
        if (checkpoint.materialMode != MODE_ASSIGNED) return true
        val assigned = assignedBlockIdsForSource(MODE_ASSIGNED, source.blockIds, checkpoint.frozenJobParams.expectedBlocks)
        return blockId != null && blockId in assigned
    }

    /**
     * Explicit user focus ranges only: never promotes ordinary uniform/random sampling ranges into
     * search boundaries or forced focus ranges.
     */
    private fun resolveFocusRangesForSource(
        source: DistillMaterialSource,
        request: DistillSelectionStartRequest,
        expectedBlocks: List<DistillExpectedBlock> = emptyList(),
    ): List<DistillTextRange> {
        if (request.materialMode == MODE_ASSIGNED &&
            assignedBlockIdsForSource(MODE_ASSIGNED, source.blockIds, expectedBlocks).isEmpty()
        ) {
            return emptyList()
        }
        val explicit = request.focusRanges[source.materialId].orEmpty()
        val manual = if (request.includeManualSamplingAsFocus && source.sampling.mode == DistillSampling.MODE_MANUAL) {
            source.sampling.ranges
        } else {
            emptyList()
        }
        val combined = DistillSelectionProtocol.normalizeUnion(explicit + manual)
        if (combined.isEmpty()) return emptyList()
        return DistillMaterialService.intersectRanges(combined, source.allowed)
    }

    private fun materialsMatchActive(
        requested: List<DistillMaterialRef>,
        activeSources: List<DistillMaterialSource>,
    ): Boolean = requested == activeSources.map { DistillMaterialRef(it.materialId, it.revision) }

    private fun hasEffectiveQuery(generalQuery: String, blockQueries: Map<String, String>): Boolean =
        generalQuery.isNotBlank() || blockQueries.values.any { it.isNotBlank() }

    private fun decodeExcluded(raw: String): List<DistillTextRange> =
        raw.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<List<DistillTextRange>>(it) }.getOrNull()
        }.orEmpty()

    private fun computeSearchBudget(target: DistillResolvedTarget): Int =
        compressionInputBudget(target.model, target.params.maxTokens)
            ?.let { (it - 2_000).coerceIn(2_000, 16_000) }
            ?: DistillSelectionProtocol.DEFAULT_SEARCH_BUDGET_TOKENS

    private fun computeDeliveryBudget(target: DistillResolvedTarget): Int =
        compressionInputBudget(target.model, target.params.maxTokens)
            ?.let { (it - 3_500).coerceIn(2_500, 24_000) }
            ?: DistillSelectionProtocol.DEFAULT_DELIVERY_BUDGET_TOKENS

    private fun computeStartFingerprint(request: DistillSelectionStartRequest): String {
        val payload = StartFingerprintPayload(
            styleId = request.styleId,
            baseStyleRevision = request.baseStyleRevision,
            materials = request.materials,
            materialMode = request.materialMode,
            generalQuery = request.generalQuery.trim(),
            blockQueries = request.blockQueries.entries.sortedBy { it.key }.map { it.key to it.value.trim() },
            selectorModel = request.selectorModel,
            distillModel = request.distillModel,
            reviewMode = request.reviewMode,
            focusRanges = request.focusRanges.entries.sortedBy { it.key }.map { it.key to it.value },
            includeManualSamplingAsFocus = request.includeManualSamplingAsFocus,
            targetMode = request.targetMode,
            selectedBlockIds = request.selectedBlockIds,
            templateIdOverride = request.templateIdOverride,
            templateOverride = request.templateOverride,
            outputFormatOverride = request.outputFormatOverride,
            blockOverrides = request.blockOverrides.entries.sortedBy { it.key }.map { it.key to it.value },
            supplementOverride = request.supplementOverride,
            batchOptions = request.batchOptions,
            autoHandoff = request.autoHandoff,
        )
        return DistillEntityCodec.sha256Hex(JsonInstant.encodeToString(payload))
    }

    private fun computeReuseFingerprint(request: DistillSelectionReuseRequest): String {
        val payload = ReuseFingerprintPayload(
            sourceWorkId = request.sourceWorkId,
            baseStyleRevision = request.baseStyleRevision,
            materials = request.materials,
            selectorModel = request.selectorModel,
            distillModel = request.distillModel,
            reviewMode = request.reviewMode,
            autoHandoff = request.autoHandoff,
        )
        return DistillEntityCodec.sha256Hex(JsonInstant.encodeToString(payload))
    }

    private fun mergeAppliedOps(
        existing: List<String>,
        incoming: List<String>,
    ): List<String> {
        if (existing.isEmpty()) return incoming.takeLast(MAX_APPLIED_OPS_HISTORY)
        if (incoming.isEmpty()) return existing.takeLast(MAX_APPLIED_OPS_HISTORY)
        val merged = LinkedHashSet<String>(existing.size + incoming.size)
        merged.addAll(existing)
        merged.addAll(incoming)
        return merged.toList().takeLast(MAX_APPLIED_OPS_HISTORY)
    }

    private fun searchDedupKey(blockId: String?, query: String): String =
        "${blockId.orEmpty()}::${query.trim().replace(Regex("\\s+"), " ").lowercase()}"

    private fun maxVerification(
        a: DistillSelectionReadVerification,
        b: DistillSelectionReadVerification,
    ): DistillSelectionReadVerification = when {
        a == DistillSelectionReadVerification.VERIFIED || b == DistillSelectionReadVerification.VERIFIED ->
            DistillSelectionReadVerification.VERIFIED
        a == DistillSelectionReadVerification.UNVERIFIED || b == DistillSelectionReadVerification.UNVERIFIED ->
            DistillSelectionReadVerification.UNVERIFIED
        else -> DistillSelectionReadVerification.UNREAD
    }

    private fun DistillSelectionCheckpoint.withAppliedOp(opId: String): DistillSelectionCheckpoint {
        if (opId.isBlank() || opId in appliedOperationIds) return this
        val capped = (appliedOperationIds + opId).takeLast(MAX_APPLIED_OPS_HISTORY)
        return copy(appliedOperationIds = capped)
    }

    private fun DistillSelectionCheckpoint.replaceSearchBatch(
        updated: DistillSelectionSearchBatch,
    ): DistillSelectionCheckpoint = copy(
        searchBatches = searchBatches.map { if (it.id == updated.id) updated else it },
    )

    private fun DistillSelectionCheckpoint.replaceSearchBatchWithList(
        batchId: String,
        replacements: List<DistillSelectionSearchBatch>,
    ): DistillSelectionCheckpoint = copy(
        searchBatches = searchBatches.flatMap { if (it.id == batchId) replacements else listOf(it) },
    )

    private fun DistillSelectionCheckpoint.upsertDistillTurn(
        turn: DistillSelectionDistillTurn,
        advanceTurnCounter: Boolean,
    ): DistillSelectionCheckpoint {
        val exists = distillTurns.any { it.turnIndex == turn.turnIndex }
        val nextList = if (exists) {
            distillTurns.map { if (it.turnIndex == turn.turnIndex) turn else it }
        } else {
            distillTurns + turn
        }
        return copy(
            distillTurns = nextList,
            nextTurnIndex = if (advanceTurnCounter && !exists) maxOf(nextTurnIndex, turn.turnIndex + 1) else nextTurnIndex,
        )
    }

    companion object {
        const val MODE_COMBINED = "combined"
        const val MODE_SEPARATE = "separate"
        const val MODE_ASSIGNED = "assigned"

        private val VALID_MATERIAL_MODES = setOf(MODE_COMBINED, MODE_SEPARATE, MODE_ASSIGNED)
        private val ACTIVE_WORK_STATUSES = setOf("running", "pausing", "stopping", "handing_off")
        private val ACTIVE_PRE_HANDOFF_STATUSES = setOf("running", "pausing", "stopping")

        private const val MAX_FOLLOWUP_SEARCH_ROUNDS = 5
        private const val MAX_READ_TURNS = 16
        private const val MAX_CONSECUTIVE_NO_PROGRESS_TURNS = 2
        private const val MAX_APPLIED_OPS_HISTORY = 64
        private const val MAX_PREVIEW_CONTEXT_CHARS = 4_000
        private const val MAX_ALLOWED_READ_CHARS = 200_000

        /** Explicit context/input budget failures that can be cured by shrinking a batch. */
        private val TOO_LARGE_CODES = setOf(
            DistillErrorCodes.INPUT_TOO_LARGE,
            DistillErrorCodes.CONTEXT_BUDGET_EXCEEDED,
            DistillErrorCodes.INPUT_PARTIAL,
        )

        /** Ambiguous AGY CLI failures after prompt dispatch (`receipt.attempted == true`). */
        private val AGY_UNCONFIRMED_ERROR_CODES = setOf(
            DistillErrorCodes.NETWORK_ERROR,
            DistillErrorCodes.NETWORK_TIMEOUT,
            DistillErrorCodes.UNCONFIRMED_RESULT,
            DistillErrorCodes.CLI_FAILED,
        )
    }
}

internal const val SELECTION_SHARD_COUNT = 32

internal fun selectionShardIndex(styleId: String): Int =
    (styleId.hashCode() and Int.MAX_VALUE) % SELECTION_SHARD_COUNT

internal fun isSelectionPurposeAuthorized(
    checkpoint: DistillSelectionCheckpoint,
    source: DistillSelectionFrozenSource,
    blockId: String?,
): Boolean {
    if (checkpoint.materialMode != DistillSelectionService.MODE_ASSIGNED) return true
    val assigned = assignedBlockIdsForSource(
        DistillSelectionService.MODE_ASSIGNED,
        source.blockIds,
        checkpoint.frozenJobParams.expectedBlocks,
    )
    return blockId != null && blockId in assigned
}

internal fun ingestSelectionSearchHits(
    checkpoint: DistillSelectionCheckpoint,
    source: DistillSelectionFrozenSource,
    blockId: String?,
    roundIndex: Int,
    origin: DistillSelectionCandidateOrigin,
    hits: List<SelectorHitSpec>,
    segments: List<DistillSelectionSegmentRef>,
): Pair<DistillSelectionCheckpoint, Int> {
    if (!isSelectionPurposeAuthorized(checkpoint, source, blockId)) {
        return checkpoint to 0
    }
    val segById = segments.associateBy { it.segId }
    val slots = ArrayList<DistillSelectionCandidate?>(checkpoint.candidates.size + hits.size)
    slots.addAll(checkpoint.candidates)
    var nextNum = checkpoint.nextCandidateNumber
    var newHitCount = 0

    val round = checkpoint.searchRounds.firstOrNull { it.roundIndex == roundIndex }
    val needsReview = when (checkpoint.reviewMode) {
        DistillSelectionReviewMode.AUTO -> false
        DistillSelectionReviewMode.FIRST_ONLY ->
            !checkpoint.initialReviewCompleted && round?.requestedByDistill != true
        DistillSelectionReviewMode.EVERY_TIME -> true
    }
    val targetStatus = if (needsReview) DistillSelectionCandidateStatus.PENDING_REVIEW else DistillSelectionCandidateStatus.APPROVED

    val approvedRanges = ArrayList<DistillTextRange>()
    val approvedSlotIndex = CandidateSlotIndex()
    val sameStatusSlotIndex = if (targetStatus == DistillSelectionCandidateStatus.APPROVED) {
        approvedSlotIndex
    } else {
        CandidateSlotIndex()
    }
    for (idx in slots.indices) {
        val c = slots[idx] ?: continue
        if (c.materialId != source.materialId || c.blockId != blockId) continue
        if (c.status == DistillSelectionCandidateStatus.APPROVED) {
            approvedRanges.add(c.range)
            approvedSlotIndex.add(idx, c.range)
        } else if (c.status == targetStatus) {
            sameStatusSlotIndex.add(idx, c.range)
        }
    }
    val approvedIndex = SelectionRangeIndex(approvedRanges)

    for (hit in hits) {
        val firstSeg = segById[hit.first] ?: continue
        val lastSeg = segById[hit.last] ?: continue
        val rawSpan = DistillTextRange(firstSeg.start, lastSeg.end)
        val authorizedParts = DistillSelectionProtocol.clampToAuthorized(listOf(rawSpan), source, checkpoint.exclusions)
        if (authorizedParts.isEmpty()) continue

        for (part in authorizedParts) {
            val uncovered = approvedIndex.subtract(part)
            if (uncovered.isEmpty()) {
                for (slotIdx in approvedSlotIndex.findOverlapping(part)) {
                    val existing = slots[slotIdx] ?: continue
                    slots[slotIdx] = mergeSelectionHitMetadata(existing, hit.description, hit.reason)
                }
                continue
            }

            for (newRange in uncovered) {
                val merged = tryMergeSelectionCandidateIndexed(
                    slots = slots,
                    sameStatusIndex = sameStatusSlotIndex,
                    source = source,
                    exclusions = checkpoint.exclusions,
                    range = newRange,
                    description = hit.description,
                    reason = hit.reason,
                )
                if (!merged) {
                    val (secIdx, secTitle) = DistillSelectionProtocol.sectionForOffset(source.sections, newRange.start)
                    val newSlotIdx = slots.size
                    slots.add(
                        DistillSelectionCandidate(
                            id = "c${nextNum++}",
                            materialId = source.materialId,
                            materialTitle = source.title,
                            blockId = blockId,
                            sectionIndex = secIdx,
                            sectionTitle = secTitle,
                            range = newRange,
                            charLength = newRange.length,
                            description = hit.description,
                            reasons = listOfNotNull(hit.reason.takeIf { it.isNotBlank() }),
                            origin = origin,
                            status = targetStatus,
                            isFocus = false,
                            roundIndex = roundIndex,
                        ),
                    )
                    sameStatusSlotIndex.add(newSlotIdx, newRange)
                }
                if (targetStatus == DistillSelectionCandidateStatus.APPROVED) {
                    approvedIndex.add(newRange)
                }
                newHitCount++
            }
        }
    }

    val finalCandidates = ArrayList<DistillSelectionCandidate>(slots.size)
    for (c in slots) {
        if (c != null) finalCandidates.add(c)
    }
    return checkpoint.copy(
        candidates = finalCandidates,
        nextCandidateNumber = nextNum,
    ) to newHitCount
}

private fun tryMergeSelectionCandidateIndexed(
    slots: MutableList<DistillSelectionCandidate?>,
    sameStatusIndex: CandidateSlotIndex,
    source: DistillSelectionFrozenSource,
    exclusions: List<DistillSelectionExclusion>,
    range: DistillTextRange,
    description: String,
    reason: String,
): Boolean {
    val overlappingSlots = sameStatusIndex.findTouchingOrOverlapping(range)
    if (overlappingSlots.isEmpty()) return false
    overlappingSlots.sort()

    var minStart = range.start
    var maxEnd = range.end
    for (slotIdx in overlappingSlots) {
        val c = slots[slotIdx] ?: continue
        if (c.range.start < minStart) minStart = c.range.start
        if (c.range.end > maxEnd) maxEnd = c.range.end
    }
    val mergedSpan = DistillTextRange(minStart, maxEnd)
    val checked = DistillSelectionProtocol.clampToAuthorized(listOf(mergedSpan), source, exclusions)
    if (checked.size != 1 || checked.single() != mergedSpan) return false

    val primarySlot = overlappingSlots[0]
    val primary = slots[primarySlot] ?: return false
    var mergedCandidate = primary
    for (i in 1 until overlappingSlots.size) {
        val otherSlot = overlappingSlots[i]
        val other = slots[otherSlot] ?: continue
        mergedCandidate = mergeSelectionHitMetadata(mergedCandidate, other.description, other.reasons.joinToString("；"))
            .copy(
                isFocus = mergedCandidate.isFocus || other.isFocus,
                readVerification = maxSelectionVerification(mergedCandidate.readVerification, other.readVerification),
            )
    }
    mergedCandidate = mergeSelectionHitMetadata(mergedCandidate, description, reason)
    val (secIdx, secTitle) = DistillSelectionProtocol.sectionForOffset(source.sections, mergedSpan.start)
    slots[primarySlot] = mergedCandidate.copy(
        range = mergedSpan,
        charLength = mergedSpan.length,
        sectionIndex = secIdx,
        sectionTitle = secTitle,
    )
    sameStatusIndex.remove(primarySlot)
    sameStatusIndex.add(primarySlot, mergedSpan)
    for (i in 1 until overlappingSlots.size) {
        val otherSlot = overlappingSlots[i]
        slots[otherSlot] = null
        sameStatusIndex.remove(otherSlot)
    }
    return true
}

private fun mergeSelectionHitMetadata(
    existing: DistillSelectionCandidate,
    description: String,
    reason: String,
): DistillSelectionCandidate {
    val nextReasons = buildList {
        addAll(existing.reasons)
        if (reason.isNotBlank() && reason !in existing.reasons) add(reason)
    }
    val nextDesc = when {
        existing.description.isBlank() -> description
        description.isBlank() || description in existing.description -> existing.description
        else -> "${existing.description} / $description"
    }
    return existing.copy(description = nextDesc, reasons = nextReasons)
}

private fun maxSelectionVerification(
    a: DistillSelectionReadVerification,
    b: DistillSelectionReadVerification,
): DistillSelectionReadVerification = when {
    a == DistillSelectionReadVerification.VERIFIED || b == DistillSelectionReadVerification.VERIFIED ->
        DistillSelectionReadVerification.VERIFIED
    a == DistillSelectionReadVerification.UNVERIFIED || b == DistillSelectionReadVerification.UNVERIFIED ->
        DistillSelectionReadVerification.UNVERIFIED
    else -> DistillSelectionReadVerification.UNREAD
}

/**
 * Sorted disjoint union of approved [DistillTextRange]s with O(log K) binary-search subtraction
 * and incremental merge insertion.
 */
internal class SelectionRangeIndex(initial: List<DistillTextRange> = emptyList()) {
    private val ranges: MutableList<DistillTextRange> =
        DistillSelectionProtocol.normalizeUnion(initial).toMutableList()

    fun snapshot(): List<DistillTextRange> = ranges.toList()

    fun subtract(part: DistillTextRange): List<DistillTextRange> {
        if (part.start >= part.end) return emptyList()
        if (ranges.isEmpty()) return listOf(part)

        var lo = 0
        var hi = ranges.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (ranges[mid].end <= part.start) lo = mid + 1 else hi = mid
        }

        var cursor = part.start
        var out: ArrayList<DistillTextRange>? = null
        var i = lo
        while (i < ranges.size) {
            val r = ranges[i]
            if (r.start >= part.end) break
            if (r.start > cursor) {
                if (out == null) out = ArrayList(2)
                out.add(DistillTextRange(cursor, minOf(r.start, part.end)))
            }
            if (r.end > cursor) cursor = r.end
            if (cursor >= part.end) return out ?: emptyList()
            i++
        }
        if (cursor < part.end) {
            if (out == null) return listOf(DistillTextRange(cursor, part.end))
            out.add(DistillTextRange(cursor, part.end))
        }
        return out ?: emptyList()
    }

    fun add(range: DistillTextRange) {
        if (range.start >= range.end) return
        var lo = 0
        var hi = ranges.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (ranges[mid].end < range.start) lo = mid + 1 else hi = mid
        }
        var mergedStart = range.start
        var mergedEnd = range.end
        var endIdx = lo
        while (endIdx < ranges.size && ranges[endIdx].start <= mergedEnd) {
            val r = ranges[endIdx]
            if (r.start < mergedStart) mergedStart = r.start
            if (r.end > mergedEnd) mergedEnd = r.end
            endIdx++
        }
        val merged = DistillTextRange(mergedStart, mergedEnd)
        if (lo == endIdx) {
            ranges.add(lo, merged)
        } else {
            ranges[lo] = merged
            if (endIdx > lo + 1) {
                ranges.subList(lo + 1, endIdx).clear()
            }
        }
    }
}

/**
 * Sorted interval index over stable candidate slot indices for a single `(materialId, blockId, status)`.
 * Bounds overlap / touch queries via binary search on `start` using the tracked maximum span.
 */
internal class CandidateSlotIndex {
    private data class Entry(
        val slotIdx: Int,
        val start: Int,
        val end: Int,
    )

    private val entries = ArrayList<Entry>()
    private val bySlot = HashMap<Int, Entry>()
    private var maxSpan: Long = 0L

    fun add(slotIdx: Int, range: DistillTextRange) {
        if (bySlot.containsKey(slotIdx)) remove(slotIdx)
        val entry = Entry(slotIdx, range.start, range.end)
        val span = (range.end.toLong() - range.start.toLong()).coerceAtLeast(0L)
        if (span > maxSpan) maxSpan = span
        val insertAt = lowerBound(entry.start, entry.slotIdx)
        entries.add(insertAt, entry)
        bySlot[slotIdx] = entry
    }

    fun remove(slotIdx: Int) {
        val existing = bySlot.remove(slotIdx) ?: return
        val idx = lowerBound(existing.start, existing.slotIdx)
        if (idx < entries.size && entries[idx].slotIdx == slotIdx) {
            entries.removeAt(idx)
            return
        }
        val fallback = entries.indexOfFirst { it.slotIdx == slotIdx }
        if (fallback >= 0) entries.removeAt(fallback)
    }

    fun findOverlapping(query: DistillTextRange): ArrayList<Int> {
        val out = ArrayList<Int>()
        if (entries.isEmpty() || query.start >= query.end) return out
        val minStart = query.start.toLong() - maxSpan
        var i = lowerBoundStart(minStart)
        while (i < entries.size) {
            val e = entries[i]
            if (e.start >= query.end) break
            if (e.end > query.start) {
                out.add(e.slotIdx)
            }
            i++
        }
        return out
    }

    fun findTouchingOrOverlapping(query: DistillTextRange): ArrayList<Int> {
        val out = ArrayList<Int>()
        if (entries.isEmpty()) return out
        val minStart = query.start.toLong() - maxSpan
        var i = lowerBoundStart(minStart)
        while (i < entries.size) {
            val e = entries[i]
            if (e.start > query.end) break
            if (e.end >= query.start) {
                out.add(e.slotIdx)
            }
            i++
        }
        return out
    }

    private fun lowerBound(start: Int, slotIdx: Int): Int {
        var lo = 0
        var hi = entries.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            val e = entries[mid]
            if (e.start < start || (e.start == start && e.slotIdx < slotIdx)) {
                lo = mid + 1
            } else {
                hi = mid
            }
        }
        return lo
    }

    private fun lowerBoundStart(minStart: Long): Int {
        if (minStart <= Int.MIN_VALUE.toLong()) return 0
        var lo = 0
        var hi = entries.size
        while (lo < hi) {
            val mid = (lo + hi) ushr 1
            if (entries[mid].start.toLong() < minStart) lo = mid + 1 else hi = mid
        }
        return lo
    }
}
