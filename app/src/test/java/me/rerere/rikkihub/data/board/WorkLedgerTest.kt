package me.rerere.rikkihub.data.board

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkLedgerTest {
    private fun task(
        id: String,
        parent: String? = null,
        status: WorkStatus = WorkStatus.RUNNING,
    ) = WorkTask(
        id = id, conversationId = "chat", operationKey = id, requestHash = id, anchor = "anchor", role = "expert",
        label = "review", backend = "AGY", contextKey = "", payload = "", autoWake = true,
        independent = false, parentId = parent, controlParentId = parent, inputId = "same", createdAt = 10,
        status = status, resultId = if (status == WorkStatus.COMPLETED) "result-$id" else null,
    )

    @Test fun aToolNamedReviewMustNeverBeDecodedAsARecoveryDecision() {
        val normal = WorkOperation("r", "2:m:1:call", 2, "REVIEW", "hash", "main", WorkStage.PROCESSED, 1)
        val old = WorkOperation("r", "2:m:2:call", 2, "coordinate", "hash", "main", WorkStage.UNKNOWN, 2)
        val unknown = task("r", status = WorkStatus.UNKNOWN).copy(attempt = 3)
        assertEquals(listOf(old), unknown.unresolvedOperations(listOf(normal, old)))
        assertEquals(WorkDiagnosis.Fact.OPERATION, unknown.diagnose(emptyList(), listOf(normal, old))!!.fact)
        assertTrue(unknown.copy(status = WorkStatus.FAILED).unresolvedOperations(listOf(normal, old)).isEmpty())
    }

    @Test fun aQuestionCannotBeLostByWakingTheTask() {
        val sleeping = task("child", "parent", WorkStatus.SLEEPING)
        assertTrue(WorkAction.WAKE in sleeping.actions(false))
        assertFalse(WorkAction.WAKE in sleeping.copy(questionId = "question").actions(false))
    }

    @Test fun diagnosisUsesOnlyCurrentIncomingReceiptsAndNeverTreatsAnUnknownSendAsUnsent() {
        val receiver = task("receiver", status = WorkStatus.FAILED).copy(attempt = 3, error = "尚未送达。HTTP 403")
        val unsent = WorkDelivery("new", "writer", receiver.id, WorkKind.RESULT, "v", 2L, 0L, true,
            attempt = 3, stage = WorkStage.FAILED)
        val stale = unsent.copy(id = "old", attempt = 2, sentAt = 3L, receivedAt = 4L, awakenedAt = 5L)
        val outbound = stale.copy(id = "out", attempt = 3, senderId = receiver.id, targetId = "other")
        val diagnosis = receiver.diagnose(listOf(unsent, stale, outbound), emptyList())!!
        assertEquals(WorkDiagnosis.Fact.UNSENT, diagnosis.fact)
        assertEquals(WorkDiagnosis.Cause.ACCESS, diagnosis.cause)
        assertEquals(WorkDiagnosis.Next.DELIVER, diagnosis.next)
        val uncertain = unsent.copy(sentAt = 7L, updatedAt = 12L, stage = WorkStage.UNKNOWN)
        val check = receiver.copy(status = WorkStatus.UNKNOWN).diagnose(listOf(uncertain), emptyList())!!
        assertEquals(WorkDiagnosis.Fact.RECEIPT, check.fact)
        assertEquals(WorkDiagnosis.Next.VERIFY, check.next)
        assertEquals(12L, check.evidenceAt)
    }

    @Test fun diagnosisSeparatesWakeFailureFromProcessingAndUnknownExternalChanges() {
        val receiver = task("r", status = WorkStatus.FAILED).copy(error = "arbitrary provider payload")
        val event = WorkDelivery("e", "writer", receiver.id, WorkKind.RESULT, "v", 2L, 0L, true,
            attempt = 0, stage = WorkStage.FAILED, sentAt = 4L, receivedAt = 5L)
        val wake = receiver.diagnose(listOf(event), emptyList())!!
        assertEquals(WorkDiagnosis.Fact.WAKE, wake.fact)
        assertEquals(WorkDiagnosis.Next.CONTINUE, wake.next)
        assertEquals(WorkDiagnosis.Cause.UNKNOWN, wake.cause)
        assertNull(wake.code)
        val follow = event.copy(awakenedAt = 6L)
        assertEquals(WorkDiagnosis.Fact.PROCESSING, receiver.diagnose(listOf(follow), emptyList())!!.fact)
        val operation = WorkOperation("r", "write", 0, "write_file", "h", "scope", WorkStage.UNKNOWN, 7L)
        val uncertain = receiver.diagnose(listOf(follow), listOf(operation))!!
        assertEquals(WorkDiagnosis.Fact.OPERATION, uncertain.fact)
        assertEquals(WorkDiagnosis.Next.VERIFY, uncertain.next)
        assertNull(task("healthy").diagnose(listOf(follow), emptyList()))
    }

    @Test fun saveDiagnosisOnlyOffersPublicationForACompleteVerifiedDraft() {
        val incomplete = task("writer", status = WorkStatus.FAILED).copy(
            resumeStatus = WorkStatus.COMPLETED, error = "SAVE_INCOMPLETE:SQLiteFullException", draftId = "partial",
        )
        val keep = incomplete.diagnose(emptyList(), emptyList())!!
        assertEquals(WorkDiagnosis.Fact.SAVE, keep.fact)
        assertEquals(WorkDiagnosis.Cause.STORAGE, keep.cause)
        assertEquals(WorkDiagnosis.Next.KEEP, keep.next)
        val ready = incomplete.copy(error = "SAVE_FAILED:IllegalStateException")
        assertEquals(WorkDiagnosis.Next.PUBLISH, ready.diagnose(emptyList(), emptyList())!!.next)
        assertEquals(WorkDiagnosis.Next.KEEP, ready.copy(draftId = null).diagnose(emptyList(), emptyList())!!.next)
    }

    @Test fun interruptionAdviceDistinguishesWaitingApprovalAndDirectResume() {
        val paused = task("p", status = WorkStatus.INTERRUPTED).copy(
            resumeStatus = WorkStatus.PAUSED, error = "PROCESS_INTERRUPTED",
        )
        assertEquals(WorkDiagnosis.Next.APPROVAL, paused.diagnose(emptyList(), emptyList())!!.next)
        val active = paused.copy(resumeStatus = WorkStatus.RUNNING, error = "FOREGROUND_SERVICE_TIMEOUT")
        val waiting = active.copy(waitIds = listOf("child")).diagnose(emptyList(), emptyList())!!
        assertEquals(WorkDiagnosis.Cause.TIMEOUT, waiting.cause)
        assertEquals(WorkDiagnosis.Next.WAIT, waiting.next)
        assertEquals(WorkDiagnosis.Next.RESUME, active.diagnose(emptyList(), emptyList())!!.next)
    }

    @Test fun allWaitIncludesFailuresButNotAnUnconfirmedCancellation() {
        val parent = task("root")
        val report = task("report", "root", WorkStatus.COMPLETED)
        val failure = task("failed", "root", WorkStatus.FAILED)
        val unknown = task("unknown", "root", WorkStatus.UNKNOWN)
        assertNull(parent.selectResults(listOf(report, failure, unknown), manual = false))
        val stopped = unknown.copy(status = WorkStatus.STOPPED)
        assertEquals(listOf(report, failure, stopped), parent.selectResults(listOf(report, failure, stopped), manual = false))
        assertEquals(listOf(report, failure), parent.selectResults(listOf(report, failure, unknown), manual = true))
    }

    @Test fun anyWaitPicksFirstUsableResultAndReturnsAllFailuresOnlyWhenExhausted() {
        val parent = task("root").copy(waitAny = true)
        val early = task("early", "root", WorkStatus.COMPLETED).copy(updatedAt = 2)
        val later = task("later", "root", WorkStatus.COMPLETED).copy(updatedAt = 3)
        val cancelled = task("c", "root", WorkStatus.STOPPED)
        val running = task("r", "root")
        val failed = task("f", "root", WorkStatus.FAILED)
        assertNull(parent.selectResults(listOf(failed, running, cancelled), manual = false))
        assertEquals(listOf(early), parent.selectResults(listOf(failed, later, running, early), manual = false))
        assertEquals(listOf(failed, cancelled), parent.selectResults(listOf(failed, cancelled), manual = false))
        assertNull(parent.selectResults(emptyList(), manual = false))
    }

    @Test fun treeCrossesCompletedNodesButExcludesDetachedWorkAndItsDescendants() {
        val parent = task("root")
        val completed = task("c", "root", WorkStatus.COMPLETED)
        val child = task("child", "c", WorkStatus.QUEUED)
        val detached = task("worker", "root").copy(controlParentId = null)
        val other = task("other")
        val inputs = listOf(other, child, parent, detached, task("grandchild", "worker"), completed)
        assertEquals(listOf("root", "child"), parent.controlTree(inputs).map { it.id })
        assertEquals(listOf("worker", "grandchild"), detached.controlTree(inputs).map { it.id })
    }

    @Test fun dependencyGuardRejectsMixedBranchesCyclesAndIndependentPeerResults() {
        val parent = task("root")
        val first = task("a", parent.id)
        val second = task("b", parent.id).copy(independent = true)
        val child = task("c", first.id).copy(waitIds = listOf(first.id))
        val unrelated = task("other").copy(anchor = "other")
        val tasks = listOf(parent, first, second, child, unrelated).associateBy { it.id }
        assertTrue(parent.canWaitFor(listOf(first.id, second.id), tasks))
        assertFalse(first.canWaitFor(listOf(first.id), tasks))
        assertFalse(first.canWaitFor(listOf(child.id), tasks))
        assertFalse(first.canWaitFor(listOf(second.id), tasks))
        assertFalse(parent.canWaitFor(listOf(unrelated.id), tasks))
        assertFalse(parent.canWaitFor(listOf("missing"), tasks))
    }

    @Test fun deliveryOnlyAdvancesWithNewOrderedEvidence() {
        val event = WorkDelivery(
            id = "event", senderId = "worker", targetId = "parent", kind = WorkKind.RESULT,
            versionId = "report", createdAt = 1, goalRevision = 0, wake = true, stage = WorkStage.CLAIMED,
        )
        assertNull(event.advance(WorkStage.AWAKE, 2))
        val sent = event.advance(WorkStage.SENT, 3)!!
        assertNull(sent.advance(WorkStage.SENT, 4))
        assertNull(sent.advance(WorkStage.PROCESSED, 5))
        val received = sent.advance(WorkStage.RECEIVED, 6)!!
        val awake = received.advance(WorkStage.AWAKE, 7)!!
        val processed = awake.advance(WorkStage.PROCESSED, 8)!!
        assertNull(processed.advance(WorkStage.RECEIVED, 9))
        assertNull(sent.copy(stage = WorkStage.UNKNOWN).advance(WorkStage.SENT, 9))
        assertEquals(listOf(3L, 6L, 7L, 8L), listOf(processed.sentAt, processed.receivedAt, processed.awakenedAt, processed.processedAt))
    }
}
