package me.rerere.rikkihub.service

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContext
import me.rerere.rikkihub.data.cli.AgyRevisionStore
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.cli.afterAgyVersionDeletion
import me.rerere.rikkihub.data.db.entity.decodeStoredMessages
import me.rerere.rikkihub.data.db.entity.encodeStoredMessages
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.toMessageNode
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class ChatServiceAgyRevisionTest {
    private val sid = Uuid.random().toString()
    private val conversationId = Uuid.random()
    private val key = Uuid.random().toString()
    private val revision = ConversationCliSession(
        agentId = CliAgent.AGY,
        acpSessionId = sid,
        agyVersion = AgyRevisionStore.VERSION,
        agyRevision = key,
        agyRevisionPending = true,
        agyRevisionProof = AgyRevisionStore.ReplayBinding(conversationId, key, sid)
            .proof(listOf(false to "起点", true to "白塔")),
        configValues = mapOf("model" to "synthetic-choice"),
    )

    @Test fun removingAnUnsentQuestionUsesTheActualWindowEvenAfterTheSettingChanged() {
        val full = (0..3).flatMap { listOf(UIMessage.user("q$it"), UIMessage.assistant("a$it")) }
        for (start in listOf(3, 4, 6)) {
            val sealed = full.take(6).drop(start)
            val proof = AgyRevisionStore.ReplayBinding(conversationId, key, sid)
                .proof(sealed.map { (it.role == MessageRole.ASSISTANT) to it.toRawText() })
            val window = me.rerere.rikkihub.data.cli.AgyWindow.decode("6 $start " + "a".repeat(64) + " " + "b".repeat(64))
            for (pending in listOf(true, false)) {
                val previous = if (pending) full.take(6) else full
                val cli = revision.copy(
                    agyRevisionPending = pending, agyRevisionProof = proof,
                    historyFingerprint = CliPrompts.historyFingerprint(previous.drop(start)),
                )
                assertNotEquals(cli.historyFingerprint, CliPrompts.historyFingerprint(previous))
                assertTrue(cli.matchesUnsentWindow(window, previous))
                assertFalse(cli.copy(needsHistorySeed = true).matchesUnsentWindow(window, previous))
                assertFalse(cli.copy(agyRevisionPending = !pending).matchesUnsentWindow(window, previous))
                assertFalse(cli.matchesUnsentWindow(window, previous.dropLast(1)))
                if (previous.size > start) {
                    assertFalse(cli.matchesUnsentWindow(window, previous.dropLast(1) + UIMessage.assistant("another")))
                }
            }
        }
    }

    @Test fun aStableWindowMatchesConsecutiveCompletedPairsUntilTheActualCutMoves() {
        val pairs = (0..9).flatMap { listOf(UIMessage.user("q$it"), UIMessage.assistant("a$it")) }
        for (limit in listOf(10, 12)) {
            val start = limit + 1 - pairs.take(limit + 1).limitContext(limit).size
            val sealed = pairs.take(limit).drop(start)
            val proof = AgyRevisionStore.ReplayBinding(conversationId, key, sid)
                .proof(sealed.map { (it.role == MessageRole.ASSISTANT) to it.toRawText() })
            val window = me.rerere.rikkihub.data.cli.AgyWindow.decode("$limit $start " + "a".repeat(64) + " " + "b".repeat(64))
            for (added in listOf(0, 2, 4, 6)) {
                val previous = pairs.take(limit + added)
                val next = pairs.take(previous.size + 1)
                val newStart = next.size - next.limitContext(limit).size
                val cli = revision.copy(
                    agyRevisionPending = added == 0, agyRevisionProof = proof,
                    historyFingerprint = CliPrompts.historyFingerprint(previous.drop(start)),
                )
                assertTrue(cli.matchesUnsentWindow(window, previous))
                assertEquals(added < (if (limit == 10) 4 else 6), cli.matchesUnsentWindow(window, previous, newStart))
                assertFalse(cli.matchesUnsentWindow(window, previous, start + 1))
                assertFalse(cli.copy(historyFingerprint = null).matchesUnsentWindow(window, previous, start))
                assertFalse(cli.copy(agyRevisionPending = added != 0).matchesUnsentWindow(window, previous, start))
            }
        }
    }

    @Test fun anEditedHistoryNeverFallsThroughToTheNewSessionPath() {
        for (pending in listOf(true, false)) {
            val state = revision.copy(agyRevisionPending = pending)
            for (avoid in listOf(true, false)) {
                assertEquals(sid, state.verifiedAgyResumeId(AgyRevisionStore.VERSION, false, avoid))
                assertFailsWith<IllegalStateException> { state.verifiedAgyResumeId(AgyRevisionStore.VERSION, true, avoid) }
                for (version in listOf("1.5.31", "", "unsupported")) {
                    assertFailsWith<IllegalStateException> { state.verifiedAgyResumeId(version, false, avoid) }
                }
                for (invalid in listOf(state.copy(agentId = "other"), state.copy(acpSessionId = null),
                    state.copy(acpSessionId = " "))) {
                    assertFailsWith<IllegalStateException> { invalid.verifiedAgyResumeId(AgyRevisionStore.VERSION, false, avoid) }
                }
            }
        }
    }

    @Test fun oldRowsAndAgentsWithoutRevisionsKeepTheirExistingResumeRules() {
        for (id in listOf(CliAgent.AGY, "other")) {
            val old = Json.decodeFromString(ConversationCliSession.serializer(), buildJsonObject {
                put("agentId", id)
                put("acpSessionId", sid)
            }.toString())
            assertNull(old.agyVersion)
            assertNull(old.agyRevision)
            assertNull(old.agyRevisionProof)
            assertFalse(old.agyRevisionPending)
            for (diverged in listOf(true, false)) for (avoid in listOf(true, false)) {
                assertEquals(if (diverged || avoid) null else sid, old.verifiedAgyResumeId("1.5.31", diverged, avoid))
            }
        }
    }

    @Test fun durableRevisionRoundTripsButAnExplicitResetNeverInheritsOwnership() {
        val bytes = Json.encodeToString(ConversationCliSession.serializer(), revision)
        val restored = Json.decodeFromString(ConversationCliSession.serializer(), bytes)
        assertEquals(revision, restored)
        assertEquals(sid, restored.verifiedAgyResumeId(AgyRevisionStore.VERSION, false, true))
        val reset = restored.reset()
        assertNull(reset.agyRevision)
        assertNull(reset.agyRevisionProof)
        assertNull(reset.agyVersion)
        assertNull(reset.acpSessionId)
        assertFalse(reset.agyRevisionPending)
        assertTrue(reset.needsHistorySeed)
        assertEquals(revision.configValues, reset.configValues)
    }

    @Test fun onlyStableConversationTextMayBeMappedToTheNativeStore() {
        val user = UIMessage.user("出发")
        val assistant = UIMessage.assistant("到达")
        val invalid = listOf(
            user.copy(role = MessageRole.SYSTEM),
            user.copy(isSynthetic = true),
            user.copy(isContextCheckpoint = true),
            assistant.copy(stopReason = MessageStopReason.INCOMPLETE),
            UIMessage.user("  !echo"),
            UIMessage.user("\n/compact"),
            UIMessage.assistant("   "),
            user.copy(parts = listOf(UIMessagePart.Image("unused"))),
            assistant.copy(parts = listOf(UIMessagePart.Tool("id", "acp_read_file", "{}"))),
            assistant.copy(parts = listOf(UIMessagePart.Reasoning("private"))),
        )
        invalid.forEach { assertNull(it.agyRevisionText()) }
        assertEquals("/compact", UIMessage.assistant("/compact").agyRevisionText())
        assertEquals("甲\n乙🍃", assistant.copy(parts = listOf(
            UIMessagePart.Reasoning("private"), UIMessagePart.Text("甲\n"), UIMessagePart.Text("乙🍃"),
        )).agyRevisionText())
    }

    @Test fun selectedVersionFingerprintRoundTripsThroughStoredMessagesAndDeletion() {
        val source = Conversation(
            id = conversationId, assistantId = Uuid.random(), cliSession = revision,
            messageNodes = listOf(UIMessage.user("起点"), UIMessage.assistant("白塔"),
                UIMessage.user("远处"), UIMessage.assistant("石桥")).map { it.toMessageNode() },
        )
        val original = CliPrompts.historyFingerprint(source.currentMessages)
        var current = source
        val fingerprints = mutableSetOf(original)
        for ((pos, value) in listOf(0 to "终点", 1 to "红塔", 1 to "红塔")) {
            val selected = current.messageNodes[pos].currentMessage
            val (next, edited) = applyEditedMessageNodes(current.messageNodes, selected.id,
                listOf(UIMessagePart.Text(value)), isCli = false)
            assertTrue(edited)
            current = current.copy(messageNodes = next.map { node ->
                node.copy(messages = decodeStoredMessages(encodeStoredMessages(node.messages, 128 * 1024)))
            })
            assertEquals(source.messageNodes.map { it.id }, current.messageNodes.map { it.id })
            assertEquals(source.currentMessages.takeLast(2), current.currentMessages.takeLast(2))
            assertEquals(value, current.currentMessages[pos].agyRevisionText())
            assertTrue(fingerprints.add(CliPrompts.historyFingerprint(current.currentMessages)))
        }
        assertEquals(listOf(2, 3, 1, 1), current.messageNodes.map { it.messages.size })
        val versions = current.messageNodes[1].messages
        assertNotEquals(versions[1].id, versions[2].id)
        val after = checkNotNull(current.afterAgyVersionDeletion(versions[1].id))
        assertEquals(current.currentMessages, after.currentMessages)
        assertEquals(CliPrompts.historyFingerprint(current.currentMessages), CliPrompts.historyFingerprint(after.currentMessages))
        val restored = after.copy(messageNodes = after.messageNodes.map { it.copy(selectIndex = 0) })
        assertEquals(source.currentMessages, restored.currentMessages)
        assertEquals(original, CliPrompts.historyFingerprint(restored.currentMessages))
    }
}
