package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.Job
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.net.HttpURLConnection
import java.net.URI
import kotlin.uuid.Uuid

class FreehandHookAdmissionTest {
    @get:Rule val temp = TemporaryFolder()

    private fun post(bridge: AcpLocalBridge, body: JsonObject): JsonObject {
        val conn = URI(bridge.hookEndpointUrl).toURL().openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.doOutput = true
        conn.connectTimeout = 5_000
        conn.readTimeout = 5_000
        conn.setRequestProperty("Authorization", "Bearer ${bridge.hookToken}")
        conn.setRequestProperty("Content-Type", "application/json")
        return try {
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            Json.parseToJsonElement(conn.inputStream.bufferedReader().use { it.readText() }).jsonObject
        } finally {
            conn.disconnect()
        }
    }

    private fun hook(event: String, sid: String = "sid") = buildJsonObject {
        put("hookEventName", event)
        put("conversationId", sid)
        if (event == "PreToolUse") putJsonObject("toolCall") {
            put("id", "tool")
            put("name", "run_command")
            putJsonObject("args") { put("CommandLine", "echo test") }
        }
    }

    @Test fun legacyEarlyReceiptMustMatchTheReturnedChannel() = runBlocking {
        var bound: String? = null
        val owner = Job()
        val ctx = ActiveTurnContext(
            guardContext = AgyGuardEvalContext("w", temp.root, freehand = true, turnKey = "turn"),
            owner = owner, allowExecution = false, sessionId = { bound },
        )
        val bridge = AcpLocalBridge(ctx).start()
        try {
            post(bridge, hook("SessionStart", "other"))
            bound = "sid"
            assertFalse(bridge.guardStarted("other"))
            assertFalse(bridge.guardStarted("sid"))
            post(bridge, hook("SessionStart"))
            assertTrue(bridge.guardStarted("sid"))
            owner.cancel()
            assertFalse(bridge.guardStarted("sid"))
        } finally {
            bridge.close()
        }
    }

    @Test fun activeHookRouteRequiresProbeThenNativeStartThenInvocation() = runBlocking {
        val owner = Job()
        var completed = 0
        var approvals = 0
        val ctx = ActiveTurnContext(
            guardContext = AgyGuardEvalContext("w", temp.root, freehand = true, turnKey = "turn",
                allowedBuiltinTools = setOf("run_command"), currentAcpSessionIdProvider = { "sid" }),
            owner = owner, beforeCommand = { _, _ -> approvals++; true },
        )
        val bridge = AcpLocalBridge(ctx.copy(allowExecution = false)).start()
        try {
            assertTrue(runCatching {
                bridge.prepareFreehand("sid", false, { true }, {}) { true }
            }.isFailure)
            val guard = bridge.prepareFreehand("sid", false, { true }, { completed++ }) { challenge ->
                val ok = post(bridge, challenge).toString()
                assertEquals("""{"verified":false}""", post(bridge, challenge).toString())
                ok == """{"verified":true}"""
            }
            assertFalse(bridge.guardStarted("sid"))
            bridge.activateTurn(ctx, guard)
            guard.write("sid") {}
            assertEquals("deny", post(bridge, hook("PreToolUse")).str("decision"))
            assertEquals(0, approvals)
            post(bridge, hook("SessionStart"))
            assertEquals("deny", post(bridge, hook("PreToolUse")).str("decision"))
            assertTrue(post(bridge, hook("PreInvocation")).isEmpty())
            assertEquals("allow", post(bridge, hook("PreToolUse")).str("decision"))
            assertEquals(1, approvals)
            bridge.finishPrompt(AcpPromptResult("end_turn", null))
            assertEquals(1, completed)
            bridge.clearActiveTurnAndJoin()
            assertFalse(guard.canExecute("sid"))
            bridge.updateTurnContext(ctx.copy(allowExecution = false))
            val restored = bridge.prepareFreehand("sid", true, { true }, { completed++ }) {
                post(bridge, it).toString() == """{"verified":true}"""
            }
            bridge.activateTurn(ctx, restored)
            restored.write("sid") {}
            assertTrue(post(bridge, hook("PreInvocation")).isEmpty())
            bridge.finishPrompt(AcpPromptResult("end_turn", null))
            assertEquals(1, completed)
        } finally {
            owner.cancel()
            bridge.close()
        }
    }

    @Test fun missingNativeReceiptStopsBeforeUseAndCannotAuthorizeAnotherTurn() = runBlocking {
        val owner = Job()
        val ctx = ActiveTurnContext(
            guardContext = AgyGuardEvalContext("w", temp.root, freehand = true, turnKey = "turn"),
            sessionId = { "sid" }, owner = owner,
        )
        val bridge = AcpLocalBridge(ctx.copy(allowExecution = false)).start()
        try {
            val gate = bridge.prepareFreehand("sid", false, { true }, { error("no receipt expected") }) {
                post(bridge, it).toString() == """{"verified":true}"""
            }
            bridge.activateTurn(ctx, gate)
            gate.write("sid") {}
            post(bridge, hook("SessionStart", "mismatch"))
            assertEquals("terminate", post(bridge, hook("PreInvocation")).str("terminationBehavior"))
            assertEquals("deny", post(bridge, hook("PreToolUse")).str("decision"))
            assertTrue(runCatching { bridge.finishPrompt(AcpPromptResult("end_turn", null)) }.isFailure)
        } finally {
            owner.cancel()
            bridge.close()
        }
    }

    @Test fun originLivesOutsideTheMountAndCannotMoveAcrossBindings() {
        val id = Uuid.random()
        val root = temp.newFolder("profiles")
        val store = AgyProfileStore(root)
        val mount = store.profileDir(id.toString()).resolve("v-test").apply { mkdirs() }
        assertFalse(store.hasFreehandOrigin(id, "sid", "binding", "test"))
        store.rememberFreehandOrigin(id, "sid", "binding", "test")
        assertTrue(mount.listFiles()!!.isEmpty())
        val cold = AgyProfileStore(root)
        assertTrue(cold.hasFreehandOrigin(id, "sid", "binding", "test"))
        assertFalse(cold.hasFreehandOrigin(id, "other", "binding", "test"))
        assertFalse(cold.hasFreehandOrigin(id, "sid", "other", "test"))
        assertFalse(cold.hasFreehandOrigin(id, "sid", "binding", "other"))
        cold.profileDir(id.toString()).listFiles()!!.single { it.name.startsWith(".freehand-origin-") }
            .writeText("truncated")
        assertFalse(cold.hasFreehandOrigin(id, "sid", "binding", "test"))
    }

    @Test fun actualLocalForwarderMustReachTheCurrentBridge() = runBlocking {
        val owner = Job()
        val ctx = ActiveTurnContext(
            guardContext = AgyGuardEvalContext("w", temp.root, freehand = true, turnKey = "turn"),
            sessionId = { "sid" }, owner = owner, allowExecution = false,
        )
        val bridge = AcpLocalBridge(ctx).start()
        val store = AgyProfileStore(temp.newFolder("private"))
        val mount = temp.newFolder("mounted")
        val guard = mount.resolve("guard.sh")
        guard.writeText(AgyProfileStore.FREEHAND_GUARD_SH.replace(AgyProfileStore.GUEST_DIR, mount.absolutePath))
        fun run(body: JsonObject): Boolean {
            val p = ProcessBuilder("/bin/sh", guard.absolutePath, "RikkiHubPreflight").start()
            p.outputStream.use { it.write(body.toString().toByteArray()) }
            val response = p.inputStream.bufferedReader().use { it.readText() }.trim()
            return p.waitFor() == 0 && response == """{"verified":true}"""
        }
        try {
            store.writeRuntimeEnv(mount, bridge.hookEndpointUrl, "wrong")
            assertTrue(runCatching { bridge.prepareFreehand("sid", false, { true }, {}) { run(it) } }.isFailure)
            store.writeRuntimeEnv(mount, bridge.hookEndpointUrl, bridge.hookToken)
            val permit = bridge.prepareFreehand("sid", false, { true }, {}) { run(it) }
            assertTrue(permit.probed())
            assertFalse(bridge.guardStarted("sid"))
        } finally {
            owner.cancel()
            bridge.close()
        }
    }

    @Test fun offlineFreehandForwarderTerminatesPreInvocationOnly() {
        val f = temp.newFile("guard.sh")
        f.writeText(AgyProfileStore.FREEHAND_GUARD_SH.replace(AgyProfileStore.GUEST_DIR, temp.root.absolutePath))
        fun run(name: String): JsonObject {
            val process = ProcessBuilder("/bin/sh", f.absolutePath, name).start()
            process.outputStream.use { it.write(hook(name).toString().toByteArray()) }
            val body = process.inputStream.bufferedReader().use { it.readText() }
            assertEquals(0, process.waitFor())
            return Json.parseToJsonElement(body).jsonObject
        }
        assertEquals("terminate", run("PreInvocation").str("terminationBehavior"))
        assertEquals("deny", run("PreToolUse").str("decision"))
        assertTrue(run("SessionStart").isEmpty())
        assertFalse(run("RikkiHubPreflight").containsKey("verified"))
    }
}
