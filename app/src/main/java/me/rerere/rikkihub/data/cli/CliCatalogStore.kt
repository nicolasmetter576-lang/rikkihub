package me.rerere.rikkihub.data.cli

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import me.rerere.rikkihub.utils.JsonInstant
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

@Serializable
data class CliAgentCatalog(
    val agentId: String,
    val hostKey: String = "",
    val configOptions: List<AcpConfigOption> = emptyList(),
    val models: List<AcpChoice> = emptyList(),
    val defaultModelId: String? = null,
    val modes: List<AcpChoice> = emptyList(),
    val defaultModeId: String? = null,
    val updatedAtMillis: Long = 0L,
    internal val sourceHash: String? = null,
) {
    val hasChoices: Boolean
        get() = configOptions.isNotEmpty() || models.isNotEmpty() || modes.isNotEmpty()

    internal fun contentEqualsIgnoringTimestamp(other: CliAgentCatalog): Boolean =
        agentId == other.agentId &&
            hostKey == other.hostKey &&
            sourceHash == other.sourceHash &&
            configOptions == other.configOptions &&
            models == other.models &&
            defaultModelId == other.defaultModelId &&
            modes == other.modes &&
            defaultModeId == other.defaultModeId
}

private fun catalogSource(agentId: String, generation: String?, loginSource: String?): String? {
    if (agentId != CliAgent.AGY || generation == null && loginSource == null) return null
    return CliPrompts.hash(Json.encodeToString(listOf(generation, loginSource)))
}

@Serializable
data class CliCatalogSnapshot(
    val entries: List<CliAgentCatalog> = emptyList(),
) {
    /** Exact `(agentId, hostKey)` match first; falls back to the most recent observation for [agentId]. */
    fun resolve(agentId: String, hostKey: String? = null): CliAgentCatalog? {
        if (!hostKey.isNullOrBlank()) {
            entries.filter { it.agentId == agentId && it.hostKey == hostKey }
                .maxByOrNull { it.updatedAtMillis }?.let { return it }
        }
        return entries.filter { it.agentId == agentId }.maxByOrNull { it.updatedAtMillis }
    }

    /** A discovery fallback from another host or login is never this conversation's option list. */
    fun resolveForSession(cli: ConversationCliSession, hostKey: String? = cli.hostKey): CliAgentCatalog? {
        if (cli.agentId != CliAgent.AGY) return resolve(cli.agentId, hostKey)
        val host = hostKey ?: cli.hostKey ?: return null
        if (cli.hostKey != null && cli.hostKey != host) return null
        val source = catalogSource(cli.agentId, cli.runtimeGeneration, cli.agyLoginSource)
        return entries.firstOrNull { it.agentId == cli.agentId && it.hostKey == host && it.sourceHash == source }
    }

    /**
     * Resolves a human-friendly model label for [cli]: live runtime wins while the process runs;
     * otherwise resolves the conversation's saved choice against the cached catalog (falling back
     * to the raw saved ID when the cache has no label, or null when no choice was saved).
     */
    fun resolveModelLabel(
        cli: ConversationCliSession,
        runtime: AcpRuntimeInfo?,
        hostKey: String? = null,
    ): String? {
        runtime?.currentModelName?.takeIf { it.isNotBlank() }?.let { return it }
        val catalog = resolveForSession(cli, hostKey)
        if (catalog != null && catalog.configOptions.isNotEmpty()) {
            val modelOpt = catalog.configOptions.firstOrNull { it.category == "model" }
            if (modelOpt != null) {
                val chosenId = cli.modelId?.takeIf { it.isNotBlank() }
                    ?: cli.configValues[modelOpt.id]?.takeIf { it.isNotBlank() }
                if (chosenId != null) {
                    return modelOpt.options.firstOrNull { it.id == chosenId }?.name?.ifBlank { chosenId } ?: chosenId
                }
            }
        }
        val explicitModelId = cli.modelId?.takeIf { it.isNotBlank() }
        if (explicitModelId != null) {
            return catalog?.models?.firstOrNull { it.id == explicitModelId }?.name?.ifBlank { explicitModelId }
                ?: explicitModelId
        }
        val configModelValue = cli.configValues.entries.firstOrNull { (key, value) ->
            value.isNotBlank() && (key == "model" || key.equals("model_id", ignoreCase = true))
        }?.value
        if (configModelValue != null) {
            val optMatch = catalog?.configOptions?.firstNotNullOfOrNull { opt ->
                opt.options.firstOrNull { it.id == configModelValue }?.name?.ifBlank { null }
            }
            return optMatch ?: configModelValue
        }
        return null
    }

    /** Resolves a model/mode fallback capsule label (live runtime -> saved choice -> agent name). */
    fun resolveCapsuleLabel(
        agentName: String,
        cli: ConversationCliSession?,
        runtime: AcpRuntimeInfo?,
        hostKey: String? = null,
    ): String {
        runtime?.currentModelName?.takeIf { it.isNotBlank() }?.let { return it }
        runtime?.currentModeName?.takeIf { it.isNotBlank() }?.let { return it }
        if (cli != null) {
            resolveModelLabel(cli, runtime = null, hostKey = hostKey)?.let { return it }
            val catalog = resolveForSession(cli, hostKey)
            val explicitModeId = cli.modeId?.takeIf { it.isNotBlank() }
            if (explicitModeId != null) {
                return catalog?.modes?.firstOrNull { it.id == explicitModeId }?.name?.ifBlank { explicitModeId }
                    ?: explicitModeId
            }
        }
        return agentName
    }
}

/**
 * Local JSON cache of discovered CLI agent catalogs (`configOptions`, `models`, `modes`), kept
 * outside `Settings` so auto-discovered runtime options do not bloat backups or settings sync.
 */
class CliCatalogStore(
    private val file: File,
    private val nowMillis: () -> Long = { System.currentTimeMillis() },
) {
    private val mutex = Mutex()
    private var loaded = false
    private val _catalogs = MutableStateFlow(CliCatalogSnapshot())
    val catalogs: StateFlow<CliCatalogSnapshot> = _catalogs.asStateFlow()

    /** Loads the on-disk cache once on IO, serialized with writes so stale disk reads cannot overwrite newer writes. */
    suspend fun ensureLoaded(): CliCatalogSnapshot = mutex.withLock {
        loadLocked()
    }

    fun resolve(agentId: String, hostKey: String? = null): CliAgentCatalog? =
        _catalogs.value.resolve(agentId, hostKey)

    fun resolveForSession(cli: ConversationCliSession, hostKey: String? = cli.hostKey): CliAgentCatalog? =
        _catalogs.value.resolveForSession(cli, hostKey)

    suspend fun record(
        agentId: String,
        hostKey: String,
        runtime: AcpRuntimeInfo,
        runtimeGeneration: String? = null,
        loginSource: String? = null,
    ): CliAgentCatalog? {
        if (!runtime.hasCatalogChoices) return null
        val normalizedHost = hostKey.trim()
        val source = catalogSource(agentId, runtimeGeneration, loginSource)
        val incoming = CliAgentCatalog(
            agentId = agentId,
            hostKey = normalizedHost,
            configOptions = runtime.configOptions,
            models = runtime.models,
            defaultModelId = runtime.currentModelId,
            modes = runtime.modes,
            defaultModeId = runtime.currentModeId,
            updatedAtMillis = nowMillis(),
            sourceHash = source,
        )
        return mutex.withLock {
            val current = loadLocked()
            // Independent probes have no session owner. Keep their discovery slot separate.
            fun sameSlot(entry: CliAgentCatalog) = entry.agentId == agentId && entry.hostKey == normalizedHost &&
                (entry.sourceHash == null) == (source == null)
            val existing = current.entries.firstOrNull(::sameSlot)
            if (existing != null && existing.contentEqualsIgnoringTimestamp(incoming)) {
                return@withLock existing
            }
            val nextEntries = current.entries.filterNot(::sameSlot) + incoming
            val next = CliCatalogSnapshot(entries = nextEntries)
            val persisted = withContext(Dispatchers.IO) { writeSnapshotAtomic(next) }
            if (persisted) {
                _catalogs.value = next
            }
            incoming
        }
    }

    private suspend fun loadLocked(): CliCatalogSnapshot {
        if (loaded) return _catalogs.value
        val disk = withContext(Dispatchers.IO) { readSnapshotBestEffort() }
        _catalogs.value = disk
        loaded = true
        return disk
    }

    private fun readSnapshotBestEffort(): CliCatalogSnapshot = runCatching {
        if (!file.isFile) return CliCatalogSnapshot()
        val raw = file.readText()
        if (raw.isBlank()) return CliCatalogSnapshot()
        JsonInstant.decodeFromString(CliCatalogSnapshot.serializer(), raw)
    }.onFailure {
        Log.w(TAG, "Failed to read CLI catalog cache; ignoring", it)
    }.getOrDefault(CliCatalogSnapshot())

    private fun writeSnapshotAtomic(snapshot: CliCatalogSnapshot): Boolean = runCatching {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) parent.mkdirs()
        val tmp = File(parent ?: File("."), "${file.name}.tmp.${System.nanoTime()}")
        try {
            tmp.writeText(JsonInstant.encodeToString(CliCatalogSnapshot.serializer(), snapshot))
            try {
                Files.move(
                    tmp.toPath(),
                    file.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (tmp.exists()) runCatching { tmp.delete() }
        }
        true
    }.onFailure {
        Log.w(TAG, "Failed to persist CLI catalog cache; keeping chat usable", it)
    }.getOrDefault(false)

    companion object {
        private const val TAG = "CliCatalogStore"
        const val FILE_NAME = "cli_catalog_cache.json"
    }
}
