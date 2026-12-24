package me.rerere.ai.provider

import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.util.json
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TextRequestCaptureTest {
    private fun project(body: kotlinx.serialization.json.JsonObject): kotlinx.serialization.json.JsonObject {
        val capture = TextRequestCapture(
            model = "gpt-5.4",
            attempt = 1,
            customBody = emptyList(),
            record = { _, _, _, _, _ -> },
        )
        val buffer = Buffer()
        capture.writeCodexProjection(body, buffer)
        return json.parseToJsonElement(buffer.readUtf8()).jsonObject
    }

    @Test
    fun `codex projection keeps structured input_image readable without leaking url or base64`() {
        val body = buildJsonObject {
            put("model", "gpt-5.4")
            put("input", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("content", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "input_text")
                            put("text", "Please edit this image")
                        })
                        add(buildJsonObject {
                            put("type", "input_image")
                            put("image_url", "data:image/png;base64,SECRET_IMAGE_PAYLOAD_123")
                            put("detail", "original")
                        })
                    })
                })
            })
            put("tools", buildJsonArray {
                add(buildJsonObject {
                    put("type", "image_generation")
                    put("model", "should-not-leak")
                })
            })
        }

        val projected = project(body)
        val serialized = projected.toString()
        assertFalse(serialized.contains("SECRET_IMAGE_PAYLOAD_123"))
        assertFalse(serialized.contains("should-not-leak"))

        val content = projected["input"]!!.jsonArray.single().jsonObject["content"]!!.jsonArray
        assertEquals("input_text", content[0].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("Please edit this image", content[0].jsonObject["text"]?.jsonPrimitive?.content)
        assertEquals(buildJsonObject { put("type", "input_image") }, content[1].jsonObject)

        val tool = projected["tools"]!!.jsonArray.single().jsonObject
        assertEquals(buildJsonObject { put("type", "image_generation") }, tool)
    }

    @Test
    fun `codex projection redacts direct image_generation_call and nested media fields without harming normal results`() {
        val nestedImageCall = buildJsonObject {
            put("type", "image_generation_call")
            put("id", "im_nested")
            put("status", "completed")
            put("result", "NESTED_IMAGE_RESULT_SECRET")
            put("revised_prompt", "NESTED_REVISED_PROMPT_SECRET")
            put("partial_image_b64", "NESTED_PARTIAL_B64_SECRET")
            put("b64_json", "NESTED_B64_JSON_SECRET")
        }.toString()

        val normalToolOutput = buildJsonObject {
            put("type", "tool_result")
            put("status", "ok")
            put("result", "NORMAL_FUNCTION_RESULT_42")
        }.toString()

        val body = buildJsonObject {
            put("model", "gpt-5.4")
            put("input", buildJsonArray {
                add(buildJsonObject {
                    put("type", "image_generation_call")
                    put("id", "im_direct")
                    put("status", "completed")
                    put("result", "DIRECT_IMAGE_RESULT_SECRET")
                    put("revised_prompt", "DIRECT_REVISED_PROMPT_SECRET")
                })
                add(buildJsonObject {
                    put("type", "function_call_output")
                    put("call_id", "call_1")
                    put("output", nestedImageCall)
                })
                add(buildJsonObject {
                    put("type", "function_call_output")
                    put("call_id", "call_2")
                    put("output", normalToolOutput)
                })
                add(buildJsonObject {
                    put("role", "user")
                    put("content", "The result: 42 looks great.")
                })
            })
        }

        val projected = project(body)
        val serialized = projected.toString()

        assertFalse(serialized.contains("DIRECT_IMAGE_RESULT_SECRET"))
        assertFalse(serialized.contains("DIRECT_REVISED_PROMPT_SECRET"))
        assertFalse(serialized.contains("NESTED_IMAGE_RESULT_SECRET"))
        assertFalse(serialized.contains("NESTED_REVISED_PROMPT_SECRET"))
        assertFalse(serialized.contains("NESTED_PARTIAL_B64_SECRET"))
        assertFalse(serialized.contains("NESTED_B64_JSON_SECRET"))

        val input = projected["input"]!!.jsonArray
        assertEquals("[redacted]", input[0].jsonPrimitive.content)

        val nestedOut = json.parseToJsonElement(
            input[1].jsonObject["output"]!!.jsonPrimitive.content
        ).jsonObject
        assertEquals("image_generation_call", nestedOut["type"]?.jsonPrimitive?.content)
        assertEquals("completed", nestedOut["status"]?.jsonPrimitive?.content)
        assertFalse("id" in nestedOut)
        assertFalse("result" in nestedOut)
        assertFalse("revised_prompt" in nestedOut)
        assertFalse("partial_image_b64" in nestedOut)
        assertFalse("b64_json" in nestedOut)

        val normalOut = json.parseToJsonElement(
            input[2].jsonObject["output"]!!.jsonPrimitive.content
        ).jsonObject
        assertEquals("NORMAL_FUNCTION_RESULT_42", normalOut["result"]?.jsonPrimitive?.content)

        assertEquals("The result: 42 looks great.", input[3].jsonObject["content"]?.jsonPrimitive?.content)
    }

    @Test
    fun `codex projection redacts tool output array input_image and multiline nested json`() {
        val multilineToolOutput = buildString {
            appendLine("""{"type":"tool_result","result":"KEEP_ME_1"}""")
            append("""{"type":"image_generation_call","result":"SECRET_MULTI_LINE_RESULT","revised_prompt":"SECRET_MULTI_PROMPT"}""")
        }
        val body = buildJsonObject {
            put("model", "gpt-5.4")
            put("input", buildJsonArray {
                add(buildJsonObject {
                    put("type", "function_call_output")
                    put("call_id", "call_arr")
                    put("output", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "input_text")
                            put("text", multilineToolOutput)
                        })
                        add(buildJsonObject {
                            put("type", "input_image")
                            put("image_url", "file:///data/user/0/me.rerere.rikkihub/files/upload/secret.png")
                        })
                    })
                })
            })
        }

        val projected = project(body)
        val serialized = projected.toString()
        assertFalse(serialized.contains("SECRET_MULTI_LINE_RESULT"))
        assertFalse(serialized.contains("SECRET_MULTI_PROMPT"))
        assertFalse(serialized.contains("/data/user/0/"))
        assertTrue(serialized.contains("KEEP_ME_1"))

        val outputArr = projected["input"]!!.jsonArray.single().jsonObject["output"]!!.jsonArray
        assertEquals(buildJsonObject { put("type", "input_image") }, outputArr[1].jsonObject)
    }

    @Test
    fun `image_generation_call whitelist projection and prefixed embedded json preserve normal output`() {
        val prefixedEmbedded =
            """tool output: {"type":"image_generation_call","id":"im_secret_id","status":"completed","output_format":"webp","size":"1024x1024","quality":"high","background":"opaque","action":"generate","result":"SECRET_RAW_IMAGE","mask":"SECRET_MASK_BYTES","input_image_mask":{"image_url":"data:image/png;base64,MASK_SECRET"},"revised_prompt":"SECRET_REVISED","partial_image_b64":"SECRET_PARTIAL","b64_json":"SECRET_B64_JSON","unknown_secret":"SECRET_UNKNOWN"}"""
        val prefixedNormal = """tool output: {"type":"tool_result","status":"ok","result":"KEEP_NORMAL_RESULT_99"}"""

        val body = buildJsonObject {
            put("model", "gpt-5.4")
            put("input", buildJsonArray {
                add(buildJsonObject {
                    put("type", "function_call_output")
                    put("call_id", "call_prefixed_img")
                    put("output", prefixedEmbedded)
                })
                add(buildJsonObject {
                    put("type", "function_call_output")
                    put("call_id", "call_prefixed_ok")
                    put("output", prefixedNormal)
                })
            })
        }

        val projected = project(body)
        val serialized = projected.toString()
        for (secret in listOf(
            "im_secret_id",
            "SECRET_RAW_IMAGE",
            "SECRET_MASK_BYTES",
            "MASK_SECRET",
            "SECRET_REVISED",
            "SECRET_PARTIAL",
            "SECRET_B64_JSON",
            "SECRET_UNKNOWN",
        )) {
            assertFalse("Leaked $secret in $serialized", serialized.contains(secret))
        }

        val input = projected["input"]!!.jsonArray
        val imgOutText = input[0].jsonObject["output"]!!.jsonPrimitive.content
        assertTrue(imgOutText.startsWith("tool output: "))
        val imgJson = json.parseToJsonElement(imgOutText.removePrefix("tool output: ")).jsonObject
        assertEquals(
            setOf("type", "status", "output_format", "size", "quality", "background", "action"),
            imgJson.keys,
        )
        assertEquals("webp", imgJson["output_format"]?.jsonPrimitive?.content)
        assertEquals("1024x1024", imgJson["size"]?.jsonPrimitive?.content)
        assertEquals("high", imgJson["quality"]?.jsonPrimitive?.content)
        assertEquals("opaque", imgJson["background"]?.jsonPrimitive?.content)
        assertEquals("generate", imgJson["action"]?.jsonPrimitive?.content)

        val okOutText = input[1].jsonObject["output"]!!.jsonPrimitive.content
        assertEquals(prefixedNormal, okOutText)
    }

    @Test
    fun `sanitizeErrorText redacts long URL-safe base64 avoids email regex backtracking and keeps normal errors intact`() {
        // 1. Long URL-safe Base64 (200+ chars containing '-' and '_') is redacted
        val urlSafeUnpadded = "iVBORw0KGgoAAAANSUhEUg-_".repeat(10) // 240 chars with '-' and '_'
        val urlSafePadded = "AbCdEfGh0123456789-_".repeat(11) + "==" // 222 chars with '-' '_' '=='
        val sanitizedUrlSafe = TextRequestCapture.sanitizeErrorText(
            "Gateway error for $urlSafeUnpadded and $urlSafePadded."
        )
        assertFalse("Leaked unpadded URL-safe base64: $sanitizedUrlSafe", sanitizedUrlSafe.contains(urlSafeUnpadded))
        assertFalse("Leaked padded URL-safe base64: $sanitizedUrlSafe", sanitizedUrlSafe.contains(urlSafePadded))
        assertTrue("Expected redaction marker: $sanitizedUrlSafe", sanitizedUrlSafe.contains("[redacted"))
        assertTrue("Expected readable prefix preserved: $sanitizedUrlSafe", sanitizedUrlSafe.startsWith("Gateway error for "))

        // 2. 50,000-char URL-safe base64 AND 50,000-char non-base64 dot-separated string without '@' complete fast (<200ms)
        val hugeUrlSafe = "Ab01-_Xy98".repeat(5_000)
        val t0 = System.nanoTime()
        val hugeUrlSafeOut = TextRequestCapture.sanitizeErrorText("Failed: $hugeUrlSafe")
        val elapsedUrlSafeMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("50k URL-safe base64 took ${elapsedUrlSafeMs}ms (>= 200ms)", elapsedUrlSafeMs < 200L)
        assertFalse(hugeUrlSafeOut.contains("Ab01-_Xy98"))
        assertTrue(hugeUrlSafeOut.contains("[redacted"))

        val hugeNoAt = "a.b.c.d.e.".repeat(5_000) // 50,000 chars with '.' in email local-part class, NO '@'
        val t1 = System.nanoTime()
        val hugeNoAtOut = TextRequestCapture.sanitizeErrorText(hugeNoAt)
        val elapsedNoAtMs = (System.nanoTime() - t1) / 1_000_000L
        assertTrue("50k no-@ string caused backtracking: ${elapsedNoAtMs}ms (>= 200ms)", elapsedNoAtMs < 200L)
        assertTrue(hugeNoAtOut.length <= 360)

        // 3. Regular email, sk-, Bearer, image_generation_call 7-field whitelist, and normal descriptive error stay accurate
        val mixed = TextRequestCapture.sanitizeErrorText(
            """Contact alice.dev+tag@sub.example.com with Bearer tok_999 and sk-abc1234567890xyz for {"type":"image_generation_call","id":"im_9","status":"failed","output_format":"png","result":"SECRET_IMG","revised_prompt":"SECRET_PROMPT"}."""
        )
        for (secret in listOf(
            "alice.dev+tag@sub.example.com",
            "tok_999",
            "sk-abc1234567890xyz",
            "im_9",
            "SECRET_IMG",
            "SECRET_PROMPT",
        )) {
            assertFalse("Leaked $secret in $mixed", mixed.contains(secret))
        }
        assertTrue(mixed.contains("image_generation_call"))
        assertTrue(mixed.contains("output_format"))

        val normalError = "Unsupported parameter complexity for model gpt-5.4 on /v1/responses (code image_generation_user_error)."
        assertEquals(normalError, TextRequestCapture.sanitizeErrorText(normalError))
    }
}
