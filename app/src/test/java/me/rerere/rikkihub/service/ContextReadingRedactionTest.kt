package me.rerere.rikkihub.service

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class ContextReadingRedactionTest {

    @Test
    fun `redactedExport masks codex image and account fields while preserving ordinary request fields`() {
        val rawJson = """
            {
              "model": "gpt-5.4",
              "prompt": "draw a sunny valley",
              "chatgpt_account_id": "acct_secret_12345",
              "ChatGPT-Account-Id": "acct_header_99999",
              "codex_account": "codex_user_key_77",
              "output": [
                {
                  "type": "image_generation_call",
                  "status": "completed",
                  "revised_prompt": "A detailed oil painting of a sunny alpine valley",
                  "partial_image_b64": "PARTIAL_BASE64_SECRET_PAYLOAD",
                  "b64_json": "FINAL_B64_JSON_SECRET_PAYLOAD"
                }
              ],
              "tools": [
                {
                  "type": "image_generation"
                }
              ]
            }
        """.trimIndent()

        val request = RecordedRequest(
            conversationId = Uuid.random(),
            record = ContextRecord(
                id = "rec-1",
                group = "chat",
                role = "assistant",
                source = "codex",
                anchor = "",
                createdAt = 0L,
                locked = false,
                failed = false,
                finished = true,
                entries = emptyList(),
            ),
            entry = null,
            parts = emptyList(),
            raw = rawJson,
            omitted = emptyList(),
            available = emptyList(),
            cliVersion = null,
            partial = false,
        )

        val redacted = request.redactedExport()
        assertFalse(redacted.contains("acct_secret_12345"))
        assertFalse(redacted.contains("acct_header_99999"))
        assertFalse(redacted.contains("codex_user_key_77"))
        assertFalse(redacted.contains("detailed oil painting"))
        assertFalse(redacted.contains("PARTIAL_BASE64_SECRET_PAYLOAD"))
        assertFalse(redacted.contains("FINAL_B64_JSON_SECRET_PAYLOAD"))

        val parsed = Json.parseToJsonElement(redacted).jsonObject
        assertEquals("gpt-5.4", parsed["model"]?.jsonPrimitive?.content)
        assertEquals("draw a sunny valley", parsed["prompt"]?.jsonPrimitive?.content)
        assertEquals("[…]", parsed["chatgpt_account_id"]?.jsonPrimitive?.content)
        assertEquals("[…]", parsed["ChatGPT-Account-Id"]?.jsonPrimitive?.content)
        assertEquals("[…]", parsed["codex_account"]?.jsonPrimitive?.content)

        val item = parsed["output"]!!.jsonArray.single().jsonObject
        assertEquals("image_generation_call", item["type"]?.jsonPrimitive?.content)
        assertEquals("completed", item["status"]?.jsonPrimitive?.content)
        assertFalse("revised_prompt" in item)
        assertFalse("partial_image_b64" in item)
        assertFalse("b64_json" in item)

        val tool = parsed["tools"]!!.jsonArray.single().jsonObject
        assertEquals("image_generation", tool["type"]?.jsonPrimitive?.content)
    }

    @Test
    fun `redactedExport whitelist projects image_generation_call and redacts prefixed embedded json without harming normal results`() {
        val rawJson = """
            {
              "model": "gpt-5.4",
              "input": [
                {
                  "type": "image_generation_call",
                  "id": "im_direct_secret",
                  "status": "completed",
                  "output_format": "png",
                  "size": "1024x1024",
                  "quality": "medium",
                  "background": "transparent",
                  "action": "edit",
                  "result": "DIRECT_IMAGE_BASE64_SECRET",
                  "mask": "DIRECT_MASK_SECRET",
                  "input_image_mask": {"image_url": "data:image/png;base64,MASK_URI_SECRET"},
                  "revised_prompt": "DIRECT_PROMPT_SECRET",
                  "partial_image_b64": "DIRECT_PARTIAL_SECRET",
                  "b64_json": "DIRECT_B64_SECRET",
                  "extra_private": "DIRECT_EXTRA_SECRET"
                },
                {
                  "type": "function_call_output",
                  "output": "tool output: {\"type\":\"image_generation_call\",\"id\":\"im_nested_id\",\"status\":\"completed\",\"output_format\":\"webp\",\"result\":\"NESTED_EMBEDDED_SECRET\",\"mask\":\"NESTED_MASK_SECRET\"}"
                },
                {
                  "type": "function_call_output",
                  "output": "tool output: {\"type\":\"tool_result\",\"status\":\"ok\",\"result\":\"NORMAL_FUNCTION_RESULT_77\"}"
                }
              ]
            }
        """.trimIndent()

        val request = RecordedRequest(
            conversationId = Uuid.random(),
            record = ContextRecord(
                id = "rec-2",
                group = "chat",
                role = "assistant",
                source = "codex",
                anchor = "",
                createdAt = 0L,
                locked = false,
                failed = false,
                finished = true,
                entries = emptyList(),
            ),
            entry = null,
            parts = emptyList(),
            raw = rawJson,
            omitted = emptyList(),
            available = emptyList(),
            cliVersion = null,
            partial = false,
        )

        val redacted = request.redactedExport()
        for (secret in listOf(
            "im_direct_secret",
            "DIRECT_IMAGE_BASE64_SECRET",
            "DIRECT_MASK_SECRET",
            "MASK_URI_SECRET",
            "DIRECT_PROMPT_SECRET",
            "DIRECT_PARTIAL_SECRET",
            "DIRECT_B64_SECRET",
            "DIRECT_EXTRA_SECRET",
            "im_nested_id",
            "NESTED_EMBEDDED_SECRET",
            "NESTED_MASK_SECRET",
        )) {
            assertFalse("Leaked $secret in $redacted", redacted.contains(secret))
        }

        val parsed = Json.parseToJsonElement(redacted).jsonObject
        val input = parsed["input"]!!.jsonArray
        val directImg = input[0].jsonObject
        assertEquals(
            setOf("type", "status", "output_format", "size", "quality", "background", "action"),
            directImg.keys,
        )

        val nestedImgStr = input[1].jsonObject["output"]!!.jsonPrimitive.content
        assertTrue(nestedImgStr.startsWith("tool output: "))
        val nestedImgObj = Json.parseToJsonElement(nestedImgStr.removePrefix("tool output: ")).jsonObject
        assertEquals(setOf("type", "status", "output_format"), nestedImgObj.keys)

        val normalStr = input[2].jsonObject["output"]!!.jsonPrimitive.content
        assertTrue(normalStr.contains("NORMAL_FUNCTION_RESULT_77"))
    }
}
