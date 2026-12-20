package me.rerere.rikkihub.data.ai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonArray
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.WORKSPACE_READ_FILE_HARD_JSON_LIMIT
import me.rerere.rikkihub.data.ai.tools.formatReadFileJson
import me.rerere.rikkihub.data.repository.WorkspaceTextWindow
import me.rerere.rikkihub.data.workspace.WorkspaceRequestCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import kotlin.uuid.Uuid

class WorkspaceReadFileReadbackReproTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `discover and read all listed files without shell even when another tool already uses the search name`() = runBlocking {
        WorkspaceToolFixture(tempFolder.root, BuiltinToolIds.WORKSPACE_READ_FILE).use { fixture ->
            val files = listOf("卷一.md", "卷一.md ", "卷\n二.md") + List(601) { "篇名 ${it + 1}.md" }
            val root = fixture.workspaceFiles.resolve("档案").apply { mkdirs() }
            files.forEachIndexed { index, name -> root.resolve(name).writeText("chapter $index") }
            val snapshot = fixture.snapshot(mapOf(BuiltinToolIds.WORKSPACE_READ_FILE to ToolOverride(name = "workspace_search")), "档案")
            val tools = snapshot.tools.associateBy { it.name }
            assertEquals(setOf("workspace_search", "workspace_search_2", "workspace_list_files"), tools.keys)
            val read = tools.getValue("workspace_search")
            val entries = mutableListOf<String>()
            var cursor: String? = null
            do {
                val args = buildJsonObject { cursor?.let { put("cursor", it) } }
                val result = tools.getValue("workspace_list_files").execute(args).single() as UIMessagePart.Text
                val page = Json.parseToJsonElement(result.text).jsonObject
                assertFalse("stable tree restarted", "restarted" in page)
                entries += page.getValue("entries").jsonArray.map { it.jsonObject.getValue("path").jsonPrimitive.content }
                cursor = page["nextCursor"]?.jsonPrimitive?.content
                assertTrue(entries.size <= files.size)
            } while (cursor != null)
            assertEquals(files.size, entries.size)
            assertEquals(files.map { "/workspace/档案/$it" }.toSet(), entries.toSet())
            for ((index, name) in files.take(3).withIndex()) {
                assertEquals("chapter $index", read.read("/workspace/档案/$name").getValue("text").jsonPrimitive.content)
            }
            assertTrue("entries" in read.read("/workspace/档案"))
        }
    }

    @Test
    fun `editing the first chapter never starves later paths during enumeration or search`() = runBlocking {
        WorkspaceToolFixture(tempFolder.root, BuiltinToolIds.WORKSPACE_READ_FILE).use { fixture ->
            val paths = (1..601).map { "%04d 章节.md".format(it) }
            for (name in paths) fixture.workspaceFiles.resolve(name).writeText("刀锋贴地。")
            for (tool in fixture.snapshot().tools.filter { it.name in setOf("workspace_list_files", "workspace_search") }) {
                val seen = mutableListOf<String>()
                var cursor: String? = null
                do {
                    val searching = tool.name == "workspace_search"
                    val args = buildJsonObject {
                        cursor?.let { put("cursor", it) }
                        if (searching) put("query", "刀锋")
                    }
                    val result = (tool.execute(args).single() as UIMessagePart.Text).text
                    val page = Json.parseToJsonElement(result).jsonObject
                    if (cursor != null) {
                        val changed = page.getValue("recheck").jsonArray.map { it.jsonObject.getValue("path").jsonPrimitive.content }
                        assertTrue("/workspace/" + paths.first() in changed)
                    }
                    val rows = page.getValue(if (searching) "matches" else "entries").jsonArray
                    seen += rows.map { it.jsonObject.getValue("path").jsonPrimitive.content }
                    cursor = page["nextCursor"]?.jsonPrimitive?.content
                    fixture.workspaceFiles.resolve(paths.first()).appendText("续")
                    assertTrue(seen.size <= paths.size)
                } while (cursor != null)
                assertEquals(paths.map { "/workspace/$it" }, seen)
            }
        }
    }

    @Test
    fun `900 paths and 160 changes deliver both lists without truncating the cursor`() = runBlocking {
        WorkspaceToolFixture(tempFolder.root, BuiltinToolIds.WORKSPACE_READ_FILE).use { fixture ->
            val names = List(900) { "章节%04d-长文件名-正文“.md".format(it) }
            for (name in names) fixture.workspaceFiles.resolve(name).writeText("刀锋贴地。")
            val search = fixture.snapshot().tools.single { it.name == "workspace_search" }
            var cursor: String? = null
            val seen = mutableListOf<String>()
            val changes = mutableListOf<String>()
            val positions = hashSetOf<String>()
            do {
                val result = search.execute(buildJsonObject {
                    put("query", "刀锋")
                    cursor?.let { put("cursor", it) }
                }).single() as UIMessagePart.Text
                assertTrue("response length ${result.text.length}", result.text.length <= WORKSPACE_READ_FILE_HARD_JSON_LIMIT)
                val page = Json.parseToJsonElement(result.text).jsonObject
                seen += page.getValue("matches").jsonArray.map { it.jsonObject.getValue("path").jsonPrimitive.content }
                changes += page["recheck"]?.jsonArray.orEmpty().map { it.jsonObject.getValue("path").jsonPrimitive.content }
                if (cursor == null) names.take(160).forEach { fixture.workspaceFiles.resolve(it).appendText("续") }
                cursor = page["nextCursor"]?.jsonPrimitive?.content
                cursor?.let { assertTrue("cursor repeated", positions.add(it)) }
            } while (cursor != null)
            assertEquals(names.map { "/workspace/$it" }, seen)
            assertEquals(names.take(160).map { "/workspace/$it" }.toSet(), changes.toSet())
        }
    }

    @Test
    fun `a search continues inside one file and across files with exact offsets and no silent binary skips`() = runBlocking {
        WorkspaceToolFixture(tempFolder.root, BuiltinToolIds.WORKSPACE_READ_FILE).use { fixture ->
            val first = fixture.workspaceFiles.resolve("a.txt")
            val data = "x".repeat(8191) + "武斗🎯\r\n" + "武斗🎯\n".repeat(510)
            first.writeText(data)
            fixture.workspaceFiles.resolve("b.txt").writeText("末尾武斗")
            fixture.workspaceFiles.resolve("c.bin").writeText("武斗\u0000")
            val tool = fixture.snapshot().tools.single { it.name == "workspace_search" }
            suspend fun query(cursor: String?) = Json.parseToJsonElement((tool.execute(buildJsonObject {
                put("query", "武斗")
                cursor?.let { put("cursor", it) }
            }).single() as UIMessagePart.Text).text).jsonObject
            var page = query(null)
            val start = page.getValue("nextCursor").jsonPrimitive.content
            val found = mutableListOf<Pair<String, Int>>()
            while (true) {
                assertFalse("stable page restarted", "restarted" in page)
                page.getValue("matches").jsonArray.forEach { row ->
                    val obj = row.jsonObject
                    if ("offset" in obj) found += obj.getValue("path").jsonPrimitive.content to obj.getValue("offset").jsonPrimitive.content.toInt()
                }
                val cursor = page["nextCursor"]?.jsonPrimitive?.content ?: break
                assertTrue(found.size <= 512)
                page = query(cursor)
            }
            assertEquals(1, page.getValue("unreadable").jsonPrimitive.intOrNull)
            assertEquals(false, page.getValue("complete").jsonPrimitive.booleanOrNull)
            assertEquals(Regex("武斗").findAll(data).map { "/workspace/a.txt" to it.range.first }.toList() + ("/workspace/b.txt" to 2), found)
            first.writeText("正文已改变")
            assertTrue("recheck" in query(start))
        }
    }

    @Test
    fun `reading a large escaped JSON file returns a bounded page to the model`() = runBlocking {
        WorkspaceToolFixture(tempFolder.root, BuiltinToolIds.WORKSPACE_READ_FILE).use { workspace ->
            val prefix = "{\"data\":\""
            val suffix = "\"}"
            val escapes = """\\\"""".repeat(11_000)
            val source = prefix + escapes + "x".repeat(45_000 - prefix.length - escapes.length - suffix.length) + suffix
            File(workspace.workspaceFiles, "large.json").writeText(source)

            val output = runTool(
                workspace, BuiltinToolIds.WORKSPACE_READ_FILE, input = """{"path":"/workspace/large.json"}""",
            )

            assertFalse("A file page must reach the model without outer truncation", output.contains("[Tool output truncated:"))
            assertTrue("The encoded page must fit under the tool output cap", output.length < 32_768)
            val page = Json.parseToJsonElement(output).jsonObject
            assertTrue(page["hasMore"]?.jsonPrimitive?.booleanOrNull == true)
            val nextOffset = page["nextOffset"]?.jsonPrimitive?.intOrNull ?: 0
            assertTrue("The next page must advance within the source file", nextOffset in 1 until source.length)
            assertEquals(source.substring(0, nextOffset), page.getValue("text").jsonPrimitive.content)
            assertTrue(workspace.outputsDir.listFiles().orEmpty().isEmpty())
        }
    }

    @Test
    fun `saved output directs the model to read file pages when shell is disabled`() = runBlocking {
        WorkspaceToolFixture(tempFolder.root, BuiltinToolIds.WORKSPACE_READ_FILE).use { workspace ->
            val text = "x".repeat(40_000)
            val largeOutput = echoTool("large_output").copy(execute = { listOf(UIMessagePart.Text(text)) })

            val notice = runTool(workspace, largeOutput.name, extraTools = listOf(largeOutput))

            val saved = workspace.outputsDir.listFiles().orEmpty().single()
            assertEquals(text, saved.readText())
            assertTrue(notice.contains("${WorkspaceRequestCapabilities.TOOL_OUTPUTS_GUEST_PATH}/${saved.name}"))
            assertTrue(notice.contains(BuiltinToolIds.WORKSPACE_READ_FILE))
            assertTrue("The readback instructions must specify the offset parameter", notice.contains("offset"))
            assertTrue("The readback instructions must say how to advance", notice.contains("nextOffset"))
            assertFalse(notice.contains("head -n"))
            assertFalse(notice.contains("cat "))
            assertEquals(text, readPages(workspace.snapshot().tools.single { it.name == BuiltinToolIds.WORKSPACE_READ_FILE }, "/tool_outputs/${saved.name}", text.length))
        }
    }

    @Test
    fun `ordinary text round trips across pages`() = runBlocking {
        val source = "Plain text with a line break.\n".repeat(2_000).take(50 * 1024)
        assertPagedRoundTrip("plain.txt", source)
    }

    @Test
    fun `a single escaped JSON line round trips across pages`() = runBlocking {
        val unit = """\\\"中文😀"""
        val prefix = "{\"content\":\""
        val suffix = "\"}"
        val payloadBytes = 50 * 1024 - prefix.length - suffix.length
        val unitBytes = unit.toByteArray().size
        val source = prefix + unit.repeat(payloadBytes / unitBytes) + "x".repeat(payloadBytes % unitBytes) + suffix
        assertPagedRoundTrip("escaped.json", source)
    }

    @Test
    fun `a large max chars request still fills at most the encoded JSON budget`() = runBlocking {
        WorkspaceToolFixture(tempFolder.root, BuiltinToolIds.WORKSPACE_READ_FILE).use { workspace ->
            val source = "\"".repeat(50_000)
            File(workspace.workspaceFiles, "quotes.txt").writeText(source)
            val page = workspace.snapshot().tools.single { it.name == BuiltinToolIds.WORKSPACE_READ_FILE }.read("/workspace/quotes.txt", maxChars = Int.MAX_VALUE)
            val end = page.getValue("nextOffset").jsonPrimitive.intOrNull!!
            assertEquals(source.take(end), page.getValue("text").jsonPrimitive.content)
            assertTrue(page.toString().length in (WORKSPACE_READ_FILE_HARD_JSON_LIMIT - 1)..WORKSPACE_READ_FILE_HARD_JSON_LIMIT)
        }
    }

    @Test
    fun `unpaginated files that fit the JSON budget use the original response shape`() = runBlocking {
        WorkspaceToolFixture(tempFolder.root, BuiltinToolIds.WORKSPACE_READ_FILE).use { workspace ->
            val tool = workspace.snapshot().tools.single { it.name == BuiltinToolIds.WORKSPACE_READ_FILE }
            val schema = tool.parameters() as InputSchema.Obj
            assertEquals(listOf("path"), schema.required)
            assertEquals(setOf("path", "offset", "max_chars", "cursor"), schema.properties.keys)
            val filename = "short.txt"
            val path = "/workspace/$filename"
            for (length in listOf(0, 25_000, 29_950)) {
                val source = "a".repeat(length)
                File(workspace.workspaceFiles, filename).writeText(source)
                val output = tool.read(path)
                assertEquals(listOf("path", "text"), output.keys.toList())
                assertEquals(path, output.getValue("path").jsonPrimitive.content)
                assertEquals(source, output.getValue("text").jsonPrimitive.content)
            }
        }
    }

    @Test
    fun `an offset inside a surrogate pair is aligned and a one character page advances`() = runBlocking {
        WorkspaceToolFixture(tempFolder.root, BuiltinToolIds.WORKSPACE_READ_FILE).use { workspace ->
            File(workspace.workspaceFiles, "emoji.txt").writeText("a😀b")
            val tool = workspace.snapshot().tools.single { it.name == BuiltinToolIds.WORKSPACE_READ_FILE }
            val path = "/workspace/emoji.txt"
            val first = tool.read(path, offset = 2, maxChars = 1)
            assertEquals(1, first.getValue("offset").jsonPrimitive.intOrNull)
            assertEquals(2, first.getValue("returnedChars").jsonPrimitive.intOrNull)
            assertEquals("😀", first.getValue("text").jsonPrimitive.content)
            val nextOffset = first.getValue("nextOffset").jsonPrimitive.intOrNull!!
            assertEquals(3, nextOffset)
            val last = tool.read(path, offset = nextOffset, maxChars = 1)
            assertEquals("b", last.getValue("text").jsonPrimitive.content)
            assertEquals(false, last.getValue("hasMore").jsonPrimitive.booleanOrNull)
            assertNull(last["nextOffset"])
        }
    }

    @Test
    fun `explicit reads of empty files and past EOF return bounded empty pages`() = runBlocking {
        WorkspaceToolFixture(tempFolder.root, BuiltinToolIds.WORKSPACE_READ_FILE).use { workspace ->
            File(workspace.workspaceFiles, "empty.txt").writeText("")
            File(workspace.workspaceFiles, "end.txt").writeText("abc")
            val tool = workspace.snapshot().tools.single { it.name == BuiltinToolIds.WORKSPACE_READ_FILE }
            for ((path, total) in listOf("/workspace/empty.txt" to 0, "/workspace/end.txt" to 3)) {
                val page = tool.read(path, offset = 10)
                assertEquals(listOf("path", "offset", "returnedChars", "totalChars", "hasMore", "text"), page.keys.toList())
                assertEquals(total, page.getValue("offset").jsonPrimitive.intOrNull)
                assertEquals(total, page.getValue("totalChars").jsonPrimitive.intOrNull)
                assertEquals(0, page.getValue("returnedChars").jsonPrimitive.intOrNull)
                assertEquals(false, page.getValue("hasMore").jsonPrimitive.booleanOrNull)
                assertEquals("", page.getValue("text").jsonPrimitive.content)
            }
        }
    }

    @Test
    fun `impossible JSON budgets produce bounded errors for empty and nonempty pages`() {
        val budget = WORKSPACE_READ_FILE_HARD_JSON_LIMIT
        val impossiblePath = "/" + "a".repeat(budget)
        val empty = WorkspaceTextWindow(0, "", 0)
        val emptyError = assertThrows(IllegalStateException::class.java) {
            formatReadFileJson(impossiblePath, empty, 0, 1, allowWholeFile = false)
        }
        assertTrue(emptyError.message.orEmpty().contains("JSON limit"))
        assertTrue(emptyError.message.orEmpty().length < 200)

        val minimum = """{"path":"/","offset":0,"returnedChars":0,"totalChars":3,"hasMore":true,"nextOffset":0,"text":""}"""
        val leavesNoRoomForText = "/" + "a".repeat(budget - minimum.length)
        val codePointError = assertThrows(IllegalStateException::class.java) {
            formatReadFileJson(leavesNoRoomForText, WorkspaceTextWindow(0, "😀z", 3), 0, 1, allowWholeFile = false)
        }
        assertTrue(codePointError.message.orEmpty().contains("JSON limit"))
        assertTrue(codePointError.message.orEmpty().length < 200)
    }

    @Test
    fun `invalid pagination parameters and image pagination fail before reading`() = runBlocking {
        WorkspaceToolFixture(tempFolder.root, BuiltinToolIds.WORKSPACE_READ_FILE).use { workspace ->
            val tool = workspace.snapshot().tools.single { it.name == BuiltinToolIds.WORKSPACE_READ_FILE }
            for (invalid in listOf("-1", "1.5", "\"1\"", "true", "{}")) {
                tool.assertReadFails("""{"path":"/workspace/no-file.txt","offset":$invalid}""", "offset must be a non-negative integer")
            }
            for (invalid in listOf("0", "-1", "1.5", "\"1\"", "[]")) {
                tool.assertReadFails("""{"path":"/workspace/no-file.txt","max_chars":$invalid}""", "max_chars must be a positive integer")
            }
            File(workspace.workspaceFiles, "null-opts.txt").writeText("hello")
            val nullOpts = Json.parseToJsonElement(
                (tool.execute(Json.parseToJsonElement("""{"path":"/workspace/null-opts.txt","offset":null,"max_chars":null}""")).single() as UIMessagePart.Text).text
            ).jsonObject
            assertEquals(listOf("path", "text"), nullOpts.keys.toList())
            assertEquals("hello", nullOpts.getValue("text").jsonPrimitive.content)
            for (pageArg in listOf("\"offset\":0", "\"max_chars\":1")) {
                tool.assertReadFails("""{"path":"/workspace/no-image.png",$pageArg}""", "only supported for text files")
            }
            val longPath = "/workspace/" + "x".repeat(WORKSPACE_READ_FILE_HARD_JSON_LIMIT)
            tool.assertReadFails("""{"path":"$longPath"}""", "JSON limit")
        }
    }

    @Test
    fun `pages cross eight MiB without losing a surrogate pair or the final text`() = runBlocking {
        WorkspaceToolFixture(tempFolder.root, BuiltinToolIds.WORKSPACE_READ_FILE).use { workspace ->
            val tool = workspace.snapshot().tools.single { it.name == BuiltinToolIds.WORKSPACE_READ_FILE }
            val boundary = 8 * 1024 * 1024
            RandomAccessFile(File(workspace.workspaceFiles, "large.txt"), "rw").use {
                it.seek(boundary.toLong() - 1)
                it.write("🎯末尾".encodeToByteArray())
            }
            val first = tool.read("/workspace/large.txt", boundary - 1, 1)
            assertEquals("🎯", first.getValue("text").jsonPrimitive.content)
            val last = tool.read("/workspace/large.txt", first.getValue("nextOffset").jsonPrimitive.intOrNull)
            assertEquals("末尾", last.getValue("text").jsonPrimitive.content)
            assertEquals(false, last.getValue("hasMore").jsonPrimitive.booleanOrNull)
        }
    }

    private suspend fun assertPagedRoundTrip(name: String, source: String) {
        WorkspaceToolFixture(tempFolder.root, BuiltinToolIds.WORKSPACE_READ_FILE).use { workspace ->
            File(workspace.workspaceFiles, name).writeText(source)
            assertEquals(source, readPages(workspace.snapshot().tools.single { it.name == BuiltinToolIds.WORKSPACE_READ_FILE }, "/workspace/$name", source.length))
        }
    }

    private suspend fun readPages(tool: Tool, path: String, total: Int): String = buildString {
        var offset = 0
        do {
            val page = tool.read(path, offset)
            assertEquals(offset, page.getValue("offset").jsonPrimitive.intOrNull)
            assertEquals(total, page.getValue("totalChars").jsonPrimitive.intOrNull)
            val text = page.getValue("text").jsonPrimitive.content
            assertTrue(text.isNotEmpty())
            assertFalse(text.first().isLowSurrogate())
            assertFalse(text.last().isHighSurrogate())
            assertEquals(text.length, page.getValue("returnedChars").jsonPrimitive.intOrNull)
            append(text)
            offset += text.length
            val hasMore = offset < total
            assertEquals(hasMore, page.getValue("hasMore").jsonPrimitive.booleanOrNull)
            assertEquals(offset.takeIf { hasMore }, page["nextOffset"]?.jsonPrimitive?.intOrNull)
            val keys = listOf("path", "offset", "returnedChars", "totalChars", "hasMore") +
                (if (hasMore) listOf("nextOffset") else emptyList()) + "text"
            assertEquals(keys, page.keys.toList())
        } while (hasMore)
    }

    private suspend fun Tool.read(path: String, offset: Int? = null, maxChars: Int? = null) =
        execute(buildJsonObject {
            put("path", path)
            offset?.let { put("offset", it) }
            maxChars?.let { put("max_chars", it) }
        }).single().let { it as UIMessagePart.Text }.text.let { output ->
            assertTrue("Encoded JSON is ${output.length} characters", output.length <= WORKSPACE_READ_FILE_HARD_JSON_LIMIT)
            Json.parseToJsonElement(output).jsonObject
        }

    private suspend fun Tool.assertReadFails(input: String, message: String) {
        val error = runCatching { execute(Json.parseToJsonElement(input)) }.exceptionOrNull()
        assertTrue("Expected '$message', got $error", error?.message?.contains(message) == true)
        assertTrue(error!!.message.orEmpty().length < 200)
    }

    private suspend fun runTool(
        workspace: WorkspaceToolFixture,
        toolName: String,
        input: String = "{}",
        extraTools: List<Tool> = emptyList(),
    ): String {
        val workspaceSnapshot = workspace.snapshot()
        assertEquals(setOf(BuiltinToolIds.WORKSPACE_READ_FILE, BuiltinToolIds.WORKSPACE_LIST_FILES, BuiltinToolIds.WORKSPACE_SEARCH), workspaceSnapshot.tools.map { it.name }.toSet())
        assertTrue(workspaceSnapshot.capabilities.canSaveToolOutputs)
        val tools = workspaceSnapshot.tools + extraTools
        val snapshot = workspaceSnapshot.toChatToolSnapshot().copy(tools = tools, bindings = tools.associateBy { it.name })
        val callId = "readback"
        val provider = ScriptedProvider(ArrayDeque(listOf(toolStepScript(callId, toolName, input), textStepScript("done"))))
        val model = testChatModel()

        testGenerationLoop(provider, FakeContext(workspace.appFiles)).generateTextObserved(
            settings = testSettings(model),
            model = model,
            messages = listOf(UIMessage.user("Read the output")),
            assistant = testAssistant(),
            conversationId = Uuid.random(),
            toolSnapshotProvider = { snapshot },
        ).toList()

        return provider.sentToolText(callId)
    }
}
