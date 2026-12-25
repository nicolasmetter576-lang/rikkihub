package me.rerere.rikkihub.ui.pages

import android.accessibilityservice.AccessibilityService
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
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.vault.WorkVault
import me.rerere.rikkihub.ui.context.Navigator
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext

@RunWith(AndroidJUnit4::class)
class VaultCreateDraftInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val vault = GlobalContext.get().get<WorkVault>()
    private val name = "vault-draft-test.md"
    private lateinit var activity: RouteActivity

    @Before fun open() {
        removeCreated()
        context.startActivity(Intent(context, RouteActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
        val field = RouteActivity::class.java.getDeclaredField("rootNavigator").apply { isAccessible = true }
        await("navigator") {
            resumed()?.let { current ->
                activity = current
                (field.get(current) as? Navigator)?.let { navigator ->
                    instrumentation.runOnMainSync { navigator.navigate(Screen.Work("vault")) }
                    true
                }
            } == true
        }
        openNew()
    }

    @After fun finish() {
        if (::activity.isInitialized) instrumentation.runOnMainSync { activity.finish() }
        removeCreated()
    }

    private fun removeCreated() = runBlocking {
        vault.state.value.entries.filter { it.name == name }.forEach { entry ->
            if (!entry.trashed) vault.trash(entry.id, true)
            vault.purge(entry.id, vault.state.value.tree(entry.id))
        }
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

    private fun findAll(check: (AccessibilityNodeInfo) -> Boolean): List<AccessibilityNodeInfo> {
        val found = mutableListOf<AccessibilityNodeInfo>()
        fun visit(node: AccessibilityNodeInfo) {
            if (!node.refresh()) return
            if (check(node) && !Rect().also(node::getBoundsInScreen).isEmpty) found += node
            for (i in 0 until node.childCount) node.getChild(i)?.let(::visit)
        }
        instrumentation.uiAutomation.rootInActiveWindow?.takeIf { it.packageName == context.packageName }?.let(::visit)
        return found
    }

    private fun click(label: String, check: (AccessibilityNodeInfo) -> Boolean) = await("clickable $label") {
        var target = findAll(check).firstOrNull()
        while (target != null && !target.isClickable) target = target.parent
        target?.isEnabled == true && target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
    }

    private fun click(@StringRes label: Int) {
        val text = context.getString(label)
        click(text) { it.text?.toString() == text }
    }

    private fun fields() = findAll { it.isEditable }.map { it.text?.toString().orEmpty() }

    private fun type(index: Int, text: String) = await("field $index to hold $text") {
        findAll { it.isEditable }.getOrNull(index)?.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) },
        )
        fields().getOrNull(index) == text
    }

    private fun openNew() {
        click("vault_create") { it.viewIdResourceName == "vault_create" }
        click(R.string.file_manager_new)
        await("new document dialog") { fields().size == 2 }
    }

    @Test fun aCreatedDocumentLeavesNothingForTheNextOne() {
        type(0, name)
        type(1, "First body")
        click(R.string.common_confirm)
        await("created document") { findAll { !it.isEditable && it.text?.toString() == "First body" }.isNotEmpty() }
        assertEquals(1, vault.state.value.entries.count { it.name == name })
        await("document list") {
            if (findAll { it.viewIdResourceName == "vault_create" }.isEmpty()) {
                instrumentation.uiAutomation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
                SystemClock.sleep(600)
            }
            findAll { it.viewIdResourceName == "vault_create" }.isNotEmpty()
        }
        openNew()
        assertEquals(listOf("", ""), fields())
    }

    @Test fun aFailedCreateKeepsTheTextEvenWhenTheScreenIsRecreated() {
        runBlocking { vault.create(null, name, "Already here") }
        type(0, name)
        type(1, "Unsaved body")
        click(R.string.common_confirm)
        SystemClock.sleep(1_500)
        assertEquals(listOf(name, "Unsaved body"), fields())
        assertEquals(1, vault.state.value.entries.count { it.name == name })

        val old = activity
        instrumentation.runOnMainSync { old.recreate() }
        await("new activity") { resumed()?.takeIf { it !== old }?.also { activity = it } != null }
        await("kept text") { fields() == listOf(name, "Unsaved body") }
    }
}
