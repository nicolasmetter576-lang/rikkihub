package me.rerere.rikkihub.ui.pages

import android.content.Intent
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.StringRes
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.repository.MemoryRepository
import me.rerere.rikkihub.ui.context.Navigator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext

@RunWith(AndroidJUnit4::class)
class MemoryMigrationReviewInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val settings = GlobalContext.get().get<SettingsStore>()
    private val repository = GlobalContext.get().get<MemoryRepository>()
    private val source = Assistant(name = "Migration review test")
    private val paths = (1..7).map { "/migration-review-test/file-$it.md" }
    private lateinit var activity: RouteActivity

    @Before fun open() {
        runBlocking {
            settings.update { it.copy(assistants = it.assistants + source) }
        }
        context.startActivity(Intent(context, RouteActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        await("activity") { resumed()?.also { activity = it } != null }
    }

    @After fun finish() {
        if (::activity.isInitialized) instrumentation.runOnMainSync { activity.finish() }
        runBlocking {
            repository.deleteFilesOfAssistant(source.id.toString())
            paths.forEach { repository.deleteFile(MemoryRepository.GLOBAL_MEMORY_ID, it) }
            settings.update { it.copy(assistants = it.assistants.filterNot { assistant -> assistant.id == source.id }) }
        }
    }

    private fun navigate(screen: Screen) {
        val field = RouteActivity::class.java.getDeclaredField("rootNavigator").apply { isAccessible = true }
        await("navigator") {
            resumed()?.let { current ->
                activity = current
                (field.get(current) as? Navigator)?.let { navigator ->
                    instrumentation.runOnMainSync { navigator.navigate(screen) }
                    true
                }
            } == true
        }
    }

    private fun write(store: String, path: String, content: String) = runBlocking { repository.writeFile(store, path, content) }

    private fun contents(store: String) = runBlocking { paths.map { repository.getFile(store, it)?.content } }

    private fun resumed(): RouteActivity? {
        var current: RouteActivity? = null
        instrumentation.runOnMainSync {
            current = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<RouteActivity>().firstOrNull()
        }
        return current
    }

    private fun await(label: String, check: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 20_000L
        while (SystemClock.uptimeMillis() < end) {
            if (check()) return
            SystemClock.sleep(80)
        }
        error("Timed out waiting for $label")
    }

    private fun search(node: AccessibilityNodeInfo, check: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        if (!node.refresh()) return null
        if (check(node) && !Rect().also(node::getBoundsInScreen).isEmpty) return node
        for (i in 0 until node.childCount) node.getChild(i)?.let { search(it, check) }?.let { return it }
        return null
    }

    private fun find(check: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? =
        instrumentation.uiAutomation.rootInActiveWindow?.takeIf { it.packageName == context.packageName }?.let { search(it, check) }

    private fun findText(text: String) = find { it.text?.toString() == text }

    private fun findText(@StringRes label: Int) = findText(activity.getString(label))

    private fun clickableAround(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var target = node
        while (target != null && !target.isClickable) target = target.parent
        return target
    }

    private fun click(text: String) = await("clickable $text") {
        val target = clickableAround(findText(text))
        target?.isEnabled == true && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun click(@StringRes label: Int) = click(activity.getString(label))

    /** 弹窗里 [label] 这一行的单选或勾选框；不在可见范围就往下滚 */
    private fun option(@StringRes label: Int): AccessibilityNodeInfo {
        var control: AccessibilityNodeInfo? = null
        await("option ${activity.getString(label)}") {
            control = clickableAround(findText(label))?.let { row -> search(row) { it.isCheckable } }
            if (control == null) {
                find { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                SystemClock.sleep(300)
            }
            control != null
        }
        return control!!
    }

    private fun choose(@StringRes label: Int, checked: Boolean) {
        if (option(label).isChecked != checked) option(label).performAction(AccessibilityNodeInfo.ACTION_CLICK)
        await("chosen ${activity.getString(label)}") { option(label).isChecked == checked }
    }

    private fun awaitChanged(@StringRes list: Int, path: String) = await("change notice") {
        findText(R.string.memory_migrate_changed_notice) != null &&
            findText(activity.getString(list, "• $path")) != null
    }

    private fun awaitClosed() = await("closed dialog") { findText(R.string.memory_migrate_confirm) == null }

    @Test fun aChangedConflictIsShownAndTheChoicesSurvive() {
        paths.forEach {
            write(source.id.toString(), it, "- [stated] Private $it\n")
            write(MemoryRepository.GLOBAL_MEMORY_ID, it, "- [stated] Global $it\n")
        }
        val private = contents(source.id.toString())
        navigate(Screen.GlobalMemory)
        click(R.string.global_memory_import_from_assistant)
        click(source.name)
        choose(R.string.memory_migrate_strategy_overwrite, true)
        choose(R.string.memory_migrate_sync_marks, false)

        write(MemoryRepository.GLOBAL_MEMORY_ID, paths.last(), "- [stated] Written after the preview\n")
        val global = contents(MemoryRepository.GLOBAL_MEMORY_ID)
        click(R.string.memory_migrate_confirm)

        awaitChanged(R.string.memory_migrate_changed_conflicts, paths.last())
        assertEquals(global, contents(MemoryRepository.GLOBAL_MEMORY_ID))
        assertEquals(true, option(R.string.memory_migrate_strategy_overwrite).isChecked)
        assertEquals(false, option(R.string.memory_migrate_sync_marks).isChecked)

        click(R.string.memory_migrate_confirm)
        awaitClosed()
        assertEquals(private, contents(MemoryRepository.GLOBAL_MEMORY_ID))
        assertEquals(private, contents(source.id.toString()))
    }

    @Test fun aDeletedGlobalFileOnlyComesBackAfterAnotherConfirm() {
        val path = paths.first()
        write(source.id.toString(), path, "- [stated] Private\n")
        write(MemoryRepository.GLOBAL_MEMORY_ID, path, "- [stated] Global\n")
        navigate(Screen.AssistantMemory(source.id.toString()))
        click(R.string.memory_migrate_short_action)
        option(R.string.memory_migrate_strategy_merge)

        runBlocking { repository.deleteFile(MemoryRepository.GLOBAL_MEMORY_ID, path) }
        click(R.string.memory_migrate_confirm)

        awaitChanged(R.string.memory_migrate_changed_deleted, path)
        assertNull(contents(MemoryRepository.GLOBAL_MEMORY_ID).first())
        assertEquals(true, option(R.string.memory_migrate_sync_marks).isChecked)

        click(R.string.memory_migrate_confirm)
        awaitClosed()
        assertEquals("- [stated] Private\n", contents(MemoryRepository.GLOBAL_MEMORY_ID).first())
    }
}
