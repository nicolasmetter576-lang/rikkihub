package me.rerere.rikkihub.ui.pages

import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.annotation.StringRes
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import kotlinx.coroutines.runBlocking
import me.rerere.common.prompt.PromptRegistry
import me.rerere.common.prompt.PromptTemplate
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.ui.context.Navigator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext

@RunWith(AndroidJUnit4::class)
class PromptEntryDraftInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val settings = GlobalContext.get().get<SettingsStore>()
    private val key = "tool.calendar_create.description"
    private val stock = PromptRegistry.data.builtins.getValue(PromptRegistry.ORIGINAL_ZH).entries.getValue(key)
    private val template = PromptTemplate(id = "t-draft-test", name = "Draft test", base = PromptRegistry.ORIGINAL_ZH)
    private lateinit var activity: RouteActivity

    @Before fun open() {
        update { it + template }
        context.startActivity(Intent(context, RouteActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        val field = RouteActivity::class.java.getDeclaredField("rootNavigator").apply { isAccessible = true }
        await("navigator") {
            resumed()?.let { current ->
                activity = current
                (field.get(current) as? Navigator)?.let { navigator ->
                    instrumentation.runOnMainSync { navigator.navigate(Screen.SettingPromptTemplateEdit(template.id)) }
                    true
                }
            } == true
        }
        await("entry search") { find { it.isEditable } != null && node(R.string.prompt_tpl_edit_search) != null }
        type(key)
        await("entry row") { find { !it.isEditable && it.text?.toString() == stock } != null }
        clickNode("entry row") { !it.isEditable && it.text?.toString() == stock }
        await("editor") { node(R.string.prompt_tpl_entry_save) != null }
    }

    @After fun finish() {
        if (::activity.isInitialized) instrumentation.runOnMainSync { activity.finish() }
        update { templates -> templates.filterNot { it.id == template.id } }
    }

    private fun update(change: (List<PromptTemplate>) -> List<PromptTemplate>) = runBlocking {
        settings.update { it.copy(promptTemplates = change(it.promptTemplates)) }
    }

    private fun stored() = runBlocking { settings.settingsSnapshot().promptTemplates.first { it.id == template.id }.entries[key] }

    private fun changeElsewhere(text: String) = update { templates ->
        templates.map { if (it.id == template.id) it.copy(entries = mapOf(key to text)) else it }
    }

    private fun resumed(): RouteActivity? {
        var current: RouteActivity? = null
        instrumentation.runOnMainSync {
            current = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                .filterIsInstance<RouteActivity>().firstOrNull()
        }
        return current
    }

    private fun await(label: String, check: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 15_000L
        while (SystemClock.uptimeMillis() < end) {
            if (check()) return
            SystemClock.sleep(80)
        }
        error("Timed out waiting for $label")
    }

    private fun find(check: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (!node.refresh()) return null
            if (check(node) && !Rect().also(node::getBoundsInScreen).isEmpty) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let(::visit)?.let { return it }
            return null
        }
        return instrumentation.uiAutomation.rootInActiveWindow?.takeIf { it.packageName == context.packageName }?.let(::visit)
    }

    private fun node(@StringRes label: Int): AccessibilityNodeInfo? {
        val text = activity.getString(label)
        return find { it.text?.toString() == text }
    }

    private fun clickNode(label: String, check: (AccessibilityNodeInfo) -> Boolean) = await("clickable $label") {
        var target = find(check)
        while (target != null && !target.isClickable) target = target.parent
        target?.isEnabled == true && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun click(@StringRes label: Int) {
        val text = activity.getString(label)
        clickNode(text) { it.text?.toString() == text }
    }

    private fun type(text: String) {
        await("text field") {
            find { it.isEditable }?.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) },
            ) == true
        }
        awaitText(text)
    }

    private fun awaitText(text: String) = await("text ${text.take(30)}") { find { it.isEditable }?.text?.toString() == text }

    private fun back() = instrumentation.uiAutomation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)

    private fun leave() {
        // 第一次返回可能只收起键盘
        await("leave dialog") {
            if (node(R.string.draft_leave_save) == null) { back(); SystemClock.sleep(600) }
            node(R.string.draft_leave_save) != null
        }
    }

    private fun awaitClosed() = await("closed editor") { node(R.string.prompt_tpl_edit_search) != null }

    @Test fun leavingAsksAndKeepsOrDiscardsTheText() {
        type("My rewrite")
        leave()
        click(R.string.ctx_keep_editing)
        awaitText("My rewrite")
        leave()
        click(R.string.workspace_editor_discard)
        awaitClosed()
        assertNull(stored())
    }

    @Test fun leavingCanSaveFirst() {
        type("My rewrite")
        leave()
        click(R.string.draft_leave_save)
        awaitClosed()
        assertEquals("My rewrite", stored())
    }

    @Test fun anUntouchedEntryClosesWithoutAsking() {
        await("closed editor") {
            if (node(R.string.prompt_tpl_entry_save) != null) { back(); SystemClock.sleep(600) }
            assertNull(node(R.string.draft_leave_save))
            node(R.string.prompt_tpl_edit_search) != null
        }
    }

    @Test fun resettingOnlyChangesTheDraftAndCanBeUndone() {
        type("My rewrite")
        click(R.string.prompt_tpl_entry_save)
        awaitClosed()
        clickNode("edited row") { !it.isEditable && it.text?.toString() == "My rewrite" }
        awaitText("My rewrite")

        click(R.string.prompt_tpl_entry_reset)
        awaitText(stock)
        assertEquals("My rewrite", stored())
        click(R.string.prompt_tpl_entry_reset_undo)
        awaitText("My rewrite")

        click(R.string.prompt_tpl_entry_reset)
        awaitText(stock)
        click(R.string.prompt_tpl_entry_save)
        awaitClosed()
        assertNull(stored())
    }

    @Test fun recreatingTheScreenKeepsTheText() {
        type("My rewrite")
        val old = activity
        instrumentation.runOnMainSync { old.recreate() }
        await("new activity") { resumed()?.takeIf { it !== old }?.also { activity = it } != null }
        awaitText("My rewrite")
        leave()
        click(R.string.draft_leave_save)
        awaitClosed()
        assertEquals("My rewrite", stored())
    }

    @Test fun aChangeElsewhereIsOnlyReplacedAfterAWarning() {
        type("My rewrite")
        changeElsewhere("Imported text")
        click(R.string.prompt_tpl_entry_save)
        await("changed warning") { node(R.string.prompt_tpl_entry_changed) != null }
        assertEquals("Imported text", stored())
        awaitText("My rewrite")
        click(R.string.prompt_tpl_entry_save)
        awaitClosed()
        assertEquals("My rewrite", stored())
    }

    @Test fun aDeletedTemplateLeavesTheTextOnScreen() {
        type("My rewrite")
        update { templates -> templates.filterNot { it.id == template.id } }
        await("removed notice") { node(R.string.prompt_tpl_entry_removed) != null }
        awaitText("My rewrite")
        leave()
        click(R.string.draft_leave_save)
        await("removed notice") { node(R.string.prompt_tpl_entry_removed) != null }
        awaitText("My rewrite")
    }

    @Test fun anOversizedEntryNamesTheLimitAndSavesOnceShortened() {
        type("字".repeat(22_000))
        val message = activity.getString(R.string.prompt_tpl_entry_too_large, 65, 64)
        await("size notice") { find { it.text?.toString() == message } != null }
        type("My rewrite")
        click(R.string.prompt_tpl_entry_save)
        awaitClosed()
        assertEquals("My rewrite", stored())
    }
}
