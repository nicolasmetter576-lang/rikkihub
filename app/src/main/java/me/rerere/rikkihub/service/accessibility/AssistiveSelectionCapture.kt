package me.rerere.rikkihub.service.accessibility

import android.text.InputType
import me.rerere.rikkihub.ui.floating.assistive.AssistiveSelectionStore

internal fun isPasswordInput(inputType: Int): Boolean {
    val variation = inputType and InputType.TYPE_MASK_VARIATION
    return when (inputType and InputType.TYPE_MASK_CLASS) {
        InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        else -> false
    }
}

internal fun selectedText(text: CharSequence?, hint: CharSequence?, from: Int, to: Int): String? {
    if (text == null || (hint != null && text.toString().contentEquals(hint))) return null
    val start = minOf(from, to)
    val end = maxOf(from, to)
    if (start < 0 || end > text.length || start == end) return null
    return text.subSequence(start, end).toString().takeIf { it.isNotBlank() }
}

internal fun AssistiveSelectionStore.clearIfPrivate(locked: Boolean, sensitive: Boolean): Boolean {
    if (!locked && !sensitive) return false
    clear()
    return true
}
