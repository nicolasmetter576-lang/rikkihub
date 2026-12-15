package me.rerere.rikkihub.data.ai.tools.codemode

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolExecutionContext
import me.rerere.rikkihub.data.ai.mcp.LiveMcpToolPolicy
import me.rerere.rikkihub.data.ai.mcp.McpTool
import me.rerere.ai.ui.CodemodeApprovalGrant
import me.rerere.ai.ui.CodemodeMetadata
import me.rerere.ai.ui.SubagentMetadata
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkihub.data.ai.tools.BookPromptLanguage
import me.rerere.rikkihub.data.ai.tools.BookToolPrompts
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.db.entity.CodemodeApprovalPolicy
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.workspace.WorkspaceRequestCapabilities
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class CodemodeAuditRegressionTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `metadataAs rejects generic step_start and thoughtSignature metadata for Codemode and Subagent`() {
        val stepStartPart = UIMessagePart.Tool(
            toolCallId = "t1",
            toolName = "workspace_shell",
            input = "{}",
            metadata = buildJsonObject { put("step_start", true) },
        )
        assertNull(stepStartPart.metadataAs<CodemodeMetadata>())
        assertNull(stepStartPart.metadataAs<SubagentMetadata>())

        val geminiSigPart = UIMessagePart.Tool(
            toolCallId = "t2",
            toolName = "workspace_read_file",
            input = "{}",
            metadata = buildJsonObject { put("thoughtSignature", "sig-abc") },
        )
        assertNull(geminiSigPart.metadataAs<CodemodeMetadata>())
        assertNull(geminiSigPart.metadataAs<SubagentMetadata>())

        val realCodemode = UIMessagePart.Tool(
            toolCallId = "t3",
            toolName = "custom_renamed",
            input = "{}",
            metadata = CodemodeMetadata(runId = "cm_1", codemodeStatus = "completed").toMetadata(),
        )
        assertNotNull(realCodemode.metadataAs<CodemodeMetadata>())
        assertNull(realCodemode.metadataAs<SubagentMetadata>())

        val realSubagent = UIMessagePart.Tool(
            toolCallId = "t4",
            toolName = "custom_sub",
            input = "{}",
            metadata = SubagentMetadata(status = "running", title = "Audit").toMetadata(),
        )
        assertNull(realSubagent.metadataAs<CodemodeMetadata>())
        assertNotNull(realSubagent.metadataAs<SubagentMetadata>())
    }

    @Test
    fun `CodemodeScriptReach flags indirect callTool aliases while keeping property calls and array indexing clean`() {
        val map = mapOf("workspace_shell" to BuiltinToolIds.WORKSPACE_SHELL)
        val gated = setOf(BuiltinToolIds.WORKSPACE_SHELL)

        for (code in listOf(
            """const c = callTool; await c("workspace_shell", {});""",
            """await (callTool)("workspace_shell", {});""",
            """await callTool?.("workspace_shell", {});""",
            """await callTool.call(null, "workspace_shell", {});""",
        )) {
            val r = CodemodeScriptReach.analyze(code, map, gated)
            assertTrue("Expected hasDynamicAccess for: $code", r.hasDynamicAccess)
        }

        val clean = CodemodeScriptReach.analyze(
            """const items = [1, 2]; const x = items[0]; const obj = { callTool: 1 }; obj.callTool;""",
            map,
            gated,
        )
        assertFalse(clean.hasDynamicAccess)
        assertTrue(clean.matchedGatedStableIds.isEmpty())
    }

    @Test
    fun `ALWAYS approval policy allows ungated tools once script grant is bound`() = runBlocking {
        val ws = WorkspaceEntity(
            id = "ws-always",
            name = "Always",
            root = "ws-always",
            createdAt = 1L,
            updatedAt = 1L,
            codemodeMode = CodemodeMode.HYBRID.id,
            codemodeApproval = CodemodeApprovalPolicy.ALWAYS.id,
        )
        val readTool = Tool(
            name = BuiltinToolIds.WORKSPACE_READ_FILE,
            description = "read",
            parameters = { null },
            execute = { listOf(UIMessagePart.Text("""{"content":"ok"}""")) },
        )
        val entry = CodemodeCallableEntry(
            stableId = BuiltinToolIds.WORKSPACE_READ_FILE,
            originalName = BuiltinToolIds.WORKSPACE_READ_FILE,
            jsName = BuiltinToolIds.WORKSPACE_READ_FILE,
            namespace = "workspace",
            description = "read",
            parameters = null,
            tool = readTool,
            deferred = false,
        )
        val code = """const res = await tools.workspace_read_file({ path: "/workspace/a.txt" }); return res;"""
        val args = buildJsonObject { put("code", code) }
        val parsed = CodemodeSourceParser.parse(code, isRemoteWorkspace = false)
        val convId = Uuid.random()
        val msgId = Uuid.random().toString()
        val grant = CodemodeApprovalGrant(
            conversationId = convId.toString(),
            messageId = msgId,
            partIndex = 0,
            scriptSha256 = parsed.scriptSha256,
            workspaceId = ws.id,
            filesScope = null,
            approvedStableIds = emptyList(),
            dynamicAccessApproved = false,
            approvalPolicyAtGrant = CodemodeApprovalPolicy.ALWAYS.id,
        )
        val approvedPart = UIMessagePart.Tool(
            toolCallId = "call-1",
            toolName = BuiltinToolIds.CODEMODE,
            input = args.toString(),
            approvalState = ToolApprovalState.Approved,
            metadata = CodemodeMetadata(
                scriptSha256 = parsed.scriptSha256,
                codemodeStatus = "approved",
                approvalGrant = grant,
            ).toMetadata(),
        )
        val runner = CodemodeToolRunner(
            workspace = ws,
            filesScope = null,
            policyEpoch = 1L,
            entries = listOf(entry),
            workspaceRuntimeGate = WorkspaceRuntimeGate(),
            loadWorkspace = { ws },
            filesDir = tmp.newFolder("files"),
            cacheDir = tmp.newFolder("cache"),
            filesManager = null,
            mcpManager = null,
            assistantId = null,
            conversationId = convId,
            readCurrentToolPart = { _, _ -> approvedPart },
        )
        val analysis = runner.analyzeApproval(args)
        assertTrue(analysis.needsApproval)

        val out = runner.buildTool().executeWithContext!!.invoke(
            args,
            ToolExecutionContext(
                toolCallId = "call-1",
                publishMetadataCallback = {},
                persistCheckpointCallback = {},
                messageId = msgId,
                partIndex = 0,
            ),
        )
        val text = out.filterIsInstance<UIMessagePart.Text>().joinToString("\n") { it.text }
        assertTrue("Expected tool result ok, got: $text", text.contains("ok"))
        assertFalse("Should not fail with APPROVAL_REQUIRED: $text", text.contains("APPROVAL_REQUIRED"))
    }

    @Test
    fun `Book ONLY prompt includes codemode tool line instead of claiming no tools available`() {
        val caps = WorkspaceRequestCapabilities(
            workspaceId = "ws-book",
            workspaceName = "MyNovel",
            harnessMinimal = false,
            promptLanguage = BookPromptLanguage.ZH,
            availableToolNames = mapOf(BuiltinToolIds.CODEMODE to "codemode"),
            codemodeMode = CodemodeMode.ONLY,
            codemodeWireName = "codemode",
            instructionsCwd = null,
            instructionsEligible = true,
            exposedTargets = emptySet(),
            policyEpoch = 1L,
            viewFingerprint = "fp",
        )
        val zhBlock = BookToolPrompts.availableTools(BookPromptLanguage.ZH, caps)
        assertTrue("Expected codemode line in ZH book prompt: $zhBlock", zhBlock.contains("`codemode`"))
        assertFalse("Must not say no tools available: $zhBlock", zhBlock.contains("没有可用的工具"))

        val enBlock = BookToolPrompts.availableTools(BookPromptLanguage.EN, caps)
        assertTrue("Expected codemode line in EN book prompt: $enBlock", enBlock.contains("`codemode`"))
        assertFalse("Must not say unavailable: $enBlock", enBlock.contains("unavailable"))
    }

    @Test
    fun codemodeRechecksTheMcpGenerationEvenWhenTheNameIsStatic() {
        val workspace = WorkspaceEntity("ws", "sample", "ws", createdAt = 1L, updatedAt = 1L, codemodeMode = CodemodeMode.HYBRID.id)
        val endpoint = Uuid.random()
        val chat = Uuid.random()
        val name = "mcp__demo__read"
        val gate = WorkspaceRuntimeGate()
        fun entry(version: String) = CodemodeCallableEntry(
            stableId = name, jsName = name, namespace = "mcp_demo", description = "read", parameters = null,
            tool = Tool(name = name, description = "read", parameters = { null }, execute = { emptyList() }),
            mcp = LiveMcpToolPolicy(endpoint, "demo", McpTool(name = "read", needsApproval = true), true, version),
        )
        fun runner(tool: CodemodeCallableEntry) = CodemodeToolRunner(
            workspace, null, gate.currentEpoch(workspace.id), listOf(tool), gate, { workspace },
            tmp.root, tmp.root, null, null, null, chat,
        )
        val current = entry("0/3/0")
        val execution = runner(current)
        for (code in listOf("""return await callTool("$name", {});""", """const tool="$name"; return await callTool(tool, {});""")) {
            val payload = buildJsonObject { put("code", code) }
            val old = runner(entry("0/1/0")).analyzeApproval(payload).pendingSnapshot
            val grant = CodemodeApprovalGrant(
                conversationId = chat.toString(), messageId = "message", partIndex = 0, scriptSha256 = old.scriptSha256,
                workspaceId = workspace.id, approvedStableIds = old.displayedGatedStableIds,
                dynamicApprovedCapabilityDigest = old.displayedCapabilityDigest,
                dynamicAccessApproved = old.displayedDynamicAccess, approvalPolicyAtGrant = old.approvalPolicy,
            )
            val context = ToolExecutionContext(toolCallId = "call", publishMetadataCallback = {}, messageId = "message", partIndex = 0)
            val method = execution.javaClass.declaredMethods.single { it.name == "verifyRuntimeApproval" }.apply { isAccessible = true }
            assertNotNull(code, method.invoke(execution, current, workspace, grant, context, old.scriptSha256))
            val fresh = grant.copy(dynamicApprovedCapabilityDigest = execution.analyzeApproval(payload).pendingSnapshot.displayedCapabilityDigest)
            assertNull(code, method.invoke(execution, current, workspace, fresh, context, old.scriptSha256))
        }
    }
}
