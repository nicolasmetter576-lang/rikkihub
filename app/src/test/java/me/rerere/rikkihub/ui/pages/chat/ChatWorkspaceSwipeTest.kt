package me.rerere.rikkihub.ui.pages.chat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatWorkspaceSwipeTest {
    @Test
    fun filesGesturesNeedBoundWorkspaceAndClosedConversationDrawer() {
        assertTrue(
            ChatWorkspaceSwipe.filesGesturesEnabled(
                workspaceBound = true,
                conversationDrawerOpen = false,
            )
        )
        assertFalse(
            ChatWorkspaceSwipe.filesGesturesEnabled(
                workspaceBound = false,
                conversationDrawerOpen = false,
            )
        )
        assertFalse(
            ChatWorkspaceSwipe.filesGesturesEnabled(
                workspaceBound = true,
                conversationDrawerOpen = true,
            )
        )
    }

    @Test
    fun conversationGesturesDisabledWhileFilesOpen() {
        assertTrue(ChatWorkspaceSwipe.conversationGesturesEnabled(filesDrawerOpen = false))
        assertFalse(ChatWorkspaceSwipe.conversationGesturesEnabled(filesDrawerOpen = true))
    }

    @Test
    fun filesDrawerOnlyResetsWhenWorkspaceBindingChanges() {
        assertFalse(ChatWorkspaceSwipe.shouldResetFilesOpen("ws-1", "ws-1"))
        assertFalse(ChatWorkspaceSwipe.shouldResetFilesOpen(null, null))
        assertTrue(ChatWorkspaceSwipe.shouldResetFilesOpen("ws-1", "ws-2"))
        assertTrue(ChatWorkspaceSwipe.shouldResetFilesOpen("ws-1", null))
        assertTrue(ChatWorkspaceSwipe.shouldResetFilesOpen(null, "ws-1"))
    }

    @Test
    fun backPrefersFilesNavigationThenFilesCloseThenConversationClose() {
        assertEquals(
            ChatWorkspaceSwipe.BackAction.NavigateUpInFiles,
            ChatWorkspaceSwipe.backAction(
                filesDrawerOpen = true,
                canNavigateUpInFiles = true,
                conversationDrawerOpen = true,
            ),
        )
        assertEquals(
            ChatWorkspaceSwipe.BackAction.CloseFiles,
            ChatWorkspaceSwipe.backAction(
                filesDrawerOpen = true,
                canNavigateUpInFiles = false,
                conversationDrawerOpen = true,
            ),
        )
        assertEquals(
            ChatWorkspaceSwipe.BackAction.CloseConversation,
            ChatWorkspaceSwipe.backAction(
                filesDrawerOpen = false,
                canNavigateUpInFiles = false,
                conversationDrawerOpen = true,
            ),
        )
        assertEquals(
            ChatWorkspaceSwipe.BackAction.None,
            ChatWorkspaceSwipe.backAction(
                filesDrawerOpen = false,
                canNavigateUpInFiles = false,
                conversationDrawerOpen = false,
            ),
        )
    }

    @Test
    fun conversationGestureOnlyStartsOnLeftEdgeBetweenTopBarAndInput() {
        fun origin(x: Float, y: Float) = ChatWorkspaceSwipe.isConversationGestureOrigin(
            x = x,
            y = y,
            height = 800f,
            edgePx = 24f,
            topInsetPx = 56f,
            bottomInsetPx = 96f,
        )
        assertTrue(origin(x = 10f, y = 400f))
        assertFalse(origin(x = 500f, y = 400f))
        assertFalse(origin(x = 990f, y = 400f))
        assertFalse(origin(x = 10f, y = 20f))
        assertFalse(origin(x = 10f, y = 750f))
    }

    @Test
    fun openGestureOnlyStartsOnRightEdgeBetweenTopBarAndInput() {
        assertTrue(
            ChatWorkspaceSwipe.isOpenGestureOrigin(
                x = 990f,
                y = 400f,
                width = 1000f,
                height = 800f,
                edgePx = 24f,
                topInsetPx = 56f,
                bottomInsetPx = 96f,
            )
        )
        assertFalse(
            ChatWorkspaceSwipe.isOpenGestureOrigin(
                x = 500f,
                y = 400f,
                width = 1000f,
                height = 800f,
                edgePx = 24f,
                topInsetPx = 56f,
                bottomInsetPx = 96f,
            )
        )
        assertFalse(
            ChatWorkspaceSwipe.isOpenGestureOrigin(
                x = 990f,
                y = 20f,
                width = 1000f,
                height = 800f,
                edgePx = 24f,
                topInsetPx = 56f,
                bottomInsetPx = 96f,
            )
        )
        assertFalse(
            ChatWorkspaceSwipe.isOpenGestureOrigin(
                x = 990f,
                y = 750f,
                width = 1000f,
                height = 800f,
                edgePx = 24f,
                topInsetPx = 56f,
                bottomInsetPx = 96f,
            )
        )
    }

    @Test
    fun settleUsesVelocityThenPosition() {
        val width = 1000f
        assertTrue(
            ChatWorkspaceSwipe.shouldOpenAfterDrag(
                offset = 800f,
                panelWidth = width,
                velocity = -1000f,
            )
        )
        assertFalse(
            ChatWorkspaceSwipe.shouldOpenAfterDrag(
                offset = 100f,
                panelWidth = width,
                velocity = 1000f,
            )
        )
        assertTrue(
            ChatWorkspaceSwipe.shouldOpenAfterDrag(
                offset = 700f,
                panelWidth = width,
                velocity = 0f,
            )
        )
        assertFalse(
            ChatWorkspaceSwipe.shouldOpenAfterDrag(
                offset = 800f,
                panelWidth = width,
                velocity = 0f,
            )
        )
        assertFalse(
            ChatWorkspaceSwipe.shouldOpenAfterDrag(
                offset = 0f,
                panelWidth = 0f,
                velocity = -1000f,
            )
        )
    }

    @Test
    fun conversationDrawerSettleUsesVelocityThenMidpoint() {
        val width = 900f
        val threshold = 1200f
        assertTrue(
            ChatWorkspaceSwipe.shouldOpenConversationDrawerAfterDrag(
                offset = -800f,
                drawerWidth = width,
                velocity = 1300f,
                velocityThreshold = threshold,
            )
        )
        assertFalse(
            ChatWorkspaceSwipe.shouldOpenConversationDrawerAfterDrag(
                offset = -100f,
                drawerWidth = width,
                velocity = -1300f,
                velocityThreshold = threshold,
            )
        )
        assertTrue(
            ChatWorkspaceSwipe.shouldOpenConversationDrawerAfterDrag(
                offset = -400f,
                drawerWidth = width,
                velocity = 0f,
                velocityThreshold = threshold,
            )
        )
        assertFalse(
            ChatWorkspaceSwipe.shouldOpenConversationDrawerAfterDrag(
                offset = -500f,
                drawerWidth = width,
                velocity = 0f,
                velocityThreshold = threshold,
            )
        )
        assertFalse(
            ChatWorkspaceSwipe.shouldOpenConversationDrawerAfterDrag(
                offset = 0f,
                drawerWidth = 0f,
                velocity = 1500f,
                velocityThreshold = threshold,
            )
        )
    }

    @Test
    fun dragAdmissionRespectsOwnershipPreviewAndBoardFocus() {
        assertTrue(
            ChatWorkspaceSwipe.canStartConversationDrawerDrag(
                owner = ChatWorkspaceSwipe.DrawerOwner.None,
                filesDrawerOpen = false,
                previewOpen = false,
                boardFocusActive = false,
            )
        )
        assertFalse(
            ChatWorkspaceSwipe.canStartConversationDrawerDrag(
                owner = ChatWorkspaceSwipe.DrawerOwner.Files,
                filesDrawerOpen = false,
                previewOpen = false,
                boardFocusActive = false,
            )
        )
        assertFalse(
            ChatWorkspaceSwipe.canStartConversationDrawerDrag(
                owner = ChatWorkspaceSwipe.DrawerOwner.None,
                filesDrawerOpen = false,
                previewOpen = false,
                boardFocusActive = true,
            )
        )
        assertTrue(
            ChatWorkspaceSwipe.canStartFilesDrawerDrag(
                workspaceBound = true,
                owner = ChatWorkspaceSwipe.DrawerOwner.None,
                conversationDrawerOpen = false,
                previewOpen = false,
                boardFocusActive = false,
            )
        )
        assertFalse(
            ChatWorkspaceSwipe.canStartFilesDrawerDrag(
                workspaceBound = true,
                owner = ChatWorkspaceSwipe.DrawerOwner.Conversation,
                conversationDrawerOpen = false,
                previewOpen = false,
                boardFocusActive = false,
            )
        )
        assertFalse(
            ChatWorkspaceSwipe.canStartFilesDrawerDrag(
                workspaceBound = true,
                owner = ChatWorkspaceSwipe.DrawerOwner.None,
                conversationDrawerOpen = false,
                previewOpen = false,
                boardFocusActive = true,
            )
        )
    }

    @Test
    fun coordinatorArbitratesSingleOwnerUntilReleased() {
        val coordinator = ChatDrawerCoordinator()
        assertEquals(ChatWorkspaceSwipe.DrawerOwner.None, coordinator.activeOwner)
        assertTrue(coordinator.tryClaim(ChatWorkspaceSwipe.DrawerOwner.Conversation))
        assertFalse(coordinator.tryClaim(ChatWorkspaceSwipe.DrawerOwner.Files))
        // Wrong owner cannot release another owner's claim.
        coordinator.release(ChatWorkspaceSwipe.DrawerOwner.Files)
        assertEquals(ChatWorkspaceSwipe.DrawerOwner.Conversation, coordinator.activeOwner)
        coordinator.release(ChatWorkspaceSwipe.DrawerOwner.Conversation)
        assertEquals(ChatWorkspaceSwipe.DrawerOwner.None, coordinator.activeOwner)
        assertTrue(coordinator.tryClaim(ChatWorkspaceSwipe.DrawerOwner.Files))
        assertEquals(ChatWorkspaceSwipe.DrawerOwner.Files, coordinator.activeOwner)
    }

    @Test
    fun conversationDrawerTakesOnlySwipesTwiceAsHorizontalAsVerticalAwayFromTheEdge() {
        assertTrue("level", ChatWorkspaceSwipe.isLevelEnoughForConversationDrawer(30f, 0f))
        assertTrue("exactly 2:1", ChatWorkspaceSwipe.isLevelEnoughForConversationDrawer(30f, 15f))
        assertTrue("2:1 upward", ChatWorkspaceSwipe.isLevelEnoughForConversationDrawer(30f, -15f))
        assertFalse("just past 2:1", ChatWorkspaceSwipe.isLevelEnoughForConversationDrawer(30f, 15.5f))
        assertFalse("45 degrees", ChatWorkspaceSwipe.isLevelEnoughForConversationDrawer(30f, 30f))
        assertFalse("mostly vertical", ChatWorkspaceSwipe.isLevelEnoughForConversationDrawer(10f, 40f))
    }

    @Test
    fun conversationSwipeBandSitsBetweenTheBars() {
        assertFalse("top bar", ChatWorkspaceSwipe.isInConversationSwipeBand(40f, 1000f, topInsetPx = 56f, bottomInsetPx = 96f))
        assertTrue("chat", ChatWorkspaceSwipe.isInConversationSwipeBand(500f, 1000f, topInsetPx = 56f, bottomInsetPx = 96f))
        assertTrue("last row of the chat", ChatWorkspaceSwipe.isInConversationSwipeBand(904f, 1000f, topInsetPx = 56f, bottomInsetPx = 96f))
        assertFalse("input", ChatWorkspaceSwipe.isInConversationSwipeBand(950f, 1000f, topInsetPx = 56f, bottomInsetPx = 96f))
        assertFalse("not measured yet", ChatWorkspaceSwipe.isInConversationSwipeBand(500f, 0f, topInsetPx = 56f, bottomInsetPx = 96f))
    }

    @Test
    fun boardMessageParsesCloseType() {
        assertEquals(
            me.rerere.rikkihub.ui.pages.chat.board.BoardMessage.Close,
            me.rerere.rikkihub.ui.pages.chat.board.BoardMessage.parse("""{"type":"close"}"""),
        )
    }
}
