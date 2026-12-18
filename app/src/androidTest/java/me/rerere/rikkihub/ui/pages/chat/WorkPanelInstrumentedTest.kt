package me.rerere.rikkihub.ui.pages.chat

import android.app.Application
import android.content.Intent
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.data.board.WorkAction
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.board.WorkStage
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.WorkCoordinator
import me.rerere.rikkihub.ui.components.ui.toast.rememberToasterState
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import me.rerere.rikkihub.utils.JsonInstant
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
        val spec = WorkLedger.Spec(conversation, "goal", "main", "Draft", autoWake = false, label = "Writer")
        main = ledger.enqueueStarted(spec, "user")!!
        worker = ledger.enqueue(spec.copy(id = Uuid.random().toString(), role = "expert:a", label = "Reader"), "delegate", main, wait = true)
        ledger.control(worker.id, worker.attempt, worker.revision, "pause", WorkAction.PAUSE)
        ledger.park(main)
        val koin = GlobalContext.get()
        work = WorkCoordinator(ledger, context.applicationContext as Application, scope, koin.get<SettingsStore>(), koin.get<ChatService>())
        main = withTimeout(10_000) { ledger.observeRecovery().first { it.isNotEmpty() }.single() }
        scenario = ActivityScenario.launch(Intent(context, RouteActivity::class.java))
    }

    @After fun cleanUp() {
        if (::scenario.isInitialized) scenario.close()
        scope.cancel()
        if (::db.isInitialized) db.close()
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

    private fun node(tag: String): AccessibilityNodeInfo {
        fun find(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
            if (node == null || !node.refresh()) return null
            if (node.viewIdResourceName == tag) return node
            for (index in 0 until node.childCount) find(node.getChild(index))?.let { return it }
            return null
        }
        var match: AccessibilityNodeInfo? = null
        waitFor(tag) {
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
