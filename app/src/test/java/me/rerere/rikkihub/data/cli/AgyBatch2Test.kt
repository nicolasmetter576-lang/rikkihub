package me.rerere.rikkihub.data.cli

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.tools.MemoryToolNames
import me.rerere.rikkihub.data.ai.tools.SpecialistPresets
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPreset
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPresets
import me.rerere.rikkihub.data.ai.tools.acpMemoryWrite
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.resolveCollaboration
import me.rerere.rikkihub.service.resolveInitialCliSession
import me.rerere.rikkihub.ui.floating.resolveSendBlockedReason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.uuid.Uuid

class AgyBatch2Test {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun entry(number: Int, role: String = if (number % 2 == 1) "User" else "Assistant", body: String) =
        CliPrompts.TranscriptEntry(
            number = number,
            role = role,
            createdAt = LocalDateTime(2026, 12, 6, 12, 0),
            body = body,
        )

    @Test
    fun `buildInlineHistory includes notes and all short entries without truncation`() {
        val entries = listOf(
            entry(1, "Assistant", "Welcome to the adventure!"),
            entry(2, "User", "Let us begin."),
        )
        val result = CliHistory.buildInlineHistory(entries, userNotes = "Keep tone crisp.", maxBytes = 8_000)
        assertFalse(result.truncated)
        assertNull(result.omittedRange)
        assertTrue(result.blockText.contains("Keep tone crisp."))
        assertTrue(result.blockText.contains("Welcome to the adventure!"))
        assertTrue(result.blockText.contains("Let us begin."))
        assertFalse(result.blockText.contains("rk__history_read"))
    }

    @Test
    fun `buildInlineHistory enforces byte budget preserving entry 1 and tail while pointing to history_read`() {
        val entries = (1..20).map { i ->
            entry(i, body = "MSG-$i-" + "x".repeat(400))
        }
        val result = CliHistory.buildInlineHistory(entries, userNotes = "Pinned note", maxBytes = 3_200)
        assertTrue(result.truncated)
        assertNotNull(result.omittedRange)
        assertEquals(2, result.omittedRange!!.first)
        assertTrue(result.blockText.contains("Pinned note"))
        assertTrue(result.blockText.contains("MSG-1-"))
        assertTrue(result.blockText.contains("MSG-20-"))
        assertTrue(result.blockText.contains("rk__history_read"))

        val page = CliHistory.readTranscriptRange(entries, fromIndex = 2, toIndex = 4, maxChars = 10_000)
        assertTrue(page.contains("MSG-2-"))
        assertTrue(page.contains("MSG-3-"))
        assertTrue(page.contains("MSG-4-"))
        assertFalse(page.contains("MSG-5-"))
    }

    @Test
    fun inlineHistoryKeepsBothEndsOfLongRepliesAndMarksTheirGaps() {
        for (opening in 0..1) {
            val entries = buildList {
                if (opening == 1) add(entry(1, body = "Which file?"))
                add(entry(opening + 1, "Assistant", "START " + "跨🙂".repeat(10_000) + " END"))
            }
            val history = CliHistory.buildInlineHistory(entries, maxBytes = 2_048)
            assertTrue(history.truncated)
            assertTrue(history.blockText.contains("START ") && history.blockText.contains(" END"))
            assertFalse(history.blockText.contains('�'))
            assertTrue(history.blockText.toByteArray().size <= 2_048)
        }
    }

    @Test
    fun notesNeverCrowdOutTheLastTwoTurnsOrOverflowTheAvailableRoom() {
        val entries = listOf(
            entry(1, body = "question"), entry(2, body = "proposal Maple73.kt"),
            entry(3, body = "confirm"), entry(4, body = "start " + "z".repeat(4_000) + " tail"),
        )
        val history = CliHistory.buildInlineHistory(entries, userNotes = "长".repeat(4_000), maxBytes = 2_400)
        assertTrue(history.blockText.toByteArray().size <= 2_400)
        assertTrue("proposal Maple73.kt" in history.blockText && " tail" in history.blockText)
        assertTrue(CliHistory.buildInlineHistory(entries, maxBytes = 0).blockText.isEmpty())
    }

    @Test
    fun aSingleOversizedHistoryMessageHasAContinuation() {
        val entries = listOf(entry(1, body = "开🙂".repeat(10_000) + "TARGET"))
        val page = CliHistory.readTranscriptRange(entries, 1, 1, 600)
        assertTrue("cursor=" in page)
        assertTrue(page.length <= 600)
        assertFalse("TARGET" in page)
    }

    @Test
    fun localRoleRequiringApprovalMovesToTheManagedPathWithoutRestoringExcludedTools() {
        val id = Uuid.random()
        val worker = WorkspaceSubagentPreset(key = "review", name = "Reviewer", description = "Check", systemPrompt = "Review")
        val ws = WorkspaceEntity(id.toString(), "local", "root", createdAt = 1L, updatedAt = 1L,
            toolApprovals = """{"workspace_read_file":true,"subagent":true}""",
            toolEnablement = """{"workspace_write_file":false,"workspace_shell":false}""",
            subagentPresets = WorkspaceSubagentPresets.encode(listOf(worker)))
        val host = tempFolder.newFolder("agent-approval")
        File(host, "source.md").writeText("original")
        val store = AgyProfileStore(tempFolder.root)
        val session = ConversationCliSession(agentId = CliAgent.AGY, profileMode = AgyProfileMode.NATIVE_ALIGNED)
        val owner = Assistant(workspaceId = id)
        fun plan(guard: AgyGuardConfig = AgyGuardConfig(), disabled: Set<String> = emptySet()) =
            store.managedLocalRoles(ws, session, owner, host, null, null, guard, disabled, emptySet())
        assertTrue(AgyProfileStore.projectWorkspaceSubagentPresets(ws, AgyProfileStore.ALL_AGY_BUILTIN_TOOLS).isEmpty())
        val active = requireNotNull(plan())
        assertTrue(active.confirmDispatch)
        assertEquals(setOf(worker.id), active.roleIds)
        assertEquals(setOf("workspace_read_file", "workspace_list_files", "workspace_search", "workspace_edit_file"), active.actions)
        active.checkAction("workspace_read_file", buildJsonObject { put("path", "/workspace/source.md") })
        assertTrue(runCatching { active.checkAction("workspace_write_file", buildJsonObject {}) }.isFailure)
        assertTrue(runCatching { active.checkAction("workspace_read_file", buildJsonObject { put("path", "/.rikkihub-agy/profile") }) }.isFailure)
        val excluded = requireNotNull(plan(disabled = setOf("read_file")))
        assertEquals(setOf("workspace_edit_file"), excluded.actions)
        assertNull(plan(disabled = setOf("invoke_subagent")))
        assertNull(plan(AgyGuardConfig(enabled = false)))
        assertNull(plan(AgyGuardConfig(subagentWhitelistEnabled = false)))
        assertNull(plan(AgyGuardConfig(customAllowedSubagents = listOf("review"))))
    }

    @Test
    fun nativeProjectionUsesEffectiveRecipientsAndIgnoresFollowPreferences() {
        val worker = WorkspaceSubagentPreset(key = "editor", name = "Editor", description = "Review prose", systemPrompt = "Review.")
        val workspaceId = Uuid.random()
        val workspace = WorkspaceEntity(
            workspaceId.toString(), "local", "local", createdAt = 1L, updatedAt = 1L,
            subagentPresets = WorkspaceSubagentPresets.encode(listOf(worker)),
        )
        val owner = Assistant(workspaceId = workspaceId, collaboration = CollaborationConfig(mode = CollaborationMode.TRINE))
        val chat = Conversation(
            assistantId = owner.id, messageNodes = emptyList(),
            collaborationOverride = CollaborationConfig(autoFollow = false, instructions = "Brief",
                overrideFields = setOf("autoFollow", "instructions")),
        )
        fun projected(assistant: Assistant) = AgyProfileStore.nativeWorkspaceSubagents(
            chat, assistant, workspace, AgyGuardConfig(), chat.resolveCollaboration(assistant, null),
        )
        assertTrue(projected(owner).isEmpty())
        val solo = owner.copy(collaboration = CollaborationConfig(mode = CollaborationMode.SOLO))
        assertEquals(listOf(worker.id), projected(solo).map { it.presetId })
        val disabled = solo.copy(collaboration = CollaborationConfig(enabledSpecialistIds = emptySet()))
        assertTrue(projected(disabled).isEmpty())
        assertEquals(solo.collaboration!!.executionSettings(), chat.resolveCollaboration(solo, null).executionSettings())
    }

    @Test
    fun `projectWorkspaceSubagentPresets excludes invoke_subagent and respects workspace agent collisions`() {
        val presetsJson = WorkspaceSubagentPresets.encode(
            listOf(
                WorkspaceSubagentPreset(
                    key = "critic",
                    name = "Critic",
                    description = "Reviews prose pacing.",
                    systemPrompt = "You are a strict prose critic.",
                    enabled = true,
                    capabilities = SpecialistPresets.fullWorkspace,
                    legacyWorkspaceAccess = true,
                ),
                WorkspaceSubagentPreset(
                    key = "disabled_worker",
                    name = "Disabled",
                    description = "Should not project",
                    systemPrompt = "Ignored",
                    enabled = false,
                    capabilities = SpecialistPresets.fullWorkspace,
                    legacyWorkspaceAccess = true,
                ),
                WorkspaceSubagentPreset(
                    key = "local_custom",
                    name = "Colliding",
                    description = "Collides with workspace agent",
                    systemPrompt = "Shadowed",
                    enabled = true,
                    capabilities = SpecialistPresets.fullWorkspace,
                    legacyWorkspaceAccess = true,
                ),
                WorkspaceSubagentPreset(
                    key = "controlled",
                    name = "Controlled",
                    description = "Needs a board",
                    systemPrompt = "Update the assigned board.",
                    capabilities = setOf(me.rerere.rikkihub.data.ai.tools.SpecialistCapability.BOARD),
                ),
            ),
        )
        val ws = WorkspaceEntity(
            id = "ws-sub",
            name = "Book WS",
            root = "ws-sub",
            createdAt = 1L,
            updatedAt = 1L,
            subagentPresets = presetsJson,
            toolEnablement = """{"workspace_write_file":false,"workspace_shell":false}""",
        )
        val projected = AgyProfileStore.projectWorkspaceSubagentPresets(
            workspace = ws,
            allowedBuiltinTools = listOf("read_file", "edit_file", "invoke_subagent"),
        )
        assertEquals(listOf("critic", "local_custom"), projected.map { it.key })
        assertTrue(projected.all { "invoke_subagent" !in it.tools })
        assertTrue(projected.all { "read_file" in it.tools })
        assertTrue(projected.all { it.tools == listOf("read_file", "edit_file") })

        val wsFiles = tempFolder.newFolder("ws-files")
        File(wsFiles, ".agents/agents").mkdirs()
        File(wsFiles, ".agents/agents/local_custom.md").writeText(
            "---\nname: local_custom\ndescription: User workspace subagent\nmainAgent: false\nsubagent: true\n---\nKeep me.\n",
        )

        val store = AgyProfileStore(tempFolder.newFolder("profiles"))
        val cid = Uuid.random()
        val prepared = store.prepareProfile(
            conversationId = cid,
            cliSession = ConversationCliSession(agentId = CliAgent.AGY, profileMode = AgyProfileMode.NATIVE_ALIGNED),
            workspace = ws,
            hostFilesDir = wsFiles,
            filesScope = null,
            assistant = Assistant(),
            guardConfig = AgyGuardConfig(),
            stableSystemPrompt = "Main assistant prompt",
            projectedSubagents = projected,
            allowNativeSubagents = true,
            usesSharedWorkspace = false,
            writeToDisk = true,
        )
        assertEquals(listOf("critic"), prepared.preview.projectedSubagentPresets)
        assertEquals(
            mapOf(
                "disabled_worker" to AgyProjectionIssue.DISABLED,
                "local_custom" to AgyProjectionIssue.NAME_CONFLICT,
                "controlled" to AgyProjectionIssue.CONTROLLED,
            ),
            prepared.preview.subagentProjectionIssues,
        )
        val criticFile = File(prepared.profileMountSource, "config/agents/critic.md")
        val collidingFile = File(prepared.profileMountSource, "config/agents/local_custom.md")
        assertTrue(criticFile.isFile)
        assertFalse("workspace .agents/agents/<name> must take precedence", collidingFile.exists())
        val criticMd = criticFile.readText()
        assertTrue(criticMd.contains("subagent: true"))
        assertTrue(criticMd.contains("mainAgent: false"))
        assertFalse(criticMd.contains("invoke_subagent"))
        assertTrue(criticMd.contains("You are a strict prose critic."))
    }

    @Test
    fun `nativeToolsToBridge auto-allows read-only memory and requires approval on memory writes`() {
        fun stubTool(name: String, needsApproval: Boolean = false) = Tool(
            name = name,
            description = "stub $name",
            parameters = { InputSchema.Obj(buildJsonObject {}, emptyList()) },
            needsApproval = { needsApproval },
            execute = { listOf(UIMessagePart.Text("{}")) },
        )
        val bridged = AcpLocalBridge.nativeToolsToBridge(
            listOf(
                stubTool(MemoryToolNames.READ),
                stubTool(MemoryToolNames.LIST),
                stubTool(MemoryToolNames.WRITE),
                stubTool(MemoryToolNames.STR_REPLACE),
                stubTool(MemoryToolNames.DELETE),
            ),
        ).associateBy { it.rawName }

        assertFalse(bridged.getValue(MemoryToolNames.READ).needsApproval)
        assertFalse(bridged.getValue(MemoryToolNames.LIST).needsApproval)
        assertTrue(bridged.getValue(MemoryToolNames.WRITE).needsApproval)
        assertTrue(bridged.getValue(MemoryToolNames.STR_REPLACE).needsApproval)
        assertTrue(bridged.getValue(MemoryToolNames.DELETE).needsApproval)
    }

    @Test
    fun `acpMemoryWrite recognizes bridged rikkihub-mcp memory writes only`() {
        val valid = UIMessagePart.Tool(
            toolCallId = "tc-1",
            toolName = "acp_call_mcp_tool",
            input = buildJsonObject {
                put("ServerName", AcpLocalBridge.SERVER_NAME)
                put("ToolName", "${AcpLocalBridge.NATIVE_PREFIX}${MemoryToolNames.WRITE}")
                put("Arguments", buildJsonObject { put("path", "prefs.md") })
            }.toString(),
            output = listOf(UIMessagePart.Text(buildJsonObject { put("path", "prefs.md") }.toString())),
        )
        assertEquals(MemoryToolNames.WRITE to "prefs.md", valid.acpMemoryWrite())

        val readCall = valid.copy(
            input = buildJsonObject {
                put("ServerName", AcpLocalBridge.SERVER_NAME)
                put("ToolName", "${AcpLocalBridge.NATIVE_PREFIX}${MemoryToolNames.READ}")
            }.toString(),
        )
        assertNull(readCall.acpMemoryWrite())

        val otherServer = valid.copy(
            input = buildJsonObject {
                put("ServerName", "third-party-mcp")
                put("ToolName", "${AcpLocalBridge.NATIVE_PREFIX}${MemoryToolNames.WRITE}")
            }.toString(),
        )
        assertNull(otherServer.acpMemoryWrite())
    }

    @Test
    fun `shared CLI runtime unblocks initial session and floating send check for unbound assistant`() {
        val assistant = Assistant(
            id = Uuid.random(),
            workspaceId = null,
            defaultCliAgentId = CliAgent.AGY,
            defaultCliPermissionMode = CliPermissionMode.ASK,
        )
        assertNull(resolveInitialCliSession(hasCharacter = false, override = null, assistant = assistant, sharedCliAvailable = false))
        val session = resolveInitialCliSession(hasCharacter = false, override = null, assistant = assistant, sharedCliAvailable = true)
        assertNotNull(session)
        assertTrue(session!!.usesSharedWorkspace)
        assertEquals(AgyProfileMode.NATIVE_ALIGNED, session.profileMode)

        val settings = Settings(assistants = listOf(assistant), assistantId = assistant.id)
        val conversation = Conversation(
            id = Uuid.random(),
            assistantId = assistant.id,
            title = "",
            messageNodes = emptyList(),
            cliSession = session,
        )
        assertEquals(
            "no-ws",
            resolveSendBlockedReason(
                conversation = conversation,
                settings = settings,
                noModelMessage = "no-model",
                noWorkspaceMessage = "no-ws",
                noAgentMessage = "no-agent",
                sharedCliAvailable = false,
            ),
        )
        assertNull(
            resolveSendBlockedReason(
                conversation = conversation,
                settings = settings,
                noModelMessage = "no-model",
                noWorkspaceMessage = "no-ws",
                noAgentMessage = "no-agent",
                sharedCliAvailable = true,
            ),
        )
    }

    @Test
    fun `shared pure-chat mode strips all filesystem and shell tools while preserving optional search_web`() {
        val store = AgyProfileStore(tempFolder.newFolder("profiles-shared"))
        val toolsOff = store.resolveAllowedBuiltinTools(
            workspace = null,
            assistant = Assistant(enableWebSearch = false),
            guardConfig = AgyGuardConfig(),
            usesSharedWorkspace = true,
        )
        assertTrue("pure chat without search should have zero builtin tools: $toolsOff", toolsOff.isEmpty())

        val toolsSearch = store.resolveAllowedBuiltinTools(
            workspace = null,
            assistant = Assistant(enableWebSearch = true),
            guardConfig = AgyGuardConfig(blockWebSearchOverride = false),
            usesSharedWorkspace = true,
        )
        assertEquals(listOf("search_web"), toolsSearch)
    }
}
