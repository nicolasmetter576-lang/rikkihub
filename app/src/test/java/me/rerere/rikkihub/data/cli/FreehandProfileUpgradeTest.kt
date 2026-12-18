package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class FreehandProfileUpgradeTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun upgradeOnlyMigratesAnExactLegacyProfileWithConfirmedHistory() {
        val store = AgyProfileStore(temp.newFolder("profiles"))
        val files = temp.newFolder("work")
        val ws = Uuid.random()
        val workspace = WorkspaceEntity(ws.toString(), "Local", "ws", createdAt = 1, updatedAt = 2, freehand = true)
        val actor = Assistant(workspaceId = ws, defaultCliAgentId = CliAgent.AGY)
        val cli = CliAgent.initialSession(CliAgent.AGY, freehandWorkspaceId = workspace.id)
        for (confirmed in listOf(true, false)) {
            val id = Uuid.random()
            fun prepare(session: ConversationCliSession) = store.prepareProfile(
                id, session, workspace, files, null, actor, AgyGuardConfig(), "text", writeToDisk = true,
            )
            val first = prepare(cli)
            val script = checkNotNull(first.profileMountSource).resolve("config/hooks/guard.sh")
            val previous = cli.copy(
                acpSessionId = "sid", localBinding = "binding", agentProfileHash = first.agentProfileHash,
                needsHistorySeed = !confirmed, historyFingerprint = "accepted", lastActiveAtMillis = 10,
            )
            try {
                script.writeText(AgyProfileStore.FREEHAND_ORIGINAL_GUARD_SH + "# changed")
                assertTrue(runCatching { prepare(previous) }.isFailure)
                assertFalse(store.hasFreehandOrigin(id, "sid", "binding", first.agentProfileHash))
                script.writeText(AgyProfileStore.FREEHAND_ORIGINAL_GUARD_SH)
                val next = prepare(previous)
                assertEquals(first.agentProfileHash, next.agentProfileHash)
                assertEquals(AgyProfileStore.FREEHAND_GUARD_SH, script.readText())
                assertEquals(confirmed, store.hasFreehandOrigin(id, "sid", "binding", first.agentProfileHash))
                assertFalse(store.hasFreehandOrigin(id, "sid", "other", first.agentProfileHash))
            } finally {
                store.delete(id.toString())
            }
        }
    }

    @Test fun changedRuntimeOrGuardCannotReuseTheProbe() = runBlocking {
        val store = AgyProfileStore(temp.newFolder("profiles"))
        val ws = Uuid.random()
        val id = Uuid.random()
        val workspace = WorkspaceEntity(ws.toString(), "Local", "ws", createdAt = 1, updatedAt = 2, freehand = true)
        val actor = Assistant(workspaceId = ws, defaultCliAgentId = CliAgent.AGY)
        val profile = store.prepareProfile(
            id, CliAgent.initialSession(CliAgent.AGY, freehandWorkspaceId = workspace.id),
            workspace, temp.newFolder("work"), null, actor, AgyGuardConfig(), "text", writeToDisk = true,
        )
        val mount = checkNotNull(profile.profileMountSource)
        val bridge = AcpLocalBridge().start()
        try {
            store.writeRuntimeEnv(mount, bridge.hookEndpointUrl, bridge.hookToken)
            assertTrue(store.freehandHookCurrent(mount, bridge))
            store.writeRuntimeEnv(mount, bridge.hookEndpointUrl, "other")
            assertFalse(store.freehandHookCurrent(mount, bridge))
            store.writeRuntimeEnv(mount, bridge.hookEndpointUrl, bridge.hookToken)
            mount.resolve("config/hooks.json").writeText("{}")
            assertFalse(store.freehandHookCurrent(mount, bridge))
        } finally {
            bridge.close()
            store.delete(id.toString())
        }
    }
}
