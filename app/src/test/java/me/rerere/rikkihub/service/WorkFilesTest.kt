package me.rerere.rikkihub.service

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.WorkspaceToolIdentity
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.cli.AcpParts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkFilesTest {
    private val path = "/workspace/story/第三十一章.md"

    private fun call(name: String = "write_file", args: JsonObjectBuilder.() -> Unit) =
        buildJsonObject {
            put("name", name)
            put("id", "write")
            putJsonObject("args") {
                put("Path", path)
                args()
            }
        }

    private fun card(
        call: JsonObject, after: String, before: String = "", file: String = path, status: String = "completed",
    ): UIMessagePart.Tool {
        val started = AcpParts.fold(UIMessage.assistant(""), buildJsonObject {
            put("sessionUpdate", "tool_call")
            put("name", call.getValue("name"))
            put("toolCallId", "write")
            put("rawInput", call.getValue("args"))
            put("status", "in_progress")
        })
        val finished = AcpParts.fold(started, buildJsonObject {
            put("sessionUpdate", "tool_call_update")
            put("toolCallId", "write")
            put("status", status)
            putJsonArray("content") {
                add(buildJsonObject {
                    put("type", "diff")
                    put("path", file)
                    put("oldText", before)
                    put("newText", after)
                })
            }
        })
        return finished.parts.filterIsInstance<UIMessagePart.Tool>().single()
    }

    @Test
    fun `long native content is accepted only when both receipts identify the same exact write`() {
        val text = "\uFEFF开头🍀\r\n" + (1..3000).joinToString("\n") { "$it 春风归航山海🌙月明。" } + "\n结尾🎐\r\n"
        val call = call { put("Content", text) }
        val part = card(call, text)
        assertEquals(path to text, WorkFiles.confirmedWrite(call, part))
        assertNull(WorkFiles.confirmedWrite(call, part.copy(toolCallId = "same-args-other-call")))
        assertNull(WorkFiles.confirmedWrite(call, part.copy(input = "{}")))
        assertNull(WorkFiles.confirmedWrite(call, part.copy(approvalState = ToolApprovalState.Denied())))
        assertNull(WorkFiles.confirmedWrite(call, card(call, text.dropLast(2))))
        assertNull(WorkFiles.confirmedWrite(call, card(call, text, file = "/workspace/other/第三十一章.md")))
        assertNull(WorkFiles.confirmedWrite(call, card(call, text, status = "failed")))
        assertNull(WorkFiles.confirmedWrite(call, card(call, text, status = "in_progress")))
    }

    @Test
    fun `edit and append preserve the verified full version and reject unrelated changes`() {
        val before = "before\r\nold\r\nafter\n"
        val edited = before.replace("old", "🌙")
        val edit = call("edit_file") {
            put("Target", "old")
            put("Replacement", "🌙")
        }
        assertEquals(path to edited, WorkFiles.confirmedWrite(edit, card(edit, edited, before)))
        assertNull(WorkFiles.confirmedWrite(edit, card(edit, edited + "later", before)))
        val append = call { put("Content", "tail"); put("Append", true) }
        assertEquals(path to before + "tail", WorkFiles.confirmedWrite(append, card(append, before + "tail", before)))
        assertNull(WorkFiles.confirmedWrite(append, card(append, "tail", before)))
        val command = call("run_command") { put("Content", before) }
        assertNull(WorkFiles.confirmedWrite(command, card(command, before)))
    }

    @Test
    fun `only explicit workspace outputs in scope can be archived`() {
        assertTrue(WorkFiles.deliverable(path, "story"))
        assertTrue(WorkFiles.deliverable("/workspace/src/report.kt", null))
        assertFalse(WorkFiles.deliverable(path, "stories"))
        assertFalse(WorkFiles.deliverable("/workspace/story2/report.txt", "story"))
        for (candidate in listOf(
            "/workspace/临时/稿件.md", "/workspace/凭据.txt", "/workspace/scratch/example.kt",
            "/workspace/../root/key.txt", "/workspace/.book/chapter.md", "/workspace/logs/run.md",
            "/workspace/.agents/agents/reader.md", "/workspace/doc/SKILL.md", "/workspace/AGENTS.md",
            "/workspace/API_KEY.txt", "/workspace/id_rsa.txt", "/workspace/secret-token.txt", "/workspace/task.log",
            "/workspace/runs/tmp/report.txt", "/workspace/credentials.json", "/workspace/cache.md", "/workspace/a.bin",
            "/workspace/readme.tmp.md", "/workspace/chapters\\private.md", "/workspace/target\u0000.txt",
            "/tmp/answer.txt", "/.rikkihub-agy/result-1.txt", "/workspace-old/article.md", "chapter.md",
        )) assertFalse(candidate, WorkFiles.deliverable(candidate, null))
    }

    @Test
    fun `renaming a reader cannot bypass revocation or turn an unrelated service into a workspace reader`() {
        val id = "workspace"
        val read = BuiltinToolIds.WORKSPACE_READ_FILE
        val tool = Tool(
            name = "novel_reader", description = "", workspaceIdentity = WorkspaceToolIdentity(id, read),
            execute = { error("Permission projection must never run a tool") },
        )
        assertTrue(WorkFiles.allowsRead(listOf(tool), id, emptySet()))
        assertTrue(WorkFiles.allowsRead(listOf(tool.copy(
            workspaceIdentity = WorkspaceToolIdentity(id, BuiltinToolIds.STR_REPLACE_EDITOR),
        )), id, emptySet()))
        for (disabled in listOf(read, tool.name, "rk__novel_reader")) {
            assertFalse(WorkFiles.allowsRead(listOf(tool), id, setOf(disabled)))
        }
        assertFalse(WorkFiles.allowsRead(listOf(tool), "another", emptySet()))
        assertFalse(WorkFiles.allowsRead(listOf(tool.copy(workspaceIdentity = null)), id, emptySet()))
        assertFalse(WorkFiles.allowsRead(listOf(tool.copy(needsApproval = { true })), id, emptySet()))
        assertFalse(WorkFiles.allowsRead(listOf(tool.copy(
            workspaceIdentity = WorkspaceToolIdentity(id, BuiltinToolIds.WORKSPACE_WRITE_FILE),
        )), id, emptySet()))
    }
}
