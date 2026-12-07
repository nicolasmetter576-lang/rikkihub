package me.rerere.rikkihub.web

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.CodemodeApprovalGrant
import me.rerere.ai.ui.CodemodeMetadata
import me.rerere.ai.ui.CodemodeStoreWrites
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeRunLogDocument
import me.rerere.rikkihub.data.ai.tools.codemode.CodemodeRunLogStore
import me.rerere.rikkihub.web.dto.toDto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CodemodeConversationWebTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `UIMessage toDto strips codemode_store_writes and codemode_approval_grant while keeping UI metadata`() {
        val meta = CodemodeMetadata(
            runId = "cm_123",
            scriptSha256 = "abc",
            codemodeStatus = "completed",
            approvalGrant = CodemodeApprovalGrant(
                conversationId = "c1",
                messageId = "m1",
                partIndex = 0,
                scriptSha256 = "abc",
                approvedStableIds = listOf("ws_write"),
            ),
            storeWrites = CodemodeStoreWrites(set = mapOf("k" to JsonPrimitive("v"))),
        ).toMetadata()
        val msg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "call_1",
                    toolName = "codemode",
                    input = """{"code":"return 1"}""",
                    output = listOf(UIMessagePart.Text("1")),
                    metadata = meta,
                )
            )
        )
        val dto = msg.toDto()
        val tool = dto.parts.single() as UIMessagePart.Tool
        val outMeta = tool.metadata
        assertNotNull(outMeta)
        assertEquals("cm_123", (outMeta!!["codemode_run_id"] as JsonPrimitive).content)
        assertEquals("completed", (outMeta["codemode_status"] as JsonPrimitive).content)
        assertFalse("codemode_store_writes must be stripped from web DTO", "codemode_store_writes" in outMeta)
        assertFalse("codemode_approval_grant must be stripped from web DTO", "codemode_approval_grant" in outMeta)

        // If a tool part only had server-internal keys, metadata becomes null
        val onlyInternal = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(
                UIMessagePart.Tool(
                    toolCallId = "call_2",
                    toolName = "codemode",
                    input = "{}",
                    metadata = buildJsonObject { put("codemode_store_writes", JsonObject(emptyMap())) },
                )
            )
        ).toDto()
        assertNull((onlyInternal.parts.single() as UIMessagePart.Tool).metadata)
    }

    @Test
    fun `WebFileAccessPolicy allows codemode_runs json and overflow txt and rejects traversal`() {
        val filesDir = tmp.root
        val runPath = CodemodeRunLogStore.writeRunLogAtomic(
            filesDir,
            CodemodeRunLogDocument(runId = "run_ok_1", status = "completed"),
        )
        val overflowPath = CodemodeRunLogStore.writeOverflowOutputAtomic(filesDir, "run_ok_1", "huge output")

        val (rel1, file1) = resolveManagedWebFile(filesDir, runPath.removePrefix("/"))
        assertEquals("codemode_runs/run_ok_1.json", rel1)
        assertTrue(file1.isFile)

        val (rel2, file2) = resolveManagedWebFile(filesDir, overflowPath.removePrefix("/"))
        assertEquals("codemode_runs/run_ok_1.overflow.txt", rel2)
        assertEquals("huge output", file2.readText())

        assertFalse(CodemodeRunLogStore.isValidLogFileName("../secret.json"))
        var blocked = false
        try {
            resolveManagedWebFile(filesDir, "codemode_runs/../secret.json")
        } catch (_: WebFileForbiddenException) {
            blocked = true
        }
        assertTrue(blocked)
    }
}
