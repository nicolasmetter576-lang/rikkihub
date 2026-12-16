package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okio.utf8Size

/** Each model step sees only the retained history preceding its own output. */
internal object AgyContents {
    private const val MAX_BYTES = 8L * 1024 * 1024
    // Measured with the bundled automatic compaction instruction and a text-only follow-up.
    private const val AUTO_COMPACT_TRIM_AT = 981725L

    data class Step(
        val stepIndex: Int,
        val type: String,
        val contents: JsonArray,
        val gaps: List<String> = emptyList(),
        val evidence: List<String> = emptyList(),
        val inferredSignatures: JsonArray = JsonArray(emptyList()),
    )

    private val compaction by lazy {
        runCatching {
            AgyContents::class.java.getResourceAsStream("/agy-contents/compact.txt")?.bufferedReader()?.use { it.readText() }
        }.getOrNull()
    }

    fun reconstruct(
        sessionId: String,
        steps: List<JsonObject>,
        afterStep: Int,
        blocks: JsonArray,
        toolUpdates: List<JsonObject> = emptyList(),
        version: String = AgyPromptTemplate.VERSION,
    ): Sequence<Step> = sequence {
        val history = History(sessionId, version)
        var expected = 0
        for ((position, step) in steps.withIndex()) {
            val index = ((step["step_index"] ?: step["stepIndex"]) as? JsonPrimitive)?.intOrNull
            if (index != expected) history.gaps += "HISTORY_GAP"
            if (index == null || index < expected) continue
            expected = index + 1
            val type = if (step.str("type") == "ERROR_MESSAGE" && "attempt" in step) "API_ERROR" else step.str("type")
            if (type != "GENERIC") history.finishTools()
            if (type != "GENERIC" && step.str("status") != "DONE") history.gaps += "STEP_UNKNOWN"
            if (index > afterStep && (type == "PLANNER_RESPONSE" || type == "CHECKPOINT" || type == "API_ERROR")) {
                val model = step.obj("_evidence")?.str("model")
                yield(history.request(index, type, model))
                if (position == steps.lastIndex) break
            }
            val doneCheckpoint = type == "CHECKPOINT" && step.str("status") == "DONE"
            if (doneCheckpoint) history.resume(step)
            val content = step.str("content")
            // The full transcript also clips large checkpoints without setting truncated_fields.
            val clipped = "truncated_fields" in step ||
                content != null && content.endsWith(TRUNCATION_NOTICE) && cut.containsMatchIn(content)
            if (clipped && !(doneCheckpoint && step.obj("_evidence")?.str("summary") != null)) {
                history.gaps += "CONTENT_TRUNCATED"
            }
            when (type) {
                "USER_INPUT" -> if (index > afterStep) {
                    history.user(content, blocks, toolUpdates)
                } else {
                    history.user(
                        content, step.arr("_blocks"),
                        step.arr("_toolUpdates").filterIsInstance<JsonObject>(),
                    )
                }
                "SYSTEM_MESSAGE" -> content?.let { history.append("user", listOf(text(it))) }
                    ?: run { history.gaps += "STEP_UNKNOWN" }
                "PLANNER_RESPONSE" -> history.model(step)
                "GENERIC" -> history.results += step
                "CHECKPOINT", "API_ERROR" -> Unit
                else -> history.gaps += "STEP_UNKNOWN"
            }
        }
    }

    private fun text(value: String) = buildJsonObject { put("text", value) }

    private fun message(role: String, parts: List<JsonObject>) = buildJsonObject {
        put("parts", JsonArray(parts))
        put("role", role)
    }

    private class History(private val sessionId: String, private val version: String) {
        val gaps = linkedSetOf<String>()
        val results = mutableListOf<JsonObject>()
        private val messages = ArrayDeque<Pair<JsonObject, Long>>()
        private var bytes = 0L
        private var lastUser: String? = null
        private var clippedRequests = false
        private var summaryModelChanged = false
        private var checkpoint: JsonObject? = null
        private val evidence = linkedSetOf<String>()
        private val unsignedCalls = mutableSetOf<String>()
        private var lastUsage: Long? = null
        private var followUpSize: Long? = null
        private val cards = linkedMapOf<String, JsonObject>()
        private val calls = mutableListOf<Pair<JsonObject, JsonObject?>>()

        fun append(role: String, parts: List<JsonObject>) {
            if (parts.isEmpty()) {
                gaps += "STEP_UNKNOWN"
                return
            }
            val entry = message(role, parts)
            val size = Json.encodeToString(JsonObject.serializer(), entry).utf8Size()
            messages.addLast(entry to size)
            bytes += size
            while (bytes > MAX_BYTES) {
                bytes -= messages.removeFirst().second
                gaps += "RECONSTRUCTION_LIMIT"
                gaps += "HISTORY_GAP"
            }
        }

        fun request(index: Int, type: String, model: String?): Step {
            val contents = messages.mapTo(mutableListOf()) { it.first }
            val sources = evidence.toMutableList()
            val saved = checkpoint
            val alternate = saved?.str("alternateSummary")
            val originalModel = saved?.str("model")
            val knownBudget = model != null && originalModel != null
            if (version == AgyPromptTemplate.VERSION && alternate != null && knownBudget && "HISTORY_GAP" !in gaps &&
                AgyStepEvidence.usesLongBudget(model) != AgyStepEvidence.usesLongBudget(originalModel)
            ) {
                contents[0] = message("user", listOf(text(alternate)))
                sources += "STEP_CHECKPOINT_RESIZED"
            }
            val requestGaps = gaps.toMutableList()
            if (summaryModelChanged && (saved == null || !knownBudget)) requestGaps += "SUMMARY_MODEL_CHANGED"
            if (type == "CHECKPOINT" && version != AgyPromptTemplate.VERSION) {
                requestGaps += "SUMMARY_FORMAT"
            } else if (type == "CHECKPOINT") {
                val manual = lastUser?.takeWhile { !it.isWhitespace() } == "/compact"
                val instruction = compaction?.let { if (manual) it else it.substringBefore("\n\nON-DEMAND COMPACTION:") }
                if (instruction == null || lastUser == null) requestGaps += "SUMMARY_FORMAT"
                val used = lastUsage
                val extra = followUpSize
                if (!manual && used != null && extra != null && used + extra >= AUTO_COMPACT_TRIM_AT) {
                    // agy drops the first input for this compression request only.
                    if (contents.firstOrNull()?.str("role") == "user" && contents.size > 1 && "HISTORY_GAP" !in gaps) {
                        contents.removeAt(0)
                    }
                    requestGaps += "CONTENT_TRUNCATED"
                }
                if (instruction != null) contents += message("user", listOf(text(instruction)))
            }
            // The fixture fallback is a separate comparison aid. Never put it in contents.
            val inferred = buildJsonArray {
                if (version == AgyPromptTemplate.VERSION && unsignedCalls.isNotEmpty()) contents.forEachIndexed { messageIndex, entry ->
                    entry.arr("parts").forEachIndexed nextPart@{ partIndex, element ->
                        val part = element as? JsonObject ?: return@nextPart
                        val id = part.obj("functionCall")?.str("id") ?: return@nextPart
                        if (id in unsignedCalls && "thoughtSignature" !in part) addJsonObject {
                            put("contentIndex", messageIndex)
                            put("partIndex", partIndex)
                            put("thoughtSignature", "c2tpcF90aG91Z2h0X3NpZ25hdHVyZV92YWxpZGF0b3I=")
                        }
                    }
                }
            }
            return Step(index, type, JsonArray(contents), requestGaps, sources, inferred)
        }

        fun user(content: String?, blocks: List<JsonElement>, updates: List<JsonObject>) {
            cards.clear()
            for (update in updates) {
                val id = update.str("toolCallId") ?: continue
                if (update.str("sessionUpdate") == "tool_call" || id in cards) {
                    cards[id] = JsonObject(cards[id].orEmpty() + update)
                }
            }
            lastUser = content?.substringBeforeLast("\n</USER_REQUEST>\n<ADDITIONAL_METADATA>")
                ?.removePrefix("<USER_REQUEST>\n")
            // The transcript already contains the joined text, references, slash command, clock and settings.
            if (clippedRequests && content?.substringAfterLast("\n</USER_REQUEST>\n", "")
                    ?.contains("\n<USER_SETTINGS_CHANGE>\nThe user changed setting `Model Selection`") == true
            ) {
                // A model switch can change the size of the embedded request list without writing a checkpoint.
                summaryModelChanged = true
            }
            val parts = mutableListOf<JsonObject>()
            if (content != null) parts += text(content) else gaps += "STEP_UNKNOWN"
            val images = blocks.filterIsInstance<JsonObject>().filter { it.str("type") == "image" }
            followUpSize = if (content != null && images.isEmpty()) (content.utf8Size() + 2) / 3 else null
            val uploads = content?.substringAfterLast("\n</USER_REQUEST>\n", "")
                ?.substringAfter("\nThe user has uploaded ", "")?.substringBefore(" image(s):")?.toIntOrNull() ?: 0
            val mediaBytes = images.sumOf { it.str("data")?.length?.toLong() ?: 0L }
            if (uploads != images.size || uploads > 0 && "/brain/$sessionId/.user_uploaded/" !in content.orEmpty() ||
                mediaBytes + content.orEmpty().utf8Size() > MAX_BYTES
            ) {
                gaps += "MEDIA_UNKNOWN"
            } else {
                for (image in images) {
                    val data = image.str("data")
                    val mimeType = image.str("mimeType")
                    if (data == null || mimeType == null) {
                        gaps += "MEDIA_UNKNOWN"
                        continue
                    }
                    parts += buildJsonObject {
                        putJsonObject("inlineData") {
                            put("data", data)
                            put("mimeType", mimeType)
                        }
                    }
                }
            }
            append("user", parts)
        }

        fun model(step: JsonObject) {
            val input = (step["input_tokens"] as? JsonPrimitive)?.intOrNull
            val output = (step["output_tokens"] as? JsonPrimitive)?.intOrNull
            lastUsage = if (input != null && output != null) input.toLong() + output else null
            followUpSize = null
            val parts = mutableListOf<JsonObject>()
            val tools = step.arr("tool_calls")
            val thought = step.str("thinking")
            // A tool-only answer retains its call, without a separate thinking part.
            if (thought != null && tools.isEmpty()) {
                parts += buildJsonObject {
                    put("text", thought)
                    put("thought", true)
                }
            }
            val saved = step.obj("_evidence")
            val savedCalls = saved?.arr("calls").orEmpty()
            val signature = saved?.str("thoughtSignature")
            if (tools.isEmpty() && thought != null && signature == null) gaps += "SIGNATURE_UNKNOWN"
            step.str("content")?.let { content ->
                if (signature == null) parts += text(content) else {
                    evidence += "STEP_SIGNATURE"
                    parts += buildJsonObject {
                        put("text", content)
                        put("thoughtSignature", signature)
                    }
                }
            }
            for ((i, tool) in tools.withIndex()) {
                val call = tool as? JsonObject
                val name = call?.str("name")
                if (name == null) {
                    gaps += "TOOL_METADATA"
                    continue
                }
                val args = call.obj("args")
                val savedCall = savedCalls.getOrNull(i) as? JsonObject
                val savedId = savedCall?.str("id")
                val id = savedId ?: cards.entries.firstOrNull { (_, card) ->
                    card.str("name") == name && (card.obj("rawInput") ?: card.obj("args")) == args
                }?.key
                if (savedId != null) evidence += "STEP_TOOL_IDS"
                val callSignature = savedCall?.str("thoughtSignature")
                if (i == 0 && callSignature == null) {
                    gaps += "SIGNATURE_UNKNOWN"
                    if (savedId != null) unsignedCalls += savedId
                }
                if (id == null || args == null) gaps += "TOOL_METADATA"
                val function = buildJsonObject {
                    if (args != null) put("args", args)
                    if (id != null) put("id", id)
                    put("name", name)
                }
                calls += function to cards.remove(id)
                parts += buildJsonObject {
                    put("functionCall", function)
                    if (callSignature != null) {
                        evidence += "STEP_SIGNATURE"
                        put("thoughtSignature", callSignature)
                    }
                }
            }
            append("model", parts)
        }

        fun finishTools() {
            if (calls.isEmpty() && results.isEmpty()) return
            if (results.size != calls.size) gaps += "TOOL_RESULT"
            // Parallel calls share a single model message. A missing result invalidates positional
            // matching for the batch, but the ACP card can still provide an output by call ID.
            val parts = calls.mapIndexedNotNull { i, (call, card) ->
                val result = if (results.size == calls.size) results[i] else null
                val content = result?.str("content")
                val body = content?.takeIf { it.startsWith("Created At: ") }?.substringAfter('\n')
                    ?.takeIf { it.startsWith("Completed At: ") }?.substringAfter('\n', "")
                val error = result?.str("error") ?: card?.str("rawOutput")
                val response = when (result?.str("status")) {
                    "INVALID" -> error?.let { "error" to "Encountered error in tool validation: $it" }
                    "ERROR" -> error?.let { "error" to "Encountered error in tool execution: $it" }
                    "DONE" -> {
                        val raw = card?.str("rawOutput")
                        if (body == null || raw != null && raw != body && body != "The output was large and was saved to: $raw") {
                            gaps += "TOOL_RESULT"
                        }
                        (body ?: raw)?.let { "output" to it }
                    }
                    null -> (card?.takeIf { it.str("status") == "completed" }?.str("rawOutput"))
                        ?.let { "output" to it }
                    else -> null
                }
                if (response == null) {
                    gaps += "TOOL_RESULT"
                    return@mapIndexedNotNull null
                }
                buildJsonObject {
                    putJsonObject("functionResponse") {
                        call["id"]?.let { put("id", it) }
                        put("name", call.getValue("name"))
                        putJsonObject("response") { put(response.first, response.second) }
                    }
                }
            }
            if (parts.isNotEmpty()) append("model", parts)
            calls.clear()
            results.clear()
        }

        fun resume(step: JsonObject) {
            val content = step.str("content")
            val saved = step.obj("_evidence")?.takeIf { it.str("summary") != null }
            checkpoint = saved
            evidence.clear()
            if (saved != null) evidence += "STEP_CHECKPOINT"
            unsignedCalls.clear()
            summaryModelChanged = false
            messages.clear()
            lastUsage = null
            bytes = 0L
            gaps.clear()
            clippedRequests = content?.contains("\n<truncated ") == true || saved?.str("alternateSummary") != null
            val summary = saved?.str("summary") ?: content?.takeIf { version == AgyPromptTemplate.VERSION }
                ?.let { checkpointSummary(it, lastUser) }
            if (summary == null) gaps += "SUMMARY_FORMAT"
            (summary ?: content?.takeIf { version == AgyPromptTemplate.VERSION })?.let { append("user", listOf(text(it))) }
        }
    }

    private const val TRUNCATION_NOTICE = "NOTE: The output was truncated because it was too long. " +
        "Use a more targeted query or a smaller range to get the information you need."
    private val requestNumber = Regex("\n[1-9][0-9]*\\. ")
    private val cut = Regex("\n<truncated ([0-9]+) bytes>\n\n")

    // Blank lines are valid within the last request. Match the numbered text or verify the retained
    // prefix and the UTF-8 byte count in agy's truncation marker before inserting the summary header.
    private fun checkpointSummary(checkpoint: String, lastUser: String?): String? {
        if (lastUser == null || !checkpoint.startsWith("# Resuming from a compaction\n")) return null
        val time = checkpoint.indexOf("This summary was generated at ")
        val requests = checkpoint.indexOf("\n\n# User Requests\n")
        val list = checkpoint.indexOf('\n', requests + "\n\n# User Requests\n".length)
        val logs = checkpoint.lastIndexOf("\n\n# Conversation Logs\n")
        if (time < 0 || requests <= time || list <= requests || logs <= list) return null
        val entries = checkpoint.substring(list, logs)
        val boundary = requestNumber.findAll(entries).mapNotNull { match ->
            val start = match.range.last + 1
            val end = start + lastUser.length
            if (entries.startsWith("\n\n", end) && entries.startsWith(lastUser, start)) return@mapNotNull end + 2
            val truncated = cut.find(entries, start) ?: return@mapNotNull null
            val kept = truncated.range.first - start
            if (kept !in 0 until lastUser.length || !entries.regionMatches(start, lastUser, 0, kept) ||
                lastUser.utf8Size(kept) != truncated.groupValues[1].toLongOrNull()
            ) return@mapNotNull null
            truncated.range.last + 1
        }.singleOrNull() ?: return null
        val split = list + boundary
        return buildString {
            appendLine("<CONTEXT_SUMMARY>")
            appendLine("The following is a summary of the conversation history that has been truncated to fit within the context window:")
            appendLine()
            append(checkpoint, time, requests)
            append("\n\n# User Requests\nThe following were the most recent user requests in chronological order:")
            append(checkpoint, list, split)
            appendLine("# Previous Session Summary:")
            append(checkpoint, split, checkpoint.length)
            append("\n</CONTEXT_SUMMARY>")
        }
    }
}
