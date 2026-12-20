package me.rerere.rikkihub.ui.pages.chat

import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import kotlin.uuid.Uuid
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.service.applyEditedMessageNodes
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.cli.CliInput
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.service.MessageQueue
import me.rerere.rikkihub.service.QueuedMessage
import me.rerere.rikkihub.ui.components.ai.TabletComposerActions
import me.rerere.rikkihub.ui.hooks.ChatInputState
import me.rerere.rikkihub.ui.pages.files.FileManagerPicks
import org.junit.Assert.*
import org.junit.Test

class TabletDraftTest {
    @Test fun differentVersionsRestoreTheirOwnInputsAndQueuesIgnoreNormalStreamAppends() = runBlocking {
        val node = MessageNode(messages = listOf(UIMessage.user("first"), UIMessage.user("second")))
        val a = Conversation(assistantId = Uuid.random(), messageNodes = listOf(node))
        val b = a.copy(messageNodes = listOf(node.copy(selectIndex = 1)))
        val draft = ChatDraft(this, a.draftOwner)
        draft.main.setMessageText("hello")
        draft.main.textContent.edit { selection = TextRange(4, 1) }
        val original = draft.main
        val queued = QueuedMessage(parts = original.getContents(), expectedBranch = a.selectedBranch)
        assertFalse(queued.matchesBranch(b))
        assertTrue(queued.matchesBranch(a.copy(messageNodes = listOf(node.copy(messages = node.messages.take(1))))))
        draft.select(b)
        assertTrue(draft.main.isEmpty())
        draft.main.setMessageText("other")
        val other = draft.main
        val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Text("answer")))
        val appended = b.updateStreamReply(b.messageNodes, reply)
        val refreshed = appended.updateStreamReply(b.messageNodes, reply.copy(parts = listOf(UIMessagePart.Text("answer 2"))))
        draft.select(refreshed)
        assertSame(other, draft.main)
        assertFalse(queued.matchesBranch(refreshed))
        assertTrue(queued.matchesBranch(a.updateStreamReply(a.messageNodes, reply)))
        assertNotEquals(b.selectedBranch, b.copy(messageNodes = listOf(node.copy(
            selectIndex = 1, messages = listOf(node.messages.first(), UIMessage.user("replacement")),
        ))).selectedBranch)
        draft.select(a)
        assertSame(original, draft.main)
        assertEquals(TextRange(4, 1), draft.main.textContent.selection)
        original.clearInput()
        draft.select(b)
        assertEquals("other", draft.main.textContent.text.toString())
    }

    @Test fun preBranchDraftFollowsTheVersionBeingEditedAndDoesNotLeakToTheCurrentSibling() = runBlocking {
        val node = MessageNode(messages = listOf(UIMessage.user("first"), UIMessage.user("second")))
        val a = Conversation(assistantId = Uuid.random(), messageNodes = listOf(node))
        val b = a.copy(messageNodes = listOf(node.copy(selectIndex = 1)))
        val old = ChatDraft(this, a.draftOwner.chat)
        old.main.setMessageText("main")
        old.ordinaryEdit.editingMessage = node.messages.last().id
        old.ordinaryEdit.setMessageText("edited")
        val legacy = JsonInstant.encodeToString(requireNotNull(old.snapshot(null)))
        val restored = ChatDraft(this, a.draftOwner.chat)
        restored.restore(JsonInstant.decodeFromString<ChatDraft.Saved>(legacy))
        restored.select(a)
        assertTrue(restored.activeInput.isEmpty())
        restored.select(b)
        assertEquals("edited", restored.activeInput.textContent.text.toString())
        restored.activeInput.clearInput()
        assertEquals("main", restored.activeInput.textContent.text.toString())
        restored.select(a)
        assertTrue(restored.main.isEmpty())
    }

    @Test fun onlyTheNewVersionCreatedByTheSubmittedEditReturnsToTheUnsentMainDraft() = runBlocking {
        val original = UIMessage.user("old")
        val node = MessageNode(messages = listOf(original, UIMessage.user("sibling")))
        val a = Conversation(assistantId = Uuid.random(), messageNodes = listOf(node))
        val sibling = a.copy(messageNodes = listOf(node.copy(selectIndex = 1)))
        val draft = ChatDraft(this, a.draftOwner)
        draft.main.setMessageText("next")
        val pending = draft.main
        val editor = draft.ordinaryEdit
        editor.editingMessage = original.id
        editor.setMessageText("replacement")
        draft.followEdit(a, sibling, original.id)
        assertEquals(a.draftOwner, draft.owner)
        val (nodes, applied) = applyEditedMessageNodes(a.messageNodes, original.id, editor.getContents(), isCli = false)
        assertTrue(applied)
        val committed = a.copy(messageNodes = nodes)
        draft.followEdit(a, committed, original.id)
        editor.clearInput()
        assertEquals(committed.draftOwner, draft.owner)
        assertSame(pending, draft.activeInput)
        draft.select(sibling)
        assertTrue(draft.activeInput.isEmpty())
        draft.select(committed)
        assertEquals("next", draft.main.textContent.text.toString())
    }

    @Test fun agyHistoryEditorKeepsTheOriginalDraftAndOnlyExposesVisibleText() = runBlocking {
        val owner = ChatDraft.Owner(Uuid.random(), Uuid.random(), 7)
        val draft = ChatDraft(this, owner)
        val original = listOf(UIMessagePart.Text("Next question"), UIMessagePart.Image("file:///draft.png"))
        draft.main.setContents(original)
        val message = Uuid.random()
        val edit = ChatDraft.HistoryEdit(Uuid.random(), "session", message, "Visible reply")
        draft.editHistory(edit)
        assertSame(edit.input, draft.activeInput)
        assertEquals(R.string.history_edit_body, draft.activeInput.agyHistoryLabel)
        assertEquals(message, draft.activeInput.editingMessage)
        assertNull(draft.activeInput.editingReasoning)
        assertEquals(listOf(UIMessagePart.Text("Visible reply")), draft.activeInput.getContents())
        draft.activeInput.setMessageText("Revised")
        draft.activeInput.savingHistoryEdit = true
        assertTrue(draft.hasContent())
        assertThrows(IllegalStateException::class.java) { draft.editHistory(edit) }
        assertEquals(original, draft.main.getContents())
        draft.activeInput.savingHistoryEdit = false
        draft.activeInput.clearInput()
        assertNull(draft.historyEdit)
        assertSame(draft.main, draft.activeInput)
        assertEquals(original, draft.activeInput.getContents())
    }

    @Test fun localAgyEditsKeepCommandLikeTextLiteralAndOrdinaryDraftSeparate() = runBlocking {
        val draft = ChatDraft(this, ChatDraft.Owner(Uuid.random(), Uuid.random(), 2))
        draft.main.setMessageText("Unsent")
        for (value in listOf("!别开门", "/restart", "  /compact", "/续写")) {
            draft.editHistory(ChatDraft.HistoryEdit(Uuid.random(), null, Uuid.random(), "body"))
            assertTrue(draft.activeInput.agyHistoryEditor)
            assertEquals(R.string.history_edit_local, draft.activeInput.agyHistoryLabel)
            draft.activeInput.setMessageText(value)
            assertEquals(listOf(UIMessagePart.Text(value)), draft.activeInput.getContents())
            draft.activeInput.clearInput()
            assertSame(draft.main, draft.activeInput)
            assertEquals("Unsent", draft.main.textContent.text.toString())
        }
    }

    @Test fun roleDraftsAndDirectAttachmentsRemainSeparate() = runBlocking {
        val draft = ChatDraft(this, ChatDraft.Owner(Uuid.random(), Uuid.random(), 0))
        val only = UIMessagePart.Image("file:///private.png")
        draft.main.messageContent = listOf(only, UIMessagePart.Image("file:///ordinary.png"))
        draft.main.targetMaterial(only, "old-runtime")
        draft.material.destination = MaterialRecipient("agent", "target", "Helper")
        draft.material.instructions = "Review material"
        draft.companion(CollaborationMode.FUSION, "editor").setMessageText("Editing")
        draft.companion(CollaborationMode.TRINE, null).setMessageText("Management")
        assertTrue(draft.companion(CollaborationMode.FUSION, "other").isEmpty())
        assertEquals("Editing", draft.companion(CollaborationMode.FUSION, "editor").textContent.text.toString())
        assertEquals("Management", draft.companion(CollaborationMode.TRINE, null).textContent.text.toString())
        assertEquals(listOf(only), draft.main.directAttachments)
        assertEquals("old-runtime", draft.main.materialTarget(only))
        assertEquals(listOf(UIMessagePart.Image("file:///ordinary.png")), draft.main.getContents())
        assertEquals(setOf("file:///private.png", "file:///ordinary.png"), draft.main.draftAttachmentFileUrls().toSet())
        assertEquals("target", draft.material.destination?.key)
        assertTrue(draft.hasContent())
    }

    @Test fun quoteFollowsReversedSelectionAndDoesNotConsumeAttachments() {
        val state = ChatInputState()
        state.setMessageText("前文🌊尾")
        state.textContent.edit { selection = TextRange(4, 1) }
        val image = UIMessagePart.Image("file:///unsent.png")
        state.messageContent = listOf(image)
        state.targetMaterial(image, "recipient")
        assertTrue(state.insertQuote("一句  \r\n/compact", cli = true))
        val inserted = "前文🌊\n> 一句  \r\n> /compact\n"
        assertEquals(inserted + "尾", state.textContent.text.toString())
        assertEquals(TextRange(inserted.length), state.textContent.selection)
        assertEquals(listOf(image), state.directAttachments)
        assertEquals(listOf(UIMessagePart.Text(inserted + "尾")), state.getContents())
        assertTrue(state.containsQuote)
        state.clearInput()
        assertFalse(state.containsQuote)
    }

    @Test fun quoteCannotChangeACommandOrAHistoricalEdit() {
        val state = ChatInputState()
        for (command in listOf(" /login", "\n/compact next", " !", "/plan")) {
            state.setMessageText(command)
            assertFalse(command, state.insertQuote("quoted", cli = true))
            assertEquals(command, state.textContent.text.toString())
        }
        state.setMessageText("original")
        state.editingMessage = Uuid.random()
        assertFalse(state.insertQuote("no", cli = false))
        assertEquals("original", state.textContent.text.toString())
    }

    @Test fun quotingCommandSyntaxRemainsTextAcrossQueueEditAndRequeue() {
        val state = ChatInputState()
        assertTrue(state.insertQuote("!example\n/plan this", cli = true))
        val queue = MessageQueue()
        queue.enqueue(QueuedMessage(parts = state.getContents(), containsQuote = state.containsQuote))
        state.clearInput()
        val first = queue.takeNext()!!
        queue.returnToFront(first)
        queue.beginEdit(first.id)
        queue.finishEdit(first.id, first.parts + UIMessagePart.Text("extra"))
        val next = queue.takeNext()!!
        assertTrue(next.containsQuote)
        assertFalse(next.literalInput)
        assertFalse(CliInput.hasCommandHead((next.parts.first() as UIMessagePart.Text).text))
        assertTrue(CliInput.promotedCommand(next.parts, listOf(UIMessagePart.Text("/plan this"))))
        assertFalse(CliInput.promotedCommand(next.parts, next.parts))
    }

    @Test fun clearedOrReplacedQuotesDoNotChangeTheNextDraftOrQueueItem() {
        val state = ChatInputState()
        state.insertQuote("first", cli = true)
        state.textContent.setTextAndPlaceCursorAtEnd("")
        assertFalse(state.containsQuote)
        state.textContent.setTextAndPlaceCursorAtEnd("second")
        assertFalse(state.containsQuote)
        state.insertQuote("updated", cli = true)
        state.appendText("further text")
        assertTrue(state.containsQuote)
        val queue = MessageQueue()
        val item = QueuedMessage(parts = state.getContents(), containsQuote = state.containsQuote)
        queue.enqueue(item)
        queue.beginEdit(item.id)
        queue.finishEdit(item.id)
        assertTrue(queue.peekNext()!!.containsQuote)
        queue.beginEdit(item.id)
        queue.finishEdit(item.id, listOf(UIMessagePart.Text("new draft")))
        assertFalse(queue.takeNext()!!.containsQuote)
        state.setMessageText("> separate shortcut")
        assertFalse(state.containsQuote)
    }

    @Test fun onlyOnePickerResultCanBeAcceptedAndCancellationIsIsolated() = runBlocking {
        val requests = FileManagerPicks.Requests<String>()
        val old = requests.open()
        val current = requests.open()
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { requests.await(current) }
        assertNull(requests.take(old))
        assertFalse(requests.put(old, "stale"))
        assertTrue(requests.put(current, "first"))
        assertFalse(requests.put(current, "second"))
        assertEquals("first", waiting.await())
        assertFalse(requests.put(current, "duplicate"))
        assertNull(requests.await(current))
    }

    @Test fun actionsUseThePhysicalRightAndRespectWidthsWithRecordingAndStop() {
        for (direction in LayoutDirection.entries) {
            for (sizes in listOf(
                intArrayOf(48,48,48,48,48,48,36,38),
                intArrayOf(48,48,48,48,48,38,38),
                intArrayOf(48,48,48,48,48,48,127),
                intArrayOf(48,48,48,48,48,38),
            )) {
                for (width in listOf(sizes.sum(), 517, 899)) {
                    val positions = IntArray(sizes.size)
                    with(TabletComposerActions) { Density(1f).arrange(width, sizes, direction, positions) }
                    assertEquals(width, positions.last() + sizes.last())
                    assertTrue(positions.first() >= 0)
                    for (i in 1..sizes.lastIndex) {
                        val gap = positions[i] - positions[i-1] - sizes[i-1]
                        assertTrue("$direction at $width gap #$i", gap in 0..14)
                        if (width > 500 && sizes[i] <= 48) {
                            assertEquals(50, gap + (sizes[i] + sizes[i-1]) / 2)
                        }
                    }
                }
            }
        }
    }
}
