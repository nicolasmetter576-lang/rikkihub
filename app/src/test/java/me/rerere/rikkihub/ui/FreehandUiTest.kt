package me.rerere.rikkihub.ui

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.WORKSPACE_TOOL_IDENTITY
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolEnablement
import me.rerere.rikkihub.data.ai.tools.isFreehandCommandEnabled
import me.rerere.rikkihub.data.ai.tools.resolveFreehandBashApproval
import me.rerere.rikkihub.data.cli.AcpCommand
import me.rerere.rikkihub.data.cli.AcpRuntimeInfo
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.ConversationCliSession
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.ui.components.message.tools.CommandToolUI
import me.rerere.rikkihub.ui.components.message.tools.PersistentBashToolUI
import me.rerere.rikkihub.ui.components.message.tools.ToolUIContext
import me.rerere.rikkihub.ui.components.message.tools.ToolUIRegistry
import me.rerere.rikkihub.ui.components.message.tools.commandStatus
import me.rerere.rikkihub.ui.components.message.tools.isRunningCommand
import me.rerere.rikkihub.ui.pages.chat.cli.canCompactFreehand
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceModeChange
import me.rerere.rikkihub.ui.pages.extensions.workspace.badge
import me.rerere.rikkihub.ui.pages.extensions.workspace.toolSettingPatch
import me.rerere.rikkihub.ui.pages.extensions.workspace.workspaceModeColumns
import me.rerere.rikkihub.ui.pages.extensions.workspace.workspaceModeLabels
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class FreehandUiTest {
    private val workspace = WorkspaceEntity("w", "test", "w", createdAt = 0, updatedAt = 0, freehand = true)

    @Test
    fun modeOrderAndBadgeDoNotFollowStorageOrder() {
        assertEquals(listOf(WorkspaceMode.NORMAL, WorkspaceMode.BOOK, WorkspaceMode.HARNESS_MINIMAL,
            WorkspaceMode.FREEHAND), workspaceModeLabels.map { it.first })
        assertEquals(R.string.workspace_mode_short_freehand, workspace.mode.badge())
    }

    @Test
    fun rowUsesMeasuredLabelWidthsAndAllThreeGaps() {
        val widths = listOf(48, 48, 48, 84)
        assertEquals(4, workspaceModeColumns(234, widths, 2))
        assertEquals(2, workspaceModeColumns(233, widths, 2))
        assertEquals(2, workspaceModeColumns(300, listOf(98, 56, 86, 107), 2))
    }

    @Test
    fun allTwelveTransitionsHaveOneCombinedDecision() {
        for (source in WorkspaceMode.entries) for (target in WorkspaceMode.entries - source) {
            val change = WorkspaceModeChange(workspace.withMode(source), target, false, false, false)
            val label = "$source -> $target"
            assertFalse(label, change.needsConfirmation)
            assertTrue(label, change.copy(generating = true).needsConfirmation)
            assertTrue(label, change.copy(unconfirmed = true).needsConfirmation)
            if (source == WorkspaceMode.BOOK) {
                assertTrue(label, change.copy(bookProtection = true).needsConfirmation)
                assertTrue(label, change.copy(bookProtection = true, generating = true).needsConfirmation)
            }
        }
    }

    @Test
    fun freehandCommandControlsReplaceBothConflictingValuesOnlyInFreehand() {
        val bash = BuiltinToolIds.BASH
        val shell = BuiltinToolIds.WORKSPACE_SHELL
        val previous = mapOf(bash to true, shell to false)
        val json = WorkspaceToolEnablement.validatedJson(previous)
        assertFalse(workspace.copy(toolEnablement = json).isFreehandCommandEnabled())
        for (enabled in listOf(true, false)) {
            val patch = workspace.toolSettingPatch(bash, enabled)
            val edited = workspace.copy(toolEnablement = WorkspaceToolEnablement.mergedJson(json, patch))
            assertEquals(enabled, edited.isFreehandCommandEnabled())
            assertEquals(enabled, resolveFreehandBashApproval(previous + patch, remoteEnabled = true))
            assertEquals(enabled, resolveFreehandBashApproval(previous + patch, remoteEnabled = false))
        }
        assertEquals(mapOf(shell to false), workspace.withMode(WorkspaceMode.NORMAL).toolSettingPatch(shell, false))
    }

    @Test
    fun renamedFreehandBashUsesItsIssuedIdentityWhileMinimalBashKeepsItsRenderer() {
        val tool = UIMessagePart.Tool("id", "renamed", "{}", metadata = buildJsonObject {
            putJsonObject(WORKSPACE_TOOL_IDENTITY) {
                put("workspaceId", "w")
                put("stableId", "bash")
                put("implementationId", "freehand_bash")
                put("mode", "freehand")
            }
        })
        assertSame(CommandToolUI, ToolUIRegistry.resolve(tool))
        assertSame(PersistentBashToolUI, ToolUIRegistry.resolve(tool.copy(toolName = "bash", metadata = null)))
        val content = buildJsonObject { put("status", "outcome_unknown"); put("timed_out", true) }
        assertEquals(R.string.freehand_command_unknown, ToolUIContext(tool, tool.inputAsJson(), content, false).commandStatus())
    }

    @Test
    fun manualCompactRequiresTheCurrentFreehandSessionAndItsOwnCommandList() {
        val cli = ConversationCliSession(CliAgent.AGY, acpSessionId = "session", hostKey = "w", freehandWorkspaceId = "w")
        val runtime = AcpRuntimeInfo(commands = listOf(AcpCommand("compact", "")))
        assertTrue(cli.canCompactFreehand(runtime))
        assertFalse(cli.canCompactFreehand(null))
        assertFalse(cli.canCompactFreehand(runtime.copy(commands = listOf(AcpCommand("compact-history", "")))))
        assertFalse(cli.copy(needsHistorySeed = true).canCompactFreehand(runtime))
        assertFalse(cli.copy(hostKey = "other").canCompactFreehand(runtime))
        assertFalse(cli.copy(freehandWorkspaceId = null).canCompactFreehand(runtime))
    }

    @Test
    fun stopBarOnlyClaimsACommandIsRunningAfterItStartsAndBeforeItMovesToBackground() {
        val started = kotlin.time.Instant.fromEpochMilliseconds(1000)
        val command = UIMessagePart.Tool("id", "acp_run_command", "{}", startedAt = started,
            metadata = buildJsonObject { putJsonObject("acp") { put("status", "in_progress") } })
        assertTrue(command.isRunningCommand)
        assertFalse(command.copy(startedAt = null).isRunningCommand)
        assertFalse(command.copy(approvalState = ToolApprovalState.Pending).isRunningCommand)
        assertFalse(command.copy(metadata = buildJsonObject { putJsonObject("acp") { put("status", "background") } }).isRunningCommand)
    }

    @Test
    fun lateAgyExitWinsOverBackgroundFlagAndDeniedNeverBecomesCompleted() {
        val command = UIMessagePart.Tool("id", "acp_run_command", "{}")
        fun state(status: String, approval: ToolApprovalState = ToolApprovalState.Auto): Int {
            val tool = command.copy(approvalState = approval, metadata = buildJsonObject {
                putJsonObject("acp") {
                    put("status", status)
                    put("backgroundTask", true)
                    put("backgroundTaskId", "42")
                }
            })
            assertSame(CommandToolUI, ToolUIRegistry.resolve(tool))
            return ToolUIContext(tool, tool.inputAsJson(), null, false).commandStatus()
        }
        assertEquals(R.string.freehand_command_background, state("background"))
        assertEquals(R.string.freehand_command_unknown, state("interrupted_unconfirmed"))
        assertEquals(R.string.freehand_command_done, state("completed"))
        assertEquals(R.string.freehand_command_denied, state("completed", ToolApprovalState.Denied()))
        assertEquals(R.string.freehand_command_pending, state("pending", ToolApprovalState.Pending))
    }
}
