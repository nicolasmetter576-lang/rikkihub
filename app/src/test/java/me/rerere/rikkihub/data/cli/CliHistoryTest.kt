package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.rikkihub.service.cliContextBlock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import kotlin.uuid.Uuid

class CliHistoryTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val at = LocalDateTime(2026, 12, 5, 14, 3)

    private fun entries(vararg bodies: String) = bodies.mapIndexed { index, body ->
        CliPrompts.TranscriptEntry(index + 1, if (index % 2 == 0) "User" else "Assistant", at, body)
    }

    private fun history() = CliHistory(temp.newFolder("antihistory"))

    private fun CliHistory.file(id: Uuid, path: String) = File(filesDir(id.toString()), path)

    private fun assertFitsOneRead(files: Map<String, String>) {
        for ((path, content) in files) {
            val bytes = content.toByteArray().size
            val lines = content.count { it == '\n' }
            assertTrue("$path has $bytes bytes", bytes <= CliHistory.FILE_BYTES)
            assertTrue("$path has $lines lines", lines <= CliHistory.FILE_LINES)
        }
    }

    @Test
    fun everyGeneratedFileFitsInOneReadWhateverTheMessagesLookLike() {
        val longChinese = "旅人推开酒馆的木门，炉火映着墙上的旧地图。".repeat(15_000) // one 300k-char line
        val manyLines = (1..5_000).joinToString("\n") { "line $it 🙂" }
        val files = CliHistory.render(entries("开场设定：$longChinese", manyLines, "short", "😀".repeat(30_000)), notesBytes = 0)
        assertFitsOneRead(files)
        // The first user message is kept whole, across as many parts as it takes
        val firstParts = files.filterKeys { it.startsWith("first-message") }
        assertTrue(firstParts.keys.toString(), firstParts.size > 1)
        val rebuilt = firstParts.values.joinToString("") { part ->
            part.removePrefix(CliHistory.GENERATED_HEADER).lines()
                .filterNot { it.startsWith("## #1 ") }.joinToString("\n").trim()
        }
        assertEquals("开场设定：$longChinese", rebuilt.replace("\n", ""))
        assertTrue(files.getValue(CliHistory.INDEX), files.getValue(CliHistory.INDEX).contains("first-message-${firstParts.size}.md"))
        // Every message is somewhere under messages/, in order
        val segments = files.filterKeys { it.startsWith("messages/") }.values.joinToString("")
        listOf("## #1 ", "## #2 ", "## #3 ", "## #4 ").zipWithNext().forEach { (a, b) ->
            assertTrue("$a before $b", segments.indexOf(a) in 0 until segments.indexOf(b))
        }
    }

    @Test
    fun recentHoldsTheNewestMessagesAndTheIndexPointsAtEverything() {
        val bodies = (1..400).map { "message $it " + "x".repeat(300) }.toTypedArray()
        val files = CliHistory.render(entries(*bodies), notesBytes = 12)
        assertFitsOneRead(files)
        val recent = files.getValue(CliHistory.RECENT)
        assertTrue(recent.contains("## #400 "))
        assertFalse(recent.contains("## #1 "))
        val index = files.getValue(CliHistory.INDEX)
        assertTrue(index, index.contains("notes.md: the user's own notes for this conversation (12 bytes). Read it first."))
        assertTrue(index, index.contains("all 400 messages in order"))
        assertTrue(index, index.contains("messages/001.md: #1 to #"))
        assertTrue(index, index.contains("A user message there begins: \"message 1 xxx"))
    }

    @Test
    fun anIndexTooLongForOneReadFallsBackToRanges() {
        // Short messages fill a file by lines: enough of them make more files than one index can list
        val files = CliHistory.render(entries(*Array(170_000) { "m$it" }), notesBytes = 0)
        assertFitsOneRead(files)
        val index = files.getValue(CliHistory.INDEX)
        assertTrue(index, index.contains("all 170000 messages in order, in "))
        assertTrue(index, index.contains("It is empty now."))
    }

    @Test
    fun editedPagesFollowTheirSourceAcrossRepaginationWithoutOriginalCopies() {
        val history = history()
        val id = Uuid.random()
        val original = entries("RETRACTED_OPENING", "plan one")
        history.publish(id, original, original)
        history.file(id, "messages/001.md").writeText("Edited prompt and proposal")
        history.file(id, "notes.md").writeText("Remember the user note")
        for (round in 1..2) {
            val more = original + entries("what next?", "approved").map { it.copy(number = it.number + 2) }
            val effective = history.deliveryEntries(id, more)
            assertFalse(effective.any { "RETRACTED_OPENING" in it.body })
            assertTrue(effective.any { "Edited prompt and proposal" in it.body })
            history.publish(id, more, effective)
            val mount = history.mountSource(id, id)
            assertFalse(mount.walk().filter { it.isFile }.any { "RETRACTED_OPENING" in it.readText() })
            assertTrue("approved" in File(mount, "recent.md").readText())
            assertEquals("Remember the user note", File(mount, "notes.md").readText())
        }
        history.publish(id, emptyList(), emptyList(), isolated = true)
        assertTrue(history.mountSource(id, id).list()!!.isEmpty())
        assertEquals("Remember the user note", history.file(id, "notes.md").readText())
    }

    @Test
    fun unchangedLegacyArchiveCanBeClaimedOnceAfterMoreTurns() {
        val history = history()
        val original = entries("question", "proposal").map { it.copy(messageId = Uuid.random()) }
        val longer = original + CliPrompts.TranscriptEntry(3, "User", at, "continue", Uuid.random())
        for (checkpoint in listOf(null, Uuid.random())) {
            val id = Uuid.random()
            val state = legacyArchive(history, id, original, checkpoint)
            val baseline = state.readText()
            val segment = history.file(id, "messages/001.md")
            val page = segment.readText()
            assertFalse(history.ownsArchive(id, "current"))
            assertFalse(history.adoptGeneratedArchive(id, "current", longer, Uuid.random()))
            assertFalse(history.adoptGeneratedArchive(id, "current", longer.map { it.copy(body = "other") }, checkpoint))
            if (checkpoint != null) {
                assertFalse(history.adoptGeneratedArchive(id, "current", longer.map { it.copy(messageId = Uuid.random()) }, checkpoint))
            }
            assertEquals(baseline, state.readText())
            assertTrue(history.adoptGeneratedArchive(id, "current", longer, checkpoint))
            assertEquals(page, segment.readText())
            assertTrue(history.ownsArchive(id, "current"))
            assertFalse(history.adoptGeneratedArchive(id, "other", longer, checkpoint))
            assertFalse(history.ownsArchive(id, "other"))
            segment.writeText("updated after upgrade")
            val effective = history.deliveryEntries(id, longer, checkpoint)
            assertEquals(listOf("updated after upgrade", "continue"), effective.map { it.body })
        }
    }

    @Test
    fun legacyArchiveNeverAdoptsUnknownOrEditedFilesEvenWithMatchingMessages() {
        val history = history()
        val original = entries("question", "proposal").map { it.copy(messageId = Uuid.random()) }
        val checkpoint = Uuid.random()
        for (change in listOf("notes.md", "index.md", "recent.md", "messages/001.md", "first-message.md",
            "unknown.md", "messages/unknown.md", "missing", "link", "extension")) {
            val id = Uuid.random()
            val state = legacyArchive(history, id, original, checkpoint)
            val recent = history.file(id, "recent.md")
            when (change) {
                "missing" -> Files.delete(recent.toPath())
                "link" -> {
                    Files.delete(recent.toPath())
                    Files.createSymbolicLink(recent.toPath(), history.file(id, "messages/001.md").toPath())
                }
                "extension" -> state.writeText(state.readText().dropLast(1) + ",\"unknown\":true}")
                else -> history.file(id, change).writeText("private text")
            }
            val before = state.readText()
            assertFalse(change, history.adoptGeneratedArchive(id, "current", original, checkpoint))
            assertFalse(change, history.ownsArchive(id, "current"))
            assertEquals(change, before, state.readText())
            history.publish(id, original, original, checkpoint, isolated = true, owner = "current")
            assertFalse(change, history.mountSource(id, checkpoint).walk().filter { it.isFile }.any { "private text" in it.readText() })
        }
    }

    private fun legacyArchive(
        history: CliHistory,
        id: Uuid,
        original: List<CliPrompts.TranscriptEntry>,
        checkpoint: Uuid?,
    ): File {
        history.write(id, original, checkpoint, if (checkpoint == null) emptyList() else original.map { it.messageId!! })
        val state = File(history.filesDir(id.toString()).parentFile, "state.json")
        val values = Json.parseToJsonElement(state.readText()).jsonObject
        state.writeText(JsonObject(values.filterKeys { it in setOf("files", "checkpoint", "messages") }).toString())
        return state
    }

    @Test
    fun restoredConversationCannotAdoptEarlierOwnersNotes() {
        val history = history()
        val id = Uuid.random()
        val original = entries("earlier", "reply")
        val replacement = entries("imported", "answer")
        history.publish(id, original, original, owner = "old")
        val preview = history.previewStamp(id)
        history.file(id, "notes.md").writeText("private notes")
        assertFalse(preview == history.previewStamp(id))
        assertTrue(history.ownsArchive(id, "old"))
        assertFalse(history.ownsArchive(id, "restored"))
        assertThrows(java.io.IOException::class.java) {
            history.publish(id, replacement, replacement, owner = "restored")
        }
        history.publish(id, replacement, replacement, isolated = true, owner = "restored")
        assertTrue(history.ownsArchive(id, "old"))
        assertEquals("private notes", history.readUserNotes(id))
        assertFalse(history.mountSource(id, id).walk().filter { it.isFile }.any { "private notes" in it.readText() })
    }

    @Test
    fun editedArchiveCannotRaceAPreparedRequestOrChangeAnIsolatedView() {
        val history = history()
        val id = Uuid.random()
        val original = entries("retained", "old")
        history.publish(id, original, original)
        val pending = history.deliveryEntries(id, original)
        history.file(id, "recent.md").writeText("manually revised")
        assertThrows(java.io.IOException::class.java) { history.publish(id, original, pending) }
        history.file(id, "notes.md").writeText("private notes")
        val restricted = entries("retained")
        history.publish(id, restricted, restricted, isolated = true)
        val text = history.mountSource(id, id).walk().filter { it.isFile }.joinToString { it.readText() }
        assertFalse("manually revised" in text || "private notes" in text)
        assertTrue("retained" in text)
    }

    @Test
    fun cursorReadsEachCodePointOnceAndCannotBeReusedAcrossBindings() {
        val body = "首🙂开端" + "日🧡".repeat(1_000) + "后记"
        val entries = entries(body)
        val result = StringBuilder()
        var cursor: String? = null
        do {
            val page = CliHistory.readTranscriptRange(entries, 1, 1, 510, cursor, "active")
            assertTrue(page.length <= 510)
            assertFalse("�" in page)
            result.append(page.substringAfter('\n').substringBeforeLast("\n\n[History"))
            val previous = cursor
            cursor = page.substringAfter("cursor=", "").substringBefore(']').ifEmpty { null }
            if (cursor != null) {
                assertFalse(previous == cursor)
                assertTrue("expired" in CliHistory.readTranscriptRange(entries, 1, 1, 510, cursor, "next"))
            }
        } while (cursor != null && result.length <= body.length)
        assertEquals(body, result.toString())
    }

    @Test
    fun inlineHistoryHonorsTheLastAvailableByteAndKeepsReadFileHintsOptional() {
        val data = entries("方案🙂", "修改日历文件", "confirm", "内容".repeat(7400))
        val full = CliHistory.buildInlineHistory(data, fileGuide = "")
        val size = full.blockText.toByteArray().size
        assertFalse(full.truncated)
        assertTrue("修改日历文件" in full.blockText)
        for (maxBytes in listOf(0, 1, 218, 391, 512, size - 1, size, size + 1)) {
            val result = CliHistory.buildInlineHistory(data, maxBytes = maxBytes, fileGuide = "")
            assertTrue(result.blockText.toByteArray().size <= maxBytes)
            assertEquals(maxBytes < size, result.truncated)
            if (result.truncated && result.blockText.isNotEmpty()) {
                assertTrue("/.antihistory/index.md" in result.blockText)
                assertFalse("history_read" in result.blockText)
            }
        }
        val agent = CliAgent.BUILT_IN.first { it.id == CliAgent.AGY }
        val event = buildJsonObject {
            put("type", "resource")
            putJsonObject("resource") { put("text", "\n".repeat(88_000)) }
        }
        assertEquals(CliHistory.INLINE_HISTORY_MAX_BYTES, CliHistory.historyBudget(agent, "", listOf(event)))
        assertEquals(CliHistory.INLINE_HISTORY_MAX_BYTES, CliHistory.historyBudget(agent, "a".repeat(600_000), listOf(event)))
        val capped = agent.copy(maxMessageBytes = 180_000, maxTurnBytes = 720_000)
        assertEquals(180_000 - event.toString().toByteArray().size - 2, CliHistory.historyBudget(capped, "", listOf(event)))
        assertEquals(0, CliHistory.historyBudget(capped, "a".repeat(600_000), listOf(event)))
    }

    @Test
    fun nothingToCarryWritesNothing() {
        val history = history()
        val id = Uuid.random()
        assertFalse(history.write(id, emptyList()))
        assertFalse(File(history.filesDir(id.toString()).parentFile, "state.json").exists())
        assertEquals(emptySet<String>(), history.ids.value)
    }

    @Test
    fun unchangedFilesKeepTheUsersEditsAndChangedOnesAreRewritten() {
        val history = history()
        val id = Uuid.random()
        assertTrue(history.write(id, entries("hello", "hi there")))
        assertEquals(setOf(id.toString()), history.ids.value)
        val segment = history.file(id, "messages/001.md")
        val recent = history.file(id, CliHistory.RECENT)
        segment.writeText("my rewrite of the old part")
        recent.writeText("my edit of recent")
        history.file(id, "first-message.md").delete()

        // Same messages: edits stay, a missing file comes back
        history.write(id, entries("hello", "hi there"))
        assertEquals("my rewrite of the old part", segment.readText())
        assertEquals("my edit of recent", recent.readText())
        assertTrue(history.file(id, "first-message.md").readText().contains("hello"))

        // A new message: the files holding it are rewritten
        history.write(id, entries("hello", "hi there", "and now?"))
        assertTrue(recent.readText().contains("and now?"))
        assertTrue(segment.readText().contains("and now?"))
    }

    @Test
    fun notesAreCreatedOnceAndNeverOverwritten() {
        val history = history()
        val id = Uuid.random()
        history.write(id, entries("hello"))
        val notes = history.file(id, CliHistory.NOTES)
        assertEquals(CliHistory.NOTES_TEMPLATE, notes.readText())
        assertTrue(history.file(id, CliHistory.INDEX).readText().contains("It is empty now."))

        notes.writeText("Mira is the bard. Keep it light.")
        history.write(id, entries("hello", "again"))
        assertEquals("Mira is the bard. Keep it light.", notes.readText())
        assertTrue(history.file(id, CliHistory.INDEX).readText().contains("(32 bytes). Read it first."))
    }

    @Test
    fun aUsersFileAtAGeneratedNameIsKeptAside() {
        val history = history()
        val id = Uuid.random()
        history.mountSource(id)
        history.file(id, CliHistory.RECENT).writeText("mine")
        history.write(id, entries("hello"))
        assertEquals("mine", history.file(id, "recent (1).md").readText())
        assertTrue(history.file(id, CliHistory.RECENT).readText().contains("hello"))
    }

    @Test
    fun segmentsNoLongerNeededGoUnlessTheUserEditedThem() {
        val history = history()
        val id = Uuid.random()
        val long = Array(200) { "m$it " + "z".repeat(1_000) }
        history.write(id, entries(*long))
        val second = history.file(id, "messages/002.md")
        val third = history.file(id, "messages/003.md")
        assertTrue(second.exists() && third.exists())
        third.writeText("kept: I edited this")

        // Branch switch back to a short chat
        history.write(id, entries("hello"))
        assertFalse(second.exists())
        assertEquals("kept: I edited this", third.readText())
    }

    @Test
    fun linksTheAgentLeftAreReplacedNotFollowed() {
        val history = history()
        val id = Uuid.random()
        val outside = temp.newFolder("outside")
        File(outside, "001.md").writeText("not yours")
        history.mountSource(id)
        Files.createSymbolicLink(history.file(id, "messages").toPath(), outside.toPath())
        Files.createSymbolicLink(history.file(id, CliHistory.INDEX).toPath(), File(outside, "001.md").toPath())

        history.write(id, entries("hello"))
        assertTrue(history.file(id, "messages").isDirectory && !Files.isSymbolicLink(history.file(id, "messages").toPath()))
        assertFalse(Files.isSymbolicLink(history.file(id, CliHistory.INDEX).toPath()))
        assertEquals("not yours", File(outside, "001.md").readText())

        // Deleting does not follow a link either
        Files.createSymbolicLink(history.file(id, "escape").toPath(), outside.toPath())
        history.delete(id.toString())
        assertFalse(history.filesDir(id.toString()).parentFile!!.exists())
        assertEquals("not yours", File(outside, "001.md").readText())
        assertEquals(emptySet<String>(), history.ids.value)
    }

    @Test
    fun sweepKeepsFoldersOfConversationsThatStillExist() = runBlocking {
        val root = temp.newFolder("antihistory")
        val history = CliHistory(root)
        val kept = Uuid.random()
        val gone = Uuid.random()
        history.write(kept, entries("a"))
        history.write(gone, entries("b"))
        history.mountSource(Uuid.random()) // started but never written

        val reloaded = CliHistory(root).apply { load() }
        assertEquals(setOf(kept.toString(), gone.toString()), reloaded.ids.value)
        reloaded.sweep { it == kept.toString() }
        assertEquals(listOf(kept.toString()), root.list()!!.toList())
        assertEquals(setOf(kept.toString()), reloaded.ids.value)
    }

    @Test
    fun theMountSourceIsCanonicalEvenUnderALinkedRoot() {
        // Android's filesDir is /data/user/0/<pkg>/files, a link to /data/data/<pkg>/files; a required bind refuses a
        // source whose canonical path differs (ProotLauncher), which failed every agent start on the emulator.
        val real = temp.newFolder("data-data")
        val linked = File(temp.root, "data-user-0").toPath()
        Files.createSymbolicLink(linked, real.toPath())
        val source = CliHistory(File(linked.toFile(), CliHistory.DIR)).mountSource(Uuid.random())
        assertTrue(source.isDirectory)
        assertEquals(source.canonicalFile, source.absoluteFile.normalize())
    }

    @Test
    fun historyPromptDefaultsToTheBuiltInGuideAndStoredSettingsKeepWorking() {
        assertTrue(CliHistoryPrompt().enabled)
        assertEquals(CliHistory.GUIDE, CliHistoryPrompt(guide = "   ").effectiveGuide)
        assertEquals("Read /.antihistory first.", CliHistoryPrompt(guide = "  Read /.antihistory first.\n").effectiveGuide)
        val json = kotlinx.serialization.json.Json { ignoreUnknownKeys = true }
        assertEquals(CliHistoryPrompt(enabled = false), json.decodeFromString<CliHistoryPrompt>("{\"enabled\":false}"))
        assertEquals(CliHistoryPrompt(), json.decodeFromString<CliHistoryPrompt>("{}"))
    }

    @Test
    fun onlyReadsInsideTheHistoryFolderGoWithoutAsking() {
        fun call(kind: String, vararg paths: String, raw: String? = null) = buildJsonObject {
            put("kind", kind)
            putJsonArray("locations") { paths.forEach { add(buildJsonObject { put("path", it) }) } }
            if (raw != null) putJsonObject("rawInput") { put("Path", raw) }
        }
        // agy 1.5.24 on the emulator: {"kind":"read","locations":[{"path":"/.antihistory/index.md"}],"rawInput":{"Path":…}}
        assertTrue(CliHistory.isHistoryRead(call("read", "/.antihistory/index.md", raw = "/.antihistory/index.md")))
        assertTrue(CliHistory.isHistoryRead(call("read", raw = "/.antihistory/messages/001.md")))
        assertFalse(CliHistory.isHistoryRead(call("edit", "/.antihistory/notes.md")))
        assertFalse(CliHistory.isHistoryRead(call("read", "/workspace/secret.txt")))
        assertFalse(CliHistory.isHistoryRead(call("read", "/.antihistory/index.md", raw = "/root/.ssh/id_rsa")))
        assertFalse(CliHistory.isHistoryRead(call("read", "/.antihistory/../root/.ssh/id_rsa")))
        assertFalse(CliHistory.isHistoryRead(call("read", "/.antihistory-other/x")))
        assertFalse(CliHistory.isHistoryRead(call("read", ".antihistory/index.md")))
        assertFalse(CliHistory.isHistoryRead(call("read")))
    }

    @Test
    fun contextBlocksEndWithABlankLineSoTheUsersWordsStartOnTheirOwn() {
        val joined = listOf(cliContextBlock(CliHistory.GUIDE), cliContextBlock("<book_locks>\nx\n</book_locks>\n"))
            .joinToString("") { it.getValue("text").jsonPrimitive.content } + "Tell me a story."
        assertTrue(joined, joined.contains("The user's new message follows.\n\n<book_locks>"))
        assertTrue(joined, joined.endsWith("</book_locks>\n\nTell me a story."))
    }
}
