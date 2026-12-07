package me.rerere.rikkihub.data.cli

import io.ktor.http.HttpHeaders
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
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
            val callBody = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", 7)
                put("method", "tools/call")
                putJsonObject("params") {
                    put("name", "rk__probe")
                    putJsonObject("arguments") {}
                }
            }.toString()

            // Turn 1
            val turn1Source = HistorySource.Ai("conv-A", "msg-1")
            bridge.updateTurnContext(ActiveTurnContext(exposedTools = exposed, historySource = turn1Source))
            val (s1, r1) = post(bridge.mcpEndpointUrl, callBody, mcpAuth)
            assertEquals(200, s1)
            assertEquals(turn1Source, observedSource)
            assertTrue(r1.contains("msg-1"))

            // Turn 2 on SAME bridge & port after clearActiveTurn + new context
            bridge.clearActiveTurn()
            val turn2Source = HistorySource.Ai("conv-A", "msg-2")
            bridge.updateTurnContext(ActiveTurnContext(exposedTools = exposed, historySource = turn2Source))
            val (s2, r2) = post(bridge.mcpEndpointUrl, callBody, mcpAuth)
            assertEquals(200, s2)
            assertEquals(turn2Source, observedSource)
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
}
