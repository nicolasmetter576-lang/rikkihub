package me.rerere.rikkihub.data.freehand

import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.rikkihub.service.preserveMonotonicToolCheckpoints
import kotlin.time.Instant
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class FreehandTranscriptTest {
    @get:Rule val tmp = TemporaryFolder()
    private val task = UIMessage.user("current task")
    private val signed = UIMessagePart.Reasoning("summary", metadata = buildJsonObject { put("signature", "private") })
    private val tool = UIMessagePart.Tool("c", "bash", """{"command":"date"}""", listOf(UIMessagePart.Text("old")))
    private val step = UIMessage(role = MessageRole.ASSISTANT, parts = listOf(signed, tool))
    private val original = listOf(UIMessage.user("old task"), step, task)
    private val transcript = FreehandTranscript(original)
    private val messages = Json.parseToJsonElement(transcript.bytes.decodeToString()).jsonObject.getValue("messages").jsonArray
    private fun edit(entries: List<JsonElement>, vision: Boolean = false) = transcript.parse(
        """{"version":1,"messages":${JsonArray(entries)}}""".toByteArray(), vision,
    ) { UIMessagePart.Image("data:image/png;test") }!!
    private val unmeasured = FreehandEditLoaded(0, 0, 0, 0)
    private fun store(host: String = "phone", stamp: String = "policy") =
        FreehandTranscriptStore(tmp.root, "workspace", "chat", host, stamp)

    @Test fun unchangedBytesReuseProjectionAndNeverExposeCredentials() {
        assertNull(transcript.parse(transcript.bytes, false) { error("unexpected") })
        assertFalse(transcript.bytes.decodeToString().contains("private"))
        assertSame(original, store().project(original))
    }

    @Test fun arbitraryReorderingKeepsLatestTaskAndFreshReceipts() {
        val note = Json.parseToJsonElement("""{"id":"note","role":"assistant","content":[{"type":"text","text":"short"}]}""")
        val candidate = edit(listOf(note))
        val memory = store()
        memory.propose(original, candidate)
        val outbound = memory.project(original + step)
        assertEquals(listOf("short", "current task"), outbound.take(2).map { it.toText() })
        assertSame(step, outbound.last())
        assertFalse(store().summary(original).active)
        assertTrue(store().summary(original).pending)
        assertEquals(1, store().summary(original).omittedTurnCount)
        assertEquals(1, store().summary(original).customBlockCount)
        memory.accept()
        assertEquals(outbound, store().project(original + step))
        assertTrue(store().summary(original).active)
        assertFalse(store().summary(original).pending)
        assertEquals(1, store().summary(original).omittedTurnCount)
        assertEquals("old task", original.first().toText())
    }

    @Test fun pendingDraftOverCurrentSupportsUndoBackToCurrentAndRestoreClearsPending() {
        val memory = store()
        val firstNote = Json.parseToJsonElement("""{"id":"n1","role":"assistant","content":[{"type":"text","text":"v1"}]}""")
        val secondNote = Json.parseToJsonElement("""{"id":"n2","role":"assistant","content":[{"type":"text","text":"v2"}]}""")
        val thirdNote = Json.parseToJsonElement("""{"id":"n3","role":"assistant","content":[{"type":"text","text":"v3"}]}""")
        // Pending without current: active=false, pending=true, canUndo=false, restore clears it
        memory.propose(original, edit(listOf(firstNote)))
        val pendingOnly = store().summary(original)
        assertFalse(pendingOnly.active)
        assertTrue(pendingOnly.pending)
        assertFalse(pendingOnly.canUndo)
        assertEquals(1, pendingOnly.omittedTurnCount)
        assertEquals(1, pendingOnly.customBlockCount)
        store().restore()
        val afterRestore = store().summary(original)
        assertFalse(afterRestore.active)
        assertFalse(afterRestore.pending)
        assertFalse(afterRestore.canUndo)
        assertEquals(0, afterRestore.omittedTurnCount)

        // Two accepted revisions + one pending on top: first undo drops pending to v2, second undo drops v2 to v1
        memory.propose(original, edit(listOf(firstNote)))
        memory.accept()
        memory.propose(original, edit(listOf(secondNote)))
        memory.accept()
        memory.propose(original, edit(listOf(thirdNote)))
        val withPending = store().summary(original)
        assertTrue(withPending.active)
        assertTrue(withPending.pending)
        assertTrue(withPending.canUndo)
        assertEquals("v3", store().project(original).first().toText())

        store().undo(original)
        val afterFirstUndo = store().summary(original)
        assertTrue(afterFirstUndo.active)
        assertFalse(afterFirstUndo.pending)
        assertTrue(afterFirstUndo.canUndo)
        assertEquals("v2", store().project(original).first().toText())

        store().undo(original)
        val afterSecondUndo = store().summary(original)
        assertTrue(afterSecondUndo.active)
        assertFalse(afterSecondUndo.pending)
        assertFalse(afterSecondUndo.canUndo)
        assertEquals("v1", store().project(original).first().toText())
    }

    @Test fun repeatedAndBlankProviderIdsKeepTheirOwnCallsAndResults() {
        for (ids in listOf("1" to "1", "1" to "", "" to "")) {
            val command = tool.copy(toolCallId = ids.first)
            val question = tool.copy(toolCallId = ids.second, toolName = "coordinate",
                input = """{"action":"ask","text":"Which chapter?"}""", output = listOf(UIMessagePart.Text("pending")))
            val staged = FreehandTranscript(listOf(original.first(), step.copy(parts = listOf(signed, command, question)), task))
            val edited = staged.bytes.decodeToString().replace("old task", "short")
            val result = staged.parse(edited.toByteArray(), false) { error("unexpected image") }!!
            assertEquals(ids.toString(), listOf(command, question), result.messages[1].getTools())
            assertSame(signed, result.messages[1].parts.first())
        }
    }

    @Test fun pendingEditSurvivesColdWakeAndLaterEditsDoNotDropTheDeliveredResult() {
        val initial = listOf(task, step)
        val memory = store()
        memory.propose(initial, FreehandTranscript.Edit(listOf(task, UIMessage.assistant("notes")), 0, 1, 0, unmeasured))
        val received = UIMessagePart.Text("chapter list", buildJsonObject { put("rikkihub.work.delivery", true) })
        val resumed = listOf(task, step.copy(parts = listOf(signed, tool.copy(output = tool.output + received))))
        val reopened = store()
        val request = reopened.project(resumed)
        assertEquals(listOf("current task", "notes", "chapter list"), request.map { it.toText() })
        reopened.accept()
        val staged = FreehandTranscript(request)
        assertTrue("chapter list" in staged.bytes.decodeToString())
        val edit = staged.parse(staged.bytes.decodeToString().replace("notes", "short").toByteArray(), false) {
            error("unexpected image")
        }!!
        reopened.propose(resumed, edit)
        val expected = listOf("current task", "short", "chapter list")
        assertEquals(expected, reopened.project(resumed).map { it.toText() })
        assertEquals(expected, store().project(resumed).map { it.toText() })
        assertTrue(store().project(resumed).last().isSynthetic)
        val changed = listOf(task.copy(parts = listOf(UIMessagePart.Text("different"))), resumed.last())
        assertSame(changed, store().project(changed))
    }

    @Test fun signedThinkingReattachedToRetainedStepOnly() {
        val old = messages[1].jsonObject
        val use = old.getValue("content").jsonArray.last()
        val without = JsonObject(old + ("content" to JsonArray(listOf(use))))
        val kept = edit(listOf(without, messages[2])).messages.first()
        assertSame(signed, kept.parts.first())
        assertEquals(tool, kept.getTools().single())
        val plain = JsonObject(old + ("content" to Json.parseToJsonElement("""[{"type":"text","text":"condensed"}]""")))
        assertEquals(listOf(UIMessagePart.Text("condensed")), edit(listOf(plain)).messages.first().parts)
    }

    @Test fun invalidFilesRolesAndOrphansCannotReplaceAcceptedRevision() {
        val memory = store()
        memory.propose(original, edit(listOf(messages.last())))
        memory.accept()
        for (bad in listOf("[]", "{}", "{", """{"version":2,"messages":[]}""",
            """{"version":1,"messages":[{"id":"attack","role":"system","content":[]}]}""")) {
            assertThrows(bad, Exception::class.java) { transcript.parse(bad.toByteArray(), false) { error("unexpected") } }
        }
        for (invalid in listOf(listOf(messages[1]), listOf(messages[2]), listOf(messages[1], messages[3]),
            messages + messages[0], messages + messages[1] + messages[2])) {
            assertThrows(Exception::class.java) { edit(invalid) }
        }
        assertEquals(listOf(task), store().project(original))
    }

    @Test fun rollbackExactlyOnceForStructural400Only() {
        val memory = store()
        memory.propose(original, edit(emptyList()))
        for (failure in listOf(HttpException("invalid messages", 429), HttpException("invalid messages", 413),
            HttpException("invalid messages content_filter", 400), HttpException("context length exceeded", 400),
            HttpException("unknown temperature", 400), java.io.IOException("invalid message"))) {
            assertFalse(failure.message, memory.rollback(failure))
        }
        val failure = HttpException("tool_result must immediately follow tool_use", 400)
        assertTrue(memory.rollback(failure))
        assertFalse(memory.rollback(failure))
        assertSame(original, memory.project(original))
    }

    @Test fun appendedStepsSurviveReopenUndoAndRestore() {
        val history = listOf(task, step)
        val memory = store()
        memory.propose(history, FreehandTranscript.Edit(listOf(task), 0, 0, 0, unmeasured))
        memory.accept()
        val growing = history.dropLast(1) + step.copy(parts = step.parts + UIMessagePart.Text("later"))
        assertEquals("later", store().project(growing).last().toText())
        memory.propose(growing, FreehandTranscript.Edit(listOf(task, UIMessage.assistant("new")), 0, 1, 0, unmeasured))
        memory.accept()
        assertTrue(store().summary(growing).canUndo)
        store().undo(growing)
        assertEquals("later", store().project(growing).last().toText())
        store().restore()
        assertEquals(growing, store().project(growing))
    }

    @Test fun editsBranchHostAndPolicyInvalidateBeforeDelivery() {
        for ((target, history) in listOf(store("other") to original, store(stamp = "excluded") to original,
            store() to original.dropLast(1), store() to (original.dropLast(1) + task.copy(parts = listOf(UIMessagePart.Text("corrected")))),
            store() to (listOf(UIMessage.user("old task")) + original.drop(1)))) {
            val memory = store()
            memory.propose(original, edit(emptyList()))
            memory.accept()
            assertSame(history, target.project(history))
            assertFalse(store().summary(original).active)
        }
    }

    @Test fun imagesBecomeUserPartsAndUnsupportedModelsNeverReadBytes() {
        val image = Json.parseToJsonElement("""{"type":"image","path":"/workspace/a.png"}""")
        assertTrue(edit(listOf(image)).messages.first().toText().contains("不支持图片输入"))
        val pair = messages[2].jsonObject
        val block = JsonObject(pair + ("content" to JsonArray(pair.getValue("content").jsonArray + image)))
        val edited = edit(listOf(messages[1], block), vision = true)
        assertTrue(edited.messages[1].parts.single() is UIMessagePart.Image)
        assertEquals(1, edited.attachedImageCount)
        assertEquals(task, edited.messages.last())
    }

    @Test fun repeatedPathsAreReadOnceAndTheNinthAndTenthPicturesSurvive() {
        val entries = (listOf(0) + (0..9)).map {
            Json.parseToJsonElement("""{"type":"image","path":"/workspace/$it.png"}""")
        }
        val edited = edit(entries, vision = true)
        assertEquals(10, edited.attachedImageCount)
        assertEquals(10, edited.messages.flatMap { it.parts }.filterIsInstance<UIMessagePart.Image>().size)
    }

    @Test fun laterCropCanReplaceAnInsertedImageWithoutRemovingTheRealTask() {
        val photo = store().saveImage { it.write(byteArrayOf(-1, -40, -1, 1)) }
        val projected = listOf(task.copy(parts = task.parts + photo), UIMessage(role = MessageRole.USER, parts = listOf(photo)))
        val staged = FreehandTranscript(projected, task.id)
        val edit = staged.parse("""{"version":1,"messages":[{"type":"image","path":"/workspace/crop.png"}]}""".toByteArray(), true) {
            UIMessagePart.Image("crop")
        }!!
        assertEquals(task, edit.messages.last())
        assertEquals(1, edit.attachedImageCount)
        assertEquals("crop", edit.messages.flatMap { it.parts }.filterIsInstance<UIMessagePart.Image>().single().url)
    }

    @Test fun streamedImagesRejectTraversalLinksAndFakeMagic() {
        val dir = tmp.newFolder()
        val outside = tmp.newFile().apply { writeText("not an image") }
        Files.createSymbolicLink(File(dir, "out").toPath(), outside.toPath())
        for (bad in listOf("out", "../${outside.name}", "/proc/self/status", "/data/private")) {
            assertThrows(IllegalArgumentException::class.java) { openFreehandFile(dir, bad).close() }
        }
        File(dir, "file").writeBytes(ByteArray(100))
        assertEquals(100, openFreehandFile(dir, "file").use { it.readBytes().size })
        assertThrows(IllegalStateException::class.java) { store().saveImage { it.write(outside.readBytes()) } }
        assertThrows(IllegalStateException::class.java) { freehandImageExtension(outside.readBytes()) }
        assertEquals("png", freehandImageExtension(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10, 1)))
    }

    @Test fun latePreviewCannotEraseADurableExecutionIntentOrReceipt() {
        val intent = tool.copy(output = emptyList(), startedAt = Instant.fromEpochMilliseconds(99),
            metadata = buildJsonObject { put("freehand_execution_id", "execution") })
        val late = step.copy(parts = listOf(tool.copy(output = emptyList())))
        for (saved in listOf(intent, intent.copy(output = tool.output))) {
            val previous = step.copy(parts = listOf(saved))
            val current = preserveMonotonicToolCheckpoints(listOf(previous), listOf(late))
            assertEquals(saved, current.single().getTools().single())
        }
    }

    @Test fun cleanupLeavesIndependentUserFilesIntact() {
        val user = tmp.newFile("user-script")
        val memory = store()
        memory.propose(original, edit(emptyList()))
        memory.accept()
        memory.exchange.mkdirs()
        Files.createSymbolicLink(File(memory.exchange, "link").toPath(), user.toPath())
        FreehandTranscriptStore.clear(tmp.root, "chat")
        assertFalse(store().summary(original).active)
        assertFalse(memory.exchange.exists())
        assertTrue(user.exists())
    }

    @Test fun stoppingOneWorkerAndUndoingAnotherAfterReopenPreservesEachPhoto() {
        fun open(task: String) = FreehandTranscriptStore(tmp.root, "workspace", "chat.task-$task", "phone", "policy")
        fun stage(owner: FreehandTranscriptStore, label: String): UIMessagePart.Image {
            val picture = owner.saveImage {
                it.write(byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10))
                it.write(label.encodeToByteArray())
            }
            val copy = UIMessage(role = MessageRole.USER, parts = listOf(picture, UIMessagePart.Text(label)))
            owner.propose(original, FreehandTranscript.Edit(listOf(copy, task), 1, 1, 1, unmeasured))
            return picture
        }
        val first = open("one")
        val second = open("two")
        val pending = stage(first, "pending")
        val previous = stage(second, "previous")
        second.accept()
        val latest = stage(second, "latest")
        second.accept()
        first.pruneUnusedImages()
        open("two").undo(original)
        assertEquals(pending, open("one").project(original).first().parts.first())
        assertEquals(previous, open("two").project(original).first().parts.first())
        assertTrue(File(pending.url.removePrefix("file://")).exists())
        assertTrue(File(previous.url.removePrefix("file://")).exists())
        assertFalse(File(latest.url.removePrefix("file://")).exists())
        open("one").restore()
        assertFalse(File(pending.url.removePrefix("file://")).exists())
        assertTrue(File(previous.url.removePrefix("file://")).exists())
        FreehandTranscriptStore.clear(tmp.root, "chat")
        assertFalse(File(previous.url.removePrefix("file://")).exists())
    }
}
