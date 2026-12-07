package me.rerere.rikkihub.service.accessibility

import android.text.InputType
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import me.rerere.rikkihub.ui.floating.assistive.AssistiveSelectionStore
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AssistiveSelectionCaptureTest {
    private var now = 0L
    private val scope = CoroutineScope(Dispatchers.Unconfined)
    private val store = AssistiveSelectionStore({ now }, scope)

    @After
    fun clear() {
        scope.cancel()
    }

    @Test
    fun `reads a reversed selection and rejects invalid offsets hints and blanks`() {
        assertEquals("世界", selectedText("你好世界", null, 4, 2))
        assertNull(selectedText("text", null, -1, 2))
        assertNull(selectedText("text", null, 1, 5))
        assertNull(selectedText("text", null, 2, 2))
        assertNull(selectedText("hint", "hint", 0, 4))
        assertNull(selectedText("x  x", null, 1, 3))
        assertEquals("real", selectedText("real", "hint", 0, 4))
    }

    @Test
    fun `window changes discard the selection except for focus in the host app`() {
        capture()
        store.freezeForGesture()
        store.onWindowChanged("me.rerere.rikkihub", 7, "me.rerere.rikkihub")
        assertEquals("picked", store.current()?.text)

        store.onWindowChanged("source.app", 2, "me.rerere.rikkihub")
        assertNull(store.current())
        assertNull(store.consumeForGesture())

        capture()
        store.onWindowChanged("other.app", 1, "me.rerere.rikkihub")
        assertNull(store.current())
    }

    @Test
    fun `same-app non-fullscreen selection toolbar popups keep the selection while dialogs, activities and other apps still clear it`() {
        capture()
        val token = requireNotNull(store.freezeForGesture())

        // Android floating Cut/Copy/Paste toolbar and selection handles report FrameLayout/PopupWindow with fullScreen=false
        store.onWindowChanged("source.app", 19, "me.rerere.rikkihub", "android.widget.FrameLayout", fullScreen = false)
        store.onWindowChanged("source.app", 20, "me.rerere.rikkihub", "android.widget.PopupWindow\$PopupDecorView", fullScreen = false)
        assertEquals("picked", store.current()?.text)

        // Same-app full-screen transition still clears
        store.onWindowChanged("source.app", 21, "me.rerere.rikkihub", "android.widget.FrameLayout", fullScreen = true)
        assertNull(store.current())
        assertNull(store.consumeFrozenForGesture(token))

        // Same-app Dialog still clears
        capture()
        store.onWindowChanged("source.app", 22, "me.rerere.rikkihub", "android.app.AlertDialog", fullScreen = false)
        assertNull(store.current())

        // Different app popup still clears
        capture()
        store.onWindowChanged("other.app", 23, "me.rerere.rikkihub", "android.widget.FrameLayout", fullScreen = false)
        assertNull(store.current())
    }

    @Test
    fun `all password input variations and sensitive or locked events clear the gesture too`() {
        for (variation in listOf(
            InputType.TYPE_TEXT_VARIATION_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        )) {
            assertTrue(isPasswordInput(InputType.TYPE_CLASS_TEXT or variation or InputType.TYPE_TEXT_FLAG_MULTI_LINE))
        }
        assertTrue(isPasswordInput(InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD))
        assertFalse(isPasswordInput(InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS))
        assertFalse(isPasswordInput(InputType.TYPE_CLASS_NUMBER))

        capture()
        store.freezeForGesture()
        assertTrue(store.clearIfPrivate(locked = false, sensitive = true))
        assertNull(store.consumeForGesture())

        capture()
        store.freezeForGesture()
        assertTrue(store.clearIfPrivate(locked = true, sensitive = false))
        assertNull(store.current())
        assertNull(store.consumeForGesture())
    }

    @Test
    fun `disconnect clears both copies and live selections expire at five minutes`() {
        capture()
        store.freezeForGesture()
        store.clear()
        assertNull(store.consumeForGesture())

        capture()
        now = AssistiveSelectionStore.LIVE_TTL_MS - 1
        store.freezeForGesture()
        assertEquals("picked", store.current()?.text)
        now++
        assertNull(store.current())
        assertNull(store.consumeForGesture())
    }

    @Test
    fun `a press freezes the selection through focus loss and consumes it only once`() {
        capture()
        store.freezeForGesture()
        store.capture(null, "source.app", 1)
        assertNull(store.current())
        assertEquals("picked", store.consumeForGesture()?.text)
        assertNull(store.consumeForGesture())

        capture()
        store.freezeForGesture()
        store.capture("later", "source.app", 1)
        now += AssistiveSelectionStore.GESTURE_TTL_MS
        assertEquals("later", store.consumeForGesture()?.text)
    }

    @Test
    fun `a frozen token reads the first selection once even after a new selection arrives`() {
        capture()
        val token = requireNotNull(store.freezeForGesture())
        store.capture("later", "source.app", 1)

        assertEquals("picked", store.consumeFrozenForGesture(token)?.text)
        assertNull(store.consumeFrozenForGesture(token))
        assertEquals("later", store.current()?.text)
    }

    @Test
    fun `missing or invalidated tokens never read a newly captured selection`() {
        val empty = store.freezeForGesture()
        assertNull(empty)
        capture()
        assertNull(store.consumeFrozenForGesture(empty))

        val token = requireNotNull(store.freezeForGesture())
        store.onWindowChanged("other.app", 2, "me.rerere.rikkihub")
        store.capture("later", "other.app", 2)
        assertNull(store.consumeFrozenForGesture(token))

        val newToken = requireNotNull(store.freezeForGesture())
        assertNull(store.consumeFrozenForGesture(token))
        assertEquals("later", store.consumeFrozenForGesture(newToken)?.text)
    }

    @Test
    fun `expired and cleared frozen tokens never fall back to live selections`() {
        capture()
        val expired = requireNotNull(store.freezeForGesture())
        now += AssistiveSelectionStore.GESTURE_TTL_MS
        store.capture("later", "source.app", 1)
        assertNull(store.consumeFrozenForGesture(expired))

        val cleared = requireNotNull(store.freezeForGesture())
        store.clear()
        capture()
        assertNull(store.consumeFrozenForGesture(cleared))
    }

    @Test
    fun `TYPE_WINDOWS_CHANGED with null packageName never clears captured cross-app selection`() {
        capture()
        val token = requireNotNull(store.freezeForGesture())

        // Global TYPE_WINDOWS_CHANGED events carry packageName == null in AOSP and must not wipe selection
        assertFalse(
            handleSelectionEventMetadata(
                store = store,
                eventType = AccessibilityEvent.TYPE_WINDOWS_CHANGED,
                eventPackageName = null,
                windowId = -1,
                ownPackageName = "me.rerere.rikkihub",
                className = null,
                isFullScreen = false,
            ),
        )
        assertEquals("picked", store.current()?.text)
        assertEquals("picked", store.consumeFrozenForGesture(token)?.text)

        // TYPE_WINDOW_STATE_CHANGED with null packageName still clears defensively
        capture()
        assertFalse(
            handleSelectionEventMetadata(
                store = store,
                eventType = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
                eventPackageName = null,
                windowId = 2,
                ownPackageName = "me.rerere.rikkihub",
                className = null,
                isFullScreen = true,
            ),
        )
        assertNull(store.current())

        // TYPE_VIEW_TEXT_SELECTION_CHANGED with valid package proceeds to source extraction
        capture()
        assertTrue(
            handleSelectionEventMetadata(
                store = store,
                eventType = AccessibilityEvent.TYPE_VIEW_TEXT_SELECTION_CHANGED,
                eventPackageName = "source.app",
                windowId = 1,
                ownPackageName = "me.rerere.rikkihub",
                className = "android.widget.EditText",
                isFullScreen = false,
            ),
        )
    }

    private fun capture() = store.capture("picked", "source.app", 1)
}
