package me.rerere.rikkihub.data.distill

import android.content.Context
import android.util.Log
import androidx.room.withTransaction
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.service.DistillForegroundService
import me.rerere.rikkihub.service.compressionInputBudget
import me.rerere.rikkihub.service.knownContextWindow
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.tavern.token.TokenCounter

private const val TAG = "DistillJobService"

/** Request parameters for launching a single-document full/selection/partial distillation job. */
@Serializable
data class DistillStartJobParams(
    val operationId: String = Uuid.random().toString(),
    val styleId: String,
    /** Optional scope override; null uses the style's persisted extractScopeMode. */
    val scopeMode: DistillExtractScopeMode? = null,
    /** Optional explicit selection override for SELECTION scope. */
    val selectionOverride: DistillTextSelection? = null,
    /** Optional target mode override; null uses the style's persisted extractTargetMode. */
    val targetMode: DistillExtractTargetMode? = null,
    /** Optional explicit block IDs (or unique built-in keys) to extract. */
    val selectedBlockIds: List<String>? = null,
    /** Optional template ID override; null uses style's templateId or default config. */
    val templateIdOverride: String? = null,
    /** Optional in-memory template override (e.g. temporary prompt edits for this run). */
    val templateOverride: DistillTemplate? = null,
    /** Optional output format override for this run. */
    val outputFormatOverride: DistillOutputFormat? = null,
    /** Optional per-block temporary overrides for this run only. */
    val blockOverrides: Map<String, DistillBlockRunOverride> = emptyMap(),
    /** Optional custom supplement instruction override; null uses style's saved supplementText. */
    val supplementOverride: String? = null,
    /** Optional temporary model/effort/stream override for this run only. */
    val modelOverride: DistillModelSelection? = null,
    /** Optional pre-loaded distill config to avoid an extra lookup. */
    val defaultConfig: DistillConfig? = null,
    /** Prior job ID when started via explicit manual retry (increments attempt counter). */
    val retryOfJobId: String? = null,
    /** Optional style revision last seen by caller; rejected on mismatch instead of silently running on a changed draft. */
    val baseRevision: Long? = null,
    /** Optional source ID last seen by caller; rejected on mismatch. */
    val sourceId: String? = null,
    /** Optional source version last seen by caller; rejected on mismatch. */
    val sourceVersion: Long? = null,
    /** Optional exact full source text last seen by caller; rejected if it differs from persisted source text. */
    val sourceText: String? = null,
    /** How to divide an imported book that may not fit into one request. */
    val batchOptions: DistillBatchOptions = DistillBatchOptions(),
    /** Complete ordered list of active materials seen by the caller; null preserves legacy single-source protocol. */
    val materials: List<DistillMaterialRef>? = null,
    /** Multi-material mode (`combined` or `assigned`). */
    val materialMode: String = "combined",
    /** Optional confirmed AI selection work ID whose frozen ranges govern this run. */
    val selectionWorkId: String? = null,
)

/** Explicit user-triggered retry parameters (never triggered automatically). */
@Serializable
data class DistillRetryJobParams(
    val operationId: String = Uuid.random().toString(),
    val jobId: String,
    /** Set to `false` for manual non-streaming retry on stream-incompatible gateways. */
    val streamOverride: Boolean? = null,
    /** Optional replacement model/effort selection when retrying in-place. */
    val modelOverride: DistillModelSelection? = null,
    /** Optional replacement selection when narrowing input after budget/truncation error. */
    val selectionOverride: DistillTextSelection? = null,
    /** Optional replacement target block IDs when narrowing output blocks. */
    val selectedBlockIds: List<String>? = null,
    /** Optional replacement supplement instruction. */
    val supplementOverride: String? = null,
    /** The user accepts that batches with an unknown result may be charged twice. */
    val resendUnconfirmed: Boolean = false,
    /** Skip unfinished batches and write the style from the finished ones. */
    val useFinishedBatches: Boolean = false,
)

/**
 * Job snapshot enriched with transient execution metadata.
 *
 * Keeps AGY compaction/budget notices ([notices]) separate from [DistillJob.inputReceiptStatus]
 * and [DistillJob.errorCode] so none can mask another in mobile UI or Web API projections.
 */
@Serializable
data class DistillJobSnapshot(
    val job: DistillJob,
    val notices: DistillAgyNotices = DistillAgyNotices(),
    val transport: DistillTransportMode? = null,
    val deliveryAttempted: Boolean = false,
    val canRetryNonStream: Boolean = false,
    val inCurrentProcess: Boolean = false,
)

sealed interface DistillJobStartResult {
    data class Accepted(
        val job: DistillJob,
        val snapshot: DistillJobSnapshot,
        val reusedExisting: Boolean = false,
    ) : DistillJobStartResult

    data class Rejected(
        val errorCode: String,
        val selectionSnapshot: DistillModelSelection? = null,
        val activeJob: DistillJobBrief? = null,
        val currentStyleRevision: Long? = null,
        val currentSourceId: String? = null,
        val currentSourceVersion: Long? = null,
    ) : DistillJobStartResult
}

sealed interface DistillJobControlResult {
    data class Updated(
        val job: DistillJob,
        val snapshot: DistillJobSnapshot,
    ) : DistillJobControlResult

    data class NotFound(val jobId: String) : DistillJobControlResult
}

/**
 * Application-scoped manager for Distillation Phase 1 extraction jobs.
 *
 * Shared by mobile Compose (G2) and embedded Ktor Web API (F):
 * - Owns job execution on [appScope] so closing pages/browsers never cancels running jobs,
 * - Atomically validates caller-seen revision/source/selection and freezes source ID+version,
 *   exact selection, target block base contents, effective template/supplement/format, model,
 *   and restore generation in ONE Room transaction before dispatching,
 * - Replays only exact same-request operations in the same restore generation without treating
 *   a different active job or different scope as accepted,
 * - Explicit [retry] strictly reuses the prior job's frozen snapshot overlaid only with explicit
 *   user overrides (never expanding selection or switching model/source from live style edits),
 * - Enforces single-wrap `UsageRecorder.wrapOrSelf` (`UsageSource.DISTILL`) and `sensitiveContent=true`,
 * - Immediately clears temporary preview/finish state on `StreamChunk.Reset` while keeping usage,
 * - Implements honest Stop (withdraw/cancel + retain partial output) and single-batch Pause
 *   (mark pause intent without claiming remote pause; retain returned output in candidate),
 * - Reconciles orphaned active jobs AND BackupManager-frozen `NEEDS_VERIFICATION` jobs with
 *   preview text into visible incomplete candidates using frozen baselines without auto-retrying,
 * - Guards first-extract auto-apply against concurrent style edits, deletions, stale
 *   `activeJobId`/`activeJobAttempt`, and backup restore generation changes.
 */
class DistillJobService(
    private val context: Context,
    private val appScope: CoroutineScope,
    private val database: AppDatabase,
    private val settingsStore: SettingsStore,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder?,
    private val materials: DistillMaterialService,
    private val materialStore: DistillMaterialStore,
    private val templateLoader: DistillTemplateLoader = DistillTemplateLoader(context),
    private val restoreGenerationProvider: () -> String = { distillStorageRestoreGeneration(context) },
    private val clock: () -> Long = System::currentTimeMillis,
    private val foregroundKeepAlive: (jobId: String, acquire: Boolean) -> Unit = { jobId, acquire ->
        if (acquire) DistillForegroundService.acquire(context, jobId)
        else DistillForegroundService.release(context, jobId)
    },
) {
    private val dao: DistillDao get() = database.distillDao()
    val processToken: String = Uuid.random().toString()

    // Lock ordering: reconcileMutex -> runsMutex (never reversed).
    private val runsMutex = Mutex()
    private val batchExecutor = DistillBatchExecutor(database, materialStore, providerManager, usageRecorder, clock)
    private val reconcileMutex = Mutex()
    @Volatile
    private var reconciledGeneration: String? = null

    private val activeRuns = LinkedHashMap<String, ActiveRun>()
    private val activeRunIds = ConcurrentHashMap.newKeySet<String>()
    private val liveSnapshots = MutableStateFlow<Map<String, DistillJobSnapshot>>(emptyMap())
    private val runtimeMetaByJob = ConcurrentHashMap<String, JobRuntimeMeta>()

    private class ActiveRun(
        val jobId: String,
        val styleId: String,
        val attempt: Int,
        val restoreGeneration: String,
        val seq: AtomicLong,
        scope: CoroutineScope,
        writePreview: suspend (ActiveRun, PreviewPersistSnapshot, PreviewCommittedState?) -> PreviewWriteResult,
        val resetEpoch: AtomicLong = AtomicLong(0L),
        val stopRequested: AtomicBoolean = AtomicBoolean(false),
        val pauseRequested: AtomicBoolean = AtomicBoolean(false),
        val started: AtomicBoolean = AtomicBoolean(false),
        val foregroundAcquired: AtomicBoolean = AtomicBoolean(false),
        val capture: DistillAttemptCapture = DistillAttemptCapture(),
        @Volatile var coroutineJob: Job? = null,
    ) {
        val previewWriter: DistillPreviewWriter = DistillPreviewWriter(scope) { snap, committed ->
            writePreview(this, snap, committed)
        }
    }

    private fun detachActiveRunLocked(run: ActiveRun) {
        if (activeRuns[run.jobId] === run) {
            activeRuns.remove(run.jobId)
            activeRunIds.remove(run.jobId)
        }
    }

    private suspend fun detachActiveRun(run: ActiveRun) {
        runsMutex.withLock {
            detachActiveRunLocked(run)
        }
    }

    private fun acquireForeground(run: ActiveRun) {
        if (run.foregroundAcquired.compareAndSet(false, true)) {
            foregroundKeepAlive(run.jobId, true)
        }
    }

    private fun releaseForeground(run: ActiveRun) {
        if (run.foregroundAcquired.compareAndSet(true, false)) {
            runCatching { foregroundKeepAlive(run.jobId, false) }
        }
    }

    private data class JobRuntimeMeta(
        val attempt: Int,
        val notices: DistillAgyNotices = DistillAgyNotices(),
        val transport: DistillTransportMode? = null,
        val deliveryAttempted: Boolean = false,
        val canRetryNonStream: Boolean = false,
        val updatedAt: Long = 0L,
    )

    private data class RunInstructions(val supplement: String, val reference: String) {
        val text = DistillPrompt.instructions(supplement, reference)
    }

    private data class PreparedExecution(
        val targetStyleRevision: Long,
        val isFirstExtract: Boolean,
        val boundTemplate: DistillTemplate,
        val effectiveOutputFormat: DistillOutputFormat,
        val targetBlockBaseContents: Map<String, String>,
        val assembled: DistillAssembledPrompt,
        val target: DistillResolvedTarget,
        val batching: PreparedBatching? = null,
        val materialMode: String = MATERIAL_MODE_COMBINED,
        val selectionWorkId: String? = null,
        val uncoveredBlockIds: List<String> = emptyList(),
        val groups: List<PreparedGroupExecution> = emptyList(),
        val batchOptions: DistillBatchOptions = DistillBatchOptions(),
    )

    /** One physically isolated purpose group (disjoint target blocks sharing identical source ranges). */
    private data class PreparedGroupExecution(
        val groupId: String,
        val blockIds: List<String>,
        val globalSlots: List<DistillPromptSlot>,
        val localRequest: DistillPromptRequest,
        val localAssembled: DistillAssembledPrompt,
        val sourceSpecs: List<FrozenJobSourceSpec>,
        val sourceMetaByMaterialId: Map<String, DistillBatchSourceMeta>,
        val sourceRangesByMaterialId: Map<String, List<DistillTextRange>>,
        val isMultiBook: Boolean,
        val isSampled: Boolean,
        val isExcerpt: Boolean,
        val observationPromptKeyByMaterialId: Map<String, String>,
        val synthesisPromptKey: String,
        val noteTokens: Int?,
        val totalChars: Int,
        val totalTokens: Int,
    ) {
        val generalPrompt: String get() = localRequest.generalPromptOverride ?: localRequest.template.generalPrompt
    }

    /** Frozen material snapshot loaded inside the acceptance transaction without reading full book texts. */
    private data class LoadedMaterialSnapshot(
        val entity: DistillMaterialEntity,
        val sections: List<DistillMaterialSection>,
        val allowed: List<DistillTextRange>,
        val sampling: DistillSampling,
        val rawBlockIds: List<String>,
        val boundBlockIds: List<String>,
        val effectiveRanges: List<DistillTextRange>,
        val blockRanges: Map<String, List<DistillTextRange>>,
        val totalBodyChars: Int,
        val isExcerpt: Boolean,
        val isSampled: Boolean,
        val hasParseGaps: Boolean,
        val pendingScanPages: Int,
    ) {
        fun toFrozenSpec(orderIndex: Int): FrozenJobSourceSpec = FrozenJobSourceSpec(
            materialId = entity.id,
            revision = entity.revision,
            orderIndex = orderIndex,
            title = entity.title,
            textFile = entity.textFile,
            ranges = effectiveRanges,
            allowed = allowed,
            blockRanges = blockRanges,
            blockIds = boundBlockIds,
            sampling = sampling,
            charLength = effectiveRanges.sumOf { it.length },
            totalBodyChars = totalBodyChars,
            isExcerpt = isExcerpt,
            isSampled = isSampled,
            hasParseGaps = hasParseGaps,
            pendingScanPages = pendingScanPages,
        )

        fun toBatchSourceMeta(): DistillBatchSourceMeta = DistillBatchSourceMeta(
            materialId = entity.id,
            title = entity.title,
            textFile = entity.textFile,
            sections = sections,
            isSampled = isSampled,
        )
    }

    /** What a job needs to read a book in parts, or to start doing so when one request turns out too long. */
    private data class PreparedBatching(
        val request: DistillPromptRequest,
        val builtIns: DistillBuiltInTemplates,
        val slots: List<DistillPromptSlot>,
        val promptKey: String,
        /** The whole selection as one batch; null when the job may not be divided any further than it is. */
        val whole: DistillBatchPlan? = null,
        val textFile: String? = null,
        val noteTokens: Int? = null,
        val useFinishedOnly: Boolean = false,
    ) {
        val generalPrompt: String get() = request.generalPromptOverride ?: request.template.generalPrompt
    }

    /** Batches to store with a new job; empty when it starts as a single request. */
    private data class AcceptedBatches(
        val batching: PreparedBatching,
        val rows: List<DistillBatchEntity>,
    )

    private data class FrozenSourceRowWithSections(
        val row: DistillJobSourceEntity,
        val sections: List<DistillMaterialSection>,
        val reusableSectionsBlobId: String? = null,
    )

    private sealed interface TxStartOutcome {
        data class Created(
            val job: DistillJob,
            val execution: PreparedExecution,
        ) : TxStartOutcome

        data class Replayed(
            val job: DistillJob,
        ) : TxStartOutcome

        data class Rejected(
            val rejection: DistillJobStartResult.Rejected,
        ) : TxStartOutcome
    }

    private sealed interface CurrentSourceLoad {
        data class Present(
            val source: DistillSource,
            val contentBlobId: String,
        ) : CurrentSourceLoad

        data object Missing : CurrentSourceLoad
        data object Inconsistent : CurrentSourceLoad
        data object Unavailable : CurrentSourceLoad
    }

    private sealed interface SelectionCheck {
        data class Valid(
            val normalized: DistillTextSelection,
            val slicedText: String,
        ) : SelectionCheck

        data class Invalid(val errorCode: String) : SelectionCheck
    }

    @Serializable
    private data class FrozenJobSourceSpec(
        val materialId: String,
        val revision: Long,
        val orderIndex: Int = 0,
        val title: String = "",
        val textFile: String = "",
        val ranges: List<DistillTextRange> = emptyList(),
        val allowed: List<DistillTextRange> = emptyList(),
        val blockRanges: Map<String, List<DistillTextRange>> = emptyMap(),
        val blockIds: List<String> = emptyList(),
        val sampling: DistillSampling = DistillSampling(),
        val charLength: Int = 0,
        val totalBodyChars: Int = 0,
        val isExcerpt: Boolean = false,
        val isSampled: Boolean = false,
        val hasParseGaps: Boolean = false,
        val pendingScanPages: Int = 0,
    )

    @Serializable
    private data class FrozenPurposeGroupSpec(
        val groupId: String,
        val blockIds: List<String> = emptyList(),
        val sourceMaterialIds: List<String> = emptyList(),
        val sourceRangesByMaterialId: Map<String, List<DistillTextRange>> = emptyMap(),
        val isSampled: Boolean = false,
        val isExcerpt: Boolean = false,
    )

    @Serializable
    private data class DistillSeparateItemReceipt(
        val parentOperationId: String,
        val parentStyleId: String,
        val parentMaterialId: String,
        val childStyleId: String,
        val childMaterialId: String,
        val childJobOperationId: String,
        val fingerprint: String = "",
    )

    @Serializable
    private data class DistillJobFrozenBasis(
        val jobId: String,
        val operationId: String,
        val styleId: String,
        val restoreGeneration: String,
        val targetStyleRevision: Long,
        val isFirstExtract: Boolean,
        val sourceId: String? = null,
        val sourceVersion: Long = 0L,
        val sourceTitle: String = "",
        val sourceSha256: String = "",
        val isExcerpt: Boolean = false,
        val scopeMode: DistillExtractScopeMode = DistillExtractScopeMode.FULL,
        val selection: DistillTextSelection? = null,
        val targetMode: DistillExtractTargetMode = DistillExtractTargetMode.FULL,
        val selectedBlockIds: List<String>? = null,
        val expectedBlocks: List<DistillExpectedBlock> = emptyList(),
        val targetBlockBaseContents: Map<String, String> = emptyMap(),
        val baseBlocks: List<DistillBlock> = emptyList(),
        val templateId: String,
        val boundTemplate: DistillTemplate,
        val outputFormat: DistillOutputFormat = DistillOutputFormat(),
        val blockOverrides: Map<String, DistillBlockRunOverride> = emptyMap(),
        val supplementText: String = "",
        val habitReference: String = "",
        val modelSelection: DistillModelSelection = DistillModelSelection(),
        val retryOfJobId: String? = null,
        val requestFingerprint: String = "",
        val batchOptions: DistillBatchOptions = DistillBatchOptions(),
        val materialMode: String = MATERIAL_MODE_COMBINED,
        val selectionWorkId: String? = null,
        val sources: List<FrozenJobSourceSpec> = emptyList(),
        val purposeGroups: List<FrozenPurposeGroupSpec> = emptyList(),
        val uncoveredBlockIds: List<String> = emptyList(),
    )

    @Serializable
    private data class FingerprintBlockOverride(
        val key: String,
        val value: DistillBlockRunOverride,
    )

    @Serializable
    private data class StartRequestFingerprintPayload(
        val kind: String = "start",
        val styleId: String,
        val baseRevision: Long? = null,
        val sourceId: String? = null,
        val sourceVersion: Long? = null,
        val sourceTextDigest: String? = null,
        val scopeMode: DistillExtractScopeMode? = null,
        val selectionOverride: DistillTextSelection? = null,
        val targetMode: DistillExtractTargetMode? = null,
        val selectedBlockIds: List<String>? = null,
        val templateIdOverride: String? = null,
        val templateOverride: DistillTemplate? = null,
        val outputFormatOverride: DistillOutputFormat? = null,
        val blockOverrides: List<FingerprintBlockOverride> = emptyList(),
        val supplementOverride: String? = null,
        val modelOverride: DistillModelSelection? = null,
        val retryOfJobId: String? = null,
        val batchOptions: DistillBatchOptions = DistillBatchOptions(),
        val materials: List<DistillMaterialRef>? = null,
        val materialMode: String = MATERIAL_MODE_COMBINED,
        val selectionWorkId: String? = null,
    )

    @Serializable
    private data class RetryRequestFingerprintPayload(
        val kind: String = "retry",
        val jobId: String,
        val streamOverride: Boolean? = null,
        val modelOverride: DistillModelSelection? = null,
        val selectionOverride: DistillTextSelection? = null,
        val selectedBlockIds: List<String>? = null,
        val supplementOverride: String? = null,
        val resendUnconfirmed: Boolean = false,
        val useFinishedBatches: Boolean = false,
    )

    /**
     * Resolve effective model/provider/effort/transport without launching a job.
     * Useful for UI validation (SIWC warning, missing/disabled model in-place replacement).
     */
    fun resolveModelPreview(
        requestSelection: DistillModelSelection? = null,
        styleSelection: DistillModelSelection? = null,
        configDefaultSelection: DistillModelSelection? = null,
    ): DistillModelResolution = DistillGeneration.resolveTarget(
        settings = settingsStore.settingsFlow.value,
        requestSelection = requestSelection,
        styleSelection = styleSelection,
        configDefaultSelection = configDefaultSelection,
    )

    /** How much source text fits next to the saved template and supplement; null when the style is gone. */
    suspend fun capacity(styleId: String, modelOverride: DistillModelSelection?): DistillCapacity? =
        withContext(Dispatchers.IO) {
            val builtIns = templateLoader.loadBuiltIns()
            database.withTransaction {
                val styleRow = dao.getStyle(styleId)?.takeIf { it.deletedAt == null } ?: return@withTransaction null
                val config = loadDefaultConfigInTx()
                val resolution = resolveModelPreview(
                    requestSelection = modelOverride,
                    styleSelection = DistillEntityCodec.decodeModelSelection(styleRow.modelConfigJson),
                    configDefaultSelection = config?.defaultModel,
                )
                val target = (resolution as? DistillModelResolution.Ready)?.target
                    ?: return@withTransaction DistillCapacity()
                val template = decodeTemplateBlobInTx(styleRow.templateSnapshotBlobId)
                    ?: templateLoader.resolveTemplate(styleRow.templateId, loadUserTemplatesInTx())
                val prompt = DistillPrompt.assemble(
                    request = DistillPromptRequest(
                        template = DistillPrompt.bindTemplateToStyle(template, loadStyleBlocksInTx(styleId)),
                        sourceText = "",
                        outputFormatOverride = DistillEntityCodec.decodeOutputFormat(styleRow.outputFormatJson),
                        customInstruction = DistillPrompt.instructions(
                            DistillChunkCodec.readBlob(dao, styleRow.supplementBlobId), config?.enabledHabitReference.orEmpty(),
                        ),
                    ),
                    builtIns = builtIns,
                )
                DistillCapacity(
                    modelName = target.model.displayName.ifBlank { target.model.modelId },
                    contextWindow = target.model.knownContextWindow(),
                    availableTokens = compressionInputBudget(target.model, target.params.maxTokens)
                        ?.let { maxOf(0, it - TokenCounter.count(prompt.systemPrompt)) },
                )
            }
        }

    /**
     * Reconcile any in-flight jobs left by a dead process or brought in by a backup restore,
     * including `NEEDS_VERIFICATION` jobs already frozen by `BackupManager` that still hold
     * streaming preview/output without a materialized candidate.
     *
     * Never auto-resends or auto-retries. Uses only frozen target-block baselines (never live
     * style text) when constructing visible incomplete candidates.
     */
    suspend fun reconcileOrphanedJobs(): List<DistillJob> = withContext(Dispatchers.IO) {
        reconcileMutex.withLock {
            val currentGen = requireRestoreGeneration()
            val now = clock()

            val updatedJobs = runsMutex.withLock {
                val heldJobIds = activeRuns.keys.toSet()
                val reconciledList = database.withTransaction {
                    val attentionRows = dao.listAttentionJobs()
                    val legacySuperseded = dao.findLegacySupersededJobIdsInTx(
                        candidates = attentionRows,
                        backfillRetryMarkers = true,
                    )
                    val allPreviews = dao.listAllJobPreviews()
                    val previewByJobId = allPreviews.associateBy { it.jobId }
                    val candidates = buildList {
                        addAll(dao.listOrphanedInFlightJobs(processToken, currentGen))
                        for (attention in attentionRows) {
                            if (attention.id !in legacySuperseded && none { it.id == attention.id }) {
                                add(attention)
                            }
                        }
                        for (preview in allPreviews) {
                            if (preview.jobId !in heldJobIds && none { it.id == preview.jobId }) {
                                val job = dao.getJob(preview.jobId)
                                if (job != null) add(job)
                            }
                        }
                    }
                    if (candidates.isEmpty()) {
                        return@withTransaction emptyList<DistillJob>()
                    }

                    val results = ArrayList<DistillJob>()
                    for (stale in candidates) {
                        val fresh = dao.getJob(stale.id) ?: continue
                        val status = DistillEntityCodec.parseJobStatus(fresh.status)
                        val ownedHere = status.isActive &&
                            fresh.id in heldJobIds &&
                            fresh.processToken == processToken &&
                            fresh.restoreGeneration == currentGen
                        if (ownedHere) continue

                        val previewRow = previewByJobId[fresh.id] ?: dao.getJobPreview(fresh.id)
                        val resolvedPreview = DistillJobPreviewMerge.resolve(fresh, previewRow)

                        val isOrphanedActive = status.isActive
                        val isFrozenNeedsCandidate = status == DistillJobStatus.NEEDS_VERIFICATION && (
                            resolvedPreview.hasStreamingPreview ||
                                previewRow != null ||
                                (fresh.candidateId == null && !fresh.outputBlobId.isNullOrBlank()) ||
                                (fresh.finishedAt == null && fresh.processToken.isEmpty())
                            )
                        if (!isOrphanedActive && !isFrozenNeedsCandidate) {
                            // Clean up orphaned preview rows belonging to already-terminal or non-attention jobs.
                            if (previewRow != null) {
                                dao.deleteJobPreview(fresh.id)
                                if (previewRow.previewBlobId.isNotBlank() &&
                                    previewRow.previewBlobId != fresh.outputBlobId
                                ) {
                                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, previewRow.previewBlobId)
                                }
                            }
                            continue
                        }

                        val styleRow = dao.getStyle(fresh.styleId)
                        val styleAlive = styleRow != null && styleRow.deletedAt == null

                        val existingOutputText = DistillChunkCodec.readBlob(dao, fresh.outputBlobId)
                            .takeIf { it.isNotBlank() }
                        val previewBlobId = resolvedPreview.previewBlobId
                        val previewText = DistillChunkCodec.readBlob(dao, previewBlobId)
                            .takeIf { it.isNotBlank() }
                        val retainedText = existingOutputText ?: previewText

                        var candidateId = fresh.candidateId
                        var outputBlobId = fresh.outputBlobId
                        if (retainedText != null) {
                            if (outputBlobId.isNullOrBlank()) {
                                outputBlobId = if (existingOutputText == null && !previewBlobId.isNullOrBlank()) {
                                    previewBlobId
                                } else {
                                    DistillChunkCodec.writeBlob(dao, retainedText)
                                }
                            }
                            if (candidateId == null && styleAlive) {
                                val frozenBasis = loadFrozenBasisInTx(fresh.id)
                                val expectedBlocks = frozenBasis?.expectedBlocks?.takeIf { it.isNotEmpty() }
                                    ?: DistillEntityCodec.decodeExpectedBlocks(fresh.expectedBlocksJson)
                                val templateSnap = frozenBasis?.boundTemplate
                                    ?: decodeTemplateBlobInTx(fresh.templateSnapshotBlobId)
                                val parseResult = DistillPrompt.parseResultForExpectedBlocks(
                                    rawOutput = retainedText,
                                    expectedBlocks = expectedBlocks,
                                    tier = templateSnap?.tier ?: DistillTier.BRIEF,
                                )
                                val frozenBaseByBlock = frozenBasis?.targetBlockBaseContents ?: emptyMap()
                                candidateId = persistCandidateInTx(
                                    styleId = fresh.styleId,
                                    jobId = fresh.id,
                                    attempt = fresh.attempt,
                                    baseStyleRevision = fresh.targetStyleRevision,
                                    isCompleteOutput = false,
                                    status = DistillCandidateStatus.INCOMPLETE,
                                    rawText = retainedText,
                                    payload = parseResult.toCandidatePayload(frozenBaseByBlock, templateSnap),
                                    now = now,
                                )
                            }
                        }

                        val oldLegacyPreviewBlob = fresh.streamingPreviewBlobId
                        val oldPreviewTableBlob = previewRow?.previewBlobId?.takeIf { it.isNotBlank() }
                        val changed = isOrphanedActive ||
                            !oldLegacyPreviewBlob.isNullOrBlank() ||
                            previewRow != null ||
                            candidateId != fresh.candidateId ||
                            outputBlobId != fresh.outputBlobId ||
                            fresh.finishedAt == null ||
                            fresh.processToken.isNotEmpty()
                        if (!changed) continue

                        val nextSeq = maxOf(fresh.seq, resolvedPreview.seq) + 1L
                        val reconciled = fresh.copy(
                            status = DistillJobStatus.NEEDS_VERIFICATION.name,
                            processToken = "",
                            outputConfirmed = false,
                            streamingPreviewBlobId = null,
                            outputBlobId = outputBlobId,
                            candidateId = candidateId,
                            usageJson = resolvedPreview.usageJson,
                            finishedAt = fresh.finishedAt ?: now,
                            updatedAt = now,
                            seq = nextSeq,
                        )
                        dao.updateJob(reconciled)
                        if (previewRow != null) {
                            dao.deleteJobPreview(fresh.id)
                        }
                        val blobsToGc = LinkedHashSet<String>()
                        oldLegacyPreviewBlob?.takeIf { it.isNotBlank() && it != outputBlobId }?.let(blobsToGc::add)
                        oldPreviewTableBlob?.takeIf { it != outputBlobId }?.let(blobsToGc::add)
                        for (blobId in blobsToGc) {
                            DistillChunkCodec.deleteBlobIfUnreferenced(dao, blobId)
                        }
                        results.add(hydrateJobInTx(reconciled))
                    }
                    results
                }
                reconciledGeneration = currentGen
                reconciledList
            }

            // Evict any cached live snapshots belonging to an older restore generation.
            liveSnapshots.update { current ->
                if (current.values.all { it.job.restoreGeneration == currentGen }) {
                    current
                } else {
                    current.filterValues { it.job.restoreGeneration == currentGen }
                }
            }

            for (job in updatedJobs) {
                publishSnapshot(buildSnapshot(job, inCurrentProcess = false))
            }
            updatedJobs
        }
    }

    /**
     * Accept and start a distillation job.
     *
     * Atomically checks idempotent same-request replay, verifies caller-seen `baseRevision`,
     * `sourceId`, `sourceVersion`, `sourceText`, and exact `selection`, and freezes source,
     * selection, target block base contents, effective template/supplement/format, model, and
     * restore generation inside ONE Room transaction before launching execution.
     */
    suspend fun start(params: DistillStartJobParams): DistillJobStartResult = withContext(Dispatchers.IO) {
        if (params.operationId.isBlank()) {
            return@withContext DistillJobStartResult.Rejected(DistillErrorCodes.OPERATION_CONFLICT)
        }
        val builtIns = templateLoader.loadBuiltIns()
        val settingsSnapshot = settingsStore.settingsFlow.value
        val callerFingerprint = computeStartRequestFingerprint(params)

        acceptJobWhenReconciled { currentGen, now ->
            acceptStartInTx(
                params = params,
                callerFingerprint = callerFingerprint,
                builtIns = builtIns,
                settingsSnapshot = settingsSnapshot,
                currentGen = currentGen,
                now = now,
            )
        }
    }

    /**
     * Launches independent distillation styles and jobs for each requested material in order.
     *
     * Idempotent by `(params.operationId, materialId)` inside the current restore generation:
     * repeated clicks or retried requests never create duplicate styles or jobs. Each child style
     * copies only the current effective template, model, output format, supplement, and its own
     * material (reusing immutable `.text` / `.orig` files) without copying old finished content,
     * versions, candidates, or assistant links. When [params.selectionWorkId] is provided, ranges
     * are resolved strictly under the parent style before mapping onto each child style.
     */
    suspend fun startSeparate(params: DistillStartJobParams): List<DistillJobStartResult> = withContext(Dispatchers.IO) {
        val requestedRefs = params.materials
        if (params.operationId.isBlank() || !params.retryOfJobId.isNullOrBlank()) {
            val count = requestedRefs?.size?.coerceAtLeast(1) ?: 1
            return@withContext List(count) { DistillJobStartResult.Rejected(DistillErrorCodes.OPERATION_CONFLICT) }
        }
        if (requestedRefs == null || requestedRefs.isEmpty()) {
            return@withContext listOf(DistillJobStartResult.Rejected(DistillErrorCodes.EMPTY_SOURCE))
        }
        val seenIds = HashSet<String>(requestedRefs.size)
        if (requestedRefs.any { it.id.isBlank() || it.revision < 1L || !seenIds.add(it.id) }) {
            return@withContext List(requestedRefs.size) { DistillJobStartResult.Rejected(DistillErrorCodes.OPERATION_CONFLICT) }
        }

        val builtIns = templateLoader.loadBuiltIns()
        val settingsSnapshot = settingsStore.settingsFlow.value
        val callerFingerprint = computeStartRequestFingerprint(params)

        acceptJobBatchWhenReconciled { currentGen, now ->
            acceptSeparateBatchInTx(
                params = params,
                requestedRefs = requestedRefs,
                callerFingerprint = callerFingerprint,
                builtIns = builtIns,
                settingsSnapshot = settingsSnapshot,
                currentGen = currentGen,
                now = now,
            )
        }
    }

    /**
     * Explicit user-initiated retry of an existing job.
     *
     * Never triggered automatically. Reconstructs the retry strictly from the prior job's frozen
     * snapshot overlaid only with explicit retry overrides (`streamOverride`, `modelOverride`,
     * `selectionOverride`, `selectedBlockIds`, `supplementOverride`), never reading live style
     * edits to expand selection or switch model/template/source.
     */
    suspend fun retry(params: DistillRetryJobParams): DistillJobStartResult = withContext(Dispatchers.IO) {
        if (params.operationId.isBlank()) {
            return@withContext DistillJobStartResult.Rejected(DistillErrorCodes.OPERATION_CONFLICT)
        }
        val builtIns = templateLoader.loadBuiltIns()
        val settingsSnapshot = settingsStore.settingsFlow.value
        val callerFingerprint = computeRetryRequestFingerprint(params)

        acceptJobWhenReconciled { currentGen, now ->
            acceptRetryInTx(
                params = params,
                callerFingerprint = callerFingerprint,
                builtIns = builtIns,
                settingsSnapshot = settingsSnapshot,
                currentGen = currentGen,
                now = now,
            )
        }
    }

    private suspend fun acceptJobWhenReconciled(
        acceptInTx: suspend (currentGen: String, now: Long) -> TxStartOutcome,
    ): DistillJobStartResult {
        while (true) {
            currentCoroutineContext().ensureActive()
            ensureReconciled()
            val result: DistillJobStartResult? = runsMutex.withLock {
                val currentGen = requireRestoreGeneration()
                if (reconciledGeneration != currentGen) {
                    return@withLock null
                }

                val now = clock()
                val txOutcome = database.withTransaction {
                    acceptInTx(currentGen, now)
                }

                finalizeStartOutcomeLocked(txOutcome, currentGen, now)
            }
            if (result != null) return result
        }
    }

    private suspend fun acceptJobBatchWhenReconciled(
        acceptInTx: suspend (currentGen: String, now: Long) -> List<TxStartOutcome>,
    ): List<DistillJobStartResult> {
        while (true) {
            currentCoroutineContext().ensureActive()
            ensureReconciled()
            val results: List<DistillJobStartResult>? = runsMutex.withLock {
                val currentGen = requireRestoreGeneration()
                if (reconciledGeneration != currentGen) {
                    return@withLock null
                }

                val now = clock()
                val txOutcomes = database.withTransaction {
                    acceptInTx(currentGen, now)
                }

                txOutcomes.map { finalizeStartOutcomeLocked(it, currentGen, now) }
            }
            if (results != null) return results
        }
    }

    private fun finalizeStartOutcomeLocked(
        txOutcome: TxStartOutcome,
        currentGen: String,
        now: Long,
    ): DistillJobStartResult = when (txOutcome) {
        is TxStartOutcome.Rejected -> txOutcome.rejection
        is TxStartOutcome.Replayed -> {
            val replayedJob = txOutcome.job
            val live = liveSnapshots.value[replayedJob.id]
            val snapshot = if (live != null && live.job.attempt == replayedJob.attempt && live.job.seq >= replayedJob.seq) {
                live
            } else {
                buildSnapshot(replayedJob)
            }
            publishSnapshot(snapshot)
            DistillJobStartResult.Accepted(snapshot.job, snapshot, reusedExisting = true)
        }
        is TxStartOutcome.Created -> {
            val hydrated = txOutcome.job
            val execution = txOutcome.execution
            recordRuntimeMeta(
                jobId = hydrated.id,
                meta = JobRuntimeMeta(
                    attempt = hydrated.attempt,
                    notices = DistillAgyNotices(),
                    transport = execution.target.transport,
                    canRetryNonStream = false,
                    updatedAt = now,
                ),
            )

            val run = ActiveRun(
                jobId = hydrated.id,
                styleId = hydrated.styleId,
                attempt = hydrated.attempt,
                restoreGeneration = currentGen,
                seq = AtomicLong(hydrated.seq),
                scope = appScope,
                writePreview = { activeRun, snap, committed ->
                    persistStreamingPreview(activeRun, snap, committed)
                },
            )
            activeRuns[hydrated.id] = run
            activeRunIds.add(hydrated.id)

            val initialSnapshot = DistillJobSnapshot(
                job = hydrated,
                notices = DistillAgyNotices(),
                transport = execution.target.transport,
                canRetryNonStream = false,
                inCurrentProcess = true,
            )
            publishSnapshot(initialSnapshot)

            run.coroutineJob = appScope.launch(Dispatchers.IO) {
                executeActiveRun(run, hydrated, execution)
            }

            DistillJobStartResult.Accepted(hydrated, initialSnapshot, reusedExisting = false)
        }
    }

    /**
     * Stop a job: withdraw queued request before dispatch or cancel in-flight request while
     * preserving any visible output already received into an incomplete candidate.
     */
    suspend fun stop(jobId: String): DistillJobControlResult = withContext(Dispatchers.IO) {
        ensureReconciledForObservation()
        val now = clock()
        var toCancel: Job? = null
        var updated: DistillJobSnapshot? = null

        runsMutex.withLock {
            val run = activeRuns[jobId]
            if (run != null) {
                val coroutine = run.coroutineJob
                if (coroutine == null || coroutine.isCompleted) {
                    detachActiveRunLocked(run)
                } else {
                    run.stopRequested.set(true)
                    val requestedSeq = run.seq.incrementAndGet()
                    val updatedJob = database.withTransaction {
                        val entity = dao.getJob(jobId) ?: return@withTransaction null
                        val status = DistillEntityCodec.parseJobStatus(entity.status)
                        if (!status.isActive) return@withTransaction hydrateJobInTx(entity)
                        val previewRow = dao.getJobPreview(jobId)
                        val resolvedPreview = DistillJobPreviewMerge.resolve(entity, previewRow)
                        val nextSeq = maxOf(maxOf(entity.seq, resolvedPreview.seq) + 1L, requestedSeq)
                        advanceSeqAtLeast(run.seq, nextSeq)
                        val nextEntity = entity.copy(
                            status = DistillJobStatus.STOPPING.name,
                            stopRequested = true,
                            usageJson = resolvedPreview.usageJson,
                            updatedAt = now,
                            seq = nextSeq,
                        )
                        dao.updateJob(nextEntity)
                        hydrateJobInTx(nextEntity)
                    }
                    if (updatedJob == null) {
                        detachActiveRunLocked(run)
                    } else if (!updatedJob.status.isActive) {
                        detachActiveRunLocked(run)
                        val snap = buildSnapshot(updatedJob, inCurrentProcess = false)
                        publishSnapshot(snap)
                        updated = snap
                    } else {
                        val snap = buildSnapshot(updatedJob, inCurrentProcess = true)
                        publishSnapshot(snap)
                        updated = snap
                        if (run.started.get()) {
                            toCancel = coroutine
                        }
                    }
                }
            }
        }

        if (toCancel != null) {
            toCancel?.cancel(CancellationException("distill_job_stopped"))
        }
        updated?.let { return@withContext DistillJobControlResult.Updated(it.job, it) }

        // Not active in this process: reconcile DB state directly if still active or return current terminal job.
        val current = database.withTransaction {
            val entity = dao.getJob(jobId) ?: return@withTransaction null
            val status = DistillEntityCodec.parseJobStatus(entity.status)
            if (!status.isActive) return@withTransaction hydrateJobInTx(entity)

            val styleRow = dao.getStyle(entity.styleId)
            val styleAlive = styleRow != null && styleRow.deletedAt == null

            val previewRow = dao.getJobPreview(entity.id)
            val resolvedPreview = DistillJobPreviewMerge.resolve(entity, previewRow)
            val existingOutputText = DistillChunkCodec.readBlob(dao, entity.outputBlobId)
                .takeIf { it.isNotBlank() }
            val previewBlobId = resolvedPreview.previewBlobId
            val previewText = DistillChunkCodec.readBlob(dao, previewBlobId)
                .takeIf { it.isNotBlank() }
            val retainedText = existingOutputText ?: previewText
            var candidateId = entity.candidateId
            var outputBlobId = entity.outputBlobId
            if (retainedText != null) {
                if (outputBlobId.isNullOrBlank()) {
                    outputBlobId = if (existingOutputText == null && !previewBlobId.isNullOrBlank()) {
                        previewBlobId
                    } else {
                        DistillChunkCodec.writeBlob(dao, retainedText)
                    }
                }
                if (candidateId == null && styleAlive) {
                    val frozenBasis = loadFrozenBasisInTx(entity.id)
                    val expectedBlocks = frozenBasis?.expectedBlocks?.takeIf { it.isNotEmpty() }
                        ?: DistillEntityCodec.decodeExpectedBlocks(entity.expectedBlocksJson)
                    val templateSnap = frozenBasis?.boundTemplate
                        ?: decodeTemplateBlobInTx(entity.templateSnapshotBlobId)
                    val parseResult = DistillPrompt.parseResultForExpectedBlocks(
                        rawOutput = retainedText,
                        expectedBlocks = expectedBlocks,
                        tier = templateSnap?.tier ?: DistillTier.BRIEF,
                    )
                    val frozenBaseByBlock = frozenBasis?.targetBlockBaseContents ?: emptyMap()
                    candidateId = persistCandidateInTx(
                        styleId = entity.styleId,
                        jobId = entity.id,
                        attempt = entity.attempt,
                        baseStyleRevision = entity.targetStyleRevision,
                        isCompleteOutput = false,
                        status = DistillCandidateStatus.INCOMPLETE,
                        rawText = retainedText,
                        payload = parseResult.toCandidatePayload(frozenBaseByBlock, templateSnap),
                        now = now,
                    )
                }
            }
            val oldLegacyPreview = entity.streamingPreviewBlobId
            val oldPreviewTableBlob = previewRow?.previewBlobId?.takeIf { it.isNotBlank() }
            val nextSeq = maxOf(entity.seq, resolvedPreview.seq) + 1L
            val nextEntity = entity.copy(
                status = DistillJobStatus.STOPPED.name,
                processToken = "",
                stopRequested = true,
                outputConfirmed = false,
                streamingPreviewBlobId = null,
                outputBlobId = outputBlobId,
                candidateId = candidateId,
                usageJson = resolvedPreview.usageJson,
                errorCode = null,
                finishedAt = entity.finishedAt ?: now,
                updatedAt = now,
                seq = nextSeq,
            )
            dao.updateJob(nextEntity)
            if (previewRow != null) {
                dao.deleteJobPreview(entity.id)
            }
            clearStyleActiveJobIfMatchingInTx(entity.styleId, entity.id, entity.attempt)
            val blobsToGc = LinkedHashSet<String>()
            oldLegacyPreview?.takeIf { it.isNotBlank() && it != outputBlobId }?.let(blobsToGc::add)
            oldPreviewTableBlob?.takeIf { it != outputBlobId }?.let(blobsToGc::add)
            for (blobId in blobsToGc) {
                DistillChunkCodec.deleteBlobIfUnreferenced(dao, blobId)
            }
            hydrateJobInTx(nextEntity)
        } ?: return@withContext DistillJobControlResult.NotFound(jobId)

        val snap = buildSnapshot(current, inCurrentProcess = false)
        publishSnapshot(snap)
        DistillJobControlResult.Updated(current, snap)
    }

    /**
     * Mark pause intent for a single-batch job.
     *
     * Does NOT claim to pause remote inference:
     * - If still queued before dispatch, prevents dispatch and transitions directly to `PAUSED`.
     * - If already running, marks `pauseRequested = true` (`PAUSING`), allows the single in-flight
     *   response to finish, and retains any returned output in a candidate without auto-applying.
     */
    suspend fun pause(jobId: String): DistillJobControlResult = withContext(Dispatchers.IO) {
        ensureReconciledForObservation()
        val now = clock()

        val result = runsMutex.withLock {
            val run = activeRuns[jobId]
            if (run != null) {
                val coroutine = run.coroutineJob
                if (coroutine == null || coroutine.isCompleted) {
                    detachActiveRunLocked(run)
                    return@withLock null
                }
                run.pauseRequested.set(true)
                val requestedSeq = run.seq.incrementAndGet()
                val updatedJob = database.withTransaction {
                    val entity = dao.getJob(jobId) ?: return@withTransaction null
                    val status = DistillEntityCodec.parseJobStatus(entity.status)
                    if (!status.isActive || status == DistillJobStatus.STOPPING) {
                        return@withTransaction hydrateJobInTx(entity)
                    }
                    val previewRow = dao.getJobPreview(jobId)
                    val resolvedPreview = DistillJobPreviewMerge.resolve(entity, previewRow)
                    val nextSeq = maxOf(maxOf(entity.seq, resolvedPreview.seq) + 1L, requestedSeq)
                    advanceSeqAtLeast(run.seq, nextSeq)
                    val nextEntity = entity.copy(
                        status = DistillJobStatus.PAUSING.name,
                        pauseRequested = true,
                        usageJson = resolvedPreview.usageJson,
                        updatedAt = now,
                        seq = nextSeq,
                    )
                    dao.updateJob(nextEntity)
                    hydrateJobInTx(nextEntity)
                }
                if (updatedJob == null) {
                    detachActiveRunLocked(run)
                } else {
                    val isActive = updatedJob.status.isActive
                    if (!isActive) detachActiveRunLocked(run)
                    val snap = buildSnapshot(updatedJob, inCurrentProcess = isActive)
                    publishSnapshot(snap)
                    return@withLock DistillJobControlResult.Updated(updatedJob, snap)
                }
            }
            null
        }
        if (result != null) return@withContext result

        val hydrated = database.withTransaction {
            dao.getJob(jobId)?.let { hydrateJobInTx(it) }
        } ?: return@withContext DistillJobControlResult.NotFound(jobId)
        val snap = buildSnapshot(hydrated, inCurrentProcess = false)
        DistillJobControlResult.Updated(hydrated, snap)
    }

    /** Observe the newest job ID for a style without hydrating all historical jobs. */
    fun observeLatestJobIdForStyle(styleId: String): Flow<String?> =
        dao.observeLatestJobIdForStyle(styleId)
            .onStart { ensureReconciledForObservation() }
            .distinctUntilChanged()

    /** Observe a single job with live streaming preview and monotonic `seq` protection. */
    fun observeJob(jobId: String): Flow<DistillJob?> =
        observeJobSnapshot(jobId).map { it?.job }.distinctUntilChanged()

    /** Observe a job together with its separate AGY compaction/budget notices and transport info. */
    fun observeJobSnapshot(jobId: String): Flow<DistillJobSnapshot?> {
        val dbRowFlow = combine(
            dao.observeJob(jobId),
            dao.observeJobPreview(jobId),
        ) { entity, preview ->
            Pair(entity, preview)
        }.onStart { ensureReconciledForObservation() }.distinctUntilChanged()
        val liveFlow = liveSnapshots.map { it[jobId] }.distinctUntilChanged()
        return combine(dbRowFlow, liveFlow) { (entity, preview), liveSnap ->
            if (entity == null) {
                return@combine liveSnap
            }
            val resolved = DistillJobPreviewMerge.resolve(entity, preview)
            val dbTerminal = DistillEntityCodec.parseJobStatus(entity.status).isTerminal
            val liveSupersedesDb = liveSnap != null && (
                liveSnap.job.attempt > entity.attempt ||
                    (liveSnap.job.attempt == entity.attempt &&
                        liveSnap.job.seq >= resolved.seq &&
                        (!dbTerminal || liveSnap.job.status.isTerminal))
                )
            if (liveSupersedesDb) {
                return@combine liveSnap
            }
            val dbJob = withContext(Dispatchers.IO) {
                database.withTransaction {
                    dao.getJob(entity.id)?.let { hydrateJobInTx(it) }
                }
            }
            when {
                dbJob == null -> liveSnap
                liveSnap == null -> buildSnapshot(dbJob)
                liveSnap.job.attempt > dbJob.attempt -> liveSnap
                dbJob.attempt > liveSnap.job.attempt -> buildSnapshot(dbJob)
                liveSnap.job.seq >= dbJob.seq && (!dbJob.status.isTerminal || liveSnap.job.status.isTerminal) -> liveSnap
                else -> buildSnapshot(dbJob)
            }
        }.distinctUntilChanged()
    }

    /** Observe jobs needing user attention (active, paused, needs_verification) for library banner. */
    fun observeAttentionJobs(): Flow<List<DistillJobBrief>> =
        dao.observeAttentionJobs()
            .onStart { ensureReconciledForObservation() }
            .map { list ->
                val effective = if (list.any { it.isResolvableAttentionJob() }) {
                    withContext(Dispatchers.IO) {
                        database.withTransaction { dao.listEffectiveAttentionJobsInTx() }
                    }
                } else {
                    list
                }
                effective.map { entity ->
                    val live = liveSnapshots.value[entity.id]?.job
                    if (live != null && live.attempt == entity.attempt && live.seq >= entity.seq) {
                        live.toBrief()
                    } else {
                        DistillEntityCodec.entityToJobBrief(entity)
                    }
                }
            }.distinctUntilChanged()

    /** Observe all jobs for a given style, newest first. */
    fun observeJobsForStyle(styleId: String): Flow<List<DistillJob>> =
        dao.observeJobsForStyle(styleId)
            .onStart { ensureReconciledForObservation() }
            .map {
                withContext(Dispatchers.IO) {
                    val hydrated = database.withTransaction {
                        dao.listJobsForStyle(styleId).map { hydrateJobInTx(it) }
                    }
                    hydrated.map { dbJob ->
                        val live = liveSnapshots.value[dbJob.id]?.job
                        if (live != null && live.attempt == dbJob.attempt && live.seq >= dbJob.seq) {
                            live
                        } else {
                            dbJob
                        }
                    }
                }
            }.distinctUntilChanged()

    suspend fun getJob(jobId: String): DistillJob? = getJobSnapshot(jobId)?.job

    suspend fun getJobSnapshot(jobId: String): DistillJobSnapshot? = withContext(Dispatchers.IO) {
        ensureReconciled()
        val dbJob = database.withTransaction {
            dao.getJob(jobId)?.let { hydrateJobInTx(it) }
        } ?: return@withContext null
        val live = liveSnapshots.value[jobId]
        when {
            live == null -> buildSnapshot(dbJob)
            live.job.attempt == dbJob.attempt && live.job.seq >= dbJob.seq -> live
            else -> buildSnapshot(dbJob)
        }
    }

    suspend fun listAttentionJobs(): List<DistillJobBrief> = withContext(Dispatchers.IO) {
        ensureReconciled()
        val briefs = database.withTransaction {
            dao.listEffectiveAttentionJobsInTx().map { entity ->
                DistillJobPreviewMerge.mergeEntityWithPreviewToBrief(entity, dao.getJobPreview(entity.id))
            }
        }
        briefs.map { dbBrief ->
            val live = liveSnapshots.value[dbBrief.jobId]?.job
            if (live != null && live.attempt == dbBrief.attempt && live.seq >= dbBrief.seq) {
                live.toBrief()
            } else {
                dbBrief
            }
        }
    }

    suspend fun latestJobBrief(styleId: String): DistillJobBrief? = withContext(Dispatchers.IO) {
        ensureReconciled()
        val dbBrief = database.withTransaction {
            val entity = dao.latestJobForStyle(styleId) ?: return@withTransaction null
            val preview = dao.getJobPreview(entity.id)
            DistillJobPreviewMerge.mergeEntityWithPreviewToBrief(entity, preview)
        } ?: return@withContext null
        val live = liveSnapshots.value[dbBrief.jobId]?.job
        if (live != null && live.attempt == dbBrief.attempt && live.seq >= dbBrief.seq) {
            live.toBrief()
        } else {
            dbBrief
        }
    }

    suspend fun listJobsForStyle(styleId: String): List<DistillJob> = withContext(Dispatchers.IO) {
        ensureReconciled()
        val dbJobs = database.withTransaction {
            dao.listJobsForStyle(styleId).map { hydrateJobInTx(it) }
        }
        dbJobs.map { dbJob ->
            val live = liveSnapshots.value[dbJob.id]?.job
            if (live != null && live.attempt == dbJob.attempt && live.seq >= dbJob.seq) {
                live
            } else {
                dbJob
            }
        }
    }

    /** Retrieve transient AGY notices (compaction / budget_error) captured for a job. */
    fun getNotices(jobId: String, attempt: Int? = null): DistillAgyNotices {
        val meta = runtimeMetaByJob[jobId] ?: return DistillAgyNotices()
        if (attempt != null && meta.attempt != attempt) return DistillAgyNotices()
        return meta.notices
    }

    // ---------- Single-Transaction Acceptance & Freezing ----------

    private suspend fun acceptStartInTx(
        params: DistillStartJobParams,
        callerFingerprint: String,
        builtIns: DistillBuiltInTemplates,
        settingsSnapshot: Settings,
        currentGen: String,
        now: Long,
    ): TxStartOutcome {
        // 1. Strict idempotent replay: only exact same request in the same restore generation.
        dao.getJobByOperationId(params.operationId)?.let { existing ->
            if (existing.restoreGeneration != currentGen) {
                return rejectedWithStyleContextInTx(DistillErrorCodes.RESTORE_GENERATION_CHANGED, params.styleId)
            }
            if (existing.styleId != params.styleId) {
                return rejectedWithStyleContextInTx(DistillErrorCodes.OPERATION_CONFLICT, params.styleId)
            }
            val existingBasis = loadFrozenBasisInTx(existing.id)
            val sameRequest = if (existingBasis != null) {
                existingBasis.requestFingerprint == callerFingerprint
            } else {
                matchesLegacyStartReplayInTx(existing, params)
            }
            if (!sameRequest) {
                return rejectedWithStyleContextInTx(DistillErrorCodes.OPERATION_CONFLICT, params.styleId)
            }
            return TxStartOutcome.Replayed(hydrateJobInTx(existing))
        }

        val normalizedMaterialMode = params.materialMode.trim().lowercase().ifEmpty { MATERIAL_MODE_COMBINED }
        if (normalizedMaterialMode != MATERIAL_MODE_COMBINED && normalizedMaterialMode != MATERIAL_MODE_ASSIGNED) {
            return rejectedWithStyleContextInTx(DistillErrorCodes.INVALID_MATERIAL_MODE, params.styleId)
        }
        val selectionWorkId = params.selectionWorkId?.trim()?.takeIf { it.isNotEmpty() }

        // 2. Load style atomically.
        val styleRow = dao.getStyle(params.styleId)
        if (styleRow == null || styleRow.deletedAt != null) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(DistillErrorCodes.STYLE_NOT_FOUND),
            )
        }

        // 3. Reject if another active job exists for this style (never silently reuse another request/scope).
        findActiveJobConflictInTx(
            styleRow = styleRow,
            currentGen = currentGen,
            reportedSourceId = styleRow.currentSourceId,
            reportedSourceVersion = styleRow.currentSourceVersion,
        )?.let { return it }

        // 4. Resolve active materials vs pasted text while preserving legacy single-source protocol.
        val activeMaterials = dao.listActiveMaterials(styleRow.id)
        val requestedRefs = params.materials
        if (requestedRefs != null) {
            val seen = HashSet<String>(requestedRefs.size)
            if (requestedRefs.any { it.id.isBlank() || it.revision < 1L || !seen.add(it.id) }) {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.OPERATION_CONFLICT,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = activeMaterials.firstOrNull()?.id ?: styleRow.currentSourceId,
                        currentSourceVersion = activeMaterials.firstOrNull()?.revision ?: styleRow.currentSourceVersion,
                    ),
                )
            }
        }

        val selectedMaterialEntities: List<DistillMaterialEntity>? = when {
            requestedRefs == null -> {
                // Legacy single-source protocol: NEVER silently expand to multiple active books.
                if (activeMaterials.isEmpty()) null else listOf(activeMaterials.first())
            }
            requestedRefs.isEmpty() -> {
                if (activeMaterials.isNotEmpty()) {
                    return TxStartOutcome.Rejected(
                        DistillJobStartResult.Rejected(
                            errorCode = DistillErrorCodes.SOURCE_MISMATCH,
                            currentStyleRevision = styleRow.revision,
                            currentSourceId = activeMaterials.first().id,
                            currentSourceVersion = activeMaterials.first().revision,
                        ),
                    )
                }
                null
            }
            else -> {
                val exactMatch = activeMaterials.size == requestedRefs.size &&
                    activeMaterials.indices.all { i ->
                        activeMaterials[i].id == requestedRefs[i].id &&
                            activeMaterials[i].revision == requestedRefs[i].revision
                    }
                if (!exactMatch) {
                    return TxStartOutcome.Rejected(
                        DistillJobStartResult.Rejected(
                            errorCode = DistillErrorCodes.SOURCE_MISMATCH,
                            currentStyleRevision = styleRow.revision,
                            currentSourceId = activeMaterials.firstOrNull()?.id ?: styleRow.currentSourceId,
                            currentSourceVersion = activeMaterials.firstOrNull()?.revision ?: styleRow.currentSourceVersion,
                        ),
                    )
                }
                activeMaterials
            }
        }

        // Legacy single-source path check for caller-seen sourceId/sourceVersion against single material.
        val firstMaterial = selectedMaterialEntities?.firstOrNull()
        val reportedSourceId = firstMaterial?.id ?: styleRow.currentSourceId
        val reportedSourceVersion = firstMaterial?.revision ?: styleRow.currentSourceVersion

        // 5. Verify caller-seen baseRevision before proceeding.
        if (params.baseRevision != null && styleRow.revision != params.baseRevision) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.STYLE_REVISION_CONFLICT,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = reportedSourceId,
                    currentSourceVersion = reportedSourceVersion,
                ),
            )
        }

        // 6. Validate optional retryOfJobId if supplied on start().
        val attempt = if (!params.retryOfJobId.isNullOrBlank()) {
            val prior = dao.getJob(params.retryOfJobId)
            if (prior == null || prior.styleId != styleRow.id) {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.JOB_NOT_FOUND,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = reportedSourceId,
                        currentSourceVersion = reportedSourceVersion,
                    ),
                )
            }
            maxOf(prior.attempt, styleRow.activeJobAttempt) + 1
        } else {
            1
        }

        // 7. Load blocks, single-key "default" config, user templates, and style options in the SAME transaction.
        val blocks = loadStyleBlocksInTx(styleRow.id)
        val config = params.defaultConfig ?: loadDefaultConfigInTx()
        val userTemplates = loadUserTemplatesInTx()
        val styleTemplateSnapshot = decodeTemplateBlobInTx(styleRow.templateSnapshotBlobId)
        val styleOutputFormat = DistillEntityCodec.decodeOutputFormat(styleRow.outputFormatJson)
        val styleSupplementText = DistillChunkCodec.readBlob(dao, styleRow.supplementBlobId)
        val styleModelConfig = DistillEntityCodec.decodeModelSelection(styleRow.modelConfigJson)
        val styleSelectedBlockIds = DistillEntityCodec.decodeNullableStringList(styleRow.selectedBlockIdsJson)

        val resolvedTemplate = params.templateOverride
            ?: params.templateIdOverride?.let { reqId ->
                builtIns.findById(reqId)
                    ?: userTemplates.firstOrNull { it.id == reqId }
                    ?: styleTemplateSnapshot?.takeIf { it.id == reqId }
                    ?: templateLoader.resolveTemplate(reqId, userTemplates)
            }
            ?: styleTemplateSnapshot?.takeIf { it.id == styleRow.templateId }
            ?: templateLoader.resolveTemplate(
                templateId = styleRow.templateId.ifBlank { config?.defaultTemplateId },
                userTemplates = userTemplates,
            )

        val boundTemplate = DistillPrompt.bindTemplateToStyle(resolvedTemplate, blocks)
        val effectiveOutputFormat = params.outputFormatOverride ?: styleOutputFormat ?: boundTemplate.outputFormat
        val instructions = RunInstructions(params.supplementOverride ?: styleSupplementText, config?.enabledHabitReference.orEmpty())
        val frozenTemplate = boundTemplate.copy(outputFormat = effectiveOutputFormat)

        val effectiveTargetMode = when {
            params.targetMode != null -> params.targetMode
            params.selectedBlockIds != null -> DistillExtractTargetMode.PARTIAL
            else -> DistillEntityCodec.parseTargetMode(styleRow.extractTargetMode)
        }
        val mappedSelectedIds: List<String>? = when {
            effectiveTargetMode == DistillExtractTargetMode.FULL -> null
            params.selectedBlockIds != null -> {
                val mapped = mapSelectedBlockIdsStrict(params.selectedBlockIds, frozenTemplate)
                    ?: return TxStartOutcome.Rejected(
                        DistillJobStartResult.Rejected(
                            errorCode = DistillErrorCodes.NO_TARGET_BLOCKS,
                            currentStyleRevision = styleRow.revision,
                            currentSourceId = reportedSourceId,
                            currentSourceVersion = reportedSourceVersion,
                        ),
                    )
                if (mapped.isEmpty()) {
                    return TxStartOutcome.Rejected(
                        DistillJobStartResult.Rejected(
                            errorCode = DistillErrorCodes.NO_TARGET_BLOCKS,
                            currentStyleRevision = styleRow.revision,
                            currentSourceId = reportedSourceId,
                            currentSourceVersion = reportedSourceVersion,
                        ),
                    )
                }
                mapped
            }
            else -> {
                val savedIds = styleSelectedBlockIds
                    ?.let { mapSelectedBlockIds(it, frozenTemplate) }
                    ?.takeIf { it.isNotEmpty() }
                    ?: return TxStartOutcome.Rejected(
                        DistillJobStartResult.Rejected(
                            errorCode = DistillErrorCodes.NO_TARGET_BLOCKS,
                            currentStyleRevision = styleRow.revision,
                            currentSourceId = reportedSourceId,
                            currentSourceVersion = reportedSourceVersion,
                        ),
                    )
                savedIds
            }
        }

        // 8. Branch A: Pasted text source (no active materials).
        if (selectedMaterialEntities == null) {
            if (selectionWorkId != null) {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.SELECTION_WORK_INVALID,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = reportedSourceId,
                        currentSourceVersion = reportedSourceVersion,
                    ),
                )
            }
            return acceptPastedStartInTx(
                styleRow = styleRow,
                params = params,
                callerFingerprint = callerFingerprint,
                attempt = attempt,
                blocks = blocks,
                config = config,
                styleModelConfig = styleModelConfig,
                frozenTemplate = frozenTemplate,
                effectiveOutputFormat = effectiveOutputFormat,
                instructions = instructions,
                effectiveTargetMode = effectiveTargetMode,
                mappedSelectedIds = mappedSelectedIds,
                builtIns = builtIns,
                settingsSnapshot = settingsSnapshot,
                currentGen = currentGen,
                now = now,
            )
        }

        // 9. Branch B: Single or multi-material execution (never loads full texts of multiple books up front).
        if (selectedMaterialEntities.size == 1) {
            val only = selectedMaterialEntities.single()
            if ((params.sourceId != null && params.sourceId != only.id) ||
                (params.sourceVersion != null && params.sourceVersion != only.revision)
            ) {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.SOURCE_MISMATCH,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = only.id,
                        currentSourceVersion = only.revision,
                    ),
                )
            }
        }

        val candidateSlots = DistillPrompt.resolveSlots(
            request = DistillPromptRequest(
                template = frozenTemplate,
                sourceText = "",
                selectedBlockIds = mappedSelectedIds,
                outputFormatOverride = effectiveOutputFormat,
                blockOverrides = params.blockOverrides,
                customInstruction = instructions.text,
                allowSampleSource = false,
            ),
            builtIns = builtIns,
        )
        if (candidateSlots.isEmpty()) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.NO_TARGET_BLOCKS,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = reportedSourceId,
                    currentSourceVersion = reportedSourceVersion,
                ),
            )
        }

        val resolution = DistillGeneration.resolveTarget(
            settings = settingsSnapshot,
            requestSelection = params.modelOverride,
            styleSelection = styleModelConfig,
            configDefaultSelection = config?.defaultModel,
        )
        val target = when (resolution) {
            is DistillModelResolution.Unavailable -> {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = resolution.errorCode,
                        selectionSnapshot = resolution.selectionSnapshot,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = reportedSourceId,
                        currentSourceVersion = reportedSourceVersion,
                    ),
                )
            }
            is DistillModelResolution.Ready -> resolution.target
        }

        val materialRefs = selectedMaterialEntities.map { DistillMaterialRef(it.id, it.revision) }
        val loadedSnapshots = loadMaterialSnapshotsInTx(
            styleId = styleRow.id,
            entities = selectedMaterialEntities,
            samplingScopeEntities = selectedMaterialEntities,
            materialRefs = materialRefs,
            materialMode = normalizedMaterialMode,
            selectionWorkId = selectionWorkId,
            frozenTemplate = frozenTemplate,
            candidateSlots = candidateSlots,
        )
        val snapshots = when (loadedSnapshots) {
            is MaterialSnapshotLoadResult.Failed -> {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = loadedSnapshots.errorCode,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = loadedSnapshots.sourceId ?: reportedSourceId,
                        currentSourceVersion = loadedSnapshots.sourceVersion ?: reportedSourceVersion,
                    ),
                )
            }
            is MaterialSnapshotLoadResult.Ready -> loadedSnapshots.snapshots
        }

        // Legacy caller checking exact pasted/single sourceText if explicitly supplied.
        if (params.sourceText != null && snapshots.size == 1) {
            val only = snapshots.single()
            val text = materialStore.readText(only.entity.textFile, only.effectiveRanges)
                ?.joinToString("\n\n") { it.trim('\n') }
                ?: return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.SOURCE_UNAVAILABLE,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = only.entity.id,
                        currentSourceVersion = only.entity.revision,
                    ),
                )
            if (text != params.sourceText) {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.SOURCE_MISMATCH,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = only.entity.id,
                        currentSourceVersion = only.entity.revision,
                    ),
                )
            }
        }

        // Drop per-book small whitespace-only slices without loading large corpora into RAM.
        val effectiveSnapshots = filterBlankSnapshots(snapshots)
        val totalEffectiveChars = effectiveSnapshots.sumOf { snap -> snap.effectiveRanges.sumOf { it.length } }
        if (totalEffectiveChars <= 0) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = if (selectionWorkId != null) DistillErrorCodes.EMPTY_SELECTION else DistillErrorCodes.EMPTY_SOURCE,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = reportedSourceId,
                    currentSourceVersion = reportedSourceVersion,
                ),
            )
        }

        return finalizeMaterialJobStartInTx(
            styleRow = styleRow,
            operationId = params.operationId,
            callerFingerprint = callerFingerprint,
            attempt = attempt,
            currentGen = currentGen,
            blocks = blocks,
            snapshots = effectiveSnapshots,
            materialMode = normalizedMaterialMode,
            selectionWorkId = selectionWorkId,
            frozenTemplate = frozenTemplate,
            reusableTemplateBlobId = null,
            effectiveOutputFormat = effectiveOutputFormat,
            blockOverrides = params.blockOverrides,
            instructions = instructions,
            effectiveTargetMode = effectiveTargetMode,
            requestedSelectedBlockIds = mappedSelectedIds,
            candidateSlots = candidateSlots,
            batchOptions = params.batchOptions,
            builtIns = builtIns,
            target = target,
            retryOfJobId = params.retryOfJobId,
            now = now,
        )
    }

    private fun pastedGroups(
        request: DistillPromptRequest,
        assembled: DistillAssembledPrompt,
        builtIns: DistillBuiltInTemplates,
        target: DistillResolvedTarget,
    ): List<PreparedGroupExecution> {
        if (request.template.tier != DistillTier.PROFESSIONAL || assembled.slots.size < 2) return emptyList()
        val modelKey = DistillBatchPromptKey.modelKey(target.model.id.toString(), target.selectionSnapshot.thinkingEffort)
        val sourceHash = DistillEntityCodec.sha256Hex(request.sourceText)
        val tokens = TokenCounter.count(request.sourceText)
        return assembled.slots.map { slot ->
            val groupId = "g_" + DistillEntityCodec.sha256Hex(slot.blockId).take(12)
            val local = request.copy(selectedBlockIds = listOf(slot.blockId))
            val prompt = DistillPrompt.assemble(local, builtIns)
            PreparedGroupExecution(
                groupId = groupId,
                blockIds = listOf(slot.blockId),
                globalSlots = listOf(slot),
                localRequest = local,
                localAssembled = prompt,
                sourceSpecs = emptyList(),
                sourceMetaByMaterialId = emptyMap(),
                sourceRangesByMaterialId = emptyMap(),
                isMultiBook = false,
                isSampled = false,
                isExcerpt = request.isSelectionScope,
                observationPromptKeyByMaterialId = emptyMap(),
                synthesisPromptKey = DistillBatchPromptKey.forSynthesis(
                    DistillEntityCodec.sha256Hex("$sourceHash|${prompt.systemPrompt}"), modelKey, groupId,
                ).encode(),
                noteTokens = null,
                totalChars = request.sourceText.length,
                totalTokens = tokens,
            )
        }
    }

    private suspend fun acceptPastedStartInTx(
        styleRow: DistillStyleEntity,
        params: DistillStartJobParams,
        callerFingerprint: String,
        attempt: Int,
        blocks: List<DistillBlock>,
        config: DistillConfig?,
        styleModelConfig: DistillModelSelection?,
        frozenTemplate: DistillTemplate,
        effectiveOutputFormat: DistillOutputFormat,
        instructions: RunInstructions,
        effectiveTargetMode: DistillExtractTargetMode,
        mappedSelectedIds: List<String>?,
        builtIns: DistillBuiltInTemplates,
        settingsSnapshot: Settings,
        currentGen: String,
        now: Long,
    ): TxStartOutcome {
        val sourceLoad = loadPastedSourceInTx(styleRow)
        val loadedSource = (sourceLoad as? CurrentSourceLoad.Present)?.source
        val reportedSourceId = loadedSource?.id ?: styleRow.currentSourceId
        val reportedSourceVersion = loadedSource?.version ?: styleRow.currentSourceVersion

        val (source, sourceContentBlobId) = when (sourceLoad) {
            is CurrentSourceLoad.Present -> sourceLoad.source to sourceLoad.contentBlobId
            CurrentSourceLoad.Inconsistent -> {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.SOURCE_MISMATCH,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = reportedSourceId,
                        currentSourceVersion = reportedSourceVersion,
                    ),
                )
            }
            CurrentSourceLoad.Unavailable -> {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.SOURCE_UNAVAILABLE,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = reportedSourceId,
                        currentSourceVersion = reportedSourceVersion,
                    ),
                )
            }
            CurrentSourceLoad.Missing -> {
                val callerExpectedSource = params.sourceId != null ||
                    params.sourceVersion != null ||
                    !params.sourceText.isNullOrEmpty()
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = if (callerExpectedSource) DistillErrorCodes.SOURCE_MISMATCH else DistillErrorCodes.EMPTY_SOURCE,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = null,
                        currentSourceVersion = 0L,
                    ),
                )
            }
        }

        if ((params.sourceId != null && params.sourceId != source.id) ||
            (params.sourceVersion != null && params.sourceVersion != source.version) ||
            (params.sourceText != null && params.sourceText != source.content)
        ) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.SOURCE_MISMATCH,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = source.id,
                    currentSourceVersion = source.version,
                ),
            )
        }
        if (source.content.isBlank()) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.EMPTY_SOURCE,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = source.id,
                    currentSourceVersion = source.version,
                ),
            )
        }

        val scopeMode = params.scopeMode ?: DistillEntityCodec.parseScopeMode(styleRow.extractScopeMode)
        val effectiveSelection: DistillTextSelection?
        val effectiveSourceText: String
        if (scopeMode == DistillExtractScopeMode.SELECTION) {
            val rawSel = params.selectionOverride ?: DistillEntityCodec.decodeSelection(styleRow.selectionJson)
            when (val check = validateAndSliceSelection(source.content, source.id, source.version, rawSel)) {
                is SelectionCheck.Invalid -> {
                    return TxStartOutcome.Rejected(
                        DistillJobStartResult.Rejected(
                            errorCode = check.errorCode,
                            currentStyleRevision = styleRow.revision,
                            currentSourceId = source.id,
                            currentSourceVersion = source.version,
                        ),
                    )
                }
                is SelectionCheck.Valid -> {
                    effectiveSelection = check.normalized
                    effectiveSourceText = check.slicedText
                }
            }
        } else {
            effectiveSelection = null
            effectiveSourceText = source.content
        }

        val promptRequest = DistillPromptRequest(
            template = frozenTemplate,
            sourceText = effectiveSourceText,
            sourceTitle = source.title.takeIf { it.isNotBlank() },
            isSelectionScope = scopeMode == DistillExtractScopeMode.SELECTION,
            selectedBlockIds = mappedSelectedIds,
            outputFormatOverride = effectiveOutputFormat,
            blockOverrides = params.blockOverrides,
            customInstruction = instructions.text,
            allowSampleSource = false,
        )
        val assembled = DistillPrompt.assemble(request = promptRequest, builtIns = builtIns)
        if (assembled.slots.isEmpty()) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.NO_TARGET_BLOCKS,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = source.id,
                    currentSourceVersion = source.version,
                ),
            )
        }

        val resolution = DistillGeneration.resolveTarget(
            settings = settingsSnapshot,
            requestSelection = params.modelOverride,
            styleSelection = styleModelConfig,
            configDefaultSelection = config?.defaultModel,
        )
        val target = when (resolution) {
            is DistillModelResolution.Unavailable -> {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = resolution.errorCode,
                        selectionSnapshot = resolution.selectionSnapshot,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = source.id,
                        currentSourceVersion = source.version,
                    ),
                )
            }
            is DistillModelResolution.Ready -> resolution.target
        }

        val isFirstExtract = blocks.none { it.content.isNotBlank() }
        val targetBlockBaseContents = freezeTargetBlockBaseContents(blocks, assembled.slots)
        val sourceBlobId = sourceContentBlobId.takeIf { it.isNotBlank() } ?: DistillChunkCodec.writeBlob(dao, source.content)
        val groups = pastedGroups(promptRequest, assembled, builtIns, target)
        val sourceSha256 = source.sha256.ifBlank { DistillEntityCodec.sha256Hex(source.content) }

        return persistAcceptedJobInTx(
            styleRow = styleRow,
            operationId = params.operationId,
            callerFingerprint = callerFingerprint,
            attempt = attempt,
            currentGen = currentGen,
            isFirstExtract = isFirstExtract,
            sourceId = source.id,
            sourceVersion = source.version,
            sourceTitle = source.title,
            sourceSha256 = sourceSha256,
            sourceBlobId = sourceBlobId,
            isExcerpt = false,
            scopeMode = scopeMode,
            selection = effectiveSelection,
            targetMode = effectiveTargetMode,
            selectedBlockIds = mappedSelectedIds,
            frozenTemplate = frozenTemplate,
            reusableTemplateBlobId = null,
            effectiveOutputFormat = effectiveOutputFormat,
            blockOverrides = params.blockOverrides,
            instructions = instructions,
            targetBlockBaseContents = targetBlockBaseContents,
            assembled = assembled,
            target = target,
            retryOfJobId = params.retryOfJobId,
            batches = if (groups.isEmpty()) null else planGroupsInTx(
                styleRow.id, groups, params.batchOptions, promptRequest, assembled, builtIns, target, now,
            ),
            batchOptions = params.batchOptions,
            materialMode = MATERIAL_MODE_COMBINED,
            selectionWorkId = null,
            frozenSources = emptyList(),
            sourceRows = emptyList(),
            groups = groups,
            uncoveredBlockIds = emptyList(),
            now = now,
        )
    }

    private suspend fun acceptSeparateBatchInTx(
        params: DistillStartJobParams,
        requestedRefs: List<DistillMaterialRef>,
        callerFingerprint: String,
        builtIns: DistillBuiltInTemplates,
        settingsSnapshot: Settings,
        currentGen: String,
        now: Long,
    ): List<TxStartOutcome> {
        val outcomes = arrayOfNulls<TxStartOutcome>(requestedRefs.size)
        val partialReceipts = arrayOfNulls<DistillSeparateItemReceipt>(requestedRefs.size)
        val pendingIndices = ArrayList<Int>(requestedRefs.size)

        // 1. Strict idempotent replay per (parentOperationId, parentMaterialId) before live checks.
        for ((index, ref) in requestedRefs.withIndex()) {
            val receiptKey = separateItemOperationId(params.operationId, ref.id)
            val childJobOpId = separateChildJobOperationId(params.operationId, ref.id)

            var handled = false
            dao.getOperation(receiptKey)?.let { op ->
                if (op.restoreGeneration != currentGen) {
                    outcomes[index] = rejectedWithStyleContextInTx(DistillErrorCodes.RESTORE_GENERATION_CHANGED, params.styleId)
                    handled = true
                } else {
                    val decoded = runCatching {
                        JsonInstant.decodeFromString<DistillSeparateItemReceipt>(DistillChunkCodec.readBlob(dao, op.payloadBlobId))
                    }.getOrNull()
                    if (decoded == null || decoded.parentStyleId != params.styleId || decoded.parentMaterialId != ref.id) {
                        outcomes[index] = rejectedWithStyleContextInTx(DistillErrorCodes.OPERATION_CONFLICT, params.styleId)
                        handled = true
                    } else {
                        val existingJob = dao.getJobByOperationId(decoded.childJobOperationId)
                        if (existingJob != null) {
                            outcomes[index] = if (existingJob.restoreGeneration != currentGen) {
                                rejectedWithStyleContextInTx(DistillErrorCodes.RESTORE_GENERATION_CHANGED, params.styleId)
                            } else {
                                TxStartOutcome.Replayed(hydrateJobInTx(existingJob))
                            }
                            handled = true
                        } else {
                            partialReceipts[index] = decoded
                        }
                    }
                }
            }
            if (handled) continue

            dao.getJobByOperationId(childJobOpId)?.let { existingJob ->
                outcomes[index] = if (existingJob.restoreGeneration != currentGen) {
                    rejectedWithStyleContextInTx(DistillErrorCodes.RESTORE_GENERATION_CHANGED, params.styleId)
                } else {
                    TxStartOutcome.Replayed(hydrateJobInTx(existingJob))
                }
                continue
            }

            pendingIndices.add(index)
        }

        if (pendingIndices.isEmpty()) {
            return outcomes.map { checkNotNull(it) }
        }

        suspend fun rejectAllPending(build: suspend (Int) -> TxStartOutcome.Rejected): List<TxStartOutcome> {
            for (index in pendingIndices) {
                outcomes[index] = build(index)
            }
            return outcomes.map { checkNotNull(it) }
        }

        // 2. Validate parent style & baseRevision atomically once.
        val parentStyle = dao.getStyle(params.styleId)
        if (parentStyle == null || parentStyle.deletedAt != null) {
            return rejectAllPending { TxStartOutcome.Rejected(DistillJobStartResult.Rejected(DistillErrorCodes.STYLE_NOT_FOUND)) }
        }
        val activeMaterials = dao.listActiveMaterials(parentStyle.id)
        val firstActive = activeMaterials.firstOrNull()
        if (params.baseRevision != null && parentStyle.revision != params.baseRevision) {
            return rejectAllPending { idx ->
                val ref = requestedRefs[idx]
                TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.STYLE_REVISION_CONFLICT,
                        currentStyleRevision = parentStyle.revision,
                        currentSourceId = ref.id,
                        currentSourceVersion = dao.getMaterial(ref.id)?.revision,
                    ),
                )
            }
        }

        // 3. Validate ALL pending requested materials' active status, revision, and relative order
        // BEFORE filtering empty/unselected books or creating any child style.
        val activeIndexById = activeMaterials.withIndex().associate { it.value.id to it }
        var lastActiveIdx = -1
        var firstMismatchId: String? = null
        var firstMismatchVersion: Long? = null
        var anyRevisionMismatch = false
        for (idx in pendingIndices) {
            val ref = requestedRefs[idx]
            val indexed = activeIndexById[ref.id]
            val matches = indexed != null &&
                indexed.value.revision == ref.revision &&
                indexed.index > lastActiveIdx
            if (matches) {
                lastActiveIdx = indexed.index
            } else {
                anyRevisionMismatch = true
                if (firstMismatchId == null) {
                    val live = indexed?.value ?: dao.getMaterial(ref.id)
                    firstMismatchId = live?.id ?: firstActive?.id
                    firstMismatchVersion = live?.revision ?: firstActive?.revision
                }
            }
        }
        if (anyRevisionMismatch) {
            return rejectAllPending { idx ->
                val ref = requestedRefs[idx]
                val live = dao.getMaterial(ref.id)
                TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.SOURCE_MISMATCH,
                        currentStyleRevision = parentStyle.revision,
                        currentSourceId = if (live == null || live.styleId != parentStyle.id || !live.active || live.revision != ref.revision) {
                            live?.id ?: firstMismatchId
                        } else {
                            firstMismatchId
                        },
                        currentSourceVersion = if (live == null || live.styleId != parentStyle.id || !live.active || live.revision != ref.revision) {
                            live?.revision ?: firstMismatchVersion
                        } else {
                            firstMismatchVersion
                        },
                    ),
                )
            }
        }

        val selectionWorkId = params.selectionWorkId?.trim()?.takeIf { it.isNotEmpty() }
        if (selectionWorkId != null) {
            val workRow = dao.getWork(selectionWorkId)
            if (workRow == null ||
                workRow.kind != DistillWorkKind.SELECTION ||
                workRow.styleId != parentStyle.id ||
                workRow.status !in CONFIRMED_SELECTION_WORK_STATUSES
            ) {
                return rejectAllPending { idx ->
                    val mat = activeIndexById.getValue(requestedRefs[idx].id).value
                    TxStartOutcome.Rejected(
                        DistillJobStartResult.Rejected(
                            errorCode = DistillErrorCodes.SELECTION_WORK_INVALID,
                            currentStyleRevision = parentStyle.revision,
                            currentSourceId = mat.id,
                            currentSourceVersion = mat.revision,
                        ),
                    )
                }
            }
        }

        // 4. Resolve parent effective template, format, supplement, target blocks, and model once.
        val parentBlocks = loadStyleBlocksInTx(parentStyle.id)
        val config = params.defaultConfig ?: loadDefaultConfigInTx()
        val userTemplates = loadUserTemplatesInTx()
        val parentTemplateSnapshot = decodeTemplateBlobInTx(parentStyle.templateSnapshotBlobId)
        val parentOutputFormat = DistillEntityCodec.decodeOutputFormat(parentStyle.outputFormatJson)
        val parentSupplement = DistillChunkCodec.readBlob(dao, parentStyle.supplementBlobId)
        val parentModelConfig = DistillEntityCodec.decodeModelSelection(parentStyle.modelConfigJson)
        val parentSelectedBlockIds = DistillEntityCodec.decodeNullableStringList(parentStyle.selectedBlockIdsJson)

        val resolvedTemplate = params.templateOverride
            ?: params.templateIdOverride?.let { reqId ->
                builtIns.findById(reqId)
                    ?: userTemplates.firstOrNull { it.id == reqId }
                    ?: parentTemplateSnapshot?.takeIf { it.id == reqId }
                    ?: templateLoader.resolveTemplate(reqId, userTemplates)
            }
            ?: parentTemplateSnapshot?.takeIf { it.id == parentStyle.templateId }
            ?: templateLoader.resolveTemplate(
                templateId = parentStyle.templateId.ifBlank { config?.defaultTemplateId },
                userTemplates = userTemplates,
            )

        val parentBoundTemplate = DistillPrompt.bindTemplateToStyle(resolvedTemplate, parentBlocks)
        val effectiveOutputFormat = params.outputFormatOverride ?: parentOutputFormat ?: parentBoundTemplate.outputFormat
        val instructions = RunInstructions(params.supplementOverride ?: parentSupplement, config?.enabledHabitReference.orEmpty())
        val parentFrozenTemplate = parentBoundTemplate.copy(outputFormat = effectiveOutputFormat)

        val effectiveTargetMode = when {
            params.targetMode != null -> params.targetMode
            params.selectedBlockIds != null -> DistillExtractTargetMode.PARTIAL
            else -> DistillEntityCodec.parseTargetMode(parentStyle.extractTargetMode)
        }
        val parentMappedSelectedIds: List<String>? = when {
            effectiveTargetMode == DistillExtractTargetMode.FULL -> null
            params.selectedBlockIds != null -> {
                mapSelectedBlockIdsStrict(params.selectedBlockIds, parentFrozenTemplate)?.takeIf { it.isNotEmpty() }
                    ?: return rejectAllPending { idx ->
                        val mat = activeIndexById.getValue(requestedRefs[idx].id).value
                        TxStartOutcome.Rejected(
                            DistillJobStartResult.Rejected(
                                errorCode = DistillErrorCodes.NO_TARGET_BLOCKS,
                                currentStyleRevision = parentStyle.revision,
                                currentSourceId = mat.id,
                                currentSourceVersion = mat.revision,
                            ),
                        )
                    }
            }
            else -> {
                parentSelectedBlockIds?.let { mapSelectedBlockIds(it, parentFrozenTemplate) }?.takeIf { it.isNotEmpty() }
                    ?: return rejectAllPending { idx ->
                        val mat = activeIndexById.getValue(requestedRefs[idx].id).value
                        TxStartOutcome.Rejected(
                            DistillJobStartResult.Rejected(
                                errorCode = DistillErrorCodes.NO_TARGET_BLOCKS,
                                currentStyleRevision = parentStyle.revision,
                                currentSourceId = mat.id,
                                currentSourceVersion = mat.revision,
                            ),
                        )
                    }
            }
        }

        val parentCandidateSlots = DistillPrompt.resolveSlots(
            request = DistillPromptRequest(
                template = parentFrozenTemplate,
                sourceText = "",
                selectedBlockIds = parentMappedSelectedIds,
                outputFormatOverride = effectiveOutputFormat,
                blockOverrides = params.blockOverrides,
                customInstruction = instructions.text,
                allowSampleSource = false,
            ),
            builtIns = builtIns,
        )
        if (parentCandidateSlots.isEmpty()) {
            return rejectAllPending { idx ->
                val mat = activeIndexById.getValue(requestedRefs[idx].id).value
                TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.NO_TARGET_BLOCKS,
                        currentStyleRevision = parentStyle.revision,
                        currentSourceId = mat.id,
                        currentSourceVersion = mat.revision,
                    ),
                )
            }
        }

        val resolution = DistillGeneration.resolveTarget(
            settings = settingsSnapshot,
            requestSelection = params.modelOverride,
            styleSelection = parentModelConfig,
            configDefaultSelection = config?.defaultModel,
        )
        val target = when (resolution) {
            is DistillModelResolution.Unavailable -> {
                return rejectAllPending { idx ->
                    val mat = activeIndexById.getValue(requestedRefs[idx].id).value
                    TxStartOutcome.Rejected(
                        DistillJobStartResult.Rejected(
                            errorCode = resolution.errorCode,
                            selectionSnapshot = resolution.selectionSnapshot,
                            currentStyleRevision = parentStyle.revision,
                            currentSourceId = mat.id,
                            currentSourceVersion = mat.revision,
                        ),
                    )
                }
            }
            is DistillModelResolution.Ready -> resolution.target
        }

        // 5. Process each validated material in order; empty/unselected/unavailable books are
        // rejected at their exact index WITHOUT creating any child style or job.
        for (idx in pendingIndices) {
            val ref = requestedRefs[idx]
            val parentMaterial = activeIndexById.getValue(ref.id).value
            outcomes[idx] = acceptSeparateValidatedItemInTx(
                params = params,
                ref = ref,
                parentStyle = parentStyle,
                parentMaterial = parentMaterial,
                parentActiveMaterials = activeMaterials,
                existingReceipt = partialReceipts[idx],
                selectionWorkId = selectionWorkId,
                parentFrozenTemplate = parentFrozenTemplate,
                effectiveOutputFormat = effectiveOutputFormat,
                instructions = instructions,
                effectiveTargetMode = effectiveTargetMode,
                parentMappedSelectedIds = parentMappedSelectedIds,
                parentCandidateSlots = parentCandidateSlots,
                target = target,
                callerFingerprint = callerFingerprint,
                builtIns = builtIns,
                currentGen = currentGen,
                now = now,
            )
        }
        return outcomes.map { checkNotNull(it) }
    }

    private suspend fun acceptSeparateValidatedItemInTx(
        params: DistillStartJobParams,
        ref: DistillMaterialRef,
        parentStyle: DistillStyleEntity,
        parentMaterial: DistillMaterialEntity,
        parentActiveMaterials: List<DistillMaterialEntity>,
        existingReceipt: DistillSeparateItemReceipt?,
        selectionWorkId: String?,
        parentFrozenTemplate: DistillTemplate,
        effectiveOutputFormat: DistillOutputFormat,
        instructions: RunInstructions,
        effectiveTargetMode: DistillExtractTargetMode,
        parentMappedSelectedIds: List<String>?,
        parentCandidateSlots: List<DistillPromptSlot>,
        target: DistillResolvedTarget,
        callerFingerprint: String,
        builtIns: DistillBuiltInTemplates,
        currentGen: String,
        now: Long,
    ): TxStartOutcome {
        val receiptKey = separateItemOperationId(params.operationId, ref.id)
        val childJobOpId = separateChildJobOperationId(params.operationId, ref.id)

        // Resolve ranges strictly under PARENT style (using all parent active materials to detect
        // ordinary sampling mode, and independent AI selection authorization when selectionWorkId != null).
        val loadedParentSnap = loadMaterialSnapshotsInTx(
            styleId = parentStyle.id,
            entities = listOf(parentMaterial),
            samplingScopeEntities = parentActiveMaterials,
            materialRefs = listOf(ref),
            materialMode = MATERIAL_MODE_COMBINED,
            selectionWorkId = selectionWorkId,
            frozenTemplate = parentFrozenTemplate,
            candidateSlots = parentCandidateSlots,
        )
        val rawParentSnap = when (loadedParentSnap) {
            is MaterialSnapshotLoadResult.Failed -> {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = loadedParentSnap.errorCode,
                        currentStyleRevision = parentStyle.revision,
                        currentSourceId = parentMaterial.id,
                        currentSourceVersion = parentMaterial.revision,
                    ),
                )
            }
            is MaterialSnapshotLoadResult.Ready -> loadedParentSnap.snapshots.single()
        }
        val parentSnap = filterBlankSnapshots(listOf(rawParentSnap)).single()

        val totalChars = parentSnap.effectiveRanges.sumOf { it.length }
        if (totalChars <= 0) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = if (selectionWorkId != null) DistillErrorCodes.EMPTY_SELECTION else DistillErrorCodes.EMPTY_SOURCE,
                    currentStyleRevision = parentStyle.revision,
                    currentSourceId = parentMaterial.id,
                    currentSourceVersion = parentMaterial.revision,
                ),
            )
        }

        // 6. Reuse an already-created child style from a crashed prior attempt, or create a clean independent child style.
        val reusableChildStyle = existingReceipt?.let { dao.getStyle(it.childStyleId) }?.takeIf { it.deletedAt == null }
        val reusableChildMaterial = existingReceipt?.let { dao.getMaterial(it.childMaterialId) }
            ?.takeIf { it.deletedAt == null && it.styleId == reusableChildStyle?.id }

        val childStyle: DistillStyleEntity
        val childBlocks: List<DistillBlock>
        val childMaterialEntity: DistillMaterialEntity
        val childFrozenTemplate: DistillTemplate
        val childSelectedBlockIds: List<String>?
        val childBlockOverrides: Map<String, DistillBlockRunOverride>
        val childBlockRanges: Map<String, List<DistillTextRange>>

        if (reusableChildStyle != null && reusableChildMaterial != null) {
            findActiveJobConflictInTx(
                styleRow = reusableChildStyle,
                currentGen = currentGen,
                reportedSourceId = reusableChildMaterial.id,
                reportedSourceVersion = reusableChildMaterial.revision,
            )?.let { return it }
            childStyle = reusableChildStyle
            childBlocks = loadStyleBlocksInTx(childStyle.id)
            val savedSnap = decodeTemplateBlobInTx(childStyle.templateSnapshotBlobId) ?: parentFrozenTemplate
            childFrozenTemplate = DistillPrompt.bindTemplateToStyle(savedSnap, childBlocks)
                .copy(outputFormat = effectiveOutputFormat)
            val idMap = DistillEntityCodec.resolveTemplateToStyleBlockMap(parentFrozenTemplate, childBlocks)
            childSelectedBlockIds = parentMappedSelectedIds?.map { idMap[it] ?: it }?.distinct()
            childBlockOverrides = params.blockOverrides.entries.associate { (k, v) ->
                val mapped = idMap[k] ?: k
                mapped to v.copy(blockId = mapped)
            }
            childBlockRanges = parentSnap.blockRanges.entries.associate { (k, v) ->
                (idMap[k] ?: k) to v
            }
            childMaterialEntity = reusableChildMaterial
        } else {
            val childStyleId = Uuid.random().toString()
            val childMaterialId = Uuid.random().toString()
            val instantiation = instantiateBlocksFromTemplate(parentFrozenTemplate, now)
            childBlocks = instantiation.blocks
            childFrozenTemplate = instantiation.boundTemplateSnapshot.copy(outputFormat = effectiveOutputFormat)
            childSelectedBlockIds = instantiation.mapBlockIds(parentMappedSelectedIds)
            childBlockOverrides = instantiation.mapBlockRunOverrides(params.blockOverrides)
            childBlockRanges = parentSnap.blockRanges.entries.associate { (k, v) ->
                (instantiation.templateBlockIdToStyleBlockId[k] ?: k) to v
            }

            val childName = parentMaterial.title.trim().ifBlank { parentStyle.name }
            val childSourceMeta = listOf(
                DistillSourceAttribution(
                    workTitle = parentMaterial.title,
                    author = parentMaterial.author,
                ),
            )
            val childSummaries = childBlocks.map { DistillEntityCodec.toBlockSummary(it) }
            val childTemplateBlobId = DistillChunkCodec.writeBlob(
                dao,
                DistillEntityCodec.encodeTemplateJson(childFrozenTemplate),
            )
            val childSupplementBlobId = if (instructions.supplement.isNotEmpty()) {
                DistillChunkCodec.writeBlob(dao, instructions.supplement)
            } else {
                null
            }
            val nextOrder = (dao.maxManualOrder() ?: 0L) + DISTILL_MANUAL_ORDER_STEP
            childStyle = DistillStyleEntity(
                id = childStyleId,
                revision = 1L,
                name = childName,
                summary = "",
                effectiveSummary = "",
                blockSummariesJson = DistillEntityCodec.encodeBlockSummaries(childSummaries),
                sourceMetaJson = JsonInstant.encodeToString(childSourceMeta),
                tagsJson = "[]",
                favorite = false,
                manualOrder = nextOrder,
                coverId = null,
                currentSourceId = null,
                currentSourceVersion = 0L,
                hasSourceText = false,
                hasStyleContent = false,
                selectionJson = null,
                templateId = childFrozenTemplate.id,
                templateSnapshotBlobId = childTemplateBlobId,
                outputFormatJson = JsonInstant.encodeToString(effectiveOutputFormat),
                supplementBlobId = childSupplementBlobId,
                modelConfigJson = JsonInstant.encodeToString(target.selectionSnapshot),
                selectedBlockIdsJson = childSelectedBlockIds?.let { JsonInstant.encodeToString(it) },
                extractScopeMode = DistillExtractScopeMode.FULL.name,
                extractTargetMode = effectiveTargetMode.name,
                finalizedVersionId = null,
                finalizedBlockVersionsJson = "{}",
                hasUnfinalizedChanges = false,
                activeJobId = null,
                activeJobAttempt = 0,
                deletedAt = null,
                createdAt = now,
                updatedAt = now,
            )
            dao.insertStyle(childStyle)
            dao.upsertBlocks(
                childBlocks.map { block ->
                    DistillBlockEntity(
                        id = block.id,
                        styleId = childStyleId,
                        blockKey = block.key,
                        title = block.title,
                        enabled = block.enabled,
                        orderIndex = block.orderIndex,
                        contentBlobId = "",
                        contentLength = 0,
                        contentPreview = "",
                        formatOverrideJson = block.formatOverride?.let { JsonInstant.encodeToString(it) },
                        originJson = block.origin?.let { JsonInstant.encodeToString(it) },
                        revision = 1L,
                        updatedAt = now,
                    )
                },
            )

            val childSamplingJson = if (selectionWorkId != null) {
                JsonInstant.encodeToString(
                    DistillSampling(
                        mode = DistillSampling.MODE_MANUAL,
                        count = parentSnap.sampling.count,
                        length = parentSnap.sampling.length,
                        seed = parentSnap.sampling.seed,
                        ranges = parentSnap.effectiveRanges,
                    ),
                )
            } else {
                parentMaterial.samplingJson
            }
            childMaterialEntity = parentMaterial.copy(
                id = childMaterialId,
                styleId = childStyleId,
                revision = 1L,
                active = true,
                orderIndex = 0,
                deletedAt = null,
                createdAt = now,
                updatedAt = now,
                blockIdsJson = "[]",
                samplingJson = childSamplingJson,
                preRefineTextFile = null,
                preRefineBlobId = null,
                rangesNeedReview = false,
            )
            dao.insertMaterial(childMaterialEntity)
            dao.insertMaterialSections(
                parentSnap.sections.mapIndexed { idx, section ->
                    DistillMaterialSectionEntity(childMaterialId, idx, section)
                },
            )
            val parentPages = dao.listMaterialPages(parentMaterial.id)
            if (parentPages.isNotEmpty()) {
                dao.upsertMaterialPages(parentPages.map { it.copy(materialId = childMaterialId) })
            }

            val receiptPayload = DistillSeparateItemReceipt(
                parentOperationId = params.operationId,
                parentStyleId = parentStyle.id,
                parentMaterialId = parentMaterial.id,
                childStyleId = childStyleId,
                childMaterialId = childMaterialId,
                childJobOperationId = childJobOpId,
                fingerprint = callerFingerprint,
            )
            val receiptBlobId = DistillChunkCodec.writeBlob(dao, JsonInstant.encodeToString(receiptPayload))
            dao.upsertOperation(
                DistillOperationEntity(
                    operationId = receiptKey,
                    domain = OPERATION_DOMAIN_SEPARATE,
                    targetId = parentStyle.id,
                    restoreGeneration = currentGen,
                    settingsRestoreGeneration = "",
                    fingerprint = callerFingerprint,
                    status = DistillOperationStatus.APPLIED.name,
                    payloadBlobId = receiptBlobId,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }

        val childCandidateSlots = DistillPrompt.resolveSlots(
            request = DistillPromptRequest(
                template = childFrozenTemplate,
                sourceText = "",
                selectedBlockIds = childSelectedBlockIds,
                outputFormatOverride = effectiveOutputFormat,
                blockOverrides = childBlockOverrides,
                customInstruction = instructions.text,
                allowSampleSource = false,
            ),
            builtIns = builtIns,
        )
        val childSampling = DistillEntityCodec.decodeSampling(childMaterialEntity.samplingJson)
        val childSnapshot = parentSnap.copy(
            entity = childMaterialEntity,
            sampling = childSampling,
            rawBlockIds = emptyList(),
            boundBlockIds = emptyList(),
            blockRanges = childBlockRanges,
            isSampled = parentSnap.isSampled || selectionWorkId != null,
            isExcerpt = parentSnap.isExcerpt || selectionWorkId != null,
        )

        // Never forward parent's selectionWorkId as authorization onto the child style.
        return finalizeMaterialJobStartInTx(
            styleRow = childStyle,
            operationId = childJobOpId,
            callerFingerprint = computeChildSeparateFingerprint(callerFingerprint, ref.id),
            attempt = 1,
            currentGen = currentGen,
            blocks = childBlocks,
            snapshots = listOf(childSnapshot),
            materialMode = MATERIAL_MODE_COMBINED,
            selectionWorkId = null,
            frozenTemplate = childFrozenTemplate,
            reusableTemplateBlobId = childStyle.templateSnapshotBlobId,
            effectiveOutputFormat = effectiveOutputFormat,
            blockOverrides = childBlockOverrides,
            instructions = instructions,
            effectiveTargetMode = effectiveTargetMode,
            requestedSelectedBlockIds = childSelectedBlockIds,
            candidateSlots = childCandidateSlots,
            batchOptions = params.batchOptions,
            builtIns = builtIns,
            target = target,
            retryOfJobId = null,
            now = now,
        )
    }

    private sealed interface MaterialSnapshotLoadResult {
        data class Ready(val snapshots: List<LoadedMaterialSnapshot>) : MaterialSnapshotLoadResult
        data class Failed(
            val errorCode: String,
            val sourceId: String? = null,
            val sourceVersion: Long? = null,
        ) : MaterialSnapshotLoadResult
    }

    private suspend fun loadMaterialSnapshotsInTx(
        styleId: String,
        entities: List<DistillMaterialEntity>,
        samplingScopeEntities: List<DistillMaterialEntity> = entities,
        materialRefs: List<DistillMaterialRef>,
        materialMode: String,
        selectionWorkId: String?,
        frozenTemplate: DistillTemplate,
        candidateSlots: List<DistillPromptSlot>,
    ): MaterialSnapshotLoadResult {
        if (selectionWorkId != null) {
            val workRow = dao.getWork(selectionWorkId)
            if (workRow == null ||
                workRow.kind != DistillWorkKind.SELECTION ||
                workRow.styleId != styleId ||
                workRow.status !in CONFIRMED_SELECTION_WORK_STATUSES
            ) {
                return MaterialSnapshotLoadResult.Failed(DistillErrorCodes.SELECTION_WORK_INVALID)
            }
        }

        // Pre-query selection work ranges inside the same transaction so execution never reads mutable work state.
        val selectionBySlot: Map<String, Map<String, List<DistillTextRange>>> = if (selectionWorkId != null) {
            // Also validate work/revision compatibility via union query.
            val unionMap = dao.selectedRangesForWork(
                workId = selectionWorkId,
                styleId = styleId,
                materials = materialRefs,
                blockId = null,
            )
            if (unionMap.isEmpty()) {
                return MaterialSnapshotLoadResult.Failed(DistillErrorCodes.EMPTY_SELECTION)
            }
            val map = LinkedHashMap<String, Map<String, List<DistillTextRange>>>(candidateSlots.size)
            for (slot in candidateSlots) {
                map[slot.blockId] = dao.selectedRangesForWork(
                    workId = selectionWorkId,
                    styleId = styleId,
                    materials = materialRefs,
                    blockId = slot.blockId,
                )
            }
            map
        } else {
            emptyMap()
        }

        // Ordinary sampling is a job/style-wide reading scope: if ANY active book in scope is not `full`,
        // every remaining `full` book (newly added or re-enabled) contributes 0 segments.
        // AI selection (`selectionWorkId != null`) uses its own authorization and never mixes with ordinary sampling.
        val anyBookSampling = selectionWorkId == null && isSamplingModeActive(samplingScopeEntities)

        val snapshots = ArrayList<LoadedMaterialSnapshot>(entities.size)
        for (entity in entities) {
            val sections = dao.listMaterialSections(entity.id).map { it.section }
            val pendingScanPages = dao.countPendingMaterialPages(entity.id)
            val issues = DistillEntityCodec.decodeMaterialIssues(entity.issuesJson)
            val hasParseGaps = issues.any {
                it.kind == DistillMaterialIssueKind.MISSING_FILE ||
                    it.kind == DistillMaterialIssueKind.UNREADABLE ||
                    it.kind == DistillMaterialIssueKind.EMPTY_SECTION
            }
            val excluded = DistillEntityCodec.decodeTextRanges(entity.excludedJson)
            val sampling = DistillEntityCodec.decodeSampling(entity.samplingJson)
            val samplingMode = normalizeSamplingMode(sampling.mode)
            val rawBlockIds = DistillEntityCodec.decodeStringList(entity.blockIdsJson)
            val boundBlockIds = if (rawBlockIds.isEmpty()) {
                emptyList()
            } else {
                mapSelectedBlockIds(rawBlockIds, frozenTemplate)
            }
            val isAssignedToAnyCandidate = materialMode != MATERIAL_MODE_ASSIGNED ||
                candidateSlots.any { it.blockId in boundBlockIds }

            val selected = DistillMaterialService.selectedRanges(sections)
            val allowed = clampRanges(DistillMaterialService.subtractRanges(selected, excluded), entity.charLength)
            val nonSupplementBodyRanges = DistillMaterialService.normalizeRanges(
                sections.filter { !it.supplement && it.end > it.start }.map { DistillTextRange(it.start, it.end) },
            )
            val totalBodyChars = nonSupplementBodyRanges.sumOf { it.length }

            val effectiveRanges: List<DistillTextRange>
            val blockRanges: Map<String, List<DistillTextRange>>
            val isSampled: Boolean
            if (selectionWorkId != null) {
                val perBlock = LinkedHashMap<String, List<DistillTextRange>>()
                for (slot in candidateSlots) {
                    if (materialMode == MATERIAL_MODE_ASSIGNED && slot.blockId !in boundBlockIds) {
                        continue
                    }
                    // Missing book in selectedRangesForWork means no hits; NEVER fall back to full book.
                    val rawHits = selectionBySlot[slot.blockId]?.get(entity.id).orEmpty()
                    val intersected = DistillMaterialService.intersectRanges(rawHits, allowed)
                    if (intersected.isNotEmpty()) {
                        perBlock[slot.blockId] = intersected
                    }
                }
                blockRanges = perBlock
                effectiveRanges = DistillMaterialService.normalizeRanges(perBlock.values.flatten())
                isSampled = true
                if (effectiveRanges.isNotEmpty() && entity.rangesNeedReview) {
                    return MaterialSnapshotLoadResult.Failed(
                        errorCode = DistillErrorCodes.RANGES_NEED_REVIEW,
                        sourceId = entity.id,
                        sourceVersion = entity.revision,
                    )
                }
            } else {
                blockRanges = emptyMap()
                if (!isAssignedToAnyCandidate) {
                    // Assigned mode with empty or non-matching blockIds: unassigned, never sent.
                    effectiveRanges = emptyList()
                    isSampled = anyBookSampling || samplingMode != DistillSampling.MODE_FULL
                } else if (anyBookSampling) {
                    isSampled = true
                    if (samplingMode == DistillSampling.MODE_FULL) {
                        // Newly added or re-enabled `full` book contributes 0 segments in ordinary sampling mode.
                        effectiveRanges = emptyList()
                    } else {
                        if (entity.rangesNeedReview) {
                            return MaterialSnapshotLoadResult.Failed(
                                errorCode = DistillErrorCodes.RANGES_NEED_REVIEW,
                                sourceId = entity.id,
                                sourceVersion = entity.revision,
                            )
                        }
                        effectiveRanges = DistillMaterialService.intersectRanges(sampling.ranges, allowed)
                    }
                } else {
                    if (entity.rangesNeedReview) {
                        return MaterialSnapshotLoadResult.Failed(
                            errorCode = DistillErrorCodes.RANGES_NEED_REVIEW,
                            sourceId = entity.id,
                            sourceVersion = entity.revision,
                        )
                    }
                    effectiveRanges = allowed
                    isSampled = false
                }
            }

            if (effectiveRanges.isNotEmpty() && materialStore.resolve(entity.textFile) == null) {
                return MaterialSnapshotLoadResult.Failed(
                    errorCode = DistillErrorCodes.SOURCE_UNAVAILABLE,
                    sourceId = entity.id,
                    sourceVersion = entity.revision,
                )
            }

            val missingBody = DistillMaterialService.subtractRanges(nonSupplementBodyRanges, effectiveRanges).isNotEmpty()
            val isExcerpt = missingBody || isSampled || selectionWorkId != null || allowed != selected
            snapshots.add(
                LoadedMaterialSnapshot(
                    entity = entity,
                    sections = sections,
                    allowed = allowed,
                    sampling = sampling,
                    rawBlockIds = rawBlockIds,
                    boundBlockIds = boundBlockIds,
                    effectiveRanges = effectiveRanges,
                    blockRanges = blockRanges,
                    totalBodyChars = totalBodyChars,
                    isExcerpt = isExcerpt,
                    isSampled = isSampled,
                    hasParseGaps = hasParseGaps,
                    pendingScanPages = pendingScanPages,
                ),
            )
        }
        return MaterialSnapshotLoadResult.Ready(snapshots)
    }

    private fun normalizeSamplingMode(mode: String?): String =
        mode?.trim()?.lowercase()?.ifEmpty { DistillSampling.MODE_FULL } ?: DistillSampling.MODE_FULL

    private fun isSamplingModeActive(entities: List<DistillMaterialEntity>): Boolean =
        entities.any { normalizeSamplingMode(DistillEntityCodec.decodeSampling(it.samplingJson).mode) != DistillSampling.MODE_FULL }

    private fun filterBlankSnapshots(snapshots: List<LoadedMaterialSnapshot>): List<LoadedMaterialSnapshot> =
        snapshots.map { snap ->
            val chars = snap.effectiveRanges.sumOf { it.length }
            if (chars !in 1..SMALL_BLANK_CHECK_CHARS) {
                snap
            } else if (snap.blockRanges.isNotEmpty()) {
                val filteredBlocks = LinkedHashMap<String, List<DistillTextRange>>(snap.blockRanges.size)
                for ((blockId, ranges) in snap.blockRanges) {
                    val blockChars = ranges.sumOf { it.length }
                    val hasNonBlank = blockChars > SMALL_BLANK_CHECK_CHARS ||
                        (blockChars > 0 && materialStore.readText(snap.entity.textFile, ranges)?.any { it.isNotBlank() } == true)
                    if (hasNonBlank) {
                        filteredBlocks[blockId] = ranges
                    }
                }
                if (filteredBlocks.size == snap.blockRanges.size) {
                    snap
                } else {
                    val merged = DistillMaterialService.normalizeRanges(filteredBlocks.values.flatten())
                    snap.copy(
                        effectiveRanges = merged,
                        blockRanges = filteredBlocks,
                        isExcerpt = true,
                    )
                }
            } else {
                val hasNonBlank = materialStore.readText(snap.entity.textFile, snap.effectiveRanges)?.any { it.isNotBlank() } == true
                if (hasNonBlank) {
                    snap
                } else {
                    snap.copy(
                        effectiveRanges = emptyList(),
                        blockRanges = emptyMap(),
                        isExcerpt = true,
                    )
                }
            }
        }

    private suspend fun finalizeMaterialJobStartInTx(
        styleRow: DistillStyleEntity,
        operationId: String,
        callerFingerprint: String,
        attempt: Int,
        currentGen: String,
        blocks: List<DistillBlock>,
        snapshots: List<LoadedMaterialSnapshot>,
        materialMode: String,
        selectionWorkId: String?,
        frozenTemplate: DistillTemplate,
        reusableTemplateBlobId: String?,
        effectiveOutputFormat: DistillOutputFormat,
        blockOverrides: Map<String, DistillBlockRunOverride>,
        instructions: RunInstructions,
        effectiveTargetMode: DistillExtractTargetMode,
        requestedSelectedBlockIds: List<String>?,
        candidateSlots: List<DistillPromptSlot>,
        batchOptions: DistillBatchOptions,
        builtIns: DistillBuiltInTemplates,
        target: DistillResolvedTarget,
        retryOfJobId: String?,
        now: Long,
    ): TxStartOutcome {
        val frozenSourceSpecs = snapshots.mapIndexed { index, snap -> snap.toFrozenSpec(index) }
        val metaById = snapshots.associate { it.entity.id to it.toBatchSourceMeta() }

        val builtGroups = buildPreparedPurposeGroups(
            materialMode = materialMode,
            hasSelectionPerBlock = selectionWorkId != null || snapshots.any { it.blockRanges.isNotEmpty() },
            frozenTemplate = frozenTemplate,
            effectiveOutputFormat = effectiveOutputFormat,
            blockOverrides = blockOverrides,
            instructions = instructions,
            candidateSlots = candidateSlots,
            sourceSpecs = frozenSourceSpecs,
            sourceMetaByMaterialId = metaById,
            builtIns = builtIns,
            target = target,
        )
        if (builtGroups.groups.isEmpty()) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = if (selectionWorkId != null) DistillErrorCodes.EMPTY_SELECTION else DistillErrorCodes.EMPTY_SOURCE,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = snapshots.firstOrNull()?.entity?.id,
                    currentSourceVersion = snapshots.firstOrNull()?.entity?.revision,
                ),
            )
        }

        val coveredSlotIds = builtGroups.groups.flatMap { it.blockIds }
        val effectiveSelectedIdsForJob = if (builtGroups.uncoveredBlockIds.isNotEmpty()) {
            coveredSlotIds
        } else {
            requestedSelectedBlockIds
        }
        val effectiveTargetModeForJob = if (builtGroups.uncoveredBlockIds.isNotEmpty()) {
            DistillExtractTargetMode.PARTIAL
        } else {
            effectiveTargetMode
        }
        val anyExcerpt = frozenSourceSpecs.any { it.isExcerpt }
        val anySampled = frozenSourceSpecs.any { it.isSampled }
        val primarySource = snapshots.first()

        val overallPromptRequest = DistillPromptRequest(
            template = frozenTemplate,
            sourceText = "",
            sourceTitle = if (snapshots.size == 1) primarySource.entity.title.takeIf { it.isNotBlank() } else null,
            isSelectionScope = anyExcerpt,
            isSampledScope = anySampled,
            selectedBlockIds = effectiveSelectedIdsForJob,
            outputFormatOverride = effectiveOutputFormat,
            blockOverrides = blockOverrides,
            customInstruction = instructions.text,
            allowSampleSource = false,
        )
        val overallAssembled = DistillPrompt.assemble(request = overallPromptRequest, builtIns = builtIns)
        if (overallAssembled.slots.isEmpty()) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.NO_TARGET_BLOCKS,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = primarySource.entity.id,
                    currentSourceVersion = primarySource.entity.revision,
                ),
            )
        }

        val plannedBatches = planGroupsInTx(
            styleId = styleRow.id,
            groups = builtGroups.groups,
            options = batchOptions,
            overallRequest = overallPromptRequest,
            overallAssembled = overallAssembled,
            builtIns = builtIns,
            target = target,
            now = now,
        )

        val sourceRows = snapshots.mapIndexed { idx, snap ->
            val spec = frozenSourceSpecs[idx]
            FrozenSourceRowWithSections(
                row = DistillJobSourceEntity(
                    jobId = "",
                    materialId = spec.materialId,
                    orderIndex = idx,
                    materialRevision = spec.revision,
                    title = spec.title,
                    textFile = spec.textFile,
                    rangesJson = JsonInstant.encodeToString(spec.ranges),
                    allowedRangesJson = JsonInstant.encodeToString(spec.allowed),
                    blockRangesJson = JsonInstant.encodeToString(spec.blockRanges),
                    blockIdsJson = JsonInstant.encodeToString(spec.blockIds),
                    samplingJson = JsonInstant.encodeToString(spec.sampling),
                    charLength = spec.charLength,
                    isExcerpt = spec.isExcerpt,
                    sectionsBlobId = null,
                ),
                sections = snap.sections.stripPreviewsForSnapshot(),
            )
        }

        val isFirstExtract = blocks.none { it.content.isNotBlank() }
        val targetBlockBaseContents = freezeTargetBlockBaseContents(blocks, overallAssembled.slots)

        return persistAcceptedJobInTx(
            styleRow = styleRow,
            operationId = operationId,
            callerFingerprint = callerFingerprint,
            attempt = attempt,
            currentGen = currentGen,
            isFirstExtract = isFirstExtract,
            sourceId = primarySource.entity.id,
            sourceVersion = primarySource.entity.revision,
            sourceTitle = primarySource.entity.title,
            sourceSha256 = "",
            sourceBlobId = null,
            isExcerpt = anyExcerpt,
            scopeMode = DistillExtractScopeMode.FULL,
            selection = null,
            targetMode = effectiveTargetModeForJob,
            selectedBlockIds = effectiveSelectedIdsForJob,
            frozenTemplate = frozenTemplate,
            reusableTemplateBlobId = reusableTemplateBlobId,
            effectiveOutputFormat = effectiveOutputFormat,
            blockOverrides = blockOverrides,
            instructions = instructions,
            targetBlockBaseContents = targetBlockBaseContents,
            assembled = overallAssembled,
            target = target,
            retryOfJobId = retryOfJobId,
            batches = plannedBatches,
            batchOptions = batchOptions,
            materialMode = materialMode,
            selectionWorkId = selectionWorkId,
            frozenSources = frozenSourceSpecs,
            sourceRows = sourceRows,
            groups = builtGroups.groups,
            uncoveredBlockIds = builtGroups.uncoveredBlockIds,
            now = now,
        )
    }

    private data class BuiltPurposeGroups(
        val groups: List<PreparedGroupExecution>,
        val uncoveredBlockIds: List<String>,
    )

    private fun buildPreparedPurposeGroups(
        materialMode: String,
        hasSelectionPerBlock: Boolean,
        frozenTemplate: DistillTemplate,
        effectiveOutputFormat: DistillOutputFormat,
        blockOverrides: Map<String, DistillBlockRunOverride>,
        instructions: RunInstructions,
        candidateSlots: List<DistillPromptSlot>,
        sourceSpecs: List<FrozenJobSourceSpec>,
        sourceMetaByMaterialId: Map<String, DistillBatchSourceMeta>,
        builtIns: DistillBuiltInTemplates,
        target: DistillResolvedTarget,
        frozenPurposeGroups: List<FrozenPurposeGroupSpec>? = null,
    ): BuiltPurposeGroups {
        val specById = sourceSpecs.associateBy { it.materialId }
        val uncovered = ArrayList<String>()
        data class GroupKey(val inputs: List<Pair<String, List<DistillTextRange>>>, val separateBlock: String?)
        val groupedSlots = linkedMapOf<GroupKey, MutableList<DistillPromptSlot>>()
        fun assign(slot: DistillPromptSlot, inputs: List<Pair<String, List<DistillTextRange>>>) {
            if (inputs.isEmpty()) {
                uncovered.add(slot.blockId)
                return
            }
            val key = GroupKey(inputs, slot.blockId.takeIf { frozenTemplate.tier == DistillTier.PROFESSIONAL })
            groupedSlots.getOrPut(key) { ArrayList() }.add(slot)
        }

        if (frozenPurposeGroups != null) {
            val frozenGroupByBlockId = LinkedHashMap<String, FrozenPurposeGroupSpec>()
            for (group in frozenPurposeGroups) {
                for (blockId in group.blockIds) {
                    frozenGroupByBlockId[blockId] = group
                }
            }
            for (slot in candidateSlots) {
                val frozenGroup = frozenGroupByBlockId[slot.blockId]
                val slotInputs = if (frozenGroup != null) {
                    frozenGroup.sourceMaterialIds.mapNotNull { matId ->
                        if (matId !in specById) return@mapNotNull null
                        val ranges = frozenGroup.sourceRangesByMaterialId[matId].orEmpty()
                        if (ranges.isNotEmpty()) matId to ranges else null
                    }
                } else {
                    emptyList()
                }
                assign(slot, slotInputs)
            }
        } else {
            for (slot in candidateSlots) {
                val slotInputs = ArrayList<Pair<String, List<DistillTextRange>>>()
                for (spec in sourceSpecs) {
                    // Assigned mode: empty blockIds means unassigned; never route to all blocks.
                    val assignedMatch = materialMode != MATERIAL_MODE_ASSIGNED ||
                        slot.blockId in spec.blockIds
                    if (!assignedMatch) continue
                    val ranges = if (hasSelectionPerBlock) {
                        spec.blockRanges[slot.blockId].orEmpty()
                    } else {
                        spec.ranges
                    }
                    if (ranges.isNotEmpty()) {
                        slotInputs.add(spec.materialId to ranges)
                    }
                }
                assign(slot, slotInputs)
            }
        }

        val modelKey = DistillBatchPromptKey.modelKey(
            modelId = target.model.id.toString(),
            thinkingEffort = target.selectionSnapshot.thinkingEffort,
        )
        val budget = compressionInputBudget(target.model, target.params.maxTokens)
        val groups = ArrayList<PreparedGroupExecution>(groupedSlots.size)

        groupedSlots.forEach { (key, slots) ->
            val inputs = key.inputs
            val blockIds = slots.map { it.blockId }
            val groupId = "g_" + DistillEntityCodec.sha256Hex(blockIds.joinToString(",")).take(12)
            val groupSpecs = inputs.mapNotNull { specById[it.first] }
            val rangesByMat = LinkedHashMap<String, List<DistillTextRange>>(inputs.size)
            for ((matId, ranges) in inputs) {
                rangesByMat[matId] = ranges
            }
            val groupMeta = LinkedHashMap<String, DistillBatchSourceMeta>(inputs.size)
            for (spec in groupSpecs) {
                sourceMetaByMaterialId[spec.materialId]?.let { groupMeta[spec.materialId] = it }
            }
            val isMultiBook = groupSpecs.size > 1
            val isSampled = groupSpecs.any { it.isSampled }
            val isExcerpt = groupSpecs.any { it.isExcerpt }
            val localRequest = DistillPromptRequest(
                template = frozenTemplate,
                sourceText = "",
                sourceTitle = if (!isMultiBook) groupSpecs.firstOrNull()?.title?.takeIf { it.isNotBlank() } else null,
                isSelectionScope = isExcerpt,
                isSampledScope = isSampled,
                selectedBlockIds = blockIds,
                outputFormatOverride = effectiveOutputFormat,
                blockOverrides = blockOverrides,
                customInstruction = instructions.text,
                allowSampleSource = false,
            )
            val localAssembled = DistillPrompt.assemble(request = localRequest, builtIns = builtIns)
            val generalPrompt = localRequest.generalPromptOverride ?: localRequest.template.generalPrompt

            val obsKeys = LinkedHashMap<String, String>(groupSpecs.size)
            var totalChars = 0
            var totalTokens = 0
            for (spec in groupSpecs) {
                val r = rangesByMat[spec.materialId].orEmpty()
                totalChars += r.sumOf { it.length }
                val secs = groupMeta[spec.materialId]?.sections.orEmpty()
                totalTokens += DistillBatching.estimateTokensForRanges(secs, r)
                val obsPrompt = DistillBatching.observationPrompt(
                    slots = localAssembled.slots,
                    generalPrompt = generalPrompt,
                    supplement = instructions.text,
                    bookTitle = spec.title,
                    isMultiBook = isMultiBook,
                    isSampled = spec.isSampled,
                )
                val obsHash = DistillEntityCodec.sha256Hex("v2|purpose=${blockIds.joinToString(",")}|prompt=$obsPrompt")
                obsKeys[spec.materialId] = DistillBatchPromptKey.forObservation(
                    instructionHash = obsHash,
                    modelKey = modelKey,
                    materialId = spec.materialId,
                    groupId = groupId,
                ).encode()
            }

            val synthHash = DistillEntityCodec.sha256Hex(
                "synth|purpose=${blockIds.joinToString(",")}|prompt=${localAssembled.systemPrompt}",
            )
            val synthKey = DistillBatchPromptKey.forSynthesis(
                instructionHash = synthHash,
                modelKey = modelKey,
                groupId = groupId,
            ).encode()
            val noteTokens = budget?.let { maxOf(MIN_BATCH_TOKENS, it - TokenCounter.count(localAssembled.systemPrompt)) }

            groups.add(
                PreparedGroupExecution(
                    groupId = groupId,
                    blockIds = blockIds,
                    globalSlots = slots,
                    localRequest = localRequest,
                    localAssembled = localAssembled,
                    sourceSpecs = groupSpecs,
                    sourceMetaByMaterialId = groupMeta,
                    sourceRangesByMaterialId = rangesByMat,
                    isMultiBook = isMultiBook,
                    isSampled = isSampled,
                    isExcerpt = isExcerpt,
                    observationPromptKeyByMaterialId = obsKeys,
                    synthesisPromptKey = synthKey,
                    noteTokens = noteTokens,
                    totalChars = totalChars,
                    totalTokens = totalTokens,
                ),
            )
        }
        return BuiltPurposeGroups(groups = groups, uncoveredBlockIds = uncovered)
    }

    private suspend fun acceptRetryInTx(
        params: DistillRetryJobParams,
        callerFingerprint: String,
        builtIns: DistillBuiltInTemplates,
        settingsSnapshot: Settings,
        currentGen: String,
        now: Long,
    ): TxStartOutcome {
        // 1. Strict idempotent replay for retry operationId.
        dao.getJobByOperationId(params.operationId)?.let { existing ->
            if (existing.restoreGeneration != currentGen) {
                return rejectedWithStyleContextInTx(DistillErrorCodes.RESTORE_GENERATION_CHANGED, existing.styleId)
            }
            val existingBasis = loadFrozenBasisInTx(existing.id)
            if (existingBasis == null || existingBasis.requestFingerprint != callerFingerprint) {
                return rejectedWithStyleContextInTx(DistillErrorCodes.OPERATION_CONFLICT, existing.styleId)
            }
            return TxStartOutcome.Replayed(hydrateJobInTx(existing))
        }

        // 2. Load prior job and its frozen snapshot.
        val priorEntity = dao.getJob(params.jobId)
            ?: return TxStartOutcome.Rejected(DistillJobStartResult.Rejected(DistillErrorCodes.JOB_NOT_FOUND))
        val priorBasis = loadFrozenBasisInTx(priorEntity.id)

        // 3. Verify style exists and has no active in-flight job.
        val styleRow = dao.getStyle(priorEntity.styleId)
        if (styleRow == null || styleRow.deletedAt != null) {
            return TxStartOutcome.Rejected(DistillJobStartResult.Rejected(DistillErrorCodes.STYLE_NOT_FOUND))
        }

        findActiveJobConflictInTx(
            styleRow = styleRow,
            currentGen = currentGen,
            reportedSourceId = priorBasis?.sourceId ?: priorEntity.sourceId,
            reportedSourceVersion = priorBasis?.sourceVersion ?: priorEntity.sourceVersion,
        )?.let { return it }

        // 4. Take source STRICTLY from prior job's frozen snapshot (never from current live style).
        val priorSourceId = priorBasis?.sourceId ?: priorEntity.sourceId
        val priorSourceVersion = priorBasis?.sourceVersion ?: priorEntity.sourceVersion
        val priorSourceTitle = priorBasis?.sourceTitle.orEmpty()
        val priorBatches = dao.listBatches(priorEntity.id)
        val priorJobSources = dao.listJobSources(priorEntity.id)
        val priorStatus = DistillEntityCodec.parseJobStatus(priorEntity.status)
        val hasUncertainBatch = priorBatches.any { it.batchStatus in UNCERTAIN_BATCHES }
        val priorFinalUnconfirmed = priorStatus == DistillJobStatus.NEEDS_VERIFICATION &&
            (priorBatches.isEmpty() || priorBatches.all { it.batchStatus == DistillBatchStatus.DONE })
        if ((!params.resendUnconfirmed && priorFinalUnconfirmed) ||
            (!params.resendUnconfirmed && !params.useFinishedBatches && hasUncertainBatch)
        ) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.BATCH_UNCONFIRMED,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = priorSourceId,
                    currentSourceVersion = priorSourceVersion,
                ),
            )
        }
        val usesFrozenJobSources = priorJobSources.isNotEmpty()
        val pastedSource = !usesFrozenJobSources && (priorBatches.isEmpty() ||
            priorBasis?.boundTemplate?.tier == DistillTier.PROFESSIONAL)
        val priorFullSourceText = if (pastedSource) {
            DistillChunkCodec.readBlob(dao, priorEntity.sourceBlobId)
        } else {
            ""
        }
        if (pastedSource && priorFullSourceText.isBlank()) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.EMPTY_SOURCE,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = priorSourceId,
                    currentSourceVersion = priorSourceVersion,
                ),
            )
        }
        if (pastedSource &&
            priorBasis != null &&
            priorBasis.sourceSha256.isNotBlank() &&
            DistillEntityCodec.sha256Hex(priorFullSourceText) != priorBasis.sourceSha256
        ) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.SOURCE_MISMATCH,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = priorSourceId,
                    currentSourceVersion = priorSourceVersion,
                ),
            )
        }

        // 5. Take scope & selection STRICTLY from prior snapshot overlaid only with explicit selectionOverride.
        val priorSelection = priorBasis?.selection ?: DistillEntityCodec.decodeSelection(priorEntity.selectionJson)
        if (!usesFrozenJobSources &&
            priorBasis == null &&
            !priorEntity.selectionJson.isNullOrBlank() &&
            priorSelection == null &&
            params.selectionOverride == null
        ) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.SOURCE_MISMATCH,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = priorSourceId,
                    currentSourceVersion = priorSourceVersion,
                ),
            )
        }
        val priorScopeMode = if (usesFrozenJobSources) {
            DistillExtractScopeMode.FULL
        } else {
            priorBasis?.scopeMode ?: if (priorSelection != null) {
                DistillExtractScopeMode.SELECTION
            } else {
                DistillExtractScopeMode.FULL
            }
        }
        val effectiveScopeMode = if (!usesFrozenJobSources && params.selectionOverride != null) {
            DistillExtractScopeMode.SELECTION
        } else {
            priorScopeMode
        }
        val effectiveSelection: DistillTextSelection?
        val effectiveSourceText: String
        if (!usesFrozenJobSources && effectiveScopeMode == DistillExtractScopeMode.SELECTION) {
            val rawSel = params.selectionOverride ?: priorSelection
            val check = if (!priorSourceId.isNullOrBlank()) {
                validateAndSliceSelection(priorFullSourceText, priorSourceId, priorSourceVersion, rawSel)
            } else {
                validateAndSliceSelectionLegacy(priorFullSourceText, priorSourceVersion, rawSel)
            }
            when (check) {
                is SelectionCheck.Invalid -> {
                    return TxStartOutcome.Rejected(
                        DistillJobStartResult.Rejected(
                            errorCode = check.errorCode,
                            currentStyleRevision = styleRow.revision,
                            currentSourceId = priorSourceId,
                            currentSourceVersion = priorSourceVersion,
                        ),
                    )
                }
                is SelectionCheck.Valid -> {
                    effectiveSelection = check.normalized
                    effectiveSourceText = check.slicedText
                }
            }
        } else {
            effectiveSelection = null
            effectiveSourceText = priorFullSourceText
        }

        // 6. Take template, outputFormat, blockOverrides, supplement strictly from prior snapshot + explicit override.
        val priorBoundTemplate = priorBasis?.boundTemplate
            ?: decodeTemplateBlobInTx(priorEntity.templateSnapshotBlobId)
            ?: priorEntity.templateId?.takeIf { it.isNotBlank() }?.let { tid ->
                builtIns.findById(tid) ?: loadUserTemplatesInTx().firstOrNull { it.id == tid }
            }
            ?: return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.SOURCE_MISMATCH,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = priorSourceId,
                    currentSourceVersion = priorSourceVersion,
                ),
            )
        val effectiveOutputFormat = priorBasis?.outputFormat ?: priorBoundTemplate.outputFormat
        val effectiveBlockOverrides = priorBasis?.blockOverrides.orEmpty()
        val instructions = RunInstructions(
            params.supplementOverride ?: priorBasis?.supplementText.orEmpty(), priorBasis?.habitReference.orEmpty(),
        )
        val frozenTemplate = priorBoundTemplate.copy(outputFormat = effectiveOutputFormat)
        val reusableTemplateBlobId = priorEntity.templateSnapshotBlobId?.takeIf {
            it.isNotBlank() && frozenTemplate == priorBoundTemplate
        }

        // 7. Take expected target blocks strictly from prior snapshot overlaid only with explicit selectedBlockIds.
        val priorExpectedIds = (priorBasis?.expectedBlocks?.takeIf { it.isNotEmpty() }
            ?: DistillEntityCodec.decodeExpectedBlocks(priorEntity.expectedBlocksJson))
            .map { it.blockId }
        val mappedSelectedIds: List<String> = if (params.selectedBlockIds != null) {
            val mapped = mapSelectedBlockIdsStrict(params.selectedBlockIds, frozenTemplate)
                ?: return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.NO_TARGET_BLOCKS,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = priorSourceId,
                        currentSourceVersion = priorSourceVersion,
                    ),
                )
            if (mapped.isEmpty()) {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.NO_TARGET_BLOCKS,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = priorSourceId,
                        currentSourceVersion = priorSourceVersion,
                    ),
                )
            }
            mapped
        } else {
            val mapped = mapSelectedBlockIds(priorExpectedIds, frozenTemplate)
            if (mapped.isEmpty()) {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.NO_TARGET_BLOCKS,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = priorSourceId,
                        currentSourceVersion = priorSourceVersion,
                    ),
                )
            }
            mapped
        }
        val effectiveTargetMode = when {
            params.selectedBlockIds != null -> DistillExtractTargetMode.PARTIAL
            priorBasis != null -> priorBasis.targetMode
            else -> DistillExtractTargetMode.PARTIAL
        }

        val promptRequest = DistillPromptRequest(
            template = frozenTemplate,
            sourceText = effectiveSourceText,
            sourceTitle = priorSourceTitle.takeIf { it.isNotBlank() },
            isSelectionScope = effectiveScopeMode == DistillExtractScopeMode.SELECTION || priorBasis?.isExcerpt == true,
            selectedBlockIds = mappedSelectedIds,
            outputFormatOverride = effectiveOutputFormat,
            blockOverrides = effectiveBlockOverrides,
            customInstruction = instructions.text,
            allowSampleSource = false,
        )
        val assembled = DistillPrompt.assemble(request = promptRequest, builtIns = builtIns)
        if (assembled.slots.isEmpty()) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.NO_TARGET_BLOCKS,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = priorSourceId,
                    currentSourceVersion = priorSourceVersion,
                ),
            )
        }

        // 8. Take model config strictly from prior snapshot + explicit overrides; NEVER fall back to live style/chat model.
        val priorModel = priorBasis?.modelSelection
            ?: DistillEntityCodec.decodeModelSelection(priorEntity.modelConfigJson)
            ?: DistillModelSelection()
        val effectiveModelSelection = mergeModelOverride(
            base = priorModel,
            override = params.modelOverride,
            streamOverride = params.streamOverride,
        )
        if (effectiveModelSelection.modelId.isNullOrBlank()) {
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = DistillErrorCodes.MODEL_UNAVAILABLE,
                    selectionSnapshot = effectiveModelSelection,
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = priorSourceId,
                    currentSourceVersion = priorSourceVersion,
                ),
            )
        }
        val resolution = DistillGeneration.resolveTarget(
            settings = settingsSnapshot,
            requestSelection = effectiveModelSelection,
            styleSelection = null,
            configDefaultSelection = null,
        )
        val target = when (resolution) {
            is DistillModelResolution.Unavailable -> {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = resolution.errorCode,
                        selectionSnapshot = resolution.selectionSnapshot,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = priorSourceId,
                        currentSourceVersion = priorSourceVersion,
                    ),
                )
            }
            is DistillModelResolution.Ready -> resolution.target
        }

        // 9. Snapshot current target block base contents at this retry's acceptance revision.
        val liveBlocks = loadStyleBlocksInTx(styleRow.id)
        val isFirstExtract = liveBlocks.none { it.content.isNotBlank() }
        val attempt = maxOf(priorEntity.attempt, styleRow.activeJobAttempt) + 1

        if (usesFrozenJobSources) {
            // Reconstruct strictly from prior job's frozen distill_job_source snapshots (never live materials).
            val priorBasisById = priorBasis?.sources?.associateBy { it.materialId }.orEmpty()
            val frozenSpecs = ArrayList<FrozenJobSourceSpec>(priorJobSources.size)
            val metaById = LinkedHashMap<String, DistillBatchSourceMeta>(priorJobSources.size)
            val copiedSourceRows = ArrayList<FrozenSourceRowWithSections>(priorJobSources.size)

            val priorFrozenGroups = priorBasis?.purposeGroups?.takeIf { it.isNotEmpty() }
            for (row in priorJobSources) {
                val rawSections = DistillEntityCodec.decodeMaterialSections(
                    DistillChunkCodec.readBlob(dao, row.sectionsBlobId),
                )
                val sections = rawSections.stripPreviewsForSnapshot()
                val canReuseSectionsBlob = !row.sectionsBlobId.isNullOrBlank() &&
                    rawSections.none { it.preview.isNotEmpty() }
                val ranges = DistillEntityCodec.decodeTextRanges(row.rangesJson)
                val allowed = DistillEntityCodec.decodeTextRanges(row.allowedRangesJson)
                val blockRanges = DistillEntityCodec.decodeBlockRangesMap(row.blockRangesJson)
                val blockIds = DistillEntityCodec.decodeStringList(row.blockIdsJson)
                val sampling = DistillEntityCodec.decodeSampling(row.samplingJson)
                val usedInPriorJob = ranges.isNotEmpty() ||
                    blockRanges.values.any { it.isNotEmpty() } ||
                    priorFrozenGroups?.any { it.sourceRangesByMaterialId[row.materialId]?.isNotEmpty() == true } == true
                if (usedInPriorJob && materialStore.resolve(row.textFile) == null) {
                    return TxStartOutcome.Rejected(
                        DistillJobStartResult.Rejected(
                            errorCode = DistillErrorCodes.SOURCE_UNAVAILABLE,
                            currentStyleRevision = styleRow.revision,
                            currentSourceId = row.materialId,
                            currentSourceVersion = row.materialRevision,
                        ),
                    )
                }
                val prevSpec = priorBasisById[row.materialId]
                val nonSupplementChars = prevSpec?.totalBodyChars ?: DistillMaterialService.normalizeRanges(
                    sections.filter { !it.supplement && it.end > it.start }.map { DistillTextRange(it.start, it.end) },
                ).sumOf { it.length }
                val isSampled = prevSpec?.isSampled
                    ?: (normalizeSamplingMode(sampling.mode) != DistillSampling.MODE_FULL || priorBasis?.selectionWorkId != null)
                val spec = FrozenJobSourceSpec(
                    materialId = row.materialId,
                    revision = row.materialRevision,
                    orderIndex = row.orderIndex,
                    title = row.title,
                    textFile = row.textFile,
                    ranges = ranges,
                    allowed = allowed,
                    blockRanges = blockRanges,
                    blockIds = blockIds,
                    sampling = sampling,
                    charLength = row.charLength,
                    totalBodyChars = nonSupplementChars,
                    isExcerpt = row.isExcerpt,
                    isSampled = isSampled,
                    hasParseGaps = prevSpec?.hasParseGaps == true,
                    pendingScanPages = prevSpec?.pendingScanPages ?: 0,
                )
                frozenSpecs.add(spec)
                metaById[row.materialId] = DistillBatchSourceMeta(
                    materialId = row.materialId,
                    title = row.title,
                    textFile = row.textFile,
                    sections = sections,
                    isSampled = isSampled,
                )
                copiedSourceRows.add(
                    FrozenSourceRowWithSections(
                        row = row.copy(jobId = ""),
                        sections = sections,
                        reusableSectionsBlobId = if (canReuseSectionsBlob) row.sectionsBlobId else null,
                    ),
                )
            }

            val materialMode = priorBasis?.materialMode ?: MATERIAL_MODE_COMBINED
            val selectionWorkId = priorBasis?.selectionWorkId
            val priorBatchOptions = priorBasis?.batchOptions ?: DistillBatchOptions()
            val builtGroups = buildPreparedPurposeGroups(
                materialMode = materialMode,
                hasSelectionPerBlock = selectionWorkId != null || frozenSpecs.any { it.blockRanges.isNotEmpty() },
                frozenTemplate = frozenTemplate,
                effectiveOutputFormat = effectiveOutputFormat,
                blockOverrides = effectiveBlockOverrides,
                instructions = instructions,
                candidateSlots = assembled.slots,
                sourceSpecs = frozenSpecs,
                sourceMetaByMaterialId = metaById,
                builtIns = builtIns,
                target = target,
                frozenPurposeGroups = priorFrozenGroups,
            )
            if (builtGroups.groups.isEmpty()) {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.EMPTY_SOURCE,
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = priorSourceId,
                        currentSourceVersion = priorSourceVersion,
                    ),
                )
            }
            val combinedUncovered = (priorBasis?.uncoveredBlockIds.orEmpty() + builtGroups.uncoveredBlockIds).distinct()
            val coveredSlotIds = builtGroups.groups.flatMap { it.blockIds }
            val effectiveSelectedIdsForRetry = if (builtGroups.uncoveredBlockIds.isNotEmpty()) {
                coveredSlotIds
            } else {
                mappedSelectedIds
            }
            val effectiveRequestForRetry = promptRequest.copy(
                selectedBlockIds = effectiveSelectedIdsForRetry,
                isSampledScope = frozenSpecs.any { it.isSampled },
            )
            val effectiveAssembledForRetry = DistillPrompt.assemble(effectiveRequestForRetry, builtIns)
            val targetBlockBaseContents = freezeTargetBlockBaseContents(liveBlocks, effectiveAssembledForRetry.slots)

            val batches = if (priorBatches.isEmpty()) {
                planGroupsInTx(
                    styleId = styleRow.id,
                    groups = builtGroups.groups,
                    options = priorBatchOptions,
                    overallRequest = effectiveRequestForRetry,
                    overallAssembled = effectiveAssembledForRetry,
                    builtIns = builtIns,
                    target = target,
                    now = now,
                )
            } else {
                continueGroupBatches(
                    styleId = styleRow.id,
                    prior = priorBatches,
                    groups = builtGroups.groups,
                    options = priorBatchOptions,
                    overallRequest = effectiveRequestForRetry,
                    overallAssembled = effectiveAssembledForRetry,
                    builtIns = builtIns,
                    target = target,
                    useFinishedOnly = params.useFinishedBatches,
                    now = now,
                )
            }

            return persistAcceptedJobInTx(
                styleRow = styleRow,
                operationId = params.operationId,
                callerFingerprint = callerFingerprint,
                attempt = attempt,
                currentGen = currentGen,
                isFirstExtract = isFirstExtract,
                sourceId = priorSourceId,
                sourceVersion = priorSourceVersion,
                sourceTitle = priorSourceTitle,
                sourceSha256 = "",
                sourceBlobId = null,
                isExcerpt = frozenSpecs.any { it.isExcerpt },
                scopeMode = DistillExtractScopeMode.FULL,
                selection = null,
                targetMode = if (combinedUncovered.isNotEmpty()) DistillExtractTargetMode.PARTIAL else effectiveTargetMode,
                selectedBlockIds = effectiveSelectedIdsForRetry,
                frozenTemplate = frozenTemplate,
                reusableTemplateBlobId = reusableTemplateBlobId,
                effectiveOutputFormat = effectiveOutputFormat,
                blockOverrides = effectiveBlockOverrides,
                instructions = instructions,
                targetBlockBaseContents = targetBlockBaseContents,
                assembled = effectiveAssembledForRetry,
                target = target,
                retryOfJobId = priorEntity.id,
                batches = batches,
                batchOptions = priorBatchOptions,
                materialMode = materialMode,
                selectionWorkId = selectionWorkId,
                frozenSources = frozenSpecs,
                sourceRows = copiedSourceRows,
                groups = builtGroups.groups,
                uncoveredBlockIds = combinedUncovered,
                now = now,
            )
        }

        val targetBlockBaseContents = freezeTargetBlockBaseContents(liveBlocks, assembled.slots)
        val groups = pastedGroups(promptRequest, assembled, builtIns, target)
        val batches = when {
            groups.isNotEmpty() -> continueGroupBatches(
                styleRow.id, priorBatches, groups, priorBasis?.batchOptions ?: DistillBatchOptions(),
                promptRequest, assembled, builtIns, target, params.useFinishedBatches, now,
            )
            priorBatches.isEmpty() || pastedSource -> null
            else -> continueBatches(priorBatches, promptRequest, assembled, builtIns, target, params.useFinishedBatches, now)
        }
        val sourceBlobId = priorEntity.sourceBlobId?.takeIf { it.isNotBlank() }
            ?: priorFullSourceText.takeIf { it.isNotEmpty() }?.let { DistillChunkCodec.writeBlob(dao, it) }
        val sourceSha256 = priorBasis?.sourceSha256?.takeIf { it.isNotBlank() }
            ?: DistillEntityCodec.sha256Hex(priorFullSourceText)

        return persistAcceptedJobInTx(
            styleRow = styleRow,
            operationId = params.operationId,
            callerFingerprint = callerFingerprint,
            attempt = attempt,
            currentGen = currentGen,
            isFirstExtract = isFirstExtract,
            sourceId = priorSourceId,
            sourceVersion = priorSourceVersion,
            sourceTitle = priorSourceTitle,
            sourceSha256 = sourceSha256,
            sourceBlobId = sourceBlobId,
            isExcerpt = priorBasis?.isExcerpt == true,
            scopeMode = effectiveScopeMode,
            selection = effectiveSelection,
            targetMode = effectiveTargetMode,
            selectedBlockIds = mappedSelectedIds,
            frozenTemplate = frozenTemplate,
            reusableTemplateBlobId = reusableTemplateBlobId,
            effectiveOutputFormat = effectiveOutputFormat,
            blockOverrides = effectiveBlockOverrides,
            instructions = instructions,
            targetBlockBaseContents = targetBlockBaseContents,
            assembled = assembled,
            target = target,
            retryOfJobId = priorEntity.id,
            batches = batches,
            batchOptions = priorBasis?.batchOptions ?: DistillBatchOptions(),
            materialMode = MATERIAL_MODE_COMBINED,
            selectionWorkId = null,
            frozenSources = emptyList(),
            sourceRows = emptyList(),
            groups = groups,
            uncoveredBlockIds = emptyList(),
            now = now,
        )
    }

    private suspend fun persistAcceptedJobInTx(
        styleRow: DistillStyleEntity,
        operationId: String,
        callerFingerprint: String,
        attempt: Int,
        currentGen: String,
        isFirstExtract: Boolean,
        sourceId: String?,
        sourceVersion: Long,
        sourceTitle: String,
        sourceSha256: String,
        sourceBlobId: String?,
        isExcerpt: Boolean,
        scopeMode: DistillExtractScopeMode,
        selection: DistillTextSelection?,
        targetMode: DistillExtractTargetMode,
        selectedBlockIds: List<String>?,
        frozenTemplate: DistillTemplate,
        reusableTemplateBlobId: String?,
        effectiveOutputFormat: DistillOutputFormat,
        blockOverrides: Map<String, DistillBlockRunOverride>,
        instructions: RunInstructions,
        targetBlockBaseContents: Map<String, String>,
        assembled: DistillAssembledPrompt,
        target: DistillResolvedTarget,
        retryOfJobId: String?,
        batches: AcceptedBatches?,
        batchOptions: DistillBatchOptions,
        materialMode: String,
        selectionWorkId: String?,
        frozenSources: List<FrozenJobSourceSpec>,
        sourceRows: List<FrozenSourceRowWithSections>,
        groups: List<PreparedGroupExecution>,
        uncoveredBlockIds: List<String>,
        now: Long,
    ): TxStartOutcome.Created {
        val newJobId = Uuid.random().toString()
        val normalizedRetryOfJobId = retryOfJobId?.trim()?.takeIf { it.isNotEmpty() && it != newJobId }
        val expectedBlocks = assembled.slots.map { it.toExpectedBlock() }
        val templateBlobId = reusableTemplateBlobId
            ?: DistillChunkCodec.writeBlob(dao, DistillEntityCodec.encodeTemplateJson(frozenTemplate))

        val purposeGroupSpecs = groups.map { g ->
            FrozenPurposeGroupSpec(
                groupId = g.groupId,
                blockIds = g.blockIds,
                sourceMaterialIds = g.sourceSpecs.map { it.materialId },
                sourceRangesByMaterialId = g.sourceRangesByMaterialId,
                isSampled = g.isSampled,
                isExcerpt = g.isExcerpt,
            )
        }
        val basis = DistillJobFrozenBasis(
            jobId = newJobId,
            operationId = operationId,
            styleId = styleRow.id,
            restoreGeneration = currentGen,
            targetStyleRevision = styleRow.revision,
            isFirstExtract = isFirstExtract,
            sourceId = sourceId,
            sourceVersion = sourceVersion,
            sourceTitle = sourceTitle,
            sourceSha256 = sourceSha256,
            isExcerpt = isExcerpt,
            scopeMode = scopeMode,
            selection = selection,
            targetMode = targetMode,
            selectedBlockIds = selectedBlockIds,
            expectedBlocks = expectedBlocks,
            baseBlocks = loadStyleBlocksInTx(styleRow.id),
            targetBlockBaseContents = targetBlockBaseContents,
            templateId = frozenTemplate.id,
            boundTemplate = frozenTemplate,
            outputFormat = effectiveOutputFormat,
            blockOverrides = blockOverrides,
            supplementText = instructions.supplement,
            habitReference = instructions.reference,
            modelSelection = target.selectionSnapshot,
            retryOfJobId = normalizedRetryOfJobId,
            requestFingerprint = callerFingerprint,
            batchOptions = batchOptions,
            materialMode = materialMode,
            selectionWorkId = selectionWorkId,
            sources = frozenSources,
            purposeGroups = purposeGroupSpecs,
            uncoveredBlockIds = uncoveredBlockIds,
        )
        val basisBlobId = DistillChunkCodec.writeBlob(dao, JsonInstant.encodeToString(basis))

        val entity = DistillJobEntity(
            id = newJobId,
            styleId = styleRow.id,
            operationId = operationId,
            attempt = attempt,
            seq = 1L,
            processToken = processToken,
            restoreGeneration = currentGen,
            status = DistillJobStatus.QUEUED.name,
            pauseRequested = false,
            stopRequested = false,
            targetStyleRevision = styleRow.revision,
            isFirstExtract = isFirstExtract,
            sourceId = sourceId,
            sourceVersion = sourceVersion,
            sourceBlobId = sourceBlobId,
            selectionJson = selection?.let { JsonInstant.encodeToString(it) },
            templateId = frozenTemplate.id,
            templateSnapshotBlobId = templateBlobId,
            expectedBlocksJson = JsonInstant.encodeToString(expectedBlocks),
            modelConfigJson = JsonInstant.encodeToString(target.selectionSnapshot),
            streamingPreviewBlobId = null,
            outputBlobId = null,
            candidateId = null,
            inputReceiptStatus = DistillReceiptStatus.NOT_APPLICABLE.name,
            inputTotalBytes = null,
            inputRetainedBytes = null,
            finishReasonRaw = null,
            stopReason = null,
            outputConfirmed = false,
            usageJson = JsonInstant.encodeToString(DistillJobUsage()),
            errorCode = null,
            errorHttpStatus = null,
            appliedToStyle = false,
            createdAt = now,
            updatedAt = now,
            finishedAt = null,
        )
        dao.insertJob(entity)
        if (sourceRows.isNotEmpty()) {
            val persistedSourceRows = sourceRows.map { item ->
                val strippedSections = item.sections.stripPreviewsForSnapshot()
                val sectionsBlobId = item.reusableSectionsBlobId?.takeIf {
                    it.isNotBlank() && item.sections.none { section -> section.preview.isNotEmpty() }
                } ?: DistillChunkCodec.writeBlob(dao, JsonInstant.encodeToString(strippedSections))
                item.row.copy(jobId = newJobId, sectionsBlobId = sectionsBlobId)
            }
            dao.upsertJobSources(persistedSourceRows)
        }
        batches?.rows?.takeIf { it.isNotEmpty() }?.let { rows -> dao.insertBatches(rows.map { it.copy(jobId = newJobId) }) }
        dao.upsertOperation(
            DistillOperationEntity(
                operationId = jobBasisOperationId(newJobId),
                domain = OPERATION_DOMAIN_JOB,
                targetId = styleRow.id,
                restoreGeneration = currentGen,
                settingsRestoreGeneration = "",
                fingerprint = callerFingerprint,
                status = DistillOperationStatus.APPLIED.name,
                payloadBlobId = basisBlobId,
                createdAt = now,
                updatedAt = now,
            ),
        )
        if (normalizedRetryOfJobId != null) {
            dao.upsertOperation(
                DistillOperationEntity(
                    operationId = distillJobRetryOperationId(newJobId),
                    domain = DISTILL_OP_DOMAIN_JOB_RETRY,
                    targetId = normalizedRetryOfJobId,
                    restoreGeneration = currentGen,
                    settingsRestoreGeneration = "",
                    fingerprint = newJobId,
                    status = DistillOperationStatus.APPLIED.name,
                    payloadBlobId = "",
                    createdAt = now,
                    updatedAt = now,
                ),
            )
        }
        dao.updateStyle(
            styleRow.copy(
                activeJobId = entity.id,
                activeJobAttempt = entity.attempt,
            ),
        )

        val hydrated = hydrateJobInTx(entity)
        val execution = PreparedExecution(
            targetStyleRevision = styleRow.revision,
            isFirstExtract = isFirstExtract,
            boundTemplate = frozenTemplate,
            effectiveOutputFormat = effectiveOutputFormat,
            targetBlockBaseContents = targetBlockBaseContents,
            assembled = assembled,
            target = target,
            batching = batches?.batching,
            materialMode = materialMode,
            selectionWorkId = selectionWorkId,
            uncoveredBlockIds = uncoveredBlockIds,
            groups = groups,
            batchOptions = batchOptions,
        )
        return TxStartOutcome.Created(hydrated, execution)
    }

    // ---------- Reading Books in Batches (Single & Multi-Group Isolated) ----------

    private suspend fun planGroupsInTx(
        styleId: String,
        groups: List<PreparedGroupExecution>,
        options: DistillBatchOptions,
        overallRequest: DistillPromptRequest,
        overallAssembled: DistillAssembledPrompt,
        builtIns: DistillBuiltInTemplates,
        target: DistillResolvedTarget,
        now: Long,
    ): AcceptedBatches {
        val batching = prepareBatching(overallRequest, overallAssembled, builtIns, target)
        val allRows = ArrayList<DistillBatchEntity>()
        val isMultiGroup = groups.size > 1
        var level0Order = 0

        for ((groupIndex, group) in groups.withIndex()) {
            val groupLevel0 = planSingleGroupLevel0InTx(
                styleId = styleId,
                group = group,
                options = options,
                target = target,
                now = now,
            )
            // Single book + single group + fits in 1 batch -> send as a direct single request.
            val keepAsBatched = if (groupLevel0.size > 1) {
                true
            } else if (groupLevel0.size == 1) {
                group.isMultiBook && options.mode == DistillBatchMode.MANUAL
            } else {
                false
            }
            if (keepAsBatched) {
                for (row in groupLevel0) {
                    allRows.add(row.copy(orderIndex = level0Order++))
                }
            }
            if (isMultiGroup) {
                val label = group.globalSlots.joinToString("、") { it.title }
                allRows.add(
                    DistillBatchEntity(
                        id = Uuid.random().toString(),
                        jobId = "",
                        level = DistillBatchExecutor.SYNTHESIS_LEVEL,
                        orderIndex = groupIndex,
                        textFile = null,
                        promptKey = group.synthesisPromptKey,
                        firstTitle = label,
                        lastTitle = label,
                        charLength = group.totalChars,
                        tokens = group.totalTokens,
                        status = DistillBatchStatus.PENDING.name,
                        updatedAt = now,
                    ),
                )
            }
        }
        return AcceptedBatches(batching, allRows)
    }

    private suspend fun planSingleGroupLevel0InTx(
        styleId: String,
        group: PreparedGroupExecution,
        options: DistillBatchOptions,
        target: DistillResolvedTarget,
        now: Long,
    ): List<DistillBatchEntity> {
        if (group.sourceSpecs.isEmpty() || options.mode == DistillBatchMode.SINGLE) return emptyList()
        val budget = compressionInputBudget(target.model, target.params.maxTokens)
        if (options.mode == DistillBatchMode.AUTO) {
            val singleLimit = budget?.let { it - TokenCounter.count(group.localAssembled.systemPrompt) }
            if (singleLimit == null || group.totalTokens <= singleLimit) {
                return emptyList()
            }
        }

        val maxChapters = options.chaptersPerBatch.takeIf { options.mode == DistillBatchMode.MANUAL }
        val groupRows = ArrayList<DistillBatchEntity>()

        for (spec in group.sourceSpecs) {
            val ranges = group.sourceRangesByMaterialId[spec.materialId].orEmpty()
            if (ranges.isEmpty()) continue
            val meta = group.sourceMetaByMaterialId[spec.materialId] ?: continue
            val obsKey = group.observationPromptKeyByMaterialId.getValue(spec.materialId)
            val obsPrompt = DistillBatching.observationPrompt(
                slots = group.localAssembled.slots,
                generalPrompt = group.generalPrompt,
                supplement = group.localRequest.customInstruction,
                bookTitle = spec.title,
                isMultiBook = group.isMultiBook,
                isSampled = spec.isSampled,
            )
            val maxTokens = when (options.mode) {
                DistillBatchMode.MANUAL -> options.tokensPerBatch
                else -> maxOf(MIN_BATCH_TOKENS, (budget ?: MIN_BATCH_TOKENS) - TokenCounter.count(obsPrompt))
            }
            val readText: (DistillTextRange) -> String = { range ->
                materialStore.readText(spec.textFile, listOf(range))?.single().orEmpty()
            }

            // Reuse only finished batches whose text file, exact purpose+prompt+model key, and ranges
            // remain completely inside this book's current effective ranges without bridging gaps.
            val kept = ArrayList<DistillBatchEntity>()
            for (row in dao.listReusableBatches(styleId, spec.textFile, obsKey)) {
                val rowRanges = row.toPlan().ranges
                val overlaps = kept.any { other ->
                    other.toPlan().ranges.any { a -> rowRanges.any { b -> a.start < b.end && b.start < a.end } }
                }
                if (rowRanges.isNotEmpty() && !overlaps && DistillBatching.covers(ranges, rowRanges)) {
                    kept.add(row)
                }
            }
            val missingRanges = DistillMaterialService.subtractRanges(ranges, kept.flatMap { it.toPlan().ranges })
            val missingPlans = if (missingRanges.isEmpty()) {
                emptyList()
            } else {
                DistillBatching.planForRanges(meta.sections, missingRanges, maxTokens, maxChapters, readText)
            }
            val bookRows = missingPlans.map { plan ->
                plan.copy(
                    firstTitle = DistillBatching.batchDisplayTitle(spec.title, plan.firstTitle, group.isMultiBook),
                    lastTitle = DistillBatching.batchDisplayTitle(spec.title, plan.lastTitle, group.isMultiBook),
                ).toEntity("", 0, spec.textFile, obsKey, now)
            } + kept.map(::carryOver)
            groupRows.addAll(bookRows.sortedBy { it.toPlan().ranges.firstOrNull()?.start ?: 0 })
        }
        return groupRows
    }

    private suspend fun continueGroupBatches(
        styleId: String,
        prior: List<DistillBatchEntity>,
        groups: List<PreparedGroupExecution>,
        options: DistillBatchOptions,
        overallRequest: DistillPromptRequest,
        overallAssembled: DistillAssembledPrompt,
        builtIns: DistillBuiltInTemplates,
        target: DistillResolvedTarget,
        useFinishedOnly: Boolean,
        now: Long,
    ): AcceptedBatches {
        val batching = prepareBatching(overallRequest, overallAssembled, builtIns, target)
            .copy(useFinishedOnly = useFinishedOnly)
        val groupById = groups.associateBy { it.groupId }
        val newIds = HashMap<String, String>()
        val rows = ArrayList<DistillBatchEntity>()
        val seenGroupsWithSynthesis = HashSet<String>()
        val seenGroupsWithLevel0 = HashSet<String>()

        for (row in prior) {
            val parsed = DistillBatchPromptKey.parse(row.promptKey)
            val group = groupById[parsed.groupId] ?: continue
            if (row.level == DistillBatchExecutor.SYNTHESIS_LEVEL) {
                if (groups.size <= 1) continue
                seenGroupsWithSynthesis.add(group.groupId)
                val targetSynthParsed = DistillBatchPromptKey.parse(group.synthesisPromptKey)
                val synthFits = parsed.instructionHash == targetSynthParsed.instructionHash &&
                    (overallRequest.template.tier != DistillTier.PROFESSIONAL || parsed.modelKey == targetSynthParsed.modelKey)
                val keep = synthFits && row.batchStatus == DistillBatchStatus.DONE
                val next = if (keep) {
                    carryOver(row)
                } else {
                    row.copy(
                        id = Uuid.random().toString(),
                        promptKey = group.synthesisPromptKey,
                        status = DistillBatchStatus.PENDING.name,
                        outputBlobId = null,
                        outputTokens = 0,
                        usageJson = "{}",
                        errorCode = null,
                        errorHttpStatus = null,
                        updatedAt = now,
                    )
                }
                rows.add(next)
                newIds[row.id] = next.id
            } else if (row.level > 0) {
                val condensePrompt = DistillBatching.condensePrompt(group.localAssembled.slots, group.isMultiBook)
                val expectedHash = DistillEntityCodec.sha256Hex(
                    "condense|${group.blockIds.joinToString(",")}|$condensePrompt",
                )
                val notesFit = useFinishedOnly || (parsed.instructionHash == expectedHash &&
                    (overallRequest.template.tier != DistillTier.PROFESSIONAL ||
                        parsed.modelKey == DistillBatchPromptKey.parse(group.synthesisPromptKey).modelKey))
                val inputs = JsonInstant.decodeFromString<List<String>>(row.inputIdsJson).map { newIds[it] }
                if (!notesFit || row.batchStatus != DistillBatchStatus.DONE || inputs.any { it == null }) continue
                val next = carryOver(row).copy(inputIdsJson = JsonInstant.encodeToString(inputs.filterNotNull()))
                rows.add(next)
                newIds[row.id] = next.id
            } else {
                val matId = parsed.materialId ?: group.sourceSpecs.firstOrNull { it.textFile == row.textFile }?.materialId
                val expectedKey = matId?.let { group.observationPromptKeyByMaterialId[it] }
                if (expectedKey == null) continue
                seenGroupsWithLevel0.add(group.groupId)
                val expected = DistillBatchPromptKey.parse(expectedKey)
                val notesFit = useFinishedOnly || (parsed.instructionHash == expected.instructionHash &&
                    (overallRequest.template.tier != DistillTier.PROFESSIONAL || parsed.modelKey == expected.modelKey))
                val keep = notesFit && row.batchStatus == DistillBatchStatus.DONE
                val next = if (keep) {
                    carryOver(row)
                } else {
                    row.copy(
                        id = Uuid.random().toString(),
                        promptKey = expectedKey,
                        status = DistillBatchStatus.PENDING.name,
                        outputBlobId = null,
                        outputTokens = 0,
                        usageJson = "{}",
                        errorCode = null,
                        errorHttpStatus = null,
                        updatedAt = now,
                    )
                }
                rows.add(next)
                if (keep) newIds[row.id] = next.id
            }
        }

        // Plan any group whose target block set changed on retry (so it had no matching prior level-0 rows).
        if (!useFinishedOnly) {
            var nextLevel0Order = (rows.filter { it.level == 0 }.maxOfOrNull { it.orderIndex } ?: -1) + 1
            for (group in groups) {
                if (group.groupId in seenGroupsWithLevel0) continue
                val planned = planSingleGroupLevel0InTx(styleId, group, options, target, now)
                val keepAsBatched = planned.size > 1 || (planned.size == 1 && group.isMultiBook && options.mode == DistillBatchMode.MANUAL)
                if (keepAsBatched) {
                    for (r in planned) {
                        rows.add(r.copy(orderIndex = nextLevel0Order++))
                    }
                }
            }
        }

        // Ensure every group in a multi-group job has a synthesis row (e.g. if narrowed or newly split).
        if (groups.size > 1) {
            groups.forEachIndexed { idx, group ->
                if (group.groupId !in seenGroupsWithSynthesis) {
                    val label = group.globalSlots.joinToString("、") { it.title }
                    rows.add(
                        DistillBatchEntity(
                            id = Uuid.random().toString(),
                            jobId = "",
                            level = DistillBatchExecutor.SYNTHESIS_LEVEL,
                            orderIndex = idx,
                            textFile = null,
                            promptKey = group.synthesisPromptKey,
                            firstTitle = label,
                            lastTitle = label,
                            charLength = group.totalChars,
                            tokens = group.totalTokens,
                            status = DistillBatchStatus.PENDING.name,
                            updatedAt = now,
                        ),
                    )
                }
            }
        }
        return AcceptedBatches(batching, rows)
    }

    /** Finished batches move to the new attempt with their notes; all others are read again. */
    private fun continueBatches(
        prior: List<DistillBatchEntity>,
        request: DistillPromptRequest,
        assembled: DistillAssembledPrompt,
        builtIns: DistillBuiltInTemplates,
        target: DistillResolvedTarget,
        useFinishedOnly: Boolean,
        now: Long,
    ): AcceptedBatches {
        val batching = prepareBatching(request, assembled, builtIns, target).copy(useFinishedOnly = useFinishedOnly)
        // Asking for a result from what is finished keeps those notes even when the instructions changed.
        val notesFit = useFinishedOnly ||
            prior.first().promptKey.substringBefore(':') == batching.promptKey.substringBefore(':')
        val newIds = HashMap<String, String>()
        val rows = ArrayList<DistillBatchEntity>()
        for (row in prior) {
            val keep = notesFit && row.batchStatus == DistillBatchStatus.DONE
            if (row.level > 0) {
                val inputs = JsonInstant.decodeFromString<List<String>>(row.inputIdsJson).map { newIds[it] }
                if (!keep || inputs.any { it == null }) continue
                rows.add(carryOver(row).copy(inputIdsJson = JsonInstant.encodeToString(inputs.filterNotNull())))
            } else if (keep) {
                rows.add(carryOver(row))
            } else {
                rows.add(
                    row.copy(
                        id = Uuid.random().toString(),
                        promptKey = batching.promptKey,
                        status = DistillBatchStatus.PENDING.name,
                        outputBlobId = null,
                        outputTokens = 0,
                        usageJson = "{}",
                        errorCode = null,
                        errorHttpStatus = null,
                        updatedAt = now,
                    ),
                )
            }
            newIds[row.id] = rows.last().id
        }
        return AcceptedBatches(batching, rows)
    }

    /** The usage stays with the attempt that paid for it. */
    private fun carryOver(row: DistillBatchEntity): DistillBatchEntity =
        row.copy(id = Uuid.random().toString(), usageJson = "{}")

    private fun prepareBatching(
        request: DistillPromptRequest,
        assembled: DistillAssembledPrompt,
        builtIns: DistillBuiltInTemplates,
        target: DistillResolvedTarget,
    ): PreparedBatching {
        val batching = PreparedBatching(request, builtIns, assembled.slots, promptKey = "")
        val instructions = DistillBatching.observationPrompt(assembled.slots, batching.generalPrompt, request.customInstruction)
        return batching.copy(
            promptKey = "${DistillEntityCodec.sha256Hex(instructions)}:${target.model.id}",
            noteTokens = compressionInputBudget(target.model, target.params.maxTokens)
                ?.let { maxOf(MIN_BATCH_TOKENS, it - TokenCounter.count(assembled.systemPrompt)) },
        )
    }

    /** Divides a job that started as one request after the service refused its length (legacy DB65 fallback). */
    private suspend fun divideRefusedRequest(jobId: String, batching: PreparedBatching): Boolean {
        val whole = batching.whole ?: return false
        val textFile = batching.textFile ?: return false
        val sections = dao.listSectionsOfText(textFile).map { it.section }
        val halves = DistillBatching.split(whole, sections) { materialStore.readText(textFile, listOf(it))?.single().orEmpty() } ?: return false
        dao.insertBatches(halves.mapIndexed { index, half -> half.toEntity(jobId, index, textFile, batching.promptKey, clock()) })
        return true
    }

    /**
     * Divides a single-request purpose group after the provider refuses its length.
     * Multiple books split into one observation batch per book; a single book splits in half using
     * its frozen `distill_job_source` sections (never live shared-file lookup).
     */
    private suspend fun divideGroupRefusedRequest(
        jobId: String,
        group: PreparedGroupExecution,
    ): Boolean {
        val existingLevel0 = dao.listBatches(jobId).filter { it.level == 0 }
        val nextOrderStart = (existingLevel0.maxOfOrNull { it.orderIndex } ?: -1) + 1
        val now = clock()
        val newRows = ArrayList<DistillBatchEntity>()

        if (group.sourceSpecs.size > 1) {
            var order = nextOrderStart
            for (spec in group.sourceSpecs) {
                val ranges = group.sourceRangesByMaterialId[spec.materialId].orEmpty()
                if (ranges.isEmpty()) continue
                val meta = group.sourceMetaByMaterialId[spec.materialId] ?: continue
                val touched = meta.sections.filter { sec -> ranges.any { it.start < sec.end && sec.start < it.end } }
                val firstTitle = touched.firstOrNull()?.let(DistillBatching::label)?.takeIf { it.isNotEmpty() } ?: spec.title
                val lastTitle = touched.lastOrNull()?.let(DistillBatching::label)?.takeIf { it.isNotEmpty() } ?: spec.title
                val tokens = DistillBatching.estimateTokensForRanges(meta.sections, ranges)
                val obsKey = group.observationPromptKeyByMaterialId.getValue(spec.materialId)
                newRows.add(
                    DistillBatchPlan(
                        ranges = ranges,
                        firstTitle = DistillBatching.batchDisplayTitle(spec.title, firstTitle, isMultiBook = true),
                        lastTitle = DistillBatching.batchDisplayTitle(spec.title, lastTitle, isMultiBook = true),
                        tokens = tokens,
                    ).toEntity(jobId, order++, spec.textFile, obsKey, now),
                )
            }
        } else {
            val spec = group.sourceSpecs.singleOrNull() ?: return false
            val ranges = group.sourceRangesByMaterialId[spec.materialId].orEmpty()
            if (ranges.isEmpty()) return false
            val meta = group.sourceMetaByMaterialId[spec.materialId] ?: return false
            val touched = meta.sections.filter { sec -> ranges.any { it.start < sec.end && sec.start < it.end } }
            val whole = DistillBatchPlan(
                ranges = ranges,
                firstTitle = touched.firstOrNull()?.let(DistillBatching::label)?.takeIf { it.isNotEmpty() } ?: spec.title,
                lastTitle = touched.lastOrNull()?.let(DistillBatching::label)?.takeIf { it.isNotEmpty() } ?: spec.title,
                tokens = DistillBatching.estimateTokensForRanges(meta.sections, ranges),
            )
            val halves = DistillBatching.split(whole, meta.sections) { range ->
                materialStore.readText(spec.textFile, listOf(range))?.single().orEmpty()
            } ?: return false
            val obsKey = group.observationPromptKeyByMaterialId.getValue(spec.materialId)
            halves.forEachIndexed { idx, half ->
                newRows.add(
                    half.copy(
                        firstTitle = DistillBatching.batchDisplayTitle(spec.title, half.firstTitle, group.isMultiBook),
                        lastTitle = DistillBatching.batchDisplayTitle(spec.title, half.lastTitle, group.isMultiBook),
                    ).toEntity(jobId, nextOrderStart + idx, spec.textFile, obsKey, now),
                )
            }
        }

        if (newRows.isEmpty()) return false
        dao.insertBatches(newRows)
        return true
    }

    /** Reads only one purpose group's ranges on demand via [DistillMaterialStore.readText]. */
    private fun readGroupSourceText(group: PreparedGroupExecution): String? {
        if (group.sourceSpecs.isEmpty()) return group.localRequest.sourceText
        val inputs = ArrayList<DistillSourceTextSliceInput>(group.sourceSpecs.size)
        for (spec in group.sourceSpecs) {
            val ranges = group.sourceRangesByMaterialId[spec.materialId].orEmpty()
            if (ranges.isEmpty()) continue
            val texts = materialStore.readText(spec.textFile, ranges) ?: return null
            val meta = group.sourceMetaByMaterialId[spec.materialId]
            inputs.add(
                DistillSourceTextSliceInput(
                    title = spec.title,
                    isSampled = spec.isSampled,
                    sections = meta?.sections.orEmpty(),
                    segments = ranges.zip(texts),
                ),
            )
        }
        return DistillBatching.formatSingleRequestSource(inputs)
    }

    // ---------- Core Execution Pipeline ----------

    private suspend fun executeActiveRun(
        run: ActiveRun,
        acceptedJob: DistillJob,
        prepared: PreparedExecution,
    ) {
        var persistedTerminal = false
        var latestJob = acceptedJob
        var latestNotices = DistillAgyNotices()
        var latestCanRetryNonStream = false

        try {
            run.started.set(true)
            // Withdraw before sending if user stopped/paused while queued or restore rotated.
            if (readRestoreGenerationOrNull() != run.restoreGeneration) {
                persistedTerminal = true
                return
            }
            if (run.stopRequested.get()) {
                val stopped = persistTerminalState(
                    run = run,
                    status = DistillJobStatus.STOPPED,
                    visibleText = "",
                    finishReasonRaw = null,
                    stopReason = null,
                    outputConfirmed = false,
                    usage = DistillJobUsage(),
                    receipt = DistillInputReceipt(status = DistillReceiptStatus.NOT_APPLICABLE),
                    notices = DistillAgyNotices(),
                    errorCode = null,
                    errorHttpStatus = null,
                    canRetryNonStream = false,
                    canAutoApplyFirstExtract = false,
                    prepared = prepared,
                    pauseRequested = run.pauseRequested.get(),
                    stopRequested = true,
                )
                if (stopped != null) latestJob = stopped.job
                persistedTerminal = true
                return
            }
            if (run.pauseRequested.get()) {
                val paused = persistTerminalState(
                    run = run,
                    status = DistillJobStatus.PAUSED,
                    visibleText = "",
                    finishReasonRaw = null,
                    stopReason = null,
                    outputConfirmed = false,
                    usage = DistillJobUsage(),
                    receipt = DistillInputReceipt(status = DistillReceiptStatus.NOT_APPLICABLE),
                    notices = DistillAgyNotices(),
                    errorCode = null,
                    errorHttpStatus = null,
                    canRetryNonStream = false,
                    canAutoApplyFirstExtract = false,
                    prepared = prepared,
                    pauseRequested = true,
                    stopRequested = false,
                )
                if (paused != null) latestJob = paused.job
                persistedTerminal = true
                return
            }

            acquireForeground(run)

            // Transition QUEUED -> RUNNING before opening provider call.
            latestJob = transitionToRunning(run) ?: run {
                persistedTerminal = true
                return
            }

            val lastPreviewPersistMs = AtomicLong(0L)
            val callbacks = object : DistillStreamCallbacks {
                override suspend fun onTextDelta(fullText: String, usage: DistillJobUsage) {
                    val now = clock()
                    val seq = run.seq.incrementAndGet()
                    val resetEpoch = run.resetEpoch.get()
                    val activeStatus = when {
                        run.stopRequested.get() -> DistillJobStatus.STOPPING
                        run.pauseRequested.get() -> DistillJobStatus.PAUSING
                        else -> DistillJobStatus.RUNNING
                    }
                    latestJob = latestJob.copy(
                        seq = seq,
                        status = activeStatus,
                        pauseRequested = run.pauseRequested.get(),
                        stopRequested = run.stopRequested.get(),
                        hasStreamingPreview = fullText.isNotEmpty(),
                        streamingPreviewText = fullText,
                        usage = usage,
                        updatedAt = now,
                    )
                    publishSnapshot(
                        DistillJobSnapshot(
                            job = latestJob,
                            notices = latestNotices,
                            transport = prepared.target.transport,
                            canRetryNonStream = false,
                            inCurrentProcess = true,
                        ),
                    )
                    if (fullText.isNotEmpty()) {
                        val prev = lastPreviewPersistMs.get()
                        if ((prev == 0L || now - prev >= PREVIEW_PERSIST_INTERVAL_MS) &&
                            lastPreviewPersistMs.compareAndSet(prev, now)
                        ) {
                            run.previewWriter.enqueue(
                                PreviewPersistSnapshot(
                                    resetEpoch = resetEpoch,
                                    fullText = fullText,
                                    usage = usage,
                                    seq = seq,
                                    now = now,
                                ),
                            )
                        }
                    }
                }

                override suspend fun onUsage(usage: DistillJobUsage) {
                    val now = clock()
                    val seq = run.seq.incrementAndGet()
                    latestJob = latestJob.copy(
                        seq = seq,
                        usage = usage,
                        updatedAt = now,
                    )
                    publishSnapshot(
                        DistillJobSnapshot(
                            job = latestJob,
                            notices = latestNotices,
                            transport = prepared.target.transport,
                            canRetryNonStream = false,
                            inCurrentProcess = true,
                        ),
                    )
                }

                override suspend fun onReset(usage: DistillJobUsage) {
                    // Increment resetEpoch, drain/cancel any pending or in-flight preview write slot,
                    // clear both preview pointers atomically, preserve accumulated usage, and notify.
                    val newEpoch = run.resetEpoch.incrementAndGet()
                    val now = clock()
                    val requestedSeq = run.seq.incrementAndGet()
                    lastPreviewPersistMs.set(0L)
                    run.previewWriter.resetAndDrain(newEpoch) {
                        clearPersistedStreamingPreview(run, usage, requestedSeq, now)
                    }
                    val effectiveSeq = maxOf(requestedSeq, run.seq.get())
                    latestJob = latestJob.copy(
                        seq = effectiveSeq,
                        hasStreamingPreview = false,
                        streamingPreviewText = null,
                        finishReasonRaw = null,
                        stopReason = null,
                        outputConfirmed = false,
                        usage = usage,
                        updatedAt = now,
                    )
                    publishSnapshot(
                        DistillJobSnapshot(
                            job = latestJob,
                            notices = latestNotices,
                            transport = prepared.target.transport,
                            canRetryNonStream = false,
                            inCurrentProcess = true,
                        ),
                    )
                }
            }

            suspend fun attempt(assembled: DistillAssembledPrompt) = DistillGeneration.executeSingleAttempt(
                target = prepared.target,
                assembled = assembled,
                providerManager = providerManager,
                usageRecorder = usageRecorder,
                capture = run.capture,
                callbacks = callbacks,
            )

            val groupBlockIdsByGroup = prepared.groups.associate { it.groupId to it.blockIds }
            suspend fun notifyBatchProgress() {
                val entity = dao.getJob(run.jobId) ?: return
                latestJob = latestJob.copy(
                    seq = run.seq.incrementAndGet(),
                    status = when {
                        run.stopRequested.get() -> DistillJobStatus.STOPPING
                        run.pauseRequested.get() -> DistillJobStatus.PAUSING
                        else -> DistillJobStatus.RUNNING
                    },
                    pauseRequested = run.pauseRequested.get(),
                    stopRequested = run.stopRequested.get(),
                    batches = DistillEntityCodec.loadBatches(dao, entity, groupBlockIdsByGroup),
                    updatedAt = clock(),
                )
                publishSnapshot(
                    DistillJobSnapshot(
                        job = latestJob,
                        notices = latestNotices,
                        transport = prepared.target.transport,
                        inCurrentProcess = true,
                    ),
                )
            }

            // Path A: Multi-purpose-group isolated execution (observation, condense, and synthesis per group).
            if (prepared.groups.size > 1) {
                executeMultiGroupRun(
                    run = run,
                    prepared = prepared,
                    onBatchProgress = ::notifyBatchProgress,
                    onUpdateNotices = { notices, retryNonStream ->
                        latestNotices = notices
                        latestCanRetryNonStream = retryNonStream
                    },
                )
                persistedTerminal = true
                return
            }

            // Path B: Single purpose group (single or multi-book material job) or legacy pasted/DB65 job.
            val batching = prepared.batching
            val singleGroup = prepared.groups.singleOrNull()
            var complete = true
            val single: DistillGenerationOutcome? = if (singleGroup != null) {
                val hasLevel0 = dao.listBatches(run.jobId).any { it.level == 0 }
                if (hasLevel0) {
                    null
                } else {
                    val formattedSource = readGroupSourceText(singleGroup)
                    if (formattedSource == null) {
                        persistTerminalState(
                            run = run,
                            status = DistillJobStatus.FAILED,
                            visibleText = "",
                            finishReasonRaw = null,
                            stopReason = null,
                            outputConfirmed = false,
                            usage = DistillJobUsage(),
                            receipt = DistillInputReceipt(),
                            notices = latestNotices,
                            errorCode = DistillErrorCodes.SOURCE_UNAVAILABLE,
                            errorHttpStatus = null,
                            canRetryNonStream = false,
                            canAutoApplyFirstExtract = false,
                            prepared = prepared,
                            pauseRequested = run.pauseRequested.get(),
                            stopRequested = run.stopRequested.get(),
                        )
                        persistedTerminal = true
                        return
                    }
                    val builtIns = batching?.builtIns ?: templateLoader.loadBuiltIns()
                    val directAssembled = DistillPrompt.assemble(
                        request = singleGroup.localRequest.copy(
                            sourceText = formattedSource,
                            sourceIsNotes = false,
                            isSampledScope = singleGroup.isSampled,
                        ),
                        builtIns = builtIns,
                    )
                    val whole = runCatching { attempt(directAssembled) }
                    val error = whole.exceptionOrNull()
                    if (error is CancellationException) throw error
                    val refused = if (error != null) {
                        DistillGeneration.classifyError(
                            error = error,
                            transport = prepared.target.transport,
                            notices = run.capture.notices,
                            hasPartialText = run.capture.visibleText.isNotBlank(),
                        ).errorCode in DistillBatchExecutor.TOO_LARGE
                    } else {
                        val result = whole.getOrThrow()
                        result.errorCode in DistillBatchExecutor.TOO_LARGE || result.receipt.status == DistillReceiptStatus.PARTIAL
                    }
                    val divided = refused &&
                        prepared.batchOptions.mode != DistillBatchMode.SINGLE &&
                        !run.stopRequested.get() &&
                        readRestoreGenerationOrNull() == run.restoreGeneration &&
                        divideGroupRefusedRequest(run.jobId, singleGroup)
                    if (divided) null else whole.getOrThrow()
                }
            } else if (batching != null && dao.listBatches(run.jobId).isNotEmpty()) {
                null
            } else {
                val whole = runCatching { attempt(prepared.assembled) }
                val error = whole.exceptionOrNull()
                if (error is CancellationException) throw error
                val refused = if (error != null) {
                    DistillGeneration.classifyError(
                        error = error,
                        transport = prepared.target.transport,
                        notices = run.capture.notices,
                        hasPartialText = run.capture.visibleText.isNotBlank(),
                    ).errorCode in DistillBatchExecutor.TOO_LARGE
                } else {
                    val result = whole.getOrThrow()
                    result.errorCode in DistillBatchExecutor.TOO_LARGE || result.receipt.status == DistillReceiptStatus.PARTIAL
                }
                val divided = refused && batching != null && !run.stopRequested.get() &&
                    readRestoreGenerationOrNull() == run.restoreGeneration && divideRefusedRequest(run.jobId, batching)
                if (divided) null else whole.getOrThrow()
            }

            val outcome = single ?: run {
                checkNotNull(batching)
                val result = if (singleGroup != null) {
                    batchExecutor.runGroup(
                        jobId = run.jobId,
                        groupId = singleGroup.groupId,
                        target = prepared.target,
                        slots = singleGroup.localAssembled.slots,
                        generalPrompt = singleGroup.generalPrompt,
                        supplement = singleGroup.localRequest.customInstruction,
                        sourcesByMaterialId = singleGroup.sourceMetaByMaterialId,
                        isMultiBook = singleGroup.isMultiBook,
                        noteTokens = singleGroup.noteTokens,
                        useFinishedOnly = batching.useFinishedOnly,
                        mayContinue = { !run.pauseRequested.get() && !run.stopRequested.get() },
                        isCurrent = { readRestoreGenerationOrNull() == run.restoreGeneration },
                        onProgress = ::notifyBatchProgress,
                    )
                } else {
                    batchExecutor.run(
                        jobId = run.jobId,
                        target = prepared.target,
                        slots = batching.slots,
                        generalPrompt = batching.generalPrompt,
                        supplement = batching.request.customInstruction,
                        noteTokens = batching.noteTokens,
                        useFinishedOnly = batching.useFinishedOnly,
                        mayContinue = { !run.pauseRequested.get() && !run.stopRequested.get() },
                        isCurrent = { readRestoreGenerationOrNull() == run.restoreGeneration },
                        onProgress = ::notifyBatchProgress,
                    )
                }
                if (result is DistillBatchResult.Ready && !run.pauseRequested.get()) {
                    complete = result.complete
                    val synthReq = (singleGroup?.localRequest ?: batching.request).copy(
                        sourceText = result.notes,
                        sourceIsNotes = true,
                        isSampledScope = singleGroup?.isSampled ?: batching.request.isSampledScope,
                    )
                    attempt(DistillPrompt.assemble(synthReq, batching.builtIns))
                } else {
                    val failure = result as? DistillBatchResult.Failed
                    latestCanRetryNonStream = failure?.canRetryNonStream == true
                    persistTerminalState(
                        run = run,
                        status = when {
                            run.stopRequested.get() -> DistillJobStatus.STOPPED
                            failure != null -> failure.status
                            else -> DistillJobStatus.PAUSED
                        },
                        visibleText = "",
                        finishReasonRaw = null,
                        stopReason = null,
                        outputConfirmed = false,
                        usage = DistillJobUsage(),
                        receipt = DistillInputReceipt(),
                        notices = latestNotices,
                        errorCode = failure?.errorCode,
                        errorHttpStatus = failure?.errorHttpStatus,
                        canRetryNonStream = failure?.canRetryNonStream == true,
                        canAutoApplyFirstExtract = false,
                        prepared = prepared,
                        pauseRequested = run.pauseRequested.get(),
                        stopRequested = run.stopRequested.get(),
                    )
                    persistedTerminal = true
                    return
                }
            }

            latestNotices = outcome.notices
            latestCanRetryNonStream = outcome.canRetryNonStream

            if (readRestoreGenerationOrNull() != run.restoreGeneration) {
                persistedTerminal = true
                return
            }

            val stopRequested = run.stopRequested.get()
            val pauseRequested = run.pauseRequested.get()

            val finalStatus: DistillJobStatus
            val finalErrorCode: String?
            val allowAutoApply: Boolean
            when {
                stopRequested -> {
                    finalStatus = DistillJobStatus.STOPPED
                    finalErrorCode = null
                    allowAutoApply = false
                }
                pauseRequested -> {
                    finalStatus = if (outcome.status == DistillJobStatus.COMPLETED) {
                        DistillJobStatus.PAUSED
                    } else {
                        outcome.status
                    }
                    finalErrorCode = if (finalStatus == DistillJobStatus.PAUSED) null else outcome.errorCode
                    allowAutoApply = false
                }
                else -> {
                    finalStatus = if (complete || outcome.status != DistillJobStatus.COMPLETED) outcome.status else DistillJobStatus.PARTIAL
                    finalErrorCode = outcome.errorCode
                    allowAutoApply = complete && outcome.canAutoApplyFirstExtract && prepared.isFirstExtract
                }
            }

            persistTerminalState(
                run = run,
                status = finalStatus,
                visibleText = outcome.visibleText,
                finishReasonRaw = outcome.finishReasonRaw,
                stopReason = outcome.stopReason?.name?.lowercase(),
                outputConfirmed = if (stopRequested) false else outcome.outputConfirmed,
                usage = outcome.usage,
                receipt = outcome.receipt,
                notices = outcome.notices,
                errorCode = finalErrorCode,
                errorHttpStatus = outcome.errorHttpStatus,
                canRetryNonStream = outcome.canRetryNonStream,
                canAutoApplyFirstExtract = allowAutoApply,
                prepared = prepared,
                pauseRequested = pauseRequested,
                stopRequested = stopRequested,
            )
            persistedTerminal = true
        } catch (cancel: CancellationException) {
            // Persist minimal terminal state in finally, then let cancellation keep propagating.
            throw cancel
        } catch (error: Throwable) {
            Log.w(TAG, "Job ${run.jobId} attempt ${run.attempt} failed (${error.javaClass.simpleName})")
            val classified = DistillGeneration.classifyError(
                error = error,
                transport = prepared.target.transport,
                notices = run.capture.notices,
                hasPartialText = run.capture.visibleText.isNotBlank(),
            )
            val status = when {
                classified.isTruncation -> DistillJobStatus.TRUNCATED
                classified.isUnconfirmed -> DistillJobStatus.NEEDS_VERIFICATION
                else -> DistillJobStatus.FAILED
            }
            withContext(NonCancellable) {
                runCatching {
                    persistTerminalState(
                        run = run,
                        status = status,
                        visibleText = run.capture.visibleText,
                        finishReasonRaw = run.capture.finishReasonRaw,
                        stopReason = if (classified.isTruncation) "max_tokens" else null,
                        outputConfirmed = false,
                        usage = run.capture.usage,
                        receipt = run.capture.receipt,
                        notices = run.capture.notices,
                        errorCode = classified.errorCode,
                        errorHttpStatus = classified.httpStatus,
                        canRetryNonStream = classified.canRetryNonStream,
                        canAutoApplyFirstExtract = false,
                        prepared = prepared,
                        pauseRequested = run.pauseRequested.get(),
                        stopRequested = run.stopRequested.get(),
                    )
                }.onFailure { persistErr ->
                    Log.w(TAG, "Job ${run.jobId} failed to persist error state (${persistErr.javaClass.simpleName})")
                }
            }
            persistedTerminal = true
        } finally {
            withContext(NonCancellable) {
                runCatching { run.previewWriter.closeAndDrain() }
                if (!persistedTerminal && readRestoreGenerationOrNull() == run.restoreGeneration) {
                    val stoppedByUser = run.stopRequested.get()
                    val terminalStatus = if (stoppedByUser) {
                        DistillJobStatus.STOPPED
                    } else {
                        DistillJobStatus.NEEDS_VERIFICATION
                    }
                    runCatching {
                        persistTerminalState(
                            run = run,
                            status = terminalStatus,
                            visibleText = run.capture.visibleText,
                            finishReasonRaw = run.capture.finishReasonRaw,
                            stopReason = null,
                            outputConfirmed = false,
                            usage = run.capture.usage,
                            receipt = run.capture.receipt,
                            notices = run.capture.notices,
                            errorCode = null,
                            errorHttpStatus = null,
                            canRetryNonStream = latestCanRetryNonStream,
                            canAutoApplyFirstExtract = false,
                            prepared = prepared,
                            pauseRequested = run.pauseRequested.get(),
                            stopRequested = stoppedByUser,
                        )
                    }.onFailure { err ->
                        Log.w(TAG, "Job ${run.jobId} cleanup persist failed (${err.javaClass.simpleName})")
                    }
                }
                detachActiveRun(run)
                releaseForeground(run)
            }
        }
    }

    /**
     * Executes a multi-purpose-group job where every purpose group is physically isolated across
     * observation (level 0), condensation (level 1..999), and synthesis (level 1000), then
     * assembles the finished blocks strictly by immutable `blockId`.
     */
    private suspend fun executeMultiGroupRun(
        run: ActiveRun,
        prepared: PreparedExecution,
        onBatchProgress: suspend () -> Unit,
        onUpdateNotices: (DistillAgyNotices, Boolean) -> Unit,
    ) {
        val builtIns = prepared.batching?.builtIns ?: templateLoader.loadBuiltIns()
        val useFinishedOnly = prepared.batching?.useFinishedOnly == true
        var worstReceipt = DistillInputReceipt(status = DistillReceiptStatus.NOT_APPLICABLE)
        var mergedNotices = DistillAgyNotices()
        var lastCanRetryNonStream = false

        fun combineReceipt(current: DistillInputReceipt, next: DistillInputReceipt): DistillInputReceipt {
            val rank: (DistillReceiptStatus) -> Int = { s ->
                when (s) {
                    DistillReceiptStatus.NOT_APPLICABLE -> 0
                    DistillReceiptStatus.VERIFIED_FULL -> 1
                    DistillReceiptStatus.UNVERIFIED -> 2
                    DistillReceiptStatus.PARTIAL -> 3
                    DistillReceiptStatus.ZERO -> 4
                }
            }
            val chosen = if (rank(next.status) > rank(current.status)) next else current
            return chosen.copy(attempted = current.attempted || next.attempted)
        }

        fun combineNotices(a: DistillAgyNotices, b: DistillAgyNotices): DistillAgyNotices = DistillAgyNotices(
            compacted = a.compacted || b.compacted,
            currentSummary = a.currentSummary || b.currentSummary,
            historySummary = a.historySummary || b.historySummary,
            budgetError = a.budgetError || b.budgetError,
            noAnswerRequest = a.noAnswerRequest || b.noAnswerRequest,
        )

        suspend fun failOrPause(
            status: DistillJobStatus,
            errorCode: String?,
            errorHttpStatus: Int?,
            canRetryNonStream: Boolean,
        ) {
            onUpdateNotices(mergedNotices, canRetryNonStream)
            persistTerminalState(
                run = run,
                status = when {
                    run.stopRequested.get() -> DistillJobStatus.STOPPED
                    else -> status
                },
                visibleText = "",
                finishReasonRaw = null,
                stopReason = null,
                outputConfirmed = false,
                usage = DistillJobUsage(),
                receipt = worstReceipt,
                notices = mergedNotices,
                errorCode = if (run.stopRequested.get()) null else errorCode,
                errorHttpStatus = errorHttpStatus,
                canRetryNonStream = canRetryNonStream,
                canAutoApplyFirstExtract = false,
                prepared = prepared,
                pauseRequested = run.pauseRequested.get(),
                stopRequested = run.stopRequested.get(),
            )
        }

        val failures = mutableListOf<DistillBatchResult.Failed>()
        val incomplete = AtomicBoolean()
        val progressMutex = Mutex()
        suspend fun publishProgress() = progressMutex.withLock { onBatchProgress() }

        fun collectResult(result: DistillSynthesisBatchOutcome) = synchronized(failures) {
            result.outcome?.let { out ->
                worstReceipt = combineReceipt(worstReceipt, out.receipt)
                mergedNotices = combineNotices(mergedNotices, out.notices)
            }
            lastCanRetryNonStream = lastCanRetryNonStream || result.canRetryNonStream
        }

        fun recordFailure(
            status: DistillJobStatus,
            errorCode: String?,
            errorHttpStatus: Int?,
            canRetryNonStream: Boolean,
        ) {
            synchronized(failures) {
                failures.add(DistillBatchResult.Failed(status, errorCode, errorHttpStatus, canRetryNonStream))
            }
        }

        val professional = prepared.boundTemplate.tier == DistillTier.PROFESSIONAL
        suspend fun executeGroup(group: PreparedGroupExecution) {
            if (readRestoreGenerationOrNull() != run.restoreGeneration) return
            val allBatches = dao.listBatches(run.jobId)
            val synthRow = allBatches.firstOrNull {
                it.level == DistillBatchExecutor.SYNTHESIS_LEVEL &&
                    DistillBatchPromptKey.parse(it.promptKey).groupId == group.groupId
            } ?: return

            if (synthRow.batchStatus == DistillBatchStatus.DONE) return
            if (synthRow.batchStatus == DistillBatchStatus.UNCONFIRMED) {
                if (useFinishedOnly) {
                    incomplete.set(true)
                    return
                }
                recordFailure(
                    status = DistillJobStatus.NEEDS_VERIFICATION,
                    errorCode = synthRow.errorCode ?: DistillErrorCodes.UNCONFIRMED_RESULT,
                    errorHttpStatus = synthRow.errorHttpStatus,
                    canRetryNonStream = prepared.target.transport == DistillTransportMode.API_STREAM,
                )
                return
            }
            if (run.stopRequested.get()) {
                recordFailure(DistillJobStatus.STOPPED, null, null, false)
                return
            }
            if (run.pauseRequested.get()) {
                recordFailure(DistillJobStatus.PAUSED, null, null, false)
                return
            }

            val groupTarget = if (professional) prepared.target.independentRequest() else prepared.target
            var hasLevel0 = allBatches.any {
                it.level == 0 && DistillBatchPromptKey.parse(it.promptKey).groupId == group.groupId
            }

            // Try direct per-group synthesis if this group fit into one request.
            if (!hasLevel0) {
                if (useFinishedOnly) {
                    incomplete.set(true)
                    return
                }
                val formattedSource = readGroupSourceText(group)
                if (formattedSource == null) {
                    recordFailure(DistillJobStatus.FAILED, DistillErrorCodes.SOURCE_UNAVAILABLE, null, false)
                    return
                }
                val directAssembled = DistillPrompt.assemble(
                    request = group.localRequest.copy(
                        sourceText = formattedSource,
                        sourceIsNotes = false,
                        isSampledScope = group.isSampled,
                    ),
                    builtIns = builtIns,
                )
                val synthResult = batchExecutor.runSynthesisBatch(
                    row = synthRow,
                    assembled = directAssembled,
                    target = groupTarget,
                    isCurrent = { readRestoreGenerationOrNull() == run.restoreGeneration },
                    onProgress = ::publishProgress,
                )
                collectResult(synthResult)
                if (synthResult.batch.batchStatus == DistillBatchStatus.DONE) {
                    return
                }
                val tooLarge = synthResult.batch.errorCode in DistillBatchExecutor.TOO_LARGE ||
                    synthResult.outcome?.receipt?.status == DistillReceiptStatus.PARTIAL
                val canDivide = tooLarge &&
                    prepared.batchOptions.mode != DistillBatchMode.SINGLE &&
                    !run.stopRequested.get() &&
                    readRestoreGenerationOrNull() == run.restoreGeneration &&
                    database.withTransaction { divideGroupRefusedRequest(run.jobId, group) }
                if (!canDivide) {
                    val failStatus = if (synthResult.batch.batchStatus == DistillBatchStatus.UNCONFIRMED) {
                        DistillJobStatus.NEEDS_VERIFICATION
                    } else {
                        DistillJobStatus.FAILED
                    }
                    recordFailure(
                        status = failStatus,
                        errorCode = synthResult.batch.errorCode ?: DistillErrorCodes.OUTPUT_INCOMPLETE,
                        errorHttpStatus = synthResult.batch.errorHttpStatus,
                        canRetryNonStream = synthResult.canRetryNonStream,
                    )
                    return
                }
                // Reset synthesis row back to PENDING before running the newly divided level-0 batches.
                dao.updateBatch(
                    synthResult.batch.copy(
                        status = DistillBatchStatus.PENDING.name,
                        errorCode = null,
                        errorHttpStatus = null,
                        updatedAt = clock(),
                    ),
                )
                publishProgress()
                hasLevel0 = true
            }

            if (hasLevel0) {
                val batchResult = batchExecutor.runGroup(
                    jobId = run.jobId,
                    groupId = group.groupId,
                    target = groupTarget,
                    slots = group.localAssembled.slots,
                    generalPrompt = group.generalPrompt,
                    supplement = group.localRequest.customInstruction,
                    sourcesByMaterialId = group.sourceMetaByMaterialId,
                    isMultiBook = group.isMultiBook,
                    noteTokens = group.noteTokens,
                    useFinishedOnly = useFinishedOnly,
                    mayContinue = { !run.pauseRequested.get() && !run.stopRequested.get() },
                    isCurrent = { readRestoreGenerationOrNull() == run.restoreGeneration },
                    onProgress = ::publishProgress,
                )
                when (batchResult) {
                    is DistillBatchResult.Paused -> {
                        recordFailure(DistillJobStatus.PAUSED, null, null, false)
                        return
                    }
                    is DistillBatchResult.Failed -> {
                        if (useFinishedOnly && batchResult.errorCode == DistillErrorCodes.EMPTY_OUTPUT) {
                            // No finished observations in this group; keep other finished groups for partial output.
                            incomplete.set(true)
                            return
                        }
                        recordFailure(
                            status = batchResult.status,
                            errorCode = batchResult.errorCode,
                            errorHttpStatus = batchResult.errorHttpStatus,
                            canRetryNonStream = batchResult.canRetryNonStream,
                        )
                        return
                    }
                    is DistillBatchResult.Ready -> {
                        if (!batchResult.complete) incomplete.set(true)
                        if (run.stopRequested.get()) {
                            recordFailure(DistillJobStatus.STOPPED, null, null, false)
                            return
                        }
                        if (run.pauseRequested.get()) {
                            recordFailure(DistillJobStatus.PAUSED, null, null, false)
                            return
                        }
                        val latestSynthRow = dao.listBatches(run.jobId).firstOrNull {
                            it.level == DistillBatchExecutor.SYNTHESIS_LEVEL &&
                                DistillBatchPromptKey.parse(it.promptKey).groupId == group.groupId
                        } ?: synthRow
                        val synthAssembled = DistillPrompt.assemble(
                            request = group.localRequest.copy(
                                sourceText = batchResult.notes,
                                sourceIsNotes = true,
                                isSampledScope = group.isSampled,
                            ),
                            builtIns = builtIns,
                        )
                        val synthResult = batchExecutor.runSynthesisBatch(
                            row = latestSynthRow,
                            assembled = synthAssembled,
                            target = groupTarget,
                            isCurrent = { readRestoreGenerationOrNull() == run.restoreGeneration },
                            onProgress = ::publishProgress,
                        )
                        collectResult(synthResult)
                        if (synthResult.batch.batchStatus != DistillBatchStatus.DONE) {
                            val failStatus = if (synthResult.batch.batchStatus == DistillBatchStatus.UNCONFIRMED) {
                                DistillJobStatus.NEEDS_VERIFICATION
                            } else {
                                DistillJobStatus.FAILED
                            }
                            recordFailure(
                                status = failStatus,
                                errorCode = synthResult.batch.errorCode ?: DistillErrorCodes.OUTPUT_INCOMPLETE,
                                errorHttpStatus = synthResult.batch.errorHttpStatus,
                                canRetryNonStream = synthResult.canRetryNonStream,
                            )
                            return
                        }
                    }
                }
            }
        }
        if (professional) {
            val permits = Semaphore(4)
            coroutineScope {
                for (group in prepared.groups) {
                    launch {
                        permits.withPermit {
                            if (synchronized(failures) { failures.isEmpty() }) executeGroup(group)
                        }
                    }
                }
            }
        } else {
            for (group in prepared.groups) {
                executeGroup(group)
                if (failures.isNotEmpty()) break
            }
        }
        if (readRestoreGenerationOrNull() != run.restoreGeneration) return
        val failure = failures.firstOrNull { it.status == DistillJobStatus.NEEDS_VERIFICATION } ?: failures.firstOrNull()
        if (failure != null) {
            failOrPause(failure.status, failure.errorCode, failure.errorHttpStatus, failure.canRetryNonStream)
            return
        }
        var allComplete = !incomplete.get()

        // Assemble final outputs across all DONE purpose groups strictly by immutable blockId.
        val finalBatches = dao.listBatches(run.jobId)
        val globalSlotById = prepared.assembled.slots.associateBy { it.blockId }
        val matchedById = LinkedHashMap<String, DistillParsedBlock>()
        val allUnassigned = ArrayList<DistillUnassignedSegment>()
        val allDuplicates = LinkedHashMap<String, List<DistillParsedOccurrence>>()
        val rawParts = ArrayList<String>(prepared.groups.size)
        var outOfOrder = false

        for (group in prepared.groups) {
            val synthRow = finalBatches.firstOrNull {
                it.level == DistillBatchExecutor.SYNTHESIS_LEVEL &&
                    DistillBatchPromptKey.parse(it.promptKey).groupId == group.groupId &&
                    it.batchStatus == DistillBatchStatus.DONE
            }
            if (synthRow == null) {
                allComplete = false
                continue
            }
            val groupText = DistillChunkCodec.readBlob(dao, synthRow.outputBlobId)
            if (groupText.isBlank()) {
                allComplete = false
                continue
            }
            rawParts.add(groupText.trim())
            val groupParsed = DistillPrompt.parseResult(groupText, group.localAssembled.slots)
            if (groupParsed.outOfOrder) outOfOrder = true
            for (block in groupParsed.matched) {
                val globalSlot = globalSlotById[block.blockId] ?: continue
                matchedById[block.blockId] = block.copy(
                    shortCode = globalSlot.shortCode,
                    title = globalSlot.title,
                    blockKey = globalSlot.blockKey,
                )
            }
            for (segment in groupParsed.unassigned) {
                allUnassigned.add(segment.copy(id = "${group.groupId}-${segment.id}"))
            }
            for ((blockId, occurrences) in groupParsed.duplicateGroups) {
                allDuplicates[blockId] = occurrences
            }
        }

        var combinedRawText = rawParts.joinToString("\n\n")
        if (combinedRawText.isBlank()) {
            failOrPause(DistillJobStatus.FAILED, DistillErrorCodes.EMPTY_OUTPUT, null, lastCanRetryNonStream)
            return
        }

        val orderedMatched = prepared.assembled.slots.mapNotNull { matchedById[it.blockId] }
        val missingBlockIds = prepared.assembled.slots.map { it.blockId }.filter { it !in matchedById }
        var assembledParse = DistillParseResult(
            rawText = combinedRawText,
            matched = orderedMatched,
            unassigned = allUnassigned,
            duplicateGroups = allDuplicates,
            missingBlockIds = missingBlockIds,
            outOfOrder = outOfOrder,
        )

        if (professional && prepared.batchOptions.consolidate && !useFinishedOnly && allComplete &&
            assembledParse.isCompleteAndClean && !worstReceipt.isVerifiedIncomplete &&
            !run.stopRequested.get() && !run.pauseRequested.get()
        ) {
            val draft = orderedMatched.joinToString("\n\n") { "## ${it.shortCode}. ${it.title}\n\n${it.content}" }
            val result = batchExecutor.consolidate(
                run.jobId, draft, orderedMatched.size, prepared.target,
                isCurrent = { readRestoreGenerationOrNull() == run.restoreGeneration },
                onProgress = onBatchProgress,
            )
            if (readRestoreGenerationOrNull() != run.restoreGeneration) return
            collectResult(result)
            if (result.batch.batchStatus != DistillBatchStatus.DONE) {
                val status = if (result.batch.batchStatus == DistillBatchStatus.UNCONFIRMED) {
                    DistillJobStatus.NEEDS_VERIFICATION
                } else {
                    DistillJobStatus.FAILED
                }
                failOrPause(status, result.batch.errorCode, result.batch.errorHttpStatus, result.canRetryNonStream)
                return
            }
            val edited = DistillPrompt.parseResult(result.text, prepared.assembled.slots)
            if (edited.isCompleteAndClean && !edited.outOfOrder && edited.matched.all { it.content.isNotBlank() }) {
                assembledParse = edited
                combinedRawText = result.text
            } else {
                allComplete = false
            }
        }

        val stopRequested = run.stopRequested.get()
        val pauseRequested = run.pauseRequested.get()
        val finalStatus = when {
            stopRequested -> DistillJobStatus.STOPPED
            pauseRequested -> DistillJobStatus.PAUSED
            !allComplete || worstReceipt.isVerifiedIncomplete -> DistillJobStatus.PARTIAL
            else -> DistillJobStatus.COMPLETED
        }
        val allowAutoApply = finalStatus == DistillJobStatus.COMPLETED &&
            allComplete &&
            !worstReceipt.isVerifiedIncomplete &&
            !mergedNotices.budgetError &&
            (!professional || assembledParse.isCompleteAndClean) &&
            prepared.isFirstExtract

        onUpdateNotices(mergedNotices, lastCanRetryNonStream)
        persistTerminalState(
            run = run,
            status = finalStatus,
            visibleText = combinedRawText,
            finishReasonRaw = "stop",
            stopReason = null,
            outputConfirmed = !stopRequested,
            // Usage of every synthesis batch is already persisted in distill_batch; avoid double counting.
            usage = DistillJobUsage(),
            receipt = worstReceipt,
            notices = mergedNotices,
            errorCode = null,
            errorHttpStatus = null,
            canRetryNonStream = lastCanRetryNonStream,
            canAutoApplyFirstExtract = allowAutoApply,
            prepared = prepared,
            pauseRequested = pauseRequested,
            stopRequested = stopRequested,
            precomputedParseResult = assembledParse,
        )
    }

    private suspend fun transitionToRunning(run: ActiveRun): DistillJob? {
        if (readRestoreGenerationOrNull() != run.restoreGeneration) return null
        val now = clock()
        val seq = run.seq.incrementAndGet()
        val updated = database.withTransaction {
            val entity = dao.getJob(run.jobId) ?: return@withTransaction null
            if (!isMatchingInFlight(entity, run)) return@withTransaction null
            val previewRow = dao.getJobPreview(run.jobId)
            val resolvedPreview = DistillJobPreviewMerge.resolve(entity, previewRow)
            val nextSeq = maxOf(maxOf(entity.seq, resolvedPreview.seq) + 1L, seq)
            advanceSeqAtLeast(run.seq, nextSeq)
            val status = if (run.pauseRequested.get()) DistillJobStatus.PAUSING else DistillJobStatus.RUNNING
            val next = entity.copy(
                status = status.name,
                pauseRequested = entity.pauseRequested || run.pauseRequested.get(),
                usageJson = resolvedPreview.usageJson,
                updatedAt = now,
                seq = nextSeq,
            )
            dao.updateJob(next)
            hydrateJobInTx(next)
        } ?: return null

        val snap = buildSnapshot(updated, inCurrentProcess = true)
        publishSnapshot(snap)
        return updated
    }

    private suspend fun persistStreamingPreview(
        run: ActiveRun,
        snapshot: PreviewPersistSnapshot,
        committed: PreviewCommittedState?,
    ): PreviewWriteResult {
        if (readRestoreGenerationOrNull() != run.restoreGeneration) return PreviewWriteResult.Discarded
        if (run.resetEpoch.get() != snapshot.resetEpoch) return PreviewWriteResult.Discarded
        return database.withTransaction {
            persistJobPreviewInTx(
                dao = dao,
                jobId = run.jobId,
                attempt = run.attempt,
                restoreGeneration = run.restoreGeneration,
                processToken = processToken,
                currentResetEpoch = { run.resetEpoch.get() },
                snapshot = snapshot,
                committed = committed,
            )
        }
    }

    private suspend fun clearPersistedStreamingPreview(
        run: ActiveRun,
        usage: DistillJobUsage,
        seq: Long,
        now: Long,
    ) {
        if (readRestoreGenerationOrNull() != run.restoreGeneration) return
        runCatching {
            database.withTransaction {
                val entity = dao.getJob(run.jobId) ?: return@withTransaction
                if (!isMatchingInFlight(entity, run)) return@withTransaction
                val existingPreview = dao.getJobPreview(run.jobId)
                val resolvedPreview = DistillJobPreviewMerge.resolve(entity, existingPreview)
                val nextSeq = maxOf(maxOf(entity.seq, resolvedPreview.seq) + 1L, seq)
                advanceSeqAtLeast(run.seq, nextSeq)
                val oldLegacyPreview = entity.streamingPreviewBlobId
                val oldPreviewTableBlob = existingPreview?.previewBlobId?.takeIf { it.isNotBlank() }
                val next = entity.copy(
                    streamingPreviewBlobId = null,
                    finishReasonRaw = null,
                    stopReason = null,
                    outputConfirmed = false,
                    usageJson = JsonInstant.encodeToString(usage),
                    updatedAt = now,
                    seq = nextSeq,
                )
                dao.updateJob(next)
                if (existingPreview != null) {
                    dao.deleteJobPreview(run.jobId)
                }
                val blobsToGc = LinkedHashSet<String>()
                oldLegacyPreview?.takeIf { it.isNotBlank() }?.let(blobsToGc::add)
                oldPreviewTableBlob?.let(blobsToGc::add)
                for (blobId in blobsToGc) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, blobId)
                }
            }
        }
    }

    private suspend fun persistTerminalState(
        run: ActiveRun,
        status: DistillJobStatus,
        visibleText: String,
        finishReasonRaw: String?,
        stopReason: String?,
        outputConfirmed: Boolean,
        usage: DistillJobUsage,
        receipt: DistillInputReceipt,
        notices: DistillAgyNotices,
        errorCode: String?,
        errorHttpStatus: Int?,
        canRetryNonStream: Boolean,
        canAutoApplyFirstExtract: Boolean,
        prepared: PreparedExecution,
        pauseRequested: Boolean,
        stopRequested: Boolean,
        precomputedParseResult: DistillParseResult? = null,
    ): DistillJobSnapshot? {
        // Stop any pending/in-flight preview writer BEFORE taking runsMutex so no late preview
        // transaction can interleave with terminal state persistence.
        withContext(NonCancellable) {
            runCatching { run.previewWriter.closeAndDrain() }
        }
        if (readRestoreGenerationOrNull() != run.restoreGeneration) return null
        val now = clock()
        val seq = run.seq.incrementAndGet()

        val parseResult = precomputedParseResult ?: if (visibleText.isNotBlank()) {
            DistillPrompt.parseResult(visibleText, prepared.assembled.slots)
        } else {
            null
        }

        // Commit terminal DB state and detach the in-memory run under runsMutex so no caller
        // observing the terminal status can be rejected by a stale activeRuns entry.
        val persistedJob = runsMutex.withLock {
            if (readRestoreGenerationOrNull() != run.restoreGeneration) {
                detachActiveRunLocked(run)
                return@withLock null
            }
            val committed = database.withTransaction {
                val entity = dao.getJob(run.jobId) ?: return@withTransaction null
                if (entity.attempt != run.attempt ||
                    entity.processToken != processToken ||
                    entity.restoreGeneration != run.restoreGeneration
                ) {
                    return@withTransaction null
                }
                val currentDbStatus = DistillEntityCodec.parseJobStatus(entity.status)
                if (currentDbStatus.isTerminal) {
                    return@withTransaction hydrateJobInTx(entity)
                }

                val previewRow = dao.getJobPreview(run.jobId)
                val resolvedPreview = DistillJobPreviewMerge.resolve(entity, previewRow)
                val fallbackPreviewText = if (visibleText.isBlank() &&
                    entity.outputBlobId.isNullOrBlank() &&
                    resolvedPreview.previewBlobId != null
                ) {
                    DistillChunkCodec.readBlob(dao, resolvedPreview.previewBlobId).takeIf { it.isNotBlank() }
                } else {
                    null
                }
                val effectiveVisibleText = visibleText.ifBlank { fallbackPreviewText.orEmpty() }
                val effectiveParseResult = parseResult ?: if (effectiveVisibleText.isNotBlank()) {
                    DistillPrompt.parseResult(effectiveVisibleText, prepared.assembled.slots)
                } else {
                    null
                }

                val totalUsage = dao.listBatches(run.jobId).filter { it.usageJson != "{}" }
                    .fold(usage) { sum, batch -> sum + DistillEntityCodec.decodeJobUsage(batch.usageJson) }
                val styleRow = dao.getStyle(entity.styleId)
                val styleAlive = styleRow != null && styleRow.deletedAt == null

                var appliedToStyle = false
                var candidateId: String? = entity.candidateId
                val outputBlobId = if (effectiveVisibleText.isNotBlank()) {
                    if (visibleText.isBlank() && !resolvedPreview.previewBlobId.isNullOrBlank()) {
                        resolvedPreview.previewBlobId
                    } else {
                        DistillChunkCodec.writeBlob(dao, effectiveVisibleText)
                    }
                } else {
                    entity.outputBlobId
                }

                if (styleAlive && effectiveParseResult != null) {
                    val liveBlocks = loadStyleBlocksInTx(entity.styleId)
                    val styleStillEmpty = liveBlocks.none { it.content.isNotBlank() }
                    val matchesRevision = styleRow.revision == prepared.targetStyleRevision
                    val matchesActiveJob = styleRow.activeJobId == entity.id &&
                        styleRow.activeJobAttempt == entity.attempt
                    val matchedById = effectiveParseResult.matchedByBlockId()
                    val hasApplicableLiveMatch = prepared.boundTemplate.blocks.any { block ->
                        matchedById[block.id]?.content?.isNotBlank() == true
                    }

                    if (canAutoApplyFirstExtract &&
                        prepared.isFirstExtract &&
                        matchesActiveJob &&
                        matchesRevision &&
                        styleStillEmpty &&
                        hasApplicableLiveMatch
                    ) {
                        applyInitialExtractInTx(
                            styleRow = styleRow,
                            liveBlocks = liveBlocks,
                            partial = prepared.assembled.isPartialExtraction || prepared.uncoveredBlockIds.isNotEmpty(),
                            parseResult = effectiveParseResult,
                            boundTemplate = prepared.boundTemplate,
                            effectiveOutputFormat = prepared.effectiveOutputFormat,
                            jobId = entity.id,
                            sourceId = entity.sourceId,
                            sourceVersion = entity.sourceVersion,
                            now = now,
                        )
                        appliedToStyle = true

                        // Preserve any missing/duplicate/unknown/extra segments in a candidate so
                        // no part of the model output is lost and extra notes never enter blocks.
                        if (effectiveParseResult.hasIssues) {
                            val rawPayload = effectiveParseResult.toCandidatePayload(
                                baseContentsByBlockId = prepared.targetBlockBaseContents,
                                templateSnapshot = prepared.boundTemplate,
                            )
                            val markedPayload = rawPayload.copy(
                                items = rawPayload.items.map { item ->
                                    if (item.matchKind == DistillCandidateMatchKind.MATCHED ||
                                        item.matchKind == DistillCandidateMatchKind.BARE_TEXT
                                    ) {
                                        item.copy(adopted = true)
                                    } else {
                                        item
                                    }
                                },
                            )
                            candidateId = persistCandidateInTx(
                                styleId = entity.styleId,
                                jobId = entity.id,
                                attempt = entity.attempt,
                                baseStyleRevision = prepared.targetStyleRevision,
                                isCompleteOutput = true,
                                status = DistillCandidateStatus.PARTIALLY_ADOPTED,
                                rawText = effectiveVisibleText,
                                payload = markedPayload,
                                now = now,
                            )
                        }
                    } else {
                        val completeCandidate = status == DistillJobStatus.COMPLETED ||
                            (status == DistillJobStatus.PAUSED && outputConfirmed && stopReason == null && !receipt.isVerifiedIncomplete)
                        val candidateStatus = if (completeCandidate) {
                            DistillCandidateStatus.PENDING
                        } else {
                            DistillCandidateStatus.INCOMPLETE
                        }
                        candidateId = persistCandidateInTx(
                            styleId = entity.styleId,
                            jobId = entity.id,
                            attempt = entity.attempt,
                            baseStyleRevision = prepared.targetStyleRevision,
                            isCompleteOutput = completeCandidate,
                            status = candidateStatus,
                            rawText = effectiveVisibleText,
                            payload = effectiveParseResult.toCandidatePayload(
                                baseContentsByBlockId = prepared.targetBlockBaseContents,
                                templateSnapshot = prepared.boundTemplate,
                            ),
                            now = now,
                        )
                    }
                }

                val oldLegacyPreviewBlob = entity.streamingPreviewBlobId
                val oldPreviewTableBlob = previewRow?.previewBlobId?.takeIf { it.isNotBlank() }
                val nextSeq = maxOf(maxOf(entity.seq, resolvedPreview.seq) + 1L, seq)
                advanceSeqAtLeast(run.seq, nextSeq)
                val nextEntity = entity.copy(
                    status = status.name,
                    processToken = "",
                    pauseRequested = pauseRequested,
                    stopRequested = stopRequested,
                    streamingPreviewBlobId = null,
                    outputBlobId = outputBlobId,
                    candidateId = candidateId,
                    inputReceiptStatus = receipt.status.name,
                    inputTotalBytes = receipt.totalBytes,
                    inputRetainedBytes = receipt.retainedBytes,
                    finishReasonRaw = finishReasonRaw,
                    stopReason = stopReason,
                    outputConfirmed = outputConfirmed,
                    usageJson = JsonInstant.encodeToString(totalUsage),
                    errorCode = errorCode,
                    errorHttpStatus = errorHttpStatus,
                    appliedToStyle = appliedToStyle,
                    updatedAt = now,
                    finishedAt = now,
                    seq = nextSeq,
                )
                dao.updateJob(nextEntity)
                if (previewRow != null) {
                    dao.deleteJobPreview(run.jobId)
                }
                if (!status.needsAttention) {
                    clearStyleActiveJobIfMatchingInTx(entity.styleId, entity.id, entity.attempt)
                }
                val blobsToGc = LinkedHashSet<String>()
                oldLegacyPreviewBlob?.takeIf { it.isNotBlank() && it != outputBlobId }?.let(blobsToGc::add)
                oldPreviewTableBlob?.takeIf { it != outputBlobId }?.let(blobsToGc::add)
                for (blobId in blobsToGc) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, blobId)
                }
                hydrateJobInTx(nextEntity)
            }
            detachActiveRunLocked(run)
            committed
        }
        releaseForeground(run)
        if (persistedJob == null) return null

        val existingMeta = runtimeMetaByJob[run.jobId]
        recordRuntimeMeta(
            jobId = run.jobId,
            meta = JobRuntimeMeta(
                attempt = run.attempt,
                notices = notices,
                transport = existingMeta?.transport,
                deliveryAttempted = receipt.attempted,
                canRetryNonStream = canRetryNonStream,
                updatedAt = now,
            ),
        )
        val snapshot = DistillJobSnapshot(
            job = persistedJob,
            notices = notices,
            transport = existingMeta?.transport,
            deliveryAttempted = receipt.attempted,
            canRetryNonStream = canRetryNonStream,
            inCurrentProcess = false,
        )
        publishSnapshot(snapshot)
        return snapshot
    }

    private suspend fun applyInitialExtractInTx(
        styleRow: DistillStyleEntity,
        liveBlocks: List<DistillBlock>,
        partial: Boolean,
        parseResult: DistillParseResult,
        boundTemplate: DistillTemplate,
        effectiveOutputFormat: DistillOutputFormat,
        jobId: String,
        sourceId: String?,
        sourceVersion: Long,
        now: Long,
    ) {
        val matchedById = parseResult.matchedByBlockId()
        val updatedBlocks = ArrayList<DistillBlock>(liveBlocks.size)
        val updatedEntities = ArrayList<DistillBlockEntity>(liveBlocks.size)
        val oldBlobsToClean = ArrayList<String>()

        val liveById = liveBlocks.associateBy { it.id }
        val slots = boundTemplate.blocks.associateBy { it.id }
        val order = if (partial) liveById.keys + matchedById.keys else slots.keys
        val assignedIds = mutableMapOf<String, String>()
        if (!partial) {
            for (obsolete in liveById.keys - slots.keys) {
                dao.getBlock(obsolete)?.contentBlobId?.let(oldBlobsToClean::add)
                dao.deleteBlock(obsolete)
            }
        }
        for ((idx, slotId) in order.withIndex()) {
            val slot = slots[slotId]
            val existing = liveById[slotId]
            val block = when {
                existing != null && slot != null && !partial -> existing.copy(
                    title = slot.title, enabled = slot.enabled, formatOverride = slot.formatOverride,
                )
                existing != null -> existing
                slot != null -> DistillBlock(
                    key = slot.key, title = slot.title, enabled = slot.enabled,
                    formatOverride = slot.formatOverride, origin = DistillBlockOrigin(templateBlockId = slotId),
                )
                else -> continue
            }
            assignedIds[slotId] = block.id
            val matched = matchedById[slotId]
            val existingEntity = dao.getBlock(block.id)
            if (matched != null || !partial) {
                val oldBlob = existingEntity?.contentBlobId
                val newBlob = DistillChunkCodec.writeBlob(dao, matched?.content ?: block.content)
                val nextBlock = block.copy(
                    content = matched?.content ?: block.content,
                    orderIndex = idx,
                    revision = block.revision + 1L,
                    updatedAt = now,
                )
                updatedBlocks.add(nextBlock)
                updatedEntities.add(
                    DistillBlockEntity(
                        id = nextBlock.id,
                        styleId = styleRow.id,
                        blockKey = nextBlock.key,
                        title = nextBlock.title,
                        enabled = nextBlock.enabled,
                        orderIndex = idx,
                        contentBlobId = newBlob,
                        contentLength = nextBlock.content.length,
                        contentPreview = DistillEntityCodec.makeBlockPreview(nextBlock.content),
                        formatOverrideJson = nextBlock.formatOverride?.let { JsonInstant.encodeToString(it) },
                        originJson = nextBlock.origin?.let { JsonInstant.encodeToString(it) },
                        revision = nextBlock.revision,
                        updatedAt = now,
                    ),
                )
                if (!oldBlob.isNullOrBlank() && oldBlob != newBlob) {
                    oldBlobsToClean.add(oldBlob)
                }
            } else {
                updatedBlocks.add(block)
            }
        }

        // Swap block blob references FIRST, then delete now-unreferenced old chunks.
        if (updatedEntities.isNotEmpty()) {
            dao.upsertBlocks(updatedEntities)
        }
        for (oldBlob in oldBlobsToClean) {
            DistillChunkCodec.deleteBlobIfUnreferenced(dao, oldBlob)
        }

        val summaries = updatedBlocks.mapIndexed { idx, block ->
            DistillEntityCodec.toBlockSummary(block.copy(orderIndex = idx))
        }
        val effectiveSummary = DistillEntityCodec.computeEffectiveSummary(styleRow.summary, summaries)
        val renderedPreview = DistillFormatRenderer.renderAssistantPreview(
            blocks = updatedBlocks.map { it.toFormatInput() },
            outputFormat = effectiveOutputFormat,
            isSample = false,
            includeDisabled = true,
            includeEmpty = false,
        )
        val renderedMap = renderedPreview.entries.associate { it.blockId to it.renderedContent }
        val appliedTemplate = DistillEntityCodec.rebindTemplateBlockIds(boundTemplate, assignedIds)
        val snapshot = DistillVersionSnapshot(
            name = styleRow.name,
            summary = styleRow.summary,
            sourceMeta = DistillEntityCodec.decodeSourceMeta(styleRow.sourceMetaJson),
            tags = DistillEntityCodec.decodeStringList(styleRow.tagsJson),
            coverId = styleRow.coverId,
            blocks = updatedBlocks,
            renderedBlockTexts = renderedMap,
            templateId = boundTemplate.id,
            templateSnapshot = appliedTemplate,
            outputFormat = effectiveOutputFormat,
            sourceId = sourceId,
            sourceVersion = sourceVersion,
        )
        val versionNumber = (dao.maxVersionNumber(styleRow.id) ?: 0) + 1
        val versionPayloadBlobId = DistillChunkCodec.writeBlob(
            dao,
            DistillEntityCodec.encodeVersionSnapshotJson(snapshot),
        )
        dao.insertVersion(
            DistillVersionEntity(
                id = Uuid.random().toString(),
                styleId = styleRow.id,
                versionNumber = versionNumber,
                name = "",
                kind = DistillVersionKind.INITIAL_EXTRACT.name,
                isFinalized = false,
                finalizedBlockIdsJson = null,
                coverId = styleRow.coverId,
                sourceJobId = jobId,
                payloadBlobId = versionPayloadBlobId,
                createdAt = now,
            ),
        )

        val hasStyleContent = updatedBlocks.any { it.content.isNotBlank() }
        val refreshedStyle = dao.getStyle(styleRow.id) ?: styleRow
        val templateBlob = DistillChunkCodec.writeBlob(dao, DistillEntityCodec.encodeTemplateJson(appliedTemplate))
        val selected = DistillEntityCodec.decodeNullableStringList(refreshedStyle.selectedBlockIdsJson)
            ?.map { assignedIds[it] ?: it }
        dao.updateStyle(
            refreshedStyle.copy(
                templateId = appliedTemplate.id,
                templateSnapshotBlobId = templateBlob,
                selectedBlockIdsJson = selected?.let { JsonInstant.encodeToString(it) },
                revision = refreshedStyle.revision + 1L,
                effectiveSummary = effectiveSummary,
                blockSummariesJson = DistillEntityCodec.encodeBlockSummaries(summaries),
                hasStyleContent = hasStyleContent,
                hasUnfinalizedChanges = hasStyleContent,
                updatedAt = now,
            ),
        )
        refreshedStyle.templateSnapshotBlobId?.let { DistillChunkCodec.deleteBlobIfUnreferenced(dao, it) }
    }

    // ---------- Validation, Fingerprinting & Selection Helpers ----------

    private fun validateAndSliceSelection(
        fullSourceText: String,
        expectedSourceId: String,
        expectedSourceVersion: Long,
        rawSelection: DistillTextSelection?,
    ): SelectionCheck {
        if (rawSelection == null || rawSelection.isEmpty) {
            return SelectionCheck.Invalid(DistillErrorCodes.EMPTY_SELECTION)
        }
        if (rawSelection.sourceId.isBlank() ||
            rawSelection.sourceId != expectedSourceId ||
            rawSelection.sourceVersion != expectedSourceVersion
        ) {
            return SelectionCheck.Invalid(DistillErrorCodes.SOURCE_MISMATCH)
        }
        return validateAndSliceBounds(fullSourceText, rawSelection.normalized())
    }

    private fun validateAndSliceSelectionLegacy(
        fullSourceText: String,
        expectedSourceVersion: Long,
        rawSelection: DistillTextSelection?,
    ): SelectionCheck {
        if (rawSelection == null || rawSelection.isEmpty) {
            return SelectionCheck.Invalid(DistillErrorCodes.EMPTY_SELECTION)
        }
        if (expectedSourceVersion != 0L && rawSelection.sourceVersion != expectedSourceVersion) {
            return SelectionCheck.Invalid(DistillErrorCodes.SOURCE_MISMATCH)
        }
        return validateAndSliceBounds(fullSourceText, rawSelection.normalized())
    }

    private fun validateAndSliceBounds(
        fullSourceText: String,
        normalized: DistillTextSelection,
    ): SelectionCheck {
        if (normalized.startOffset < 0 ||
            normalized.endOffset > fullSourceText.length ||
            normalized.startOffset >= normalized.endOffset ||
            splitsSurrogatePair(fullSourceText, normalized.startOffset) ||
            splitsSurrogatePair(fullSourceText, normalized.endOffset)
        ) {
            return SelectionCheck.Invalid(DistillErrorCodes.SOURCE_MISMATCH)
        }
        val sliced = fullSourceText.substring(normalized.startOffset, normalized.endOffset)
        if (sliced.isBlank()) {
            return SelectionCheck.Invalid(DistillErrorCodes.EMPTY_SELECTION)
        }
        return SelectionCheck.Valid(normalized = normalized, slicedText = sliced)
    }

    private fun splitsSurrogatePair(text: String, offset: Int): Boolean =
        offset > 0 && offset < text.length &&
            text[offset - 1].isHighSurrogate() && text[offset].isLowSurrogate()

    private fun computeStartRequestFingerprint(params: DistillStartJobParams): String {
        val payload = StartRequestFingerprintPayload(
            styleId = params.styleId,
            baseRevision = params.baseRevision,
            sourceId = params.sourceId,
            sourceVersion = params.sourceVersion,
            sourceTextDigest = params.sourceText?.let { "${it.length}:${DistillEntityCodec.sha256Hex(it)}" },
            scopeMode = params.scopeMode,
            selectionOverride = params.selectionOverride?.normalized(),
            targetMode = params.targetMode,
            selectedBlockIds = params.selectedBlockIds,
            templateIdOverride = params.templateIdOverride,
            templateOverride = params.templateOverride,
            outputFormatOverride = params.outputFormatOverride,
            blockOverrides = params.blockOverrides.entries
                .sortedBy { it.key }
                .map { FingerprintBlockOverride(key = it.key, value = it.value) },
            supplementOverride = params.supplementOverride,
            modelOverride = params.modelOverride,
            retryOfJobId = params.retryOfJobId,
            batchOptions = params.batchOptions,
            materials = params.materials,
            materialMode = params.materialMode.trim().lowercase().ifEmpty { MATERIAL_MODE_COMBINED },
            selectionWorkId = params.selectionWorkId?.trim()?.takeIf { it.isNotEmpty() },
        )
        return DistillEntityCodec.sha256Hex(JsonInstant.encodeToString(payload))
    }

    private fun computeChildSeparateFingerprint(parentFingerprint: String, materialId: String): String =
        DistillEntityCodec.sha256Hex("separate|$parentFingerprint|$materialId")

    private fun separateItemOperationId(parentOperationId: String, materialId: String): String =
        "$OPERATION_ID_PREFIX_SEPARATE${DistillEntityCodec.sha256Hex("$parentOperationId\u0000$materialId")}"

    private fun separateChildJobOperationId(parentOperationId: String, materialId: String): String =
        "$OPERATION_ID_PREFIX_SEPARATE_JOB${DistillEntityCodec.sha256Hex("$parentOperationId\u0000$materialId")}"

    private fun clampRanges(ranges: List<DistillTextRange>, maxLength: Int): List<DistillTextRange> {
        if (ranges.isEmpty() || maxLength <= 0) return emptyList()
        return DistillMaterialService.normalizeRanges(
            ranges.mapNotNull { r ->
                val s = minOf(r.start, r.end).coerceIn(0, maxLength)
                val e = maxOf(r.start, r.end).coerceIn(s, maxLength)
                if (e > s) DistillTextRange(s, e) else null
            },
        )
    }

    private fun computeRetryRequestFingerprint(params: DistillRetryJobParams): String {
        val payload = RetryRequestFingerprintPayload(
            jobId = params.jobId,
            streamOverride = params.streamOverride,
            modelOverride = params.modelOverride,
            selectionOverride = params.selectionOverride?.normalized(),
            selectedBlockIds = params.selectedBlockIds,
            supplementOverride = params.supplementOverride,
            resendUnconfirmed = params.resendUnconfirmed,
            useFinishedBatches = params.useFinishedBatches,
        )
        return DistillEntityCodec.sha256Hex(JsonInstant.encodeToString(payload))
    }

    private suspend fun matchesLegacyStartReplayInTx(
        existing: DistillJobEntity,
        params: DistillStartJobParams,
    ): Boolean {
        if (existing.styleId != params.styleId) return false
        if (existing.attempt != 1) return false
        if (params.baseRevision != null && existing.targetStyleRevision != params.baseRevision) return false
        if (params.sourceId != null && existing.sourceId != params.sourceId) return false
        if (params.sourceVersion != null && existing.sourceVersion != params.sourceVersion) return false
        if (params.sourceText != null && (
                existing.sourceBlobId.isNullOrBlank() ||
                    DistillChunkCodec.readBlob(dao, existing.sourceBlobId) != params.sourceText
                )
        ) {
            return false
        }
        val existingSelection = DistillEntityCodec.decodeSelection(existing.selectionJson)?.normalized()
        if (params.scopeMode != null) {
            val existingIsSelection = existingSelection != null
            if ((params.scopeMode == DistillExtractScopeMode.SELECTION) != existingIsSelection) return false
        }
        if (params.selectionOverride != null && existingSelection != params.selectionOverride.normalized()) return false
        if (params.scopeMode == DistillExtractScopeMode.SELECTION && params.selectionOverride == null) {
            val styleSel = dao.getStyle(existing.styleId)?.let {
                DistillEntityCodec.decodeSelection(it.selectionJson)?.normalized()
            }
            if (styleSel != existingSelection) return false
        }
        if (params.selectedBlockIds != null) {
            val existingBlockIds = DistillEntityCodec.decodeExpectedBlocks(existing.expectedBlocksJson).map { it.blockId }
            if (existingBlockIds != params.selectedBlockIds) return false
        }
        if (params.templateIdOverride != null && existing.templateId != params.templateIdOverride) return false
        if (params.templateOverride != null ||
            params.outputFormatOverride != null ||
            params.blockOverrides.isNotEmpty() ||
            params.supplementOverride != null ||
            params.targetMode != null ||
            params.retryOfJobId != null
        ) {
            return false
        }
        if (params.modelOverride != null) {
            val existingModel = DistillEntityCodec.decodeModelSelection(existing.modelConfigJson) ?: return false
            val req = params.modelOverride
            if (!req.providerId.isNullOrBlank() && req.providerId != existingModel.providerId) return false
            if (!req.modelId.isNullOrBlank() && req.modelId != existingModel.modelId) return false
            if (req.thinkingEffort != null && req.thinkingEffort != existingModel.thinkingEffort) return false
            if (req.streamOverride != null && req.streamOverride != existingModel.streamOverride) return false
        }
        return true
    }

    private fun freezeTargetBlockBaseContents(
        blocks: List<DistillBlock>,
        slots: List<DistillPromptSlot>,
    ): Map<String, String> {
        val targetBlockIds = slots.mapTo(LinkedHashSet(slots.size)) { it.blockId }
        val frozen = LinkedHashMap<String, String>(targetBlockIds.size)
        for (block in blocks) {
            if (block.id in targetBlockIds) {
                frozen[block.id] = block.content
            }
        }
        return frozen
    }

    private fun mapSelectedBlockIds(
        requested: List<String>,
        boundTemplate: DistillTemplate,
    ): List<String> {
        val byId = boundTemplate.blocks.associateBy { it.id }
        val byUniqueKey = boundTemplate.blocks
            .filter { !it.key.isNullOrBlank() }
            .groupBy { it.key!! }
            .filterValues { it.size == 1 }
            .mapValues { it.value.first().id }
        val resolved = ArrayList<String>(requested.size)
        val seen = HashSet<String>(requested.size)
        for (raw in requested) {
            val id = when {
                raw in byId -> raw
                raw in byUniqueKey -> byUniqueKey.getValue(raw)
                else -> null
            }
            if (id != null && seen.add(id)) {
                resolved.add(id)
            }
        }
        return resolved
    }

    private fun mapSelectedBlockIdsStrict(
        requested: List<String>,
        boundTemplate: DistillTemplate,
    ): List<String>? {
        val byId = boundTemplate.blocks.associateBy { it.id }
        val byUniqueKey = boundTemplate.blocks
            .filter { !it.key.isNullOrBlank() }
            .groupBy { it.key!! }
            .filterValues { it.size == 1 }
            .mapValues { it.value.first().id }
        val resolved = ArrayList<String>(requested.size)
        val seen = HashSet<String>(requested.size)
        for (raw in requested) {
            val id = when {
                raw in byId -> raw
                raw in byUniqueKey -> byUniqueKey.getValue(raw)
                else -> return null
            }
            if (seen.add(id)) {
                resolved.add(id)
            }
        }
        return resolved
    }

    private fun mergeModelOverride(
        base: DistillModelSelection,
        override: DistillModelSelection?,
        streamOverride: Boolean?,
    ): DistillModelSelection {
        val switchingModel = override != null &&
            !override.modelId.isNullOrBlank() &&
            (override.modelId != base.modelId ||
                (!override.providerId.isNullOrBlank() && override.providerId != base.providerId))
        val merged = if (override != null && switchingModel) {
            override
        } else {
            DistillModelSelection(
                providerId = override?.providerId ?: base.providerId,
                providerType = override?.providerType ?: base.providerType,
                providerName = override?.providerName ?: base.providerName,
                modelId = override?.modelId ?: base.modelId,
                modelName = override?.modelName ?: base.modelName,
                thinkingEffort = override?.thinkingEffort ?: base.thinkingEffort,
                streamOverride = override?.streamOverride ?: base.streamOverride,
            )
        }
        return if (streamOverride != null) {
            merged.copy(streamOverride = streamOverride)
        } else {
            merged
        }
    }

    // ---------- In-Transaction Room Persistence Helpers ----------

    private suspend fun ensureReconciled() {
        val currentGen = withContext(Dispatchers.IO) { requireRestoreGeneration() }
        if (reconciledGeneration == currentGen) return
        reconcileOrphanedJobs()
    }

    private suspend fun ensureReconciledForObservation() {
        try {
            ensureReconciled()
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            Log.w(TAG, "Distill job reconciliation deferred (${error.javaClass.simpleName})")
        }
    }

    private fun requireRestoreGeneration(): String = restoreGenerationProvider()

    /**
     * Reads current storage restore generation without ever mapping read errors to `""`
     * (the valid initial generation). Returns `null` on failure so any generation equality
     * check fails closed.
     */
    private fun readRestoreGenerationOrNull(): String? =
        runCatching { restoreGenerationProvider() }.getOrNull()

    private suspend fun findActiveJobConflictInTx(
        styleRow: DistillStyleEntity,
        currentGen: String,
        reportedSourceId: String?,
        reportedSourceVersion: Long?,
    ): TxStartOutcome.Rejected? {
        val activeInDb = dao.listJobsForStyle(styleRow.id)
            .firstOrNull { DistillEntityCodec.parseJobStatus(it.status).isActive }
        if (activeInDb != null) {
            val code = when {
                activeInDb.restoreGeneration != currentGen -> DistillErrorCodes.RESTORE_GENERATION_CHANGED
                activeInDb.processToken != processToken -> DistillErrorCodes.PROCESS_INTERRUPTED
                else -> DistillErrorCodes.JOB_ALREADY_ACTIVE
            }
            return TxStartOutcome.Rejected(
                DistillJobStartResult.Rejected(
                    errorCode = code,
                    activeJob = DistillEntityCodec.entityToJobBrief(activeInDb),
                    currentStyleRevision = styleRow.revision,
                    currentSourceId = reportedSourceId,
                    currentSourceVersion = reportedSourceVersion,
                ),
            )
        }

        val matchingRuns = activeRuns.values.filter {
            it.styleId == styleRow.id && it.restoreGeneration == currentGen
        }
        for (running in matchingRuns) {
            val runningEntity = dao.getJob(running.jobId)
            if (runningEntity != null && DistillEntityCodec.parseJobStatus(runningEntity.status).isActive) {
                return TxStartOutcome.Rejected(
                    DistillJobStartResult.Rejected(
                        errorCode = DistillErrorCodes.JOB_ALREADY_ACTIVE,
                        activeJob = DistillEntityCodec.entityToJobBrief(runningEntity),
                        currentStyleRevision = styleRow.revision,
                        currentSourceId = reportedSourceId,
                        currentSourceVersion = reportedSourceVersion,
                    ),
                )
            }
            detachActiveRunLocked(running)
        }
        return null
    }

    private suspend fun rejectedWithStyleContextInTx(
        errorCode: String,
        styleId: String?,
    ): TxStartOutcome.Rejected {
        val styleRow = styleId?.takeIf { it.isNotBlank() }
            ?.let { dao.getStyle(it) }
            ?.takeIf { it.deletedAt == null }
        return TxStartOutcome.Rejected(
            DistillJobStartResult.Rejected(
                errorCode = errorCode,
                currentStyleRevision = styleRow?.revision,
                currentSourceId = styleRow?.currentSourceId,
                currentSourceVersion = styleRow?.currentSourceVersion,
            ),
        )
    }

    private fun isMatchingInFlight(entity: DistillJobEntity, run: ActiveRun): Boolean =
        entity.attempt == run.attempt &&
            entity.processToken == processToken &&
            entity.restoreGeneration == run.restoreGeneration &&
            DistillEntityCodec.parseJobStatus(entity.status).isActive

    private suspend fun loadPastedSourceInTx(styleRow: DistillStyleEntity): CurrentSourceLoad {
        val currentSourceId = styleRow.currentSourceId?.takeIf { it.isNotBlank() }
        if (currentSourceId == null) {
            return if (styleRow.hasSourceText) CurrentSourceLoad.Inconsistent else CurrentSourceLoad.Missing
        }
        val entity = dao.getSource(currentSourceId) ?: return CurrentSourceLoad.Inconsistent
        if (entity.styleId != styleRow.id) return CurrentSourceLoad.Inconsistent
        if (styleRow.currentSourceVersion > 0L && entity.version != styleRow.currentSourceVersion) {
            return CurrentSourceLoad.Inconsistent
        }
        val content = DistillChunkCodec.readBlob(dao, entity.contentBlobId)
        return CurrentSourceLoad.Present(
            source = DistillSource(
                id = entity.id,
                styleId = entity.styleId,
                version = entity.version,
                title = entity.title,
                content = content,
                charLength = entity.charLength,
                sha256 = entity.sha256,
                createdAt = entity.createdAt,
                updatedAt = entity.updatedAt,
            ),
            contentBlobId = entity.contentBlobId,
        )
    }

    private suspend fun loadStyleBlocksInTx(styleId: String): List<DistillBlock> =
        dao.listBlocks(styleId).map { entity ->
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

    private suspend fun loadUserTemplatesInTx(): List<DistillTemplate> =
        dao.listUserTemplates().mapNotNull { row ->
            DistillEntityCodec.decodeTemplateJson(DistillChunkCodec.readBlob(dao, row.payloadBlobId))?.copy(
                id = row.id,
                name = row.name,
                builtIn = false,
                baseBuiltInId = row.baseBuiltInId,
                revision = row.revision,
                createdAt = row.createdAt,
                updatedAt = row.updatedAt,
            )
        }

    private suspend fun loadDefaultConfigInTx(): DistillConfig? {
        val entity = dao.getConfig(DISTILL_DEFAULT_CONFIG_KEY) ?: return null
        val decoded = DistillEntityCodec.decodeConfig(entity.payloadJson)
        val revision = maxOf(entity.revision, decoded.revision)
        return if (revision == decoded.revision) decoded else decoded.copy(revision = revision)
    }

    private suspend fun loadFrozenBasisInTx(jobId: String): DistillJobFrozenBasis? {
        val op = dao.getOperation(jobBasisOperationId(jobId)) ?: return null
        if (op.domain != OPERATION_DOMAIN_JOB) return null
        val raw = DistillChunkCodec.readBlob(dao, op.payloadBlobId).takeIf { it.isNotBlank() } ?: return null
        return runCatching {
            JsonInstant.decodeFromString<DistillJobFrozenBasis>(raw)
        }.getOrNull()
    }

    private suspend fun persistCandidateInTx(
        styleId: String,
        jobId: String,
        attempt: Int,
        baseStyleRevision: Long,
        isCompleteOutput: Boolean,
        status: DistillCandidateStatus,
        rawText: String,
        payload: DistillCandidatePayload,
        now: Long,
    ): String {
        val id = Uuid.random().toString()
        val basis = loadFrozenBasisInTx(jobId)
        val rawBlobId = DistillChunkCodec.writeBlob(dao, rawText)
        val payloadBlobId = DistillChunkCodec.writeBlob(
            dao,
            DistillEntityCodec.encodeCandidatePayloadJson(
                payload.copy(baseBlocks = basis?.baseBlocks.orEmpty(), baseOutputFormat = basis?.outputFormat),
            ),
        )
        dao.upsertCandidate(
            DistillCandidateEntity(
                id = id,
                styleId = styleId,
                jobId = jobId,
                attempt = attempt,
                baseStyleRevision = baseStyleRevision,
                status = status.name,
                isCompleteOutput = isCompleteOutput,
                rawTextBlobId = rawBlobId,
                payloadBlobId = payloadBlobId,
                createdAt = now,
                updatedAt = now,
            ),
        )
        return id
    }

    private suspend fun clearStyleActiveJobIfMatchingInTx(styleId: String, jobId: String, attempt: Int) {
        val style = dao.getStyle(styleId) ?: return
        if (style.activeJobId == jobId && style.activeJobAttempt == attempt) {
            dao.updateStyle(style.copy(activeJobId = null, activeJobAttempt = 0))
        }
    }

    private suspend fun hydrateJobInTx(entity: DistillJobEntity): DistillJob {
        val previewRow = dao.getJobPreview(entity.id)
        val resolvedPreview = DistillJobPreviewMerge.resolve(entity, previewRow)
        val streamingPreview = resolvedPreview.previewBlobId?.let {
            DistillChunkCodec.readBlob(dao, it)
        }
        val outputText = entity.outputBlobId?.takeIf { it.isNotBlank() }?.let {
            DistillChunkCodec.readBlob(dao, it)
        }
        val frozenBasis = loadFrozenBasisInTx(entity.id)
        val frozenSourceRows = dao.listJobSources(entity.id)
        val rawBatches = dao.listBatches(entity.id)
        val groupBlockIdsByGroup = frozenBasis?.purposeGroups?.associate { it.groupId to it.blockIds }.orEmpty()
        val hydratedBatches = DistillEntityCodec.loadBatches(dao, entity, groupBlockIdsByGroup)
        val jobStatus = DistillEntityCodec.parseJobStatus(entity.status)
        val receiptStatus = DistillEntityCodec.parseReceiptStatus(entity.inputReceiptStatus)
        val receiptVerifiable = receiptStatus == DistillReceiptStatus.NOT_APPLICABLE ||
            receiptStatus == DistillReceiptStatus.VERIFIED_FULL
        val receiptIncomplete = receiptStatus == DistillReceiptStatus.PARTIAL ||
            receiptStatus == DistillReceiptStatus.ZERO

        val basisSourcesById = frozenBasis?.sources?.associateBy { it.materialId }.orEmpty()
        val purposeGroups = frozenBasis?.purposeGroups.orEmpty()
        val level0Batches = rawBatches.filter { it.level == 0 }
        val synthesisBatches = rawBatches.filter { it.level == DistillBatchExecutor.SYNTHESIS_LEVEL }

        val sourceCoverages = frozenSourceRows.map { row ->
            val spec = basisSourcesById[row.materialId]
            val plannedRanges = DistillEntityCodec.decodeTextRanges(row.rangesJson)
            val plannedChars = plannedRanges.sumOf { it.length }
            val sections = DistillEntityCodec.decodeMaterialSections(
                DistillChunkCodec.readBlob(dao, row.sectionsBlobId),
            )
            val nonSupplementBodyRanges = DistillMaterialService.normalizeRanges(
                sections.filter { !it.supplement && it.end > it.start }.map { DistillTextRange(it.start, it.end) },
            )
            val totalBodyChars = spec?.totalBodyChars ?: nonSupplementBodyRanges.sumOf { it.length }
            val sampling = DistillEntityCodec.decodeSampling(row.samplingJson)
            val blockIds = DistillEntityCodec.decodeStringList(row.blockIdsJson)
            val hasParseGaps = spec?.hasParseGaps == true
            val pendingScanPages = spec?.pendingScanPages ?: 0

            val bookLevel0 = level0Batches.filter { batch ->
                val parsed = DistillBatchPromptKey.parse(batch.promptKey)
                parsed.materialId == row.materialId || (parsed.materialId == null && batch.textFile == row.textFile)
            }
            val confirmedRanges = ArrayList<DistillTextRange>()
            for (batch in bookLevel0) {
                if (batch.batchStatus == DistillBatchStatus.DONE) {
                    confirmedRanges.addAll(batch.toPlan().ranges)
                }
            }

            val allGroupsCompleteForBook: Boolean
            if (purposeGroups.size > 1) {
                val groupsUsingBook = purposeGroups.filter { row.materialId in it.sourceMaterialIds }
                var completeSoFar = groupsUsingBook.isNotEmpty()
                for (group in groupsUsingBook) {
                    val groupLevel0 = bookLevel0.filter {
                        DistillBatchPromptKey.parse(it.promptKey).groupId == group.groupId
                    }
                    val groupSynth = synthesisBatches.firstOrNull {
                        DistillBatchPromptKey.parse(it.promptKey).groupId == group.groupId
                    }
                    if (groupLevel0.isEmpty()) {
                        if (groupSynth?.batchStatus == DistillBatchStatus.DONE && !receiptIncomplete) {
                            confirmedRanges.addAll(group.sourceRangesByMaterialId[row.materialId].orEmpty())
                        } else {
                            completeSoFar = false
                        }
                    } else {
                        if (groupLevel0.any { it.batchStatus != DistillBatchStatus.DONE } ||
                            groupSynth?.batchStatus != DistillBatchStatus.DONE
                        ) {
                            completeSoFar = false
                        }
                    }
                }
                allGroupsCompleteForBook = completeSoFar
            } else {
                val singleGroup = purposeGroups.singleOrNull()
                val usedInSingleGroup = singleGroup == null || row.materialId in singleGroup.sourceMaterialIds
                if (!usedInSingleGroup) {
                    allGroupsCompleteForBook = false
                } else if (bookLevel0.isEmpty()) {
                    val singleDone = jobStatus == DistillJobStatus.COMPLETED &&
                        entity.outputConfirmed &&
                        !receiptIncomplete
                    val singleRanges = singleGroup?.sourceRangesByMaterialId?.get(row.materialId) ?: plannedRanges
                    if (singleDone && singleRanges.isNotEmpty()) {
                        confirmedRanges.addAll(singleRanges)
                    }
                    allGroupsCompleteForBook = singleDone && singleRanges.isNotEmpty()
                } else {
                    allGroupsCompleteForBook = bookLevel0.all { it.batchStatus == DistillBatchStatus.DONE } &&
                        jobStatus == DistillJobStatus.COMPLETED &&
                        entity.outputConfirmed
                }
            }

            val readUnion = DistillMaterialService.normalizeRanges(confirmedRanges)
            val readChars = readUnion.sumOf { it.length }
            val fullBookCovered = !row.isExcerpt &&
                normalizeSamplingMode(sampling.mode) == DistillSampling.MODE_FULL &&
                frozenBasis?.selectionWorkId == null &&
                !hasParseGaps &&
                pendingScanPages == 0 &&
                receiptVerifiable &&
                allGroupsCompleteForBook &&
                totalBodyChars > 0 &&
                DistillMaterialService.subtractRanges(nonSupplementBodyRanges, readUnion).isEmpty()

            DistillJobSourceCoverage(
                materialId = row.materialId,
                materialRevision = row.materialRevision,
                title = row.title,
                orderIndex = row.orderIndex,
                blockIds = blockIds,
                samplingMode = sampling.mode,
                isExcerpt = row.isExcerpt,
                totalBodyChars = totalBodyChars,
                plannedChars = plannedChars,
                readChars = readChars,
                hasParseGaps = hasParseGaps,
                pendingScanPages = pendingScanPages,
                fullBookCovered = fullBookCovered,
            )
        }

        val uncoveredBlockIds = frozenBasis?.uncoveredBlockIds.orEmpty()
        val fullTextCompleted = jobStatus == DistillJobStatus.COMPLETED &&
            entity.outputConfirmed &&
            receiptVerifiable &&
            uncoveredBlockIds.isEmpty() &&
            frozenBasis?.selectionWorkId == null &&
            if (sourceCoverages.isNotEmpty()) {
                sourceCoverages.all { it.fullBookCovered }
            } else {
                entity.selectionJson.isNullOrBlank() &&
                    frozenBasis?.isExcerpt != true &&
                    level0Batches.all { it.batchStatus == DistillBatchStatus.DONE }
            }

        return DistillJob(
            id = entity.id,
            styleId = entity.styleId,
            operationId = entity.operationId,
            attempt = entity.attempt,
            seq = resolvedPreview.seq,
            processToken = entity.processToken,
            restoreGeneration = entity.restoreGeneration,
            status = jobStatus,
            pauseRequested = entity.pauseRequested,
            stopRequested = entity.stopRequested,
            targetStyleRevision = entity.targetStyleRevision,
            isFirstExtract = entity.isFirstExtract,
            sourceId = entity.sourceId,
            sourceVersion = entity.sourceVersion,
            sourceBlobId = entity.sourceBlobId,
            selection = DistillEntityCodec.decodeSelection(entity.selectionJson),
            templateId = entity.templateId,
            templateSnapshot = decodeTemplateBlobInTx(entity.templateSnapshotBlobId),
            expectedBlocks = DistillEntityCodec.decodeExpectedBlocks(entity.expectedBlocksJson),
            modelConfig = DistillEntityCodec.decodeModelSelection(entity.modelConfigJson)
                ?: DistillModelSelection(),
            hasStreamingPreview = resolvedPreview.hasStreamingPreview,
            hasOutputText = !entity.outputBlobId.isNullOrBlank(),
            streamingPreviewText = streamingPreview,
            outputText = outputText,
            candidateId = entity.candidateId,
            inputReceiptStatus = receiptStatus,
            inputTotalBytes = entity.inputTotalBytes,
            inputRetainedBytes = entity.inputRetainedBytes,
            finishReasonRaw = entity.finishReasonRaw,
            stopReason = entity.stopReason,
            outputConfirmed = entity.outputConfirmed,
            usage = DistillEntityCodec.decodeJobUsage(resolvedPreview.usageJson),
            errorCode = entity.errorCode,
            errorHttpStatus = entity.errorHttpStatus,
            appliedToStyle = entity.appliedToStyle,
            createdAt = entity.createdAt,
            updatedAt = resolvedPreview.updatedAt,
            finishedAt = entity.finishedAt,
            batches = hydratedBatches,
            materialMode = frozenBasis?.materialMode ?: MATERIAL_MODE_COMBINED,
            selectionWorkId = frozenBasis?.selectionWorkId,
            sources = sourceCoverages,
            uncoveredBlockIds = uncoveredBlockIds,
            fullTextCompleted = fullTextCompleted,
        )
    }

    private suspend fun decodeTemplateBlobInTx(blobId: String?): DistillTemplate? {
        if (blobId.isNullOrBlank()) return null
        return DistillEntityCodec.decodeTemplateJson(DistillChunkCodec.readBlob(dao, blobId))
    }

    private fun buildSnapshot(
        job: DistillJob,
        inCurrentProcess: Boolean? = null,
    ): DistillJobSnapshot {
        val meta = runtimeMetaByJob[job.id]?.takeIf { it.attempt == job.attempt }
        val owned = inCurrentProcess ?: (
            job.status.isActive &&
                job.id in activeRunIds &&
                job.processToken == processToken &&
                job.restoreGeneration == readRestoreGenerationOrNull()
            )
        return DistillJobSnapshot(
            job = job,
            notices = meta?.notices ?: DistillAgyNotices(),
            transport = meta?.transport,
            deliveryAttempted = meta?.deliveryAttempted ?: false,
            canRetryNonStream = meta?.canRetryNonStream
                ?: (job.errorCode == DistillErrorCodes.STREAM_INCOMPATIBLE ||
                    (job.modelConfig.providerType != "antigravity_cli" &&
                        job.modelConfig.streamOverride != false &&
                        job.status == DistillJobStatus.NEEDS_VERIFICATION &&
                        job.errorCode in setOf(
                            DistillErrorCodes.UNCONFIRMED_RESULT,
                            DistillErrorCodes.NETWORK_ERROR,
                            DistillErrorCodes.NETWORK_TIMEOUT,
                        ))),
            inCurrentProcess = owned,
        )
    }

    private fun publishSnapshot(snapshot: DistillJobSnapshot) {
        liveSnapshots.update { current ->
            val existing = current[snapshot.job.id]
            if (existing != null && (
                    existing.job.attempt > snapshot.job.attempt ||
                        (existing.job.attempt == snapshot.job.attempt && existing.job.seq > snapshot.job.seq)
                    )
            ) {
                return@update current
            }
            val next = LinkedHashMap<String, DistillJobSnapshot>(current.size + 1)
            next.putAll(current)
            next[snapshot.job.id] = snapshot
            if (next.size > MAX_LIVE_CACHE_SIZE) {
                val evictKey = next.entries.firstOrNull { !it.value.job.status.isActive }?.key
                if (evictKey != null && evictKey != snapshot.job.id) {
                    next.remove(evictKey)
                }
            }
            next
        }
    }

    private fun recordRuntimeMeta(jobId: String, meta: JobRuntimeMeta) {
        runtimeMetaByJob[jobId] = meta
        if (runtimeMetaByJob.size > MAX_LIVE_CACHE_SIZE) {
            val oldest = runtimeMetaByJob.entries.minByOrNull { it.value.updatedAt }?.key
            if (oldest != null && oldest != jobId) {
                runtimeMetaByJob.remove(oldest)
            }
        }
    }

    private fun jobBasisOperationId(jobId: String): String = distillJobBasisOperationId(jobId)

    private fun advanceSeqAtLeast(counter: AtomicLong, target: Long) {
        while (true) {
            val current = counter.get()
            if (current >= target) return
            if (counter.compareAndSet(current, target)) return
        }
    }

    private companion object {
        private const val MIN_BATCH_TOKENS = 2_000
        private const val SMALL_BLANK_CHECK_CHARS = 65_536
        private const val MATERIAL_MODE_COMBINED = "combined"
        private const val MATERIAL_MODE_ASSIGNED = "assigned"
        private val UNCERTAIN_BATCHES = setOf(DistillBatchStatus.UNCONFIRMED, DistillBatchStatus.RUNNING)
        private val CONFIRMED_SELECTION_WORK_STATUSES = setOf("ready", "handing_off", "handed_off")
        const val PREVIEW_PERSIST_INTERVAL_MS = 350L
        const val MAX_LIVE_CACHE_SIZE = 128
        const val OPERATION_DOMAIN_JOB = DISTILL_OP_DOMAIN_JOB
        const val OPERATION_DOMAIN_SEPARATE = "distill_separate"
        const val OPERATION_ID_PREFIX_SEPARATE = "distill_sep:"
        const val OPERATION_ID_PREFIX_SEPARATE_JOB = "distill_sep_job:"
    }
}

internal data class PreviewPersistSnapshot(
    val resetEpoch: Long,
    val fullText: String,
    val usage: DistillJobUsage,
    val seq: Long,
    val now: Long,
)

internal data class PreviewCommittedState(
    val resetEpoch: Long,
    val blobId: String,
    val text: String,
    val tailChunkIndex: Int,
    val tailStartOffset: Int,
)

internal sealed interface PreviewWriteResult {
    data class Committed(val state: PreviewCommittedState?) : PreviewWriteResult
    data object Discarded : PreviewWriteResult
}

/**
 * Single-writer coalescing loop for streaming preview persistence.
 *
 * - Coalesces at most one latest pending snapshot in memory while a DB write is in progress.
 * - Never holds [stateLock] across suspend or DB calls.
 * - Serializes [resetAndDrain] and [closeAndDrain] with [writeMutex] so `onReset` or terminal
 *   transitions cannot interleave with an in-flight preview chunk write.
 */
internal class DistillPreviewWriter(
    private val scope: CoroutineScope,
    private val writeAction: suspend (
        snapshot: PreviewPersistSnapshot,
        committed: PreviewCommittedState?,
    ) -> PreviewWriteResult,
) {
    private val stateLock = Any()
    private val writeMutex = Mutex()
    private var minAcceptedEpoch: Long = 0L
    private var pending: PreviewPersistSnapshot? = null
    private var writerJob: Job? = null
    private var closed: Boolean = false
    private var committedState: PreviewCommittedState? = null

    fun enqueue(snapshot: PreviewPersistSnapshot) {
        synchronized(stateLock) {
            if (closed || snapshot.resetEpoch < minAcceptedEpoch) return
            val existing = pending
            if (existing != null && (
                    existing.resetEpoch > snapshot.resetEpoch ||
                        (existing.resetEpoch == snapshot.resetEpoch && existing.seq > snapshot.seq)
                    )
            ) {
                return
            }
            pending = snapshot
            if (writerJob?.isActive != true) {
                writerJob = scope.launch(Dispatchers.IO) {
                    drainLoop()
                }
            }
        }
    }

    suspend fun resetAndDrain(newResetEpoch: Long, onResetInBarrier: suspend () -> Unit) {
        val jobToCancel: Job?
        synchronized(stateLock) {
            if (newResetEpoch > minAcceptedEpoch) {
                minAcceptedEpoch = newResetEpoch
            }
            pending = null
            jobToCancel = writerJob
        }
        jobToCancel?.cancel()
        writeMutex.withLock {
            committedState = null
            onResetInBarrier()
        }
    }

    suspend fun closeAndDrain() {
        val jobToCancel: Job?
        synchronized(stateLock) {
            closed = true
            pending = null
            jobToCancel = writerJob
        }
        jobToCancel?.cancel()
        writeMutex.withLock {
            committedState = null
        }
    }

    private suspend fun drainLoop() {
        val selfJob = currentCoroutineContext()[Job]
        try {
            while (true) {
                val next = synchronized(stateLock) {
                    val item = pending
                    if (closed || item == null || item.resetEpoch < minAcceptedEpoch) {
                        pending = null
                        if (writerJob === selfJob) writerJob = null
                        null
                    } else {
                        pending = null
                        item
                    }
                } ?: return
                writeMutex.withLock {
                    val stillValid = synchronized(stateLock) {
                        !closed && next.resetEpoch >= minAcceptedEpoch
                    }
                    if (!stillValid) return@withLock
                    val base = committedState?.takeIf { it.resetEpoch == next.resetEpoch }
                    val result = try {
                        writeAction(next, base)
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (err: Throwable) {
                        runCatching { Log.w(TAG, "Preview persist failed (${err.javaClass.simpleName})") }
                        PreviewWriteResult.Discarded
                    }
                    if (result is PreviewWriteResult.Committed) {
                        val stillSameEpoch = synchronized(stateLock) {
                            !closed && next.resetEpoch >= minAcceptedEpoch
                        }
                        committedState = if (stillSameEpoch) result.state else null
                    }
                }
            }
        } finally {
            synchronized(stateLock) {
                if (writerJob === selfJob) {
                    writerJob = null
                }
            }
        }
    }
}

/**
 * Transaction-scoped streaming preview persistence writing exclusively to `distill_text_chunk`
 * and `distill_job_preview` (zero writes to `distill_job`).
 *
 * Enforces B-3: in-place tail-chunk overwrite + append is permitted ONLY when inside the same
 * transaction `existingPreview != null`, `existingPreview.previewBlobId == committed.blobId`,
 * `existingPreview.attempt == attempt`, `existingPreview.restoreGeneration == restoreGeneration`,
 * `existingPreview.processToken == processToken`, `resetEpoch` matches, and `fullText` strictly
 * extends `committed.text`. Otherwise a brand-new UUID blob is written in full and old chunks GC'd.
 */
internal suspend fun persistJobPreviewInTx(
    dao: DistillDao,
    jobId: String,
    attempt: Int,
    restoreGeneration: String,
    processToken: String,
    currentResetEpoch: () -> Long,
    snapshot: PreviewPersistSnapshot,
    committed: PreviewCommittedState?,
): PreviewWriteResult {
    if (currentResetEpoch() != snapshot.resetEpoch) return PreviewWriteResult.Discarded
    val entity = dao.getJob(jobId) ?: return PreviewWriteResult.Discarded
    if (entity.attempt != attempt ||
        entity.processToken != processToken ||
        entity.restoreGeneration != restoreGeneration ||
        !DistillEntityCodec.parseJobStatus(entity.status).isActive
    ) {
        return PreviewWriteResult.Discarded
    }
    val existingPreview = dao.getJobPreview(jobId)
    val matchingExisting = existingPreview?.takeIf { DistillJobPreviewMerge.matchesIdentity(entity, it) }
    val existingMaxSeq = maxOf(entity.seq, matchingExisting?.seq ?: 0L)
    if (snapshot.seq <= existingMaxSeq) {
        return PreviewWriteResult.Discarded
    }

    val usageJson = JsonInstant.encodeToString(snapshot.usage)
    val canAppendInPlace = snapshot.fullText.isNotEmpty() &&
        committed != null &&
        committed.resetEpoch == snapshot.resetEpoch &&
        committed.blobId.isNotBlank() &&
        existingPreview != null &&
        existingPreview.previewBlobId == committed.blobId &&
        existingPreview.attempt == attempt &&
        existingPreview.restoreGeneration == restoreGeneration &&
        existingPreview.processToken == processToken &&
        snapshot.fullText.length >= committed.text.length &&
        snapshot.fullText.regionMatches(0, committed.text, 0, committed.text.length)

    if (canAppendInPlace) {
        val base = checkNotNull(committed)
        val nextTail = if (snapshot.fullText.length > base.text.length) {
            writePreviewChunksFromOffset(
                dao = dao,
                blobId = base.blobId,
                fullText = snapshot.fullText,
                startOffset = base.tailStartOffset,
                startChunkIndex = base.tailChunkIndex,
            )
        } else {
            Pair(base.tailChunkIndex, base.tailStartOffset)
        }
        dao.upsertJobPreview(
            DistillJobPreviewEntity(
                jobId = entity.id,
                attempt = entity.attempt,
                restoreGeneration = entity.restoreGeneration,
                processToken = entity.processToken,
                seq = snapshot.seq,
                previewBlobId = base.blobId,
                usageJson = usageJson,
                updatedAt = snapshot.now,
            ),
        )
        return PreviewWriteResult.Committed(
            PreviewCommittedState(
                resetEpoch = snapshot.resetEpoch,
                blobId = base.blobId,
                text = snapshot.fullText,
                tailChunkIndex = nextTail.first,
                tailStartOffset = nextTail.second,
            ),
        )
    }

    val oldPreviewBlobId = existingPreview?.previewBlobId?.takeIf { it.isNotBlank() }
    val newBlobId: String
    val nextState: PreviewCommittedState?
    if (snapshot.fullText.isNotEmpty()) {
        newBlobId = Uuid.random().toString()
        val tail = writePreviewChunksFromOffset(
            dao = dao,
            blobId = newBlobId,
            fullText = snapshot.fullText,
            startOffset = 0,
            startChunkIndex = 0,
        )
        nextState = PreviewCommittedState(
            resetEpoch = snapshot.resetEpoch,
            blobId = newBlobId,
            text = snapshot.fullText,
            tailChunkIndex = tail.first,
            tailStartOffset = tail.second,
        )
    } else {
        newBlobId = ""
        nextState = null
    }
    dao.upsertJobPreview(
        DistillJobPreviewEntity(
            jobId = entity.id,
            attempt = entity.attempt,
            restoreGeneration = entity.restoreGeneration,
            processToken = entity.processToken,
            seq = snapshot.seq,
            previewBlobId = newBlobId,
            usageJson = usageJson,
            updatedAt = snapshot.now,
        ),
    )
    if (oldPreviewBlobId != null && oldPreviewBlobId != newBlobId) {
        DistillChunkCodec.deleteBlobIfUnreferenced(dao, oldPreviewBlobId)
    }
    return PreviewWriteResult.Committed(nextState)
}

private suspend fun writePreviewChunksFromOffset(
    dao: DistillDao,
    blobId: String,
    fullText: String,
    startOffset: Int,
    startChunkIndex: Int,
): Pair<Int, Int> {
    val chunks = ArrayList<DistillTextChunkEntity>(
        ((fullText.length - startOffset) / DISTILL_CHUNK_MAX_CHARS) + 1,
    )
    var offset = startOffset
    var index = startChunkIndex
    var lastChunkIndex = startChunkIndex
    var lastChunkStartOffset = startOffset
    while (offset < fullText.length) {
        var end = minOf(offset + DISTILL_CHUNK_MAX_CHARS, fullText.length)
        if (end < fullText.length && fullText[end - 1].isHighSurrogate() && fullText[end].isLowSurrogate()) {
            end -= 1
        }
        if (end <= offset) {
            end = minOf(offset + DISTILL_CHUNK_MAX_CHARS, fullText.length)
        }
        val piece = fullText.substring(offset, end)
        chunks.add(
            DistillTextChunkEntity(
                blobId = blobId,
                chunkIndex = index,
                startOffset = offset,
                charLength = piece.length,
                content = piece,
            ),
        )
        lastChunkIndex = index
        lastChunkStartOffset = offset
        offset = end
        index++
    }
    if (chunks.isNotEmpty()) {
        dao.insertChunks(chunks)
    }
    return Pair(lastChunkIndex, lastChunkStartOffset)
}
