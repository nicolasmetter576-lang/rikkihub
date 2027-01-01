package me.rerere.rikkihub.desktop.web

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.rikkihub.desktop.DesktopServer
import me.rerere.rikkihub.desktop.storage.DEFAULT_DESKTOP_ASSISTANT_ID
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

class DesktopRoutesEdgeCasesTest {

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

    @Test
    fun foldersPagedQueryMetadataPatchLocationAndStream404() = runBlocking {
        val dataDir = tempFolder.newFolder("folders-meta").toPath()
        val server = DesktopServer.start(dataDir = dataDir, explicitPort = 0)
        try {
            // Missing conversation stream returns JSON 404 (before SSE commit)
            get(server.url, "/api/conversations/${Uuid.random()}/stream").use { resp ->
                assertEquals(404, resp.code)
                assertTrue(resp.body.string().contains("Conversation not found"))
            }

            // Create & rename folder
            val folderId = postJson(server.url, "/api/folders", """{"name":"工作"}""").use { resp ->
                assertEquals(201, resp.code)
                json.parseToJsonElement(resp.body.string()).jsonObject["id"]!!.jsonPrimitive.content
            }
            postJson(server.url, "/api/folders/$folderId/rename", """{"name":"研发工作"}""").use { resp ->
                assertEquals(200, resp.code)
            }
            get(server.url, "/api/folders").use { resp ->
                assertEquals(200, resp.code)
                val folders = json.parseToJsonElement(resp.body.string()).jsonArray
                assertEquals(1, folders.size)
                assertEquals("研发工作", folders[0].jsonObject["name"]?.jsonPrimitive?.content)
            }

            // Create conversation inside folder
            val convId = Uuid.random()
            postJson(
                server.url,
                "/api/conversations/$convId/messages",
                """{"parts":[{"type":"text","text":"你好世界"}],"folderId":"$folderId","initialTitle":"目录对话","answer":false}""",
            ).use { assertEquals(202, it.code) }

            // Paged query ignores folderId=none and finds titled conversation
            get(server.url, "/api/conversations/paged?folderId=none&query=%E7%9B%AE%E5%BD%95").use { resp ->
                assertEquals(200, resp.code)
                val items = json.parseToJsonElement(resp.body.string()).jsonObject["items"]!!.jsonArray
                assertEquals(1, items.size)
                assertEquals(convId.toString(), items[0].jsonObject["id"]?.jsonPrimitive?.content)
            }

            // Enable conversation system prompt on default assistant, then merge-patch title + customSystemPrompt
            patchJson(
                server.url,
                "/api/assistants/$DEFAULT_DESKTOP_ASSISTANT_ID",
                """{"changes":{"allowConversationSystemPrompt":true},"removed":{}}""",
            ).use { assertEquals(200, it.code) }

            putJson(
                server.url,
                "/api/conversations/$convId",
                """{"title":"更新标题","customSystemPrompt":"你是架构师"}""",
            ).use { resp ->
                assertEquals(200, resp.code)
                val obj = json.parseToJsonElement(resp.body.string()).jsonObject
                assertEquals("更新标题", obj["title"]?.jsonPrimitive?.content)
                assertEquals("你是架构师", obj["customSystemPrompt"]?.jsonPrimitive?.content)
            }

            // Pin & node location
            postJson(server.url, "/api/conversations/$convId/pin", "{}").use { assertEquals(200, it.code) }
            val detail = get(server.url, "/api/conversations/$convId").use {
                json.parseToJsonElement(it.body.string()).jsonObject
            }
            assertTrue(detail["isPinned"]!!.jsonPrimitive.boolean)
            val nodeId = detail["messages"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content
            val msgId = detail["messages"]!!.jsonArray[0].jsonObject["messages"]!!.jsonArray[0].jsonObject["id"]!!.jsonPrimitive.content
            get(server.url, "/api/conversations/$convId/nodes/$nodeId/location?messageId=$msgId").use { resp ->
                assertEquals(200, resp.code)
                val loc = json.parseToJsonElement(resp.body.string()).jsonObject
                assertTrue(loc["visible"]!!.jsonPrimitive.boolean)
                assertEquals(1, loc["path"]!!.jsonArray.size)
            }

            // Delete folder unfiles conversation
            delete(server.url, "/api/folders/$folderId").use { assertEquals(204, it.code) }
            val afterDelFolder = get(server.url, "/api/conversations/$convId").use {
                json.parseToJsonElement(it.body.string()).jsonObject
            }
            assertEquals("null", afterDelFolder["folderId"].toString())

            // Reject arbitrary host file:///etc/passwd in inbound image part
            postJson(
                server.url,
                "/api/conversations/$convId/messages",
                """{"parts":[{"type":"image","url":"file:///etc/passwd"}],"answer":false}""",
            ).use { resp ->
                assertEquals(403, resp.code)
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun pureReasoningCancelRetentionErrorsDismissAndEventsStream() = runBlocking {
        val dataDir = tempFolder.newFolder("reasoning-errors-events").toPath()
        val server = DesktopServer.start(dataDir = dataDir, explicitPort = 0)
        try {
            // Subscribe to /api/events?settings=stream
            val eventsReceived = CopyOnWriteArrayList<String>()
            val settingsEventLatch = CountDownLatch(1)
            val eventsCall = client.newCall(
                Request.Builder().url("${server.url}/api/events?settings=stream").get().build(),
            )
            val eventsThread = thread(isDaemon = true) {
                try {
                    eventsCall.execute().use { resp ->
                        val reader = BufferedReader(InputStreamReader(resp.body.byteStream(), Charsets.UTF_8))
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.startsWith("event:")) {
                                val name = line.removePrefix("event:").trim()
                                eventsReceived.add(name)
                                if (name == "settings_changed") settingsEventLatch.countDown()
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            assertTrue("Expected initial settings_changed on /api/events", settingsEventLatch.await(10, TimeUnit.SECONDS))
            eventsCall.cancel()
            eventsThread.join(2000)

            // Setup provider
            postJson(
                server.url,
                "/api/desktop/onboarding/setup",
                """{"type":"openai","name":"Mock","baseUrl":"${mockOpenAi.baseUrl}","apiKey":"","modelId":"mock-gpt-4o"}""",
            ).use { assertEquals(200, it.code) }

            // 1. Upstream HTTP 500 -> recorded in SSE errors, dismissible via DELETE /api/conversations/{id}/errors/{errorId}
            mockOpenAi.enqueueChatScript(
                MockOpenAiServer.ChatScript.HttpError(500, """{"error":{"message":"Upstream exploded"}}"""),
            )
            val convId = Uuid.random()
            postJson(
                server.url,
                "/api/conversations/$convId/messages",
                """{"parts":[{"type":"text","text":"触发错误"}],"answer":true}""",
            ).use { assertEquals(202, it.code) }

            // Connect SSE to collect stateful errors snapshot
            val errorIdHolder = CopyOnWriteArrayList<String>()
            val errorLatch = CountDownLatch(1)
            val errStreamCall = client.newCall(
                Request.Builder().url("${server.url}/api/conversations/$convId/stream").get().build(),
            )
            val errThread = thread(isDaemon = true) {
                try {
                    errStreamCall.execute().use { resp ->
                        val reader = BufferedReader(InputStreamReader(resp.body.byteStream(), Charsets.UTF_8))
                        var evt = ""
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.startsWith("event:")) evt = line.removePrefix("event:").trim()
                            else if (line.startsWith("data:") && evt == "errors") {
                                val obj = json.parseToJsonElement(line.removePrefix("data:").trim()).jsonObject
                                val errs = obj["errors"]!!.jsonArray
                                if (errs.isNotEmpty()) {
                                    errorIdHolder.add(errs[0].jsonObject["id"]!!.jsonPrimitive.content)
                                    errorLatch.countDown()
                                }
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            assertTrue("Expected stateful error over SSE", errorLatch.await(10, TimeUnit.SECONDS))
            errStreamCall.cancel()
            errThread.join(2000)

            val errId = errorIdHolder.first()
            delete(server.url, "/api/conversations/$convId/errors/$errId").use { assertEquals(204, it.code) }

            // 2. Pure-reasoning cancellation retention (cancelled while STILL inside <think>, zero body text!)
            val firstThinkLatch = CountDownLatch(1)
            mockOpenAi.enqueueChatScript(
                MockOpenAiServer.ChatScript.StreamingChunks(
                    chunks = listOf("<think>正在深度推演纯思考阶段", "继续思考中...", "</think>后面不会出现"),
                    delayPerChunkMs = 1500L,
                    onFirstChunkSent = { firstThinkLatch.countDown() },
                ),
            )
            postJson(
                server.url,
                "/api/conversations/$convId/messages",
                """{"parts":[{"type":"text","text":"纯思考停止测试"}],"answer":true}""",
            ).use { assertEquals(202, it.code) }
            assertTrue(firstThinkLatch.await(10, TimeUnit.SECONDS))
            Thread.sleep(150)
            postJson(server.url, "/api/conversations/$convId/stop", "{}").use { assertEquals(200, it.code) }

            val detail = get(server.url, "/api/conversations/$convId").use {
                json.parseToJsonElement(it.body.string()).jsonObject
            }
            val lastNode = detail["messages"]!!.jsonArray.last().jsonObject
            val parts = lastNode["messages"]!!.jsonArray[0].jsonObject["parts"]!!.jsonArray
            val reasoning = parts.firstOrNull { it.jsonObject["type"]?.jsonPrimitive?.content == "reasoning" }?.jsonObject
            assertNotNull("Pure reasoning must be retained on cancel", reasoning)
            assertTrue(reasoning!!["reasoning"]!!.jsonPrimitive.content.contains("正在深度推演纯思考阶段"))
            assertNotNull("Reasoning must be closed (finishedAt != null)", reasoning["finishedAt"])
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun providerCrudConcurrencyGuardCapabilitiesAndCredentialEndpoints() = runBlocking {
        val dataDir = tempFolder.newFolder("provider-crud").toPath()
        val server = DesktopServer.start(dataDir = dataDir, explicitPort = 0)
        try {
            // Model capabilities
            get(server.url, "/api/providers/model-capabilities?modelId=gpt-4o").use { resp ->
                assertEquals(200, resp.code)
                val obj = json.parseToJsonElement(resp.body.string()).jsonObject
                assertTrue(obj["recognized"]!!.jsonPrimitive.boolean)
                assertTrue("IMAGE" in obj["inputModalities"]!!.jsonArray.map { it.jsonPrimitive.content })
            }

            // Create provider
            val providerId = postJson(server.url, "/api/providers", """{"type":"openai","name":"Custom"}""").use { resp ->
                assertEquals(201, resp.code)
                json.parseToJsonElement(resp.body.string()).jsonObject["id"]!!.jsonPrimitive.content
            }

            // Update provider baseUrl & apiKey
            putJson(
                server.url,
                "/api/providers/$providerId",
                """{"type":"openai","name":"Custom Updated","baseUrl":"${mockOpenAi.baseUrl}","apiKey":"sk-test-secret-0001"}""",
            ).use { resp ->
                assertEquals(200, resp.code)
                val raw = resp.body.string()
                assertFalse(raw.contains("sk-test-secret-0001"))
                assertEquals("Custom Updated", json.parseToJsonElement(raw).jsonObject["name"]?.jsonPrimitive?.content)
            }

            // Optimistic concurrency guard: stale webProviderEditBase -> 409 PROVIDER_CHANGED
            putJson(
                server.url,
                "/api/providers/$providerId",
                """{"type":"openai","name":"Stale Edit","webProviderEditBase":{"name":"Old Stale Name"}}""",
            ).use { resp ->
                assertEquals(409, resp.code)
                val obj = json.parseToJsonElement(resp.body.string()).jsonObject
                assertEquals("PROVIDER_CHANGED", obj["errorCode"]?.jsonPrimitive?.content)
                assertNotNull(obj["provider"])
            }

            // Remote models with includeSource=true
            get(server.url, "/api/providers/$providerId/remote-models?includeSource=true").use { resp ->
                assertEquals(200, resp.code)
                val obj = json.parseToJsonElement(resp.body.string()).jsonObject
                assertTrue(obj["source"]!!.jsonPrimitive.content.contains("Custom Updated"))
                assertEquals(2, obj["models"]!!.jsonArray.size)
            }

            // Credential status, test, reset
            get(server.url, "/api/providers/$providerId/credential-status").use { assertEquals(200, it.code) }
            postJson(
                server.url,
                "/api/providers/$providerId/credentials/test",
                """{"type":"api_key","key":"sk-temp-test-key"}""",
            ).use { resp ->
                assertEquals(200, resp.code)
                val obj = json.parseToJsonElement(resp.body.string()).jsonObject
                assertTrue(obj["ok"]!!.jsonPrimitive.boolean)
                assertEquals(2, obj["modelCount"]?.jsonPrimitive?.int)
            }
            postJson(server.url, "/api/providers/$providerId/credentials/reset", "{}").use { assertEquals(200, it.code) }

            // Toggle enabled & delete
            putJson(server.url, "/api/providers/$providerId/enabled", """{"enabled":false}""").use { resp ->
                assertEquals(200, resp.code)
                assertFalse(json.parseToJsonElement(resp.body.string()).jsonObject["enabled"]!!.jsonPrimitive.boolean)
            }
            delete(server.url, "/api/providers/$providerId").use { assertEquals(204, it.code) }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun losslessRoundTripOfUnknownFieldsAndHistoricalToolsOverHttp() = runBlocking {
        val dataDir = tempFolder.newFolder("e13-lossless").toPath()
        val server = DesktopServer.start(dataDir = dataDir, explicitPort = 0)
        try {
            val convId = Uuid.random()
            val nodeId = Uuid.random()
            val msgId = Uuid.random()
            val now = System.currentTimeMillis()
            // Pre-seed SQLite directly with unknown extension fields + historical tool part (E13)
            val storedNodeJson = buildJsonArray {
                add(buildJsonObject {
                    put("id", msgId.toString())
                    put("role", "user")
                    put("parts", buildJsonArray {
                        add(buildJsonObject {
                            put("type", "text")
                            put("text", "包含历史工具和未知扩展字段的消息")
                        })
                        add(buildJsonObject {
                            put("type", "tool")
                            put("toolCallId", "call_1")
                            put("toolName", "legacy_search")
                            put("input", """{"q":"linux"}""")
                            put("output", buildJsonArray {
                                add(buildJsonObject {
                                    put("type", "text")
                                    put("text", "ok")
                                })
                            })
                        })
                    })
                    put("createdAt", "2026-12-24T12:00:00")
                    put("futureAndroidField", buildJsonObject {
                        put("nested", buildJsonArray {
                            add(kotlinx.serialization.json.JsonPrimitive(1))
                            add(kotlinx.serialization.json.JsonPrimitive(2))
                            add(kotlinx.serialization.json.JsonPrimitive(3))
                        })
                        put("flag", true)
                    })
                })
            }.toString()
            server.database.writeTransaction { conn ->
                conn.prepareStatement(
                    """
                    INSERT INTO conversations(
                        id, assistant_id, title, create_at, update_at, is_pinned,
                        custom_system_prompt, folder_id, revision, generation, deleted_at,
                        reply_epoch, head_change_id, sync_scope, extra_json
                    ) VALUES (?, ?, '遗留消息', ?, ?, 0, '', '', 1, 0, NULL, 0, NULL, 'normal', '{}')
                    """.trimIndent(),
                ).use { ps ->
                    ps.setString(1, convId.toString())
                    ps.setString(2, DEFAULT_DESKTOP_ASSISTANT_ID.toString())
                    ps.setLong(3, now)
                    ps.setLong(4, now)
                    ps.executeUpdate()
                }
                conn.prepareStatement(
                    "INSERT INTO message_node(id, conversation_id, node_index, messages, select_index) VALUES (?, ?, 0, ?, 0)",
                ).use { ps ->
                    ps.setString(1, nodeId.toString())
                    ps.setString(2, convId.toString())
                    ps.setString(3, storedNodeJson)
                    ps.executeUpdate()
                }
            }

            // Reading over HTTP must succeed without blocking
            get(server.url, "/api/conversations/$convId").use { resp ->
                assertEquals(200, resp.code)
                val obj = json.parseToJsonElement(resp.body.string()).jsonObject
                assertEquals(1, obj["messages"]!!.jsonArray.size)
            }

            // Editing user message creates a new candidate while preserving original version's unknown extension fields!
            postJson(
                server.url,
                "/api/conversations/$convId/messages/$msgId/edit",
                """{"parts":[{"type":"text","text":"编辑后的纯文本"}]}""",
            ).use { assertEquals(202, it.code) }

            val rawDbJson = server.database.read { conn ->
                conn.prepareStatement("SELECT messages FROM message_node WHERE id = ?").use { ps ->
                    ps.setString(1, nodeId.toString())
                    ps.executeQuery().use { rs -> rs.next(); rs.getString(1) }
                }
            }
            assertTrue("Unknown field futureAndroidField must be preserved losslessly!", rawDbJson.contains("futureAndroidField"))
            assertTrue("Historical tool record must be preserved losslessly!", rawDbJson.contains("legacy_search"))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun deleteAssistantCancelsGenerationClosesSseAndReclaimsRuntime() = runBlocking {
        val dataDir = tempFolder.newFolder("delete-assistant-live").toPath()
        val server = DesktopServer.start(dataDir = dataDir, explicitPort = 0)
        try {
            // Configure mock OpenAI provider on default assistant, then clone a disposable assistant
            postJson(
                server.url,
                "/api/desktop/onboarding/setup",
                """{"type":"openai","name":"Mock","baseUrl":"${mockOpenAi.baseUrl}","apiKey":"","modelId":"mock-gpt-4o"}""",
            ).use { assertEquals(200, it.code) }

            val clonedAssistantId = postJson(
                server.url,
                "/api/assistants/$DEFAULT_DESKTOP_ASSISTANT_ID/clone",
                "{}",
            ).use { resp ->
                assertEquals(201, resp.code)
                json.parseToJsonElement(resp.body.string()).jsonObject["id"]!!.jsonPrimitive.content
            }
            postJson(
                server.url,
                "/api/settings/assistant",
                """{"assistantId":"$clonedAssistantId"}""",
            ).use { assertEquals(200, it.code) }

            val firstChunkSent = CountDownLatch(1)
            mockOpenAi.enqueueChatScript(
                MockOpenAiServer.ChatScript.StreamingChunks(
                    chunks = listOf("开始生成片段...", "第二段", "第三段", "第四段"),
                    delayPerChunkMs = 2_000L,
                    onFirstChunkSent = { firstChunkSent.countDown() },
                ),
            )

            val convId = Uuid.random()
            postJson(
                server.url,
                "/api/conversations/$convId/messages",
                """{"parts":[{"type":"text","text":"请慢慢流式回复"}],"answer":true}""",
            ).use { assertEquals(202, it.code) }
            assertTrue("Expected mock streaming to start", firstChunkSent.await(10, TimeUnit.SECONDS))

            // Attach SSE stream and wait for initial snapshot before deleting the assistant
            val snapshotSeen = CountDownLatch(1)
            val streamEnded = CountDownLatch(1)
            val sseCall = client.newCall(
                Request.Builder().url("${server.url}/api/conversations/$convId/stream").get().build(),
            )
            val sseThread = thread(isDaemon = true) {
                try {
                    sseCall.execute().use { resp ->
                        val reader = BufferedReader(InputStreamReader(resp.body.byteStream(), Charsets.UTF_8))
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.startsWith("event:") && line.removePrefix("event:").trim() == "snapshot") {
                                snapshotSeen.countDown()
                            }
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    streamEnded.countDown()
                }
            }
            assertTrue("Expected initial snapshot over SSE", snapshotSeen.await(10, TimeUnit.SECONDS))
            assertTrue("Conversation should be generating before assistant deletion", server.coordinator.isGenerating(convId))

            // DELETE /api/assistants/{id} must cancel active generation, close SSE, soft-delete conv, and reclaim runtime
            delete(server.url, "/api/assistants/$clonedAssistantId").use { resp ->
                assertEquals(204, resp.code)
            }

            assertTrue("Active SSE stream must close promptly on assistant deletion", streamEnded.await(5, TimeUnit.SECONDS))
            sseThread.join(2_000)

            assertFalse("Generation must be stopped after assistant deletion", server.coordinator.isGenerating(convId))
            get(server.url, "/api/conversations/$convId").use { resp ->
                assertEquals(404, resp.code)
            }

            // Wait briefly for SSE finally block to detach and evict the retired runtime
            val deadline = System.currentTimeMillis() + 3_000L
            while (server.coordinator.hasRuntime(convId) && System.currentTimeMillis() < deadline) {
                Thread.sleep(25L)
            }
            assertFalse("Runtime must be reclaimed after assistant deletion", server.coordinator.hasRuntime(convId))
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun streamDoesSingleFullLoadQueueDoesZeroAndIdleRuntimeReclaimsKeepingSendReceipts() = runBlocking {
        val dataDir = tempFolder.newFolder("stream-single-load-reclaim").toPath()
        val server = DesktopServer.start(dataDir = dataDir, explicitPort = 0)
        try {
            val convId = Uuid.random()
            val opId = Uuid.random()
            postJson(
                server.url,
                "/api/conversations/$convId/messages",
                """{"parts":[{"type":"text","text":"单次读库与运行时回收验证"}],"webOperation":"$opId","answer":false}""",
            ).use { assertEquals(202, it.code) }

            // Wait for any idle runtime created during sendMessage to settle (if already reclaimed)
            val settleDeadline = System.currentTimeMillis() + 2_000L
            while (server.coordinator.hasRuntime(convId) && System.currentTimeMillis() < settleDeadline) {
                Thread.sleep(20L)
            }
            assertFalse("Idle conversation should not pin runtime before stream attach", server.coordinator.hasRuntime(convId))

            // Reset fullLoadCount and verify GET /queue performs 0 full conversation loads
            server.conversationStore.fullLoadCount.set(0)
            get(server.url, "/api/conversations/$convId/queue").use { resp ->
                assertEquals(200, resp.code)
            }
            assertEquals("GET /queue must use existsConversation (0 full loads)", 0, server.conversationStore.fullLoadCount.get())

            // Connect GET /stream -> handle does existsConversation (0 loads), sse does single attachStream (1 load)
            val snapshotLatch = CountDownLatch(1)
            val streamCall = client.newCall(
                Request.Builder().url("${server.url}/api/conversations/$convId/stream").get().build(),
            )
            val streamThread = thread(isDaemon = true) {
                try {
                    streamCall.execute().use { resp ->
                        val reader = BufferedReader(InputStreamReader(resp.body.byteStream(), Charsets.UTF_8))
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.startsWith("event:") && line.removePrefix("event:").trim() == "snapshot") {
                                snapshotLatch.countDown()
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
            assertTrue("Expected snapshot event over SSE", snapshotLatch.await(10, TimeUnit.SECONDS))
            assertEquals("GET /stream must perform exactly 1 full conversation load", 1, server.conversationStore.fullLoadCount.get())
            assertTrue("Active SSE subscriber should hold runtime", server.coordinator.hasRuntime(convId))

            // Disconnect SSE and nudge metadata updates so the server immediately detects
            // the closed socket (loopback TCP surfaces RST on the second write) and runs detachStream().
            streamCall.cancel()
            streamThread.join(3_000)
            postJson(server.url, "/api/conversations/$convId/pin", "{}").use { assertEquals(200, it.code) }
            Thread.sleep(100L)
            postJson(server.url, "/api/conversations/$convId/pin", "{}").use { assertEquals(200, it.code) }

            val evictDeadline = System.currentTimeMillis() + 5_000L
            while (server.coordinator.activeRuntimeCount() > 0 && System.currentTimeMillis() < evictDeadline) {
                Thread.sleep(25L)
            }
            assertFalse("Idle runtime must be evicted after SSE disconnects", server.coordinator.hasRuntime(convId))
            assertEquals(0, server.coordinator.activeRuntimeCount())

            // sendReceipts live independently of ConversationRuntime and remain queryable
            get(server.url, "/api/conversations/$convId/send-receipt/$opId").use { resp ->
                assertEquals(200, resp.code)
                val obj = json.parseToJsonElement(resp.body.string()).jsonObject
                assertTrue("Send receipt must survive runtime eviction", obj["accepted"]!!.jsonPrimitive.boolean)
            }
        } finally {
            server.shutdown()
        }
    }

    private fun get(baseUrl: String, path: String) =
        client.newCall(Request.Builder().url("$baseUrl$path").get().build()).execute()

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
}
