package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.model.toMessageNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlin.uuid.Uuid

class AgyRevisionSendTest {
    private val payload = buildJsonObject {
        put("sessionId", "sid")
        putJsonArray("prompt") {
            add(buildJsonObject { put("type", "text"); put("text", "context\n\n") })
            add(buildJsonObject { put("type", "text"); put("text", "question") })
        }
    }
    private val cli = ConversationCliSession(CliAgent.AGY, acpSessionId = "sid", agyRevision = "revision", agyRevisionPending = true)
    private val input = Conversation(
        assistantId = Uuid.random(),
        messageNodes = listOf(UIMessage.user("user"), UIMessage.assistant("answer"), UIMessage.user("question")).map { it.toMessageNode() },
        cliSession = cli,
    )

    @Test fun noEvidenceCannotTurnAnUnwrittenQuestionIntoAnAnswer() {
        val send = AgyRevisionSend("sid")
        val prior = listOf(false to "user", true to "answer")
        val updated = prior + listOf(false to "context\n\nquestion", true to "resolved")
        assertNull(send.reconcile(prior, updated))
        send.beforeWrite(payload)
        assertTrue(send.attempted)
        assertEquals("context\n\nquestion", send.exactPrompt)
        assertEquals("resolved", send.reconcile(prior, updated))
        assertNull(send.reconcile(prior, updated.dropLast(1)))
        assertNull(send.reconcile(prior, updated + (false to "other")))
        assertNull(send.reconcile(prior, updated.dropLast(1) + (true to "\u200b\ufeff")))
        assertNull(send.reconcile(prior, updated.dropLast(1) + (true to "⚠ failed to construct executor: test")))
        assertNull(send.reconcile(prior, updated.dropLast(1) + (false to "wrong role")))
        assertNull(send.reconcile(prior, prior + listOf(false to "question", true to "resolved")))
        assertNull(send.reconcile(listOf(false to "other", true to "answer"), updated))
        assertTrue(runCatching { send.beforeWrite(payload) }.isFailure)
    }

    @Test fun wrongSessionIsNeverMarkedAndNonTextRequiresOtherEvidence() {
        val other = AgyRevisionSend("another")
        assertTrue(runCatching { other.beforeWrite(payload) }.isFailure)
        assertFalse(other.attempted)
        val media = AgyRevisionSend("sid")
        media.beforeWrite(buildJsonObject {
            put("sessionId", "sid")
            putJsonArray("prompt") {
                add(buildJsonObject { put("type", "text"); put("text", "body") })
                add(buildJsonObject { put("type", "image"); put("data", "fixture") })
            }
        })
        assertTrue(media.attempted)
        assertNull(media.exactPrompt)
        assertNull(media.reconcile(emptyList(), listOf(false to "body", true to "result")))
    }

    @Test fun pipeFailureCountsAsAnAttemptButLocalRevocationDoesNot() = runBlocking {
        fun client(sink: OutputStream) = AcpClient(
            "".byteInputStream(), sink, "".byteInputStream(), this, { _, _ -> JsonNull }, { _, _ -> },
        )
        val failed = AgyRevisionSend("sid")
        val broken = client(object : OutputStream() {
            override fun write(b: Int) = throw IOException("write interrupted")
        })
        assertTrue(runCatching { withContext(failed) { broken.call("session/prompt", payload) } }.isFailure)
        assertTrue(failed.attempted)
        val sink = ByteArrayOutputStream()
        val guarded = client(sink)
        val gate = FreehandPrompt("sid", Job(), "turn", "check", false, { false }, {})
        assertTrue(gate.receiveProbe("sid", "check"))
        gate.activate { true }
        val local = AgyRevisionSend("sid")
        assertTrue(runCatching { withContext(local + gate) { guarded.call("session/prompt", payload) } }.isFailure)
        assertFalse(local.attempted)
        assertEquals(0, sink.size())
        withContext(local) { guarded.call("session/load", payload).cancel() }
        assertFalse(local.attempted)
        withContext(local) { guarded.call("session/prompt", payload).cancel() }
        assertTrue(local.attempted)
        assertEquals(2, sink.toString("UTF-8").lineSequence().count { it.isNotBlank() })
    }

    @Test fun confirmedNativeDeliveryFillsOnlyTheMatchingStreamingReply() {
        val source = cli.copy(hostKey = "local", localBinding = "bound", agyRevisionProof = "proof", agyVersion = "1.6.0")
        val active = input.copy(cliSession = source)
        val candidate = source.copy(needsHistorySeed = true)
        val prior = listOf(false to "user", true to "answer")
        val later = prior + listOf(false to "context\n\nquestion", true to "resolved")
        val send = AgyRevisionSend("sid")
        send.beforeWrite(payload)
        for (text in listOf("", "res", "resolved")) {
            val message = UIMessage.assistant(text).let { if (text.isEmpty()) it.copy(parts = emptyList()) else it }
            val pending = active.copy(cliSession = candidate).updateStreamReply(active.messageNodes, message)
            fun recover(row: Conversation = pending, expected: UIMessage = message) =
                send.recoveredReply(active, row, candidate, expected, prior, later)
            val restored = checkNotNull(recover())
            assertEquals(message.id, restored.id)
            assertEquals("resolved", restored.toRawText())
            assertEquals("resolved", restored.agyNotificationPreview())
            assertNull(recover(pending.copy(generation = 7)))
            assertNull(recover(pending.copy(workspaceCwd = "another")))
            assertNull(recover(pending.copy(cliSession = candidate.copy(agyRevision = "different"))))
            assertNull(recover(pending.copy(messageNodes = pending.messageNodes.drop(1))))
            assertNull(recover(expected = message.copy(id = Uuid.random())))
        }
        for (unrelated in listOf(
            UIMessage.assistant("different"),
            UIMessage.assistant("resolved").copy(parts = listOf(UIMessagePart.Image("file:///example"))),
        )) {
            val pending = active.copy(cliSession = candidate).updateStreamReply(active.messageNodes, unrelated)
            assertNull(send.recoveredReply(active, pending, candidate, unrelated, prior, later))
        }
    }

    @Test fun onlyTheMatchingEmptyPlaceholderCanBeRemoved() {
        val send = AgyRevisionSend("sid")
        val placeholder = UIMessage.assistant("").copy(parts = emptyList())
        val active = input.copy(
            messageNodes = input.messageNodes + placeholder.toMessageNode(),
            cliSession = cli.copy(agyRevisionPending = false, needsHistorySeed = true),
        )
        assertEquals(input, send.restoreUnwritten(input, active, placeholder.id))
        assertNull(send.restoreUnwritten(input, active, Uuid.random()))
        assertNull(send.restoreUnwritten(input, active.copy(generation = 2), placeholder.id))
        assertNull(send.restoreUnwritten(input, active.copy(cliSession = cli.copy(agyRevision = "later")), placeholder.id))
        val partial = placeholder.copy(parts = UIMessage.assistant("partial").parts)
        assertNull(send.restoreUnwritten(input, active.copy(messageNodes = input.messageNodes + partial.toMessageNode()), placeholder.id))
        send.beforeWrite(payload)
        assertNull(send.restoreUnwritten(input, active, placeholder.id))
    }

    @Test fun deletionOfAnyVersionRetainsTheOtherNodesAndCurrentChoiceWhenPossible() {
        val versions = List(3) { UIMessage.assistant("v$it") }
        for (selected in versions.indices) for (removed in versions.indices) {
            val node = MessageNode(messages = versions, selectIndex = selected)
            val chat = input.copy(messageNodes = listOf(input.messageNodes.first(), node, input.messageNodes.last()))
            val changed = checkNotNull(chat.afterAgyVersionDeletion(versions[removed].id))
            val kept = versions - versions[removed]
            val expected = if (selected != removed) versions[selected] else kept[selected.coerceAtMost(kept.lastIndex)]
            assertEquals(expected, changed.currentMessages[1])
            assertEquals(kept, changed.messageNodes[1].messages)
            assertEquals(node.id, changed.messageNodes[1].id)
            assertEquals(chat.messageNodes.first(), changed.messageNodes.first())
            assertEquals(chat.messageNodes.last(), changed.messageNodes.last())
        }
        assertNull(input.afterAgyVersionDeletion(input.currentMessages[1].id))
        assertNull(input.afterAgyVersionDeletion(Uuid.random()))
    }
}
