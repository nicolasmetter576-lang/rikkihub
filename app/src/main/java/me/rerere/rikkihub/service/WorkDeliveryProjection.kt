package me.rerere.rikkihub.service

import kotlinx.serialization.Serializable
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.board.WorkAttempt
import me.rerere.rikkihub.data.board.WorkCoverage
import me.rerere.rikkihub.data.board.WorkDelivery
import me.rerere.rikkihub.data.board.WorkDiagnosis
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.board.WorkOperation
import me.rerere.rikkihub.data.board.WorkStage
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.board.WorkVersion
import me.rerere.rikkihub.data.board.diagnose
import me.rerere.rikkihub.data.board.internalRecord
import me.rerere.rikkihub.data.board.isReview
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.ui.hooks.DraftInsertion
import me.rerere.rikkihub.utils.JsonInstant

@Serializable
internal data class DeliveryByteRange(
    val start: Long,
    val end: Long,
)

/**
 * Display projection for per-item work delivery evidence and supplement routing.
 * Keeps submitted, verified model delivery, and execution status strictly separate,
 * and never promotes legacy WorkCoverage.FULL without DeliveryEvidence into verified delivery.
 */
internal data class WorkDeliveryItem(
    val key: String,
    val eventId: String?,
    val versionId: String,
    val label: String,
    val attempt: Int,
    val kind: String,
    val incoming: Boolean,
    val senderId: String?,
    val targetId: String,
    val submitted: String,
    val delivered: String,
    val executed: String,
    val retainedBytes: Long?,
    val totalBytes: Long,
    val missingStartBytes: Long?,
    val missingRanges: List<DeliveryByteRange> = emptyList(),
    val hasEvidence: Boolean,
    val discarded: Boolean,
    val sha256: String = "",
) {
    val needsSupplement: Boolean
        get() = incoming && !discarded && (delivered == "partial" || delivered == "missing")
}

internal data class ExtractedDeliveryClip(
    val text: String,
    val exactMissing: Boolean,
)

internal data class TurnWorkDelivery(
    val task: WorkTask,
    val attempt: Int,
    val request: String,
    val items: List<WorkDeliveryItem>,
    val destination: WorkSupplementDestination,
)

internal data class WorkDeliverySummary(
    val total: Int,
    val full: Int,
    val partial: Int,
    val missing: Int,
    val reference: Int,
    val unknown: Int,
) {
    val hasGaps: Boolean get() = partial > 0 || missing > 0
}

internal sealed interface WorkSupplementDestination {
    val mode: String

    data class TaskDraft(val taskId: String) : WorkSupplementDestination {
        override val mode: String = "task_draft"
    }

    data class MainChatDraft(
        val conversationId: String,
        val conversationTitle: String,
    ) : WorkSupplementDestination {
        override val mode: String = "main_chat_draft"
    }

    data object BlockedRedirected : WorkSupplementDestination {
        override val mode: String = "blocked_redirected"
    }

    data object BlockedRevoked : WorkSupplementDestination {
        override val mode: String = "blocked_revoked"
    }

    data object BlockedTargetMissing : WorkSupplementDestination {
        override val mode: String = "blocked_target_missing"
    }

    data object BlockedUnconfirmed : WorkSupplementDestination {
        override val mode: String = "blocked_unconfirmed"
    }
}

internal object WorkDeliveryProjection {
    private data class ClassifiedDelivery(
        val delivered: String,
        val retainedBytes: Long?,
        val missingStartBytes: Long?,
        val missingRanges: List<DeliveryByteRange>,
    )

    internal fun computeMissingRanges(readRanges: List<LongRange>, totalBytes: Long): List<DeliveryByteRange> {
        if (totalBytes <= 0L || readRanges.isEmpty()) return emptyList()
        val clamped = readRanges.mapNotNull { range ->
            if (range.isEmpty()) return@mapNotNull null
            val start = range.first.coerceIn(0L, totalBytes)
            val end = if (range.last >= totalBytes) totalBytes else (range.last + 1L).coerceIn(0L, totalBytes)
            if (start < end) start to end else null
        }.sortedBy { it.first }
        if (clamped.isEmpty()) return emptyList()
        val merged = mutableListOf<Pair<Long, Long>>()
        for ((start, end) in clamped) {
            val prev = merged.lastOrNull()
            if (prev == null || start > prev.second) {
                merged += start to end
            } else if (end > prev.second) {
                merged[merged.lastIndex] = prev.first to end
            }
        }
        val missing = mutableListOf<DeliveryByteRange>()
        var cursor = 0L
        for ((start, end) in merged) {
            if (cursor < start) missing += DeliveryByteRange(cursor, start)
            cursor = maxOf(cursor, end)
        }
        if (cursor < totalBytes) missing += DeliveryByteRange(cursor, totalBytes)
        return missing
    }

    private fun classifyEvidenceDelivery(proof: WorkLedger.DeliveryEvidence): ClassifiedDelivery {
        val safeTotal = proof.totalBytes.coerceAtLeast(0L)
        val safeRetained = proof.retainedBytes?.takeIf { it >= 0L }
        return when (proof.coverage) {
            WorkCoverage.REFERENCE -> ClassifiedDelivery("reference", null, null, emptyList())
            WorkCoverage.UNAVAILABLE -> ClassifiedDelivery(
                "missing", 0L, 0L, if (safeTotal > 0L) listOf(DeliveryByteRange(0L, safeTotal)) else emptyList(),
            )
            WorkCoverage.UNKNOWN -> ClassifiedDelivery("unknown", null, null, emptyList())
            WorkCoverage.FULL -> ClassifiedDelivery("full", safeRetained ?: safeTotal, null, emptyList())
            WorkCoverage.PARTIAL -> when {
                safeTotal == 0L -> ClassifiedDelivery("unknown", null, null, emptyList())
                safeRetained == null -> ClassifiedDelivery("partial", null, null, emptyList())
                safeRetained == 0L -> ClassifiedDelivery("missing", 0L, 0L, listOf(DeliveryByteRange(0L, safeTotal)))
                safeRetained < safeTotal -> {
                    val ranges = proof.ranges
                    if (ranges.isNotEmpty()) {
                        val missing = computeMissingRanges(ranges, safeTotal)
                        val tailStart = missing.singleOrNull()
                            ?.takeIf { it.start == safeRetained && it.end == safeTotal }?.start
                        ClassifiedDelivery("partial", safeRetained, tailStart, missing)
                    } else if (proof.source == "initial" || proof.source == "continuation") {
                        ClassifiedDelivery(
                            "partial", safeRetained, safeRetained,
                            listOf(DeliveryByteRange(safeRetained, safeTotal)),
                        )
                    } else {
                        // Without interval ranges or inline prefix provenance, never fabricate a suffix cut.
                        ClassifiedDelivery("partial", safeRetained, null, emptyList())
                    }
                }
                else -> ClassifiedDelivery("full", safeTotal, null, emptyList())
            }
        }
    }

    private fun classifyLegacyDelivery(
        coverage: WorkCoverage,
        sentBytes: Long?,
        totalBytes: Long,
    ): ClassifiedDelivery {
        val safeTotal = totalBytes.coerceAtLeast(0L)
        val safeSent = sentBytes?.takeIf { it >= 0L }
        return when (coverage) {
            WorkCoverage.REFERENCE -> ClassifiedDelivery("reference", null, null, emptyList())
            WorkCoverage.UNAVAILABLE -> ClassifiedDelivery(
                "missing", 0L, 0L, if (safeTotal > 0L) listOf(DeliveryByteRange(0L, safeTotal)) else emptyList(),
            )
            WorkCoverage.PARTIAL -> when {
                safeTotal == 0L -> ClassifiedDelivery("unknown", null, null, emptyList())
                safeSent == null -> ClassifiedDelivery("partial", null, null, emptyList())
                safeSent == 0L -> ClassifiedDelivery("missing", 0L, 0L, listOf(DeliveryByteRange(0L, safeTotal)))
                safeSent < safeTotal -> ClassifiedDelivery("partial", safeSent, null, emptyList())
                else -> ClassifiedDelivery("unknown", null, null, emptyList())
            }
            // Legacy WorkCoverage.FULL only proves submission, never verified model reading.
            WorkCoverage.FULL, WorkCoverage.UNKNOWN -> ClassifiedDelivery("unknown", null, null, emptyList())
        }
    }

    private fun submittedOfEvent(event: WorkDelivery, coverage: WorkCoverage): String = when {
        event.stage == WorkStage.DISCARDED -> "discarded"
        event.stage == WorkStage.PENDING || event.stage == WorkStage.CLAIMED -> "pending"
        event.stage == WorkStage.FAILED && event.sentAt == null -> "failed"
        coverage == WorkCoverage.REFERENCE -> "reference"
        coverage == WorkCoverage.UNAVAILABLE && event.sentAt == null -> "failed"
        else -> "submitted"
    }

    private fun executedOfStage(stage: WorkStage, isAgy: Boolean): String = when (stage) {
        // For AGY, batch workflow PROCESSED prevents re-claiming but does not prove per-item execution.
        WorkStage.PROCESSED -> if (isAgy) "unknown" else "processed"
        WorkStage.AWAKE -> "running"
        WorkStage.RECEIVED -> "received"
        WorkStage.SENT -> "sent"
        WorkStage.PENDING, WorkStage.CLAIMED -> "pending"
        WorkStage.FAILED -> "failed"
        WorkStage.DISCARDED -> "discarded"
        WorkStage.UNKNOWN -> "unknown"
    }

    private fun executedOfAttempt(status: WorkStatus?, isAgy: Boolean): String = when (status) {
        WorkStatus.COMPLETED -> if (isAgy) "unknown" else "processed"
        WorkStatus.RUNNING -> "running"
        WorkStatus.FAILED -> "failed"
        WorkStatus.STOPPED, WorkStatus.STOPPING -> "stopped"
        WorkStatus.QUEUED, WorkStatus.SLEEPING, WorkStatus.PAUSED -> "pending"
        WorkStatus.INTERRUPTED, WorkStatus.UNKNOWN, null -> "unknown"
    }

    fun isInternalDeliveryRecord(operation: WorkOperation): Boolean =
        operation.internalRecord && operation.name == "AGY_DELIVERY"

    internal fun decodeDeliveryProof(operation: WorkOperation): WorkLedger.AgyDelivery? {
        if (!isInternalDeliveryRecord(operation)) return null
        return runCatching { JsonInstant.decodeFromString<WorkLedger.AgyDelivery>(operation.scope) }.getOrNull()
            ?.takeIf { it.format == 1 && it.items.all { item -> item.attempt == operation.attempt && item.validCoverage() } }
    }

    internal fun extractMissingClip(
        item: WorkDeliveryItem,
        rawText: String,
        hasher: (String) -> String = CliPrompts::hash,
    ): ExtractedDeliveryClip? {
        if (rawText.isEmpty()) return null
        val actualBytes = rawText.encodeToByteArray().size.toLong()
        val matchesVersion = (item.totalBytes <= 0L || actualBytes == item.totalBytes) &&
            (item.sha256.isEmpty() || hasher(rawText) == item.sha256)
        if (item.delivered == "missing") {
            return ExtractedDeliveryClip(rawText, exactMissing = matchesVersion)
        }
        if (item.delivered != "partial") {
            return ExtractedDeliveryClip(rawText, exactMissing = false)
        }
        if (!matchesVersion) {
            return ExtractedDeliveryClip(rawText, exactMissing = false)
        }
        if (item.missingRanges.isNotEmpty()) {
            val slice = DraftInsertion.extractMissingRanges(rawText, item.missingRanges.map { it.start to it.end })
            if (slice.isNotEmpty()) return ExtractedDeliveryClip(slice, exactMissing = true)
            return ExtractedDeliveryClip(rawText, exactMissing = false)
        }
        if (item.missingStartBytes != null) {
            val slice = DraftInsertion.extractMissingSuffix(rawText, item.missingStartBytes)
            if (slice.isNotEmpty()) return ExtractedDeliveryClip(slice, exactMissing = true)
            return ExtractedDeliveryClip(rawText, exactMissing = false)
        }
        return ExtractedDeliveryClip(rawText, exactMissing = false)
    }

    suspend fun projectTurnWorkDelivery(
        work: WorkCoordinator,
        conversationId: String,
        cliInputs: List<UIMessage.CliInput>,
        activeConversationTitle: suspend (String) -> String?,
    ): TurnWorkDelivery? {
        val requestSet = cliInputs.mapNotNull { it.attempt.takeIf(String::isNotBlank) }.toSet()
        if (requestSet.isEmpty()) return null
        val tasks = work.ledger.list(conversationId)
        if (tasks.isEmpty()) return null

        var matchedTask: WorkTask? = null
        var matchedOp: WorkOperation? = null
        var matchedProof: WorkLedger.AgyDelivery? = null
        var matchedOperations: List<WorkOperation> = emptyList()

        for (task in tasks) {
            val ops = work.ledger.operations(task.id)
            val match = ops.mapNotNull { op ->
                val proof = decodeDeliveryProof(op)?.takeIf { it.request in requestSet } ?: return@mapNotNull null
                op to proof
            }.maxWithOrNull(
                compareBy<Pair<WorkOperation, WorkLedger.AgyDelivery>> { it.second.settled }
                    .thenBy { it.first.attempt }
                    .thenBy { it.first.updatedAt },
            )
            if (match != null) {
                matchedTask = task
                matchedOp = match.first
                matchedProof = match.second
                matchedOperations = ops
                break
            }
        }
        val task = matchedTask ?: return null
        val op = matchedOp ?: return null
        val proof = matchedProof ?: return null

        val rawDeliveries = work.ledger.deliveries(task.id)
        val attempts = work.ledger.attempts(task.id)
        val proofEventIds = proof.events.keys + proof.items.mapNotNull { it.eventId }
        val eventOrder = proof.items.mapNotNull { it.eventId }.distinct().withIndex().associate { it.value to it.index }
        val scopedDeliveries = rawDeliveries
            .filter { it.id in proofEventIds }
            .map { event ->
                val recordedVersion = proof.events[event.id]
                event.copy(
                    attempt = if (event.attempt == null || event.attempt == op.attempt) event.attempt else op.attempt,
                    versionId = recordedVersion ?: event.versionId,
                )
            }
            .sortedBy { eventOrder[it.id] ?: Int.MAX_VALUE }
        val scopedEvidence = proof.items.map { WorkLedger.OwnedDeliveryEvidence(task.id, it) }

        val items = projectItems(
            task = task,
            deliveries = scopedDeliveries,
            evidence = scopedEvidence,
            attempts = attempts,
            isAgy = true,
            versionLookup = work.ledger::version,
        )
        val diagnosis = task.diagnose(rawDeliveries, matchedOperations)
        val review = if (task.status in setOf(WorkStatus.UNKNOWN, WorkStatus.INTERRUPTED) ||
            matchedOperations.any { it.isReview }
        ) {
            work.review(task).takeIf { !it.recordOnly || it.issues.isNotEmpty() }
        } else null
        val title = activeConversationTitle(task.conversationId)
        val rawDestination = projectSupplementDestination(task, matchedOperations, diagnosis, review, title)
        val destination = if (rawDestination is WorkSupplementDestination.TaskDraft && op.attempt != task.attempt) {
            WorkSupplementDestination.BlockedUnconfirmed
        } else {
            rawDestination
        }
        return TurnWorkDelivery(
            task = task,
            attempt = op.attempt,
            request = proof.request,
            items = items,
            destination = destination,
        )
    }

    suspend fun projectItems(
        task: WorkTask,
        deliveries: List<WorkDelivery>,
        evidence: List<WorkLedger.OwnedDeliveryEvidence>,
        attempts: List<WorkAttempt>,
        isAgy: Boolean = task.backend.startsWith("AGY"),
        versionLookup: suspend (String) -> WorkVersion?,
    ): List<WorkDeliveryItem> {
        val versions = mutableMapOf<String, WorkVersion?>()
        suspend fun versionOf(id: String): WorkVersion? =
            if (id in versions) versions[id] else versionLookup(id).also { versions[id] = it }

        val attemptByNum = attempts.associateBy { it.attempt }
        val consumedEvidence = mutableSetOf<Int>()
        val items = mutableListOf<WorkDeliveryItem>()

        for (event in deliveries) {
            val versionId = event.versionId ?: continue
            val version = versionOf(versionId)
            val matchedIndices = evidence.indices.filter { idx ->
                val owned = evidence[idx]
                val item = owned.evidence
                owned.ownerTaskId == event.targetId &&
                    item.eventId == event.id && item.versionId == versionId &&
                    (event.attempt == null || item.attempt == event.attempt)
            }
            val label = version?.label?.takeIf { it.isNotBlank() } ?: event.kind.name
            val incoming = event.targetId == task.id
            val discarded = event.stage == WorkStage.DISCARDED

            if (matchedIndices.isNotEmpty()) {
                val chosenIndex = matchedIndices.maxWithOrNull(
                    compareBy<Int> { evidence[it].evidence.kind == "text" }
                        .thenBy { evidence[it].evidence.attempt },
                )!!
                matchedIndices.forEach { consumedEvidence.add(it) }
                val proof = evidence[chosenIndex].evidence
                val totalBytes = proof.totalBytes.coerceAtLeast(0L)
                val classified = classifyEvidenceDelivery(proof)
                items += WorkDeliveryItem(
                    key = "event:${event.id}:${proof.attempt}:${proof.versionId}:${proof.kind}",
                    eventId = event.id,
                    versionId = versionId,
                    label = label,
                    attempt = proof.attempt,
                    kind = proof.kind,
                    incoming = incoming,
                    senderId = event.senderId,
                    targetId = event.targetId,
                    submitted = submittedOfEvent(event, proof.coverage),
                    delivered = classified.delivered,
                    executed = executedOfStage(event.stage, isAgy || true),
                    retainedBytes = classified.retainedBytes,
                    totalBytes = totalBytes,
                    missingStartBytes = classified.missingStartBytes,
                    missingRanges = classified.missingRanges,
                    hasEvidence = true,
                    discarded = discarded,
                    sha256 = proof.sha256,
                )
            } else {
                val totalBytes = (version?.bytes ?: event.sentBytes ?: 0L).coerceAtLeast(0L)
                val classified = classifyLegacyDelivery(event.coverage, event.sentBytes, totalBytes)
                items += WorkDeliveryItem(
                    key = "legacy:${event.id}:${event.attempt ?: task.attempt}:$versionId",
                    eventId = event.id,
                    versionId = versionId,
                    label = label,
                    attempt = event.attempt ?: task.attempt,
                    kind = event.kind.name.lowercase(),
                    incoming = incoming,
                    senderId = event.senderId,
                    targetId = event.targetId,
                    submitted = submittedOfEvent(event, event.coverage),
                    delivered = classified.delivered,
                    executed = executedOfStage(event.stage, isAgy),
                    retainedBytes = classified.retainedBytes,
                    totalBytes = totalBytes,
                    missingStartBytes = classified.missingStartBytes,
                    missingRanges = classified.missingRanges,
                    hasEvidence = false,
                    discarded = discarded,
                    sha256 = version?.sha256.orEmpty(),
                )
            }

            // Event-scoped attachments keep the parent event's sender/recipient direction so
            // outgoing attachments are never misclassified as incoming supplement items.
            val attachmentByIdentity = linkedMapOf<Pair<String, String>, WorkLedger.DeliveryEvidence>()
            for (idx in evidence.indices) {
                if (idx in consumedEvidence) continue
                val owned = evidence[idx]
                val proof = owned.evidence
                if (owned.ownerTaskId != event.targetId || proof.eventId != event.id) continue
                if (event.attempt != null && proof.attempt != event.attempt) continue
                consumedEvidence.add(idx)
                val identity = proof.versionId to proof.kind
                val prev = attachmentByIdentity[identity]
                if (prev == null || proof.attempt >= prev.attempt) {
                    attachmentByIdentity[identity] = proof
                }
            }
            for (proof in attachmentByIdentity.values) {
                val fileVersion = versionOf(proof.versionId)
                val totalBytes = proof.totalBytes.coerceAtLeast(0L)
                val classified = classifyEvidenceDelivery(proof)
                items += WorkDeliveryItem(
                    key = "event:${event.id}:${proof.attempt}:${proof.versionId}:${proof.kind}",
                    eventId = event.id,
                    versionId = proof.versionId,
                    label = fileVersion?.label?.takeIf { it.isNotBlank() } ?: proof.kind,
                    attempt = proof.attempt,
                    kind = proof.kind,
                    incoming = incoming,
                    senderId = event.senderId,
                    targetId = event.targetId,
                    submitted = submittedOfEvent(event, proof.coverage),
                    delivered = classified.delivered,
                    executed = executedOfStage(event.stage, isAgy || true),
                    retainedBytes = classified.retainedBytes,
                    totalBytes = totalBytes,
                    missingStartBytes = classified.missingStartBytes,
                    missingRanges = classified.missingRanges,
                    hasEvidence = true,
                    discarded = discarded,
                    sha256 = proof.sha256,
                )
            }
        }

        // Only standalone documents/goals owned by this task (without an inbox event) are emitted here.
        val standaloneByIdentity = linkedMapOf<Pair<String, String>, WorkLedger.DeliveryEvidence>()
        for ((idx, owned) in evidence.withIndex()) {
            if (idx in consumedEvidence) continue
            val proof = owned.evidence
            if (owned.ownerTaskId != task.id || proof.eventId != null) continue
            val identity = proof.versionId to proof.kind
            val prev = standaloneByIdentity[identity]
            if (prev == null || proof.attempt >= prev.attempt) {
                standaloneByIdentity[identity] = proof
            }
        }
        for (proof in standaloneByIdentity.values) {
            val version = versionOf(proof.versionId)
            val totalBytes = proof.totalBytes.coerceAtLeast(0L)
            val classified = classifyEvidenceDelivery(proof)
            val attemptStatus = attemptByNum[proof.attempt]?.status
                ?: task.status.takeIf { proof.attempt == task.attempt }
            items += WorkDeliveryItem(
                key = "doc::${proof.attempt}:${proof.versionId}:${proof.kind}",
                eventId = null,
                versionId = proof.versionId,
                label = version?.label?.takeIf { it.isNotBlank() } ?: proof.kind,
                attempt = proof.attempt,
                kind = proof.kind,
                incoming = true,
                senderId = null,
                targetId = task.id,
                submitted = if (proof.coverage == WorkCoverage.REFERENCE) "reference" else "submitted",
                delivered = classified.delivered,
                executed = executedOfAttempt(attemptStatus, isAgy || true),
                retainedBytes = classified.retainedBytes,
                totalBytes = totalBytes,
                missingStartBytes = classified.missingStartBytes,
                missingRanges = classified.missingRanges,
                hasEvidence = true,
                discarded = false,
                sha256 = proof.sha256,
            )
        }
        return items
    }

    fun summarize(items: List<WorkDeliveryItem>): WorkDeliverySummary {
        val active = items.filterNot { it.discarded }
        return WorkDeliverySummary(
            total = active.size,
            full = active.count { it.delivered == "full" },
            partial = active.count { it.delivered == "partial" },
            missing = active.count { it.delivered == "missing" },
            reference = active.count { it.delivered == "reference" },
            unknown = active.count { it.delivered == "unknown" },
        )
    }

    fun projectSupplementDestination(
        task: WorkTask,
        operations: List<WorkOperation>,
        diagnosis: WorkDiagnosis?,
        review: WorkLedger.Review?,
        activeConversationTitle: String?,
    ): WorkSupplementDestination {
        val redirected = operations.any { it.name == "REDIRECT" && it.stage == WorkStage.PROCESSED } ||
            review?.newTask == true
        if (redirected) return WorkSupplementDestination.BlockedRedirected

        val revoked = diagnosis?.cause == WorkDiagnosis.Cause.ACCESS ||
            review?.reason == WorkLedger.RecoveryReason.GRANT ||
            operations.any { op ->
                op.attempt == task.attempt && (
                    op.error == "ACCESS_CHANGED" ||
                        op.error == "APPROVAL_EXPIRED" ||
                        (op.internalRecord && op.name == "APPROVAL" && op.stage == WorkStage.DISCARDED)
                    )
            }
        if (revoked) return WorkSupplementDestination.BlockedRevoked

        if (activeConversationTitle == null) return WorkSupplementDestination.BlockedTargetMissing

        val ended = task.status.terminal || task.status == WorkStatus.STOPPING
        val canSendToTask = !ended &&
            (task.questionId != null || task.status !in setOf(WorkStatus.INTERRUPTED, WorkStatus.UNKNOWN))
        return when {
            canSendToTask -> WorkSupplementDestination.TaskDraft(task.id)
            ended -> WorkSupplementDestination.MainChatDraft(task.conversationId, activeConversationTitle)
            else -> WorkSupplementDestination.BlockedUnconfirmed
        }
    }
}
