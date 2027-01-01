package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

class AcpTextRunsTest {

    private val t0 = Instant.fromEpochSeconds(1_700_000_000L)

    private fun textChunk(kind: String, text: String): JsonObject = buildJsonObject {
        put("sessionUpdate", kind)
        putJsonObject("content") {
            put("type", "text")
            put("text", text)
        }
    }

    private fun toolCall(id: String, name: String, status: String = "in_progress"): JsonObject = buildJsonObject {
        put("sessionUpdate", "tool_call")
        put("toolCallId", id)
        put("name", name)
        put("status", status)
        putJsonObject("rawInput") { put("cmd", "echo ok") }
    }

    private fun toolUpdate(id: String, status: String, output: String): JsonObject = buildJsonObject {
        put("sessionUpdate", "tool_call_update")
        put("toolCallId", id)
        put("status", status)
        putJsonObject("rawOutput") { put("output", output) }
    }

    private fun planUpdate(content: String, status: String): JsonObject = buildJsonObject {
        put("sessionUpdate", "plan")
        put("entries", buildJsonArray {
            add(buildJsonObject {
                put("content", content)
                put("status", status)
            })
        })
    }

    @Test
    fun `4000x4 random split with surrogates newlines empty chunks and barriers equals sequential fold`() {
        val random = Random(20270101)
        val pieces = listOf("a", "中", "\n", "", "\uD83D", "\uDE00", "xyz!", "  ")
        val events = ArrayList<Pair<JsonObject, Instant>>(4_100)
        var clock = t0

        // 4,000 text/thought chunks (~4 chars avg, plus surrogates, newlines, empty strings)
        // interleaved with periodic structural barriers.
        var toolSeq = 0
        for (i in 0 until 4_000) {
            clock += 1.milliseconds
            if (i > 0 && i % 500 == 0) {
                val id = "call-${++toolSeq}"
                events += toolCall(id, "read_file", "in_progress") to clock
                clock += 1.milliseconds
                events += toolUpdate(id, "completed", "ok-$toolSeq") to clock
                clock += 1.milliseconds
                events += planUpdate("step-$toolSeq", "in_progress") to clock
                clock += 1.milliseconds
            }
            val kind = if (random.nextInt(3) == 0) "agent_thought_chunk" else "agent_message_chunk"
            val chunkText = buildString {
                val count = random.nextInt(0, 5)
                repeat(count) { append(pieces[random.nextInt(pieces.size)]) }
            }
            events += textChunk(kind, chunkText) to clock
        }

        val initial = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
        var baseline = initial
        var coalesced = initial
        val runs = AcpParts.TextRuns()

        for ((index, pair) in events.withIndex()) {
            val (update, now) = pair
            baseline = AcpParts.fold(baseline, update, now)
            if (!runs.offer(update, now)) {
                coalesced = AcpParts.fold(runs.drainInto(coalesced), update, now)
                assertEquals("barrier mismatch at event $index", baseline, coalesced)
            } else if (index % 24 == 23) {
                coalesced = runs.drainInto(coalesced)
                assertFalse(runs.dirty)
                assertEquals("periodic drain mismatch at event $index", baseline, coalesced)
            }
        }
        coalesced = runs.drainInto(coalesced)
        assertFalse(runs.dirty)
        assertEquals("final coalesced message must equal sequential fold", baseline, coalesced)
    }

    @Test
    fun `empty thought empty text plan tool completion sequence preserves timestamps and parts`() {
        val initial = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
        val sequence = listOf(
            textChunk("agent_thought_chunk", "") to t0,
            textChunk("agent_thought_chunk", "thinking") to (t0 + 5.milliseconds),
            textChunk("agent_message_chunk", "") to (t0 + 10.milliseconds),
            textChunk("agent_message_chunk", "hello") to (t0 + 15.milliseconds),
            planUpdate("finish", "in_progress") to (t0 + 20.milliseconds),
            toolCall("c1", "run_command", "in_progress") to (t0 + 25.milliseconds),
            toolUpdate("c1", "completed", "done") to (t0 + 30.milliseconds),
            textChunk("agent_message_chunk", " world") to (t0 + 35.milliseconds),
        )

        var expected = initial
        var actual = initial
        val runs = AcpParts.TextRuns()
        for ((update, now) in sequence) {
            expected = AcpParts.fold(expected, update, now)
            if (!runs.offer(update, now)) {
                actual = AcpParts.fold(runs.drainInto(actual), update, now)
            }
        }
        actual = runs.drainInto(actual)

        assertEquals(expected, actual)
        val reasoning = actual.parts.first() as UIMessagePart.Reasoning
        assertEquals("first empty thought timestamp must be preserved", t0, reasoning.createdAt)
        assertEquals("empty text chunk timestamp must close reasoning", t0 + 10.milliseconds, reasoning.finishedAt)
        assertEquals("thinking", reasoning.reasoning)
    }

    @Test
    fun `non text content chunk is ignored without flushing or dirtying runs`() {
        val runs = AcpParts.TextRuns()
        val imageChunk = buildJsonObject {
            put("sessionUpdate", "agent_message_chunk")
            putJsonObject("content") {
                put("type", "image")
                put("data", "AAAA")
            }
        }
        assertTrue(runs.offer(imageChunk, t0))
        assertFalse("non-text content payload must not mark TextRuns dirty", runs.dirty)
    }

    @Test
    fun `transcript delegates to TextRuns with identical output`() {
        val transcript = AcpParts.Transcript()
        var folded = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())
        val updates = listOf(
            textChunk("agent_thought_chunk", "a") to t0,
            textChunk("agent_thought_chunk", "b") to (t0 + 2.milliseconds),
            textChunk("agent_message_chunk", "c") to (t0 + 4.milliseconds),
            textChunk("agent_message_chunk", "d") to (t0 + 6.milliseconds),
            toolCall("t1", "read_file", "in_progress") to (t0 + 8.milliseconds),
            toolUpdate("t1", "completed", "ok") to (t0 + 10.milliseconds),
            textChunk("agent_message_chunk", "e") to (t0 + 12.milliseconds),
        )
        for ((update, now) in updates) {
            transcript.ingest(update, now)
            folded = AcpParts.fold(folded, update, now)
        }
        val snapped = transcript.snapshot()
        assertEquals(folded.parts, snapped.parts)
    }
}
