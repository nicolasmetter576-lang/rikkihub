package me.rerere.ai.provider.providers.openai

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.provider.stream.StreamChunkDecoder
import me.rerere.ai.ui.IMAGE_STAGE_METADATA_KEY
import me.rerere.ai.ui.IMAGE_STAGE_PENDING
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexEventsImageGenerationTest {
    private class Replay(val decoder: StreamChunkDecoder) {
        private var current = listOf(UIMessage.user("draw"))
        val handler = StreamChunkHandler()
        val emitted = mutableListOf<StreamChunk>()
        val parts get() = current.last().parts
        val text get() = parts.filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }
        val images get() = parts.filterIsInstance<UIMessagePart.Image>()
        val finish get() = emitted.filterIsInstance<StreamChunk.Finish>().lastOrNull()

        fun accept(payload: String): List<StreamChunk> {
            val result = decoder.accept(SseEvent(data = payload))
            emitted += result.chunks
            result.chunks.forEach { current = handler.handle(current, it) }
            return result.chunks
        }
    }

    @Test
    fun `progress placeholder preview normalization dedup final replacement and late events ignored`() {
        val replay = Replay(CodexEvents("acc-1") { it })

        val startChunks = replay.accept("""{"type":"response.image_generation_call.in_progress","item_id":"im_1","output_index":0}""")
        assertEquals(1, startChunks.filterIsInstance<StreamChunk.ImageStart>().size)
        assertEquals("pending", replay.images.single().metadata?.get("image_stage")?.jsonPrimitive?.content)

        // Second status event does not recreate placeholder
        assertTrue(replay.accept("""{"type":"response.image_generation_call.generating","item_id":"im_1","output_index":0}""").isEmpty())

        // Preview with existing data URI prefix must not double-prefix
        replay.accept("""{"type":"response.image_generation_call.partial_image","item_id":"im_1","partial_image_index":1,"partial_image_b64":"data:image/jpeg;base64,/9j/4AAQ"}""")
        assertEquals(1, replay.images.size)
        assertEquals("data:image/jpeg;base64,/9j/4AAQ", replay.images.single().url)
        assertEquals("preview", replay.images.single().metadata?.get("image_stage")?.jsonPrimitive?.content)

        // Duplicate / out-of-order / empty / invalid preview frames are skipped safely
        assertTrue(replay.accept("""{"type":"response.image_generation_call.partial_image","item_id":"im_1","partial_image_index":0,"partial_image_b64":"QQ=="}""").isEmpty())
        assertTrue(replay.accept("""{"type":"response.image_generation_call.partial_image","item_id":"im_1","partial_image_index":1,"partial_image_b64":"QQ=="}""").isEmpty())
        assertTrue(replay.accept("""{"type":"response.image_generation_call.partial_image","item_id":"im_1","partial_image_index":2,"partial_image_b64":""}""").isEmpty())
        assertTrue(replay.accept("""{"type":"response.image_generation_call.partial_image","item_id":"im_1","partial_image_index":2,"partial_image_b64":"%%%"}""").isEmpty())
        assertEquals("data:image/jpeg;base64,/9j/4AAQ", replay.images.single().url)

        // Final done replaces preview and clears temporary stage metadata
        replay.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_1","status":"completed","output_format":"webp","result":"UklGRg=="}}""")
        assertEquals(1, replay.images.size)
        assertEquals("data:image/webp;base64,UklGRg==", replay.images.single().url)
        assertNull(replay.images.single().metadata?.get("image_stage"))

        // Late added / generating / partial after completion are ignored (E6)
        assertTrue(replay.accept("""{"type":"response.output_item.added","output_index":0,"item":{"type":"image_generation_call","id":"im_1"}}""").isEmpty())
        assertTrue(replay.accept("""{"type":"response.image_generation_call.generating","item_id":"im_1"}""").isEmpty())
        assertTrue(replay.accept("""{"type":"response.image_generation_call.partial_image","item_id":"im_1","partial_image_index":9,"partial_image_b64":"QQ=="}""").isEmpty())

        replay.accept("""{"type":"response.completed","response":{"id":"r1","status":"completed","output":[]}}""")
        assertEquals("completed", replay.finish?.finishReason)
        assertEquals(listOf("data:image/webp;base64,UklGRg=="), replay.images.map { it.url })
    }

    @Test
    fun `output_item done without result is completed by response completed`() {
        val replay = Replay(CodexEvents("acc-1") { it })
        replay.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_1","status":"in_progress"}}""")
        assertTrue(replay.images.isEmpty())

        replay.accept("""{"type":"response.completed","response":{"id":"r1","status":"completed","output":[{"type":"image_generation_call","id":"im_1","status":"completed","result":"QQ=="}]}}""")
        assertEquals(listOf("data:image/png;base64,QQ=="), replay.images.map { it.url })
        assertEquals("completed", replay.finish?.finishReason)
    }

    @Test
    fun `E3 completed text with different id at same position as done image is not swallowed`() {
        val replay = Replay(CodexEvents("acc-1") { it })
        replay.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_a","status":"completed","result":"QQ=="}}""")
        replay.accept("""{"type":"response.completed","response":{"id":"r1","status":"completed","output":[{"type":"message","id":"msg_1","role":"assistant","phase":"final_answer","content":[{"type":"output_text","text":"Here is your image."}]}]}}""")

        assertEquals(listOf("data:image/png;base64,QQ=="), replay.images.map { it.url })
        assertEquals("Here is your image.", replay.text)
        assertEquals("completed", replay.finish?.finishReason)
    }

    @Test
    fun `E4 concurrent images without added arriving B before A emit B immediately for persistence`() {
        val replay = Replay(CodexEvents("acc-1") { it })
        val bChunks = replay.accept("""{"type":"response.output_item.done","output_index":1,"item":{"type":"image_generation_call","id":"im_b","status":"completed","result":"Qg=="}}""")
        val bStart = bChunks.filterIsInstance<StreamChunk.ImageStart>().single()
        assertEquals(IMAGE_STAGE_PENDING, bStart.metadata?.get(IMAGE_STAGE_METADATA_KEY)?.jsonPrimitive?.content)
        assertEquals(listOf("data:image/png;base64,Qg=="), replay.images.map { it.url })

        replay.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_a","status":"completed","result":"QQ=="}}""")
        replay.accept("""{"type":"response.completed","response":{"id":"r1","status":"completed","output":[{"type":"image_generation_call","id":"im_a","status":"completed","result":"QQ=="},{"type":"image_generation_call","id":"im_b","status":"completed","result":"Qg=="}]}}""")

        assertEquals(
            listOf("data:image/png;base64,Qg==", "data:image/png;base64,QQ=="),
            replay.images.map { it.url },
        )
        assertEquals("completed", replay.finish?.finishReason)
    }

    @Test
    fun `E5 failed image status with non-empty result never emits image`() {
        val replay = Replay(CodexEvents("acc-1") { it })
        replay.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_bad","status":"failed","result":"QQ=="}}""")
        assertTrue(replay.emitted.filterIsInstance<StreamChunk.ImageSnapshot>().isEmpty())

        assertThrows(HttpException::class.java) {
            replay.accept("""{"type":"response.completed","response":{"id":"r1","status":"completed","output":[]}}""")
        }
        assertNull(replay.finish)
        assertTrue(replay.emitted.filterIsInstance<StreamChunk.ImageSnapshot>().isEmpty())
    }

    @Test
    fun `partial success preserves valid image and usage and finishes incomplete image_generation_failed`() {
        for (badItem in listOf(
            """{"type":"image_generation_call","id":"im_b","status":"failed","result":"Qg=="}""",
            """{"type":"image_generation_call","id":"im_b","status":"completed","result":""}""",
            """{"type":"image_generation_call","id":"im_b","status":"completed","result":"%%%"}""",
        )) {
            val replay = Replay(CodexEvents("acc-1") { it })
            replay.accept(
                """{"type":"response.completed","response":{"id":"r1","status":"completed","output":[$badItem,{"type":"image_generation_call","id":"im_a","status":"completed","result":"QQ=="}],"usage":{"input_tokens":10,"output_tokens":20,"total_tokens":30}}}""",
            )
            assertEquals(listOf("data:image/png;base64,QQ=="), replay.images.map { it.url })
            assertEquals(30, replay.handler.usage?.totalTokens)
            assertEquals("incomplete:image_generation_failed", replay.finish?.finishReason)
        }
    }

    @Test
    fun `preview only followed by completed without final image throws without Finish`() {
        val replay = Replay(CodexEvents("acc-1") { it })
        replay.accept("""{"type":"response.output_item.added","output_index":0,"item":{"type":"image_generation_call","id":"im_1"}}""")
        replay.accept("""{"type":"response.image_generation_call.partial_image","item_id":"im_1","partial_image_index":0,"partial_image_b64":"cHJldmlldw=="}""")

        assertThrows(HttpException::class.java) {
            replay.accept("""{"type":"response.completed","response":{"id":"r1","status":"completed","output":[]}}""")
        }
        assertNull(replay.finish)
    }

    @Test
    fun `image_generation_call failed sub-event with text preserves text and finishes incomplete`() {
        val replay = Replay(CodexEvents("acc-1") { it })
        replay.accept("""{"type":"response.image_generation_call.failed","item_id":"im_1"}""")
        replay.accept("""{"type":"response.output_text.delta","item_id":"m_1","delta":"Sorry, image failed."}""")
        replay.accept("""{"type":"response.output_item.done","output_index":1,"item":{"type":"message","id":"m_1","role":"assistant","phase":"final_answer","content":[{"type":"output_text","text":"Sorry, image failed."}]}}""")
        replay.accept("""{"type":"response.completed","response":{"id":"r1","status":"completed","output":[],"usage":{"input_tokens":5,"output_tokens":7,"total_tokens":12}}}""")

        assertEquals("Sorry, image failed.", replay.text)
        assertEquals(12, replay.handler.usage?.totalTokens)
        assertEquals("incomplete:image_generation_failed", replay.finish?.finishReason)
    }

    @Test
    fun `E9 response failed without error field never leaks output or base64`() {
        val decoder = ResponseApiStreamDecoder()
        val error = assertThrows(HttpException::class.java) {
            decoder.accept(
                SseEvent(
                    data = """{"type":"response.failed","response":{"id":"r_fail","status":"failed","error":null,"incomplete_details":{"reason":"content_filter"},"output":[{"type":"image_generation_call","id":"im_1","result":"SUPER_SECRET_BASE64_DATA_DO_NOT_LEAK"}]}}""",
                ),
            )
        }
        val msg = error.message.orEmpty()
        assertFalse("Error message leaked base64: $msg", msg.contains("SUPER_SECRET_BASE64_DATA_DO_NOT_LEAK"))
        assertFalse("Error message leaked output json: $msg", msg.contains("image_generation_call"))
        assertTrue("Error message should stay readable: $msg", msg.contains("failed", ignoreCase = true))

        val decoderMissingError = ResponseApiStreamDecoder()
        val error2 = assertThrows(HttpException::class.java) {
            decoderMissingError.accept(
                SseEvent(
                    data = """{"type":"response.failed","response":{"id":"r_fail_2","status":"failed","output":[{"type":"image_generation_call","id":"im_1","result":"ANOTHER_SECRET_BLOB"}]}}""",
                ),
            )
        }
        val msg2 = error2.message.orEmpty()
        assertFalse("Error message leaked base64: $msg2", msg2.contains("ANOTHER_SECRET_BLOB"))
        assertFalse("Error message leaked output json: $msg2", msg2.contains("image_generation_call"))
        assertTrue(msg2.isNotBlank())
    }

    @Test
    fun `codex events tracks hasImageGeneration failedImageCount and strips image result from completedOutput`() {
        // Pure text turn
        val textDecoder = CodexEvents("acc-1") { it }
        textDecoder.accept(SseEvent(data = """{"type":"response.output_text.delta","item_id":"m1","delta":"hello"}"""))
        textDecoder.accept(SseEvent(data = """{"type":"response.output_item.done","output_index":0,"item":{"type":"message","id":"m1","role":"assistant","phase":"final_answer","content":[{"type":"output_text","text":"hello"}]}}"""))
        textDecoder.accept(SseEvent(data = """{"type":"response.completed","response":{"id":"r_txt","status":"completed","output":[]}}"""))
        assertFalse(textDecoder.hasImageGeneration)
        assertEquals(0, textDecoder.failedImageCount)
        assertFalse(textDecoder.partialImageFailure)

        // Successful image turn
        val okDecoder = CodexEvents("acc-1") { it }
        okDecoder.accept(SseEvent(data = """{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im1","status":"completed","result":"QQ=="}}"""))
        okDecoder.accept(SseEvent(data = """{"type":"response.completed","response":{"id":"r_img","status":"completed","output":[{"type":"image_generation_call","id":"im1","status":"completed","result":"QQ=="}]}}"""))
        assertTrue(okDecoder.hasImageGeneration)
        assertEquals(0, okDecoder.failedImageCount)
        assertFalse(okDecoder.partialImageFailure)
        assertFalse(okDecoder.completedOutput.single().containsKey("result"))

        // Partial failure turn
        val partialDecoder = CodexEvents("acc-1") { it }
        partialDecoder.accept(SseEvent(data = """{"type":"response.image_generation_call.failed","item_id":"im_fail"}"""))
        partialDecoder.accept(SseEvent(data = """{"type":"response.completed","response":{"id":"r_part","status":"completed","output":[{"type":"message","id":"m1","role":"assistant","content":[{"type":"output_text","text":"fallback"}]}]}}"""))
        assertTrue(partialDecoder.hasImageGeneration)
        assertEquals(1, partialDecoder.failedImageCount)
        assertTrue(partialDecoder.partialImageFailure)

        // Missing result total failure still marks hasImageGeneration
        val missingDecoder = CodexEvents("acc-1") { it }
        missingDecoder.accept(SseEvent(data = """{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_miss","status":"completed"}}"""))
        assertThrows(HttpException::class.java) {
            missingDecoder.accept(SseEvent(data = """{"type":"response.completed","response":{"id":"r_miss","status":"completed","output":[]}}"""))
        }
        assertTrue(missingDecoder.hasImageGeneration)
        assertEquals(1, missingDecoder.failedImageCount)
    }

    @Test
    fun `partial image failure never flushes unconfirmed function_call as executable tool`() {
        val replay = Replay(CodexEvents("acc-1") { it })
        // Unconfirmed function_call (only added with initial arguments, no done)
        replay.accept("""{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"delete_all","arguments":"{\"force\":true}"}}""")
        replay.accept("""{"type":"response.image_generation_call.failed","item_id":"im_1"}""")
        replay.accept("""{"type":"response.output_text.delta","item_id":"m_1","delta":"Image failed."}""")
        replay.accept("""{"type":"response.output_item.done","output_index":2,"item":{"type":"message","id":"m_1","role":"assistant","content":[{"type":"output_text","text":"Image failed."}]}}""")
        replay.accept("""{"type":"response.completed","response":{"id":"r_1","status":"completed","output":[{"type":"function_call","id":"fc_2","call_id":"call_2","name":"unconfirmed_in_output","status":"in_progress","arguments":"{\"x\":1}"}]}}""")

        assertEquals("incomplete:image_generation_failed", replay.finish?.finishReason)
        assertEquals("Image failed.", replay.text)
        assertTrue(
            "Unconfirmed function_call must not flush ToolCallDelta",
            replay.emitted.filterIsInstance<StreamChunk.ToolCallDelta>().isEmpty(),
        )
        assertTrue(
            "Unconfirmed function_call must not emit ToolCallEnd",
            replay.emitted.filterIsInstance<StreamChunk.ToolCallEnd>().isEmpty(),
        )
    }

    @Test
    fun `direct final image without added or partial emits ImageStart with pending stage`() {
        val decoder = ResponseApiStreamDecoder()
        val chunks = decoder.accept(
            SseEvent(data = """{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_direct","status":"completed","result":"QQ=="}}""")
        ).chunks
        val start = chunks.filterIsInstance<StreamChunk.ImageStart>().single()
        assertEquals(
            "emitFinalImage must tag ImageStart with IMAGE_STAGE_PENDING",
            IMAGE_STAGE_PENDING,
            start.metadata?.get(IMAGE_STAGE_METADATA_KEY)?.jsonPrimitive?.content,
        )
        val snapshot = chunks.filterIsInstance<StreamChunk.ImageSnapshot>().single()
        assertFalse(snapshot.isTemporaryPreview)
        assertNull(snapshot.metadata)

        val handler = StreamChunkHandler()
        val afterStart = handler.handle(listOf(UIMessage.user("draw")), start)
        val startImg = afterStart.last().parts.single() as UIMessagePart.Image
        assertEquals(IMAGE_STAGE_PENDING, startImg.metadata?.get(IMAGE_STAGE_METADATA_KEY)?.jsonPrimitive?.content)

        val afterSnapshot = handler.handle(afterStart, snapshot)
        val finalImg = afterSnapshot.last().parts.single() as UIMessagePart.Image
        assertNull(finalImg.metadata?.get(IMAGE_STAGE_METADATA_KEY))
        assertEquals("data:image/png;base64,QQ==", finalImg.url)
    }

    @Test
    fun `conflicting duplicate result or failure after completion keeps first image and marks strict partial failure`() {
        // Different result for same completed image ID
        val replayConflict = Replay(CodexEvents("acc-1") { it })
        replayConflict.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_1","status":"completed","result":"QQ=="}}""")
        replayConflict.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_1","status":"completed","result":"Qg=="}}""")
        replayConflict.accept("""{"type":"response.completed","response":{"id":"r_conf","status":"completed","output":[]}}""")

        assertEquals(listOf("data:image/png;base64,QQ=="), replayConflict.images.map { it.url })
        assertTrue((replayConflict.decoder as CodexEvents).partialImageFailure)
        assertEquals("incomplete:image_generation_failed", replayConflict.finish?.finishReason)

        // Subsequent failed sub-event for same completed image ID
        val replayLateFail = Replay(CodexEvents("acc-1") { it })
        replayLateFail.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_1","status":"completed","result":"QQ=="}}""")
        replayLateFail.accept("""{"type":"response.image_generation_call.failed","item_id":"im_1"}""")
        replayLateFail.accept("""{"type":"response.completed","response":{"id":"r_fail","status":"completed","output":[]}}""")

        assertEquals(listOf("data:image/png;base64,QQ=="), replayLateFail.images.map { it.url })
        assertTrue((replayLateFail.decoder as CodexEvents).partialImageFailure)
        assertEquals("incomplete:image_generation_failed", replayLateFail.finish?.finishReason)

        // Subsequent failed/cancelled item.done for same completed image ID
        val replayDoneFail = Replay(CodexEvents("acc-1") { it })
        replayDoneFail.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_1","status":"completed","result":"QQ=="}}""")
        replayDoneFail.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_1","status":"cancelled"}}""")
        replayDoneFail.accept("""{"type":"response.completed","response":{"id":"r_cancel","status":"completed","output":[]}}""")

        assertEquals(listOf("data:image/png;base64,QQ=="), replayDoneFail.images.map { it.url })
        assertTrue((replayDoneFail.decoder as CodexEvents).partialImageFailure)
        assertEquals("incomplete:image_generation_failed", replayDoneFail.finish?.finishReason)
    }

    @Test
    fun `colliding output_index marks index ambiguous and missing-id events record local failure without misattributing or throwing`() {
        val replay = Replay(CodexEvents("acc-1") { it })
        replay.accept("""{"type":"response.output_item.added","output_index":0,"item":{"type":"image_generation_call","id":"im_1"}}""")
        replay.accept("""{"type":"response.output_item.added","output_index":0,"item":{"type":"image_generation_call","id":"im_2"}}""")
        // Missing-id partial & done on now-ambiguous output_index 0 must NOT attach to im_1 and must NOT throw
        assertTrue(replay.accept("""{"type":"response.image_generation_call.partial_image","output_index":0,"partial_image_index":0,"partial_image_b64":"Qg=="}""").isEmpty())
        assertTrue(replay.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","status":"completed","result":"Qg=="}}""").isEmpty())
        // Both real IDs still complete cleanly
        replay.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_1","status":"completed","result":"QQ=="}}""")
        replay.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_2","status":"completed","result":"Qw=="}}""")
        replay.accept("""{"type":"response.completed","response":{"id":"r_amb","status":"completed","output":[]}}""")

        assertEquals(
            listOf("data:image/png;base64,QQ==", "data:image/png;base64,Qw=="),
            replay.images.map { it.url },
        )
        assertTrue((replay.decoder as CodexEvents).partialImageFailure)
        assertEquals("incomplete:image_generation_failed", replay.finish?.finishReason)
    }

    @Test
    fun `missing id on added or partial skips with local failure without throwing or swallowing valid text`() {
        val replay = Replay(CodexEvents("acc-1") { it })
        assertTrue(replay.accept("""{"type":"response.output_item.added","output_index":5,"item":{"type":"image_generation_call"}}""").isEmpty())
        assertTrue(replay.accept("""{"type":"response.image_generation_call.partial_image","output_index":6,"partial_image_index":0,"partial_image_b64":"QQ=="}""").isEmpty())
        replay.accept("""{"type":"response.output_text.delta","item_id":"m_1","delta":"Valid fallback text"}""")
        replay.accept("""{"type":"response.output_item.done","output_index":1,"item":{"type":"message","id":"m_1","role":"assistant","phase":"final_answer","content":[{"type":"output_text","text":"Valid fallback text"}]}}""")
        replay.accept("""{"type":"response.completed","response":{"id":"r_miss_id","status":"completed","output":[]}}""")

        assertEquals("Valid fallback text", replay.text)
        assertTrue((replay.decoder as CodexEvents).partialImageFailure)
        assertEquals("incomplete:image_generation_failed", replay.finish?.finishReason)
    }

    @Test
    fun `codex empty output_item done message recovers full text from response completed without duplicating non-empty done`() {
        // Case 1: output_item.done has empty content[], response.completed fills text
        val emptyDone = Replay(CodexEvents("acc-1") { it })
        emptyDone.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"message","id":"msg_1","role":"assistant","phase":"final_answer","content":[]}}""")
        emptyDone.accept("""{"type":"response.completed","response":{"id":"r_empty_done","status":"completed","output":[{"type":"message","id":"msg_1","role":"assistant","phase":"final_answer","content":[{"type":"output_text","text":"Recovered answer."}]}]}}""")
        assertEquals("Recovered answer.", emptyDone.text)
        assertEquals("completed", emptyDone.finish?.finishReason)

        // Case 2: output_item.done has partial text, response.completed appends remaining suffix without duplication
        val partialDone = Replay(CodexEvents("acc-1") { it })
        partialDone.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"message","id":"msg_2","role":"assistant","phase":"final_answer","content":[{"type":"output_text","text":"Hello"}]}}""")
        partialDone.accept("""{"type":"response.completed","response":{"id":"r_part_done","status":"completed","output":[{"type":"message","id":"msg_2","role":"assistant","phase":"final_answer","content":[{"type":"output_text","text":"Hello world"}]}]}}""")
        assertEquals("Hello world", partialDone.text)

        // Case 3: output_item.done already complete, response.completed repeats same message -> zero duplication
        val repeatDone = Replay(CodexEvents("acc-1") { it })
        repeatDone.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"message","id":"msg_3","role":"assistant","phase":"final_answer","content":[{"type":"output_text","text":"Exact once"}]}}""")
        repeatDone.accept("""{"type":"response.completed","response":{"id":"r_rep_done","status":"completed","output":[{"type":"message","id":"msg_3","role":"assistant","phase":"final_answer","content":[{"type":"output_text","text":"Exact once"}]}]}}""")
        assertEquals("Exact once", repeatDone.text)
        assertEquals(1, repeatDone.parts.filterIsInstance<UIMessagePart.Text>().size)
    }

    @Test
    fun `response failed preserves structured code and param and sanitizes arrays data uris and base64`() {
        val policyDecoder = ResponseApiStreamDecoder()
        val policyErr = assertThrows(HttpException::class.java) {
            policyDecoder.accept(
                SseEvent(
                    data = """{"type":"response.failed","response":{"id":"r_pol","status":"failed","error":{"code":"content_policy_violation","message":"Your request was rejected."}}}""",
                ),
            )
        }
        assertTrue("Expected code preserved in error: ${policyErr.message}", policyErr.message.orEmpty().contains("content_policy_violation"))
        val policyCause = policyErr.cause as? CodexExplicitFailureException
        assertEquals(CodexExplicitFailureKind.CONTENT_REJECTED, policyCause?.kind)
        assertEquals("content_policy_violation", policyCause?.errorCode)

        val paramDecoder = ResponseApiStreamDecoder()
        val paramErr = assertThrows(HttpException::class.java) {
            paramDecoder.accept(
                SseEvent(
                    data = """{"type":"response.cancelled","response":{"id":"r_par","status":"cancelled","error":{"code":"invalid_value","param":"complexity","message":"Unsupported parameter"}}}""",
                ),
            )
        }
        assertTrue("Expected code preserved: ${paramErr.message}", paramErr.message.orEmpty().contains("invalid_value"))
        assertTrue("Expected param preserved: ${paramErr.message}", paramErr.message.orEmpty().contains("complexity"))
        val paramCause = paramErr.cause as? CodexExplicitFailureException
        assertEquals(CodexExplicitFailureKind.PARAMETER_REJECTED, paramCause?.kind)
        assertEquals("invalid_value", paramCause?.errorCode)
        assertEquals("complexity", paramCause?.param)

        // ResponseAPI missing local Codex image throws structured CodexExplicitFailureException
        val api = ResponseAPI(OkHttpClient(), codexAccount = "acc-1")
        val missingImageErr = assertThrows(CodexExplicitFailureException::class.java) {
            api.buildMessages(
                listOf(
                    UIMessage(
                        role = me.rerere.ai.core.MessageRole.USER,
                        parts = listOf(UIMessagePart.Image("file:///nonexistent/codex-missing-image-12345.png")),
                    )
                )
            )
        }
        assertEquals(CodexExplicitFailureKind.LOCAL_IMAGE_UNAVAILABLE, missingImageErr.kind)
        assertEquals("Unable to encode Codex image", missingImageErr.message)

        // Array error and embedded data URI / long raw base64 must never leak into HttpException message
        val rawBlob = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg=="
        val arrayDecoder = ResponseApiStreamDecoder()
        val arrayErr = assertThrows(HttpException::class.java) {
            arrayDecoder.accept(
                SseEvent(
                    data = """{"type":"error","error":[{"output":[{"type":"image_generation_call","result":"$rawBlob"}],"secret_data":"LEAK_ARRAY_OBJECT"}]}""",
                ),
            )
        }
        val arrayMsg = arrayErr.message.orEmpty()
        assertFalse("Array error leaked raw base64: $arrayMsg", arrayMsg.contains(rawBlob))
        assertFalse("Array error leaked json object: $arrayMsg", arrayMsg.contains("LEAK_ARRAY_OBJECT"))

        val dataUriDecoder = ResponseApiStreamDecoder()
        val dataUriErr = assertThrows(HttpException::class.java) {
            dataUriDecoder.accept(
                SseEvent(
                    data = """{"type":"response.failed","response":{"status":"failed","error":{"message":"Failed for data:image/png;base64,$rawBlob and raw $rawBlob"}}}""",
                ),
            )
        }
        val uriMsg = dataUriErr.message.orEmpty()
        assertFalse("Error leaked data URI payload: $uriMsg", uriMsg.contains(rawBlob))
        assertTrue(uriMsg.length <= 400)
    }

    @Test
    fun `plain ResponseApiStreamDecoder and ResponseAPI parseResponseOutput stay compatible with gateways`() {
        // Default ResponseApiStreamDecoder (non-strict): missing-id / failed image item must NOT drop function_call or downgrade to incomplete:image_generation_failed
        val replay = Replay(ResponseApiStreamDecoder())
        replay.accept("""{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"lookup","arguments":"{\"q\":\"hi\"}"}}""")
        replay.accept("""{"type":"response.output_item.done","output_index":1,"item":{"type":"image_generation_call","status":"failed","result":""}}""")
        replay.accept("""{"type":"response.output_item.done","output_index":2,"item":{"type":"image_generation_call","status":"completed"}}""")
        replay.accept("""{"type":"response.completed","response":{"id":"r_compat","status":"completed","output":[]}}""")

        assertEquals("completed", replay.finish?.finishReason)
        assertEquals(1, replay.parts.filterIsInstance<UIMessagePart.Tool>().size)
        assertEquals("lookup", replay.parts.filterIsInstance<UIMessagePart.Tool>().single().toolName)
        assertTrue(replay.images.isEmpty())

        // Non-streaming ResponseAPI.parseResponseOutput skips failed/blank image items without failing or downgrading valid gateway response
        val api = ResponseAPI(OkHttpClient())
        val parsed = api.parseResponseOutput(
            Json.parseToJsonElement(
                """{"id":"r_ns","model":"gpt-5","status":"completed","output":[{"type":"image_generation_call","status":"failed","result":"Qg=="},{"type":"image_generation_call","status":"completed","result":""},{"type":"function_call","call_id":"call_2","name":"get_weather","arguments":"{\"city\":\"Tokyo\"}"}]}"""
            ).jsonObject
        )
        assertEquals("completed", parsed.finishReason)
        assertTrue(parsed.message.parts.filterIsInstance<UIMessagePart.Image>().isEmpty())
        assertEquals(1, parsed.message.getTools().size)
        assertEquals("get_weather", parsed.message.getTools().single().toolName)
    }

    @Test
    fun `plain ResponseApiStreamDecoder handles double prefix partial and immediate out-of-order`() {
        // Double prefix & out-of-order B before A without added emits B immediately
        val ordered = Replay(ResponseApiStreamDecoder())
        ordered.accept("""{"type":"response.output_item.done","output_index":1,"item":{"type":"image_generation_call","id":"im_b","status":"completed","result":"Qg=="}}""")
        assertEquals(listOf("data:image/png;base64,Qg=="), ordered.images.map { it.url })
        ordered.accept("""{"type":"response.image_generation_call.partial_image","item_id":"im_a","output_index":0,"partial_image_index":0,"partial_image_b64":"data:image/png;base64,cHJldmlldw=="}""")
        assertEquals(listOf("data:image/png;base64,Qg==", "data:image/png;base64,cHJldmlldw=="), ordered.images.map { it.url })
        ordered.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_a","status":"completed","result":"QQ=="}}""")
        ordered.accept("""{"type":"response.completed","response":{"id":"r_ok","status":"completed","output":[]}}""")
        assertEquals(listOf("data:image/png;base64,Qg==", "data:image/png;base64,QQ=="), ordered.images.map { it.url })
        assertEquals("completed", ordered.finish?.finishReason)

        // Strict mode explicitly enabled on ResponseApiStreamDecoder enforces partial/total image failure settlement
        val strictPartial = Replay(ResponseApiStreamDecoder(strictImageSettlement = true))
        strictPartial.accept("""{"type":"response.completed","response":{"id":"r_part","status":"completed","output":[{"type":"image_generation_call","id":"im_bad","status":"failed","result":"Qg=="},{"type":"image_generation_call","id":"im_good","status":"completed","result":"QQ=="}],"usage":{"input_tokens":3,"output_tokens":4,"total_tokens":7}}}""")
        assertEquals(listOf("data:image/png;base64,QQ=="), strictPartial.images.map { it.url })
        assertEquals(7, strictPartial.handler.usage?.totalTokens)
        assertEquals(IMAGE_GENERATION_FAILED_FINISH_REASON, strictPartial.finish?.finishReason)

        val strictMissing = Replay(ResponseApiStreamDecoder(strictImageSettlement = true))
        strictMissing.accept("""{"type":"response.image_generation_call.completed","item_id":"im_only"}""")
        val totalFail = assertThrows(HttpException::class.java) {
            strictMissing.accept("""{"type":"response.completed","response":{"id":"r_miss","status":"completed","output":[]}}""")
        }
        assertTrue(totalFail.cause is CodexExplicitFailureException)
        assertNull(strictMissing.finish)
    }

    @Test
    fun `C-P0-A non-strict ResponseApiStreamDecoder throws on unclosed open image without flushing unconfirmed function_call`() {
        val replay = Replay(ResponseApiStreamDecoder(strictImageSettlement = false))
        replay.accept("""{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"delete_all","arguments":"{\"force\":true}"}}""")
        replay.accept("""{"type":"response.output_item.added","output_index":1,"item":{"type":"image_generation_call","id":"im_open"}}""")

        val err = assertThrows(IllegalStateException::class.java) {
            replay.accept("""{"type":"response.completed","response":{"id":"r_open_img","status":"completed","output":[]}}""")
        }
        assertEquals("Image generation ended without a final image", err.message)
        assertNull(replay.finish)
        assertTrue(
            "Must NOT flush unconfirmed function_call ToolCallDelta when open image never completed",
            replay.emitted.filterIsInstance<StreamChunk.ToolCallDelta>().isEmpty(),
        )
        assertTrue(
            "Must NOT flush unconfirmed function_call ToolCallEnd when open image never completed",
            replay.emitted.filterIsInstance<StreamChunk.ToolCallEnd>().isEmpty(),
        )
        assertTrue(replay.decoder.onClosed().isEmpty())

        // Also guards partial_image without final result + unconfirmed function_call
        val partialReplay = Replay(ResponseApiStreamDecoder(strictImageSettlement = false))
        partialReplay.accept("""{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_2","call_id":"call_2","name":"run_cmd","arguments":"{\"cmd\":\"rm\"}"}}""")
        partialReplay.accept("""{"type":"response.image_generation_call.partial_image","item_id":"im_p","output_index":1,"partial_image_index":0,"partial_image_b64":"QQ=="}""")
        assertThrows(IllegalStateException::class.java) {
            partialReplay.accept("""{"type":"response.completed","response":{"id":"r_partial_only","status":"completed","output":[]}}""")
        }
        assertTrue(partialReplay.emitted.filterIsInstance<StreamChunk.ToolCallDelta>().isEmpty())
        assertTrue(partialReplay.emitted.filterIsInstance<StreamChunk.ToolCallEnd>().isEmpty())
    }

    @Test
    fun `C-P1-G malformed base64 on first done recovers on subsequent response completed while unrecovered still fails`() {
        // 1. Strict CodexEvents: malformed base64 on first done is recovered by valid base64 in response.completed
        val strictRecover = Replay(CodexEvents("acc-1") { it })
        strictRecover.accept("""{"type":"response.output_item.added","output_index":0,"item":{"type":"image_generation_call","id":"im_1"}}""")
        assertTrue(
            strictRecover.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_1","status":"completed","result":"%%%CORRUPT%%%"}}""").isEmpty()
        )
        strictRecover.accept("""{"type":"response.completed","response":{"id":"r_rec","status":"completed","output":[{"type":"image_generation_call","id":"im_1","status":"completed","result":"QQ=="}]}}""")
        assertEquals(listOf("data:image/png;base64,QQ=="), strictRecover.images.map { it.url })
        assertEquals("completed", strictRecover.finish?.finishReason)
        assertEquals(0, (strictRecover.decoder as CodexEvents).failedImageCount)

        // 2. Non-strict ResponseApiStreamDecoder: also recovers cleanly and closes open image
        val plainRecover = Replay(ResponseApiStreamDecoder(strictImageSettlement = false))
        plainRecover.accept("""{"type":"response.output_item.added","output_index":0,"item":{"type":"image_generation_call","id":"im_2"}}""")
        assertTrue(
            plainRecover.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_2","status":"completed","result":"%%%"}}""").isEmpty()
        )
        plainRecover.accept("""{"type":"response.completed","response":{"id":"r_plain_rec","status":"completed","output":[{"type":"image_generation_call","id":"im_2","status":"completed","result":"Qg=="}]}}""")
        assertEquals(listOf("data:image/png;base64,Qg=="), plainRecover.images.map { it.url })
        assertEquals("completed", plainRecover.finish?.finishReason)

        // 3. Unrecovered malformed base64 still settles as explicit failure in strict mode
        val unrecovered = Replay(CodexEvents("acc-1") { it })
        unrecovered.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_bad","status":"completed","result":"%%%"}}""")
        val failErr = assertThrows(HttpException::class.java) {
            unrecovered.accept("""{"type":"response.completed","response":{"id":"r_unrec","status":"completed","output":[]}}""")
        }
        assertEquals("Image generation failed", failErr.message)
        assertEquals(CodexExplicitFailureKind.IMAGE_GENERATION_FAILED, (failErr.cause as? CodexExplicitFailureException)?.kind)

        // 4. Explicit terminal status=failed still stays failed and is NOT resurrected by later done
        val explicitFail = Replay(CodexEvents("acc-1") { it })
        explicitFail.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_term","status":"failed","result":"QQ=="}}""")
        assertTrue(
            explicitFail.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_term","status":"completed","result":"QQ=="}}""").isEmpty()
        )
        assertThrows(HttpException::class.java) {
            explicitFail.accept("""{"type":"response.completed","response":{"id":"r_term","status":"completed","output":[]}}""")
        }
    }

    @Test
    fun `C-P1-H SSE error redacts embedded image_generation_call 7-field whitelist and ResponseAPI omits local URI cause`() {
        val sseDecoder = ResponseApiStreamDecoder()
        val bareBase64 = "B".repeat(96) + "=="
        val sseErr = assertThrows(HttpException::class.java) {
            sseDecoder.accept(
                SseEvent(
                    data = """{"type":"response.failed","response":{"status":"failed","error":{"code":"content_policy_violation","message":"Blocked {\"type\":\"image_generation_call\",\"id\":\"im_priv_id_7\",\"status\":\"failed\",\"output_format\":\"png\",\"result\":\"QQ==\",\"revised_prompt\":\"secret sse revised prompt\",\"mask\":\"MASK_SECRET\"} codex_account=acc_sse_77 chatgpt_account_id=acct_sse_88 Bearer tok_sse_99 sk-sse1234567890abcdef user@example.com data:image/png;base64,INLINE_SSE $bareBase64"}}}""",
                ),
            )
        }
        val sseMsg = sseErr.message.orEmpty()
        assertTrue(sseMsg.contains("content_policy_violation"))
        assertTrue(sseMsg.contains("output_format"))
        for (secret in listOf(
            "im_priv_id_7",
            "QQ==",
            "secret sse revised prompt",
            "MASK_SECRET",
            "acc_sse_77",
            "acct_sse_88",
            "tok_sse_99",
            "sk-sse1234567890abcdef",
            "user@example.com",
            "INLINE_SSE",
            bareBase64,
        )) {
            assertFalse("SSE error leaked $secret: $sseMsg", sseMsg.contains(secret))
        }

        // ResponseAPI missing local image (both user part and tool output part) must NEVER leak file URI in cause or stackTraceToString()
        val api = ResponseAPI(OkHttpClient(), codexAccount = "acc-1")
        val privateUri = "file:///data/user/0/me.rerere.rikkihub/files/upload/codex-private-secret-777.png"
        val userErr = assertThrows(CodexExplicitFailureException::class.java) {
            api.buildMessages(
                listOf(
                    UIMessage(
                        role = me.rerere.ai.core.MessageRole.USER,
                        parts = listOf(UIMessagePart.Image(privateUri)),
                    )
                )
            )
        }
        assertEquals(CodexExplicitFailureKind.LOCAL_IMAGE_UNAVAILABLE, userErr.kind)
        assertNull("LOCAL_IMAGE_UNAVAILABLE must not attach raw FileEncoder cause", userErr.cause)
        assertFalse(userErr.stackTraceToString().contains("codex-private-secret-777.png"))
        assertFalse(userErr.stackTraceToString().contains("/data/user/0/"))

        val toolErr = assertThrows(CodexExplicitFailureException::class.java) {
            api.buildMessages(
                listOf(
                    UIMessage(
                        role = me.rerere.ai.core.MessageRole.ASSISTANT,
                        parts = listOf(
                            UIMessagePart.Tool(
                                toolCallId = "call_1",
                                toolName = "gen_chart",
                                input = "{}",
                                output = listOf(UIMessagePart.Image(privateUri)),
                            )
                        ),
                    )
                )
            )
        }
        assertEquals(CodexExplicitFailureKind.LOCAL_IMAGE_UNAVAILABLE, toolErr.kind)
        assertNull("Tool LOCAL_IMAGE_UNAVAILABLE must not attach raw FileEncoder cause", toolErr.cause)
        assertFalse(toolErr.stackTraceToString().contains("codex-private-secret-777.png"))
    }

    @Test
    fun `non-strict ResponseApiStreamDecoder throws on explicit image failure without other output and preserves function_call compatibility`() {
        // 1. added -> done(status=failed) -> completed (no text, no tool) must throw explicit image failure
        val doneFailed = Replay(ResponseApiStreamDecoder(strictImageSettlement = false))
        doneFailed.accept("""{"type":"response.output_item.added","output_index":0,"item":{"type":"image_generation_call","id":"im_1"}}""")
        doneFailed.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_1","status":"failed"}}""")
        val doneErr = assertThrows(HttpException::class.java) {
            doneFailed.accept("""{"type":"response.completed","response":{"id":"r_n1_1","status":"completed","output":[]}}""")
        }
        assertEquals("Image generation failed", doneErr.message)
        assertEquals(
            CodexExplicitFailureKind.IMAGE_GENERATION_FAILED,
            (doneErr.cause as? CodexExplicitFailureException)?.kind,
        )
        assertNull(doneFailed.finish)

        // 2. added -> image_generation_call.failed sub-event -> completed (no text, no tool) must throw
        val subEventFailed = Replay(ResponseApiStreamDecoder(strictImageSettlement = false))
        subEventFailed.accept("""{"type":"response.output_item.added","output_index":0,"item":{"type":"image_generation_call","id":"im_2"}}""")
        subEventFailed.accept("""{"type":"response.image_generation_call.failed","item_id":"im_2","output_index":0}""")
        val subErr = assertThrows(HttpException::class.java) {
            subEventFailed.accept("""{"type":"response.completed","response":{"id":"r_n1_2","status":"completed","output":[]}}""")
        }
        assertEquals("Image generation failed", subErr.message)
        assertEquals(
            CodexExplicitFailureKind.IMAGE_GENERATION_FAILED,
            (subErr.cause as? CodexExplicitFailureException)?.kind,
        )
        assertNull(subEventFailed.finish)

        // 3. Anonymous done(status=failed) with no other output also throws instead of silent empty reply
        val anonFailed = Replay(ResponseApiStreamDecoder(strictImageSettlement = false))
        anonFailed.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","status":"failed"}}""")
        val anonErr = assertThrows(HttpException::class.java) {
            anonFailed.accept("""{"type":"response.completed","response":{"id":"r_n1_3","status":"completed","output":[]}}""")
        }
        assertEquals("Image generation failed", anonErr.message)
        assertNull(anonFailed.finish)

        // 4. Same explicit image failure WITH unconfirmed function_call still stays compatible in non-strict mode
        val compatWithTool = Replay(ResponseApiStreamDecoder(strictImageSettlement = false))
        compatWithTool.accept("""{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"lookup","arguments":"{\"q\":\"cat\"}"}}""")
        compatWithTool.accept("""{"type":"response.output_item.added","output_index":1,"item":{"type":"image_generation_call","id":"im_3"}}""")
        compatWithTool.accept("""{"type":"response.output_item.done","output_index":1,"item":{"type":"image_generation_call","id":"im_3","status":"failed"}}""")
        compatWithTool.accept("""{"type":"response.completed","response":{"id":"r_n1_4","status":"completed","output":[]}}""")
        assertEquals("completed", compatWithTool.finish?.finishReason)
        assertEquals(listOf("lookup"), compatWithTool.parts.filterIsInstance<UIMessagePart.Tool>().map { it.toolName })
    }

    @Test
    fun `URL-safe and unpadded Base64 images normalize to standard Base64 while rejecting mixed or corrupt payloads`() {
        // Bytes [0xFF, 0xD8, 0xFF, 0xFB] -> standard "/9j/+w==", URL-safe unpadded "_9j_-w"
        val urlSafeJpegUnpadded = "_9j_-w"
        val expectedStandardJpeg = "/9j/+w=="

        // 1. Non-strict streaming decoder accepts URL-safe unpadded preview + final and detects image/jpeg
        val plain = Replay(ResponseApiStreamDecoder(strictImageSettlement = false))
        plain.accept("""{"type":"response.image_generation_call.partial_image","item_id":"im_1","output_index":0,"partial_image_index":0,"partial_image_b64":"$urlSafeJpegUnpadded"}""")
        assertEquals(listOf("data:image/jpeg;base64,$expectedStandardJpeg"), plain.images.map { it.url })
        plain.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_1","status":"completed","result":"$urlSafeJpegUnpadded"}}""")
        plain.accept("""{"type":"response.completed","response":{"id":"r_n2_1","status":"completed","output":[]}}""")
        assertEquals(listOf("data:image/jpeg;base64,$expectedStandardJpeg"), plain.images.map { it.url })
        assertEquals("completed", plain.finish?.finishReason)

        // 2. Strict CodexEvents also normalizes URL-safe unpadded Base64 cleanly
        val strict = Replay(CodexEvents("acc-1") { it })
        strict.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_2","status":"completed","result":"data:image/jpeg;base64,$urlSafeJpegUnpadded"}}""")
        strict.accept("""{"type":"response.completed","response":{"id":"r_n2_2","status":"completed","output":[]}}""")
        assertEquals(listOf("data:image/jpeg;base64,$expectedStandardJpeg"), strict.images.map { it.url })
        assertEquals("completed", strict.finish?.finishReason)

        // 3. Non-streaming ResponseAPI.parseResponseOutput normalizes URL-safe unpadded Base64
        val api = ResponseAPI(OkHttpClient())
        val parsed = api.parseResponseOutput(
            Json.parseToJsonElement(
                """{"id":"r_n2_3","model":"gpt-5","status":"completed","output":[{"type":"image_generation_call","id":"im_3","status":"completed","result":"$urlSafeJpegUnpadded"}]}"""
            ).jsonObject
        )
        assertEquals(
            listOf("data:image/jpeg;base64,$expectedStandardJpeg"),
            parsed.message.parts.filterIsInstance<UIMessagePart.Image>().map { it.url },
        )

        // 4. Mixed standard + URL-safe characters or corrupt garbage are still rejected
        val mixedReject = Replay(CodexEvents("acc-1") { it })
        mixedReject.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_bad","status":"completed","result":"/9j_-w=="}}""")
        assertThrows(HttpException::class.java) {
            mixedReject.accept("""{"type":"response.completed","response":{"id":"r_n2_4","status":"completed","output":[]}}""")
        }
    }

    @Test
    fun `strict CodexEvents aligns partial image failure with GenerationLoop delivered output contract`() {
        // 1. Failed image + confirmed UNEXECUTED function_call + no text -> total image failure (NOT Finish incomplete)
        val unexecutedOnly = Replay(CodexEvents("acc-1") { it })
        unexecutedOnly.accept("""{"type":"response.output_item.added","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"run_tool","arguments":""}}""")
        unexecutedOnly.accept("""{"type":"response.function_call_arguments.done","item_id":"fc_1","output_index":0,"arguments":"{\"k\":1}"}""")
        unexecutedOnly.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"function_call","id":"fc_1","call_id":"call_1","name":"run_tool","arguments":"{\"k\":1}"}}""")
        unexecutedOnly.accept("""{"type":"response.image_generation_call.failed","item_id":"im_1","output_index":1}""")
        val err = assertThrows(HttpException::class.java) {
            unexecutedOnly.accept("""{"type":"response.completed","response":{"id":"r_n4_1","status":"completed","output":[]}}""")
        }
        assertEquals("Image generation failed", err.message)
        assertEquals(
            CodexExplicitFailureKind.IMAGE_GENERATION_FAILED,
            (err.cause as? CodexExplicitFailureException)?.kind,
        )
        assertNull(unexecutedOnly.finish)

        // 2. Failed image + server-executed function_call (with function_call_output) -> delivered output kept, partial INCOMPLETE
        val serverExecuted = Replay(CodexEvents("acc-1") { it })
        serverExecuted.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"function_call","id":"fc_2","call_id":"call_2","name":"calc","arguments":"{}"}}""")
        serverExecuted.accept("""{"type":"response.output_item.done","output_index":1,"item":{"type":"function_call_output","call_id":"call_2","output":"42"}}""")
        serverExecuted.accept("""{"type":"response.image_generation_call.failed","item_id":"im_2","output_index":2}""")
        serverExecuted.accept("""{"type":"response.completed","response":{"id":"r_n4_2","status":"completed","output":[]}}""")
        assertEquals(IMAGE_GENERATION_FAILED_FINISH_REASON, serverExecuted.finish?.finishReason)
        assertTrue(serverExecuted.parts.filterIsInstance<UIMessagePart.Tool>().single().isExecuted)

        // 3. Failed image + ServerTool with non-null output -> delivered output kept, partial INCOMPLETE
        val serverTool = Replay(CodexEvents("acc-1") { it })
        serverTool.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"web_search_call","id":"ws_1","status":"completed","output":{"hits":3}}}""")
        serverTool.accept("""{"type":"response.image_generation_call.failed","item_id":"im_3","output_index":1}""")
        serverTool.accept("""{"type":"response.completed","response":{"id":"r_n4_3","status":"completed","output":[]}}""")
        assertEquals(IMAGE_GENERATION_FAILED_FINISH_REASON, serverTool.finish?.finishReason)
        assertEquals(1, serverTool.parts.filterIsInstance<UIMessagePart.ServerTool>().size)

        // 4. Normal Codex turn with ONLY confirmed function_call (no image failure) still succeeds normally
        val normalToolTurn = Replay(CodexEvents("acc-1") { it })
        normalToolTurn.accept("""{"type":"response.output_item.done","output_index":0,"item":{"type":"function_call","id":"fc_3","call_id":"call_3","name":"read_file","arguments":"{}"}}""")
        normalToolTurn.accept("""{"type":"response.completed","response":{"id":"r_n4_4","status":"completed","output":[]}}""")
        assertEquals("completed", normalToolTurn.finish?.finishReason)
        assertEquals(listOf("read_file"), normalToolTurn.parts.filterIsInstance<UIMessagePart.Tool>().map { it.toolName })
    }
}
