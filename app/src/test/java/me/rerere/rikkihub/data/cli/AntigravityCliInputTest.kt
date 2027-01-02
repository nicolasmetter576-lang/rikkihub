package me.rerere.rikkihub.data.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.ToolApprovalState
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.junit.Assert.*
import org.junit.Test

class AntigravityCliInputTest {
    private fun input(messages: List<UIMessage>, recent: Boolean = false) =
        AntigravityCliInput.prepare(messages, "s", emptyMap(), recent)

    private fun AntigravityCliInput.material() = Json.parseToJsonElement(
        blocks.single { it.str("type") == "resource" }.obj("resource")!!.str("text")!!
    ).jsonArray.map { it.jsonObject }

    @Test fun mixedHistoryDoesNotBlockTextFollowUp() {
        val history = UIMessage(role = MessageRole.USER, parts = listOf(
            UIMessagePart.Document("file:///missing.bin", "data.bin", "application/octet-stream"),
            UIMessagePart.Audio("file:///private/audio.wav"),
            UIMessagePart.Video("https://example.org/v.mp4?private=123"),
        ))
        val records = input(listOf(history, UIMessage.assistant("ok"), UIMessage.user("继续"))).material()
        val parts = records.first().arr("parts").map { it.jsonObject }
        assertEquals("data.bin", parts[0].str("document"))
        assertEquals("application/octet-stream", parts[0].str("mime"))
        assertEquals("audio.wav", parts[1].str("audio"))
        assertEquals("v.mp4", parts[2].str("video"))
        assertEquals("继续", records.last().arr("parts").single().jsonObject.str("text"))
    }

    @Test fun commandLikeHistoryAndInterleavedSystemAndImagesStayLiteralAndInPlace() {
        val original = "/compact\n!echo 你好 👒\n/plan\n\t\\\"尾"
        val messages = listOf(UIMessage.system("first"), UIMessage.system("second"),
            UIMessage.user(original), UIMessage.assistant("⚠ agent executor error: old"),
            UIMessage.system("/learn in place"),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(
                UIMessagePart.Tool("c", "draw", """{"name":"!"}""", output = listOf(
                    UIMessagePart.Image("data:image/png;base64,AQID"), UIMessagePart.Text("done")),
                    approvalState = ToolApprovalState.Approved))),
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("!again"),
                UIMessagePart.Image("data:image/jpeg;base64,BAUG"))))
        val encoded = input(messages)
        assertEquals("first\n\nsecond", encoded.system)
        val records = encoded.material()
        assertEquals(listOf("user", "assistant", "user", "assistant", "user"), records.map { it.str("role") })
        assertEquals(original, records.first().arr("parts").first().jsonObject.str("text"))
        assertEquals("true", records.last()["current"].toString())
        val tool = records[3].arr("parts").single().jsonObject
        assertEquals("c", tool.str("call"))
        assertEquals("1", tool.arr("results").first().jsonObject["image"].toString())
        assertFalse(tool.toString().contains("Approved"))
        assertEquals(listOf("AQID","BAUG"), encoded.blocks.mapNotNull { it.str("data") })
    }

    @Test fun responseKeepsDuplicateTextAndReasoningOrderButRejectsSilentAndIncompleteEnds() {
        val chunks = mutableListOf<StreamChunk>()
        val events = CliResponse(chunks::add)
        fun update(kind: String, text: String) = events.update(Json.parseToJsonElement(
            """{"sessionUpdate":"agent_${kind}_chunk","content":{"type":"text","text":"$text"}}"""
        ).jsonObject)
        update("thought", "think")
        update("message", "x")
        update("message", "x")
        update("thought", "more")
        update("message", "y")
        val end = AcpPromptResult("end_turn", null)
        events.checkEnd(end, false)
        assertEquals(listOf("x","x","y"), chunks.filterIsInstance<StreamChunk.TextDelta>().map { it.text })
        assertEquals(listOf("think","more"), chunks.filterIsInstance<StreamChunk.ReasoningDelta>().map { it.text })
        assertEquals(2, chunks.count { it is StreamChunk.TextEnd })
        assertTrue(runCatching { CliResponse {}.checkEnd(end, false) }.isFailure)
        assertTrue(runCatching { events.checkEnd(end.copy(hasExplicitStopReason = false), false) }.isFailure)
        update("message", "⚠ agent exec")
        update("message", "utor error: detail")
        events.checkEnd(end, false)
        val bare = CliResponse {}
        bare.update(Json.parseToJsonElement("""{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"⚠ agent exec"}}""").jsonObject)
        bare.update(Json.parseToJsonElement("""{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"utor error: detail"}}""").jsonObject)
        assertTrue(runCatching { bare.checkEnd(end, false) }.isFailure)
    }

    @Test fun responseResetsAcrossRetryStepsAndRejectsOutputLimitExecutorError() {
        val end = AcpPromptResult("end_turn", null)
        fun chunk(messageId: String, text: String, kind: String = "message") = Json.parseToJsonElement(
            """{"sessionUpdate":"agent_${kind}_chunk","messageId":"$messageId","content":{"type":"text","text":${Json.encodeToString(text)}}}"""
        ).jsonObject

        // 1. Midstream drop or MAX_TOKENS retry followed by clean recovery drops earlier attempt & leading retry newlines.
        val recoveredChunks = mutableListOf<StreamChunk>()
        val recovered = CliResponse(recoveredChunks::add)
        recovered.update(chunk("step-1", "HALF_DROP_1"))
        recovered.update(chunk("step-3", "\n\nFINAL_OK_AFTER_DROP"))
        recovered.checkEnd(end, false)
        assertTrue(recoveredChunks.any { it === StreamChunk.Reset })
        val afterReset = recoveredChunks.dropWhile { it !== StreamChunk.Reset }.drop(1)
            .filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertEquals("FINAL_OK_AFTER_DROP", afterReset)

        // 2. Exhausted MAX_TOKENS retries ending in multi-line executor error step throws CliOutputTruncatedException without emitting raw error.
        val truncatedChunks = mutableListOf<StreamChunk>()
        val truncated = CliResponse(truncatedChunks::add)
        truncated.update(chunk("step-1", "HALF_MAXTOK"))
        truncated.update(chunk("step-3", "\n\nHALF_MAXTOK"))
        truncated.update(
            chunk(
                "step-10",
                "\n⚠ agent executor error: generating and executing: A response attempt was discarded because its combined reasoning and output exceeded the output token limit\nOutput retries exhausted after 4 attempts\n",
            ),
        )
        val failure = runCatching { truncated.checkEnd(end, false) }.exceptionOrNull()
        assertTrue("Expected CliOutputTruncatedException, got $failure", failure is CliOutputTruncatedException)
        assertTrue(truncatedChunks.filterIsInstance<StreamChunk.TextDelta>().none { "agent executor error" in it.text })

        // 3. Short warning symbol that is not an executor error flushes cleanly on end_turn.
        val shortChunks = mutableListOf<StreamChunk>()
        val shortReply = CliResponse(shortChunks::add)
        shortReply.update(chunk("step-1", "⚠"))
        shortReply.checkEnd(end, false)
        assertEquals("⚠", shortChunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })

        // 4. Legitimate model quote verified by answerHash flushes and succeeds.
        val quotedText = "⚠ agent executor error: quoted literally"
        val quoteChunks = mutableListOf<StreamChunk>()
        val quoteReply = CliResponse(quoteChunks::add)
        quoteReply.update(chunk("step-1", quotedText))
        quoteReply.checkEnd(end, false, answerHash = CliPrompts.hash(quotedText))
        assertEquals(quotedText, quoteChunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
    }

    @Test fun singleInvalidImageNeverProducesAPartialPrompt() {
        val message = UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Text("keep"),
            UIMessagePart.Image("data:image/png;base64,AQID"), UIMessagePart.Image("data:image/png;base64,!!")))
        assertTrue(runCatching { input(listOf(message)) }.exceptionOrNull() is CliImageException)
        assertEquals(3, message.parts.size)
    }

    @Test fun byteLimitIncludesEscapingAndOnlyExplicitRetrySlidesWholeTurns() {
        val messages = listOf(UIMessage.system("keep"), UIMessage.user("旧".repeat(64_000)), UIMessage.assistant("答"),
            UIMessage.user("near"), UIMessage.assistant("near reply"), UIMessage.user("new"))
        val expectedTexts = listOf("旧".repeat(64_000), "答", "near", "near reply", "new")
        val prepared = input(messages)
        assertTrue(prepared.bytes > 192000)
        assertEquals("keep", prepared.system)
        assertEquals(expectedTexts, prepared.material().map { it.arr("parts").single().jsonObject.str("text") })
        val retry = input(messages, true)
        assertEquals("keep", retry.system)
        assertEquals(expectedTexts, retry.material().map { it.arr("parts").single().jsonObject.str("text") })
        assertEquals(6, messages.size)
        val escaped = input(listOf(UIMessage.user("\"".repeat(60_000))), true)
        assertTrue(escaped.bytes > 120000)
        assertEquals("\"".repeat(60_000), escaped.material().single().arr("parts").single().jsonObject.str("text"))
    }

    private fun acpChunk(text: String, messageId: String? = null, kind: String = "message") =
        Json.parseToJsonElement(buildString {
            append("""{"sessionUpdate":"agent_${kind}_chunk",""")
            if (messageId != null) append(""""messageId":${Json.encodeToString(messageId)},""")
            append(""""content":{"type":"text","text":${Json.encodeToString(text)}}}""")
        }).jsonObject

    private fun assertBalancedParts(chunks: List<StreamChunk>) {
        var openText: String? = null
        var openReasoning: String? = null
        for (chunk in chunks) {
            when (chunk) {
                is StreamChunk.TextStart -> {
                    assertNull("TextStart while text open: $chunks", openText)
                    assertNull("TextStart while reasoning open: $chunks", openReasoning)
                    openText = chunk.id
                }
                is StreamChunk.TextDelta -> assertEquals("TextDelta without matching TextStart", openText, chunk.id)
                is StreamChunk.TextEnd -> {
                    assertEquals("TextEnd mismatch", openText, chunk.id)
                    openText = null
                }
                is StreamChunk.ReasoningStart -> {
                    assertNull("ReasoningStart while text open: $chunks", openText)
                    assertNull("ReasoningStart while reasoning open: $chunks", openReasoning)
                    openReasoning = chunk.id
                }
                is StreamChunk.ReasoningDelta -> assertEquals("ReasoningDelta without matching Start", openReasoning, chunk.id)
                is StreamChunk.ReasoningEnd -> {
                    assertEquals("ReasoningEnd mismatch", openReasoning, chunk.id)
                    openReasoning = null
                }
                else -> Unit
            }
        }
        assertNull("Unclosed text part: $chunks", openText)
        assertNull("Unclosed reasoning part: $chunks", openReasoning)
    }

    @Test fun agyReplyContentSafetyAndPrefixHelpersCoverAllThreeMarkers() {
        assertTrue(AGY_CONTENT_SAFETY_ERROR.isAgyContentSafetyError())
        assertTrue("  \n$AGY_CONTENT_SAFETY_ERROR.\n\t ".isAgyContentSafetyError())
        assertFalse("$AGY_CONTENT_SAFETY_ERROR..".isAgyContentSafetyError())
        assertFalse("$AGY_CONTENT_SAFETY_ERROR .".isAgyContentSafetyError())
        assertFalse("$AGY_CONTENT_SAFETY_ERROR because policy".isAgyContentSafetyError())
        assertFalse("$AGY_CONTENT_SAFETY_ERROR.\n正常正文".isAgyContentSafetyError())
        assertFalse("正文\n$AGY_CONTENT_SAFETY_ERROR.".isAgyContentSafetyError())

        for (marker in AGY_ERROR_MARKERS) {
            for (len in 1 until marker.length) {
                val prefix = marker.take(len)
                assertEquals("marker=$marker len=$len", prefix, ("prefix\n$prefix").endingAgyErrorPrefix())
            }
            assertEquals("complete marker must not be proper prefix: $marker", "", ("prefix\n$marker").endingAgyErrorPrefix())
        }
    }

    @Test fun characterByCharacterMarkersDivergeImmediatelyAndFlushSingleWarningOnEveryBoundary() {
        val end = AcpPromptResult("end_turn", null)

        // Normal warning diverges on first frame and emits immediately in the same update.
        val firstFrameChunks = mutableListOf<StreamChunk>()
        val firstFrame = CliResponse(firstFrameChunks::add)
        firstFrame.update(acpChunk("⚠ 注意", "step-1"))
        assertEquals("⚠ 注意", firstFrameChunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        firstFrame.checkEnd(end, false)
        assertBalancedParts(firstFrameChunks)

        // Retry frame normal warning also diverges immediately with Reset.
        val retryNoticeChunks = mutableListOf<StreamChunk>()
        val retryNotice = CliResponse(retryNoticeChunks::add)
        retryNotice.update(acpChunk("A", "step-1"))
        retryNotice.update(acpChunk("\n\n⚠ 注意：正文", "step-2"))
        assertEquals(1, retryNoticeChunks.count { it === StreamChunk.Reset })
        val retryAfterReset = retryNoticeChunks.dropWhile { it !== StreamChunk.Reset }.drop(1)
            .filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertEquals("⚠ 注意：正文", retryAfterReset)
        retryNotice.checkEnd(end, false)
        assertBalancedParts(retryNoticeChunks)

        // Every strict prefix of all 3 markers: diverging char flushes immediately; stopping at prefix flushes on end/switch/abort.
        for (marker in AGY_ERROR_MARKERS) {
            // 1. Char-by-char full marker stays silent until checkEnd rejects it.
            val silentChunks = mutableListOf<StreamChunk>()
            val silent = CliResponse(silentChunks::add)
            for (ch in marker) {
                silent.update(acpChunk(ch.toString(), "step-1"))
                assertTrue("marker=$marker leaked while buffering", silentChunks.isEmpty())
            }
            val rejected = runCatching { silent.checkEnd(end, false) }.exceptionOrNull()
            assertTrue("marker=$marker should fail unverified, got $rejected", rejected is CliSourceException)
            if (marker == AGY_CONTENT_SAFETY_ERROR) {
                assertEquals("回复受到内容安全限制", rejected?.message)
            }
            assertTrue(silentChunks.isEmpty())

            // 2. Diverging at every split position 1..marker.length-1 flushes in that exact update.
            for (split in 1 until marker.length) {
                val divChunks = mutableListOf<StreamChunk>()
                val div = CliResponse(divChunks::add)
                val prefix = marker.take(split)
                for (ch in prefix) div.update(acpChunk(ch.toString(), "step-1"))
                assertTrue("marker=$marker split=$split should stay buffered", divChunks.isEmpty())
                div.update(acpChunk("!", "step-1"))
                assertEquals(
                    "marker=$marker split=$split should flush immediately on divergence",
                    "$prefix!",
                    divChunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text },
                )
                div.checkEnd(end, false)
                assertBalancedParts(divChunks)
            }

            // 3. Stopping at strict prefix recovers on checkEnd, segment switch, and abortAndFlushPending.
            val partial = marker.take(minOf(6, marker.length - 1))
            val onEndChunks = mutableListOf<StreamChunk>()
            val onEnd = CliResponse(onEndChunks::add)
            onEnd.update(acpChunk(partial, "step-1"))
            assertTrue(onEndChunks.isEmpty())
            onEnd.checkEnd(end, false)
            assertEquals(partial, onEndChunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
            assertBalancedParts(onEndChunks)

            val onSwitchChunks = mutableListOf<StreamChunk>()
            val onSwitch = CliResponse(onSwitchChunks::add)
            onSwitch.update(acpChunk(partial, "step-1"))
            onSwitch.update(acpChunk("\n\nNEXT", "step-2"))
            onSwitch.checkEnd(end, false)
            assertEquals(1, onSwitchChunks.count { it === StreamChunk.Reset })
            val beforeReset = onSwitchChunks.takeWhile { it !== StreamChunk.Reset }
                .filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
            val afterReset = onSwitchChunks.dropWhile { it !== StreamChunk.Reset }.drop(1)
                .filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
            assertEquals(partial, beforeReset)
            assertEquals("NEXT", afterReset)
            assertBalancedParts(onSwitchChunks)

            val onAbortChunks = mutableListOf<StreamChunk>()
            val onAbort = CliResponse(onAbortChunks::add)
            onAbort.update(acpChunk(partial, "step-1"))
            onAbort.abortAndFlushPending()
            assertEquals(partial, onAbortChunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
            assertBalancedParts(onAbortChunks)
        }

        // Content safety marker followed by extra text on same line or next line becomes prose immediately.
        for (suffix in listOf(" because of extra text", ".\n第二行正文", "..")) {
            val chunks = mutableListOf<StreamChunk>()
            val resp = CliResponse(chunks::add)
            resp.update(acpChunk(AGY_CONTENT_SAFETY_ERROR, "step-1"))
            assertTrue(chunks.isEmpty())
            resp.update(acpChunk(suffix, "step-1"))
            assertEquals(
                AGY_CONTENT_SAFETY_ERROR + suffix,
                chunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text },
            )
            resp.checkEnd(end, false)
            assertBalancedParts(chunks)
        }
    }

    @Test fun retryNewlineStrippingWorksAcrossChunksAndPreservesFirstSegmentAndExtraBlankLines() {
        val end = AcpPromptResult("end_turn", null)

        // First segment never strips leading \n\n.
        val firstChunks = mutableListOf<StreamChunk>()
        val first = CliResponse(firstChunks::add)
        first.update(acpChunk("\n\n  First", "step-1"))
        first.checkEnd(end, false)
        assertEquals("\n\n  First", firstChunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })

        // Retry segment strips at most 2 \n across chunks, thoughts do not consume separator budget, extra \n and indent preserved.
        val retryChunks = mutableListOf<StreamChunk>()
        val retry = CliResponse(retryChunks::add)
        retry.update(acpChunk("A", "step-1"))
        retry.update(acpChunk("\n", "step-2"))
        retry.update(acpChunk("retrying", "step-2", kind = "thought"))
        retry.update(acpChunk("\n\n  B", "step-2"))
        retry.checkEnd(end, false)
        assertEquals(1, retryChunks.count { it === StreamChunk.Reset })
        val after = retryChunks.dropWhile { it !== StreamChunk.Reset }.drop(1)
        assertEquals("\n  B", after.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        assertEquals(listOf("retrying"), after.filterIsInstance<StreamChunk.ReasoningDelta>().map { it.text })
        assertBalancedParts(retryChunks)

        // Retry segment without leading \n does not strip \r or spaces.
        val crChunks = mutableListOf<StreamChunk>()
        val cr = CliResponse(crChunks::add)
        cr.update(acpChunk("A", "step-1"))
        cr.update(acpChunk("\r\n\nB", "step-2"))
        cr.checkEnd(end, false)
        val crAfter = crChunks.dropWhile { it !== StreamChunk.Reset }.drop(1)
            .filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertEquals("\r\n\nB", crAfter)
        assertBalancedParts(crChunks)
    }

    @Test fun emptyOrThoughtOnlySegmentsBeforeFailureNeverEmitSpuriousResetOrErasePreviousBody() {
        val end = AcpPromptResult("end_turn", null)

        // A -> empty -> content safety error: no Reset, A preserved, throws safety CliSourceException.
        val emptyBeforeSafetyChunks = mutableListOf<StreamChunk>()
        val emptyBeforeSafety = CliResponse(emptyBeforeSafetyChunks::add)
        emptyBeforeSafety.update(acpChunk("BodyA", "step-1"))
        emptyBeforeSafety.update(acpChunk("", "step-2"))
        emptyBeforeSafety.update(acpChunk("\n\n$AGY_CONTENT_SAFETY_ERROR.\n", "step-3"))
        val safetyFailure = runCatching { emptyBeforeSafety.checkEnd(end, false) }.exceptionOrNull()
        assertTrue(safetyFailure is CliSourceException)
        assertEquals("回复受到内容安全限制", safetyFailure?.message)
        assertEquals(0, emptyBeforeSafetyChunks.count { it === StreamChunk.Reset })
        assertEquals("BodyA", emptyBeforeSafetyChunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        assertBalancedParts(emptyBeforeSafetyChunks)

        // A -> empty -> executor error: no Reset, A preserved.
        val emptyBeforeExecChunks = mutableListOf<StreamChunk>()
        val emptyBeforeExec = CliResponse(emptyBeforeExecChunks::add)
        emptyBeforeExec.update(acpChunk("BodyA", "step-1"))
        emptyBeforeExec.update(acpChunk("   \n", "step-2"))
        emptyBeforeExec.update(acpChunk("\n\n$AGY_EXECUTOR_ERROR generic fail", "step-3"))
        assertTrue(runCatching { emptyBeforeExec.checkEnd(end, false) }.exceptionOrNull() is CliSourceException)
        assertEquals(0, emptyBeforeExecChunks.count { it === StreamChunk.Reset })
        assertEquals("BodyA", emptyBeforeExecChunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        assertBalancedParts(emptyBeforeExecChunks)

        // A -> thought-only retry -> content safety error: no Reset, thought not leaked onto A.
        val thoughtBeforeSafetyChunks = mutableListOf<StreamChunk>()
        val thoughtBeforeSafety = CliResponse(thoughtBeforeSafetyChunks::add)
        thoughtBeforeSafety.update(acpChunk("BodyA", "step-1"))
        thoughtBeforeSafety.update(acpChunk("hidden retry thought", "step-2", kind = "thought"))
        thoughtBeforeSafety.update(acpChunk("\n\n$AGY_CONTENT_SAFETY_ERROR.", "step-3"))
        val thoughtSafetyErr = runCatching { thoughtBeforeSafety.checkEnd(end, false) }.exceptionOrNull()
        assertTrue(thoughtSafetyErr is CliSourceException)
        assertEquals("回复受到内容安全限制", thoughtSafetyErr?.message)
        assertEquals(0, thoughtBeforeSafetyChunks.count { it === StreamChunk.Reset })
        assertTrue(thoughtBeforeSafetyChunks.filterIsInstance<StreamChunk.ReasoningDelta>().isEmpty())
        assertEquals("BodyA", thoughtBeforeSafetyChunks.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        assertBalancedParts(thoughtBeforeSafetyChunks)
    }

    @Test fun toolOnlyRetrySegmentEmitsResetBeforeToolHandoffAndMixedNullIdsAndSurrogatePairsWork() {
        val end = AcpPromptResult("end_turn", null)

        // A -> new segment with no text (only whitespace) + verified tool batch -> triggers Reset before tool handoff.
        val toolChunks = mutableListOf<StreamChunk>()
        val toolResp = CliResponse(toolChunks::add)
        toolResp.update(acpChunk("DraftA", "step-1"))
        toolResp.update(acpChunk("   \n", "step-2"))
        toolResp.checkEnd(end, tools = true)
        assertEquals(1, toolChunks.count { it === StreamChunk.Reset })
        assertEquals("DraftA", toolChunks.takeWhile { it !== StreamChunk.Reset }
            .filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        assertTrue(toolChunks.dropWhile { it !== StreamChunk.Reset }.drop(1).isEmpty())
        assertBalancedParts(toolChunks)

        // Mixed null / empty / bound / reappearing messageIds.
        val idChunks = mutableListOf<StreamChunk>()
        val idResp = CliResponse(idChunks::add)
        idResp.update(acpChunk("1", messageId = null))
        idResp.update(acpChunk("2", messageId = "step-1")) // binds anonymous segment without reset
        idResp.update(acpChunk("3", messageId = null))     // inherits step-1
        idResp.update(acpChunk("4", messageId = ""))       // empty inherits step-1
        idResp.update(acpChunk("\n\nB", messageId = "step-2"))
        idResp.update(acpChunk("\n\nC", messageId = "step-1")) // reappearing ID starts new segment
        idResp.checkEnd(end, false)
        assertEquals(2, idChunks.count { it === StreamChunk.Reset })
        val segments = mutableListOf<String>()
        val current = StringBuilder()
        for (chunk in idChunks) {
            when (chunk) {
                is StreamChunk.TextDelta -> current.append(chunk.text)
                StreamChunk.Reset -> {
                    segments += current.toString()
                    current.clear()
                }
                else -> Unit
            }
        }
        segments += current.toString()
        assertEquals(listOf("1234", "B", "C"), segments)
        assertBalancedParts(idChunks)

        // Cross-chunk UTF-16 surrogate pair visibility: visible pair triggers Reset only when low surrogate arrives.
        val visiblePairChunks = mutableListOf<StreamChunk>()
        val visiblePair = CliResponse(visiblePairChunks::add)
        visiblePair.update(acpChunk("Old", "step-1"))
        visiblePair.update(acpChunk("\n\n\u200B\uD842", "step-2")) // ZWSP + high surrogate of "𠮷"
        assertEquals(0, visiblePairChunks.count { it === StreamChunk.Reset })
        visiblePair.update(acpChunk("\uDFB7", "step-2")) // low surrogate completes "𠮷"
        assertEquals(1, visiblePairChunks.count { it === StreamChunk.Reset })
        visiblePair.checkEnd(end, false)
        val pairText = visiblePairChunks.dropWhile { it !== StreamChunk.Reset }.drop(1)
            .filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text }
        assertEquals("\u200B𠮷", pairText)
        assertBalancedParts(visiblePairChunks)

        // Cross-chunk invisible surrogate pair (U+E0100 tag char) must never trigger Reset or count as visible.
        val invisiblePairChunks = mutableListOf<StreamChunk>()
        val invisiblePair = CliResponse(invisiblePairChunks::add)
        invisiblePair.update(acpChunk("Old", "step-1"))
        invisiblePair.update(acpChunk("\n\n\uDB40", "step-2"))
        invisiblePair.update(acpChunk("\uDD00", "step-2"))
        assertEquals(0, invisiblePairChunks.count { it === StreamChunk.Reset })
        assertTrue(runCatching { invisiblePair.checkEnd(end, false) }.exceptionOrNull() is CliSourceException)
        assertEquals(0, invisiblePairChunks.count { it === StreamChunk.Reset })
        assertBalancedParts(invisiblePairChunks)
    }

    @Test fun fullLengthVerifiedQuotesReleaseLosslesslyWithInterleavedThoughtsAndRejectPartialOrTrimmedHashes() {
        val end = AcpPromptResult("end_turn", null)

        for (targetLen in listOf(4095, 4096, 4097, 8193)) {
            val prefix = "$AGY_EXECUTOR_ERROR   缩进与emoji😀\n  第二行\n"
            val filler = buildString {
                while (prefix.length + length < targetLen - 2) append("字a\n ")
            }
            val quote = (prefix + filler).take(targetLen - 2) + "  " // trailing spaces must stay exact
            assertEquals(targetLen, quote.length)

            // 1. Exact hash on retry segment with interleaved thoughts releases full text byte-for-byte.
            val exactChunks = mutableListOf<StreamChunk>()
            val exact = CliResponse(exactChunks::add)
            exact.update(acpChunk("Earlier", "step-1"))
            exact.update(acpChunk("\n\n", "step-2"))
            exact.update(acpChunk("thought-0", "step-2", kind = "thought"))
            val mid = quote.length / 2
            exact.update(acpChunk(quote.substring(0, mid), "step-2"))
            exact.update(acpChunk("thought-mid", "step-2", kind = "thought"))
            exact.update(acpChunk(quote.substring(mid), "step-2"))
            exact.update(acpChunk("thought-end", "step-2", kind = "thought"))
            exact.checkEnd(end, false, answerHash = CliPrompts.hash(quote))
            assertEquals(1, exactChunks.count { it === StreamChunk.Reset })
            val after = exactChunks.dropWhile { it !== StreamChunk.Reset }.drop(1)
            assertEquals(quote, after.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
            assertEquals(
                listOf("thought-0", "thought-mid", "thought-end"),
                after.filterIsInstance<StreamChunk.ReasoningDelta>().map { it.text },
            )
            assertBalancedParts(exactChunks)

            // 2. Hash matching original string including stripped "\n\n" restores those leading newlines too.
            val original = "\n\n$quote"
            val origChunks = mutableListOf<StreamChunk>()
            val orig = CliResponse(origChunks::add)
            orig.update(acpChunk("Earlier", "step-1"))
            orig.update(acpChunk(original, "step-2"))
            orig.checkEnd(end, false, answerHash = CliPrompts.hash(original))
            assertEquals(1, origChunks.count { it === StreamChunk.Reset })
            assertEquals(
                original,
                origChunks.dropWhile { it !== StreamChunk.Reset }.drop(1)
                    .filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text },
            )
            assertBalancedParts(origChunks)

            // 3. Hash matching only first 4096 chars (when targetLen > 4096) or trimEnd() MUST be rejected.
            if (targetLen > 4096) {
                val truncChunks = mutableListOf<StreamChunk>()
                val trunc = CliResponse(truncChunks::add)
                trunc.update(acpChunk(quote, "step-1"))
                assertTrue(
                    "4096-prefix hash must be rejected for len=$targetLen",
                    runCatching { trunc.checkEnd(end, false, answerHash = CliPrompts.hash(quote.take(4096))) }.isFailure,
                )
                assertTrue(truncChunks.isEmpty())
            }
            val trimChunks = mutableListOf<StreamChunk>()
            val trim = CliResponse(trimChunks::add)
            trim.update(acpChunk(quote, "step-1"))
            assertTrue(
                "trimEnd hash must be rejected for len=$targetLen",
                runCatching { trim.checkEnd(end, false, answerHash = CliPrompts.hash(quote.trimEnd())) }.isFailure,
            )
            assertTrue(trimChunks.isEmpty())
        }
    }

    @Test fun cliResponseCheckEndReturnsAgyEndAndMapsTypedExceptions() {
        val end = AcpPromptResult("end_turn", null)

        val okResp = CliResponse {}
        okResp.update(acpChunk("正常回答", "step-1"))
        assertEquals(AcpPromptResult.AgyEnd(AcpPromptResult.AgyEnd.Kind.COMPLETE), okResp.checkEnd(end, false))

        val safetyResp = CliResponse {}
        safetyResp.update(acpChunk("\n$AGY_CONTENT_SAFETY_ERROR.\n", "step-1"))
        assertTrue(runCatching { safetyResp.checkEnd(end, false) }.exceptionOrNull() is CliContentSafetyException)

        val budgetResp = CliResponse {}
        budgetResp.update(acpChunk("$AGY_EXECUTOR_ERROR generating and executing: serializing trajectory: no messages fit within the context token budget", "step-1"))
        assertTrue(runCatching { budgetResp.checkEnd(end, false) }.exceptionOrNull() is CliContextBudgetException)

        val stepResp = CliResponse {}
        assertTrue(runCatching { stepResp.checkEnd(AcpPromptResult("max_turn_requests", null), false) }.exceptionOrNull() is CliStepLimitException)
    }

    @Test fun abortAndFlushPendingReleasesFullVerifiedQuoteIdempotentlyAndDropsUnverifiedCandidate() {
        val targetLen = 8193
        val prefix = "$AGY_EXECUTOR_ERROR   缩进\n第二行\n"
        val filler = buildString {
            while (prefix.length + length < targetLen - 2) append("字b\n ")
        }
        val quote = (prefix + filler).take(targetLen - 2) + "  "
        assertEquals(targetLen, quote.length)

        // 1. Verified 8193-char quote on retry segment flushes completely on abortAndFlushPending(answerHash) and is idempotent.
        val chunks = mutableListOf<StreamChunk>()
        val resp = CliResponse(chunks::add)
        resp.update(acpChunk("Earlier", "step-1"))
        resp.update(acpChunk("\n\n", "step-2"))
        resp.update(acpChunk("thought-before", "step-2", kind = "thought"))
        resp.update(acpChunk(quote.substring(0, 4000), "step-2"))
        resp.update(acpChunk("thought-mid", "step-2", kind = "thought"))
        resp.update(acpChunk(quote.substring(4000), "step-2"))
        val hash = CliPrompts.hash(quote)
        resp.abortAndFlushPending(hash)
        val countAfterFirstAbort = chunks.size

        // Repeated abortAndFlushPending must emit nothing.
        resp.abortAndFlushPending(hash)
        assertEquals(countAfterFirstAbort, chunks.size)

        assertEquals(1, chunks.count { it === StreamChunk.Reset })
        assertTrue(chunks.none { it is StreamChunk.Finish || it is StreamChunk.ToolCallStart })
        val after = chunks.dropWhile { it !== StreamChunk.Reset }.drop(1)
        assertEquals(quote, after.filterIsInstance<StreamChunk.TextDelta>().joinToString("") { it.text })
        assertEquals(
            listOf("thought-before", "thought-mid"),
            after.filterIsInstance<StreamChunk.ReasoningDelta>().map { it.text },
        )
        assertBalancedParts(chunks)

        // 2. Unverified candidate (null or wrong hash) is dropped cleanly on abortAndFlushPending.
        val unverifiedChunks = mutableListOf<StreamChunk>()
        val unverified = CliResponse(unverifiedChunks::add)
        unverified.update(acpChunk(quote, "step-1"))
        unverified.abortAndFlushPending(CliPrompts.hash("wrong"))
        assertTrue(unverifiedChunks.isEmpty())
    }

    @Test fun restoreStrippedPreservesExactInterleavedThoughtOrderAndNeverSplitsSurrogatePairs() {
        val end = AcpPromptResult("end_turn", null)
        val quote = "$AGY_EXECUTOR_ERROR literal quote"

        // 1. T0 -> "\n" -> T1 -> "\n" -> Q on retry segment with hash("\n\n" + Q) restores exact event order.
        val chunks = mutableListOf<StreamChunk>()
        val resp = CliResponse(chunks::add)
        resp.update(acpChunk("Earlier", "step-1"))
        resp.update(acpChunk("T0", "step-2", kind = "thought"))
        resp.update(acpChunk("\n", "step-2"))
        resp.update(acpChunk("T1", "step-2", kind = "thought"))
        resp.update(acpChunk("\n", "step-2"))
        resp.update(acpChunk(quote, "step-2"))
        resp.checkEnd(end, false, answerHash = CliPrompts.hash("\n\n$quote"))

        val afterReset = chunks.dropWhile { it !== StreamChunk.Reset }.drop(1)
        val sequence = afterReset.mapNotNull { chunk ->
            when (chunk) {
                is StreamChunk.ReasoningDelta -> "R:${chunk.text}"
                is StreamChunk.TextDelta -> "T:${chunk.text}"
                else -> null
            }
        }
        assertEquals(
            listOf("R:T0", "T:\n", "R:T1", "T:\n$quote"),
            sequence,
        )
        assertBalancedParts(chunks)

        // 1b. T0 -> "\n" -> T1 -> "\n" -> T2 -> Q restores each newline separately in exact interleaved order.
        val chunks2 = mutableListOf<StreamChunk>()
        val resp2 = CliResponse(chunks2::add)
        resp2.update(acpChunk("Earlier", "step-1"))
        resp2.update(acpChunk("T0", "step-2", kind = "thought"))
        resp2.update(acpChunk("\n", "step-2"))
        resp2.update(acpChunk("T1", "step-2", kind = "thought"))
        resp2.update(acpChunk("\n", "step-2"))
        resp2.update(acpChunk("T2", "step-2", kind = "thought"))
        resp2.update(acpChunk(quote, "step-2"))
        resp2.checkEnd(end, false, answerHash = CliPrompts.hash("\n\n$quote"))

        val seq2 = chunks2.dropWhile { it !== StreamChunk.Reset }.drop(1).mapNotNull { chunk ->
            when (chunk) {
                is StreamChunk.ReasoningDelta -> "R:${chunk.text}"
                is StreamChunk.TextDelta -> "T:${chunk.text}"
                else -> null
            }
        }
        assertEquals(
            listOf("R:T0", "T:\n", "R:T1", "T:\n", "R:T2", "T:$quote"),
            seq2,
        )
        assertBalancedParts(chunks2)

        // 2. High surrogate + thought + low surrogate in verified quote never splits the UTF-16 surrogate pair.
        val emojiQuote = "$AGY_EXECUTOR_ERROR \uD83D\uDE00 tail"
        val quoteSurrogateChunks = mutableListOf<StreamChunk>()
        val quoteSurrogate = CliResponse(quoteSurrogateChunks::add)
        quoteSurrogate.update(acpChunk("$AGY_EXECUTOR_ERROR \uD83D", "step-1"))
        quoteSurrogate.update(acpChunk("mid-surrogate-thought", "step-1", kind = "thought"))
        quoteSurrogate.update(acpChunk("\uDE00 tail", "step-1"))
        quoteSurrogate.checkEnd(end, false, answerHash = CliPrompts.hash(emojiQuote))

        val quoteSeq = quoteSurrogateChunks.mapNotNull { chunk ->
            when (chunk) {
                is StreamChunk.ReasoningDelta -> "R:${chunk.text}"
                is StreamChunk.TextDelta -> "T:${chunk.text}"
                else -> null
            }
        }
        assertEquals(
            listOf("T:$AGY_EXECUTOR_ERROR \uD83D\uDE00", "R:mid-surrogate-thought", "T: tail"),
            quoteSeq,
        )
        for (delta in quoteSurrogateChunks.filterIsInstance<StreamChunk.TextDelta>()) {
            assertFalse("No lone high surrogate at end of part: ${delta.text}", delta.text.last().isHighSurrogate())
            assertFalse("No lone low surrogate at start of part: ${delta.text}", delta.text.first().isLowSurrogate())
        }
        assertBalancedParts(quoteSurrogateChunks)

        // 3. High surrogate + thought + low surrogate in retry prose flush never splits the surrogate pair.
        val proseSurrogateChunks = mutableListOf<StreamChunk>()
        val proseSurrogate = CliResponse(proseSurrogateChunks::add)
        proseSurrogate.update(acpChunk("Earlier", "step-1"))
        proseSurrogate.update(acpChunk("\n\n\u200B\uD842", "step-2"))
        proseSurrogate.update(acpChunk("split-thought", "step-2", kind = "thought"))
        proseSurrogate.update(acpChunk("\uDFB7", "step-2"))
        proseSurrogate.checkEnd(end, false)

        val proseSeq = proseSurrogateChunks.dropWhile { it !== StreamChunk.Reset }.drop(1).mapNotNull { chunk ->
            when (chunk) {
                is StreamChunk.ReasoningDelta -> "R:${chunk.text}"
                is StreamChunk.TextDelta -> "T:${chunk.text}"
                else -> null
            }
        }
        assertEquals(listOf("T:\u200B\uD842\uDFB7", "R:split-thought"), proseSeq)
        assertBalancedParts(proseSurrogateChunks)
    }
}
