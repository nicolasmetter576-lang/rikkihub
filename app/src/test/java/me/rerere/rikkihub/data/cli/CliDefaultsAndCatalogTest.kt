package me.rerere.rikkihub.data.cli

import androidx.datastore.preferences.core.mutablePreferencesOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsFieldMerge
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.migration.PreferenceStoreV10Migration
import me.rerere.rikkihub.data.datastore.migration.SettingsJsonMigrator
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.service.applyCliChoices
import me.rerere.rikkihub.service.resolveInitialCliSession
import me.rerere.rikkihub.ui.pages.setting.upsertCliAgentDefault
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStreamReader
import java.io.PipedInputStream
import java.io.PipedOutputStream
import kotlin.uuid.Uuid

class CliDefaultsAndCatalogTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `initialSession honors permission precedence and seeds per-agent defaults`() {
        val defaults = listOf(
            CliAgentDefaultConfig(
                id = CliAgent.AGY,
                configValues = mapOf("model" to "gemini-2.5-pro", "thought_level" to "high"),
            ),
            CliAgentDefaultConfig(
                id = CliAgent.DROID,
                modelId = "claude-sonnet",
                modeId = "code",
            ),
        )

        val fromGlobal = CliAgent.initialSession(
            agentId = CliAgent.AGY,
            defaultPermissionMode = CliPermissionMode.AUTO,
            agentDefaults = defaults,
        )
        assertEquals(CliPermissionMode.AUTO, fromGlobal.permissionMode)
        assertEquals(mapOf("model" to "gemini-2.5-pro", "thought_level" to "high"), fromGlobal.configValues)

        val assistantOverridesGlobal = CliAgent.initialSession(
            agentId = CliAgent.AGY,
            defaultPermissionMode = CliPermissionMode.AUTO,
            assistantPermissionMode = CliPermissionMode.ASK,
            agentDefaults = defaults,
        )
        assertEquals(CliPermissionMode.ASK, assistantOverridesGlobal.permissionMode)

        val currentOverridesAssistant = CliAgent.initialSession(
            agentId = CliAgent.DROID,
            defaultPermissionMode = CliPermissionMode.ASK,
            assistantPermissionMode = CliPermissionMode.ASK,
            currentPermissionMode = CliPermissionMode.AUTO,
            agentDefaults = defaults,
        )
        assertEquals(CliPermissionMode.AUTO, currentOverridesAssistant.permissionMode)
        assertEquals("claude-sonnet", currentOverridesAssistant.modelId)
        assertEquals("code", currentOverridesAssistant.modeId)

        val explicitOverridesAll = CliAgent.initialSession(
            agentId = CliAgent.AGY,
            defaultPermissionMode = CliPermissionMode.AUTO,
            assistantPermissionMode = CliPermissionMode.AUTO,
            currentPermissionMode = CliPermissionMode.AUTO,
            explicitPermissionMode = CliPermissionMode.ASK,
            agentDefaults = defaults,
        )
        assertEquals(CliPermissionMode.ASK, explicitOverridesAll.permissionMode)
    }

    @Test
    fun `resolveInitialCliSession inherits global default permission and agent defaults when assistant override is null`() {
        val assistant = Assistant(
            workspaceId = Uuid.random(),
            defaultCliAgentId = CliAgent.AGY,
            defaultCliPermissionMode = null,
        )
        val defaults = listOf(
            CliAgentDefaultConfig(id = CliAgent.AGY, configValues = mapOf("model" to "gemini-2.5-pro")),
        )
        val session = resolveInitialCliSession(
            override = null,
            assistant = assistant,
            defaultPermissionMode = CliPermissionMode.AUTO,
            agentDefaults = defaults,
        )
        assertNotNull(session)
        assertEquals(CliPermissionMode.AUTO, session!!.permissionMode)
        assertEquals("gemini-2.5-pro", session.configValues["model"])

        val assistantExplicitAsk = assistant.copy(defaultCliPermissionMode = CliPermissionMode.ASK)
        val overridden = resolveInitialCliSession(
            override = null,
            assistant = assistantExplicitAsk,
            defaultPermissionMode = CliPermissionMode.AUTO,
            agentDefaults = defaults,
        )
        assertEquals(CliPermissionMode.ASK, overridden!!.permissionMode)
    }

    @Test
    fun `PreferenceStoreV10Migration rewrites legacy assistant ask to null while preserving auto`() = runBlocking {
        val assistantsJson = JsonArray(
            listOf(
                buildJsonObject {
                    put("id", Uuid.random().toString())
                    put("name", "Legacy Ask")
                    put("defaultCliAgentId", CliAgent.AGY)
                    put("defaultCliPermissionMode", "ask")
                },
                buildJsonObject {
                    put("id", Uuid.random().toString())
                    put("name", "Legacy Auto")
                    put("defaultCliAgentId", CliAgent.AGY)
                    put("defaultCliPermissionMode", "auto")
                },
            ),
        )
        val prefs = mutablePreferencesOf(
            SettingsStore.VERSION to 9,
            SettingsStore.ASSISTANTS to JsonInstant.encodeToString(assistantsJson),
        )
        val migration = PreferenceStoreV10Migration()
        assertTrue(migration.shouldMigrate(prefs))
        val migrated = migration.migrate(prefs)
        assertEquals(10, migrated[SettingsStore.VERSION])
        val parsed = JsonInstant.parseToJsonElement(migrated[SettingsStore.ASSISTANTS]!!).jsonArray
        assertEquals(JsonNull, parsed[0].jsonObject["defaultCliPermissionMode"])
        assertEquals("auto", parsed[1].jsonObject["defaultCliPermissionMode"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `SettingsJsonMigrator migrates legacy pre-2_84 backup once and preserves explicit 2_84 ask`() {
        val legacyBackup = buildJsonObject {
            putJsonArray("assistants") {
                add(
                    buildJsonObject {
                        put("id", Uuid.random().toString())
                        put("name", "Legacy Default Ask")
                        put("defaultCliAgentId", CliAgent.AGY)
                        put("defaultCliPermissionMode", "ask")
                    },
                )
                add(
                    buildJsonObject {
                        put("id", Uuid.random().toString())
                        put("name", "Legacy Auto")
                        put("defaultCliAgentId", CliAgent.AGY)
                        put("defaultCliPermissionMode", "auto")
                    },
                )
            }
        }
        val firstPass = SettingsJsonMigrator.migrate(JsonInstant.encodeToString(legacyBackup))
        val firstRoot = JsonInstant.parseToJsonElement(firstPass).jsonObject
        assertEquals("ask", firstRoot["defaultCliPermissionMode"]?.jsonPrimitive?.contentOrNull)
        assertEquals(JsonNull, firstRoot["assistants"]!!.jsonArray[0].jsonObject["defaultCliPermissionMode"])
        assertEquals("auto", firstRoot["assistants"]!!.jsonArray[1].jsonObject["defaultCliPermissionMode"]?.jsonPrimitive?.contentOrNull)

        // New 2.84+ backup where global is auto and an assistant explicitly chose ask must survive untouched.
        val modernBackup = buildJsonObject {
            put("defaultCliPermissionMode", "auto")
            putJsonArray("assistants") {
                add(
                    buildJsonObject {
                        put("id", Uuid.random().toString())
                        put("name", "Explicit Ask Override")
                        put("defaultCliAgentId", CliAgent.AGY)
                        put("defaultCliPermissionMode", "ask")
                    },
                )
            }
        }
        val secondPass = SettingsJsonMigrator.migrate(JsonInstant.encodeToString(modernBackup))
        val secondRoot = JsonInstant.parseToJsonElement(secondPass).jsonObject
        assertEquals("auto", secondRoot["defaultCliPermissionMode"]?.jsonPrimitive?.contentOrNull)
        assertEquals("ask", secondRoot["assistants"]!!.jsonArray[0].jsonObject["defaultCliPermissionMode"]?.jsonPrimitive?.contentOrNull)
    }

    @Test
    fun `CliCatalogStore persists per host, falls back to latest, tolerates corruption, and resolves labels`() = runBlocking {
        val cacheFile = File(tempFolder.root, "cli_catalog_cache.json")
        var clock = 1_000L
        val store = CliCatalogStore(cacheFile, nowMillis = { clock })
        store.ensureLoaded()

        val hostARuntime = AcpRuntimeInfo(
            configOptions = listOf(
                AcpConfigOption(
                    id = "model",
                    name = "Model",
                    category = "model",
                    currentValue = "g-pro",
                    options = listOf(
                        AcpChoice("g-pro", "Gemini 2.5 Pro"),
                        AcpChoice("c-sonnet", "Claude Sonnet"),
                    ),
                ),
            ),
        )
        store.record(CliAgent.AGY, "host-a", hostARuntime)

        clock = 2_000L
        val hostBRuntime = AcpRuntimeInfo(
            configOptions = listOf(
                AcpConfigOption(
                    id = "model",
                    name = "Model",
                    category = "model",
                    currentValue = "g-flash",
                    options = listOf(AcpChoice("g-flash", "Gemini 2.5 Flash")),
                ),
            ),
        )
        store.record(CliAgent.AGY, "host-b", hostBRuntime)

        // Reload in a fresh store instance.
        val reloaded = CliCatalogStore(cacheFile)
        val snapshot = reloaded.ensureLoaded()
        assertEquals("g-pro", snapshot.resolve(CliAgent.AGY, "host-a")?.configOptions?.single()?.currentValue)
        assertEquals("g-flash", snapshot.resolve(CliAgent.AGY, "host-b")?.configOptions?.single()?.currentValue)
        // Unknown host falls back to the most recent observation (host-b at t=2000).
        assertEquals("host-b", snapshot.resolve(CliAgent.AGY, "host-c")?.hostKey)

        // Capsule & top-bar model label resolution for dormant sessions.
        val dormantCli = ConversationCliSession(
            agentId = CliAgent.AGY,
            configValues = mapOf("model" to "c-sonnet"),
        )
        assertEquals("Claude Sonnet", snapshot.resolveModelLabel(dormantCli, runtime = null, hostKey = "host-a"))
        assertEquals("Claude Sonnet", snapshot.resolveCapsuleLabel("Antigravity", dormantCli, runtime = null, hostKey = "host-a"))

        // Unknown model ID falls back to the raw ID rather than dropping the user's selection.
        val unknownChoice = ConversationCliSession(agentId = CliAgent.AGY, modelId = "custom-preview-9")
        assertEquals("custom-preview-9", snapshot.resolveModelLabel(unknownChoice, runtime = null, hostKey = "host-a"))

        // Corrupted file never crashes chat.
        cacheFile.writeText("{not valid json")
        val corruptStore = CliCatalogStore(cacheFile)
        assertTrue(corruptStore.ensureLoaded().entries.isEmpty())
    }

    @Test
    fun `applyCliChoices re-reads configOptions after each call and honors explicit modelId over seeded config`() = runBlocking {
        val agentToApp = PipedInputStream()
        val agentOut = PipedOutputStream(agentToApp)
        val appToAgent = PipedInputStream()
        val appOut = PipedOutputStream(appToAgent)

        val recordedCalls = mutableListOf<Pair<String, String>>()
        val serverThread = Thread {
            val reader = BufferedReader(InputStreamReader(appToAgent))
            val writer = agentOut.bufferedWriter()
            fun send(obj: JsonObject) {
                writer.write(JsonInstant.encodeToString(obj))
                writer.newLine()
                writer.flush()
            }
            while (true) {
                val line = reader.readLine() ?: break
                val req = JsonInstant.parseToJsonElement(line).jsonObject
                val id = req["id"] ?: continue
                val method = req["method"]?.jsonPrimitive?.contentOrNull ?: continue
                val params = req["params"]?.jsonObject ?: JsonObject(emptyMap())
                when (method) {
                    "initialize" -> send(
                        buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", id)
                            putJsonObject("result") {
                                putJsonObject("agentInfo") {
                                    put("name", "fake-agy")
                                    put("version", "1.0")
                                }
                                putJsonObject("agentCapabilities") {}
                            }
                        },
                    )
                    "session/new" -> send(
                        buildJsonObject {
                            put("jsonrpc", "2.0")
                            put("id", id)
                            putJsonObject("result") {
                                put("sessionId", "s1")
                                putJsonArray("configOptions") {
                                    add(
                                        buildJsonObject {
                                            put("id", "model")
                                            put("name", "Model")
                                            put("type", "select")
                                            put("category", "model")
                                            put("currentValue", "m-default")
                                            putJsonArray("options") {
                                                add(buildJsonObject { put("value", "m-default"); put("name", "Default") })
                                                add(buildJsonObject { put("value", "m-seeded"); put("name", "Seeded") })
                                                add(buildJsonObject { put("value", "m-web"); put("name", "Web Explicit") })
                                            }
                                        },
                                    )
                                    add(
                                        buildJsonObject {
                                            put("id", "effort")
                                            put("name", "Thinking")
                                            put("type", "select")
                                            put("category", "thought_level")
                                            put("currentValue", "low")
                                            putJsonArray("options") {
                                                add(buildJsonObject { put("value", "low"); put("name", "Low") })
                                                add(buildJsonObject { put("value", "high"); put("name", "High") })
                                            }
                                        },
                                    )
                                }
                            }
                        },
                    )
                    "session/set_config_option" -> {
                        val cid = params["configId"]!!.jsonPrimitive.content
                        val value = params["value"]!!.jsonPrimitive.content
                        recordedCalls += cid to value
                        // Setting effort returns a refreshed configOptions list where model still accepts m-web.
                        send(
                            buildJsonObject {
                                put("jsonrpc", "2.0")
                                put("id", id)
                                putJsonObject("result") {
                                    putJsonArray("configOptions") {
                                        add(
                                            buildJsonObject {
                                                put("id", "model")
                                                put("name", "Model")
                                                put("type", "select")
                                                put("category", "model")
                                                put("currentValue", if (cid == "model") value else "m-default")
                                                putJsonArray("options") {
                                                    add(buildJsonObject { put("value", "m-default"); put("name", "Default") })
                                                    add(buildJsonObject { put("value", "m-seeded"); put("name", "Seeded") })
                                                    add(buildJsonObject { put("value", "m-web"); put("name", "Web Explicit") })
                                                }
                                            },
                                        )
                                        add(
                                            buildJsonObject {
                                                put("id", "effort")
                                                put("name", "Thinking")
                                                put("type", "select")
                                                put("category", "thought_level")
                                                put("currentValue", if (cid == "effort") value else "high")
                                                putJsonArray("options") {
                                                    add(buildJsonObject { put("value", "low"); put("name", "Low") })
                                                    add(buildJsonObject { put("value", "high"); put("name", "High") })
                                                }
                                            },
                                        )
                                    }
                                }
                            },
                        )
                    }
                }
            }
        }.apply { isDaemon = true; start() }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val session = AcpSession(
                stdout = agentToApp,
                stdin = appOut,
                stderr = ByteArrayInputStream(ByteArray(0)),
                scope = scope,
                closeProcess = {
                    runCatching { appOut.close() }
                    runCatching { agentOut.close() }
                },
            )
            session.initialize()
            val channel = session.open(savedSessionId = null, cwd = "/workspace", newSessionMeta = null).channel

            // Seeded configValues had model=m-seeded + effort=high, while explicit Web modelId=m-web must win!
            val cli = ConversationCliSession(
                agentId = CliAgent.AGY,
                modelId = "m-web",
                configValues = mapOf("model" to "m-seeded", "effort" to "high"),
            )
            applyCliChoices(channel, cli)

            assertEquals(listOf("effort" to "high", "model" to "m-web"), recordedCalls)
            assertEquals("m-web", channel.runtime.value.configOptions.first { it.id == "model" }.currentValue)
            assertEquals("high", channel.runtime.value.configOptions.first { it.id == "effort" }.currentValue)
            session.close()
        } finally {
            scope.cancel()
            runCatching { appOut.close() }
            runCatching { agentOut.close() }
            serverThread.join(2_000)
        }
    }

    @Test
    fun `upsertCliAgentDefault removes empty entries and SettingsFieldMerge merges defaults per agent id`() {
        val added = upsertCliAgentDefault(emptyList(), CliAgent.AGY) {
            it.copy(configValues = mapOf("model" to "g-pro"))
        }
        assertEquals(1, added.size)
        val cleared = upsertCliAgentDefault(added, CliAgent.AGY) {
            it.copy(configValues = it.configValues - "model")
        }
        assertTrue(cleared.isEmpty())

        val base = Settings(cliAgentDefaults = emptyList())
        val editA = base.copy(
            cliAgentDefaults = listOf(CliAgentDefaultConfig(id = CliAgent.AGY, configValues = mapOf("model" to "g-pro"))),
        )
        val editB = base.copy(
            cliAgentDefaults = listOf(CliAgentDefaultConfig(id = CliAgent.DROID, modelId = "sonnet")),
        )
        val merged = SettingsFieldMerge.merge(base = base, next = editA, latest = editB)
        assertEquals(setOf(CliAgent.AGY, CliAgent.DROID), merged.cliAgentDefaults.map { it.id }.toSet())
    }
}
