package me.rerere.rikkihub.ui.pages

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inspector.WindowInspector
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import androidx.navigation3.runtime.NavKey
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.ktor.client.HttpClient
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.WebDavConfig
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.sync.S3Sync
import me.rerere.rikkihub.data.sync.s3.S3Config
import me.rerere.rikkihub.data.sync.webdav.WebDavClient
import me.rerere.rikkihub.data.sync.webdav.WebDavSync
import me.rerere.rikkihub.data.vault.WorkVault
import me.rerere.rikkihub.ui.components.ui.toast.Toaster
import me.rerere.rikkihub.ui.components.ui.toast.ToasterState
import me.rerere.rikkihub.ui.components.ui.toast.rememberToasterState
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.context.Navigator
import me.rerere.rikkihub.ui.pages.backup.BackupPage
import me.rerere.rikkihub.ui.pages.backup.BackupVM
import me.rerere.rikkihub.ui.pages.backup.RestoreFlowState
import me.rerere.rikkihub.ui.pages.vault.BackupDialog
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

/** 远端备份的列表、删除和恢复。远端是进程内的假服务，设置存在临时文件里，不碰本机真实配置。 */
@RunWith(AndroidJUnit4::class)
class RemoteBackupInstrumentedTest {
    private enum class Kind(val tab: String, val title: Int, val sheet: Int) {
        WEBDAV("WebDAV", R.string.backup_page_webdav_backup, R.string.backup_page_webdav_backup_files),
        S3("S3", R.string.backup_page_s3_backup, R.string.backup_page_s3_backup_files),
    }

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val koin = GlobalContext.get()
    private val ui get() = instrumentation.uiAutomation

    private val server = FakeRemoteBackupServer()
    private val placeA = server.place("aaa")
    private val placeB = server.place("bbb")

    private lateinit var tempDir: File
    private lateinit var appScope: AppScope
    private lateinit var store: SettingsStore
    private var vm: BackupVM? = null
    private var activity: RouteActivity? = null
    private lateinit var toaster: ToasterState
    private val gates = mutableListOf<CountDownLatch>()

    @Before
    fun setUp() {
        ui.executeShellCommand("cmd statusbar collapse").close()
        ui.serviceInfo = ui.serviceInfo?.apply {
            flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
        }
        tempDir = File(context.cacheDir, "remote-backup-test-${Uuid.random()}").apply { mkdirs() }
        appScope = AppScope()
        store = SettingsStore.forTesting(
            dataStore = PreferenceDataStoreFactory.create(scope = appScope) { File(tempDir, "settings.preferences_pb") },
            runtime = MutationRuntime(File(tempDir, "runtime"), File(tempDir, "restore.marker")),
            scope = appScope,
        )
        runBlocking {
            withTimeout(10_000L) {
                store.settingsFlow.first { !it.init }
                koin.get<SettingsStore>().settingsFlow.first { !it.init }
            }
        }
    }

    @After
    fun tearDown() {
        gates.forEach { it.countDown() }
        instrumentation.runOnMainSync {
            vm?.cancelRestoreFlow()
            activity?.finish()
            vm?.viewModelScope?.cancel()
        }
        waitFor("activity to close") { activity?.isDestroyed != false }
        server.close()
        appScope.cancel()
        tempDir.deleteRecursively()
    }

    // ---------- 旧列表晚到 ----------

    @Test fun webDavLateListNeverRedirectsADelete() = lateListNeverRedirectsADelete(Kind.WEBDAV)
    @Test fun s3LateListNeverRedirectsADelete() = lateListNeverRedirectsADelete(Kind.S3)

    private fun lateListNeverRedirectsADelete(kind: Kind) {
        val shown = switchPlaceWhileTheOldListIsLate(kind)
        val other = if (shown === placeA) placeB else placeA
        click(R.string.backup_page_delete)
        confirmIfAsked()
        waitFor("a DELETE") { placeA.requests("DELETE").isNotEmpty() || placeB.requests("DELETE").isNotEmpty() }
        SystemClock.sleep(500)
        assertEquals("DELETE sent to a place that is not on screen", 0, other.requests("DELETE").size)
        assertEquals(1, shown.requests("DELETE").size)
    }

    @Test fun webDavLateListNeverRedirectsARestore() = lateListNeverRedirectsARestore(Kind.WEBDAV)
    @Test fun s3LateListNeverRedirectsARestore() = lateListNeverRedirectsARestore(Kind.S3)

    private fun lateListNeverRedirectsARestore(kind: Kind) {
        val shown = switchPlaceWhileTheOldListIsLate(kind)
        val other = if (shown === placeA) placeB else placeA
        click(R.string.backup_page_restore_now)
        waitFor("a download") { placeA.downloads().isNotEmpty() || placeB.downloads().isNotEmpty() }
        SystemClock.sleep(500)
        assertEquals("downloaded from a place that is not on screen", 0, other.downloads().size)
        assertEquals(1, shown.downloads().size)
    }

    /** 甲的列表卡住时改到乙并读出乙，再放行甲。返回屏幕上显示的是谁。 */
    private fun switchPlaceWhileTheOldListIsLate(kind: Kind): FakeRemoteBackupServer.Place {
        placeA.files += backup(kind, "backup_same.zip", MB)
        placeB.files += backup(kind, "backup_same.zip", 2 * MB)
        val entered = CountDownLatch(1)
        val gate = gate()
        placeA.on = {
            if (it.isList) {
                entered.countDown()
                gate.await(30, TimeUnit.SECONDS)
            }
            null
        }
        point(kind, placeA)
        mount(kind)
        assertTrue("the first place was never held at the gate", entered.await(10, TimeUnit.SECONDS))
        point(kind, placeB)
        openList(kind)
        waitFor("the second place on screen") { node("2.00 MB") != null }
        assertEquals("the old read must still be in flight after the new list arrived", 0, placeA.completedLists().size)
        gate.countDown()
        waitFor("the late read to finish on the server") { placeA.completedLists().isNotEmpty() }
        SystemClock.sleep(1_500)
        return if (node("1.00 MB") != null) placeA else placeB.also { checkNotNull(node("2.00 MB")) }
    }

    @Test fun webDavBrokenOldReadLeavesTheNewListAlone() = brokenOldReadLeavesTheNewListAlone(Kind.WEBDAV)
    @Test fun s3BrokenOldReadLeavesTheNewListAlone() = brokenOldReadLeavesTheNewListAlone(Kind.S3)

    private fun brokenOldReadLeavesTheNewListAlone(kind: Kind) {
        placeB.files += backup(kind, "backup_new.zip")
        val entered = CountDownLatch(1)
        val gate = gate()
        placeA.on = {
            if (it.isList) {
                entered.countDown()
                gate.await(30, TimeUnit.SECONDS)
                FakeRemoteBackupServer.DROP
            } else null
        }
        point(kind, placeA)
        mount(kind)
        assertTrue("the first place was never held at the gate", entered.await(10, TimeUnit.SECONDS))
        point(kind, placeB)
        openList(kind)
        waitFor("the second place on screen") { node("backup_new.zip") != null }
        assertEquals("the old read must still be in flight after the new list arrived", 0, placeA.completedLists().size)
        gate.countDown()
        waitFor("the dropped read to close on the server") { placeA.completedLists().isNotEmpty() }
        SystemClock.sleep(1_500)
        assertTrue("the old failure replaced the new list", node("backup_new.zip") != null)
    }

    // ---------- 位置变化 ----------

    @Test fun webDavMovingAwayDropsTheOldList() = movingAwayDropsTheOldList(Kind.WEBDAV)
    @Test fun s3MovingAwayDropsTheOldList() = movingAwayDropsTheOldList(Kind.S3)

    private fun movingAwayDropsTheOldList(kind: Kind) {
        placeA.files += backup(kind, "backup_a.zip")
        placeB.files += backup(kind, "backup_b.zip")
        point(kind, placeA)
        mount(kind)
        waitFor("one file in the summary") { summary("1") }

        val reads = placeA.lists().size
        point(kind, placeA, database = true, files = false)
        SystemClock.sleep(500)
        assertTrue("choosing what to back up must keep the list", summary("1"))
        assertEquals(reads, placeA.lists().size)

        point(kind, placeB)
        waitFor("an unread summary") { summary(text(R.string.backup_page_files_unread)) }
        SystemClock.sleep(500)
        assertTrue("typing must not contact the new place", server.requests.none { it.path.startsWith("/bbb") })

        openList(kind)
        waitFor("the second place on screen") { node("backup_b.zip") != null }
        click(R.string.backup_page_delete)
        waitFor("the confirmation") { node(R.string.backup_page_remote_delete_title) != null }
        point(kind, placeA)
        waitFor("the first place read again without its confirmation") {
            node(R.string.backup_page_remote_delete_title) == null && node("backup_a.zip") != null
        }
        assertTrue(server.requests.none { it.method == "DELETE" })
    }

    @Test fun webDavFinishedDeleteNeverReadsAnotherPlace() = finishedDeleteNeverReadsAnotherPlace(Kind.WEBDAV)
    @Test fun s3FinishedDeleteNeverReadsAnotherPlace() = finishedDeleteNeverReadsAnotherPlace(Kind.S3)

    private fun finishedDeleteNeverReadsAnotherPlace(kind: Kind) {
        placeA.files += backup(kind, "backup_a.zip")
        val gate = gate()
        placeA.on = { if (it.method == "DELETE") gate.await(30, TimeUnit.SECONDS); null }
        point(kind, placeA)
        mount(kind)
        openList(kind)
        waitFor("the list") { node("backup_a.zip") != null }
        click(R.string.backup_page_delete)
        confirmIfAsked()
        waitFor("a DELETE") { placeA.requests("DELETE").isNotEmpty() }
        closeSheet(kind)
        point(kind, placeB)
        gate.countDown()
        waitForToast(text(R.string.backup_page_delete_success))
        SystemClock.sleep(1_000)
        assertTrue("half-typed place was contacted", server.requests.none { it.path.startsWith("/bbb") })
    }

    @Test fun webDavFinishedBackupNeverReadsAnotherPlace() = finishedBackupNeverReadsAnotherPlace(Kind.WEBDAV)
    @Test fun s3FinishedBackupNeverReadsAnotherPlace() = finishedBackupNeverReadsAnotherPlace(Kind.S3)

    private fun finishedBackupNeverReadsAnotherPlace(kind: Kind) {
        val gate = gate()
        placeA.on = { if (it.method == "PUT") gate.await(30, TimeUnit.SECONDS); null }
        point(kind, placeA, files = false)
        mount(kind)
        click(R.string.backup_page_backup_now)
        waitFor("an upload", 60_000L) { placeA.requests("PUT").isNotEmpty() }
        point(kind, placeB, files = false)
        gate.countDown()
        waitForToast(text(R.string.backup_page_backup_success))
        SystemClock.sleep(1_000)
        assertTrue("half-typed place was contacted", server.requests.none { it.path.startsWith("/bbb") })
    }

    // ---------- 删除 ----------

    @Test fun webDavDeleteAsksFirstAndRunsOnce() = deleteAsksFirstAndRunsOnce(Kind.WEBDAV)
    @Test fun s3DeleteAsksFirstAndRunsOnce() = deleteAsksFirstAndRunsOnce(Kind.S3)

    private fun deleteAsksFirstAndRunsOnce(kind: Kind) {
        placeA.files += backup(kind, "backup_first.zip", modified = Instant.parse("2026-12-24T12:30:00Z"))
        placeA.files += backup(kind, "backup_second.zip", modified = Instant.parse("2026-12-23T12:30:00Z"))
        val gate = gate()
        placeA.on = { if (it.method == "DELETE") gate.await(30, TimeUnit.SECONDS); null }
        point(kind, placeA)
        mount(kind)
        openList(kind)
        waitFor("both files") { nodes(text(R.string.backup_page_delete)).size == 2 }

        click(R.string.backup_page_delete)
        SystemClock.sleep(700)
        assertEquals("deleted before anyone confirmed", 0, placeA.requests("DELETE").size)
        waitFor("the confirmation") { node(R.string.backup_page_remote_delete_title) != null }
        val dialog = allTexts()
        assertTrue(dialog.toString(), dialog.any { it == "backup_first.zip" })
        assertTrue(dialog.toString(), dialog.any { it == text(R.string.backup_page_remote_location, "127.0.0.1:${server.port}/aaa") })
        assertTrue(dialog.toString(), dialog.none { "tester" in it || "synthetic" in it || "http" in it })
        click(R.string.cancel)
        waitFor("the list again") { node(R.string.backup_page_remote_delete_title) == null && node("backup_first.zip") != null }
        click(R.string.backup_page_delete)
        waitFor("the confirmation") { node(R.string.backup_page_remote_delete_title) != null }
        pressBack()
        waitFor("the list again") { node(R.string.backup_page_remote_delete_title) == null && node("backup_first.zip") != null }
        assertEquals("cancelling must not delete", 0, placeA.requests("DELETE").size)

        click(R.string.backup_page_delete)
        waitFor("the confirmation") { node(R.string.backup_page_remote_delete_title) != null }
        val confirm = clickable(checkNotNull(node(R.string.delete)))
        confirm.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        confirm.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        waitFor("only the other row can be deleted") {
            node(R.string.backup_page_remote_delete_title) == null &&
                nodes(text(R.string.backup_page_delete)).size == 1 &&
                nodes(text(R.string.backup_page_restore_now)).size == 2 &&
                node("backup_first.zip") != null
        }
        val restores = nodes(text(R.string.backup_page_restore_now))
        assertEquals(listOf(false, true), restores.map(::enabled))

        gate.countDown()
        waitForToast(text(R.string.backup_page_delete_success))
        waitFor("the row to go away") { node("backup_first.zip") == null && node("backup_second.zip") != null }
        assertEquals(listOf("/aaa/${path(kind, "backup_first.zip")}"), placeA.requests("DELETE").map { it.path })
    }

    @Test fun webDavLeavingTheTabKeepsTheResult() = leavingTheTabKeepsTheResult(Kind.WEBDAV)
    @Test fun s3LeavingTheTabKeepsTheResult() = leavingTheTabKeepsTheResult(Kind.S3)

    private fun leavingTheTabKeepsTheResult(kind: Kind) {
        placeA.files += backup(kind, "backup_a.zip")
        val gate = gate()
        placeA.on = {
            if (it.method == "DELETE") {
                gate.await(30, TimeUnit.SECONDS)
                FakeRemoteBackupServer.Reply(403)
            } else null
        }
        point(kind, placeA)
        mount(kind)
        openList(kind)
        waitFor("the list") { node("backup_a.zip") != null }
        click(R.string.backup_page_delete)
        confirmIfAsked()
        waitFor("a DELETE") { placeA.requests("DELETE").isNotEmpty() }
        closeSheet(kind)
        click(R.string.backup_page_reminder)
        waitFor("another tab") { node(kind.title) == null }
        SystemClock.sleep(500)
        gate.countDown()
        waitForToast("403")
    }

    @Test fun webDavDeleteOutcomesAreTruthful() = deleteOutcomesAreTruthful(Kind.WEBDAV)
    @Test fun s3DeleteOutcomesAreTruthful() = deleteOutcomesAreTruthful(Kind.S3)

    private fun deleteOutcomesAreTruthful(kind: Kind) {
        placeA.files += backup(kind, "backup_a.zip")
        point(kind, placeA)
        mount(kind)
        openList(kind)
        val unconfirmed = text(R.string.backup_page_remote_delete_unconfirmed)
        listOf(
            FakeRemoteBackupServer.Reply(403) to "403",
            FakeRemoteBackupServer.Reply(500) to "500",
            FakeRemoteBackupServer.DROP to unconfirmed,
            FakeRemoteBackupServer.Reply(502) to unconfirmed,
            FakeRemoteBackupServer.Reply(504) to unconfirmed,
            FakeRemoteBackupServer.Reply(202) to unconfirmed,
            FakeRemoteBackupServer.Reply(207) to unconfirmed,
        ).forEachIndexed { index, (reply, message) ->
            waitFor("the list before outcome $index") { node("backup_a.zip") != null && enabled(checkNotNull(node(R.string.backup_page_delete))) }
            clearToasts()
            placeA.on = { if (it.method == "DELETE") reply else null }
            val reads = placeA.lists().size
            click(R.string.backup_page_delete)
            confirmIfAsked()
            waitForToast(message)
            waitFor("the list to be read again after outcome $index") { placeA.lists().size > reads }
            assertEquals("the app must not resend a delete", index + 1, placeA.requests("DELETE").size)
        }
        waitFor("the last list") { node("backup_a.zip") != null }
        clearToasts()
        placeA.on = {
            if (it.method == "DELETE") {
                placeA.files.clear()
                FakeRemoteBackupServer.Reply(404)
            } else null
        }
        click(R.string.backup_page_delete)
        confirmIfAsked()
        waitForToast(text(R.string.backup_page_remote_missing))
        waitFor("the row to go away") { node("backup_a.zip") == null && node(R.string.backup_page_remote_empty) != null }
    }

    // ---------- 恢复 ----------

    @Test fun webDavRestoreUsesTheChoicesAtTheClick() = restoreUsesTheChoicesAtTheClick(Kind.WEBDAV)
    @Test fun s3RestoreUsesTheChoicesAtTheClick() = restoreUsesTheChoicesAtTheClick(Kind.S3)

    private fun restoreUsesTheChoicesAtTheClick(kind: Kind) {
        placeA.files += backup(kind, "backup_a.zip")
        val gate = gate()
        placeA.on = { if (it.method == "GET" && !it.isList) gate.await(30, TimeUnit.SECONDS); null }
        point(kind, placeA)
        mount(kind)
        openList(kind)
        waitFor("the list") { node("backup_a.zip") != null }
        val restore = clickable(checkNotNull(node(R.string.backup_page_restore_now)))
        restore.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        restore.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        waitFor("a download") { placeA.downloads().isNotEmpty() }
        point(kind, placeA, files = false)
        gate.countDown()
        waitFor("the precheck") { vm!!.restoreFlow.value is RestoreFlowState.ReadyToConfirm }
        val session = (vm!!.restoreFlow.value as RestoreFlowState.ReadyToConfirm).session
        assertTrue("attachments were chosen when Restore was tapped", session.includeFiles)
        assertEquals("backup_a.zip", session.displayName)
        SystemClock.sleep(500)
        assertEquals(1, placeA.downloads().size)
    }

    @Test fun webDavRestoreOfAMissingBackupSaysSo() = restoreOfAMissingBackupSaysSo(Kind.WEBDAV)
    @Test fun s3RestoreOfAMissingBackupSaysSo() = restoreOfAMissingBackupSaysSo(Kind.S3)

    private fun restoreOfAMissingBackupSaysSo(kind: Kind) {
        placeA.files += backup(kind, "backup_a.zip")
        point(kind, placeA)
        mount(kind)
        openList(kind)
        waitFor("the list") { node("backup_a.zip") != null }
        placeA.files.clear()
        click(R.string.backup_page_restore_now)
        waitForToast(text(R.string.backup_page_remote_missing))
        waitFor("a fresh summary") { summary("0") }
    }

    // ---------- 空、失败、未配置 ----------

    @Test fun webDavEmptyFailedAndUnconfiguredAreDifferent() = emptyFailedAndUnconfiguredAreDifferent(Kind.WEBDAV)
    @Test fun s3EmptyFailedAndUnconfiguredAreDifferent() = emptyFailedAndUnconfiguredAreDifferent(Kind.S3)

    private fun emptyFailedAndUnconfiguredAreDifferent(kind: Kind) {
        mount(kind)
        waitFor("an unread summary") { summary(text(R.string.backup_page_files_unread)) }
        openList(kind)
        waitFor("the missing details") { node(R.string.backup_page_remote_not_configured) != null }
        closeSheet(kind)

        point(kind, placeA)
        openList(kind)
        waitFor("the empty note") { node(R.string.backup_page_remote_empty) != null }
        waitFor("where it is") { node(text(R.string.backup_page_remote_location, "127.0.0.1:${server.port}/aaa")) != null }
        click(R.string.backup_page_remote_back)
        waitFor("the page") { node(kind.sheet) == null && summary("0") }
        assertTrue("going back must not start a backup", placeA.requests("PUT").isEmpty())

        placeA.files += backup(kind, "backup_a.zip")
        val broken = listOf(
            500 to "",
            200 to "",
            200 to "signed out",
            200 to "{}",
            200 to "<html><body><p>Sign in</p></body></html>",
            200 to if (kind == Kind.WEBDAV) """<D:multistatus xmlns:D="DAV:">""" else "<ListBucketResult><IsTruncated>false</IsTruncated>",
        )
        broken.forEachIndexed { index, (status, body) ->
            placeA.on = { if (it.isList) FakeRemoteBackupServer.Reply(status, body) else null }
            val reads = placeA.lists().size
            if (index == 0) openList(kind) else click(R.string.backup_page_remote_retry)
            waitFor("reply $index to be read") { placeA.lists().size > reads }
            waitFor("reply $index to be a failure") {
                node(R.string.backup_page_remote_retry) != null && node(R.string.backup_page_remote_empty) == null
            }
        }
        closeSheet(kind)
        waitFor("a failed summary") { summary(text(R.string.backup_page_files_failed)) }
        openList(kind)
        waitFor("still failing") { node(R.string.backup_page_remote_retry) != null }
        placeA.on = { null }
        click(R.string.backup_page_remote_retry)
        waitFor("the list after a retry") { node("backup_a.zip") != null }
        assertTrue(server.requests.none { it.method == "PUT" || it.method == "DELETE" })
    }

    @Test fun webDavErrorsNeverShowThePassword() = errorsNeverShowThePassword(Kind.WEBDAV)
    @Test fun s3ErrorsNeverShowThePassword() = errorsNeverShowThePassword(Kind.S3)

    private fun errorsNeverShowThePassword(kind: Kind) {
        val address = "http://someone:pa55word@127.0.0.1:99999"
        updateStore {
            it.copy(
                webDavConfig = if (kind == Kind.WEBDAV) WebDavConfig(url = address, path = "aaa", items = listOf(WebDavConfig.BackupItem.DATABASE)) else it.webDavConfig,
                s3Config = if (kind == Kind.S3) S3Config(endpoint = address, bucket = "aaa", items = listOf(S3Config.BackupItem.DATABASE)) else it.s3Config,
            )
        }
        mount(kind)
        openList(kind)
        val prefix = text(R.string.backup_page_loading_failed, "").trim()
        waitFor("the read to fail") { allTexts().any { it.startsWith(prefix) } }
        assertTrue(allTexts().toString(), allTexts().none { "pa55word" in it || "someone" in it })
        closeSheet(kind)

        click(R.string.backup_page_test_connection)
        waitForToast(text(R.string.backup_page_connection_failed, "").trim())
        assertTrue(toasts().toString(), toasts().none { "pa55word" in it })
        clearToasts()
        click(R.string.backup_page_backup_now)
        waitFor("the backup to fail", 60_000L) { toasts().isNotEmpty() }
        assertTrue(toasts().toString(), toasts().none { "pa55word" in it })
    }

    // ---------- 各家服务的差异 ----------

    @Test
    fun webDavOnlyBackupSurvivesADirectoryListedLast() {
        placeA.selfLast = true
        placeA.files += backup(Kind.WEBDAV, "backup_only.zip")
        point(Kind.WEBDAV, placeA)
        mount(Kind.WEBDAV)
        openList(Kind.WEBDAV)
        waitFor("the only backup") { node("backup_only.zip") != null }
    }

    @Test
    fun webDavNamesComeFromTheAddress() {
        placeA.files += FakeRemoteBackupServer.RemoteFile(
            "backup_one.zip", MB, displayName = "Backup from a phone", href = "/aaa/backup%5Fone.zip",
        )
        placeA.files += FakeRemoteBackupServer.RemoteFile("backup_two.zip", MB, displayName = "backup_other.zip", href = "${server.url}/aaa/backup_two.zip")
        placeA.files += FakeRemoteBackupServer.RemoteFile("backup_three.zip", MB, href = "/aaa/9917", modified = null)
        placeA.files += FakeRemoteBackupServer.RemoteFile(
            "backup_four.zip.partial", MB, displayName = "backup_four.zip", modified = Instant.now(),
        )
        point(Kind.WEBDAV, placeA)
        mount(Kind.WEBDAV)
        openList(Kind.WEBDAV)
        waitFor("the backups under their real names") {
            node("backup_one.zip") != null && node("backup_two.zip") != null
        }
        waitFor("an address without a name keeps its display name") { scrollTo("backup_three.zip") }
        assertTrue("a partial upload is not a backup", allTexts().none { "backup_four" in it || "1970" in it })
        assertTrue(server.requests.none { it.method == "DELETE" })
        waitFor("the first row again") { scrollTo("backup_two.zip") }
        val row = Rect().also(checkNotNull(node("backup_two.zip"))::getBoundsInScreen)
        clickNode("delete backup_two") {
            nodes(text(R.string.backup_page_delete)).firstOrNull { Rect().also(it::getBoundsInScreen).top > row.top }
        }
        confirmIfAsked()
        waitFor("a DELETE") { placeA.requests("DELETE").isNotEmpty() }
        assertEquals(listOf("/aaa/backup_two.zip"), placeA.requests("DELETE").map { it.path })
    }

    @Test
    fun webDavRepeatedNamesDoNotCrash() {
        placeA.files += FakeRemoteBackupServer.RemoteFile("backup_one.zip", MB, displayName = "backup_same.zip")
        placeA.files += FakeRemoteBackupServer.RemoteFile("backup_two.zip", MB, displayName = "backup_same.zip")
        placeA.files += FakeRemoteBackupServer.RemoteFile("backup_two.zip", MB, displayName = "backup_same.zip")
        point(Kind.WEBDAV, placeA)
        mount(Kind.WEBDAV)
        openList(Kind.WEBDAV)
        waitFor("both files once") { node("backup_one.zip") != null && nodes("backup_two.zip").size == 1 }
    }

    @Test
    fun s3KeepsFoldersApartAndReadsEveryPage() {
        val plain = backup(Kind.S3, "backup_same.zip", modified = Instant.parse("2026-12-24T12:30:00Z"))
        val nested = backup(Kind.S3, "phone/backup_same.zip", 2 * MB, modified = Instant.parse("2026-12-25T12:30:00Z"))
        placeA.files += listOf(plain, nested)
        placeA.on = {
            if (!it.isList) null else if (it.query["continuation-token"] == null) {
                FakeRemoteBackupServer.Reply(200, server.bucket(listOf(plain), next = "page/2+="))
            } else {
                assertEquals("page/2+=", it.query["continuation-token"])
                FakeRemoteBackupServer.Reply(200, server.bucket(listOf(nested)))
            }
        }
        point(Kind.S3, placeA)
        mount(Kind.S3)
        openList(Kind.S3)
        waitFor("both files told apart") {
            node("backup_same.zip") != null &&
                node("phone/backup_same.zip") != null &&
                nodes(text(R.string.backup_page_delete)).size == 2
        }
        val nestedRow = Rect().also(checkNotNull(node("phone/backup_same.zip"))::getBoundsInScreen)
        val plainRow = Rect().also(checkNotNull(node("backup_same.zip"))::getBoundsInScreen)
        assertTrue(
            "expected phone/backup_same.zip ($nestedRow) above backup_same.zip ($plainRow); on screen: ${allTexts()}",
            nestedRow.top < plainRow.top,
        )
        clickNode("delete phone/backup_same.zip") {
            val topBound = node("phone/backup_same.zip")?.let { Rect().also(it::getBoundsInScreen).top } ?: return@clickNode null
            val bottomBound = node("backup_same.zip")?.let { Rect().also(it::getBoundsInScreen).top } ?: return@clickNode null
            nodes(text(R.string.backup_page_delete)).firstOrNull {
                val top = Rect().also(it::getBoundsInScreen).top
                top > topBound && top < bottomBound
            }
        }
        waitFor("the confirmation for phone/backup_same.zip") {
            node(R.string.backup_page_remote_delete_title) != null
        }
        assertTrue(
            "confirmation must name phone/backup_same.zip; dialog: ${allTexts()}",
            node("phone/backup_same.zip") != null && node("backup_same.zip") == null,
        )
        click(R.string.delete)
        waitFor("a DELETE") { placeA.requests("DELETE").isNotEmpty() }
        assertEquals("/aaa/rikkihub_backups/phone/backup_same.zip", placeA.requests("DELETE").single().path)
    }

    /** 目录检查回 200 空正文、又不许建目录的服务，现在能备份，以后也要能。 */
    @Test
    fun webDavBackupStillWorksWhenTheDirectoryCheckSaysNothing() = runBlocking {
        placeA.on = {
            when (it.method) {
                "PROPFIND" -> FakeRemoteBackupServer.Reply(200)
                "MKCOL" -> FakeRemoteBackupServer.Reply(403)
                else -> null
            }
        }
        val config = webDav(placeA, files = false)
        val sync = koin.get<WebDavSync>()
        WebDavClient(config, koin.get<HttpClient>()).ensureCollectionExists().getOrThrow()
        sync.backup(config)
        assertEquals(1, placeA.requests("PUT").size)
        assertEquals(1, placeA.requests("MOVE").size)
        assertTrue("an empty answer is not an empty directory", runCatching { sync.listBackupFiles(config) }.isFailure)
        assertTrue("an empty answer is not a connection", runCatching { sync.testConnection(config) }.isFailure)
    }

    @Test
    fun s3BackupStillWorksWithoutASchemeOrAReadableList() = runBlocking {
        placeA.on = { if (it.isList) FakeRemoteBackupServer.Reply(200) else null }
        val config = s3(placeA, files = false).copy(endpoint = "127.0.0.1:${server.port}")
        val sync = koin.get<S3Sync>()
        sync.backupToS3(config)
        assertEquals("upload and copy", 2, placeA.requests("PUT").size)
        assertTrue("an empty answer is not an empty bucket", runCatching { sync.listBackupFiles(config) }.isFailure)
        placeA.on = { null }
        assertFalse(runCatching { sync.testS3(config) }.isFailure)
    }

    // ---------- 资料页的云端恢复 ----------

    /** 资料页直接读应用自己的设置，用完还原。 */
    @Test
    fun vaultLateWebDavListNeverShowsUpUnderS3() {
        placeA.files += FakeRemoteBackupServer.RemoteFile("rikkihub-vault/vault-111.zip", MB)
        placeB.files += FakeRemoteBackupServer.RemoteFile("rikkihub-vault/vault-222.zip", MB)
        val entered = CountDownLatch(1)
        val gate = gate()
        placeA.on = {
            if (it.depth == "1") {
                entered.countDown()
                gate.await(30, TimeUnit.SECONDS)
            }
            null
        }
        val real = koin.get<SettingsStore>()
        val before = real.settingsFlow.value
        try {
            runBlocking {
                real.update { it.copy(webDavConfig = webDav(placeA), s3Config = s3(placeB)) }
                withTimeout(10_000L) { real.settingsFlow.first { it.s3Config.bucket == placeB.name } }
            }
            show("WebDAV") {
                val scope = rememberCoroutineScope()
                BackupDialog(koin.get<WorkVault>(), null, null, { block -> scope.launch { runCatching { block() } } }, {}, {})
            }
            clickNode("WebDAV") { node("WebDAV") }
            click(R.string.vault_restore)
            assertTrue("the WebDAV list was never held at the gate", entered.await(10, TimeUnit.SECONDS))
            clickNode("S3") { node("S3") }
            assertEquals(
                "the old WebDAV read must still be in flight after switching to S3",
                0,
                placeA.completed("PROPFIND").count { it.depth == "1" },
            )
            gate.countDown()
            waitFor("the late WebDAV read to finish on the server") {
                placeA.completed("PROPFIND").any { it.depth == "1" }
            }
            SystemClock.sleep(1_500)
            assertEquals("a WebDAV file listed under S3", null, node("vault-111.zip"))

            click(R.string.vault_restore)
            waitFor("the S3 list") { node("vault-222.zip") != null }
            clickNode("vault-222.zip") { node("vault-222.zip") }
            waitFor("a download") { placeB.requests("GET").any { it.path == "/bbb/rikkihub-vault/vault-222.zip" } }
            assertTrue(placeA.requests("GET").isEmpty())
        } finally {
            runBlocking { real.update { it.copy(webDavConfig = before.webDavConfig, s3Config = before.s3Config) } }
        }
    }

    // ---------- 工具 ----------

    private val FakeRemoteBackupServer.Request.isList
        get() = method == "PROPFIND" && depth == "1" || method == "GET" && path.trim('/').none { it == '/' }

    private fun FakeRemoteBackupServer.Place.lists() = (requests("PROPFIND") + requests("GET")).filter { it.isList }
    private fun FakeRemoteBackupServer.Place.completedLists() = (completed("PROPFIND") + completed("GET")).filter { it.isList }
    private fun FakeRemoteBackupServer.Place.downloads() = requests("GET").filterNot { it.isList }

    private fun path(kind: Kind, name: String) = if (kind == Kind.WEBDAV) name else "rikkihub_backups/$name"

    private fun backup(kind: Kind, name: String, size: Long = MB, modified: Instant = Instant.parse("2026-12-24T12:30:00Z")) =
        FakeRemoteBackupServer.RemoteFile(path(kind, name), size, modified = modified)

    private fun gate() = CountDownLatch(1).also { gates += it }

    private fun webDav(place: FakeRemoteBackupServer.Place, database: Boolean = true, files: Boolean = true) = WebDavConfig(
        url = server.url,
        username = "tester",
        password = "synthetic",
        path = place.name,
        items = listOfNotNull(
            WebDavConfig.BackupItem.DATABASE.takeIf { database }, WebDavConfig.BackupItem.FILES.takeIf { files },
        ),
    )

    private fun s3(place: FakeRemoteBackupServer.Place, database: Boolean = true, files: Boolean = true) = S3Config(
        endpoint = server.url,
        accessKeyId = "tester",
        secretAccessKey = "synthetic",
        bucket = place.name,
        items = listOfNotNull(
            S3Config.BackupItem.DATABASE.takeIf { database }, S3Config.BackupItem.FILES.takeIf { files },
        ),
    )

    private fun point(kind: Kind, place: FakeRemoteBackupServer.Place, database: Boolean = true, files: Boolean = true) = updateStore {
        when (kind) {
            Kind.WEBDAV -> it.copy(webDavConfig = webDav(place, database, files))
            Kind.S3 -> it.copy(s3Config = s3(place, database, files))
        }
    }

    private fun updateStore(change: (Settings) -> Settings) = runBlocking {
        store.update(change)
        val expected = change(store.settingsFlow.value)
        withTimeout(10_000L) {
            (vm?.settings ?: store.settingsFlow)
                .first { it.webDavConfig == expected.webDavConfig && it.s3Config == expected.s3Config }
        }
        Unit
    }

    private fun mount(kind: Kind) {
        instrumentation.runOnMainSync {
            vm = BackupVM(context, store, koin.get(), koin.get(), koin.get(), koin.get(), koin.get(), koin.get(), koin.get(), koin.get(), koin.get())
        }
        show(kind.tab) { BackupPage(vm!!) }
        clickNode(kind.tab) { node(kind.tab) }
        waitFor("the ${kind.tab} tab") { node(kind.title) != null && nodes(text(R.string.backup_page_test_connection)).size == 1 }
        SystemClock.sleep(500)
    }

    private fun show(ready: String, content: @Composable () -> Unit) {
        val navigator = Navigator(mutableListOf<NavKey>(Screen.Setting, Screen.Backup))
        val scenario = ActivityScenario.launch<RouteActivity>(Intent(context, RouteActivity::class.java))
        // RouteActivity 启动后可能自己重建一次，把测试内容冲掉
        for (attempt in 1..3) {
            scenario.onActivity { current ->
                activity = current
                current.setContent {
                    RikkihubTheme {
                        toaster = rememberToasterState()
                        CompositionLocalProvider(
                            LocalNavController provides navigator,
                            LocalSettings provides Settings(),
                            LocalToaster provides toaster,
                        ) {
                            Box(Modifier.fillMaxSize().safeDrawingPadding()) {
                                content()
                                Toaster(toaster, Modifier.align(Alignment.TopCenter))
                            }
                        }
                    }
                }
            }
            val end = SystemClock.uptimeMillis() + 4_000L
            while (SystemClock.uptimeMillis() < end && node(ready) == null) SystemClock.sleep(100)
            SystemClock.sleep(500)
            if (node(ready) != null) break
        }
        waitFor("the page") { node(ready) != null }
    }

    private fun openList(kind: Kind) {
        click(R.string.backup_page_restore)
        waitFor("the file list") { node(kind.sheet) != null }
    }

    private fun closeSheet(kind: Kind) {
        waitFor("the file list on top") { node(kind.sheet) != null }
        pressBack()
        waitFor("the page") { node(kind.sheet) == null && node(R.string.backup_page_test_connection) != null }
    }

    /** 弹层刚出现或刚关掉时，输入焦点还没换过来，这时按返回会丢。 */
    private fun pressBack() {
        waitFor("the top window to take input") {
            var focused = false
            instrumentation.runOnMainSync {
                focused = WindowInspector.getGlobalWindowViews().last().hasWindowFocus()
            }
            focused
        }
        ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
    }

    /** 旧版没有确认框，出现了才点。 */
    private fun confirmIfAsked() {
        val end = SystemClock.uptimeMillis() + 2_000L
        while (SystemClock.uptimeMillis() < end && node(R.string.backup_page_remote_delete_title) == null) SystemClock.sleep(50)
        if (node(R.string.backup_page_remote_delete_title) != null) click(R.string.delete)
    }

    private fun summary(value: String) = node("${text(R.string.backup_page_files)}: $value") != null

    private fun text(id: Int, vararg args: Any): String = context.getString(id, *args)

    private fun toasts(): List<String> {
        var messages = emptyList<String>()
        instrumentation.runOnMainSync { messages = toaster.items.map { it.message } }
        return messages
    }

    private fun clearToasts() = instrumentation.runOnMainSync { toaster.items.clear() }

    private fun waitForToast(message: String) = waitFor("the message \"$message\"") { toasts().any { message in it } }

    /** 只看最上层窗口：确认框盖着列表，列表盖着页面。 */
    private fun visible(): List<AccessibilityNodeInfo> {
        val found = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo?) {
            if (node == null) return
            if (node.isVisibleToUser && !Rect().also(node::getBoundsInScreen).isEmpty) found += node
            for (index in 0 until node.childCount) visit(node.getChild(index))
        }
        visit(ui.rootInActiveWindow?.takeIf { it.packageName?.toString() == context.packageName })
        return found
    }

    private fun allTexts() = visible().filter { !it.isEditable }.mapNotNull { it.text?.toString() }

    private fun nodes(label: String) = visible().filter { !it.isEditable && it.text?.toString() == label }
        .sortedBy { Rect().also(it::getBoundsInScreen).top }

    private fun node(label: String) = nodes(label).firstOrNull()
    private fun node(id: Int) = node(text(id))

    private fun clickable(node: AccessibilityNodeInfo) = generateSequence(node) { it.parent }.firstOrNull { it.isClickable } ?: node

    private fun enabled(node: AccessibilityNodeInfo) = generateSequence(node) { it.parent }.all { it.isEnabled }

    private fun click(id: Int) = clickNode(text(id)) { node(id) }

    private fun clickNode(label: String, find: () -> AccessibilityNodeInfo?) = waitFor("a click on $label") {
        val target = find()?.let(::clickable)
        target != null && target.isEnabled && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun scrollTo(label: String): Boolean {
        if (node(label) != null) return true
        val list = visible().firstOrNull { it.isScrollable } ?: return false
        list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) || list.performAction(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
        SystemClock.sleep(300)
        return node(label) != null
    }

    private fun waitFor(label: String, timeout: Long = 10_000L, ready: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + timeout
        while (SystemClock.uptimeMillis() < end) {
            if (ready()) return
            SystemClock.sleep(50)
        }
        error("Timed out waiting for $label; on screen: ${allTexts()}")
    }

    private companion object {
        const val MB = 1024L * 1024
    }
}
