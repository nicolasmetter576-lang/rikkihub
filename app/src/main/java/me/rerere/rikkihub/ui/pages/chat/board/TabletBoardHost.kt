package me.rerere.rikkihub.ui.pages.chat.board

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import me.rerere.rikkihub.data.board.BoardMode
import kotlin.uuid.Uuid

internal val LocalTabletBoardHost = compositionLocalOf<TabletBoardHost?> { null }

/** Owned by the window composition. The chat entry owns the board and all of its actions. */
@Stable
internal class TabletBoardHost {
    var activeConversationId by mutableStateOf<Uuid?>(null)
    var displayed by mutableStateOf(false)
    var visible by mutableStateOf(false)
    var backEnabled by mutableStateOf(false)
    var rightFocused by mutableStateOf(false)
    var onOpen: (() -> Unit)? = null
    var onClose: () -> Unit = {}

    private var attached by mutableStateOf<ChatBoard?>(null)
    private var content by mutableStateOf<(@Composable () -> Unit)?>(null)
    var mode by mutableStateOf(BoardMode.FOCUS)
        private set

    fun canLeave(): Boolean = attached?.canLeaveEditor() != false

    fun show(mode: BoardMode): Boolean {
        val board = attached ?: return false
        if (activeConversationId != board.conversationId) return false
        if (displayed) {
            if (this.mode == mode || canLeave()) this.mode = mode
            if (!visible) onOpen?.invoke()
        } else {
            val open = onOpen ?: return false
            if (!canLeave()) return true
            this.mode = mode
            open()
        }
        return true
    }

    @Composable
    fun Bind(board: ChatBoard, render: @Composable () -> Unit) {
        val current by rememberUpdatedState(render)
        if (activeConversationId != board.conversationId) return
        DisposableEffect(board) {
            attached = board
            board.tabletHost = this@TabletBoardHost
            content = { current() }
            onDispose {
                if (attached === board) {
                    attached = null
                    content = null
                }
                board.tabletHost = null
            }
        }
    }

    @Composable
    fun Content(modifier: Modifier = Modifier) {
        val board = attached ?: return
        if (!displayed || board.conversationId != activeConversationId) return
        key(board) {
            DisposableEffect(board) {
                val detent = board.detent
                val sourceId = board.view?.board?.id
                val path = board.view?.resolvedPath.orEmpty()
                board.parkSheet()
                onDispose {
                    if (!detent.isRest && sourceId == board.view?.board?.id && board.acceptsPath(path)) {
                        board.restoreSheet(detent)
                    }
                }
            }
            BackHandler(
                enabled = visible && backEnabled && board.focusMapEditingActive &&
                    board.floatPanelId == null && board.sheet == null && board.activeEntityId == null &&
                    board.activeLightbox == null,
            ) { board.mapEditorBackTrigger++ }
            Box(modifier.fillMaxSize().imePadding()) { content?.invoke() }
        }
    }
}
