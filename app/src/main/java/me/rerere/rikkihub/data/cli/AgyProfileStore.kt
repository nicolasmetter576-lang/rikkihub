package me.rerere.rikkihub.data.cli

import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteDatabaseCorruptException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.SUBAGENT_DEFAULT_STEPS
import me.rerere.rikkihub.data.ai.tools.SubagentPresetGenerationConfig
import me.rerere.rikkihub.data.ai.tools.SubagentPresetModelSelection
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPreset
import me.rerere.rikkihub.data.ai.tools.WorkspaceSubagentPresets
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolEnablement
import me.rerere.rikkihub.data.ai.tools.isFreehandCommandEnabled
import me.rerere.rikkihub.data.ai.tools.declaredWorkspaceToolIds
import me.rerere.rikkihub.data.ai.tools.resolveWorkspaceToolApproval
import me.rerere.rikkihub.data.ai.tools.toolEnabled
import me.rerere.rikkihub.data.cli.AcpLocalBridge.Companion.definition
import me.rerere.rikkihub.data.creator.session.CreatorCanonicalizer
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.files.SkillFileEntry
import me.rerere.rikkihub.data.files.SkillFrontmatterParser
import me.rerere.rikkihub.data.files.SkillMetadata
import me.rerere.rikkihub.data.files.filesForProjection
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.specialistDispatch
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.workspace.WorkspaceFilesScope
import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import kotlin.uuid.Uuid

internal val AGY_SUBAGENT_TOOLS = setOf("invoke_subagent", "send_message", "manage_subagents")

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
    val excludeDefaultComponents: Boolean = false,
    @Transient internal val declaresTools: Boolean = tools.isNotEmpty(),
    @Transient internal val body: String = "",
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
    val isProjectionCurrent: (suspend () -> Boolean)? = null,
    internal val agentBody: String? = null,
    internal val subagentDescriptions: List<Pair<String, String>> = emptyList(),
    internal val legacyProfileHashes: Set<String> = emptySet(),
    internal val appliedProfile: ConversationCliSession.AppliedProfile? = null,
    internal val previousProfileChanged: Boolean = false,
)

/** One ordered segment of the context spliced for a `builtin:agy` turn. */
@Serializable
data class AgyContextSection(
    val key: String,
    val label: String,
    val layer: String,
    val delivery: String,
    val chars: Int,
    val content: String = "",
    val note: String = "",
)

/** Live process, disk profile, and session-hash alignment snapshot (strictly read-only). */
@Serializable
data class AgyRuntimeAlignment(
    val acpSessionId: String? = null,
    val processAlive: Boolean = false,
    val processBusy: Boolean = false,
    val activeSessionId: String? = null,
    /** `"READY"`, `"NOT_WRITTEN"`, or `"NOT_APPLICABLE"`. */
    val diskProfileStatus: String = "NOT_WRITTEN",
    /** `"NO_SESSION"`, `"SYNCED"`, `"RESTORE_PENDING"`, `"REBUILD_REQUIRED"`, or `"BODY_UNVERIFIED"`. */
    val configSyncStatus: String = "NO_SESSION",
    val rebuildReasons: List<String> = emptyList(),
    val workspaceAgentBodyUnverified: Boolean = false,
    val worldInfoDedupCandidateCount: Int = 0,
    val worldInfoDedupSkippedCount: Int = 0,
)

@Serializable
data class AgySpecialistPreview(
    val key: String,
    val name: String,
    val description: String,
    val model: String,
    val tools: List<String>,
    val acceptsContext: Boolean,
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
    val nativeSkills: List<String> = emptyList(),
    val platformDeclarations: List<String> = emptyList(),
    val strippedBuiltinTools: List<String> = emptyList(),
    val allowedSubagents: List<String> = emptyList(),
    val workspaceMainAgents: List<String> = emptyList(),
    val workspaceSubagents: List<String> = emptyList(),
    val projectedSubagentPresets: List<String> = emptyList(),
    val agentProfileHash: String = "",
    val generatedAgentFrontmatter: String = "",
    val stableSections: List<AgyContextSection> = emptyList(),
    val dynamicSections: List<AgyContextSection> = emptyList(),
    val runtimeAlignment: AgyRuntimeAlignment = AgyRuntimeAlignment(),
    val subagentProjectionIssues: Map<String, AgyProjectionIssue> = emptyMap(),
    val controlledSpecialists: List<AgySpecialistPreview> = emptyList(),
    val specialistUnavailable: Map<String, String> = emptyMap(),
    val canRequest: Boolean = false,
    val companionMode: CollaborationMode? = null,
    val companionName: String? = null,
) {
    companion object {
        /** Empirically measured `agy 1.5.24` residual instruction baseline under `--agent`. */
        const val ESTIMATED_CUSTOM_AGENT_BASELINE_CHARS = 6_650

        /** Empirically measured `agy 1.5.24` default system instruction baseline without `--agent`. */
        const val ESTIMATED_RAW_AGY_BASELINE_CHARS = 14_206
    }
}

/** Atomic token usage snapshot from a single `PLANNER_RESPONSE` step with explicit accounting semantics. */
@Serializable
data class AgyTokenSnapshot(
    val inputTokens: Long? = null,
    val cacheReadTokens: Long? = null,
    val outputTokens: Long? = null,
    /** `"UNCACHED_PLUS_CACHE"`, `"TOTAL_INCLUSIVE"`, or `"UNKNOWN"`. */
    val accountingMode: String = "UNKNOWN",
    val cacheHitPercent: Int? = null,
)

/** One tool call recorded inside a `PLANNER_RESPONSE` transcript step. */
@Serializable
data class AgyTranscriptToolCall(
    val name: String,
    val argsSummary: String = "",
)

/** Rich timeline entry from `agy`'s `transcript.jsonl` covering all observed step types. */
@Serializable
data class AgyTranscriptEntry(
    val index: Int,
    val sourceStepIndex: Int? = null,
    val type: String,
    val source: String? = null,
    val status: String? = null,
    val timestamp: String? = null,
    val model: String? = null,
    val contentPreview: String = "",
    val thinkingPreview: String = "",
    val toolCalls: List<AgyTranscriptToolCall> = emptyList(),
    val inputTokens: Long? = null,
    val cacheReadTokens: Long? = null,
    val outputTokens: Long? = null,
    val hasTruncatedFields: Boolean = false,
    val isRikkihubSessionStart: Boolean = false,
    val isError: Boolean = false,
)

/** On-demand bounded full detail of a single step loaded from `transcript_full.jsonl` (or `transcript.jsonl`). */
@Serializable
data class AgyTranscriptStepDetail(
    val sessionId: String,
    val sourceStepIndex: Int,
    val type: String,
    val timestamp: String? = null,
    val model: String? = null,
    val content: String = "",
    val thinking: String = "",
    val toolCalls: List<AgyTranscriptToolCall> = emptyList(),
    val fromFullLog: Boolean = false,
    val truncated: Boolean = false,
    val note: String = "",
)

/** One parsed step from `agy`'s `transcript.jsonl` (legacy projection kept compatible with existing Web/E2E callers). */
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
    /** Diagnostic status: `"OK"`, `"NO_SESSION"`, `"HOST_UNAVAILABLE"`, `"HOST_MISMATCH"`, `"FILE_MISSING"`, `"UNSAFE_PATH"`, `"READ_ERROR"`, `"EMPTY_FILE"`, `"BUDGET_EXHAUSTED"`, `"NO_SUPPORTED_STEPS"`. */
    val diagnosticCode: String = "",
    val rawLineCount: Int = 0,
    val scannedBytes: Long = 0L,
    val partialScan: Boolean = false,
    val skippedOversizedLines: Int = 0,
    val latestStepTokens: AgyTokenSnapshot? = null,
    val timeline: List<AgyTranscriptEntry> = emptyList(),
)

/** Projected subagent definition written into `/.rikkihub-agy/config/agents/<key>.md` (used in Batch 2+). */
data class AgyProjectedSubagent(
    val key: String,
    val description: String,
    val systemPrompt: String,
    val tools: List<String>,
    val presetId: String = "",
    val executionRevision: Long = 0,
)

@Serializable
enum class AgyProjectionIssue { DISABLED, UNMANAGED, NAME_CONFLICT, CONTROLLED, APPROVAL_REQUIRED, TOOL_DISABLED }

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
    private val activeProfiles = mutableSetOf<File>()

    fun profileDir(conversationId: String): File = File(root, conversationId)

    /** Only the corresponding immutable projection can count as a prepared profile. */
    fun hasDiskMainAgentFile(conversationId: Uuid, resolvedAgentName: String?, profileHash: String): Boolean {
        val name = resolvedAgentName ?: return false
        val dir = profileDir(conversationId.toString()).resolve("v-$profileHash")
        val file = dir.resolve("config/agents/$name.md")
        return Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            (matchesGuard(dir, freehand = false) || matchesGuard(dir, freehand = true))
    }

    /**
     * Resolves the effective [AgyProfileMode] for a conversation.
     * - Shared chats have no workspace agent directory. They default to [AgyProfileMode.NATIVE_ALIGNED].
     * - Legacy sessions with an existing `acpSessionId` and `profileMode == null` preserve [AgyProfileMode.RAW_AGY]
     *   until explicitly switched or restarted, maintaining 100% backward compatibility.
     */
    fun resolveEffectiveMode(
        cliSession: ConversationCliSession,
        guardConfig: AgyGuardConfig,
        usesSharedWorkspace: Boolean,
    ): AgyProfileMode {
        if (usesSharedWorkspace) return cliSession.profileMode.forSharedWorkspace()
        if (cliSession.isFreehandAgy) return AgyProfileMode.FREEHAND
        cliSession.profileMode?.takeUnless { it == AgyProfileMode.FREEHAND }?.let { return it }
        if (cliSession.acpSessionId != null) return AgyProfileMode.RAW_AGY
        return guardConfig.defaultMode.takeUnless { it == AgyProfileMode.FREEHAND } ?: AgyProfileMode.NATIVE_ALIGNED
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
        allowNativeSubagents: Boolean = false,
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
                    WorkspaceMode.NORMAL -> {
                        if (parsed.toolEnabled(BuiltinToolIds.WORKSPACE_READ_FILE)) tools += "read_file"
                        if (parsed.toolEnabled(BuiltinToolIds.WORKSPACE_WRITE_FILE)) tools += "write_file"
                        if (parsed.toolEnabled(BuiltinToolIds.WORKSPACE_EDIT_FILE)) tools += "edit_file"
                        if (parsed.toolEnabled(BuiltinToolIds.WORKSPACE_SHELL)) tools += "run_command"
                    }

                    WorkspaceMode.FREEHAND -> if (workspace.isFreehandCommandEnabled()) tools += "run_command"
                }
                if (workspace.mode != WorkspaceMode.FREEHAND && allowNativeSubagents && parsed.toolEnabled(BuiltinToolIds.SUBAGENT)) {
                    tools += AGY_SUBAGENT_TOOLS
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

        val candidates = mutableListOf<File>()
        listOf(".agents/agents", ".agent/agents").flatMap {
            val dir = File(canonicalScope, it)
            if (dir.canonicalFile == dir) dir.listFiles().orEmpty().toList() else emptyList()
        }.forEach { entry ->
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
            parseAgentMarkdown(raw, defaultName = file.nameWithoutExtension.takeUnless { it == "agent" } ?: file.parentFile!!.name, relativePath = rel)
        }.sortedBy { it.name.lowercase() }
    }

    internal class ToolSelection(
        val agents: List<WorkspaceAgentDescriptor>,
        val chosen: WorkspaceAgentDescriptor?,
        val base: List<String>,
        val effective: List<String>,
    )

    private data class WorkspaceSkill(val path: String, val name: String, val description: String, val contents: String)

    private data class Discovery(
        val excluded: Set<String>,
        val skills: List<WorkspaceSkill>,
        val plugins: Map<String, String>,
    )

    private fun discover(
        scope: File?,
        config: AgyGuardConfig,
        canRead: Boolean,
        installed: Set<String>,
        freehand: Boolean,
    ): Discovery {
        val excluded = config.excludedSkills.map { it.trim() }.filterTo(linkedSetOf()) { it.isNotEmpty() }
        if (scope == null) return Discovery(excluded, emptyList(), emptyMap())
        fun children(path: File): List<File> {
            if (path.canonicalFile != path || Files.notExists(path.toPath(), LinkOption.NOFOLLOW_LINKS)) return emptyList()
            return (path.listFiles() ?: throw IOException("无法读取工作区的技能或插件目录。")).sortedBy { it.name }
        }
        fun skillHeader(folder: File): SkillMetadata? {
            val file = folder.resolve("SKILL.md")
            if (file.canonicalFile != file || !file.isFile || file.length() > MAX_AGENT_FILE_BYTES) return null
            val meta = SkillFrontmatterParser.parse(file.readText())
            return SkillMetadata(meta["name"] ?: return null, meta["description"].orEmpty(), skillDir = folder)
        }
        val skills = listOf(".agents/skills", ".agent/skills").flatMap { path ->
            children(scope.resolve(path)).mapNotNull { folder ->
                val source = skillHeader(folder) ?: return@mapNotNull null
                if (!canRead) excluded += source.name
                if (source.name in excluded || source.name in installed) return@mapNotNull null
                val files = source.filesForProjection(Int.MAX_VALUE)
                check(files.any { it.path == "SKILL.md" }) { "工作区技能已变化，请重新发送。" }
                WorkspaceSkill("$path/${folder.name}", source.name, source.description, CliSkills.fingerprint(files))
            }
        }
        // Only declarations in the mounted workspace are relevant. Never follow external plugin paths.
        val plugins = mutableMapOf<String, String>()
        if (!freehand) {
            val disabled = config.excludedPlugins.map { it.trim() }.toSet()
            fun readConfig(file: File): JsonObject? {
                if (file.canonicalFile != file || !file.isFile || file.length() > MAX_AGENT_FILE_BYTES) return null
                val text = file.readText()
                return runCatching { pluginJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
            }
            for (path in listOf(".agents/plugins", ".agent/plugins", "_agents/plugins")) {
                for (folder in children(scope.resolve(path))) {
                    if (folder.name in disabled) continue
                    val metadata = readConfig(folder.resolve("plugin.json")) ?: continue
                    if ((metadata["disabled"] as? JsonPrimitive)?.booleanOrNull == true) continue
                    val key = "$path/${folder.name}"
                    val rules = folder.resolve("rules")
                    if (rules.canonicalFile == rules && rules.isDirectory) {
                        val files = SkillMetadata(folder.name, "", skillDir = rules).filesForProjection(Int.MAX_VALUE)
                            .filter { it.path.endsWith(".md") }
                        if (files.isNotEmpty()) plugins["$key/rules"] = CliSkills.fingerprint(files)
                    }
                    if (canRead) for (entry in children(folder.resolve("skills"))) {
                        val skill = skillHeader(entry) ?: continue
                        if (skill.name !in excluded) {
                            plugins["$key/skills/${entry.name}"] = sha256(Json.encodeToString(listOf(skill.name, skill.description)))
                        }
                    }
                    val servers = readConfig(folder.resolve("mcp_config.json"))?.obj("mcpServers") ?: continue
                    for ((name, value) in servers) {
                        val server = value as? JsonObject ?: continue
                        plugins["$key/mcp/$name"] = CreatorCanonicalizer.canonicalDigest(buildJsonObject {
                            put("command", server.str("command"))
                            server["args"]?.let { put("args", it) }
                            put("url", server.str("url") ?: server.str("serverUrl"))
                        })
                    }
                }
            }
        }
        return Discovery(excluded, skills, plugins)
    }

    /** Local roles needing interactive approval cannot run as native AGY agents. */
    internal data class ManagedLocalRoles(
        val roleIds: Set<String>,
        val actions: Set<String>,
        val confirmDispatch: Boolean,
        val guard: AgyGuardEvalContext,
    ) {
        fun checkAction(id: String, args: JsonObject) {
            require(id in actions) { "This workspace action is unavailable." }
            val native = nativeAction.getValue(id)
            val input = if (native == "run_command") buildJsonObject {
                put("CommandLine", args.str("command").orEmpty())
                put("Cwd", args.str("cwd")?.let { AgyGuardEvaluator.normalizeGuestPath(it, "/workspace") } ?: guard.cwd)
            } else buildJsonObject { put("Path", args.str("path") ?: guard.cwd) }
            val decision = AgyGuardEvaluator.evaluate(buildJsonObject {
                put("hookEventName", "PreToolUse")
                put("cwd", guard.cwd)
                put("toolCall", buildJsonObject {
                    put("name", native)
                    put("args", input)
                })
            }, guard)
            require(decision.str("decision") == "allow") { decision.str("reason") ?: "The workspace guard denied this action." }
        }
    }

    internal fun managedLocalRoles(
        workspace: WorkspaceEntity,
        cli: ConversationCliSession,
        assistant: Assistant,
        hostFiles: File,
        filesScope: String?,
        cwd: String?,
        guard: AgyGuardConfig,
        disabledNative: Set<String>,
        disabledTools: Set<String>,
    ): ManagedLocalRoles? {
        if (!guard.enabled || !guard.subagentWhitelistEnabled || workspace.remoteEnabled ||
            workspace.mode != WorkspaceMode.NORMAL || workspace.effectiveCodemodeMode == CodemodeMode.ONLY ||
            workspace.id != assistant.workspaceId?.toString() || assistant.subagents.legacyWorkspaceId == workspace.id ||
            resolveEffectiveMode(cli, guard, false) !in setOf(AgyProfileMode.NATIVE_ALIGNED, AgyProfileMode.WORKSPACE_AGENT) ||
            !requiresManagedApproval(workspace)
        ) return null
        val selection = selectTools(cli, workspace, hostFiles, filesScope, assistant, guard,
            usesSharedWorkspace = false, allowNativeSubagents = true, disabledNativeTools = disabledNative)
        if ("invoke_subagent" !in selection.effective || BuiltinToolIds.SUBAGENT in disabledTools) return null
        val roles = WorkspaceSubagentPresets.tryParse(workspace.subagentPresets) ?: return null
        val reserved = reservedAgentNames(selection.agents) + selection.agents.map { it.name.lowercase() } +
            (guard.allowedWorkspaceSubagents + guard.customAllowedSubagents).map(::sanitizeAgentName) +
            sanitizeAgentName(selection.chosen?.let { "rikkihub-ws-${sanitizeAgentName(it.name)}" } ?: MAIN_AGENT_NAME)
        val keyCounts = roles.groupingBy { sanitizeAgentName(it.key) }.eachCount()
        val eligible = roles.filter {
            it.canInheritAgy(workspace.subagentModelId) && it.key == sanitizeAgentName(it.key) &&
                it.key !in reserved && keyCounts[it.key] == 1
        }.mapTo(linkedSetOf()) { it.id }
        if (eligible.isEmpty()) return null
        val actions = declaredWorkspaceToolIds(workspace).filterTo(linkedSetOf()) {
            nativeAction[it] in selection.effective && it !in disabledTools && AcpLocalBridge.NATIVE_PREFIX + it !in disabledTools &&
                (BuiltinToolIds.WORKSPACE_READ_FILE !in disabledTools || it !in WorkspaceToolEnablement.discoveryIds)
        }
        val directory = WorkspaceFilesScope.normalize(cwd)?.let(WorkspaceFilesScope::guestPath) ?: "/workspace"
        return ManagedLocalRoles(
            eligible, actions, resolveWorkspaceToolApproval(BuiltinToolIds.SUBAGENT, workspace.toolApprovalOverrides()),
            AgyGuardEvalContext(
                workspace.id, hostFiles, filesScope, directory, isSharedRuntime = workspace.isSharedRuntime, config = guard,
                allowedBuiltinTools = selection.effective.toSet(), exposedTargets = workspace.exposedMountTargets() - "/skills",
            ),
        )
    }

    /** History, skills and the generated agent must use the same snapshot of the workspace frontmatter. */
    internal fun selectTools(
        cliSession: ConversationCliSession,
        workspace: WorkspaceEntity?,
        hostFilesDir: File?,
        filesScope: String?,
        assistant: Assistant,
        guardConfig: AgyGuardConfig,
        usesSharedWorkspace: Boolean,
        allowNativeSubagents: Boolean,
        disabledNativeTools: Set<String>,
    ): ToolSelection {
        val agents = if (usesSharedWorkspace) emptyList() else scanWorkspaceAgents(hostFilesDir, filesScope)
        val mode = resolveEffectiveMode(cliSession, guardConfig, usesSharedWorkspace)
        if (mode == AgyProfileMode.FREEHAND) {
            val tools = if (cliSession.matchesFreehandWorkspace(assistant, workspace) && "run_command" !in disabledNativeTools) {
                listOf("run_command")
            } else emptyList()
            return ToolSelection(agents, null, tools, tools)
        }
        val chosen = if (mode == AgyProfileMode.WORKSPACE_AGENT) {
            val wanted = cliSession.workspaceAgentName?.trim().orEmpty()
            if (wanted.isEmpty()) agents.firstOrNull { it.mainAgent } else checkNotNull(
                agents.firstOrNull { it.mainAgent && it.name.equals(wanted, ignoreCase = true) },
            ) { "暂时无法读取已选择的工作区代理，请检查原文件。" }
        } else null
        val base = resolveAllowedBuiltinTools(
            workspace, assistant, guardConfig, usesSharedWorkspace, allowNativeSubagents,
        ).filterNot { it in disabledNativeTools }
        val effective = if (chosen?.declaresTools == true) chosen.tools.filter { it in base }.distinct() else base
        return ToolSelection(agents, chosen, base, effective)
    }

    /**
     * Computes the full profile specification and optionally materializes all files under
     * `<root>/<conversationId>/` (`writeToDisk = true` for real turns, `false` for read-only previews).
     */
    internal fun prepareProfile(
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
        stablePromptSections: List<CliPrompts.PromptSection> = emptyList(),
        workspaceRepository: WorkspaceRepository? = null,
        guardConfigStore: AgyGuardConfigStore? = null,
        allowNativeSubagents: Boolean = false,
        disabledNativeTools: Set<String> = emptySet(),
        selection: ToolSelection = selectTools(
            cliSession, workspace, hostFilesDir, filesScope, assistant, guardConfig,
            usesSharedWorkspace, allowNativeSubagents, disabledNativeTools,
        ),
        bridgedToolGuide: String? = null,
        skillDelivery: CliPrompts.SkillDelivery? = null,
        catalogueIdentity: String? = null,
        freehandDeviceFingerprint: String? = null,
        bridgeTools: Map<String, BridgeTool> = emptyMap(),
        recipientIdentity: String? = null,
    ): PreparedAgyProfile {
        val requestedMode = resolveEffectiveMode(cliSession, guardConfig, usesSharedWorkspace)
        val freehand = requestedMode == AgyProfileMode.FREEHAND
        val workspaceAgents = selection.agents
        val workspaceMainAgents = workspaceAgents.filter { it.mainAgent }
        val workspaceSubagents = workspaceAgents.filter { it.subagent }

        val baseBuiltinTools = selection.base

        // Resolve effective mode: fall back to NATIVE_ALIGNED if WORKSPACE_AGENT has no discovered main agent.
        val chosenWsAgent = selection.chosen

        val effectiveMode = if (requestedMode == AgyProfileMode.WORKSPACE_AGENT && chosenWsAgent == null) {
            AgyProfileMode.NATIVE_ALIGNED
        } else {
            requestedMode
        }

        val allowedSubagentSet = linkedSetOf<String>()
        if (!usesSharedWorkspace && ("invoke_subagent" in selection.effective || effectiveMode == AgyProfileMode.RAW_AGY)) {
            (guardConfig.allowedWorkspaceSubagents + guardConfig.customAllowedSubagents)
                .map { it.trim() }.filter { it.isNotEmpty() }.forEach(allowedSubagentSet::add)
        }
        val presets = if (freehand || usesSharedWorkspace) emptyList() else {
            workspace?.let { WorkspaceSubagentPresets.tryParse(it.subagentPresets) }.orEmpty()
        }

        if (effectiveMode == AgyProfileMode.RAW_AGY) {
            val hash = sha256("RAW_AGY\n$stableSystemPrompt")
            val rawStableSections = buildStableContextSections(
                stableSystemPrompt = stableSystemPrompt,
                stablePromptSections = stablePromptSections,
                delivery = "SYSTEM_PROMPT_APPEND",
                layer = "SYSTEM_PROMPT_APPEND",
                usesDefaultNeutralFallback = false,
            )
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
                stableSections = rawStableSections,
                subagentProjectionIssues = presets.associate { it.key to
                    if (it.enabled) AgyProjectionIssue.UNMANAGED else AgyProjectionIssue.DISABLED },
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

        val mcpTools = if (freehand && catalogueIdentity == null) emptyList()
            else if (bridgeTools.isNotEmpty()) bridgeTools.keys.sorted() else bridgedMcpTools.sorted()
        val hasMcpTools = mcpTools.isNotEmpty()
        val usesWorkspaceAgentOwnBody = effectiveMode == AgyProfileMode.WORKSPACE_AGENT && !cliSession.replaceWorkspaceAgentBody
        val effectiveBuiltinTools = selection.effective
        // Both .agent and .agents take precedence over --gemini-dir, even by declared name.
        val base = chosenWsAgent?.let { "rikkihub-ws-${sanitizeAgentName(it.name)}" } ?: MAIN_AGENT_NAME
        val occupied = reservedAgentNames(workspaceAgents) + workspaceAgents.map { it.name.lowercase() }
        val resolvedAgentName = generateSequence(0) { it + 1 }
            .map { if (it == 0) base else "$base-$it" }.first { it !in occupied }
        val agentBody = when {
            freehand -> listOfNotNull(
                stableSystemPrompt.ifBlank { CliTavernAdapter.freehandPrompt("run_command" in effectiveBuiltinTools) },
                bridgedToolGuide?.takeIf { hasMcpTools && it.isNotBlank() },
            ).joinToString("\n\n")
            usesWorkspaceAgentOwnBody -> requireNotNull(chosenWsAgent).body
            else -> stableSystemPrompt.ifBlank { DEFAULT_NEUTRAL_PROMPT }
        }
        val generatedMainAgentMarkdown = renderAgentMarkdown(
            name = resolvedAgentName,
            description = chosenWsAgent?.description?.takeIf { it.isNotBlank() } ?: "Assistant",
            mainAgent = true,
            subagent = false,
            model = chosenWsAgent?.model ?: "inherit",
            tools = effectiveBuiltinTools,
            includeRikkihubMcp = hasMcpTools,
            commandExecutionPolicy = chosenWsAgent?.commandExecutionPolicy,
            body = agentBody,
            excludeDefaultComponents = freehand,
        )

        val issues = linkedMapOf<String, AgyProjectionIssue>()
        val projectedMarkdownByKey = linkedMapOf<String, String>()
        val candidates = projectedSubagents.associateBy { it.key }
        val reserved = occupied + sanitizeAgentName(resolvedAgentName) +
            allowedSubagentSet.map(::sanitizeAgentName)
        val keyCounts = presets.groupingBy { sanitizeAgentName(it.key) }.eachCount()
        for (preset in presets) {
            val key = preset.key
            val candidate = candidates[key]
            val issue = when {
                !preset.enabled -> AgyProjectionIssue.DISABLED
                !guardConfig.enabled || !guardConfig.subagentWhitelistEnabled -> AgyProjectionIssue.UNMANAGED
                workspace != null && requiresManagedApproval(workspace) && preset.canInheritAgy(workspace.subagentModelId) ->
                    AgyProjectionIssue.APPROVAL_REQUIRED
                "invoke_subagent" !in effectiveBuiltinTools || "invoke_subagent" !in baseBuiltinTools ||
                    workspace?.effectiveCodemodeMode == CodemodeMode.ONLY -> AgyProjectionIssue.TOOL_DISABLED
                key != sanitizeAgentName(key) || keyCounts[key] != 1 || key in reserved -> AgyProjectionIssue.NAME_CONFLICT
                !preset.canInheritAgy(workspace?.subagentModelId) -> AgyProjectionIssue.CONTROLLED
                candidate == null -> AgyProjectionIssue.APPROVAL_REQUIRED
                else -> null
            }
            if (issue != null) {
                issues[key] = issue
                continue
            }
            projectedMarkdownByKey[key] = renderAgentMarkdown(
                name = key,
                description = preset.description,
                mainAgent = false,
                subagent = true,
                model = "inherit",
                tools = requireNotNull(candidate).tools.filter { it in effectiveBuiltinTools },
                includeRikkihubMcp = false,
                commandExecutionPolicy = null,
                body = preset.systemPrompt,
            )
        }
        allowedSubagentSet += projectedMarkdownByKey.keys
        val projected = presets.filter { it.key in projectedMarkdownByKey }
        val projectionFingerprint = WorkspaceSubagentPresets.executionFingerprint(projected)

        val guidance = if (freehand) "" else buildPostOverrideText(
            config = guardConfig,
            allowedBuiltinTools = effectiveBuiltinTools.toSet(),
            allowedSubagents = allowedSubagentSet,
            isWorkspaceAgentWithOwnBody = usesWorkspaceAgentOwnBody,
        )
        val sessionStartText = guidance.takeIf { guardConfig.enabled && guardConfig.enableSessionStartOverride }.orEmpty()
        val postOverrideText = listOfNotNull(
            guidance.takeIf { sessionStartText.isEmpty() || guardConfig.customPostOverrideText.isNotBlank() },
            bridgedToolGuide?.takeIf { usesWorkspaceAgentOwnBody },
            skillDelivery?.takeIf {
                usesWorkspaceAgentOwnBody && it.via == CliPrompts.SkillDelivery.Via.TOOL && "rk__use_skill" in mcpTools
            }?.toolPrompt(),
        ).filter { it.isNotBlank() }.joinToString("\n\n")
        val delivered = skillDelivery?.takeUnless {
            freehand || it.via == CliPrompts.SkillDelivery.Via.TOOL && "rk__use_skill" !in mcpTools
        }
        val skillFiles = CliSkills.files(delivered?.entries.orEmpty())
        val skillHashes = skillFiles.associate { (entry, files) -> entry.dir to CliSkills.fingerprint(files) }
        val nativeSkills = if (delivered?.via == CliPrompts.SkillDelivery.Via.NATIVE) skillFiles else emptyList()

        val scope = if (hostFilesDir == null || usesSharedWorkspace) null else {
            val root = hostFilesDir.canonicalFile
            filesScope?.let(WorkspaceFilesScope::normalize)?.let { File(root, it) } ?: root
        }
        val installed = nativeSkills.mapTo(hashSetOf()) { it.first.skill.name }
        val canRead = "read_file" in effectiveBuiltinTools
        val discovery = discover(scope, guardConfig, canRead, installed, freehand)
        val workspaceSkills = discovery.skills.map { it.name to it.contents }
        val skillsJson = renderExcludeJson(discovery.excluded.toList())
        val pluginsJson = renderExcludeJson(
            guardConfig.excludedPlugins.map { it.trim() }.filter { it.isNotEmpty() }.distinct(),
        )

        fun visibleSubagents(agents: List<WorkspaceAgentDescriptor>) = agents.filter { agent ->
            agent.subagent && "invoke_subagent" in effectiveBuiltinTools &&
                (!guardConfig.subagentWhitelistEnabled || allowedSubagentSet.any { it.equals(agent.name, ignoreCase = true) })
        }
        val visibleAgents = visibleSubagents(workspaceAgents)
        val appliedProfile = ConversationCliSession.AppliedProfile(
            agent = CreatorCanonicalizer.canonicalDigest(buildJsonObject {
                put("main", sha256(generatedMainAgentMarkdown))
                putJsonObject("projected") {
                    for (role in projected) putJsonObject(role.key) {
                        put("id", role.id)
                        put("agent", sha256(projectedMarkdownByKey.getValue(role.key)))
                    }
                }
                putJsonArray("agents") {
                    for (agent in visibleAgents.sortedBy { it.relativePath }) add(buildJsonObject {
                        put("header", Json.encodeToJsonElement(WorkspaceAgentDescriptor.serializer(), agent))
                        put("declaresTools", agent.declaresTools)
                        put("body", sha256(agent.body))
                    })
                }
            }),
            append = sha256(Json.encodeToString(listOf(sessionStartText, postOverrideText))),
            skills = CreatorCanonicalizer.canonicalDigest(buildJsonObject {
                putJsonArray("installed") {
                    for ((entry, _) in skillFiles.sortedBy { it.first.dir }) add(buildJsonObject {
                        val skill = entry.skill
                        put("via", delivered?.via?.name)
                        put("path", entry.dir)
                        put("builtin", skill.isBuiltin)
                        put("name", skill.name)
                        if (delivered?.via == CliPrompts.SkillDelivery.Via.NATIVE) {
                            val header = SkillFrontmatterParser.parse(skill.skillFile.readText())
                            put("declaredName", header["name"])
                            put("description", header["description"] ?: skill.description)
                        }
                    })
                }
                putJsonArray("workspace") {
                    for (skill in discovery.skills) add(buildJsonObject {
                        put("path", skill.path)
                        put("name", skill.name)
                        put("description", skill.description)
                    })
                }
                putJsonObject("plugins") { discovery.plugins.forEach { (path, digest) -> put(path, digest) } }
            }),
            tools = CreatorCanonicalizer.canonicalDigest(buildJsonObject {
                putJsonArray("native") { effectiveBuiltinTools.sorted().forEach { add(JsonPrimitive(it)) } }
                putJsonObject("bridge") {
                    for (name in mcpTools) putJsonObject(name) {
                        bridgeTools[name]?.let { tool ->
                            put("definition", tool.definition(name))
                            when (tool) {
                                is BridgeTool.Native -> put("owner", tool.rawName)
                                is BridgeTool.ExternalMcp -> {
                                    put("owner", tool.owner)
                                    put("recipient", tool.recipient)
                                }
                            }
                        }
                    }
                }
                if (hasMcpTools) put("recipient", recipientIdentity)
            }),
        )

        // Layer-2 launch fingerprint: immutable process/disk-visible identity only.
        // Runtime controls (permissions, model/mode/configValues, raw guardConfig, live workspace skills) stay outside.
        val profileHash = sha256(buildString {
            appendLine("mode=${effectiveMode.name}")
            appendLine("agent=$resolvedAgentName")
            appendLine("replace=${cliSession.replaceWorkspaceAgentBody}")
            appendLine("shared=$usesSharedWorkspace")
            if (freehand) {
                appendLine("excludeDefaultComponents=true")
                appendLine("devices=$freehandDeviceFingerprint")
                appendLine("freehandWorkspaceId=${cliSession.freehandWorkspaceId}")
                // Runtime transport hardening must not change the model profile or discard an existing channel.
                appendLine("hooks=$FREEHAND_HOOKS_JSON:$FREEHAND_ORIGINAL_GUARD_SH")
            } else if (!allowNativeSubagents) appendLine("nativeSubagents=false")
            appendLine("main=$generatedMainAgentMarkdown")
            appendLine("source=${chosenWsAgent?.relativePath}")
            appendLine("role=${assistant.id}")
            appendLine("workspace=${workspace?.id}:$filesScope")
            if (!freehand || hasMcpTools) appendLine("catalogue=$catalogueIdentity:${Json.encodeToString(mcpTools)}")
            if (!freehand) {
                appendLine("assets=${skillDelivery?.via}:${Json.encodeToString(skillHashes)}")
            }
            appendLine("start=$sessionStartText")
            if (projected.isNotEmpty()) appendLine("projection=$projectionFingerprint")
            for ((k, md) in projectedMarkdownByKey) {
                appendLine("sub:$k=$md")
            }
            appendLine("skills=$skillsJson")
            appendLine("plugins=$pluginsJson")
            appendLine("append=$postOverrideText")
        })

        // Legacy 2.147.1 fingerprint candidates for seamless APK upgrade and Freehand origin migration.
        fun legacyFingerprint(config: AgyGuardConfig, permissionMode: CliPermissionMode) = sha256(buildString {
            appendLine("mode=${effectiveMode.name}")
            appendLine("agent=$resolvedAgentName")
            appendLine("replace=${cliSession.replaceWorkspaceAgentBody}")
            appendLine("shared=$usesSharedWorkspace")
            if (freehand) {
                appendLine("excludeDefaultComponents=true")
                appendLine("devices=$freehandDeviceFingerprint")
                appendLine("freehandWorkspaceId=${cliSession.freehandWorkspaceId}")
                appendLine("hooks=$FREEHAND_HOOKS_JSON:$FREEHAND_ORIGINAL_GUARD_SH")
            } else if (!allowNativeSubagents) appendLine("nativeSubagents=false")
            appendLine("main=$generatedMainAgentMarkdown")
            appendLine("source=${chosenWsAgent?.relativePath}")
            appendLine("role=${assistant.id}")
            appendLine("workspace=${workspace?.id}:$filesScope")
            appendLine("permissions=$permissionMode:${workspace?.toolApprovals}")
            appendLine("profile=${Json.encodeToString(config)}")
            val legacyModelId = if (cliSession.agentId == CliAgent.AGY) null else cliSession.modelId
            val legacyConfig = if (cliSession.agentId == CliAgent.AGY) {
                cliSession.configValues - "model" - "thought_level"
            } else cliSession.configValues
            appendLine("model=$legacyModelId:${cliSession.modeId}:${Json.encodeToString<Map<String, String>>(legacyConfig.toSortedMap())}")
            if (!freehand || hasMcpTools) appendLine("catalogue=$catalogueIdentity:${Json.encodeToString(mcpTools)}")
            if (!freehand) {
                appendLine("assets=${skillDelivery?.via}:${Json.encodeToString(skillHashes)}")
            }
            appendLine("start=$sessionStartText")
            if (projected.isNotEmpty()) appendLine("projection=$projectionFingerprint")
            for ((k, md) in projectedMarkdownByKey) {
                appendLine("sub:$k=$md")
            }
            appendLine("skills=$skillsJson")
            appendLine("workspaceSkills=${Json.encodeToString(workspaceSkills)}")
            appendLine("plugins=$pluginsJson")
            appendLine("append=$postOverrideText")
        })
        val legacyProfileHashes = buildSet {
            for (permissionMode in CliPermissionMode.entries) {
                add(legacyFingerprint(guardConfig.copy(logDenied = true), permissionMode))
                add(legacyFingerprint(guardConfig.copy(logDenied = false), permissionMode))
            }
        }

        val agentFiles = projectedMarkdownByKey.mapKeys { "${it.key}.md" } + ("$resolvedAgentName.md" to generatedMainAgentMarkdown)
        val previousProfileChanged = cliSession.agentProfileHash?.takeIf {
            cliSession.acpSessionId != null && cliSession.agyAppliedProfile == null &&
                it != profileHash && it !in legacyProfileHashes && it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' }
        }?.let { previous ->
            val dir = profileDir(conversationId.toString()).resolve("v-$previous")
            val agents = dir.resolve("config/agents")
            agents.canonicalFile == root.canonicalFile.resolve("$conversationId/v-$previous/config/agents") &&
                agents.listFiles()?.any { it.isFile && it.extension == "md" } == true &&
                !matchesAgents(dir, agentFiles)
        } == true
        val mountSource = if (writeToDisk) {
            materializeProfileDir(
                conversationId = conversationId,
                profileHash = profileHash,
                legacyProfileHashes = legacyProfileHashes,
                agentFiles = agentFiles,
                nativeSkills = nativeSkills,
                skillHashes = skillHashes,
                skillsJson = skillsJson,
                pluginsJson = pluginsJson,
                freehand = freehand,
                previous = cliSession,
            )
        } else {
            null
        }

        val strippedTools = ALL_AGY_BUILTIN_TOOLS.filter { it !in effectiveBuiltinTools }
        val previewFrontmatter = extractFrontmatterBlock(generatedMainAgentMarkdown)
        val previewPromptText = if (freehand || usesWorkspaceAgentOwnBody) agentBody else stableSystemPrompt
        val stableContextSections = if (usesWorkspaceAgentOwnBody) {
            listOf(
                AgyContextSection(
                    key = "workspace_agent_body",
                    label = chosenWsAgent?.relativePath?.ifBlank { chosenWsAgent.name } ?: "workspace-agent",
                    layer = "STABLE_PROMPT",
                    delivery = "WORKSPACE_AGENT_FILE",
                    chars = previewPromptText.length,
                    content = previewPromptText,
                    note = "保留工作区正文，按当前授权生成独立副本。",
                ),
            )
        } else {
            val effectiveStablePromptSections = if (freehand && hasMcpTools && !bridgedToolGuide.isNullOrBlank()) {
                val baseSections = if (stablePromptSections.isNotEmpty()) stablePromptSections else listOf(
                    CliPrompts.PromptSection(
                        "freehand_runtime",
                        "Antigravity · Freehand",
                        stableSystemPrompt.ifBlank { AGY_FREEHAND_RUNTIME_PROMPT },
                    ),
                )
                baseSections + CliPrompts.PromptSection("bridged_tools", "Bridged tools", bridgedToolGuide)
            } else {
                stablePromptSections
            }
            buildStableContextSections(
                stableSystemPrompt = previewPromptText,
                stablePromptSections = effectiveStablePromptSections,
                delivery = "AGENT_MD_BODY",
                layer = "STABLE_PROMPT",
                usesDefaultNeutralFallback = !freehand && stableSystemPrompt.isBlank(),
            )
        }
        val preview = AgyContextPreview(
            effectiveMode = effectiveMode,
            resolvedAgentName = resolvedAgentName,
            systemPromptText = previewPromptText,
            systemPromptChars = previewPromptText.length,
            postOverrideText = postOverrideText,
            postOverrideChars = postOverrideText.length,
            sessionStartText = sessionStartText,
            estimatedBaselineChars = if (freehand) 0 else AgyContextPreview.ESTIMATED_CUSTOM_AGENT_BASELINE_CHARS,
            estimatedRawBaselineChars = if (freehand) 0 else AgyContextPreview.ESTIMATED_RAW_AGY_BASELINE_CHARS,
            allowedBuiltinTools = effectiveBuiltinTools,
            bridgedMcpTools = mcpTools,
            nativeSkills = (nativeSkills.map { it.first.skill.name } + workspaceSkills.map { it.first }).distinct(),
            platformDeclarations = if (hasMcpTools) listOf("call_mcp_tool", "list_resources", "read_resource", "manage_task")
                else listOf("manage_task"),
            strippedBuiltinTools = strippedTools,
            allowedSubagents = allowedSubagentSet.sorted(),
            workspaceMainAgents = workspaceMainAgents.map { it.name },
            workspaceSubagents = workspaceSubagents.map { it.name },
            projectedSubagentPresets = projectedMarkdownByKey.keys.toList(),
            subagentProjectionIssues = issues,
            agentProfileHash = profileHash,
            generatedAgentFrontmatter = previewFrontmatter,
            stableSections = stableContextSections,
        )

        val currentPolicy: (suspend () -> Boolean)? = if (
            !usesSharedWorkspace && workspace != null && workspaceRepository != null && guardConfigStore != null
        ) {
            val id = workspace.id
            val gate = workspaceRepository.runtimeGate
            val epoch = gate.currentEpoch(id)
            val check: suspend () -> Boolean = check@{
                val state = gate.snapshot(id)
                if (state.closed || state.sealed || state.quarantined || state.epochs.policyEpoch != epoch) return@check false
                val current = workspaceRepository.getById(id) ?: return@check false
                val dir = workspaceRepository.localWorkspaceDir(id, createIfMissing = false) ?: return@check false
                if (current.root != workspace.root || current.mode != workspace.mode ||
                    current.toolEnablement != workspace.toolEnablement || current.toolApprovals != workspace.toolApprovals ||
                    current.subagentModelId != workspace.subagentModelId ||
                    current.subagentAllowContext != workspace.subagentAllowContext ||
                    current.effectiveCodemodeMode != workspace.effectiveCodemodeMode ||
                    guardConfigStore.load(dir).copy(
                        logDenied = guardConfig.logDenied,
                        defaultMode = guardConfig.defaultMode,
                    ) != guardConfig
                ) return@check false
                if (freehand && (current.remoteEnabled || current.linuxRuntimeId != workspace.linuxRuntimeId ||
                        workspaceRepository.freehandDeviceFingerprint(id, filesScope) != freehandDeviceFingerprint)
                ) return@check false
                if (projected.isEmpty()) return@check gate.currentEpoch(id) == epoch
                val live = WorkspaceSubagentPresets.tryParse(current.subagentPresets) ?: return@check false
                val active = live.filter { it.key in projectedMarkdownByKey }
                WorkspaceSubagentPresets.executionFingerprint(active) == projectionFingerprint &&
                    gate.currentEpoch(id) == epoch
            }
            check
        } else null
        fun currentFiles(): Boolean {
            if (mountSource != null && (!matchesAgents(mountSource, agentFiles) ||
                    !exactFile(mountSource, "config/skills.json", skillsJson) ||
                    !exactFile(mountSource, "config/plugins.json", pluginsJson) ||
                    !matchesGuard(mountSource, freehand) ||
                    !matchesSkills(mountSource, nativeSkills, skillHashes))
            ) return false
            if (scope != null) {
                val agents = scanWorkspaceAgents(hostFilesDir, filesScope)
                if (chosenWsAgent != null) {
                    val selected = agents.firstOrNull {
                        it.mainAgent && it.name.equals(chosenWsAgent.name, ignoreCase = true)
                    } ?: return false
                    val selectedBody = if (usesWorkspaceAgentOwnBody) selected.body else chosenWsAgent.body
                    if (selected.copy(body = selectedBody) != chosenWsAgent) return false
                }
                val occupiedNow = reservedAgentNames(agents) + agents.map { it.name.lowercase() }
                if (resolvedAgentName in occupiedNow || projectedMarkdownByKey.keys.any { it in occupiedNow } ||
                    visibleSubagents(agents) != visibleAgents ||
                    discover(scope, guardConfig, canRead, installed, freehand) != discovery
                ) return false
            }
            return skillFiles.all { (entry, _) ->
                CliSkills.fingerprint(entry.skill.filesForProjection(Int.MAX_VALUE)) == skillHashes[entry.dir]
            }
        }
        val isProjectionCurrent: (suspend () -> Boolean)? = if (mountSource != null) {
            {
                withContext(Dispatchers.IO) {
                    try {
                        currentFiles() && currentPolicy?.invoke() != false
                    } catch (_: IOException) {
                        false
                    }
                }
            }
        } else null
        // A mount-only change keeps the native declarations. The live bridge must still verify
        // the original receipt against this exact SID and binding before migrating it.
        val previousLaunch = cliSession.agentProfileHash?.takeIf {
            freehand && cliSession.isFreehandAgy && cliSession.freehandWorkspaceId == workspace?.id &&
                !cliSession.needsHistorySeed && cliSession.agyAppliedProfile == appliedProfile && it != profileHash
        }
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
            isProjectionCurrent = isProjectionCurrent,
            subagentDescriptions = if ("invoke_subagent" in effectiveBuiltinTools) {
                workspaceSubagents.map { it.name to it.description } + projected.map { it.key to it.description }
            } else emptyList(),
            agentBody = if (freehand) agentBody else agentBody.trimEnd() + "\n",
            legacyProfileHashes = if (previousLaunch == null) legacyProfileHashes else legacyProfileHashes + previousLaunch,
            appliedProfile = appliedProfile,
            previousProfileChanged = previousProfileChanged,
        )
    }

    /**
     * Writes `runtime.env` (0600 permissions) containing ONLY the loopback `/hook` URL and `hookToken`.
     * NEVER writes `mcpToken` to disk.
     */
    fun writeRuntimeEnv(profileDir: File, hookUrl: String, hookToken: String) = synchronized(lock) {
        val dir = profileDir.apply { mkdirs() }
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
        activeProfiles += dir.canonicalFile
    }

    private fun exactFile(dir: File, relative: String, expected: String): Boolean {
        val f = dir.resolve(relative)
        return f.canonicalFile == dir.canonicalFile.resolve(relative) &&
            Files.isRegularFile(f.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            f.length() == expected.toByteArray().size.toLong() && f.readText() == expected
    }

    private fun matchesAgents(dir: File, agents: Map<String, String>): Boolean =
        dir.resolve("config/agents").list()?.filter { it.endsWith(".md", ignoreCase = true) }?.toSet() == agents.keys &&
            agents.all { (name, content) -> exactFile(dir, "config/agents/$name", content) }

    private fun matchesSkills(
        dir: File,
        nativeSkills: List<Pair<CliSkills.Entry, List<SkillFileEntry>>>,
        hashes: Map<String, String>,
    ): Boolean {
        val root = dir.resolve("skills")
        if (Files.notExists(root.toPath(), LinkOption.NOFOLLOW_LINKS)) return nativeSkills.isEmpty()
        if (root.canonicalFile != dir.canonicalFile.resolve("skills") ||
            root.list()?.toSet() != nativeSkills.mapTo(hashSetOf()) { it.first.dir }
        ) return false
        return nativeSkills.all { (entry, _) ->
            val copy = entry.skill.copy(skillDir = root.resolve(entry.dir))
            CliSkills.fingerprint(copy.filesForProjection(Int.MAX_VALUE)) == hashes[entry.dir]
        }
    }

    private fun matchesGuard(dir: File, freehand: Boolean): Boolean =
        exactFile(dir, "config/hooks.json", if (freehand) FREEHAND_HOOKS_JSON else HOOKS_JSON) &&
            exactFile(dir, "config/hooks/guard.sh", if (freehand) FREEHAND_GUARD_SH else GUARD_SH)

    internal fun freehandHookCurrent(dir: File, bridge: AcpLocalBridge): Boolean = synchronized(lock) {
        matchesGuard(dir, freehand = true) &&
            exactFile(dir, RUNTIME_ENV_FILE,
                "RIKKI_BRIDGE_URL='${bridge.hookEndpointUrl}'\nRIKKI_HOOK_TOKEN='${bridge.hookToken}'\n")
    }

    // The parent is private to the app. Only its v-<profile> child is mounted into the CLI.
    internal fun rememberFreehandOrigin(id: Uuid, sessionId: String, binding: String, profile: String) = synchronized(lock) {
        val owner = profileDir(id.toString())
        check(Files.isDirectory(owner.toPath(), LinkOption.NOFOLLOW_LINKS)) { FREEHAND_CHECK_FAILED }
        val temp = Files.createTempFile(owner.toPath(), ".guard-", ".tmp")
        try {
            temp.toFile().outputStream().use {
                it.write(sha256("$sessionId\u0000$binding\u0000$profile").toByteArray())
                it.fd.sync()
            }
            moveAtomically(temp, owner.resolve(".freehand-origin-${sha256(sessionId)}").toPath())
        } finally {
            Files.deleteIfExists(temp)
        }
        Unit
    }

    private fun originFile(id: Uuid, sessionId: String): File? {
        val owner = profileDir(id.toString())
        if (!Files.isDirectory(owner.toPath(), LinkOption.NOFOLLOW_LINKS) ||
            owner.canonicalFile != root.canonicalFile.resolve(id.toString())
        ) return null
        val scoped = owner.canonicalFile.resolve(".freehand-origin-${sha256(sessionId)}")
        return if (scoped.exists()) scoped else owner.canonicalFile.resolve(".freehand-origin")
    }

    internal fun hasFreehandOrigin(id: Uuid, sessionId: String, binding: String, profile: String): Boolean = synchronized(lock) {
        val file = originFile(id, sessionId) ?: return@synchronized false
        AgyRestoreOwnership.matches(file, sha256("$sessionId\u0000$binding\u0000$profile"))
    }

    internal fun hasOrMigrateFreehandOrigin(
        conversationId: Uuid,
        sessionId: String,
        binding: String,
        currentProfileHash: String,
        previousProfileHash: String? = null,
        legacyCandidates: Collection<String> = emptyList(),
    ): Boolean = synchronized(lock) {
        val file = originFile(conversationId, sessionId) ?: return@synchronized false
        val currentDigest = sha256("$sessionId\u0000$binding\u0000$currentProfileHash")
        if (AgyRestoreOwnership.matches(file, currentDigest)) return@synchronized true
        if (legacyCandidates.isEmpty()) return@synchronized false
        val candidates = buildList {
            if (!previousProfileHash.isNullOrBlank() &&
                previousProfileHash != currentProfileHash &&
                previousProfileHash in legacyCandidates
            ) {
                add(previousProfileHash)
            }
            for (candidate in legacyCandidates) {
                if (candidate.isNotBlank() && candidate != currentProfileHash && candidate !in this) {
                    add(candidate)
                }
            }
        }
        val matchedDigest = candidates
            .map { sha256("$sessionId\u0000$binding\u0000$it") }
            .firstOrNull { AgyRestoreOwnership.matches(file, it) }
            ?: return@synchronized false
        AgyRestoreOwnership.stage(file, matchedDigest, currentDigest)
        true
    }

    internal fun prepareRestoredFreehandOrigin(
        id: Uuid, sessionId: String, oldBinding: String, newBinding: String, profile: String,
    ) = synchronized(lock) {
        val file = checkNotNull(originFile(id, sessionId)) { FREEHAND_CHECK_FAILED }
        AgyRestoreOwnership.stage(
            file,
            sha256("$sessionId\u0000$oldBinding\u0000$profile"),
            sha256("$sessionId\u0000$newBinding\u0000$profile"),
        )
    }

    private fun isolatedMount(profile: File, populate: (File) -> Unit): File {
        val dir = Files.createTempDirectory(profile.parentFile.toPath(), ".running-")
        try {
            ensureAntigravityCliSymlink(dir)
            populate(dir.toFile())
            return dir.toFile()
        } catch (failure: Throwable) {
            deleteTreeNoFollow(dir)
            throw failure
        }
    }

    internal fun freehandMount(profile: File, name: String): File = isolatedMount(profile) { dir ->
        check(matchesGuard(profile, freehand = true)) { FREEHAND_CHECK_FAILED }
        val config = profile.resolve("config")
        writeConfig(dir, mapOf("$name.md" to config.resolve("agents/$name.md").readText()),
            config.resolve("skills.json").readText(), config.resolve("plugins.json").readText(), freehand = true)
    }

    /** Only immutable declarations and enabled skill copies are shared. Each Live owns its hook token and output. */
    internal fun runtimeMount(profile: File): File = isolatedMount(profile) { dir ->
        AgyRevisionStore.copyTree(profile.resolve("config"), dir.resolve("config"))
        check(matchesGuard(dir, freehand = false)) { PROFILE_CHANGED }
        dir.resolve("config/hooks/guard.sh").setExecutable(true, false)
        val skills = profile.resolve("skills")
        if (Files.isDirectory(skills.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            AgyRevisionStore.copyTree(skills, dir.resolve("skills"))
        }
    }

    /** Removes `runtime.env` when a process retires so stale ports/tokens never remain on disk. */
    fun clearRuntimeEnv(profileDir: File, bridge: AcpLocalBridge? = null) = synchronized(lock) {
        val env = File(profileDir, RUNTIME_ENV_FILE)
        runCatching {
            if (bridge != null && Files.isRegularFile(env.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                env.useLines { lines -> lines.none { it == "RIKKI_HOOK_TOKEN='${bridge.hookToken}'" } }
            ) return@runCatching
            activeProfiles -= profileDir.canonicalFile
            if (profileDir.name.startsWith(".running-")) return@runCatching deleteTreeNoFollow(profileDir.toPath())
            Files.deleteIfExists(env.toPath())
        }
    }

    /** Deletes one conversation's profile directory strictly without following symlinks. */
    fun delete(conversationId: String) = synchronized(lock) {
        deleteTreeNoFollow(profileDir(conversationId).toPath())
    }

    /** Remove only physically deleted conversations. An undo still needs the original receipt. */
    suspend fun sweep(cleanBefore: Long = 0L, exists: suspend (conversationId: String) -> Boolean) {
        val entries = synchronized(lock) { root.listFiles()?.map { it.name }.orEmpty() }
        for (name in entries) {
            if (!exists(name)) delete(name)
            else if (cleanBefore > 0L) synchronized(lock) {
                val owner = profileDir(name)
                if (!Files.isSymbolicLink(owner.toPath())) owner.listFiles()?.filter {
                    it.name.startsWith(".running-") && it.lastModified() < cleanBefore && it.canonicalFile !in activeProfiles
                }?.forEach { deleteTreeNoFollow(it.toPath()) }
            }
        }
    }

    private fun materializeProfileDir(
        conversationId: Uuid,
        profileHash: String,
        legacyProfileHashes: Set<String>,
        agentFiles: Map<String, String>,
        nativeSkills: List<Pair<CliSkills.Entry, List<SkillFileEntry>>>,
        skillHashes: Map<String, String>,
        skillsJson: String,
        pluginsJson: String,
        freehand: Boolean,
        previous: ConversationCliSession,
    ): File = synchronized(lock) {
        val owner = profileDir(conversationId.toString()).apply { mkdirs() }
        check(owner.canonicalFile == root.canonicalFile.resolve(conversationId.toString())) { PROFILE_CHANGED }
        val dir = File(owner, "v-$profileHash")
        val legacyHash = previous.agentProfileHash?.takeIf { it != profileHash && it in legacyProfileHashes }
        val expected = if (freehand) FREEHAND_GUARD_SH else GUARD_SH

        fun inspect(existing: File): String {
            val script = existing.resolve("config/hooks/guard.sh")
            check(existing.canonicalFile == owner.canonicalFile.resolve(existing.name) &&
                Files.isDirectory(existing.toPath(), LinkOption.NOFOLLOW_LINKS) &&
                matchesAgents(existing, agentFiles) && matchesSkills(existing, nativeSkills, skillHashes) &&
                exactFile(existing, "config/skills.json", skillsJson) && exactFile(existing, "config/plugins.json", pluginsJson) &&
                exactFile(existing, "config/hooks.json", if (freehand) FREEHAND_HOOKS_JSON else HOOKS_JSON) &&
                script.canonicalFile == existing.canonicalFile.resolve("config/hooks/guard.sh") &&
                Files.isRegularFile(script.toPath(), LinkOption.NOFOLLOW_LINKS) && script.length() <= MAX_AGENT_FILE_BYTES
            ) { PROFILE_CHANGED }
            val text = script.readText()
            check(text == expected || if (freehand) {
                text == FREEHAND_ORIGINAL_GUARD_SH || text == FREEHAND_CURL_GUARD_SH || sha256(text) in FREEHAND_GUARD_DIGESTS
            } else text == LEGACY_CURL_GUARD_SH || sha256(text) in GUARD_DIGESTS) { PROFILE_CHANGED }
            return text
        }

        val legacyDir = legacyHash?.takeIf { freehand && previous.isFreehandAgy }?.let { File(owner, "v-$it") }
        val legacyScript = legacyDir?.takeIf { Files.exists(it.toPath(), LinkOption.NOFOLLOW_LINKS) }?.let(::inspect)
        val existing = if (Files.notExists(dir.toPath(), LinkOption.NOFOLLOW_LINKS)) null else inspect(dir)
        if (existing != null && existing != expected) check(dir.canonicalFile !in activeProfiles) { PROFILE_CHANGED }
        if (freehand && previous.isFreehandAgy && !previous.localBinding.isNullOrBlank() && !previous.acpSessionId.isNullOrBlank()) {
            // The original curl script required a real SessionStart. Preserve that evidence before replacing it.
            val source = if (previous.agentProfileHash == profileHash) existing else legacyScript
            if (source == FREEHAND_ORIGINAL_GUARD_SH && !previous.needsHistorySeed &&
                !previous.historyFingerprint.isNullOrBlank() && previous.lastActiveAtMillis > 0
            ) {
                rememberFreehandOrigin(conversationId, previous.acpSessionId, previous.localBinding, profileHash)
            } else if (legacyHash != null) {
                hasOrMigrateFreehandOrigin(
                    conversationId, previous.acpSessionId, previous.localBinding, profileHash, legacyHash, legacyProfileHashes,
                )
            }
        }
        if (existing == null) {
            val staging = Files.createTempDirectory(owner.toPath(), ".prepare-")
            try {
                ensureAntigravityCliSymlink(staging)
                writeConfig(staging.toFile(), agentFiles, skillsJson, pluginsJson, freehand)
                for ((entry, files) in nativeSkills) {
                    val target = staging.resolve("skills").resolve(entry.dir)
                    val copies = files.map { file ->
                        val dest = target.resolve(file.path)
                        Files.createDirectories(dest.parent)
                        Files.copy(file.file.toPath(), dest, LinkOption.NOFOLLOW_LINKS)
                        file.copy(file = dest.toFile(), size = Files.size(dest))
                    }
                    check(CliSkills.fingerprint(copies) == skillHashes[entry.dir]) { "Skill changed: ${entry.skill.name}" }
                }
                moveAtomically(staging, dir.toPath())
            } finally {
                deleteTreeNoFollow(staging)
            }
        } else if (existing != expected) {
            val script = dir.resolve("config/hooks/guard.sh").toPath()
            val temp = Files.createTempFile(script.parent, ".guard-", ".tmp")
            try {
                temp.toFile().writeText(expected)
                temp.toFile().setExecutable(true, false)
                check(exactFile(dir, "config/hooks/guard.sh", existing)) { PROFILE_CHANGED }
                Files.move(temp, script, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } finally {
                Files.deleteIfExists(temp)
            }
        }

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
        private const val PROFILE_CHANGED = "受管代理或执行检查文件已变化，请重新配置 Antigravity。"
        // Exact UTF-8 digests of the dual-transport and initial file-capable scripts.
        private val GUARD_DIGESTS = setOf(
            "a4bfd38b721eb99f64c7f09cd40ece7e9b7c74d8b10da1028c39506cf53bfab9",
            "ee96bebace8b0966fb08caeb24cc6309373efabe4516c93cf490e0c8f56a6d4e",
        )
        private val FREEHAND_GUARD_DIGESTS = setOf(
            "480d4361035f89447dc0774422ba751d152a66b476d1bbc8b605ea830b5d250a",
            "73c55061d0d193fba9a65fb9634e6116c00c9e6f85f3375dc12b80404a30cd01",
        )
        private const val ANTIGRAVITY_CLI_LINK_NAME = "antigravity-cli"
        internal const val CONTAINER_ANTIGRAVITY_CLI_DIR = "/root/.gemini/antigravity-cli"
        private const val DEFAULT_NEUTRAL_PROMPT = "Follow the user's requests directly and helpfully."
        private const val MAX_AGENT_FILE_BYTES = 512L * 1024
        @OptIn(ExperimentalSerializationApi::class)
        private val pluginJson = Json {
            allowComments = true
            allowTrailingComma = true
        }
        private const val MAX_TRANSCRIPT_SCAN_BYTES = 2L * 1024 * 1024
        private const val MAX_TRANSCRIPT_LINE_BYTES = 256 * 1024
        private const val MAX_TRANSCRIPT_CHUNK_BYTES = 64 * 1024
        private const val MAX_TRANSCRIPT_STEPS = 200
        private const val MAX_TIMELINE_TOTAL_CHARS = 120_000
        private const val MAX_JOURNAL_DELTA_BYTES = 8L * 1024 * 1024
        private const val MAX_JOURNAL_LINE_BYTES = 2 * 1024 * 1024
        private const val MAX_DETAIL_SCAN_BYTES = 16L * 1024 * 1024
        private const val MAX_DETAIL_LINE_BYTES = 512 * 1024
        private const val MAX_DETAIL_CONTENT_CHARS = 48_000
        private const val MAX_DETAIL_THINKING_CHARS = 16_000

        private val nativeAction = mapOf(
            BuiltinToolIds.WORKSPACE_LIST_FILES to "read_file",
            BuiltinToolIds.WORKSPACE_SEARCH to "read_file",
            BuiltinToolIds.WORKSPACE_READ_FILE to "read_file",
            BuiltinToolIds.WORKSPACE_WRITE_FILE to "write_file",
            BuiltinToolIds.WORKSPACE_EDIT_FILE to "edit_file",
            BuiltinToolIds.WORKSPACE_SHELL to "run_command",
        )

        internal fun requiresManagedApproval(workspace: WorkspaceEntity): Boolean {
            val enabled = declaredWorkspaceToolIds(workspace)
            val approvals = workspace.toolApprovalOverrides()
            return BuiltinToolIds.SUBAGENT in enabled && enabled.any {
                (it in nativeAction || it == BuiltinToolIds.SUBAGENT) && resolveWorkspaceToolApproval(it, approvals)
            }
        }

        private fun WorkspaceSubagentPreset.canInheritAgy(workspaceModelId: String?): Boolean =
            enabled && capabilities.isEmpty() && unrecognizedCapabilities.isEmpty() &&
                libraryPresetId == null && builtinKind == null && acceptContext &&
                generationConfig == SubagentPresetGenerationConfig() && maxSteps == SUBAGENT_DEFAULT_STEPS &&
                when (modelSelection) {
                    SubagentPresetModelSelection.FIXED -> false
                    SubagentPresetModelSelection.PARENT -> true
                    SubagentPresetModelSelection.WORKSPACE_DEFAULT -> workspaceModelId.isNullOrBlank()
                }

        private fun reservedAgentNames(agents: List<WorkspaceAgentDescriptor>): Set<String> = buildSet {
            for (agent in agents) {
                add(sanitizeAgentName(agent.name))
                val file = File(agent.relativePath)
                add(sanitizeAgentName(if (file.name == "agent.md") file.parentFile?.name.orEmpty() else file.nameWithoutExtension))
            }
        }

        // Roles already served by the managed dispatcher must keep independent cancellation and recovery.
        internal fun nativeWorkspaceSubagents(
            conversation: Conversation,
            assistant: Assistant,
            workspace: WorkspaceEntity?,
            guard: AgyGuardConfig,
            collaboration: CollaborationConfig,
        ): List<AgyProjectedSubagent> {
            if (workspace == null || assistant.workspaceId?.toString() != workspace.id ||
                assistant.subagents.legacyWorkspaceId == workspace.id || !conversation.specialistDispatch(assistant) ||
                !guard.enabled || !guard.subagentWhitelistEnabled
            ) return emptyList()
            if (collaboration.mode != CollaborationMode.SOLO) return emptyList()
            val selected = collaboration.enabledSpecialistIds
            return projectWorkspaceSubagentPresets(workspace, ALL_AGY_BUILTIN_TOOLS).filter {
                selected == null || it.presetId in selected
            }
        }

        /** 需要专属能力、独立模型或生成参数的角色继续由应用调度。 */
        fun projectWorkspaceSubagentPresets(
            workspace: WorkspaceEntity?,
            allowedBuiltinTools: List<String>,
        ): List<AgyProjectedSubagent> {
            if (workspace == null || "invoke_subagent" !in allowedBuiltinTools || workspace.remoteEnabled ||
                workspace.effectiveCodemodeMode == CodemodeMode.ONLY
            ) return emptyList()
            if (requiresManagedApproval(workspace)) return emptyList()
            val enabled = declaredWorkspaceToolIds(workspace)
            if (BuiltinToolIds.SUBAGENT !in enabled) return emptyList()
            val presets = WorkspaceSubagentPresets.tryParse(workspace.subagentPresets) ?: return emptyList()
            val subTools = allowedBuiltinTools.filter {
                when (it) {
                    "read_file" -> BuiltinToolIds.WORKSPACE_READ_FILE in enabled
                    "write_file" -> BuiltinToolIds.WORKSPACE_WRITE_FILE in enabled
                    "edit_file" -> BuiltinToolIds.WORKSPACE_EDIT_FILE in enabled
                    "run_command" -> BuiltinToolIds.WORKSPACE_SHELL in enabled || BuiltinToolIds.BASH in enabled
                    else -> false
                }
            }
            return presets.filter { it.canInheritAgy(workspace.subagentModelId) }.map { preset ->
                AgyProjectedSubagent(
                    key = preset.key,
                    description = preset.description,
                    systemPrompt = preset.systemPrompt,
                    tools = subTools,
                    presetId = preset.id,
                    executionRevision = preset.executionRevision,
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
                        "command": "/bin/sh $GUEST_DIR/config/hooks/guard.sh PreToolUse",
                        "timeout": 10
                      }
                    ]
                  }
                ],
                "PostToolUse": [
                  {
                    "matcher": "*",
                    "hooks": [
                      {
                        "type": "command",
                        "command": "/bin/sh $GUEST_DIR/config/hooks/guard.sh PostToolUse",
                        "timeout": 10
                      }
                    ]
                  }
                ],
                "PreInvocation": [
                  {
                    "type": "command",
                    "command": "/bin/sh $GUEST_DIR/config/hooks/guard.sh PreInvocation",
                    "timeout": 5
                  }
                ],
                "SessionStart": [
                  {
                    "type": "command",
                    "command": "/bin/sh $GUEST_DIR/config/hooks/guard.sh SessionStart",
                    "timeout": 5
                  }
                ],
                "Stop": [
                  {
                    "type": "command",
                    "command": "/bin/sh $GUEST_DIR/config/hooks/guard.sh Stop",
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
         * - Tool authorization fails closed. Failed session and stop hooks leave the agent unchanged.
         */
        // Frozen legacy curl-only guard script; retained verbatim so existing Freehand profileHash never shifts on upgrade.
        private val LEGACY_CURL_GUARD_SH: String = buildString {
            appendLine("#!/bin/sh")
            appendLine("set -eu")
            appendLine("HOOK_EVENT=\${1:-}")
            appendLine("ENV_FILE=\"$GUEST_DIR/$RUNTIME_ENV_FILE\"")
            appendLine("umask 077")
            appendLine("BODY_FILE=\"\$(mktemp /tmp/.rikki-hook-body.XXXXXX 2>/dev/null || echo \"/tmp/.rikki-hook-body-\$\$\")\"")
            appendLine("CFG_FILE=\"\$(mktemp /tmp/.rikki-hook-cfg.XXXXXX 2>/dev/null || echo \"/tmp/.rikki-hook-cfg-\$\$\")\"")
            appendLine("trap 'rm -f \"\$BODY_FILE\" \"\$CFG_FILE\"' EXIT HUP INT TERM")
            appendLine("cat > \"\$BODY_FILE\"")
            appendLine("fail_closed() {")
            appendLine("  if [ \"\$HOOK_EVENT\" != PreToolUse ] && grep -Eq '\"(hookEventName|hook_event_name)\"[[:space:]]*:[[:space:]]*(\"SessionStart\"|\"Stop\"|\"PreInvocation\"|\"PostToolUse\")' \"\$BODY_FILE\" 2>/dev/null; then")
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

        private fun buildGuardSh(maxTimeSec: Int, freehand: Boolean): String = $$"""
            #!/bin/sh
            set +x
            set -u
            unset BASH_ENV ENV
            umask 077
            PATH="/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin:/root/.local/bin:${PATH:-}"
            export PATH LC_ALL=C
            event=${1:-}
            box="$${AgyGuardEvaluator.HOOK_EXCHANGE}"
            env_file="$$GUEST_DIR/$$RUNTIME_ENV_FILE"
            case "$event" in
                PreToolUse) budget=$$maxTimeSec ;;
                PostToolUse) budget=8 ;;
                *) budget=3 ;;
            esac
            body_pending=true
            stop() {
                # An early exit can break the caller's stdin write before it receives the decision.
                if [ "$body_pending" = true ] && command -v timeout >/dev/null 2>&1 && command -v head >/dev/null 2>&1; then
                    timeout 1 head -c $${AcpLocalBridge.MAX_HOOK_BODY_BYTES + 1} >/dev/null 2>&1
                fi
                case "$event" in
                    PreInvocation)
                        if [ "$$freehand" = true ] && [ "${1:-}" = unbound ]; then
                            printf '%s\n' '{"terminationBehavior":"terminate"}'
                        else
                            printf '{}\n'
                        fi ;;
                    "SessionStart"|Stop|PostToolUse|RikkiHubProviderCheck|RikkiHubPreflight) printf '{}\n' ;;
                    *) printf '%s\n' '{"decision":"deny","reason":"RikkiHub 未收到本轮完整的执行许可，已暂停此工具调用。"}' ;;
                esac
                exit 0
            }
            trap 'body_pending=false; stop' HUP INT TERM
            [ -f "$env_file" ] && [ ! -L "$env_file" ] || stop unbound
            {
                IFS="'" read -r key url extra && [ "$key" = RIKKI_BRIDGE_URL= ] && [ -z "$extra" ] &&
                IFS="'" read -r key token extra && [ "$key" = RIKKI_HOOK_TOKEN= ] && [ -z "$extra" ]
            } < "$env_file" || stop unbound
            port=${url#http://127.0.0.1:}
            port=${port%/hook}
            case "$port" in ''|*[!0-9]*) stop unbound ;; esac
            [ "$url" = "http://127.0.0.1:$port/hook" ] || stop unbound
            case "$token" in ''|*[!a-zA-Z0-9_-]*) stop unbound ;; esac

            if command -v curl >/dev/null 2>&1; then route=curl
            elif command -v bash >/dev/null 2>&1; then route=bash
            else route=file
            fi

            if [ "$route" = file ]; then
                case "$event" in PreToolUse|PostToolUse|SessionStart|PreInvocation|Stop) ;; *) stop ;; esac
                if [ "$event" = PreToolUse ]; then budget=8; fi
                for program in mktemp head mv sleep timeout rm; do
                    command -v "$program" >/dev/null 2>&1 || stop
                done
                [ -f "$box/active" ] && [ ! -L "$box/active" ] || stop
                IFS=' ' read -r turn marker < "$box/active" || stop
                [ "$marker" = "$token" ] || stop
                case "$turn" in ''|*[!a-zA-Z0-9_-]*) stop ;; esac
                tmp=$(mktemp "$box/q.XXXXXXXXXXXX") || stop
                trap 'rm -f "$tmp" "$tmp.ready" "$tmp.reply"' EXIT
                body_pending=false
                response=$(timeout "$budget" /bin/sh -eu -c '
                    set +x
                    tmp=$1 id=${1##*/} event=$2
                    IFS= read -r turn <&3
                    IFS= read -r ticket <&3
                    {
                        printf "v1 %s %s %s %s\n" "$id" "$turn" "$event" "$ticket"
                        head -c $${AcpLocalBridge.MAX_HOOK_BODY_BYTES + 1}
                    } > "$tmp"
                    mv "$tmp" "$tmp.ready"
                    while [ ! -f "$tmp.reply" ]; do sleep 0.015; done
                    [ ! -L "$tmp.reply" ] || exit 1
                    {
                        IFS=" " read -r version rid key what len
                        [ "$version" = v1 ] && [ "$rid" = "$id" ] && [ "$key" = "$turn" ] && [ "$what" = "$event" ] || exit 1
                        case "$len" in ""|*[!0-9]*) exit 1 ;; esac
                        [ "$len" -le $${AcpLocalBridge.MAX_HOOK_BODY_BYTES} ] || exit 1
                        result=$(head -c $${AcpLocalBridge.MAX_HOOK_BODY_BYTES + 1} && printf .)
                        result=${result%.}
                        [ "${#result}" = "$len" ] || exit 1
                    } < "$tmp.reply"
                    IFS=" " read -r current marker < "${tmp%/*}/active"
                    [ "$turn" = "$current" ] && [ "$marker" = "$ticket" ] || exit 1
                    printf "%s" "$result"
                ' _ "$tmp" "$event" 3<<TOKEN
            $turn
            $token
            TOKEN
                ) || stop
            else
                command -v rm >/dev/null 2>&1 && command -v cat >/dev/null 2>&1 || stop
                if ! body=$(mktemp /tmp/.rikki-hook-body.XXXXXX 2>/dev/null); then
                    body=/tmp/.rikki-hook-body.$$
                    [ ! -e "$body" ] && [ ! -L "$body" ] || stop
                    set -C
                fi
                # Arm cleanup only after this request has claimed its file.
                { trap 'rm -f "$body"' EXIT; body_pending=false; cat; } > "$body" || stop
                set +C
                if [ -z "$event" ] && grep -Eq '"(hookEventName|hook_event_name)"[[:space:]]*:[[:space:]]*"(SessionStart|Stop|PreInvocation|PostToolUse)"' "$body"; then
                    event=SessionStart
                fi
                if [ "$route" = curl ]; then
                    response=$(printf 'header = "Authorization: Bearer %s"\nheader = "Content-Type: application/json"\n' "$token" |
                        curl -q -fsS --noproxy '*' --connect-timeout 2 --max-time "$budget" -K - --data-binary @"$body" "$url" 2>/dev/null) || stop
                else
                    response=$(bash --noprofile --norc -c '
                        set +x
                        set -euo pipefail
                        IFS= read -r ticket
                        data=$(cat "$1" && printf .)
                        data=${data%.}
                        exec 3<>"/dev/tcp/127.0.0.1/$2"
                        printf "POST /hook HTTP/1.1\r\nHost: 127.0.0.1:%s\r\nAuthorization: Bearer %s\r\nContent-Type: application/json\r\nContent-Length: %d\r\nConnection: close\r\n\r\n%s" "$2" "$ticket" "${#data}" "$data" >&3
                        IFS= read -r -t "$3" status <&3
                        [[ "$status" = HTTP/1.[01]" 200 "* ]] || exit 1
                        cr=$(printf "\r")
                        length=""
                        while IFS= read -r -t "$3" line <&3; do
                            [[ "$line" = "$cr" ]] && break
                            case "${line,,}" in content-length:*) length=${line#*:}; length=${length//[[:space:]]/} ;; esac
                        done
                        [[ "$length" =~ ^[0-9]+$ ]] && (( length > 0 && length <= $${AcpLocalBridge.MAX_HOOK_BODY_BYTES} )) || exit 1
                        IFS= read -r -t "$3" -N "$length" result <&3
                        printf "%s" "$result"
                    ' _ "$body" "$port" "$budget" 2>/dev/null <<TOKEN
            $token
            TOKEN
                    ) || stop
                fi
            fi
            case "$event" in
                PreToolUse|'')
                    case "$response" in
                        '{"decision":"allow"}'|'{"decision":"force_ask"}'|'{"decision":"ask"}'|'{"decision":"deny"}'|\
                        '{"decision":"deny","reason":"'*'"}'|'{"decision":"allow","overwrite":{'*'}}') ;;
                        *) stop ;;
                    esac ;;
                *) case "$response" in '{'*'}') ;; *) stop ;; esac ;;
            esac
            printf '%s\n' "$response"
        """.trimIndent() + "\n"

        internal val GUARD_SH: String = buildGuardSh(maxTimeSec = 8, freehand = false)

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
            return if (config.subagentWhitelistEnabled && allowedSubagents.isNotEmpty() &&
                "invoke_subagent" in allowedBuiltinTools
            ) "Available agents: ${allowedSubagents.sorted().joinToString(", ")}." else ""
        }

        // PreToolUse can wait for a human. The bridge denies before transport and the hook time out.
        private val FREEHAND_HOOKS_JSON = HOOKS_JSON.replaceFirst("\"timeout\": 10", "\"timeout\": 320")
        internal val FREEHAND_ORIGINAL_GUARD_SH = LEGACY_CURL_GUARD_SH.replace("--max-time 8", "--max-time 310")
        private val FREEHAND_CURL_GUARD_SH = FREEHAND_ORIGINAL_GUARD_SH.replace(
            "fail_closed() {\n",
            "fail_closed() {\n  if [ \"\$HOOK_EVENT\" = PreInvocation ]; then " +
                "printf '%s\\n' '{\"terminationBehavior\":\"terminate\"}'; exit 0; fi\n",
        )
        internal val FREEHAND_GUARD_SH = buildGuardSh(maxTimeSec = 310, freehand = true)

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
            excludeDefaultComponents: Boolean = false,
        ): String = buildString {
            appendLine("---")
            appendLine("name: ${yamlScalar(name)}")
            appendLine("description: ${yamlScalar(description)}")
            appendLine("mainAgent: $mainAgent")
            appendLine("subagent: $subagent")
            if (excludeDefaultComponents) appendLine("excludeDefaultComponents: true")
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
            if (excludeDefaultComponents) append(body) else appendLine(body.trimEnd())
        }

        private fun parseAgentMarkdown(
            raw: String,
            defaultName: String,
            relativePath: String,
        ): WorkspaceAgentDescriptor {
            val normalized = raw.removePrefix("\uFEFF").replace("\r\n", "\n")
            val header = SkillFrontmatterParser.parse(normalized)
            val values = header.toMap()
            return WorkspaceAgentDescriptor(
                name = header["name"]?.takeIf { it.isNotBlank() } ?: defaultName,
                description = header["description"].orEmpty(),
                mainAgent = values["mainAgent"]?.toString()?.toBooleanStrictOrNull() ?: true,
                subagent = values["subagent"]?.toString()?.toBooleanStrictOrNull() ?: true,
                model = header["model"]?.takeIf { it.isNotBlank() } ?: "inherit",
                tools = header.getList("tools"),
                commandExecutionPolicy = header["commandExecutionPolicy"],
                relativePath = relativePath,
                excludeDefaultComponents = values["excludeDefaultComponents"].toString().toBoolean(),
                declaresTools = "tools" in values,
                body = SkillFrontmatterParser.extractBody(normalized).trimEnd(),
            )
        }

        /**
         * Directly reads and parses `agy`'s host-side `transcript.jsonl` without launching PRoot.
         * Enforces strict symlink/traversal containment, bounded backwards chunk scanning,
         * atomic per-step token stats, and rich timeline extraction while keeping legacy fields compatible.
         */
        fun readTranscriptTrace(hostLinuxDir: File?, acpSessionId: String?): AgyTranscriptTrace {
            if (acpSessionId.isNullOrBlank()) {
                return AgyTranscriptTrace(sessionId = acpSessionId, available = false, diagnosticCode = "NO_SESSION")
            }
            if (hostLinuxDir == null) {
                return AgyTranscriptTrace(sessionId = acpSessionId, available = false, diagnosticCode = "HOST_UNAVAILABLE")
            }
            if (!isValidSessionId(acpSessionId)) {
                return AgyTranscriptTrace(sessionId = acpSessionId, available = false, diagnosticCode = "UNSAFE_PATH")
            }
            val resolved = resolveSafeTranscriptFile(cliDataDir(hostLinuxDir), acpSessionId, "transcript.jsonl")
            if (resolved.file == null) {
                return AgyTranscriptTrace(
                    sessionId = acpSessionId,
                    available = false,
                    diagnosticCode = resolved.errorCode,
                )
            }
            val scan = runCatching {
                readTailLinesBounded(
                    file = resolved.file,
                    maxScanBytes = MAX_TRANSCRIPT_SCAN_BYTES,
                    maxLineBytes = MAX_TRANSCRIPT_LINE_BYTES,
                    maxLines = MAX_TRANSCRIPT_STEPS * 4,
                )
            }.getOrNull() ?: return AgyTranscriptTrace(
                sessionId = acpSessionId,
                available = false,
                diagnosticCode = "READ_ERROR",
            )
            if (scan.emptyFile) {
                return AgyTranscriptTrace(
                    sessionId = acpSessionId,
                    available = true,
                    diagnosticCode = "EMPTY_FILE",
                )
            }

            val legacySteps = mutableListOf<AgyTranscriptStep>()
            val timelineAll = mutableListOf<AgyTranscriptEntry>()
            var latestModel: String? = null
            var latestInput: Long? = null
            var latestCache: Long? = null
            var latestOutput: Long? = null
            var latestTokenSnapshot: AgyTokenSnapshot? = null

            for (rawLine in scan.lines) {
                val trimmed = rawLine.trim()
                if (!trimmed.startsWith("{")) continue
                val obj = runCatching { Json.parseToJsonElement(trimmed) as? JsonObject }.getOrNull() ?: continue
                val rawType = obj.str("type") ?: obj.str("stepType") ?: continue
                val normalizedType = normalizeTranscriptType(rawType)
                val timestamp = obj.str("created_at") ?: obj.str("timestamp") ?: obj.str("createdAt")
                val sourceStepIndex = obj.intVal("step_index", "stepIndex")
                val source = obj.str("source")
                val status = obj.str("status")
                val hasTruncatedFields = (obj["truncated_fields"] as? JsonArray)?.isNotEmpty() == true

                when (normalizedType) {
                    "USER_INPUT" -> {
                        val fullText = extractTranscriptText(obj)
                        legacySteps += AgyTranscriptStep(
                            index = legacySteps.size + 1,
                            type = "USER_INPUT",
                            timestamp = timestamp,
                            textPreview = fullText.take(500),
                        )
                        timelineAll += AgyTranscriptEntry(
                            index = timelineAll.size + 1,
                            sourceStepIndex = sourceStepIndex,
                            type = "USER_INPUT",
                            source = source,
                            status = status,
                            timestamp = timestamp,
                            contentPreview = fullText.take(1_200),
                            hasTruncatedFields = hasTruncatedFields || fullText.length > 1_200,
                        )
                    }

                    "SYSTEM_MESSAGE" -> {
                        val fullText = extractTranscriptText(obj)
                        val isRikkiHook = fullText.contains("SessionStart", ignoreCase = true) ||
                            fullText.contains("<SYSTEM_MESSAGE>") &&
                            (fullText.contains("<artifacts>") || fullText.contains("<System Prompt>") || fullText.contains("RikkiHub"))
                        timelineAll += AgyTranscriptEntry(
                            index = timelineAll.size + 1,
                            sourceStepIndex = sourceStepIndex,
                            type = "SYSTEM_MESSAGE",
                            source = source,
                            status = status,
                            timestamp = timestamp,
                            contentPreview = fullText.take(1_200),
                            hasTruncatedFields = hasTruncatedFields || fullText.length > 1_200,
                            isRikkihubSessionStart = isRikkiHook,
                        )
                    }

                    "PLANNER_RESPONSE" -> {
                        val model = obj.str("model")
                            ?: obj.obj("metadata")?.str("model")
                            ?: obj.obj("plannerResponse")?.str("model")
                        val nestedUsage = obj.obj("usage")
                            ?: obj.obj("tokenUsage")
                            ?: obj.obj("metadata")?.obj("usage")
                            ?: obj.obj("plannerResponse")?.obj("usage")
                        val inputTok = nestedUsage?.longVal("input_tokens", "inputTokens", "prompt_tokens")
                            ?: obj.longVal("input_tokens", "inputTokens")
                        val cacheTok = nestedUsage?.longVal("cache_read_tokens", "cacheReadTokens", "cached_read_tokens", "cachedReadTokens")
                            ?: obj.longVal("cache_read_tokens", "cacheReadTokens")
                        val outputTok = nestedUsage?.longVal("output_tokens", "outputTokens", "completion_tokens")
                            ?: obj.longVal("output_tokens", "outputTokens")
                        val richTools = extractRichTranscriptToolCalls(obj)
                        val toolNames = richTools.map { it.name }
                        val responseText = extractTranscriptText(obj)
                        val thinkingText = extractTranscriptThinking(obj)
                        val legacyPreview = responseText.ifBlank { thinkingText }.take(300)

                        if (model != null) latestModel = model
                        if (inputTok != null || cacheTok != null || outputTok != null) {
                            // Update token tuple atomically from the same step — never mix across steps.
                            latestInput = inputTok
                            latestCache = cacheTok
                            latestOutput = outputTok
                            latestTokenSnapshot = buildTokenSnapshot(
                                inputTokens = inputTok,
                                cacheReadTokens = cacheTok,
                                outputTokens = outputTok,
                                fromNestedUsage = nestedUsage != null,
                                hasNativeTranscriptMarkers = obj["step_index"] != null || obj["created_at"] != null,
                            )
                        }
                        legacySteps += AgyTranscriptStep(
                            index = legacySteps.size + 1,
                            type = "PLANNER_RESPONSE",
                            timestamp = timestamp,
                            model = model,
                            textPreview = legacyPreview,
                            toolCalls = toolNames,
                            inputTokens = inputTok,
                            cacheReadTokens = cacheTok,
                            outputTokens = outputTok,
                        )
                        timelineAll += AgyTranscriptEntry(
                            index = timelineAll.size + 1,
                            sourceStepIndex = sourceStepIndex,
                            type = "PLANNER_RESPONSE",
                            source = source,
                            status = status,
                            timestamp = timestamp,
                            model = model,
                            contentPreview = responseText.take(1_200),
                            thinkingPreview = thinkingText.take(800),
                            toolCalls = richTools,
                            inputTokens = inputTok,
                            cacheReadTokens = cacheTok,
                            outputTokens = outputTok,
                            hasTruncatedFields = hasTruncatedFields || responseText.length > 1_200 || thinkingText.length > 800,
                        )
                    }

                    "CHECKPOINT", "GENERIC" -> {
                        val fullText = extractTranscriptText(obj)
                        val errorText = obj.str("error") ?: obj.obj("error")?.str("message")
                        val display = errorText?.takeIf { it.isNotBlank() } ?: fullText
                        timelineAll += AgyTranscriptEntry(
                            index = timelineAll.size + 1,
                            sourceStepIndex = sourceStepIndex,
                            type = normalizedType,
                            source = source,
                            status = status,
                            timestamp = timestamp,
                            contentPreview = display.take(600),
                            hasTruncatedFields = hasTruncatedFields || display.length > 600,
                            isError = !errorText.isNullOrBlank() || status.equals("ERROR", ignoreCase = true),
                        )
                    }

                    "ERROR_MESSAGE" -> {
                        val err = obj.str("error") ?: obj.str("message") ?: extractTranscriptText(obj)
                        timelineAll += AgyTranscriptEntry(
                            index = timelineAll.size + 1,
                            sourceStepIndex = sourceStepIndex,
                            type = "ERROR_MESSAGE",
                            source = source,
                            status = status,
                            timestamp = timestamp,
                            contentPreview = err.take(800),
                            hasTruncatedFields = hasTruncatedFields || err.length > 800,
                            isError = true,
                        )
                    }
                }
            }

            // Cap returned timeline by count and total preview chars to keep IPC/Web responses bounded.
            val boundedTimeline = trimTimelineToBudget(timelineAll.takeLast(MAX_TRANSCRIPT_STEPS), MAX_TIMELINE_TOTAL_CHARS)
            val compatHitPercent = latestTokenSnapshot?.cacheHitPercent ?: if (
                latestInput != null && latestInput > 0L && latestCache != null && latestCache >= 0L
            ) {
                ((latestCache.coerceAtMost(latestInput).toDouble() * 100.0) / latestInput.toDouble()).toInt().coerceIn(0, 100)
            } else {
                null
            }
            val diagnostic = when {
                boundedTimeline.isNotEmpty() -> "OK"
                scan.partialScan || scan.skippedOversizedLines > 0 -> "BUDGET_EXHAUSTED"
                else -> "NO_SUPPORTED_STEPS"
            }

            return AgyTranscriptTrace(
                sessionId = acpSessionId,
                available = true,
                totalSteps = legacySteps.size,
                latestModel = latestModel,
                latestInputTokens = latestInput,
                latestCacheReadTokens = latestCache,
                latestOutputTokens = latestOutput,
                cacheHitPercent = compatHitPercent,
                steps = legacySteps.takeLast(MAX_TRANSCRIPT_STEPS),
                diagnosticCode = diagnostic,
                rawLineCount = scan.lines.size,
                scannedBytes = scan.scannedBytes,
                partialScan = scan.partialScan,
                skippedOversizedLines = scan.skippedOversizedLines,
                latestStepTokens = latestTokenSnapshot,
                timeline = boundedTimeline,
            )
        }

        /**
         * On-demand bounded reader for a single step's full content from `transcript_full.jsonl`
         * (falling back to `transcript.jsonl`). Validates session ID and symlink containment.
         */
        fun readTranscriptStepDetail(
            hostLinuxDir: File?,
            acpSessionId: String?,
            sourceStepIndex: Int,
        ): AgyTranscriptStepDetail? {
            if (hostLinuxDir == null || acpSessionId.isNullOrBlank() || sourceStepIndex < 0) return null
            if (!isValidSessionId(acpSessionId)) return null
            val dataDir = cliDataDir(hostLinuxDir)
            val fullCandidate = resolveSafeTranscriptFile(dataDir, acpSessionId, "transcript_full.jsonl").file
            val compactCandidate = resolveSafeTranscriptFile(dataDir, acpSessionId, "transcript.jsonl").file
            val target = fullCandidate ?: compactCandidate ?: return null
            val fromFull = target == fullCandidate

            val found = findStepLineBounded(
                file = target,
                targetStepIndex = sourceStepIndex,
                maxScanBytes = MAX_DETAIL_SCAN_BYTES,
                maxLineBytes = MAX_DETAIL_LINE_BYTES,
            ) ?: return null

            val obj = found.obj
            val type = normalizeTranscriptType(obj.str("type") ?: obj.str("stepType") ?: "UNKNOWN")
            val timestamp = obj.str("created_at") ?: obj.str("timestamp") ?: obj.str("createdAt")
            val model = obj.str("model")
                ?: obj.obj("metadata")?.str("model")
                ?: obj.obj("plannerResponse")?.str("model")
            val rawContent = extractTranscriptText(obj).ifBlank { obj.str("error").orEmpty() }
            val rawThinking = extractTranscriptThinking(obj)
            val contentTruncated = rawContent.length > MAX_DETAIL_CONTENT_CHARS
            val thinkingTruncated = rawThinking.length > MAX_DETAIL_THINKING_CHARS
            val tools = extractRichTranscriptToolCalls(obj, maxArgChars = 400)
            val note = when {
                found.lineWasOversized -> "该步骤单行超过 512 KB 上限，已仅展示摘要"
                contentTruncated || thinkingTruncated -> "内容过长，已按上限截断展示"
                !fromFull -> "未找到 transcript_full.jsonl，当前展示 compact 日志正文"
                else -> ""
            }
            return AgyTranscriptStepDetail(
                sessionId = acpSessionId,
                sourceStepIndex = sourceStepIndex,
                type = type,
                timestamp = timestamp,
                model = model,
                content = rawContent.take(MAX_DETAIL_CONTENT_CHARS),
                thinking = rawThinking.take(MAX_DETAIL_THINKING_CHARS),
                toolCalls = tools,
                fromFullLog = fromFull,
                truncated = contentTruncated || thinkingTruncated || found.lineWasOversized,
                note = note,
            )
        }

        private val SAFE_SESSION_ID_RE = Regex("[A-Za-z0-9._-]+")

        private fun isValidSessionId(id: String): Boolean =
            id.isNotBlank() && id != "." && id != ".." && !id.contains("..") && id.matches(SAFE_SESSION_ID_RE)

        internal data class CompactCursor(val sessionId: String, val step: Int, val digest: String)

        /** An old checkpoint, even in the same log, never confirms a new operation. */
        internal fun compactCursor(linuxDir: File, sessionId: String): CompactCursor? {
            val line = compactTail(linuxDir, sessionId, 1)?.lastOrNull() ?: return null
            val step = runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull()
                ?.intVal("step_index") ?: return null
            return CompactCursor(sessionId, step, sha256(line))
        }

        internal fun compactConfirmed(linuxDir: File, cursor: CompactCursor): Boolean {
            val lines = compactTail(linuxDir, cursor.sessionId, 3) ?: return false
            if (lines.size != 3 || sha256(lines.first()) != cursor.digest) return false
            val input = runCatching { Json.parseToJsonElement(lines[1]) as? JsonObject }.getOrNull() ?: return false
            val result = runCatching { Json.parseToJsonElement(lines[2]) as? JsonObject }.getOrNull() ?: return false
            val request = (input["content"] as? JsonPrimitive)?.contentOrNull ?: return false
            return input.intVal("step_index") == cursor.step + 1 &&
                input["type"] == JsonPrimitive("USER_INPUT") && input["status"] == JsonPrimitive("DONE") &&
                request.startsWith("<USER_REQUEST>") && request.contains("</USER_REQUEST>") &&
                request.substringAfter("<USER_REQUEST>").substringBefore("</USER_REQUEST>").trim() == "/compact" &&
                result.intVal("step_index") == cursor.step + 2 && result["type"] == JsonPrimitive("CHECKPOINT") &&
                result["status"] == JsonPrimitive("DONE") && result["source"] == JsonPrimitive("SYSTEM")
        }

        private fun compactTail(linuxDir: File, sessionId: String, count: Int): List<String>? {
            if (!isValidSessionId(sessionId)) return null
            return runCatching {
                val file = resolveSafeTranscriptFile(cliDataDir(linuxDir), sessionId, "transcript.jsonl").file ?: return null
                if (!AgyGuardEvaluator.isFileSubpath(file, linuxDir.canonicalFile)) return null
                val scan = readTailLinesBounded(file, MAX_TRANSCRIPT_SCAN_BYTES, MAX_TRANSCRIPT_LINE_BYTES, count)
                scan.lines.takeIf { scan.skippedOversizedLines == 0 }
            }.getOrNull()
        }

        internal fun cliDataDir(linuxDir: File) = File(linuxDir, CONTAINER_ANTIGRAVITY_CLI_DIR.removePrefix("/"))

        internal data class SessionStorage(
            val data: File,
            val directory: Any,
            val directoryModified: FileTime,
            val database: Any?,
            val size: Long,
            val modified: FileTime?,
        ) {
            /** Called only after both RPCs failed, the writer exited and the source still matches. */
            fun lost(id: String): Boolean {
                if (database == null) return true
                return AgyRevisionStore.withCommittedSnapshot(data, id) { copy ->
                    val flags = SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS
                    try {
                        SQLiteDatabase.openDatabase(copy.resolve("conversations/$id.db").path, null, flags, { }).use { db ->
                            db.rawQuery("PRAGMA quick_check(1)", null).use {
                                it.moveToFirst() && it.getString(0) != "ok"
                            }
                        }
                    } catch (_: SQLiteDatabaseCorruptException) {
                        true
                    }
                }
            }
        }

        /** Unavailable directories, file rotation and outstanding SQLite writes give no evidence of loss. */
        internal fun sessionStorage(linux: File, id: String): SessionStorage? {
            if (!isValidSessionId(id)) return null
            val data = cliDataDir(linux.canonicalFile)
            val directory = data.resolve("conversations")
            if (directory.canonicalFile != directory) return null
            fun attributes(file: File) =
                Files.readAttributes(file.toPath(), BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            val parent = attributes(directory)
            if (!parent.isDirectory) return null
            val file = directory.resolve("$id.db")
            val db = try {
                attributes(file)
            } catch (_: NoSuchFileException) {
                null
            }
            if (db != null && (!db.isRegularFile || db.fileKey() == null)) return null
            if (listOf("-journal", "-wal", "-shm").any {
                    !Files.notExists(directory.resolve("$id.db$it").toPath(), LinkOption.NOFOLLOW_LINKS)
                }) return null
            return SessionStorage(data, parent.fileKey() ?: return null, parent.lastModifiedTime(),
                db?.fileKey(), db?.size() ?: 0L, db?.lastModifiedTime())
        }

        @kotlinx.serialization.Serializable
        internal data class TranscriptCursor(
            val sessionId: String,
            val fileName: String,
            val size: Long,
            val step: Int,
            val lineBytes: Int,
            val digest: String,
        )

        /** Only steps appended to the same session after this boundary belong to the current prompt. */
        internal fun transcriptCursor(dataDir: File, sessionId: String): TranscriptCursor? {
            if (!isValidSessionId(sessionId)) return null
            val full = resolveSafeTranscriptFile(dataDir, sessionId, "transcript_full.jsonl")
            val log = if (full.errorCode == "FILE_MISSING") {
                resolveSafeTranscriptFile(dataDir, sessionId, "transcript.jsonl")
            } else full
            val file = log.file
            if (file == null && log.errorCode != "FILE_MISSING") return null
            val size = file?.length() ?: 0L
            if (file == null || size == 0L) return TranscriptCursor(sessionId, "", 0, -1, 0, "")
            val tail = readTailLinesBounded(file, MAX_JOURNAL_LINE_BYTES + 4L, MAX_JOURNAL_LINE_BYTES, 1)
            if (tail.skippedOversizedLines != 0 || file.length() != size) return null
            val line = tail.lines.singleOrNull() ?: return null
            val step = (Json.parseToJsonElement(line) as? JsonObject)?.intVal("step_index", "stepIndex") ?: return null
            return TranscriptCursor(sessionId, file.name, size, step, line.toByteArray().size, sha256(line))
        }

        internal data class TranscriptDelta(val fileName: String, val steps: List<JsonObject>, val digest: String)

        internal fun transcriptSince(
            dataDir: File, cursor: TranscriptCursor, allowFork: Boolean = false, singleInput: Boolean = true,
        ): TranscriptDelta? {
            val log = resolveSafeTranscriptFile(dataDir, cursor.sessionId, cursor.fileName.ifEmpty { "transcript_full.jsonl" })
            val file = if (cursor.fileName.isEmpty() && log.errorCode == "FILE_MISSING") {
                resolveSafeTranscriptFile(dataDir, cursor.sessionId, "transcript.jsonl").file
            } else log.file
            if (file == null) return null
            val delta = file.length() - cursor.size
            if (delta !in 1..MAX_JOURNAL_DELTA_BYTES) return null
            val tail = readTailLinesBounded(file, delta + cursor.lineBytes + 4L, MAX_JOURNAL_LINE_BYTES, MAX_TRANSCRIPT_STEPS + 1)
            if (tail.skippedOversizedLines != 0 || file.length() != cursor.size + delta) return null
            val lines = if (cursor.size == 0L) tail.lines else {
                if (tail.lines.isEmpty() || sha256(tail.lines.first()) != cursor.digest) return null
                tail.lines.drop(1)
            }
            var first = cursor.step + 1
            val steps = lines.mapIndexed { index, line ->
                val step = Json.parseToJsonElement(line) as? JsonObject ?: return null
                val actual = step.intVal("step_index", "stepIndex") ?: return null
                if (allowFork && cursor.size == 0L && index == 0 && actual in 1..4096) first = actual
                if (actual != first + index) return null
                step
            }
            if (singleInput && steps.count { it.str("type") == "USER_INPUT" } != 1) return null
            return TranscriptDelta(file.name, steps, sha256(lines.last()))
        }

        private data class SafeFileResult(val file: File?, val errorCode: String)

        private fun resolveSafeTranscriptFile(dataDir: File, acpSessionId: String, fileName: String): SafeFileResult {
            val logsBase = File(dataDir, "brain")
            val sessionDir = File(logsBase, acpSessionId)
            val sysGenDir = File(sessionDir, ".system_generated")
            val logsDir = File(sysGenDir, "logs")
            val target = File(logsDir, fileName)
            val checkedPaths = listOfNotNull(dataDir.parentFile?.parentFile, dataDir.parentFile, dataDir, logsBase, sessionDir, sysGenDir, logsDir, target)
            for (p in checkedPaths) {
                if (Files.isSymbolicLink(p.toPath())) return SafeFileResult(null, "UNSAFE_PATH")
            }
            if (!Files.isRegularFile(target.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                return SafeFileResult(null, "FILE_MISSING")
            }
            val canonicalLogs = runCatching { logsDir.canonicalFile }.getOrNull() ?: return SafeFileResult(null, "READ_ERROR")
            val canonicalTarget = runCatching { target.canonicalFile }.getOrNull() ?: return SafeFileResult(null, "READ_ERROR")
            if (!AgyGuardEvaluator.isFileSubpath(canonicalTarget, canonicalLogs)) {
                return SafeFileResult(null, "UNSAFE_PATH")
            }
            return SafeFileResult(canonicalTarget, "OK")
        }

        private data class TailScanResult(
            val lines: List<String>,
            val scannedBytes: Long,
            val partialScan: Boolean,
            val skippedOversizedLines: Int,
            val emptyFile: Boolean,
        )

        /**
         * Reads lines from the end of [file] in raw byte chunks, freezing `raf.length()` once to prevent
         * concurrent-growth OOM, splitting on `\n` before UTF-8 decoding (multi-byte safe), and skipping
         * oversized lines so one huge tool output cannot wipe out earlier steps.
         */
        private fun readTailLinesBounded(
            file: File,
            maxScanBytes: Long,
            maxLineBytes: Int,
            maxLines: Int,
        ): TailScanResult {
            RandomAccessFile(file, "r").use { raf ->
                val fileLen = raf.length()
                if (fileLen <= 0L) {
                    return TailScanResult(emptyList(), 0L, partialScan = false, skippedOversizedLines = 0, emptyFile = true)
                }
                val collectedReversed = ArrayList<String>()
                var pos = fileLen
                var scanned = 0L
                var skippedOversized = 0
                val currentLineChunks = ArrayList<ByteArray>()
                var currentLineLen = 0
                var currentLineOversized = false

                fun flushCurrentLine() {
                    if (currentLineOversized) {
                        skippedOversized++
                    } else if (currentLineLen > 0) {
                        val merged = ByteArray(currentLineLen)
                        var offset = 0
                        for (idx in currentLineChunks.lastIndex downTo 0) {
                            val c = currentLineChunks[idx]
                            System.arraycopy(c, 0, merged, offset, c.size)
                            offset += c.size
                        }
                        val decoded = String(merged, Charsets.UTF_8)
                        if (decoded.isNotBlank()) {
                            collectedReversed += decoded
                        }
                    }
                    currentLineChunks.clear()
                    currentLineLen = 0
                    currentLineOversized = false
                }

                fun prependSegment(buf: ByteArray, start: Int, endExclusive: Int) {
                    val segLen = endExclusive - start
                    if (segLen <= 0) return
                    if (currentLineOversized || currentLineLen + segLen > maxLineBytes) {
                        currentLineOversized = true
                        currentLineChunks.clear()
                        currentLineLen = 0
                        return
                    }
                    val copy = ByteArray(segLen)
                    System.arraycopy(buf, start, copy, 0, segLen)
                    currentLineChunks += copy
                    currentLineLen += segLen
                }

                val chunkBuf = ByteArray(MAX_TRANSCRIPT_CHUNK_BYTES)
                while (pos > 0L && scanned < maxScanBytes && collectedReversed.size < maxLines) {
                    val remainingBudget = maxScanBytes - scanned
                    val toRead = minOf(pos, MAX_TRANSCRIPT_CHUNK_BYTES.toLong(), remainingBudget).toInt()
                    pos -= toRead
                    raf.seek(pos)
                    raf.readFully(chunkBuf, 0, toRead)
                    scanned += toRead

                    var segEnd = toRead
                    for (i in toRead - 1 downTo 0) {
                        if (chunkBuf[i] == '\n'.code.toByte()) {
                            prependSegment(chunkBuf, i + 1, segEnd)
                            flushCurrentLine()
                            segEnd = i
                            if (collectedReversed.size >= maxLines) break
                        }
                    }
                    if (collectedReversed.size < maxLines) {
                        prependSegment(chunkBuf, 0, segEnd)
                    }
                }
                val partialScan = pos > 0L
                if (!partialScan && collectedReversed.size < maxLines) {
                    flushCurrentLine()
                }
                collectedReversed.reverse()
                return TailScanResult(
                    lines = collectedReversed,
                    scannedBytes = scanned,
                    partialScan = partialScan,
                    skippedOversizedLines = skippedOversized,
                    emptyFile = false,
                )
            }
        }

        private data class FoundStepLine(val obj: JsonObject, val lineWasOversized: Boolean = false)

        private fun findStepLineBounded(
            file: File,
            targetStepIndex: Int,
            maxScanBytes: Long,
            maxLineBytes: Int,
        ): FoundStepLine? {
            file.inputStream().buffered(64 * 1024).use { input ->
                val lineBuf = java.io.ByteArrayOutputStream(4096)
                var totalRead = 0L
                var oversized = false
                val needle1 = "\"step_index\":$targetStepIndex"
                val needle2 = "\"step_index\": $targetStepIndex"
                val needle3 = "\"stepIndex\":$targetStepIndex"

                fun processLine(): FoundStepLine? {
                    if (oversized) {
                        lineBuf.reset()
                        oversized = false
                        return null
                    }
                    val bytes = lineBuf.toByteArray()
                    lineBuf.reset()
                    if (bytes.isEmpty()) return null
                    val str = String(bytes, Charsets.UTF_8).trim()
                    if (!str.startsWith("{")) return null
                    if (!str.contains(needle1) && !str.contains(needle2) && !str.contains(needle3)) return null
                    val obj = runCatching { Json.parseToJsonElement(str) as? JsonObject }.getOrNull() ?: return null
                    return if (obj.intVal("step_index", "stepIndex") == targetStepIndex) FoundStepLine(obj) else null
                }

                val buf = ByteArray(16 * 1024)
                while (totalRead < maxScanBytes) {
                    val maxNow = minOf(buf.size.toLong(), maxScanBytes - totalRead).toInt()
                    val n = input.read(buf, 0, maxNow)
                    if (n <= 0) break
                    totalRead += n
                    var start = 0
                    for (i in 0 until n) {
                        if (buf[i] == '\n'.code.toByte()) {
                            if (!oversized) {
                                val seg = i - start
                                if (lineBuf.size() + seg > maxLineBytes) {
                                    oversized = true
                                    lineBuf.reset()
                                } else if (seg > 0) {
                                    lineBuf.write(buf, start, seg)
                                }
                            }
                            processLine()?.let { return it }
                            start = i + 1
                        }
                    }
                    if (!oversized && start < n) {
                        val seg = n - start
                        if (lineBuf.size() + seg > maxLineBytes) {
                            oversized = true
                            lineBuf.reset()
                        } else {
                            lineBuf.write(buf, start, seg)
                        }
                    }
                }
                return processLine()
            }
        }

        private fun extractFrontmatterBlock(markdown: String): String =
            extractFrontmatterAndBody(markdown).first

        private fun extractFrontmatterAndBody(raw: String): Pair<String, String> {
            val normalized = raw.removePrefix("\uFEFF").replace("\r\n", "\n")
            if (!normalized.startsWith("---\n")) return "" to normalized.trim()
            val endIdx = normalized.indexOf("\n---", startIndex = 4)
            if (endIdx < 0) return "" to normalized.trim()
            val afterEnd = endIdx + 4
            val fm = normalized.substring(0, afterEnd).trim()
            val body = normalized.substring(afterEnd).trim()
            return fm to body
        }

        private fun buildStableContextSections(
            stableSystemPrompt: String,
            stablePromptSections: List<CliPrompts.PromptSection>,
            delivery: String,
            layer: String,
            usesDefaultNeutralFallback: Boolean,
        ): List<AgyContextSection> {
            if (stablePromptSections.isNotEmpty()) {
                return stablePromptSections.map { sec ->
                    AgyContextSection(
                        key = sec.key,
                        label = sec.label,
                        layer = layer,
                        delivery = delivery,
                        chars = sec.content.length,
                        content = sec.content,
                    )
                }
            }
            if (stableSystemPrompt.isNotBlank()) {
                return listOf(
                    AgyContextSection(
                        key = "stable_system_prompt",
                        label = "Assistant & stable prompt",
                        layer = layer,
                        delivery = delivery,
                        chars = stableSystemPrompt.length,
                        content = stableSystemPrompt,
                    ),
                )
            }
            return if (usesDefaultNeutralFallback) {
                listOf(
                    AgyContextSection(
                        key = "default_neutral_prompt",
                        label = "Default neutral placeholder",
                        layer = layer,
                        delivery = delivery,
                        chars = DEFAULT_NEUTRAL_PROMPT.length,
                        content = DEFAULT_NEUTRAL_PROMPT,
                        note = "当前助手提示词为空，已自动填入中性占位正文",
                    ),
                )
            } else {
                emptyList()
            }
        }

        private fun normalizeTranscriptType(raw: String): String = when (raw) {
            "USER_INPUT", "CORTEX_STEP_TYPE_USER_INPUT" -> "USER_INPUT"
            "PLANNER_RESPONSE", "CORTEX_STEP_TYPE_PLANNER_RESPONSE" -> "PLANNER_RESPONSE"
            "SYSTEM_MESSAGE", "CORTEX_STEP_TYPE_SYSTEM_MESSAGE" -> "SYSTEM_MESSAGE"
            "CHECKPOINT", "CORTEX_STEP_TYPE_CHECKPOINT" -> "CHECKPOINT"
            "GENERIC", "CORTEX_STEP_TYPE_GENERIC" -> "GENERIC"
            "ERROR_MESSAGE", "CORTEX_STEP_TYPE_ERROR_MESSAGE", "ERROR" -> "ERROR_MESSAGE"
            else -> raw
        }

        private fun buildTokenSnapshot(
            inputTokens: Long?,
            cacheReadTokens: Long?,
            outputTokens: Long?,
            fromNestedUsage: Boolean,
            hasNativeTranscriptMarkers: Boolean,
        ): AgyTokenSnapshot {
            if (inputTokens == null || cacheReadTokens == null || inputTokens < 0L || cacheReadTokens < 0L) {
                return AgyTokenSnapshot(
                    inputTokens = inputTokens,
                    cacheReadTokens = cacheReadTokens,
                    outputTokens = outputTokens,
                    accountingMode = "UNKNOWN",
                    cacheHitPercent = null,
                )
            }
            return when {
                fromNestedUsage && cacheReadTokens <= inputTokens -> {
                    val pct = if (inputTokens > 0L) {
                        ((cacheReadTokens.toDouble() * 100.0) / inputTokens.toDouble()).toInt().coerceIn(0, 100)
                    } else null
                    AgyTokenSnapshot(
                        inputTokens = inputTokens,
                        cacheReadTokens = cacheReadTokens,
                        outputTokens = outputTokens,
                        accountingMode = "TOTAL_INCLUSIVE",
                        cacheHitPercent = pct,
                    )
                }

                cacheReadTokens > inputTokens || (!fromNestedUsage && hasNativeTranscriptMarkers) -> {
                    val total = inputTokens.toDouble() + cacheReadTokens.toDouble()
                    val pct = if (total > 0.0) {
                        ((cacheReadTokens.toDouble() * 100.0) / total).toInt().coerceIn(0, 100)
                    } else null
                    AgyTokenSnapshot(
                        inputTokens = inputTokens,
                        cacheReadTokens = cacheReadTokens,
                        outputTokens = outputTokens,
                        accountingMode = "UNCACHED_PLUS_CACHE",
                        cacheHitPercent = pct,
                    )
                }

                else -> AgyTokenSnapshot(
                    inputTokens = inputTokens,
                    cacheReadTokens = cacheReadTokens,
                    outputTokens = outputTokens,
                    accountingMode = "UNKNOWN",
                    cacheHitPercent = null,
                )
            }
        }

        private fun trimTimelineToBudget(entries: List<AgyTranscriptEntry>, maxTotalChars: Int): List<AgyTranscriptEntry> {
            if (entries.isEmpty()) return emptyList()
            var used = 0
            val keptReversed = ArrayList<AgyTranscriptEntry>(entries.size)
            for (i in entries.lastIndex downTo 0) {
                val e = entries[i]
                val cost = e.contentPreview.length + e.thinkingPreview.length + e.toolCalls.sumOf { it.name.length + it.argsSummary.length }
                if (keptReversed.isNotEmpty() && used + cost > maxTotalChars) break
                keptReversed += e
                used += cost
            }
            keptReversed.reverse()
            return keptReversed
        }

        internal fun extractTranscriptText(obj: JsonObject): String {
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

        private fun extractTranscriptThinking(obj: JsonObject): String {
            obj.str("thinking")?.takeIf { it.isNotBlank() }?.let { return it }
            obj.obj("plannerResponse")?.str("thinking")?.takeIf { it.isNotBlank() }?.let { return it }
            return ""
        }

        private fun extractRichTranscriptToolCalls(obj: JsonObject, maxArgChars: Int = 140): List<AgyTranscriptToolCall> {
            val arr = (obj["tool_calls"]
                ?: obj["toolCalls"]
                ?: obj.obj("plannerResponse")?.get("toolCalls")
                ?: obj.obj("plannerResponse")?.get("tool_calls")) as? JsonArray
                ?: return emptyList()
            return arr.mapNotNull { elem ->
                when (elem) {
                    is JsonPrimitive -> elem.contentOrNull?.let { AgyTranscriptToolCall(name = it) }
                    is JsonObject -> {
                        val name = elem.str("name") ?: elem.str("toolName") ?: elem.str("function") ?: return@mapNotNull null
                        val argsEl = elem["args"] ?: elem["arguments"] ?: elem["input"]
                        val argsSummary = when (argsEl) {
                            is JsonObject -> argsEl.entries.joinToString(", ") { (k, v) ->
                                val vText = (v as? JsonPrimitive)?.contentOrNull ?: v.toString()
                                "$k=${vText.replace('\n', ' ').take(60)}"
                            }.take(maxArgChars)
                            is JsonPrimitive -> argsEl.contentOrNull.orEmpty().replace('\n', ' ').take(maxArgChars)
                            else -> ""
                        }
                        AgyTranscriptToolCall(name = name, argsSummary = argsSummary)
                    }
                    else -> null
                }
            }
        }

        private fun JsonObject.intVal(vararg keys: String): Int? {
            for (k in keys) {
                val prim = this[k] as? JsonPrimitive ?: continue
                prim.intOrNull?.let { return it }
                prim.longOrNull?.toInt()?.let { return it }
            }
            return null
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

        /**
         * Writes a profile's `config/`: the agent files (removing other generated ones, so hot-reload switches cleanly),
         * the guard hook and the skill and plugin exclusions.
         */
        internal fun writeConfig(
            dir: File, agentFiles: Map<String, String>, skillsJson: String, pluginsJson: String,
            freehand: Boolean = false,
        ) {
            val configDir = File(dir, "config").apply { mkdirs() }
            val agentsDir = File(configDir, "agents").apply { mkdirs() }
            val hooksDir = File(configDir, "hooks").apply { mkdirs() }
            agentsDir.listFiles()?.forEach { existing ->
                if (existing.name.endsWith(".md") && existing.name !in agentFiles) {
                    runCatching { Files.deleteIfExists(existing.toPath()) }
                }
            }
            for ((fileName, content) in agentFiles) {
                writeTextAtomically(File(agentsDir, fileName).toPath(), content)
            }
            writeTextAtomically(File(configDir, "hooks.json").toPath(), if (freehand) FREEHAND_HOOKS_JSON else HOOKS_JSON)
            val guardScriptFile = File(hooksDir, "guard.sh")
            writeTextAtomically(guardScriptFile.toPath(), if (freehand) FREEHAND_GUARD_SH else GUARD_SH)
            guardScriptFile.setExecutable(true, false)
            writeTextAtomically(File(configDir, "skills.json").toPath(), skillsJson)
            writeTextAtomically(File(configDir, "plugins.json").toPath(), pluginsJson)
        }

        internal fun renderExcludeJson(items: List<String>): String = buildJsonObject {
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
