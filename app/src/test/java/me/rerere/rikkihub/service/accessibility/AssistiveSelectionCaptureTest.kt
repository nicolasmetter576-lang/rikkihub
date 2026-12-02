package me.rerere.rikkihub.service.accessibility

import android.text.InputType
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

    private fun capture() = store.capture("picked", "source.app", 1)
}
