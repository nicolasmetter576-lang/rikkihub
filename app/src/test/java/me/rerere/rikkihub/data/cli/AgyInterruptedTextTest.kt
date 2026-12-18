package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class AgyInterruptedTextTest {
    @get:Rule val temp = TemporaryFolder()

    private fun number(key: Int, value: Int) = AgyProto.varint(key * 8) + AgyProto.varint(value)
    private fun bytes(key: Int, value: ByteArray) =
        AgyProto.varint(key * 8 + 2) + AgyProto.varint(value.size) + value

    private val diagnostic = "failed while reading stream: " +
        "read tcp 192.0.2.1:1234->192.0.2.2:443: read: connection reset by peer"
    private val details = bytes(2, diagnostic.encodeToByteArray()) + number(7, 2)
    private val log = buildJsonObject {
        put("step_index", 0)
        put("created_at", "2026-01-01T00:00:00Z")
        put("source", "MODEL")
        put("type", "PLANNER_RESPONSE")
        put("status", "ERROR")
        put("error", diagnostic)
        put("error_code", 2)
        put("model", "gemini-4-neon-high")
        put("input_tokens", 8)
        put("cache_read_tokens", 0)
        put("output_tokens", 2)
        put("thinking", JsonNull)
    }

    private fun failure(
        reason: Int = 18,
        source: Int = 2,
        model: Int = 1532,
        extra: ByteArray = byteArrayOf(),
        outer: ByteArray = byteArrayOf(),
        cause: ByteArray = details,
    ): AgyProto {
        val opaque = byteArrayOf(1)
        var meta = number(3, source) + number(11, model) +
            bytes(9, number(1, model) + number(2, 8) + number(3, 2))
        for (field in listOf(1, 6, 7, 8, 12, 20, 26, 32, 35)) meta += bytes(field, opaque)
        val partial = bytes(3, opaque) + bytes(6, opaque) + bytes(11, opaque) +
            number(12, reason) + bytes(15, opaque) + extra
        return AgyProto(number(1, 15) + number(4, 7) + bytes(5, meta) + bytes(31, cause) + bytes(20, partial) + outer)
    }

    @Test
    fun `only the recognized failed generation is eligible for subsequent retry verification`() {
        assertEquals(diagnostic, AgyHistoryRewriter.interruptedText(failure(), log, details))
        for ((index, invalid) in listOf(
            failure(reason = 2), failure(source = 4), failure(model = 1467),
            failure(extra = bytes(1, byteArrayOf())), failure(extra = bytes(8, byteArrayOf(1))),
            failure(extra = bytes(7, byteArrayOf(1))), failure(extra = bytes(14, byteArrayOf(1))),
            failure(extra = bytes(3, byteArrayOf(1))), failure(extra = number(11, 1)),
            failure(outer = bytes(158, byteArrayOf(1))), failure(cause = details + number(7, 2)),
        ).withIndex()) {
            assertFailsWith<IllegalArgumentException>("shape $index") {
                AgyHistoryRewriter.interruptedText(invalid, log, details)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            AgyHistoryRewriter.interruptedText(failure(), log, byteArrayOf(1))
        }
    }

    @Test
    fun `the error log cannot substitute text tools a different model or a different reset`() {
        for ((name, value) in buildJsonObject {
            put("error_code", "2")
            put("error", diagnostic.replace("1234", "8765"))
            put("source", "USER_EXPLICIT")
            put("model", "other")
            put("content", "")
            put("tool_calls", JsonNull)
            put("input_tokens", 7)
            put("output_tokens", 0)
            put("status", "DONE")
        }) {
            assertFailsWith<IllegalArgumentException>(name) {
                AgyHistoryRewriter.interruptedText(failure(), JsonObject(log + (name to value)), details)
            }
        }
    }

    @Test
    fun `dual transcripts keep a private presence marker and reject conflicting diagnostics`() {
        val folder = temp.newFolder()
        fun write(tag: String, text: String) {
            val row = JsonObject(log + ("thinking" to JsonPrimitive("omitted")) + ("error" to JsonPrimitive(text)))
            val content = row.toString() + "\n"
            folder.resolve("$tag.jsonl").writeText(content)
            val chunks = folder.resolve("chunks/$tag").apply { mkdirs() }
            chunks.resolve("00000000.jsonl").writeText(content)
        }
        write("transcript", diagnostic)
        write("transcript_full", diagnostic)
        val messages = mutableListOf<JsonObject>()
        AgyHistoryLogs(folder).forEach { _, row -> messages.add(row) }
        assertEquals(listOf(log), messages)
        write("transcript", diagnostic.replace("1234", "8765"))
        assertFailsWith<IllegalArgumentException> { AgyHistoryLogs(folder).forEach { _, _ -> } }
    }
}
