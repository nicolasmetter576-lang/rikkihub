package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse

class AgyWindowTest {
    private val full = "a".repeat(64)
    private val suffix = "b".repeat(64)

    @Test
    fun `window metadata binds both archives including empty and assistant-first windows`() {
        for (start in listOf(1, 128, 139, 140)) {
            val binding = "140 $start $full $suffix"
            val window = AgyWindow.decode(binding)
            assertEquals(140, window.count)
            assertEquals(start, window.start)
            assertEquals(full, window.fullHash)
            assertEquals(binding, window.encode())
        }
    }

    @Test
    fun `invalid cut points and incomplete archive proofs are not windows`() {
        for (broken in listOf(
            "0 0 $full $suffix", "140 0 $full $suffix", "139 1 $full $suffix",
            "140 141 $full $suffix", "140 -1 $full $suffix", "140 1 $full",
            "140 1 $full short", "140 1 short $suffix", "140 1 $full $suffix extra",
        )) {
            assertFailsWith<IllegalArgumentException>(broken) { AgyWindow.decode(broken) }
        }
    }

    private fun message(field: Int, content: ByteArray) =
        AgyProto.varint(field * 8 + 2) + AgyProto.varint(content.size) + content

    private fun record(model: String) = buildJsonObject {
        put("content", "selected")
        put("model", model)
        put("thinking", JsonNull)
    }

    private val marker = message(14, byteArrayOf(3, 0, 9))
    private val selected = AgyHistoryRewriter.Entry(true, "selected", "revision 🍵")

    private fun answer(
        extra: ByteArray = marker,
        reason: Byte = 2,
        id: Int = 1468,
    ): ByteArray {
        val model = AgyProto.varint(id)
        val metadata = message(9, byteArrayOf(8) + model) + byteArrayOf(88) + model
        val content = selected.before.encodeToByteArray()
        val body = message(1, content) + message(3, byteArrayOf(7)) + message(8, content) +
            message(11, byteArrayOf(8, 1)) + byteArrayOf(96, reason) + extra
        return byteArrayOf(8, 15, 32, 3) + message(5, metadata) + message(20, body)
    }

    @Test
    fun `only a separately selected Gemini text version may project public answer fields`() {
        val bytes = answer()
        val original = bytes.copyOf()
        val source = AgyProto(bytes)
        val log = record("gemini-4-neon-xhigh")
        assertFailsWith<IllegalArgumentException> { AgyHistoryText.replay(source, log, true) }
        assertFailsWith<IllegalArgumentException> { AgyHistoryText.revise(source, log, selected, false) }
        val revised = AgyHistoryText.revise(source, log, selected, false, publicVersion = true)
        val output = AgyProto(revised.data)
        assertEquals(setOf(1, 8, 12), output.fields())
        assertEquals(2L, output.number(12))
        assertEquals(selected.after, output.text(1))
        assertEquals(selected.after, output.text(8))
        assertEquals(selected.after, revised.logged)
        assertFalse(output.hasSingleNonEmptyField(14))
        assertContentEquals(original, bytes)
    }

    @Test
    fun `tool media unknown model and ambiguous marker cannot enter a text projection`() {
        val log = record("gemini-4-neon-xhigh")
        for (payload in listOf(
            answer(marker + message(7, byteArrayOf(5))),
            answer(marker + message(27, byteArrayOf(5))),
            answer(marker + marker),
            answer(message(14, byteArrayOf())),
            answer(byteArrayOf(112, 1)),
            answer(reason = 1),
            answer(id = 0),
        )) {
            assertFailsWith<IllegalArgumentException> {
                AgyHistoryText.revise(AgyProto(payload), log, selected, false, publicVersion = true)
            }
        }
        assertFailsWith<IllegalArgumentException> {
            AgyHistoryText.revise(AgyProto(answer()), record("unknown"), selected, false, publicVersion = true)
        }
    }

    private fun neonLog(thinking: Boolean = false) = buildJsonObject {
        if (thinking) put("thinking", JsonNull)
        put("type", "PLANNER_RESPONSE")
        put("source", "MODEL")
        put("status", "DONE")
        put("model", "gemini-4-neon-high")
        put("input_tokens", 18)
        put("output_tokens", 4)
        put("content", selected.before)
    }

    private fun neonAnswer(
        envelope: ByteArray = message(158, byteArrayOf(7)),
        aux: ByteArray = message(6, byteArrayOf(3)),
        tail: ByteArray = message(15, byteArrayOf(6)),
        token: ByteArray = marker,
        duplicate: String = selected.before,
        model: Int = 1532,
        usageModel: Int = model,
        reason: Byte = 2,
    ): ByteArray {
        val usage = byteArrayOf(8) + AgyProto.varint(usageModel) + byteArrayOf(16, 18, 24, 4)
        val meta = message(9, usage) + byteArrayOf(88) + AgyProto.varint(model)
        val answer = message(1, selected.before.encodeToByteArray()) + aux +
            message(8, duplicate.encodeToByteArray()) + byteArrayOf(96, reason) + token + tail
        return byteArrayOf(8, 15, 32, 3) + message(5, meta) + envelope + message(20, answer)
    }

    @Test
    fun `Neon high text projection only retains verified public fields in the new envelope`() {
        val raw = neonAnswer()
        val before = raw.copyOf()
        val original = AgyProto(raw)
        val record = neonLog()
        assertFailsWith<IllegalArgumentException> { AgyHistoryText.replay(original, record, true) }
        assertFailsWith<IllegalArgumentException> { AgyHistoryText.revise(original, record, selected, false) }
        for (entry in listOf(selected, selected.copy(after = selected.before))) {
            for (excluded in listOf(false, true)) {
                val replacement = AgyHistoryText.revise(original, record, entry, excluded, publicVersion = true)
                val expected = if (excluded) "" else entry.after
                val metadata = requireNotNull(original.bytes(5))
                val step = AgyProto(replacement.step(metadata))
                assertEquals(setOf(1, 4, 5, 20), step.fields())
                assertEquals(15L, step.number(1))
                assertEquals(3L, step.number(4))
                assertContentEquals(metadata, step.bytes(5))
                val public = requireNotNull(step.message(20))
                assertEquals(setOf(1, 8, 12), public.fields())
                assertEquals(expected, public.text(1))
                assertEquals(expected, public.text(8))
                assertEquals(2L, public.number(12))
                assertEquals(expected, replacement.logged)
                val revised = buildJsonObject {
                    record.forEach { (name, value) -> put(name, value) }
                    put("content", replacement.logged)
                }
                assertEquals(expected, AgyHistoryText.replay(step, revised, true))
            }
        }
        assertContentEquals(before, raw)
    }

    @Test
    fun `a later Neon answer with thinking can be kept edited or excluded on reselection`() {
        val raw = neonAnswer(
            aux = message(3, byteArrayOf(1)) + message(6, byteArrayOf(2)) + message(11, byteArrayOf(3)),
        )
        val before = raw.copyOf()
        val source = AgyProto(raw)
        val log = neonLog(thinking = true)
        assertFailsWith<IllegalArgumentException> { AgyHistoryText.replay(source, log, true) }
        assertFailsWith<IllegalArgumentException> { AgyHistoryText.revise(source, log, selected, false) }
        assertFailsWith<IllegalArgumentException> {
            AgyHistoryText.revise(source, neonLog(), selected, false, publicVersion = true)
        }
        for (entry in listOf(selected, selected.copy(after = selected.before))) {
            for (excluded in listOf(false, true)) {
                val revised = AgyHistoryText.revise(source, log, entry, excluded, publicVersion = true)
                val expected = if (excluded) "" else entry.after
                val step = AgyProto(revised.step(requireNotNull(source.bytes(5))))
                assertEquals(setOf(1, 4, 5, 20), step.fields())
                val answer = requireNotNull(step.message(20))
                assertEquals(setOf(1, 8, 12), answer.fields())
                assertEquals(expected, answer.text(1))
                assertEquals(expected, answer.text(8))
                assertEquals(expected, revised.logged)
            }
        }
        assertContentEquals(before, raw)
    }

    @Test
    fun `Neon thinking requires one complete pair and forbids tool and unknown fields`() {
        val log = neonLog(thinking = true)
        val first = message(3, byteArrayOf(1))
        val second = message(11, byteArrayOf(2))
        val pair = first + second
        for ((index, extra) in listOf(
            first, second, first + pair, pair + second,
            message(3, byteArrayOf()) + second, first + message(11, byteArrayOf()),
            byteArrayOf(24, 1) + second, first + byteArrayOf(88, 1),
            pair + message(7, byteArrayOf(1)), pair + message(16, byteArrayOf(1)),
        ).withIndex()) {
            val source = AgyProto(neonAnswer(aux = message(6, byteArrayOf(2)) + extra))
            assertFailsWith<IllegalArgumentException>("variant $index") {
                AgyHistoryText.revise(source, log, selected, false, publicVersion = true)
            }
        }
    }

    @Test
    fun `extended answer envelope requires all observed opaque fields exactly once and in their wire type`() {
        val extra = message(158, byteArrayOf(1))
        for ((index, bytes) in listOf(
            neonAnswer(envelope = byteArrayOf()),
            neonAnswer(envelope = extra + extra),
            neonAnswer(envelope = AgyProto.varint(158 shl 3) + byteArrayOf(1)),
            neonAnswer(aux = byteArrayOf()),
            neonAnswer(aux = message(6, byteArrayOf(1)) + message(6, byteArrayOf(2))),
            neonAnswer(aux = byteArrayOf(48, 1)),
            neonAnswer(tail = byteArrayOf()),
            neonAnswer(tail = message(15, byteArrayOf(1)) + message(15, byteArrayOf(2))),
            neonAnswer(tail = byteArrayOf(120, 1)),
            neonAnswer(token = byteArrayOf()),
            neonAnswer(token = marker + marker),
            neonAnswer(token = byteArrayOf(112, 1)),
            neonAnswer(token = message(14, byteArrayOf())),
            neonAnswer(tail = message(15, byteArrayOf(1)) + message(7, byteArrayOf(2))),
            neonAnswer() + message(140, byteArrayOf(4)),
        ).withIndex()) {
            assertFailsWith<IllegalArgumentException>("variant $index") {
                AgyHistoryText.revise(AgyProto(bytes), neonLog(), selected, false, publicVersion = true)
            }
        }
    }

    @Test
    fun `only a completed public text reply with matching user-visible source and model is eligible`() {
        val log = neonLog()
        for ((index, data) in listOf(
            neonAnswer(duplicate = "stale"),
            neonAnswer(model = 1467),
            neonAnswer(model = 1468),
            neonAnswer(usageModel = 1467),
            neonAnswer(reason = 1),
        ).withIndex()) {
            assertFailsWith<IllegalArgumentException>("response $index") {
                AgyHistoryText.revise(AgyProto(data), log, selected, false, publicVersion = true)
            }
        }
        for ((key, value) in buildJsonObject {
            put("model", "gemini-4-neon-xhigh")
            put("type", "USER_INPUT")
            put("source", "USER_EXPLICIT")
            put("status", "RUNNING")
            put("input_tokens", 19)
            put("output_tokens", 5)
            put("content", "not the same")
            put("thinking", JsonNull)
            put("tool_calls", JsonNull)
            put("image", JsonNull)
        }) {
            val conflict = buildJsonObject {
                log.forEach { (name, part) -> put(name, part) }
                put(key, value)
            }
            assertFailsWith<IllegalArgumentException>(key) {
                AgyHistoryText.revise(AgyProto(neonAnswer()), conflict, selected, false, publicVersion = true)
            }
        }
    }
}
