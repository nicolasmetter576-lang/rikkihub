package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Entry
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Step
import org.junit.Test
import kotlin.test.assertEquals

class AgyInterruptedTextTest {
    @Test
    fun onlyTheSelectedAnswerChangesAfterAnInterruptedTurnAndEmptyRetry() {
        val empty = JsonObject(emptyMap())
        val user = AgyProto(byteArrayOf(42, 2, 24, 4))
        val step = AgyProto(AgyProto.varint(162) + byteArrayOf(3, 10, 1, 65))
        val error = buildJsonObject { put("status", "ERROR"); put("error", "incomplete read: EOF") }
        val steps = listOf(
            Step(0, 14, empty, user), Step(1, 15, error, step),
            Step(2, 14, empty, user), Step(3, 15, error, AgyProto(byteArrayOf())),
            Step(4, 17, error, AgyProto(byteArrayOf())), Step(5, 15, empty, step),
        )
        val entries = listOf(Entry(false, "a"), Entry(true, "A", interrupted = true),
            Entry(false, "a"), Entry(true, "A", "B"))
        val users = steps.filter { it.explicitUser }
        assertEquals(mapOf(5 to entries.last()), AgyMixedHistory.locate(steps, users, entries))
        val stopped = entries.take(2).toMutableList().apply { this[1] = this[1].copy(stoppedAfter = false) }
        assertEquals(mapOf(1 to stopped[1]), AgyMixedHistory.locate(steps, users, stopped))
        val restore = stopped[1].copy(interrupted = false, stoppedAfter = true)
        assertEquals(mapOf(1 to restore), AgyMixedHistory.locate(steps, users, listOf(stopped[0], restore)))
    }
}
