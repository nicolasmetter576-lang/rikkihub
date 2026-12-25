package me.rerere.rikkihub.ui.pages

import android.content.Intent
import android.graphics.Rect
import android.os.Bundle
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.room.Room
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.entity.NoteEntity
import me.rerere.rikkihub.data.repository.NoteRepository
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.pages.notes.NoteList
import me.rerere.rikkihub.ui.pages.notes.NotePaste
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NoteSelectionInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.uiAutomation
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var database: AppDatabase
    private lateinit var activity: RouteActivity
    private val pasted = mutableListOf<NotePaste>()

    @Before fun mount() {
        database = Room.inMemoryDatabaseBuilder(instrumentation.targetContext, AppDatabase::class.java).build()
        runBlocking {
            database.noteDao().insert(NoteEntity("shopping", "Shopping list", createdAt = 1, updatedAt = 1))
            for (i in 1..30) {
                database.noteDao().insert(NoteEntity("trip$i", "Trip %02d".format(i), createdAt = 1, updatedAt = 100L - i))
            }
        }
        val repository = NoteRepository(database.noteDao(), scope)
        val scenario = ActivityScenario.launch<RouteActivity>(Intent(instrumentation.targetContext, RouteActivity::class.java))
        scenario.onActivity {
            activity = it
            it.setContent {
                RikkihubTheme {
                    CompositionLocalProvider(LocalSettings provides Settings()) {
                        Box(Modifier.safeDrawingPadding().height(420.dp)) {
                            NoteList(repository) { paste -> pasted.add(paste) }
                        }
                    }
                }
            }
        }
        await("notes") { node("Trip 01") != null }
    }

    @After fun finish() {
        if (::activity.isInitialized) instrumentation.runOnMainSync { activity.finish() }
        scope.cancel()
        database.close()
    }

    private fun find(check: (AccessibilityNodeInfo) -> Boolean): AccessibilityNodeInfo? {
        fun visit(node: AccessibilityNodeInfo): AccessibilityNodeInfo? {
            if (!node.refresh()) return null
            if (node.isVisibleToUser && check(node)) return node
            for (i in 0 until node.childCount) node.getChild(i)?.let(::visit)?.let { return it }
            return null
        }
        return automation.rootInActiveWindow?.takeIf { it.packageName == activity.packageName }?.let(::visit)
    }

    private fun node(label: String) =
        find { it.text?.toString() == label || it.contentDescription?.toString() == label }

    private fun await(label: String, check: () -> Boolean) {
        val end = SystemClock.uptimeMillis() + 10_000L
        while (SystemClock.uptimeMillis() < end) {
            if (check()) return
            SystemClock.sleep(80)
        }
        error("Timed out waiting for $label")
    }

    private fun click(label: String) {
        await("clickable $label") {
            var target = node(label)
            while (target != null && !target.isClickable) target = target.parent
            target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        }
    }

    private fun search(text: String) {
        await("search field") {
            find { it.isEditable }?.performAction(
                AccessibilityNodeInfo.ACTION_SET_TEXT,
                Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) },
            ) == true
        }
    }

    private fun count(value: Int) = activity.getString(R.string.note_chosen_count, value)

    private fun swipe(row: String, dy: Float) {
        val bounds = Rect().also { requireNotNull(node(row)) { row }.getBoundsInScreen(it) }
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, y: Float) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, bounds.exactCenterX(), y, 0)
            event.source = InputDevice.SOURCE_TOUCHSCREEN
            assertTrue(automation.injectInputEvent(event, true))
            event.recycle()
        }
        val start = bounds.exactCenterY()
        send(MotionEvent.ACTION_DOWN, start)
        for (i in 1..10) {
            SystemClock.sleep(16)
            send(MotionEvent.ACTION_MOVE, start + dy * i / 10)
        }
        // Rest before lifting so the gesture ends without a fling.
        SystemClock.sleep(150)
        send(MotionEvent.ACTION_MOVE, start + dy)
        send(MotionEvent.ACTION_UP, start + dy)
    }

    private fun chooseAcrossSearches() {
        click(activity.getString(R.string.note_search))
        search("Shopping")
        await("only the first result") { node("Trip 01") == null && node("Shopping list") != null }
        click("Shopping list")
        await("one chosen") { node(count(1)) != null }
        search("Trip")
        await("trips") { node("Trip 01") != null }
        assertTrue("The note outside the search stays listed", node("Shopping list") != null)
        click("Trip 01")
        await("two chosen") { node(count(2)) != null }
    }

    private fun paste(): String {
        click(activity.getString(R.string.note_paste_text))
        await("paste") { pasted.isNotEmpty() }
        return (pasted.single() as NotePaste.Text).text
    }

    @Test fun notesOutsideTheSearchStayListedAndPasteInOrder() {
        chooseAcrossSearches()
        val text = paste()
        assertTrue(text, text.startsWith("Shopping list") && text.endsWith("Trip 01"))
        await("selection cleared") { node(count(2)) == null }
    }

    @Test fun removingAListedNoteKeepsItOutOfThePaste() {
        chooseAcrossSearches()
        click(activity.getString(R.string.note_chosen_remove, "Shopping list"))
        await("one left") { node(count(1)) != null && node("Shopping list") == null }
        assertEquals("Trip 01", paste())
    }

    @Test fun theListHidesWhileReadingOnAndComesBack() {
        chooseAcrossSearches()
        swipe("Trip 04", -260f)
        await("hidden after scrolling on") { node(count(2)) == null }
        assertTrue(node(activity.getString(R.string.note_paste_text)) != null)
        swipe("Trip 05", 140f)
        await("back after scrolling up") { node(count(2)) != null }

        swipe("Trip 04", -260f)
        await("hidden again") { node(count(2)) == null }
        click("Trip 05")
        await("a new choice brings it back") { node(count(3)) != null }

        swipe("Trip 06", -260f)
        await("hidden before narrowing") { node(count(3)) == null }
        search("Trip 30")
        await("nothing left to scroll") { node("Trip 30") != null && node(count(3)) != null }
    }
}
