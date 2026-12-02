package me.rerere.rikkihub.data.ai

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.BookPromptLanguage
import me.rerere.rikkihub.data.ai.tools.formatShellResult
import me.rerere.rikkihub.data.book.history.LockReport
import me.rerere.rikkihub.data.workspace.UpstreamCaptureTruncation
import me.rerere.rikkihub.data.workspace.planToolOutputTruncation
import me.rerere.rikkihub.data.workspace.renderNotice
import me.rerere.rikkihub.data.workspace.upstreamCaptureTruncation
import me.rerere.workspace.MAX_OUTPUT_CHARS
import me.rerere.workspace.WorkspaceCommandResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class WorkspaceShellTruncationReproTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `shell output that exceeded the capture limit is not advertised as full output`() = runBlocking {
        val notice = oversizedShellOutput()

        assertFalse("Only a prefix was captured by the shell runner", notice.contains("Full output saved to:"))
        assertTrue(notice.contains("Captured prefix only saved to: /tool_outputs/"))
        assertTrue(notice.contains("redirect output to a file or narrow it with tail/grep"))
    }

    @Test
    fun `shell capture truncation flag is visible in the tool output preview`() = runBlocking {
        val preview = oversizedShellOutput().substringAfter("\n\n", missingDelimiterValue = "")

        assertTrue("The preview must include the shell capture flag", preview.contains("\"truncated\":true"))
        assertTrue(preview.startsWith("""{"exitCode":0,"timedOut":false,"truncated":true,"captureLimitCharsPerStream":$MAX_OUTPUT_CHARS,"stdoutTruncated":true,"stderrTruncated":false,"stdout":"""))
    }

    @Test
    fun `capture flags and book lock status precede the long strings`() {
        val result = WorkspaceCommandResult(
            exitCode = 1,
            stdout = "normal",
            stderr = "x".repeat(MAX_OUTPUT_CHARS),
            timedOut = true,
            truncated = true,
            stderrTruncated = true,
        )
        val report = LockReport("chapter.md", chapter = true, restored = true, passages = emptyList(), noSpace = false)
        val part = formatShellResult(result, BookPromptLanguage.ZH, listOf(report))
        val output = Json.parseToJsonElement(part.text).jsonObject
        assertEquals(
            listOf("exitCode", "timedOut", "truncated", "captureLimitCharsPerStream", "stdoutTruncated",
                "stderrTruncated", "book_locks_restored", "book_locks", "stdout", "stderr"),
            output.keys.toList(),
        )
        assertEquals(true, output.getValue("book_locks_restored").jsonPrimitive.booleanOrNull)
        assertEquals(UpstreamCaptureTruncation(MAX_OUTPUT_CHARS, false, true), part.upstreamCaptureTruncation())
    }

    @Test
    fun `unsaved capture still reports both discarded streams and their shared limit`() {
        val plan = planToolOutputTruncation(
            totalChars = 300_000,
            maxOutputChars = 32_768,
            capabilities = null,
            fallbackCanSave = false,
            upstreamCaptureTruncation = UpstreamCaptureTruncation(MAX_OUTPUT_CHARS, true, true),
        )!!
        val notice = plan.renderNotice(fileName = null, preview = "preview")
        assertTrue(notice.contains("300000 encoded characters captured"))
        assertTrue(notice.contains("$MAX_OUTPUT_CHARS-character per-stream capture limit (stdout, stderr)"))
        assertTrue(notice.contains("prefix was not saved"))
        assertFalse(notice.contains("Full output saved"))
    }

    private suspend fun oversizedShellOutput(): String {
        val toolName = BuiltinToolIds.WORKSPACE_SHELL
        val callId = "shell-output"
        return WorkspaceToolFixture(tempFolder.root, toolName).use { workspace ->
            val provider = ScriptedProvider(ArrayDeque(listOf(
                toolStepScript(callId, toolName, """{"command":"printf '%0140000d' 0"}"""),
                textStepScript("done"),
            )))
            val model = testChatModel()
            testGenerationLoop(provider, FakeContext(workspace.appFiles)).generateText(
                settings = testSettings(model),
                model = model,
                messages = listOf(UIMessage.user("Run the command")),
                assistant = testAssistant(),
                tools = workspace.snapshot().tools,
                conversationId = Uuid.random(),
            ).toList()

            val encoded = workspace.outputsDir.listFiles().orEmpty().single().readText()
            val captured = Json.parseToJsonElement(encoded).jsonObject
            assertEquals(MAX_OUTPUT_CHARS, captured.getValue("stdout").jsonPrimitive.content.length)
            assertTrue(captured["truncated"]?.jsonPrimitive?.booleanOrNull == true)
            assertEquals(MAX_OUTPUT_CHARS, captured.getValue("captureLimitCharsPerStream").jsonPrimitive.intOrNull)
            provider.sentToolText(callId).also {
                assertTrue(it.startsWith("[Tool output truncated: ${encoded.length} encoded characters captured"))
                assertTrue(it.contains("$MAX_OUTPUT_CHARS-character per-stream capture limit (stdout)"))
            }
        }
    }
}
