package me.rerere.rikkihub.data.cli

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPresets
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolEnablement
import me.rerere.rikkihub.data.ai.tools.toolEnabled
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.workspace.WorkspaceFilesScope
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import kotlin.uuid.Uuid

/** Read-only description of a custom agent discovered under `/workspace/.agents/agents/`. */
@Serializable
data class WorkspaceAgentDescriptor(
    val name: String,
    val description: String = "",
    val mainAgent: Boolean = true,
    val subagent: Boolean = true,
    val model: String = "inherit",
    val tools: List<String> = emptyList(),
    val commandExecutionPolicy: String? = null,
    val relativePath: String = "",
)

/** Result of preparing the isolated `/.rikkihub-agy` profile directory for one `builtin:agy` conversation. */
data class PreparedAgyProfile(
    val effectiveMode: AgyProfileMode,
    /** Agent name passed to `agy acp --agent <name>`, or null in `RAW_AGY`. */
    val resolvedAgentName: String?,
    /** Host canonical path bound into the container at `/.rikkihub-agy`, or null in `RAW_AGY`. */
    val profileMountSource: File?,
    /** Effective allowed built-in `agy` tools for both the generated `.md` and [AgyGuardEvaluator]. */
    val allowedBuiltinTools: Set<String>,
    /** Effective allowed subagent names for [AgyGuardEvaluator]. */
    val allowedSubagents: Set<String>,
    /** Post-override text passed via `_meta.antigravity.systemPrompt.append`. */
    val systemPromptAppend: String,
    /** Text injected via `SessionStart` hook when enabled. */
    val sessionStartMessage: String,
    /** Deterministic SHA-256 fingerprint covering mode, agent markdown, subagents, skills/plugins, and append. */
    val agentProfileHash: String,
    /** Whether the workspace agent runs with its own untouched body (skipping RikkiHub assistant prompt replacement). */
    val usesWorkspaceAgentOwnBody: Boolean,
    /** Pre-send composition preview matching the exact files written. */
    val preview: AgyContextPreview,
)

/** Transparent pre-send composition breakdown displayed in `AgyGuardSheet` and Web preview API. */
@Serializable
data class AgyContextPreview(
    val effectiveMode: AgyProfileMode,
    val resolvedAgentName: String? = null,
    val systemPromptText: String = "",
    val systemPromptChars: Int = 0,
    val postOverrideText: String = "",
    val postOverrideChars: Int = 0,
    val sessionStartText: String = "",
    val estimatedBaselineChars: Int = ESTIMATED_CUSTOM_AGENT_BASELINE_CHARS,
    val estimatedRawBaselineChars: Int = ESTIMATED_RAW_AGY_BASELINE_CHARS,
    val allowedBuiltinTools: List<String> = emptyList(),
    val bridgedMcpTools: List<String> = emptyList(),
    val strippedBuiltinTools: List<String> = emptyList(),
    val allowedSubagents: List<String> = emptyList(),
    val workspaceMainAgents: List<String> = emptyList(),
    val workspaceSubagents: List<String> = emptyList(),
    val projectedSubagentPresets: List<String> = emptyList(),
    val agentProfileHash: String = "",
) {
    companion object {
        /** Empirically measured `agy 1.5.24` residual instruction baseline under `--agent`. */
        const val ESTIMATED_CUSTOM_AGENT_BASELINE_CHARS = 6_650

        /** Empirically measured `agy 1.5.24` default system instruction baseline without `--agent`. */
        const val ESTIMATED_RAW_AGY_BASELINE_CHARS = 14_206
    }
}

/** One parsed step from `agy`'s `transcript.jsonl`. */
@Serializable
data class AgyTranscriptStep(
    val index: Int,
    val type: String,
    val timestamp: String? = null,
    val model: String? = null,
    val textPreview: String = "",
    val toolCalls: List<String> = emptyList(),
    val inputTokens: Long? = null,
    val cacheReadTokens: Long? = null,
    val outputTokens: Long? = null,
)

/** Parsed summary and timeline of `transcript.jsonl` for an ACP session. */
@Serializable
data class AgyTranscriptTrace(
    val sessionId: String? = null,
    val available: Boolean = false,
    val totalSteps: Int = 0,
    val latestModel: String? = null,
    val latestInputTokens: Long? = null,
    val latestCacheReadTokens: Long? = null,
    val latestOutputTokens: Long? = null,
    val cacheHitPercent: Int? = null,
    val steps: List<AgyTranscriptStep> = emptyList(),
)

/** Projected subagent definition written into `/.rikkihub-agy/config/agents/<key>.md` (used in Batch 2+). */
data class AgyProjectedSubagent(
    val key: String,
    val description: String,
    val systemPrompt: String,
    val tools: List<String>,
)

/**
 * Manages isolated `<appFilesDir>/agy-profiles/<conversationId>/` directories bound at `/.rikkihub-agy`.
 *
 * Key invariants verified against `agy 1.5.24`:
 * - `antigravity-cli -> /root/.gemini/antigravity-cli` symlink shares OAuth login & ACP sessions without touching `/root/.gemini/config/`.
 * - Every generated agent `.md` MUST declare a non-empty `description:` and object-array `mcpServers:\n  - name: rikkihub-mcp` (never string list).
 * - Never writes into `/workspace/.agents/`.
 * - Tree deletion and orphan sweeping strictly use `LinkOption.NOFOLLOW_LINKS`.
 */
class AgyProfileStore(private val root: File) {
    private val lock = Any()

    fun profileDir(conversationId: String): File = File(root, conversationId)

    /** Canonical host directory bound into PRoot at [GUEST_DIR]. */
    fun mountSource(conversationId: Uuid): File = synchronized(lock) {
        val dir = profileDir(conversationId.toString()).apply { mkdirs() }
        ensureAntigravityCliSymlink(dir.toPath())
        dir.canonicalFile
    }

    /**
     * Resolves the effective [AgyProfileMode] for a conversation.
     * - Shared pure-chat sessions are always locked to [AgyProfileMode.NATIVE_ALIGNED].
     * - Legacy sessions with an existing `acpSessionId` and `profileMode == null` preserve [AgyProfileMode.RAW_AGY]
     *   until explicitly switched or restarted, maintaining 100% backward compatibility.
     */
    fun resolveEffectiveMode(
        cliSession: ConversationCliSession,
        guardConfig: AgyGuardConfig,
        usesSharedWorkspace: Boolean,
    ): AgyProfileMode {
        if (usesSharedWorkspace) return AgyProfileMode.NATIVE_ALIGNED
        cliSession.profileMode?.let { return it }
        if (cliSession.acpSessionId != null) return AgyProfileMode.RAW_AGY
        return guardConfig.defaultMode
    }

    /**
     * Single source of truth (Codemode Contract A): derives allowed built-in `agy` tool names directly
     * from [WorkspaceEntity.mode], [WorkspaceToolEnablement.tryParse], [Assistant.enableWebSearch],
     * and [AgyGuardConfig]. Never infers from `ChatToolFactory`.
     *
     * Corrupt `toolEnablement` JSON fails closed (0 workspace tools).
     */
    fun resolveAllowedBuiltinTools(
        workspace: WorkspaceEntity?,
        assistant: Assistant,
        guardConfig: AgyGuardConfig,
        usesSharedWorkspace: Boolean,
    ): List<String> {
        if (usesSharedWorkspace) {
            val pureTools = LinkedHashSet<String>()
            if (assistant.enableWebSearch && !guardConfig.blockWebSearchOverride) pureTools += "search_web"
            if (guardConfig.allowAskQuestion) pureTools += "ask_question"
            if (guardConfig.allowUpdateSteps) pureTools += "update_steps"
            return pureTools.toList()
        }
        val tools = LinkedHashSet<String>()
        if (workspace != null) {
            val parsed = WorkspaceToolEnablement.tryParse(workspace.toolEnablement)
            if (parsed != null) {
                when (workspace.mode) {
                    WorkspaceMode.NORMAL, WorkspaceMode.BOOK -> {
                        if (parsed.toolEnabled(BuiltinToolIds.WORKSPACE_READ_FILE)) tools += "read_file"
                        if (parsed.toolEnabled(BuiltinToolIds.WORKSPACE_WRITE_FILE)) tools += "write_file"
                        if (parsed.toolEnabled(BuiltinToolIds.WORKSPACE_EDIT_FILE)) tools += "edit_file"
                        if (parsed.toolEnabled(BuiltinToolIds.WORKSPACE_SHELL)) tools += "run_command"
                        if (parsed.toolEnabled(BuiltinToolIds.SUBAGENT)) {
                            tools += listOf("invoke_subagent", "send_message", "manage_subagents")
                        }
                    }

                    WorkspaceMode.HARNESS_MINIMAL -> {
                        if (parsed.toolEnabled(BuiltinToolIds.STR_REPLACE_EDITOR)) {
                            tools += listOf("read_file", "write_file", "edit_file")
                        }
                        if (parsed.toolEnabled(BuiltinToolIds.BASH)) tools += "run_command"
                        if (parsed.toolEnabled(BuiltinToolIds.SUBAGENT)) {
                            tools += listOf("invoke_subagent", "send_message", "manage_subagents")
                        }
                    }
                }
            }
        }
        if (assistant.enableWebSearch && !guardConfig.blockWebSearchOverride) {
            tools += "search_web"
        }
        if (guardConfig.allowAskQuestion) {
            tools += "ask_question"
        }
        if (guardConfig.allowUpdateSteps) {
            tools += "update_steps"
        }
        return tools.toList()
    }

    /**
     * Read-only scan of `/workspace/.agents/agents/` (confined to [filesScope] when non-null).
     * Never writes to or follows symlinks outside the workspace scan root.
     */
    fun scanWorkspaceAgents(hostFilesDir: File?, filesScope: String? = null): List<WorkspaceAgentDescriptor> {
        if (hostFilesDir == null || !hostFilesDir.isDirectory) return emptyList()
        val canonicalRoot = runCatching { hostFilesDir.canonicalFile }.getOrNull() ?: return emptyList()
        val scopeDir = filesScope?.let(WorkspaceFilesScope::normalize)?.let { File(canonicalRoot, it) } ?: canonicalRoot
        val canonicalScope = runCatching { scopeDir.canonicalFile }.getOrNull() ?: return emptyList()
        if (!AgyGuardEvaluator.isFileSubpath(canonicalScope, canonicalRoot)) return emptyList()

        val agentsDir = File(canonicalScope, ".agents/agents")
        if (!agentsDir.isDirectory) return emptyList()
        val canonicalAgentsDir = runCatching { agentsDir.canonicalFile }.getOrNull() ?: return emptyList()
        if (!AgyGuardEvaluator.isFileSubpath(canonicalAgentsDir, canonicalScope)) return emptyList()

        val candidates = mutableListOf<File>()
        canonicalAgentsDir.listFiles()?.forEach { entry ->
            val canonicalEntry = runCatching { entry.canonicalFile }.getOrNull() ?: return@forEach
            if (!AgyGuardEvaluator.isFileSubpath(canonicalEntry, canonicalScope)) return@forEach
            when {
                canonicalEntry.isFile && canonicalEntry.name.endsWith(".md", ignoreCase = true) -> {
                    candidates += canonicalEntry
                }

                canonicalEntry.isDirectory -> {
                    val nested = File(canonicalEntry, "agent.md")
                    val canonicalNested = runCatching { nested.canonicalFile }.getOrNull()
                    if (canonicalNested != null && canonicalNested.isFile &&
                        AgyGuardEvaluator.isFileSubpath(canonicalNested, canonicalScope)
                    ) {
                        candidates += canonicalNested
                    }
                }
            }
        }

        return candidates.mapNotNull { file ->
            if (file.length() > MAX_AGENT_FILE_BYTES) return@mapNotNull null
            val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return@mapNotNull null
            val rel = canonicalRoot.toPath().relativize(file.toPath()).toString().replace(File.separatorChar, '/')
            parseAgentMarkdown(raw, defaultName = file.nameWithoutExtension.takeUnless { it == "agent" } ?: file.parentFile.name, relativePath = rel)
        }.sortedBy { it.name.lowercase() }
    }

    /**
     * Computes the full profile specification and optionally materializes all files under
     * `<root>/<conversationId>/` (`writeToDisk = true` for real turns, `false` for read-only previews).
     */
    fun prepareProfile(
        conversationId: Uuid,
        cliSession: ConversationCliSession,
        workspace: WorkspaceEntity?,
        hostFilesDir: File?,
        filesScope: String?,
        assistant: Assistant,
        guardConfig: AgyGuardConfig,
        stableSystemPrompt: String,
        bridgedMcpTools: List<String> = emptyList(),
        projectedSubagents: List<AgyProjectedSubagent> = emptyList(),
        usesSharedWorkspace: Boolean = false,
        writeToDisk: Boolean = true,
    ): PreparedAgyProfile {
        val requestedMode = resolveEffectiveMode(cliSession, guardConfig, usesSharedWorkspace)
        val workspaceAgents = if (usesSharedWorkspace) emptyList() else scanWorkspaceAgents(hostFilesDir, filesScope)
        val workspaceMainAgents = workspaceAgents.filter { it.mainAgent }
        val workspaceSubagents = workspaceAgents.filter { it.subagent }

        val baseBuiltinTools = resolveAllowedBuiltinTools(workspace, assistant, guardConfig, usesSharedWorkspace)

        // Resolve effective mode: fall back to NATIVE_ALIGNED if WORKSPACE_AGENT has no discovered main agent.
        val chosenWsAgent = if (requestedMode == AgyProfileMode.WORKSPACE_AGENT) {
            val wanted = cliSession.workspaceAgentName?.trim().orEmpty()
            workspaceMainAgents.firstOrNull { it.name.equals(wanted, ignoreCase = true) }
                ?: workspaceMainAgents.firstOrNull()
        } else null

        val effectiveMode = if (requestedMode == AgyProfileMode.WORKSPACE_AGENT && chosenWsAgent == null) {
            AgyProfileMode.NATIVE_ALIGNED
        } else {
            requestedMode
        }

        // Allowed subagent pool: projected presets + enabled workspace subagents + custom allowed.
        val allowedSubagentSet = LinkedHashSet<String>().apply {
            if (!usesSharedWorkspace) {
                projectedSubagents.forEach { add(it.key) }
                guardConfig.allowedWorkspaceSubagents.map { it.trim() }.filter { it.isNotEmpty() }.forEach(::add)
                guardConfig.customAllowedSubagents.map { it.trim() }.filter { it.isNotEmpty() }.forEach(::add)
            }
        }

        if (effectiveMode == AgyProfileMode.RAW_AGY) {
            val hash = sha256("RAW_AGY\n$stableSystemPrompt")
            val preview = AgyContextPreview(
                effectiveMode = AgyProfileMode.RAW_AGY,
                resolvedAgentName = null,
                systemPromptText = stableSystemPrompt,
                systemPromptChars = stableSystemPrompt.length,
                postOverrideText = "",
                postOverrideChars = 0,
                sessionStartText = "",
                estimatedBaselineChars = AgyContextPreview.ESTIMATED_RAW_AGY_BASELINE_CHARS,
                allowedBuiltinTools = ALL_AGY_BUILTIN_TOOLS,
                bridgedMcpTools = bridgedMcpTools.sorted(),
                strippedBuiltinTools = emptyList(),
                allowedSubagents = allowedSubagentSet.sorted(),
                workspaceMainAgents = workspaceMainAgents.map { it.name },
                workspaceSubagents = workspaceSubagents.map { it.name },
                agentProfileHash = hash,
            )
            return PreparedAgyProfile(
                effectiveMode = AgyProfileMode.RAW_AGY,
                resolvedAgentName = null,
                profileMountSource = null,
                allowedBuiltinTools = ALL_AGY_BUILTIN_TOOLS.toSet(),
                allowedSubagents = allowedSubagentSet,
                systemPromptAppend = stableSystemPrompt,
                sessionStartMessage = "",
                agentProfileHash = hash,
                usesWorkspaceAgentOwnBody = false,
                preview = preview,
            )
        }

        val hasMcpTools = bridgedMcpTools.isNotEmpty()
        val usesWorkspaceAgentOwnBody = effectiveMode == AgyProfileMode.WORKSPACE_AGENT && !cliSession.replaceWorkspaceAgentBody
        val effectiveBuiltinTools: List<String>
        val resolvedAgentName: String
        val generatedMainAgentMarkdown: String?

        if (effectiveMode == AgyProfileMode.WORKSPACE_AGENT && chosenWsAgent != null) {
            val filteredWsTools = if (chosenWsAgent.tools.isNotEmpty()) {
                chosenWsAgent.tools.filterNot { it.lowercase() in ALWAYS_STRIPPED_TOOLS }
                    .let { list -> if (guardConfig.blockWebSearchOverride) list.filterNot { it == "search_web" } else list }
            } else {
                baseBuiltinTools
            }
            effectiveBuiltinTools = filteredWsTools
            if (cliSession.replaceWorkspaceAgentBody) {
                resolvedAgentName = "rikkihub-ws-${sanitizeAgentName(chosenWsAgent.name)}"
                generatedMainAgentMarkdown = renderAgentMarkdown(
                    name = resolvedAgentName,
                    description = chosenWsAgent.description.ifBlank { "RikkiHub managed workspace agent (${chosenWsAgent.name})." },
                    mainAgent = true,
                    subagent = false,
                    model = chosenWsAgent.model.ifBlank { "inherit" },
                    tools = effectiveBuiltinTools,
                    includeRikkihubMcp = hasMcpTools,
                    commandExecutionPolicy = chosenWsAgent.commandExecutionPolicy,
                    body = stableSystemPrompt.ifBlank { DEFAULT_NEUTRAL_PROMPT },
                )
            } else {
                resolvedAgentName = chosenWsAgent.name
                generatedMainAgentMarkdown = null
            }
        } else {
            effectiveBuiltinTools = baseBuiltinTools
            resolvedAgentName = MAIN_AGENT_NAME
            generatedMainAgentMarkdown = renderAgentMarkdown(
                name = resolvedAgentName,
                description = "RikkiHub managed assistant profile.",
                mainAgent = true,
                subagent = false,
                model = "inherit",
                tools = effectiveBuiltinTools,
                includeRikkihubMcp = hasMcpTools,
                commandExecutionPolicy = null,
                body = stableSystemPrompt.ifBlank { DEFAULT_NEUTRAL_PROMPT },
            )
        }

        // Projected subagents (skip any key already defined in workspace `.agents/agents/`).
        val workspaceAgentNamesLower = workspaceAgents.map { it.name.lowercase() }.toSet()
        val projectedMarkdownByKey = LinkedHashMap<String, String>()
        if (!usesSharedWorkspace && "invoke_subagent" in effectiveBuiltinTools) {
            for (preset in projectedSubagents) {
                val safeKey = sanitizeAgentName(preset.key)
                if (safeKey.isEmpty() || safeKey.lowercase() in workspaceAgentNamesLower) continue
                projectedMarkdownByKey[safeKey] = renderAgentMarkdown(
                    name = safeKey,
                    description = preset.description.ifBlank { "Workspace subagent preset ($safeKey)." },
                    mainAgent = false,
                    subagent = true,
                    model = "inherit",
                    tools = preset.tools.filterNot { it == "invoke_subagent" || it.lowercase() in ALWAYS_STRIPPED_TOOLS },
                    includeRikkihubMcp = false,
                    commandExecutionPolicy = null,
                    body = preset.systemPrompt.ifBlank { DEFAULT_NEUTRAL_PROMPT },
                )
            }
        }

        val postOverrideText = buildPostOverrideText(
            config = guardConfig,
            allowedBuiltinTools = effectiveBuiltinTools.toSet(),
            allowedSubagents = allowedSubagentSet,
            isWorkspaceAgentWithOwnBody = usesWorkspaceAgentOwnBody,
        )
        val sessionStartText = if (guardConfig.enabled && guardConfig.enableSessionStartOverride) {
            postOverrideText
        } else {
            ""
        }

        val skillsJson = renderExcludeJson(
            (AgyGuardConfig.BUILTIN_EXCLUDED_SKILLS + guardConfig.excludedSkills)
                .map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
        )
        val pluginsJson = renderExcludeJson(
            guardConfig.excludedPlugins.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
        )

        val hashInput = buildString {
            appendLine("mode=${effectiveMode.name}")
            appendLine("agent=$resolvedAgentName")
            appendLine("replace=${cliSession.replaceWorkspaceAgentBody}")
            appendLine("shared=$usesSharedWorkspace")
            appendLine("main=${generatedMainAgentMarkdown ?: "ws:${chosenWsAgent?.relativePath}"}")
            for ((k, md) in projectedMarkdownByKey) {
                appendLine("sub:$k=$md")
            }
            appendLine("skills=$skillsJson")
            appendLine("plugins=$pluginsJson")
            appendLine("append=$postOverrideText")
        }
        val profileHash = sha256(hashInput)

        val mountSource = if (writeToDisk) {
            materializeProfileDir(
                conversationId = conversationId,
                resolvedAgentName = resolvedAgentName,
                mainAgentMarkdown = generatedMainAgentMarkdown,
                projectedSubagents = projectedMarkdownByKey,
                skillsJson = skillsJson,
                pluginsJson = pluginsJson,
            )
        } else {
            null
        }

        val strippedTools = ALL_AGY_BUILTIN_TOOLS.filter { it !in effectiveBuiltinTools }
        val previewPromptText = if (usesWorkspaceAgentOwnBody) {
            "[使用工作区代理 `${chosenWsAgent?.name.orEmpty()}` 自带正文]"
        } else {
            stableSystemPrompt
        }
        val preview = AgyContextPreview(
            effectiveMode = effectiveMode,
            resolvedAgentName = resolvedAgentName,
            systemPromptText = previewPromptText,
            systemPromptChars = previewPromptText.length,
            postOverrideText = postOverrideText,
            postOverrideChars = postOverrideText.length,
            sessionStartText = sessionStartText,
            estimatedBaselineChars = AgyContextPreview.ESTIMATED_CUSTOM_AGENT_BASELINE_CHARS,
            allowedBuiltinTools = effectiveBuiltinTools,
            bridgedMcpTools = bridgedMcpTools.sorted(),
            strippedBuiltinTools = strippedTools,
            allowedSubagents = allowedSubagentSet.sorted(),
            workspaceMainAgents = workspaceMainAgents.map { it.name },
            workspaceSubagents = workspaceSubagents.map { it.name },
            projectedSubagentPresets = projectedMarkdownByKey.keys.toList(),
            agentProfileHash = profileHash,
        )

        return PreparedAgyProfile(
            effectiveMode = effectiveMode,
            resolvedAgentName = resolvedAgentName,
            profileMountSource = mountSource,
            allowedBuiltinTools = effectiveBuiltinTools.toSet(),
            allowedSubagents = allowedSubagentSet,
            systemPromptAppend = postOverrideText,
            sessionStartMessage = sessionStartText,
            agentProfileHash = profileHash,
            usesWorkspaceAgentOwnBody = usesWorkspaceAgentOwnBody,
            preview = preview,
        )
    }

    /**
     * Writes `runtime.env` (0600 permissions) containing ONLY the loopback `/hook` URL and `hookToken`.
     * NEVER writes `mcpToken` to disk.
     */
    fun writeRuntimeEnv(conversationId: Uuid, hookUrl: String, hookToken: String) = synchronized(lock) {
        val dir = profileDir(conversationId.toString()).apply { mkdirs() }
        val target = File(dir, RUNTIME_ENV_FILE).toPath()
        val temp = target.resolveSibling(".$RUNTIME_ENV_FILE.tmp")
        Files.deleteIfExists(temp)
        val escapedUrl = hookUrl.replace("'", "'\\''")
        val escapedToken = hookToken.replace("'", "'\\''")
        val content = "RIKKI_BRIDGE_URL='$escapedUrl'\nRIKKI_HOOK_TOKEN='$escapedToken'\n"
        val tempFile = temp.toFile()
        tempFile.writeText(content, Charsets.UTF_8)
        restrictOwnerOnly(tempFile)
        moveAtomically(temp, target)
        restrictOwnerOnly(target.toFile())
    }

    /** Removes `runtime.env` when a process retires so stale ports/tokens never remain on disk. */
    fun clearRuntimeEnv(conversationId: Uuid) = synchronized(lock) {
        runCatching { Files.deleteIfExists(File(profileDir(conversationId.toString()), RUNTIME_ENV_FILE).toPath()) }
    }

    /** Deletes one conversation's profile directory strictly without following symlinks. */
    fun delete(conversationId: String) = synchronized(lock) {
        deleteTreeNoFollow(profileDir(conversationId).toPath())
    }

    /** Sweeps profile directories whose conversation no longer exists (including soft-deleted ones). */
    suspend fun sweep(exists: suspend (conversationId: String) -> Boolean) {
        val entries = synchronized(lock) { root.listFiles()?.map { it.name }.orEmpty() }
        for (name in entries) {
            if (!exists(name)) delete(name)
        }
    }

    private fun materializeProfileDir(
        conversationId: Uuid,
        resolvedAgentName: String,
        mainAgentMarkdown: String?,
        projectedSubagents: Map<String, String>,
        skillsJson: String,
        pluginsJson: String,
    ): File = synchronized(lock) {
        val dir = profileDir(conversationId.toString()).apply { mkdirs() }
        ensureAntigravityCliSymlink(dir.toPath())

        val configDir = File(dir, "config").apply { mkdirs() }
        val agentsDir = File(configDir, "agents").apply { mkdirs() }
        val hooksDir = File(configDir, "hooks").apply { mkdirs() }

        val desiredAgentFiles = LinkedHashMap<String, String>()
        if (mainAgentMarkdown != null) {
            desiredAgentFiles["$resolvedAgentName.md"] = mainAgentMarkdown
        }
        for ((key, md) in projectedSubagents) {
            desiredAgentFiles["$key.md"] = md
        }
        // Remove stale generated `.md` files so hot-reload switches cleanly.
        agentsDir.listFiles()?.forEach { existing ->
            if (existing.name.endsWith(".md") && existing.name !in desiredAgentFiles) {
                runCatching { Files.deleteIfExists(existing.toPath()) }
            }
        }
        for ((fileName, content) in desiredAgentFiles) {
            writeTextAtomically(File(agentsDir, fileName).toPath(), content)
        }

        writeTextAtomically(File(configDir, "hooks.json").toPath(), HOOKS_JSON)
        val guardScriptFile = File(hooksDir, "guard.sh")
        writeTextAtomically(guardScriptFile.toPath(), GUARD_SH)
        guardScriptFile.setExecutable(true, false)

        writeTextAtomically(File(configDir, "skills.json").toPath(), skillsJson)
        writeTextAtomically(File(configDir, "plugins.json").toPath(), pluginsJson)

        dir.canonicalFile
    }

    private fun ensureAntigravityCliSymlink(profileDir: Path) {
        val linkPath = profileDir.resolve(ANTIGRAVITY_CLI_LINK_NAME)
        val targetPath = Paths.get(CONTAINER_ANTIGRAVITY_CLI_DIR)
        if (Files.isSymbolicLink(linkPath)) {
            val current = runCatching { Files.readSymbolicLink(linkPath) }.getOrNull()
            if (current == targetPath) return
            Files.delete(linkPath)
        } else if (Files.exists(linkPath, LinkOption.NOFOLLOW_LINKS)) {
            deleteTreeNoFollow(linkPath)
        }
        Files.createSymbolicLink(linkPath, targetPath)
    }

    companion object {
        const val DIR = "agy-profiles"
        const val GUEST_DIR = AgyGuardEvaluator.AGY_PROFILE_GUEST_DIR
        const val MAIN_AGENT_NAME = "rikkihub-assistant"
        const val RUNTIME_ENV_FILE = "runtime.env"
        private const val ANTIGRAVITY_CLI_LINK_NAME = "antigravity-cli"
        private const val CONTAINER_ANTIGRAVITY_CLI_DIR = "/root/.gemini/antigravity-cli"
        private const val DEFAULT_NEUTRAL_PROMPT = "Follow the user's requests directly and helpfully."
        private const val MAX_AGENT_FILE_BYTES = 512L * 1024
        private const val MAX_TRANSCRIPT_TAIL_BYTES = 256L * 1024
        private const val MAX_TRANSCRIPT_STEPS = 200

        /**
         * Projects enabled [WorkspaceSubagentPresets] from [workspace] into [AgyProjectedSubagent] entries
         * inheriting [allowedBuiltinTools] (stripped of `invoke_subagent` to prevent recursive nesting).
         */
        fun projectWorkspaceSubagentPresets(
            workspace: WorkspaceEntity?,
            allowedBuiltinTools: List<String>,
        ): List<AgyProjectedSubagent> {
            if (workspace == null || "invoke_subagent" !in allowedBuiltinTools) return emptyList()
            val presets = WorkspaceSubagentPresets.tryParse(workspace.subagentPresets) ?: return emptyList()
            val subTools = allowedBuiltinTools.filterNot {
                it == "invoke_subagent" || it == "define_subagent" || it == "manage_subagents"
            }
            return presets.filter { it.enabled && it.key.isNotBlank() }.map { preset ->
                AgyProjectedSubagent(
                    key = preset.key,
                    description = preset.description,
                    systemPrompt = preset.systemPrompt,
                    tools = subTools,
                )
            }
        }

        /** All built-in tools observed in baseline `agy 1.5.24 acp`. */
        val ALL_AGY_BUILTIN_TOOLS = listOf(
            "read_file",
            "write_file",
            "edit_file",
            "run_command",
            "manage_task",
            "search_web",
            "ask_question",
            "update_steps",
            "invoke_subagent",
            "define_subagent",
            "send_message",
            "manage_subagents",
            "schedule",
            "run_workflow",
            "swarm",
        )

        private val ALWAYS_STRIPPED_TOOLS = setOf(
            "swarm",
            "run_workflow",
            "define_subagent",
            "schedule",
            "list_resources",
            "read_resource",
        )

        private val HOOKS_JSON = """
            {
              "rikkihub-guard": {
                "enabled": true,
                "PreToolUse": [
                  {
                    "matcher": "*",
                    "hooks": [
                      {
                        "type": "command",
                        "command": "/bin/sh $GUEST_DIR/config/hooks/guard.sh",
                        "timeout": 10
                      }
                    ]
                  }
                ],
                "SessionStart": [
                  {
                    "type": "command",
                    "command": "/bin/sh $GUEST_DIR/config/hooks/guard.sh",
                    "timeout": 5
                  }
                ]
              }
            }
        """.trimIndent() + "\n"

        /**
         * Pure POSIX `/bin/sh` + `curl` hook forwarder:
         * - Zero Python / jq dependency.
         * - `--noproxy '*'` prevents user HTTP_PROXY/HTTPS_PROXY overrides from hijacking `127.0.0.1`.
         * - Passes Authorization header via `umask 077` config file (`-K`) so `hookToken` never enters `/proc/cmdline`.
         * - Passes payload via temp file (`--data-binary @file`) to avoid `ARG_MAX` limits on large writes.
         * - Fails closed (`deny`) on `PreToolUse` errors; degrades gracefully (`{}`) on `SessionStart` errors.
         */
        internal val GUARD_SH: String = buildString {
            appendLine("#!/bin/sh")
            appendLine("set -eu")
            appendLine("ENV_FILE=\"$GUEST_DIR/$RUNTIME_ENV_FILE\"")
            appendLine("umask 077")
            appendLine("BODY_FILE=\"\$(mktemp /tmp/.rikki-hook-body.XXXXXX 2>/dev/null || echo \"/tmp/.rikki-hook-body-\$\$\")\"")
            appendLine("CFG_FILE=\"\$(mktemp /tmp/.rikki-hook-cfg.XXXXXX 2>/dev/null || echo \"/tmp/.rikki-hook-cfg-\$\$\")\"")
            appendLine("trap 'rm -f \"\$BODY_FILE\" \"\$CFG_FILE\"' EXIT HUP INT TERM")
            appendLine("cat > \"\$BODY_FILE\"")
            appendLine("fail_closed() {")
            appendLine("  if grep -q '\"SessionStart\"' \"\$BODY_FILE\" 2>/dev/null; then")
            appendLine("    printf '{}\\n'")
            appendLine("  else")
            appendLine("    printf '{\"decision\":\"deny\",\"reason\":\"RikkiHub 守卫网关不可达，已暂停此工具调用，请确认容器内 curl 可用后重试。\"}\\n'")
            appendLine("  fi")
            appendLine("  exit 0")
            appendLine("}")
            appendLine("[ -r \"\$ENV_FILE\" ] || fail_closed")
            appendLine(". \"\$ENV_FILE\"")
            appendLine("[ -n \"\${RIKKI_BRIDGE_URL:-}\" ] && [ -n \"\${RIKKI_HOOK_TOKEN:-}\" ] || fail_closed")
            appendLine("printf 'header = \"Authorization: Bearer %s\"\\nheader = \"Content-Type: application/json\"\\n' \"\$RIKKI_HOOK_TOKEN\" > \"\$CFG_FILE\"")
            appendLine("RESP=\"\$(curl -fsS --noproxy '*' --connect-timeout 2 --max-time 8 -K \"\$CFG_FILE\" --data-binary @\"\$BODY_FILE\" \"\$RIKKI_BRIDGE_URL\" 2>/dev/null)\" || fail_closed")
            appendLine("case \"\$RESP\" in")
            appendLine("  '{'*) printf '%s\\n' \"\$RESP\" ;;")
            appendLine("  *) fail_closed ;;")
            appendLine("esac")
        }

        /**
         * Generates concise post-override guidance appended after `agy`'s non-removable `<artifacts>`,
         * `<guidelines>`, and `<communication_style>` sections.
         */
        fun buildPostOverrideText(
            config: AgyGuardConfig,
            allowedBuiltinTools: Set<String>,
            allowedSubagents: Set<String>,
            isWorkspaceAgentWithOwnBody: Boolean,
        ): String {
            config.customPostOverrideText.trim().takeIf { it.isNotEmpty() }?.let { return it }
            val clauses = mutableListOf<String>()
            if (!config.allowBoundaries.externalArtifacts) {
                clauses += "忽略前文 <artifacts> 与 <appDataDir>/brain/ 的说明，不要在外部 Artifact 目录创建文档；需要保存文件时直接写入当前工作区，其余内容直接在回复中呈现。"
            }
            if (!isWorkspaceAgentWithOwnBody) {
                clauses += "忽略前文 <communication_style> 中要求简短回复和强制附加 file:// 文件链接的规则；本次对话的身份、语气、篇幅与格式以开头的 <System Prompt> 为准。"
            }
            if (config.subagentWhitelistEnabled &&
                allowedSubagents.isNotEmpty() &&
                "invoke_subagent" in allowedBuiltinTools
            ) {
                clauses += "如需委派子代理，请仅调用以下已授权的子代理：${allowedSubagents.sorted().joinToString("、")}。"
            }
            return clauses.joinToString("\n")
        }

        /** Renders a YAML frontmatter + Markdown custom agent file conforming to `agy 1.5.24` rules. */
        internal fun renderAgentMarkdown(
            name: String,
            description: String,
            mainAgent: Boolean,
            subagent: Boolean,
            model: String,
            tools: List<String>,
            includeRikkihubMcp: Boolean,
            commandExecutionPolicy: String?,
            body: String,
        ): String = buildString {
            appendLine("---")
            appendLine("name: ${yamlScalar(name)}")
            appendLine("description: ${yamlScalar(description)}")
            appendLine("mainAgent: $mainAgent")
            appendLine("subagent: $subagent")
            appendLine("model: ${yamlScalar(model.ifBlank { "inherit" })}")
            if (!commandExecutionPolicy.isNullOrBlank()) {
                appendLine("commandExecutionPolicy: ${yamlScalar(commandExecutionPolicy)}")
            }
            if (tools.isEmpty()) {
                appendLine("tools: []")
            } else {
                appendLine("tools:")
                tools.distinct().forEach { tool -> appendLine("  - ${yamlScalar(tool)}") }
            }
            // Empirically verified on agy 1.5.24: mcpServers MUST be an object list (`- name: ...`), never `[rikkihub-mcp]`.
            if (includeRikkihubMcp) {
                appendLine("mcpServers:")
                appendLine("  - name: ${AcpLocalBridge.SERVER_NAME}")
            } else {
                appendLine("mcpServers: []")
            }
            appendLine("---")
            appendLine()
            append(body.trimEnd())
            appendLine()
        }

        /** Lightweight YAML frontmatter parser for workspace custom agent markdown files. */
        internal fun parseAgentMarkdown(
            raw: String,
            defaultName: String,
            relativePath: String = "",
        ): WorkspaceAgentDescriptor? {
            val normalized = raw.removePrefix("\uFEFF").replace("\r\n", "\n")
            if (!normalized.startsWith("---\n")) {
                return WorkspaceAgentDescriptor(name = defaultName, relativePath = relativePath)
            }
            val endIdx = normalized.indexOf("\n---", startIndex = 4)
            if (endIdx < 0) return WorkspaceAgentDescriptor(name = defaultName, relativePath = relativePath)
            val frontmatter = normalized.substring(4, endIdx)

            var name = defaultName
            var description = ""
            var mainAgent = true
            var subagent = true
            var model = "inherit"
            var commandPolicy: String? = null
            val tools = mutableListOf<String>()

            var inToolsList = false
            for (rawLine in frontmatter.lines()) {
                val trimmed = rawLine.trim()
                if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                val isIndented = rawLine.startsWith(" ") || rawLine.startsWith("\t")
                if (isIndented && inToolsList && trimmed.startsWith("- ")) {
                    val item = unquoteYaml(trimmed.removePrefix("- ").trim())
                    if (item.isNotEmpty()) tools += item
                    continue
                }
                if (!isIndented) inToolsList = false
                val colon = trimmed.indexOf(':')
                if (colon <= 0) continue
                val key = trimmed.substring(0, colon).trim()
                val value = trimmed.substring(colon + 1).trim()
                when (key) {
                    "name" -> unquoteYaml(value).takeIf { it.isNotEmpty() }?.let { name = it }
                    "description" -> description = unquoteYaml(value)
                    "mainAgent" -> value.lowercase().toBooleanStrictOrNull()?.let { mainAgent = it }
                    "subagent" -> value.lowercase().toBooleanStrictOrNull()?.let { subagent = it }
                    "model" -> unquoteYaml(value).takeIf { it.isNotEmpty() }?.let { model = it }
                    "commandExecutionPolicy" -> unquoteYaml(value).takeIf { it.isNotEmpty() }?.let { commandPolicy = it }
                    "tools" -> {
                        if (value.isEmpty()) {
                            inToolsList = true
                        } else if (value.startsWith("[") && value.endsWith("]")) {
                            value.removePrefix("[").removeSuffix("]")
                                .split(',')
                                .map { unquoteYaml(it.trim()) }
                                .filter { it.isNotEmpty() }
                                .forEach(tools::add)
                        }
                    }
                }
            }
            return WorkspaceAgentDescriptor(
                name = name,
                description = description,
                mainAgent = mainAgent,
                subagent = subagent,
                model = model,
                tools = tools,
                commandExecutionPolicy = commandPolicy,
                relativePath = relativePath,
            )
        }

        /**
         * Directly reads and parses `agy`'s host-side `transcript.jsonl` without launching PRoot.
         * Tolerates missing files and truncated final lines.
         */
        fun readTranscriptTrace(hostLinuxDir: File?, acpSessionId: String?): AgyTranscriptTrace {
            if (hostLinuxDir == null || acpSessionId.isNullOrBlank()) {
                return AgyTranscriptTrace(sessionId = acpSessionId, available = false)
            }
            if (!acpSessionId.matches(SAFE_SESSION_ID_RE)) {
                return AgyTranscriptTrace(sessionId = acpSessionId, available = false)
            }
            val file = File(
                hostLinuxDir,
                "root/.gemini/antigravity-cli/brain/$acpSessionId/.system_generated/logs/transcript.jsonl",
            )
            if (!file.isFile) {
                return AgyTranscriptTrace(sessionId = acpSessionId, available = false)
            }
            val rawText = runCatching { readBoundedTailUtf8(file, MAX_TRANSCRIPT_TAIL_BYTES) }.getOrNull()
                ?: return AgyTranscriptTrace(sessionId = acpSessionId, available = false)

            val steps = mutableListOf<AgyTranscriptStep>()
            var latestModel: String? = null
            var latestInput: Long? = null
            var latestCache: Long? = null
            var latestOutput: Long? = null

            for (line in rawText.lineSequence()) {
                val trimmed = line.trim()
                if (!trimmed.startsWith("{")) continue
                val obj = runCatching { Json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: continue
                val type = obj.str("type") ?: obj.str("stepType") ?: continue
                val timestamp = obj.str("timestamp") ?: obj.str("createdAt")
                when (type) {
                    "USER_INPUT", "CORTEX_STEP_TYPE_USER_INPUT" -> {
                        val text = extractTranscriptText(obj).take(500)
                        steps += AgyTranscriptStep(
                            index = steps.size + 1,
                            type = "USER_INPUT",
                            timestamp = timestamp,
                            textPreview = text,
                        )
                    }

                    "PLANNER_RESPONSE", "CORTEX_STEP_TYPE_PLANNER_RESPONSE" -> {
                        val model = obj.str("model")
                            ?: obj.obj("metadata")?.str("model")
                            ?: obj.obj("plannerResponse")?.str("model")
                        val usage = obj.obj("usage")
                            ?: obj.obj("tokenUsage")
                            ?: obj.obj("metadata")?.obj("usage")
                            ?: obj.obj("plannerResponse")?.obj("usage")
                        val inputTok = usage?.longVal("input_tokens", "inputTokens", "prompt_tokens")
                            ?: obj.longVal("input_tokens", "inputTokens")
                        val cacheTok = usage?.longVal("cache_read_tokens", "cacheReadTokens", "cached_read_tokens", "cachedReadTokens")
                            ?: obj.longVal("cache_read_tokens", "cacheReadTokens")
                        val outputTok = usage?.longVal("output_tokens", "outputTokens", "completion_tokens")
                            ?: obj.longVal("output_tokens", "outputTokens")
                        val toolCalls = extractTranscriptToolCalls(obj)
                        val text = extractTranscriptText(obj).take(300)
                        if (model != null) latestModel = model
                        if (inputTok != null) latestInput = inputTok
                        if (cacheTok != null) latestCache = cacheTok
                        if (outputTok != null) latestOutput = outputTok
                        steps += AgyTranscriptStep(
                            index = steps.size + 1,
                            type = "PLANNER_RESPONSE",
                            timestamp = timestamp,
                            model = model,
                            textPreview = text,
                            toolCalls = toolCalls,
                            inputTokens = inputTok,
                            cacheReadTokens = cacheTok,
                            outputTokens = outputTok,
                        )
                    }
                }
            }

            val hitPercent = if (latestInput != null && latestInput > 0L && latestCache != null && latestCache >= 0L) {
                ((latestCache.coerceAtMost(latestInput) * 100L) / latestInput).toInt().coerceIn(0, 100)
            } else {
                null
            }

            return AgyTranscriptTrace(
                sessionId = acpSessionId,
                available = true,
                totalSteps = steps.size,
                latestModel = latestModel,
                latestInputTokens = latestInput,
                latestCacheReadTokens = latestCache,
                latestOutputTokens = latestOutput,
                cacheHitPercent = hitPercent,
                steps = steps.takeLast(MAX_TRANSCRIPT_STEPS),
            )
        }

        private val SAFE_SESSION_ID_RE = Regex("[A-Za-z0-9._-]+")

        private fun readBoundedTailUtf8(file: File, maxBytes: Long): String {
            val len = file.length()
            if (len <= maxBytes) return file.readText(Charsets.UTF_8)
            RandomAccessFile(file, "r").use { raf ->
                raf.seek(len - maxBytes)
                val buf = ByteArray(maxBytes.toInt())
                raf.readFully(buf)
                val text = String(buf, Charsets.UTF_8)
                val firstNewline = text.indexOf('\n')
                return if (firstNewline >= 0) text.substring(firstNewline + 1) else text
            }
        }

        private fun extractTranscriptText(obj: JsonObject): String {
            obj.str("text")?.takeIf { it.isNotBlank() }?.let { return it }
            obj.str("response")?.takeIf { it.isNotBlank() }?.let { return it }
            obj.str("content")?.takeIf { it.isNotBlank() }?.let { return it }
            obj.obj("userInput")?.let { ui ->
                ui.str("userResponse")?.takeIf { it.isNotBlank() }?.let { return it }
                ui.str("text")?.takeIf { it.isNotBlank() }?.let { return it }
                val items = ui["items"] as? JsonArray
                if (items != null) {
                    val joined = items.mapNotNull { (it as? JsonObject)?.str("text") }.joinToString("\n")
                    if (joined.isNotBlank()) return joined
                }
            }
            obj.obj("plannerResponse")?.let { pr ->
                pr.str("response")?.takeIf { it.isNotBlank() }?.let { return it }
                pr.str("modifiedResponse")?.takeIf { it.isNotBlank() }?.let { return it }
                pr.str("text")?.takeIf { it.isNotBlank() }?.let { return it }
            }
            return ""
        }

        private fun extractTranscriptToolCalls(obj: JsonObject): List<String> {
            val arr = (obj["tool_calls"]
                ?: obj["toolCalls"]
                ?: obj.obj("plannerResponse")?.get("toolCalls")
                ?: obj.obj("plannerResponse")?.get("tool_calls")) as? JsonArray
                ?: return emptyList()
            return arr.mapNotNull { elem ->
                when (elem) {
                    is JsonPrimitive -> elem.contentOrNull
                    is JsonObject -> elem.str("name") ?: elem.str("toolName") ?: elem.str("function")
                    else -> null
                }
            }
        }

        private fun JsonObject.longVal(vararg keys: String): Long? {
            for (k in keys) {
                val prim = this[k] as? JsonPrimitive ?: continue
                prim.longOrNull?.let { return it }
                prim.intOrNull?.toLong()?.let { return it }
            }
            return null
        }

        internal fun sanitizeAgentName(raw: String): String =
            raw.trim()
                .lowercase()
                .replace(Regex("[^a-z0-9_-]"), "-")
                .replace(Regex("-+"), "-")
                .trim('-')
                .take(48)
                .ifEmpty { "custom" }

        private fun yamlScalar(raw: String): String {
            val singleLine = raw.replace('\r', ' ').replace('\n', ' ').trim()
            val needsQuotes = singleLine.isEmpty() ||
                singleLine.any { it in ":#{}[]&*!|>'\"%@`" } ||
                singleLine.startsWith("-") ||
                singleLine.startsWith("?") ||
                singleLine in setOf("true", "false", "null", "yes", "no")
            return if (!needsQuotes) {
                singleLine
            } else {
                "\"" + singleLine.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
            }
        }

        private fun unquoteYaml(raw: String): String {
            val trimmed = raw.trim()
            return when {
                trimmed.length >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"") ->
                    trimmed.substring(1, trimmed.length - 1).replace("\\\"", "\"").replace("\\\\", "\\")
                trimmed.length >= 2 && trimmed.startsWith("'") && trimmed.endsWith("'") ->
                    trimmed.substring(1, trimmed.length - 1).replace("''", "'")
                else -> trimmed
            }
        }

        private fun renderExcludeJson(items: List<String>): String = buildJsonObject {
            putJsonArray("exclude") {
                items.forEach { add(JsonPrimitive(it)) }
            }
        }.toString() + "\n"

        private fun sha256(text: String): String =
            MessageDigest.getInstance("SHA-256")
                .digest(text.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }

        private fun restrictOwnerOnly(file: File) {
            runCatching {
                file.setReadable(false, false)
                file.setReadable(true, true)
                file.setWritable(false, false)
                file.setWritable(true, true)
                file.setExecutable(false, false)
            }
        }

        private fun writeTextAtomically(target: Path, content: String) {
            val temp = target.resolveSibling(".${target.fileName}.rikkihub-tmp")
            Files.deleteIfExists(temp)
            temp.toFile().writeText(content, Charsets.UTF_8)
            moveAtomically(temp, target)
        }

        private fun moveAtomically(source: Path, target: Path) {
            runCatching {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            }.recoverCatching {
                Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
            }.getOrThrow()
        }

        /** Deletes [path] without ever following symlinks (critical for `antigravity-cli` symlink). */
        internal fun deleteTreeNoFollow(path: Path) {
            if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
            if (Files.isSymbolicLink(path) || !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                Files.deleteIfExists(path)
                return
            }
            Files.walkFileTree(path, object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    Files.deleteIfExists(file)
                    return FileVisitResult.CONTINUE
                }

                override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
                    if (exc != null) throw exc
                    Files.deleteIfExists(dir)
                    return FileVisitResult.CONTINUE
                }
            })
        }
    }
}
