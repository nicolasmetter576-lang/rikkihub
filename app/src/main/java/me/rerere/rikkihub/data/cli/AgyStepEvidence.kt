package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okio.utf8Size
import kotlin.io.encoding.Base64
import kotlin.time.Instant

/** Extract just the fields used to reconstruct an already attributed agy 1.5.29 step. */
internal object AgyStepEvidence {
    private val logClip = Regex(
        """\n<truncated ([0-9]+) bytes>\n\nNOTE: The output was truncated because it was too long\. """ +
            """Use a more targeted query or a smaller range to get the information you need\.\z"""
    )
    private const val LOGS = """# Conversation Logs
Start with the compact transcript; if a step has `truncated_fields`, read only that specific line in `transcript_full.jsonl`:
- `<appDataDir>/brain/<conversation-id>/.system_generated/logs/transcript.jsonl`
- `<appDataDir>/brain/<conversation-id>/.system_generated/logs/transcript_full.jsonl`"""
    private const val SHORT_BUDGET = 10 * 1024
    private const val LONG_BUDGET = 80 * 1024

    fun extract(step: JsonObject, stepType: Int, payload: ByteArray, sessionId: String): JsonObject? {
        val index = ((step["step_index"] ?: step["stepIndex"]) as? JsonPrimitive)?.longOrNull ?: return null
        val type = when (stepType) {
            15 -> "PLANNER_RESPONSE"
            23 -> "CHECKPOINT"
            else -> return null
        }
        if (step.str("type") != type || step.str("status") != "DONE") return null
        val encoded = AgyProto(payload)
        if (encoded.number(1) != stepType.toLong() || encoded.number(4) != 3L) return null
        val metadata = encoded.message(5) ?: return null
        val ref = metadata.message(20) ?: return null
        val created = step.str("created_at")?.let { Instant.parseOrNull(it) } ?: return null
        if (ref.text(4) != sessionId || (ref.number(2) ?: 0L) != index ||
            metadata.message(1)?.number(1) != created.epochSeconds
        ) return null

        val usage = metadata.message(9) ?: return null
        val model = model(usage.number(1))
        val reported = step.str("model")
        if (reported != null && model != null && reported != model ||
            (step["input_tokens"] as? JsonPrimitive)?.longOrNull != (usage.number(2) ?: 0L) ||
            (step["output_tokens"] as? JsonPrimitive)?.longOrNull != (usage.number(3) ?: 0L)
        ) return null
        val details = if (type == "PLANNER_RESPONSE") {
            planner(step, encoded.message(20) ?: return null) ?: return null
        } else {
            val checkpointData = encoded.message(30) ?: return null
            if (checkpointData.number(12) != index) return null
            model?.let { checkpoint(step, checkpointData, it) }
        }
        val modelSession = usage.messages(8).singleOrNull { it.text(1) == "sessionId" }?.text(2)
        return buildJsonObject {
            if (model != null) put("model", model)
            if (modelSession != null && modelSession.toLongOrNull()?.toString() == modelSession) put("modelSessionId", modelSession)
            details?.forEach { (key, value) -> put(key, value) }
        }.takeIf { it.isNotEmpty() }
    }

    private fun planner(step: JsonObject, reply: AgyProto): JsonObject? {
        if (reply.text(1).orEmpty() != step.str("content").orEmpty()) return null
        val calls = reply.messages(7)
        val tools = step.arr("tool_calls")
        if (calls.size != tools.size) return null
        val ids = mutableSetOf<String>()
        val savedCalls = calls.mapIndexed { i, call ->
            val logged = tools[i] as? JsonObject ?: return null
            val id = call.text(1)?.takeIf { it.isNotBlank() && it.length <= 256 } ?: return null
            if (!ids.add(id) || call.text(2) != logged.str("name") ||
                Json.parseToJsonElement(call.text(3) ?: return null) != logged.obj("args")
            ) return null
            buildJsonObject {
                put("id", id)
                call.bytes(7)?.takeIf { it.isNotEmpty() }?.let { put("thoughtSignature", Base64.encode(it)) }
            }
        }
        return buildJsonObject {
            if (calls.isNotEmpty()) put("calls", JsonArray(savedCalls))
            reply.bytes(14)?.takeIf { it.isNotEmpty() }?.let { put("thoughtSignature", Base64.encode(it)) }
        }
    }

    // The log may clip the final string without a truncated_fields array. Match both the
    // visible prefix and the count of omitted UTF-8 bytes, including multibyte boundaries.
    private fun matchesClipped(logged: String, full: String): Boolean {
        val marker = logClip.find(logged) ?: return false
        val end = marker.range.first
        return end <= full.length && full.regionMatches(0, logged, 0, end) &&
            logged.utf8Size(0, end) in 49149L..49152L && full.utf8Size(end) == marker.groupValues[1].toLongOrNull()
    }

    internal fun checkpoint(step: JsonObject, checkpoint: AgyProto, model: String?): JsonObject? {
        val text = step.str("content") ?: return null
        val summary = checkpoint.text(5) ?: return null
        val requests = checkpoint.messages(30)
        if (requests.isEmpty() || requests.size > 100) return null
        val lines = requests.mapIndexed { i, item -> "${i + 1}. ${item.text(1) ?: return null}".encodeToByteArray() }
        val timestamp = text.lineSequence().firstOrNull { it.startsWith("This summary was generated at ") } ?: return null
        val start = "The following were user requests from the truncated conversation in chronological order:\n"
        val header = text.substringBefore(start, "")
        if (!header.startsWith("# Resuming from a compaction\n") || !header.endsWith("\n# User Requests\n")) return null
        val long = model != null && usesLongBudget(model)
        val primary = renderList(lines, if (long) LONG_BUDGET else SHORT_BUDGET)
        val alternate = renderList(lines, if (long) SHORT_BUDGET else LONG_BUDGET)
        fun matches(list: String): Boolean {
            val full = "$header$start$list\n\n$summary\n\n$LOGS"
            return full == text || matchesClipped(text, full)
        }
        val list = when {
            matches(primary) -> primary
            model == null && matches(alternate) -> alternate
            else -> return null
        }
        val other = if (list == primary) alternate else primary
        fun render(requestsText: String) = """<CONTEXT_SUMMARY>
The following is a summary of the conversation history that has been truncated to fit within the context window:

$timestamp

# User Requests
The following were the most recent user requests in chronological order:
$requestsText

# Previous Session Summary:
$summary

$LOGS
</CONTEXT_SUMMARY>"""
        return buildJsonObject {
            put("summary", render(list))
            if (list != other) put("alternateSummary", render(other))
        }
    }

    // agy counts the numbered prefix in each request's share. Short requests release
    // their surplus to the remaining requests, with remainder bytes going to later ones.
    private fun renderList(lines: List<ByteArray>, budget: Int): String {
        var remaining = budget
        var pending = lines.size
        val fixed = BooleanArray(lines.size)
        for (i in lines.indices.sortedBy { lines[it].size }) {
            if (lines[i].size > remaining / pending) break
            remaining -= lines[i].size
            pending--
            fixed[i] = true
        }
        return lines.mapIndexed { i, line ->
            if (fixed[i]) return@mapIndexed line.decodeToString()
            var keep = remaining / pending
            remaining -= keep
            pending--
            if (keep >= line.size) return@mapIndexed line.decodeToString()
            while (keep > 0 && (line[keep].toInt() and 0xc0) == 0x80) keep--
            line.decodeToString(0, keep) + "\n<truncated ${line.size - keep} bytes>"
        }.joinToString("\n")
    }

    fun usesLongBudget(model: String): Boolean =
        model.startsWith("gemini-4-neon-") || model.startsWith("gemini-4-carbon-")

    internal fun model(id: Long?): String? = when (id) {
        1036L -> "gemini-3.1-pro-low"
        1037L -> "gemini-3.1-pro-preview-customtools"
        1071L -> "gemini-3.6-flash-high"
        1072L -> "gemini-3.6-flash-medium"
        1073L -> "gemini-3.6-flash-low"
        1298L -> "gemini-3.7-flash-high"
        1299L -> "gemini-3.7-flash-medium"
        1300L -> "gemini-3.7-flash-low"
        1318L -> "gemini-3.8-flash-high"
        1319L -> "gemini-3.8-flash-medium"
        1320L -> "gemini-3.8-flash-low"
        1417L -> "gemini-4-argon-high"
        1418L -> "gemini-4-argon-medium"
        1419L -> "gemini-4-argon-low"
        1427L -> "gemini-4-carbon-high"
        1437L -> "gemini-4-carbon-medium"
        1438L -> "gemini-4-carbon-low"
        1461L -> "gemini-4-hydrogen-high"
        1462L -> "gemini-4-hydrogen-medium"
        1463L -> "gemini-4-hydrogen-low"
        1464L -> "gemini-4-hydrogen-xhigh"
        1465L -> "gemini-4-neon-low"
        1466L -> "gemini-4-neon-medium"
        1467L -> "gemini-4-neon-high"
        1468L -> "gemini-4-neon-xhigh"
        else -> null
    }
}
