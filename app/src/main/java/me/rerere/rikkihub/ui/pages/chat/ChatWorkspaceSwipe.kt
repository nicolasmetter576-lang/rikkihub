package me.rerere.rikkihub.ui.pages.chat

import kotlin.math.abs

/**
 * Gesture policy for the chat <-> bound-workspace files overlay.
 *
 * The files page is a full-screen panel that sits off the right edge:
 * - swipe from the right edge toward the left opens it
 * - swipe from left toward the right (or system back) returns to chat
 *
 * The conversation drawer lives on the left and opens by a rightward swipe from
 * the left edge or from anywhere in the chat area. The two never accept gestures
 * at the same time, otherwise their horizontal drags would fight.
 */
object ChatWorkspaceSwipe {
    const val SETTLE_FRACTION = 0.25f
    const val VELOCITY_THRESHOLD_PX = 900f
    const val CONVERSATION_SETTLE_FRACTION = 0.5f
    const val CONVERSATION_VELOCITY_THRESHOLD_DP = 400f

    enum class DrawerOwner {
        None,
        Conversation,
        Files,
    }

    fun filesGesturesEnabled(
        workspaceBound: Boolean,
        conversationDrawerOpen: Boolean,
    ): Boolean = workspaceBound && !conversationDrawerOpen

    fun conversationGesturesEnabled(filesDrawerOpen: Boolean): Boolean = !filesDrawerOpen

    fun canStartConversationDrawerDrag(
        owner: DrawerOwner,
        filesDrawerOpen: Boolean,
        previewOpen: Boolean,
        boardFocusActive: Boolean,
    ): Boolean = owner == DrawerOwner.None && !filesDrawerOpen && !previewOpen && !boardFocusActive

    fun canStartFilesDrawerDrag(
        workspaceBound: Boolean,
        owner: DrawerOwner,
        conversationDrawerOpen: Boolean,
        previewOpen: Boolean,
        boardFocusActive: Boolean,
    ): Boolean = workspaceBound && owner == DrawerOwner.None && !conversationDrawerOpen && !previewOpen && !boardFocusActive

    /**
     * Reset an open files drawer only when the bound workspace itself changes (e.g., switching
     * assistants or changing the binding), not when returning to Chat from a sub-screen like the
     * workspace file editor.
     */
    fun shouldResetFilesOpen(
        lastWorkspaceId: String?,
        currentWorkspaceId: String?,
    ): Boolean = lastWorkspaceId != currentWorkspaceId

    fun isOpenGestureOrigin(
        x: Float,
        y: Float,
        width: Float,
        height: Float,
        edgePx: Float,
        topInsetPx: Float,
        bottomInsetPx: Float,
    ): Boolean = width > 0f && x >= width - edgePx && inEdgeBand(y, height, topInsetPx, bottomInsetPx)

    /** Same strip as [isOpenGestureOrigin], on the left edge: where a swipe may open the conversation drawer. */
    fun isConversationGestureOrigin(
        x: Float,
        y: Float,
        height: Float,
        edgePx: Float,
        topInsetPx: Float,
        bottomInsetPx: Float,
    ): Boolean = x <= edgePx && inEdgeBand(y, height, topInsetPx, bottomInsetPx)

    /** Fallback chat area when the page has not published one: the band between the top bar and the input. */
    fun isInConversationSwipeBand(y: Float, height: Float, topInsetPx: Float, bottomInsetPx: Float): Boolean =
        inEdgeBand(y, height, topInsetPx, bottomInsetPx)

    /**
     * Away from the edge the drawer only takes a swipe at least twice as horizontal as vertical (within about 27° of
     * level), so a slow vertical scroll that drifts sideways stays a scroll.
     */
    fun isLevelEnoughForConversationDrawer(dx: Float, dy: Float): Boolean = abs(dx) >= 2f * abs(dy)

    /** Below the top bar and above the input. */
    private fun inEdgeBand(y: Float, height: Float, topInsetPx: Float, bottomInsetPx: Float): Boolean =
        height > 0f && y >= topInsetPx && y <= height - bottomInsetPx

    fun shouldOpenAfterDrag(
        offset: Float,
        panelWidth: Float,
        velocity: Float,
        settleFraction: Float = SETTLE_FRACTION,
        velocityThreshold: Float = VELOCITY_THRESHOLD_PX,
    ): Boolean {
        if (panelWidth <= 0f) return false
        return when {
            velocity < -velocityThreshold -> true
            velocity > velocityThreshold -> false
            else -> offset < panelWidth * (1f - settleFraction)
        }
    }

    fun shouldOpenConversationDrawerAfterDrag(
        offset: Float,
        drawerWidth: Float,
        velocity: Float,
        settleFraction: Float = CONVERSATION_SETTLE_FRACTION,
        velocityThreshold: Float,
    ): Boolean {
        if (drawerWidth <= 0f) return false
        return when {
            velocity > velocityThreshold -> true
            velocity < -velocityThreshold -> false
            else -> offset > -drawerWidth * (1f - settleFraction)
        }
    }

    enum class BackAction {
        None,
        NavigateUpInFiles,
        CloseFiles,
        CloseConversation,
    }

    fun backAction(
        filesDrawerOpen: Boolean,
        canNavigateUpInFiles: Boolean,
        conversationDrawerOpen: Boolean,
    ): BackAction = when {
        filesDrawerOpen && canNavigateUpInFiles -> BackAction.NavigateUpInFiles
        filesDrawerOpen -> BackAction.CloseFiles
        conversationDrawerOpen -> BackAction.CloseConversation
        else -> BackAction.None
    }
}
