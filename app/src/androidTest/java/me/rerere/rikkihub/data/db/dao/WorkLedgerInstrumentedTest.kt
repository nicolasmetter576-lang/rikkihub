package me.rerere.rikkihub.data.db.dao

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeout
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.WorkspaceToolIdentity
import me.rerere.ai.ui.WorkspaceToolMode
import me.rerere.rikkihub.data.ai.GenerationChunk
import me.rerere.rikkihub.data.ai.GenerationLoop
import me.rerere.rikkihub.data.ai.mcp.LiveMcpToolPolicy
import me.rerere.rikkihub.data.ai.mcp.McpTool
import me.rerere.rikkihub.data.ai.mcp.workAction
import me.rerere.rikkihub.data.ai.tools.SpecialistApprovals
import me.rerere.rikkihub.data.ai.tools.ToolExecutionConfig
import me.rerere.rikkihub.data.ai.tools.withWorkerApproval
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.PendingToolRef
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.service.WorkCoordinator
import org.koin.core.context.GlobalContext
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.core.ToolExecutionContext
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.model.CollaborationMode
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
import me.rerere.rikkihub.data.board.evidence
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.service.reviewInstructions
import me.rerere.rikkihub.data.board.WorkStage
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.board.actions
import me.rerere.rikkihub.data.cli.AcpPromptResult
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.ActiveTurnContext
import me.rerere.rikkihub.data.cli.AgyHandoff
import me.rerere.rikkihub.data.cli.AntigravityCliHandoff
import kotlinx.serialization.json.JsonPrimitive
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

    @Test fun communicationResolvesOnlyTheVisibleQuestionAndNeverUsesTheLastSenderByDefault() = runLedgerTest {
        val main = enqueueStarted(root, "start")!!
        val writer = claim(enqueue(worker, "one", main, wait = true).id)!!
        val peer = claim(enqueue(worker.copy(id = "second"), "two", main, wait = true).id)!!
        assertTrue(park(main))
        val first = message(writer, main, "First?", "one", WorkKind.QUESTION)!!
        val second = message(peer, main, "Second?", "two", WorkKind.QUESTION)!!
        assertTrue(park(writer))
        assertTrue(park(peer))
        val parent = claim(main.id)!!
        receive(parent)
        val config = CollaborationConfig(mode = CollaborationMode.TRINE)
        val run = WorkRun(this, parent, WorkTarget("branch", "auth"), config, inbox(parent), "payload", true) { true }
        val tool = WorkRun.communication(config, "main", false).single()
        suspend fun reply(index: Int, question: String? = null, recipient: String? = null) = withContext(run) {
            val input = buildJsonObject {
                put("action", "reply")
                if (question != null) put("question", question)
                if (recipient != null) put("to", recipient)
                put("text", "Original")
            }
            val context = ToolExecutionContext("", {}, messageId = "m", partIndex = index)
            val parts = run.operation("${parent.attempt}:m:$index:", "coordinate", input, BuiltinToolIds.COORDINATE) {
                tool.executeWithContext!!(input, context)
            }
            (parts.single() as UIMessagePart.Text).text
        }
        assertTrue("questions" in reply(0))
        assertTrue("sent" in reply(1, first.id, peer.id))
        assertEquals(2, openQuestions(main.id).size)
        val accepted = reply(2, first.id)
        assertFalse("error" in accepted)
        assertEquals(accepted, reply(2, first.id))
        assertTrue("error" in reply(3, first.id))
        assertFalse("error" in reply(4))
        assertEquals(setOf(first.id, second.id), deliveries(main.id).filter { it.kind == WorkKind.REPLY }.map { it.questionId }.toSet())
        assertTrue(operations(main.id).none { it.stage == WorkStage.UNKNOWN })
        assertTrue(fail(parent, "timeout"))
        assertEquals(WorkStatus.FAILED, get(main.id)!!.status)
    }

    @Test fun aRepeatedWaitWithAnOpenQuestionParksOnceAndRetainsTheOtherDependency() = runLedgerTest {
        val owner = enqueueStarted(root, "start")!!
        val first = claim(enqueue(worker, "one", owner, wait = true).id)!!
        val other = enqueue(worker.copy(id = "another"), "two", owner, wait = true)
        assertTrue(park(owner))
        val letter = message(first, owner, "Which chapter?", "ask", WorkKind.QUESTION)!!
        assertTrue(park(first))
        val receiving = claim(owner.id)!!
        receive(receiving)
        val config = CollaborationConfig(mode = CollaborationMode.TRINE)
        val run = WorkRun(this, receiving, WorkTarget("branch", "auth"), config, inbox(receiving), "mail", true) { true }
        val tool = WorkRun.communication(config, "main", false).single()
        val request = buildJsonObject {
            put("action", "wait")
            put("tasks", JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive(first.id))))
        }
        withContext(run) {
            val hint = tool.executeWithContext!!(request, ToolExecutionContext("same", {}, messageId = "m", partIndex = 0))
            assertTrue("reply" in (hint.single() as UIMessagePart.Text).text)
            assertFalse(run.waiting)
            tool.executeWithContext!!(request, ToolExecutionContext("same", {}, messageId = "m", partIndex = 1))
            assertTrue(run.waiting)
        }
        assertTrue(park(receiving))
        assertEquals(WorkStatus.SLEEPING, get(owner.id)?.status)
        assertEquals(setOf(first.id, other.id), get(owner.id)?.waitIds?.toSet())
        assertEquals(letter.id, get(first.id)?.questionId)
        assertNull(claim(owner.id))
    }

    @Test fun anOrphanQuestionCanBeAnsweredOnceWhilePausedWithoutRevivingItsParent() = runLedgerTest {
        val main = enqueueStarted(root, "start")!!
        val child = claim(enqueue(worker, "one", main).id)!!
        assertTrue(stopped(main))
        val ask = message(child, main, "Where?", "question", WorkKind.QUESTION)!!
        assertEquals(WorkStage.DISCARDED, ask.stage)
        assertTrue(park(child))
        val pending = get(child.id)!!
        assertNull(control(child.id, pending.attempt, pending.revision, "wake", WorkAction.WAKE))
        val paused = control(child.id, pending.attempt, pending.revision, "pause", WorkAction.PAUSE)!!.single()
        val winners = coroutineScope {
            listOf("a", "b").map { answer ->
                async { message(null, paused, answer, answer, WorkKind.REPLY, questionId = ask.id) }
            }.awaitAll().filterNotNull()
        }
        assertEquals(1, winners.size)
        assertEquals(WorkStatus.PAUSED, get(child.id)!!.status)
        assertEquals(WorkStatus.STOPPED, get(main.id)!!.status)
        val updated = get(child.id)!!
        control(child.id, updated.attempt, updated.revision, "resume", WorkAction.RESUME)
        assertEquals(winners.single().id, inbox(claim(child.id)!!).single().id)
    }

    @Test fun savedResultCanBeSelectedAfterAnUncertainContactAndDeferredUntilNewEvidence() = runLedgerTest {
        val main = enqueueStarted(root, "start")!!
        val child = enqueue(worker, "dispatch", main, wait = true)
        assertTrue(checkpoint(main, "a".repeat(352)))
        assertTrue(beginOperation(main, "first", "REVIEW", "hash", "main"))
        assertTrue(settleOperation(main, "first", WorkStage.PROCESSED))
        assertTrue(beginOperation(main, "second", "coordinate", "unknown", "main"))
        freezeOnStart()
        val stuck = get(main.id)!!
        assertEquals(WorkStatus.UNKNOWN, stuck.status)
        val initial = review(stuck)
        assertTrue(defer(stuck))
        freezeOnStart()
        assertTrue(main.id in deferred())
        val pending = get(child.id)!!
        control(child.id, pending.attempt, pending.revision, "resume", WorkAction.RESUME)
        assertTrue(finish(claim(child.id)!!, "scene list"))
        assertFalse(main.id in deferred())
        val refreshed = review(stuck)
        assertNotEquals(initial.key, refreshed.key)
        assertFalse(defer(stuck, initial.key))
        val result = refreshed.saved.single()
        assertEquals("scene list", text(result.id))
        val decision = WorkLedger.Decision("continue", refreshed.key, emptyMap(), result.id)
        assertFalse(resolve(stuck, decision.copy(key = initial.key)))
        assertTrue(resolve(stuck, decision))
        assertTrue(resolve(stuck, decision))
        val resumed = claim(main.id)!!
        assertEquals(result.id, reviewed(resumed)?.version)
        assertEquals(WorkLedger.Resolution.HOLD, reviewed(resumed)?.choices?.get("second"))
        assertEquals(listOf("second"), review(resumed).issues.map { it.id })
        freezeOnStart()
        val interrupted = get(main.id)!!
        assertEquals(WorkStatus.INTERRUPTED, interrupted.status)
        control(main.id, interrupted.attempt, interrupted.revision, "continue-after-restart", WorkAction.RESUME)
        val again = claim(main.id)!!
        assertEquals(result.id, reviewed(again)?.version)
        assertTrue(inbox(again).isEmpty())
        val owner = WorkRun(this, again, WorkTarget("branch", "auth"), CollaborationConfig(), emptyList(),
            "selected version", true, deliveryVersion = result.id) { true }
        owner.beforeSend()
        owner.beforeSend()
        owner.acknowledged()
        assertNull(reviewed(again))
        assertTrue(finish(again, "draft"))
        val completed = get(main.id)!!
        val remaining = review(completed)
        assertTrue(remaining.recordOnly)
        assertEquals(listOf("second"), remaining.issues.map { it.id })
        assertTrue(resolve(completed, WorkLedger.Decision("archive", remaining.key, mapOf("second" to WorkLedger.Resolution.SKIP))))
        assertTrue(review(completed).issues.isEmpty())
        assertEquals(WorkStatus.COMPLETED, get(main.id)?.status)
        assertNull(claim(child.id))
        assertEquals(1, attempts(child.id).size)
    }

    @Test fun completedLookupIsFrozenSeparatelyAndCannotCrossTasksOrIndependentReviews() = runLedgerTest {
        val owner = enqueueStarted(root.copy(input = "private history"), "lookups")!!
        val config = CollaborationConfig(mode = CollaborationMode.SOLO)
        val target = WorkTarget("branch", "auth", directory = "draft")
        val row = me.rerere.rikkihub.data.db.entity.WorkspaceEntity("w", "writing", "root", createdAt = 1L, updatedAt = 1L)
        var location = "original"
        fun runFor(task: WorkTask, role: WorkTarget) = WorkRun(
            this, task, role, config, emptyList(), null, false, workspaceId = row.id,
            filesScope = "draft", lookupLocation = { location },
        ) { true }
        val run = runFor(owner, target)
        val action = BuiltinToolIds.WORKSPACE_LIST_FILES
        val search = Tool(name = "list", description = "", workspaceIdentity = WorkspaceToolIdentity(row.id, action), execute = { emptyList() })
        val args = buildJsonObject { put("prompt", "find the cases") }
        suspend fun delegate(source: WorkRun, key: String, independent: Boolean = false): Pair<WorkTask, WorkTarget> {
            val result = source.dispatch("expert:a", "worker", BuiltinToolIds.INVOKE_SPECIALIST, args,
                ToolExecutionContext(key) {}, "signed", wait = false, independent = independent)
            val ack = JsonInstant.parseToJsonElement((result.single() as UIMessagePart.Text).text).jsonObject
            val child = requireNotNull(claim(ack.getValue("accepted").jsonPrimitive.content))
            assertEquals(args.toString(), input(child))
            return child to JsonInstant.decodeFromString<WorkTarget>(child.payload)
        }
        suspend fun lookup(source: WorkRun, name: String, commit: Boolean) {
            source.operation("1:lookup:$name", "list", buildJsonObject {}, action) {
                val result = """{"path":".","entries":[{"path":"$name.md","type":"file"}],"complete":true,"unreadable":0}"""
                source.observedLookup(row, action, "draft", "draft", result)
                if (!commit) error("interrupted")
                listOf(UIMessagePart.Text(result))
            }
        }
        lookup(run, "first", true)
        assertTrue(runCatching { lookup(run, "unfinished", false) }.isFailure)
        val (child, destination) = delegate(run, "one")
        assertTrue(destination.lookupVersion != null)
        lookup(run, "second", true)
        val recipient = runFor(child, destination)
        assertNull(recipient.assignmentLookup(emptyList(), true))
        val given = requireNotNull(recipient.assignmentLookup(listOf(search), false))
        assertTrue("/workspace/draft/first.md" in given)
        assertFalse("private history" in given || "unfinished" in given || "second.md" in given)
        val reader = search.copy(name = "read_note",
            workspaceIdentity = WorkspaceToolIdentity(row.id, BuiltinToolIds.WORKSPACE_READ_FILE))
        val preview = requireNotNull(recipient.assignmentLookup(listOf(search, reader), false) {
            "includedPages" in it
        })
        val token = JsonInstant.parseToJsonElement(preview).jsonObject.getValue("arguments").jsonObject
            .getValue("cursor").jsonPrimitive.content
        assertTrue("read_note" in preview && "first.md" !in preview)
        assertTrue("first.md" in recipient.readLookup(row.id, "/workspace/draft", token))
        assertTrue(runCatching { recipient.readLookup("other", "/workspace/draft", token) }.isFailure)
        assertTrue(runCatching { recipient.readLookup(row.id, "/workspace", token) }.isFailure)
        assertTrue(runCatching { recipient.readLookup(row.id, "/workspace/draft", "lookup:unrelated") }.isFailure)
        val resumed = runFor(child.copy(attempt = child.attempt + 1), destination)
        assertNull(resumed.assignmentLookup(listOf(search, reader), false))
        assertTrue("first.md" in resumed.readLookup(row.id, "/workspace/draft", token))
        val revoked = runFor(child.copy(attempt = child.attempt + 1), destination)
        assertNull(revoked.assignmentLookup(listOf(reader), false))
        assertTrue(runCatching { revoked.readLookup(row.id, "/workspace/draft", token) }.isFailure)
        assertTrue(files(owner.id).isEmpty())
        assertTrue(versions(owner.conversationId).isEmpty())
        assertNull(delegate(run, "independent", true).second.lookupVersion)
        val private = runFor(owner, target.copy(inboxId = "private"))
        lookup(private, "private-draft", true)
        assertNull(delegate(private, "private").second.lookupVersion)
        assertNull(runFor(child.copy(parentId = "unrelated"), destination).assignmentLookup(listOf(search), true))
        location = "changed"
        assertNull(recipient.assignmentLookup(listOf(search), true))
        assertTrue(runCatching { recipient.readLookup(row.id, "/workspace/draft", token) }.isFailure)
    }

    @Test fun externalRepeatBindsOneApprovalToTheIssuedServerActionAndExactRequest() = runLedgerTest {
        val actor = kotlin.uuid.Uuid.random()
        val issued = LiveMcpToolPolicy(kotlin.uuid.Uuid.random(), "Shared", McpTool(name = "publish", needsApproval = true), true, "rev")
        val action = issued.workAction(actor)
        val owner = enqueueStarted(root, "start")!!
        val target = WorkTarget("branch", "auth")
        val first = WorkRun(this, owner, target, CollaborationConfig(), emptyList(), null, false) { true }
        val args = buildJsonObject { put("body", "全文".repeat(250)); put("destination", "A") }
        val alias = "provider_alias"
        val original = "${owner.attempt}:m:0:"
        val error = runCatching {
            first.operation(original, alias, args) {
                assertTrue(first.bindExternal(action, "Shared · publish", args))
                error("lost receipt")
            }
        }.exceptionOrNull()
        assertEquals("lost receipt", error?.message)
        freezeOnStart()
        val frozen = get(owner.id)!!
        val view = review(frozen)
        assertTrue(view.issues.single().canRepeat)
        assertEquals(action, view.issues.single().external)
        assertFalse(JsonInstant.encodeToString(view).contains(action.grant))
        assertTrue(resolve(frozen, WorkLedger.Decision("repeat", view.key, mapOf(original to WorkLedger.Resolution.REPEAT))))
        val resumed = claim(owner.id)!!
        val choice = reviewed(resumed)!!
        val revoked = reviewInstructions(owner.id, choice) { false }.single().jsonObject
        assertEquals("HOLD", revoked.getValue("decision").jsonPrimitive.content)
        assertFalse("request" in revoked)
        val live = reviewInstructions(owner.id, choice) { it == action }.single().jsonObject
        assertEquals(args, live["request"])
        assertEquals(issued.serverId.toString(), live.getValue("service").jsonPrimitive.content)
        assertTrue(awaitApproval(resumed, "confirm-again"))
        val approved = claimApproved(root.conversationId, "confirm-again")!!
        val next = WorkRun(this, approved, target, CollaborationConfig(), emptyList(), null, true) { true }
        suspend fun tryRepeat(index: Int, offered: WorkLedger.ExternalAction, arguments: kotlinx.serialization.json.JsonObject = args): Boolean {
            var allowed = false
            next.operation("${approved.attempt}:new:$index:", alias, arguments) {
                allowed = next.bindExternal(offered, "Shared · publish", arguments)
                listOf(UIMessagePart.Text("status"))
            }
            return allowed
        }
        assertFalse(tryRepeat(0, action.copy(server = kotlin.uuid.Uuid.random())))
        assertFalse(tryRepeat(1, action.copy(action = "erase")))
        assertFalse(tryRepeat(2, issued.copy(authorization = "new").workAction(actor)))
        assertFalse(tryRepeat(3, issued.workAction(kotlin.uuid.Uuid.random())))
        assertFalse(tryRepeat(4, action, buildJsonObject { put("destination", "B") }))
        assertTrue(tryRepeat(5, action))
        assertFalse(tryRepeat(6, action))
        assertEquals(1, operations(owner.id).count { it.evidence()?.repeatOf == original })
    }

    @Test fun repeatUsesTheWholeSignedInputAndMissingArgumentsOnlyDisableThatStep() = runLedgerTest { db ->
        val owner = enqueueStarted(root, "write")!!
        val run = WorkRun(this, owner, WorkTarget("branch", "auth"), CollaborationConfig(), emptyList(), null, false) { true }
        val requests = mapOf(
            "exact" to buildJsonObject { put("command", "x".repeat(240)); put("cwd", "/workspace/sub") },
            "long" to buildJsonObject { put("command", "x".repeat(530_000) + "末尾🌙"); put("timeout", 30) },
            "edit" to buildJsonObject {
                put("path", "/workspace/chapter.md")
                put("old_text", "before")
                put("new_text", "after")
                put("replace_all", false)
                put("start", 37)
                put("end", 43)
            },
            "lost" to buildJsonObject { put("command", "small") },
        )
        for ((id, args) in requests) {
            val tool = if (id == "edit") BuiltinToolIds.WORKSPACE_EDIT_FILE else BuiltinToolIds.WORKSPACE_SHELL
            assertTrue(runCatching {
                run.operation("${owner.attempt}:$id", tool, args, tool) { error("unconfirmed") }
            }.isFailure)
        }
        freezeOnStart()
        val current = get(owner.id)!!
        val first = review(current)
        assertEquals(4, first.issues.count { it.canRepeat })
        assertEquals(240, first.issues.first { it.id.endsWith(":exact") }.preview?.length)
        assertTrue(versions().isEmpty())
        val missing = operations(owner.id).first { it.operationId.endsWith(":lost") }.evidence()!!.requestVersion!!
        db.openHelper.writableDatabase.execSQL("DELETE FROM work_block WHERE sha256 = ?", arrayOf(version(missing)!!.sha256))
        val latest = review(current)
        assertEquals(listOf("${owner.attempt}:lost"), latest.issues.filterNot { it.canRepeat }.map { it.id })
        val all = first.issues.associate { it.id to WorkLedger.Resolution.REPEAT }
        assertFalse(resolve(current, WorkLedger.Decision("stale", first.key, all)))
        val choices = latest.issues.filter { it.canRepeat }.associate { it.id to WorkLedger.Resolution.REPEAT }
        val decision = WorkLedger.Decision("approved", latest.key, choices)
        assertTrue(resolve(current, decision))
        val resumed = claim(owner.id)!!
        val instructions = reviewInstructions(owner.id, reviewed(resumed)!!)
        for (entry in instructions) {
            val item = entry.jsonObject
            val id = item.getValue("operation").jsonPrimitive.content.substringAfter(':')
            if (id == "lost") {
                assertEquals("HOLD", item.getValue("decision").jsonPrimitive.content)
                assertFalse("request" in item)
            } else {
                assertEquals("REPEAT", item.getValue("decision").jsonPrimitive.content)
                assertTrue("complete arguments for $id", requests[id] == item["request"])
            }
        }
        assertEquals(4, instructions.size)
    }

    @Test fun aLegacyPreviewCannotSubstituteForTheOriginalMessageAndPart() = runLedgerTest {
        val owner = enqueueStarted(root, "old")!!
        val original = buildJsonObject { put("path", "/workspace/note"); put("old_text", "word"); put("new_text", "replacement") }
        val tool = BuiltinToolIds.WORKSPACE_EDIT_FILE
        val message = UIMessage.assistant("").copy(parts = listOf(
            UIMessagePart.Tool("same", tool, original.toString()), UIMessagePart.Tool("same", tool, "{}"),
        ))
        assertTrue(storeHistory(owner, JsonInstant.encodeToString(listOf(message))))
        val scope = "call/" + JsonInstant.encodeToString(WorkLedger.ToolEvidence(tool, preview = "replacement"))
        for (index in 0..1) {
            val position = "${owner.attempt}:${message.id}:$index:same"
            assertTrue(beginOperation(owner, position, tool, CliPrompts.hash(original.toString()), scope))
        }
        freezeOnStart()
        val issues = review(get(owner.id)!!).issues
        assertEquals(listOf(true, false), issues.map { it.canRepeat })
        assertEquals(original, repeatArguments(operations(owner.id).first()))
    }

    @Test fun selectedDocumentAndHistoryAreAcknowledgedTogetherOrNotAtAll() = runLedgerTest { db ->
        val owner = enqueueStarted(root, "main")!!
        val child = claim(enqueue(worker, "list", owner).id)!!
        val original = "selected-only-" + "章".repeat(40_000) + "🌙"
        assertTrue(finish(child, original))
        val selected = get(child.id)!!.resultId!!
        val old = listOf(UIMessage.user("previous history"))
        val oldJson = JsonInstant.encodeToString(old)
        assertTrue(storeHistory(owner, oldJson))
        assertTrue(beginOperation(owner, "one", "coordinate", "unknown"))
        freezeOnStart()
        val stuck = get(owner.id)!!
        assertTrue(resolve(stuck, WorkLedger.Decision("continue", review(stuck).key, emptyMap(), selected)))
        val incoming = buildJsonObject { put("selectedVersion", selected); put("document", original); put("events", JsonArray(emptyList())) }
        val raw = db.openHelper.writableDatabase
        for ((index, clause) in listOf(
            "ON work_version WHEN NEW.kind = 'HISTORY'",
            "ON work_operation WHEN NEW.name = 'REVIEW'",
        ).withIndex()) {
            val current = claim(owner.id)!!
            assertTrue(inbox(current).isEmpty())
            val run = WorkRun(this, current, WorkTarget("branch", "auth"), CollaborationConfig(),
                emptyList(), incoming.toString(), true, deliveryVersion = selected) { true }
            run.beforeSend(run.withResults(old))
            raw.execSQL("CREATE TRIGGER reject_ack BEFORE UPDATE $clause BEGIN SELECT RAISE(ABORT, 'storage failure'); END")
            try {
                assertTrue(runCatching { run.acknowledged() }.isFailure)
            } finally {
                raw.execSQL("DROP TRIGGER reject_ack")
            }
            assertFalse(run.received)
            assertEquals(oldJson, history(current))
            assertEquals(selected, reviewed(current)?.version)
            assertNull(reviewed(current)?.receivedAt)
            freezeOnStart()
            val interrupted = get(current.id)!!
            control(owner.id, interrupted.attempt, interrupted.revision, "resume-$index", WorkAction.RESUME)
        }
        val last = claim(owner.id)!!
        val run = WorkRun(this, last, WorkTarget("branch", "auth"), CollaborationConfig(),
            emptyList(), incoming.toString(), true, deliveryVersion = reviewed(last)?.version) { true }
        run.beforeSend(run.withResults(old))
        run.acknowledged()
        assertTrue(run.received)
        assertNull(reviewed(last))
        assertTrue(history(last)!!.contains(original))
        assertEquals(1, attempts(child.id).size)
    }

    @Test fun recoverySeparatesIdenticalArgumentsByCallSiteAndLeavesQueriesAvailable() = runLedgerTest {
        val main = enqueueStarted(root, "start")!!
        val command = buildJsonObject { put("CommandLine", "same") }
        val config = CollaborationConfig(mode = CollaborationMode.TRINE)
        val target = WorkTarget("branch", "auth")
        val first = WorkRun(this, main, target, config, emptyList(), null, false) { true }
        val coordinates = listOf("message:0:", "message:1:")
        for (position in coordinates) {
            val failed = runCatching {
                first.operation("${main.attempt}:$position", "shell", command, "run_command") { error("interrupted") }
            }
            assertTrue(failed.isFailure)
        }
        assertTrue(first.beginNative("tool", "run_command", command, "original"))
        val status = buildJsonObject { put("action", "status") }
        assertTrue(beginOperation(main, "${main.attempt}:message:2:", "coordinate.status", "query"))
        freezeOnStart()
        val stopped = get(main.id)!!
        val pending = review(stopped)
        val repeat = "${main.attempt}:${coordinates.first()}"
        assertTrue(resolve(stopped, WorkLedger.Decision("continue", pending.key, mapOf(repeat to WorkLedger.Resolution.REPEAT))))
        val next = claim(main.id)!!
        val run = WorkRun(this, next, target, config, emptyList(), "resume", true, withheld = withheld(next, null)) { true }
        val ran = mutableListOf<String>()
        suspend fun call(position: String) = run.operation("${next.attempt}:$position", "shell", command, "run_command") {
            ran.add(position)
            listOf(UIMessagePart.Text(position))
        }
        call(coordinates.first())
        assertTrue(runCatching { call(coordinates.last()) }.isFailure)
        call("fresh:1:")
        assertEquals(listOf(coordinates.first(), "fresh:1:"), ran)
        assertFalse(run.beginNative("tool", "run_command", command, "original"))
        assertTrue(run.beginNative("tool", "run_command", command, "fresh"))
        for (index in 2..3) {
            val result = run.operation("${next.attempt}:message:$index:", "coordinate", status, BuiltinToolIds.COORDINATE) {
                listOf(UIMessagePart.Text(index.toString()))
            }
            assertEquals(index.toString(), (result.single() as UIMessagePart.Text).text)
        }
    }

    @Test fun db60AgyBridgeAndLetterUseDifferentPrefixesButTheSameRequest() = runLedgerTest {
        val main = enqueueStarted(root, "start")!!
        val source = claim(enqueue(worker.copy(backend = "AGY"), "child", main).id)!!
        assertTrue(beginOperation(source, "1:request", "rk__coordinate", "hash"))
        val event = message(source, main, "Which version?", "${source.attempt}:1:request", WorkKind.QUESTION)!!
        freezeOnStart()
        val original = operations(source.id).single { it.operationId == "1:request" }
        assertEquals(WorkStage.PROCESSED, original.stage)
        assertEquals(event.id, original.scope)
        assertEquals(WorkStatus.INTERRUPTED, get(source.id)?.status)
        freezeOnStart()
        assertEquals(1, deliveries(source.id).count { it.kind == WorkKind.QUESTION })
    }

    @Test fun changingTheHistoryWhileReadingNeverDropsAnAlreadySelectedBlock() = runLedgerTest {
        val task = enqueueStarted(root, "main")!!
        val chunks = listOf("甲".repeat(40000) + "末章", "乙".repeat(65534) + "🌙终章")
        assertTrue(storeHistory(task, chunks.first()))
        val start = CompletableDeferred<Unit>()
        coroutineScope {
            val writer = async(Dispatchers.Default) {
                start.await()
                repeat(18) { assertTrue(storeHistory(task, chunks[(it + 1) % 2])) }
            }
            val readers = List(2) { async(Dispatchers.Default) {
                start.await()
                repeat(25) { assertTrue("Only a complete published history can be observed", history(task) in chunks) }
            } }
            start.complete(Unit)
            writer.await()
            readers.awaitAll()
        }
    }

    @Test fun aSingleWorkerSlotLetsAnotherReadFinishAndReopensOnlyTheExpiredApproval() = runLedgerTest {
        val ledger = this
        val main = enqueueStarted(root, "start")!!
        val child = claim(enqueue(worker, "worker", main, wait = true).id)!!
        val model = Model(modelId = "pending-batch", abilities = listOf(ModelAbility.TOOL))
        val settings = Settings(
            providers = listOf(ProviderSetting.OpenAI(models = listOf(model), baseUrl = "http://localhost", apiKey = "fixture")),
            toolExecution = ToolExecutionConfig(maxParallel = 1),
        )
        val batch = listOf(UIMessage.user("read and propose changes"), UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool("same", BuiltinToolIds.WORKSPACE_WRITE_FILE, """{"path":"/workspace/a"}"""),
                UIMessagePart.Tool("same", BuiltinToolIds.WORKSPACE_READ_FILE, """{"path":"/workspace/b"}"""),
            ),
        ))
        var writes = 0
        var reads = 0
        val approvals = SpecialistApprovals()
        val current = WorkTarget("branch", "auth")
        val config = CollaborationConfig(mode = CollaborationMode.TRINE)
        val gates = Semaphore(1)
        val loop = GlobalContext.get().get<GenerationLoop>()
        suspend fun execute(task: WorkTask, previous: Boolean): List<UIMessagePart.Tool> {
            val slot = WorkCoordinator.Slot(gates::acquire, gates::release)
            val records = if (previous) ledger.operations(task.id).filter { it.attempt == task.attempt - 1 } else emptyList()
            val run = WorkRun(ledger, task, current, config, emptyList(), null, previous,
                slot = slot, interruptedBatch = records) { true }
            val calls = if (previous) run.withResults(JsonInstant.decodeFromString<List<UIMessage>>(ledger.history(task)!!)) else batch
            val writeId = BuiltinToolIds.WORKSPACE_WRITE_FILE
            val readId = BuiltinToolIds.WORKSPACE_READ_FILE
            val write = Tool(name = writeId, description = "write", parameters = { null },
                workspaceIdentity = WorkspaceToolIdentity("workspace", writeId, mode = WorkspaceToolMode.NORMAL),
                needsApproval = { true },
                execute = { writes++; listOf(UIMessagePart.Text("wrote a")) },
            ).withWorkerApproval { id, args ->
                approvals.ask("chat", "worker", false, id, "/workspace/a", null, args.toString())
            }
            val read = Tool(name = readId, description = "read", parameters = { null },
                workspaceIdentity = WorkspaceToolIdentity("workspace", readId, mode = WorkspaceToolMode.NORMAL),
                execute = { reads++; listOf(UIMessagePart.Text("read b")) },
            )
            return slot.use {
                withContext(run) {
                    loop.generateText(settings, model, calls, assistant = Assistant(), tools = listOf(write, read), maxSteps = 1)
                        .toList().filterIsInstance<GenerationChunk.Messages>().last().messages.last().getTools()
                }
            }
        }
        withTimeout(20_000) {
            val waiting = async { execute(child, false) }
            val first = approvals.pending.first { it.isNotEmpty() }.single()
            ledger.observeChanges().first { ledger.history(child)?.contains("read b") == true }
            assertTrue(gates.tryAcquire())
            gates.release()
            assertEquals(0, writes)
            assertEquals(1, reads)
            ledger.freezeOnStart()
            waiting.cancelAndJoin()
            assertFalse(approvals.resolve("chat", first.id, true))
            val frozen = ledger.get(child.id)!!
            assertEquals(WorkStatus.INTERRUPTED, frozen.status)
            ledger.control(child.id, frozen.attempt, frozen.revision, "resume", WorkAction.RESUME)
            val resumed = ledger.claim(child.id)!!
            val executing = async { execute(resumed, true) }
            val second = approvals.pending.first { it.isNotEmpty() }.single()
            assertNotEquals(first.id, second.id)
            assertTrue(approvals.resolve("chat", second.id, true))
            val outputs = executing.await()
            assertEquals(listOf("wrote a", "read b"), outputs.map { (it.output.single() as UIMessagePart.Text).text })
            assertEquals(1, writes)
            assertEquals(1, reads)
        }
    }

    @Test fun aLiveApprovalIsConsumedOnlyOnceAndNeverCarriesIntoAnotherProcess() = runLedgerTest {
        val main = enqueueStarted(root, "start")!!
        assertTrue(beginOperation(main, "first", "workspace_edit_file", "args"))
        assertTrue(requestDecision(main, "review", "first", "chapter 1"))
        assertFalse(recordDecision(main, "review", "different", true))
        val accepted = coroutineScope {
            listOf(false, true).map { value -> async { recordDecision(main, "review", "first", value) } }.awaitAll()
        }
        assertEquals(1, accepted.count { it })
        settleOperation(main, "first", WorkStage.PROCESSED)
        assertTrue(beginOperation(main, "second", "workspace_edit_file", "args"))
        assertTrue(requestDecision(main, "again", "second", "chapter 2"))
        freezeOnStart()
        assertFalse(recordDecision(main, "again", "second", true))
        assertEquals(WorkStatus.INTERRUPTED, get(main.id)!!.status)
        assertEquals(WorkStage.DISCARDED, operations(main.id).first { it.operationId == "decision/again" }.stage)
    }

    @Test fun aLiveDecisionCannotOutlastTheGrantOrAuthorizeADifferentAttempt() = runLedgerTest {
        val main = enqueueStarted(root, "main")!!
        val approvals = SpecialistApprovals()
        val granted = java.util.concurrent.atomic.AtomicBoolean(true)
        val run = WorkRun(this, main, WorkTarget("branch", "auth"), CollaborationConfig(), emptyList(), null, false) {
            granted.get()
        }
        val calls = java.util.concurrent.atomic.AtomicInteger()
        val afterApproval = CompletableDeferred<Unit>()
        val hold = CompletableDeferred<Unit>()
        suspend fun edit(index: Int) = withContext(run) {
            val args = buildJsonObject { put("path", "/workspace/scene"); put("text", "revision $index") }
            run.operation("${main.attempt}:edit:$index:", "edit", args, BuiltinToolIds.WORKSPACE_WRITE_FILE) {
                if (approvals.ask(main.conversationId, main.label, false, "workspace:write", "scene", null, args.toString())) {
                    if (index == 3) {
                        afterApproval.complete(Unit)
                        hold.await()
                    }
                    calls.incrementAndGet()
                }
                listOf(UIMessagePart.Text("handled"))
            }
        }
        withTimeout(15_000) {
            val revoked = async { runCatching { edit(1) } }
            val request = approvals.pending.first { it.isNotEmpty() }.single()
            assertEquals(main.id, request.taskId)
            assertEquals(main.attempt, request.attempt)
            granted.set(false)
            assertTrue(approvals.resolve(main.conversationId, request.id, true))
            assertTrue(revoked.await().isFailure)
            assertEquals(0, calls.get())
            assertEquals("APPROVAL_EXPIRED", operations(main.id).single { it.operationId == "decision/${request.id}" }.error)
            granted.set(true)
            val normal = async { edit(2) }
            val disputed = approvals.pending.first { it.isNotEmpty() }.single()
            val accepted = listOf(true, false).map { allow ->
                async(Dispatchers.Default) { allow to approvals.resolve(main.conversationId, disputed.id, allow) }
            }.awaitAll().single { it.second }
            normal.await()
            assertEquals(if (accepted.first) 1 else 0, calls.get())
            val completed = calls.get()
            val interrupted = async { edit(3) }
            val last = approvals.pending.first { it.isNotEmpty() }.single()
            assertTrue(approvals.resolve(main.conversationId, last.id, true))
            afterApproval.await()
            freezeOnStart()
            interrupted.cancelAndJoin()
            assertEquals(WorkStatus.UNKNOWN, get(main.id)?.status)
            assertFalse(approvals.resolve(main.conversationId, last.id, true))
            assertNull(claim(main.id))
            assertEquals(completed, calls.get())
        }
    }

    @Test fun selectingOneVersionKeepsAnUnrelatedUnmatchedResultOutOfTheNextRequest() = runLedgerTest { db ->
        val main = enqueueStarted(root, "main")!!
        val first = claim(enqueue(worker, "reader-a", main).id)!!
        val second = claim(enqueue(worker.copy(id = "reader-b"), "reader-b", main).id)!!
        assertTrue(finish(first, "Use A"))
        assertTrue(finish(second, "Keep B"))
        val a = get(first.id)!!.resultId!!
        val b = get(second.id)!!.resultId!!
        for ((source, version) in listOf(first to a, second to b)) {
            db.workDao().insert(me.rerere.rikkihub.data.board.WorkDelivery(
                "mail-$version", source.id, main.id, WorkKind.RESULT, version, System.currentTimeMillis(),
                main.goalRevision, true,
            ))
        }
        assertTrue(beginOperation(main, "uncertain", "coordinate", "old"))
        freezeOnStart()
        val stuck = get(main.id)!!
        val pending = review(stuck)
        assertEquals(setOf(a, b), pending.saved.map { it.id }.toSet())
        assertTrue(resolve(stuck, WorkLedger.Decision("use-a", pending.key, emptyMap(), a)))
        val receiver = claim(main.id)!!
        val events = inbox(receiver)
        assertEquals(a, events.single().versionId)
        assertEquals("Use A", text(a))
        receive(receiver)
        assertTrue(finish(receiver, "Using A"))
        assertEquals(WorkStatus.COMPLETED, get(main.id)?.status)
        assertNull(claim(main.id))
        assertEquals(WorkStage.PROCESSED, delivery("mail-$a")?.stage)
        assertEquals(WorkStage.PENDING, delivery("mail-$b")?.stage)
        assertEquals(false, delivery("mail-$b")?.wake)
        assertEquals("Keep B", text(b))
        assertEquals(1, attempts(first.id).size)
        assertEquals(1, attempts(second.id).size)
    }

    @Test fun aConfirmedReplacementRetainsTheOriginalDraftAndTheOutstandingStep() = runLedgerTest {
        val main = enqueueStarted(root, "main")!!
        assertTrue(checkpoint(main, "Unfinished work"))
        assertTrue(beginOperation(main, "old-command", "shell", "hash"))
        freezeOnStart()
        val original = get(main.id)!!
        val old = version(original.draftId!!)!!
        val initial = review(original)
        val decision = WorkLedger.Decision("move", initial.key, emptyMap(), newTask = true, recipient = "companion")
        val copy = worker.copy(id = "replacement", role = "companion", label = "Chosen replacement")
        assertTrue(resolve(original, decision, copy))
        assertTrue(resolve(original, decision, copy))
        val replacement = claim(copy.id)!!
        val retained = version(replacement.draftId!!)!!
        assertNotEquals(old.id, retained.id)
        assertNotEquals(old.documentId, retained.documentId)
        assertEquals(old.sha256, retained.sha256)
        assertEquals("Unfinished work", text(old.id))
        assertEquals("Unfinished work", text(retained.id))
        assertEquals(WorkStatus.STOPPED, get(main.id)?.status)
        assertEquals("old-command", review(replacement).issues.single().id)
        assertNull(claim(main.id))
        assertEquals(2, list(main.conversationId).size)
    }

    @Test fun managedAgyQuestionAndListedCliReplySurviveRoomReopen() = runBlocking {
        val database = "work-bridge-${kotlin.uuid.Uuid.random()}.db"
        fun open() = Room.databaseBuilder(context, AppDatabase::class.java, database)
            .openHelperFactory(RequerySQLiteOpenHelperFactory()).build()
        var db = open()
        val config = CollaborationConfig(mode = CollaborationMode.TRINE)
        val target = WorkTarget("branch", "auth")
        val stop = buildJsonObject {
            put("terminationReason", "TERMINAL_CUSTOM_HOOK")
            put("fullyIdle", true)
            put("continuationActive", false)
        }
        try {
            val ledger = WorkLedger(db)
            val main = ledger.enqueueStarted(root, "owner")!!
            val child = ledger.claim(ledger.enqueue(worker.copy(backend = "AGY"), "assign", main, wait = true).id)!!
            assertTrue(ledger.park(main))
            val reader = WorkRun(ledger, child, target, config, emptyList(), null, false, freehand = true) { true }
            val tool = AcpLocalBridge.nativeToolsToBridge(WorkRun.communication(config, child.role, child = true)).single()
            val turn = AcpLocalBridge.Turn(ActiveTurnContext(messageId = "message", recordContext = reader))
            val handoff: AgyHandoff = turn.handoff
            val ask = buildJsonObject { put("action", "ask"); put("text", "哪一卷？") }
            val hook = buildJsonObject { putJsonObject("toolCall") { put("id", "ask") } }
            val eventId: String
            try {
                handoff.hook("PreInvocation", buildJsonObject { put("invocationNum", 0) }, 1, true)
                handoff.hook("PreToolUse", hook, 2, false)
                val position = turn.position("session-a", "ask")
                assertNotEquals(position, turn.position("session-b", "ask"))
                val call = AcpLocalBridge.McpCall(ToolExecutionContext("ask") {}, "agy:$position", handoff)
                val receipt = withContext(reader + call) {
                    reader.operation("${child.attempt}:${call.operationId}", "rk__coordinate", ask, tool.rawName) {
                        tool.execute(ask)
                    }
                }
                eventId = (receipt.single() as UIMessagePart.Text).text
                assertEquals(eventId, ledger.get(child.id)?.questionId)
                handoff.hook("PostToolUse", hook, 3, true)
                assertTrue(handoff.hook("PreInvocation", buildJsonObject { put("invocationNum", 1) }, 4, true))
                handoff.hook("Stop", stop, 5, true)
                reader.checkAgy(turn.finish(AcpPromptResult("end_turn", null)))
                assertTrue(ledger.park(child))
            } finally {
                turn.job.cancel()
            }
            db.close()
            db = open()
            val restored = WorkLedger(db)
            restored.freezeOnStart()
            restored.freezeOnStart()
            for (entry in listOf(child, main)) {
                val frozen = restored.get(entry.id)!!
                assertEquals(WorkStatus.INTERRUPTED, frozen.status)
                assertNull(restored.claim(entry.id))
                restored.control(frozen.id, frozen.attempt, frozen.revision, "resume-${frozen.id}", WorkAction.RESUME)
            }
            val parent = restored.claim(main.id)!!
            assertEquals(eventId, restored.inbox(parent).single().id)
            restored.receive(parent)
            val calls = WorkRun.communication(config, parent.role, child = false)
            val listed = AntigravityCliHandoff("offline", calls)
            val wire = listed.exposed.keys.single()
            val args = buildJsonObject { put("action", "reply"); put("text", "第二卷") }
            listed.hook("PreInvocation", buildJsonObject { put("invocationNum", 0) }, 1)
            listed.observe(buildJsonObject {
                put("sessionUpdate", "tool_call"); put("toolCallId", "answer"); put("status", "in_progress")
            })
            val payload = buildJsonObject {
                putJsonObject("toolCall") {
                    put("id", "answer"); put("name", "call_mcp_tool")
                    putJsonObject("args") {
                        put("ServerName", "offline"); put("ToolName", wire); put("Arguments", args)
                    }
                }
            }
            val issued = listed.hook("PreToolUse", payload, 2)
            assertTrue(listed.receive(JsonPrimitive(1), buildJsonObject {
                put("name", wire); put("arguments", issued.getValue("overwrite").jsonObject.getValue("Arguments"))
                putJsonObject("_meta") { put("antigravity.google/conversation_id", "session-c"); put("progressToken", "1") }
            }, "session-c"))
            listed.acknowledged()
            listed.hook("PostToolUse", payload, 3)
            listed.hook("PreInvocation", buildJsonObject { put("invocationNum", 1) }, 4)
            listed.hook("Stop", stop, 5)
            val intent = listed.finish(AcpPromptResult("end_turn", null)).single()
            assertEquals(args, intent.arguments)
            assertEquals(eventId, restored.get(child.id)?.questionId)
            val model = Model(modelId = "offline-call", abilities = listOf(ModelAbility.TOOL))
            val settings = Settings(providers = listOf(ProviderSetting.OpenAI(models = listOf(model),
                baseUrl = "https://offline.invalid", apiKey = "fixture")))
            val writer = WorkRun(restored, parent, target, config, restored.inbox(parent), null, true, freehand = true) { true }
            val history = listOf(UIMessage.user("ask"), UIMessage(role = MessageRole.ASSISTANT,
                parts = listOf(UIMessagePart.Tool(intent.id, intent.name, intent.arguments.toString()))))
            withContext(writer) {
                GlobalContext.get().get<GenerationLoop>().generateText(settings, model, history, assistant = Assistant(),
                    tools = calls, maxSteps = 1).toList()
            }
            assertTrue(restored.park(parent))
            val continuing = restored.claim(child.id)!!
            val reply = restored.inbox(continuing).single()
            assertEquals(WorkKind.REPLY, reply.kind)
            assertEquals(eventId, reply.questionId)
            assertEquals("第二卷", restored.text(reply.versionId!!))
            restored.receive(continuing)
            assertTrue(restored.finish(continuing, "第二卷第七章"))
            val receiver = restored.claim(main.id)!!
            val result = restored.inbox(receiver).single()
            assertEquals(WorkKind.RESULT, result.kind)
            assertEquals("第二卷第七章", restored.text(result.versionId!!))
            restored.receive(receiver)
            assertTrue(restored.finish(receiver, "完成"))
            assertEquals(3, restored.deliveries(main.id).size)
            assertTrue(restored.deliveries(main.id).all { it.stage == WorkStage.PROCESSED })
        } finally {
            db.close()
            context.deleteDatabase(database)
        }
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

    @Test fun mainApprovalOwnsTheBatchBeforeTheIndependentResultReachesTheScreen() = runLedgerTest {
        val ledger = this
        val chat = Conversation.ofId(kotlin.uuid.Uuid.random())
        val request = UIMessage.user("Read and propose")
        val task = enqueueStarted(root.copy(conversationId = chat.id.toString(), anchor = request.id.toString()), "start")!!
        val model = Model(modelId = "pending-only", abilities = listOf(ModelAbility.TOOL))
        val settings = Settings(
            providers = listOf(ProviderSetting.OpenAI(models = listOf(model), baseUrl = "https://offline.invalid", apiKey = "fixture")),
            toolExecution = ToolExecutionConfig(maxParallel = 1),
        )
        var reads = 0
        var writes = 0
        val writeId = BuiltinToolIds.WORKSPACE_WRITE_FILE
        val readId = BuiltinToolIds.WORKSPACE_READ_FILE
        val tools = listOf(
            Tool(name = writeId, description = "write", parameters = { null }, needsApproval = { true },
                workspaceIdentity = WorkspaceToolIdentity("workspace", writeId),
                execute = { writes++; listOf(UIMessagePart.Text("unexpected write")) }),
            Tool(name = readId, description = "read", parameters = { null },
                workspaceIdentity = WorkspaceToolIdentity("workspace", readId),
                execute = { reads++; listOf(UIMessagePart.Text("read original")) }),
        )
        val original = UIMessage.assistant("").copy(parts = listOf(
            UIMessagePart.Tool("", writeId, """{"path":"/workspace/a"}"""),
            UIMessagePart.Tool("", readId, """{"path":"/workspace/b"}"""),
        ))
        val loop = GlobalContext.get().get<GenerationLoop>()
        val run = WorkRun(ledger, task, WorkTarget("branch", "auth"), CollaborationConfig(), emptyList(), null, false) { true }
        // Stop observing at the independently completed read, before ChatService sees GenerationEnd.
        val observed = withContext(run) {
            loop.generateText(settings, model, listOf(request, original), assistant = Assistant(), tools = tools, maxSteps = 1)
                .first { it is GenerationChunk.Messages && it.messages.last().getTools().getOrNull(1)?.isExecuted == true }
        } as GenerationChunk.Messages
        val shown = observed.messages.last()
        val position = PendingToolRef(shown.id, 0, shown.getTools().first())
        assertTrue(position.tool.isPending)
        assertFalse(approvalCurrent(task.conversationId, shown.id.toString()))
        freezeOnStart()
        restoreMainApprovals(chat.copy(messageNodes = listOf(request.toMessageNode(), shown.toMessageNode())))
        val frozen = get(task.id)!!
        assertEquals(WorkStatus.PAUSED, frozen.resumeStatus)
        control(task.id, frozen.attempt, frozen.revision, "restore", WorkAction.RESUME)
        assertNull(claim(task.id))
        assertTrue(approvalCurrent(task.conversationId, shown.id.toString(), position))
        assertFalse(approvalCurrent(task.conversationId, shown.id.toString(), position.copy(partIndex = 1)))
        assertFalse(approvalCurrent(task.conversationId, shown.id.toString(), position.copy(tool = position.tool.copy(input = "{}"))))
        val resumed = claimApproved(task.conversationId, shown.id.toString())!!
        assertEquals(task.id, resumed.id)
        val denied = shown.copy(parts = listOf(position.tool.copy(approvalState = ToolApprovalState.Denied("no")), shown.parts[1]))
        val originalBatch = JsonInstant.decodeFromString<List<UIMessage>>(history(resumed)!!)
        val resumedBatch = WorkRun.applyApproval(originalBatch, denied)
        val outputs = withContext(WorkRun(ledger, resumed, run.target, run.config, emptyList(), null, false) { true }) {
            loop.generateText(settings, model, resumedBatch, assistant = Assistant(), tools = tools, maxSteps = 1)
                .toList().filterIsInstance<GenerationChunk.Messages>().last().messages.last().getTools()
        }
        assertTrue(outputs.all { it.isExecuted })
        assertEquals(1, reads)
        assertEquals(0, writes)
        assertEquals(1, list(task.conversationId).size)
    }

    @Test fun anOlderInterruptedBatchOnlyRecoversItsOwnVisiblePendingCard() = runLedgerTest {
        val chat = Conversation.ofId(kotlin.uuid.Uuid.random())
        val request = UIMessage.user("old task")
        val pending = UIMessagePart.Tool("same", "write", "{}", approvalState = ToolApprovalState.Pending)
        val done = UIMessagePart.Tool("same", "read", "{}", listOf(UIMessagePart.Text("saved answer")))
        val reply = UIMessage.assistant("").copy(parts = listOf(pending, done))
        val first = enqueueStarted(root.copy(conversationId = chat.id.toString(), anchor = request.id.toString()), "first")!!
        val unrelated = enqueueStarted(root.copy(id = "other", conversationId = chat.id.toString(), anchor = "other"), "second")!!
        assertTrue(storeHistory(first, JsonInstant.encodeToString(listOf(request, reply))))
        freezeOnStart()
        val otherBranch = reply.copy(id = kotlin.uuid.Uuid.random())
        restoreMainApprovals(chat.copy(messageNodes = listOf(request.toMessageNode(), otherBranch.toMessageNode())))
        assertEquals(WorkStatus.RUNNING, get(first.id)?.resumeStatus)
        val original = chat.copy(messageNodes = listOf(request.toMessageNode(), reply.toMessageNode()))
        restoreMainApprovals(original)
        restoreMainApprovals(original)
        assertEquals(WorkStatus.PAUSED, get(first.id)?.resumeStatus)
        assertEquals(WorkStatus.RUNNING, get(unrelated.id)?.resumeStatus)
        val other = get(unrelated.id)!!
        control(other.id, other.attempt, other.revision, "other-resume", WorkAction.RESUME)
        assertEquals(other.id, claim(other.id)?.id)
        val received = get(first.id)!!
        control(first.id, received.attempt, received.revision, "approval-resume", WorkAction.RESUME)
        assertEquals(first.id, claimApproved(received.conversationId, reply.id.toString())?.id)
        assertEquals(2, list(received.conversationId).size)
    }

    @Test fun aLegacyCardWithoutPrivateHistoryRequiresTheExactRecordedReply() = runLedgerTest {
        val chat = Conversation.ofId(kotlin.uuid.Uuid.random())
        val request = UIMessage.user("request")
        val tool = UIMessagePart.Tool("", "offline", "{}", approvalState = ToolApprovalState.Pending)
        val shown = UIMessage.assistant("").copy(parts = listOf(tool))
        val other = shown.copy(id = kotlin.uuid.Uuid.random())
        val owner = enqueueStarted(root.copy(conversationId = chat.id.toString(), anchor = request.id.toString()), "start")!!
        linkRecord(owner, "CONTEXT", "run-one")
        freezeOnStart()
        val current = chat.copy(messageNodes = listOf(request.toMessageNode(), other.toMessageNode(), shown.toMessageNode()))
        restoreMainApprovals(current) { "unrelated" }
        assertEquals(WorkStatus.RUNNING, get(owner.id)?.resumeStatus)
        restoreMainApprovals(current) { if (it == "run-one") shown.id.toString() else null }
        val item = get(owner.id)!!
        assertEquals(WorkStatus.PAUSED, item.resumeStatus)
        control(owner.id, owner.attempt, item.revision, "resume", WorkAction.RESUME)
        assertNull(claimApproved(owner.conversationId, other.id.toString()))
        assertEquals(owner.id, claimApproved(owner.conversationId, shown.id.toString())?.id)
    }

    @Test fun storedAnswersAndDenialsAreRetainedButAnUnusedGrantMustBeAskedAgain() = runLedgerTest {
        for ((position, choice) in listOf(ToolApprovalState.Answered("answer"),
            ToolApprovalState.Denied("skip"), ToolApprovalState.Approved).withIndex()) {
            val chat = Conversation.ofId(kotlin.uuid.Uuid.random())
            val user = UIMessage.user("original")
            val task = enqueueStarted(root.copy(id = "copy-$position", conversationId = chat.id.toString(),
                anchor = user.id.toString()), "start")!!
            val part = UIMessagePart.Tool("", "tool", "{}", approvalState = ToolApprovalState.Pending)
            val offered = UIMessage.assistant("").copy(parts = listOf(part))
            val messageId = offered.id.toString()
            assertTrue(storeHistory(task, JsonInstant.encodeToString(listOf(user, offered)), offered))
            assertTrue(awaitApproval(task, messageId))
            val clicked = offered.copy(parts = listOf(part.copy(approvalState = choice)))
            freezeOnStart()
            val restore = restoreMainApprovals(chat.copy(messageNodes = listOf(user.toMessageNode(), clicked.toMessageNode())))
            val frozen = get(task.id)!!
            control(task.id, task.attempt, frozen.revision, "recover", WorkAction.RESUME)
            val current = get(task.id)!!
            if (choice is ToolApprovalState.Approved) {
                assertEquals(0, restore.single().partIndex)
                assertTrue(restore.single().tool.isPending)
                assertEquals(WorkStatus.PAUSED, current.status)
                assertNull(claim(task.id))
            } else {
                assertTrue(restore.isEmpty())
                assertEquals(WorkStatus.QUEUED, current.status)
                assertEquals(offered.id, savedDecision(current))
                assertEquals(task.id, claim(task.id)?.id)
            }
            assertEquals(1, list(task.conversationId).size)
        }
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
        val shown = review(task)
        assertTrue(defer(task, shown.key))
        assertFalse(settleOperation(main, "write", WorkStage.PROCESSED, confirmedHash = "different"))
        assertTrue(settleOperation(main, "write", WorkStage.PROCESSED, confirmedHash = "hash"))
        assertFalse(main.id in deferred())
        assertTrue(review(task).issues.isEmpty())
        assertFalse(resolve(task, WorkLedger.Decision("stale", shown.key, mapOf("write" to WorkLedger.Resolution.REPEAT))))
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

    @Test fun freehandAgyDeliversTheSelectedVersionInOrderWithoutAFileTool() = runLedgerTest {
        val agent = CliAgent.BUILT_IN.single { it.id == CliAgent.AGY }.copy(maxMessageBytes = 2200)
        val profile = Files.createTempDirectory(context.cacheDir.toPath(), "freehand-parts").toFile()
        val content = "卷一 🌕\n".repeat(1000) + "末章"
        val selected = save("chat", "清单", content)
        val previous = save("chat", "原来的一版", "not selected")
        try {
            for (old in listOf(null, previous.id)) {
                val main = enqueueStarted(root.copy(id = "parent-$old"), "start-$old")!!
                val child = enqueue(worker.copy(id = "worker-$old"), "dispatch-$old", main, wait = true)
                assertTrue(park(main))
                assertTrue(finish(claim(child.id)!!, "补充材料"))
                val task = claim(main.id)!!
                val events = inbox(task)
                val payload = buildJsonObject {
                    put("goal", "核对名单")
                    put("document", content)
                    put("events", JsonArray(events.map { event ->
                        buildJsonObject { put("id", event.id); put("version", event.versionId); put("text", "补充材料") }
                    }))
                }.toString()
                val run = WorkRun(this, task, WorkTarget("branch", "auth", version = old), CollaborationConfig(),
                    events, payload, true, deliveryVersion = selected.id, freehand = true) { true }
                val last = run.project(agent, profile, allowRead = false)
                assertTrue(run.deliveryParts.isNotEmpty())
                assertTrue(run.documentPaths.isEmpty())
                val chunks = (run.deliveryParts + last).map { block ->
                    assertTrue(block.toString().toByteArray().size <= 2200)
                    JsonInstant.parseToJsonElement(block.getValue("resource").jsonObject.getValue("text").jsonPrimitive.content).jsonObject
                }
                assertEquals(payload, chunks.joinToString("") { it.getValue("text").jsonPrimitive.content })
                assertTrue(profile.listFiles().orEmpty().isEmpty())
                run.receivingParts = true
                run.beforeSend()
                run.acknowledgeAgy(AcpPromptResult("end_turn", null))
                assertFalse(run.received)
                assertEquals(WorkCoverage.PARTIAL, inbox(task).single().coverage)
                run.receivingParts = false
                run.acknowledgeAgy(AcpPromptResult("end_turn", null))
                assertTrue(run.received)
                assertEquals(WorkCoverage.FULL, inbox(task).single().coverage)
                assertTrue(finish(task, "完成"))
            }
        } finally {
            profile.deleteRecursively()
        }
    }
}
