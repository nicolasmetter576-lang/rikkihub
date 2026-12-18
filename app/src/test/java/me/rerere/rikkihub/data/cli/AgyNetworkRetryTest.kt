package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertFailsWith

class AgyNetworkRetryTest {
    private val reset = "API error (attempt 1): stream failed: " +
        "read tcp 192.0.2.1:1234->192.0.2.2:443: read: connection reset by peer"

    private fun number(key: Int, value: Int) = AgyProto.varint(key * 8) + AgyProto.varint(value)
    private fun bytes(key: Int, value: ByteArray) =
        AgyProto.varint(key * 8 + 2) + AgyProto.varint(value.size) + value

    private fun message(
        text: String = reset,
        code: Int = 2,
        source: Int = 5,
        detail: ByteArray = bytes(6, byteArrayOf(1)),
        extra: ByteArray = byteArrayOf(),
    ): AgyProto {
        val timestamp = bytes(1, number(1, 1))
        val meta = timestamp + number(3, source) + bytes(8, number(1, 1)) +
            bytes(12, byteArrayOf(1)) + bytes(20, byteArrayOf(2)) +
            bytes(26, byteArrayOf(3)) + bytes(35, byteArrayOf(4))
        val error = bytes(2, text.encodeToByteArray()) + detail + number(7, code)
        val body = bytes(3, error) + number(6, 4)
        return AgyProto(number(1, 17) + number(4, 3) + bytes(5, meta) + bytes(24, body) + extra)
    }

    private fun row(text: String = reset) = buildJsonObject {
        put("step_index", 1)
        put("created_at", "2026-01-01T00:00:01Z")
        put("source", "SYSTEM")
        put("type", "ERROR_MESSAGE")
        put("status", "DONE")
        put("error_code", 2)
        put("error", text)
    }

    @Test
    fun `the exact transport diagnostic must match its position in the retry sequence`() {
        for (attempt in 1..3) {
            val text = reset.replace("attempt 1", "attempt $attempt")
            AgyHistoryRewriter.verifyRetry(message(text), row(text), attempt)
            assertFailsWith<IllegalArgumentException> {
                AgyHistoryRewriter.verifyRetry(message(text), row(text), attempt - 1)
            }
        }
        for (text in listOf(
            "API error (attempt 1): access denied",
            reset.replace("connection reset by peer", "permission denied"),
            reset.replace("attempt 1", "attempt 01"),
            reset.replace("stream failed:", "stream failed:\n"),
            "tool execution reported $reset",
        )) {
            assertFailsWith<IllegalArgumentException> { AgyHistoryRewriter.verifyRetry(message(text), row(text), 1) }
        }
    }

    @Test
    fun `an unknown error field or divergent log cannot disappear as a network retry`() {
        for ((index, candidate) in listOf(
            message(text = reset.replace("1234", "1235")),
            message(source = 4),
            message(code = 3),
            message(detail = bytes(6, byteArrayOf())),
            message(detail = bytes(6, byteArrayOf(1)) + bytes(6, byteArrayOf(2))),
            message(detail = number(6, 1)),
            message(extra = bytes(7, byteArrayOf(1))),
        ).withIndex()) {
            assertFailsWith<IllegalArgumentException>("step $index") {
                AgyHistoryRewriter.verifyRetry(candidate, row(), 1)
            }
        }
        for ((field, value) in mapOf(
            "error_code" to JsonPrimitive("2"),
            "source" to JsonPrimitive("MODEL"),
            "status" to JsonPrimitive("FAILED"),
            "type" to JsonPrimitive("GENERIC"),
            "content" to JsonPrimitive("text"),
            "tool_calls" to JsonPrimitive("actions"),
        )) {
            assertFailsWith<IllegalArgumentException>(field) {
                AgyHistoryRewriter.verifyRetry(message(), JsonObject(row() + (field to value)), 1)
            }
        }
    }
}
