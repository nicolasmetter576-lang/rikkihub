package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import okio.BufferedSource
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

    fun forEach(prefix: Int? = null, visit: (Int, JsonObject) -> Unit) {
        validate()
        read(prefix, visit)
    }

    private fun validate() {
        require(folder.list()?.toSet() == setOf(full.name, compact.name, "chunks"))
        require(File(folder, "chunks").list()?.toSet() == setOf(full.nameWithoutExtension, compact.nameWithoutExtension))
        verifyChunks(full)
        verifyChunks(compact)
    }

    private fun read(prefix: Int? = null, visit: (Int, JsonObject) -> Unit) {
        full.source().buffer().use { source ->
            compact.source().buffer().use { brief ->
                var index = 0
                // Later tool events use a different compact representation. They are
                // outside the sealed prefix and must never be interpreted as text here.
                while (index != prefix && !source.exhausted()) {
                    val step = source.step(index)
                    require(brief.step(index) == abbreviate(step))
                    visit(index++, step)
                }
                if (prefix == null) require(brief.exhausted()) else require(index == prefix)
            }
        }
    }

    fun rewrite(appended: List<JsonObject> = emptyList(), transform: (Int, JsonObject) -> JsonObject?) {
        validate()
        val nextFull = File.createTempFile("full", ".jsonl", folder)
        val nextCompact = File.createTempFile("compact", ".jsonl", folder)
        FileOutputStream(nextFull).use { out ->
            FileOutputStream(nextCompact).use { short ->
                var kept = 0
                fun write(step: JsonObject) {
                    require(step.index() == kept++)
                    out.writeRow(step)
                    short.writeRow(abbreviate(step))
                }
                read { index, step -> transform(index, step)?.let(::write) }
                appended.forEach(::write)
                require(kept > 0)
                out.fd.sync()
                short.fd.sync()
            }
        }
        replace(full, nextFull)
        replace(compact, nextCompact)
    }

    private fun replace(log: File, replacement: File) {
        Files.move(replacement.toPath(), log.toPath(), StandardCopyOption.REPLACE_EXISTING)
        val chunks = chunks(log)
        chunks.listFiles()!!.forEach { Files.delete(it.toPath()) }
        log.source().buffer().use { source ->
            var part = 0
            while (!source.exhausted()) {
                val bytes = source.readByteArray(if (source.request(CHUNK)) CHUNK else source.buffer.size)
                FileOutputStream(File(chunks, fileName(part++))).use {
                    it.write(bytes)
                    it.fd.sync()
                }
            }
        }
        verifyChunks(log)
    }

    private fun chunks(log: File) = File(folder, "chunks/${log.nameWithoutExtension}")

    private fun verifyChunks(log: File) {
        val pieces = requireNotNull(chunks(log).listFiles()).sortedBy { it.name }
        require(pieces.isNotEmpty() && log.isFile && log.length() <= MAX_LOG_BYTES)
        log.source().buffer().use { source ->
            for ((index, piece) in pieces.withIndex()) {
                require(piece.isFile && piece.name == fileName(index) && piece.length() in 1..CHUNK)
                require(index == pieces.lastIndex || piece.length() == CHUNK)
                require(piece.readBytes().contentEquals(source.readByteArray(piece.length())))
            }
            require(source.exhausted())
        }
    }

    private fun fileName(index: Int) = index.toString().padStart(8, '0') + ".jsonl"

    private fun BufferedSource.step(index: Int): JsonObject {
        val end = indexOf('\n'.code.toByte(), 0L, MAX_LINE_BYTES)
        require(end > 0)
        val row = readByteArray(end).decodeToString(throwOnInvalidSequence = true)
        skip(1)
        val step = Json.parseToJsonElement(row).jsonObject
        require(step.index() == index)
        require(step.str("status") == "DONE" ||
            step.str("status") == "ERROR" && step.str("type") == "PLANNER_RESPONSE" && step.str("source") == "MODEL")
        if ("thinking" !in step) return step
        require(step.str("type") == "PLANNER_RESPONSE" && (step["thinking"] as? JsonPrimitive)?.isString == true)
        // Keep only a presence marker until the step schema is checked. Neither the
        // private text nor its compact-log clipping metadata belongs in the new view.
        val visible = (step - "thinking" - "truncated_fields").toMutableMap()
        visible["thinking"] = JsonNull
        if ("truncated_fields" in step) {
            val fields = requireNotNull(step["truncated_fields"] as? JsonArray).filterNot { it == JsonPrimitive("thinking") }
            if (fields.isNotEmpty()) visible["truncated_fields"] = JsonArray(fields)
        }
        return JsonObject(visible)
    }

    private fun JsonObject.index() = (get("step_index") as? JsonPrimitive)?.intOrNull

    private fun FileOutputStream.writeRow(row: JsonObject) {
        val bytes = row.toString().encodeToByteArray(throwOnInvalidSequence = true)
        require(bytes.size < MAX_LINE_BYTES)
        write(bytes)
        write('\n'.code)
    }

    companion object {
        private const val CHUNK = 102_400L
        private const val MAX_LOG_BYTES = 64L * 1024 * 1024
        private const val MAX_LINE_BYTES = 4L * 1024 * 1024
        private const val PREVIEW_SIDE = 2048

        internal fun abbreviate(step: JsonObject): JsonObject {
            require("truncated_fields" !in step)
            val content = step.str("content") ?: return step
            val bytes = content.encodeToByteArray(throwOnInvalidSequence = true)
            if (bytes.size <= 2 * PREVIEW_SIDE) return step
            // The CLI measures both ends and the omitted count in UTF-8 bytes.
            var head = PREVIEW_SIDE
            var tail = bytes.size - PREVIEW_SIDE
            while (bytes[head].toInt() and 0xc0 == 0x80) head--
            while (bytes[tail].toInt() and 0xc0 == 0x80) tail++
            val text = bytes.decodeToString(0, head) + "\n<truncated ${tail - head} bytes>\n" +
                bytes.decodeToString(tail, bytes.size)
            return JsonObject(step + mapOf(
                "content" to JsonPrimitive(text),
                "truncated_fields" to JsonArray(listOf(JsonPrimitive("content"))),
            ))
        }
    }
}
