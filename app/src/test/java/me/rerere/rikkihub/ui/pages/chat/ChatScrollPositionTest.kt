package me.rerere.rikkihub.ui.pages.chat

import androidx.compose.foundation.lazy.LazyListState
import kotlin.uuid.Uuid
import kotlinx.coroutines.runBlocking
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatScrollPositionTest {
    @Test
    fun mainBranchAtBottomClearsAnchorKeepsInMemoryAndSkipsEmptySnapshot() = runBlocking {
        val owner = ChatDraft.Owner(Uuid.random(), Uuid.random(), 1L, "")
        val draft = ChatDraft(this, owner)
        val midNode = Uuid.random()
        val midMsg = Uuid.random()
        val lastNode = Uuid.random()
        val lastMsg = Uuid.random()

        draft.savePosition("main/", 5, ChatDraft.Position(midNode, midMsg, 120, atBottom = false))
        assertEquals(5 to 120, draft.anchors["main/"])
        assertTrue(draft.hasContent())
        assertNotNull(draft.snapshot(null))

        draft.savePosition("main/", 24, ChatDraft.Position(lastNode, lastMsg, 0, atBottom = true))

        assertNull("贴底暂停应清除旧 anchors[\"main/\"]", draft.anchors["main/"])
        assertEquals(true, draft.positions["main/"]?.atBottom)
        assertFalse("仅主干贴底且无草稿内容时 hasContent 应为 false", draft.hasContent())
        assertNull("仅主干贴底且无草稿内容时 snapshot 应为 null（不写空盘）", draft.snapshot(null))
    }

    @Test
    fun mainBranchAtBottomWithUnsentTextOmitsStaleAnchorAndMainPositionOnDisk() = runBlocking {
        val owner = ChatDraft.Owner(Uuid.random(), Uuid.random(), 2L, "")
        val draft = ChatDraft(this, owner)
        val lastNode = Uuid.random()
        val lastMsg = Uuid.random()

        draft.main.setMessageText("未发内容")
        draft.savePosition("main/", 24, ChatDraft.Position(lastNode, lastMsg, 0, atBottom = true))

        val saved = requireNotNull(draft.snapshot(null))
        assertNull("带草稿贴底落盘不得保留 anchors[\"main/\"]", saved.anchors["main/"])
        assertNull("带草稿贴底落盘不得保留 positions[\"main/\"]", saved.positions["main/"])

        val encoded = JsonInstant.encodeToString(saved)
        val decoded = JsonInstant.decodeFromString<ChatDraft.Saved>(encoded)
        val restored = ChatDraft(this, owner)
        restored.restore(decoded)

        assertEquals("未发内容", restored.main.textContent.text.toString())
        assertNull(restored.anchors["main/"])
        assertNull(restored.positions["main/"])
    }

    @Test
    fun nonMainBranchAtBottomPersistsAcrossRestartAndForkMovesAtBottom() = runBlocking {
        val node = MessageNode(messages = listOf(UIMessage.user("v1"), UIMessage.user("v2")))
        val mainConv = Conversation(assistantId = Uuid.random(), messageNodes = listOf(node))
        val altConv = mainConv.copy(messageNodes = listOf(node.copy(selectIndex = 1)))
        val altKey = "main/${altConv.replyPathKey}"

        val draft = ChatDraft(this, altConv.draftOwner)
        draft.savePosition(altKey, 0, ChatDraft.Position(node.id, node.messages[1].id, 18, atBottom = false))
        draft.savePosition(altKey, 0, ChatDraft.Position(node.id, node.messages[1].id, 0, atBottom = true))

        assertNull("非主干分支贴底也应清除旧 anchors", draft.anchors[altKey])
        assertEquals(true, draft.positions[altKey]?.atBottom)
        val saved = requireNotNull(draft.snapshot(null))
        assertNull(saved.anchors[altKey])
        assertEquals(true, saved.positions[altKey]?.atBottom)

        // 主干贴底发生分叉迁移：新分支应继承 atBottom = true 且不携带脏 anchors
        val forkNode = MessageNode(messages = listOf(UIMessage.user("root")))
        val beforeFork = Conversation(assistantId = Uuid.random(), messageNodes = listOf(forkNode))
        val forkDraft = ChatDraft(this, beforeFork.draftOwner)
        forkDraft.displayed = beforeFork
        forkDraft.savePosition("main/", 0, ChatDraft.Position(forkNode.id, forkNode.currentMessage.id, 0, atBottom = true))

        val forkedNode = forkNode.copy(messages = forkNode.messages + UIMessage.user("root-v2"), selectIndex = 1)
        val afterFork = beforeFork.copy(
            messageNodes = listOf(forkedNode),
            replyAnchorIds = setOf(forkNode.id),
        )
        val originalMovedPath = beforeFork.copy(replyAnchorIds = setOf(forkNode.id)).replyPathKey
        forkDraft.select(afterFork)

        assertNull(forkDraft.anchors["main/$originalMovedPath"])
        assertEquals(true, forkDraft.positions["main/$originalMovedPath"]?.atBottom)
    }

    @Test
    fun legacyDraftAnchorRoundTripRemainsCompatibleAndSelfHealsOnBottomPause() = runBlocking {
        val owner = ChatDraft.Owner(Uuid.random(), Uuid.random(), 3L, "")
        val legacySaved = ChatDraft.Saved(
            owner = owner,
            input = null,
            blank = null,
            anchors = mapOf("main/" to (3 to 42)),
            positions = emptyMap(),
        )
        val encoded = JsonInstant.encodeToString(legacySaved)
        val decoded = JsonInstant.decodeFromString<ChatDraft.Saved>(encoded)
        val draft = ChatDraft(this, owner)
        draft.restore(decoded)

        assertEquals(3 to 42, draft.anchors["main/"])
        assertTrue(draft.positions.isEmpty())

        draft.savePosition("main/", 10, ChatDraft.Position(Uuid.random(), Uuid.random(), 0, atBottom = true))
        assertNull("旧版残留 anchors[\"main/\"] 在首次贴底暂停后应自动清除", draft.anchors["main/"])
        assertNull(draft.snapshot(null))
    }

    @Test
    fun ordinaryResumeWithReplyAnchorsDoesNotJumpBackToForkPoint() {
        val nodes = List(10) { idx -> MessageNode(messages = listOf(UIMessage.user("msg-$idx"))) }
        val replyAnchors = setOf(nodes[5].id)

        assertEquals(
            ChatResumeAction.ScrollToBottom,
            resolveChatResumeAction(
                position = null,
                anchor = null,
                nodes = nodes,
                replyAnchorIds = replyAnchors,
                branchSwitched = false,
                chatListInitialized = true,
                nodeId = null,
                loading = false,
            ),
        )

        assertEquals(
            ChatResumeAction.JumpToIndex(3),
            resolveChatResumeAction(
                position = null,
                anchor = null,
                nodes = nodes,
                replyAnchorIds = replyAnchors,
                branchSwitched = false,
                chatListInitialized = true,
                nodeId = nodes[3].id,
                loading = false,
            ),
        )

        assertEquals(
            ChatResumeAction.JumpToIndex(5),
            resolveChatResumeAction(
                position = null,
                anchor = null,
                nodes = nodes,
                replyAnchorIds = replyAnchors,
                branchSwitched = true,
                chatListInitialized = true,
                nodeId = null,
                loading = false,
            ),
        )

        val bottomPos = ChatDraft.Position(nodes.last().id, nodes.last().currentMessage.id, 0, atBottom = true)
        assertEquals(
            ChatResumeAction.ScrollToBottom,
            resolveChatResumeAction(
                position = bottomPos,
                anchor = 2 to 100,
                nodes = nodes,
                replyAnchorIds = replyAnchors,
                branchSwitched = true,
                chatListInitialized = true,
                nodeId = nodes[3].id,
                loading = false,
            ),
        )

        assertEquals(
            ChatResumeAction.None,
            resolveChatResumeAction(
                position = null,
                anchor = null,
                nodes = nodes,
                replyAnchorIds = replyAnchors,
                branchSwitched = false,
                chatListInitialized = false,
                nodeId = null,
                loading = false,
            ),
        )

        assertEquals(
            ChatResumeAction.None,
            resolveChatResumeAction(
                position = bottomPos,
                anchor = null,
                nodes = emptyList(),
                replyAnchorIds = replyAnchors,
                branchSwitched = false,
                chatListInitialized = true,
                nodeId = null,
                loading = false,
            ),
        )
    }

    @Test
    fun resumeActionUsesLiveLoadingFlagForTextAnchorRestore() {
        val nodes = List(8) { idx -> MessageNode(messages = listOf(UIMessage.user("paragraph-$idx"))) }
        val target = nodes[4]
        val textAnchor = ChatDraft.TextAnchor(
            part = 0,
            paragraph = 0,
            sourceHash = 123,
            textHash = 456,
            length = 20,
            lineStart = 0,
            fraction = 0.25f,
            viewportWidth = 1080,
            width = 1000,
            height = 400,
            fontScale = 1f,
            density = 3f,
        )
        val pos = ChatDraft.Position(target.id, target.currentMessage.id, 88, atBottom = false, text = textAnchor)

        assertEquals(
            ChatResumeAction.RestorePosition(index = 4, offset = 88, restoreTextAnchor = true),
            resolveChatResumeAction(
                position = pos,
                anchor = null,
                nodes = nodes,
                replyAnchorIds = emptySet(),
                branchSwitched = false,
                chatListInitialized = true,
                nodeId = null,
                loading = false,
            ),
        )

        assertEquals(
            ChatResumeAction.RestorePosition(index = 4, offset = 88, restoreTextAnchor = false),
            resolveChatResumeAction(
                position = pos,
                anchor = null,
                nodes = nodes,
                replyAnchorIds = emptySet(),
                branchSwitched = false,
                chatListInitialized = true,
                nodeId = null,
                loading = true,
            ),
        )

        val mismatchedVersionPos = pos.copy(message = Uuid.random())
        assertEquals(
            ChatResumeAction.RestorePosition(index = 4, offset = 88, restoreTextAnchor = false),
            resolveChatResumeAction(
                position = mismatchedVersionPos,
                anchor = null,
                nodes = nodes,
                replyAnchorIds = emptySet(),
                branchSwitched = false,
                chatListInitialized = true,
                nodeId = null,
                loading = false,
            ),
        )
    }

    @Test
    fun isAtChatBottomCoversAfterContentPaddingDeadZone() {
        // 48.dp afterContentPadding dead zone: canScrollForward=true yet last item (ScrollBottomKey) is fully visible.
        assertTrue(
            isAtChatBottom(
                canScrollForward = true,
                totalItemsCount = 26,
                lastVisibleIndex = 25,
                lastVisibleBottom = 1880,
                viewportEndOffset = 1920,
            ),
        )
        assertTrue(
            isAtChatBottom(
                canScrollForward = true,
                totalItemsCount = 26,
                lastVisibleIndex = 25,
                lastVisibleBottom = 1920,
                viewportEndOffset = 1920,
            ),
        )
        assertFalse(
            isAtChatBottom(
                canScrollForward = true,
                totalItemsCount = 26,
                lastVisibleIndex = 25,
                lastVisibleBottom = 1921,
                viewportEndOffset = 1920,
            ),
        )
        assertFalse(
            isAtChatBottom(
                canScrollForward = true,
                totalItemsCount = 26,
                lastVisibleIndex = 24,
                lastVisibleBottom = 1800,
                viewportEndOffset = 1920,
            ),
        )
        assertTrue(
            isAtChatBottom(
                canScrollForward = false,
                totalItemsCount = 26,
                lastVisibleIndex = 25,
                lastVisibleBottom = 1950,
                viewportEndOffset = 1920,
            ),
        )
        assertFalse(
            isAtChatBottom(
                canScrollForward = false,
                totalItemsCount = 0,
                lastVisibleIndex = -1,
                lastVisibleBottom = 0,
                viewportEndOffset = 1920,
            ),
        )
    }

    @Test
    fun chatReadingPositionStateMachineCoversTokensSelectionAndSettleMinItems() {
        var now = 1_000L
        val state = LazyListState()
        val reading = ChatReadingPosition(state, clockMs = { now })

        val midNode = Uuid.random()
        val midMsg = Uuid.random()
        val anchor = ChatDraft.TextAnchor(0, 0, 1, 2, 10, 0, 0.5f, 1080, 1000, 200, 1f, 3f)
        val savedMid = ChatDraft.Position(midNode, midMsg, 64, atBottom = false, text = anchor)
        reading.restore(2, savedMid)

        now = 1_250L
        reading.requestScrollToBottom(targetIndex = 25, minItems = 22)
        assertTrue(reading.pinnedToBottom)
        assertTrue(reading.settlingToBottom)
        assertEquals(22, reading.settleMinItems)
        assertEquals(1_250L, reading.lastSettleActivityMs)
        assertEquals(1, reading.bottomSettleToken)
        assertEquals(0, reading.bottomReleaseToken)

        // requestScrollToBottom must clear old mid-thread TextAnchor
        val currentMid = ChatDraft.Position(midNode, midMsg, 64, atBottom = false)
        assertEquals(currentMid, reading.saved(currentMid))

        // cancel() must preserve pinnedToBottom (so preview/steward return can resume)
        reading.cancel()
        assertTrue(reading.pinnedToBottom)

        now = 1_600L
        reading.touchSettleActivity()
        assertEquals(1_600L, reading.lastSettleActivityMs)

        reading.finishBottomSettle()
        assertFalse(reading.settlingToBottom)
        assertEquals(0, reading.settleMinItems)
        assertTrue(reading.pinnedToBottom)

        now = 2_000L
        reading.armBottomSettle(minItems = 30)
        assertTrue(reading.settlingToBottom)
        assertEquals(30, reading.settleMinItems)
        assertEquals(2, reading.bottomSettleToken)
        reading.armBottomSettle(minItems = 10)
        assertEquals("armBottomSettle 应保留较大的 settleMinItems", 30, reading.settleMinItems)
        assertEquals(3, reading.bottomSettleToken)

        // suppressCurrentLayout = false must NOT increment bottomReleaseToken
        reading.releaseBottomPin(suppressCurrentLayout = false)
        assertFalse(reading.pinnedToBottom)
        assertFalse(reading.settlingToBottom)
        assertEquals(0, reading.settleMinItems)
        assertEquals(0, reading.bottomReleaseToken)

        // suppressCurrentLayout = true MUST increment bottomReleaseToken
        reading.releaseBottomPin(suppressCurrentLayout = true)
        assertEquals(1, reading.bottomReleaseToken)

        // Text selection token idempotency, nested tokens, and foreign token safety
        reading.syncPinned(true)
        val tokenA = Any()
        val tokenB = Any()
        val foreignToken = Any()
        reading.setTextSelectionActive(tokenA, true)
        reading.setTextSelectionActive(tokenA, true)
        assertTrue(reading.hasTextSelection)
        assertFalse(reading.pinnedToBottom)
        assertEquals(1, reading.bottomReleaseToken)

        // While text selection is active, armBottomSettle must be blocked
        reading.armBottomSettle(minItems = 15)
        assertFalse(reading.settlingToBottom)
        assertFalse(reading.pinnedToBottom)

        reading.setTextSelectionActive(tokenB, true)
        reading.setTextSelectionActive(foreignToken, false)
        assertTrue(reading.hasTextSelection)

        reading.setTextSelectionActive(tokenA, false)
        assertTrue(reading.hasTextSelection)

        reading.setTextSelectionActive(tokenB, false)
        assertFalse(reading.hasTextSelection)

        reading.armBottomSettle(minItems = 5)
        assertTrue(reading.settlingToBottom)
        assertTrue(reading.pinnedToBottom)
    }
}
