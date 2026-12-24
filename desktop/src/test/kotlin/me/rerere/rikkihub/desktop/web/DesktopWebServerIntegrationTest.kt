package me.rerere.rikkihub.desktop.web

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import me.rerere.rikkihub.desktop.DesktopCliArgs
import me.rerere.rikkihub.desktop.DesktopServer
import me.rerere.rikkihub.desktop.storage.DEFAULT_DESKTOP_ASSISTANT_ID
import me.rerere.rikkihub.desktop.storage.DesktopConversationStore
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

class DesktopWebServerIntegrationTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var client: OkHttpClient
    private lateinit var mockOpenAi: MockOpenAiServer
    private val json = Json { ignoreUnknownKeys = true }

    @Before
    fun setUp() {
        client = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(10, TimeUnit.SECONDS)
            .build()
        mockOpenAi = MockOpenAiServer()
    }

    @After
    fun tearDown() {
        mockOpenAi.close()
        client.dispatcher.executorService.shutdownNow()
        client.connectionPool.evictAll()
    }

    // ---------- 1. Health, snapshot, Origin guard, static assets, unknown /api 404 ----------

    @Test
    fun healthSnapshotOriginGuardAndBundledAssets() = runBlocking {
        val dataDir = tempFolder.newFolder("health-origin").toPath()
        val server = DesktopServer.start(dataDir = dataDir, explicitPort = 0)
        try {
            // /api/health & nosniff header
            get(server.url, "/api/health").use { resp ->
                assertEquals(200, resp.code)
                assertEquals("nosniff", resp.header("X-Content-Type-Options"))
                assertEquals("ok", json.parseToJsonElement(resp.body.string()).jsonObject["status"]?.jsonPrimitive?.content)
            }

            // /api/auth/status
            get(server.url, "/api/auth/status").use { resp ->
                assertEquals(200, resp.code)
                val obj = json.parseToJsonElement(resp.body.string()).jsonObject
                assertEquals("disabled", obj["authState"]?.jsonPrimitive?.content)
                assertFalse(obj["jwtEnabled"]!!.jsonPrimitive.boolean)
            }

            // /api/settings/snapshot contains runtime & required non-null fields
            get(server.url, "/api/settings/snapshot").use { resp ->
                assertEquals(200, resp.code)
                val snap = json.parseToJsonElement(resp.body.string()).jsonObject
                val runtime = snap["runtime"]!!.jsonObject
                assertEquals("desktop", runtime["host"]?.jsonPrimitive?.content)
                assertEquals("server", runtime["draftStorage"]?.jsonPrimitive?.content)
                assertTrue("chat" in runtime["capabilities"]!!.jsonArray.map { it.jsonPrimitive.content })
                assertEquals(DEFAULT_DESKTOP_ASSISTANT_ID.toString(), snap["assistantId"]?.jsonPrimitive?.content)
            }

            // Forged cross-origin Origin header must be denied 403 WEB_ORIGIN_DENIED
            val evilReq = Request.Builder()
                .url("${server.url}/api/settings/snapshot")
                .header("Origin", "http://evil.example")
                .get()
                .build()
            client.newCall(evilReq).execute().use { resp ->
                assertEquals(403, resp.code)
                val body = resp.body.string()
                assertTrue("Expected WEB_ORIGIN_DENIED, got: $body", body.contains("WEB_ORIGIN_DENIED"))
            }

            // Same-origin Origin header succeeds
            val sameOriginReq = Request.Builder()
                .url("${server.url}/api/settings/snapshot")
                .header("Origin", server.url)
                .get()
                .build()
            client.newCall(sameOriginReq).execute().use { resp ->
                assertEquals(200, resp.code)
            }

            // /api/work is NOT mounted -> JSON 404 (not SPA HTML)
            get(server.url, "/api/work").use { resp ->
                assertEquals(404, resp.code)
                val body = resp.body.string()
                assertTrue(body.contains("Not Found"))
            }

            // /api/conversations/{id}/configuration-results -> []
            get(server.url, "/api/conversations/${Uuid.random()}/configuration-results").use { resp ->
                assertEquals(200, resp.code)
                assertEquals(0, json.parseToJsonElement(resp.body.string()).jsonArray.size)
            }

            // Bundled mermaid.min.js & ai-icon (bundled + fallback SVG + fallback=none 204)
            get(server.url, "/api/vendor/mermaid.min.js").use { resp ->
                assertEquals(200, resp.code)
                assertTrue(resp.body.bytes().size > 100_000)
            }
            get(server.url, "/api/ai-icon?name=gpt-4o").use { resp ->
                assertEquals(200, resp.code)
                assertTrue(resp.body.string().contains("<svg"))
            }
            get(server.url, "/api/ai-icon?name=unknown-custom-xyz").use { resp ->
                assertEquals(200, resp.code)
                assertTrue(resp.body.string().contains("<svg"))
            }
            get(server.url, "/api/ai-icon?name=unknown-custom-xyz&fallback=none").use { resp ->
                assertEquals(204, resp.code)
            }

            // SPA index.html served at /
            get(server.url, "/").use { resp ->
                assertEquals(200, resp.code)
                assertTrue(resp.body.string().contains("<!DOCTYPE html>", ignoreCase = true))
            }
        } finally {
            server.shutdown()
        }
    }

    // ---------- 2. Stateless probe, atomic onboarding, slots (204), assistant PATCH ----------

    @Test
    fun onboardingProbeSetupSlotsAndAssistantDiffPatch() = runBlocking {
        val dataDir = tempFolder.newFolder("onboarding-slots").toPath()
        val server = DesktopServer.start(dataDir = dataDir, explicitPort = 0)
        try {
            // 1. Stateless probe with empty API key & loopback 127.0.0.1 URL
            postJson(
                server.url,
                "/api/desktop/providers/probe-models",
                """{"type":"openai","baseUrl":"${mockOpenAi.baseUrl}","apiKey":"","customHeaders":[]}""",
            ).use { resp ->
                assertEquals(200, resp.code)
                val obj = json.parseToJsonElement(resp.body.string()).jsonObject
                assertEquals(JsonNull, obj["error"])
                val models = obj["models"]!!.jsonArray
                assertEquals(2, models.size)
                assertEquals("mock-gpt-4o", models[0].jsonObject["modelId"]?.jsonPrimitive?.content)
            }

            // Verify zero dirty providers were written to SQLite by probe
            get(server.url, "/api/settings/snapshot").use { resp ->
                val snap = json.parseToJsonElement(resp.body.string()).jsonObject
                assertEquals(0, snap["providers"]!!.jsonArray.size)
            }

            // 2. Atomic onboarding setup with secret key & custom header
            val secretKey = "sk-desktop-onboarding-secret-9999"
            val secretHeader = "Bearer gateway-secret-header-7777"
            val onboardingBody = buildJsonObject {
                put("type", "openai")
                put("name", "Local Mock")
                put("baseUrl", mockOpenAi.baseUrl)
                put("apiKey", secretKey)
                put("modelId", "mock-gpt-4o")
                put("displayName", "Mock GPT-4o")
                put("customHeaders", buildJsonArray {
                    add(buildJsonObject {
                        put("name", "X-Custom-Gateway")
                        put("value", secretHeader)
                    })
                })
            }.toString()

            lateinit var providerId: String
            lateinit var modelId: String
            postJson(server.url, "/api/desktop/onboarding/setup", onboardingBody).use { resp ->
                assertEquals(200, resp.code)
                val raw = resp.body.string()
                // Zero plaintext secrets in onboarding response
                assertFalse("Leaked apiKey!", raw.contains(secretKey))
                assertFalse("Leaked customHeader value!", raw.contains(secretHeader))

                val obj = json.parseToJsonElement(raw).jsonObject
                val provider = obj["provider"]!!.jsonObject
                val model = obj["model"]!!.jsonObject
                val settings = obj["settings"]!!.jsonObject
                providerId = provider["id"]!!.jsonPrimitive.content
                modelId = model["id"]!!.jsonPrimitive.content

                assertEquals("", provider["apiKey"]?.jsonPrimitive?.content)
                assertTrue(provider["apiKeyConfigured"]!!.jsonPrimitive.boolean)
                assertEquals(modelId, settings["chatModelId"]?.jsonPrimitive?.content)
            }

            // 3. Add a second model via /api/providers/{id}/models and assign via PUT /api/providers/antigravity-cli/slots/{slot}
            val secondModelId: String
            postJson(
                server.url,
                "/api/providers/$providerId/models",
                """{"modelId":"mock-deepseek-r1","displayName":"DeepSeek R1","type":"CHAT"}""",
            ).use { resp ->
                assertEquals(201, resp.code)
                secondModelId = json.parseToJsonElement(resp.body.string()).jsonObject["id"]!!.jsonPrimitive.content
            }

            putJson(
                server.url,
                "/api/providers/antigravity-cli/slots/title",
                """{"modelId":"$secondModelId","cliEffort":null}""",
            ).use { resp ->
                assertEquals(204, resp.code)
            }

            putJson(
                server.url,
                "/api/providers/antigravity-cli/slots/assistant?id=$DEFAULT_DESKTOP_ASSISTANT_ID",
                """{"modelId":"$secondModelId","cliEffort":null}""",
            ).use { resp ->
                assertEquals(204, resp.code)
            }

            get(server.url, "/api/settings/snapshot").use { resp ->
                val raw = resp.body.string()
                assertFalse(raw.contains(secretKey))
                assertFalse(raw.contains(secretHeader))
                val snap = json.parseToJsonElement(raw).jsonObject
                assertEquals(secondModelId, snap["titleModelId"]?.jsonPrimitive?.content)
                val assistant = snap["assistants"]!!.jsonArray[0].jsonObject
                assertEquals(secondModelId, assistant["chatModelId"]?.jsonPrimitive?.content)
            }

            // 4. PATCH /api/assistants/{id} with {changes, removed} updating promptPreset
            val patchBody = buildJsonObject {
                put("changes", buildJsonObject {
                    put("name", "Desktop Coder")
                    put("allowConversationSystemPrompt", true)
                    put("promptPreset", buildJsonObject {
                        put("prompts", buildJsonArray {
                            add(buildJsonObject {
                                put("identifier", "main")
                                put("name", "Main Prompt")
                                put("role", "system")
                                put("content", "You are a concise Linux expert.")
                                put("system_prompt", true)
                                put("marker", false)
                            })
                        })
                    })
                })
                put("removed", buildJsonObject {})
            }.toString()

            patchJson(server.url, "/api/assistants/$DEFAULT_DESKTOP_ASSISTANT_ID", patchBody).use { resp ->
                assertEquals(200, resp.code)
                val obj = json.parseToJsonElement(resp.body.string()).jsonObject
                assertEquals("Desktop Coder", obj["name"]?.jsonPrimitive?.content)
                assertTrue(obj["allowConversationSystemPrompt"]!!.jsonPrimitive.boolean)
                val mainPrompt = obj["promptPreset"]!!.jsonObject["prompts"]!!.jsonArray[0].jsonObject["content"]?.jsonPrimitive?.content
                assertEquals("You are a concise Linux expert.", mainPrompt)
            }
        } finally {
            server.shutdown()
        }
    }

    // ---------- 3. Full E2E Streaming Chat, Think Tags, 429 Retry, Cancel Retention, Branching, Undo, Soft-delete ----------

    @Test
    fun endToEndStreamingChatThinkRetryCancelBranchingAndSyncChain() = runBlocking {
        val dataDir = tempFolder.newFolder("e2e-chat").toPath()
        val server = DesktopServer.start(dataDir = dataDir, explicitPort = 0)
        try {
            // Setup provider with custom header & empty key
            setupMockProvider(
                server = server,
                customHeaders = listOf("X-Custom-Gateway" to "gateway-ok-token-1234"),
            )

            // Script: first request returns 429 Retry-After: 1, retry streams <think> + body; title request returns title
            mockOpenAi.enqueueChatScript(
                MockOpenAiServer.ChatScript.RateLimit(retryAfterSeconds = 1),
                MockOpenAiServer.ChatScript.StreamingChunks(
                    chunks = listOf("<think>先思考", "一下</think>", "你好，", "Linux 桌面！"),
                    delayPerChunkMs = 25L,
                ),
                MockOpenAiServer.ChatScript.NonStreamingText("桌面首聊"),
            )

            val convId = Uuid.random()
            val webOp = Uuid.random()
            // Send first message with client pre-generated UUID & ! prefix (verifying no false blocking)
            val sendBody = buildJsonObject {
                put("parts", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", "!帮我介绍一下 RikkiHub")
                    })
                })
                put("webOperation", webOp.toString())
                put("answer", true)
            }.toString()

            postJson(server.url, "/api/conversations/$convId/messages", sendBody).use { resp ->
                assertEquals(202, resp.code)
                assertEquals("accepted", json.parseToJsonElement(resp.body.string()).jsonObject["status"]?.jsonPrimitive?.content)
            }

            // Duplicate webOperation is idempotent
            postJson(server.url, "/api/conversations/$convId/messages", sendBody).use { resp ->
                assertEquals(202, resp.code)
            }
            get(server.url, "/api/conversations/$convId/send-receipt/$webOp").use { resp ->
                assertEquals(200, resp.code)
                val obj = json.parseToJsonElement(resp.body.string()).jsonObject
                assertTrue(obj["accepted"]!!.jsonPrimitive.boolean)
                assertEquals("APPLIED", obj["phase"]?.jsonPrimitive?.content)
            }

            // Attach SSE stream and verify strictly monotonic seq, node_update invariants, errors replay, completion
            val sseEvents = CopyOnWriteArrayList<Pair<String, JsonObject>>()
            val finishedLatch = CountDownLatch(1)
            val sseCall = client.newCall(
                Request.Builder().url("${server.url}/api/conversations/$convId/stream?feedback=true").get().build(),
            )
            val sseThread = thread(isDaemon = true) {
                try {
                    sseCall.execute().use { resp ->
                        assertEquals(200, resp.code)
                        val reader = BufferedReader(InputStreamReader(resp.body.byteStream(), Charsets.UTF_8))
                        var currentEvent = "message"
                        while (true) {
                            val line = reader.readLine() ?: break
                            when {
                                line.startsWith("event:") -> currentEvent = line.removePrefix("event:").trim()
                                line.startsWith("data:") -> {
                                    val data = line.removePrefix("data:").trim()
                                    if (data.startsWith("{")) {
                                        val obj = json.parseToJsonElement(data).jsonObject
                                        sseEvents.add(currentEvent to obj)
                                        if ((currentEvent == "node_update" || currentEvent == "snapshot")) {
                                            val gen = if (currentEvent == "snapshot") {
                                                obj["conversation"]!!.jsonObject["isGenerating"]!!.jsonPrimitive.boolean
                                            } else {
                                                obj["isGenerating"]!!.jsonPrimitive.boolean
                                            }
                                            if (!gen) {
                                                val hasAssistant = if (currentEvent == "snapshot") {
                                                    obj["conversation"]!!.jsonObject["messages"]!!.jsonArray.size >= 2
                                                } else {
                                                    obj["nodeIndex"]!!.jsonPrimitive.int >= 1
                                                }
                                                if (hasAssistant) finishedLatch.countDown()
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                    // Expected on call cancel
                }
            }

            assertTrue("Timed out waiting for streaming completion", awaitLatch(finishedLatch, 15))
            sseCall.cancel()
            sseThread.join(2000)

            // Validate SSE invariants: first seq event is snapshot seq=1, strictly monotonic seq, nodeId == node.id
            val seqEvents = sseEvents.filter { it.first == "snapshot" || it.first == "node_update" }
            assertTrue("Expected at least 1 seq event", seqEvents.isNotEmpty())
            assertEquals("snapshot", seqEvents.first().first)
            assertEquals(1L, seqEvents.first().second["seq"]!!.jsonPrimitive.long)
            var lastSeq = 0L
            for ((evt, obj) in seqEvents) {
                val seq = obj["seq"]!!.jsonPrimitive.long
                assertEquals("Non-monotonic seq on $evt", lastSeq + 1, seq)
                lastSeq = seq
                if (evt == "node_update") {
                    assertEquals(obj["nodeId"]!!.jsonPrimitive.content, obj["node"]!!.jsonObject["id"]!!.jsonPrimitive.content)
                    assertNotNull(obj["replyEpoch"])
                    assertNotNull(obj["pathStamp"])
                    assertNotNull(obj["replyPathKey"])
                    assertNotNull(obj["serverTime"])
                }
            }

            // Wait briefly for async title generation to commit
            waitUntil(5000L) {
                server.conversationStore.getConversationTitle(convId)?.isNotBlank() == true
            }
            get(server.url, "/api/conversations/$convId/title").use { resp ->
                assertEquals(200, resp.code)
                assertEquals("no-store", resp.header("Cache-Control"))
                assertEquals("桌面首聊", json.parseToJsonElement(resp.body.string()).jsonObject["title"]?.jsonPrimitive?.content)
            }

            // Verify custom header passthrough on Mock OpenAI (both initial 429 and retry)
            assertTrue("Expected at least 2 chat requests (429 + retry)", mockOpenAi.capturedChatRequests.size >= 2)
            assertEquals("gateway-ok-token-1234", mockOpenAi.capturedChatRequests[0].header("X-Custom-Gateway"))

            // Verify <think> block was transformed into Reasoning + Text parts
            val detail = getJson(server.url, "/api/conversations/$convId")
            val nodes = detail["messages"]!!.jsonArray
            assertEquals(2, nodes.size)
            val assistantMsg = nodes[1].jsonObject["messages"]!!.jsonArray[0].jsonObject
            val parts = assistantMsg["parts"]!!.jsonArray
            val reasoningPart = parts.firstOrNull { it.jsonObject["type"]?.jsonPrimitive?.content == "reasoning" }?.jsonObject
            val textPart = parts.firstOrNull { it.jsonObject["type"]?.jsonPrimitive?.content == "text" }?.jsonObject
            assertNotNull("Expected reasoning part from <think>", reasoningPart)
            assertEquals("先思考一下", reasoningPart!!["reasoning"]?.jsonPrimitive?.content)
            assertEquals("你好，Linux 桌面！", textPart?.get("text")?.jsonPrimitive?.content)

            // Verify conversation_sync_changes contains ONLY stable commits (create, reply_complete, metadata_update for title), NO streaming frames
            val changesAfterTurn1 = server.conversationStore.listSyncChanges(convId)
            assertEquals(
                listOf(
                    DesktopConversationStore.CHANGE_CREATE,
                    DesktopConversationStore.CHANGE_REPLY_COMPLETE,
                    DesktopConversationStore.CHANGE_METADATA_UPDATE,
                ),
                changesAfterTurn1.map { it.changeKind },
            )

            // --- Cancellation retention test (partial reasoning + text preserved on POST /stop) ---
            val firstChunkLatch = CountDownLatch(1)
            mockOpenAi.enqueueChatScript(
                MockOpenAiServer.ChatScript.StreamingChunks(
                    chunks = listOf("<think>部分推理</think>半截正文", "不应该被完整输出1", "不应该被完整输出2", "不应该被完整输出3"),
                    delayPerChunkMs = 1500L,
                    onFirstChunkSent = { firstChunkLatch.countDown() },
                ),
            )
            postJson(
                server.url,
                "/api/conversations/$convId/messages",
                """{"parts":[{"type":"text","text":"/请长篇大论"}],"answer":true}""",
            ).use { assertEquals(202, it.code) }

            assertTrue("First chunk never arrived", awaitLatch(firstChunkLatch, 10))
            // Allow stream collector to ingest chunk 0 before stopping
            Thread.sleep(150)
            postJson(server.url, "/api/conversations/$convId/stop", "{}").use { resp ->
                assertEquals(200, resp.code)
                assertEquals("stopped", json.parseToJsonElement(resp.body.string()).jsonObject["status"]?.jsonPrimitive?.content)
            }

            val afterCancel = getJson(server.url, "/api/conversations/$convId")
            assertFalse(afterCancel["isGenerating"]!!.jsonPrimitive.boolean)
            val cancelNodes = afterCancel["messages"]!!.jsonArray
            assertEquals(4, cancelNodes.size)
            val retainedParts = cancelNodes[3].jsonObject["messages"]!!.jsonArray[0].jsonObject["parts"]!!.jsonArray
            val retainedReasoning = retainedParts.firstOrNull { it.jsonObject["type"]?.jsonPrimitive?.content == "reasoning" }?.jsonObject
            val retainedText = retainedParts.firstOrNull { it.jsonObject["type"]?.jsonPrimitive?.content == "text" }?.jsonObject
            assertEquals("部分推理", retainedReasoning?.get("reasoning")?.jsonPrimitive?.content)
            assertNotNull("Expected finishedAt on retained reasoning", retainedReasoning?.get("finishedAt")?.jsonPrimitive?.contentOrNull)
            assertTrue(retainedText?.get("text")?.jsonPrimitive?.content?.contains("半截正文") == true)

            // --- Edit message, Regenerate, Switch Candidate, Delete + Undo Restore ---
            val userMsgId = cancelNodes[0].jsonObject["messages"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content
            val editResp = postJson(
                server.url,
                "/api/conversations/$convId/messages/$userMsgId/edit",
                """{"parts":[{"type":"text","text":"修改后的提问"}]}""",
            ).use { resp ->
                assertEquals(202, resp.code)
                json.parseToJsonElement(resp.body.string()).jsonObject
            }
            assertEquals("accepted", editResp["status"]?.jsonPrimitive?.content)
            assertTrue(editResp["undo"]!!.jsonPrimitive.content.isNotBlank())
            assertTrue(editResp["replyPathKey"]!!.jsonPrimitive.content.isNotBlank())

            // Regenerate assistant node 1 -> creates candidate #2
            val assistantNode1Id = cancelNodes[1].jsonObject["id"]!!.jsonPrimitive.content
            val assistantMsg1Id = cancelNodes[1].jsonObject["messages"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content
            mockOpenAi.enqueueChatScript(
                MockOpenAiServer.ChatScript.StreamingChunks(chunks = listOf("重答候选版本2")),
            )
            postJson(
                server.url,
                "/api/conversations/$convId/regenerate",
                """{"messageId":"$assistantMsg1Id"}""",
            ).use { assertEquals(202, it.code) }

            waitUntil(5000L) {
                val c = server.conversationStore.getConversation(convId)
                c != null && c.messageNodes[1].messages.size == 2 && !server.coordinator.isGenerating(convId)
            }

            // Switch candidate back to index 0
            postJson(
                server.url,
                "/api/conversations/$convId/nodes/$assistantNode1Id/select",
                """{"selectIndex":0}""",
            ).use { assertEquals(202, it.code) }
            val afterSelect = getJson(server.url, "/api/conversations/$convId")
            assertEquals(0, afterSelect["messages"]!!.jsonArray[1].jsonObject["selectIndex"]!!.jsonPrimitive.int)

            // Delete message + undo restore
            val lastMsgId = afterSelect["messages"]!!.jsonArray[3].jsonObject["messages"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content
            val deleteUndo = delete(server.url, "/api/conversations/$convId/messages/$lastMsgId").use { resp ->
                assertEquals(200, resp.code)
                json.parseToJsonElement(resp.body.string()).jsonObject["undo"]!!.jsonPrimitive.content
            }
            assertEquals(3, getJson(server.url, "/api/conversations/$convId")["messages"]!!.jsonArray.size)

            postJson(server.url, "/api/conversations/$convId/messages/restore/$deleteUndo", "{}").use { resp ->
                assertEquals(200, resp.code)
            }
            assertEquals(4, getJson(server.url, "/api/conversations/$convId")["messages"]!!.jsonArray.size)

            // Soft-delete with includeRestore=true -> {"generation":"1"} -> restore
            val deletedGen = delete(server.url, "/api/conversations/$convId?includeRestore=true").use { resp ->
                assertEquals(200, resp.code)
                json.parseToJsonElement(resp.body.string()).jsonObject["generation"]!!.jsonPrimitive.content
            }
            assertEquals("1", deletedGen)
            get(server.url, "/api/conversations/$convId").use { assertEquals(404, it.code) }

            postJson(server.url, "/api/conversations/$convId/restore", """{"generation":"$deletedGen"}""").use { resp ->
                assertEquals(200, resp.code)
            }
            assertEquals(4, getJson(server.url, "/api/conversations/$convId")["messages"]!!.jsonArray.size)
        } finally {
            server.shutdown()
        }
    }

    // ---------- 4. PNG & WebP Upload, Bidirectional URL Mapping, Multimodal Base64, Draft Attachment Protection ----------

    @Test
    fun pngAndWebpUploadMultimodalBase64AndDraftProtection() = runBlocking {
        val dataDir = tempFolder.newFolder("images-e2e").toPath()
        val server = DesktopServer.start(dataDir = dataDir, explicitPort = 0)
        try {
            setupMockProvider(server)

            val pngBytes = createSamplePngBytes(24, 16)
            val webpBytes = createMinimalVp8xWebpBytes(32, 20)

            // Upload PNG
            val pngUpload = uploadFile(server.url, "sample.png", "image/png", pngBytes)
            val pngId = pngUpload["id"]!!.jsonPrimitive.long
            val pngUrl = pngUpload["url"]!!.jsonPrimitive.content
            assertEquals("/api/files/id/$pngId", pngUrl)
            assertEquals("image/png", pngUpload["mime"]?.jsonPrimitive?.content)
            assertNotNull(pngUpload["image"])

            // Upload WebP
            val webpUpload = uploadFile(server.url, "sample.webp", "image/webp", webpBytes)
            val webpId = webpUpload["id"]!!.jsonPrimitive.long
            val webpUrl = webpUpload["url"]!!.jsonPrimitive.content
            assertEquals("/api/files/id/$webpId", webpUrl)
            assertEquals("image/webp", webpUpload["mime"]?.jsonPrimitive?.content)
            assertNotNull("WebP image metadata should be probed via JvmImageCodec", webpUpload["image"])

            // Read both back via /api/files/id/{id}
            get(server.url, pngUrl).use { resp ->
                assertEquals(200, resp.code)
                assertTrue(resp.body.bytes().contentEquals(pngBytes))
            }
            get(server.url, webpUrl).use { resp ->
                assertEquals(200, resp.code)
                assertTrue(resp.body.bytes().contentEquals(webpBytes))
            }

            // Save WebP reference in desktop_drafts -> DELETE /api/files/{webpId} must defer retention instead of deleting!
            val draftBody = buildJsonObject {
                put("upserts", buildJsonArray {
                    add(buildJsonObject {
                        put("scope", "drafts")
                        put("key", "home")
                        put("payload", buildJsonObject {
                            put("text", "草稿附图")
                            put("parts", buildJsonArray {
                                add(buildJsonObject {
                                    put("type", "image")
                                    put("url", webpUrl)
                                })
                            })
                        })
                    })
                })
                put("deletes", buildJsonArray {})
            }.toString()
            putJson(server.url, "/api/desktop/drafts", draftBody).use { assertEquals(200, it.code) }

            delete(server.url, "/api/files/$webpId").use { assertEquals(200, it.code) }
            // File MUST still be readable because it is referenced in desktop_drafts!
            get(server.url, webpUrl).use { resp ->
                assertEquals(200, resp.code)
                assertTrue(resp.body.bytes().contentEquals(webpBytes))
            }
            assertTrue(server.fileStore.listRetentionEntries().isNotEmpty())

            // Send multimodal message carrying BOTH PNG & WebP via /api/files/id/{id}
            mockOpenAi.clearHistory()
            mockOpenAi.enqueueChatScript(
                MockOpenAiServer.ChatScript.StreamingChunks(chunks = listOf("看到了两张图")),
                MockOpenAiServer.ChatScript.NonStreamingText("看图对话"),
            )

            val convId = Uuid.random()
            val msgBody = buildJsonObject {
                put("parts", buildJsonArray {
                    add(buildJsonObject { put("type", "text"); put("text", "请描述这两张图片") })
                    add(buildJsonObject {
                        put("type", "image")
                        put("url", pngUrl)
                        put("metadata", buildJsonObject { put("fileId", pngId) })
                    })
                    add(buildJsonObject {
                        put("type", "image")
                        put("url", webpUrl)
                        put("metadata", buildJsonObject { put("fileId", webpId) })
                    })
                })
                put("answer", true)
            }.toString()

            postJson(server.url, "/api/conversations/$convId/messages", msgBody).use { assertEquals(202, it.code) }
            waitUntil(5000L) {
                val c = server.conversationStore.getConversation(convId)
                c != null && c.messageNodes.size >= 2 && !server.coordinator.isGenerating(convId)
            }

            // Assert Mock OpenAI received real base64 image_url payloads (both PNG and WebP!)
            val chatReqBody = mockOpenAi.capturedChatRequests.first().body
            assertTrue("Expected PNG data URL in OpenAI payload", chatReqBody.contains("data:image/"))
            assertTrue("Expected WebP base64 passthrough in OpenAI payload", chatReqBody.contains("data:image/webp;base64,"))
            assertFalse("Host file:// path must never leak to OpenAI", chatReqBody.contains("file://"))

            // Assert GET /api/conversations/{id} projects stored file:// URLs back to browser /api/files/path/... URLs
            val convDto = getJson(server.url, "/api/conversations/$convId")
            val userParts = convDto["messages"]!!.jsonArray[0].jsonObject["messages"]!!.jsonArray[0].jsonObject["parts"]!!.jsonArray
            val imageUrls = userParts
                .filter { it.jsonObject["type"]?.jsonPrimitive?.content == "image" }
                .map { it.jsonObject["url"]!!.jsonPrimitive.content }
            assertEquals(2, imageUrls.size)
            for (u in imageUrls) {
                assertTrue("Expected browser-accessible /api/files/path/ URL, got: $u", u.startsWith("/api/files/path/upload/"))
                get(server.url, u).use { assertEquals(200, it.code) }
            }
        } finally {
            server.shutdown()
        }
    }

    // ---------- 5. Search API (direct JSON array, 2-char Chinese, "ai 模型", punctuation, >15k tail, 3 sorts) ----------

    @Test
    fun searchApiReturnsArrayWithShortChineseMultiTermPunctuationLongTailAndSorts() = runBlocking {
        val dataDir = tempFolder.newFolder("search-api").toPath()
        val server = DesktopServer.start(dataDir = dataDir, explicitPort = 0)
        try {
            val c1 = Uuid.random()
            val c2 = Uuid.random()
            val longBody = "前文铺垫内容。".repeat(2500) + " 尾部关键标记 TAIL_MARK_9527 结束。"
            assertTrue(longBody.length > 15_000)

            postJson(
                server.url,
                "/api/conversations/$c1/messages",
                buildJsonObject {
                    put("parts", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", "星河漫游与 ai 模型探讨 C++ \"foo-bar\":baz 详情")
                        })
                    })
                    put("answer", false)
                    put("initialTitle", "星河笔记")
                }.toString(),
            ).use { assertEquals(202, it.code) }

            Thread.sleep(20)

            postJson(
                server.url,
                "/api/conversations/$c2/messages",
                buildJsonObject {
                    put("parts", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", "星河长文测试：$longBody")
                        })
                    })
                    put("answer", false)
                    put("initialTitle", "长文测试")
                }.toString(),
            ).use { assertEquals(202, it.code) }

            // 2-char Chinese search -> JSON array directly
            get(server.url, "/api/conversations/search?query=%E6%98%9F%E6%B2%B3&sort=NEWEST_FIRST").use { resp ->
                assertEquals(200, resp.code)
                val arr = json.parseToJsonElement(resp.body.string()).jsonArray
                assertEquals(2, arr.size)
                assertEquals(c2.toString(), arr[0].jsonObject["conversationId"]?.jsonPrimitive?.content)
                assertEquals("星河", arr[0].jsonObject["matchText"]?.jsonPrimitive?.content)
                assertNotNull(arr[0].jsonObject["matchOffset"])
            }

            // OLDEST_FIRST reverses order
            get(server.url, "/api/conversations/search?query=%E6%98%9F%E6%B2%B3&sort=OLDEST_FIRST").use { resp ->
                assertEquals(200, resp.code)
                val arr = json.parseToJsonElement(resp.body.string()).jsonArray
                assertEquals(2, arr.size)
                assertEquals(c1.toString(), arr[0].jsonObject["conversationId"]?.jsonPrimitive?.content)
            }

            // Multi-term short ("ai 模型")
            get(server.url, "/api/conversations/search?query=ai%20%E6%A8%A1%E5%9E%8B&sort=RELEVANCE").use { resp ->
                assertEquals(200, resp.code)
                val arr = json.parseToJsonElement(resp.body.string()).jsonArray
                assertEquals(1, arr.size)
                assertEquals(c1.toString(), arr[0].jsonObject["conversationId"]?.jsonPrimitive?.content)
            }

            // Special punctuation (C++ "foo-bar":baz) -> zero SQLite syntax errors
            val encodedPunct = java.net.URLEncoder.encode("""C++ "foo-bar":baz""", "UTF-8")
            get(server.url, "/api/conversations/search?query=$encodedPunct").use { resp ->
                assertEquals(200, resp.code)
                val arr = json.parseToJsonElement(resp.body.string()).jsonArray
                assertEquals(1, arr.size)
                assertEquals(c1.toString(), arr[0].jsonObject["conversationId"]?.jsonPrimitive?.content)
            }

            // >15,000-char tail mark
            get(server.url, "/api/conversations/search?query=TAIL_MARK_9527").use { resp ->
                assertEquals(200, resp.code)
                val arr = json.parseToJsonElement(resp.body.string()).jsonArray
                assertEquals(1, arr.size)
                val hit = arr[0].jsonObject
                assertEquals(c2.toString(), hit["conversationId"]?.jsonPrimitive?.content)
                assertTrue(hit["matchOffset"]!!.jsonPrimitive.int > 15_000)
            }
        } finally {
            server.shutdown()
        }
    }

    // ---------- 6. Drafts Restart Recovery, Port Auto-Increment, /internal/shutdown WAL Checkpoint, --stdin-watchdog ----------

    @Test
    fun draftsPersistAcrossRestartAndInternalShutdownCheckpointsWal() = runBlocking {
        val dataDir = tempFolder.newFolder("drafts-shutdown").toPath()
        val server1 = DesktopServer.start(dataDir = dataDir, explicitPort = 0)
        val deviceId1 = server1.deviceId

        val batchPayload = buildJsonObject {
            put("upserts", buildJsonArray {
                add(buildJsonObject {
                    put("scope", "drafts")
                    put("key", "home")
                    put("payload", buildJsonObject { put("text", "换端口不丢稿") })
                })
                add(buildJsonObject {
                    put("scope", "readingPositions")
                    put("key", "conv-1")
                    put("payload", buildJsonObject { put("scrollTop", 842) })
                })
            })
            put("deletes", buildJsonArray {})
        }.toString()
        putJson(server1.url, "/api/desktop/drafts", batchPayload).use { assertEquals(200, it.code) }

        // Trigger loopback /internal/shutdown
        postJson(server1.url, "/internal/shutdown", "{}").use { resp ->
            assertEquals(200, resp.code)
            assertEquals("shutting_down", json.parseToJsonElement(resp.body.string()).jsonObject["status"]?.jsonPrimitive?.content)
        }
        server1.awaitShutdown()

        // Verify WAL checkpoint truncated desktop.db-wal
        val walPath = dataDir.resolve("desktop.db-wal")
        assertTrue(
            "Expected WAL file missing or truncated to 0 bytes after shutdown",
            !Files.exists(walPath) || Files.size(walPath) == 0L,
        )

        // Restart on another port using same dataDir and verify drafts + deviceId survived
        val server2 = DesktopServer.start(dataDir = dataDir, explicitPort = 0)
        try {
            assertEquals(deviceId1, server2.deviceId)
            val restored = getJson(server2.url, "/api/desktop/drafts")
            assertEquals(
                "换端口不丢稿",
                restored["drafts"]!!.jsonObject["home"]!!.jsonObject["text"]?.jsonPrimitive?.content,
            )
            assertEquals(
                842,
                restored["readingPositions"]!!.jsonObject["conv-1"]!!.jsonObject["scrollTop"]?.jsonPrimitive?.int,
            )
        } finally {
            server2.shutdown()
        }
    }

    @Test
    fun defaultPortAutoIncrementsWhenOccupiedAndStdinWatchdogExitsCleanly() = runBlocking {
        // Occupy a probe port on 127.0.0.1 and verify DesktopServer auto-increments to port + 1
        val occupied = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val startPort = occupied.localPort
        val dataDir = tempFolder.newFolder("port-increment").toPath()
        val server = DesktopServer.start(
            dataDir = dataDir,
            explicitPort = null,
            defaultStartPort = startPort,
            defaultMaxPort = startPort + 5,
        )
        try {
            assertEquals(startPort + 1, server.port)
            val ready = json.parseToJsonElement(server.readyEventJson()).jsonObject
            assertEquals("ready", ready["event"]?.jsonPrimitive?.content)
            assertEquals(startPort + 1, ready["port"]?.jsonPrimitive?.int)
            assertEquals("http://127.0.0.1:${startPort + 1}", ready["url"]?.jsonPrimitive?.content)
        } finally {
            server.shutdown()
            occupied.close()
        }

        // Verify CLI parser
        val parsed = DesktopCliArgs.parse(arrayOf("--port", "19000", "--data-dir", "/tmp/x", "--open-browser", "--stdin-watchdog"))
        assertEquals(19000, parsed.explicitPort)
        assertEquals("/tmp/x", parsed.dataDir)
        assertTrue(parsed.openBrowser)
        assertTrue(parsed.stdinWatchdog)

        // Spawn real child JVM process with --stdin-watchdog --port 0 and verify stdout ready JSON + EOF clean exit 0
        val childDataDir = tempFolder.newFolder("watchdog-child").toPath()
        val javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val classpath = System.getProperty("java.class.path")
        val process = ProcessBuilder(
            javaBin,
            "-cp",
            classpath,
            "me.rerere.rikkihub.desktop.DesktopMainKt",
            "--data-dir",
            childDataDir.toString(),
            "--port",
            "0",
            "--stdin-watchdog",
        ).start()

        try {
            val stdoutReader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
            val readyLine = stdoutReader.readLine()
            assertNotNull("Expected single-line JSON ready event on stdout", readyLine)
            val readyObj = json.parseToJsonElement(readyLine!!).jsonObject
            assertEquals("ready", readyObj["event"]?.jsonPrimitive?.content)
            val childUrl = readyObj["url"]!!.jsonPrimitive.content
            assertTrue(childUrl.startsWith("http://127.0.0.1:"))

            get(childUrl, "/api/health").use { assertEquals(200, it.code) }

            // Closing stdin must trigger graceful shutdown and exit code 0
            process.outputStream.close()
            assertTrue("Child process did not exit on stdin EOF", process.waitFor(15, TimeUnit.SECONDS))
            assertEquals(0, process.exitValue())
            // Verify stdout produced NO extra lines after ready JSON
            assertNull("Expected stdout to contain ONLY the ready JSON line", stdoutReader.readLine())
        } finally {
            if (process.isAlive) process.destroyForcibly()
        }
    }

    // ---------- Helpers ----------

    private fun setupMockProvider(
        server: DesktopServer,
        customHeaders: List<Pair<String, String>> = emptyList(),
    ) {
        val body = buildJsonObject {
            put("type", "openai")
            put("name", "Mock OpenAI")
            put("baseUrl", mockOpenAi.baseUrl)
            put("apiKey", "")
            put("modelId", "mock-gpt-4o")
            put("displayName", "Mock GPT-4o")
            put("customHeaders", buildJsonArray {
                for ((k, v) in customHeaders) {
                    add(buildJsonObject { put("name", k); put("value", v) })
                }
            })
        }.toString()
        postJson(server.url, "/api/desktop/onboarding/setup", body).use { resp ->
            assertEquals(200, resp.code)
        }
    }

    private fun get(baseUrl: String, path: String) =
        client.newCall(Request.Builder().url("$baseUrl$path").get().build()).execute()

    private fun getJson(baseUrl: String, path: String): JsonObject =
        get(baseUrl, path).use { resp ->
            assertEquals("GET $path failed", 200, resp.code)
            json.parseToJsonElement(resp.body.string()).jsonObject
        }

    private fun postJson(baseUrl: String, path: String, jsonBody: String) =
        client.newCall(
            Request.Builder()
                .url("$baseUrl$path")
                .post(jsonBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build(),
        ).execute()

    private fun putJson(baseUrl: String, path: String, jsonBody: String) =
        client.newCall(
            Request.Builder()
                .url("$baseUrl$path")
                .put(jsonBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build(),
        ).execute()

    private fun patchJson(baseUrl: String, path: String, jsonBody: String) =
        client.newCall(
            Request.Builder()
                .url("$baseUrl$path")
                .patch(jsonBody.toRequestBody("application/json; charset=utf-8".toMediaType()))
                .build(),
        ).execute()

    private fun delete(baseUrl: String, path: String) =
        client.newCall(Request.Builder().url("$baseUrl$path").delete().build()).execute()

    private fun uploadFile(baseUrl: String, fileName: String, mime: String, bytes: ByteArray): JsonObject {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("files", fileName, bytes.toRequestBody(mime.toMediaType()))
            .build()
        return client.newCall(Request.Builder().url("$baseUrl/api/files/upload").post(body).build()).execute().use { resp ->
            assertEquals(201, resp.code)
            json.parseToJsonElement(resp.body.string()).jsonObject["files"]!!.jsonArray[0].jsonObject
        }
    }

    private suspend fun waitUntil(timeoutMs: Long, predicate: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate()) return
            Thread.sleep(30)
        }
        assertTrue("Condition timed out after ${timeoutMs}ms", predicate())
    }

    private fun createSamplePngBytes(width: Int, height: Int): ByteArray {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB)
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "png", out)
        return out.toByteArray()
    }

    /** Minimal valid RIFF WEBP VP8X container advertising [width] x [height]. */
    private fun createMinimalVp8xWebpBytes(width: Int, height: Int): ByteArray {
        val wMinus1 = width - 1
        val hMinus1 = height - 1
        val vp8xPayload = ByteArray(10)
        vp8xPayload[4] = (wMinus1 and 0xFF).toByte()
        vp8xPayload[5] = ((wMinus1 shr 8) and 0xFF).toByte()
        vp8xPayload[6] = ((wMinus1 shr 16) and 0xFF).toByte()
        vp8xPayload[7] = (hMinus1 and 0xFF).toByte()
        vp8xPayload[8] = ((hMinus1 shr 8) and 0xFF).toByte()
        vp8xPayload[9] = ((hMinus1 shr 16) and 0xFF).toByte()

        val riffSize = 4 + 8 + vp8xPayload.size
        val out = ByteArrayOutputStream()
        out.write("RIFF".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf((riffSize and 0xFF).toByte(), ((riffSize shr 8) and 0xFF).toByte(), 0, 0))
        out.write("WEBP".toByteArray(Charsets.US_ASCII))
        out.write("VP8X".toByteArray(Charsets.US_ASCII))
        out.write(byteArrayOf(10, 0, 0, 0))
        out.write(vp8xPayload)
        return out.toByteArray()
    }
}
