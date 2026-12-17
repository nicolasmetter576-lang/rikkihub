package me.rerere.rikkihub.data.db.dao

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.rikkihub.data.board.WorkAction
import me.rerere.rikkihub.data.board.WorkCoverage
import me.rerere.rikkihub.data.board.WorkKind
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.board.WorkStage
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.board.actions
import me.rerere.rikkihub.data.cli.AcpPromptResult
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.entity.ConversationEntity
import me.rerere.rikkihub.data.db.SQLiteConfiguration
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.service.WorkTarget
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.security.MessageDigest

@RunWith(AndroidJUnit4::class)
class WorkLedgerInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val root = WorkLedger.Spec("chat", "anchor", "main", "Review")
    private val worker = WorkLedger.Spec("chat", "anchor", "expert:a", "独立评审🌏")

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(), AppDatabase::class.java,
        emptyList(), SQLiteConfiguration.openHelperFactory(context),
    )

    @Test fun migrationDoesNotInferExecutionOrReplayFromOldChatAndInbox() {
        val name = "work-ledger-migration"
        helper.createDatabase(name, 58).use { db ->
            db.execSQL("INSERT INTO ConversationEntity (id,title,nodes,create_at,update_at,collaboration_override) VALUES ('c','keep','[]',1,2,'settings')")
            db.execSQL("INSERT INTO board_steward_inbox (id,conversation_id,source,text,created_at) VALUES ('i','c','MAIN_TOOL','old',1)")
            db.execSQL("INSERT INTO board_steward_message (conversation_id,seq,kind,status,message,created_at) VALUES ('c',1,'STEWARD','RUNNING','draft',2)")
        }
        helper.runMigrationsAndValidate(name, 59, true).use { db ->
            db.query("SELECT count(*) FROM work_task").use { it.moveToFirst(); assertEquals(0, it.getInt(0)) }
            db.query(
                """SELECT c.title,c.collaboration_override,i.text,m.message
                   FROM ConversationEntity c JOIN board_steward_inbox i ON i.conversation_id=c.id
                   JOIN board_steward_message m ON m.conversation_id=c.id"""
            ).use {
                assertTrue(it.moveToFirst())
                assertEquals(listOf("keep", "settings", "old", "draft"), (0..3).map(it::getString))
            }
        }
    }

    private fun runLedgerTest(block: suspend WorkLedger.(AppDatabase) -> Unit) = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .openHelperFactory(RequerySQLiteOpenHelperFactory())
            .build()
        try {
            WorkLedger(db).block(db)
        } finally {
            db.close()
        }
    }

    private suspend fun WorkLedger.receive(task: WorkTask) {
        assertEquals(WorkLedger.SendDecision.SENT, markSent(task, WorkCoverage.FULL))
        assertEquals(WorkLedger.SendDecision.REJECTED, markSent(task, WorkCoverage.FULL))
        assertTrue(received(task))
        assertTrue(awakened(task))
    }

    @Test fun agyMixedDeliveryPreservesCurrentLettersAndVerifiesOriginalReads() = runLedgerTest {
        val main = enqueueStarted(root, "start")!!
        val results = mapOf(
            "short" to "方案 1",
            "long" to ("前".repeat(1500) + "\n末尾"),
            "gap" to ("first\n" + "middle".repeat(1200) + "\nlast"),
        )
        for (id in results.keys) enqueue(worker.copy(id = id), id, main, wait = true)
        assertTrue(park(main))
        for ((id, result) in results) assertTrue(finish(claim(id)!!, result))
        val task = claim(main.id)!!
        val events = inbox(task)
        val items = events.map { event ->
            val version = checkNotNull(event.versionId)
            val body = text(version)
            buildJsonObject {
                put("id", event.id)
                put("version", version)
                put("text", body)
            }
        }
        val payload = buildJsonObject { put("goal", "Review"); put("events", JsonArray(items)) }.toString()
        val profile = Files.createTempDirectory(context.cacheDir.toPath(), "agy-delivery").toFile()
        val agent = CliAgent.BUILT_IN.single { it.id == CliAgent.AGY }
        val direct = WorkRun(this, task, WorkTarget("branch", "auth"), CollaborationConfig(), events, payload, true) { true }
        val mixed = WorkRun(this, task, WorkTarget("branch", "auth"), CollaborationConfig(), events, payload, true) { true }
        try {
            val full = direct.project(agent, profile, "history".repeat(30000), allowRead = false)
            assertEquals(payload, full.getValue("resource").jsonObject.getValue("text").jsonPrimitive.content)
            assertTrue(direct.historyOmitted)
            assertTrue(direct.documentPaths.isEmpty())
            val block = mixed.project(agent.copy(maxMessageBytes = 2500), profile, "prior instruction")
            val wire = JsonInstant.parseToJsonElement(block.getValue("resource").jsonObject.getValue("text").jsonPrimitive.content).jsonObject
            assertEquals("prior instruction", wire.getValue("context").jsonPrimitive.content)
            val sent = wire.getValue("events").jsonArray.associate { it.jsonObject.getValue("id").jsonPrimitive.content to it.jsonObject }
            fun read(sender: String, result: String) = buildJsonObject {
                val event = events.single { it.senderId == sender }
                val path = sent.getValue(event.id).getValue("document").jsonObject.getValue("file")
                put("error", "")
                put("result", result)
                putJsonObject("toolCall") {
                    put("name", "read_file")
                    putJsonObject("args") { put("Path", path) }
                }
            }
            mixed.beforeSend()
            val initial = inbox(task).associateBy { it.senderId }
            assertEquals(WorkCoverage.FULL, initial.getValue("short").coverage)
            assertEquals(WorkCoverage.REFERENCE, initial.getValue("long").coverage)
            assertEquals(2, mixed.documentPaths.size)
            mixed.observeAgyRead(read("long", "Showing lines 1-2 of 2\n1: " + "前".repeat(1500) + "\n2: 末尾\n(no newline at end of file)"))
            repeat(2) { mixed.observeAgyRead(read("gap", "Showing lines 1-1 of 3\n1: first")) }
            mixed.observeAgyRead(read("gap", "Showing lines 2-2 of 3\n2: wrong version"))
            mixed.observeAgyRead(read("gap", "Showing lines 3-3 of 3\n3: last\n(no newline at end of file)"))
            mixed.acknowledgeAgy(AcpPromptResult("end_turn", null, hasExplicitStopReason = false))
            assertTrue(inbox(task).all { it.stage == WorkStage.SENT })
            mixed.acknowledgeAgy(AcpPromptResult("end_turn", null))
            val ack = inbox(task).associateBy { it.senderId }
            assertEquals(WorkCoverage.FULL, ack.getValue("long").coverage)
            assertEquals(WorkCoverage.PARTIAL, ack.getValue("gap").coverage)
            assertEquals(10L, ack.getValue("gap").sentBytes)
            assertTrue(finish(task, "checked"))
            assertTrue(inbox(task).all { it.stage == WorkStage.PROCESSED })
        } finally {
            mixed.releaseDocuments()
            direct.releaseDocuments()
            assertTrue(profile.delete())
        }
    }

    @Test fun duplicateOperationKeepsOneWorkerIdenticalReviewsStillRunIndependently() = runLedgerTest {
        val main = enqueueStarted(root, "send")!!
        assertNull(enqueueStarted(root, "send"))
        val first = coroutineScope {
            List(4) { async { enqueue(worker, "a", main, wait = true) } }.awaitAll().distinctBy { it.id }.single()
        }
        assertTrue(runCatching { enqueue(worker.copy(input = "different"), "a", main, wait = true) }.isFailure)
        val second = enqueue(worker.copy(id = "b"), "b", main, wait = true)
        assertNotEquals(first.id, second.id)
        assertEquals(input(first), input(second))
        val onlyClaim = coroutineScope { List(4) { async { claim(first.id) } }.awaitAll().filterNotNull().single() }
        assertTrue(finish(onlyClaim, "A"))
        assertTrue(park(main))
        assertEquals(listOf(second.id), observeReady().first().map { it.id })
        val later = claim(second.id)!!
        assertTrue(finish(later, "B"))
        assertFalse(finish(later, "late"))
        val woken = claim(main.id)!!
        assertFalse(park(main))
        assertEquals(listOf("A", "B"), inbox(woken).map { text(it.versionId!!) })
        receive(woken)
        assertFalse(declareWait(woken, listOf(first.id, second.id)))
        assertTrue(finish(woken, "summary"))
        assertEquals(2, versions().size)
        assertTrue(inbox(woken).all { it.stage == WorkStage.PROCESSED && it.sentBytes == 1L })
        assertTrue(observeReady().first().isEmpty())
    }

    @Test fun oneSlotThreeLevelsAndReverseQuestionOnlyWakeOnRelevantEvents() = runLedgerTest {
        val main = enqueueStarted(root, "send")!!
        val steward = enqueue(worker.copy(role = "companion"), "assign", main, wait = true)
        assertTrue(park(main))
        val parent = claim(steward.id)!!
        val child = enqueue(worker.copy(id = "child"), "review", parent, wait = true)
        assertTrue(park(parent))
        val writer = claim(child.id)!!
        val question = message(writer, parent, "Who?", "ask", WorkKind.QUESTION)!!
        assertTrue(storeHistory(writer, "initial"))
        assertTrue(recordSteps(writer, 4))
        assertTrue(recordSteps(writer, 2))
        assertTrue(park(writer))
        assertEquals(listOf(parent.id), observeReady().first().map { it.id })
        val helper = claim(parent.id)!!
        receive(helper)
        assertNull(message(helper, writer, "loop", "q", WorkKind.QUESTION))
        assertNull(message(helper, writer, "stale", "a", WorkKind.REPLY, questionId = "other"))
        assertTrue(message(helper, writer, "Lin", "answer", WorkKind.REPLY, questionId = question.id) != null)
        assertTrue(park(helper))
        val resumed = claim(writer.id)!!
        assertEquals(4, attempts(resumed.id).first().steps)
        assertEquals("initial", history(resumed))
        assertTrue(storeHistory(resumed, "new"))
        assertFalse(storeHistory(writer, "late"))
        assertEquals("new", history(resumed))
        receive(resumed)
        assertEquals("Lin", text(inbox(resumed).single().versionId!!))
        assertTrue(finish(resumed, "review"))
        val editor = claim(parent.id)!!
        receive(editor)
        assertTrue(finish(editor, "report"))
        val last = claim(main.id)!!
        assertEquals("report", text(inbox(last).single().versionId!!))
        assertEquals(2, attempts(main.id).size)
        assertEquals(3, attempts(parent.id).size)
        assertEquals(2, attempts(writer.id).size)
    }

    @Test fun pureAiWaitDoesNotWakeOnCompletionAndManualWakeDoesNotCancelOthers() = runLedgerTest {
        val main = enqueueStarted(root.copy(autoWake = false), "send")!!
        val first = enqueue(worker, "one", main)
        val second = enqueue(worker.copy(id = "b"), "two", main)
        assertTrue(declareWait(main, listOf(first.id, second.id), any = true))
        assertTrue(park(main))
        assertTrue(finish(claim(first.id)!!, "early"))
        val sleeping = get(main.id)!!
        assertEquals(WorkStatus.SLEEPING, sleeping.status)
        assertEquals(listOf(second.id), observeReady().first().map { it.id })
        control(main.id, sleeping.attempt, sleeping.revision, "wake", WorkAction.WAKE)
        val next = claim(main.id)!!
        assertEquals(listOf("early"), inbox(next).map { text(it.versionId!!) })
        receive(next)
        assertTrue(finish(next, "done"))
        assertTrue(finish(claim(second.id)!!, "late"))
        assertTrue(observeReady().first().isEmpty())
        assertEquals(1, deliveries(main.id).size)
    }

    @Test fun staleTreeScopeAndDetachKeepUnrelatedJobsAndSingleStopPreservesChild() = runLedgerTest {
        val main = enqueueStarted(root, "send")!!
        val first = enqueue(worker, "one", main)
        val oldScope = previewTree(main.id).associate { it.id to it.revision }
        val second = enqueue(worker.copy(id = "b"), "two", main)
        assertNull(control(main.id, main.attempt, main.revision, "tree", WorkAction.STOP_TREE, oldScope))
        val detached = control(first.id, first.attempt, first.revision, "detach", WorkAction.DETACH)!!.single()
        assertNull(detached.controlParentId)
        assertEquals(main.id, detached.parentId)
        val tree = previewTree(main.id).associate { it.id to it.revision }
        assertEquals(setOf(main.id, second.id), tree.keys)
        val one = control(main.id, main.attempt, main.revision, "stop", WorkAction.STOP)!!
        assertEquals(WorkStatus.STOPPING, one.single().status)
        assertTrue(control(main.id, main.attempt, main.revision, "stop", WorkAction.STOP)!!.isEmpty())
        assertNull(control(main.id, main.attempt, main.revision, "stop", WorkAction.STOP_TREE, tree))
        assertTrue(stopped(main))
        assertFalse(finish(main, "too late"))
        assertTrue(finish(claim(second.id)!!, "saved"))
        assertTrue(finish(claim(first.id)!!, "saved too"))
        assertEquals(WorkStatus.STOPPED, get(main.id)!!.status)
        assertTrue(observeReady().first().isEmpty())
    }

    @Test fun stopTreeDoesNotTouchDetachedBranchOrOtherRoot() = runLedgerTest {
        val main = enqueueStarted(root, "send")!!
        val a = enqueue(worker, "one", main)
        val b = enqueue(worker.copy(id = "b"), "two", main)
        val c = enqueue(root.copy(id = "c"), "new")
        val active = claim(a.id)!!
        val detached = enqueue(worker.copy(id = "d"), "three", active)
        control(detached.id, 0, detached.revision, "detach", WorkAction.DETACH)
        val scope = previewTree(main.id).associate { it.id to it.revision }
        val affected = control(main.id, main.attempt, main.revision, "tree", WorkAction.STOP_TREE, scope)!!
        assertEquals(setOf(main.id, a.id, b.id), affected.map { it.id }.toSet())
        assertEquals(WorkStatus.STOPPED, get(b.id)!!.status)
        assertTrue(stopped(active))
        assertTrue(stopped(main))
        assertEquals(setOf(c.id, detached.id), observeReady().first().map { it.id }.toSet())
    }

    @Test fun interruptedBeforeWriteRequiresConsentAfterWriteRequiresReconciliation() = runLedgerTest {
        val parent = enqueueStarted(root, "send")!!
        val worker = enqueue(worker, "delegate", parent, wait = true)
        assertTrue(park(parent))
        assertTrue(finish(claim(worker.id)!!, "message"))
        val before = claim(parent.id)!!
        freezeOnStart()
        assertTrue(observeReady().first().isEmpty())
        val recover = pendingRecovery().single()
        assertEquals(WorkStatus.INTERRUPTED, recover.status)
        assertNull(claim(parent.id))
        control(recover.id, recover.attempt, recover.revision, "resume", WorkAction.RESUME)
        val retry = claim(parent.id)!!
        assertEquals(WorkLedger.SendDecision.REJECTED, markSent(before))
        assertEquals("message", text(inbox(retry).single().versionId!!))
        assertEquals(WorkLedger.SendDecision.SENT, markSent(retry, WorkCoverage.REFERENCE))
        freezeOnStart()
        val uncertain = pendingRecovery().single()
        assertEquals(WorkStatus.UNKNOWN, uncertain.status)
        assertNull(control(uncertain.id, uncertain.attempt, uncertain.revision, "unsafe", WorkAction.RESUME))
        assertFalse(received(retry))
        assertEquals(WorkStage.UNKNOWN, inbox(retry).single().stage)
        assertEquals(WorkCoverage.REFERENCE, inbox(retry).single().coverage)
        assertTrue(observeReady().first().isEmpty())
        assertEquals(1, attempts(worker.id).size)
    }

    @Test fun unacknowledgedClaimsCannotBeReportedCompleteOrParked() = runLedgerTest {
        for (parkInstead in listOf(false, true)) {
            val id = "parent-$parkInstead"
            val main = enqueueStarted(root.copy(id = id), id)!!
            val delegate = enqueue(worker.copy(id = "worker-$parkInstead"), "dispatch", main, wait = true)
            assertTrue(park(main))
            assertTrue(finish(claim(delegate.id)!!, "ready"))
            val claimed = claim(id)!!
            if (parkInstead) {
                assertEquals(WorkLedger.SendDecision.SENT, markSent(claimed))
                assertFalse(park(claimed))
                assertEquals(WorkStatus.UNKNOWN, get(id)!!.status)
                assertEquals(WorkStage.UNKNOWN, inbox(claimed).single().stage)
            } else {
                assertFalse(finish(claimed, ""))
                assertEquals(WorkStatus.FAILED, get(id)!!.status)
                assertEquals(WorkStage.FAILED, inbox(claimed).single().stage)
            }
            assertTrue(observeReady().first().isEmpty())
        }
    }

    @Test fun acceptedDispatchBeforeParkingIsReconciledWithoutReplayingTheParent() = runLedgerTest {
        val main = enqueueStarted(root, "send")!!
        assertTrue(beginOperation(main, "dispatch", "delegate", "hash"))
        val delegated = enqueue(worker, "child", main, wait = true)
        assertTrue(settleOperation(main, "dispatch", WorkStage.PROCESSED))
        freezeOnStart()
        val interrupted = get(main.id)!!
        val sleeping = control(main.id, interrupted.attempt, interrupted.revision, "resume", WorkAction.RESUME)!!.single()
        assertEquals(WorkStatus.SLEEPING, sleeping.status)
        assertEquals(listOf(delegated.id), sleeping.waitIds)
        assertTrue(observeReady().first().isEmpty())
        val child = get(delegated.id)!!
        assertEquals(WorkStatus.INTERRUPTED, child.status)
        control(child.id, child.attempt, child.revision, "resume", WorkAction.RESUME)
        assertTrue(finish(claim(child.id)!!, "answer"))
        val resumed = claim(main.id)!!
        assertEquals(2, resumed.attempt)
        assertEquals("answer", text(inbox(resumed).single().versionId!!))
        assertEquals(1, attempts(child.id).size)
    }

    @Test fun userAmendmentBeforeSendMergesWithAnswerWithoutWakingManagerOrLosingEitherMessage() = runLedgerTest {
        val main = enqueueStarted(root, "send")!!
        val writer = enqueue(worker, "dispatch", main, wait = true)
        assertTrue(park(main))
        val active = claim(writer.id)!!
        val question = message(active, get(main.id)!!, "Who?", "ask", WorkKind.QUESTION)!!
        assertTrue(park(active))
        val helper = claim(main.id)!!
        receive(helper)
        val answer = message(helper, get(writer.id)!!, "Lin", "answer", WorkKind.REPLY, questionId = question.id)!!
        assertTrue(park(helper))
        val claimed = claim(writer.id)!!
        val note = message(null, claimed, "new request", "addition", WorkKind.INSTRUCTION)!!
        assertEquals(WorkLedger.SendDecision.REQUEUED, markSent(claimed))
        assertFalse(deliveryFailed(claimed, "old lease"))
        assertEquals(WorkStatus.SLEEPING, get(main.id)!!.status)
        assertEquals(listOf(writer.id), observeReady().first().map { it.id })
        val next = claim(writer.id)!!
        assertEquals(listOf(answer.id, note.id), inbox(next).map { it.id })
        assertEquals(listOf("Lin", "new request"), inbox(next).map { text(it.versionId!!) })
        receive(next)
        assertTrue(finish(next, "report"))
        assertEquals("report", text(inbox(claim(main.id)!!).single().versionId!!))
    }

    @Test fun independentReadersPinTheSameFileVersionPerParentAttempt() = runLedgerTest {
        val manager = enqueueStarted(root, "start")!!
        val review = worker.copy(independent = true)
        val first = claim(enqueue(review, "first", manager).id)!!
        val second = claim(enqueue(review.copy(id = "second"), "second", manager).id)!!
        val file = "/workspace/chapter.md"
        assertTrue(pinReviewRead(first, manager.attempt, file, "version-a"))
        assertTrue(pinReviewRead(second, manager.attempt, file, "version-a"))
        assertFalse(pinReviewRead(second, manager.attempt, file, "version-b"))
        assertTrue(awaitApproval(manager, "next"))
        val next = claimApproved(manager.conversationId, "next")!!
        val third = claim(enqueue(review.copy(id = "third"), "third", next).id)!!
        assertTrue(pinReviewRead(third, next.attempt, file, "version-b"))
        assertFalse(pinReviewRead(first, manager.attempt, file, "version-b"))
        assertTrue(pinReviewRead(first, manager.attempt, file, "version-a"))
    }

    @Test fun approvalOnlyResumesTheMatchingMessageOnceAndDoesNotReleaseTheWaitGroup() = runLedgerTest {
        val main = enqueueStarted(root, "send")!!
        val delegate = enqueue(worker, "dispatch", main, wait = true)
        assertTrue(awaitApproval(main, "approval"))
        assertFalse(awaitApproval(main, "other"))
        val paused = get(main.id)!!
        assertEquals(WorkStatus.PAUSED, paused.status)
        assertEquals("AWAITING_APPROVAL", paused.error)
        assertFalse(WorkAction.RESUME in paused.actions(hasChildren = true))
        assertNull(control(main.id, paused.attempt, paused.revision, "resume", WorkAction.RESUME))
        assertNull(control(main.id, paused.attempt, paused.revision, "wake", WorkAction.WAKE))
        assertNull(claimApproved("other-chat", "approval"))
        assertNull(claimApproved(root.conversationId, "other"))
        val resumed = coroutineScope {
            val attempts = List(3) { async { runCatching { claimApproved(root.conversationId, "approval") } } }.awaitAll()
            assertEquals(2, attempts.count { it.exceptionOrNull() is IllegalStateException })
            attempts.mapNotNull { it.getOrNull() }.single()
        }
        assertEquals(WorkStatus.RUNNING, resumed.status)
        assertEquals(main.attempt + 1, resumed.attempt)
        assertEquals(listOf(delegate.id), resumed.waitIds)
        assertTrue(park(resumed))
        assertTrue(finish(claim(delegate.id)!!, "approved"))
        assertEquals("approved", text(inbox(claim(main.id)!!).single().versionId!!))
    }

    @Test fun approvalDoesNotClaimQueuedAmendmentsUntilTheNextSafePoint() = runLedgerTest {
        val main = enqueueStarted(root, "ask")!!
        assertTrue(approvalCurrent(main.conversationId, "legacy"))
        assertTrue(awaitApproval(main, "card"))
        val held = get(main.id)!!
        val note = message(null, held, "Keep the ending", "change", WorkKind.INSTRUCTION)!!
        assertTrue(approvalCurrent(main.conversationId, "card"))
        val approved = claimApproved(main.conversationId, "card")!!
        assertFalse(approvalCurrent(main.conversationId, "card"))
        assertTrue(inbox(approved).isEmpty())
        assertEquals(WorkStage.PENDING, deliveries(main.id).single().stage)
        assertTrue(finish(approved, "Applied approved change"))
        assertEquals(WorkStatus.QUEUED, get(main.id)!!.status)
        val followUp = claim(main.id)!!
        assertEquals(note.id, inbox(followUp).single().id)
        assertEquals("Keep the ending", text(inbox(followUp).single().versionId!!))
        receive(followUp)
        assertTrue(finish(followUp, "Done"))
        assertEquals(WorkStage.PROCESSED, deliveries(main.id).single().stage)
        assertTrue(observeReady().first().isEmpty())
    }

    @Test fun approvalStopLookupDoesNotPointToEarlierOrOtherChatsApprovals() = runLedgerTest {
        val main = enqueueStarted(root, "first")!!
        assertTrue(awaitApproval(main, "first-card"))
        val resumed = claimApproved(main.conversationId, "first-card")!!
        assertTrue(awaitApproval(resumed, "second-card"))
        val held = get(main.id)!!
        val stopped = control(main.id, held.attempt, held.revision, "stop", WorkAction.STOP)!!.single()
        assertFalse(approvalCurrent(main.conversationId, "first-card"))
        assertFalse(approvalCurrent(main.conversationId, "second-card"))
        assertTrue(approvalCurrent("other", "second-card"))
        assertEquals("second-card", stoppedApprovalMessage(stopped))
        assertNull(stoppedApprovalMessage(main))
    }

    @Test fun restartAndStopCannotReviveOldApprovalOrQueueAModelCall() = runLedgerTest {
        val main = enqueueStarted(root, "send")!!
        assertTrue(awaitApproval(main, "approval"))
        freezeOnStart()
        assertFalse(approvalCurrent(root.conversationId, "approval"))
        assertTrue(runCatching { claimApproved(root.conversationId, "approval") }.exceptionOrNull() is IllegalStateException)
        val frozen = pendingRecovery().single()
        val waiting = control(main.id, frozen.attempt, frozen.revision, "resume", WorkAction.RESUME)!!.single()
        assertEquals(WorkStatus.PAUSED, waiting.status)
        assertTrue(approvalCurrent(root.conversationId, "approval"))
        assertTrue(observeReady().first().isEmpty())
        assertNull(control(main.id, waiting.attempt, waiting.revision, "skip", WorkAction.RESUME))
        control(main.id, waiting.attempt, waiting.revision, "stop", WorkAction.STOP)
        assertTrue(runCatching { claimApproved(root.conversationId, "approval") }.exceptionOrNull() is IllegalStateException)
        assertEquals(WorkStatus.STOPPED, get(main.id)!!.status)
        assertEquals(WorkStage.DISCARDED, operations(main.id).single { it.scope == "approval" }.stage)
    }

    @Test fun fileSnapshotsBelongToTheActiveLeaseAndSurviveALaterEdit() = runLedgerTest {
        val active = enqueueStarted(worker, "file")!!
        val version = save(active.conversationId, "chapter.md", "original", owner = active)
        assertTrue(finish(active, "done"))
        assertTrue(runCatching { save(active.conversationId, "chapter.md", "stale", owner = active) }.isFailure)
        assertEquals(listOf(version.id), files(active.id).map { it.id })
        assertEquals("original", text(version.id))
        assertEquals(2, versions().size)
        forgetConversation(active.conversationId)
        assertTrue(runCatching { save(active.conversationId, "late", "replacement", owner = active) }.isFailure)
        assertTrue(versions(active.conversationId).isEmpty())
        assertEquals("original", text(version.id))
    }

    @Test fun failedPublicationRetainsVerifiedDraftAndRetriesOnlyTheManifest() = runLedgerTest { db ->
        val main = enqueueStarted(root, "send")!!
        val child = enqueue(worker, "request", main, wait = true)
        assertTrue(park(main))
        val writer = claim(child.id)!!
        val raw = db.openHelper.writableDatabase
        raw.execSQL(
            """CREATE TRIGGER reject_publish BEFORE UPDATE ON work_version WHEN NEW.kind = 'DOCUMENT'
               BEGIN SELECT RAISE(ABORT, 'simulated storage failure'); END"""
        )
        assertFalse(finish(writer, "completed body"))
        assertFalse(fail(writer, "late failure"))
        val pending = get(writer.id)!!
        assertEquals(WorkStatus.FAILED, pending.status)
        assertEquals(WorkStatus.COMPLETED, pending.resumeStatus)
        assertEquals("completed body", text(pending.draftId!!))
        assertTrue(versions().isEmpty())
        assertNull(claim(main.id))
        raw.execSQL("DROP TRIGGER reject_publish")
        val published = control(pending.id, pending.attempt, pending.revision, "save", WorkAction.RETRY)!!.single()
        assertEquals(WorkStatus.COMPLETED, published.status)
        assertEquals(1, attempts(pending.id).size)
        assertEquals("completed body", result(published))
        assertEquals(versions().single().id, inbox(claim(main.id)!!).single().versionId)
    }

    @Test fun missingFinalBlocksNeverPublishAPreviousDraftOrRerunAnOperation() = runLedgerTest { db ->
        val task = enqueueStarted(worker, "create")!!
        assertTrue(checkpoint(task, "part"))
        db.openHelper.writableDatabase.execSQL(
            """CREATE TRIGGER reject_blocks BEFORE INSERT ON work_block
               BEGIN SELECT RAISE(ABORT, 'simulated disk full'); END"""
        )
        assertFalse(finish(task, "part and final"))
        val pending = get(task.id)!!
        assertTrue(pending.error!!.startsWith("SAVE_INCOMPLETE:"))
        assertNull(control(pending.id, pending.attempt, pending.revision, "unsafe", WorkAction.RETRY))
        assertEquals("part", text(pending.draftId!!))
        assertTrue(versions().isEmpty())
        assertTrue(observeReady().first().isEmpty())
    }

    @Test fun pauseAtAnOrdinaryToolBoundaryResumesWithoutAnUnrelatedDependency() = runLedgerTest {
        val main = enqueueStarted(WorkLedger.Spec("chat", "anchor", "main", "test"), "pause-test")!!
        control(main.id, main.attempt, main.revision, "request", WorkAction.PAUSE)
        assertTrue(park(main))
        val paused = get(main.id)!!
        assertEquals(WorkStatus.PAUSED, paused.status)
        control(main.id, paused.attempt, paused.revision, "continue", WorkAction.RESUME)
        assertEquals(WorkStatus.QUEUED, get(main.id)?.status)
    }

    @Test fun sameRoleAttemptsKeepTheirOwnLogsAndIgnoreStaleCallbacks() = runLedgerTest {
        val first = enqueueStarted(worker, "review")!!
        val sibling = enqueueStarted(worker.copy(id = "peer"), "review-peer")!!
        repeat(2) { linkRecord(first, "CONTEXT", "turn-1") }
        linkRecord(sibling, "SUBAGENT_LOG", "peer-log")
        assertTrue(interrupt(first, "SYSTEM_TIMEOUT"))
        val recovery = pendingRecovery().single()
        control(first.id, first.attempt, recovery.revision, "recover", WorkAction.RESUME)
        val next = claim(first.id)!!
        linkRecord(first, "SUBAGENT_LOG", "stale")
        linkRecord(next, "CONTEXT", "turn-2")
        linkRecord(next, "SUBAGENT_LOG", "worker-log")
        val (records, controls) = operations(first.id).partition { it.name == "CONTEXT" || it.name == "SUBAGENT_LOG" }
        assertEquals("RESUME", controls.single().name)
        assertEquals(listOf("turn-1", "turn-2", "worker-log"), records.map { it.scope })
        assertEquals(listOf(1, 2, 2), records.map { it.attempt })
        assertTrue(records.all { it.stage == WorkStage.PROCESSED })
        assertEquals("peer-log", operations(sibling.id).single().scope)
    }

    @Test fun systemInterruptionOnlyFreezesTheOwnedLeaseAndPreservesSegmentUsage() = runLedgerTest {
        val before = enqueueStarted(root, "main")!!
        val other = enqueueStarted(root.copy(id = "other"), "other")!!
        assertTrue(recordUsage(before, 155L, .75))
        assertTrue(recordUsage(before, 162L, .78))
        assertTrue(interrupt(before, "SYSTEM_TIMEOUT"))
        assertTrue(get(other.id)!!.status == WorkStatus.RUNNING)
        val interrupted = pendingRecovery().single()
        assertEquals("SYSTEM_TIMEOUT", interrupted.error)
        val segment = attempts(before.id).single()
        assertEquals(162L, segment.tokens)
        assertEquals(.78, segment.cost!!, 0.0)
        control(interrupted.id, interrupted.attempt, interrupted.revision, "ok", WorkAction.RESUME)
        val next = claim(interrupted.id)!!
        assertFalse(interrupt(before, "LATE"))
        assertFalse(recordUsage(before, 999L))
        assertTrue(stopped(next))
        assertFalse(interrupt(next, "LATE"))
        assertTrue(pendingRecovery().isEmpty())
    }

    @Test fun uncertainDeliveryOfManuallyForwardedDocumentFreezesEvenWithoutAnInbox() = runLedgerTest {
        val task = enqueueStarted(root, "transfer")!!
        assertEquals(WorkLedger.SendDecision.SENT, markSent(task))
        assertTrue(deliveryFailed(task, "receipt lost", unknown = true))
        assertEquals(WorkStatus.UNKNOWN, get(task.id)!!.status)
        assertNull(claim(task.id))
    }

    @Test fun explicitDeliveryFailureRetriesOnlyRecipientAndOlderAttemptCannotAcknowledge() = runLedgerTest {
        val main = enqueueStarted(root, "send")!!
        val delegate = enqueue(worker, "assign", main, wait = true)
        assertTrue(park(main))
        assertTrue(finish(claim(delegate.id)!!, "memo"))
        val first = claim(main.id)!!
        assertTrue(deliveryFailed(first, "branch changed"))
        assertEquals(WorkCoverage.UNAVAILABLE, inbox(first).single().coverage)
        val failed = get(main.id)!!
        control(main.id, failed.attempt, failed.revision, "retry", WorkAction.RETRY)
        val retry = claim(main.id)!!
        assertEquals("memo", text(inbox(retry).single().versionId!!))
        assertFalse(received(first))
        assertEquals(WorkLedger.SendDecision.SENT, markSent(retry, WorkCoverage.FULL, mapOf(inbox(retry).single().id to 2L)))
        assertEquals(WorkCoverage.PARTIAL, inbox(retry).single().coverage)
        assertEquals(1, attempts(delegate.id).size)
    }

    @Test fun retryAfterAcknowledgementKeepsTheLatestHistoryWithoutRedeliveringOrRerunningAChild() = runLedgerTest {
        val main = enqueueStarted(root, "send")!!
        val delegate = enqueue(worker, "assign", main, wait = true)
        assertTrue(storeHistory(main, "accepted"))
        assertTrue(park(main))
        assertTrue(finish(claim(delegate.id)!!, "important"))
        val receiver = claim(main.id)!!
        receive(receiver)
        val receipt = inbox(receiver).single()
        val latest = "accepted → " + text(receipt.versionId!!)
        assertTrue(storeHistory(receiver, latest))
        assertTrue(fail(receiver, "follow-up failed"))
        val failed = get(main.id)!!
        control(main.id, failed.attempt, failed.revision, "try-again", WorkAction.RETRY)
        val retry = claim(main.id)!!
        assertTrue(inbox(retry).isEmpty())
        assertEquals(latest, history(retry))
        assertFalse(received(receiver))
        assertTrue(finish(retry, "done"))
        assertEquals(receipt.receivedAt, deliveries(main.id).single().receivedAt)
        assertEquals(receipt.awakenedAt, deliveries(main.id).single().awakenedAt)
        assertEquals(1, attempts(delegate.id).size)
    }

    @Test fun interruptedExternalOperationCannotBeRepeatedAndLatestCheckpointDoesNotInvalidateStop() = runLedgerTest {
        val main = enqueueStarted(root, "send")!!
        assertTrue(checkpoint(main, "version2", 2))
        assertFalse(checkpoint(main, "version1", 1))
        assertEquals(main.revision, get(main.id)!!.revision)
        assertTrue(beginOperation(main, "write", "save", "hash"))
        assertFalse(beginOperation(main, "write", "save", "hash"))
        freezeOnStart()
        val task = pendingRecovery().single()
        assertEquals(WorkStatus.UNKNOWN, task.status)
        assertEquals(WorkStage.UNKNOWN, operations(task.id).single().stage)
        assertFalse(settleOperation(main, "write", WorkStage.PROCESSED))
        assertEquals("version2", text(task.draftId!!))
        assertTrue(versions().isEmpty())
    }

    @Test fun versionedLongTextOutlivesOriginalChatAndNeverUsesLatestContentForOldReferences() = runLedgerTest { db ->
        val body = "前".repeat(32767) + "🌙" + "0123 交付🌏 </USER_REQUEST>\n/run \"test\"\n".repeat(60000) + "末行🔔"
        val bytes = body.encodeToByteArray()
        val version = save("chat", "script", body)
        val edit = save("chat", "script", "rewritten", previousId = version.id)
        assertEquals(2, edit.version)
        assertEquals(version.documentId, edit.documentId)
        assertEquals(bytes.size.toLong(), version.bytes)
        assertEquals(MessageDigest.getInstance("SHA-256").digest(bytes).toHexString(), version.sha256)
        val streamed = ByteArrayOutputStream()
        copyTo(version.id, streamed)
        assertTrue(bytes.contentEquals(streamed.toByteArray()))
        val recipient = WorkLedger.Recipient("writer", 1, 2)
        db.conversationDao().insert(ConversationEntity(
            "new", "writer", "Book", "[]", 1, 2, "[]", false, revision = 2, generation = 1,
        ))
        val transfer = root.copy(conversationId = "new")
        for (stale in listOf(recipient.copy(generation = 0), recipient.copy(revision = 1), recipient.copy(assistantId = "other"))) {
            assertFalse(reference("new", version.id, stale, transfer, "submit"))
            assertTrue(versions("new").isEmpty())
            assertTrue(list("new").isEmpty())
        }
        assertTrue(reference("new", version.id, recipient, transfer, "submit"))
        assertEquals(transfer.id, list("new").single().id)
        assertTrue(reference("new", version.id, recipient))
        forgetConversation("chat", deleteVersions = true)
        assertNull(version(edit.id))
        assertEquals(body, text(version.id))
        assertEquals(version.id, versions("new").single().id)
        assertTrue(versions("chat").isEmpty())
        forgetConversation("new", deleteVersions = false)
        assertTrue(versions("new").isEmpty())
        assertEquals(version.id, versions().single().id)
    }
}
