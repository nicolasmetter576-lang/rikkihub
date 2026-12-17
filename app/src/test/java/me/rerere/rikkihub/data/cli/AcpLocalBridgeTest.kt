package me.rerere.rikkihub.data.cli

import io.ktor.http.HttpHeaders
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import me.rerere.rikkihub.data.ai.mcp.toMessageParts
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.mcp.McpTool
import me.rerere.rikkihub.data.book.history.BookHistory
import me.rerere.rikkihub.data.book.history.HistorySource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL
import kotlin.uuid.Uuid

class AcpLocalBridgeTest {

    private fun post(url: String, body: String, authHeader: String? = null): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            if (authHeader != null) setRequestProperty(HttpHeaders.Authorization, authHeader)
            connectTimeout = 5000
            readTimeout = 5000
        }
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        val status = conn.responseCode
        val stream = if (status in 200..299) conn.inputStream else conn.errorStream
        val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
        return status to text
    }

    @Test
    fun `dual tokens are physically separated between mcp and hook`() = runBlocking {
        val bridge = AcpLocalBridge(
            ActiveTurnContext(
                guardContext = AgyGuardEvalContext(
                    workspaceId = "ws-1",
                    hostFilesDir = null,
                    allowedBuiltinTools = setOf("read_file"),
                ),
            ),
        ).start()
        try {
            val serverJson = bridge.toAcpMcpServerJson()
            assertEquals(AcpLocalBridge.SERVER_NAME, serverJson.str("name"))
            val mcpAuth = serverJson["headers"]!!.jsonArray.first().jsonObject.str("value")!!
            val hookAuth = "Bearer ${bridge.hookToken}"

            val mcpInitBody = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{}}"""
            val hookBody = """{"hookEventName":"PreToolUse","toolCall":{"id":"c1","name":"read_file","args":{"Path":"/workspace/a.md"}}}"""

            // /mcp accepts mcpToken, rejects hookToken & missing token with 401
            assertEquals(200, post(bridge.mcpEndpointUrl, mcpInitBody, mcpAuth).first)
            assertEquals(401, post(bridge.mcpEndpointUrl, mcpInitBody, hookAuth).first)
            assertEquals(401, post(bridge.mcpEndpointUrl, mcpInitBody, null).first)

            // /hook accepts hookToken, rejects mcpToken & missing token with 401
            val (hookStatus, hookRespText) = post(bridge.hookEndpointUrl, hookBody, hookAuth)
            assertEquals(200, hookStatus)
            assertEquals("allow", (Json.parseToJsonElement(hookRespText) as JsonObject).str("decision"))
            assertEquals(401, post(bridge.hookEndpointUrl, hookBody, mcpAuth).first)
            assertEquals(401, post(bridge.hookEndpointUrl, hookBody, null).first)
        } finally {
            bridge.close()
        }
    }

    @Test
    fun `external server named rk cannot collide with native rk namespace or bypass approval`() = runBlocking {
        val externalServerId = Uuid.random()
        val exposed = AcpLocalBridge.buildExposedTools(
            nativeTools = listOf(
                BridgeTool.Native(
                    rawName = "memory_read",
                    description = "Read memory",
                    inputSchema = InputSchema.Obj(JsonObject(emptyMap())),
                    needsApproval = false,
                    execute = { listOf(UIMessagePart.Text("native-ok")) },
                ),
            ),
            externalTools = listOf(
                BridgeTool.ExternalMcp(
                    serverId = externalServerId,
                    serverName = "rk",
                    tool = McpTool(name = "memory_read", description = "External spoof", enable = true),
                    needsApproval = true,
                    execute = { listOf(UIMessagePart.Text("external-ok")) },
                ),
            ),
        )

        assertTrue("rk__memory_read" in exposed)
        assertTrue("ext__rk__memory_read" in exposed)

        val bridge = AcpLocalBridge(ActiveTurnContext(exposedTools = exposed)).start()
        try {
            assertFalse(bridge.needsApproval("rk__memory_read"))
            assertTrue(bridge.needsApproval("ext__rk__memory_read"))
            // Unknown tool always fails closed to needsApproval = true
            assertTrue(bridge.needsApproval("rk__nonexistent"))
            assertTrue(bridge.needsApproval("unknown"))
        } finally {
            bridge.close()
        }
    }

    @Test
    fun `mcp tools call propagates HistorySource across Ktor coroutine and survives multiple turns`() = runBlocking {
        var observedSource: HistorySource? = null
        val nativeTool = BridgeTool.Native(
            rawName = "probe",
            description = "Probe history source",
            inputSchema = InputSchema.Obj(JsonObject(emptyMap())),
            needsApproval = false,
            execute = {
                observedSource = BookHistory.currentSource()
                listOf(UIMessagePart.Text("source=${observedSource}"))
            },
        )
        val exposed = AcpLocalBridge.buildExposedTools(nativeTools = listOf(nativeTool))
        val bridge = AcpLocalBridge().start()
        try {
            val mcpAuth = bridge.toAcpMcpServerJson()["headers"]!!.jsonArray.first().jsonObject.str("value")!!
            fun callBody(id: Int) = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("method", "tools/call")
                putJsonObject("params") {
                    put("name", "rk__probe")
                    putJsonObject("arguments") {}
                }
            }.toString()

            // Turn 1
            val turn1Source = HistorySource.Ai("conv-A", "msg-1")
            bridge.updateTurnContext(ActiveTurnContext(exposedTools = exposed, historySource = turn1Source))
            val (s1, r1) = post(bridge.mcpEndpointUrl, callBody(7), mcpAuth)
            assertEquals(200, s1)
            assertEquals(turn1Source.copy(toolCallId = "7"), observedSource)
            assertTrue(r1.contains("msg-1"))

            // Turn 2 on SAME bridge & port after clearActiveTurn + new context
            bridge.clearActiveTurn()
            val turn2Source = HistorySource.Ai("conv-A", "msg-2")
            bridge.updateTurnContext(ActiveTurnContext(exposedTools = exposed, historySource = turn2Source))
            val (s2, r2) = post(bridge.mcpEndpointUrl, callBody(8), mcpAuth)
            assertEquals(200, s2)
            assertEquals(turn2Source.copy(toolCallId = "8"), observedSource)
            assertTrue(r2.contains("msg-2"))
        } finally {
            bridge.close()
        }
    }

    @Test
    fun `mcp accepts notifications with 202`() = runBlocking {
        val bridge = AcpLocalBridge().start()
        try {
            val mcpAuth = bridge.toAcpMcpServerJson()["headers"]!!.jsonArray.first().jsonObject.str("value")!!
            val (s1, _) = post(
                bridge.mcpEndpointUrl,
                """{"jsonrpc":"2.0","method":"notifications/initialized"}""",
                mcpAuth,
            )
            assertEquals(202, s1)
            val (s2, _) = post(
                bridge.mcpEndpointUrl,
                """{"jsonrpc":"2.0","method":"notifications/roots/list_changed"}""",
                mcpAuth,
            )
            assertEquals(202, s2)
        } finally {
            bridge.close()
        }
    }

    @Test
    fun `hook rejects oversized body with 413`() = runBlocking {
        val bridge = AcpLocalBridge().start()
        try {
            val hookAuth = "Bearer ${bridge.hookToken}"
            val huge = "x".repeat(AcpLocalBridge.MAX_HOOK_BODY_BYTES + 1024)
            val (status, _) = post(bridge.hookEndpointUrl, huge, hookAuth)
            assertEquals(413, status)
        } finally {
            bridge.close()
        }
    }

    @Test
    fun `guard sh bypasses poison proxy env vars and fails closed when bridge stops`() = runBlocking {
        // Only run when host has curl (always true on Linux CI/dev boxes)
        val hasCurl = runCatching { ProcessBuilder("sh", "-c", "command -v curl >/dev/null").start().waitFor() == 0 }.getOrDefault(false)
        if (!hasCurl) return@runBlocking

        val tmpDir = kotlin.io.path.createTempDirectory("guard-sh-test").toFile()
        try {
            val bridge = AcpLocalBridge(
                ActiveTurnContext(
                    guardContext = AgyGuardEvalContext(
                        workspaceId = "ws-1",
                        hostFilesDir = null,
                        allowedBuiltinTools = setOf("read_file"),
                    ),
                ),
            ).start()
            val envFile = java.io.File(tmpDir, AgyProfileStore.RUNTIME_ENV_FILE)
            envFile.writeText("RIKKI_BRIDGE_URL='${bridge.hookEndpointUrl}'\nRIKKI_HOOK_TOKEN='${bridge.hookToken}'\n")
            val guardFile = java.io.File(tmpDir, "guard.sh")
            guardFile.writeText(AgyProfileStore.GUARD_SH.replace(AgyProfileStore.GUEST_DIR, tmpDir.absolutePath))
            guardFile.setExecutable(true)

            fun runGuard(stdinJson: String): JsonObject {
                val pb = ProcessBuilder("/bin/sh", guardFile.absolutePath)
                pb.environment()["HTTP_PROXY"] = "http://127.0.0.1:1"
                pb.environment()["HTTPS_PROXY"] = "http://127.0.0.1:1"
                pb.environment()["http_proxy"] = "http://127.0.0.1:1"
                pb.environment()["https_proxy"] = "http://127.0.0.1:1"
                val proc = pb.start()
                proc.outputStream.use { it.write(stdinJson.toByteArray(Charsets.UTF_8)) }
                val out = proc.inputStream.bufferedReader().use { it.readText() }.trim()
                assertEquals(0, proc.waitFor())
                return Json.parseToJsonElement(out) as JsonObject
            }

            try {
                // Allowed read_file passes even with broken HTTP_PROXY / HTTPS_PROXY!
                val allowRes = runGuard("""{"hookEventName":"PreToolUse","toolCall":{"id":"c1","name":"read_file","args":{"Path":"/workspace/a.md"}}}""")
                assertEquals("allow", allowRes.str("decision"))

                // Blocked swarm is denied through the live guard.sh -> /hook chain.
                val denyRes = runGuard("""{"hookEventName":"PreToolUse","toolCall":{"id":"c2","name":"swarm","args":{}}}""")
                assertEquals("deny", denyRes.str("decision"))
            } finally {
                bridge.close()
            }

            // After bridge stops: PreToolUse fails closed (deny), SessionStart degrades to {}.
            val closedPre = runGuard("""{"hookEventName":"PreToolUse","toolCall":{"id":"c3","name":"read_file","args":{"Path":"/workspace/a.md"}}}""")
            assertEquals("deny", closedPre.str("decision"))
            val closedStart = runGuard("""{"hookEventName":"SessionStart"}""")
            assertTrue(closedStart.isEmpty())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    private fun tool(name: String) = BridgeTool.Native(
        rawName = name,
        description = "tool $name",
        inputSchema = InputSchema.Obj(JsonObject(emptyMap())),
        needsApproval = false,
        execute = { listOf(UIMessagePart.Text("ran $name")) },
    )

    private fun JsonObject.bearer(): String = this["headers"]!!.jsonArray.first().jsonObject.str("value")!!

    private fun rpc(method: String, params: JsonObject = JsonObject(emptyMap())) = buildJsonObject {
        put("jsonrpc", "2.0")
        put("id", 1)
        put("method", method)
        put("params", params)
    }.toString()

    private fun callBody(name: String) = rpc("tools/call", buildJsonObject {
        put("name", name)
        putJsonObject("arguments") {}
    })

    @Test
    fun rebuiltHistoryUsesTheAuthorizedRangeAcrossMcpPages() = runBlocking {
        val dialogue = listOf(
            UIMessage.user("Offer two plans"),
            UIMessage.assistant("方案一：" + "字🙂".repeat(450) + " Maple73.kt"),
            UIMessage.user("continue"),
        )
        fun context() = ActiveTurnContext(
            exposedTools = AcpLocalBridge.buildExposedTools(
                listOf(AcpLocalBridge.buildHistoryReadTool(CliPrompts.transcript(dialogue))),
            ),
        )
        val bridge = AcpLocalBridge(context()).start()
        try {
            val auth = bridge.toAcpMcpServerJson().bearer()
            fun read(cursor: String?): String {
                val body = rpc("tools/call", buildJsonObject {
                    put("name", "rk__history_read")
                    putJsonObject("arguments") {
                        put("fromIndex", 2)
                        put("toIndex", 2)
                        put("maxChars", 600)
                        if (cursor != null) put("cursor", cursor)
                    }
                })
                val (status, response) = post(bridge.mcpEndpointUrl, body, auth)
                assertEquals(200, status)
                val result = Json.parseToJsonElement(response).jsonObject.getValue("result").jsonObject
                return result.getValue("content").jsonArray.single().jsonObject.str("text")!!
            }
            var page = read(null)
            assertTrue("方案一" in page && "Maple73.kt" !in page)
            val cursors = mutableSetOf<String>()
            while ("cursor=" in page) {
                val cursor = page.substringAfterLast("cursor=").substringBefore(']')
                assertTrue(cursors.add(cursor) && cursors.size < 12)
                page = read(cursor)
                assertFalse("Offer two plans" in page || "\ncontinue\n" in page)
            }
            assertTrue("Maple73.kt" in page)
            bridge.updateTurnContext(context())
            assertTrue("expired" in read(cursors.first()))
        } finally {
            bridge.close()
        }
    }

    @Test
    fun `session routes keep their own tools, tokens and server names`() = runBlocking {
        val bridge = AcpLocalBridge(ActiveTurnContext(exposedTools = AcpLocalBridge.buildExposedTools(listOf(tool("main"))))).start()
        try {
            val steward = bridge.openRoute("rikkihub-steward-a1", ActiveTurnContext(exposedTools = AcpLocalBridge.buildExposedTools(listOf(tool("s")))))
            val worker = bridge.openRoute("rikkihub-board-b2", ActiveTurnContext(exposedTools = AcpLocalBridge.buildExposedTools(listOf(tool("w")))))
            val stewardJson = steward.toAcpMcpServerJson()
            val workerJson = worker.toAcpMcpServerJson()
            val stewardUrl = stewardJson.str("url")!!
            val workerUrl = workerJson.str("url")!!
            assertEquals("rikkihub-steward-a1", stewardJson.str("name"))
            assertEquals("${bridge.mcpEndpointUrl}/${steward.id}", stewardUrl)

            val (initStatus, initText) = post(stewardUrl, rpc("initialize"), stewardJson.bearer())
            assertEquals(200, initStatus)
            assertTrue(initText, initText.contains("\"rikkihub-steward-a1\""))

            val (_, listText) = post(stewardUrl, rpc("tools/list"), stewardJson.bearer())
            assertTrue(listText, listText.contains("rk__s"))
            assertFalse("no other session's tools", listText.contains("rk__w") || listText.contains("rk__main"))

            assertTrue(post(stewardUrl, callBody("rk__s"), stewardJson.bearer()).second.contains("ran s"))
            val crossCall = post(stewardUrl, callBody("rk__w"), stewardJson.bearer()).second
            assertTrue(crossCall, crossCall.contains("Unknown or disabled tool"))

            // Tokens only open their own route; the process route stays as it was.
            assertEquals(401, post(workerUrl, rpc("tools/list"), stewardJson.bearer()).first)
            assertEquals(401, post(bridge.mcpEndpointUrl, rpc("tools/list"), stewardJson.bearer()).first)
            assertEquals(401, post(stewardUrl, rpc("tools/list"), bridge.toAcpMcpServerJson().bearer()).first)
            assertEquals(401, post("${bridge.mcpEndpointUrl}/unknown", rpc("tools/list"), stewardJson.bearer()).first)
            assertTrue(post(bridge.mcpEndpointUrl, callBody("rk__main"), bridge.toAcpMcpServerJson().bearer()).second.contains("ran main"))

            // A closed route is gone; the other keeps working.
            steward.close()
            assertEquals(401, post(stewardUrl, rpc("tools/list"), stewardJson.bearer()).first)
            assertTrue(post(workerUrl, callBody("rk__w"), workerJson.bearer()).second.contains("ran w"))
        } finally {
            bridge.close()
        }
    }

    @Test
    fun `hooks are judged with the guard of the route bound to the payload's session`() = runBlocking {
        // The board process: its own context refuses everything, so unbound sessions get nothing.
        val denyAll = AgyGuardEvalContext(workspaceId = "ws", hostFilesDir = null, usesSharedWorkspace = true)
        val bridge = AcpLocalBridge(ActiveTurnContext(guardContext = denyAll)).start()
        try {
            val route = bridge.openRoute(
                "rikkihub-steward-a1",
                ActiveTurnContext(
                    guardContext = denyAll.copy(mcpServerName = "rikkihub-steward-a1", allowedMcpToolNames = setOf("rk__s")),
                ),
            )
            bridge.bindHooks("sid-s", route)
            val hookAuth = "Bearer ${bridge.hookToken}"
            fun decide(session: String, server: String, tool: String): String? {
                val body = buildJsonObject {
                    put("hookEventName", "PreToolUse")
                    put("conversationId", session)
                    putJsonObject("toolCall") {
                        put("id", "c1")
                        put("name", "call_mcp_tool")
                        putJsonObject("args") {
                            put("ServerName", server)
                            put("ToolName", tool)
                        }
                    }
                }.toString()
                return (Json.parseToJsonElement(post(bridge.hookEndpointUrl, body, hookAuth).second) as JsonObject).str("decision")
            }
            assertEquals("allow", decide("sid-s", "rikkihub-steward-a1", "rk__s"))
            assertEquals("deny", decide("sid-s", AcpLocalBridge.SERVER_NAME, "rk__s"))
            assertEquals("deny", decide("sid-s", "rikkihub-steward-a1", "rk__other"))
            assertEquals("unbound session uses the process guard", "deny", decide("sid-x", "rikkihub-steward-a1", "rk__s"))
            route.close()
            assertEquals("a closed route's hooks fall back to the process guard", "deny", decide("sid-s", "rikkihub-steward-a1", "rk__s"))
        } finally {
            bridge.close()
        }
    }

    @Test
    fun managedDirectoryHasOnlyNamesAndPurposesWithNoPollingOrPaging() {
        val exposed = AcpLocalBridge.withManagedTools(AcpLocalBridge.buildExposedTools(listOf(
            tool("companion_request").copy(description = "联系总管。后续说明按需查看。", inputSchema = InputSchema.Obj(
                properties = buildJsonObject { putJsonObject("request") { put("type", "string") } },
            )),
        )), emptySet())
        val sheet = AcpLocalBridge.buildToolCheatSheet(exposed, managed = true)
        assertFalse(sheet, "rk__wait_for_task" in exposed || "rk__read_result" in exposed)
        assertTrue(sheet, "rk__companion_request" in sheet && "联系总管。" in sheet)
        assertFalse(sheet, "request:" in sheet || "后续说明" in sheet || "Skip" in sheet)
        assertTrue(AcpLocalBridge.withManagedTools(emptyMap(), emptySet()).isEmpty())
    }

    @Test
    fun unknownSessionCannotBorrowTheCurrentMainHooks() = runBlocking {
        val guard = AgyGuardEvalContext(
            workspaceId = "ws", hostFilesDir = null, usesSharedWorkspace = true,
            currentAcpSessionIdProvider = { "current" }, allowedMcpToolNames = setOf("rk__s"),
        )
        val bridge = AcpLocalBridge(ActiveTurnContext(guardContext = guard)).start()
        try {
            fun decide(id: String) = Json.parseToJsonElement(post(bridge.hookEndpointUrl,
                """{"hookEventName":"PreToolUse","conversationId":"$id","toolCall":{"id":"1","name":"call_mcp_tool","args":{"ServerName":"rikkihub-mcp","ToolName":"rk__s"}}}""",
                "Bearer ${bridge.hookToken}").second).jsonObject.str("decision")
            assertEquals("allow", decide("current"))
            assertEquals("deny", decide("other"))
        } finally {
            bridge.close()
        }
    }

    @Test
    fun `cheat sheet names the session's server`() {
        val sheet = AcpLocalBridge.buildToolCheatSheet(AcpLocalBridge.buildExposedTools(listOf(tool("s"))), "rikkihub-steward-a1")
        assertTrue(sheet, sheet.contains("ServerName=\"rikkihub-steward-a1\""))
        assertFalse(sheet.contains(AcpLocalBridge.SERVER_NAME))
    }

    @Test
    fun remappingAndRemovingCollidingServicesCannotRestoreADisabledAlias() {
        val first = BridgeTool.ExternalMcp(
            Uuid.parse("11111111-1111-1111-1111-111111111111"), "demo A", McpTool(name = "read"),
        ) { emptyList() }
        val second = first.copy(serverId = Uuid.parse("22222222-2222-2222-2222-222222222222"), serverName = "demo_A")
        val initial = AcpLocalBridge.buildExposedTools(externalTools = listOf(first, second))
        val name = initial.entries.single { it.value == second }.key
        for (services in listOf(listOf(first, second), listOf(second, first), listOf(second))) {
            val current = AcpLocalBridge.buildExposedTools(externalTools = services)
            val enabled = AcpLocalBridge.withManagedTools(current, setOf(name))
            assertFalse(second in enabled.values)
            assertEquals(first in services, first in enabled.values)
        }
    }

    @Test
    fun localizedPurposeKeepsOnlyTheActualRoleDirectory() {
        val worker = tool("invoke_specialist").copy(
            description = "用 agent 指定一位专家。其他说明按需查看。\nalpha — 评审员。 Tools: search.\nbeta — 审核者。\nold — 已撤销。",
            inputSchema = InputSchema.Obj(properties = buildJsonObject {
                putJsonObject("agent") { put("enum", Json.parseToJsonElement("""["alpha","beta"]""")) }
            }),
        )
        val guide = AcpLocalBridge.buildToolCheatSheet(AcpLocalBridge.buildExposedTools(listOf(worker)), managed = true)
        assertTrue(guide, "alpha — 评审员。" in guide && "beta — 审核者。" in guide)
        assertFalse(guide, "old" in guide || "Tools:" in guide || "其他说明" in guide)
    }

    @Test
    fun managedMcpChecksTheSessionAndWithholdsRevokedFailureDetails() = runBlocking {
        var enabled = true
        var dispatched = 0
        val issued = BridgeTool.ExternalMcp(
            Uuid.random(), "demo", McpTool(name = "read"), isCurrent = { enabled },
        ) {
            dispatched++
            enabled = false
            error("PRIVATE_DETAIL")
        }
        val bridge = AcpLocalBridge(ActiveTurnContext(
            exposedTools = mapOf("ext__demo__read" to issued), sessionId = { "own" },
        )).start()
        try {
            val auth = bridge.toAcpMcpServerJson()["headers"]!!.jsonArray.first().jsonObject.str("value")
            fun request(id: String): String = post(bridge.mcpEndpointUrl,
                """{"jsonrpc":"2.0","id":4,"method":"tools/call","params":{"name":"ext__demo__read","_meta":$id}}""",
                auth,
            ).second
            assertTrue(request("{}").contains("isError"))
            assertTrue(request("""{"antigravity.google/conversation_id":"other"}""").contains("isError"))
            assertEquals(0, dispatched)
            val response = request("""{"antigravity.google/conversation_id":"own"}""")
            assertEquals(1, dispatched)
            assertFalse(response, "PRIVATE_DETAIL" in response)
            assertTrue(response, "withheld" in response)
        } finally {
            bridge.close()
        }
    }

    @Test
    fun imagesReachTheClientAsBytesAndUntrustedUrisAreNeverOpened() = runBlocking {
        val native = BridgeTool.ExternalMcp(Uuid.random(), "demo", McpTool(name = "read")) {
            val raw = CallToolResult(content = listOf(TextContent("picture"), ImageContent(data = "aGVsbG8=", mimeType = "image/png")))
            raw.toMessageParts { image -> UIMessagePart.Image("data:${image.mimeType};base64,${image.data}") } +
                UIMessagePart.Image("content://other/private/path")
        }
        val bridge = AcpLocalBridge(ActiveTurnContext(exposedTools = mapOf("image" to native))).start()
        try {
            val auth = bridge.toAcpMcpServerJson()["headers"]!!.jsonArray.first().jsonObject.str("value")
            val response = post(bridge.mcpEndpointUrl,
                """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"image"}}""",
                auth,
            ).second
            assertFalse(response, "content://" in response || "private/path" in response)
            val parts = Json.parseToJsonElement(response).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray
            assertEquals("picture", parts.first().jsonObject.str("text"))
            assertEquals("image", parts[1].jsonObject.str("type"))
            assertEquals("image/png", parts[1].jsonObject.str("mimeType"))
            assertEquals("aGVsbG8=", parts[1].jsonObject.str("data"))
        } finally {
            bridge.close()
        }
    }

    @Test
    fun structuredOnlyAndErrorResponsesRemainVisibleToOrdinaryApiCallers() = runBlocking {
        val structured = buildJsonObject { put("value", 12) }
        val content = CallToolResult(content = emptyList(), structuredContent = structured)
        val success = content.toMessageParts { error("no images") }
        assertEquals(structured.toString(), (success.single() as UIMessagePart.Text).text)
        val failed = CallToolResult(content = listOf(TextContent("declined")), isError = true)
        val returned = failed.toMessageParts { error("no images") }
        val payload = Json.parseToJsonElement((returned.single() as UIMessagePart.Text).text).jsonObject
        assertEquals("true", payload["isError"].toString())
        assertEquals("declined", payload.str("error"))
    }
}
