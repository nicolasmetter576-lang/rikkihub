package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.ContextRun
import java.io.File

/** The MCP HTTP handler runs outside the prompt coroutine. Keep its observer on the same turn as the tools. */
internal class AgyTurnRecord(private val run: ContextRun?) {
    val onMcpResponse: ((String, JsonObject, JsonObject) -> Unit)? = run?.takeIf { it.source == "agy" }?.let { record ->
        { method, params, response ->
            if (method == "tools/call") {
                val input = buildJsonObject {
                    response["id"]?.let { put("id", it) }
                    params.str("name")?.let { put("name", it) }
                    params.obj("arguments")?.let { put("arguments", it) }
                }
                record.add("tool", "MCP 工具入参", input.toString(), method)
                record.add("tool", "MCP 工具回包", response.toString(), method)
            } else {
                record.add("tool", "MCP 工具定义回包", response.toString(), method)
            }
        }
    }

    suspend fun <T> withTranscript(
        dataDir: File?,
        channel: AcpSession.Channel,
        profile: (() -> AgyReconstruction.Profile)? = null,
        block: suspend () -> T,
    ): T {
        if (run?.source == "cli") return withContext(run) { block() }
        // Bare /compact on a live channel uses the last profile, without preparing a new agent.
        if (profile != null) channel.recordedProfile = if (run == null) null else profile()
        val record = run ?: return block()
        val sessionId = channel.sessionId
        val reconstruction = AgyReconstruction(channel)
        me.rerere.rikkihub.service.ContextMaintenance.observed(reconstruction.version)
        val archive = record.archiveEpoch != null && AgyPromptTemplate.supports(reconstruction.version)
        val cursor = withContext(Dispatchers.IO) {
            runCatching { dataDir?.let { AgyProfileStore.transcriptCursor(it, sessionId) } }.getOrNull()
        }
        try {
            return withContext(record) { block() }
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                val trace = runCatching {
                    if (cursor != null && dataDir != null) {
                        AgyProfileStore.transcriptSince(dataDir, cursor, allowFork = archive)
                    } else null
                }.getOrNull()
                if (trace == null) {
                    record.add("error", "CLI 轨迹读取失败", "无法核实本轮的新增步骤。", "transcript", failed = true)
                } else {
                    val (file, steps) = trace
                    for (step in steps) {
                        val type = step.str("type")
                        val attempt = if (type == "ERROR_MESSAGE") step.str("error")
                            ?.let { API_ERROR.find(it)?.groupValues?.get(1)?.toIntOrNull() } else null
                        val item = buildJsonObject {
                            step.forEach { (key, value) -> if (key in TRANSCRIPT_FIELDS) put(key, value) }
                            if (type == "GENERIC") step.str("error")?.let { put("error", it) }
                            // Network errors can contain full request URLs. Preserve the ordinal alone.
                            if (attempt != null) put("attempt", attempt)
                        }
                        val name = when {
                            attempt != null -> "CLI 请求失败 · #$attempt"
                            type == "CHECKPOINT" -> "CLI 压缩检查点"
                            else -> "CLI 轨迹 · $type"
                        }
                        record.add("history", name, Json.encodeToString(JsonObject.serializer(), item), file,
                            failed = "truncated_fields" in step || type == "ERROR_MESSAGE")
                    }
                }
                ContextJournal.reconstruct(record, reconstruction, cursor, trace, dataDir.takeIf { archive })
            }
        }
    }

    private companion object {
        val API_ERROR = Regex("""^API error \(attempt ([1-9]\d*)\):""")
        val TRANSCRIPT_FIELDS = setOf(
            "step_index", "stepIndex", "created_at", "source", "type", "status", "model", "content", "tool_calls", "thinking",
            "input_tokens", "cache_read_tokens", "output_tokens", "truncated_fields",
        )
    }
}
