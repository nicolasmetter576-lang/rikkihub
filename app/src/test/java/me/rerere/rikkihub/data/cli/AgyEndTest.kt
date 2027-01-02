package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.cli.AcpPromptResult.AgyEnd
import me.rerere.rikkihub.data.cli.AcpPromptResult.AgyEnd.Kind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class AgyEndTest {
    private val endTurn = AcpPromptResult("end_turn", null)

    private fun obj(raw: String) = Json.parseToJsonElement(raw).jsonObject

    @Test
    fun decideAgyEndCoversAllKindsInTableDrivenMatrix() {
        data class Case(
            val name: String,
            val result: AcpPromptResult,
            val tail: AgyTail = AgyTail(null),
            val stop: AgyStop? = null,
            val proof: AgyProof = AgyProof(),
            val handedOff: Boolean = false,
            val expected: AgyEnd,
        )

        val safetyBare = "\n$AGY_CONTENT_SAFETY_ERROR.\n"
        val outputBare = "$AGY_EXECUTOR_ERROR generating and executing: A response attempt was discarded because its combined reasoning and output exceeded the output token limit\nOutput retries exhausted after 4 attempts"
        val budgetBare = "$AGY_EXECUTOR_ERROR generating and executing: serializing trajectory: no messages fit within the context token budget"
        val genericBare = "$AGY_EXECUTOR_ERROR unexpected transport reset"

        val cases = listOf(
            Case("plain end_turn", endTurn, expected = AgyEnd(Kind.COMPLETE)),
            Case("explicit max_tokens", AcpPromptResult("max_tokens", null), expected = AgyEnd(Kind.MAX_TOKENS)),
            Case("explicit length", AcpPromptResult("length", null), expected = AgyEnd(Kind.MAX_TOKENS)),
            Case("explicit max_turn_requests", AcpPromptResult("max_turn_requests", null), expected = AgyEnd(Kind.STEP_LIMIT)),
            Case("explicit content_filter", AcpPromptResult("content_filter", null), expected = AgyEnd(Kind.CONTENT_FILTER)),
            Case("explicit refusal", AcpPromptResult("refusal", null), expected = AgyEnd(Kind.CONTENT_FILTER)),
            Case("explicit safety", AcpPromptResult("SAFETY", null), expected = AgyEnd(Kind.CONTENT_FILTER)),
            Case("explicit prohibited_content", AcpPromptResult("PROHIBITED_CONTENT", null), expected = AgyEnd(Kind.CONTENT_FILTER)),
            Case("explicit cancelled", AcpPromptResult("cancelled", null), expected = AgyEnd(Kind.CANCELLED)),
            Case("explicit incomplete", AcpPromptResult("incomplete", null), expected = AgyEnd(Kind.INCOMPLETE)),
            Case("unknown explicit stopReason", AcpPromptResult("mystery_reason", null), expected = AgyEnd(Kind.INCOMPLETE)),
            Case("implicit end_turn is incomplete", endTurn.copy(hasExplicitStopReason = false), expected = AgyEnd(Kind.INCOMPLETE)),
            Case("handoffUncertain is incomplete", endTurn.copy(handoffUncertain = true), expected = AgyEnd(Kind.INCOMPLETE)),
            Case("bare safety", endTurn, tail = AgyTail(safetyBare), expected = AgyEnd(Kind.CONTENT_FILTER)),
            Case("bare output limit", endTurn, tail = AgyTail(outputBare), expected = AgyEnd(Kind.OUTPUT_LIMIT)),
            Case("bare input budget", endTurn, tail = AgyTail(budgetBare), expected = AgyEnd(Kind.INPUT_BUDGET)),
            Case("bare generic executor error", endTurn, tail = AgyTail(genericBare), expected = AgyEnd(Kind.INTERNAL_ERROR)),
            Case("stop safety without bare", endTurn, stop = AgyStop("ERROR", AgyCause.FILTER), expected = AgyEnd(Kind.CONTENT_FILTER)),
            Case("stop output without bare", endTurn, stop = AgyStop("ERROR", AgyCause.OUTPUT), expected = AgyEnd(Kind.OUTPUT_LIMIT)),
            Case("stop input without bare", endTurn, stop = AgyStop("ERROR", AgyCause.INPUT), expected = AgyEnd(Kind.INPUT_BUDGET)),
            Case("stop generic without bare", endTurn, stop = AgyStop("ERROR", AgyCause.OTHER), expected = AgyEnd(Kind.INTERNAL_ERROR)),
            Case("disk safety without bare", endTurn, proof = AgyProof(terminal = AgyCause.FILTER), expected = AgyEnd(Kind.CONTENT_FILTER)),
            Case("disk output without bare", endTurn, proof = AgyProof(terminal = AgyCause.OUTPUT), expected = AgyEnd(Kind.OUTPUT_LIMIT)),
            Case("disk input without bare", endTurn, proof = AgyProof(terminal = AgyCause.INPUT), expected = AgyEnd(Kind.INPUT_BUDGET)),
            Case("disk other without bare", endTurn, proof = AgyProof(terminal = AgyCause.OTHER), expected = AgyEnd(Kind.INTERNAL_ERROR)),
            Case("stop NO_TOOL_CALL has no failure", endTurn, stop = AgyStop("NO_TOOL_CALL", null), expected = AgyEnd(Kind.COMPLETE)),
            // Source conflict priority
            Case(
                "cancelled overrides content_filter, stop, disk, and bare",
                AcpPromptResult("cancelled", null),
                tail = AgyTail(budgetBare),
                stop = AgyStop("ERROR", AgyCause.FILTER),
                proof = AgyProof(terminal = AgyCause.OUTPUT),
                expected = AgyEnd(Kind.CANCELLED),
            ),
            Case(
                "explicit ACP content_filter overrides stop input and disk output",
                AcpPromptResult("content_filter", null),
                tail = AgyTail(budgetBare),
                stop = AgyStop("ERROR", AgyCause.INPUT),
                proof = AgyProof(terminal = AgyCause.OUTPUT),
                expected = AgyEnd(Kind.CONTENT_FILTER),
            ),
            Case(
                "specific stop failure overrides specific disk failure",
                endTurn,
                stop = AgyStop("ERROR", AgyCause.FILTER),
                proof = AgyProof(terminal = AgyCause.OUTPUT),
                expected = AgyEnd(Kind.CONTENT_FILTER),
            ),
            Case(
                "specific disk failure overrides generic stop failure",
                endTurn,
                stop = AgyStop("ERROR", AgyCause.OTHER),
                proof = AgyProof(terminal = AgyCause.OUTPUT),
                expected = AgyEnd(Kind.OUTPUT_LIMIT),
            ),
            Case(
                "unverified bare diagnostic refines generic stop failure",
                endTurn,
                tail = AgyTail(safetyBare),
                stop = AgyStop("ERROR", AgyCause.OTHER),
                expected = AgyEnd(Kind.CONTENT_FILTER),
            ),
            Case(
                "unverified bare diagnostic refines generic disk failure",
                endTurn,
                tail = AgyTail(outputBare),
                proof = AgyProof(terminal = AgyCause.OTHER),
                expected = AgyEnd(Kind.OUTPUT_LIMIT),
            ),
            // Verified quotes
            Case(
                "verified payload quote clears bare candidate and completes",
                endTurn,
                tail = AgyTail(safetyBare),
                proof = AgyProof(modelHash = CliPrompts.hash(safetyBare)),
                expected = AgyEnd(Kind.COMPLETE, verifiedQuote = true),
            ),
            Case(
                "verified quote matching stripped+candidate completes",
                endTurn,
                tail = AgyTail(genericBare, stripped = "\n\n"),
                proof = AgyProof(modelHash = CliPrompts.hash("\n\n$genericBare")),
                expected = AgyEnd(Kind.COMPLETE, verifiedQuote = true),
            ),
            Case(
                "verified quote does not override independent stop safety failure",
                endTurn,
                tail = AgyTail(budgetBare),
                stop = AgyStop("ERROR", AgyCause.FILTER),
                proof = AgyProof(modelHash = CliPrompts.hash(budgetBare)),
                expected = AgyEnd(Kind.CONTENT_FILTER, verifiedQuote = true),
            ),
            Case(
                "verified quote with generic stop does not let quoted bare refine generic stop",
                endTurn,
                tail = AgyTail(budgetBare),
                stop = AgyStop("ERROR", AgyCause.OTHER),
                proof = AgyProof(modelHash = CliPrompts.hash(budgetBare)),
                expected = AgyEnd(Kind.INTERNAL_ERROR, verifiedQuote = true),
            ),
            Case(
                "verified quote does not override explicit ACP content_filter",
                AcpPromptResult("safety", null),
                tail = AgyTail(safetyBare),
                proof = AgyProof(modelHash = CliPrompts.hash(safetyBare)),
                expected = AgyEnd(Kind.CONTENT_FILTER, verifiedQuote = true),
            ),
            Case(
                "NO_TOOL_CALL stop alone never verifies a bare quote",
                endTurn,
                tail = AgyTail(safetyBare),
                stop = AgyStop("NO_TOOL_CALL", null),
                expected = AgyEnd(Kind.CONTENT_FILTER, verifiedQuote = false),
            ),
            // Handed off tools
            Case(
                "handedOff ignores unverified generic OTHER bare diagnostic",
                endTurn,
                tail = AgyTail(genericBare),
                handedOff = true,
                expected = AgyEnd(Kind.COMPLETE),
            ),
            Case(
                "handedOff does NOT ignore specific bare safety, output, or budget failure",
                endTurn,
                tail = AgyTail(safetyBare),
                handedOff = true,
                expected = AgyEnd(Kind.CONTENT_FILTER),
            ),
            Case(
                "handedOff does NOT ignore specific bare output limit failure",
                endTurn,
                tail = AgyTail(outputBare),
                handedOff = true,
                expected = AgyEnd(Kind.OUTPUT_LIMIT),
            ),
            Case(
                "handedOff does NOT ignore specific bare input budget failure",
                endTurn,
                tail = AgyTail(budgetBare),
                handedOff = true,
                expected = AgyEnd(Kind.INPUT_BUDGET),
            ),
            Case(
                "handedOff does NOT ignore stop OTHER system failure",
                endTurn,
                stop = AgyStop("ERROR", AgyCause.OTHER),
                handedOff = true,
                expected = AgyEnd(Kind.INTERNAL_ERROR),
            ),
        )

        for (c in cases) {
            assertEquals(c.name, c.expected, decideAgyEnd(c.result, c.tail, c.stop, c.proof, c.handedOff))
        }
    }

    @Test
    fun stopCauseHandlesStructuredCodesOfficial167MessagesAndObjectErrorsWithoutFullJsonScan() {
        // Non-errors
        assertNull(stopCause(null, null))
        assertNull(stopCause(JsonNull, "NO_TOOL_CALL"))
        assertNull(stopCause(JsonPrimitive(""), "TERMINAL_CUSTOM_HOOK"))
        assertNull(stopCause(JsonPrimitive(""), "UNKNOWN_REASON"))

        // Reason ERROR without error field still fails as OTHER
        assertEquals(AgyCause.OTHER, stopCause(null, "ERROR"))
        assertEquals(AgyCause.OTHER, stopCause(JsonNull, "ERROR"))
        assertEquals(AgyCause.OTHER, stopCause(JsonPrimitive(""), "ERROR"))

        // Structured reason without error
        assertEquals(AgyCause.FILTER, stopCause(JsonPrimitive(""), "PROHIBITED_CONTENT"))
        assertEquals(AgyCause.FILTER, stopCause(null, "SAFETY"))
        assertEquals(AgyCause.INPUT, stopCause(null, "CONTEXT_BUDGET_EXCEEDED"))
        assertEquals(AgyCause.OUTPUT, stopCause(null, "MAX_TOKENS"))

        // Official agy 1.6.7 error strings
        assertEquals(
            AgyCause.FILTER,
            stopCause(
                JsonPrimitive("generating and executing: A response attempt was blocked by content safety filters\nOutput retries exhausted after 4 attempts"),
                "ERROR",
            ),
        )
        assertEquals(
            AgyCause.FILTER,
            stopCause(
                JsonPrimitive("generating and executing: A response attempt was blocked by content safety filters: PROHIBITED_CONTENT\nOutput retries exhausted after 4 attempts"),
                "ERROR",
            ),
        )
        assertEquals(
            AgyCause.OUTPUT,
            stopCause(
                JsonPrimitive("generating and executing: A response attempt was discarded because its combined reasoning and output exceeded the output token limit\nOutput retries exhausted after 4 attempts"),
                "ERROR",
            ),
        )
        assertEquals(
            AgyCause.INPUT,
            stopCause(
                JsonPrimitive("generating and executing: serializing trajectory: no messages fit within the context token budget"),
                "ERROR",
            ),
        )

        // Second line in error string must NOT classify
        assertEquals(
            AgyCause.OTHER,
            stopCause(
                JsonPrimitive("upstream gateway timeout\ngenerating and executing: A response attempt was blocked by content safety filters"),
                "ERROR",
            ),
        )

        // Object errors: structured string reason/code, message first line, numeric code/unknown field -> OTHER
        assertEquals(AgyCause.OTHER, stopCause(obj("""{"code":1}"""), "NO_TOOL_CALL"))
        assertEquals(AgyCause.OTHER, stopCause(obj("""{"code":1}"""), "ERROR"))
        assertEquals(
            AgyCause.OTHER,
            stopCause(obj("""{"detail":"blocked by content safety filters","extra":"CONTEXT_BUDGET_EXCEEDED"}"""), "ERROR"),
        )
        assertEquals(AgyCause.FILTER, stopCause(obj("""{"reason":"PROHIBITED_CONTENT"}"""), "ERROR"))
        assertEquals(AgyCause.FILTER, stopCause(obj("""{"code":"SAFETY"}"""), "ERROR"))
        assertEquals(AgyCause.INPUT, stopCause(obj("""{"code":"CONTEXT_BUDGET_EXCEEDED"}"""), "ERROR"))
        assertEquals(AgyCause.OUTPUT, stopCause(obj("""{"code":"MAX_TOKENS"}"""), "ERROR"))
        assertEquals(
            AgyCause.FILTER,
            stopCause(
                obj("""{"message":"generating and executing: A response attempt was blocked by content safety filters: PROHIBITED_CONTENT\nmore"}"""),
                "ERROR",
            ),
        )
        assertEquals(
            AgyCause.OTHER,
            stopCause(
                obj("""{"message":"generic error\nexceeded the output token limit"}"""),
                "ERROR",
            ),
        )
        // Array error counts as failure -> OTHER
        assertEquals(AgyCause.OTHER, stopCause(JsonArray(listOf(JsonPrimitive("blocked by content safety filters"))), null))
    }

    @Test
    fun bareAgyCauseOnlyInspectsFirstDiagnosticLineAndNeverMisclassifiesProse() {
        assertEquals(
            AgyCause.INPUT,
            bareAgyCause("  $AGY_EXECUTOR_ERROR generating and executing: serializing trajectory: no messages fit within the context token budget  "),
        )
        assertEquals(AgyCause.FILTER, bareAgyCause("\n$AGY_CONTENT_SAFETY_ERROR.\n"))
        assertEquals(
            AgyCause.FILTER,
            bareAgyCause("$AGY_EXECUTOR_ERROR generating and executing: A response attempt was blocked by content safety filters: PROHIBITED_CONTENT\nOutput retries exhausted"),
        )
        assertEquals(
            AgyCause.OUTPUT,
            bareAgyCause("$AGY_EXECUTOR_ERROR generating and executing: A response attempt was discarded because its combined reasoning and output exceeded the output token limit\nOutput retries exhausted"),
        )
        // Multi-line detail on line 2 must NOT trigger FILTER or OUTPUT
        assertEquals(
            AgyCause.OTHER,
            bareAgyCause("$AGY_EXECUTOR_ERROR generic failure\nA response attempt was blocked by content safety filters"),
        )
        assertEquals(
            AgyCause.OTHER,
            bareAgyCause("$AGY_EXECUTOR_ERROR generic failure\nexceeded the output token limit"),
        )
        assertFalse(
            "$AGY_EXECUTOR_ERROR generic failure\nexceeded the output token limit".isAgyOutputLimitError(),
        )
        // Prose mentioning error phrases never enters candidate state
        val prose = "本文讨论 blocked by content safety filters 与 exceeded the output token limit 与 $AGY_EXECUTOR_ERROR 现象。"
        assertFalse(prose.isAgyErrorCandidate())
        val head = AgyTextHead().apply { accept(prose) }
        assertEquals(AgyTextHead.State.PROSE, head.state)
    }

    @Test
    fun agyDeliveryDispatchesAgyEndBeforeStopReasonAndPreservesOfflineFallback() {
        val message = UIMessage.assistant("部分回答")

        // High-risk ordering: stopReason is already set to CONTENT_FILTER / MAX_TOKENS, agyEnd must still map to INTERNAL_ERROR!
        assertEquals(
            AgyDelivery.INTERNAL_ERROR,
            message.copy(stopReason = MessageStopReason.CONTENT_FILTER).agyDelivery(
                endTurn.copy(agyEnd = AgyEnd(Kind.CONTENT_FILTER)),
            ),
        )
        assertEquals(
            AgyDelivery.INTERNAL_ERROR,
            message.copy(stopReason = MessageStopReason.MAX_TOKENS).agyDelivery(
                endTurn.copy(agyEnd = AgyEnd(Kind.OUTPUT_LIMIT)),
            ),
        )
        assertEquals(
            AgyDelivery.INTERNAL_ERROR,
            message.copy(stopReason = MessageStopReason.INCOMPLETE).agyDelivery(
                endTurn.copy(agyEnd = AgyEnd(Kind.INPUT_BUDGET)),
            ),
        )
        assertEquals(
            AgyDelivery.INTERNAL_ERROR,
            message.copy(stopReason = MessageStopReason.INCOMPLETE).agyDelivery(
                endTurn.copy(agyEnd = AgyEnd(Kind.INTERNAL_ERROR)),
            ),
        )

        // Incomplete kinds
        for (kind in listOf(Kind.MAX_TOKENS, Kind.STEP_LIMIT, Kind.INCOMPLETE, Kind.CANCELLED)) {
            assertEquals(kind.name, AgyDelivery.INCOMPLETE, message.agyDelivery(endTurn.copy(agyEnd = AgyEnd(kind))))
        }

        // COMPLETE still requires stopReason == null, and does NOT scan full historical error strings
        assertEquals(
            AgyDelivery.INCOMPLETE,
            message.copy(stopReason = MessageStopReason.INCOMPLETE).agyDelivery(endTurn.copy(agyEnd = AgyEnd(Kind.COMPLETE))),
        )
        assertEquals(
            AgyDelivery.ANSWER,
            UIMessage.assistant("$AGY_EXECUTOR_ERROR verified literal quote").agyDelivery(
                endTurn.copy(agyEnd = AgyEnd(Kind.COMPLETE, verifiedQuote = true)),
            ),
        )

        // User stopped / handoffUncertain / explicit cancelled win over agyEnd
        assertEquals(
            AgyDelivery.INCOMPLETE,
            message.copy(stopped = UIMessage.Stopped(Uuid.random(), listOf(0))).agyDelivery(
                endTurn.copy(agyEnd = AgyEnd(Kind.CONTENT_FILTER)),
            ),
        )
        assertEquals(
            AgyDelivery.INCOMPLETE,
            message.agyDelivery(endTurn.copy(handoffUncertain = true, agyEnd = AgyEnd(Kind.CONTENT_FILTER))),
        )
        assertEquals(
            AgyDelivery.INCOMPLETE,
            message.agyDelivery(AcpPromptResult("cancelled", null, agyEnd = AgyEnd(Kind.CONTENT_FILTER))),
        )

        // Offline fallback (agyEnd == null) includes content safety marker
        val safetyMsg = UIMessage.assistant("\n$AGY_CONTENT_SAFETY_ERROR.\n")
        assertEquals(AgyDelivery.INTERNAL_ERROR, safetyMsg.agyDelivery(endTurn))
        assertEquals(AgyDelivery.ANSWER, safetyMsg.agyDelivery(endTurn, verifiedModelText = true))
        assertNull(safetyMsg.agyNotificationPreview())
        assertEquals(AGY_CONTENT_SAFETY_ERROR.take(50), safetyMsg.agyNotificationPreview(verifiedModelText = true))
    }

    @Test
    fun agyFailureStopReasonAndKindToStopReasonMapExhaustively() {
        // Kind.toStopReason()
        assertNull(Kind.COMPLETE.toStopReason())
        assertNull(Kind.CANCELLED.toStopReason())
        assertEquals(MessageStopReason.CONTENT_FILTER, Kind.CONTENT_FILTER.toStopReason())
        assertEquals(MessageStopReason.MAX_TOKENS, Kind.MAX_TOKENS.toStopReason())
        assertEquals(MessageStopReason.MAX_TOKENS, Kind.OUTPUT_LIMIT.toStopReason())
        assertEquals(MessageStopReason.STEP_LIMIT, Kind.STEP_LIMIT.toStopReason())
        assertEquals(MessageStopReason.INCOMPLETE, Kind.INTERNAL_ERROR.toStopReason())
        assertEquals(MessageStopReason.INCOMPLETE, Kind.INPUT_BUDGET.toStopReason())
        assertEquals(MessageStopReason.INCOMPLETE, Kind.INCOMPLETE.toStopReason())

        // Direct exception mapping
        assertEquals(MessageStopReason.CONTENT_FILTER, CliContentSafetyException().agyFailureStopReason())
        assertEquals(MessageStopReason.MAX_TOKENS, CliOutputTruncatedException().agyFailureStopReason())
        assertEquals(MessageStopReason.STEP_LIMIT, CliStepLimitException().agyFailureStopReason())
        assertNull(CliContextBudgetException().agyFailureStopReason())
        assertNull(CliSourceException("generic").agyFailureStopReason())
        assertNull(CancellationException("cancelled").agyFailureStopReason())

        // Outer-to-inner priority
        val outerSafetyInnerTrunc = CliContentSafetyException().apply { initCause(CliOutputTruncatedException()) }
        assertEquals(MessageStopReason.CONTENT_FILTER, outerSafetyInnerTrunc.agyFailureStopReason())

        // Depth limit: 7 wraps (8 total layers) found; 8 wraps (9th layer) stopped
        var chain7: Throwable = CliStepLimitException()
        repeat(7) { chain7 = RuntimeException("wrap-$it", chain7) }
        assertEquals(MessageStopReason.STEP_LIMIT, chain7.agyFailureStopReason())

        var chain8: Throwable = CliStepLimitException()
        repeat(8) { chain8 = RuntimeException("wrap-$it", chain8) }
        assertNull(chain8.agyFailureStopReason())
    }

    @Test
    fun cliResponseCheckEndReleasesVerifiedQuoteBeforeThrowingUpstreamFailureAndMapsAllExceptions() {
        fun chunk(text: String, messageId: String = "step-1") = buildJsonObject {
            put("sessionUpdate", "agent_message_chunk")
            put("messageId", messageId)
            put("content", buildJsonObject { put("type", "text"); put("text", text) })
        }

        // Verified quote + upstream Stop safety failure: releases exact quote FIRST, then throws CliContentSafetyException
        val quote = "$AGY_EXECUTOR_ERROR quoted literally"
        val emitted = mutableListOf<StreamChunk>()
        val resp = CliResponse(emitted::add)
        resp.update(chunk("Earlier", "step-1"))
        resp.update(chunk("\n\n$quote", "step-2"))
        assertEquals(AgyTail(quote, "\n\n"), resp.currentTail())
        val failure = runCatching {
            resp.checkEnd(
                result = endTurn,
                tools = false,
                answerHash = CliPrompts.hash("\n\n$quote"),
                stop = AgyStop("ERROR", AgyCause.FILTER),
            )
        }.exceptionOrNull()
        assertTrue("Expected CliContentSafetyException, got $failure", failure is CliContentSafetyException)
        assertEquals(1, emitted.count { it === StreamChunk.Reset })
        val afterReset = emitted.dropWhile { it !== StreamChunk.Reset }.drop(1)
            .filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertEquals("\n\n$quote", afterReset)

        // close() rejects subsequent updates
        resp.close()
        val countAfterClose = emitted.size
        resp.update(chunk("late", "step-3"))
        assertEquals(countAfterClose, emitted.size)

        // Bare budget -> CliContextBudgetException
        val budgetResp = CliResponse {}
        budgetResp.update(chunk("$AGY_EXECUTOR_ERROR generating and executing: serializing trajectory: no messages fit within the context token budget"))
        assertTrue(runCatching { budgetResp.checkEnd(endTurn, false) }.exceptionOrNull() is CliContextBudgetException)

        // Bare safety -> CliContentSafetyException
        val safetyResp = CliResponse {}
        safetyResp.update(chunk("\n$AGY_CONTENT_SAFETY_ERROR.\n"))
        assertTrue(runCatching { safetyResp.checkEnd(endTurn, false) }.exceptionOrNull() is CliContentSafetyException)

        // Empty max_tokens -> CliOutputTruncatedException; with prose -> returns AgyEnd(MAX_TOKENS)
        assertTrue(
            runCatching { CliResponse {}.checkEnd(AcpPromptResult("max_tokens", null), false) }.exceptionOrNull() is CliOutputTruncatedException,
        )
        val maxTokWithText = CliResponse {}
        maxTokWithText.update(chunk("partial prose"))
        assertEquals(AgyEnd(Kind.MAX_TOKENS), maxTokWithText.checkEnd(AcpPromptResult("max_tokens", null), false))

        // OUTPUT_LIMIT throws CliOutputTruncatedException even when earlier prose was emitted
        val outputLimitWithText = CliResponse {}
        outputLimitWithText.update(chunk("partial prose"))
        assertTrue(
            runCatching {
                outputLimitWithText.checkEnd(endTurn, false, stop = AgyStop("ERROR", AgyCause.OUTPUT))
            }.exceptionOrNull() is CliOutputTruncatedException,
        )

        // Empty max_turn_requests -> CliStepLimitException; with prose -> returns AgyEnd(STEP_LIMIT)
        assertTrue(
            runCatching { CliResponse {}.checkEnd(AcpPromptResult("max_turn_requests", null), false) }.exceptionOrNull() is CliStepLimitException,
        )
        val stepLimitWithText = CliResponse {}
        stepLimitWithText.update(chunk("step prose"))
        assertEquals(AgyEnd(Kind.STEP_LIMIT), stepLimitWithText.checkEnd(AcpPromptResult("max_turn_requests", null), false))
    }
}
