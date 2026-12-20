package me.rerere.rikkihub.ui.pages.chat

import android.app.Application
import android.content.Intent
import android.graphics.Rect
import android.view.MotionEvent
import android.os.Bundle
import androidx.core.net.toUri
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.CompositionLocalProvider
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import kotlinx.coroutines.cancel
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.openai.OpenAIProvider
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.board.CompanionEngine
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.withTestCleanup
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.ui.components.message.MessagePartsBlock
import me.rerere.rikkihub.ui.floating.ChatFloatingPanel
import me.rerere.rikkihub.ui.floating.FloatingPanelPickers
import me.rerere.rikkihub.ui.floating.buildFloatingChatUiState
import me.rerere.rikkihub.service.MessageQueueState
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.data.board.WorkAction
import me.rerere.rikkihub.data.board.WorkKind
import me.rerere.rikkihub.data.board.WorkDelivery
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.board.WorkStage
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.WorkCoordinator
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.service.WorkTarget
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.data.repository.ConversationRepository
import me.rerere.rikkihub.ui.components.ui.toast.rememberToasterState
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.routes.webWorkSummaries
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class WorkPanelInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val scope = AppScope()
    private val conversation = Uuid.random().toString()
    private lateinit var scenario: ActivityScenario<RouteActivity>
    private lateinit var db: AppDatabase
    private lateinit var work: WorkCoordinator
    private lateinit var main: WorkTask
    private lateinit var worker: WorkTask

    @Before fun seed() = runBlocking {
        db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .openHelperFactory(RequerySQLiteOpenHelperFactory()).build()
        val ledger = WorkLedger(db)
        val koin = GlobalContext.get()
        val store = koin.get<SettingsStore>()
        val chat = koin.get<ChatService>()
        val id = Uuid.parse(conversation)
        val owner = InstrumentationRegistry.getArguments().getString("recoveryAssistant")?.let { Uuid.parse(it) }
            ?: store.settingsSnapshot().assistantId
        val ask = UIMessage.user("接回已保存的研究名单，写成提示词")
        val source = Conversation(id = id, title = "Resume a saved result", assistantId = owner,
            messageNodes = listOf(ask.toMessageNode()))
        koin.get<ConversationRepository>().insertConversation(source)
        chat.initializeConversation(id)
        val route = checkNotNull(checkNotNull(chat.boardSteward).route(chat.getConversationFlow(id).value))
        work = WorkCoordinator(ledger, context.applicationContext as Application, scope, store, chat)
        work.awaitRecovery()
        val model = (route.assistant.chatModelId ?: route.settings.chatModelId).toString()
        val destination = checkNotNull(work.target(route, ask.id.toString(), model))
        val spec = WorkLedger.Spec(conversation, ask.id.toString(), "main", "Draft", autoWake = false, label = "Writer",
            backend = model, contextKey = destination.branch, payload = JsonInstant.encodeToString(destination))
        db.withTransaction {
            main = ledger.enqueueStarted(spec, "user")!!
            worker = ledger.enqueue(spec.copy(id = Uuid.random().toString(), role = "expert:a", label = "Reader"), "delegate", main, wait = true)
            ledger.control(worker.id, worker.attempt, worker.revision, "pause", WorkAction.PAUSE)
            ledger.park(main)
            ledger.freezeOnStart()
        }
        main = ledger.get(main.id)!!
        scenario = ActivityScenario.launch(Intent(context, RouteActivity::class.java))
    }

    @After fun cleanUp() {
        if (::scenario.isInitialized) scenario.close()
        scope.cancel()
        if (::db.isInitialized) db.close()
        runBlocking {
            val repository = GlobalContext.get().get<ConversationRepository>()
            repository.getConversationById(Uuid.parse(conversation), seedBaseline = false)?.let { repository.deleteConversation(it) }
        }
    }

    private fun mount(content: @Composable () -> Unit) {
        scenario.onActivity { activity ->
            activity.setContent {
                RikkihubTheme {
                    CompositionLocalProvider(
                        LocalSettings provides Settings(),
                        LocalToaster provides rememberToasterState(),
                    ) { content() }
                }
            }
        }
    }

    private fun openPanel() {
        runBlocking { assertTrue(work.control(main, "resume", WorkAction.RESUME)) }
        mount { WorkPanel(work, conversation, global = false, onInspect = null, onDismiss = {}) }
        click("work_item_${main.id}")
    }

    @Test fun unconfirmedRowsOpenTheirOwnDraftAndKeepExistingChildResults() {
        val stuck = runBlocking {
            assertTrue(work.control(main, "stop-seed", WorkAction.STOP))
            val items = listOf(352, 6549).mapIndexed { index, bytes ->
                val key = "task-$index"
                val entry = work.ledger.enqueueStarted(WorkLedger.Spec(
                    conversation, key, "main", "Review $index", label = "Writer",
                ), key)!!
                assertTrue(work.ledger.checkpoint(entry, "a".repeat(bytes)))
                repeat(index + 1) { step ->
                    assertTrue(work.ledger.beginOperation(entry, "step-$step", "coordinate", "args"))
                }
                assertTrue(work.ledger.fail(entry, "PROCESS_INTERRUPTED"))
                work.ledger.get(entry.id)!!
            }
            val result = work.ledger.save(conversation, "Reader", "Scene list")
            db.openHelper.writableDatabase.execSQL(
                "UPDATE work_task SET parent_id=?, status='COMPLETED', result_id=? WHERE id=?",
                arrayOf(items.first().id, result.id, worker.id),
            )
            items to result
        }
        mount { WorkRecoveryDialog(work) }
        val (items, result) = stuck
        node("work_open_${items.last().id}")
        click("work_open_${items.first().id}")
        click("work_view_result_${result.id}")
        renderedWindow("work_document_text") { "Scene list" in it }
        runBlocking {
            assertTrue(items.all { work.ledger.get(it.id)?.status == WorkStatus.UNKNOWN })
            assertTrue(items.all { work.ledger.attempts(it.id).size == 1 })
        }
    }

    @Test fun selectOriginalAndFinishTheMainChatWithoutAnotherDispatch() {
        val args = InstrumentationRegistry.getArguments()
        val actor = args.getString("recoveryAssistant")
        val model = args.getString("recoveryModel")
        org.junit.Assume.assumeTrue("Requires the isolated recovery test model gateway", actor != null && model != null)
        val koin = GlobalContext.get()
        val store = koin.get<SettingsStore>()
        val chat = koin.get<ChatService>()
        val owner = Uuid.parse(requireNotNull(actor))
        val modelId = Uuid.parse(requireNotNull(model))
        val id = Uuid.parse(conversation)
        val original = runBlocking {
            withTimeout(10_000) { store.settingsFlow.first { settings ->
                settings.assistants.any { it.id == owner && it.chatModelId == modelId }
            } }
        }
        require(original.findModelById(modelId)?.modelId?.startsWith("rk-recovery-") == true)
        val expected = "写作提示词：先写借力，再写代价。"
        val text = "SCENE-ORIGINAL：借他下压的力"
        try {
            val (first, second, version) = runBlocking {
                store.update { it.copy(enableAutoTitle = false, enableSuggestion = false) }
                assertTrue(work.control(main, "stop-seed", WorkAction.STOP))
                val current = chat.getConversationFlow(id).value
                check(current.assistantId == owner)
                lateinit var task: WorkTask
                work.main(current, modelId) {
                    val run = checkNotNull(kotlinx.coroutines.currentCoroutineContext()[WorkRun])
                    task = run.task
                    check(work.ledger.checkpoint(task, "a".repeat(352)))
                    check(work.ledger.beginOperation(task, "step-0", "coordinate", "old-request"))
                    check(work.ledger.fail(task, "PROCESS_INTERRUPTED"))
                }
                val pending = work.ledger.enqueueStarted(WorkLedger.Spec(conversation, "unrelated", "main", "另一项"), "unrelated")!!
                repeat(2) { check(work.ledger.beginOperation(pending, "step-$it", "coordinate", "unknown-$it")) }
                check(work.ledger.checkpoint(pending, "b".repeat(6549)))
                check(work.ledger.fail(pending, "PROCESS_INTERRUPTED"))
                val result = work.ledger.save(conversation, "Reader", text)
                db.openHelper.writableDatabase.execSQL(
                    "UPDATE work_task SET parent_id=?,status='COMPLETED',result_id=? WHERE id=?",
                    arrayOf(task.id, result.id, worker.id),
                )
                Triple(work.ledger.get(task.id)!!, work.ledger.get(pending.id)!!, result)
            }
            val attempts = runBlocking { work.ledger.attempts(worker.id).size }
            mount { WorkRecoveryDialog(work) }
            click("work_open_${second.id}")
            node("work_review_submit")
            mount { WorkRecoveryDialog(work) }
            click("work_open_${first.id}")
            click("work_choose_result_${version.id}")
            waitFor("selected result") { node("work_review_submit").isEnabled }
            click("work_review_submit")
            runBlocking {
                withTimeout(45_000) {
                    chat.getConversationFlow(id).first { c -> c.currentMessages.lastOrNull()?.toText()?.contains(expected) == true }
                }
                assertEquals(WorkStatus.UNKNOWN, work.ledger.get(second.id)?.status)
                assertEquals(attempts, work.ledger.attempts(worker.id).size)
                assertEquals(1, chat.getConversationFlow(id).value.currentMessages.count { it.role == me.rerere.ai.core.MessageRole.USER })
            }
        } finally {
            runBlocking {
                store.update { it.copy(enableAutoTitle = original.enableAutoTitle, enableSuggestion = original.enableSuggestion) }
            }
        }
    }

    @Test fun mixedRecoveryRechecksTheRecipientAndOnlyResumesTheStillValidChoice() {
        val (changed, needsResult) = runBlocking {
            val spec = WorkLedger.Spec(conversation, main.anchor, "main", "Second request",
                backend = main.backend, contextKey = main.contextKey, payload = main.payload, label = main.label)
            val other = work.ledger.enqueueStarted(spec, "another")!!
            work.ledger.interrupt(other, "PROCESS_INTERRUPTED")
            val needs = work.ledger.enqueueStarted(spec.copy(id = Uuid.random().toString()), "unmatched")!!
            val result = work.ledger.save(conversation, "Reader", "Earlier list")
            val childId = Uuid.random().toString()
            db.workDao().insert(worker.copy(id = childId, operationKey = "saved-$childId", parentId = needs.id,
                controlParentId = needs.id, status = WorkStatus.COMPLETED, resultId = result.id))
            db.workDao().insert(WorkDelivery("old-result", childId, needs.id, WorkKind.RESULT,
                result.id, System.currentTimeMillis(), needs.goalRevision, true))
            work.ledger.interrupt(needs, "PROCESS_INTERRUPTED")
            val conflict = work.ledger.get(needs.id)!!
            assertTrue(work.recovery(conflict).requireVersion)
            assertFalse(work.recovery(conflict).canResume(conflict))
            assertFalse(work.control(conflict, "do-not-run", WorkAction.RESUME))
            work.ledger.get(other.id)!! to conflict
        }
        mount { WorkRecoveryDialog(work) }
        click("work_recover_${main.id}")
        click("work_recover_${changed.id}")
        waitFor("both initially selected") { node("work_recover_confirm").isEnabled }
        runBlocking {
            val original = JsonInstant.decodeFromString<WorkTarget>(changed.payload)
            db.workDao().update(changed.copy(payload = JsonInstant.encodeToString(original.copy(branch = "different"))))
            assertTrue(work.recovery(work.ledger.get(changed.id)!!).newTask)
            assertFalse(work.control(changed, "stale-resume", WorkAction.RESUME))
            val rows = work.webWorkSummaries(work.ledger.list(conversation)).associateBy { it.id }
            assertTrue(WorkAction.RESUME in rows.getValue(main.id).actions)
            assertTrue(WorkAction.RESUME in rows.getValue(worker.id).actions)
            assertFalse(WorkAction.RESUME in rows.getValue(changed.id).actions)
            assertFalse(WorkAction.RESUME in rows.getValue(needsResult.id).actions)
        }
        click("work_recover_confirm")
        waitForStatus(main, WorkStatus.SLEEPING)
        waitForStatus(worker, WorkStatus.PAUSED)
        waitForStatus(changed, WorkStatus.INTERRUPTED)
        waitForStatus(needsResult, WorkStatus.INTERRUPTED)
        click("work_open_${changed.id}")
        node("work_review_submit")
        assertEquals(1, runBlocking { work.ledger.attempts(changed.id).size })
    }

    @Test fun recoveryStartsUncheckedAndOnlyResumesTheSelectedDependencyWait() {
        mount { WorkRecoveryDialog(work) }
        assertFalse(node("work_recover_confirm").isEnabled)
        assertEquals(WorkStatus.INTERRUPTED, runBlocking { work.ledger.get(main.id)!!.status })
        click("work_recover_${main.id}")
        waitFor("enabled recovery button") { node("work_recover_confirm").isEnabled }
        click("work_recover_confirm")
        waitForStatus(main, WorkStatus.SLEEPING)
        assertEquals(WorkStatus.PAUSED, runBlocking { work.ledger.get(worker.id)!!.status })
        assertEquals(1, runBlocking { work.ledger.attempts(main.id).size })
    }

    @Test fun recoveryChoiceAndDeferralOnlyApplyToTheDisplayedRevision() {
        mount { WorkRecoveryDialog(work) }
        click("work_recover_${main.id}")
        waitFor("enabled recovery button") { node("work_recover_confirm").isEnabled }
        runBlocking { assertTrue(work.instruct(main, "changed", "note1")) }
        waitFor("changed revision clears consent") { !node("work_recover_confirm").isEnabled }
        click("work_recover_later")
        val current = runBlocking { work.ledger.get(main.id)!! }
        runBlocking { assertTrue(work.instruct(current, "second amendment", "note2")) }
        assertFalse(node("work_recover_confirm").isEnabled)
        assertEquals(WorkStatus.INTERRUPTED, runBlocking { work.ledger.get(main.id)!!.status })
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun aChangingWorkStripChangesOnlyTheVisibleListHeightAndKeepsItsReadingAnchor() {
        val visible = mutableStateOf(false)
        val viewport = java.util.concurrent.atomic.AtomicInteger()
        val top = java.util.concurrent.atomic.AtomicInteger()
        val rowHeight = java.util.concurrent.atomic.AtomicInteger()
        mount {
            val state = rememberLazyListState(initialFirstVisibleItemIndex = 3)
            LaunchedEffect(state) {
                snapshotFlow { state.layoutInfo.viewportSize.height to state.firstVisibleItemIndex }.collect { (height, index) ->
                    top.set(index)
                    viewport.set(height)
                }
            }
            Scaffold(
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                modifier = Modifier.fillMaxSize().semantics { testTagsAsResourceId = true },
                bottomBar = {
                    if (visible.value) Box(Modifier.onGloballyPositioned { rowHeight.set(it.size.height) }) {
                        WorkStrip(listOf(worker), conversation, null, {}, {}, {}, {})
                    }
                },
            ) { padding ->
                LazyColumn(
                    modifier = Modifier.fillMaxSize().chatViewport(padding),
                    state = state,
                ) {
                    items(100) { Box(Modifier.height(80.dp)) }
                }
            }
        }
        waitFor("initial viewport") { viewport.get() > 0 && top.get() == 3 }
        val original = viewport.get()
        scenario.onActivity { visible.value = true }
        waitFor("actual task strip height") { rowHeight.get() > 0 && viewport.get() < original }
        assertEquals(original, viewport.get() + rowHeight.get())
        assertEquals(3, top.get())
        scenario.onActivity { visible.value = false }
        waitFor("unoccupied layout") { viewport.get() == original }
        assertEquals(3, top.get())
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun releasingAfterTheDisplayedWorkerChangesCannotStopTheNewWorker() {
        val shown = mutableStateOf(worker)
        val stopped = java.util.concurrent.atomic.AtomicReference<String>()
        mount {
            Box(Modifier.semantics { testTagsAsResourceId = true }) {
                WorkStrip(listOf(shown.value), conversation, null, {}, { stopped.set(it.id) }, {}, {})
            }
        }
        val bounds = Rect()
        node("work_stop_${worker.id}").getBoundsInScreen(bounds)
        val down = SystemClock.uptimeMillis()
        fun touch(action: Int) {
            scenario.onActivity { activity ->
                val offset = IntArray(2)
                activity.window.decorView.getLocationOnScreen(offset)
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action,
                    bounds.exactCenterX() - offset[0], bounds.exactCenterY() - offset[1], 0)
                try {
                    activity.dispatchTouchEvent(event)
                } finally {
                    event.recycle()
                }
            }
        }
        touch(MotionEvent.ACTION_DOWN)
        try {
            scenario.onActivity { shown.value = worker.copy(id = "other") }
            node("work_stop_other")
            touch(MotionEvent.ACTION_UP)
        } finally {
            touch(MotionEvent.ACTION_CANCEL)
        }
        instrumentation.waitForIdleSync()
        assertEquals(null, stopped.get())
        click("work_stop_other")
        waitFor("explicit stop of the replacement") { stopped.get() == "other" }
    }

    @Test fun aDraftStaysWithTheOriginalQuestionWhenAnotherAnswerAndQuestionArrive() {
        val drafts = context.getSharedPreferences("work_replies", android.content.Context.MODE_PRIVATE)
        val key = "$conversation/${worker.id}"
        suspend fun question(id: String) {
            val version = work.ledger.save(conversation, "Reader", "Question $id")
            val current = work.ledger.get(worker.id)!!
            db.workDao().insert(WorkDelivery(
                id, current.id, main.id, WorkKind.QUESTION, version.id, System.currentTimeMillis(),
                current.goalRevision, true, stage = WorkStage.PROCESSED,
            ))
            db.workDao().update(current.copy(questionId = id, revision = current.revision + 1))
        }
        fun show() = mount {
            WorkPanel(work, conversation, global = false, onInspect = null, initialTask = worker, onDismiss = {})
        }
        try {
            runBlocking { question("one") }
            show()
            renderedWindow("work_question") { "Question one" in it }
            val input = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "Answer one")
            }
            assertTrue(node("work_note").performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, input))
            waitFor("persisted original question") { drafts.getString("$key/question", null) == "one" }
            runBlocking {
                val current = work.ledger.get(worker.id)!!
                assertTrue(work.instruct(current, "Answered elsewhere", "other-client", "one"))
                question("two")
            }
            show()
            renderedWindow("work_question") { "Question one" in it }
            val preserved = renderedWindow("work_note") { "Answer one" in it }
            assertFalse(preserved.any { context.getString(R.string.work_review_missing) in it })
            assertFalse(preserved.any { context.getString(R.string.work_review_recipient) in it })
            assertEquals("one", drafts.getString("$key/question", null))
            assertEquals("two", runBlocking { work.ledger.get(worker.id)?.questionId })
            assertEquals(1, runBlocking { work.ledger.deliveries(worker.id).count { it.kind == WorkKind.REPLY } })
        } finally {
            val edit = drafts.edit()
            drafts.all.keys.filter { it == key || it.startsWith("$key/") }.forEach { edit.remove(it) }
            edit.apply()
        }
    }

    @Test fun materialSheetSendsOnlyReadableFilesAndRetainsTheRejectedItem() = runBlocking {
        val koin = GlobalContext.get()
        val files = koin.get<FilesManager>()
        val chat = koin.get<ChatService>()
        val engine = koin.get<CompanionEngine>()
        val store = koin.get<SettingsStore>()
        val before = store.settingsSnapshot()
        val repo = koin.get<ConversationRepository>()
        val manager = koin.get<ProviderManager>()
        val original = manager.getProvider("openai")
        val id = Uuid.random()
        val model = Model(modelId = "offline-material", abilities = listOf(ModelAbility.TOOL))
        val provider = ProviderSetting.OpenAI(name = "Offline material", apiKey = "fixture",
            baseUrl = "https://offline.invalid/v1", useResponseApi = false, models = listOf(model))
        val actor = Assistant(name = "Material test", chatModelId = model.id,
            collaboration = CollaborationConfig(mode = CollaborationMode.TRINE, stewardModelId = model.id.toString(),
                autoFollow = false, enabledSpecialistIds = emptySet(), allowRedispatch = false, companionSubagents = false))
        val requests = java.util.concurrent.ConcurrentLinkedQueue<String>()
        val fake = OkHttpClient.Builder().addInterceptor { chain ->
            val body = Buffer()
            checkNotNull(chain.request().body).writeTo(body)
            requests.add(body.readUtf8())
            val reply = """data: {"choices":[{"index":0,"delta":{"role":"assistant","content":"Received two files"},"finish_reason":"stop"}]}""" +
                "\n\ndata: [DONE]\n\n"
            Response.Builder().request(chain.request()).code(200).protocol(Protocol.HTTP_1_1).message("OK")
                .header("Content-Type", "text/event-stream").body(reply.toResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        val sources = listOf("first.log", "empty.txt", "last.txt").map { files.uploadDir().apply { mkdirs() }.resolve("$id-$it") }
        val draft = CompanionMaterialDraft(scope)
        chat.addConversationReference(id)
        withTestCleanup(
            { chat.stopGeneration(id) },
            { repo.getConversationById(id, seedBaseline = false)?.let { repo.deleteConversation(it) } },
            { chat.removeConversationReference(id) },
            { manager.registerProvider("openai", original) },
            { store.update { state -> state.copy(
                providers = state.providers.filterNot { it.id == provider.id }, chatModelId = before.chatModelId,
                assistants = state.assistants.filterNot { it.id == actor.id }, assistantId = before.assistantId,
                enableAutoTitle = before.enableAutoTitle, enableSuggestion = before.enableSuggestion,
            ) } },
            { sources.forEach { it.delete() } },
        ) {
            manager.registerProvider("openai", OpenAIProvider(fake))
            store.update { state -> state.copy(
                providers = state.providers + provider, chatModelId = model.id, assistants = state.assistants + actor,
                assistantId = actor.id, enableAutoTitle = false, enableSuggestion = false,
            ) }
            withTimeout(10_000) { store.settingsFlow.first { it.assistantId == actor.id } }
            val source = Conversation(id = id, title = "Mixed material", assistantId = actor.id, messageNodes = emptyList())
            repo.insertConversation(source)
            chat.initializeConversation(id)
            val route = checkNotNull(engine.route(chat.getConversationFlow(id).value))
            val recipient = MaterialRecipient(route.identity, route.key, "Steward", acceptsImages = false,
                branch = route.encodeDestination())
            sources[0].writeText("[ERROR, literal]保留原文�")
            sources[1].writeText("")
            sources[2].writeText("END-MATERIAL-🌙")
            val parts = sources.map { UIMessagePart.Document(it.toUri().toString(), it.name, "application/octet-stream") }
            draft.input.messageContent = parts
            draft.destination = recipient
            draft.instructions = "Use the readable originals"
            draft.visible = true
            mount {
                MaterialSheet(route, recipient, draft, saveDraft = {}, onDismiss = {}, onSent = {})
            }
            waitFor("enabled partial delivery button") { node("material_send_valid").isEnabled }
            click("material_send_valid")
            waitFor("only the unreadable source remains in the sheet") {
                !draft.busy && draft.input.messageContent == listOf(parts[1])
            }
            val ledger = checkNotNull(chat.work).ledger
            val accepted = withTimeout(30_000) {
                ledger.observe(id.toString()).first { list -> list.any { it.status.terminal } }.single()
            }
            assertEquals(WorkStatus.COMPLETED, accepted.status)
            assertEquals("companion", accepted.role)
            val sent = requests.single()
            assertTrue("[ERROR, literal]保留原文�" in sent)
            assertTrue("END-MATERIAL-🌙" in sent)
            assertFalse(sources[1].name in sent)
            assertTrue(sources[1].exists())
            assertTrue(repo.getConversationById(id)!!.currentMessages.none { "END-MATERIAL" in it.toText() })
        }
    }

    @Test fun tappingTheSecondRepeatedToolIdApprovesOnlyItsOriginalPosition() =
        decideSecondCard("same", question = false)

    @Test fun answeringTheSecondEmptyToolIdLeavesTheFirstQuestionOpen() =
        decideSecondCard("", question = true)

    @Test fun floatingApprovalKeepsTheSecondEmptyIdSeparateFromTheFirst() =
        decideSecondCard("", question = false, floating = true)

    @OptIn(ExperimentalComposeUiApi::class)
    private fun decideSecondCard(callId: String, question: Boolean, floating: Boolean = false) {
        val koin = GlobalContext.get()
        val service = koin.get<ChatService>()
        val repository = koin.get<ConversationRepository>()
        val id = Uuid.random()
        val owner = runBlocking { koin.get<SettingsStore>().settingsSnapshot().assistantId }
        val name = if (question) BuiltinToolIds.ASK_USER else "offline_action"
        fun request(value: String) = UIMessagePart.Tool(
            callId, name, if (question) """{"questions":[{"id":"item","question":"$value"}]}""" else """{"item":"$value"}""",
            approvalState = ToolApprovalState.Pending,
        )
        // Keep a third pending card throughout. No approval can launch a model request in this test.
        val message = UIMessage.assistant("").copy(parts = listOf(
            UIMessagePart.Text("First and second actions"), request("First"), request("Second"),
            UIMessagePart.Tool("other", "offline_wait", "{}", approvalState = ToolApprovalState.Pending),
        ))
        val chat = Conversation(id = id, title = "Pending cards", assistantId = owner,
            messageNodes = listOf(UIMessage.user("Keep both").toMessageNode(), message.toMessageNode()))
        service.addConversationReference(id)
        try {
            runBlocking {
                repository.insertConversation(chat)
                service.initializeConversation(id)
                assertEquals(ChatService.ToolApprovalSubmitStatus.STALE_OR_NOT_FOUND,
                    service.submitToolApproval(id, callId, true))
                assertEquals(ChatService.ToolApprovalSubmitStatus.STALE_OR_NOT_FOUND,
                    service.submitToolApproval(id, callId, true, messageId = message.id, partIndex = 0))
            }
            mount {
                Column(Modifier.fillMaxSize().semantics { testTagsAsResourceId = true }) {
                    if (floating) {
                        val state = buildFloatingChatUiState(chat, message.id, false, false, null,
                            MessageQueueState(), null, includeMessages = false)
                        ChatFloatingPanel(
                            state = state, panelHeight = 500.dp, opacity = 1f,
                            onDismiss = {}, onNewChat = {}, onOpenConversation = {}, onOpenContext = {}, onOpenFullText = {},
                            onStop = {}, onSend = { false }, onResumeQueue = {},
                            pickers = FloatingPanelPickers(false, {}, "Offline", {}, "Test", null),
                            onToolApproval = { tool, approve, messageId, partIndex ->
                                service.handleToolApproval(id, tool, approve, messageId = messageId, partIndex = partIndex)
                            },
                        )
                    } else {
                        MessagePartsBlock(
                            assistant = null, role = message.role, model = null, parts = message.parts,
                            annotations = emptyList(), loading = false, conversationId = id, messageId = message.id,
                            onToolApproval = { ref, approve, reason ->
                                service.handleToolApproval(id, ref.tool.toolCallId, approve, reason,
                                    messageId = ref.messageId, partIndex = ref.partIndex)
                            },
                            onToolAnswer = { ref, answer ->
                                service.handleToolApproval(id, ref.tool.toolCallId, true, answer = answer,
                                    messageId = ref.messageId, partIndex = ref.partIndex)
                            },
                        )
                    }
                }
            }
            if (question) {
                val input = Bundle().apply {
                    putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "Second only")
                }
                assertTrue(node("pending_tool_answer", 1).performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, input))
            }
            if (floating) node("floating_pending_tools").performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            val button = when {
                floating -> "floating_pending_tool_approve_2"
                question -> "pending_tool_submit"
                else -> "pending_tool_approve"
            }
            val occurrence = if (floating) 0 else 1
            waitFor("second action available") { node(button, occurrence).isEnabled }
            assertTrue(node(button, occurrence).performAction(AccessibilityNodeInfo.ACTION_CLICK))
            val updated = runBlocking {
                withTimeout(10_000) { service.getConversationFlow(id).first { chat ->
                    chat.currentMessages.lastOrNull()?.getTools()?.getOrNull(1)?.isPending == false
                } }
            }
            val calls = updated.currentMessages.last().getTools()
            assertTrue(calls.first().isPending)
            assertTrue(calls.last().isPending)
            if (question) {
                val answer = calls[1].approvalState as ToolApprovalState.Answered
                assertEquals("""{"answers":{"item":"Second only"}}""", answer.answer)
            } else {
                assertEquals(ToolApprovalState.Approved, calls[1].approvalState)
            }
            runBlocking {
                assertEquals(ChatService.ToolApprovalSubmitStatus.STALE_OR_NOT_FOUND,
                    service.submitToolApproval(id, callId, false, messageId = message.id, partIndex = 2))
                val acceptedAnswer = if (question) {
                    val attempts = listOf(true, false).map { approve ->
                        async(Dispatchers.Default) {
                            approve to service.submitToolApproval(id, callId, approve, messageId = message.id, partIndex = 1,
                                answer = """{"answers":{"item":"other"}}""".takeIf { approve })
                        }
                    }.awaitAll()
                    assertEquals(1, attempts.count { it.second == ChatService.ToolApprovalSubmitStatus.STALE_OR_NOT_FOUND })
                    attempts.single { it.second == ChatService.ToolApprovalSubmitStatus.ACCEPTED }.first
                } else {
                    // A legacy request is now unambiguous and may only affect the first card.
                    assertEquals(ChatService.ToolApprovalSubmitStatus.ACCEPTED, service.submitToolApproval(id, callId, false))
                    false
                }
                val persisted = repository.getConversationById(id)!!.currentMessages.last().getTools()
                if (acceptedAnswer) assertTrue(persisted.first().approvalState is ToolApprovalState.Answered)
                else assertTrue(persisted.first().approvalState is ToolApprovalState.Denied)
                assertEquals(calls[1].approvalState, persisted[1].approvalState)
                assertTrue(persisted.last().isPending)
            }
        } finally {
            runBlocking {
                service.stopGeneration(id)
                repository.getConversationById(id, seedBaseline = false)?.let { repository.deleteConversation(it) }
                service.removeConversationReference(id)
            }
        }
    }

    @Test fun longStopCanBeDismissedAndSingleStopPreservesTheChild() {
        openPanel()
        longStop()
        click("work_tree_cancel")
        assertEquals(WorkStatus.SLEEPING, runBlocking { work.ledger.get(main.id)!!.status })
        click("work_stop_${main.id}")
        waitForStatus(main, WorkStatus.STOPPED)
        assertEquals(WorkStatus.PAUSED, runBlocking { work.ledger.get(worker.id)!!.status })
    }

    @Test fun confirmedTreeStopsAllAndOnlySelectedWork() {
        openPanel()
        longStop()
        assertEquals(WorkStatus.PAUSED, runBlocking { work.ledger.get(worker.id)!!.status })
        click("work_tree_confirm")
        waitForStatus(main, WorkStatus.STOPPED)
        waitForStatus(worker, WorkStatus.STOPPED)
    }

    @Test fun recoveryHistoryShowsPublicMessagesAndToolNamesWithoutProtocolOrGrantData() {
        val secret = "fixture-not-for-display"
        val messages = listOf(
            UIMessage.system(secret),
            UIMessage.user(secret).copy(isSynthetic = true),
            UIMessage.user("Public question"),
            UIMessage.assistant("answer").copy(parts = listOf(
                UIMessagePart.Text("Public response", metadata = buildJsonObject { put("signature", secret) }),
                UIMessagePart.Tool("id", "read_report", secret, output = listOf(UIMessagePart.Text(secret)),
                    metadata = buildJsonObject { put("rk_collaboration_grant", secret) }),
            )),
        )
        val history = JsonInstant.encodeToString(messages)
        val anchor = messages[2].id.toString()
        val shown = readableWorkHistory(history, anchor, "User", "Assistant", "Tool")
        assertTrue("Public question" in shown && "Public response" in shown && "read_report" in shown)
        assertFalse(secret in shown)
        assertFalse("rk_collaboration_grant" in shown)
        val versionId = runBlocking {
            val task = work.ledger.enqueueStarted(WorkLedger.Spec(conversation, anchor, "main", "Public question"), "other")!!
            work.ledger.storeHistory(task, history)
            work.ledger.attempts(task.id).single().historyId!!
        }
        mount { WorkDocument(work, versionId, conversation, onDismiss = {}) }
        val visible = renderedWindow("work_history_text") { "Public response" in it && "read_report" in it }
        assertFalse(visible.any { secret in it || "rk_collaboration_grant" in it })
        assertFalse(context.getString(me.rerere.rikkihub.R.string.common_export) in visible)
        assertFalse(context.getString(me.rerere.rikkihub.R.string.work_save) in visible)
    }

    @Test fun inspectingAndCancellingRetryDoesNotStartAnotherAttemptOrExposeRawProviderErrors() {
        val failed = runBlocking {
            val task = work.ledger.enqueueStarted(
                WorkLedger.Spec(conversation, "failed", "main", "text", label = "Writer"), "fail",
            )!!
            work.ledger.fail(task, "HTTP 403 https://example.invalid?key=fixture-only-secret")
            work.ledger.get(task.id)!!
        }
        mount { WorkPanel(work, conversation, global = false, onInspect = null, onDismiss = {}) }
        click("work_item_${failed.id}")
        click("work_diagnosis")
        val visible = renderedWindow("work_diagnosis_next") { it.isNotBlank() }
        assertFalse(visible.any { "fixture-only-secret" in it || "example.invalid" in it })
        click("work_retry")
        click("work_retry_cancel")
        assertEquals(failed, runBlocking { work.ledger.get(failed.id) })
        assertEquals(1, runBlocking { work.ledger.attempts(failed.id).size })
    }

    @Test fun attemptLinksOnlyRevealVerifiedRecordsForThatExecution() {
        val external = Uuid.random().toString()
        val expected = Uuid.random().toString()
        val file = java.io.File(java.io.File(context.filesDir, FileFolders.SUBAGENT_RUNS), "$expected.json")
        file.parentFile!!.mkdirs()
        val task = runBlocking {
            val active = work.ledger.enqueueStarted(WorkLedger.Spec(conversation, "same", "main", "prompt"), "segment")!!
            work.ledger.linkRecord(active, "SUBAGENT_LOG", expected)
            work.ledger.linkRecord(active, "SUBAGENT_LOG", expected)
            assertTrue(work.ledger.finish(active, "done"))
            work.ledger.get(active.id)!!
        }
        val attempt = runBlocking { work.ledger.attempts(task.id).single() }
        val linked = runBlocking { work.ledger.operations(task.id).single() }
        val links = attempt.linkedRecords(listOf(
            linked, linked, linked.copy(scope = external, attempt = attempt.attempt + 1),
            linked.copy(scope = external, taskId = "another"), linked.copy(stage = WorkStage.UNKNOWN),
            linked.copy(scope = "../not-a-log"), linked.copy(name = "WAIT"),
        ))
        assertEquals(listOf(linked), links)
        val response = UIMessage.assistant("public").copy(parts = listOf(
            UIMessagePart.Text("public answer"),
            UIMessagePart.Tool("call", "read_chapter", """{"chapter":3}""",
                output = listOf(UIMessagePart.Text("chapter text"))),
            UIMessagePart.Tool("private", "hidden", """{"authorization":"not-for-display"}"""),
        ))
        try {
            val payload = buildJsonObject {
                put("run_id", expected)
                put("messages", JsonInstant.parseToJsonElement(JsonInstant.encodeToString(listOf(response))))
            }
            file.writeText(payload.toString())
            mount { WorkAttemptSheet(work, task, attempt.attempt) {} }
            val list = renderedWindow("work_attempt_entries") { "chapter text" in it }
            assertTrue(list.any { "read_chapter" in it })
            assertFalse(list.any { "not-for-display" in it || "authorization" in it })
            click("work_attempt_item_1")
            val detail = renderedWindow("work_attempt_body_text") { it == """{"chapter":3}""" }
            assertFalse(detail.any { "not-for-display" in it || "authorization" in it })
            assertEquals(1, runBlocking { work.ledger.attempts(task.id).size })
        } finally {
            file.delete()
        }
    }

    @Test fun switchingViewsAndOpeningALongVersionDoNotMutateTasks() {
        val text = "First🌙\n" + "old line\n".repeat(30000) + "End🔔"
        val saved = runBlocking { work.ledger.save(conversation, "Manuscript", text) }
        val before = runBlocking { work.ledger.list(conversation) }
        mount { WorkPanel(work, conversation, global = false, onInspect = null, onDismiss = {}) }
        click("work_tab_1")
        node("work_item_${worker.id}")
        click("work_tab_0")
        node("work_item_${main.id}")
        click("work_tab_2")
        click("work_doc_${saved.id}")
        node("work_document_text")
        assertEquals(before, runBlocking { work.ledger.list(conversation) })
        assertEquals(text, runBlocking { work.ledger.text(saved.id) })
        assertEquals(1, runBlocking { work.ledger.attempts(main.id).size })
        assertTrue(runBlocking { work.ledger.attempts(worker.id).isEmpty() })
    }

    private fun longStop() {
        val stop = node("work_stop_${main.id}")
        assertTrue(stop.performAction(AccessibilityNodeInfo.ACTION_LONG_CLICK))
        node("work_tree_confirm")
    }

    private fun click(tag: String) {
        val target = node(tag)
        assertTrue("Could not click $tag", target.performAction(AccessibilityNodeInfo.ACTION_CLICK))
    }

    // Compose exposes virtual children. Wait for the expected text under the tagged container,
    // then check the entire window from that same traversal for unintended disclosures.
    private fun renderedWindow(tag: String, expected: (String) -> Boolean): List<String> {
        val text = mutableListOf<String>()
        waitFor("rendered content under $tag") {
            text.clear()
            var found = false
            fun visit(node: AccessibilityNodeInfo, inside: Boolean) {
                if (!node.refresh()) return
                val target = inside || node.viewIdResourceName == tag
                node.text?.toString()?.let {
                    text += it
                    if (target && node.isVisibleToUser && expected(it)) found = true
                }
                node.contentDescription?.toString()?.let { text += it }
                for (index in 0 until node.childCount) node.getChild(index)?.let { visit(it, target) }
            }
            instrumentation.uiAutomation.rootInActiveWindow?.let { visit(it, false) }
            found
        }
        return text
    }

    private fun node(tag: String, occurrence: Int = 0): AccessibilityNodeInfo {
        var seen = 0
        fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null || !node.refresh()) return null
            if (node.viewIdResourceName == tag && seen++ == occurrence) return node
            for (index in 0 until node.childCount) find(node.getChild(index))?.let { return it }
            return null
        }
        var match: AccessibilityNodeInfo? = null
        waitFor("$tag [$occurrence]") {
            seen = 0
            match = find(instrumentation.uiAutomation.rootInActiveWindow)
            match != null
        }
        return checkNotNull(match)
    }

    private fun waitForStatus(task: WorkTask, status: WorkStatus) {
        waitFor("task ${task.id} to become $status") { runBlocking { work.ledger.get(task.id)!!.status == status } }
    }

    private fun waitFor(label: String, ready: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (SystemClock.uptimeMillis() < deadline) {
            if (ready()) return
            SystemClock.sleep(80)
        }
        error("Timed out waiting for $label")
    }
}
