package me.rerere.rikkihub.ui.pages.extensions.workspace

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.saveable.SaverScope
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange

/** A location can outlive a pane. It owns neither an editor nor a copy of its text. */
internal class WorkspaceEditorPosition {
    internal var source: String? = null
    internal var revision: String? = null
    internal var selection = TextRange.Zero
    internal var lineStart = 0
    internal var fraction = 0f
    internal var placed = false
    @Volatile internal var generation = 0L

    internal fun reset() {
        revision = null
        source = null
        lineStart = 0
        fraction = 0f
        selection = TextRange.Zero
        placed = false
        generation++
    }
}

/** The host is composition-scoped. Only [position] may be kept when changing documents. */
internal class WorkspaceEditorHost(val position: WorkspaceEditorPosition = WorkspaceEditorPosition()) {
    var visible by mutableStateOf(true)
    var backEnabled by mutableStateOf(true)
    var expectedSource: String? = null
    var source: String? by mutableStateOf(null)
    var sourceChanged by mutableStateOf(false)
    var onSourceChanged: (String, String) -> Unit = { _, _ -> }
    var onExit: () -> Unit = {}
    var onOpenFile: (String) -> Unit = {}
    var onCompare: (Boolean) -> Unit = {}
    var onQuote by mutableStateOf<(String) -> Unit>({})
    internal var pending: (() -> Boolean)? = null
    val needsRecovery get() = pending?.invoke() == true
    internal var saveAll: (suspend () -> Boolean)? = null
    internal var selectionTarget: (suspend () -> WorkspaceReplyTarget?)? = null

    suspend fun flush(): Boolean = saveAll?.invoke() == true
    suspend fun prepare(): WorkspaceReplyTarget? = selectionTarget?.invoke()
}

internal class WorkspaceReplyTarget(
    val name: String,
    val selection: String,
    private val commit: suspend (String, Boolean, () -> Boolean) -> Boolean,
) {
    suspend fun apply(text: String, replace: Boolean, valid: () -> Boolean): Boolean = commit(text, replace, valid)
}

/** Only digests and ranges live here. The native editor remains the sole undo/redo stack. */
internal class WorkspaceReplyHistory {
    private class Change(val before: String, val after: String, val removed: IntRange, val inserted: IntRange)
    private val changes = mutableListOf<Change>()

    fun record(before: String, after: String, removed: IntRange, inserted: IntRange) {
        changes += Change(workspaceEditorDraftFingerprint(before), workspaceEditorDraftFingerprint(after), removed, inserted)
    }

    fun clear() = changes.clear()

    fun step(
        state: TextFieldState,
        redo: Boolean,
        submit: (candidate: String, range: IntRange, publish: () -> Unit) -> Unit,
    ) {
        if (if (redo) !state.undoState.canRedo else !state.undoState.canUndo) return
        fun advance(field: TextFieldState) {
            if (redo) field.undoState.redo() else field.undoState.undo()
        }
        if (changes.isEmpty()) return advance(state)
        val current = workspaceEditorDraftFingerprint(state.text)
        val candidates = changes.filter { current == if (redo) it.before else it.after }
        if (candidates.isEmpty()) return advance(state)
        // Ask Compose what this step does without advancing the live field or notifying the IME.
        val next = with(TextFieldState.Saver) {
            val snapshot = checkNotNull(SaverScope { true }.save(state))
            val preview = checkNotNull(restore(snapshot))
            advance(preview)
            preview.text.toString()
        }
        val digest = workspaceEditorDraftFingerprint(next)
        val change = candidates.lastOrNull { digest == if (redo) it.after else it.before } ?: return advance(state)
        submit(next, if (redo) change.removed else change.inserted) { advance(state) }
    }
}
