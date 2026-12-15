package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.Assistant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.uuid.Uuid

class AgyProfileStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun workspace(
        mode: String = "NORMAL",
        toolEnablement: String = "{}",
    ) = WorkspaceEntity(
        id = "ws-1",
        name = "Test WS",
        root = "ws-1",
        createdAt = 1L,
        updatedAt = 1L,
        toolEnablement = toolEnablement,
        harnessMinimal = mode == "HARNESS_MINIMAL",
        bookMode = mode == "BOOK",
    )

    @Test
    fun `resolveEffectiveMode preserves legacy RAW_AGY and defaults new sessions to NATIVE_ALIGNED`() {
        val store = AgyProfileStore(tempFolder.newFolder("profiles"))
        val cfg = AgyGuardConfig(defaultMode = AgyProfileMode.NATIVE_ALIGNED)

        // New session -> workspace default (NATIVE_ALIGNED)
        assertEquals(
            AgyProfileMode.NATIVE_ALIGNED,
            store.resolveEffectiveMode(ConversationCliSession(agentId = CliAgent.AGY), cfg, usesSharedWorkspace = false),
        )
        // Legacy session with existing acpSessionId and null profileMode -> RAW_AGY
        assertEquals(
            AgyProfileMode.RAW_AGY,
            store.resolveEffectiveMode(
                ConversationCliSession(agentId = CliAgent.AGY, acpSessionId = "legacy-1"),
                cfg,
                usesSharedWorkspace = false,
            ),
        )
        // Shared workspace pure-chat always forces NATIVE_ALIGNED even if profileMode was RAW_AGY
        assertEquals(
            AgyProfileMode.NATIVE_ALIGNED,
            store.resolveEffectiveMode(
                ConversationCliSession(agentId = CliAgent.AGY, profileMode = AgyProfileMode.RAW_AGY),
                cfg,
                usesSharedWorkspace = true,
            ),
        )
    }

    @Test
    fun `resolveAllowedBuiltinTools enforces Contract A and fails closed on corrupt JSON`() {
        val store = AgyProfileStore(tempFolder.newFolder("profiles-tools"))
        val assistant = Assistant(name = "Writer", enableWebSearch = true)
        val cfg = AgyGuardConfig()

        // NORMAL mode with shell disabled
        val normalTools = store.resolveAllowedBuiltinTools(
            workspace(toolEnablement = """{"workspace_shell":false,"subagent":false}"""),
            assistant,
            cfg,
            usesSharedWorkspace = false,
        )
        assertEquals(listOf("read_file", "write_file", "edit_file", "search_web"), normalTools)

        // HARNESS_MINIMAL maps str_replace_editor + bash
        val harnessTools = store.resolveAllowedBuiltinTools(
            workspace(mode = "HARNESS_MINIMAL", toolEnablement = """{"subagent":false}"""),
            Assistant(name = "Coder", enableWebSearch = false),
            cfg,
            usesSharedWorkspace = false,
        )
        assertEquals(listOf("read_file", "write_file", "edit_file", "run_command"), harnessTools)

        // Corrupt JSON -> fail-closed 0 workspace tools
        val corruptTools = store.resolveAllowedBuiltinTools(
            workspace(toolEnablement = "{corrupt-json"),
            Assistant(name = "Safe", enableWebSearch = false),
            cfg,
            usesSharedWorkspace = false,
        )
        assertTrue(corruptTools.isEmpty())

        // Shared workspace pure-chat -> strips all fs/shell/subagent tools, keeps optional search_web only when enabled
        val sharedWithSearch = store.resolveAllowedBuiltinTools(
            workspace(),
            assistant,
            cfg,
            usesSharedWorkspace = true,
        )
        assertEquals(listOf("search_web"), sharedWithSearch)
        val sharedNoSearch = store.resolveAllowedBuiltinTools(
            workspace(),
            assistant.copy(enableWebSearch = false),
            cfg,
            usesSharedWorkspace = true,
        )
        assertTrue(sharedNoSearch.isEmpty())
    }

    @Test
    fun `prepareProfile generates compliant frontmatter hooks guard script and runtime env`() {
        val root = tempFolder.newFolder("profiles-gen")
        val store = AgyProfileStore(root)
        val convId = Uuid.random()
        val prepared = store.prepareProfile(
            conversationId = convId,
            cliSession = ConversationCliSession(agentId = CliAgent.AGY, profileMode = AgyProfileMode.NATIVE_ALIGNED),
            workspace = workspace(toolEnablement = """{"workspace_shell":false,"subagent":false}"""),
            hostFilesDir = tempFolder.newFolder("ws-files"),
            filesScope = null,
            assistant = Assistant(name = "Novelist", enableWebSearch = false),
            guardConfig = AgyGuardConfig(),
            stableSystemPrompt = "You are a literary co-author.",
            bridgedMcpTools = listOf("ext__docs__search"),
            writeToDisk = true,
        )

        assertEquals(AgyProfileMode.NATIVE_ALIGNED, prepared.effectiveMode)
        assertEquals(AgyProfileStore.MAIN_AGENT_NAME, prepared.resolvedAgentName)
        assertNotNull(prepared.profileMountSource)

        val dir = prepared.profileMountSource!!
        val agentMd = File(dir, "config/agents/rikkihub-assistant.md").readText()
        // Empirically verified agy 1.5.24 requirements:
        assertTrue(agentMd.contains("description: "))
        assertTrue(agentMd.contains("mcpServers:\n  - name: rikkihub-mcp"))
        assertFalse(agentMd.contains("mcpServers: [rikkihub-mcp]"))
        assertTrue(agentMd.contains("You are a literary co-author."))
        assertFalse(agentMd.contains("run_command"))
        assertFalse(agentMd.contains("swarm"))

        // Symlink shares OAuth/ACP storage with /root/.gemini/antigravity-cli
        val link = File(dir, "antigravity-cli").toPath()
        assertTrue(Files.isSymbolicLink(link))
        assertEquals("/root/.gemini/antigravity-cli", Files.readSymbolicLink(link).toString())

        // hooks.json uses grouped PreToolUse (matcher: "*") and flat SessionStart handler array (agy 1.5.24 schema)
        val hooksJson = File(dir, "config/hooks.json").readText()
        assertTrue(hooksJson.contains("\"matcher\": \"*\""))
        for (event in listOf("PreInvocation", "PreToolUse", "PostToolUse", "SessionStart", "Stop")) {
            assertTrue(event, hooksJson.contains("guard.sh $event"))
        }
        assertFalse(hooksJson.substringAfter("\"SessionStart\"").contains("\"matcher\""))

        // guard.sh is POSIX /bin/sh with --noproxy '*', -K config file, and fail-closed PreToolUse
        val guardSh = File(dir, "config/hooks/guard.sh").readText()
        assertTrue(guardSh.startsWith("#!/bin/sh"))
        assertTrue(guardSh.contains("--noproxy '*'"))
        assertTrue(guardSh.contains("-K "))
        assertTrue(guardSh.contains("\"decision\":\"deny\""))
        assertTrue(guardSh.contains("\"SessionStart\""))

        // runtime.env contains ONLY hook URL and hook token
        store.writeRuntimeEnv(dir, "http://127.0.0.1:45678/hook", "hook-secret-123")
        val envText = File(dir, AgyProfileStore.RUNTIME_ENV_FILE).readText()
        assertTrue(envText.contains("RIKKI_BRIDGE_URL='http://127.0.0.1:45678/hook'"))
        assertTrue(envText.contains("RIKKI_HOOK_TOKEN='hook-secret-123'"))
        assertFalse(envText.contains("MCP"))
    }

    @Test
    fun `WORKSPACE_AGENT replaces main agent body in isolated copy without mutating workspace source`() {
        val wsFiles = tempFolder.newFolder("ws-antiwriter")
        val agentsDir = File(wsFiles, ".agents/agents").apply { mkdirs() }
        val sourceFile = File(agentsDir, "chief-creator.md")
        val originalSource = """
            ---
            name: chief-creator
            description: Chief novel architect
            mainAgent: true
            subagent: false
            tools:
              - read_file
              - write_file
              - swarm
            ---

            Original workspace body that must remain untouched on disk.
        """.trimIndent()
        sourceFile.writeText(originalSource)

        val store = AgyProfileStore(tempFolder.newFolder("profiles-ws"))
        val convId = Uuid.random()
        val prepared = store.prepareProfile(
            conversationId = convId,
            cliSession = ConversationCliSession(
                agentId = CliAgent.AGY,
                profileMode = AgyProfileMode.WORKSPACE_AGENT,
                workspaceAgentName = "chief-creator",
                replaceWorkspaceAgentBody = true,
            ),
            workspace = workspace(),
            hostFilesDir = wsFiles,
            filesScope = null,
            assistant = Assistant(name = "My Rikki Assistant"),
            guardConfig = AgyGuardConfig(),
            stableSystemPrompt = "RikkiHub assistant identity body.",
            writeToDisk = true,
        )

        assertEquals("rikkihub-ws-chief-creator", prepared.resolvedAgentName)
        assertEquals(originalSource, sourceFile.readText()) // source untouched!
        val firstCopy = File(prepared.profileMountSource, "config/agents/rikkihub-ws-chief-creator.md")
        val copyMd = firstCopy.readText()
        assertTrue(copyMd.contains("RikkiHub assistant identity body."))
        assertFalse(copyMd.contains("Original workspace body"))
        assertFalse(copyMd.contains("  - swarm"))

        // The original instructions now get an isolated tool declaration too.
        val ownBody = store.prepareProfile(
            conversationId = convId,
            cliSession = ConversationCliSession(
                agentId = CliAgent.AGY,
                profileMode = AgyProfileMode.WORKSPACE_AGENT,
                workspaceAgentName = "chief-creator",
                replaceWorkspaceAgentBody = false,
            ),
            workspace = workspace(),
            hostFilesDir = wsFiles,
            filesScope = null,
            assistant = Assistant(name = "My Rikki Assistant"),
            guardConfig = AgyGuardConfig(),
            stableSystemPrompt = "RikkiHub assistant identity body.",
            writeToDisk = true,
        )
        assertEquals("rikkihub-ws-chief-creator", ownBody.resolvedAgentName)
        assertTrue(ownBody.usesWorkspaceAgentOwnBody)
        assertNotEquals(prepared.agentProfileHash, ownBody.agentProfileHash)
        val current = File(ownBody.profileMountSource, "config/agents/rikkihub-ws-chief-creator.md").readText()
        assertTrue(current.contains("Original workspace body"))
        assertFalse(current.contains("swarm"))
        assertEquals(copyMd, firstCopy.readText())
        assertEquals(originalSource, sourceFile.readText())
    }

    @Test
    fun `readTranscriptTrace parses steps tokens cache hit percent and tolerates truncated tail`() {
        val linuxDir = tempFolder.newFolder("linux-rootfs")
        val logFile = File(linuxDir, "root/.gemini/antigravity-cli/brain/sess-42/.system_generated/logs/transcript.jsonl")
        logFile.parentFile.mkdirs()
        logFile.writeText(
            """
            {"type":"USER_INPUT","text":"Hello world"}
            {"type":"PLANNER_RESPONSE","model":"gemini-3-pro","response":"Hi!","usage":{"input_tokens":1000,"cache_read_tokens":800,"output_tokens":50},"tool_calls":[{"name":"read_file"}]}
            {"type":"PLANNER_RESPONSE","truncated
            """.trimIndent(),
        )

        val trace = AgyProfileStore.readTranscriptTrace(linuxDir, "sess-42")
        assertTrue(trace.available)
        assertEquals(2, trace.totalSteps)
        assertEquals("gemini-3-pro", trace.latestModel)
        assertEquals(1000L, trace.latestInputTokens)
        assertEquals(800L, trace.latestCacheReadTokens)
        assertEquals(50L, trace.latestOutputTokens)
        assertEquals(80, trace.cacheHitPercent)
        assertEquals(listOf("read_file"), trace.steps[1].toolCalls)

        val missing = AgyProfileStore.readTranscriptTrace(linuxDir, "does-not-exist")
        assertFalse(missing.available)
    }

    @Test
    fun `delete and sweep do not follow symlinks`() = runBlocking {
        val root = tempFolder.newFolder("profiles-sweep")
        val externalTarget = tempFolder.newFolder("external-oauth")
        val sentinel = File(externalTarget, "oauth_creds.json").apply { writeText("keep-me") }

        val convDir = File(root, "gone-conv").apply { mkdirs() }
        Files.createSymbolicLink(File(convDir, "antigravity-cli").toPath(), externalTarget.toPath())
        val keptDir = File(root, "live-conv").apply { mkdirs() }

        val store = AgyProfileStore(root)
        store.sweep { id -> id == "live-conv" }

        assertFalse(Files.exists(convDir.toPath(), LinkOption.NOFOLLOW_LINKS))
        assertTrue(keptDir.isDirectory)
        assertTrue(sentinel.isFile)
        assertEquals("keep-me", sentinel.readText())
    }

    @Test
    fun `AgyGuardConfigStore saves loads tolerates corruption and rotates logs`() {
        val wsDir = tempFolder.newFolder("ws-store")
        val store = AgyGuardConfigStore()
        val saved = store.save(wsDir, AgyGuardConfig(allowAskQuestion = true, protectedDirs = listOf(".agents/hooks", "设定")))
        assertEquals(saved, store.load(wsDir))

        // Corrupt JSON falls back cleanly
        File(wsDir, AgyGuardConfigStore.CONFIG_FILE_NAME).writeText("{broken")
        assertEquals(AgyGuardConfig(), store.load(wsDir))

        // Log rotation bounds disk size & line count
        repeat(550) { i ->
            store.appendLog(wsDir, AgyGuardLogEntry(timestamp = i.toLong(), toolName = "swarm", reason = "blocked #$i"))
        }
        val fileLines = File(wsDir, AgyGuardConfigStore.LOG_FILE_NAME).readLines().filter { it.isNotBlank() }
        assertTrue(fileLines.size <= AgyGuardConfigStore.MAX_LOG_LINES)
        val recent = store.readLogs(wsDir)
        assertEquals(AgyGuardConfigStore.MAX_MEMORY_LOGS, recent.size)
        assertNull(recent.firstOrNull { it.reason.isBlank() })
    }

    @Test
    fun workspaceAgentToolsCannotRestoreDisabledPermissions() {
        val source = tempFolder.newFolder()
        val agent = File(source, ".agents/agents/editor.md").apply { parentFile!!.mkdirs() }
        val store = AgyProfileStore(tempFolder.newFolder())
        val cli = ConversationCliSession(
            agentId = CliAgent.AGY,
            profileMode = AgyProfileMode.WORKSPACE_AGENT,
            workspaceAgentName = "editor",
            replaceWorkspaceAgentBody = false,
        )
        agent.writeText("---\nname: editor\ntools: [read_file, run_command, search_web, invoke_subagent, alias]\n---\nText")
        val prepared = store.prepareProfile(
            Uuid.random(), cli, workspace(toolEnablement = """{"workspace_shell":false}"""), source,
            null, Assistant(enableWebSearch = false), AgyGuardConfig(), "Standalone",
            allowNativeSubagents = false, writeToDisk = false,
        )
        assertEquals(listOf("read_file"), prepared.preview.allowedBuiltinTools)
        assertFalse("run_command" in prepared.preview.generatedAgentFrontmatter)
    }

    @Test
    fun workspaceAgentEmptyToolsDoNotInheritAndBodyChangesInvalidateReuse() {
        val source = tempFolder.newFolder()
        val agent = File(source, ".agents/agents/editor.md").apply { parentFile!!.mkdirs() }
        val store = AgyProfileStore(tempFolder.newFolder())
        val cli = ConversationCliSession(
            agentId = CliAgent.AGY, profileMode = AgyProfileMode.WORKSPACE_AGENT,
            workspaceAgentName = "editor", replaceWorkspaceAgentBody = false,
        )
        val id = Uuid.random()
        val assistant = Assistant()
        fun project(body: String): PreparedAgyProfile {
            agent.writeText("---\nname: editor\ntools: []\n---\n$body")
            return store.prepareProfile(
                id, cli, workspace(), source, null, assistant, AgyGuardConfig(), "backup", writeToDisk = false,
            )
        }
        val original = project("Alpha")
        val edited = project("Bravo")
        assertNotEquals(original.agentProfileHash, edited.agentProfileHash)
        assertTrue(edited.preview.allowedBuiltinTools.isEmpty())
        assertFalse(store.profileDir(id.toString()).exists())
    }

    @Test
    fun nativeAlignedProfilesAvoidBothNativeAgentRootsAndDeclaredNameCollisions() {
        val ws = tempFolder.newFolder()
        File(ws, ".agents/agents/first.md").apply {
            parentFile!!.mkdirs()
            writeText("---\nname: rikkihub-assistant # preserve this role\ntools: [run_command]\n---\nWorkspace")
        }
        File(ws, ".agent/agents/rikkihub-assistant-1.md").apply {
            parentFile!!.mkdirs()
            writeText("---\nname: second\ntools: [run_command]\n---\nAnother role")
        }
        val profile = AgyProfileStore(tempFolder.newFolder()).prepareProfile(
            Uuid.random(), ConversationCliSession(agentId = CliAgent.AGY),
            workspace(toolEnablement = """{"workspace_shell":false}"""), ws,
            null, Assistant(), AgyGuardConfig(), "Approved body",
        )
        assertEquals("rikkihub-assistant-2", profile.resolvedAgentName)
        val markdown = File(profile.profileMountSource, "config/agents/${profile.resolvedAgentName}.md").readText()
        assertTrue(markdown.contains("Approved body"))
        assertFalse(markdown.contains("run_command"))
    }

    @Test
    fun nativeSkillDiscoveryHonorsWorkspaceReadAndExclusions() {
        val ws = tempFolder.newFolder()
        val manual = File(ws, ".agent/skills/review/SKILL.md").apply {
            parentFile!!.mkdirs()
            writeText("---\nname: reviewer\ndescription: Inspect change\n---\nFirst")
        }
        val id = Uuid.random()
        val assistant = Assistant()
        val store = AgyProfileStore(tempFolder.newFolder())
        fun project(read: Boolean, exclude: List<String> = emptyList()) = store.prepareProfile(
            id, ConversationCliSession(agentId = CliAgent.AGY),
            workspace(toolEnablement = """{"workspace_read_file":$read}"""), ws, null,
            assistant, AgyGuardConfig(excludedSkills = exclude), "Agent",
        )
        val enabled = project(true)
        assertEquals(listOf("reviewer"), enabled.preview.nativeSkills)
        val stamp = manual.lastModified()
        manual.writeText(manual.readText().replace("First", "Other"))
        assertTrue(manual.setLastModified(stamp))
        assertNotEquals(enabled.agentProfileHash, project(true).agentProfileHash)
        val denied = project(false)
        assertTrue(denied.preview.nativeSkills.isEmpty())
        assertTrue(File(denied.profileMountSource, "config/skills.json").readText().contains("reviewer"))
        assertTrue(project(true, listOf("reviewer")).preview.nativeSkills.isEmpty())
    }
}
