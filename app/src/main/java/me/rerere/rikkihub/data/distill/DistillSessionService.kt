package me.rerere.rikkihub.data.distill

import android.content.Context
import android.util.AtomicFile
import android.util.Log
import androidx.room.withTransaction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.serializer
import me.rerere.ai.provider.GenerationTrace
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.ui.MessageStopReason
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.service.DistillForegroundService
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.encodeBuffered
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.uuid.Uuid

private const val TAG = "DistillSession"
private const val OPERATION_DOMAIN = "distill_session"
private const val LIBRARY_PAGE_SIZE = 50
private const val STEP_META_CACHE_MAX = 2048
private const val MAX_RUN_STEP_WORKERS = ForgePermitPool.MAX_API_CONCURRENCY
private const val CANCEL_JOIN_TIMEOUT_MS = 2_000L
private val TRASH_RETENTION_MS = TimeUnit.DAYS.toMillis(30)

private object StepStatus {
    const val QUEUED = "queued"
    const val RUNNING = "running"
    const val DONE = "done"
    const val PARTIAL = "partial"
    const val FAILED = "failed"
    const val STOPPED = "stopped"
    const val UNCONFIRMED = "unconfirmed"

    val ACTIVE = setOf(QUEUED, RUNNING)
    val RETRYABLE = setOf(FAILED, STOPPED, PARTIAL, UNCONFIRMED)
}

private val RESULT_STATUSES = setOf(StepStatus.DONE, StepStatus.PARTIAL)

private val VALID_METHODS = setOf(
    "extract",
    "blend",
    "condense",
    "generalize",
    "heart",
    "branch",
    "feedback",
    "compare",
    "temper",
)

private val UNIVERSAL_WRITE_ACTIONS = setOf("write", "write_original", "rewrite")

private val ALLOWED_ACTIONS_BY_METHOD: Map<String, Set<String>> = mapOf(
    "heart" to (setOf("explore", "compose") + UNIVERSAL_WRITE_ACTIONS),
    "extract" to (setOf("find_evidence") + UNIVERSAL_WRITE_ACTIONS),
    "blend" to (setOf("analyze_blend", "compose") + UNIVERSAL_WRITE_ACTIONS),
    "condense" to (setOf("revise") + UNIVERSAL_WRITE_ACTIONS),
    "generalize" to (setOf("revise") + UNIVERSAL_WRITE_ACTIONS),
    "branch" to (setOf("revise") + UNIVERSAL_WRITE_ACTIONS),
    "feedback" to (setOf("derive_task", "revise") + UNIVERSAL_WRITE_ACTIONS),
    "compare" to (setOf("compare") + UNIVERSAL_WRITE_ACTIONS),
    "temper" to (setOf("generate_tasks", "diagnose", "revise_and_retest") + UNIVERSAL_WRITE_ACTIONS),
)

private val VALID_SOURCE_KINDS = setOf("style", "prose", "prompt", "text")
private val VALID_MARK_KINDS = setOf("lock", "delete", "keep", "comment")
private val VALID_TASK_MODES = setOf("free", "rewrite", "continue")
private val VALID_HEART_CHOICES = setOf("like", "discard")
private val VALID_BLEND_CHOICES = setOf("keep_primary", "adopt", "custom", "skip")

private val FATAL_ERRORS = setOf(
    DistillErrorCodes.AUTH_FAILED,
    DistillErrorCodes.SPEND_LIMIT_REACHED,
    DistillErrorCodes.CLI_AUTH_REQUIRED,
    DistillErrorCodes.CLI_ENV_UNBOUND,
)

private val STEP_ORDER = compareBy<DistillSessionStepEntity>(
    { it.createdAt },
    { it.seq },
    { it.attempt },
    { it.id },
)

@Serializable
private data class SessionStatePayload(
    val schemaVersion: Int = 1,
    val draft: ForgeDraft = ForgeDraft(),
)

@Serializable
private data class StepInputPayload(
    val context: ForgeContext? = null,
    val contextStepId: String? = null,
    val request: ForgeRequest? = null,
    val original: ForgeStyle? = null,
    val model: DistillModelSelection? = null,
    val taskId: String? = null,
    val source: Int? = null,
    val parentId: String? = null,
    val retryOfStepId: String? = null,
    val nonStream: Boolean = false,
    val contentFingerprint: String = "",
    val analysisFingerprint: String = "",
    val analysisStepId: String? = null,
    val sourceDraftRevision: Long = 0L,
)

@Serializable
private data class StepOutputPayload(
    val output: ForgeOutput = ForgeOutput(),
    val rawText: String = "",
    val canRetryNonStream: Boolean = false,
    val errorHttpStatus: Int? = null,
)

@Serializable
private data class PreviewHashBasis(
    val method: String,
    val action: String,
    val requests: List<PreviewRequestBasis>,
    val followUps: List<ForgeContext.FollowUp> = emptyList(),
    val reusable: Int = 0,
    val pending: List<String>,
)

@Serializable
private data class PreviewRequestBasis(
    val kind: String,
    val unitKey: String,
    val system: String,
    val user: String,
    val messages: List<DistillTrialMessage>,
    val conditions: TrialConditions? = null,
    val taskId: String? = null,
    val source: Int? = null,
    val parentId: String? = null,
)

@Serializable
private data class CommandFingerprintBasis(
    val id: String?,
    val verb: String,
    val runId: String?,
    val cmd: ForgeCommand,
)

@Serializable
private data class ContentFingerprintBasis(
    val method: String,
    val intent: String,
    val direction: String,
    val keep: String,
    val feedback: String,
    val sources: List<ForgeSource>,
    val choices: List<ForgeChoice>,
    val marks: List<ForgeSpan>,
    val tasks: List<DistillTrialTask>,
    val templateId: String?,
    val assistantId: String?,
    val identity: String,
    val resultId: String?,
)

@Serializable
private data class ResolvedAnalysisFingerprintBasis(
    val method: String,
    val sources: List<ForgeSource>,
    val styles: List<ForgeStyle>,
    val template: DistillTemplate,
    val marks: List<ForgeSpan>,
    val keep: String,
    val direction: String,
    val tasks: List<DistillTrialTask>,
    val resultId: String?,
    val identity: String = "",
    val assistantId: String? = null,
)

/**
 * 炼丹炉九法统一会话服务：持有记录草稿、不可变步骤、运行代次、幂等回执、
 * 跨端并发控制、审批校验、本地编辑/重算、另存与转移、启动恢复及过期清扫。
 */
class DistillSessionService internal constructor(
    private val context: Context,
    private val appScope: CoroutineScope,
    private val database: AppDatabase,
    private val repository: DistillRepository,
    private val settingsStore: SettingsStore,
    private val providerManager: ProviderManager,
    private val usageRecorder: UsageRecorder?,
    private val templateLoader: DistillTemplateLoader,
    private val trialInputs: DistillTrialInputs,
    materialStore: DistillMaterialStore,
) {
    internal val books = ForgeBookCache(context)
    private val dao: DistillDao get() = database.distillDao()
    private val sources = ForgeSources(repository, database, templateLoader, materialStore)
    private val planner = ForgePlanner(trialInputs, settingsStore, repository, sources)
    private val executor = ForgeExecutor(providerManager, usageRecorder, settingsStore, trialInputs)

    private val storageScopeId by lazy {
        val file = AtomicFile(File(context.noBackupFilesDir, "forge-instance"))
        try {
            Uuid.parse(file.readFully().decodeToString()).toString()
        } catch (_: java.io.FileNotFoundException) {
            val id = Uuid.random().toString()
            val stream = file.startWrite()
            try {
                stream.write(id.encodeToByteArray())
                file.finishWrite(stream)
            } catch (error: Throwable) {
                file.failWrite(stream)
                throw error
            }
            id
        }
    }
    private val processToken: String = Uuid.random().toString()
    private val activeRuns = ConcurrentHashMap<String, ActiveRun>()
    private val stepMetaCache = ForgeStepMetaLruCache<StepMeta>(STEP_META_CACHE_MAX)
    private val reconcileMutex = Mutex()

    @Volatile
    private var reconciledGeneration: String? = null

    private class ActiveRun(
        val sessionId: String,
        val runId: String,
        val generation: String,
    ) {
        val captures = ConcurrentHashMap<String, DistillAttemptCapture>()
        val traces = ConcurrentHashMap<String, GenerationTrace>()
        val interruptedStepIds = ConcurrentHashMap.newKeySet<String>()
        val cancelErrorCode = AtomicReference<String?>(null)

        @Volatile
        var job: Job? = null
    }

    private data class StepMeta(
        val proseStepIds: List<String>,
        val taskId: String?,
        val source: Int?,
        val parentId: String?,
        val model: DistillModelSelection?,
        val total: Int,
        val errorHttpStatus: Int?,
        val canRetryNonStream: Boolean,
    )

    private data class PreparedPlan(
        val context: ForgeContext,
        val requests: List<ForgeRequest>,
        val preview: ForgePreview,
        val analysisStepId: String?,
        val contentFingerprint: String,
        val analysisFingerprint: String,
        val unchangedPrimary: ForgeStyle? = null,
    )

    private data class QueuedStepSeed(
        val step: DistillSessionStepEntity,
        val input: StepInputPayload,
        val request: ForgeRequest,
    )

    private data class ClaimedStep(
        val step: DistillSessionStepEntity,
        val input: StepInputPayload,
        val request: ForgeRequest,
        val context: ForgeContext,
    )

    private data class LaunchSignal(
        val sessionId: String,
        val runId: String,
        val generation: String,
    )

    private fun nowMs(): Long = System.currentTimeMillis()

    private fun currentRestoreGeneration(): String = distillStorageRestoreGeneration(context)

    private fun fail(code: String, status: Int = 400): Nothing = throw ForgeFailure(code, status)

    private fun mapFailure(error: Throwable): ForgeFailure = when (error) {
        is ForgeFailure -> error
        is TrialFailure -> {
            val status = when (error.code) {
                "trial_not_found", "trial_round_missing", "trial_version_missing",
                "trial_candidate_missing", DistillErrorCodes.STYLE_NOT_FOUND -> 404
                "trial_revision_conflict", "trial_busy", "trial_preview_expired",
                "trial_model_changed", "trial_note_mismatch", "trial_candidate_mismatch",
                DistillErrorCodes.OPERATION_CONFLICT, DistillErrorCodes.RESTORE_GENERATION_CHANGED,
                DistillErrorCodes.UNCONFIRMED_RESULT -> 409
                else -> 400
            }
            ForgeFailure(error.code, status)
        }
        else -> ForgeFailure(DistillErrorCodes.UNKNOWN_ERROR, 500)
    }

    private suspend fun <T> withTx(block: suspend () -> T): T = withContext(Dispatchers.IO) {
        if (reconciledGeneration != currentRestoreGeneration()) reconcile()
        database.withTransaction { block() }
    }

    // ---- 查询与订阅 ----

    suspend fun clientContext(): ForgeClientContext = withContext(Dispatchers.IO) {
        ForgeClientContext(storageScopeId, currentRestoreGeneration(), listOf(
            "methodStatus", "liveTail", "assessment", "projection", "freshness", "presentation", "instance",
        ))
    }

    suspend fun requireInstance(expected: String?) {
        if (expected != null && expected != withContext(Dispatchers.IO) { storageScopeId }) {
            fail("forge_instance_changed", 409)
        }
    }

    fun presentation(lang: String): ForgeDictionary = ForgePresentation.dictionary(context, lang)

    suspend fun methodStatus(): ForgeMethodStatus = withTx {
        val running = mutableSetOf<String>()
        val attention = mutableSetOf<String>()
        val priority = listOf("unconfirmed", "failed", "running", "queued", "stopped", "partial", "done")
        val states = dao.forgeMethodStatuses().groupBy { it.sessionId }.mapValues { (_, rows) ->
            val statuses = rows.mapNotNull { it.status }.toSet()
            val method = rows.first().method
            if (statuses.any { it in StepStatus.ACTIVE }) running += method
            if (StepStatus.UNCONFIRMED in statuses || StepStatus.FAILED in statuses) attention += method
            priority.firstOrNull { it in statuses } ?: "draft"
        }
        ForgeMethodStatus(running, attention, states)
    }

    fun observe(): Flow<List<ForgeSummary>> = dao.observeSessions()
        .map { rows ->
            rows.asSequence()
                .filter { it.deletedAt == null }
                .sortedWith(compareByDescending<DistillSessionEntity> { it.updatedAt }.thenByDescending { it.id })
                .map(::toSummary)
                .toList()
        }
        .distinctUntilChanged()
        .flowOn(Dispatchers.IO)

    suspend fun library(
        method: String? = null,
        cursor: String? = null,
        deleted: Boolean = false,
    ): ForgeLibrary = withTx {
        val generation = currentRestoreGeneration()
        val parsedCursor = cursor?.takeIf { it.isNotBlank() }?.let(::parseCursor)
        val filtered = dao.sessions()
            .asSequence()
            .filter { if (deleted) it.deletedAt != null else it.deletedAt == null }
            .filter { method.isNullOrBlank() || it.method == method }
            .sortedWith(compareByDescending<DistillSessionEntity> { it.updatedAt }.thenByDescending { it.id })
            .filter { row ->
                parsedCursor == null ||
                    row.updatedAt < parsedCursor.first ||
                    (row.updatedAt == parsedCursor.first && row.id < parsedCursor.second)
            }
            .take(LIBRARY_PAGE_SIZE + 1)
            .toList()
        val hasMore = filtered.size > LIBRARY_PAGE_SIZE
        val page = if (hasMore) filtered.subList(0, LIBRARY_PAGE_SIZE) else filtered
        val nextCursor = if (hasMore) "${page.last().updatedAt}:${page.last().id}" else null
        ForgeLibrary(
            restoreGeneration = generation,
            sessions = page.map(::toSummary),
            nextCursor = nextCursor,
        )
    }

    suspend fun get(id: String): ForgeSession = withTx {
        val session = requireSession(id, allowDeleted = true)
        val draft = readDraft(session)
        val steps = dao.sessionSteps(session.id)
            .sortedWith(STEP_ORDER)
            .map { toStepSummary(it) }
        ForgeSession(
            summary = toSummary(session),
            restoreGeneration = currentRestoreGeneration(),
            draft = draft,
            steps = steps,
        )
    }

    suspend fun liveTail(sessionId: String, runId: String, stepId: String, generation: String): ForgeLiveTail = withTx {
        if (generation != currentRestoreGeneration()) fail(DistillErrorCodes.RESTORE_GENERATION_CHANGED, 409)
        val session = requireSession(sessionId, allowDeleted = false)
        val row = requireStepInSession(session.id, stepId)
        val active = activeRuns[session.id]
        if (active == null || active.runId != runId || session.activeRunId != runId ||
            active.generation != generation || row.runId != runId || row.processToken != processToken ||
            row.restoreGeneration != generation || row.status != StepStatus.RUNNING
        ) fail("forge_live_ended", 409)
        val text = active.captures[stepId]?.visibleText.orEmpty()
        val start = DistillEditing.snapSurrogateOffset(text, (text.length - 2048).coerceAtLeast(0), biasForward = true)
        ForgeLiveTail(runId, stepId, row.attempt, text.length, text.substring(start))
    }

    suspend fun steps(id: String, afterSeq: Long = 0, includeRunning: Boolean = false): List<ForgeStep> = withTx {
        val session = requireSession(id, allowDeleted = true)
        dao.sessionSteps(session.id)
            .filter { afterSeq <= 0L || it.seq > afterSeq ||
                includeRunning && it.runId == session.activeRunId && it.status in StepStatus.ACTIVE
            }
            .sortedWith(STEP_ORDER)
            .map { toStepSummary(it) }
    }

    suspend fun step(id: String, stepId: String, start: Int = 0, end: Int = 65536): ForgeStep = withTx {
        if (start < 0 || end < start) fail("forge_invalid_range", 400)
        requireSession(id, allowDeleted = true)
        val row = requireStepInSession(id, stepId)
        stepInTx(id, row, start = start, end = end)
    }

    /**
     * Batch detail loader for on-demand Forge workbench hydration.
     * Verifies restore generation and session ownership in a single transaction, returning
     * first-page details in caller order for every requested step present in the session.
     */
    internal suspend fun details(
        sessionId: String,
        expectedGeneration: String?,
        ids: List<String>,
        end: Int = 65536,
    ): List<ForgeStep> = withTx {
        if (end < 0) fail("forge_invalid_range", 400)
        val generation = currentRestoreGeneration()
        if (expectedGeneration != null && expectedGeneration != generation) {
            fail(DistillErrorCodes.RESTORE_GENERATION_CHANGED, 409)
        }
        requireSession(sessionId, allowDeleted = true)
        val orderedIds = ids.asSequence().filter { it.isNotBlank() }.distinct().toList()
        if (orderedIds.isEmpty()) return@withTx emptyList()
        val byId = dao.sessionSteps(sessionId).associateBy { it.id }
        val results = ArrayList<ForgeStep>(orderedIds.size)
        for (stepId in orderedIds) {
            val row = byId[stepId] ?: continue
            if (row.sessionId != sessionId) continue
            results.add(stepInTx(sessionId, row, start = 0, end = end))
        }
        results
    }

    private suspend fun stepInTx(
        sessionId: String,
        row: DistillSessionStepEntity,
        start: Int = 0,
        end: Int = 65536,
    ): ForgeStep {
        val input = decodeStepInput(row.inputBlobId)
        val storedOutput = decodeStepOutput(row.outputBlobId)
        val liveCapture = if (row.status == StepStatus.RUNNING) activeRuns[sessionId]?.captures?.get(row.id) else null

        val baseOutput: ForgeOutput? = when {
            storedOutput != null -> {
                val out = storedOutput.output
                if (out.text.isEmpty() && storedOutput.rawText.isNotEmpty()) out.copy(text = storedOutput.rawText) else out
            }
            liveCapture != null -> ForgeOutput(
                text = liveCapture.visibleText,
                usage = liveCapture.usage,
                receipt = liveCapture.receipt,
                finishReason = liveCapture.finishReasonRaw,
                partial = liveCapture.visibleText.isNotBlank(),
            )
            else -> null
        }

        val fullText = baseOutput?.text.orEmpty()
        val total = fullText.length
        val clampedStart = start.coerceIn(0, total)
        val clampedEnd = end.coerceIn(clampedStart, total)
        val actualStart = DistillEditing.snapSurrogateOffset(fullText, clampedStart, biasForward = false)
        val actualEnd = DistillEditing.snapSurrogateOffset(fullText, clampedEnd, biasForward = true)
            .coerceIn(actualStart, total)
        val slicedText = if (actualStart < actualEnd) fullText.substring(actualStart, actualEnd) else ""
        val firstPage = start == 0

        val pagedOutput = baseOutput?.let { out ->
            if (firstPage) {
                out.copy(text = slicedText)
            } else {
                ForgeOutput(
                    text = slicedText,
                    partial = out.partial,
                    usage = out.usage,
                    receipt = out.receipt,
                    finishReason = out.finishReason,
                    warnings = out.warnings,
                )
            }
        }

        return ForgeStep(
            id = row.id,
            runId = row.runId,
            unitKey = row.unitKey,
            attempt = row.attempt,
            kind = row.kind,
            status = row.status,
            baseRevision = row.baseRevision,
            seq = row.seq,
            errorCode = row.errorCode,
            taskId = input?.taskId,
            source = input?.source,
            parentId = input?.parentId,
            model = input?.model,
            proseStepIds = input?.request?.proseStepIds.orEmpty(),
            output = pagedOutput,
            original = if (firstPage) input?.original else null,
            start = actualStart,
            end = actualEnd,
            total = total,
            errorHttpStatus = storedOutput?.errorHttpStatus,
            canRetryNonStream = storedOutput?.canRetryNonStream == true,
        ).let { detail ->
            if (!firstPage) return@let detail
            val expected = if (row.kind == "compose" && input?.original == null) {
                input?.request?.target?.blocks.orEmpty()
                    .filter { it.enabled && it.key != DistillBlockKey.EXAMPLES }
                    .mapTo(LinkedHashSet()) { it.id }
            } else emptySet()
            detail.copy(assessment = assessOutput(detail.copy(output = baseOutput), expected))
        }
    }

    suspend fun operation(operationId: String): ForgeReceipt? = withTx {
        if (operationId.isBlank()) return@withTx null
        val generation = currentRestoreGeneration()
        val op = dao.getOperation(operationKey(operationId)) ?: return@withTx null
        if (op.domain != OPERATION_DOMAIN || op.restoreGeneration != generation) return@withTx null
        decodeReceipt(op.payloadBlobId)?.copy(replayed = true)
    }

    // ---- 预览与准备 ----

    suspend fun preview(id: String, cmd: ForgeCommand): ForgePreview = withTx {
        requireMatchingGeneration(cmd)
        val session = requireSession(id, allowDeleted = false)
        if (cmd.baseRevision != session.revision) fail("forge_revision_conflict", 409)
        val draft = readDraft(session)
        val allSteps = dao.sessionSteps(session.id)
        preparePlan(
            session = session,
            draft = draft,
            cmd = cmd,
            allSteps = allSteps,
            isPreview = true,
        ).preview
    }

    // ---- 写入与业务命令 ----

    suspend fun mutate(
        id: String?,
        verb: String,
        cmd: ForgeCommand,
        runId: String? = null,
        legacyRetryAll: Boolean = false,
    ): ForgeReceipt {
        if (cmd.operationId.isBlank()) fail(DistillErrorCodes.OPERATION_CONFLICT, 400)
        return when (verb) {
            "create" -> handleCreate(cmd)
            "draft" -> handleDraft(requireId(id), cmd, isMaterials = false)
            "materials" -> handleDraft(requireId(id), cmd, isMaterials = true)
            "runs" -> handleRuns(requireId(id), cmd)
            "stop" -> handleStop(requireId(id), cmd, runId)
            "retry" -> handleRetry(requireId(id), cmd, runId, legacyRetryAll)
            "save-style" -> handleSaveStyle(requireId(id), cmd)
            "transfer" -> handleTransfer(requireId(id), cmd)
            "discard" -> handleDiscard(requireId(id), cmd)
            "restore" -> handleRestore(requireId(id), cmd)
            else -> fail("forge_invalid_verb", 400)
        }
    }

    private suspend fun handleCreate(cmd: ForgeCommand): ForgeReceipt = withTx {
        val generation = requireMatchingGeneration(cmd)
        val fingerprint = commandFingerprint(null, "create", null, cmd)
        replayOperation(cmd.operationId, generation, fingerprint)?.let { return@withTx it }

        if (cmd.method !in VALID_METHODS) fail("forge_invalid_method", 400)
        val draft = cmd.draft ?: fail("forge_missing_draft", 400)
        if (!hasSubstantiveInput(draft)) fail("forge_empty_draft", 400)
        validateDraftStructure(cmd.method, draft, emptyList())
        verifySourceReferences(draft.sources, emptyList())

        val now = nowMs()
        val sessionId = Uuid.random().toString()
        val stateBlobId = writeStateBlob(draft)
        val row = DistillSessionEntity(
            id = sessionId,
            method = cmd.method,
            title = resolveSessionTitle(draft),
            revision = 1L,
            seq = 1L,
            activeRunId = null,
            stateBlobId = stateBlobId,
            createdAt = now,
            updatedAt = now,
            deletedAt = null,
        )
        dao.insertSession(row)
        val receipt = ForgeReceipt(
            sessionId = sessionId,
            revision = 1L,
            seq = 1L,
            replayed = false,
        )
        rememberOperation(cmd.operationId, sessionId, generation, fingerprint, receipt, now)
        receipt
    }

    private suspend fun handleDraft(
        id: String,
        cmd: ForgeCommand,
        isMaterials: Boolean,
    ): ForgeReceipt = withTx {
        val verb = if (isMaterials) "materials" else "draft"
        val generation = requireMatchingGeneration(cmd)
        val fingerprint = commandFingerprint(id, verb, null, cmd)
        replayOperation(cmd.operationId, generation, fingerprint)?.let { return@withTx it }

        val session = requireSession(id, allowDeleted = false)
        if (cmd.baseRevision != session.revision) fail("forge_revision_conflict", 409)
        val currentDraft = readDraft(session)
        val allSteps = dao.sessionSteps(session.id)

        when {
            !isMaterials && cmd.action == "edit" ->
                applyLocalEditInTx(session, currentDraft, allSteps, cmd, generation, fingerprint)
            !isMaterials && cmd.action == "apply" ->
                applyLocalPatchesInTx(session, currentDraft, allSteps, cmd, generation, fingerprint)
            cmd.action.isNotBlank() -> fail("forge_invalid_action", 400)
            else -> {
                val incoming = cmd.draft ?: fail("forge_missing_draft", 400)
                validateDraftStructure(session.method, incoming, allSteps)
                // 仅校验新增或变更的来源，保留已有引用（如母本被删后仍允许继续编辑草稿）。
                val changedSources = incoming.sources.filter { it !in currentDraft.sources }
                if (isMaterials || changedSources.isNotEmpty()) {
                    verifySourceReferences(if (isMaterials) incoming.sources else changedSources, allSteps)
                }
                val now = nowMs()
                val nextRevision = session.revision + 1L
                val nextSeq = session.seq + 1L
                val nextBlob = writeStateBlob(incoming)
                dao.updateSession(
                    session.copy(
                        title = resolveSessionTitle(incoming),
                        revision = nextRevision,
                        seq = nextSeq,
                        stateBlobId = nextBlob,
                        updatedAt = now,
                    )
                )
                DistillChunkCodec.deleteBlobIfUnreferenced(dao, session.stateBlobId)
                val receipt = ForgeReceipt(
                    sessionId = session.id,
                    revision = nextRevision,
                    seq = nextSeq,
                    replayed = false,
                )
                rememberOperation(cmd.operationId, session.id, generation, fingerprint, receipt, now)
                receipt
            }
        }
    }

    private suspend fun applyLocalEditInTx(
        session: DistillSessionEntity,
        currentDraft: ForgeDraft,
        allSteps: List<DistillSessionStepEntity>,
        cmd: ForgeCommand,
        generation: String,
        fingerprint: String,
    ): ForgeReceipt {
        val targetStepId = cmd.stepId?.takeIf { it.isNotBlank() } ?: fail("forge_missing_step", 400)
        if (cmd.edits.isEmpty()) fail("forge_empty_edits", 400)
        val sourceRow = requireStepInSession(session.id, targetStepId, allSteps)
        if (sourceRow.status !in RESULT_STATUSES) fail("forge_step_not_ready", 409)
        val sourceInput = decodeStepInput(sourceRow.inputBlobId)
        val sourceOutput = decodeStepOutput(sourceRow.outputBlobId)
        val baseStyle = sourceOutput?.output?.style ?: fail("forge_step_has_no_style", 400)
        val now = nowMs()
        val editedStyle = editStyle(baseStyle, cmd.edits, now)
        val rendered = editedStyle.rendered
        val originalStyle = sourceInput?.original ?: baseStyle

        val nextRevision = session.revision + 1L
        val nextSeq = session.seq + 1L
        val baseDraft = cmd.draft?.also {
            validateDraftStructure(session.method, it, allSteps)
            val changedSources = it.sources.filter { src -> src !in currentDraft.sources }
            if (changedSources.isNotEmpty()) verifySourceReferences(changedSources, allSteps)
        } ?: currentDraft
        val newStepId = Uuid.random().toString()
        val localRunId = "local:${cmd.operationId}"
        val inputBlobId = writeStepInputBlob(
            StepInputPayload(
                original = originalStyle,
                parentId = sourceRow.id,
                contentFingerprint = contentFingerprint(session.method, baseDraft),
                sourceDraftRevision = nextRevision,
            )
        )
        val outputBlobId = writeStepOutputBlob(
            StepOutputPayload(
                output = ForgeOutput(text = rendered, style = editedStyle),
                rawText = rendered,
            )
        )
        dao.insertSessionStep(
            DistillSessionStepEntity(
                id = newStepId,
                sessionId = session.id,
                runId = localRunId,
                unitKey = "edit",
                attempt = 1,
                kind = "edit",
                status = StepStatus.DONE,
                baseRevision = nextRevision,
                seq = nextSeq,
                inputBlobId = inputBlobId,
                outputBlobId = outputBlobId,
                referencedFilesJson = sourceRow.referencedFilesJson,
                processToken = null,
                restoreGeneration = generation,
                errorCode = null,
                createdAt = now,
                updatedAt = now,
            )
        )
        val nextDraft = baseDraft.copy(resultId = newStepId)
        val nextStateBlob = writeStateBlob(nextDraft)
        dao.updateSession(
            session.copy(
                title = resolveSessionTitle(nextDraft),
                revision = nextRevision,
                seq = nextSeq,
                stateBlobId = nextStateBlob,
                updatedAt = now,
            )
        )
        DistillChunkCodec.deleteBlobIfUnreferenced(dao, session.stateBlobId)
        val receipt = ForgeReceipt(
            sessionId = session.id,
            revision = nextRevision,
            seq = nextSeq,
            runId = localRunId,
            stepId = newStepId,
            replayed = false,
        )
        rememberOperation(cmd.operationId, session.id, generation, fingerprint, receipt, now)
        return receipt
    }

    private suspend fun applyLocalPatchesInTx(
        session: DistillSessionEntity,
        currentDraft: ForgeDraft,
        allSteps: List<DistillSessionStepEntity>,
        cmd: ForgeCommand,
        generation: String,
        fingerprint: String,
        unchangedPrimary: ForgeStyle? = null,
    ): ForgeReceipt {
        val targetStepId = cmd.stepId?.takeIf { it.isNotBlank() } ?: fail("forge_missing_step", 400)
        val sourceRow = requireStepInSession(session.id, targetStepId, allSteps)
        if (sourceRow.status !in RESULT_STATUSES) fail("forge_step_not_ready", 409)
        val kind = if (unchangedPrimary == null) "apply" else "compose"
        val originalStyle = unchangedPrimary ?: decodeStepInput(sourceRow.inputBlobId)?.original
            ?: fail("forge_step_has_no_original", 400)
        val items = if (unchangedPrimary != null) emptyList() else decodeStepOutput(sourceRow.outputBlobId)?.output?.items.orEmpty()
        val appliedStyle = applySelection(originalStyle, items, cmd.itemIds.toSet(), cmd.originalFormat)
        val rendered = appliedStyle.rendered

        val now = nowMs()
        val nextRevision = session.revision + 1L
        val nextSeq = session.seq + 1L
        val baseDraft = cmd.draft?.also {
            validateDraftStructure(session.method, it, allSteps)
            val changedSources = it.sources.filter { src -> src !in currentDraft.sources }
            if (changedSources.isNotEmpty()) verifySourceReferences(changedSources, allSteps)
        } ?: currentDraft
        val newStepId = Uuid.random().toString()
        val localRunId = "local:${cmd.operationId}"
        val inputBlobId = writeStepInputBlob(
            StepInputPayload(
                original = originalStyle,
                parentId = sourceRow.id,
                contentFingerprint = contentFingerprint(session.method, baseDraft),
                sourceDraftRevision = nextRevision,
            )
        )
        val outputBlobId = writeStepOutputBlob(
            StepOutputPayload(
                output = ForgeOutput(text = rendered, style = appliedStyle, items = items),
                rawText = rendered,
            )
        )
        dao.insertSessionStep(
            DistillSessionStepEntity(
                id = newStepId,
                sessionId = session.id,
                runId = localRunId,
                unitKey = kind,
                attempt = 1,
                kind = kind,
                status = StepStatus.DONE,
                baseRevision = nextRevision,
                seq = nextSeq,
                inputBlobId = inputBlobId,
                outputBlobId = outputBlobId,
                referencedFilesJson = sourceRow.referencedFilesJson,
                processToken = null,
                restoreGeneration = generation,
                errorCode = null,
                createdAt = now,
                updatedAt = now,
            )
        )
        val nextDraft = baseDraft.copy(resultId = newStepId)
        val nextStateBlob = writeStateBlob(nextDraft)
        dao.updateSession(
            session.copy(
                title = resolveSessionTitle(nextDraft),
                revision = nextRevision,
                seq = nextSeq,
                stateBlobId = nextStateBlob,
                updatedAt = now,
            )
        )
        DistillChunkCodec.deleteBlobIfUnreferenced(dao, session.stateBlobId)
        val receipt = ForgeReceipt(
            sessionId = session.id,
            revision = nextRevision,
            seq = nextSeq,
            runId = localRunId,
            stepId = newStepId,
            replayed = false,
        )
        rememberOperation(cmd.operationId, session.id, generation, fingerprint, receipt, now)
        return receipt
    }

    /** 事务提交后必须启动后台运行，防止调用端取消导致步骤永远停在排队态。 */
    private suspend fun handleRuns(id: String, cmd: ForgeCommand): ForgeReceipt = withContext(NonCancellable) {
        var signal: LaunchSignal? = null
        val receipt = withTx {
            val generation = requireMatchingGeneration(cmd)
            val fingerprint = commandFingerprint(id, "runs", null, cmd)
            replayOperation(cmd.operationId, generation, fingerprint)?.let { return@withTx it }

            val session = requireSession(id, allowDeleted = false)
            if (cmd.baseRevision != session.revision) fail("forge_revision_conflict", 409)
            val allSteps = dao.sessionSteps(session.id)
            requireIdleSession(session, allSteps)

            val draft = readDraft(session)
            val prepared = preparePlan(
                session = session,
                draft = draft,
                cmd = cmd,
                allSteps = allSteps,
                isPreview = false,
            )
            if (prepared.preview.pending.isNotEmpty()) fail("forge_pending_decisions", 409)
            if (cmd.previewHash != null && cmd.previewHash != prepared.preview.previewHash) {
                fail("forge_preview_expired", 409)
            }
            prepared.unchangedPrimary?.let { primary ->
                val localCommand = cmd.copy(stepId = prepared.analysisStepId, draft = null, itemIds = emptyList())
                return@withTx applyLocalPatchesInTx(session, draft, allSteps, localCommand, generation, fingerprint, primary)
            }
            if (prepared.requests.isEmpty()) fail("forge_nothing_to_run", 400)

            val now = nowMs()
            val runId = "run:${Uuid.random()}"
            val nextRevision = session.revision + 1L
            val nextSeq = session.seq + 1L
            val referencedFilesJson = collectReferencedFilesJson(draft.sources)
            val usedKeys = HashSet<String>(prepared.requests.size)
            var anchorStepId: String? = null
            var firstStepId: String? = null

            prepared.requests.forEachIndexed { index, req ->
                val stepId = Uuid.random().toString()
                if (index == 0) {
                    anchorStepId = stepId
                    firstStepId = stepId
                }
                val unitKey = disambiguateUnitKey(req.unitKey, usedKeys, index)
                val normalizedReq = if (unitKey == req.unitKey) req else req.copy(unitKey = unitKey)
                val original = resolveOriginalForRequest(session.method, normalizedReq, prepared.context)
                val inputBlobId = writeStepInputBlob(
                    StepInputPayload(
                        context = if (index == 0) prepared.context else null,
                        contextStepId = if (index == 0) null else anchorStepId,
                        request = normalizedReq,
                        original = original,
                        model = normalizedReq.conditions?.model,
                        taskId = normalizedReq.taskId,
                        source = normalizedReq.source,
                        parentId = normalizedReq.parentId,
                        contentFingerprint = prepared.contentFingerprint,
                        analysisFingerprint = prepared.analysisFingerprint,
                        analysisStepId = prepared.analysisStepId,
                        sourceDraftRevision = nextRevision,
                    )
                )
                dao.insertSessionStep(
                    DistillSessionStepEntity(
                        id = stepId,
                        sessionId = session.id,
                        runId = runId,
                        unitKey = unitKey,
                        attempt = 1,
                        kind = normalizedReq.kind,
                        status = StepStatus.QUEUED,
                        baseRevision = nextRevision,
                        seq = nextSeq,
                        inputBlobId = inputBlobId,
                        outputBlobId = null,
                        referencedFilesJson = referencedFilesJson,
                        processToken = processToken,
                        restoreGeneration = generation,
                        errorCode = null,
                        createdAt = now,
                        updatedAt = now,
                    )
                )
            }

            dao.updateSession(
                session.copy(
                    revision = nextRevision,
                    seq = nextSeq,
                    activeRunId = runId,
                    updatedAt = now,
                )
            )
            val savedReceipt = ForgeReceipt(
                sessionId = session.id,
                revision = nextRevision,
                seq = nextSeq,
                runId = runId,
                stepId = firstStepId,
                replayed = false,
            )
            rememberOperation(cmd.operationId, session.id, generation, fingerprint, savedReceipt, now)
            signal = LaunchSignal(session.id, runId, generation)
            savedReceipt
        }
        signal?.let { launchRun(it.sessionId, it.runId, it.generation) }
        receipt
    }

    private suspend fun handleStop(
        id: String,
        cmd: ForgeCommand,
        runId: String?,
    ): ForgeReceipt {
        val active = activeRuns[id]
        var cancelJob: Job? = null
        val receipt = withTx {
            val generation = requireMatchingGeneration(cmd)
            val fingerprint = commandFingerprint(id, "stop", runId, cmd)
            replayOperation(cmd.operationId, generation, fingerprint)?.let { return@withTx it }

            val session = requireSession(id, allowDeleted = true)
            val allSteps = dao.sessionSteps(session.id)
            val targetRunId = runId?.takeIf { it.isNotBlank() } ?: session.activeRunId
            if (runId != null && runId.isNotBlank() && allSteps.none { it.runId == runId } && session.activeRunId != runId) {
                fail("forge_run_not_found", 404)
            }

            val now = nowMs()
            val nextRevision = session.revision + 1L
            val nextSeq = session.seq + 1L
            if (targetRunId != null) {
                val targetActive = active?.takeIf { it.runId == targetRunId }
                targetActive?.cancelErrorCode?.compareAndSet(null, DistillErrorCodes.STOPPED_BY_USER)
                interruptRunStepsInTx(
                    steps = allSteps.filter { it.runId == targetRunId },
                    active = targetActive,
                    errorCode = DistillErrorCodes.STOPPED_BY_USER,
                    nextSeq = nextSeq,
                    now = now,
                )
                if (targetActive != null) {
                    cancelJob = targetActive.job
                }
            }
            val nextActiveRunId = if (targetRunId == null || session.activeRunId == targetRunId) null else session.activeRunId
            dao.updateSession(
                session.copy(
                    revision = nextRevision,
                    seq = nextSeq,
                    activeRunId = nextActiveRunId,
                    updatedAt = now,
                )
            )
            val savedReceipt = ForgeReceipt(
                sessionId = session.id,
                revision = nextRevision,
                seq = nextSeq,
                runId = targetRunId,
                replayed = false,
            )
            rememberOperation(cmd.operationId, session.id, generation, fingerprint, savedReceipt, now)
            savedReceipt
        }
        cancelJob?.let { job ->
            job.cancel()
            withContext(NonCancellable) {
                withTimeoutOrNull(CANCEL_JOIN_TIMEOUT_MS) { job.join() }
            }
        }
        return receipt
    }

    private suspend fun handleRetry(
        id: String,
        cmd: ForgeCommand,
        runId: String?,
        legacyRetryAll: Boolean,
    ): ForgeReceipt = withContext(NonCancellable) {
        var signal: LaunchSignal? = null
        val receipt = withTx {
            val generation = requireMatchingGeneration(cmd)
            val fingerprint = commandFingerprint(id, "retry", runId, cmd)
            replayOperation(cmd.operationId, generation, fingerprint)?.let { return@withTx it }

            val session = requireSession(id, allowDeleted = false)
            if (cmd.baseRevision != session.revision) {
                fail("forge_revision_conflict", 409)
            }
            val targetRunId = runId?.takeIf { it.isNotBlank() } ?: fail("forge_missing_run_id", 400)
            val allSteps = dao.sessionSteps(session.id)
            requireIdleSession(session, allSteps)

            val runSteps = allSteps.filter { it.runId == targetRunId }
            if (runSteps.isEmpty()) fail("forge_run_not_found", 404)
            val latestByUnit = runSteps.groupBy { it.unitKey }.mapValues { (_, rows) -> rows.maxBy { it.attempt } }

            val targets: List<DistillSessionStepEntity> = if (cmd.stepIds.isNotEmpty()) {
                if (cmd.stepIds.distinct().size != cmd.stepIds.size) fail("forge_invalid_step_ids", 400)
                val byId = runSteps.associateBy { it.id }
                cmd.stepIds.map { requestedId ->
                    val row = byId[requestedId] ?: fail("forge_step_not_found", 404)
                    if (latestByUnit[row.unitKey]?.id != row.id) fail("forge_step_superseded", 409)
                    if (row.status !in StepStatus.RETRYABLE) fail("forge_step_not_retryable", 409)
                    row
                }
            } else {
                latestByUnit.values
                    .filter { row ->
                        if (legacyRetryAll) row.status in StepStatus.RETRYABLE
                        else row.status == StepStatus.FAILED || row.status == StepStatus.STOPPED
                    }
                    .sortedWith(STEP_ORDER)
                    .also { if (it.isEmpty()) fail("forge_run_not_retryable", 409) }
            }

            // 未知结果单元重发前必须精确核对当前尝试 ID，防止未授权重复扣费。
            val unconfirmedIds = targets.filter { it.status == StepStatus.UNCONFIRMED }.mapTo(HashSet()) { it.id }
            val confirmedSet = cmd.confirmedIds.toSet()
            if (unconfirmedIds.isNotEmpty()) {
                if (confirmedSet.size != cmd.confirmedIds.size || unconfirmedIds != confirmedSet) {
                    fail(DistillErrorCodes.UNCONFIRMED_RESULT, 409)
                }
            } else if (confirmedSet.isNotEmpty()) {
                fail("forge_invalid_step_ids", 400)
            }

            val now = nowMs()
            val nextRevision = session.revision + 1L
            val nextSeq = session.seq + 1L
            var firstNewStepId: String? = null

            for (target in targets) {
                val origInput = decodeStepInput(target.inputBlobId) ?: fail("forge_step_not_retryable", 409)
                if (origInput.request == null) fail("forge_step_not_retryable", 409)
                val ctxStepId = origInput.contextStepId ?: target.id
                // 确认冻结上下文仍可还原。
                if (resolveStepContext(session.id, target, origInput, allSteps) == null) {
                    fail("forge_step_not_retryable", 409)
                }
                val newStepId = Uuid.random().toString()
                if (firstNewStepId == null) firstNewStepId = newStepId
                val retryInputBlobId = writeStepInputBlob(
                    origInput.copy(
                        context = null,
                        contextStepId = ctxStepId,
                        retryOfStepId = target.id,
                        nonStream = cmd.nonStream || origInput.nonStream,
                    )
                )
                dao.insertSessionStep(
                    DistillSessionStepEntity(
                        id = newStepId,
                        sessionId = session.id,
                        runId = targetRunId,
                        unitKey = target.unitKey,
                        attempt = target.attempt + 1,
                        kind = target.kind,
                        status = StepStatus.QUEUED,
                        baseRevision = target.baseRevision,
                        seq = nextSeq,
                        inputBlobId = retryInputBlobId,
                        outputBlobId = null,
                        referencedFilesJson = target.referencedFilesJson,
                        processToken = processToken,
                        restoreGeneration = generation,
                        errorCode = null,
                        createdAt = now,
                        updatedAt = now,
                    )
                )
            }

            dao.updateSession(
                session.copy(
                    revision = nextRevision,
                    seq = nextSeq,
                    activeRunId = targetRunId,
                    updatedAt = now,
                )
            )
            val savedReceipt = ForgeReceipt(
                sessionId = session.id,
                revision = nextRevision,
                seq = nextSeq,
                runId = targetRunId,
                stepId = firstNewStepId,
                replayed = false,
            )
            rememberOperation(cmd.operationId, session.id, generation, fingerprint, savedReceipt, now)
            signal = LaunchSignal(session.id, targetRunId, generation)
            savedReceipt
        }
        signal?.let { launchRun(it.sessionId, it.runId, it.generation) }
        receipt
    }

    private fun applySelection(
        original: ForgeStyle,
        items: List<ForgeItem>,
        selected: Set<String>,
        originalFormat: Boolean,
    ): ForgeStyle {
        val available = items.filter { it.kind in setOf("group", "dependency", "change") || it.patches.isNotEmpty() }
            .groupingBy { it.id }.eachCount()
        if (selected.any { it.isBlank() || available[it] != 1 }) fail("forge_invalid_item_id", 400)
        val applied = try {
            ForgeRevision.apply(original, items, selected, originalFormat)
        } catch (error: TrialFailure) {
            throw mapFailure(error)
        }
        return if (applied.rendered.isNotEmpty()) applied
        else applied.copy(rendered = renderStyleText(applied.blocks, applied.format))
    }

    private fun editStyle(style: ForgeStyle, edits: Map<String, String>, timestamp: Long?): ForgeStyle {
        val counts = style.blocks.groupingBy { it.id }.eachCount()
        if (edits.keys.any { counts[it] != 1 }) fail("forge_invalid_block", 400)
        val blocks = style.blocks.map { block ->
            val content = edits[block.id] ?: return@map block
            block.copy(content = content, revision = block.revision + 1, updatedAt = timestamp ?: block.updatedAt)
        }
        return style.copy(blocks = blocks, rendered = renderStyleText(blocks, style.format))
    }

    private suspend fun projectInTx(session: DistillSessionEntity, request: ForgeProjectionRequest): ForgeProjection {
        val cmd = request.command
        if (cmd.baseRevision != session.revision) fail("forge_revision_conflict", 409)
        val row = requireStepInSession(session.id, cmd.stepId ?: fail("forge_missing_step"))
        val step = toFullStep(row)
        val output = step.output ?: fail("forge_step_has_no_style")
        if (!assessOutput(step).canSave) fail("forge_step_not_ready", 409)
        val selected = request.selectedIds
        val base = if (selected == null) {
            output.style ?: fail("forge_step_has_no_style")
        } else {
            if (session.method !in setOf("condense", "generalize") || step.kind !in setOf("revise", "apply")) {
                fail("forge_invalid_projection")
            }
            applySelection(step.original ?: fail("forge_step_has_no_original"), output.items, selected, cmd.originalFormat)
        }
        val style = if (cmd.edits.isEmpty()) base else editStyle(base, cmd.edits, null)
        // 摘要只覆盖同一份投影，不能把写库时间或另存后分配的新 ID 算进去。
        return ForgeProjection(style, sha256(style), request.editSeq)
    }

    suspend fun projectResult(id: String, request: ForgeProjectionRequest): ForgeProjection = withTx {
        requireMatchingGeneration(request.command)
        projectInTx(requireSession(id, allowDeleted = false), request)
    }

    suspend fun saveVisible(id: String, request: ForgeProjectionRequest): ForgeReceipt = withTx {
        val cmd = request.command
        val generation = requireMatchingGeneration(cmd)
        if (cmd.operationId.isBlank() || request.expectedDigest.isNullOrBlank()) fail("forge_invalid_projection")
        val normalized = request.copy(
            command = cmd.copy(edits = cmd.edits.toSortedMap()),
            selectedIds = request.selectedIds?.toSortedSet(),
        )
        val fingerprint = sha256(listOf(id, "save-visible", sha256(normalized)))
        replayOperation(cmd.operationId, generation, fingerprint)?.let { return@withTx it }
        val session = requireSession(id, allowDeleted = false)
        val projection = projectInTx(session, request)
        if (projection.digest != request.expectedDigest) fail("forge_projection_changed", 409)
        saveStyleInTx(session, cmd, cmd.stepId ?: fail("forge_missing_step"), projection.style, generation, fingerprint)
    }

    private suspend fun handleSaveStyle(id: String, cmd: ForgeCommand): ForgeReceipt = withTx {
        val generation = requireMatchingGeneration(cmd)
        val fingerprint = commandFingerprint(id, "save-style", null, cmd)
        replayOperation(cmd.operationId, generation, fingerprint)?.let { return@withTx it }

        val session = requireSession(id, allowDeleted = false)
        if (cmd.baseRevision != session.revision) {
            fail("forge_revision_conflict", 409)
        }
        val draft = readDraft(session)
        val stepId = cmd.stepId?.takeIf { it.isNotBlank() } ?: draft.resultId ?: fail("forge_missing_step", 400)
        // 保存结果事务内强制检查步骤属于本记录。
        val step = requireStepInSession(session.id, stepId)
        val detail = toFullStep(step)
        val style = detail.output?.style ?: fail("forge_step_has_no_style", 400)
        if (style.blocks.isEmpty()) fail("forge_empty_style", 400)
        if (!assessOutput(detail).canSave) fail("forge_step_not_ready", 409)
        saveStyleInTx(session, cmd, step.id, style, generation, fingerprint)
    }

    private suspend fun saveStyleInTx(
        session: DistillSessionEntity,
        cmd: ForgeCommand,
        stepId: String,
        style: ForgeStyle,
        generation: String,
        fingerprint: String,
    ): ForgeReceipt {

        val styleName = cmd.name.trim()
            .ifBlank { style.name.trim() }
            .ifBlank { session.title.trim() }
        if (styleName.isBlank()) fail("forge_empty_name", 400)

        val newStyleId = try {
            repository.saveForgeStyleInTx(style, styleName)
        } catch (error: ForgeFailure) {
            throw error
        } catch (error: TrialFailure) {
            throw mapFailure(error)
        }

        val now = nowMs()
        val nextRevision = session.revision + 1L
        val nextSeq = session.seq + 1L
        dao.updateSession(
            session.copy(
                revision = nextRevision,
                seq = nextSeq,
                updatedAt = now,
            )
        )
        val savedReceipt = ForgeReceipt(
            sessionId = session.id,
            revision = nextRevision,
            seq = nextSeq,
            stepId = stepId,
            styleId = newStyleId,
            replayed = false,
        )
        rememberOperation(cmd.operationId, session.id, generation, fingerprint, savedReceipt, now)
        return savedReceipt
    }

    private suspend fun handleTransfer(id: String, cmd: ForgeCommand): ForgeReceipt = withTx {
        val generation = requireMatchingGeneration(cmd)
        val fingerprint = commandFingerprint(id, "transfer", null, cmd)
        replayOperation(cmd.operationId, generation, fingerprint)?.let { return@withTx it }

        val sourceSession = requireSession(id, allowDeleted = false)
        val sourceDraft = readDraft(sourceSession)
        val allSourceSteps = dao.sessionSteps(sourceSession.id)
        val stepId = cmd.stepId?.takeIf { it.isNotBlank() } ?: sourceDraft.analysisId ?: fail("forge_missing_step", 400)
        val stepRow = requireStepInSession(sourceSession.id, stepId, allSourceSteps)
        if (stepRow.status != StepStatus.DONE && stepRow.status != StepStatus.PARTIAL) {
            fail("forge_step_not_ready", 409)
        }
        if (cmd.itemIds.isEmpty()) fail("forge_empty_selection", 400)

        val fullStep = toFullStep(stepRow)
        if (stepRow.kind != "compare") fail("forge_invalid_transfer_step", 400)
        val validItemIds = assessOutput(fullStep).usableItemIds.toSet()
        if (cmd.itemIds.any { it.isBlank() || it !in validItemIds }) fail("forge_invalid_item_id", 400)

        val stepInput = decodeStepInput(stepRow.inputBlobId) ?: fail("forge_analysis_stale", 409)
        val frozenCtx = resolveStepContext(sourceSession.id, stepRow, stepInput, allSourceSteps)
            ?: fail("forge_analysis_stale", 409)

        val transferredSources = try {
            ForgeReview.transfer(frozenCtx, fullStep, cmd.itemIds)
        } catch (error: ForgeFailure) {
            throw error
        } catch (error: TrialFailure) {
            throw mapFailure(error)
        }
        if (transferredSources.isEmpty()) fail("forge_empty_transfer", 400)

        // 转交产物是自包含的冻结笔法快照，清除跨会话 stepId、旧块过滤与原文偏移，避免目标合炼重读已删/已改原文。
        val normalizedTransferred = transferredSources.map { src ->
            src.copy(
                kind = "prompt",
                blockIds = null,
                ranges = emptyList(),
                materialId = null,
                jobId = null,
                stepId = null,
            )
        }

        val now = nowMs()
        val targetId = cmd.targetId?.takeIf { it.isNotBlank() }
        val receipt = if (targetId != null) {
            val targetSession = requireSession(targetId, allowDeleted = false)
            if (targetSession.method != "blend") fail("forge_invalid_target_method", 400)
            val expectedRev = cmd.targetRevision ?: 0L
            if (expectedRev != targetSession.revision) fail("forge_revision_conflict", 409)
            val targetDraft = readDraft(targetSession)
            val nextTargetDraft = targetDraft.copy(sources = targetDraft.sources + normalizedTransferred)
            val nextRevision = targetSession.revision + 1L
            val nextSeq = targetSession.seq + 1L
            val nextBlob = writeStateBlob(nextTargetDraft)
            dao.updateSession(
                targetSession.copy(
                    title = resolveSessionTitle(nextTargetDraft),
                    revision = nextRevision,
                    seq = nextSeq,
                    stateBlobId = nextBlob,
                    updatedAt = now,
                )
            )
            DistillChunkCodec.deleteBlobIfUnreferenced(dao, targetSession.stateBlobId)
            ForgeReceipt(
                sessionId = targetSession.id,
                revision = nextRevision,
                seq = nextSeq,
                replayed = false,
            )
        } else {
            val explicitSources = cmd.draft?.sources.orEmpty()
            if (explicitSources.isNotEmpty()) {
                validateDraftStructure("blend", ForgeDraft(sources = explicitSources), emptyList())
                verifySourceReferences(explicitSources, emptyList())
                if (explicitSources.first().kind != "style") fail("primary_style_required", 400)
            }
            val newSessionId = Uuid.random().toString()
            val newDraft = ForgeDraft(
                title = cmd.name.trim().ifBlank { sourceSession.title },
                sources = explicitSources + normalizedTransferred,
                templateId = cmd.draft?.templateId ?: sourceDraft.templateId,
                model = cmd.draft?.model ?: sourceDraft.model,
                writer = cmd.draft?.writer ?: sourceDraft.writer,
                reviewer = cmd.draft?.reviewer ?: sourceDraft.reviewer,
                identity = cmd.draft?.identity ?: sourceDraft.identity,
                assistantId = cmd.draft?.assistantId ?: sourceDraft.assistantId,
            )
            val stateBlobId = writeStateBlob(newDraft)
            dao.insertSession(
                DistillSessionEntity(
                    id = newSessionId,
                    method = "blend",
                    title = resolveSessionTitle(newDraft),
                    revision = 1L,
                    seq = 1L,
                    activeRunId = null,
                    stateBlobId = stateBlobId,
                    createdAt = now,
                    updatedAt = now,
                    deletedAt = null,
                )
            )
            ForgeReceipt(
                sessionId = newSessionId,
                revision = 1L,
                seq = 1L,
                replayed = false,
            )
        }
        rememberOperation(cmd.operationId, receipt.sessionId, generation, fingerprint, receipt, now)
        receipt
    }

    private suspend fun handleDiscard(id: String, cmd: ForgeCommand): ForgeReceipt {
        val active = activeRuns[id]
        var cancelJob: Job? = null
        val receipt = withTx {
            val generation = requireMatchingGeneration(cmd)
            val fingerprint = commandFingerprint(id, "discard", null, cmd)
            replayOperation(cmd.operationId, generation, fingerprint)?.let { return@withTx it }

            val session = requireSession(id, allowDeleted = true)
            if (cmd.baseRevision != session.revision) {
                fail("forge_revision_conflict", 409)
            }
            val now = nowMs()
            if (session.deletedAt != null) {
                val already = ForgeReceipt(session.id, session.revision, session.seq, replayed = false)
                rememberOperation(cmd.operationId, session.id, generation, fingerprint, already, now)
                return@withTx already
            }
            val nextRevision = session.revision + 1L
            val nextSeq = session.seq + 1L
            val activeRunId = session.activeRunId
            if (activeRunId != null) {
                val allSteps = dao.sessionSteps(session.id)
                val targetActive = active?.takeIf { it.runId == activeRunId }
                targetActive?.cancelErrorCode?.compareAndSet(null, DistillErrorCodes.STOPPED_BY_USER)
                interruptRunStepsInTx(
                    steps = allSteps.filter { it.runId == activeRunId },
                    active = targetActive,
                    errorCode = DistillErrorCodes.STOPPED_BY_USER,
                    nextSeq = nextSeq,
                    now = now,
                )
                cancelJob = targetActive?.job
            }
            dao.updateSession(
                session.copy(
                    revision = nextRevision,
                    seq = nextSeq,
                    activeRunId = null,
                    deletedAt = now,
                    updatedAt = now,
                )
            )
            val savedReceipt = ForgeReceipt(
                sessionId = session.id,
                revision = nextRevision,
                seq = nextSeq,
                replayed = false,
            )
            rememberOperation(cmd.operationId, session.id, generation, fingerprint, savedReceipt, now)
            savedReceipt
        }
        cancelJob?.let { job ->
            job.cancel()
            withContext(NonCancellable) {
                withTimeoutOrNull(CANCEL_JOIN_TIMEOUT_MS) { job.join() }
            }
        }
        return receipt
    }

    private suspend fun handleRestore(id: String, cmd: ForgeCommand): ForgeReceipt = withTx {
        val generation = requireMatchingGeneration(cmd)
        val fingerprint = commandFingerprint(id, "restore", null, cmd)
        replayOperation(cmd.operationId, generation, fingerprint)?.let { return@withTx it }

        val session = requireSession(id, allowDeleted = true)
        if (cmd.baseRevision != session.revision) {
            fail("forge_revision_conflict", 409)
        }
        val now = nowMs()
        if (session.deletedAt == null) {
            val already = ForgeReceipt(session.id, session.revision, session.seq, replayed = false)
            rememberOperation(cmd.operationId, session.id, generation, fingerprint, already, now)
            return@withTx already
        }
        val nextRevision = session.revision + 1L
        val nextSeq = session.seq + 1L
        dao.updateSession(
            session.copy(
                revision = nextRevision,
                seq = nextSeq,
                deletedAt = null,
                updatedAt = now,
            )
        )
        val savedReceipt = ForgeReceipt(
            sessionId = session.id,
            revision = nextRevision,
            seq = nextSeq,
            replayed = false,
        )
        rememberOperation(cmd.operationId, session.id, generation, fingerprint, savedReceipt, now)
        savedReceipt
    }

    // ---- 后台执行与接续 ----

    private fun launchRun(sessionId: String, runId: String, generation: String) {
        val active = ActiveRun(sessionId = sessionId, runId = runId, generation = generation)
        activeRuns[sessionId] = active
        val job = appScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val fgKey = "session:$sessionId:$runId"
            DistillForegroundService.acquire(context, fgKey)
            try {
                runLoop(active)
            } catch (cancel: CancellationException) {
                withContext(NonCancellable) {
                    abandonRun(active, DistillErrorCodes.PROCESS_INTERRUPTED)
                }
                throw cancel
            } catch (error: Throwable) {
                Log.w(TAG, "Session run failed unexpectedly")
                withContext(NonCancellable) {
                    abandonRun(active, (error as? ForgeFailure)?.code ?: DistillErrorCodes.UNKNOWN_ERROR)
                }
            } finally {
                DistillForegroundService.release(context, fgKey)
            }
        }
        active.job = job
        job.invokeOnCompletion {
            activeRuns.remove(sessionId, active)
        }
        job.start()
    }

    private suspend fun runLoop(active: ActiveRun) {
        val fatal = AtomicReference<String?>(null)
        while (true) {
            val queuedIds = database.withTransaction {
                val session = ownedActiveSession(active) ?: return@withTransaction emptyList()
                dao.sessionSteps(session.id)
                    .asSequence()
                    .filter { it.runId == active.runId && it.status == StepStatus.QUEUED }
                    .sortedWith(STEP_ORDER)
                    .map { it.id }
                    .toList()
            }
            if (queuedIds.isEmpty()) {
                val enqueuedNext = advanceToNextStage(active, fatal.get())
                if (!enqueuedNext) {
                    finishRun(active)
                    return
                }
                continue
            }
            val workerCount = minOf(queuedIds.size, MAX_RUN_STEP_WORKERS)
            val cursor = AtomicInteger(0)
            coroutineScope {
                repeat(workerCount) {
                    launch {
                        while (true) {
                            val idx = cursor.getAndIncrement()
                            if (idx >= queuedIds.size) break
                            executeStep(active, queuedIds[idx], fatal)
                        }
                    }
                }
            }
        }
    }

    private suspend fun executeStep(
        active: ActiveRun,
        stepId: String,
        fatal: AtomicReference<String?>,
    ) {
        // Phase 1: Lightweight read of the queued step's immutable request without decoding
        // full execution context or marking RUNNING before acquiring an outbound permit.
        val seed = database.withTransaction {
            val session = ownedActiveSession(active) ?: return@withTransaction null
            val step = dao.sessionStep(stepId)?.takeIf { it.sessionId == session.id } ?: return@withTransaction null
            if (step.runId != active.runId || step.status != StepStatus.QUEUED) return@withTransaction null

            val now = nowMs()
            val nextSeq = session.seq + 1L
            val fatalCode = fatal.get()
            if (fatalCode != null) {
                dao.updateSessionStep(
                    step.copy(
                        status = StepStatus.FAILED,
                        errorCode = fatalCode,
                        seq = nextSeq,
                        processToken = null,
                        updatedAt = now,
                    )
                )
                dao.updateSession(session.copy(seq = nextSeq, updatedAt = now))
                return@withTransaction null
            }

            val input = decodeStepInput(step.inputBlobId)
            val request = input?.request
            if (input == null || request == null) {
                dao.updateSessionStep(
                    step.copy(
                        status = StepStatus.FAILED,
                        errorCode = DistillErrorCodes.UNKNOWN_ERROR,
                        seq = nextSeq,
                        processToken = null,
                        updatedAt = now,
                    )
                )
                dao.updateSession(session.copy(seq = nextSeq, updatedAt = now))
                return@withTransaction null
            }
            QueuedStepSeed(step, input, request)
        } ?: return

        // Phase 2: Resolve target once outside DB transaction & outside permit.
        val prepared = try {
            executor.resolveTarget(seed.request, nonStream = seed.input.nonStream)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            val code = (error as? ForgeFailure)?.code
                ?: (error as? TrialFailure)?.code
                ?: DistillErrorCodes.UNKNOWN_ERROR
            if (code in FATAL_ERRORS) fatal.compareAndSet(null, code)
            failQueuedStepInTx(active, stepId, code)
            return
        }

        // Phase 3: Acquire single-layer global permit (total 4 / CLI 2) BEFORE claiming RUNNING
        // and decoding full execution context, so queued steps never occupy RUNNING or large memory.
        var claimed: ClaimedStep? = null
        val capture = DistillAttemptCapture()
        val trace = GenerationTrace(withoutPings = true, sendOnce = true)
        var outcome: DistillGenerationOutcome? = null
        var thrown: Throwable? = null
        try {
            executor.withGlobalPermit(prepared.isCli) {
                currentCoroutineContext().ensureActive()
                val nextClaimed = claimQueuedStepInTx(active, seed, fatal) ?: return@withGlobalPermit
                claimed = nextClaimed
                active.captures[stepId] = capture
                active.traces[stepId] = trace
                try {
                    outcome = withContext(trace) {
                        executor.executePrepared(prepared, capture)
                    }
                } finally {
                    active.captures.remove(stepId, capture)
                    active.traces.remove(stepId, trace)
                }
            }
        } catch (cancel: CancellationException) {
            val activeClaimed = claimed
            if (activeClaimed != null) {
                withContext(NonCancellable) {
                    settleCancelledStep(active, activeClaimed, capture, trace)
                }
            }
            throw cancel
        } catch (error: Throwable) {
            thrown = error
        }

        val activeClaimed = claimed ?: return
        val resolvedOutcome = outcome
        val resolvedThrown = thrown
        if (resolvedOutcome != null) {
            if (resolvedOutcome.errorCode in FATAL_ERRORS) fatal.compareAndSet(null, resolvedOutcome.errorCode)
            settleOutcomeStep(active, activeClaimed, resolvedOutcome)
        } else if (resolvedThrown != null) {
            settleThrownStep(active, activeClaimed, capture, trace, resolvedThrown, fatal)
        }
    }

    private suspend fun failQueuedStepInTx(
        active: ActiveRun,
        stepId: String,
        errorCode: String,
    ) = database.withTransaction {
        val session = ownedActiveSession(active) ?: return@withTransaction
        val step = dao.sessionStep(stepId)?.takeIf { it.sessionId == session.id } ?: return@withTransaction
        if (step.runId != active.runId || step.status != StepStatus.QUEUED) return@withTransaction
        val now = nowMs()
        val nextSeq = session.seq + 1L
        dao.updateSessionStep(
            step.copy(
                status = StepStatus.FAILED,
                errorCode = errorCode,
                seq = nextSeq,
                processToken = null,
                updatedAt = now,
            )
        )
        dao.updateSession(session.copy(seq = nextSeq, updatedAt = now))
    }

    private suspend fun claimQueuedStepInTx(
        active: ActiveRun,
        seed: QueuedStepSeed,
        fatal: AtomicReference<String?>,
    ): ClaimedStep? = database.withTransaction {
        val session = ownedActiveSession(active) ?: return@withTransaction null
        val allSteps = dao.sessionSteps(session.id)
        val step = allSteps.firstOrNull { it.id == seed.step.id } ?: return@withTransaction null
        if (step.runId != active.runId ||
            step.attempt != seed.step.attempt ||
            step.status != StepStatus.QUEUED
        ) {
            return@withTransaction null
        }

        val now = nowMs()
        val nextSeq = session.seq + 1L
        val fatalCode = fatal.get()
        if (fatalCode != null) {
            dao.updateSessionStep(
                step.copy(
                    status = StepStatus.FAILED,
                    errorCode = fatalCode,
                    seq = nextSeq,
                    processToken = null,
                    updatedAt = now,
                )
            )
            dao.updateSession(session.copy(seq = nextSeq, updatedAt = now))
            return@withTransaction null
        }
        val cancelCode = active.cancelErrorCode.get()
        if (cancelCode != null) {
            dao.updateSessionStep(
                step.copy(
                    status = StepStatus.STOPPED,
                    errorCode = cancelCode,
                    seq = nextSeq,
                    processToken = null,
                    updatedAt = now,
                )
            )
            dao.updateSession(session.copy(seq = nextSeq, updatedAt = now))
            return@withTransaction null
        }

        val ctx = resolveExecutionContext(session.id, step, seed.input, allSteps)
        if (ctx == null) {
            dao.updateSessionStep(
                step.copy(
                    status = StepStatus.FAILED,
                    errorCode = DistillErrorCodes.UNKNOWN_ERROR,
                    seq = nextSeq,
                    processToken = null,
                    updatedAt = now,
                )
            )
            dao.updateSession(session.copy(seq = nextSeq, updatedAt = now))
            return@withTransaction null
        }

        val runningStep = step.copy(
            status = StepStatus.RUNNING,
            seq = nextSeq,
            processToken = processToken,
            restoreGeneration = active.generation,
            updatedAt = now,
        )
        dao.updateSessionStep(runningStep)
        dao.updateSession(session.copy(seq = nextSeq, updatedAt = now))
        ClaimedStep(runningStep, seed.input, seed.request, ctx)
    }

    private suspend fun settleOutcomeStep(
        active: ActiveRun,
        claimed: ClaimedStep,
        outcome: DistillGenerationOutcome,
    ) = database.withTransaction {
        val session = ownedActiveSession(active)
        val step = if (session != null) ownedRunningStep(active, claimed) else null
        if (session == null || step == null) {
            settleInterruptedOutcomeInTx(active, claimed, outcome)
            return@withTransaction
        }

        var parsed: ForgeOutput? = null
        var parseError: Throwable? = null
        if (outcome.visibleText.isNotBlank()) {
            try {
                parsed = planner.parse(claimed.context, claimed.request, outcome.visibleText)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                parseError = error
            }
        }

        val warnings = buildList {
            addAll(parsed?.warnings.orEmpty())
            if (outcome.receipt.status == DistillReceiptStatus.UNVERIFIED) add("input_receipt_unverified")
            if (outcome.notices.hasCompactionNotice) add("cli_compacted")
            if (outcome.notices.budgetError) add("cli_budget_error")
            if (outcome.notices.noAnswerRequest) add("cli_no_answer")
            if (parseError != null) add((parseError as? ForgeFailure)?.code ?: "forge_parse_failed")
        }.distinct()

        val rawText = outcome.visibleText
        val mergedOutput = (parsed ?: ForgeOutput(text = rawText, partial = rawText.isNotBlank())).let { out ->
            val effectiveText = out.text.ifBlank { rawText }
            val normalizedStyle = out.style?.let { style ->
                if (style.rendered.isEmpty() && style.blocks.isNotEmpty()) {
                    style.copy(rendered = renderStyleText(style.blocks, style.format))
                } else style
            }
            out.copy(
                text = effectiveText,
                style = normalizedStyle,
                suggestedName = when {
                    normalizedStyle == null -> null
                    claimed.context.method == "heart" -> out.suggestedName
                    else -> ForgeReviewSupport.suggestedName(rawText)
                }?.takeUnless { it == normalizedStyle?.name || it == claimed.context.styles.firstOrNull()?.name },
                usage = outcome.usage,
                receipt = outcome.receipt,
                finishReason = outcome.finishReasonRaw,
                warnings = warnings,
            )
        }

        val hasUsable = hasUsableOutput(step.kind, mergedOutput, parseError == null)
        val (finalStatus, finalErrorCode) = when {
            outcome.status == DistillJobStatus.NEEDS_VERIFICATION ||
                outcome.errorCode == DistillErrorCodes.UNCONFIRMED_RESULT ->
                StepStatus.UNCONFIRMED to (outcome.errorCode ?: DistillErrorCodes.UNCONFIRMED_RESULT)
            !outcome.canAutoApplyFirstExtract -> {
                val code = outcome.errorCode ?: when {
                    outcome.receipt.status == DistillReceiptStatus.ZERO -> DistillErrorCodes.INPUT_ZERO
                    outcome.receipt.status == DistillReceiptStatus.PARTIAL -> DistillErrorCodes.INPUT_PARTIAL
                    outcome.notices.budgetError -> DistillErrorCodes.CONTEXT_BUDGET_EXCEEDED
                    outcome.stopReason == MessageStopReason.MAX_TOKENS -> DistillErrorCodes.OUTPUT_TRUNCATED
                    outcome.stopReason == MessageStopReason.CONTENT_FILTER -> DistillErrorCodes.CONTENT_FILTERED
                    rawText.isBlank() -> DistillErrorCodes.EMPTY_OUTPUT
                    else -> DistillErrorCodes.OUTPUT_INCOMPLETE
                }
                val isReadablePartial = rawText.isNotBlank() && (
                    outcome.status == DistillJobStatus.TRUNCATED ||
                        outcome.status == DistillJobStatus.PARTIAL ||
                        (parsed != null && outcome.errorCode == null)
                    )
                (if (isReadablePartial) StepStatus.PARTIAL else StepStatus.FAILED) to code
            }
            parseError != null ->
                StepStatus.FAILED to ((parseError as? ForgeFailure)?.code ?: "forge_parse_failed")
            mergedOutput.partial ->
                StepStatus.PARTIAL to "forge_output_partial"
            !hasUsable ->
                StepStatus.FAILED to DistillErrorCodes.OUTPUT_INCOMPLETE
            else ->
                StepStatus.DONE to null
        }

        val now = nowMs()
        val nextSeq = session.seq + 1L
        val outputBlobId = writeStepOutputBlob(
            StepOutputPayload(
                output = mergedOutput.copy(partial = finalStatus == StepStatus.PARTIAL || mergedOutput.partial),
                rawText = rawText,
                canRetryNonStream = outcome.canRetryNonStream,
                errorHttpStatus = outcome.errorHttpStatus,
            )
        )
        dao.updateSessionStep(
            step.copy(
                status = finalStatus,
                errorCode = finalErrorCode,
                outputBlobId = outputBlobId,
                seq = nextSeq,
                processToken = null,
                updatedAt = now,
            )
        )
        DistillChunkCodec.deleteBlobIfUnreferenced(dao, step.outputBlobId)

        // 只在草稿内容未变化时自动选中新结果/分析/出题，同时递增 revision 保护自动写回不被旧稿覆盖。
        val latestDraft = readDraft(session)
        val unchanged = isDraftUnchangedForRun(
            session = session,
            latestDraft = latestDraft,
            runId = active.runId,
            anchorBaseRevision = step.baseRevision,
            frozen = claimed.context,
            anchorFingerprint = claimed.input.contentFingerprint,
        )
        val nextDraft = when {
            !unchanged -> latestDraft
            finalStatus == StepStatus.DONE -> autoUpdateDraftOnDone(latestDraft, step.id, step.kind, mergedOutput)
            // 一处都没改成时，成稿只是母稿原样，不能顶掉之前选中的结果。
            finalStatus == StepStatus.PARTIAL && step.kind in setOf("compose", "revise", "revise_and_retest") &&
                mergedOutput.style?.blocks?.any { it.content.isNotBlank() } == true &&
                mergedOutput.style.blocks.map { it.id to it.content } !=
                claimed.input.original?.blocks?.map { it.id to it.content } -> latestDraft.copy(resultId = step.id)
            else -> latestDraft
        }
        if (nextDraft != latestDraft) {
            val nextRevision = session.revision + 1L
            val nextStateBlob = writeStateBlob(nextDraft)
            dao.updateSession(
                session.copy(
                    revision = nextRevision,
                    stateBlobId = nextStateBlob,
                    seq = nextSeq,
                    updatedAt = now,
                )
            )
            DistillChunkCodec.deleteBlobIfUnreferenced(dao, session.stateBlobId)
        } else {
            dao.updateSession(session.copy(seq = nextSeq, updatedAt = now))
        }
    }

    /** stop/discard 刚清掉活动运行号后，若最后回包已到达，仍把正文、用量与回执写回原中断步，绝不复活旧执行。 */
    private suspend fun settleInterruptedOutcomeInTx(
        active: ActiveRun,
        claimed: ClaimedStep,
        outcome: DistillGenerationOutcome,
    ) {
        if (currentRestoreGeneration() != active.generation) return
        val session = dao.session(active.sessionId) ?: return
        val step = dao.sessionStep(claimed.step.id) ?: return
        if (step.sessionId != active.sessionId ||
            step.runId != active.runId ||
            step.attempt != claimed.step.attempt ||
            step.restoreGeneration != active.generation ||
            step.status != StepStatus.UNCONFIRMED ||
            !active.interruptedStepIds.remove(step.id)
        ) return

        val hasPayload = outcome.visibleText.isNotEmpty() ||
            outcome.usage != DistillJobUsage() ||
            outcome.receipt != DistillInputReceipt() ||
            outcome.finishReasonRaw != null
        if (!hasPayload) return

        val now = nowMs()
        val nextSeq = session.seq + 1L
        val outputBlobId = writeStepOutputBlob(
            StepOutputPayload(
                output = ForgeOutput(
                    text = outcome.visibleText,
                    usage = outcome.usage,
                    receipt = outcome.receipt,
                    finishReason = outcome.finishReasonRaw,
                    partial = outcome.visibleText.isNotBlank(),
                ),
                rawText = outcome.visibleText,
                canRetryNonStream = outcome.canRetryNonStream,
                errorHttpStatus = outcome.errorHttpStatus,
            )
        )
        dao.updateSessionStep(
            step.copy(
                outputBlobId = outputBlobId,
                seq = nextSeq,
                processToken = null,
                updatedAt = now,
            )
        )
        if (outputBlobId != step.outputBlobId) {
            DistillChunkCodec.deleteBlobIfUnreferenced(dao, step.outputBlobId)
        }
        dao.updateSession(session.copy(seq = nextSeq, updatedAt = now))
    }

    private suspend fun settleThrownStep(
        active: ActiveRun,
        claimed: ClaimedStep,
        capture: DistillAttemptCapture,
        trace: GenerationTrace,
        error: Throwable,
        fatal: AtomicReference<String?>,
    ) {
        val transport = transportOf(claimed.request, claimed.input.nonStream)
        val (status, code, canRetryNonStream, httpStatus) = when (error) {
            is ForgeFailure -> {
                val stepStatus = if (error.code == DistillErrorCodes.UNCONFIRMED_RESULT) {
                    StepStatus.UNCONFIRMED
                } else {
                    StepStatus.FAILED
                }
                ErrorVerdict(stepStatus, error.code, false, null)
            }
            is TrialFailure -> ErrorVerdict(StepStatus.FAILED, error.code, false, null)
            else -> {
                val classified = DistillGeneration.classifyError(
                    error = error,
                    transport = transport,
                    notices = capture.notices,
                    hasPartialText = capture.visibleText.isNotBlank(),
                    exchange = trace.exchange,
                )
                val agyAttemptedLost = transport == DistillTransportMode.AGY_STREAM &&
                    capture.receipt.attempted &&
                    !classified.isTruncation &&
                    classified.errorCode in setOf(
                        DistillErrorCodes.CLI_FAILED,
                        DistillErrorCodes.NETWORK_ERROR,
                        DistillErrorCodes.NETWORK_TIMEOUT,
                        DistillErrorCodes.UNCONFIRMED_RESULT,
                        DistillErrorCodes.UNKNOWN_ERROR,
                    )
                val lost = classified.isUnconfirmed ||
                    DistillGeneration.isAnswerLost(error, classified.errorCode, trace.exchange) ||
                    agyAttemptedLost
                val stepStatus = when {
                    lost -> StepStatus.UNCONFIRMED
                    classified.isTruncation && capture.visibleText.isNotBlank() -> StepStatus.PARTIAL
                    else -> StepStatus.FAILED
                }
                ErrorVerdict(stepStatus, classified.errorCode, classified.canRetryNonStream, classified.httpStatus)
            }
        }
        if (code in FATAL_ERRORS) fatal.compareAndSet(null, code)

        database.withTransaction {
            val activeSession = ownedActiveSession(active)
            val runningStep = if (activeSession != null) ownedRunningStep(active, claimed) else null
            if (activeSession != null && runningStep != null) {
                val now = nowMs()
                val nextSeq = activeSession.seq + 1L
                val outputBlobId = if (hasCapturePayload(capture) || canRetryNonStream || httpStatus != null) {
                    writeStepOutputBlob(buildCaptureOutputPayload(capture, canRetryNonStream, httpStatus))
                } else {
                    runningStep.outputBlobId
                }
                dao.updateSessionStep(
                    runningStep.copy(
                        status = status,
                        errorCode = code,
                        outputBlobId = outputBlobId,
                        seq = nextSeq,
                        processToken = null,
                        updatedAt = now,
                    )
                )
                if (outputBlobId != runningStep.outputBlobId) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, runningStep.outputBlobId)
                }
                dao.updateSession(activeSession.copy(seq = nextSeq, updatedAt = now))
                return@withTransaction
            }

            if (currentRestoreGeneration() != active.generation) return@withTransaction
            val session = dao.session(active.sessionId) ?: return@withTransaction
            val step = dao.sessionStep(claimed.step.id) ?: return@withTransaction
            if (step.sessionId != active.sessionId ||
                step.runId != active.runId ||
                step.attempt != claimed.step.attempt ||
                step.restoreGeneration != active.generation ||
                step.status != StepStatus.UNCONFIRMED ||
                !active.interruptedStepIds.remove(step.id)
            ) return@withTransaction

            val definitelyUnsent = isDefinitelyUnsentOnCancel(transport, capture, trace)
            val finalStatus = if (definitelyUnsent) StepStatus.STOPPED else StepStatus.UNCONFIRMED
            val finalCode = active.cancelErrorCode.get() ?: step.errorCode ?: code
            val now = nowMs()
            val nextSeq = session.seq + 1L
            val outputBlobId = if (hasCapturePayload(capture) || canRetryNonStream || httpStatus != null) {
                writeStepOutputBlob(buildCaptureOutputPayload(capture, canRetryNonStream, httpStatus))
            } else {
                step.outputBlobId
            }
            dao.updateSessionStep(
                step.copy(
                    status = finalStatus,
                    errorCode = finalCode,
                    outputBlobId = outputBlobId,
                    seq = nextSeq,
                    processToken = null,
                    updatedAt = now,
                )
            )
            if (outputBlobId != step.outputBlobId) {
                DistillChunkCodec.deleteBlobIfUnreferenced(dao, step.outputBlobId)
            }
            dao.updateSession(session.copy(seq = nextSeq, updatedAt = now))
        }
    }

    private data class ErrorVerdict(
        val status: String,
        val code: String,
        val canRetryNonStream: Boolean,
        val httpStatus: Int?,
    )

    private fun hasCapturePayload(capture: DistillAttemptCapture): Boolean =
        capture.visibleText.isNotEmpty() ||
            capture.usage != DistillJobUsage() ||
            capture.receipt != DistillInputReceipt() ||
            capture.finishReasonRaw != null

    private fun buildCaptureOutputPayload(
        capture: DistillAttemptCapture,
        canRetryNonStream: Boolean = false,
        errorHttpStatus: Int? = null,
    ): StepOutputPayload = StepOutputPayload(
        output = ForgeOutput(
            text = capture.visibleText,
            usage = capture.usage,
            receipt = capture.receipt,
            finishReason = capture.finishReasonRaw,
            partial = capture.visibleText.isNotBlank(),
        ),
        rawText = capture.visibleText,
        canRetryNonStream = canRetryNonStream,
        errorHttpStatus = errorHttpStatus,
    )

    private fun isDefinitelyUnsentOnCancel(
        transport: DistillTransportMode,
        capture: DistillAttemptCapture,
        trace: GenerationTrace,
    ): Boolean {
        if (capture.visibleText.isNotEmpty() ||
            capture.usage != DistillJobUsage() ||
            capture.receivedFinishChunk ||
            capture.finishReasonRaw != null ||
            capture.receipt.status != DistillReceiptStatus.NOT_APPLICABLE
        ) {
            return false
        }
        if (transport == DistillTransportMode.AGY_STREAM) {
            return !capture.receipt.attempted && trace.exchange?.sent != true
        }
        val exchange = trace.exchange
        return if (exchange != null) {
            !exchange.sent
        } else {
            !capture.receipt.attempted
        }
    }

    private suspend fun settleCancelledStep(
        active: ActiveRun,
        claimed: ClaimedStep,
        capture: DistillAttemptCapture,
        trace: GenerationTrace,
    ) = database.withTransaction {
        if (currentRestoreGeneration() != active.generation) return@withTransaction
        val session = dao.session(active.sessionId) ?: return@withTransaction
        val step = dao.sessionStep(claimed.step.id) ?: return@withTransaction
        if (step.sessionId != active.sessionId ||
            step.runId != active.runId ||
            step.attempt != claimed.step.attempt ||
            step.restoreGeneration != active.generation
        ) return@withTransaction

        val ownedRunning = step.status == StepStatus.RUNNING && step.processToken == processToken
        val ownedInterrupted = step.status == StepStatus.UNCONFIRMED && active.interruptedStepIds.remove(step.id)
        if (!ownedRunning && !ownedInterrupted) return@withTransaction

        val transport = transportOf(claimed.request, claimed.input.nonStream)
        val definitelyUnsent = isDefinitelyUnsentOnCancel(transport, capture, trace)
        val nextStatus = if (definitelyUnsent) StepStatus.STOPPED else StepStatus.UNCONFIRMED
        val errorCode = active.cancelErrorCode.get()
            ?: step.errorCode
            ?: DistillErrorCodes.PROCESS_INTERRUPTED
        val now = nowMs()
        val nextSeq = session.seq + 1L
        val outputBlobId = if (hasCapturePayload(capture)) {
            writeStepOutputBlob(buildCaptureOutputPayload(capture))
        } else {
            step.outputBlobId
        }
        dao.updateSessionStep(
            step.copy(
                status = nextStatus,
                errorCode = errorCode,
                outputBlobId = outputBlobId,
                seq = nextSeq,
                processToken = null,
                updatedAt = now,
            )
        )
        if (outputBlobId != step.outputBlobId) {
            DistillChunkCodec.deleteBlobIfUnreferenced(dao, step.outputBlobId)
        }
        dao.updateSession(session.copy(seq = nextSeq, updatedAt = now))
    }

    /** 每轮空闲后交 planner.next 推进下一阶段；返回 false 表示本轮结束或须等待用户。 */
    private suspend fun advanceToNextStage(active: ActiveRun, fatalCode: String?): Boolean {
        if (fatalCode != null) return false

        val stageInput = database.withTransaction {
            val session = ownedActiveSession(active) ?: return@withTransaction null
            val allSteps = dao.sessionSteps(session.id)
            val runSteps = allSteps.filter { it.runId == active.runId }.sortedWith(STEP_ORDER)
            if (runSteps.isEmpty()) return@withTransaction null

            val latestByUnit = runSteps.groupBy { it.unitKey }.mapValues { (_, rows) -> rows.maxBy { it.attempt } }
            // 任何单元未正常完成（含 partial/failed/stopped/unconfirmed）均不自动续推下一阶段。
            if (latestByUnit.values.any { it.status != StepStatus.DONE }) return@withTransaction null

            val anchorRow = runSteps.firstOrNull { decodeStepInput(it.inputBlobId)?.context != null }
                ?: runSteps.first()
            val anchorInput = decodeStepInput(anchorRow.inputBlobId) ?: return@withTransaction null
            val frozenCtx = resolveStepContext(session.id, anchorRow, anchorInput, allSteps)
                ?: return@withTransaction null

            // 若后台期间用户修改了依赖草稿内容，则暂停后续未外发阶段，保留已完成部分。
            val currentDraft = readDraft(session)
            if (!isDraftUnchangedForRun(
                    session = session,
                    latestDraft = currentDraft,
                    runId = active.runId,
                    anchorBaseRevision = anchorRow.baseRevision,
                    frozen = frozenCtx,
                    anchorFingerprint = anchorInput.contentFingerprint,
                )
            ) {
                return@withTransaction null
            }

            val completedSteps = latestByUnit.values
                .sortedWith(STEP_ORDER)
                .map { toFullStep(it) }

            val effectiveCtx = if (session.method == "blend") {
                val newAnalyze = completedSteps.lastOrNull { it.kind == "analyze_blend" }
                if (newAnalyze != null) {
                    // 新一轮合炼分析刚产出时，不把旧轮次选择套用到自动续推的 compose。
                    frozenCtx.copy(
                        draft = frozenCtx.draft.copy(
                            choices = frozenCtx.draft.choices.filter { it.stepId == newAnalyze.id },
                        ),
                    )
                } else {
                    frozenCtx
                }
            } else {
                frozenCtx
            }

            StageAdvanceInput(
                method = session.method,
                anchorStepId = anchorRow.id,
                anchorBaseRevision = anchorRow.baseRevision,
                anchorInput = anchorInput,
                referencedFilesJson = anchorRow.referencedFilesJson,
                frozenCtx = effectiveCtx,
                completedSteps = completedSteps,
                existingUnitKeys = runSteps.mapTo(HashSet()) { it.unitKey },
            )
        } ?: return false

        val nextRequests = try {
            planner.next(stageInput.frozenCtx, stageInput.completedSteps)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Throwable) {
            Log.w(TAG, "Planning next stage failed")
            return false
        }
        if (nextRequests.isEmpty()) return false

        // 审批底线防线：绝不允许自动跨过合炼重大冲突或淬炼修改批准。
        val filteredRequests = nextRequests.filterNot { req ->
            when {
                stageInput.method == "blend" && req.kind == "compose" ->
                    stageInput.completedSteps
                        .lastOrNull { it.kind == "analyze_blend" }
                        ?.output?.items
                        ?.any { it.kind == "major" } == true
                stageInput.method == "temper" && req.kind == "revise_and_retest" -> true
                else -> false
            }
        }
        if (filteredRequests.isEmpty()) return false

        return database.withTransaction {
            val session = ownedActiveSession(active) ?: return@withTransaction false
            val currentDraft = readDraft(session)
            if (!isDraftUnchangedForRun(
                    session = session,
                    latestDraft = currentDraft,
                    runId = active.runId,
                    anchorBaseRevision = stageInput.anchorBaseRevision,
                    frozen = stageInput.frozenCtx,
                    anchorFingerprint = stageInput.anchorInput.contentFingerprint,
                )
            ) {
                return@withTransaction false
            }
            val now = nowMs()
            val nextSeq = session.seq + 1L
            val usedKeys = HashSet(stageInput.existingUnitKeys)

            filteredRequests.forEachIndexed { index, req ->
                val unitKey = disambiguateUnitKey(req.unitKey, usedKeys, index)
                val normalizedReq = if (unitKey == req.unitKey) req else req.copy(unitKey = unitKey)
                val original = resolveOriginalForRequest(stageInput.method, normalizedReq, stageInput.frozenCtx)
                val inputBlobId = writeStepInputBlob(
                    StepInputPayload(
                        context = null,
                        contextStepId = stageInput.anchorStepId,
                        request = normalizedReq,
                        original = original,
                        model = normalizedReq.conditions?.model,
                        taskId = normalizedReq.taskId,
                        source = normalizedReq.source,
                        parentId = normalizedReq.parentId,
                        contentFingerprint = stageInput.anchorInput.contentFingerprint,
                        analysisFingerprint = stageInput.anchorInput.analysisFingerprint,
                        analysisStepId = normalizedReq.parentId?.takeIf {
                            normalizedReq.kind in setOf("compose", "revise_and_retest")
                        } ?: stageInput.anchorInput.analysisStepId,
                        sourceDraftRevision = stageInput.anchorBaseRevision,
                    )
                )
                dao.insertSessionStep(
                    DistillSessionStepEntity(
                        id = Uuid.random().toString(),
                        sessionId = session.id,
                        runId = active.runId,
                        unitKey = unitKey,
                        attempt = 1,
                        kind = normalizedReq.kind,
                        status = StepStatus.QUEUED,
                        baseRevision = stageInput.anchorBaseRevision,
                        seq = nextSeq,
                        inputBlobId = inputBlobId,
                        outputBlobId = null,
                        referencedFilesJson = stageInput.referencedFilesJson,
                        processToken = processToken,
                        restoreGeneration = active.generation,
                        errorCode = null,
                        createdAt = now,
                        updatedAt = now,
                    )
                )
            }
            dao.updateSession(session.copy(seq = nextSeq, updatedAt = now))
            true
        }
    }

    private data class StageAdvanceInput(
        val method: String,
        val anchorStepId: String,
        val anchorBaseRevision: Long,
        val anchorInput: StepInputPayload,
        val referencedFilesJson: String,
        val frozenCtx: ForgeContext,
        val completedSteps: List<ForgeStep>,
        val existingUnitKeys: Set<String>,
    )

    private suspend fun finishRun(active: ActiveRun) = database.withTransaction {
        val session = ownedActiveSession(active) ?: return@withTransaction
        val now = nowMs()
        val nextSeq = session.seq + 1L
        dao.updateSession(
            session.copy(
                activeRunId = null,
                seq = nextSeq,
                updatedAt = now,
            )
        )
    }

    private suspend fun abandonRun(active: ActiveRun, errorCode: String) = database.withTransaction {
        val session = ownedActiveSession(active) ?: return@withTransaction
        val now = nowMs()
        val nextSeq = session.seq + 1L
        val runSteps = dao.sessionSteps(session.id).filter { it.runId == active.runId }
        interruptRunStepsInTx(
            steps = runSteps,
            active = active,
            errorCode = errorCode,
            nextSeq = nextSeq,
            now = now,
        )
        dao.updateSession(
            session.copy(
                activeRunId = null,
                seq = nextSeq,
                updatedAt = now,
            )
        )
    }

    private suspend fun interruptRunStepsInTx(
        steps: List<DistillSessionStepEntity>,
        active: ActiveRun?,
        errorCode: String,
        nextSeq: Long,
        now: Long,
    ) {
        for (step in steps) {
            when (step.status) {
                StepStatus.QUEUED -> dao.updateSessionStep(
                    step.copy(
                        status = StepStatus.STOPPED,
                        errorCode = errorCode,
                        seq = nextSeq,
                        processToken = null,
                        updatedAt = now,
                    )
                )
                StepStatus.RUNNING -> {
                    active?.interruptedStepIds?.add(step.id)
                    val capture = active?.captures?.get(step.id)
                    val outputBlobId = if (capture != null && hasCapturePayload(capture)) {
                        writeStepOutputBlob(buildCaptureOutputPayload(capture))
                    } else {
                        step.outputBlobId
                    }
                    dao.updateSessionStep(
                        step.copy(
                            status = StepStatus.UNCONFIRMED,
                            errorCode = errorCode,
                            outputBlobId = outputBlobId,
                            seq = nextSeq,
                            processToken = null,
                            updatedAt = now,
                        )
                    )
                    if (outputBlobId != step.outputBlobId) {
                        DistillChunkCodec.deleteBlobIfUnreferenced(dao, step.outputBlobId)
                    }
                }
            }
        }
    }

    // ---- 启动恢复与过期清扫 ----

    suspend fun reconcile(): Unit = withContext(Dispatchers.IO) {
        reconcileMutex.withLock {
            val generation = currentRestoreGeneration()
            if (reconciledGeneration == generation) return@withLock
            if (reconciledGeneration != null) {
                activeRuns.values.filter { it.generation != generation }.forEach { it.job?.cancel() }
                stepMetaCache.clear()
            }
            val now = nowMs()
            database.withTransaction {
                freezeInTx(
                    dao = dao,
                    now = now,
                    sessions = dao.sessionsToFreeze(),
                    keepProcessToken = processToken,
                    currentRestoreGeneration = generation,
                )
                purgeExpiredInTx(now - TRASH_RETENTION_MS)
            }
            reconciledGeneration = generation
        }
    }

    internal suspend fun purgeExpired(olderThanMs: Long = nowMs() - TRASH_RETENTION_MS): Int = withTx {
        purgeExpiredInTx(olderThanMs)
    }

    private suspend fun purgeExpiredInTx(olderThanMs: Long): Int {
        val expired = dao.sessions().filter { row ->
            val deletedAt = row.deletedAt
            deletedAt != null && deletedAt <= olderThanMs
        }
        var count = 0
        for (session in expired) {
            val blobs = ArrayList<String>()
            if (session.stateBlobId.isNotBlank()) blobs.add(session.stateBlobId)
            for (step in dao.sessionSteps(session.id)) {
                step.inputBlobId?.takeIf { it.isNotBlank() }?.let(blobs::add)
                step.outputBlobId?.takeIf { it.isNotBlank() }?.let(blobs::add)
                stepMetaCache.remove(stepCacheKey(step))
            }
            dao.deleteSession(session.id)
            for (blobId in blobs.distinct()) {
                DistillChunkCodec.deleteBlobIfUnreferenced(dao, blobId)
            }
            count++
        }
        for (op in dao.listOperationsBefore(OPERATION_DOMAIN, olderThanMs)) {
            dao.deleteOperation(op.operationId)
            if (op.payloadBlobId.isNotBlank()) {
                DistillChunkCodec.deleteBlobIfUnreferenced(dao, op.payloadBlobId)
            }
        }
        return count
    }

    // ---- 上下文构建、权限与审批校验 ----

    private suspend fun preparePlan(
        session: DistillSessionEntity,
        draft: ForgeDraft,
        cmd: ForgeCommand,
        allSteps: List<DistillSessionStepEntity>,
        isPreview: Boolean,
    ): PreparedPlan {
        val method = session.method
        val action = cmd.action
        val allowed = ALLOWED_ACTIONS_BY_METHOD[method] ?: fail("forge_invalid_method", 400)
        if (action !in allowed) fail("forge_invalid_action", 400)

        validateDraftStructure(method, draft, allSteps)

        val pending = ArrayList<String>()
        var verifiedAnalysisStep: DistillSessionStepEntity? = null
        var applicableBlendChoices: List<ForgeChoice>? = null
        var verifiedWriteRows: List<DistillSessionStepEntity>? = null

        // 校验写题参数
        if (action in UNIVERSAL_WRITE_ACTIONS || action == "revise_and_retest") {
            val taskIds = draft.tasks.filterNot { it.deleted }.mapTo(HashSet()) { it.id }
            if (cmd.taskIds.isNotEmpty()) {
                if (cmd.taskIds.distinct().size != cmd.taskIds.size || cmd.taskIds.any { it !in taskIds }) {
                    fail("forge_invalid_task_id", 400)
                }
            }
            if (action in UNIVERSAL_WRITE_ACTIONS && taskIds.isEmpty()) {
                fail("forge_empty_tasks", 400)
            }
        }

        // 显式指定候选步校验
        if (cmd.stepId != null && action in UNIVERSAL_WRITE_ACTIONS) {
            val candidateStep = requireStepInSession(session.id, cmd.stepId, allSteps)
            val detail = toFullStep(candidateStep)
            if (detail.output?.style == null) fail("forge_step_has_no_style", 400)
            if (!assessOutput(detail).canUseStyle) fail("forge_step_not_ready", 409)
        }

        val candidateTargetId = cmd.stepId?.takeIf { it.isNotBlank() } ?: draft.resultId?.takeIf { it.isNotBlank() }
        val candidateStepRow = candidateTargetId?.let { cid ->
            allSteps.firstOrNull { it.id == cid && it.status in RESULT_STATUSES }
        }
        val candidateStyle = candidateStepRow?.takeIf { isUsableReference(it) }
            ?.let { decodeStepOutput(it.outputBlobId)?.output?.style }
        val resultStepStyle = draft.resultId?.takeIf { it.isNotBlank() }?.let { rid ->
            allSteps.firstOrNull { it.id == rid && isUsableReference(it) }
                ?.let { decodeStepOutput(it.outputBlobId)?.output?.style }
        }
        val candOriginal = candidateTargetId?.let { resolveCandidateOriginal(it, allSteps) }
        val allowMissingMother = method != "compare" && when {
            action == "write_original" -> candOriginal != null
            action in setOf("write", "rewrite") -> candidateStyle != null
            method == "feedback" && action == "revise" -> candidateStyle != null
            method == "temper" && action in setOf("generate_tasks", "diagnose", "revise_and_retest") ->
                (candidateStyle ?: resultStepStyle) != null
            else -> false
        }

        val fallbackMotherStyle = when {
            !allowMissingMother -> null
            action == "write_original" -> candOriginal
            method == "feedback" && action == "revise" -> candidateStyle
            else -> candOriginal ?: candidateStyle ?: resultStepStyle
        }

        val resultOnly = action in setOf("write", "rewrite") && candidateStyle != null &&
            (method != "compare" || cmd.stepId != null) &&
            !(method == "temper" && draft.sources.firstOrNull()?.ranges?.isNotEmpty() == true)
        val requiredSources = if (resultOnly) emptyList() else draft.sources
        verifySourceReferences(requiredSources, allSteps, allowMissingMotherStyle = allowMissingMother)
        val template = resolveTemplate(draft.templateId)
        val resolvedStyles = resolveStyles(
            list = requiredSources,
            allSteps = allSteps,
            allowMissingMother = allowMissingMother,
            fallbackMotherStyle = fallbackMotherStyle,
        )
        val styles = if (action == "write_original" && resolvedStyles.isEmpty() && candOriginal != null) {
            listOf(candOriginal)
        } else {
            resolvedStyles
        }

        if (action in setOf("analyze_blend", "compose", "revise", "diagnose", "revise_and_retest") &&
            method !in setOf("heart", "feedback") && draft.marks.any { it.kind == "lock" }
        ) {
            val target = if (method == "temper") candidateStyle ?: resultStepStyle else null
            if (target == null) {
                ForgeReviewSupport.checkLocks(draft.sources, styles, draft.marks)
            } else {
                val primary = draft.sources.firstOrNull()
                val mapped = if (primary != null && primary.ranges.isNotEmpty()) {
                    val slices = ForgeReview.resolveTemperAuthorizedSlices(target, primary, false, styles.firstOrNull())
                    primary.copy(ranges = slices.map { ForgeSpan(it.blockId, it.start, it.end, it.text) })
                } else primary
                ForgeReviewSupport.checkLocks(listOfNotNull(mapped), listOf(target), draft.marks)
            }
        }
        val contentFp = contentFingerprint(method, draft)
        val analysisFp = resolvedAnalysisFingerprint(
            method = method,
            draft = draft,
            styles = styles,
            template = template,
            resultStyle = resultStepStyle,
        )

        // 按炼法和动作逐项校验输入、权限、真实解析指纹与审批
        when (method) {
            "heart" -> when (action) {
                "explore" -> {
                    if (draft.intent.isBlank() && draft.direction.isBlank()) fail("forge_empty_input", 400)
                    validateHeartChoices(session.id, draft.choices, allSteps)
                }
                "compose" -> {
                    if (draft.intent.isBlank() && draft.direction.isBlank() &&
                        draft.choices.none { it.choice == "like" }
                    ) fail("forge_empty_input", 400)
                    validateHeartChoices(session.id, draft.choices, allSteps)
                }
            }
            "extract" -> when (action) {
                "find_evidence" -> {
                    if (draft.sources.isEmpty()) fail("forge_insufficient_sources", 400)
                }
            }
            "blend" -> when (action) {
                "analyze_blend" -> {
                    if (draft.sources.size < 2) fail("forge_insufficient_sources", 400)
                    if (draft.sources.firstOrNull()?.kind != "style") fail("primary_style_required", 400)
                }
                "compose" -> {
                    if (draft.sources.size < 2) fail("forge_insufficient_sources", 400)
                    if (draft.sources.firstOrNull()?.kind != "style") fail("primary_style_required", 400)
                    val analysisStepId = cmd.stepId?.takeIf { it.isNotBlank() }
                        ?: draft.analysisId
                        ?: fail("forge_analysis_required", 400)
                    val analysisRow = requireStepInSession(session.id, analysisStepId, allSteps)
                    val analysisStep = toFullStep(analysisRow)
                    if (analysisRow.kind != "analyze_blend" || !assessOutput(analysisStep).canUseAnalysis) {
                        fail("forge_analysis_not_ready", 409)
                    }
                    verifyAnalysisFreshness(
                        sessionId = session.id,
                        method = "blend",
                        analysisRow = analysisRow,
                        currentAnalysisFp = analysisFp, draft = draft, styles = styles, template = template,
                        allSteps = allSteps,
                    )
                    val analysisOutput = analysisStep.output ?: fail("forge_analysis_not_ready", 409)
                    val (undecided, applicable) = validateBlendDecisions(
                        analysisRow = analysisRow,
                        analysisItems = analysisOutput.items,
                        choices = draft.choices,
                        allSteps = allSteps,
                    )
                    if (undecided.isNotEmpty()) {
                        if (!isPreview) fail("forge_pending_decisions", 409)
                        pending.addAll(undecided)
                    }
                    applicableBlendChoices = applicable
                    verifiedAnalysisStep = analysisRow
                }
            }
            "condense", "generalize" -> when (action) {
                "revise" -> if (draft.sources.isEmpty()) fail("forge_insufficient_sources", 400)
            }
            "branch" -> when (action) {
                "revise" -> {
                    if (draft.sources.isEmpty()) fail("forge_insufficient_sources", 400)
                    if (draft.direction.isBlank() && draft.intent.isBlank()) fail("forge_empty_input", 400)
                }
            }
            "feedback" -> when (action) {
                "derive_task" -> {
                    if (draft.sources.isEmpty()) fail("forge_missing_prose", 400)
                }
                "revise" -> {
                    val hasStyleTarget = draft.sources.isNotEmpty() ||
                        !cmd.stepId.isNullOrBlank() ||
                        !draft.resultId.isNullOrBlank()
                    if (!hasStyleTarget) fail("forge_insufficient_sources", 400)
                    val hasFeedback = draft.hasFeedback()
                    if (!hasFeedback) fail("forge_empty_feedback", 400)
                }
            }
            "compare" -> when (action) {
                "compare" -> if (draft.sources.size < 2) fail("forge_insufficient_sources", 400)
                in UNIVERSAL_WRITE_ACTIONS -> if (draft.sources.size < 2) fail("forge_insufficient_sources", 400)
            }
            "temper" -> when (action) {
                "generate_tasks" -> {
                    if (draft.sources.isEmpty() && draft.resultId == null) fail("forge_insufficient_sources", 400)
                }
                "diagnose" -> {
                    val diagnoseCandidateId = when {
                        !cmd.stepId.isNullOrBlank() -> {
                            val explicit = requireStepInSession(session.id, cmd.stepId, allSteps)
                            if (!isUsableReference(explicit)) fail("forge_step_not_ready", 409)
                            when {
                                decodeStepOutput(explicit.outputBlobId)?.output?.style != null -> explicit.id
                                explicit.kind == "diagnose" -> decodeStepInput(explicit.inputBlobId)?.parentId
                                else -> fail("forge_step_has_no_style", 400)
                            }
                        }
                        else -> draft.resultId?.takeIf { it.isNotBlank() }
                    }
                    val diagnoseTargetStyle = if (diagnoseCandidateId != null) {
                        allSteps.firstOrNull { it.id == diagnoseCandidateId && it.status in RESULT_STATUSES }
                            ?.let { decodeStepOutput(it.outputBlobId)?.output?.style }
                    } else {
                        styles.firstOrNull()
                    }
                    if (cmd.stepIds.isNotEmpty()) {
                        val selected = ArrayList<DistillSessionStepEntity>(cmd.stepIds.size)
                        for (wid in cmd.stepIds.distinct()) {
                            val wRow = requireStepInSession(session.id, wid, allSteps)
                            val wOut = decodeStepOutput(wRow.outputBlobId)?.output
                            if (!isCleanDoneWrite(wRow, wOut)) fail("forge_incomplete_writes", 400)
                            val wInput = decodeStepInput(wRow.inputBlobId) ?: fail("forge_analysis_stale", 409)
                            val wCtx = resolveStepContext(session.id, wRow, wInput, allSteps)
                                ?: fail("forge_analysis_stale", 409)
                            if (!matchesWritingContext(
                                    draft = draft,
                                    wInput = wInput,
                                    wCtx = wCtx,
                                    targetCandidateId = diagnoseCandidateId,
                                    targetStyle = diagnoseTargetStyle,
                                    requireSameStyle = true,
                                )
                            ) {
                                fail("forge_analysis_stale", 409)
                            }
                            selected.add(wRow)
                        }
                        verifiedWriteRows = selected
                    } else {
                        val requestedTaskSet = cmd.taskIds.filter { it.isNotBlank() }.toSet()
                        var sawCleanWriteForScope = false
                        val latestMatchingByTask = LinkedHashMap<String, DistillSessionStepEntity>()
                        for (wRow in allSteps.sortedWith(STEP_ORDER)) {
                            if (wRow.kind != "write" || wRow.status != StepStatus.DONE) continue
                            val wOut = decodeStepOutput(wRow.outputBlobId)?.output
                            if (!isCleanDoneWrite(wRow, wOut)) continue
                            val wInput = decodeStepInput(wRow.inputBlobId) ?: continue
                            val tid = wInput.taskId ?: continue
                            if (requestedTaskSet.isNotEmpty() && tid !in requestedTaskSet) continue
                            sawCleanWriteForScope = true
                            val wCtx = resolveStepContext(session.id, wRow, wInput, allSteps) ?: continue
                            if (!matchesWritingContext(
                                    draft = draft,
                                    wInput = wInput,
                                    wCtx = wCtx,
                                    targetCandidateId = diagnoseCandidateId,
                                    targetStyle = diagnoseTargetStyle,
                                    requireSameStyle = true,
                                )
                            ) continue
                            latestMatchingByTask[tid] = wRow
                        }
                        if (latestMatchingByTask.isEmpty()) {
                            if (sawCleanWriteForScope) fail("forge_analysis_stale", 409)
                            fail("forge_no_writes_to_diagnose", 400)
                        }
                        verifiedWriteRows = latestMatchingByTask.values.toList()
                    }
                }
                "revise_and_retest" -> {
                    if (cmd.itemIds.isEmpty() && cmd.taskIds.isEmpty()) fail("forge_empty_selection", 400)
                    if (cmd.itemIds.isNotEmpty()) {
                        val analysisStepId = cmd.stepId?.takeIf { it.isNotBlank() }
                            ?: draft.analysisId
                            ?: fail("forge_analysis_required", 400)
                        val analysisRow = requireStepInSession(session.id, analysisStepId, allSteps)
                        val assessment = assessOutput(toFullStep(analysisRow))
                        if (analysisRow.kind != "diagnose" || !assessment.canUseAnalysis) {
                            fail("forge_analysis_not_ready", 409)
                        }
                        verifyAnalysisFreshness(
                            sessionId = session.id,
                            method = "temper",
                            analysisRow = analysisRow,
                            currentAnalysisFp = analysisFp, draft = draft, styles = styles, template = template,
                            allSteps = allSteps,
                        )
                        val validFindingIds = assessment.usableItemIds.toSet()
                        if (cmd.itemIds.distinct().size != cmd.itemIds.size ||
                            cmd.itemIds.any { it.isBlank() || it !in validFindingIds }
                        ) {
                            fail("forge_invalid_item_id", 400)
                        }
                        verifiedAnalysisStep = analysisRow
                        if (cmd.taskIds.isNotEmpty()) {
                            verifiedWriteRows = bindRetestBaselineWrites(
                                sessionId = session.id,
                                draft = draft,
                                taskIds = cmd.taskIds,
                                baselineDiagnoseRow = analysisRow,
                                targetCandidateId = decodeStepInput(analysisRow.inputBlobId)?.parentId
                                    ?: draft.resultId?.takeIf { it.isNotBlank() },
                                targetStyle = resultStepStyle ?: styles.firstOrNull(),
                                requireSameStyle = false,
                                allSteps = allSteps,
                            )
                        }
                    } else {
                        // 仅复测：强制绑定实际写作上下文、原题和写作身份，模型核实交由 planner。
                        var baselineDiagnoseRow: DistillSessionStepEntity? = null
                        var retestTargetCandidateId: String? = null
                        if (!cmd.stepId.isNullOrBlank()) {
                            val explicit = requireStepInSession(session.id, cmd.stepId, allSteps)
                            if (!isUsableReference(explicit)) fail("forge_step_not_ready", 409)
                            when {
                                explicit.kind == "diagnose" -> {
                                    verifyAnalysisFreshness(
                                        sessionId = session.id,
                                        method = "temper",
                                        analysisRow = explicit,
                                        currentAnalysisFp = analysisFp, draft = draft, styles = styles, template = template,
                                        allSteps = allSteps,
                                    )
                                    baselineDiagnoseRow = explicit
                                    verifiedAnalysisStep = explicit
                                    retestTargetCandidateId = decodeStepInput(explicit.inputBlobId)?.parentId
                                        ?: draft.resultId?.takeIf { it.isNotBlank() }
                                }
                                decodeStepOutput(explicit.outputBlobId)?.output?.style != null -> {
                                    retestTargetCandidateId = explicit.id
                                    baselineDiagnoseRow = draft.analysisId?.takeIf { it.isNotBlank() }?.let { aid ->
                                        allSteps.firstOrNull { it.id == aid && it.kind == "diagnose" && isUsableReference(it) }
                                    }
                                }
                                else -> fail("forge_step_has_no_style", 400)
                            }
                        } else {
                            retestTargetCandidateId = draft.resultId?.takeIf { it.isNotBlank() }
                            baselineDiagnoseRow = draft.analysisId?.takeIf { it.isNotBlank() }?.let { aid ->
                                allSteps.firstOrNull { it.id == aid && it.kind == "diagnose" && isUsableReference(it) }
                            }
                        }
                        val retestTargetStyle = if (retestTargetCandidateId != null) {
                            allSteps.firstOrNull { it.id == retestTargetCandidateId && it.status in RESULT_STATUSES }
                                ?.let { decodeStepOutput(it.outputBlobId)?.output?.style }
                        } else {
                            styles.firstOrNull()
                        }
                        verifiedWriteRows = bindRetestBaselineWrites(
                            sessionId = session.id,
                            draft = draft,
                            taskIds = cmd.taskIds,
                            baselineDiagnoseRow = baselineDiagnoseRow,
                            targetCandidateId = retestTargetCandidateId,
                            targetStyle = retestTargetStyle,
                            requireSameStyle = retestTargetCandidateId == null,
                            allSteps = allSteps,
                        )
                    }
                }
            }
        }

        if (action in UNIVERSAL_WRITE_ACTIONS) {
            when (action) {
                "write_original" -> {
                    if (styles.isEmpty() && candOriginal == null) fail("forge_step_has_no_original", 400)
                }
                else -> {
                    if (candidateStyle == null && styles.isEmpty()) fail("forge_step_has_no_style", 400)
                }
            }
        }

        val engineDraft = draft.let { d ->
            val withNormalizedSources = if (action != "find_evidence") {
                d.copy(sources = stripPreSlicedMaterialRanges(d.sources))
            } else {
                d
            }
            if (method == "blend" && action == "compose" && applicableBlendChoices != null) {
                withNormalizedSources.copy(choices = applicableBlendChoices)
            } else {
                withNormalizedSources
            }
        }

        val history = buildHistory(
            method = method,
            action = action,
            draft = draft,
            cmd = cmd,
            allSteps = allSteps,
            verifiedAnalysisStep = verifiedAnalysisStep,
            verifiedWriteRows = verifiedWriteRows,
        )
        val writeInputs = if (method == "temper") {
            buildWriteInputs(session.id, history, allSteps)
        } else {
            emptyMap()
        }
        val ctx = ForgeContext(
            method = method,
            draft = engineDraft,
            command = cmd,
            styles = styles,
            template = template,
            history = history,
            writeInputs = writeInputs,
        )

        // 明确没有分歧时直接保留核实过的主稿，不为一次原样复制请求模型。
        val unchangedPrimary = if (method == "blend" && action == "compose" &&
            history.any { it.id == verifiedAnalysisStep?.id && assessOutput(it).canConcludeEmpty }
        ) styles.firstOrNull() else null
        if (pending.isNotEmpty() || unchangedPrimary != null) {
            val reusable = if (unchangedPrimary == null) 0 else 1
            val hash = if (unchangedPrimary != null) {
                sha256(listOf(method, action, verifiedAnalysisStep?.id.orEmpty(), analysisFp, sha256(unchangedPrimary)))
            } else computePreviewHash(method, action, emptyList(), emptyList(), 0, pending)
            return PreparedPlan(
                context = ctx,
                requests = emptyList(),
                preview = ForgePreview(
                    previewHash = hash,
                    count = 0,
                    reusable = reusable,
                    requests = emptyList(),
                    models = emptyList(),
                    pending = pending,
                ),
                analysisStepId = verifiedAnalysisStep?.id,
                contentFingerprint = contentFp,
                analysisFingerprint = analysisFp,
                unchangedPrimary = unchangedPrimary,
            )
        }

        val plan = try {
            planner.plan(ctx)
        } catch (error: ForgeFailure) {
            throw error
        } catch (error: TrialFailure) {
            throw mapFailure(error)
        }

        val frozenCtx = ctx.copy(
            followUps = plan.followUps,
            reusedWriteIds = if (method == "temper" && action == "write") plan.reusedWriteIds else null,
        )
        val previewInputs = plan.requests.map(::toPreviewInput)
        val hash = computePreviewHash(
            method = method,
            action = action,
            requests = plan.requests,
            followUps = plan.followUps,
            reusable = plan.reusable,
            pending = pending,
        )

        return PreparedPlan(
            context = frozenCtx,
            requests = plan.requests,
            preview = ForgePreview(
                previewHash = hash,
                count = plan.maxCount,
                reusable = plan.reusable,
                requests = previewInputs,
                models = plan.models,
                pending = pending,
            ),
            analysisStepId = verifiedAnalysisStep?.id,
            contentFingerprint = contentFp,
            analysisFingerprint = analysisFp,
        )
    }

    private suspend fun validateHeartChoices(
        sessionId: String,
        choices: List<ForgeChoice>,
        allSteps: List<DistillSessionStepEntity>,
    ) {
        if (choices.isEmpty()) return
        val byId = allSteps.associateBy { it.id }
        val piecesByStep = HashMap<String, Set<String>>()
        val seen = HashSet<Pair<String, String>>(choices.size)
        for (choice in choices) {
            val kind = choice.choice.trim()
            if (kind !in VALID_HEART_CHOICES && !(kind.isEmpty() && choice.comment.isNotBlank())) {
                fail("forge_invalid_choice", 400)
            }
            val stepId = choice.stepId?.takeIf { it.isNotBlank() } ?: fail("forge_invalid_choice", 400)
            if (!seen.add(stepId to choice.id)) fail("forge_duplicate_choice", 400)
            val row = byId[stepId]?.takeIf { it.sessionId == sessionId } ?: fail("forge_step_not_found", 404)
            if (row.kind != "explore" || (row.status != StepStatus.DONE && row.status != StepStatus.PARTIAL)) {
                fail("forge_invalid_choice", 400)
            }
            val pieceIds = piecesByStep.getOrPut(stepId) {
                decodeStepOutput(row.outputBlobId)?.output?.pieces.orEmpty().mapTo(HashSet()) { it.id }
            }
            if (choice.id !in pieceIds) fail("forge_invalid_choice", 400)
        }
    }

    /** 校验合炼裁决 ID 与完备性，返回尚未表态的重大冲突 ID 列表及仅归属本轮分析的有效选择。 */
    private fun validateBlendDecisions(
        analysisRow: DistillSessionStepEntity,
        analysisItems: List<ForgeItem>,
        choices: List<ForgeChoice>,
        allSteps: List<DistillSessionStepEntity>,
    ): Pair<List<String>, List<ForgeChoice>> {
        val allItemIds = analysisItems.mapTo(HashSet()) { it.id }
        if (allItemIds.size != analysisItems.size) fail("forge_analysis_not_ready", 409)
        val hasOtherAnalysis = allSteps.any {
            it.kind == "analyze_blend" &&
                it.id != analysisRow.id &&
                (it.status == StepStatus.DONE || it.status == StepStatus.PARTIAL)
        }
        val applicable = choices.filter { choice ->
            when {
                choice.stepId != null -> choice.stepId == analysisRow.id
                // 存在多轮分析时，不带 stepId 的旧选择不得自动迁移到新分析。
                else -> !hasOtherAnalysis
            }
        }
        val decided = LinkedHashMap<String, ForgeChoice>()
        for (choice in applicable) {
            if (choice.id !in allItemIds) fail("forge_invalid_choice", 400)
            if (choice.choice !in VALID_BLEND_CHOICES) fail("forge_invalid_choice", 400)
            if (choice.choice == "custom" && choice.comment.isBlank()) fail("forge_invalid_choice", 400)
            if (decided.containsKey(choice.id)) fail("forge_duplicate_choice", 400)
            decided[choice.id] = choice
        }
        val undecided = analysisItems
            .filter { it.kind == "major" }
            .map { it.id }
            .filter { it !in decided }
        return undecided to decided.values.toList()
    }

    suspend fun analysisFreshness(id: String, cmd: ForgeCommand): ForgeFreshness = withTx {
        requireMatchingGeneration(cmd)
        val session = requireSession(id, allowDeleted = false)
        if (session.revision != cmd.baseRevision) fail("forge_revision_conflict", 409)
        val draft = readDraft(session)
        val rows = dao.sessionSteps(id)
        val step = requireStepInSession(id, cmd.stepId ?: draft.analysisId ?: fail("forge_analysis_required"), rows)
        val kind = when (session.method) {
            "blend" -> "analyze_blend"
            "temper" -> "diagnose"
            else -> fail("forge_invalid_method")
        }
        if (step.kind != kind || !assessOutput(toFullStep(step)).canUseAnalysis) {
            return@withTx ForgeFreshness(false, "analysis")
        }
        try {
            val result = draft.resultId?.let { rid ->
                rows.firstOrNull { it.id == rid && isUsableReference(it) }
                    ?.let { decodeStepOutput(it.outputBlobId)?.output?.style }
            }
            val allowMissing = session.method == "temper" && result != null
            verifySourceReferences(draft.sources, rows, allowMissingMotherStyle = allowMissing)
            val styles = resolveStyles(draft.sources, rows, allowMissing, draft.resultId?.let { resolveCandidateOriginal(it, rows) })
            val template = resolveTemplate(draft.templateId)
            val fp = resolvedAnalysisFingerprint(session.method, draft, styles, template, result)
            analysisBasis(id, session.method, step, fp, draft, styles, template, rows)
        } catch (error: ForgeFailure) {
            val reason = when (error.code) {
                "forge_range_mismatch", "forge_range_unauthorized", "forge_invalid_range",
                DistillErrorCodes.RANGES_NEED_REVIEW -> "range"
                "lock_out_of_sync" -> "lock"
                else -> "source"
            }
            ForgeFreshness(false, reason)
        }
    }

    private suspend fun verifyAnalysisFreshness(
        sessionId: String,
        method: String,
        analysisRow: DistillSessionStepEntity,
        currentAnalysisFp: String,
        draft: ForgeDraft,
        styles: List<ForgeStyle>,
        template: DistillTemplate,
        allSteps: List<DistillSessionStepEntity>,
    ) {
        val check = analysisBasis(sessionId, method, analysisRow, currentAnalysisFp, draft, styles, template, allSteps)
        if (!check.fresh) fail("forge_analysis_stale", 409)
    }

    private suspend fun analysisBasis(
        sessionId: String,
        method: String,
        row: DistillSessionStepEntity,
        currentFp: String,
        draft: ForgeDraft,
        styles: List<ForgeStyle>,
        template: DistillTemplate,
        allSteps: List<DistillSessionStepEntity>,
    ): ForgeFreshness {
        val input = decodeStepInput(row.inputBlobId) ?: return ForgeFreshness(false, "analysis")
        val old = resolveStepContext(sessionId, row, input, allSteps)
            ?: return if (input.analysisFingerprint == currentFp) ForgeFreshness(true) else ForgeFreshness(false, "analysis")
        val previous = old.draft
        if (old.method != method) return ForgeFreshness(false, "analysis")
        if (previous.marks != draft.marks) return ForgeFreshness(false, "lock")
        val currentSources = stripPreSlicedMaterialRanges(draft.sources)
        val count = if (method == "temper") 1 else previous.sources.size
        if (method == "blend" && (previous.sources.size != currentSources.size ||
                old.styles.size != count || styles.size != count)
        ) return ForgeFreshness(false, "source")
        if (method == "blend") {
            if (previous.keep.trim() != draft.keep.trim() || previous.direction.trim() != draft.direction.trim()) {
                return ForgeFreshness(false, "direction")
            }
            if (count == 0) return ForgeFreshness(false, "source")
        }
        for (index in 0 until count) {
            val before = previous.sources.getOrNull(index)
            val after = currentSources.getOrNull(index)
            if (before?.ranges != after?.ranges || before?.blockIds?.toSet() != after?.blockIds?.toSet()) {
                return ForgeFreshness(false, "range")
            }
            if (before?.copy(revision = 0, name = "", text = "", blockIds = null) !=
                after?.copy(revision = 0, name = "", text = "", blockIds = null)
            ) {
                return ForgeFreshness(false, "source")
            }
            if (method == "temper" && input.parentId != null) continue
            val oldStyle = old.styles.getOrNull(index) ?: return ForgeFreshness(false, "source")
            val newStyle = styles.getOrNull(index) ?: return ForgeFreshness(false, "source")
            if (oldStyle.styleId != newStyle.styleId || oldStyle.versionId != newStyle.versionId) {
                return ForgeFreshness(false, "source")
            }
            val left = ForgeReviewSupport.resolveAuthorizedSlices(index + 1, before ?: ForgeSource(), oldStyle)
            val right = ForgeReviewSupport.resolveAuthorizedSlices(index + 1, after ?: ForgeSource(), newStyle)
            if (left.isEmpty() != right.isEmpty()) return ForgeFreshness(false, "range")
            if (index == 0 && method == "blend") {
                val ids = left.mapTo(HashSet()) { it.blockId }
                if (ids.isEmpty() && old.template.enabledBlocks() != template.enabledBlocks()) {
                    return ForgeFreshness(false, "template")
                }
                if (oldStyle.format != newStyle.format) return ForgeFreshness(false, "template")
                val oldFormats = oldStyle.blocks.associate { it.id to it.formatOverride }
                val changed = newStyle.blocks.firstOrNull { it.id in ids && it.formatOverride != oldFormats[it.id] }
                if (changed != null) return ForgeFreshness(false, "template", changed.id)
            }
            if (left != right) {
                val pos = left.indices.firstOrNull { left[it] != right.getOrNull(it) } ?: left.size
                return ForgeFreshness(false, "content", right.getOrNull(pos)?.blockId ?: left.getOrNull(pos)?.blockId)
            }
        }
        if (method == "temper") {
            if (previous.identity != draft.identity || previous.assistantId != draft.assistantId) {
                return ForgeFreshness(false, "identity")
            }
            // 诊断可以点名评一份没设为当前结果的稿，这里只看用户后来有没有换过选中的稿。
            if (previous.resultId != draft.resultId) return ForgeFreshness(false, "source")
            if (input.parentId != null) {
                val candidate = allSteps.firstOrNull { it.id == input.parentId && isUsableReference(it) }
                    ?.let { decodeStepOutput(it.outputBlobId)?.output?.style }
                    ?: return ForgeFreshness(false, "source")
                val before = ForgeReview.resolveTemperAuthorizedSlices(
                    input.original ?: candidate, previous.sources.firstOrNull(), false, old.styles.firstOrNull(),
                )
                val after = ForgeReview.resolveTemperAuthorizedSlices(
                    candidate, currentSources.firstOrNull(), false, styles.firstOrNull(),
                )
                if (before != after) return ForgeFreshness(false, "range")
            }
            val pieces = input.request?.parts.orEmpty().filter { it.sample == "piece" }
            if (pieces.isEmpty() && input.analysisFingerprint != currentFp) return ForgeFreshness(false, "analysis")
            val tasks = draft.tasks.filterNot { it.deleted }.associateBy { it.id }
            val originalTasks = previous.tasks.associateBy { it.id }
            for (piece in pieces) {
                val id = piece.blockId
                val a = originalTasks[id]
                val b = tasks[id]
                if (a == null || b == null || !sameTaskContent(a, b) || a.focus != b.focus || a.title != b.title) {
                    return ForgeFreshness(false, "task", taskId = id)
                }
                val write = allSteps.firstOrNull { it.id == piece.stepId && it.kind == "write" && it.status == StepStatus.DONE }
                if (write == null || decodeStepOutput(write.outputBlobId)?.output?.text != piece.quote) {
                    return ForgeFreshness(false, "task", taskId = id)
                }
            }
        }
        return ForgeFreshness(true)
    }

    private fun sameTaskContent(a: DistillTrialTask, b: DistillTrialTask): Boolean =
        a.id == b.id && a.mode == b.mode && a.prompt == b.prompt && a.material == b.material

    private fun isCleanDoneWrite(row: DistillSessionStepEntity, output: ForgeOutput?): Boolean =
        row.kind == "write" &&
            row.status == StepStatus.DONE &&
            row.errorCode == null &&
            output != null &&
            output.text.isNotBlank() &&
            !output.partial &&
            !output.receipt.isVerifiedIncomplete

    private fun matchesWritingContext(
        draft: ForgeDraft,
        wInput: StepInputPayload,
        wCtx: ForgeContext,
        targetCandidateId: String?,
        targetStyle: ForgeStyle?,
        requireSameStyle: Boolean,
    ): Boolean {
        val wTaskId = wInput.taskId ?: return false
        val currentTask = draft.tasks.firstOrNull { !it.deleted && it.id == wTaskId } ?: return false
        val frozenTask = wInput.request?.question?.task
            ?: wCtx.draft.tasks.firstOrNull { it.id == wTaskId }
            ?: return false
        if (!sameTaskContent(frozenTask, currentTask)) return false
        if (wCtx.draft.identity != draft.identity) return false
        val wAssistantId = (wInput.request?.conditions?.assistantId ?: wCtx.draft.assistantId)?.takeIf { it.isNotBlank() }
        val currentAssistantId = draft.assistantId?.takeIf { it.isNotBlank() }
        if (wAssistantId != currentAssistantId) return false
        if (requireSameStyle) {
            val wParentId = wInput.parentId?.takeIf { it.isNotBlank() }
            if (targetCandidateId != null) {
                if (wParentId != targetCandidateId) return false
            } else {
                if (wParentId != null) return false
                val wTarget = wInput.request?.target
                if (wTarget != null && targetStyle != null) {
                    val curRendered = targetStyle.rendered.ifBlank { renderStyleText(targetStyle.blocks, targetStyle.format) }
                    if (wTarget.rendered != curRendered || wTarget.format != targetStyle.format) return false
                }
            }
        }
        return true
    }

    private suspend fun bindRetestBaselineWrites(
        sessionId: String,
        draft: ForgeDraft,
        taskIds: List<String>,
        baselineDiagnoseRow: DistillSessionStepEntity?,
        targetCandidateId: String?,
        targetStyle: ForgeStyle?,
        requireSameStyle: Boolean,
        allSteps: List<DistillSessionStepEntity>,
    ): List<DistillSessionStepEntity> {
        val sortedSteps = allSteps.sortedWith(STEP_ORDER)
        val byId = allSteps.associateBy { it.id }
        val diagnoseWriteIds: Set<String> = if (baselineDiagnoseRow != null) {
            val dInput = decodeStepInput(baselineDiagnoseRow.inputBlobId)
            val dOut = decodeStepOutput(baselineDiagnoseRow.outputBlobId)?.output
            val dCtx = dInput?.let { resolveStepContext(sessionId, baselineDiagnoseRow, it, allSteps) }
            buildSet {
                dCtx?.command?.stepIds?.forEach { if (it.isNotBlank()) add(it) }
                dCtx?.history?.filter { it.kind == "write" }?.forEach { add(it.id) }
                dOut?.items.orEmpty().forEach { item ->
                    item.evidence.forEach { ev -> ev.stepId?.takeIf { it.isNotBlank() }?.let(::add) }
                }
                sortedSteps.filter { it.runId == baselineDiagnoseRow.runId && it.kind == "write" }
                    .forEach { add(it.id) }
            }
        } else {
            emptySet()
        }

        val bound = ArrayList<DistillSessionStepEntity>(taskIds.size)
        for (tid in taskIds.distinct()) {
            val candidates = ArrayList<DistillSessionStepEntity>()
            for (row in sortedSteps) {
                if (row.kind != "write" || row.status != StepStatus.DONE) continue
                val out = decodeStepOutput(row.outputBlobId)?.output
                if (!isCleanDoneWrite(row, out)) continue
                val input = decodeStepInput(row.inputBlobId) ?: continue
                if (input.taskId != tid) continue
                candidates.add(row)
            }
            if (candidates.isEmpty()) fail("forge_retest_baseline_missing", 409)

            val preferred = candidates.lastOrNull { it.id in diagnoseWriteIds }
                ?: if (targetCandidateId != null) {
                    candidates.lastOrNull { decodeStepInput(it.inputBlobId)?.parentId == targetCandidateId }
                } else {
                    candidates.lastOrNull { decodeStepInput(it.inputBlobId)?.parentId.isNullOrBlank() }
                }
                ?: candidates.last()

            val bInput = decodeStepInput(preferred.inputBlobId) ?: fail("forge_analysis_stale", 409)
            val bCtx = resolveStepContext(sessionId, preferred, bInput, allSteps)
                ?: fail("forge_analysis_stale", 409)
            if (!matchesWritingContext(
                    draft = draft,
                    wInput = bInput,
                    wCtx = bCtx,
                    targetCandidateId = targetCandidateId,
                    targetStyle = targetStyle,
                    requireSameStyle = requireSameStyle,
                )
            ) {
                fail("forge_analysis_stale", 409)
            }
            if (targetCandidateId != null && bInput.parentId != targetCandidateId) {
                val candRow = byId[targetCandidateId]
                if (candRow != null && candRow.seq < preferred.seq) {
                    fail("forge_analysis_stale", 409)
                }
            }
            bound.add(preferred)
        }
        return bound
    }

    private suspend fun buildWriteInputs(
        sessionId: String,
        history: List<ForgeStep>,
        allSteps: List<DistillSessionStepEntity>,
    ): Map<String, ForgeContext.WriteInput> {
        val rows = allSteps.associateBy { it.id }
        return buildMap {
            for (step in history) {
                if (step.kind != "write") continue
                val row = rows[step.id] ?: continue
                val input = decodeStepInput(row.inputBlobId) ?: continue
                val request = input.request ?: continue
                val baseline = resolveStepContext(sessionId, row, input, allSteps)?.draft ?: continue
                put(
                    step.id,
                    ForgeContext.WriteInput(
                        conditions = request.conditions ?: continue,
                        question = request.question ?: continue,
                        identity = baseline.identity,
                        assistantId = baseline.assistantId,
                    ),
                )
            }
        }
    }

    private suspend fun isUsableReference(row: DistillSessionStepEntity): Boolean {
        if (row.status == StepStatus.DONE) return true
        if (row.status != StepStatus.PARTIAL) return false
        val assessment = assessOutput(toFullStep(row))
        return assessment.canUseStyle || assessment.canUseAnalysis
    }

    /** 只汇总本记录内可用的关联步骤，试写复用仍须完整完成。 */
    private suspend fun buildHistory(
        method: String,
        action: String,
        draft: ForgeDraft,
        cmd: ForgeCommand,
        allSteps: List<DistillSessionStepEntity>,
        verifiedAnalysisStep: DistillSessionStepEntity?,
        verifiedWriteRows: List<DistillSessionStepEntity>? = null,
    ): List<ForgeStep> {
        val selected = LinkedHashMap<String, DistillSessionStepEntity>()
        val byId = allSteps.associateBy { it.id }

        suspend fun includeIfUsable(stepId: String?) {
            val row = stepId?.let { byId[it] } ?: return
            if (isUsableReference(row)) selected[row.id] = row
        }

        includeIfUsable(cmd.stepId)
        cmd.stepIds.forEach { includeIfUsable(it) }
        includeIfUsable(draft.resultId)
        includeIfUsable(draft.analysisId)
        verifiedAnalysisStep?.let {
            selected[it.id] = it
            includeIfUsable(decodeStepInput(it.inputBlobId)?.parentId)
        }

        when (method) {
            "heart" -> {
                allSteps.asSequence()
                    .filter { it.kind == "explore" && (it.status == StepStatus.DONE || it.status == StepStatus.PARTIAL) }
                    .sortedWith(STEP_ORDER)
                    .forEach { selected[it.id] = it }
            }
            "blend" -> {
                includeLatestDoneByKind(allSteps, "extract_prose", selected)
            }
            "temper" -> {
                if (action == "diagnose" || action == "revise_and_retest") {
                    if (verifiedWriteRows != null) {
                        verifiedWriteRows.forEach { row ->
                            selected[row.id] = row
                            includeIfUsable(decodeStepInput(row.inputBlobId)?.parentId)
                        }
                    } else {
                        if (verifiedAnalysisStep != null) {
                            allSteps.asSequence()
                                .filter { it.runId == verifiedAnalysisStep.runId && it.kind == "write" && it.status == StepStatus.DONE }
                                .sortedWith(STEP_ORDER)
                                .forEach { selected[it.id] = it }
                        }
                        includeLatestDoneByKind(allSteps, "write", selected)
                    }
                }
            }
        }

        if (action in UNIVERSAL_WRITE_ACTIONS) {
            includeLatestDoneByKind(allSteps, "write", selected)
        }

        return selected.values
            .sortedWith(STEP_ORDER)
            .map { toFullStep(it) }
    }

    private fun includeLatestDoneByKind(
        allSteps: List<DistillSessionStepEntity>,
        kind: String,
        selected: LinkedHashMap<String, DistillSessionStepEntity>,
    ) {
        val latest = LinkedHashMap<String, DistillSessionStepEntity>()
        for (row in allSteps.sortedWith(STEP_ORDER)) {
            if (row.kind != kind || row.status != StepStatus.DONE) continue
            latest[row.unitKey] = row
        }
        latest.values.forEach { selected[it.id] = it }
    }

    // ---- 来源与草稿校验辅助 ----

    private fun isPhysicalMaterialFileName(id: String): Boolean {
        val trimmed = id.trim()
        return trimmed.isEmpty() ||
            trimmed != id ||
            trimmed.contains('/') ||
            trimmed.contains('\\') ||
            trimmed.contains("..") ||
            trimmed.endsWith(".text", ignoreCase = true) ||
            trimmed.endsWith(".orig", ignoreCase = true) ||
            DistillMaterialFiles.isValidName(trimmed)
    }

    private fun stripPreSlicedMaterialRanges(list: List<ForgeSource>): List<ForgeSource> =
        list.map { source ->
            val isPreSlicedNonStyle = source.kind != "style" &&
                source.stepId == null &&
                source.ranges.isNotEmpty() &&
                (!source.materialId.isNullOrBlank() ||
                    (source.kind == "prose" && source.text.isEmpty() && source.styleId.isNotBlank()))
            if (isPreSlicedNonStyle) source.copy(ranges = emptyList()) else source
        }

    private suspend fun resolveCandidateOriginal(
        stepId: String,
        allSteps: List<DistillSessionStepEntity>,
    ): ForgeStyle? {
        val byId = allSteps.associateBy { it.id }
        val visited = HashSet<String>(8)
        var currentId: String? = stepId
        while (currentId != null && visited.add(currentId)) {
            val row = byId[currentId] ?: break
            val input = decodeStepInput(row.inputBlobId) ?: break
            input.original?.let { return it }
            currentId = input.parentId?.takeIf { it.isNotBlank() }
        }
        return null
    }

    private fun validateDraftStructure(
        method: String,
        draft: ForgeDraft,
        allSteps: List<DistillSessionStepEntity>,
    ) {
        val seenTasks = HashSet<String>(draft.tasks.size)
        for (task in draft.tasks) {
            if (task.id.isBlank() || !seenTasks.add(task.id)) fail("forge_invalid_tasks", 400)
            if (task.mode !in VALID_TASK_MODES) fail("forge_invalid_tasks", 400)
        }
        for (source in draft.sources) {
            if (source.kind !in VALID_SOURCE_KINDS) fail("forge_invalid_source", 400)
            if (source.kind == "style" && source.styleId.isBlank() && source.stepId.isNullOrBlank()) {
                fail("forge_invalid_source", 400)
            }
            source.materialId?.let { matId ->
                if (isPhysicalMaterialFileName(matId)) fail("forge_invalid_source", 400)
            }
            for (range in source.ranges) {
                if (range.start < 0 || range.end < range.start) fail("forge_invalid_range", 400)
            }
        }
        for (mark in draft.marks) {
            if (mark.kind !in VALID_MARK_KINDS || mark.blockId.isBlank() || mark.start < 0 || mark.end < mark.start) {
                fail("forge_invalid_mark", 400)
            }
        }
        val stepIds = allSteps.mapTo(HashSet()) { it.id }
        for (choice in draft.choices) {
            if (choice.id.isBlank()) fail("forge_invalid_choice", 400)
            if (choice.stepId != null && choice.stepId !in stepIds) fail("forge_step_not_found", 404)
            when (method) {
                "heart" -> {
                    val kind = choice.choice.trim()
                    if (kind !in VALID_HEART_CHOICES && !(kind.isEmpty() && choice.comment.isNotBlank())) {
                        fail("forge_invalid_choice", 400)
                    }
                }
                "blend" -> if (choice.choice !in VALID_BLEND_CHOICES) fail("forge_invalid_choice", 400)
            }
        }
        if (draft.resultId != null && draft.resultId !in stepIds) fail("forge_step_not_found", 404)
        if (draft.analysisId != null && draft.analysisId !in stepIds) fail("forge_step_not_found", 404)
    }

    private suspend fun verifySourceReferences(
        list: List<ForgeSource>,
        allSteps: List<DistillSessionStepEntity>,
        allowMissingMotherStyle: Boolean = false,
    ) {
        val stepById = allSteps.associateBy { it.id }
        for (source in list) {
            if (source.materialId != null) {
                if (isPhysicalMaterialFileName(source.materialId)) fail("forge_invalid_source", 400)
                dao.getMaterial(source.materialId) ?: fail(DistillErrorCodes.SOURCE_UNAVAILABLE, 404)
            }
            if (source.jobId != null) {
                dao.getJob(source.jobId) ?: fail(DistillErrorCodes.JOB_NOT_FOUND, 404)
            }
            if (source.stepId != null) {
                val step = stepById[source.stepId] ?: fail("forge_step_not_found", 404)
                if (!isUsableReference(step)) fail("forge_step_not_ready", 409)
            }
            if (source.kind == "style" && source.stepId == null && source.styleId.isNotBlank()) {
                val style = dao.getStyle(source.styleId)?.takeIf { it.deletedAt == null }
                if (style == null) {
                    if (!allowMissingMotherStyle) fail(DistillErrorCodes.STYLE_NOT_FOUND, 404)
                    continue
                }
                if (source.versionId != null) {
                    val ver = dao.getVersion(source.versionId)
                    if (ver == null || ver.styleId != style.id) fail("forge_version_not_found", 404)
                }
                if (source.candidateId != null) {
                    val cand = dao.getCandidate(source.candidateId)
                    if (cand == null || cand.styleId != style.id) fail("forge_candidate_not_found", 404)
                }
            }
        }
    }

    private suspend fun resolveStyles(
        list: List<ForgeSource>,
        allSteps: List<DistillSessionStepEntity>,
        allowMissingMother: Boolean,
        fallbackMotherStyle: ForgeStyle? = null,
    ): List<ForgeStyle> {
        val stepById = allSteps.associateBy { it.id }
        var usedFallback = false
        return list.mapNotNull { source ->
            if (source.stepId != null) {
                val step = stepById[source.stepId] ?: fail("forge_step_not_found", 404)
                val base = decodeStepOutput(step.outputBlobId)?.output?.style
                    ?: fail("forge_step_has_no_style", 400)
                val counts = base.blocks.groupingBy { it.id }.eachCount()
                if (source.blockIds?.any { counts[it] != 1 } == true) fail("forge_block_not_authorized", 400)
                val filtered = applySourceBlockFilter(base, source.blockIds)
                if (source.ranges.isNotEmpty() &&
                    ForgeReviewSupport.resolveAuthorizedSlices(1, source, filtered).isEmpty()
                ) fail(DistillErrorCodes.RANGES_NEED_REVIEW, 409)
                filtered
            } else {
                if (source.materialId != null) {
                    if (isPhysicalMaterialFileName(source.materialId)) fail("forge_invalid_source", 400)
                    dao.getMaterial(source.materialId) ?: fail(DistillErrorCodes.SOURCE_UNAVAILABLE, 404)
                }
                try {
                    sources.resolve(source)
                } catch (error: ForgeFailure) {
                    if (allowMissingMother && source.kind == "style" && error.status == 404) {
                        val fb = fallbackMotherStyle?.takeIf {
                            !usedFallback && (source.styleId.isBlank() || it.styleId == null || it.styleId == source.styleId)
                        }
                        if (fb != null) {
                            usedFallback = true
                            fb
                        } else {
                            null
                        }
                    } else {
                        throw error
                    }
                } catch (error: TrialFailure) {
                    val mapped = mapFailure(error)
                    if (allowMissingMother && source.kind == "style" && mapped.status == 404) {
                        val fb = fallbackMotherStyle?.takeIf {
                            !usedFallback && (source.styleId.isBlank() || it.styleId == null || it.styleId == source.styleId)
                        }
                        if (fb != null) {
                            usedFallback = true
                            fb
                        } else {
                            null
                        }
                    } else {
                        throw mapped
                    }
                }
            }
        }
    }

    private fun applySourceBlockFilter(style: ForgeStyle, allowedIds: List<String>?): ForgeStyle {
        if (allowedIds == null) return style
        val allowed = allowedIds.toSet()
        val blocks = style.blocks.map { block ->
            if (block.id in allowed) block else block.copy(enabled = false)
        }
        return style.copy(blocks = blocks, rendered = renderStyleText(blocks, style.format))
    }

    private suspend fun resolveTemplate(templateId: String?): DistillTemplate = try {
        sources.template(templateId)
    } catch (error: ForgeFailure) {
        throw error
    } catch (error: TrialFailure) {
        throw mapFailure(error)
    }

    private suspend fun collectReferencedFilesJson(list: List<ForgeSource>): String {
        val files = LinkedHashSet<String>()
        for (source in list) {
            source.materialId?.let { matId ->
                dao.getMaterial(matId)?.let { mat ->
                    if (DistillMaterialFiles.isValidName(mat.textFile)) files.add(mat.textFile)
                    mat.originalFile?.takeIf(DistillMaterialFiles::isValidName)?.let(files::add)
                }
            }
            source.jobId?.let { jobId ->
                for (js in dao.listJobSources(jobId)) {
                    if (DistillMaterialFiles.isValidName(js.textFile)) files.add(js.textFile)
                }
            }
        }
        return JsonInstant.encodeToString(files.toList())
    }

    private fun autoUpdateDraftOnDone(
        draft: ForgeDraft,
        stepId: String,
        kind: String,
        output: ForgeOutput,
    ): ForgeDraft {
        var next = draft
        if (output.style != null && kind in setOf("compose", "revise", "revise_and_retest")) {
            next = next.copy(resultId = stepId)
        }
        if (kind in setOf("analyze_blend", "compare", "diagnose")) {
            next = next.copy(analysisId = stepId)
        }
        if (kind in setOf("generate_tasks", "derive_task") && output.tasks.isNotEmpty()) {
            val existingIds = next.tasks.mapTo(HashSet()) { it.id }
            val additions = output.tasks.filter { it.id.isNotBlank() && existingIds.add(it.id) }
            if (additions.isNotEmpty()) {
                next = next.copy(tasks = next.tasks + additions)
            }
        }
        return next
    }

    private fun resolveOriginalForRequest(
        method: String,
        request: ForgeRequest,
        ctx: ForgeContext,
    ): ForgeStyle? = when {
        method == "heart" && request.kind in setOf("explore", "compose") -> null
        request.target != null -> request.target
        request.kind in setOf("revise", "compose", "revise_and_retest", "write_original") ->
            ctx.styles.firstOrNull()
        else -> null
    }

    private fun hasUsableOutput(kind: String, output: ForgeOutput, parseOk: Boolean): Boolean {
        if (!parseOk) return false
        return when (kind) {
            "write", "write_original", "rewrite" -> output.text.isNotBlank()
            "explore" -> output.pieces.isNotEmpty()
            "generate_tasks", "derive_task" -> output.tasks.isNotEmpty()
            "compose", "revise", "revise_and_retest" -> output.style != null
            else -> true
        }
    }

    private fun hasSubstantiveInput(draft: ForgeDraft): Boolean =
        draft.title.isNotBlank() ||
            draft.intent.isNotBlank() ||
            draft.direction.isNotBlank() ||
            draft.keep.isNotBlank() ||
            draft.feedback.isNotBlank() ||
            draft.sources.isNotEmpty() ||
            draft.tasks.isNotEmpty() ||
            draft.marks.isNotEmpty() ||
            draft.choices.isNotEmpty()

    private fun resolveSessionTitle(draft: ForgeDraft): String =
        draft.title.trim().ifBlank {
            sequenceOf(
                draft.sources.firstOrNull()?.name, draft.intent, draft.direction, draft.feedback, draft.keep,
                draft.tasks.firstOrNull()?.title, draft.tasks.firstOrNull()?.prompt, draft.sources.firstOrNull()?.text,
            ).filterNotNull().firstOrNull { it.isNotBlank() }
                ?.trimStart()?.lineSequence()?.firstOrNull()?.take(40).orEmpty()
        }

    private fun renderStyleText(blocks: List<DistillBlock>, format: DistillOutputFormat): String =
        DistillFormatRenderer.renderAssistantPreview(
            blocks = blocks.map { it.toFormatInput() },
            outputFormat = format,
        ).combinedText

    private fun toPreviewInput(req: ForgeRequest): DistillTrialInput {
        val msgs = if (req.messages.isNotEmpty()) {
            req.messages
        } else {
            buildList {
                if (req.system.isNotBlank()) add(DistillTrialMessage("system", req.system))
                if (req.user.isNotBlank()) add(DistillTrialMessage("user", req.user))
            }
        }
        return DistillTrialInput(
            questionId = req.taskId ?: req.unitKey,
            system = req.system,
            user = req.user,
            messages = msgs,
        )
    }

    private fun computePreviewHash(
        method: String,
        action: String,
        requests: List<ForgeRequest>,
        followUps: List<ForgeContext.FollowUp>,
        reusable: Int,
        pending: List<String>,
    ): String = sha256(
        PreviewHashBasis(
            method = method,
            action = action,
            requests = requests.map {
                PreviewRequestBasis(
                    kind = it.kind,
                    unitKey = it.unitKey,
                    system = it.system,
                    user = it.user,
                    messages = it.messages,
                    conditions = it.conditions,
                    taskId = it.taskId,
                    source = it.source,
                    parentId = it.parentId,
                )
            },
            followUps = followUps,
            reusable = reusable,
            pending = pending,
        )
    )

    private fun contentFingerprint(method: String, draft: ForgeDraft): String = sha256(
        ContentFingerprintBasis(
            method = method,
            intent = draft.intent,
            direction = draft.direction,
            keep = draft.keep,
            feedback = draft.feedback,
            sources = draft.sources,
            choices = draft.choices,
            marks = draft.marks,
            tasks = draft.tasks,
            templateId = draft.templateId,
            assistantId = draft.assistantId,
            identity = draft.identity,
            resultId = draft.resultId,
        )
    )

    private fun resolvedAnalysisFingerprint(
        method: String,
        draft: ForgeDraft,
        styles: List<ForgeStyle>,
        template: DistillTemplate,
        resultStyle: ForgeStyle? = null,
    ): String {
        val effectiveStyles = if (method == "temper" && !draft.resultId.isNullOrBlank() && resultStyle != null) {
            listOf(resultStyle)
        } else {
            styles
        }
        return sha256(
            ResolvedAnalysisFingerprintBasis(
                method = method,
                sources = if (method == "temper" && !draft.resultId.isNullOrBlank()) emptyList() else draft.sources,
                styles = effectiveStyles,
                template = template,
                marks = draft.marks,
                keep = draft.keep,
                direction = draft.direction,
                tasks = if (method == "temper") draft.tasks else emptyList(),
                resultId = if (method == "temper") draft.resultId else null,
                identity = if (method == "temper") draft.identity else "",
                assistantId = if (method == "temper") draft.assistantId else null,
            )
        )
    }

    private fun commandFingerprint(
        id: String?,
        verb: String,
        runId: String?,
        cmd: ForgeCommand,
    ): String = sha256(CommandFingerprintBasis(id, verb, runId, cmd))

    private inline fun <reified T> sha256(value: T): String =
        DistillEntityCodec.sha256Hex(JsonInstant.encodeBuffered(serializer<T>(), value))

    private suspend fun isDraftUnchangedForRun(
        session: DistillSessionEntity,
        latestDraft: ForgeDraft,
        runId: String,
        anchorBaseRevision: Long,
        frozen: ForgeContext,
        anchorFingerprint: String,
    ): Boolean {
        // 改文风库不会增加会话版本。运行中母稿换过正文时，只保留这次回包，不能自动切稿或续发。
        for ((index, source) in frozen.draft.sources.withIndex()) {
            if (source.kind != "style" || source.stepId != null || source.versionId != null ||
                source.candidateId != null || source.styleId.isBlank()
            ) continue
            val baseline = frozen.styles.getOrNull(index) ?: continue
            if (baseline.styleId != source.styleId) continue
            // 母稿不在文风库里不等于正文变过，独立成稿本来就能脱离母稿继续用。
            val row = dao.getStyle(source.styleId)?.takeIf { it.deletedAt == null } ?: continue
            if (row.revision == baseline.revision) continue
            val current = try {
                sources.resolve(source)
            } catch (_: ForgeFailure) {
                return false
            } catch (_: TrialFailure) {
                return false
            }
            if (current.format != baseline.format || current.blocks.size != baseline.blocks.size ||
                current.blocks.indices.any { current.blocks[it].toFormatInput() != baseline.blocks[it].toFormatInput() }
            ) return false
        }
        if (session.revision == anchorBaseRevision) return true
        if (latestDraft.analysisId != frozen.draft.analysisId &&
            latestDraft.analysisId?.let { dao.sessionStep(it) }?.let {
                it.sessionId == session.id && it.runId == runId
            } != true
        ) return false
        val normalizedResultId = if (
            latestDraft.resultId != null &&
            dao.sessionStep(latestDraft.resultId)?.let { it.sessionId == session.id && it.runId == runId } == true
        ) {
            frozen.draft.resultId
        } else {
            latestDraft.resultId
        }
        return contentFingerprint(session.method, latestDraft.copy(resultId = normalizedResultId)) == anchorFingerprint
    }

    private fun disambiguateUnitKey(rawKey: String, used: MutableSet<String>, index: Int): String {
        val base = rawKey.ifBlank { "u${index + 1}" }
        if (used.add(base)) return base
        val hashPos = base.lastIndexOf(":h")
        var suffix = 2
        while (true) {
            val candidate = if (hashPos > 0) {
                "${base.substring(0, hashPos)}#$suffix${base.substring(hashPos)}"
            } else {
                "$base#$suffix"
            }
            if (used.add(candidate)) return candidate
            suffix++
        }
    }

    private fun transportOf(request: ForgeRequest, nonStream: Boolean): DistillTransportMode {
        val model = request.conditions?.model
        return when {
            model?.providerType == "antigravity_cli" -> DistillTransportMode.AGY_STREAM
            nonStream || model?.streamOverride == false -> DistillTransportMode.API_NON_STREAM
            else -> DistillTransportMode.API_STREAM
        }
    }

    // ---- 存储读写、所有权与幂等辅助 ----

    private fun requireId(id: String?): String =
        id?.takeIf { it.isNotBlank() } ?: fail("forge_session_not_found", 404)

    private fun requireMatchingGeneration(cmd: ForgeCommand): String {
        val generation = currentRestoreGeneration()
        if (cmd.restoreGeneration != generation) {
            fail(DistillErrorCodes.RESTORE_GENERATION_CHANGED, 409)
        }
        return generation
    }

    private suspend fun requireSession(id: String, allowDeleted: Boolean): DistillSessionEntity {
        val row = dao.session(id) ?: fail("forge_session_not_found", 404)
        if (!allowDeleted && row.deletedAt != null) fail("forge_session_not_found", 404)
        return row
    }

    private suspend fun requireStepInSession(
        sessionId: String,
        stepId: String,
        preloaded: List<DistillSessionStepEntity>? = null,
    ): DistillSessionStepEntity {
        val row = if (preloaded != null) {
            preloaded.firstOrNull { it.id == stepId }
        } else {
            dao.sessionStep(stepId)
        }
        if (row == null || row.sessionId != sessionId) fail("forge_step_not_found", 404)
        return row
    }

    private fun requireIdleSession(session: DistillSessionEntity, allSteps: List<DistillSessionStepEntity>) {
        val activeRunId = session.activeRunId ?: return
        val hasActiveSteps = allSteps.any { it.runId == activeRunId && it.status in StepStatus.ACTIVE }
        if (hasActiveSteps || activeRuns[session.id]?.runId == activeRunId) {
            fail("forge_session_busy", 409)
        }
    }

    private suspend fun ownedActiveSession(active: ActiveRun): DistillSessionEntity? {
        if (activeRuns[active.sessionId] !== active) return null
        if (currentRestoreGeneration() != active.generation) return null
        val session = dao.session(active.sessionId) ?: return null
        if (session.deletedAt != null || session.activeRunId != active.runId) return null
        return session
    }

    private suspend fun ownedRunningStep(
        active: ActiveRun,
        claimed: ClaimedStep,
    ): DistillSessionStepEntity? {
        val step = dao.sessionStep(claimed.step.id) ?: return null
        if (step.sessionId != active.sessionId ||
            step.runId != active.runId ||
            step.attempt != claimed.step.attempt ||
            step.status != StepStatus.RUNNING ||
            step.processToken != processToken ||
            step.restoreGeneration != active.generation
        ) return null
        return step
    }

    private fun operationKey(operationId: String): String = "$OPERATION_DOMAIN:$operationId"

    private suspend fun replayOperation(
        operationId: String,
        generation: String,
        fingerprint: String,
    ): ForgeReceipt? {
        val existing = dao.getOperation(operationKey(operationId)) ?: return null
        if (existing.restoreGeneration != generation) {
            fail(DistillErrorCodes.RESTORE_GENERATION_CHANGED, 409)
        }
        if (existing.fingerprint != fingerprint) {
            fail(DistillErrorCodes.OPERATION_CONFLICT, 409)
        }
        return decodeReceipt(existing.payloadBlobId)?.copy(replayed = true)
            ?: fail(DistillErrorCodes.OPERATION_CONFLICT, 409)
    }

    private suspend fun rememberOperation(
        operationId: String,
        targetId: String,
        generation: String,
        fingerprint: String,
        receipt: ForgeReceipt,
        now: Long,
    ) {
        val payloadBlobId = DistillChunkCodec.writeBlob(
            dao,
            JsonInstant.encodeBuffered(ForgeReceipt.serializer(), receipt),
        )
        dao.upsertOperation(
            DistillOperationEntity(
                operationId = operationKey(operationId),
                domain = OPERATION_DOMAIN,
                targetId = targetId,
                restoreGeneration = generation,
                fingerprint = fingerprint,
                status = DistillOperationStatus.APPLIED.name,
                payloadBlobId = payloadBlobId,
                createdAt = now,
                updatedAt = now,
            )
        )
    }

    private suspend fun decodeReceipt(blobId: String): ForgeReceipt? =
        DistillChunkCodec.readBlob(dao, blobId)
            .takeIf { it.isNotBlank() }
            ?.let { raw -> runCatching { JsonInstant.decodeFromString<ForgeReceipt>(raw) }.getOrNull() }

    private suspend fun readDraft(session: DistillSessionEntity): ForgeDraft {
        val raw = DistillChunkCodec.readBlob(dao, session.stateBlobId)
        if (raw.isBlank()) return ForgeDraft()
        return runCatching { JsonInstant.decodeFromString<SessionStatePayload>(raw).draft }
            .getOrElse {
                runCatching { JsonInstant.decodeFromString<ForgeDraft>(raw) }.getOrDefault(ForgeDraft())
            }
    }

    private suspend fun writeStateBlob(draft: ForgeDraft): String =
        DistillChunkCodec.writeBlob(
            dao,
            JsonInstant.encodeBuffered(SessionStatePayload.serializer(), SessionStatePayload(draft = draft)),
        )

    private suspend fun writeStepInputBlob(payload: StepInputPayload): String =
        DistillChunkCodec.writeBlob(
            dao,
            JsonInstant.encodeBuffered(StepInputPayload.serializer(), payload),
        )

    private suspend fun decodeStepInput(blobId: String?): StepInputPayload? =
        DistillChunkCodec.readBlob(dao, blobId)
            .takeIf { it.isNotBlank() }
            ?.let { raw -> runCatching { JsonInstant.decodeFromString<StepInputPayload>(raw) }.getOrNull() }

    private suspend fun writeStepOutputBlob(payload: StepOutputPayload): String =
        DistillChunkCodec.writeBlob(
            dao,
            JsonInstant.encodeBuffered(StepOutputPayload.serializer(), payload),
        )

    private suspend fun decodeStepOutput(blobId: String?): StepOutputPayload? =
        DistillChunkCodec.readBlob(dao, blobId)
            .takeIf { it.isNotBlank() }
            ?.let { raw -> runCatching { JsonInstant.decodeFromString<StepOutputPayload>(raw) }.getOrNull() }

    /** 为执行与解析拼装包含同运行先序完成步及父步的上下文，确保多步解析拿得到正确的父步。 */
    private suspend fun resolveExecutionContext(
        sessionId: String,
        step: DistillSessionStepEntity,
        input: StepInputPayload,
        allSteps: List<DistillSessionStepEntity>,
    ): ForgeContext? {
        val baseCtx = resolveStepContext(sessionId, step, input, allSteps) ?: return null
        val byId = allSteps.associateBy { it.id }

        val extraRows = LinkedHashMap<String, DistillSessionStepEntity>()
        val latestSameRun = LinkedHashMap<String, DistillSessionStepEntity>()
        for (row in allSteps.sortedWith(STEP_ORDER)) {
            if (row.runId != step.runId || row.id == step.id || row.unitKey == step.unitKey) continue
            if (row.status != StepStatus.DONE) continue
            latestSameRun[row.unitKey] = row
        }
        latestSameRun.values.forEach { extraRows[it.id] = it }

        suspend fun includeParent(id: String?) {
            val row = id?.takeIf { it.isNotBlank() }?.let { byId[it] } ?: return
            if (row.sessionId == sessionId && row.id != step.id && isUsableReference(row)) {
                extraRows[row.id] = row
            }
        }
        includeParent(input.parentId)
        includeParent(input.analysisStepId)

        val mergedHistory = if (extraRows.isEmpty()) {
            baseCtx.history
        } else {
            val extraSteps = extraRows.values.sortedWith(STEP_ORDER).map { toFullStep(it) }
            val extraIds = extraSteps.mapTo(HashSet()) { it.id }
            baseCtx.history.filterNot { it.id in extraIds } + extraSteps
        }

        val mergedWriteInputs = if (baseCtx.method == "temper" && mergedHistory.any { it.kind == "write" }) {
            baseCtx.writeInputs + buildWriteInputs(sessionId, mergedHistory, allSteps)
        } else {
            baseCtx.writeInputs
        }

        val effectiveDraft = if (baseCtx.method == "blend" && step.kind == "compose") {
            val parentAnalysisId = input.parentId?.takeIf { it.isNotBlank() }
                ?: input.analysisStepId?.takeIf { it.isNotBlank() }
            if (parentAnalysisId != null) {
                val parentInSameRun = byId[parentAnalysisId]?.runId == step.runId
                val hasOtherAnalysis = allSteps.any {
                    it.kind == "analyze_blend" &&
                        it.id != parentAnalysisId &&
                        (it.status == StepStatus.DONE || it.status == StepStatus.PARTIAL)
                }
                if (parentInSameRun || hasOtherAnalysis) {
                    baseCtx.draft.copy(
                        choices = baseCtx.draft.choices.filter { it.stepId == parentAnalysisId },
                    )
                } else {
                    baseCtx.draft
                }
            } else {
                baseCtx.draft
            }
        } else {
            baseCtx.draft
        }

        return if (mergedHistory === baseCtx.history &&
            mergedWriteInputs == baseCtx.writeInputs &&
            effectiveDraft == baseCtx.draft
        ) {
            baseCtx
        } else {
            baseCtx.copy(
                draft = effectiveDraft,
                history = mergedHistory,
                writeInputs = mergedWriteInputs,
            )
        }
    }

    private suspend fun resolveStepContext(
        sessionId: String,
        step: DistillSessionStepEntity,
        input: StepInputPayload,
        preloaded: List<DistillSessionStepEntity>? = null,
    ): ForgeContext? {
        input.context?.let { return it }
        var pointer = input.contextStepId ?: return null
        val visited = HashSet<String>(4).apply { add(step.id) }
        val byId = preloaded?.associateBy { it.id }
        while (visited.add(pointer)) {
            val refRow = if (byId != null) byId[pointer] else dao.sessionStep(pointer)
            if (refRow == null || refRow.sessionId != sessionId) return null
            val refInput = decodeStepInput(refRow.inputBlobId) ?: return null
            refInput.context?.let { return it }
            pointer = refInput.contextStepId ?: return null
        }
        return null
    }

    private fun toSummary(row: DistillSessionEntity): ForgeSummary = ForgeSummary(
        id = row.id,
        method = row.method,
        title = row.title,
        revision = row.revision,
        seq = row.seq,
        updatedAt = row.updatedAt,
        activeRunId = row.activeRunId,
        deletedAt = row.deletedAt,
    )

    private fun stepCacheKey(row: DistillSessionStepEntity): String =
        "${row.id}|${row.inputBlobId.orEmpty()}|${row.outputBlobId.orEmpty()}"

    private suspend fun stepMeta(row: DistillSessionStepEntity): StepMeta {
        val key = stepCacheKey(row)
        stepMetaCache.get(key)?.let { return it }
        val input = decodeStepInput(row.inputBlobId)
        val output = decodeStepOutput(row.outputBlobId)
        val total = output?.output?.text?.length?.takeIf { it > 0 } ?: output?.rawText?.length ?: 0
        val meta = StepMeta(
            proseStepIds = input?.request?.proseStepIds.orEmpty(),
            taskId = input?.taskId,
            source = input?.source,
            parentId = input?.parentId,
            model = input?.model,
            total = total,
            errorHttpStatus = output?.errorHttpStatus,
            canRetryNonStream = output?.canRetryNonStream == true,
        )
        stepMetaCache.put(key, meta)
        return meta
    }

    /** 列表与轮询步骤摘要：不含 output 与原稿，避免把长篇全量塞进列表。 */
    private suspend fun toStepSummary(row: DistillSessionStepEntity): ForgeStep {
        val meta = stepMeta(row)
        val liveTotal = if (row.status == StepStatus.RUNNING) {
            activeRuns[row.sessionId]?.captures?.get(row.id)?.visibleText?.length ?: meta.total
        } else {
            meta.total
        }
        return ForgeStep(
            id = row.id,
            runId = row.runId,
            unitKey = row.unitKey,
            attempt = row.attempt,
            kind = row.kind,
            status = row.status,
            baseRevision = row.baseRevision,
            seq = row.seq,
            errorCode = row.errorCode,
            proseStepIds = meta.proseStepIds,
            taskId = meta.taskId,
            source = meta.source,
            parentId = meta.parentId,
            model = meta.model,
            output = null,
            original = null,
            start = 0,
            end = 0,
            total = liveTotal,
            errorHttpStatus = meta.errorHttpStatus,
            canRetryNonStream = meta.canRetryNonStream,
        )
    }

    /** 内部引擎上下文用的完整步骤（含 output 与 original）。 */
    private suspend fun toFullStep(row: DistillSessionStepEntity): ForgeStep {
        val input = decodeStepInput(row.inputBlobId)
        val output = decodeStepOutput(row.outputBlobId)?.output
        val total = output?.text?.length ?: 0
        return ForgeStep(
            id = row.id,
            runId = row.runId,
            unitKey = row.unitKey,
            attempt = row.attempt,
            kind = row.kind,
            status = row.status,
            baseRevision = row.baseRevision,
            seq = row.seq,
            errorCode = row.errorCode,
            taskId = input?.taskId,
            source = input?.source,
            parentId = input?.parentId,
            model = input?.model,
            output = output,
            original = input?.original,
            start = 0,
            end = total,
            total = total,
        )
    }

    private fun parseCursor(cursor: String): Pair<Long, String> {
        val sep = cursor.indexOf(':')
        if (sep <= 0 || sep >= cursor.lastIndex) fail("forge_invalid_cursor", 400)
        val ts = cursor.substring(0, sep).toLongOrNull() ?: fail("forge_invalid_cursor", 400)
        val id = cursor.substring(sep + 1)
        if (id.isBlank()) fail("forge_invalid_cursor", 400)
        return ts to id
    }

    companion object {
        /** 备份副本与启动核对共用：无存活进程的排队步标 stopped，运行中标 unconfirmed，清空运行归属。 */
        internal suspend fun freezeInTx(
            dao: DistillDao,
            now: Long,
            sessions: List<DistillSessionEntity>,
            keepProcessToken: String? = null,
            currentRestoreGeneration: String? = null,
        ) {
            for (session in sessions) {
                val steps = dao.sessionSteps(session.id)
                var changed = false
                val nextSeq = session.seq + 1L
                var hasOwnedActive = false

                for (step in steps) {
                    val isActive = step.status in StepStatus.ACTIVE
                    val isOwned = isActive &&
                        keepProcessToken != null &&
                        step.processToken == keepProcessToken &&
                        (currentRestoreGeneration == null || step.restoreGeneration == currentRestoreGeneration)
                    when {
                        isOwned -> hasOwnedActive = true
                        isActive -> {
                            val nextStatus = if (step.status == StepStatus.RUNNING) {
                                StepStatus.UNCONFIRMED
                            } else {
                                StepStatus.STOPPED
                            }
                            dao.updateSessionStep(
                                step.copy(
                                    status = nextStatus,
                                    errorCode = step.errorCode ?: DistillErrorCodes.PROCESS_INTERRUPTED,
                                    seq = nextSeq,
                                    processToken = null,
                                    updatedAt = now,
                                )
                            )
                            changed = true
                        }
                        keepProcessToken == null && !step.processToken.isNullOrEmpty() -> {
                            dao.updateSessionStep(step.copy(processToken = null))
                        }
                    }
                }

                val clearActiveRun = session.activeRunId != null && !hasOwnedActive
                if (changed || clearActiveRun) {
                    dao.updateSession(
                        session.copy(
                            activeRunId = if (clearActiveRun) null else session.activeRunId,
                            seq = nextSeq,
                            updatedAt = now,
                        )
                    )
                }
            }
        }
    }
}

/**
 * Thread-safe bounded access-order LRU cache for Forge step summary metadata.
 * Evicts only the least-recently-accessed entry when full (replacing the legacy full-map clear).
 */
internal class ForgeStepMetaLruCache<V : Any>(
    private val maxSize: Int,
) {
    init {
        require(maxSize > 0) { "maxSize must be positive" }
    }

    private val lock = Any()
    private val entries = object : LinkedHashMap<String, V>(minOf(maxSize, 64), 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, V>?): Boolean =
            size > maxSize
    }

    fun get(key: String): V? = synchronized(lock) { entries[key] }

    fun put(key: String, value: V) {
        synchronized(lock) {
            entries[key] = value
        }
    }

    fun remove(key: String) {
        synchronized(lock) {
            entries.remove(key)
        }
    }

    fun clear() {
        synchronized(lock) {
            entries.clear()
        }
    }

    fun size(): Int = synchronized(lock) { entries.size }
}
