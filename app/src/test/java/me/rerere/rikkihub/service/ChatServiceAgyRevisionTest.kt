package me.rerere.rikkihub.service

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.limitContext
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.AgyRevisionStore
import me.rerere.rikkihub.data.cli.CliInput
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
        agyVersion = "1.6.1",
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
                assertFailsWith<IllegalStateException> { state.verifiedAgyResumeId(true, avoid) }
                for (version in listOf(null, "1.5.31", "1.6.0", "1.6.1", "2.0.0-preview")) {
                    assertEquals(sid, state.copy(agyVersion = version).verifiedAgyResumeId(false, avoid))
                }
                for (invalid in listOf(state.copy(agentId = "other"), state.copy(acpSessionId = null),
                    state.copy(acpSessionId = " "))) {
                    assertFailsWith<IllegalStateException> { invalid.verifiedAgyResumeId(false, avoid) }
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
                val expected = if (diverged || (avoid && id != CliAgent.AGY)) null else sid
                assertEquals(expected, old.verifiedAgyResumeId(diverged, avoid))
            }
        }
    }

    @Test fun durableRevisionRoundTripsButAnExplicitResetNeverInheritsOwnership() {
        val bytes = Json.encodeToString(ConversationCliSession.serializer(), revision)
        val restored = Json.decodeFromString(ConversationCliSession.serializer(), bytes)
        assertEquals(revision, restored)
        assertEquals(sid, restored.verifiedAgyResumeId(false, true))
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

    @Test fun changesOnlyTheFinalProseAndKeepsLocalActionsOutOfNativeHistory() {
        val result = UIMessagePart.Tool("book", "read_file", "{}", listOf(UIMessagePart.Text("原始资料")))
        val executed = result.copy(metadata = buildJsonObject {
            put(AcpParts.META_KEY, buildJsonObject { put("local", true) })
        })
        val image = UIMessagePart.Image("content://fixture/reference")
        val question = UIMessage.user("问").copy(parts = listOf(
            UIMessagePart.Text("问"), image, UIMessagePart.Text("题"),
        ))
        val answer = UIMessage.assistant("答").copy(parts = listOf(
            UIMessagePart.Text("先看资料"), result, UIMessagePart.Text("答"),
            UIMessagePart.Reasoning("不进正文"), UIMessagePart.Text("案"),
        ))
        val shell = UIMessage.user("!ls")
        val card = UIMessage.assistant("").copy(parts = listOf(executed))
        val original = Conversation(assistantId = Uuid.random(), messageNodes =
            listOf(question, answer, shell, card, UIMessage.user("书签"), UIMessage.assistant("记住了")).map { it.toMessageNode() })
        assertEquals("问题", question.agyRevisionText())
        assertEquals("答案", answer.agyRevisionText())
        assertTrue(original.isAgyLocalCommand(shell.id))
        assertTrue(original.isAgyLocalCommand(card.id))
        assertFalse(original.isAgyLocalCommand(question.id))
        assertFailsWith<IllegalArgumentException> { original.editAgyText(shell.id, "改成别的命令") }
        val edited = original.editAgyText(answer.id, "新答案")
        assertEquals(listOf(UIMessagePart.Text("先看资料"), result, UIMessagePart.Text("新答案")),
            edited.currentMessages[1].parts)
        assertEquals(answer, edited.messageNodes[1].messages.first())
        assertEquals(original.messageNodes.drop(2), edited.messageNodes.drop(2))
        val entries = AgyHistoryEdit(original, edited, false).nativeRows(2, false) { error("no carry") }
        assertEquals(listOf("问题", "新答案", "书签", "记住了"), entries.map { it.after })
        assertTrue(entries.take(2).all { it.mixed })
        assertTrue(entries.drop(2).none { it.mixed })
        for (input in listOf("!别开门", "/续写", "   /compact", "/plan 这一段只是一句台词")) {
            val newQuestion = edited.editAgyText(question.id, input).currentMessages.first()
            assertTrue(newQuestion.literalInput)
            assertFalse(CliInput.isDirectCommand(newQuestion))
            assertEquals(input, newQuestion.agyRevisionText())
            assertEquals(listOf(image), newQuestion.parts.filterIsInstance<UIMessagePart.Image>())
        }
    }

    @Test fun cancelledAndUnsentQuestionsDoNotShiftOtherMessages() {
        val partial = UIMessage.assistant("答到这里").copy(stopReason = MessageStopReason.INCOMPLETE)
        val messages = listOf(UIMessage.user("写一段"), partial, UIMessage.user("中途停止"),
            UIMessage.user("继续"), UIMessage.assistant("尾声"), UIMessage.user("未曾发出"))
        val source = Conversation(assistantId = Uuid.random(), messageNodes = messages.map { it.toMessageNode() })
        val edited = source.editAgyText(messages[3].id, "往下写")
        val change = AgyHistoryEdit(source, edited, true)
        val rows = change.nativeRows(3, false) { error("no carry") }
        assertEquals(listOf("写一段", "答到这里", "中途停止", "", "往下写", "尾声"), rows.map { it.after })
        assertTrue(rows[1].interrupted && rows[3].interrupted)
        assertEquals(4, change.nativeStart(3, 2))
        assertEquals(messages.last(), edited.currentMessages.last())
        assertEquals(5, change.selected.size)
        assertEquals("答到这里", partial.agyRevisionText())
        val unsent = source.editAgyText(messages.last().id, "新草稿")
        assertFalse(AgyHistoryEdit(source, unsent, true).changedVersion)
    }

    @Test fun earlierCheckpointsAreKeptAndOnlyTheNativeSuffixIsRewritten() {
        val first = listOf(UIMessage.user("不再发给模型"), UIMessage.assistant("旧场景"))
        val checkpoint = UIMessage.assistant("").copy(isContextCheckpoint = true)
        val messages = first + checkpoint + listOf(UIMessage.user("改这里"), UIMessage.assistant("保留结局"))
        val source = Conversation(assistantId = Uuid.random(), messageNodes = messages.map { it.toMessageNode() })
        val edited = source.editAgyText(messages[3].id, "新地点")
        val layout = AgyHistoryEdit(source, edited, false)
        assertFalse(layout.changedBehindCheckpoint)
        assertEquals(listOf("新地点", "保留结局"), layout.nativeRows(1, false) { error("no carry") }.map { it.after })
        val covered = source.editAgyText(messages.first().id, "重新加入")
        assertTrue(AgyHistoryEdit(source, covered, false).changedBehindCheckpoint)
        val revoked = covered.copy(messageNodes = covered.messageNodes.filterNot { it.currentMessage.isContextCheckpoint })
        val restored = AgyHistoryEdit(source, revoked, false)
        val row = restored.nativeRows(1, true) { it.joinToString(" ") { m -> m.toRawText() } }.first()
        assertEquals("重新加入 旧场景", row.earlier)
        assertEquals("改这里", row.before)
        assertEquals(row.before, row.after)
    }

    @Test fun aNativeCompactionKeepsTheOriginalTurnNumbersOnBothSidesOfTheSummary() {
        val turns = (1..8).flatMap { listOf(UIMessage.user("继续"), UIMessage.assistant("段落 $it")) }
        val summary = UIMessage.assistant("前六轮摘要").copy(isContextCheckpoint = true)
        val nodes = (turns.take(12) + summary + turns.drop(12)).map { it.toMessageNode() }
        val before = Conversation(assistantId = Uuid.random(), messageNodes = nodes)
        val last = AgyHistoryEdit(before, before.editAgyText(turns[14].id, "!写尾声"), false)
        assertFalse(last.changedBehindCheckpoint)
        assertEquals(summary, last.selected.first())
        assertEquals(5, last.selected.size)
        val native = last.nativeRows(8, false) { error("no new prefix") }
        assertEquals(16, native.size)
        assertEquals(listOf(14), native.indices.filter { native[it].changed })
        assertEquals(14, last.nativeStart(8, 2))
        val earlier = before.editAgyText(turns[4].id, "/改写第三段")
        assertTrue(AgyHistoryEdit(before, earlier, false).changedBehindCheckpoint)
        val confirmed = earlier.copy(messageNodes = earlier.messageNodes.filterNot { it.currentMessage.isContextCheckpoint })
        val edited = AgyHistoryEdit(before, confirmed, false).nativeRows(8, true) { error("already native") }
        assertEquals(listOf(4), edited.indices.filter { edited[it].changed })
    }

    @Test fun preloadedAssistantAnnouncementsDoNotParticipateInNativeTurnMatching() {
        val prior = listOf(UIMessage.user("前文"), UIMessage.assistant("第一句"), UIMessage.assistant("追加说明"))
        val pair = listOf(UIMessage.user("继续"), UIMessage.assistant("结局"))
        val before = Conversation(assistantId = Uuid.random(), messageNodes = (prior + pair).map { it.toMessageNode() })
        val edit = AgyHistoryEdit(before, before.editAgyText(pair[0].id, "继续第二幕"), false)
        assertEquals(listOf("继续第二幕", "结局"), edit.nativeRows(1, false) { error("unaffected") }.map { it.after })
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
