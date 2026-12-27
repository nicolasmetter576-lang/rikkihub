package me.rerere.rikkihub.data.distill

import android.content.Context
import androidx.room.withTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.mutation.MutationActor
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.mutation.MutationOutcome
import me.rerere.rikkihub.utils.JsonInstant
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

/**
 * Independent assistant merge coordinator shared by mobile Compose (G4) and embedded Ktor Web API (F).
 *
 * Guarantees:
 * - Every [preview] allocates a fresh independent `operationId` plus fresh pre-assigned stable
 *   assistant/entry IDs, reads config/styles/blocks/template snapshots/versions/chunks in a single
 *   Room snapshot transaction, and NEVER overwrites an existing or frozen operation record.
 * - Never awaits DataStore inside a Room transaction; Room transactions and Settings commits run
 *   in separate short critical sections.
 * - Active merge commits in ONE atomic [SettingsStore.mutateForDistill] write (prompt entries,
 *   private provenance, deletion tombstones, and namespaced ledger receipt together).
 * - All Room operation writes verify domain, status, restore generations, and fingerprint inside
 *   the write transaction; frozen/applied records cannot be rewritten by a different preview or
 *   cross-domain operation ID, while true identical replays stay idempotent.
 * - Dual-generation and `settingsEpoch` checks run both before reading receipts and inside the
 *   DataStore edit BEFORE any ledger receipt can early-return.
 * - Receipt hits verify fingerprint AND live target entry content, source, enabled flag, and order;
 *   missing/expired receipts fall back to stable ID verification for submitted operations.
 * - Reopen verification ([verifyMergeOperation]) only reconciles facts and NEVER auto-executes
 *   an old pending merge or undo.
 * - Undo uses its own independent `undoOperationId` and fingerprint, selectively reverting only
 *   entries still matching post-write state and preserving newly created assistants that were
 *   subsequently edited.
 * - Config persistence uses A's single canonical key `"default"`, merging only changed fields onto
 *   the latest row and incrementing `revision` at most once.
 */
class DistillMergeService(
    private val database: AppDatabase,
    private val settingsStore: SettingsStore,
    private val dbRestoreGenerationProvider: () -> String,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(
        context: Context,
        database: AppDatabase,
        settingsStore: SettingsStore,
        clock: () -> Long = System::currentTimeMillis,
    ) : this(
        database = database,
        settingsStore = settingsStore,
        dbRestoreGenerationProvider = { distillStorageRestoreGeneration(context) },
        clock = clock,
    )

    private val dao: DistillDao get() = database.distillDao()
    private val operationLocks = ConcurrentHashMap<String, Mutex>()

    private fun lockFor(key: String): Mutex = operationLocks.computeIfAbsent(key) { Mutex() }

    private class PlanAbortException(val plan: DistillMergePlanner.SettingsApplyPlan) : Exception()

    private sealed interface MergePreCommitResult {
        data class Bound(
            val payload: DistillMergeRecordPayload,
            val undoOperationId: String,
        ) : MergePreCommitResult

        data class AlreadyApplied(
            val payload: DistillMergeRecordPayload,
        ) : MergePreCommitResult

        data object Expired : MergePreCommitResult
        data object FingerprintMismatch : MergePreCommitResult
        data object NotFound : MergePreCommitResult
        data object InvalidStatus : MergePreCommitResult
    }

    private sealed interface UndoBindResult {
        data class Bound(val payload: DistillMergeUndoRecordPayload) : UndoBindResult
        data class AlreadyApplied(val payload: DistillMergeUndoRecordPayload?) : UndoBindResult
        data class Rejected(val reason: String) : UndoBindResult
    }

    private data class UndoReadSnapshot(
        val mergeRecord: DistillOperationRecord?,
        val rawUndoRecord: DistillOperationRecord?,
        val priorUndosForMerge: List<Pair<DistillOperationRecord, DistillMergeUndoRecordPayload>>,
    )

    private data class VerifyReadSnapshot(
        val mergeRecord: DistillOperationRecord?,
        val matchingUndo: Pair<DistillOperationRecord, DistillMergeUndoRecordPayload?>?,
    )

    internal suspend fun linkedEntry(assistantId: String, entryId: String) =
        settingsStore.readDistillSettingsSnapshot().settings.assistants
            .firstOrNull { it.id.toString() == assistantId }
            ?.distillEntrySources?.get(entryId)?.takeIf { it.followFinalized }

    suspend fun getLastMergeAssistantId(): String? = withContext(Dispatchers.IO) {
        database.withTransaction { loadConfigInTx() }.lastMergeAssistantId
    }

    /**
     * Build and persist a server-fixed merge preview for one or more styles/blocks targeting either
     * an existing assistant or a newly created assistant.
     *
     * Every preview always receives a brand-new independent `operationId` and fresh pre-assigned
     * stable IDs; `request.baseOperationId` is read-only and never mutated or reused as an ID.
     */
    suspend fun preview(request: DistillMergePreviewRequest): DistillMergePreviewResult {
        if (request.sources.isEmpty()) {
            return DistillMergePreviewResult.InvalidRequest("NO_SOURCES_SELECTED")
        }

        // Read restore generation and Settings snapshot OUTSIDE any Room transaction.
        val dbRestoreGeneration = withContext(Dispatchers.IO) { dbRestoreGenerationProvider() }
        val settingsSnap = settingsStore.readDistillSettingsSnapshot()

        // Single consistent Room transaction for config, styles, blocks, template snapshots,
        // versions, chunked blobs, read-only base options, and inserting the new preview record.
        return withContext(Dispatchers.IO) {
            database.withTransaction {
                val config = loadConfigInTx()

                val existingAssistant = when (request.target.mode) {
                    DistillMergeTargetMode.CREATE_NEW -> null
                    DistillMergeTargetMode.EXISTING -> {
                        val explicitRawId = request.target.assistantId?.takeIf { it.isNotBlank() }
                        if (explicitRawId != null) {
                            val parsed = Uuid.parseOrNull(explicitRawId)
                                ?: return@withTransaction DistillMergePreviewResult.InvalidRequest("INVALID_TARGET_ASSISTANT_ID")
                            settingsSnap.settings.assistants.firstOrNull { it.id == parsed }
                                ?: return@withTransaction DistillMergePreviewResult.TargetNotFound(explicitRawId)
                        } else {
                            val remembered = config.lastMergeAssistantId?.takeIf { it.isNotBlank() }
                                ?.let { Uuid.parseOrNull(it) }
                                ?.let { id -> settingsSnap.settings.assistants.firstOrNull { it.id == id } }
                            remembered
                                ?: settingsSnap.settings.assistants.firstOrNull { it.id == settingsSnap.settings.assistantId }
                                ?: return@withTransaction DistillMergePreviewResult.TargetNotFound(
                                    settingsSnap.settings.assistantId.toString(),
                                )
                        }
                    }
                }

                val styleCache = HashMap<String, DistillStyleDetail?>()
                val versionCache = HashMap<String, DistillVersionDetail?>()
                val resolvedBlocks = ArrayList<DistillMergePlanner.ResolvedSourceBlock>()
                for (spec in request.sources) {
                    when (val loaded = resolveSourceSpecInTx(spec, config.defaultOutputFormat, styleCache, versionCache)) {
                        is SourceResolution.Ok -> resolvedBlocks += loaded.blocks
                        is SourceResolution.Missing -> return@withTransaction DistillMergePreviewResult.SourceNotFound(
                            styleId = loaded.styleId,
                            versionId = loaded.versionId,
                        )
                    }
                }
                if (resolvedBlocks.isEmpty()) {
                    return@withTransaction DistillMergePreviewResult.InvalidRequest("NO_BLOCKS_AVAILABLE")
                }

                // Read-only lookup of an uncommitted preview's non-ID option defaults (never reused as operationId or entry/assistant ID).
                val optionDefaultsBase = request.baseOperationId?.takeIf { it.isNotBlank() }?.let { baseOpId ->
                    loadOperationRecordInTx(baseOpId)
                        ?.takeIf {
                            it.domain == DistillMergeDefaults.OPERATION_DOMAIN_MERGE &&
                                (it.status == DistillOperationStatus.PENDING || it.status == DistillOperationStatus.CONFLICT) &&
                                it.fingerprint.isEmpty() &&
                                it.restoreGeneration == dbRestoreGeneration &&
                                it.settingsRestoreGeneration == settingsSnap.settingsRestoreGeneration
                        }
                        ?.let { decodeMergePayload(it.payloadJson) }
                        ?.takeIf {
                            it.applyRequest == null &&
                                it.preview.settingsEpoch == settingsSnap.settingsEpoch &&
                                it.preview.targetMode == request.target.mode &&
                                (request.target.mode == DistillMergeTargetMode.CREATE_NEW ||
                                    it.preview.targetAssistantId == existingAssistant?.id?.toString())
                        }
                }

                val now = clock()
                val operationId = allocateFreshOperationIdInTx()
                val preview = DistillMergePlanner.buildPreview(
                    operationId = operationId,
                    dbRestoreGeneration = dbRestoreGeneration,
                    settingsRestoreGeneration = settingsSnap.settingsRestoreGeneration,
                    settingsEpoch = settingsSnap.settingsEpoch,
                    targetSpec = request.target,
                    existingAssistant = existingAssistant,
                    resolvedBlocks = resolvedBlocks,
                    insertBeforeIdentifier = request.insertBeforeIdentifier,
                    orderedItemKeys = request.orderedItemKeys,
                    itemChoices = request.itemChoices,
                    basePreview = optionDefaultsBase?.preview,
                    nowMillis = now,
                )

                val recordPayload = DistillMergeRecordPayload(preview = preview)
                insertNewOperationInTx(
                    DistillOperationRecord(
                        operationId = operationId,
                        domain = DistillMergeDefaults.OPERATION_DOMAIN_MERGE,
                        targetId = preview.targetAssistantId,
                        restoreGeneration = dbRestoreGeneration,
                        settingsRestoreGeneration = settingsSnap.settingsRestoreGeneration,
                        fingerprint = "",
                        status = DistillOperationStatus.PENDING,
                        payloadJson = JsonInstant.encodeToString(recordPayload),
                        createdAt = now,
                        updatedAt = now,
                    ),
                )

                DistillMergePreviewResult.Ready(preview)
            }
        }
    }

    /**
     * Commit a previously server-fixed merge preview into Settings in one atomic transaction.
     * Replaying the same `operationId` and choices is idempotent and returns the verified result.
     */
    suspend fun apply(
        request: DistillMergeApplyRequest,
        actor: MutationActor = MutationActor.APP,
    ): DistillMergeApplyResult = distillPublicationMutex.withLock {
        val record = loadOperationRecord(request.operationId)
            ?.takeIf { it.domain == DistillMergeDefaults.OPERATION_DOMAIN_MERGE }
            ?: return@withLock DistillMergeApplyResult(
                status = DistillMergeApplyStatus.PREVIEW_NOT_FOUND,
                operationId = request.operationId,
                message = "MERGE_PREVIEW_NOT_FOUND",
            )

        val payload = decodeMergePayload(record.payloadJson)
            ?: return@withLock DistillMergeApplyResult(
                status = DistillMergeApplyStatus.INVALID_STATE,
                operationId = request.operationId,
                message = "MERGE_RECORD_CORRUPTED",
            )

        val effectivePreview = try {
            DistillMergePlanner.resolveEffectivePreviewForApply(payload.preview, request)
        } catch (_: IllegalArgumentException) {
            return@withLock DistillMergeApplyResult(
                status = DistillMergeApplyStatus.INVALID_STATE,
                operationId = request.operationId,
                message = "INVALID_REPLACEMENT_TARGET",
            )
        }
        val fingerprint = DistillMergePlanner.computeMergeFingerprint(effectivePreview)
        val ledgerOpId = payload.ledgerOperationId.ifBlank {
            DistillMergePlanner.ledgerOperationId(
                kind = "merge",
                operationId = request.operationId,
                dbRestoreGeneration = payload.preview.dbRestoreGeneration,
                settingsRestoreGeneration = payload.preview.settingsRestoreGeneration,
            )
        }

        // Step 1: Compare BOTH restore generations + settingsEpoch BEFORE trusting any receipt.
        val curDbGen = withContext(Dispatchers.IO) { dbRestoreGenerationProvider() }
        val settingsSnap = settingsStore.readDistillSettingsSnapshot(ledgerOpId)
        if (curDbGen != payload.preview.dbRestoreGeneration ||
            settingsSnap.settingsRestoreGeneration != payload.preview.settingsRestoreGeneration ||
            settingsSnap.settingsEpoch != payload.preview.settingsEpoch
        ) {
            markMergeExpiredIfMutable(
                operationId = request.operationId,
                expectedDbGen = payload.preview.dbRestoreGeneration,
                expectedSettingsGen = payload.preview.settingsRestoreGeneration,
            )
            return@withLock DistillMergeApplyResult(
                status = DistillMergeApplyStatus.STALE_GENERATION,
                operationId = request.operationId,
                targetMode = payload.preview.targetMode,
                targetAssistantId = payload.preview.targetAssistantId,
                targetAssistantName = payload.finalTargetAssistantName.ifBlank { payload.preview.targetAssistantName },
                retainedPreview = payload.preview,
                message = "RESTORE_GENERATION_CHANGED",
            )
        }

        if (record.status == DistillOperationStatus.EXPIRED) {
            return@withLock DistillMergeApplyResult(
                status = DistillMergeApplyStatus.STALE_GENERATION,
                operationId = request.operationId,
                targetMode = payload.preview.targetMode,
                targetAssistantId = payload.preview.targetAssistantId,
                targetAssistantName = payload.finalTargetAssistantName.ifBlank { payload.preview.targetAssistantName },
                retainedPreview = payload.preview,
                message = "MERGE_OPERATION_EXPIRED",
            )
        }

        if (record.status == DistillOperationStatus.SUPERSEDED) {
            return@withLock DistillMergeApplyResult(
                status = DistillMergeApplyStatus.INVALID_STATE,
                operationId = request.operationId,
                targetMode = payload.preview.targetMode,
                targetAssistantId = payload.preview.targetAssistantId,
                targetAssistantName = payload.finalTargetAssistantName.ifBlank { payload.preview.targetAssistantName },
                retainedPreview = payload.preview,
                message = "OPERATION_SUPERSEDED",
            )
        }

        // Step 2: Enforce immutable fingerprint binding once an operationId has been submitted.
        if (record.fingerprint.isNotEmpty() && record.fingerprint != fingerprint) {
            return@withLock DistillMergeApplyResult(
                status = DistillMergeApplyStatus.INVALID_STATE,
                operationId = request.operationId,
                targetMode = payload.preview.targetMode,
                targetAssistantId = payload.preview.targetAssistantId,
                targetAssistantName = payload.finalTargetAssistantName.ifBlank { payload.preview.targetAssistantName },
                retainedPreview = payload.preview,
                message = "OPERATION_FINGERPRINT_MISMATCH",
            )
        }

        // Step 3: Check receipt hit or already-applied status with full live-target verification.
        val wasEverSubmitted = record.status == DistillOperationStatus.APPLIED ||
            record.fingerprint.isNotEmpty() ||
            payload.applyRequest != null
        val liveCheck = DistillMergePlanner.verifyMergeAgainstSettings(
            settings = settingsSnap.settings,
            payload = payload,
            receipt = settingsSnap.receipt,
            expectedSettingsEpoch = payload.preview.settingsEpoch,
            expectedFingerprint = fingerprint,
            allowStableIdMatch = wasEverSubmitted,
            knownAppliedInRoom = record.status == DistillOperationStatus.APPLIED,
        )
        if (liveCheck.fingerprintMismatch) {
            return@withLock DistillMergeApplyResult(
                status = DistillMergeApplyStatus.INVALID_STATE,
                operationId = request.operationId,
                targetMode = payload.preview.targetMode,
                targetAssistantId = payload.preview.targetAssistantId,
                targetAssistantName = liveCheck.targetAssistantName,
                retainedPreview = payload.preview,
                message = "RECEIPT_FINGERPRINT_MISMATCH",
            )
        }
        if (liveCheck.appliedDetected || record.status == DistillOperationStatus.APPLIED) {
            val settled = settleMergeApplied(
                operationId = request.operationId,
                expectedDbGen = payload.preview.dbRestoreGeneration,
                expectedSettingsGen = payload.preview.settingsRestoreGeneration,
                expectedFingerprint = fingerprint,
                ledgerOpId = ledgerOpId,
                applyRequest = request,
                fallbackUndoOpId = payload.undoOperationId?.takeIf { it.isNotBlank() } ?: Uuid.random().toString(),
                finalTargetAssistantName = liveCheck.targetAssistantName,
                appliedItems = null,
                createdAssistantSnapshot = null,
                previousSelectedAssistantId = null,
                committedAtMillis = payload.committedAtMillis ?: clock(),
            ) ?: return@withLock DistillMergeApplyResult(
                status = DistillMergeApplyStatus.INVALID_STATE,
                operationId = request.operationId,
                targetMode = payload.preview.targetMode,
                targetAssistantId = payload.preview.targetAssistantId,
                targetAssistantName = liveCheck.targetAssistantName,
                retainedPreview = payload.preview,
                message = "OPERATION_STATE_CONFLICT",
            )
            val recheck = if (settled != payload) {
                DistillMergePlanner.verifyMergeAgainstSettings(
                    settings = settingsSnap.settings,
                    payload = settled,
                    receipt = settingsSnap.receipt,
                    expectedSettingsEpoch = settled.preview.settingsEpoch,
                    expectedFingerprint = fingerprint,
                    allowStableIdMatch = true,
                    knownAppliedInRoom = true,
                )
            } else {
                liveCheck
            }
            rememberLastMergeAssistant(settled.preview.targetAssistantId)
            val targetAssistant = Uuid.parseOrNull(settled.preview.targetAssistantId)
                ?.let { id -> settingsSnap.settings.assistants.firstOrNull { it.id == id } }
            return@withLock DistillMergeApplyResult(
                status = if (recheck.diffs.isEmpty()) {
                    DistillMergeApplyStatus.REPLAYED
                } else {
                    DistillMergeApplyStatus.APPLIED_SUBSEQUENTLY_MODIFIED
                },
                operationId = request.operationId,
                undoOperationId = settled.undoOperationId,
                targetMode = settled.preview.targetMode,
                targetAssistantId = settled.preview.targetAssistantId,
                targetAssistantName = recheck.targetAssistantName,
                allowConversationSystemPrompt = targetAssistant?.allowConversationSystemPrompt
                    ?: settled.preview.allowConversationSystemPrompt,
                appliedItems = settled.appliedItems,
                subsequentDiffs = recheck.diffs,
                retainedPreview = if (recheck.diffs.isEmpty()) null else settled.preview,
            )
        }

        if (record.status == DistillOperationStatus.FAILED) {
            val targetMissing = payload.preview.targetMode == DistillMergeTargetMode.EXISTING &&
                Uuid.parseOrNull(payload.preview.targetAssistantId)?.let { id ->
                    settingsSnap.settings.assistants.none { it.id == id }
                } == true
            return@withLock DistillMergeApplyResult(
                status = if (targetMissing) {
                    DistillMergeApplyStatus.TARGET_NOT_FOUND
                } else {
                    DistillMergeApplyStatus.INVALID_STATE
                },
                operationId = request.operationId,
                targetMode = payload.preview.targetMode,
                targetAssistantId = payload.preview.targetAssistantId,
                targetAssistantName = payload.preview.targetAssistantName,
                retainedPreview = payload.preview,
                message = if (targetMissing) "TARGET_ASSISTANT_NOT_FOUND" else "OPERATION_ALREADY_FAILED",
            )
        }

        // Step 4: Reject unresolved manual-edit conflicts before binding or writing anything.
        if (effectivePreview.hasUnresolvedConflicts) {
            val unresolved = effectivePreview.items
                .filter { it.selected && it.action == DistillMergeItemAction.CONFLICT_MANUAL_EDIT && it.resolution == null }
                .map { item ->
                    DistillMergeApplyConflictItem(
                        itemKey = item.itemKey,
                        styleId = item.styleId,
                        blockId = item.blockId,
                        blockTitle = item.blockTitle,
                        reason = "conflict_resolution_required",
                        lastWrittenContent = item.lastWrittenContent,
                        previewBaselineContent = item.currentAssistantContent,
                        currentAssistantContent = item.currentAssistantContent,
                        incomingContent = item.renderedContent,
                        existingEntryId = item.existingEntryId,
                    )
                }
            return@withLock DistillMergeApplyResult(
                status = DistillMergeApplyStatus.CONFLICT,
                operationId = request.operationId,
                targetMode = effectivePreview.targetMode,
                targetAssistantId = effectivePreview.targetAssistantId,
                targetAssistantName = effectivePreview.targetAssistantName,
                conflicts = unresolved,
                retainedPreview = effectivePreview,
                message = "UNRESOLVED_CONFLICTS",
            )
        }

        val following = effectivePreview.items.filter {
            it.selected && it.followFinalized && it.resolution != DistillMergeConflictResolution.KEEP_EXISTING
        }
        if (following.isNotEmpty() && !database.withTransaction {
                following.groupBy { it.styleId }.all { (styleId, items) ->
                    val source = dao.getStyle(styleId)
                    if (source == null || source.deletedAt != null || source.unfiled || dao.pendingPublications(styleId).isNotEmpty()) {
                        return@all false
                    }
                    val versions = DistillEntityCodec.decodeStringMap(source.finalizedBlockVersionsJson)
                    items.all { (versions[it.blockId] ?: source.finalizedVersionId) == it.sourceVersionId }
                }
            }
        ) {
            return@withLock DistillMergeApplyResult(
                status = DistillMergeApplyStatus.CONFLICT,
                operationId = request.operationId,
                retainedPreview = effectivePreview,
                message = "FINALIZED_SOURCE_CHANGED",
            )
        }

        // Step 5: Persist pre-commit intent in Room BEFORE touching DataStore, verifying domain/status/fingerprint in-tx.
        val candidateUndoOpId = payload.undoOperationId?.takeIf { it.isNotBlank() } ?: Uuid.random().toString()
        val bindResult = bindMergePreCommit(
            operationId = request.operationId,
            expectedDbGen = payload.preview.dbRestoreGeneration,
            expectedSettingsGen = payload.preview.settingsRestoreGeneration,
            fingerprint = fingerprint,
            ledgerOpId = ledgerOpId,
            applyRequest = request,
            candidateUndoOpId = candidateUndoOpId,
        )
        val (preCommitPayload, undoOpId) = when (bindResult) {
            is MergePreCommitResult.Bound -> bindResult.payload to bindResult.undoOperationId
            is MergePreCommitResult.AlreadyApplied -> {
                val postSnap = settingsStore.readDistillSettingsSnapshot(ledgerOpId)
                val recheck = DistillMergePlanner.verifyMergeAgainstSettings(
                    settings = postSnap.settings,
                    payload = bindResult.payload,
                    receipt = postSnap.receipt,
                    expectedSettingsEpoch = bindResult.payload.preview.settingsEpoch,
                    expectedFingerprint = fingerprint,
                    allowStableIdMatch = true,
                    knownAppliedInRoom = true,
                )
                rememberLastMergeAssistant(bindResult.payload.preview.targetAssistantId)
                val targetAssistant = Uuid.parseOrNull(bindResult.payload.preview.targetAssistantId)
                    ?.let { id -> postSnap.settings.assistants.firstOrNull { it.id == id } }
                return@withLock DistillMergeApplyResult(
                    status = if (recheck.diffs.isEmpty()) {
                        DistillMergeApplyStatus.REPLAYED
                    } else {
                        DistillMergeApplyStatus.APPLIED_SUBSEQUENTLY_MODIFIED
                    },
                    operationId = request.operationId,
                    undoOperationId = bindResult.payload.undoOperationId,
                    targetMode = bindResult.payload.preview.targetMode,
                    targetAssistantId = bindResult.payload.preview.targetAssistantId,
                    targetAssistantName = recheck.targetAssistantName,
                    allowConversationSystemPrompt = targetAssistant?.allowConversationSystemPrompt
                        ?: bindResult.payload.preview.allowConversationSystemPrompt,
                    appliedItems = bindResult.payload.appliedItems,
                    subsequentDiffs = recheck.diffs,
                    retainedPreview = if (recheck.diffs.isEmpty()) null else bindResult.payload.preview,
                )
            }
            MergePreCommitResult.Expired -> return@withLock DistillMergeApplyResult(
                status = DistillMergeApplyStatus.STALE_GENERATION,
                operationId = request.operationId,
                targetMode = payload.preview.targetMode,
                targetAssistantId = payload.preview.targetAssistantId,
                targetAssistantName = payload.preview.targetAssistantName,
                retainedPreview = payload.preview,
                message = "MERGE_OPERATION_EXPIRED",
            )
            MergePreCommitResult.FingerprintMismatch -> return@withLock DistillMergeApplyResult(
                status = DistillMergeApplyStatus.INVALID_STATE,
                operationId = request.operationId,
                targetMode = payload.preview.targetMode,
                targetAssistantId = payload.preview.targetAssistantId,
                targetAssistantName = payload.preview.targetAssistantName,
                retainedPreview = payload.preview,
                message = "OPERATION_FINGERPRINT_MISMATCH",
            )
            MergePreCommitResult.NotFound -> return@withLock DistillMergeApplyResult(
                status = DistillMergeApplyStatus.PREVIEW_NOT_FOUND,
                operationId = request.operationId,
                message = "MERGE_PREVIEW_NOT_FOUND",
            )
            MergePreCommitResult.InvalidStatus -> return@withLock DistillMergeApplyResult(
                status = DistillMergeApplyStatus.INVALID_STATE,
                operationId = request.operationId,
                targetMode = payload.preview.targetMode,
                targetAssistantId = payload.preview.targetAssistantId,
                targetAssistantName = payload.preview.targetAssistantName,
                retainedPreview = payload.preview,
                message = "OPERATION_STATUS_REJECTED",
            )
        }

        // Step 6: Single atomic Settings commit with in-lock generation check and baseline re-comparison.
        var capturedReady: DistillMergePlanner.SettingsApplyPlan.Ready? = null
        val outcome = try {
            settingsStore.mutateForDistill(
                operationId = ledgerOpId,
                requestFingerprint = fingerprint,
                expectedSettingsEpoch = effectivePreview.settingsEpoch,
                expectedSettingsRestoreGeneration = effectivePreview.settingsRestoreGeneration,
                actor = actor,
            ) { currentSettings ->
                when (val plan = DistillMergePlanner.planMergeInSettings(currentSettings, effectivePreview)) {
                    is DistillMergePlanner.SettingsApplyPlan.Ready -> {
                        capturedReady = plan
                        plan.nextSettings
                    }
                    is DistillMergePlanner.SettingsApplyPlan.Conflict,
                    is DistillMergePlanner.SettingsApplyPlan.TargetNotFound,
                    -> throw PlanAbortException(plan)
                }
            }
        } catch (abort: PlanAbortException) {
            return@withLock when (val plan = abort.plan) {
                is DistillMergePlanner.SettingsApplyPlan.Conflict -> {
                    // Keep frozen fingerprint & applyRequest so only identical replay is allowed, never overwriting APPLIED.
                    transitionMergeStatusIfPending(
                        operationId = request.operationId,
                        expectedDbGen = effectivePreview.dbRestoreGeneration,
                        expectedSettingsGen = effectivePreview.settingsRestoreGeneration,
                        expectedFingerprint = fingerprint,
                        nextStatus = DistillOperationStatus.CONFLICT,
                    )
                    DistillMergeApplyResult(
                        status = DistillMergeApplyStatus.CONFLICT,
                        operationId = request.operationId,
                        targetMode = effectivePreview.targetMode,
                        targetAssistantId = effectivePreview.targetAssistantId,
                        targetAssistantName = effectivePreview.targetAssistantName,
                        conflicts = plan.conflicts,
                        retainedPreview = effectivePreview,
                        message = plan.message,
                    )
                }
                is DistillMergePlanner.SettingsApplyPlan.TargetNotFound -> {
                    transitionMergeStatusIfPending(
                        operationId = request.operationId,
                        expectedDbGen = effectivePreview.dbRestoreGeneration,
                        expectedSettingsGen = effectivePreview.settingsRestoreGeneration,
                        expectedFingerprint = fingerprint,
                        nextStatus = DistillOperationStatus.FAILED,
                    )
                    DistillMergeApplyResult(
                        status = DistillMergeApplyStatus.TARGET_NOT_FOUND,
                        operationId = request.operationId,
                        targetMode = effectivePreview.targetMode,
                        targetAssistantId = plan.assistantId,
                        retainedPreview = effectivePreview,
                        message = "TARGET_ASSISTANT_NOT_FOUND",
                    )
                }
                is DistillMergePlanner.SettingsApplyPlan.Ready -> error("Unreachable")
            }
        } catch (conflict: MutationConflictException) {
            val latestDbGen = withContext(Dispatchers.IO) { dbRestoreGenerationProvider() }
            val latestSnap = settingsStore.readDistillSettingsSnapshot(ledgerOpId)
            val generationChanged = latestDbGen != payload.preview.dbRestoreGeneration ||
                latestSnap.settingsRestoreGeneration != payload.preview.settingsRestoreGeneration ||
                latestSnap.settingsEpoch != payload.preview.settingsEpoch
            if (generationChanged) {
                markMergeExpiredIfMutable(
                    operationId = request.operationId,
                    expectedDbGen = payload.preview.dbRestoreGeneration,
                    expectedSettingsGen = payload.preview.settingsRestoreGeneration,
                )
                return@withLock DistillMergeApplyResult(
                    status = DistillMergeApplyStatus.STALE_GENERATION,
                    operationId = request.operationId,
                    targetMode = effectivePreview.targetMode,
                    targetAssistantId = effectivePreview.targetAssistantId,
                    targetAssistantName = effectivePreview.targetAssistantName,
                    retainedPreview = payload.preview,
                    message = conflict.message ?: "RESTORE_GENERATION_CHANGED",
                )
            }
            return@withLock DistillMergeApplyResult(
                status = DistillMergeApplyStatus.INVALID_STATE,
                operationId = request.operationId,
                targetMode = effectivePreview.targetMode,
                targetAssistantId = effectivePreview.targetAssistantId,
                targetAssistantName = effectivePreview.targetAssistantName,
                retainedPreview = effectivePreview,
                message = conflict.message ?: "SETTINGS_MUTATION_CONFLICT",
            )
        } catch (e: IllegalStateException) {
            // E.g. ledger receipt capacity reached: leave preview/draft intact for user retry.
            return@withLock DistillMergeApplyResult(
                status = DistillMergeApplyStatus.INVALID_STATE,
                operationId = request.operationId,
                targetMode = effectivePreview.targetMode,
                targetAssistantId = effectivePreview.targetAssistantId,
                targetAssistantName = effectivePreview.targetAssistantName,
                retainedPreview = effectivePreview,
                message = e.message ?: "SETTINGS_UNAVAILABLE",
            )
        }

        if (outcome == MutationOutcome.REPLAYED) {
            val postSnap = settingsStore.readDistillSettingsSnapshot(ledgerOpId)
            val targetAssistant = Uuid.parseOrNull(effectivePreview.targetAssistantId)
                ?.let { id -> postSnap.settings.assistants.firstOrNull { it.id == id } }
            val settled = settleMergeApplied(
                operationId = request.operationId,
                expectedDbGen = effectivePreview.dbRestoreGeneration,
                expectedSettingsGen = effectivePreview.settingsRestoreGeneration,
                expectedFingerprint = fingerprint,
                ledgerOpId = ledgerOpId,
                applyRequest = request,
                fallbackUndoOpId = undoOpId,
                finalTargetAssistantName = targetAssistant?.name ?: effectivePreview.targetAssistantName,
                appliedItems = null,
                createdAssistantSnapshot = null,
                previousSelectedAssistantId = null,
                committedAtMillis = preCommitPayload.committedAtMillis ?: clock(),
            ) ?: preCommitPayload
            val recheck = DistillMergePlanner.verifyMergeAgainstSettings(
                settings = postSnap.settings,
                payload = settled,
                receipt = postSnap.receipt,
                expectedSettingsEpoch = effectivePreview.settingsEpoch,
                expectedFingerprint = fingerprint,
                allowStableIdMatch = true,
                knownAppliedInRoom = true,
            )
            rememberLastMergeAssistant(effectivePreview.targetAssistantId)
            return@withLock DistillMergeApplyResult(
                status = if (recheck.diffs.isEmpty()) {
                    DistillMergeApplyStatus.REPLAYED
                } else {
                    DistillMergeApplyStatus.APPLIED_SUBSEQUENTLY_MODIFIED
                },
                operationId = request.operationId,
                undoOperationId = settled.undoOperationId ?: undoOpId,
                targetMode = effectivePreview.targetMode,
                targetAssistantId = effectivePreview.targetAssistantId,
                targetAssistantName = recheck.targetAssistantName,
                allowConversationSystemPrompt = targetAssistant?.allowConversationSystemPrompt
                    ?: effectivePreview.allowConversationSystemPrompt,
                appliedItems = settled.appliedItems,
                subsequentDiffs = recheck.diffs,
                retainedPreview = if (recheck.diffs.isEmpty()) null else settled.preview,
            )
        }

        val ready = checkNotNull(capturedReady) { "Settings merge applied without captured plan" }
        val committedAt = clock()
        val settled = settleMergeApplied(
            operationId = request.operationId,
            expectedDbGen = effectivePreview.dbRestoreGeneration,
            expectedSettingsGen = effectivePreview.settingsRestoreGeneration,
            expectedFingerprint = fingerprint,
            ledgerOpId = ledgerOpId,
            applyRequest = request,
            fallbackUndoOpId = undoOpId,
            finalTargetAssistantName = ready.targetAssistantName,
            appliedItems = ready.appliedItems,
            createdAssistantSnapshot = ready.createdAssistantSnapshot,
            previousSelectedAssistantId = ready.previousSelectedAssistantId,
            committedAtMillis = committedAt,
        )
        rememberLastMergeAssistant(effectivePreview.targetAssistantId)

        DistillMergeApplyResult(
            status = DistillMergeApplyStatus.APPLIED,
            operationId = request.operationId,
            undoOperationId = settled?.undoOperationId ?: undoOpId,
            targetMode = effectivePreview.targetMode,
            targetAssistantId = effectivePreview.targetAssistantId,
            targetAssistantName = ready.targetAssistantName,
            allowConversationSystemPrompt = ready.allowConversationSystemPrompt,
            appliedItems = ready.appliedItems,
        )
    }

    /**
     * Selectively undo a committed merge using its independent [DistillMergeUndoRequest.undoOperationId].
     * Reverts only entries still matching their post-merge state and keeps newly created assistants
     * that were subsequently edited. Never replays across a restore generation change.
     */
    suspend fun undo(
        request: DistillMergeUndoRequest,
        actor: MutationActor = MutationActor.APP,
    ): DistillMergeUndoResult = distillPublicationMutex.withLock {
        val initialMergeRecord = loadOperationRecord(request.mergeOperationId)
            ?.takeIf { it.domain == DistillMergeDefaults.OPERATION_DOMAIN_MERGE }
            ?: return@withLock DistillMergeUndoResult(
                status = DistillMergeUndoStatus.NOT_FOUND,
                mergeOperationId = request.mergeOperationId,
                message = "MERGE_RECORD_NOT_FOUND",
            )

        val initialMergePayload = decodeMergePayload(initialMergeRecord.payloadJson)
            ?: return@withLock DistillMergeUndoResult(
                status = DistillMergeUndoStatus.INCOMPLETE_BASIS,
                mergeOperationId = request.mergeOperationId,
                message = "MERGE_RECORD_CORRUPTED",
            )

        val undoOpId = request.undoOperationId?.takeIf { it.isNotBlank() }
            ?: initialMergePayload.undoOperationId?.takeIf { it.isNotBlank() }
            ?: return@withLock DistillMergeUndoResult(
                status = DistillMergeUndoStatus.INCOMPLETE_BASIS,
                mergeOperationId = request.mergeOperationId,
                targetAssistantId = initialMergePayload.preview.targetAssistantId,
                retainedPreview = initialMergePayload.preview,
                message = "MISSING_UNDO_OPERATION_ID",
            )

        if (undoOpId == request.mergeOperationId) {
            return@withLock DistillMergeUndoResult(
                status = DistillMergeUndoStatus.INCOMPLETE_BASIS,
                mergeOperationId = request.mergeOperationId,
                undoOperationId = undoOpId,
                targetAssistantId = initialMergePayload.preview.targetAssistantId,
                retainedPreview = initialMergePayload.preview,
                message = "UNDO_ID_MUST_BE_INDEPENDENT",
            )
        }

        // Strict lock hierarchy: merge:<mergeId> -> undo:<undoId>.
        lockFor("undo:$undoOpId").withLock {
            val readSnap = withContext(Dispatchers.IO) {
                database.withTransaction {
                    val mergeRec = loadOperationRecordInTx(request.mergeOperationId)
                        ?.takeIf { it.domain == DistillMergeDefaults.OPERATION_DOMAIN_MERGE }
                    val mergePay = mergeRec?.let { decodeMergePayload(it.payloadJson) }
                    val rawUndoRec = loadOperationRecordInTx(undoOpId)
                    val priorUndos = if (mergePay != null) {
                        findUndosForMergeInTx(
                            mergeOperationId = request.mergeOperationId,
                            targetAssistantId = mergePay.preview.targetAssistantId,
                            hintedUndoOpId = mergePay.undoOperationId,
                            expectedDbGen = mergePay.preview.dbRestoreGeneration,
                            expectedSettingsGen = mergePay.preview.settingsRestoreGeneration,
                        )
                    } else {
                        emptyList()
                    }
                    UndoReadSnapshot(mergeRec, rawUndoRec, priorUndos)
                }
            }

            val mergeRecord = readSnap.mergeRecord
                ?: return@withLock DistillMergeUndoResult(
                    status = DistillMergeUndoStatus.NOT_FOUND,
                    mergeOperationId = request.mergeOperationId,
                    undoOperationId = undoOpId,
                    message = "MERGE_RECORD_NOT_FOUND",
                )

            val mergePayload = decodeMergePayload(mergeRecord.payloadJson)
                ?: return@withLock DistillMergeUndoResult(
                    status = DistillMergeUndoStatus.INCOMPLETE_BASIS,
                    mergeOperationId = request.mergeOperationId,
                    undoOperationId = undoOpId,
                    message = "MERGE_RECORD_CORRUPTED",
                )

            val undoLedgerOpId = DistillMergePlanner.ledgerOperationId(
                kind = "undo",
                operationId = undoOpId,
                dbRestoreGeneration = mergePayload.preview.dbRestoreGeneration,
                settingsRestoreGeneration = mergePayload.preview.settingsRestoreGeneration,
            )

            // Step 1: Verify BOTH restore generations + settingsEpoch BEFORE checking receipts.
            val curDbGen = withContext(Dispatchers.IO) { dbRestoreGenerationProvider() }
            val settingsSnap = settingsStore.readDistillSettingsSnapshot(undoLedgerOpId)
            if (curDbGen != mergePayload.preview.dbRestoreGeneration ||
                settingsSnap.settingsRestoreGeneration != mergePayload.preview.settingsRestoreGeneration ||
                settingsSnap.settingsEpoch != mergePayload.preview.settingsEpoch
            ) {
                return@withLock DistillMergeUndoResult(
                    status = DistillMergeUndoStatus.STALE_GENERATION,
                    mergeOperationId = request.mergeOperationId,
                    undoOperationId = undoOpId,
                    targetAssistantId = mergePayload.preview.targetAssistantId,
                    retainedPreview = mergePayload.preview,
                    message = "RESTORE_GENERATION_CHANGED",
                )
            }

            if (mergeRecord.status != DistillOperationStatus.APPLIED) {
                return@withLock DistillMergeUndoResult(
                    status = DistillMergeUndoStatus.NOT_APPLIED,
                    mergeOperationId = request.mergeOperationId,
                    undoOperationId = undoOpId,
                    targetAssistantId = mergePayload.preview.targetAssistantId,
                    retainedPreview = mergePayload.preview,
                    message = "MERGE_NOT_APPLIED",
                )
            }

            // Verify complete audit basis before attempting any rollback.
            val hasBasis = mergePayload.appliedItems.isNotEmpty() &&
                (mergePayload.preview.targetMode != DistillMergeTargetMode.CREATE_NEW ||
                    mergePayload.createdAssistantSnapshot != null)
            if (!hasBasis) {
                return@withLock DistillMergeUndoResult(
                    status = DistillMergeUndoStatus.INCOMPLETE_BASIS,
                    mergeOperationId = request.mergeOperationId,
                    undoOperationId = undoOpId,
                    targetAssistantId = mergePayload.preview.targetAssistantId,
                    retainedPreview = mergePayload.preview,
                    message = "INCOMPLETE_MERGE_AUDIT_BASIS",
                )
            }

            val undoFingerprint = DistillMergePlanner.computeUndoFingerprint(
                mergeOperationId = request.mergeOperationId,
                undoOperationId = undoOpId,
                dbRestoreGeneration = mergePayload.preview.dbRestoreGeneration,
                settingsRestoreGeneration = mergePayload.preview.settingsRestoreGeneration,
                settingsEpoch = mergePayload.preview.settingsEpoch,
                targetMode = mergePayload.preview.targetMode,
                targetAssistantId = mergePayload.preview.targetAssistantId,
                appliedItems = mergePayload.appliedItems,
            )

            // Step 2: Validate existing undo row domain, ownership, generations, and fingerprint.
            val rawUndoRecord = readSnap.rawUndoRecord
            val existingUndoPayload = if (rawUndoRecord != null) {
                if (rawUndoRecord.domain != DistillMergeDefaults.OPERATION_DOMAIN_UNDO) {
                    return@withLock DistillMergeUndoResult(
                        status = DistillMergeUndoStatus.INCOMPLETE_BASIS,
                        mergeOperationId = request.mergeOperationId,
                        undoOperationId = undoOpId,
                        targetAssistantId = mergePayload.preview.targetAssistantId,
                        retainedPreview = mergePayload.preview,
                        message = "UNDO_OPERATION_ID_DOMAIN_CONFLICT",
                    )
                }
                if (rawUndoRecord.restoreGeneration != mergePayload.preview.dbRestoreGeneration ||
                    rawUndoRecord.settingsRestoreGeneration != mergePayload.preview.settingsRestoreGeneration
                ) {
                    return@withLock DistillMergeUndoResult(
                        status = DistillMergeUndoStatus.STALE_GENERATION,
                        mergeOperationId = request.mergeOperationId,
                        undoOperationId = undoOpId,
                        targetAssistantId = mergePayload.preview.targetAssistantId,
                        retainedPreview = mergePayload.preview,
                        message = "RESTORE_GENERATION_CHANGED",
                    )
                }
                val decoded = decodeUndoPayload(rawUndoRecord.payloadJson)
                if (decoded == null ||
                    decoded.mergeOperationId != request.mergeOperationId ||
                    rawUndoRecord.targetId != mergePayload.preview.targetAssistantId
                ) {
                    return@withLock DistillMergeUndoResult(
                        status = DistillMergeUndoStatus.INCOMPLETE_BASIS,
                        mergeOperationId = request.mergeOperationId,
                        undoOperationId = undoOpId,
                        targetAssistantId = mergePayload.preview.targetAssistantId,
                        retainedPreview = mergePayload.preview,
                        message = "UNDO_OPERATION_ID_CONFLICT",
                    )
                }
                if (rawUndoRecord.fingerprint.isNotEmpty() && rawUndoRecord.fingerprint != undoFingerprint) {
                    return@withLock DistillMergeUndoResult(
                        status = DistillMergeUndoStatus.INCOMPLETE_BASIS,
                        mergeOperationId = request.mergeOperationId,
                        undoOperationId = undoOpId,
                        targetAssistantId = mergePayload.preview.targetAssistantId,
                        retainedPreview = mergePayload.preview,
                        message = "UNDO_FINGERPRINT_MISMATCH",
                    )
                }
                decoded
            } else {
                null
            }

            // Reject invoking undo under a second undoOperationId if this merge was already undone by another ID.
            for ((otherRecord, otherPayload) in readSnap.priorUndosForMerge) {
                if (otherRecord.operationId == undoOpId) continue
                val otherLedgerId = otherPayload.ledgerOperationId.ifBlank {
                    DistillMergePlanner.ledgerOperationId(
                        kind = "undo",
                        operationId = otherRecord.operationId,
                        dbRestoreGeneration = mergePayload.preview.dbRestoreGeneration,
                        settingsRestoreGeneration = mergePayload.preview.settingsRestoreGeneration,
                    )
                }
                val otherReceipt = settingsStore.readDistillSettingsSnapshot(otherLedgerId).receipt
                val otherReceiptMatched = otherReceipt != null &&
                    otherReceipt.epoch == mergePayload.preview.settingsEpoch
                if (otherRecord.status == DistillOperationStatus.APPLIED || otherReceiptMatched) {
                    return@withLock DistillMergeUndoResult(
                        status = DistillMergeUndoStatus.INCOMPLETE_BASIS,
                        mergeOperationId = request.mergeOperationId,
                        undoOperationId = otherRecord.operationId,
                        targetAssistantId = mergePayload.preview.targetAssistantId,
                        retainedPreview = mergePayload.preview,
                        message = "MERGE_ALREADY_UNDONE",
                    )
                }
            }

            val receipt = settingsSnap.receipt
            if (receipt != null &&
                (receipt.epoch != mergePayload.preview.settingsEpoch || receipt.requestFingerprint != undoFingerprint)
            ) {
                return@withLock DistillMergeUndoResult(
                    status = DistillMergeUndoStatus.INCOMPLETE_BASIS,
                    mergeOperationId = request.mergeOperationId,
                    undoOperationId = undoOpId,
                    targetAssistantId = mergePayload.preview.targetAssistantId,
                    retainedPreview = mergePayload.preview,
                    message = "UNDO_RECEIPT_FINGERPRINT_MISMATCH",
                )
            }

            if (receipt != null || rawUndoRecord?.status == DistillOperationStatus.APPLIED) {
                val settledUndo = if (rawUndoRecord == null || rawUndoRecord.status != DistillOperationStatus.APPLIED) {
                    settleUndoApplied(
                        mergeOperationId = request.mergeOperationId,
                        undoOperationId = undoOpId,
                        ledgerOperationId = undoLedgerOpId,
                        expectedDbGen = mergePayload.preview.dbRestoreGeneration,
                        expectedSettingsGen = mergePayload.preview.settingsRestoreGeneration,
                        expectedSettingsEpoch = mergePayload.preview.settingsEpoch,
                        targetAssistantId = mergePayload.preview.targetAssistantId,
                        undoFingerprint = undoFingerprint,
                        assistantDeleted = existingUndoPayload?.assistantDeleted,
                        assistantKeptBecauseModified = existingUndoPayload?.assistantKeptBecauseModified,
                        items = existingUndoPayload?.items,
                        committedAtMillis = existingUndoPayload?.committedAtMillis ?: clock(),
                    ) ?: existingUndoPayload
                } else {
                    existingUndoPayload
                }
                val diffs = if (settledUndo != null) {
                    DistillMergePlanner.computePostUndoDiffs(settingsSnap.settings, mergePayload, settledUndo)
                } else {
                    emptyList()
                }
                return@withLock DistillMergeUndoResult(
                    status = if (diffs.isEmpty()) {
                        DistillMergeUndoStatus.REPLAYED
                    } else {
                        DistillMergeUndoStatus.UNDONE_SUBSEQUENTLY_MODIFIED
                    },
                    mergeOperationId = request.mergeOperationId,
                    undoOperationId = undoOpId,
                    targetAssistantId = mergePayload.preview.targetAssistantId,
                    assistantDeleted = settledUndo?.assistantDeleted ?: false,
                    assistantKeptBecauseModified = settledUndo?.assistantKeptBecauseModified ?: false,
                    items = settledUndo?.items.orEmpty(),
                    subsequentDiffs = diffs,
                    retainedPreview = if (diffs.isEmpty()) null else mergePayload.preview,
                )
            }

            // Step 3: Record pending undo intent in Room BEFORE Settings commit with transactional domain/ownership check.
            val pendingUndoPayload = DistillMergeUndoRecordPayload(
                mergeOperationId = request.mergeOperationId,
                undoOperationId = undoOpId,
                ledgerOperationId = undoLedgerOpId,
                settingsEpoch = mergePayload.preview.settingsEpoch,
                targetAssistantId = mergePayload.preview.targetAssistantId,
            )
            when (
                val bind = bindUndoPending(
                    pendingPayload = pendingUndoPayload,
                    expectedDbGen = mergePayload.preview.dbRestoreGeneration,
                    expectedSettingsGen = mergePayload.preview.settingsRestoreGeneration,
                    undoFingerprint = undoFingerprint,
                )
            ) {
                is UndoBindResult.Bound -> Unit
                is UndoBindResult.AlreadyApplied -> {
                    val postSnap = settingsStore.readDistillSettingsSnapshot(undoLedgerOpId)
                    val diffs = if (bind.payload != null) {
                        DistillMergePlanner.computePostUndoDiffs(postSnap.settings, mergePayload, bind.payload)
                    } else {
                        emptyList()
                    }
                    return@withLock DistillMergeUndoResult(
                        status = if (diffs.isEmpty()) {
                            DistillMergeUndoStatus.REPLAYED
                        } else {
                            DistillMergeUndoStatus.UNDONE_SUBSEQUENTLY_MODIFIED
                        },
                        mergeOperationId = request.mergeOperationId,
                        undoOperationId = undoOpId,
                        targetAssistantId = mergePayload.preview.targetAssistantId,
                        assistantDeleted = bind.payload?.assistantDeleted ?: false,
                        assistantKeptBecauseModified = bind.payload?.assistantKeptBecauseModified ?: false,
                        items = bind.payload?.items.orEmpty(),
                        subsequentDiffs = diffs,
                        retainedPreview = if (diffs.isEmpty()) null else mergePayload.preview,
                    )
                }
                is UndoBindResult.Rejected -> {
                    return@withLock DistillMergeUndoResult(
                        status = DistillMergeUndoStatus.INCOMPLETE_BASIS,
                        mergeOperationId = request.mergeOperationId,
                        undoOperationId = undoOpId,
                        targetAssistantId = mergePayload.preview.targetAssistantId,
                        retainedPreview = mergePayload.preview,
                        message = bind.reason,
                    )
                }
            }

            // Step 4: Single atomic Settings commit with in-lock generation check and selective rollback.
            var capturedPlan: DistillMergePlanner.SettingsUndoPlan? = null
            val outcome = try {
                settingsStore.mutateForDistill(
                    operationId = undoLedgerOpId,
                    requestFingerprint = undoFingerprint,
                    expectedSettingsEpoch = mergePayload.preview.settingsEpoch,
                    expectedSettingsRestoreGeneration = mergePayload.preview.settingsRestoreGeneration,
                    actor = actor,
                ) { currentSettings ->
                    val plan = DistillMergePlanner.planUndoInSettings(currentSettings, mergePayload)
                    capturedPlan = plan
                    plan.nextSettings
                }
            } catch (conflict: MutationConflictException) {
                val latestDbGen = withContext(Dispatchers.IO) { dbRestoreGenerationProvider() }
                val latestSnap = settingsStore.readDistillSettingsSnapshot(undoLedgerOpId)
                val generationChanged = latestDbGen != mergePayload.preview.dbRestoreGeneration ||
                    latestSnap.settingsRestoreGeneration != mergePayload.preview.settingsRestoreGeneration ||
                    latestSnap.settingsEpoch != mergePayload.preview.settingsEpoch
                return@withLock DistillMergeUndoResult(
                    status = if (generationChanged) {
                        DistillMergeUndoStatus.STALE_GENERATION
                    } else {
                        DistillMergeUndoStatus.INCOMPLETE_BASIS
                    },
                    mergeOperationId = request.mergeOperationId,
                    undoOperationId = undoOpId,
                    targetAssistantId = mergePayload.preview.targetAssistantId,
                    retainedPreview = mergePayload.preview,
                    message = conflict.message,
                )
            } catch (e: IllegalStateException) {
                return@withLock DistillMergeUndoResult(
                    status = DistillMergeUndoStatus.INCOMPLETE_BASIS,
                    mergeOperationId = request.mergeOperationId,
                    undoOperationId = undoOpId,
                    targetAssistantId = mergePayload.preview.targetAssistantId,
                    retainedPreview = mergePayload.preview,
                    message = e.message,
                )
            }

            if (outcome == MutationOutcome.REPLAYED) {
                val postSnap = settingsStore.readDistillSettingsSnapshot(undoLedgerOpId)
                val savedPayload = settleUndoApplied(
                    mergeOperationId = request.mergeOperationId,
                    undoOperationId = undoOpId,
                    ledgerOperationId = undoLedgerOpId,
                    expectedDbGen = mergePayload.preview.dbRestoreGeneration,
                    expectedSettingsGen = mergePayload.preview.settingsRestoreGeneration,
                    expectedSettingsEpoch = mergePayload.preview.settingsEpoch,
                    targetAssistantId = mergePayload.preview.targetAssistantId,
                    undoFingerprint = undoFingerprint,
                    assistantDeleted = null,
                    assistantKeptBecauseModified = null,
                    items = null,
                    committedAtMillis = clock(),
                )
                val diffs = if (savedPayload != null) {
                    DistillMergePlanner.computePostUndoDiffs(postSnap.settings, mergePayload, savedPayload)
                } else {
                    emptyList()
                }
                return@withLock DistillMergeUndoResult(
                    status = if (diffs.isEmpty()) {
                        DistillMergeUndoStatus.REPLAYED
                    } else {
                        DistillMergeUndoStatus.UNDONE_SUBSEQUENTLY_MODIFIED
                    },
                    mergeOperationId = request.mergeOperationId,
                    undoOperationId = undoOpId,
                    targetAssistantId = mergePayload.preview.targetAssistantId,
                    assistantDeleted = savedPayload?.assistantDeleted ?: false,
                    assistantKeptBecauseModified = savedPayload?.assistantKeptBecauseModified ?: false,
                    items = savedPayload?.items.orEmpty(),
                    subsequentDiffs = diffs,
                    retainedPreview = if (diffs.isEmpty()) null else mergePayload.preview,
                )
            }

            val plan = checkNotNull(capturedPlan) { "Undo applied without captured plan" }
            val committedAt = clock()
            settleUndoApplied(
                mergeOperationId = request.mergeOperationId,
                undoOperationId = undoOpId,
                ledgerOperationId = undoLedgerOpId,
                expectedDbGen = mergePayload.preview.dbRestoreGeneration,
                expectedSettingsGen = mergePayload.preview.settingsRestoreGeneration,
                expectedSettingsEpoch = mergePayload.preview.settingsEpoch,
                targetAssistantId = mergePayload.preview.targetAssistantId,
                undoFingerprint = undoFingerprint,
                assistantDeleted = plan.assistantDeleted,
                assistantKeptBecauseModified = plan.assistantKeptBecauseModified,
                items = plan.items,
                committedAtMillis = committedAt,
            )

            val anySkipped = plan.assistantKeptBecauseModified || plan.items.any {
                it.status == DistillMergeUndoItemStatus.SKIPPED_MODIFIED ||
                    it.status == DistillMergeUndoItemStatus.SKIPPED_MISSING
            }
            val status = if (anySkipped) DistillMergeUndoStatus.UNDONE_PARTIAL else DistillMergeUndoStatus.UNDONE

            DistillMergeUndoResult(
                status = status,
                mergeOperationId = request.mergeOperationId,
                undoOperationId = undoOpId,
                targetAssistantId = mergePayload.preview.targetAssistantId,
                assistantDeleted = plan.assistantDeleted,
                assistantKeptBecauseModified = plan.assistantKeptBecauseModified,
                items = plan.items,
            )
        }
    }

    /**
     * Read-only reopen/recovery check: verifies facts against both generations, ledger receipts,
     * and live assistant entries. NEVER auto-executes a pending merge or old undo.
     */
    suspend fun verifyMergeOperation(operationId: String): DistillMergeVerificationResult {
        val snapshot = withContext(Dispatchers.IO) {
            database.withTransaction {
                val mergeRec = loadOperationRecordInTx(operationId)
                    ?.takeIf { it.domain == DistillMergeDefaults.OPERATION_DOMAIN_MERGE }
                    ?: return@withTransaction VerifyReadSnapshot(null, null)
                val mergePay = decodeMergePayload(mergeRec.payloadJson)
                    ?: return@withTransaction VerifyReadSnapshot(mergeRec, null)
                val matchedUndo = findUndosForMergeInTx(
                    mergeOperationId = operationId,
                    targetAssistantId = mergePay.preview.targetAssistantId,
                    hintedUndoOpId = mergePay.undoOperationId,
                    expectedDbGen = mergePay.preview.dbRestoreGeneration,
                    expectedSettingsGen = mergePay.preview.settingsRestoreGeneration,
                ).firstOrNull()?.let { (rec, pay) -> rec to pay }
                VerifyReadSnapshot(mergeRec, matchedUndo)
            }
        }

        val record = snapshot.mergeRecord
            ?: return DistillMergeVerificationResult(
                operationId = operationId,
                state = DistillMergeReconcileState.NOT_FOUND,
            )

        val payload = decodeMergePayload(record.payloadJson)
            ?: return DistillMergeVerificationResult(
                operationId = operationId,
                state = DistillMergeReconcileState.INCOMPLETE_BASIS,
                message = "MERGE_RECORD_CORRUPTED",
            )

        val curDbGen = withContext(Dispatchers.IO) { dbRestoreGenerationProvider() }
        val ledgerOpId = payload.ledgerOperationId.ifBlank {
            DistillMergePlanner.ledgerOperationId(
                kind = "merge",
                operationId = operationId,
                dbRestoreGeneration = payload.preview.dbRestoreGeneration,
                settingsRestoreGeneration = payload.preview.settingsRestoreGeneration,
            )
        }
        val settingsSnap = settingsStore.readDistillSettingsSnapshot(ledgerOpId)
        if (curDbGen != payload.preview.dbRestoreGeneration ||
            settingsSnap.settingsRestoreGeneration != payload.preview.settingsRestoreGeneration ||
            settingsSnap.settingsEpoch != payload.preview.settingsEpoch
        ) {
            return DistillMergeVerificationResult(
                operationId = operationId,
                state = DistillMergeReconcileState.STALE_GENERATION,
                undoOperationId = snapshot.matchingUndo?.first?.operationId ?: payload.undoOperationId,
                targetAssistantId = payload.preview.targetAssistantId,
                targetAssistantName = payload.finalTargetAssistantName.ifBlank { payload.preview.targetAssistantName },
                retainedPreview = payload.preview,
                message = "RESTORE_GENERATION_CHANGED",
            )
        }

        if (record.status == DistillOperationStatus.EXPIRED) {
            return DistillMergeVerificationResult(
                operationId = operationId,
                state = DistillMergeReconcileState.STALE_GENERATION,
                undoOperationId = snapshot.matchingUndo?.first?.operationId ?: payload.undoOperationId,
                targetAssistantId = payload.preview.targetAssistantId,
                targetAssistantName = payload.finalTargetAssistantName.ifBlank { payload.preview.targetAssistantName },
                retainedPreview = payload.preview,
                message = "MERGE_OPERATION_EXPIRED",
            )
        }

        // Check whether the merge was already undone (via default or explicit undoOperationId).
        val undoRecord = snapshot.matchingUndo?.first
        val undoPayload = snapshot.matchingUndo?.second
        val effectiveUndoOpId = undoRecord?.operationId ?: payload.undoOperationId?.takeIf { it.isNotBlank() }
        if (!effectiveUndoOpId.isNullOrBlank()) {
            val undoLedgerOpId = undoPayload?.ledgerOperationId?.takeIf { it.isNotBlank() }
                ?: DistillMergePlanner.ledgerOperationId(
                    kind = "undo",
                    operationId = effectiveUndoOpId,
                    dbRestoreGeneration = payload.preview.dbRestoreGeneration,
                    settingsRestoreGeneration = payload.preview.settingsRestoreGeneration,
                )
            val undoSnap = settingsStore.readDistillSettingsSnapshot(undoLedgerOpId)
            val undoReceipt = undoSnap.receipt
            val expectedUndoFingerprint = undoRecord?.fingerprint?.takeIf { it.isNotBlank() }
                ?: if (payload.appliedItems.isNotEmpty()) {
                    DistillMergePlanner.computeUndoFingerprint(
                        mergeOperationId = operationId,
                        undoOperationId = effectiveUndoOpId,
                        dbRestoreGeneration = payload.preview.dbRestoreGeneration,
                        settingsRestoreGeneration = payload.preview.settingsRestoreGeneration,
                        settingsEpoch = payload.preview.settingsEpoch,
                        targetMode = payload.preview.targetMode,
                        targetAssistantId = payload.preview.targetAssistantId,
                        appliedItems = payload.appliedItems,
                    )
                } else {
                    null
                }
            val undoReceiptValid = undoReceipt != null &&
                undoReceipt.epoch == payload.preview.settingsEpoch &&
                (expectedUndoFingerprint == null || undoReceipt.requestFingerprint == expectedUndoFingerprint)
            if (undoReceipt != null && !undoReceiptValid) {
                return DistillMergeVerificationResult(
                    operationId = operationId,
                    state = DistillMergeReconcileState.INCOMPLETE_BASIS,
                    undoOperationId = effectiveUndoOpId,
                    targetAssistantId = payload.preview.targetAssistantId,
                    targetAssistantName = payload.finalTargetAssistantName.ifBlank { payload.preview.targetAssistantName },
                    retainedPreview = payload.preview,
                    message = "UNDO_RECEIPT_FINGERPRINT_MISMATCH",
                )
            }
            if (undoRecord?.status == DistillOperationStatus.APPLIED || undoReceiptValid) {
                val diffs = if (undoPayload != null) {
                    DistillMergePlanner.computePostUndoDiffs(undoSnap.settings, payload, undoPayload)
                } else {
                    emptyList()
                }
                return DistillMergeVerificationResult(
                    operationId = operationId,
                    state = if (diffs.isEmpty()) {
                        DistillMergeReconcileState.UNDONE_EXACT
                    } else {
                        DistillMergeReconcileState.UNDONE_SUBSEQUENTLY_MODIFIED
                    },
                    undoOperationId = effectiveUndoOpId,
                    targetAssistantId = payload.preview.targetAssistantId,
                    targetAssistantName = payload.finalTargetAssistantName.ifBlank { payload.preview.targetAssistantName },
                    matchedViaReceipt = undoReceiptValid,
                    matchedViaStableIds = undoRecord?.status == DistillOperationStatus.APPLIED,
                    diffs = diffs,
                    retainedPreview = if (diffs.isEmpty()) null else payload.preview,
                )
            }
        }

        if (record.fingerprint.isEmpty() && payload.applyRequest == null && record.status == DistillOperationStatus.PENDING) {
            return DistillMergeVerificationResult(
                operationId = operationId,
                state = DistillMergeReconcileState.PREVIEW_ONLY,
                targetAssistantId = payload.preview.targetAssistantId,
                targetAssistantName = payload.preview.targetAssistantName,
                retainedPreview = payload.preview,
            )
        }

        val expectedFingerprint = record.fingerprint.ifBlank {
            val effective = payload.applyRequest?.let {
                DistillMergePlanner.resolveEffectivePreviewForApply(payload.preview, it)
            } ?: payload.preview
            DistillMergePlanner.computeMergeFingerprint(effective)
        }
        val liveCheck = DistillMergePlanner.verifyMergeAgainstSettings(
            settings = settingsSnap.settings,
            payload = payload,
            receipt = settingsSnap.receipt,
            expectedSettingsEpoch = payload.preview.settingsEpoch,
            expectedFingerprint = expectedFingerprint,
            allowStableIdMatch = true,
            knownAppliedInRoom = record.status == DistillOperationStatus.APPLIED,
        )
        if (liveCheck.fingerprintMismatch) {
            return DistillMergeVerificationResult(
                operationId = operationId,
                state = DistillMergeReconcileState.INCOMPLETE_BASIS,
                undoOperationId = payload.undoOperationId,
                targetAssistantId = payload.preview.targetAssistantId,
                targetAssistantName = liveCheck.targetAssistantName,
                retainedPreview = payload.preview,
                message = "RECEIPT_FINGERPRINT_MISMATCH",
            )
        }
        if (liveCheck.appliedDetected || record.status == DistillOperationStatus.APPLIED) {
            return DistillMergeVerificationResult(
                operationId = operationId,
                state = if (liveCheck.diffs.isEmpty()) {
                    DistillMergeReconcileState.APPLIED_EXACT
                } else {
                    DistillMergeReconcileState.APPLIED_SUBSEQUENTLY_MODIFIED
                },
                undoOperationId = payload.undoOperationId,
                targetAssistantId = payload.preview.targetAssistantId,
                targetAssistantName = liveCheck.targetAssistantName,
                matchedViaReceipt = liveCheck.matchedViaReceipt,
                matchedViaStableIds = liveCheck.matchedViaStableIds,
                diffs = liveCheck.diffs,
                retainedPreview = if (liveCheck.diffs.isEmpty()) null else payload.preview,
            )
        }

        return DistillMergeVerificationResult(
            operationId = operationId,
            state = DistillMergeReconcileState.PENDING_NOT_APPLIED,
            undoOperationId = payload.undoOperationId,
            targetAssistantId = payload.preview.targetAssistantId,
            targetAssistantName = payload.preview.targetAssistantName,
            retainedPreview = payload.preview,
        )
    }

    suspend fun listMergeRecords(
        targetAssistantId: String? = null,
        limit: Int = 20,
    ): List<DistillMergeVerificationResult> {
        if (limit <= 0) return emptyList()
        val entities = withContext(Dispatchers.IO) {
            dao.listOperations(DistillMergeDefaults.OPERATION_DOMAIN_MERGE, targetAssistantId, limit)
        }
        return entities.map { verifyMergeOperation(it.operationId) }
    }

    // ---------- Transactional Room reads & conditional operation persistence (never nested with SettingsStore) ----------

    private sealed interface SourceResolution {
        data class Ok(val blocks: List<DistillMergePlanner.ResolvedSourceBlock>) : SourceResolution
        data class Missing(val styleId: String, val versionId: String? = null) : SourceResolution
    }

    /** Must be called inside `database.withTransaction`. */
    private suspend fun resolveSourceSpecInTx(
        spec: DistillMergeSourceSpec,
        fallbackOutputFormat: DistillOutputFormat,
        styleCache: MutableMap<String, DistillStyleDetail?>,
        versionCache: MutableMap<String, DistillVersionDetail?>,
    ): SourceResolution {
        val style = if (spec.styleId in styleCache) {
            styleCache[spec.styleId]
        } else {
            loadStyleDetailInTx(spec.styleId).also { styleCache[spec.styleId] = it }
        } ?: return SourceResolution.Missing(spec.styleId)

        suspend fun versionByIdInTx(id: String): DistillVersionDetail? {
            val loaded = if (id in versionCache) {
                versionCache[id]
            } else {
                loadVersionDetailInTx(id).also { versionCache[id] = it }
            }
            return loaded?.takeIf { it.summary.styleId == spec.styleId }
        }

        return when (spec.versionMode) {
            DistillMergeVersionMode.CURRENT -> SourceResolution.Ok(
                DistillMergePlanner.renderCurrentBlocks(style, fallbackOutputFormat, spec.blockIds),
            )

            DistillMergeVersionMode.SPECIFIC_VERSION -> {
                val verId = spec.versionId?.takeIf { it.isNotBlank() }
                    ?: return SourceResolution.Missing(spec.styleId, null)
                val version = versionByIdInTx(verId)
                    ?: return SourceResolution.Missing(spec.styleId, verId)
                SourceResolution.Ok(
                    DistillMergePlanner.renderVersionBlocks(
                        style = style,
                        version = version,
                        mode = DistillMergeVersionMode.SPECIFIC_VERSION,
                        fallbackOutputFormat = fallbackOutputFormat,
                        requestedBlockIds = spec.blockIds,
                    ),
                )
            }

            DistillMergeVersionMode.FINALIZED -> {
                val primaryVersionId = style.finalizedVersionId?.takeIf { it.isNotBlank() }
                val blockFinalMap = style.finalizedBlockVersions
                if (primaryVersionId == null && blockFinalMap.isEmpty()) {
                    return SourceResolution.Missing(spec.styleId, "finalized")
                }

                val primaryVersion = primaryVersionId?.let { versionByIdInTx(it) }
                if (blockFinalMap.isEmpty()) {
                    val v = primaryVersion ?: return SourceResolution.Missing(spec.styleId, primaryVersionId)
                    return SourceResolution.Ok(
                        DistillMergePlanner.renderVersionBlocks(
                            style = style,
                            version = v,
                            mode = DistillMergeVersionMode.FINALIZED,
                            fallbackOutputFormat = fallbackOutputFormat,
                            requestedBlockIds = spec.blockIds,
                        ),
                    )
                }

                // Per-block finalized version resolution: preserve each block's own frozen version.
                val orderedBlockIds = when {
                    spec.blockIds != null -> spec.blockIds.distinct()
                    else -> buildList {
                        val seen = HashSet<String>()
                        for (b in style.blocks) {
                            if ((b.id in blockFinalMap || primaryVersion != null) && seen.add(b.id)) add(b.id)
                        }
                        primaryVersion?.snapshot?.blocks?.forEach { b ->
                            if (seen.add(b.id)) add(b.id)
                        }
                        blockFinalMap.keys.forEach { id ->
                            if (seen.add(id)) add(id)
                        }
                    }
                }

                val resolved = ArrayList<DistillMergePlanner.ResolvedSourceBlock>(orderedBlockIds.size)
                for (blockId in orderedBlockIds) {
                    val verId = blockFinalMap[blockId] ?: primaryVersionId ?: continue
                    val version = versionByIdInTx(verId) ?: continue
                    resolved += DistillMergePlanner.renderVersionBlocks(
                        style = style,
                        version = version,
                        mode = DistillMergeVersionMode.FINALIZED,
                        fallbackOutputFormat = fallbackOutputFormat,
                        requestedBlockIds = listOf(blockId),
                    )
                }
                if (resolved.isEmpty()) {
                    SourceResolution.Missing(spec.styleId, primaryVersionId ?: "finalized")
                } else {
                    SourceResolution.Ok(resolved)
                }
            }
        }
    }

    /** Must be called inside `database.withTransaction`. */
    private suspend fun loadStyleDetailInTx(styleId: String): DistillStyleDetail? {
        val entity = dao.getStyle(styleId) ?: return null
        if (entity.deletedAt != null || entity.unfiled) return null
        val blockEntities = dao.listBlocks(styleId)
        val blocks = blockEntities.map { b ->
            DistillBlock(
                id = b.id,
                key = b.blockKey,
                title = b.title,
                content = DistillChunkCodec.readBlob(dao, b.contentBlobId),
                enabled = b.enabled,
                orderIndex = b.orderIndex,
                formatOverride = DistillEntityCodec.decodeBlockFormatOverride(b.formatOverrideJson),
                origin = DistillEntityCodec.decodeBlockOrigin(b.originJson),
                revision = b.revision,
                updatedAt = b.updatedAt,
            )
        }
        val templateSnapshot = entity.templateSnapshotBlobId?.takeIf { it.isNotBlank() }?.let { blobId ->
            DistillEntityCodec.decodeTemplateJson(DistillChunkCodec.readBlob(dao, blobId))
        }
        return DistillStyleDetail(
            id = entity.id,
            revision = entity.revision,
            name = entity.name,
            summary = entity.summary,
            effectiveSummary = entity.effectiveSummary,
            sourceMeta = DistillEntityCodec.decodeSourceMeta(entity.sourceMetaJson),
            tags = DistillEntityCodec.decodeStringList(entity.tagsJson),
            favorite = entity.favorite,
            manualOrder = entity.manualOrder,
            coverId = entity.coverId,
            blocks = blocks,
            templateId = entity.templateId,
            templateSnapshot = templateSnapshot,
            outputFormat = DistillEntityCodec.decodeOutputFormat(entity.outputFormatJson),
            finalizedVersionId = entity.finalizedVersionId,
            finalizedBlockVersions = DistillEntityCodec.decodeStringMap(entity.finalizedBlockVersionsJson),
            hasUnfinalizedChanges = entity.hasUnfinalizedChanges,
            deletedAt = entity.deletedAt,
            createdAt = entity.createdAt,
            updatedAt = entity.updatedAt,
        )
    }

    /** Must be called inside `database.withTransaction`. */
    private suspend fun loadVersionDetailInTx(versionId: String): DistillVersionDetail? {
        val entity = dao.getVersion(versionId) ?: return null
        val raw = DistillChunkCodec.readBlob(dao, entity.payloadBlobId)
        val snapshot = DistillEntityCodec.decodeVersionSnapshotJson(raw) ?: return null
        return DistillVersionDetail(
            summary = DistillEntityCodec.entityToVersionSummary(entity),
            snapshot = snapshot,
        )
    }

    /** Reads A's single canonical config key `"default"`. */
    private suspend fun loadConfigInTx(): DistillConfig {
        val entity = dao.getConfig(DISTILL_DEFAULT_CONFIG_KEY) ?: return DistillConfig()
        val decoded = DistillEntityCodec.decodeConfig(entity.payloadJson)
        val revision = maxOf(entity.revision, decoded.revision)
        return if (revision == decoded.revision) decoded else decoded.copy(revision = revision)
    }

    /**
     * Updates only `lastMergeAssistantId` under A's single `"default"` key:
     * merges onto the latest in-tx config and increments `revision` exactly once ONLY when changed.
     */
    private suspend fun rememberLastMergeAssistant(assistantId: String) {
        val normalized = assistantId.trim().takeIf { it.isNotEmpty() } ?: return
        val patch = DistillConfigPatch(
            updateLastMergeAssistantId = true,
            lastMergeAssistantId = normalized,
        )
        withContext(Dispatchers.IO) {
            database.withTransaction {
                val existing = dao.getConfig(DISTILL_DEFAULT_CONFIG_KEY)
                val current = DistillEntityCodec.decodeConfig(existing?.payloadJson)
                val candidate = DistillEntityCodec.applyConfigPatch(current, patch)
                if (existing != null && DistillEntityCodec.configBusinessEquals(current, candidate)) {
                    return@withTransaction
                }
                val baseRevision = existing?.let { maxOf(it.revision, current.revision) } ?: current.revision
                val now = clock()
                val next = candidate.copy(
                    revision = baseRevision + 1L,
                    updatedAt = now,
                )
                dao.upsertConfig(
                    DistillConfigEntity(
                        configKey = DISTILL_DEFAULT_CONFIG_KEY,
                        revision = next.revision,
                        payloadJson = JsonInstant.encodeToString(next),
                        updatedAt = now,
                    ),
                )
            }
        }
    }

    private suspend fun loadOperationRecord(operationId: String): DistillOperationRecord? =
        withContext(Dispatchers.IO) {
            database.withTransaction {
                loadOperationRecordInTx(operationId)
            }
        }

    /** Must be called inside `database.withTransaction`. */
    private suspend fun loadOperationRecordInTx(operationId: String): DistillOperationRecord? {
        val entity = dao.getOperation(operationId) ?: return null
        val payloadJson = DistillChunkCodec.readBlob(dao, entity.payloadBlobId)
        return DistillOperationRecord(
            operationId = entity.operationId,
            domain = entity.domain,
            targetId = entity.targetId,
            restoreGeneration = entity.restoreGeneration,
            settingsRestoreGeneration = entity.settingsRestoreGeneration,
            fingerprint = entity.fingerprint,
            status = DistillEntityCodec.parseOperationStatus(entity.status),
            payloadJson = payloadJson,
            createdAt = entity.createdAt,
            updatedAt = entity.updatedAt,
        )
    }

    /** Must be called inside `database.withTransaction`. */
    private suspend fun findUndosForMergeInTx(
        mergeOperationId: String,
        targetAssistantId: String,
        hintedUndoOpId: String?,
        expectedDbGen: String,
        expectedSettingsGen: String,
    ): List<Pair<DistillOperationRecord, DistillMergeUndoRecordPayload>> {
        val found = ArrayList<Pair<DistillOperationRecord, DistillMergeUndoRecordPayload>>()
        val seenIds = HashSet<String>()
        if (!hintedUndoOpId.isNullOrBlank()) {
            val hinted = loadOperationRecordInTx(hintedUndoOpId)?.takeIf {
                it.domain == DistillMergeDefaults.OPERATION_DOMAIN_UNDO &&
                    it.restoreGeneration == expectedDbGen &&
                    it.settingsRestoreGeneration == expectedSettingsGen
            }
            val decoded = hinted?.let { decodeUndoPayload(it.payloadJson) }
            if (hinted != null && decoded != null && decoded.mergeOperationId == mergeOperationId && seenIds.add(hinted.operationId)) {
                found += hinted to decoded
            }
        }
        val listed = dao.listOperations(
            domain = DistillMergeDefaults.OPERATION_DOMAIN_UNDO,
            targetId = targetAssistantId,
            limit = MAX_UNDO_SCAN_LIMIT,
        )
        for (entity in listed) {
            if (!seenIds.add(entity.operationId)) continue
            if (entity.restoreGeneration != expectedDbGen ||
                entity.settingsRestoreGeneration != expectedSettingsGen
            ) {
                continue
            }
            val payloadJson = DistillChunkCodec.readBlob(dao, entity.payloadBlobId)
            val decoded = decodeUndoPayload(payloadJson) ?: continue
            if (decoded.mergeOperationId != mergeOperationId) continue
            found += DistillOperationRecord(
                operationId = entity.operationId,
                domain = entity.domain,
                targetId = entity.targetId,
                restoreGeneration = entity.restoreGeneration,
                settingsRestoreGeneration = entity.settingsRestoreGeneration,
                fingerprint = entity.fingerprint,
                status = DistillEntityCodec.parseOperationStatus(entity.status),
                payloadJson = payloadJson,
                createdAt = entity.createdAt,
                updatedAt = entity.updatedAt,
            ) to decoded
        }
        return found.sortedByDescending { it.first.status == DistillOperationStatus.APPLIED }
    }

    /** Must be called inside `database.withTransaction`. */
    private suspend fun allocateFreshOperationIdInTx(): String {
        repeat(8) {
            val candidate = Uuid.random().toString()
            if (dao.getOperation(candidate) == null) return candidate
        }
        throw IllegalStateException("OPERATION_ID_COLLISION")
    }

    /**
     * Inserts a brand-new operation record inside an active Room transaction.
     * Refuses to overwrite any existing row regardless of domain or status.
     */
    private suspend fun insertNewOperationInTx(record: DistillOperationRecord) {
        check(dao.getOperation(record.operationId) == null) {
            "Operation record already exists: ${record.operationId}"
        }
        val newBlobId = DistillChunkCodec.writeBlob(dao, record.payloadJson)
        dao.upsertOperation(
            DistillOperationEntity(
                operationId = record.operationId,
                domain = record.domain,
                targetId = record.targetId,
                restoreGeneration = record.restoreGeneration,
                settingsRestoreGeneration = record.settingsRestoreGeneration,
                fingerprint = record.fingerprint,
                status = record.status.name,
                payloadBlobId = newBlobId,
                createdAt = record.createdAt,
                updatedAt = record.updatedAt,
            ),
        )
    }

    private suspend fun bindMergePreCommit(
        operationId: String,
        expectedDbGen: String,
        expectedSettingsGen: String,
        fingerprint: String,
        ledgerOpId: String,
        applyRequest: DistillMergeApplyRequest,
        candidateUndoOpId: String,
    ): MergePreCommitResult = withContext(Dispatchers.IO) {
        database.withTransaction {
            val existing = dao.getOperation(operationId)
                ?: return@withTransaction MergePreCommitResult.NotFound
            if (existing.domain != DistillMergeDefaults.OPERATION_DOMAIN_MERGE) {
                return@withTransaction MergePreCommitResult.NotFound
            }
            if (existing.restoreGeneration != expectedDbGen ||
                existing.settingsRestoreGeneration != expectedSettingsGen
            ) {
                return@withTransaction MergePreCommitResult.Expired
            }
            if (existing.fingerprint.isNotEmpty() && existing.fingerprint != fingerprint) {
                return@withTransaction MergePreCommitResult.FingerprintMismatch
            }
            val existingPayload = decodeMergePayload(DistillChunkCodec.readBlob(dao, existing.payloadBlobId))
                ?: return@withTransaction MergePreCommitResult.InvalidStatus
            val currentStatus = DistillOperationStatus.entries.firstOrNull { it.name == existing.status }
                ?: return@withTransaction MergePreCommitResult.InvalidStatus
            when (currentStatus) {
                DistillOperationStatus.APPLIED ->
                    return@withTransaction MergePreCommitResult.AlreadyApplied(existingPayload)
                DistillOperationStatus.EXPIRED ->
                    return@withTransaction MergePreCommitResult.Expired
                DistillOperationStatus.PENDING,
                DistillOperationStatus.CONFLICT,
                -> Unit
                DistillOperationStatus.FAILED,
                DistillOperationStatus.SUPERSEDED,
                -> return@withTransaction MergePreCommitResult.InvalidStatus
            }

            val resolvedUndoOpId = existingPayload.undoOperationId?.takeIf { it.isNotBlank() } ?: candidateUndoOpId
            val nextPayload = existingPayload.copy(
                ledgerOperationId = existingPayload.ledgerOperationId.ifBlank { ledgerOpId },
                applyRequest = existingPayload.applyRequest ?: applyRequest,
                undoOperationId = resolvedUndoOpId,
            )
            val now = clock()
            val newBlobId = DistillChunkCodec.writeBlob(dao, JsonInstant.encodeToString(nextPayload))
            dao.upsertOperation(
                existing.copy(
                    fingerprint = fingerprint,
                    status = DistillOperationStatus.PENDING.name,
                    payloadBlobId = newBlobId,
                    updatedAt = now,
                ),
            )
            if (existing.payloadBlobId != newBlobId) {
                DistillChunkCodec.deleteBlobIfUnreferenced(dao, existing.payloadBlobId)
            }
            MergePreCommitResult.Bound(nextPayload, resolvedUndoOpId)
        }
    }

    private suspend fun settleMergeApplied(
        operationId: String,
        expectedDbGen: String,
        expectedSettingsGen: String,
        expectedFingerprint: String,
        ledgerOpId: String,
        applyRequest: DistillMergeApplyRequest,
        fallbackUndoOpId: String,
        finalTargetAssistantName: String,
        appliedItems: List<DistillMergeAppliedItem>?,
        createdAssistantSnapshot: me.rerere.rikkihub.data.model.Assistant?,
        previousSelectedAssistantId: String?,
        committedAtMillis: Long,
    ): DistillMergeRecordPayload? = withContext(Dispatchers.IO) {
        database.withTransaction {
            val existing = dao.getOperation(operationId) ?: return@withTransaction null
            if (existing.domain != DistillMergeDefaults.OPERATION_DOMAIN_MERGE) return@withTransaction null
            if (existing.restoreGeneration != expectedDbGen ||
                existing.settingsRestoreGeneration != expectedSettingsGen
            ) {
                return@withTransaction null
            }
            if (existing.fingerprint.isNotEmpty() && existing.fingerprint != expectedFingerprint) {
                return@withTransaction null
            }
            val existingPayload = decodeMergePayload(DistillChunkCodec.readBlob(dao, existing.payloadBlobId))
                ?: return@withTransaction null
            val mergedPayload = existingPayload.copy(
                ledgerOperationId = existingPayload.ledgerOperationId.ifBlank { ledgerOpId },
                applyRequest = existingPayload.applyRequest ?: applyRequest,
                undoOperationId = existingPayload.undoOperationId?.takeIf { it.isNotBlank() } ?: fallbackUndoOpId,
                appliedItems = existingPayload.appliedItems.ifEmpty { appliedItems.orEmpty() },
                finalTargetAssistantName = existingPayload.finalTargetAssistantName.ifBlank { finalTargetAssistantName },
                createdAssistantSnapshot = existingPayload.createdAssistantSnapshot ?: createdAssistantSnapshot,
                previousSelectedAssistantId = existingPayload.previousSelectedAssistantId ?: previousSelectedAssistantId,
                committedAtMillis = existingPayload.committedAtMillis ?: committedAtMillis,
            )
            if (existing.status == DistillOperationStatus.APPLIED.name &&
                existing.fingerprint == expectedFingerprint &&
                mergedPayload == existingPayload
            ) {
                return@withTransaction existingPayload
            }
            val now = clock()
            val newBlobId = DistillChunkCodec.writeBlob(dao, JsonInstant.encodeToString(mergedPayload))
            dao.upsertOperation(
                existing.copy(
                    fingerprint = expectedFingerprint,
                    status = DistillOperationStatus.APPLIED.name,
                    payloadBlobId = newBlobId,
                    updatedAt = now,
                ),
            )
            if (existing.payloadBlobId != newBlobId) {
                DistillChunkCodec.deleteBlobIfUnreferenced(dao, existing.payloadBlobId)
            }
            mergedPayload
        }
    }

    private suspend fun transitionMergeStatusIfPending(
        operationId: String,
        expectedDbGen: String,
        expectedSettingsGen: String,
        expectedFingerprint: String,
        nextStatus: DistillOperationStatus,
    ) {
        withContext(Dispatchers.IO) {
            database.withTransaction {
                val existing = dao.getOperation(operationId) ?: return@withTransaction
                if (existing.domain != DistillMergeDefaults.OPERATION_DOMAIN_MERGE) return@withTransaction
                if (existing.restoreGeneration != expectedDbGen ||
                    existing.settingsRestoreGeneration != expectedSettingsGen
                ) {
                    return@withTransaction
                }
                if (existing.status != DistillOperationStatus.PENDING.name) return@withTransaction
                if (existing.fingerprint != expectedFingerprint) return@withTransaction
                dao.upsertOperation(
                    existing.copy(
                        status = nextStatus.name,
                        updatedAt = clock(),
                    ),
                )
            }
        }
    }

    private suspend fun markMergeExpiredIfMutable(
        operationId: String,
        expectedDbGen: String,
        expectedSettingsGen: String,
    ) {
        withContext(Dispatchers.IO) {
            database.withTransaction {
                val existing = dao.getOperation(operationId) ?: return@withTransaction
                if (existing.domain != DistillMergeDefaults.OPERATION_DOMAIN_MERGE) return@withTransaction
                if (existing.restoreGeneration != expectedDbGen ||
                    existing.settingsRestoreGeneration != expectedSettingsGen
                ) {
                    return@withTransaction
                }
                if (existing.status != DistillOperationStatus.PENDING.name &&
                    existing.status != DistillOperationStatus.CONFLICT.name
                ) {
                    return@withTransaction
                }
                dao.upsertOperation(
                    existing.copy(
                        status = DistillOperationStatus.EXPIRED.name,
                        updatedAt = clock(),
                    ),
                )
            }
        }
    }

    private suspend fun bindUndoPending(
        pendingPayload: DistillMergeUndoRecordPayload,
        expectedDbGen: String,
        expectedSettingsGen: String,
        undoFingerprint: String,
    ): UndoBindResult = withContext(Dispatchers.IO) {
        database.withTransaction {
            val existing = dao.getOperation(pendingPayload.undoOperationId)
            if (existing != null) {
                if (existing.domain != DistillMergeDefaults.OPERATION_DOMAIN_UNDO) {
                    return@withTransaction UndoBindResult.Rejected("UNDO_OPERATION_ID_DOMAIN_CONFLICT")
                }
                if (existing.targetId != pendingPayload.targetAssistantId ||
                    existing.restoreGeneration != expectedDbGen ||
                    existing.settingsRestoreGeneration != expectedSettingsGen
                ) {
                    return@withTransaction UndoBindResult.Rejected("UNDO_OPERATION_ID_CONFLICT")
                }
                if (existing.fingerprint.isNotEmpty() && existing.fingerprint != undoFingerprint) {
                    return@withTransaction UndoBindResult.Rejected("UNDO_FINGERPRINT_MISMATCH")
                }
                val existingPayload = decodeUndoPayload(DistillChunkCodec.readBlob(dao, existing.payloadBlobId))
                if (existingPayload == null || existingPayload.mergeOperationId != pendingPayload.mergeOperationId) {
                    return@withTransaction UndoBindResult.Rejected("UNDO_OPERATION_ID_CONFLICT")
                }
                if (existing.status == DistillOperationStatus.APPLIED.name) {
                    return@withTransaction UndoBindResult.AlreadyApplied(existingPayload)
                }
                if (existing.status != DistillOperationStatus.PENDING.name) {
                    return@withTransaction UndoBindResult.Rejected("UNDO_STATUS_REJECTED")
                }
                if (existing.fingerprint == undoFingerprint) {
                    return@withTransaction UndoBindResult.Bound(existingPayload)
                }
                val now = clock()
                val newBlobId = DistillChunkCodec.writeBlob(dao, JsonInstant.encodeToString(pendingPayload))
                dao.upsertOperation(
                    existing.copy(
                        fingerprint = undoFingerprint,
                        status = DistillOperationStatus.PENDING.name,
                        payloadBlobId = newBlobId,
                        updatedAt = now,
                    ),
                )
                if (existing.payloadBlobId != newBlobId) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, existing.payloadBlobId)
                }
                return@withTransaction UndoBindResult.Bound(pendingPayload)
            }

            val now = clock()
            val newBlobId = DistillChunkCodec.writeBlob(dao, JsonInstant.encodeToString(pendingPayload))
            dao.upsertOperation(
                DistillOperationEntity(
                    operationId = pendingPayload.undoOperationId,
                    domain = DistillMergeDefaults.OPERATION_DOMAIN_UNDO,
                    targetId = pendingPayload.targetAssistantId,
                    restoreGeneration = expectedDbGen,
                    settingsRestoreGeneration = expectedSettingsGen,
                    fingerprint = undoFingerprint,
                    status = DistillOperationStatus.PENDING.name,
                    payloadBlobId = newBlobId,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            UndoBindResult.Bound(pendingPayload)
        }
    }

    private suspend fun settleUndoApplied(
        mergeOperationId: String,
        undoOperationId: String,
        ledgerOperationId: String,
        expectedDbGen: String,
        expectedSettingsGen: String,
        expectedSettingsEpoch: Long,
        targetAssistantId: String,
        undoFingerprint: String,
        assistantDeleted: Boolean?,
        assistantKeptBecauseModified: Boolean?,
        items: List<DistillMergeUndoItemResult>?,
        committedAtMillis: Long,
    ): DistillMergeUndoRecordPayload? = withContext(Dispatchers.IO) {
        database.withTransaction {
            val existing = dao.getOperation(undoOperationId)
            val now = clock()
            if (existing != null) {
                if (existing.domain != DistillMergeDefaults.OPERATION_DOMAIN_UNDO) return@withTransaction null
                if (existing.targetId != targetAssistantId ||
                    existing.restoreGeneration != expectedDbGen ||
                    existing.settingsRestoreGeneration != expectedSettingsGen
                ) {
                    return@withTransaction null
                }
                if (existing.fingerprint.isNotEmpty() && existing.fingerprint != undoFingerprint) {
                    return@withTransaction null
                }
                val existingPayload = decodeUndoPayload(DistillChunkCodec.readBlob(dao, existing.payloadBlobId))
                    ?: return@withTransaction null
                if (existingPayload.mergeOperationId != mergeOperationId) return@withTransaction null
                val mergedPayload = if (existing.status == DistillOperationStatus.APPLIED.name) {
                    existingPayload
                } else {
                    existingPayload.copy(
                        ledgerOperationId = existingPayload.ledgerOperationId.ifBlank { ledgerOperationId },
                        assistantDeleted = assistantDeleted ?: existingPayload.assistantDeleted,
                        assistantKeptBecauseModified = assistantKeptBecauseModified ?: existingPayload.assistantKeptBecauseModified,
                        items = existingPayload.items.ifEmpty { items.orEmpty() },
                        committedAtMillis = existingPayload.committedAtMillis ?: committedAtMillis,
                    )
                }
                if (existing.status == DistillOperationStatus.APPLIED.name &&
                    existing.fingerprint == undoFingerprint
                ) {
                    return@withTransaction existingPayload
                }
                val newBlobId = DistillChunkCodec.writeBlob(dao, JsonInstant.encodeToString(mergedPayload))
                dao.upsertOperation(
                    existing.copy(
                        fingerprint = undoFingerprint,
                        status = DistillOperationStatus.APPLIED.name,
                        payloadBlobId = newBlobId,
                        updatedAt = now,
                    ),
                )
                if (existing.payloadBlobId != newBlobId) {
                    DistillChunkCodec.deleteBlobIfUnreferenced(dao, existing.payloadBlobId)
                }
                return@withTransaction mergedPayload
            }

            val finalPayload = DistillMergeUndoRecordPayload(
                mergeOperationId = mergeOperationId,
                undoOperationId = undoOperationId,
                ledgerOperationId = ledgerOperationId,
                settingsEpoch = expectedSettingsEpoch,
                targetAssistantId = targetAssistantId,
                assistantDeleted = assistantDeleted ?: false,
                assistantKeptBecauseModified = assistantKeptBecauseModified ?: false,
                items = items.orEmpty(),
                committedAtMillis = committedAtMillis,
            )
            val newBlobId = DistillChunkCodec.writeBlob(dao, JsonInstant.encodeToString(finalPayload))
            dao.upsertOperation(
                DistillOperationEntity(
                    operationId = undoOperationId,
                    domain = DistillMergeDefaults.OPERATION_DOMAIN_UNDO,
                    targetId = targetAssistantId,
                    restoreGeneration = expectedDbGen,
                    settingsRestoreGeneration = expectedSettingsGen,
                    fingerprint = undoFingerprint,
                    status = DistillOperationStatus.APPLIED.name,
                    payloadBlobId = newBlobId,
                    createdAt = now,
                    updatedAt = now,
                ),
            )
            finalPayload
        }
    }

    private fun decodeMergePayload(raw: String): DistillMergeRecordPayload? =
        raw.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<DistillMergeRecordPayload>(it) }.getOrNull()
        }

    private fun decodeUndoPayload(raw: String): DistillMergeUndoRecordPayload? =
        raw.takeIf { it.isNotBlank() }?.let {
            runCatching { JsonInstant.decodeFromString<DistillMergeUndoRecordPayload>(it) }.getOrNull()
        }

    private companion object {
        const val MAX_UNDO_SCAN_LIMIT = 50
    }
}
