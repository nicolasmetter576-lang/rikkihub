package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import okio.buffer
import okio.source
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Both transcripts belong to a disposable, non-live history directory. */
internal class AgyHistoryLogs(private val folder: File) {
    private val full = File(folder, "transcript_full.jsonl")
    private val compact = File(folder, "transcript.jsonl")

    fun rows(limit: Int? = null, preview: Boolean = false): Map<Int, JsonObject> {
        val log = if (preview) compact else full
        if (!materialize(log)) return emptyMap()
        return buildMap {
            log.source().buffer().use { source ->
                var position = 0
                while (!source.exhausted()) {
                    val line = source.readUtf8Line() ?: break
                    val current = position++
                    val step = parse(line) ?: continue
                    val index = ((step["step_index"] ?: step["stepIndex"]) as? JsonPrimitive)?.intOrNull ?: current
                    if (limit != null && index >= limit) continue
                    put(index, step)
                }
            }
        }
    }

    private fun parse(line: String) = try {
        Json.parseToJsonElement(line) as? JsonObject
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun materialize(log: File): Boolean {
        if (log.isFile) return true
        val chunks = File(folder, "chunks/${log.nameWithoutExtension}").listFiles().orEmpty()
            .filter { it.isFile && CHUNK_FILE.matches(it.name) }.sortedBy { it.name }
        if (chunks.isEmpty()) return false
        FileOutputStream(log).use { out ->
            for (chunk in chunks) chunk.inputStream().use { it.copyTo(out) }
        }
        return true
    }

    fun amend(records: Map<Int, JsonObject>) {
        for (log in listOf(full, compact)) {
            if (!materialize(log)) continue
            val next = File.createTempFile("edited", ".jsonl", folder)
            FileOutputStream(next).use { out ->
                log.source().buffer().use { source ->
                    var position = 0
                    while (!source.exhausted()) {
                        val newline = source.indexOf('\n'.code.toByte())
                        val bytes = source.readByteArray(if (newline < 0) source.buffer.size else newline + 1)
                        val original = parse(bytes.decodeToString())
                        val index = ((original?.get("step_index") ?: original?.get("stepIndex")) as? JsonPrimitive)?.intOrNull ?: position
                        position++
                        val change = records[index]
                        if (change == null || original == null) {
                            out.write(bytes)
                            continue
                        }
                        var row = original + change.filterKeys { it in setOf("content", "status", "error", "error_code", "tool_calls", "media") }
                        for (key in listOf("thinking", "error", "error_code")) if (key !in change) row = row - key
                        val result = if (log == compact) preview(change, JsonObject(row)) else JsonObject(row)
                        out.write(result.toString().encodeToByteArray())
                        out.write('\n'.code)
                    }
                }
                out.fd.sync()
            }
            install(log, next)
        }
    }

    fun write(rows: List<JsonObject>, previews: List<JsonObject>) {
        folder.mkdirs()
        replace(full, rows)
        replace(compact, previews)
    }

    private fun replace(log: File, rows: List<JsonObject>) {
        val next = File.createTempFile("edited", ".jsonl", folder)
        FileOutputStream(next).use { out ->
            for (row in rows) {
                out.write(row.toString().encodeToByteArray(throwOnInvalidSequence = true))
                out.write('\n'.code)
            }
            out.fd.sync()
        }
        install(log, next)
    }

    private fun install(log: File, next: File) {
        Files.move(next.toPath(), log.toPath(), StandardCopyOption.REPLACE_EXISTING)
        val chunks = File(folder, "chunks/${log.nameWithoutExtension}")
        chunks.mkdirs()
        for (file in requireNotNull(chunks.listFiles())) {
            if (file.isFile && CHUNK_FILE.matches(file.name)) Files.delete(file.toPath())
        }
        log.source().buffer().use { source ->
            var part = 0
            while (!source.exhausted()) {
                val bytes = source.readByteArray(if (source.request(CHUNK)) CHUNK else source.buffer.size)
                FileOutputStream(File(chunks, (part++).toString().padStart(8, '0') + ".jsonl")).use {
                    it.write(bytes)
                    it.fd.sync()
                }
            }
        }
    }

    companion object {
        private const val CHUNK = 102_400L
        private val CHUNK_FILE = Regex("""[0-9]{8}\.jsonl""")
        private const val PREVIEW_SIDE = 2048

        private fun mediaMetadata(content: String): IntRange? {
            val start = content.lastIndexOf("<ADDITIONAL_METADATA>")
            val requestEnd = content.lastIndexOf("</USER_REQUEST>")
            if (start != 0 && (requestEnd < 0 || start <= requestEnd)) return null
            val end = content.indexOf("</ADDITIONAL_METADATA>", start)
            return if (end < 0) null else start until end
        }

        fun mediaRecord(row: JsonObject): JsonObject {
            val content = row.str("content").orEmpty()
            val metadata = mediaMetadata(content)?.let(content::substring).orEmpty()
            return JsonObject(mapOf("media" to JsonArray(row.arr("media")), "content" to JsonPrimitive(metadata)))
        }

        fun withMedia(row: JsonObject, record: JsonObject): JsonObject {
            if (row.isEmpty()) return row
            val content = row.str("content").orEmpty()
            val range = mediaMetadata(content)
            val updated = if (range == null) content else content.replaceRange(range, requireNotNull(record.str("content")))
            return JsonObject(row + ("content" to JsonPrimitive(updated)) + ("media" to record.getValue("media")))
        }

        fun media(row: JsonObject, paths: List<String>, selected: Map<Int, String>): JsonObject {
            if (row.isEmpty() || paths.size == selected.size && paths.indices.all { paths[it] == selected[it] }) return row
            val media = row.arr("media")
            val result = row.toMutableMap()
            if (media.isNotEmpty()) {
                require(media.size == paths.size)
                result["media"] = JsonArray(selected.map { (index, path) ->
                    val item = media[index] as JsonObject
                    JsonObject(item + ("uri" to JsonPrimitive(path)))
                })
            }
            val content = row.str("content").orEmpty()
            val start = content.lastIndexOf("<ADDITIONAL_METADATA>")
            val requestEnd = content.lastIndexOf("</USER_REQUEST>")
            if (start == 0 || requestEnd >= 0 && start > requestEnd) {
                val end = content.indexOf("</ADDITIONAL_METADATA>", start).takeIf { it >= 0 } ?: content.length
                var index = 0
                val metadata = content.substring(start, end).lineSequence().mapNotNull { line ->
                    if (index < paths.size && line == "- ${paths[index]}") {
                        selected[index++]?.let { "- $it" }
                    } else line.replace("uploaded ${paths.size} image(s)", "uploaded ${selected.size} image(s)")
                }.joinToString("\n")
                require(index == paths.size || paths.none { it in metadata })
                result["content"] = JsonPrimitive(content.replaceRange(start, end, metadata))
            }
            return JsonObject(result)
        }

        // Update just the text shared by the two logs. AGY may encode tool arguments and
        // future event types differently in the compact transcript.
        fun preview(full: JsonObject, previous: JsonObject?): JsonObject {
            val content = full.str("content") ?: return previous ?: full
            val fields = (previous?.get("truncated_fields") as? JsonArray).orEmpty()
                .filterNot { it == JsonPrimitive("content") || it == JsonPrimitive("thinking") }
            val result = ((previous ?: full) - "truncated_fields").toMutableMap()
            val bytes = content.encodeToByteArray(throwOnInvalidSequence = true)
            if (bytes.size <= 2 * PREVIEW_SIDE) {
                result["content"] = JsonPrimitive(content)
                if (fields.isNotEmpty()) result["truncated_fields"] = JsonArray(fields)
            } else {
                // The CLI measures both ends and the omitted count in UTF-8 bytes.
                var head = PREVIEW_SIDE
                var tail = bytes.size - PREVIEW_SIDE
                while (bytes[head].toInt() and 0xc0 == 0x80) head--
                while (bytes[tail].toInt() and 0xc0 == 0x80) tail++
                val text = bytes.decodeToString(0, head) + "\n<truncated ${tail - head} bytes>\n" +
                    bytes.decodeToString(tail, bytes.size)
                result["content"] = JsonPrimitive(text)
                result["truncated_fields"] = JsonArray(fields + JsonPrimitive("content"))
            }
            return JsonObject(result)
        }
    }
}
