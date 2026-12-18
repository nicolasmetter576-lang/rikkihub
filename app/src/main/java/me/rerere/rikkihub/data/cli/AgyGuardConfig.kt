package me.rerere.rikkihub.data.cli

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap

/** Execution profile mode for the built-in `agy` CLI agent. */
@Serializable
enum class AgyProfileMode {
    /** RikkiHub generates `rikkihub-assistant.md` whose body is the assistant's own system prompt. */
    @SerialName("native_aligned")
    NATIVE_ALIGNED,

    /** Scans `/workspace/.agents/agents/` and runs a chosen workspace agent (defaulting to body replacement in an isolated copy). */
    @SerialName("workspace_agent")
    WORKSPACE_AGENT,

    /** Legacy unmodified `agy acp` behavior (no `--gemini-dir`, no `--agent`, no guard hook). */
    @SerialName("raw_agy")
    RAW_AGY,

    @SerialName("freehand")
    FREEHAND,
}

internal fun AgyProfileMode?.forSharedWorkspace(): AgyProfileMode = when (this) {
    AgyProfileMode.RAW_AGY -> AgyProfileMode.RAW_AGY
    AgyProfileMode.FREEHAND, AgyProfileMode.WORKSPACE_AGENT, AgyProfileMode.NATIVE_ALIGNED, null -> AgyProfileMode.NATIVE_ALIGNED
}

/** Safety boundary overrides inside [AgyGuardConfig]. All default to strict protection (`false`). */
@Serializable
data class AgyGuardAllowBoundaries(
    val externalArtifacts: Boolean = false,
    val outsideWorkspaceWrite: Boolean = false,
    val builtinSkillPluginRead: Boolean = false,
)

/**
 * Per-workspace configuration for built-in `agy` purification and deterministic PreToolUse / SessionStart guard.
 * Persisted as `<workspaceDir>/agy_guard_config.json` (outside `/workspace` so the agent cannot read or tamper with it).
 */
@Serializable
data class AgyGuardConfig(
    val enabled: Boolean = true,
    val defaultMode: AgyProfileMode = AgyProfileMode.NATIVE_ALIGNED,
    val logDenied: Boolean = true,
    val allowAskQuestion: Boolean = false,
    val allowUpdateSteps: Boolean = false,
    val blockPlatformResources: Boolean = true,
    val blockWebSearchOverride: Boolean = false,
    val customAllowedTools: List<String> = emptyList(),
    val allowBoundaries: AgyGuardAllowBoundaries = AgyGuardAllowBoundaries(),
    val enforceBookLocksInHook: Boolean = true,
    val enableSessionStartOverride: Boolean = true,
    val customPostOverrideText: String = "",
    val subagentWhitelistEnabled: Boolean = true,
    val allowedWorkspaceSubagents: List<String> = emptyList(),
    val customAllowedSubagents: List<String> = emptyList(),
    val protectedDirs: List<String> = DEFAULT_PROTECTED_DIRS,
    val excludedSkills: List<String> = emptyList(),
    val excludedPlugins: List<String> = emptyList(),
) {
    companion object {
        val DEFAULT_PROTECTED_DIRS = listOf(".agents/hooks")
    }
}

/** One denied tool call recorded by [AgyGuardEvaluator]. */
@Serializable
data class AgyGuardLogEntry(
    val timestamp: Long,
    val toolName: String,
    val reason: String,
    val summary: String = "",
)

/** Single probe item returned by [AgyGuardEvaluator.runSelfTest]. */
@Serializable
data class AgySelfTestItem(
    val id: String,
    val name: String,
    val passed: Boolean,
    val expected: String,
    val actual: String,
    val detail: String = "",
)

/** Aggregate result of running the built-in guard self-test suite. */
@Serializable
data class AgySelfTestReport(
    val passed: Int,
    val total: Int,
    val items: List<AgySelfTestItem>,
)

/**
 * Atomic file store for `<workspaceDir>/agy_guard_config.json` and rotating `<workspaceDir>/agy_guard_log.jsonl`.
 * Keeps a bounded in-memory ring buffer per workspace for instant UI inspection without extra disk reads.
 */
class AgyGuardConfigStore {
    private val locks = ConcurrentHashMap<String, Any>()
    private val recentLogs = ConcurrentHashMap<String, ArrayDeque<AgyGuardLogEntry>>()

    private fun lockFor(workspaceDir: File): Any =
        locks.computeIfAbsent(workspaceDir.canonicalPath) { Any() }

    private fun configFile(workspaceDir: File): File = File(workspaceDir, CONFIG_FILE_NAME)

    private fun logFile(workspaceDir: File): File = File(workspaceDir, LOG_FILE_NAME)

    /** Reads config for [workspaceDir], falling back cleanly to defaults if missing or unreadable. */
    fun load(workspaceDir: File): AgyGuardConfig = synchronized(lockFor(workspaceDir)) {
        val file = configFile(workspaceDir)
        if (!file.isFile) return@synchronized AgyGuardConfig()
        runCatching {
            json.decodeFromString<AgyGuardConfig>(file.readText(Charsets.UTF_8)).let {
                if (it.defaultMode == AgyProfileMode.FREEHAND) it.copy(defaultMode = AgyProfileMode.NATIVE_ALIGNED) else it
            }
        }.getOrDefault(AgyGuardConfig())
    }

    /** Atomically writes [config] to `<workspaceDir>/agy_guard_config.json`. */
    fun save(workspaceDir: File, config: AgyGuardConfig): AgyGuardConfig = synchronized(lockFor(workspaceDir)) {
        require(config.defaultMode != AgyProfileMode.FREEHAND) { "Freehand 只能按工作区和对话选择。" }
        workspaceDir.mkdirs()
        val target = configFile(workspaceDir).toPath()
        val temp = target.resolveSibling(".${CONFIG_FILE_NAME}.tmp")
        Files.deleteIfExists(temp)
        temp.toFile().writeText(json.encodeToString(config), Charsets.UTF_8)
        runCatching {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }.recoverCatching {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
        }.getOrThrow()
        config
    }

    /** Records a denial entry into both the in-memory ring buffer and rotating JSONL log file. */
    fun appendLog(workspaceDir: File, entry: AgyGuardLogEntry) {
        val key = workspaceDir.canonicalPath
        synchronized(lockFor(workspaceDir)) {
            val ring = recentLogs.computeIfAbsent(key) { ArrayDeque(MAX_MEMORY_LOGS) }
            if (ring.size >= MAX_MEMORY_LOGS) ring.removeFirst()
            ring.addLast(entry)

            runCatching {
                workspaceDir.mkdirs()
                val file = logFile(workspaceDir)
                val line = compactJson.encodeToString(entry) + "\n"
                file.appendText(line, Charsets.UTF_8)
                rotateLogIfNeeded(file)
            }
        }
    }

    /** Returns up to [limit] most recent denial entries (newest first). */
    fun readLogs(workspaceDir: File, limit: Int = MAX_MEMORY_LOGS): List<AgyGuardLogEntry> {
        val key = workspaceDir.canonicalPath
        synchronized(lockFor(workspaceDir)) {
            val cached = recentLogs[key]
            if (cached != null) {
                return cached.toList().asReversed().take(limit)
            }
            val file = logFile(workspaceDir)
            if (!file.isFile) return emptyList()
            val parsed = runCatching {
                file.readLines(Charsets.UTF_8)
                    .asSequence()
                    .filter { it.isNotBlank() }
                    .mapNotNull { line -> runCatching { compactJson.decodeFromString<AgyGuardLogEntry>(line) }.getOrNull() }
                    .toList()
            }.getOrDefault(emptyList())
            val ring = ArrayDeque<AgyGuardLogEntry>(MAX_MEMORY_LOGS)
            parsed.takeLast(MAX_MEMORY_LOGS).forEach(ring::addLast)
            recentLogs[key] = ring
            return ring.toList().asReversed().take(limit)
        }
    }

    /** Clears both the in-memory buffer and the on-disk denial log file. */
    fun clearLogs(workspaceDir: File) {
        val key = workspaceDir.canonicalPath
        synchronized(lockFor(workspaceDir)) {
            recentLogs[key] = ArrayDeque()
            runCatching { logFile(workspaceDir).delete() }
        }
    }

    private fun rotateLogIfNeeded(file: File) {
        if (!file.isFile) return
        val tooLarge = file.length() > MAX_LOG_BYTES
        val lines = runCatching { file.readLines(Charsets.UTF_8) }.getOrNull() ?: return
        if (!tooLarge && lines.size <= MAX_LOG_LINES) return
        val kept = ArrayDeque<String>()
        var bytes = 0L
        for (line in lines.asReversed()) {
            val lineBytes = line.toByteArray(Charsets.UTF_8).size + 1L
            if (kept.size >= MAX_LOG_LINES || (kept.isNotEmpty() && bytes + lineBytes > MAX_LOG_BYTES)) break
            kept.addFirst(line)
            bytes += lineBytes
        }
        val target = file.toPath()
        val temp = target.resolveSibling(".${LOG_FILE_NAME}.tmp")
        Files.deleteIfExists(temp)
        temp.toFile().writeText(kept.joinToString("\n", postfix = if (kept.isEmpty()) "" else "\n"), Charsets.UTF_8)
        runCatching {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        }.recoverCatching {
            Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
        }
    }

    companion object {
        const val CONFIG_FILE_NAME = "agy_guard_config.json"
        const val LOG_FILE_NAME = "agy_guard_log.jsonl"
        internal const val MAX_MEMORY_LOGS = 200
        internal const val MAX_LOG_LINES = 500
        internal const val MAX_LOG_BYTES = 256 * 1024L

        private val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            prettyPrint = true
        }

        private val compactJson = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
        }
    }
}
