package me.rerere.rikkihub.data.freehand

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContext
import me.rerere.ai.util.HttpException
import me.rerere.rikkihub.data.freehand.ContextDisplay.Kind
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.insertContextCheckpoint
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.service.ContextPolicy
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.uuid.Uuid

class ContextDisplayTest {
    @get:Rule val tmp = TemporaryFolder()
    private val assistant = Assistant()
    private val question = UIMessage.user("original question")
    private val first = UIMessagePart.Tool("repeat", "read", "{}", listOf(UIMessagePart.Text("first result")))
    private val second = first.copy(output = listOf(UIMessagePart.Text("second result")))
    private val reasoning = UIMessagePart.Reasoning("private thought", metadata = buildJsonObject { put("signature", "private") })
    private val reply = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
        reasoning, first, UIMessagePart.Text("then"), second, UIMessagePart.Text("answer"),
    ))
    private val task = UIMessage.user("current")
    private val source = listOf(question, reply, task)
    private val chat = Conversation(assistantId = assistant.id, messageNodes = source.map { it.toMessageNode() })
    private fun managed(conversation: Conversation = chat, owner: Assistant = assistant) =
        ManagedContext(tmp.root, conversation, owner, ContextPolicy())
    private fun edit(vararg messages: UIMessage) = FreehandTranscript.Edit(
        messages.toList(), 0, 0, 0, FreehandEditLoaded(0, 0, 0, 0),
    )

    @Test fun unchangedAndReorderedEntriesDoNotMoveTheOriginalMessages() {
        assertTrue(contextDisplay(source, source, source).isEmpty)
        val split = listOf(reply.copy(parts = reply.parts.drop(2)), question, reply.copy(parts = reply.parts.take(2)), task)
        assertTrue(contextDisplay(source, source, split).isEmpty)
    }

    @Test fun displayOnlyContainsReplacementsAndAnchoredNotes() {
        val intro = UIMessage.assistant("intro")
        val note = UIMessage.user("note")
        val shorter = question.copy(parts = listOf(UIMessagePart.Text("short")))
        val changed = second.copy(output = listOf(UIMessagePart.Text("result")))
        val step = reply.copy(parts = listOf(changed, reply.parts.last()))
        val result = contextDisplay(source, source, listOf(intro, step, note, shorter, task),
            listOf(listOf(null), listOf(3, 4), listOf(null), listOf(0), listOf(0)))
        assertEquals(listOf(null, reply.id.toString()), result.notes.map { it.after })
        assertEquals(listOf("intro", "note"), result.notes.map { it.text })
        assertEquals(ContextDisplay.Part(Kind.TEXT, "short"), result.parts.getValue(question.id.toString()).single())
        val parts = result.parts.getValue(reply.id.toString())
        assertEquals(listOf(Kind.COLLAPSE, Kind.COLLAPSE, Kind.COLLAPSE, Kind.TOOL_OUTPUT, Kind.KEEP), parts.map { it.kind })
        assertEquals("result", parts[3].text)
        val json = JsonInstant.encodeToString(result)
        assertFalse(json.contains("signature") || json.contains("private") || json.contains("first result"))
        assertEquals(second, reply.parts[3])
        assertEquals("original question", question.toText())
    }

    @Test fun repeatedCallsUseStepAndCallIndexEvenWhenInputsAreIdentical() {
        val parallel = reply.copy(parts = listOf(first, second))
        for (item in listOf(parallel, reply)) {
            val history = listOf(item, task)
            val transcript = FreehandTranscript(history, task.id, history)
            val entries = transcript.workingEntries
            val pair = if (item === parallel) entries.take(2) else entries.drop(2).take(2)
            val selected = pair.map { element ->
                val entry = element.jsonObject
                JsonObject(entry + ("content" to JsonArray(entry.getValue("content").jsonArray.takeLast(1))))
            }
            val candidate = transcript.parseMessages(JsonArray(selected + entries.last()).toString().replace("second result", "short"))!!
            val store = managed().editable
            store.propose(history, candidate)
            store.accept()
            val display = managed().editable.display(history, history)
            val parts = display.parts.getValue(item.id.toString())
            assertEquals(Kind.COLLAPSE, parts[item.parts.indexOf(first)].kind)
            assertEquals(ContextDisplay.Part(Kind.TOOL_OUTPUT, "short"), parts[item.parts.indexOf(second)])
        }
    }

    @Test fun taskReplyAndCheckpointStayOriginalUntilTheNextTask() {
        val summary = UIMessage.user("summary").copy(isContextCheckpoint = true)
        val answer = UIMessage.assistant("current reply")
        val history = listOf(summary, question, task, answer)
        val before = contextDisplay(history, history, emptyList())
        assertEquals(setOf(question.id.toString()), before.collapsed)
        val later = contextDisplay(history + UIMessage.user("next"), history, emptyList())
        assertEquals(setOf(question.id, task.id, answer.id).map { it.toString() }.toSet(), later.collapsed)
    }

    @Test fun omittedPolicySlotsAndPartsAppendedAfterAcceptanceAreUntouched() {
        val projected = reply.copy(parts = listOf(second), sourceSlots = listOf(3))
        val parts = contextDisplay(source, listOf(projected), emptyList()).parts.getValue(reply.id.toString())
        assertEquals(listOf(Kind.KEEP, Kind.KEEP, Kind.KEEP, Kind.COLLAPSE, Kind.KEEP), parts.map { it.kind })
        val store = managed().editable
        store.propose(listOf(question, reply.copy(parts = reply.parts.take(2))), edit(question))
        store.accept()
        val after = managed().display(chat).parts.getValue(reply.id.toString())
        assertEquals(listOf(Kind.COLLAPSE, Kind.COLLAPSE, Kind.KEEP, Kind.KEEP, Kind.KEEP), after.map { it.kind })
    }

    @Test fun pendingRejectionUndoAndRestoreOnlyShowTheAcceptedRevision() {
        val store = managed().editable
        store.propose(source, edit(task))
        assertTrue(managed().display(chat).isEmpty)
        store.accept()
        val accepted = managed().display(chat)
        assertEquals(setOf(question.id.toString(), reply.id.toString()), accepted.collapsed)
        store.propose(source, edit(question, task))
        assertEquals(accepted, managed().display(chat))
        assertTrue(store.rollback(HttpException("invalid message", 400)))
        assertEquals(accepted, managed().display(chat))
        store.propose(source, edit(question, task))
        store.accept()
        assertEquals(setOf(reply.id.toString()), managed().display(chat).collapsed)
        managed().editable.undo(source)
        assertEquals(accepted, managed().display(chat))
        managed().editable.restore()
        assertTrue(managed().display(chat).isEmpty)
        assertFalse(FreehandTranscriptStore.hasManagedState(tmp.root, chat.id))
    }

    private fun chatOf(vararg messages: UIMessage) = chat.copy(messageNodes = messages.map { it.toMessageNode() })

    /** All that happens before the database takes the switch. */
    private fun leave(from: Conversation, owner: Assistant = assistant) = managed(from, owner).park()

    private fun switch(from: Conversation, to: Conversation, owner: Assistant = assistant) {
        leave(from, owner)
        managed(to, owner).adopt()
    }

    private fun undo(conversation: Conversation, owner: Assistant) = managed(conversation, owner).editable
        .undo(conversation.currentMessages.limitContext(owner.contextMessageLimit), conversation.currentMessages)

    private fun sent(conversation: Conversation) = runBlocking { managed(conversation).project(conversation.currentMessages) }

    private fun shown(conversation: Conversation) = managed(conversation).display(conversation)

    @Test fun switchingRepliesKeepsDraftsIndependentAndNeverSendsTheSibling() {
        val left = UIMessage.assistant("left")
        val right = UIMessage.assistant("right")
        val leftChat = chatOf(question, reply, task, left)
        val rightChat = chatOf(question, reply, task, right)
        managed().editable.apply { propose(source, edit(task), left.id); accept() }
        switch(leftChat, rightChat)
        assertEquals(rightChat.currentMessages, sent(rightChat))
        assertTrue(shown(rightChat).isEmpty)
        // Regenerating from the untouched sibling must not pick up the other reply's edit either.
        assertEquals(source, sent(chat))
        managed().editable.apply { propose(source, edit(question, task), right.id); accept() }
        switch(rightChat, leftChat)
        assertEquals(listOf(task, left), sent(leftChat))
        assertEquals(2, shown(leftChat).collapsed.size)
        switch(leftChat, rightChat)
        assertEquals(listOf(question, task, right), sent(rightChat))
        assertEquals(setOf(reply.id.toString()), shown(rightChat).collapsed)
    }

    @Test fun regeneratingKeepsTheEditThatTheNewReplyWasAnsweredWith() {
        val left = UIMessage.assistant("left")
        val right = UIMessage.assistant("right")
        val leftChat = chatOf(question, reply, task, left)
        val rightChat = chatOf(question, reply, task, right)
        managed().editable.apply { propose(source, edit(task), left.id); accept() }
        assertEquals(listOf(task), sent(chat))
        assertEquals(2, shown(rightChat).collapsed.size)
        switch(rightChat, leftChat)
        assertEquals(listOf(task, left), sent(leftChat))
        switch(leftChat, rightChat)
        assertEquals(listOf(task, right), sent(rightChat))
    }

    @Test fun anEditWithoutRecordedRepliesStaysWithTheReplyThatWasSelected() {
        val leftChat = chatOf(question, reply, task, UIMessage.assistant("left"))
        val rightChat = chatOf(question, reply, task, UIMessage.assistant("right"))
        managed().editable.apply { propose(source, edit(task)); accept() }
        switch(leftChat, rightChat)
        assertEquals(rightChat.currentMessages, sent(rightChat))
        switch(rightChat, leftChat)
        assertEquals(2, shown(leftChat).collapsed.size)
    }

    @Test fun adjacentRepliesDoNotPassAnEditOnToAnotherVersion() {
        // The question between the two replies was deleted, so the edited range ends with a reply of its own.
        val note = UIMessage.assistant("note")
        val old = chatOf(question, reply, UIMessage.assistant("old"))
        val new = chatOf(question, reply, UIMessage.assistant("new"))
        for (recorded in listOf(new.currentMessages.last().id, null)) {
            managed().editable.apply { propose(listOf(question, reply), edit(note), recorded); accept() }
            switch(new, old)
            assertEquals("recorded: $recorded", old.currentMessages, sent(old))
            assertTrue(shown(old).isEmpty)
            switch(old, new)
            assertEquals(listOf("note", "new"), sent(new).map { it.toText() })
            managed().editable.restore()
        }
    }

    @Test fun aReplyThatWentOnAfterItsUnrecordedEditKeepsItNextToAnotherReply() {
        val full = chatOf(question, reply, UIMessage.assistant("next reply"))
        managed().editable.apply { propose(listOf(question, reply.copy(parts = reply.parts.take(2))), edit(question)); accept() }
        val shorter = chatOf(question, reply)
        switch(full, shorter)
        assertEquals(listOf(question, reply.copy(parts = reply.parts.drop(2))), sent(shorter))
    }

    @Test fun aSwitchCutOffHalfwayNeverSendsTheVersionThatWasLeft() {
        val leftChat = chatOf(question, reply, task, UIMessage.assistant("left"))
        val rightChat = chatOf(question, reply, task, UIMessage.assistant("right"))
        managed().editable.apply { propose(source, edit(task), leftChat.currentMessages.last().id); accept() }
        leave(leftChat)
        // The database has the new version and the app starts again from there.
        assertTrue(shown(rightChat).isEmpty)
        assertEquals(rightChat.currentMessages, sent(rightChat))
        assertEquals("regenerating", source, sent(chat))
        switch(rightChat, leftChat)
        assertEquals(listOf(task, leftChat.currentMessages.last()), sent(leftChat))
    }

    @Test fun aSwitchTheDatabaseRefusedLeavesTheVersionAsItWas() {
        val leftChat = editedTwice()
        val sentBefore = sent(leftChat)
        val shownBefore = shown(leftChat)
        leave(leftChat)
        assertEquals(shownBefore, shown(leftChat))
        assertEquals(sentBefore, sent(leftChat))
        assertTrue(managed(leftChat).summary(leftChat.currentMessages).canUndo)
    }

    @Test fun aSiblingFallsBackToTheEarlierEditItWasAnsweredWith() {
        val answer = UIMessage.assistant("answer")
        val next = UIMessage.user("next")
        val left = UIMessage.assistant("left")
        val leftChat = chatOf(question, reply, task, answer, next, left)
        val rightChat = chatOf(question, reply, task, answer, next, UIMessage.assistant("right"))
        managed().editable.apply { propose(source, edit(question, task), answer.id); accept() }
        managed().editable.apply { propose(source + answer + next, edit(next), left.id); accept() }
        assertEquals(4, shown(leftChat).collapsed.size)
        switch(leftChat, rightChat)
        assertEquals(setOf(reply.id.toString()), shown(rightChat).collapsed)
        assertEquals(listOf(question, task, answer, next, rightChat.currentMessages.last()), sent(rightChat))
        switch(rightChat, leftChat)
        assertEquals(4, shown(leftChat).collapsed.size)
    }

    @Test fun editsInsideTheRangeVoidTheDraftAndLaterChangesKeepIt() {
        val answer = UIMessage.assistant("answer")
        val full = chatOf(question, reply, task, answer, UIMessage.user("later"))
        managed().editable.apply { propose(source, edit(task), answer.id); accept() }
        val laterEdited = chatOf(question, reply, task, answer, UIMessage.user("later, edited"))
        switch(full, laterEdited)
        assertEquals(2, shown(laterEdited).collapsed.size)
        val inside = chatOf(UIMessage.user("rewritten question"), reply, task, answer)
        switch(laterEdited, inside)
        assertTrue(shown(inside).isEmpty)
        assertEquals(inside.currentMessages, sent(inside))
        switch(inside, full)
        assertEquals(2, shown(full).collapsed.size)
        switch(full, chat)
        assertEquals("the reply that made the edit is gone", source, sent(chat))
    }

    @Test fun aDraftDroppedBySendingWithOtherSettingsDoesNotComeBack() = runBlocking {
        val answer = UIMessage.assistant("answer")
        val full = chatOf(question, reply, task, answer)
        managed().editable.apply { propose(source, edit(task), answer.id); accept() }
        val limited = managed(full, assistant.copy(contextMessageLimit = 3))
        limited.project(full.currentMessages)
        switch(full, full)
        assertEquals(full.currentMessages, sent(full))
        assertTrue(shown(full).isEmpty)
    }

    private val asked = List(4) { UIMessage.user("q${it + 1}") }
    private val answered = List(4) { UIMessage.assistant("a${it + 1}") }
    private val turns = asked.zip(answered).flatMap { (ask, answer) -> listOf(ask, answer) }
    private val limited = assistant.copy(contextMessageLimit = 4)

    @Test fun loweringTheLimitPastTheReplyVoidsItsEditForGood() {
        val full = chatOf(*turns.toTypedArray())
        managed().editable.apply { propose(turns.take(3), edit(asked[1]), answered[1].id); accept() }
        assertEquals(turns.drop(2), sent(full))
        assertFalse(answered[1] in turns.limitContext(4))
        runBlocking { managed(full, limited).project(turns) }
        assertEquals(turns, sent(full))
        val shorter = chatOf(*turns.dropLast(1).toTypedArray())
        switch(full, shorter)
        assertEquals(shorter.currentMessages, sent(shorter))
        assertTrue(shown(shorter).isEmpty)
    }

    @Test fun anEditTheWindowMovedPastDoesNotComeBackWhenMessagesAreDeleted() {
        fun at(count: Int) = chatOf(*turns.take(count).toTypedArray())
        fun sentAt(count: Int) = runBlocking { managed(at(count), limited).project(turns.take(count)) }
        managed(at(4), limited).editable.apply { propose(turns.take(3), edit(asked[1]), answered[1].id); accept() }
        assertEquals(turns.subList(2, 4), sentAt(4))
        assertEquals(turns.limitContext(4), sentAt(8))
        switch(at(8), at(4), limited)
        assertEquals(turns.take(4), sentAt(4))
        assertTrue(managed(at(4), limited).display(at(4)).isEmpty)
    }

    private fun sentLimited(conversation: Conversation) =
        runBlocking { managed(conversation, limited).project(conversation.currentMessages) }

    @Test fun noneOfThreeEditsTheWindowMovedPastComesBackAfterVisitingAnotherVersion() {
        val short = chatOf(*turns.take(4).toTypedArray())
        val long = chatOf(*turns.toTypedArray())
        val other = chatOf(*(turns.dropLast(1) + UIMessage.assistant("other")).toTypedArray())
        managed(short, limited).editable.apply {
            for ((count, maker) in listOf(1 to answered[0], 3 to answered[1], 3 to answered[1])) {
                propose(turns.take(count), edit(UIMessage.assistant("note")), maker.id, hasOtherVersions = true)
                accept()
            }
        }
        assertEquals(listOf("note", "a2"), sentLimited(short).map { it.toText() })
        switch(long, other, limited)
        switch(other, long, limited)
        assertEquals(turns.limitContext(4), sentLimited(long))
        switch(long, short, limited)
        assertEquals(short.currentMessages, sentLimited(short))
        assertTrue(managed(short, limited).display(short).isEmpty)
    }

    @Test fun anEditSharedByALongerVersionDoesNotComeBackOnceThatVersionSentWithoutIt() {
        val short = chatOf(asked[0], answered[0], UIMessage.user("other q2"), UIMessage.assistant("other a2"))
        val long = chatOf(*turns.toTypedArray())
        managed(short, limited).editable.apply { propose(turns.take(1), edit(UIMessage.assistant("note")), answered[0].id); accept() }
        switch(short, long, limited)
        assertEquals(turns.limitContext(4), sentLimited(long))
        val cut = chatOf(*turns.take(4).toTypedArray())
        switch(long, cut, limited)
        assertEquals(cut.currentMessages, sentLimited(cut))
    }

    @Test fun aFailedUndoAfterTheWindowMovedPastTheEditDoesNotKeepItForLater() {
        val short = chatOf(*turns.take(4).toTypedArray())
        val long = chatOf(*turns.toTypedArray())
        managed(short, limited).editable.apply { propose(turns.take(3), edit(asked[1]), answered[1].id); accept() }
        assertThrows(IllegalStateException::class.java) { undo(long, limited) }
        assertEquals(turns.limitContext(4), sentLimited(long))
        switch(long, short, limited)
        assertEquals(short.currentMessages, sentLimited(short))
    }

    /** The first reply made an edit. The second one made another after its first step was already in the history. */
    private fun editedTwice(): Conversation {
        val left = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(first, UIMessagePart.Text("left")))
        managed().editable.apply {
            propose(turns.take(1), edit(UIMessage.assistant("note")), answered[0].id)
            accept()
            propose(turns.take(3) + left.copy(parts = left.parts.take(1)), edit(UIMessage.assistant("later note")), left.id)
            accept()
        }
        return chatOf(asked[0], answered[0], asked[1], left)
    }

    @Test fun aRegeneratedReplySendsTheSameBeforeAndAfterVisitingTheOldOne() {
        val left = editedTwice()
        val right = chatOf(asked[0], answered[0], asked[1], UIMessage.assistant("right"))
        val leftSent = sent(left)
        assertEquals(listOf("later note", "left"), leftSent.map { it.toText() })
        assertEquals(listOf("note", "a1", "q2"), sent(chatOf(asked[0], answered[0], asked[1])).map { it.toText() })
        val rightSent = sent(right)
        val rightShown = shown(right)
        repeat(2) {
            switch(right, left)
            assertEquals(leftSent, sent(left))
            switch(left, right)
            assertEquals(rightSent, sent(right))
            assertEquals(rightShown, shown(right))
        }
    }

    @Test fun aFailedRegenerationLeavesTheOldReplyWithItsOwnEdit() {
        val left = editedTwice()
        val before = sent(left)
        val shownBefore = shown(left)
        sent(chatOf(asked[0], answered[0], asked[1]))
        assertEquals(shownBefore, shown(left))
        assertEquals(before, sent(left))
    }

    /** One model turn that edits, with [reply] as the message being generated. */
    private fun turnWithEdit(conversation: Conversation, reply: UIMessage, code: String) = runBlocking {
        val managed = managed(conversation)
        managed.beginBatch(conversation.currentMessages.takeWhile { it.id != reply.id } + reply)
        val outcome = managed.edit(code)
        assertTrue(outcome.output, outcome.loaded)
        checkNotNull(managed.store).accept()
    }

    @Test fun furtherEditsInOneVersionLeaveTheOtherVersionAsItWas() {
        fun nodes(vararg messages: UIMessage) = messages.map { it.toMessageNode() }
        val drop = { text: String -> "messages = messages.filter(m => m.content.every(b => b.text !== '$text')); 0" }
        turnWithEdit(chatOf(asked[0], answered[0], asked[1], answered[1]), answered[1], drop("q1"))
        val right = UIMessage.assistant("right")
        val versions = asked[2].let { ask ->
            val answer = answered[2].toMessageNode()
            nodes(asked[0], answered[0], asked[1], answered[1], ask) + answer.copy(messages = listOf(answered[2], right))
        }
        val left = chat.copy(messageNodes = versions)
        val leftSent = sent(left)
        assertEquals(listOf("a1", "q2", "a2", "q3", "a3"), leftSent.map { it.toText() })
        val rightNodes = versions.dropLast(1) + versions.last().copy(selectIndex = 1)
        turnWithEdit(chat.copy(messageNodes = rightNodes), right, drop("a1"))
        val longer = chat.copy(messageNodes = rightNodes + nodes(asked[3], answered[3]))
        turnWithEdit(longer, answered[3], drop("q2"))
        val longerSent = sent(longer)
        assertEquals(listOf("a2", "q3", "right", "q4", "a4"), longerSent.map { it.toText() })
        switch(longer, left)
        assertEquals(leftSent, sent(left))
        switch(left, longer)
        assertEquals(longerSent, sent(longer))
    }

    @Test fun messagesThatVersionsHaveInCommonAreWrittenOnce() {
        val versions = List(4) { chatOf(question, reply, task, UIMessage.assistant("version $it")) }
        for ((index, version) in versions.withIndex()) {
            managed().editable.apply {
                propose(source, edit(question, UIMessage.assistant("note $index"), task), version.currentMessages.last().id)
                accept()
            }
            switch(version, versions.getOrElse(index + 1) { version })
        }
        val text = File(tmp.root, "freehand-memory/chat/${chat.id}.json").readText()
        assertEquals(1, Regex(question.toText()).findAll(text).count())
        for ((from, to) in listOf(3 to 2, 2 to 1, 1 to 3, 3 to 0)) {
            switch(versions[from], versions[to])
            assertEquals(listOf(question.toText(), "note $to", task.toText(), "version $to"), sent(versions[to]).map { it.toText() })
        }
    }

    @Test fun aNoteAtTheTopOfALimitedHistoryStaysWhereThatHistoryStarts() {
        val note = UIMessage.assistant("note")
        val window = turns.drop(4)
        assertEquals(turns[3].id.toString(), contextDisplay(turns, window, listOf(note) + window).notes.single().after)
        assertNull(contextDisplay(turns, turns, listOf(note) + turns).notes.single().after)
    }

    @Test fun theStateFileStaysBoundedAndStillServesThreeVersions() {
        val versions = List(10) { chatOf(question, reply, task, UIMessage.assistant("version $it")) }
        fun sends(index: Int) = listOf("marker b$index", "version $index")
        for ((index, version) in versions.withIndex()) {
            managed().editable.apply {
                for (name in listOf("a", "b")) {
                    propose(source, edit(UIMessage.assistant("marker $name$index")), version.currentMessages.last().id)
                    accept()
                }
            }
            switch(version, versions.getOrElse(index + 1) { version })
        }
        val copies = Regex("marker").findAll(File(tmp.root, "freehand-memory/chat/${chat.id}.json").readText()).count()
        assertTrue("$copies copies", copies <= 8)
        for ((from, to) in listOf(9 to 8, 8 to 7, 7 to 8, 8 to 9, 9 to 7)) {
            switch(versions[from], versions[to])
            assertEquals(sends(to), sent(versions[to]).map { it.toText() })
        }
    }

    /** Runs a real script in QuickJS, like a model's tool call would. */
    private fun script(code: String, conversation: Conversation = chat, accept: Boolean = true): ManagedContext {
        val managed = managed(conversation)
        runBlocking {
            managed.project(conversation.currentMessages)
            val outcome = managed.edit(code)
            assertTrue(outcome.output, outcome.loaded)
        }
        if (accept) checkNotNull(managed.store).accept()
        return managed
    }

    private fun kinds(message: UIMessage = reply) = shown(chat).parts.getValue(message.id.toString()).map { it.kind }

    @Test fun scriptLeavingTheContextAloneShowsNothing() = runBlocking {
        val managed = managed()
        managed.project(source)
        assertFalse(managed.edit("messages.length").loaded)
        assertTrue(shown(chat).isEmpty)
        assertFalse(FreehandTranscriptStore.hasManagedState(tmp.root, chat.id))
    }

    @Test fun scriptRemovingAMessageCollapsesItAfterAcceptance() {
        val managed = script("messages = messages.filter(m => m.content.every(b => b.text !== 'original question')); 0", accept = false)
        assertTrue("not accepted yet", shown(chat).isEmpty)
        managed.store!!.accept()
        assertEquals(ContextDisplay(collapsed = setOf(question.id.toString())), shown(chat))
    }

    @Test fun scriptRewritingTextKeepsTheOriginalSlot() {
        script("messages[0].content[0].text = 'short'; messages[5].content[0].text = 'done'; 0")
        assertEquals(listOf(ContextDisplay.Part(Kind.TEXT, "short")), shown(chat).parts.getValue(question.id.toString()))
        assertEquals(listOf(Kind.KEEP, Kind.KEEP, Kind.KEEP, Kind.KEEP, Kind.TEXT), kinds())
    }

    @Test fun scriptKeepingSomeStepsCollapsesTheOthersEvenWhenCallsLookTheSame() {
        script("messages.splice(1, 2); 0")
        assertEquals(listOf(Kind.COLLAPSE, Kind.COLLAPSE, Kind.KEEP, Kind.KEEP, Kind.KEEP), kinds())
        // Put the first step back and drop the second. Both calls share their id, name and input.
        script("messages.splice(1, 2, ...original.slice(1, 3)); 0")
        assertEquals(listOf(Kind.KEEP, Kind.KEEP, Kind.COLLAPSE, Kind.COLLAPSE, Kind.KEEP), kinds())
    }

    @Test fun scriptShorteningAToolResultMarksOnlyThatCall() {
        script("messages[4].content[0].output = 'short result'; 0")
        val parts = shown(chat).parts.getValue(reply.id.toString())
        assertEquals(listOf(Kind.KEEP, Kind.KEEP, Kind.KEEP, Kind.TOOL_OUTPUT, Kind.KEEP), parts.map { it.kind })
        assertEquals("short result", parts[3].text)
        assertFalse(JsonInstant.encodeToString(shown(chat)).contains("private"))
        // A second edit builds on the accepted one.
        script("messages.shift(); 0")
        assertEquals(setOf(question.id.toString()), shown(chat).collapsed)
        assertEquals("short result", shown(chat).parts.getValue(reply.id.toString())[3].text)
    }

    @Test fun scriptNotesKeepTheirPlaceAndReorderingChangesNothing() {
        script("""
            const note = (id, text) => ({id, role: 'assistant', content: [{type: 'text', text}]});
            messages.splice(1, 0, note('n2', 'after the question'));
            messages.unshift(note('n1', 'at the top')); 0
        """.trimIndent())
        val noted = shown(chat)
        assertEquals(listOf(null to "at the top", question.id.toString() to "after the question"), noted.notes.map { it.after to it.text })
        assertTrue(noted.collapsed.isEmpty() && noted.parts.isEmpty())
        managed().editable.restore()
        script("messages = [messages[5], ...messages.slice(0, 5), messages[6]]; 0")
        assertTrue(shown(chat).isEmpty)
    }

    @Test fun theWireFormatStaysAsDocumented() {
        fun id(n: Int) = Uuid.parse("00000000-0000-0000-0000-00000000000$n")
        val fixed = chatOf(
            UIMessage.user("你好").copy(id = id(1)), UIMessage.assistant("你好，有什么可以帮你？").copy(id = id(2)),
            UIMessage.user("一段很长的需求").copy(id = id(3)), reply.copy(id = id(4)), task.copy(id = id(5)),
        )
        script("""
            messages[2].content[0].text = '需求要点';
            messages[6].content[0].output = '共 3 处';
            messages.splice(3, 2);
            messages.splice(0, 2); 0
        """.trimIndent(), fixed)
        script("messages.splice(4, 0, {id: 'n', role: 'assistant', content: [{type: 'text', text: '已确认用方案 B'}]}); 0", fixed)
        val display = shown(fixed)
        val json = JsonInstant.encodeToString(display.copy(notes = display.notes.map { it.copy(id = id(9).toString()) }))
        val documented = """{"collapsed":["${id(1)}","${id(2)}"],"parts":{"${id(3)}":[{"kind":"TEXT","text":"需求要点"}],""" +
            """"${id(4)}":[{"kind":"COLLAPSE","text":null},{"kind":"COLLAPSE","text":null},{"kind":"KEEP","text":null},""" +
            """{"kind":"TOOL_OUTPUT","text":"共 3 处"},{"kind":"KEEP","text":null}]},""" +
            """"notes":[{"id":"${id(9)}","after":"${id(4)}","text":"已确认用方案 B"}]}"""
        assertEquals(documented, json)
    }

    @Test fun scriptsInOneBatchAndInLaterTurnsAddUp() {
        val managed = script("messages.shift(); 0", accept = false)
        runBlocking { assertTrue(managed.edit("messages.splice(0, 2); 0").loaded) }
        managed.store!!.accept()
        assertEquals(setOf(question.id.toString()), shown(chat).collapsed)
        assertEquals(listOf(Kind.COLLAPSE, Kind.COLLAPSE, Kind.KEEP, Kind.KEEP, Kind.KEEP), kinds())
        val answer = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
            UIMessagePart.Text("looking"), first.copy(toolCallId = "late"), UIMessagePart.Text("found")))
        val later = chatOf(question, reply, task, answer, UIMessage.user("next"))
        script("const i = messages.findIndex(m => m.content.some(b => b.text === 'looking')); messages.splice(i, 2); 0", later)
        val result = shown(later)
        assertEquals(setOf(question.id.toString()), result.collapsed)
        assertEquals(listOf(Kind.COLLAPSE, Kind.COLLAPSE, Kind.KEEP), result.parts.getValue(answer.id.toString()).map { it.kind })
        assertEquals(listOf(Kind.COLLAPSE, Kind.COLLAPSE, Kind.KEEP, Kind.KEEP, Kind.KEEP),
            result.parts.getValue(reply.id.toString()).map { it.kind })
    }

    @Test fun invalidHistoryOrLimitHidesTheDraftAndDisablingDisplayDoesNotChangeSending() = runBlocking {
        val store = managed().editable
        store.propose(source, edit(task))
        store.accept()
        val changed = chat.copy(messageNodes = listOf(UIMessage.user("different").toMessageNode()) + chat.messageNodes.drop(1))
        assertTrue(managed(changed).display(changed).isEmpty)
        assertTrue(managed(owner = assistant.copy(contextMessageLimit = 1)).display(chat).isEmpty)
        val off = managed(owner = assistant.copy(followContextEdits = false))
        assertTrue(off.display(chat).isEmpty)
        assertEquals(listOf(task), off.project(source))
        assertEquals(2, managed().display(chat).collapsed.size)
    }

    @Test fun compressionRetainsOnlyTheCoveredPrefixAndMergesLaterEdits() {
        val store = managed().editable
        val note = UIMessage.assistant("short note")
        val tail = UIMessage.assistant("outside")
        store.propose(source, edit(note, task, tail))
        store.accept()
        val checkpoint = Uuid.random()
        val after = chat.insertContextCheckpoint(chat.messageNodes[1].id, "summary", checkpointMessageId = checkpoint)!!
        managed().retainBeforeCheckpoint(chat, after, checkpoint)
        val active = after.currentMessages.limitContext(0)
        assertEquals(active, managed(after).editable.project(active))
        val frozen = managed(after).display(after)
        assertEquals(listOf("short note"), frozen.notes.map { it.text })
        assertEquals(setOf(question.id.toString(), reply.id.toString()), frozen.collapsed)
        assertTrue(managed(after).summary(after.currentMessages).retainedDisplay)
        val edited = after.copy(messageNodes = listOf(question.copy(parts = listOf(UIMessagePart.Text("changed"))).toMessageNode()) +
            after.messageNodes.drop(1))
        assertEquals(setOf(reply.id.toString()), managed(edited).display(edited).collapsed)
        val later = after.copy(messageNodes = after.messageNodes + UIMessage.user("next").toMessageNode())
        val history = later.currentMessages.limitContext(0)
        val updated = managed(later).editable
        updated.propose(history, edit(history.first(), UIMessage.assistant("new note"), history.last()))
        updated.accept()
        val merged = managed(later).display(later)
        assertEquals(frozen.collapsed + task.id.toString(), merged.collapsed)
        assertEquals(listOf("short note", "new note"), merged.notes.map { it.text })
        managed(later).editable.restore()
        assertTrue(managed(later).display(later).isEmpty)
    }

    @Test fun oldStateWithoutOriginsLoadsAndExistingCleanupRemovesTheDisplay() {
        val store = managed().editable
        store.propose(source, edit(question, task))
        store.accept()
        val file = File(tmp.root, "freehand-memory/chat/${chat.id}.json")
        val old = JsonInstant.parseToJsonElement(file.readText()).jsonObject
        assertFalse("retained" in old || "origins" in old.getValue("current").jsonObject)
        assertEquals(setOf(reply.id.toString()), managed().display(chat).collapsed)
        FreehandTranscriptStore.clear(tmp.root, chat.id.toString())
        assertFalse(file.exists())
    }

    @Test fun workspaceDraftsKeepTheirExistingInvalidationAndFormat() {
        val store = FreehandTranscriptStore(tmp.root, "work", chat.id.toString(), "host", "policy")
        store.propose(source, edit(task))
        store.accept()
        val file = File(tmp.root, "freehand-memory/work/${chat.id}.json")
        assertFalse(file.readText().contains("origins"))
        assertTrue(managed().display(chat).isEmpty)
        val changed = listOf(UIMessage.user("different"))
        assertSame(changed, store.project(changed))
        assertFalse(file.exists())
    }
}
