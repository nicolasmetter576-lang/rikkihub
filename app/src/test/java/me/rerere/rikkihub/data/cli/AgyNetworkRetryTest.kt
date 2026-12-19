package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Entry
import me.rerere.rikkihub.data.cli.AgyHistoryRewriter.Step
import org.junit.Test
import kotlin.test.assertEquals

class AgyNetworkRetryTest {
    @Test
    fun repeatedPromptsUseTheirOwnExplicitTurnAcrossBackgroundInputAndRetries() {
        val network = listOf("EOF", "i/o timeout", "TLS handshake timeout", "broken pipe", "context deadline exceeded")
        val steps = mutableListOf<Step>()
        fun add(kind: Int, author: Int, error: String? = null) {
            val log = buildJsonObject {
                put("source", if (author == 4) "USER_EXPLICIT" else "SYSTEM")
                put("model", "vendor/next")
                if (error != null) {
                    put("error_code", listOf(522, 524, 909, 13, 2)[network.indexOf(error)])
                    put("error", error)
                }
            }
            val payload = AgyProto(byteArrayOf(42, 2, 24, author.toByte()))
            steps.add(Step(steps.size, kind, log, payload))
        }
        val expected = buildList {
            repeat(19) { i ->
                add(steps.size)
                add(14, 4)
                add(17, 5, network[i % network.size])
                add(14, 5)
                add(9988, 5)
                add(15, 2)
            }
        }
        val users = steps.filter { it.explicitUser }
        assertEquals(expected, users.map { it.index })
        for (turn in expected.indices) {
            val entries = expected.indices.flatMap { index ->
                listOf(Entry(false, "继续", if (index == turn) "!继续写第 $index 章" else "继续"), Entry(true, "答"))
            }
            val target = AgyMixedHistory.locate(steps, users, entries)
            assertEquals(listOf(expected[turn]), target.keys.toList())
            assertEquals(entries[turn * 2], target.values.single())
        }
    }
}
