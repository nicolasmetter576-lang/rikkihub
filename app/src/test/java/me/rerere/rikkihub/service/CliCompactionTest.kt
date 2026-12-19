package me.rerere.rikkihub.service

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.ContextCheckpointKind
import me.rerere.ai.ui.ContextCheckpointMetadata
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.CompressionConfig
import me.rerere.rikkihub.data.board.BoardAgyHost
import me.rerere.rikkihub.data.cli.AcpConfigOption
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.AcpRuntimeInfo
import me.rerere.rikkihub.data.cli.AgyProfileStore
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliHistory
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.appendClearContextCheckpoint
import me.rerere.rikkihub.data.model.insertContextCheckpoint
import me.rerere.rikkihub.data.model.toMessageNode
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.uuid.Uuid

class CliCompactionTest {
    @get:Rule val temp = TemporaryFolder()

    private val cli = ConversationCliSession(CliAgent.AGY, acpSessionId = "old", usesSharedWorkspace = true)
    private val chat = Conversation(
        assistantId = Uuid.random(),
        cliSession = cli,
        messageNodes = listOf(
            UIMessage.user("EARLY").toMessageNode(), UIMessage.assistant("reply").toMessageNode(),
            UIMessage.user("LATE").toMessageNode(), UIMessage.assistant("second").toMessageNode(),
        ),
    )

    @Test fun imminentCheckpointCannotClipTheCurrentRequestOrItsAttachments() {
        val old = cli.copy(lastPromptModel = "gemini-4-hydrogen-high", lastPromptTokens = 550_000)
        val long = UIMessage.user("资料".repeat(24_000) + "继续方案一")
        val short = UIMessage.user("继续方案一")
        assertTrue(old.needsFreshAgyInput(long, null, 190_000))
        assertTrue(old.needsFreshAgyInput(short, long.toText(), 190_000))
        assertTrue(old.needsFreshAgyInput(short.copy(parts = listOf(UIMessagePart.Image("image"))), null, 190_000))
        assertFalse(old.needsFreshAgyInput(short, null, 190_000))
        val crowded = CliPrompts.transcript(List(12) { UIMessage.user("x".repeat(8192)) })
        assertTrue(old.needsFreshAgyInput(short, null, 190_000, history = crowded))
        val medium = UIMessage.user("x".repeat(12_000))
        assertTrue(old.needsFreshAgyInput(medium, null, 190_000))
        val neon = old.copy(lastPromptModel = "gemini-4-neon")
        assertFalse(neon.needsFreshAgyInput(medium, null, 190_000))
        assertTrue(neon.needsFreshAgyInput(medium, null, 190_000, 100_000))
        assertTrue(old.shouldProtectHistory("gemini-4-neon", 16))
        assertFalse(cli.needsFreshAgyInput(long, null, 190_000))
        val below = old.copy(lastPromptTokens = 225_000, lastPromptModel = "gemini-4-neon-high")
        assertFalse(below.needsFreshAgyInput(long, null, 190_000))
        assertTrue(below.needsFreshAgyInput(long, null, 190_000, 250_000))
        assertFalse(old.needsFreshAgyInput(long, null, 190_000, 800_000))
        assertTrue(below.shouldProtectHistory("gemini-4-neon", 16, 200_000))
        assertTrue(below.copy(modelId = "gemini-3.1-pro").needsFreshAgyInput(long, null, 190_000))
    }

    @Test fun checkpointProtectionTracksTheModelEvenWithAnUnchangedReportedWindow() {
        val previous = cli.copy(lastPromptTokens = 256_005, lastPromptModel = "gemini-4-neon-high")
        assertFalse(previous.shouldProtectHistory("gemini-4-carbon", 16))
        for (model in listOf("4-hydrogen-high", "4-argon", "3.1-pro-preview", "3.6-flash", "3.7-flash", "3.8-flash")) {
            assertTrue(model, previous.shouldProtectHistory("gemini-$model", 16))
        }
        val hydrogen = previous.copy(lastPromptModel = "gemini-4-hydrogen")
        assertTrue(hydrogen.shouldProtectHistory("gemini-4-neon", 16))
        assertFalse(hydrogen.copy(lastPromptTokens = 255_005).shouldProtectHistory("gemini-4-hydrogen", 16))
        assertFalse(previous.copy(lastPromptTokens = 511_005).shouldProtectHistory("gemini-4-neon", 16))
        assertTrue(previous.copy(lastPromptTokens = 512_005).shouldProtectHistory("gemini-4-neon", 16))
    }

    @Test fun cutKeepsWholeLastExchangeAndUndoRestoresFullConversation() {
        val cut = chat.cliSummaryRange()
        assertEquals(chat.messageNodes.take(2), cut)
        val after = chat.insertContextCheckpoint(cut.last().id, "recap")!!
        assertEquals(listOf("recap","LATE","second"), after.cliHistoryMessages().map { it.toText() })
        assertEquals("Earlier conversation summary", CliPrompts.transcript(after.cliHistoryMessages()).first().role)
        assertEquals(after.messageNodes.takeLast(2), after.cliSummaryRange())
        val noHistory = after.appendClearContextCheckpoint(ContextCheckpointMetadata(kind = ContextCheckpointKind.CLEAR))
        assertTrue(noHistory.cliHistoryMessages().isEmpty())
        assertTrue(noHistory.cliSummaryRange().isEmpty())
        val undone = revokeCheckpointNodes(after.messageNodes, after.messageNodes[2].id, false)!!.first
        assertEquals(chat.currentMessages, after.copy(messageNodes = undone).cliHistoryMessages())
        assertEquals(after.currentMessages, after.copy(cliSession = cli.copy(agentId = "third-party")).cliHistoryMessages())
    }

    @Test fun localShellAndPendingTextCannotBecomeSummarizedTurns() {
        val local = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Tool(
            toolCallId = "local", toolName = "shell", input = "{}",
            output = listOf(UIMessagePart.Text("PRIVATE_OUTPUT")),
            metadata = buildJsonObject { putJsonObject(AcpParts.META_KEY) { put("local", true) } },
        )))
        val pair = listOf(UIMessage.user("!PRIVATE_COMMAND").toMessageNode(), local.toMessageNode())
        assertTrue(chat.copy(messageNodes = pair).cliSummaryRange().isEmpty())
        assertTrue(chat.copy(messageNodes = chat.messageNodes.take(1)).cliSummaryRange().isEmpty())
        val first = chat.messageNodes.take(2)
        val extended = chat.copy(messageNodes = first + pair + chat.messageNodes.drop(2))
        assertEquals(first, extended.cliSummaryRange().withoutLocalCommands())
        assertEquals(first, chat.copy(messageNodes = chat.messageNodes.take(3)).cliSummaryRange())
    }

    @Test fun sameIdsCannotMaskContentChangesAndLiveOptionWins() {
        val frozen = CliCompaction(chat, BoardAgyHost.Target("host",null,CliAgent.BUILT_IN.first(),cli),
            CompressionConfig(), chat.cliSummaryRange(), false, "op", false, null)
        assertTrue(frozen.matches(chat))
        val changed = chat.messageNodes.first().let { n ->
            n.copy(messages = listOf(n.currentMessage.copy(parts = listOf(UIMessagePart.Text("replaced")))))
        }
        assertFalse(frozen.matches(chat.copy(messageNodes = listOf(changed) + chat.messageNodes.drop(1))))
        assertFalse(frozen.matches(chat.copy(cliSession = cli.copy(modelId = "new"))))
        assertFalse(frozen.matches(chat.copy(revision = 2)))
        val effective = cli.copy(modelId = "old").withLiveChoices(AcpRuntimeInfo(
            configOptions = listOf(AcpConfigOption("model","Model","model","neon",emptyList())),
        ))
        assertNull(effective.modelId)
        assertEquals("neon", effective.configValues["model"])
    }

    @Test fun projectedMountOnlyContainsCurrentPagesAndNotes() {
        val history = CliHistory(temp.newFolder("history"))
        history.write(chat.id, CliPrompts.transcript(chat.currentMessages))
        val files = history.filesDir(chat.id.toString())
        val notes = File(files, "notes.md").apply { writeText("PERSONAL_NOTES") }
        File(files,"messages/001.md").writeText("EARLY edit")
        File(files,"untracked.md").writeText("EARLY file")
        val after = chat.insertContextCheckpoint(chat.messageNodes[1].id, "recap")!!
        val cp = after.messageNodes[2].id
        val entries = CliPrompts.transcript(after.cliHistoryMessages())
        val ids = after.cliHistoryMessages().map { it.id }
        history.write(chat.id,entries,cp,ids)
        val mount = history.mountSource(chat.id,cp)
        assertNotEquals(files, mount)
        assertEquals(notes.readText(),File(mount,"notes.md").readText())
        assertFalse(mount.walk().filter { it.isFile }.any { "EARLY" in it.readText() })
        assertTrue(files.walk().filter { it.isFile }.any { "EARLY edit" in it.readText() })
        File(files,"messages/001.md").writeText("current user edit")
        history.write(chat.id,entries,cp,ids)
        assertEquals("current user edit",File(mount,"messages/001.md").readText())
        history.write(chat.id,entries,cp,ids.map { Uuid.random() })
        assertFalse(mount.walk().filter { it.isFile }.any { "current user edit" in it.readText() })
    }

    @Test fun onlyFailedOrEmptyTurnsCannotTriggerBillableCompaction() {
        val marker = CliAgent.BUILT_IN.first { it.id == CliAgent.AGY }.internalErrorMarker!!
        for (response in listOf("", "   ", "$marker test")) {
            val nodes = listOf(UIMessage.user("hello").toMessageNode(), UIMessage.assistant(response).toMessageNode())
            assertTrue(response, chat.copy(messageNodes = nodes).cliSummaryRange().isEmpty())
        }
    }

    @Test fun projectionDoesNotCleanOutsideDirectoriesReachedByASymlink() {
        val root = temp.newFolder("unsafe-history")
        val other = temp.newFolder("unrelated")
        val untouched = File(other, "keep.txt").apply { writeText("keep") }
        val dir = File(root,chat.id.toString()).apply { mkdirs() }
        java.nio.file.Files.createSymbolicLink(File(dir,"current").toPath(), other.toPath())
        val history = CliHistory(root)
        assertThrows(java.io.IOException::class.java) {
            history.write(chat.id, CliPrompts.transcript(chat.currentMessages), Uuid.random())
        }
        assertEquals("keep", untouched.readText())
    }

    @Test fun nativeReceiptRequiresNewMatchingCompletedCheckpoint() {
        val linux = temp.newFolder("rootfs")
        val log = File(linux, "root/.gemini/antigravity-cli/brain/sample/.system_generated/logs/transcript.jsonl")
        log.parentFile!!.mkdirs()
        val old = """{"type":"CHECKPOINT","status":"DONE","step_index":4,"source":"SYSTEM"}""" + "\n"
        val cmd = """{"type":"USER_INPUT","status":"DONE","step_index":5,"content":"<USER_REQUEST>\n/compact\n</USER_REQUEST>"}""" + "\n"
        val step = """{"type":"CHECKPOINT","status":"DONE","step_index":6,"source":"SYSTEM"}""" + "\n"
        log.writeText(old)
        val cursor = AgyProfileStore.compactCursor(linux,"sample")!!
        assertFalse(AgyProfileStore.compactConfirmed(linux,cursor))
        log.writeText(old+cmd+step.take(20))
        assertFalse(AgyProfileStore.compactConfirmed(linux,cursor))
        log.writeText(old+cmd.replace("/compact","/compact do more")+step)
        assertFalse(AgyProfileStore.compactConfirmed(linux,cursor))
        log.writeText(old+cmd+step.replace("DONE","FAILED"))
        assertFalse(AgyProfileStore.compactConfirmed(linux,cursor))
        log.writeText(old+cmd+step)
        assertTrue(AgyProfileStore.compactConfirmed(linux,cursor))
        log.writeText(cmd+step)
        assertFalse(AgyProfileStore.compactConfirmed(linux,cursor))
        assertNull(AgyProfileStore.compactCursor(linux,"../sample"))
    }
}
