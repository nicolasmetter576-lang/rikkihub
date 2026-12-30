package me.rerere.rikkihub.data.ai

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolConcurrency
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import kotlin.uuid.Uuid
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.workspace.UpstreamCaptureTruncation
import me.rerere.rikkihub.data.workspace.upstreamCaptureTruncation
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.MAX_OUTPUT_CHARS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ToolOutputPersistFailureReproTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun `tool output persistence failure keeps preview and non-text parts without overwriting tool result`() = runBlocking {
        val appFiles = temp.newFolder("app-files")
        val effects = AtomicInteger()
        val imagePart = UIMessagePart.Image(url = "file:///synthetic/chart.png")

        val sideEffectTool = Tool(
            name = BuiltinToolIds.WORKSPACE_SHELL,
            description = "synthetic large tool",
            parameters = { InputSchema.Obj(JsonObject(emptyMap()), required = emptyList()) },
            execute = {
                effects.incrementAndGet()
                listOf(UIMessagePart.Text(largeOutput), imagePart)
            },
        )

        WorkspaceToolFixture(appFiles, BuiltinToolIds.WORKSPACE_SHELL).use { fixture ->
            val workspaceSnapshot = fixture.snapshot()
            assertTrue(workspaceSnapshot.capabilities.canSaveToolOutputs)
            val tools = listOf(sideEffectTool)
            val snapshot = workspaceSnapshot.toChatToolSnapshot().copy(
                tools = tools,
                bindings = tools.associateBy { it.name },
            )
            // Replace tool_outputs directory with a regular file so persistence deterministically fails.
            val blockingEntry = File(appFiles, FileFolders.TOOL_OUTPUTS)
            assertTrue(blockingEntry.deleteRecursively())
            blockingEntry.writeText("blocking-regular-file")

            val model = testChatModel()
            val provider = ScriptedProvider(
                ArrayDeque(
                    listOf(
                        toolStepScript(toolCallId = "call_persist_fail", toolName = BuiltinToolIds.WORKSPACE_SHELL),
                        textStepScript("model saw preview"),
                    )
                )
            )
            val loop = testGenerationLoop(provider, FakeContext(appFiles))

            withTimeout(15_000) {
                loop.generateTextObserved(
                    settings = testSettings(model),
                    model = model,
                    messages = listOf(UIMessage.user("run command")),
                    assistant = testAssistant(),
                    conversationId = Uuid.random(),
                    toolSnapshotProvider = { snapshot },
                ).toList()
            }

            assertEquals("Side-effect tool must execute once", 1, effects.get())
            assertEquals("Loop must continue to next model step", 2, provider.streamMessages.size)

            val sentTool = provider.streamMessages.last()
                .flatMap { it.getTools() }
                .single { it.toolCallId == "call_persist_fail" }
            val sentText = sentTool.output.filterIsInstance<UIMessagePart.Text>().single().text
            val sentImages = sentTool.output.filterIsInstance<UIMessagePart.Image>()

            assertTrue("Preview head must be preserved when persistence fails, got: ${sentText.take(300)}", sentText.contains("PREVIEW-HEAD-MARKER"))
            assertEquals("Non-text parts must be preserved when persistence fails", listOf(imagePart), sentImages)
            assertFalse("Persistence failure must not overwrite tool output with execution error JSON", sentText.trimStart().startsWith("{\"error\":"))
            assertFalse("Must not claim full output was saved", sentText.contains("Full output saved to:"))
            assertTrue(sentText.contains("tool outputs directory is unavailable"))
            assertFalse("Must not leak host appFiles path to model", sentText.contains(appFiles.absolutePath))
        }
    }

    @Test
    fun `partial write failure keeps the preview and leaves existing files alone`() = runBlocking {
        val appFiles = temp.newFolder()
        val outputs = File(appFiles, FileFolders.TOOL_OUTPUTS).apply { mkdirs() }
        val existing = File(outputs, "existing.txt").apply { writeText("original content") }
        val loop = emptyLoop(appFiles).apply {
            toolOutputWriter = { file, text ->
                file.writeText(text.take(100))
                assertTrue(file.name.startsWith(".tmp-") && file.extension == "part")
                assertEquals(listOf(existing), outputs.listFiles()!!.filter { it.extension == "txt" })
                throw IOException("ENOSPC: /synthetic/secret\nline2")
            }
        }

        val notice = loop.truncateLargeOutput()

        assertEquals(listOf(existing), outputs.listFiles()!!.toList())
        assertEquals("original content", existing.readText())
        assertTrue(notice.contains("failed (insufficient storage space)."))
        assertFalse(notice.contains("/synthetic/secret"))
        assertFalse(notice.contains("line2"))
        assertFalse(notice.contains("Full output saved"))
        assertEquals(largeOutput.take(4 * 1024), notice.substringAfter("\n\n"))
    }

    @Test
    fun `symbolic link in place of tool outputs is rejected`() = runBlocking {
        val appFiles = temp.newFolder()
        val outside = temp.newFolder()
        val link = File(appFiles, FileFolders.TOOL_OUTPUTS).toPath()
        Files.createSymbolicLink(link, outside.toPath())
        try {
            val notice = emptyLoop(appFiles).truncateLargeOutput()

            assertTrue(notice.contains("failed (tool outputs directory is unavailable)."))
            assertEquals(largeOutput.take(4 * 1024), notice.substringAfter("\n\n"))
            assertTrue(outside.listFiles()!!.isEmpty())
            assertTrue(Files.isSymbolicLink(link))
        } finally {
            Files.deleteIfExists(link)
        }
    }

    @Test
    fun `cancellation during writing propagates and removes the unpublished temporary file`() = runBlocking {
        val appFiles = temp.newFolder()
        val outputs = File(appFiles, FileFolders.TOOL_OUTPUTS)
        val writerStarted = CompletableDeferred<Unit>()
        val finishWriting = CompletableDeferred<Unit>()
        val cancellationObserved = CompletableDeferred<CancellationException>()
        val loop = emptyLoop(appFiles).apply {
            toolOutputWriter = { file, text ->
                file.writeText(text.take(100))
                // A file write can return normally after the job was cancelled.
                withContext(NonCancellable) {
                    writerStarted.complete(Unit)
                    finishWriting.await()
                    file.appendText(text.drop(100))
                }
            }
        }

        withTimeout(10_000) {
            val writing = async {
                try {
                    loop.truncateLargeOutput()
                } catch (cancelled: CancellationException) {
                    cancellationObserved.complete(cancelled)
                    throw cancelled
                }
            }
            try {
                writerStarted.await()
                assertTrue(outputs.listFiles()!!.single().name.startsWith(".tmp-"))
                writing.cancel(CancellationException("cancelled during tool output write"))
            } finally {
                finishWriting.complete(Unit)
            }
            writing.join()
            assertEquals("cancelled during tool output write", cancellationObserved.await().message)
        }
        assertTrue(outputs.listFiles()!!.isEmpty())
    }

    @Test
    fun `a persistence failure lets the other tool in the parallel segment finish`() = runBlocking {
        val appFiles = temp.newFolder()
        val siblingStarted = CompletableDeferred<Unit>()
        val failedOutputPublished = CompletableDeferred<Unit>()
        val large = echoTool(BuiltinToolIds.WORKSPACE_SHELL).copy(
            concurrency = ToolConcurrency.Parallel,
            execute = { listOf(UIMessagePart.Text(largeOutput)) },
        )
        val sibling = echoTool("sibling").copy(
            concurrency = ToolConcurrency.Parallel,
            execute = {
                siblingStarted.complete(Unit)
                failedOutputPublished.await()
                listOf(UIMessagePart.Text("sibling finished"))
            },
        )
        val largeCall = "large"
        val siblingCall = "sibling"
        val toolStep = toolStepScript(largeCall, large.name).chunks.dropLast(1) +
            toolStepScript(siblingCall, sibling.name).chunks
        val provider = ScriptedProvider(ArrayDeque(listOf(ScriptedAttempt(toolStep), textStepScript("done"))))
        val loop = testGenerationLoop(provider, FakeContext(appFiles)).apply {
            toolOutputWriter = { _, _ ->
                siblingStarted.await()
                throw IOException("synthetic I/O failure")
            }
        }
        val model = testChatModel()

        withTimeout(10_000) {
            loop.generateText(
                settings = testSettings(model),
                model = model,
                messages = listOf(UIMessage.user("run both tools")),
                assistant = testAssistant(),
                tools = listOf(large, sibling),
            ).collect { chunk ->
                if (chunk is GenerationChunk.Messages && chunk.messages.last().getTools().any {
                        it.toolCallId == largeCall && it.isExecuted
                    }
                ) {
                    failedOutputPublished.complete(Unit)
                }
            }
        }

        val notice = provider.sentToolText(largeCall)
        assertTrue(notice.contains("failed (storage I/O error)."))
        assertEquals(largeOutput.take(4 * 1024), notice.substringAfter("\n\n"))
        assertEquals("sibling finished", provider.sentToolText(siblingCall))
    }

    @Test
    fun `failed persistence preserves capture metadata and the preview of a nonzero shell exit`() = runBlocking {
        val appFiles = temp.newFolder()
        val shellName = BuiltinToolIds.WORKSPACE_SHELL
        WorkspaceToolFixture(appFiles, shellName).use { fixture ->
            val shell = fixture.snapshot().tools.single { it.name == shellName }
            val prefix = UIMessagePart.Text("shell result", metadata = JsonObject(mapOf("other" to JsonPrimitive(true))))
            val annotatedShell = shell.copy(
                execute = { args -> listOf(prefix) + shell.execute(args) },
                executeWithContext = shell.executeWithContext?.let { executeWithContext ->
                    { args, ctx -> listOf(prefix) + executeWithContext(args, ctx) }
                },
            )
            val metadata = JsonObject(mapOf("marker" to JsonPrimitive("outer tool metadata")))
            val toolStep = toolStepScript(
                toolCallId = "captured",
                toolName = shellName,
                inputJson = """{"command":"printf '%0140000d' 0; exit 7"}""",
            )
            val withMetadata = toolStep.copy(chunks = toolStep.chunks.map {
                if (it is StreamChunk.ToolCallStart) it.copy(metadata = metadata) else it
            })
            val provider = ScriptedProvider(ArrayDeque(listOf(withMetadata, textStepScript("done"))))
            val loop = testGenerationLoop(provider, FakeContext(appFiles)).apply {
                toolOutputWriter = { _, text ->
                    val shellResult = JsonInstant.parseToJsonElement(text.substringAfter('\n')).jsonObject
                    assertEquals(MAX_OUTPUT_CHARS, shellResult.getValue("stdout").jsonPrimitive.content.length)
                    throw IOException("synthetic I/O failure")
                }
            }
            val model = testChatModel()
            withTimeout(15_000) {
                loop.generateText(
                    settings = testSettings(model),
                    model = model,
                    messages = listOf(UIMessage.user("run the command")),
                    assistant = testAssistant(),
                    tools = listOf(annotatedShell),
                    conversationId = Uuid.random(),
                ).toList()
            }

            val tool = provider.streamMessages.last().flatMap { it.getTools() }.single()
            val output = tool.output.filterIsInstance<UIMessagePart.Text>().single()
            val expectedCapture = UpstreamCaptureTruncation(MAX_OUTPUT_CHARS, true, false)
            assertEquals(metadata["marker"], tool.metadata?.get("marker"))
            assertEquals(expectedCapture.toMetadata(), output.metadata)
            assertEquals(expectedCapture, output.upstreamCaptureTruncation())
            assertTrue(output.text.contains("$MAX_OUTPUT_CHARS-character per-stream capture limit (stdout)"))
            assertTrue(output.text.contains("saving the captured prefix to /tool_outputs failed (storage I/O error)"))
            assertTrue(output.text.contains("Check the preview for the tool's actual status"))
            assertFalse(output.text.contains("The tool succeeded"))
            val preview = output.text.substringAfter("\n\n")
            assertTrue(preview.startsWith("""shell result
                |{"exitCode":7,"timedOut":false,"truncated":true,"captureLimitCharsPerStream":$MAX_OUTPUT_CHARS
            """.trimMargin()))
            assertEquals(4 * 1024, preview.length)
        }
    }

    private val largeOutput = "PREVIEW-HEAD-MARKER\n" + "A".repeat(40_000)

    private fun emptyLoop(appFiles: File) = testGenerationLoop(ScriptedProvider(ArrayDeque()), FakeContext(appFiles))

    private suspend fun GenerationLoop.truncateLargeOutput(): String = maybeTruncateToolOutput(
        toolCallId = "large",
        exempt = false,
        output = listOf(UIMessagePart.Text(largeOutput)),
        capabilities = null,
        fallbackCanSave = true,
    ).filterIsInstance<UIMessagePart.Text>().single().text
}
