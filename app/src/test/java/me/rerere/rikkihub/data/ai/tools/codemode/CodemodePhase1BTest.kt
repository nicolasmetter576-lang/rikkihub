package me.rerere.rikkihub.data.ai.tools.codemode

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolExecutionContext
import me.rerere.ai.ui.CodemodeApprovalGrant
import me.rerere.ai.ui.CodemodeMetadata
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.WorkspaceToolIdentity
import me.rerere.ai.ui.WorkspaceToolMode
import me.rerere.ai.ui.metadataAs
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkihub.data.ai.toMemoryTranscript
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolCaller
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolUnavailableException
import me.rerere.rikkihub.data.ai.tools.requireWorkspaceToolAdmissible
import me.rerere.rikkihub.data.db.entity.CodemodeApprovalPolicy
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.MessageNode
import me.rerere.rikkihub.data.workspace.WorkspaceRequestCapabilities
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.rikkihub.data.workspace.isToolOutputTruncationExempt
import me.rerere.rikkihub.data.workspace.workspaceReminderPrompt
import me.rerere.rikkihub.service.WorkspacePendingToolStatus
import me.rerere.rikkihub.service.applyEditedMessageNodes
import me.rerere.rikkihub.service.awaitingToolBatchMessageId
import me.rerere.rikkihub.service.buildWorkspacePendingToolJudge
import me.rerere.rikkihub.service.preserveMonotonicToolCheckpoints
import me.rerere.workspace.WorkspaceShellStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.uuid.Uuid

class CodemodePhase1BTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun workspace(
        id: String = "ws-1",
        shellStatus: String = WorkspaceShellStatus.READY.name,
        codemodeMode: CodemodeMode = CodemodeMode.HYBRID,
        codemodeApproval: CodemodeApprovalPolicy = CodemodeApprovalPolicy.FOLLOW_TOOLS,
        toolApprovals: String = """{"workspace_shell":true}""",
    ) = WorkspaceEntity(
        id = id,
        name = "DemoWS",
        root = id,
        shellStatus = shellStatus,
        createdAt = 1L,
        updatedAt = 1L,
        toolApprovals = toolApprovals,
        codemodeMode = codemodeMode.id,
        codemodeApproval = codemodeApproval.id,
    )

    private fun dummyTool(
        name: String,
        needsApproval: Boolean = false,
        body: suspend (kotlinx.serialization.json.JsonElement) -> List<UIMessagePart>,
    ) = Tool(
        name = name,
        description = "Test $name",
        parameters = { InputSchema.Obj(properties = JsonObject(emptyMap())) },
        needsApproval = { needsApproval },
        execute = body,
    )

    @Test
    fun runner_checkpointFailStop_approvalGrantEnforcement_andMemoryWriteTracking() = runBlocking {
        val gate = WorkspaceRuntimeGate()
        val filesDir = tmp.newFolder("files")
        val cacheDir = tmp.newFolder("cache")
        val shellCalls = AtomicInteger(0)
        val ws = workspace(codemodeApproval = CodemodeApprovalPolicy.FOLLOW_TOOLS)
        val entries = listOf(
            CodemodeCallableEntry(
                stableId = BuiltinToolIds.WORKSPACE_READ_FILE,
                jsName = "workspace_read_file",
                namespace = "workspace",
                description = "read",
                parameters = null,
                tool = dummyTool("workspace_read_file") {
                    listOf(UIMessagePart.Text("""{"text":"hello-world"}"""))
                },
            ),
            CodemodeCallableEntry(
                stableId = BuiltinToolIds.WORKSPACE_SHELL,
                jsName = "workspace_shell",
                namespace = "workspace",
                description = "shell",
                parameters = null,
                tool = dummyTool("workspace_shell", needsApproval = true) {
                    shellCalls.incrementAndGet()
                    listOf(UIMessagePart.Text("""{"exitCode":0,"stdout":"ran-shell"}"""))
                },
            ),
            CodemodeCallableEntry(
                stableId = BuiltinToolIds.MEMORY_WRITE,
                jsName = "memory_write",
                namespace = "memory",
                description = "mem",
                parameters = null,
                tool = dummyTool("memory_write") {
                    listOf(UIMessagePart.Text("""{"ok":true}"""))
                },
            ),
        )

        // 1. Pre-JS checkpoint failure MUST abort with zero tool calls!
        val failingRunner = CodemodeToolRunner(
            workspace = ws,
            filesScope = null,
            policyEpoch = 1L,
            entries = entries,
            workspaceRuntimeGate = gate,
            loadWorkspace = { ws },
            filesDir = filesDir,
            cacheDir = cacheDir,
            filesManager = null,
            mcpManager = null,
            assistantId = null,
            conversationId = null,
        )
        val failingTool = failingRunner.buildTool()
        val cpFailure = runCatching {
            failingTool.executeWithContext!!.invoke(
                buildJsonObject { put("code", "await tools.workspace_read_file({}); text('done');") },
                ToolExecutionContext(
                    toolCallId = "c1",
                    publishMetadataCallback = {},
                    persistCheckpointCallback = { throw IllegalStateException("disk full") },
                    messageId = "m1",
                    partIndex = 0,
                ),
            )
        }.exceptionOrNull()
        assertTrue("Checkpoint DB error must fail-stop before QuickJS", cpFailure is IllegalStateException)

        // 2. FOLLOW_TOOLS analysis: read-only script does NOT need approval, shell script DOES
        val readOnlyArgs = buildJsonObject { put("code", "const r = await tools.workspace_read_file({}); text(r.text);") }
        assertFalse(failingTool.needsApproval(readOnlyArgs))

        val shellCode = "const r = await tools.workspace_shell({command:'ls'}); await tools.memory_write({path:'/notes.md',content:'hi'}); text(r.stdout);"
        val shellArgs = buildJsonObject { put("code", shellCode) }
        assertTrue(failingTool.needsApproval(shellArgs))
        val pendingMetaJson = failingTool.prepareApprovalMetadata!!.invoke(shellArgs)!!
        val pendingMeta = UIMessagePart.Tool("c2", "codemode", shellArgs.toString(), metadata = pendingMetaJson)
            .metadataAs<CodemodeMetadata>()!!
        assertEquals(listOf(BuiltinToolIds.WORKSPACE_SHELL), pendingMeta.pendingSnapshot?.displayedGatedStableIds)

        // 3. Running shell script WITHOUT approvalGrant MUST fail inside sandbox without executing shell!
        val ungrantedOut = failingTool.executeWithContext!!.invoke(
            shellArgs,
            ToolExecutionContext(
                toolCallId = "c2",
                publishMetadataCallback = {},
                persistCheckpointCallback = {},
                messageId = "m1",
                partIndex = 0,
            ),
        )
        assertEquals(0, shellCalls.get())
        assertTrue(ungrantedOut.filterIsInstance<UIMessagePart.Text>().first().text.contains("approval", ignoreCase = true))

        // 4. Running WITH matching CodemodeApprovalGrant succeeds & tracks memoryWritePaths for MemoryConsolidator!
        val convId = Uuid.random()
        val msgId = Uuid.random().toString()
        val grant = CodemodeApprovalGrant(
            conversationId = convId.toString(),
            messageId = msgId,
            partIndex = 1,
            scriptSha256 = pendingMeta.scriptSha256,
            workspaceId = ws.id,
            filesScope = null,
            approvedStableIds = listOf(BuiltinToolIds.WORKSPACE_SHELL),
            dynamicAccessApproved = false,
            approvalPolicyAtGrant = CodemodeApprovalPolicy.FOLLOW_TOOLS.id,
        )
        var latestPublishedMeta: JsonObject? = null
        val grantedRunner = CodemodeToolRunner(
            workspace = ws,
            filesScope = null,
            policyEpoch = 1L,
            entries = entries,
            workspaceRuntimeGate = gate,
            loadWorkspace = { ws },
            filesDir = filesDir,
            cacheDir = cacheDir,
            filesManager = null,
            mcpManager = null,
            assistantId = null,
            conversationId = convId,
            readCurrentToolPart = { _, _ ->
                UIMessagePart.Tool(
                    toolCallId = "c2",
                    toolName = BuiltinToolIds.CODEMODE,
                    input = shellArgs.toString(),
                    metadata = pendingMeta.copy(approvalGrant = grant).toMetadata(),
                )
            },
        )
        val grantedOut = grantedRunner.buildTool().executeWithContext!!.invoke(
            shellArgs,
            ToolExecutionContext(
                toolCallId = "c2",
                publishMetadataCallback = { latestPublishedMeta = it },
                persistCheckpointCallback = {},
                messageId = msgId,
                partIndex = 1,
            ),
        )
        assertEquals(1, shellCalls.get())
        assertEquals("ran-shell", grantedOut.filterIsInstance<UIMessagePart.Text>().first().text)
        val finalMeta = UIMessagePart.Tool("c2", "codemode", shellArgs.toString(), metadata = latestPublishedMeta)
            .metadataAs<CodemodeMetadata>()!!
        assertEquals("completed", finalMeta.codemodeStatus)
        assertEquals(listOf("/notes.md"), finalMeta.memoryWritePaths)
        assertNotNull(finalMeta.logPath)
        assertNotNull(CodemodeRunLogStore.readRunLog(filesDir, finalMeta.logPath!!))

        // MemoryConsolidator transcript MUST include nested codemode memory writes!
        val transcript = listOf(
            IndexedValue(
                0,
                UIMessage(
                    role = MessageRole.ASSISTANT,
                    parts = listOf(
                        UIMessagePart.Text("Updated notes."),
                        UIMessagePart.Tool("c2", "codemode", shellArgs.toString(), output = grantedOut, metadata = latestPublishedMeta),
                    ),
                ),
            )
        ).toMemoryTranscript(userLength = 500, assistantLength = 500)
        assertTrue("MemoryConsolidator must see nested codemode memory writes", transcript.contains("[assistant updated memory: codemode /notes.md]"))
    }

    @Test
    fun runner_bookLockRefusal_andBranchStoreReplayWithCheckpointReset() = runBlocking {
        val gate = WorkspaceRuntimeGate()
        val filesDir = tmp.newFolder("files2")
        val cacheDir = tmp.newFolder("cache2")
        val ws = workspace(codemodeApproval = CodemodeApprovalPolicy.NEVER)
        val entries = listOf(
            CodemodeCallableEntry(
                stableId = BuiltinToolIds.WORKSPACE_EDIT_FILE,
                jsName = "workspace_edit_file",
                namespace = "workspace",
                description = "edit",
                parameters = null,
                tool = dummyTool("workspace_edit_file") {
                    listOf(UIMessagePart.Text("""{"locked":true,"error":"Chapter 1 is locked"}"""))
                },
            ),
        )
        var lastMeta: JsonObject? = null
        val runner = CodemodeToolRunner(
            workspace = ws,
            filesScope = "ch1",
            policyEpoch = 1L,
            entries = entries,
            workspaceRuntimeGate = gate,
            loadWorkspace = { ws },
            filesDir = filesDir,
            cacheDir = cacheDir,
            filesManager = null,
            mcpManager = null,
            assistantId = null,
            conversationId = null,
        )
        val out = runner.buildTool().executeWithContext!!.invoke(
            buildJsonObject {
                put("code", """
                    try {
                        await tools.workspace_edit_file({ path: "/workspace/c1.md" });
                    } catch (e) {
                        text("caught:" + e.message);
                    }
                    store("progress", { step: 2 });
                """.trimIndent())
            },
            ToolExecutionContext(
                toolCallId = "c3",
                publishMetadataCallback = { lastMeta = it },
                persistCheckpointCallback = {},
            ),
        )
        assertTrue(out.filterIsInstance<UIMessagePart.Text>().first().text.contains("caught:"))
        val meta = UIMessagePart.Tool("c3", "codemode", "{}", metadata = lastMeta).metadataAs<CodemodeMetadata>()!!
        assertEquals("locked", meta.calls?.firstOrNull()?.status)
        assertNotNull(meta.storeWrites)

        // Replay store on matching scope vs wrong scope vs after checkpoint
        val msgWithStore = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool("c3", "codemode", "{}", metadata = lastMeta)),
        )
        val replayed = CodemodeBranchStoreReplay.replay(listOf(msgWithStore), null, -1, ws.id, "ch1")
        assertTrue(replayed.containsKey("progress"))
        val wrongScope = CodemodeBranchStoreReplay.replay(listOf(msgWithStore), null, -1, ws.id, "other")
        assertTrue(wrongScope.isEmpty())
        val checkpointMsg = UIMessage(role = MessageRole.SYSTEM, parts = listOf(UIMessagePart.Text("summary")), isContextCheckpoint = true)
        val afterCheckpoint = CodemodeBranchStoreReplay.replay(listOf(msgWithStore, checkpointMsg), null, -1, ws.id, "ch1")
        assertTrue(afterCheckpoint.isEmpty())
    }

    @Test
    fun imageVault_commitsOnlyReturnedImages_andRejectsInvalidMagicBytes() = runBlocking {
        val cacheDir = tmp.newFolder("img-cache")
        val committed = ArrayList<Int>()
        val vault = CodemodeImageVault("run_img", cacheDir) { list ->
            committed += list.size
            list.indices.map { "file:///chat/img_$it.png" }
        }
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 1, 2, 3)
        val h1 = vault.stageBytes(pngBytes, "image/png")
        vault.stageBytes(pngBytes, "image/png") // staged but NOT returned by script

        assertTrue(vault.acceptRequest(CodemodeImageRequest(ref = h1)))
        // Fake PNG magic bytes in dataUrl must be rejected
        val badDataUrl = "data:image/png;base64," + Base64.encode("not-a-png".toByteArray())
        assertFalse(vault.acceptRequest(CodemodeImageRequest(dataUrl = badDataUrl)))
        // Valid PNG dataUrl accepted
        val goodDataUrl = "data:image/png;base64," + Base64.encode(pngBytes)
        assertTrue(vault.acceptRequest(CodemodeImageRequest(dataUrl = goodDataUrl)))

        val parts = vault.commitAndCleanup()
        assertEquals(2, parts.size)
        assertEquals(listOf(2), committed)
        assertTrue(parts.all { it.url.startsWith("file://") })
        assertFalse("Temp staging dir must be wiped after commit", File(File(cacheDir, "codemode_tmp"), "run_img").exists())
    }

    @Test
    fun admissibility_reconciler_prompts_andChatServiceGuards() {
        // 1. CODEMODE allowed when local rootfs is DISABLED (light-ready), but refused when BROKEN
        val noRootfsWs = workspace(shellStatus = WorkspaceShellStatus.DISABLED.name, codemodeMode = CodemodeMode.HYBRID)
        val cmIdentity = WorkspaceToolIdentity(noRootfsWs.id, BuiltinToolIds.CODEMODE, BuiltinToolIds.CODEMODE, WorkspaceToolMode.NORMAL)
        requireWorkspaceToolAdmissible(cmIdentity, noRootfsWs, caller = WorkspaceToolCaller.PARENT)

        val brokenWs = workspace(shellStatus = WorkspaceShellStatus.BROKEN.name, codemodeMode = CodemodeMode.HYBRID)
        val brokenCmErr = runCatching {
            requireWorkspaceToolAdmissible(cmIdentity, brokenWs, caller = WorkspaceToolCaller.PARENT)
        }.exceptionOrNull() as? WorkspaceToolUnavailableException
        assertEquals(WorkspaceToolUnavailableException.Reason.NOT_READY, brokenCmErr?.reason)
        val brokenJudge = buildWorkspacePendingToolJudge(brokenWs, emptyMap())
        val brokenRes = brokenJudge.resolve(UIMessagePart.Tool("t-broken", BuiltinToolIds.CODEMODE, "{}"), "m1")
        assertEquals(WorkspacePendingToolStatus.UNAVAILABLE, brokenRes.status)

        // 2. ONLY mode blocks PARENT direct call to workspace_read_file, allows CODEMODE_NESTED & SUBAGENT_CHILD
        val onlyWs = workspace(codemodeMode = CodemodeMode.ONLY)
        val readIdentity = WorkspaceToolIdentity(onlyWs.id, BuiltinToolIds.WORKSPACE_READ_FILE, BuiltinToolIds.WORKSPACE_READ_FILE, WorkspaceToolMode.NORMAL)
        val parentDenied = runCatching {
            requireWorkspaceToolAdmissible(readIdentity, onlyWs, caller = WorkspaceToolCaller.PARENT)
        }.exceptionOrNull()
        assertTrue(parentDenied is WorkspaceToolUnavailableException)
        requireWorkspaceToolAdmissible(readIdentity, onlyWs, caller = WorkspaceToolCaller.CODEMODE_NESTED)
        requireWorkspaceToolAdmissible(readIdentity, onlyWs, caller = WorkspaceToolCaller.SUBAGENT_CHILD)

        // 3. Reconciler closes folded top-level pending card in ONLY mode and codemode pending card in OFF mode
        val onlyJudge = buildWorkspacePendingToolJudge(onlyWs, emptyMap())
        val foldedRes = onlyJudge.resolve(
            UIMessagePart.Tool("t1", BuiltinToolIds.WORKSPACE_READ_FILE, "{}"),
            "m1",
        )
        assertEquals(WorkspacePendingToolStatus.UNAVAILABLE, foldedRes.status)
        assertEquals("CODEMODE_ONLY_FOLDED", foldedRes.reason)

        val offJudge = buildWorkspacePendingToolJudge(workspace(codemodeMode = CodemodeMode.OFF), emptyMap())
        val cmOffRes = offJudge.resolve(
            UIMessagePart.Tool("t2", BuiltinToolIds.CODEMODE, "{}"),
            "m1",
        )
        assertEquals(WorkspacePendingToolStatus.UNAVAILABLE, cmOffRes.status)
        assertEquals("CODEMODE_DISABLED", cmOffRes.reason)

        // 4. ONLY mode preserves hasReadbackTool / canSaveToolOutputs, and OFF reminder stays identical
        val offCaps = WorkspaceRequestCapabilities(
            workspaceId = "w1",
            workspaceName = "Demo",
            harnessMinimal = false,
            availableToolNames = mapOf(BuiltinToolIds.WORKSPACE_READ_FILE to "workspace_read_file"),
            exposedTargets = setOf("/tool_outputs"),
            codemodeMode = CodemodeMode.OFF,
        )
        val offPrompt = workspaceReminderPrompt("Demo", false, setOf("/tool_outputs"), null, emptyMap(), offCaps)
        assertFalse(offPrompt.contains("Codemode"))

        val onlyCaps = WorkspaceRequestCapabilities(
            workspaceId = "w1",
            workspaceName = "Demo",
            harnessMinimal = false,
            availableToolNames = mapOf(BuiltinToolIds.CODEMODE to "codemode"),
            exposedTargets = setOf("/tool_outputs"),
            codemodeMode = CodemodeMode.ONLY,
            codemodeCallableTools = mapOf(BuiltinToolIds.WORKSPACE_READ_FILE to "workspace_read_file"),
            codemodeWireName = "codemode",
            codemodeCatalogBlock = "- Codemode block",
        )
        assertTrue(onlyCaps.hasReadbackTool)
        assertTrue(onlyCaps.canSaveToolOutputs)
        assertEquals("tools.workspace_read_file", onlyCaps.readbackWireName)
        assertTrue(isToolOutputTruncationExempt("renamed_cm", emptyMap(), stableId = BuiltinToolIds.CODEMODE))

        // 5. Monotonic merge, awaitingToolBatchMessageId, and edit sanitization
        val started = Clock.System.now()
        val msgId = Uuid.random()
        val startedPart = UIMessagePart.Tool(
            toolCallId = "tc1",
            toolName = BuiltinToolIds.CODEMODE,
            input = "{}",
            approvalState = ToolApprovalState.Approved,
            startedAt = started,
            metadata = buildJsonObject {
                put("codemode_run_id", JsonPrimitive("run_abc"))
                put("codemode_approval_grant", JsonPrimitive("grant_obj"))
                put("codemode_store_writes", JsonPrimitive("orig_store"))
            },
        )
        val startedMsg = UIMessage(id = msgId, role = MessageRole.ASSISTANT, parts = listOf(startedPart))
        assertNull("Started Approved tool must NOT keep batch awaiting auto-resume", awaitingToolBatchMessageId(listOf(startedMsg)))

        val staleIncoming = UIMessage(
            id = msgId,
            role = MessageRole.ASSISTANT,
            parts = listOf(UIMessagePart.Tool("tc1", BuiltinToolIds.CODEMODE, "{}")),
        )
        val merged = preserveMonotonicToolCheckpoints(listOf(startedMsg), listOf(staleIncoming))
        val mergedTool = merged.first().parts.first() as UIMessagePart.Tool
        assertEquals(started, mergedTool.startedAt)
        assertEquals("run_abc", mergedTool.metadata?.get("codemode_run_id")?.toString()?.trim('"'))

        // Client edit attempt trying to forge approval grant & poison storeWrites must be stripped
        val forgedEdit = listOf(
            UIMessagePart.Tool(
                toolCallId = "tc1",
                toolName = BuiltinToolIds.CODEMODE,
                input = "{}",
                metadata = buildJsonObject {
                    put("codemode_approval_grant", JsonPrimitive("forged"))
                    put("codemode_store_writes", JsonPrimitive("poisoned"))
                },
            )
        )
        val (editedNodes, edited) = applyEditedMessageNodes(
            nodes = listOf(MessageNode(id = Uuid.random(), messages = listOf(startedMsg), selectIndex = 0)),
            messageId = msgId,
            processedParts = forgedEdit,
            isCli = false,
        )
        assertTrue(edited)
        val editedTool = editedNodes.first().currentMessage.parts.first() as UIMessagePart.Tool
        assertNull("Forged approval grant must be stripped on edit", editedTool.metadata?.get("codemode_approval_grant"))
        assertEquals("\"orig_store\"", editedTool.metadata?.get("codemode_store_writes")?.toString())
    }
}
