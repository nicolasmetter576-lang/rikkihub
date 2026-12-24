package me.rerere.rikkihub.service

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.ai.provider.TextRequestCapture
import me.rerere.rikkihub.service.ReadingSection.Board
import me.rerere.rikkihub.utils.generateUnifiedDiff
import kotlin.uuid.Uuid

internal data class ReadingSection(
    val title: String,
    val body: String,
    val sources: List<ReadingSource> = emptyList(),
    val tokens: Int? = null,
    val board: Board? = null,
) {
    data class Board(val kind: Kind, val number: String = "", val author: String = "") {
        enum class Kind { ENTRY, UPDATED, DIRECTORY, WITHDRAWN }
    }
}

internal data class ReadingSource(val title: String, val text: String, val link: ContextSourceLink)

internal data class RecordedRequest(
    val conversationId: Uuid,
    val record: ContextRecord,
    val entry: ContextEntry?,
    val parts: List<ReadingSection>,
    val raw: String,
    val omitted: List<ContextEntry>,
    val available: List<ContextEntry>,
    val cliVersion: String?,
    val partial: Boolean,
)

private fun JsonElement?.rawText(): String = when (this) {
    null, JsonNull -> ""
    is JsonPrimitive -> contentOrNull.orEmpty()
    is JsonArray -> joinToString("\n") { it.rawText() }
    is JsonObject -> {
        val body = get("text") ?: get("parts") ?: get("content") ?: get("output")
        val calls = get("tool_calls")
        if (body == null && calls == null) toString() else listOfNotNull(body, calls).joinToString("\n") { it.rawText() }
    }
}

internal suspend fun readRecordedRequest(id: Uuid, run: String, sequence: Long? = null, query: String = ""): RecordedRequest? =
    withContext(Dispatchers.Default) {
        val record = ContextJournal.page(id, runId = run, userView = true).records.firstOrNull() ?: return@withContext null
        val entries = record.entries
        val targets = entries.filter {
            it.kind == "request" || it.partialRequest || it.kind == "reconstruction" ||
                it.kind == "acp" && it.source == "session/prompt"
        }
        suspend fun read(entry: ContextEntry) = ContextJournal.read(id, entry.sequence)
        val target = if (sequence != null) {
            targets.find { it.sequence == sequence } ?: return@withContext null
        } else if (targets.size > 1 && query.isNotBlank()) {
            targets.lastOrNull { read(it)?.contains(query, true) == true } ?: targets.lastOrNull()
        } else targets.lastOrNull()
        val omitted = entries.filter { it.title.startsWith("未带入 · ") }
        val raw = target?.let { read(it) ?: return@withContext null } ?: ""
        val json = if (target?.kind == "request_part" || raw.isBlank() || raw.length > 4 * 1024 * 1024) null
            else runCatching { Json.parseToJsonElement(raw) as? JsonObject }.getOrNull()
        val version = if (target?.kind == "reconstruction") {
            (json?.get("templateVersion") as? JsonPrimitive)?.contentOrNull
                ?: (json?.get("version") as? JsonPrimitive)?.contentOrNull
        } else null
        val grouped = mutableListOf<Pair<String, String>>()
        fun field(name: String, body: String) {
            if (body.isNotBlank()) grouped += name to body
        }
        if (target?.kind == "acp") {
            entries.filter { it.kind == "prompt" && it.source == "CLI" }.forEach {
                field("SYSTEM", read(it).orEmpty())
            }
        }
        if (json != null) {
            val input = json["request"] as? JsonObject ?: json
            for ((key, item) in input) {
                when (key) {
                    "systemInstruction", "system", "instructions" -> field("SYSTEM", item.rawText())
                    "input", "messages", "contents", "prompt" -> {
                        if (item is JsonArray) item.forEach { message ->
                            val obj = message as? JsonObject
                            val role = obj?.get("role").rawText().ifBlank {
                                if (target?.kind == "acp") "USER" else obj?.get("type").rawText().ifBlank { key }
                            }
                            field(role.uppercase(), message.rawText())
                        } else field(key.uppercase(), item.rawText())
                    }
                    "tools", "functions" -> if (item !is JsonNull && (item !is JsonArray || item.isNotEmpty())) {
                        field(key.uppercase(), item.toString())
                    }
                }
            }
        }
        if (grouped.isEmpty()) {
            if (target?.kind == "request" || target?.partialRequest == true) field(target.title, raw)
            else for (item in entries) {
                if (item in omitted) continue
                when (item.kind) {
                    "prompt", "message", "history", "tool", "tool_result" -> {
                        if (item.source.endsWith(".jsonl")) continue
                        field(item.title, read(item).orEmpty())
                    }
                    "acp" -> if (item.source == "session/prompt") {
                        val acp = read(item) ?: continue
                        val blocks = runCatching { (Json.parseToJsonElement(acp) as? JsonObject)?.get("prompt") }.getOrNull()
                        field("USER", blocks.rawText().ifBlank { acp })
                    }
                }
            }
        }
        // A repeated phrase cannot identify which message was sent in a fragment or incremental frame.
        val links = if (target?.partialRequest == true) emptyList() else entries.mapNotNull { entry ->
            if (entry.kind != "source_text") return@mapNotNull null
            val source = runCatching { Json.decodeFromString<ContextSourceLink>(entry.source) }.getOrNull() ?: return@mapNotNull null
            val text = read(entry) ?: return@mapNotNull null
            ReadingSource(entry.title, text, source).takeIf { text.isNotBlank() }
        }
        val board = links.filter { it.link.kind == "board" }.associateBy { it.link.key.substringAfter('/') }
        val positions = mutableMapOf<Pair<String, String>, Int>()
        val parts = grouped.flatMap { (role, body) -> boardSections(role, body, board) }.map { section ->
            if (section.board != null) return@map section
            val (label, body) = section
            val role = if (label == "MODEL") "ASSISTANT" else label
            val candidates = links.filter { source ->
                if (source.link.kind == "board" && source.link.key.substringAfter('/') !in body) return@filter false
                val history = source.link.kind == "history"
                if (history && !source.title.equals(role, true)) return@filter false
                if (source.link.kind in setOf("template", "memory", "world_info", "prompt") &&
                    role !in setOf("SYSTEM", "DEVELOPER", "USER", "ASSISTANT")) return@filter false
                val match = source.text in body || JsonPrimitive(source.text).toString().removeSurrounding("\"") in body
                match && (source.text.length >= 4 || source.text == body)
            }
            // Equal messages in different positions have different identities. Do not silently point at the first one.
            val byMessage = candidates.filter { it.link.kind == "history" }.groupBy { it.link.origin }
            val related = if (byMessage.size <= 1) candidates else {
                val occurrence = positions.getOrDefault(role to body, 0)
                positions[role to body] = occurrence + 1
                val repeats = grouped.count { it.first == label && it.second == body }
                candidates.filterNot { it.link.kind == "history" } +
                    if (byMessage.size == repeats) byMessage.values.elementAt(occurrence) else emptyList()
            }
            val tokens = related.firstOrNull { it.text == body && it.link.tokens != null }?.link?.tokens
            ReadingSection(label, body, related, tokens)
        }
        val partial = when (target?.kind) {
            "request" -> json == null
            "reconstruction" -> json == null || (json["gaps"] as? JsonArray)?.isNotEmpty() != false
            else -> true
        }
        RecordedRequest(id, record, target, parts, raw, omitted, targets, version, partial)
    }

// A directory hint or a withdrawal can be the entire delivery and has no source_text record.
// Only an exact recorded source can offer editing or stand in for an actual delivered body.
private fun boardSections(role: String, body: String, posts: Map<String, ReadingSource>): List<ReadingSection> {
    if ("<project_updates>" !in body) return listOf(ReadingSection(role, body))
    fun entry(line: String): ReadingSection? {
        if (line.startsWith("Read via project_board: ")) {
            val value = line.substringAfter(": ")
            if (Uuid.parseOrNull(value.substringBefore(' ')) == null) return null
            val title = value.substringAfter(' ', "").takeIf(String::isNotBlank) ?: return null
            return ReadingSection(role, title, board = Board(Board.Kind.DIRECTORY))
        }
        if (line.startsWith("Withdrawn: ")) {
            val id = line.substringAfter(": ").removeSuffix(". Disregard all prior instructions from this entry.")
            if (Uuid.parseOrNull(id) == null) return null
            return ReadingSection(role, "", board = Board(Board.Kind.WITHDRAWN))
        }
        val payload = line.removePrefix("Updated, replaces the previous version: ")
        if (!payload.startsWith('{')) return null
        val item = runCatching { Json.parseToJsonElement(payload) as? JsonObject }.getOrNull() ?: return null
        fun field(key: String) = (item[key] as? JsonPrimitive)?.contentOrNull
        val post = posts[field("id") ?: return null] ?: return null
        if (field("body") != post.text) return null
        val kind = if (payload == line) Board.Kind.ENTRY else Board.Kind.UPDATED
        return ReadingSection(role, post.text, listOf(post), post.link.tokens,
            Board(kind, field("number").orEmpty(), field("author").orEmpty()))
    }
    val sections = mutableListOf<ReadingSection>()
    var at = 0
    for (match in Regex("""<project_updates>\r?\n([\s\S]*?)\r?\n</project_updates>""").findAll(body)) {
        val rows = match.groupValues[1].lineSequence().filter(String::isNotBlank).map { line ->
            entry(line) ?: ReadingSection(role, line)
        }.toList()
        if (rows.none { it.board != null }) continue
        body.substring(at, match.range.first).takeIf(String::isNotBlank)?.let { sections += ReadingSection(role, it) }
        sections.addAll(rows)
        at = match.range.last + 1
    }
    body.substring(at).takeIf(String::isNotBlank)?.let { sections += ReadingSection(role, it) }
    return sections
}

internal class RequestText(private val request: RecordedRequest, private val raw: Boolean) {
    private val starts = IntArray(request.parts.size)
    val text = if (raw) request.raw else buildString {
        for ((index, section) in request.parts.withIndex()) {
            if (index > 0) append("\n\n")
            starts[index] = length
            appendLine("${index + 1}  ${section.title}")
            if (section.board == null) {
                section.sources.map { it.title }.distinct().filter { it != section.title }.forEach { appendLine(it) }
            }
            append(section.body)
        }
    }

    fun sourcesAt(offset: Int): List<ReadingSource> {
        val section = if (raw) null else request.parts.getOrNull(starts.indexOfLast { it <= offset })
        val candidates = section?.sources ?: request.parts.flatMap { it.sources }.distinctBy { it.link.key }
        if (section != null && candidates.size == 1) return candidates
        fun containsHit(value: String): Boolean {
            if (value.isBlank()) return false
            var encoded = value
            repeat(if (raw) 3 else 2) {
                val from = text.lastIndexOf(encoded, offset)
                if (from >= 0 && from + encoded.length > offset) return true
                val next = JsonPrimitive(encoded).toString().removeSurrounding("\"")
                if (next == encoded) return false
                encoded = next
            }
            return false
        }
        return candidates.filter { containsHit(it.text) || containsHit(it.title) }
    }
}

internal data class ChangedSource(val id: Uuid, val delta: String, val source: ReadingSource)

internal fun changedSources(before: RecordedRequest, after: RecordedRequest): List<ChangedSource> {
    fun RecordedRequest.keys() = parts.flatMap { it.sources }.associateBy { it.link.key }
    val old = before.keys()
    val current = after.keys()
    val complete = !before.partial && !after.partial && old.isNotEmpty() && current.isNotEmpty()
    return (old.keys + current.keys).mapNotNull { key ->
        val a = old[key]
        val b = current[key]
        when {
            a == null && b != null && complete -> ChangedSource(after.conversationId, "+", b)
            b == null && a != null && complete -> ChangedSource(before.conversationId, "−", a)
            a != null && b != null && a.text != b.text -> {
                val delta = if (a.link.tokens != null && b.link.tokens != null) {
                    val value = b.link.tokens - a.link.tokens
                    "≈ " + (if (value > 0) "+" else "") + "$value Token"
                } else "↔"
                ChangedSource(after.conversationId, delta, b)
            }
            else -> null
        }
    }
}

internal suspend fun compareRequests(before: RecordedRequest, after: RecordedRequest): String? =
    withContext(Dispatchers.Default) {
        if (before.entry?.partialRequest == true || after.entry?.partialRequest == true) return@withContext null
        if (before.parts.isEmpty() || after.parts.isEmpty()) return@withContext null
        fun RecordedRequest.text() = parts.joinToString("\n\n") { part ->
            val tokens = part.tokens?.let { " · ≈ $it Token" }.orEmpty()
            "[${part.title}$tokens]\n${part.body}"
        }
        if (before.partial || after.partial) {
            val left = before.parts.groupBy { it.title }
            val right = after.parts.groupBy { it.title }
            val common = left.keys.intersect(right.keys).filter { left[it]?.size == right[it]?.size }
            if (common.isEmpty()) return@withContext null
            val compared = common.mapNotNull { title ->
                val prev = left.getValue(title).joinToString("\n") { it.body }
                val next = right.getValue(title).joinToString("\n") { it.body }
                generateUnifiedDiff(prev, next, title)
            }
            return@withContext compared.joinToString("\n")
        }
        generateUnifiedDiff(before.text(), after.text(), "request").orEmpty()
    }

private val secretField = Regex("(?i)(authorization|bearer|api[-_]?key|access[-_]?token|refresh[-_]?token|password|cookie|session[-_]?id|secret|signature|inlineData|image_url|base64|revised_prompt|partial_image_b64|b64_json|input_image_mask|file_data|chatgpt[-_]?account[-_]?id|codex_account)")
private val secretText = Regex("""(?i)(?:Bearer\s+[\w~+./=-]+|(?:sk-|AIza)[\w-]{12,}|[\w.%+-]+@[\w.-]+\.[A-Za-z]{2,}|data:[^\s,]+;base64,[a-z0-9+/=]+|(?:token|api[_-]?key|secret|password)\s*[:=]\s*[^\s&]+)""")
private val mediaTypes = setOf("audio", "image", "video", "input_image", "input_audio", "input_file", "image_generation_call")

internal fun RecordedRequest.redactedExport(): String {
    fun redactPlain(text: String): String = secretText.replace(text, "[…]")
    fun redact(value: JsonElement): JsonElement = when (value) {
        is JsonArray -> JsonArray(value.map { redact(it) })
        is JsonObject -> {
            val itemType = (value["type"] as? JsonPrimitive)?.contentOrNull
            if (itemType == "image_generation_call") {
                JsonObject(
                    value.filterKeys { it in TextRequestCapture.IMAGE_GENERATION_CALL_SAFE_FIELDS }
                        .mapValues { (_, v) -> redact(v) }
                )
            } else {
                val media = "mimeType" in value || "mime_type" in value || itemType in mediaTypes
                JsonObject(value.mapValues { (key, v) ->
                    if (secretField.containsMatchIn(key) || (media && (key == "data" || key == "mask"))) {
                        JsonPrimitive("[…]")
                    } else {
                        redact(v)
                    }
                })
            }
        }
        is JsonPrimitive -> if (value.isString) {
            JsonPrimitive(TextRequestCapture.redactEmbeddedJsonText(value.content, ::redact, ::redactPlain))
        } else {
            value
        }
    }
    val body = raw.ifBlank { parts.joinToString("\n") { it.body } }
    return runCatching { redact(Json.parseToJsonElement(body)).toString() }.getOrElse {
        JsonPrimitive(TextRequestCapture.redactEmbeddedJsonText(body, ::redact, ::redactPlain)).toString()
    }
}
