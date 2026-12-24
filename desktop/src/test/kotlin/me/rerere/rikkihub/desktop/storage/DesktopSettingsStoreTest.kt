package me.rerere.rikkihub.desktop.storage

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class DesktopSettingsStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun firstBootInitializesCleanDesktopSnapshotWithoutProotProviders() = runBlocking {
        val dataDir = tempFolder.newFolder("settings-init").toPath()
        val db = DesktopDatabase(dataDir)
        try {
            val store = DesktopSettingsStore(db)
            val snapshot = store.projectedForWeb()

            assertEquals(DEFAULT_DESKTOP_ASSISTANT_ID.toString(), snapshot["assistantId"]?.jsonPrimitive?.content)
            // Must be empty string "", NEVER null
            val chatModelEl = snapshot["chatModelId"]
            assertTrue(chatModelEl is JsonPrimitive && chatModelEl.isString && chatModelEl.content == "")
            assertEquals("", snapshot["fastModelId"]?.jsonPrimitive?.content)
            assertEquals(JsonNull, snapshot["titleModelId"])

            val providers = snapshot["providers"]!!.jsonArray
            assertEquals(0, providers.size)
            assertFalse(snapshot.toString().contains("antigravity_cli"))

            val assistants = snapshot["assistants"]!!.jsonArray
            assertEquals(1, assistants.size)
            val firstAssistant = assistants[0].jsonObject
            assertEquals(DEFAULT_DESKTOP_ASSISTANT_ID.toString(), firstAssistant["id"]?.jsonPrimitive?.content)
            val preset = firstAssistant["promptPreset"]!!.jsonObject
            assertEquals(
                "main",
                preset["prompts"]!!.jsonArray[0].jsonObject["identifier"]?.jsonPrimitive?.content,
            )

            assertEquals(0, snapshot["assistantTags"]!!.jsonArray.size)
            assertEquals(0, snapshot["mcpServers"]!!.jsonArray.size)
            assertEquals(0, snapshot["searchServices"]!!.jsonArray.size)
            assertEquals(0, snapshot["searchServiceSelected"]!!.jsonPrimitive.content.toInt())
            assertEquals(0, snapshot["favoriteModels"]!!.jsonArray.size)
            assertEquals(false, snapshot["dynamicColor"]!!.jsonPrimitive.boolean)
            assertEquals(false, snapshot["developerMode"]!!.jsonPrimitive.boolean)
            assertEquals(false, snapshot["webServerJwtEnabled"]!!.jsonPrimitive.boolean)
            assertEquals(false, snapshot["promptPolish"]!!.jsonObject["enabled"]!!.jsonPrimitive.boolean)

            val display = snapshot["displaySetting"]!!.jsonObject
            val requiredDisplayKeys = listOf(
                "userNickname", "showUserAvatar", "showModelName", "showTokenUsage",
                "showThinkingContent", "autoCloseThinking", "codeBlockAutoWrap",
                "codeBlockAutoCollapse", "showLineNumbers", "sendOnEnter",
                "enableAutoScroll", "fontSizeRatio", "pasteLongTextAsFile",
                "pasteLongTextThreshold",
            )
            for (key in requiredDisplayKeys) {
                assertTrue("Missing required DisplaySetting key: $key", key in display)
            }

            val runtime = snapshot["runtime"]!!.jsonObject
            assertEquals("desktop", runtime["host"]?.jsonPrimitive?.content)
            assertEquals("server", runtime["draftStorage"]?.jsonPrimitive?.content)
            val caps = runtime["capabilities"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertEquals(
                listOf("chat", "providers", "models", "assistants", "folders", "search", "attachments", "desktopDrafts"),
                caps,
            )
        } finally {
            db.walCheckpointAndClose()
        }
    }

    @Test
    fun projectedForWebMasksAllSecretsAndPreservesPresenceAwareUpdates() = runBlocking {
        val dataDir = tempFolder.newFolder("settings-mask").toPath()
        val db = DesktopDatabase(dataDir)
        try {
            val store = DesktopSettingsStore(db)
            val secretApiKey = "sk-live-super-secret-9876"
            val secretHeaderVal = "Bearer top-secret-gateway-token"
            val secretBodyVal = "secret-internal-routing-key"
            val secretOverwriteKey = "sk-overwrite-hidden-4321"

            val provider = store.createProvider(
                type = "openai",
                name = "Local Gateway",
                rawOverrides = buildJsonObject {
                    put("baseUrl", "http://127.0.0.1:11434/v1")
                    put("apiKey", secretApiKey)
                    put("customHeaders", buildJsonArray {
                        add(buildJsonObject {
                            put("name", "X-Gateway-Auth")
                            put("value", secretHeaderVal)
                        })
                    })
                },
            )
            val model = store.addModel(
                provider.id,
                Model(
                    modelId = "gpt-local",
                    displayName = "GPT Local",
                    type = ModelType.CHAT,
                    customHeaders = listOf(CustomHeader("X-Model-Secret", "model-secret-value")),
                    customBodies = listOf(CustomBody("routing_secret", JsonPrimitive(secretBodyVal))),
                    providerOverwrite = ProviderSetting.OpenAI(
                        name = "Override",
                        baseUrl = "http://192.168.1.42:8080/v1",
                        apiKey = secretOverwriteKey,
                    ),
                ),
            )

            // Projection must NEVER contain any plaintext secret anywhere
            val snapshot = store.projectedForWeb()
            val serialized = snapshot.toString()
            assertFalse(serialized.contains(secretApiKey))
            assertFalse(serialized.contains(secretHeaderVal))
            assertFalse(serialized.contains("model-secret-value"))
            assertFalse(serialized.contains(secretBodyVal))
            assertFalse(serialized.contains(secretOverwriteKey))

            val projectedProvider = snapshot["providers"]!!.jsonArray[0].jsonObject
            assertEquals("", projectedProvider["apiKey"]?.jsonPrimitive?.content)
            assertEquals(true, projectedProvider["apiKeyConfigured"]?.jsonPrimitive?.boolean)
            assertEquals("••••9876", projectedProvider["keyPreview"]?.jsonPrimitive?.content)
            assertEquals(
                "••••9876",
                projectedProvider["apiKeys"]!!.jsonArray[0].jsonObject["keyPreview"]?.jsonPrimitive?.content,
            )
            val projectedHeader = projectedProvider["customHeaders"]!!.jsonArray[0].jsonObject
            assertEquals("", projectedHeader["value"]?.jsonPrimitive?.content)
            assertEquals(true, projectedHeader["valueConfigured"]?.jsonPrimitive?.boolean)

            val projectedModel = projectedProvider["models"]!!.jsonArray[0].jsonObject
            val projectedBody = projectedModel["customBodies"]!!.jsonArray[0].jsonObject
            assertEquals(JsonNull, projectedBody["value"])
            assertEquals(true, projectedBody["valueConfigured"]?.jsonPrimitive?.boolean)
            val projectedOverwrite = projectedModel["providerOverwrite"]!!.jsonObject
            assertEquals("", projectedOverwrite["apiKey"]?.jsonPrimitive?.content)
            assertEquals(true, projectedOverwrite["apiKeyConfigured"]?.jsonPrimitive?.boolean)

            // Echoing masked payload back must PRESERVE all stored secrets
            val echoedProvider = store.updateProvider(
                provider.id,
                buildJsonObject {
                    put("type", "openai")
                    put("name", "Local Gateway Renamed")
                    put("baseUrl", "http://192.168.1.99:9000/custom/v1")
                    put("apiKey", "")
                    put("apiKeyConfigured", true)
                    put("customHeaders", buildJsonArray {
                        add(buildJsonObject {
                            put("name", "X-Gateway-Auth")
                            put("value", "")
                            put("valueConfigured", true)
                        })
                    })
                },
            ) as ProviderSetting.OpenAI
            assertEquals("Local Gateway Renamed", echoedProvider.name)
            assertEquals("http://192.168.1.99:9000/custom/v1", echoedProvider.baseUrl)
            assertEquals(secretApiKey, echoedProvider.apiKey)
            assertEquals(secretHeaderVal, echoedProvider.customHeaders.single().value)

            // Explicit empty string without valueConfigured=true CLEARS secret; non-empty UPDATES
            val clearedProvider = store.updateProvider(
                provider.id,
                buildJsonObject {
                    put("type", "openai")
                    put("apiKey", "")
                    put("customHeaders", buildJsonArray {
                        add(buildJsonObject {
                            put("name", "X-Gateway-Auth")
                            put("value", "Bearer rotated-token")
                        })
                    })
                },
            ) as ProviderSetting.OpenAI
            assertEquals("", clearedProvider.apiKey)
            assertEquals("Bearer rotated-token", clearedProvider.customHeaders.single().value)

            // Model presence-aware update preserves body & overwrite when masked
            val updatedModel = store.updateModel(
                provider.id,
                model.id,
                buildJsonObject {
                    put("modelId", "gpt-local")
                    put("displayName", "GPT Local v2")
                    put("customHeaders", buildJsonArray {
                        add(buildJsonObject {
                            put("name", "X-Model-Secret")
                            put("value", "")
                            put("valueConfigured", true)
                        })
                    })
                    put("customBodies", buildJsonArray {
                        add(buildJsonObject {
                            put("key", "routing_secret")
                            put("value", JsonNull)
                            put("valueConfigured", true)
                        })
                    })
                    put("providerOverwrite", buildJsonObject {
                        put("type", "openai")
                        put("baseUrl", "http://192.168.1.42:8080/v1")
                        put("apiKey", "")
                        put("apiKeyConfigured", true)
                    })
                },
            )
            assertEquals("GPT Local v2", updatedModel.displayName)
            assertEquals("model-secret-value", updatedModel.customHeaders.single().value)
            assertEquals(JsonPrimitive(secretBodyVal), updatedModel.customBodies.single().value)
            assertEquals(secretOverwriteKey, (updatedModel.providerOverwrite as ProviderSetting.OpenAI).apiKey)
        } finally {
            db.walCheckpointAndClose()
        }
    }

    @Test
    fun assistantPatchDiffMergeAndPromptPresetLosslessRoundTrip() = runBlocking {
        val dataDir = tempFolder.newFolder("settings-patch").toPath()
        val db = DesktopDatabase(dataDir)
        try {
            val store = DesktopSettingsStore(db)
            val tag1 = store.createAssistantTag("Work")
            val tag2 = store.createAssistantTag("Code")
            val tag3 = store.createAssistantTag("Personal")

            // Seed assistant with SillyTavern extra fields inside promptPreset (including open-schema key named "password")
            val richPreset = buildJsonObject {
                put("prompts", buildJsonArray {
                    add(buildJsonObject {
                        put("identifier", "main")
                        put("name", "Main Prompt")
                        put("role", "system")
                        put("content", "Initial system prompt")
                        put("system_prompt", true)
                        put("marker", false)
                    })
                })
                put("prompt_order", buildJsonArray {
                    add(buildJsonObject {
                        put("character_id", 100001)
                        put("order", buildJsonArray {
                            add(buildJsonObject {
                                put("identifier", "main")
                                put("enabled", true)
                            })
                        })
                    })
                })
                put("openai_max_context", 32768)
                put("extensions", buildJsonObject {
                    put("custom_note", "keep-me")
                    put("password", "literal-user-prompt-var-not-a-secret")
                })
            }

            val assistant = store.createAssistant("Writer")
            store.updateAssistant(
                assistant.id,
                buildJsonObject {
                    put("name", "Writer")
                    put("temperature", 0.7f)
                    put("allowConversationSystemPrompt", true)
                    put("tags", buildJsonArray {
                        add(JsonPrimitive(tag1.id.toString()))
                        add(JsonPrimitive(tag2.id.toString()))
                    })
                    put("promptPreset", richPreset)
                },
            )

            // Apply PATCH { changes, removed }: add tag3, remove tag1, clear temperature, update main prompt
            val patchedPreset = buildJsonObject {
                put("prompts", buildJsonArray {
                    add(buildJsonObject {
                        put("identifier", "main")
                        put("name", "Main Prompt")
                        put("role", "system")
                        put("content", "Updated system prompt")
                        put("system_prompt", true)
                        put("marker", false)
                    })
                })
            }
            val patched = store.patchAssistant(
                id = assistant.id,
                changes = buildJsonObject {
                    put("temperature", JsonNull)
                    put("tags", buildJsonArray { add(JsonPrimitive(tag3.id.toString())) })
                    put("promptPreset", patchedPreset)
                },
                removed = buildJsonObject {
                    put("tags", buildJsonArray { add(JsonPrimitive(tag1.id.toString())) })
                },
            )

            assertEquals("Writer", patched.name)
            assertNull(patched.temperature)
            assertEquals(listOf(tag2.id, tag3.id), patched.tags)
            assertEquals("Updated system prompt", patched.mainPromptText)
            assertEquals("Updated system prompt", patched.legacyMainPrompt(null))
            assertEquals("Conv override", patched.legacyMainPrompt("Conv override"))

            // Extra keys inside promptPreset survived PATCH untouched and unmasked!
            assertEquals(32768, patched.promptPreset["openai_max_context"]?.jsonPrimitive?.content?.toInt())
            assertEquals(
                "literal-user-prompt-var-not-a-secret",
                patched.promptPreset["extensions"]!!.jsonObject["password"]?.jsonPrimitive?.content,
            )
            val projected = DesktopSettingsStore.projectAssistantForWeb(patched)
            assertEquals(
                "literal-user-prompt-var-not-a-secret",
                projected["promptPreset"]!!.jsonObject["extensions"]!!.jsonObject["password"]?.jsonPrimitive?.content,
            )
        } finally {
            db.walCheckpointAndClose()
        }
    }

    @Test
    fun onboardingSetupIsAtomicAndRollsBackCompletelyOnFailure() = runBlocking {
        val dataDir = tempFolder.newFolder("settings-onboarding").toPath()
        val db = DesktopDatabase(dataDir)
        try {
            val store = DesktopSettingsStore(db)

            // Install a SQLite trigger that aborts writing preferences after providers is written
            db.writeTransaction { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute(
                        """
                        CREATE TRIGGER fail_prefs_write
                        BEFORE UPDATE ON desktop_settings
                        WHEN NEW.key = 'preferences'
                        BEGIN
                            SELECT RAISE(ABORT, 'simulated preferences failure');
                        END
                        """.trimIndent(),
                    )
                }
            }

            var caught: Throwable? = null
            try {
                store.applyOnboardingSetup(
                    DesktopOnboardingSetupRequest(
                        type = "openai",
                        name = "Should Roll Back",
                        baseUrl = "http://127.0.0.1:18080/v1",
                        apiKey = "sk-rollback-secret-1234",
                        modelId = "mock-gpt",
                    ),
                )
            } catch (t: Throwable) {
                caught = t
            }
            assertNotNull("Expected SQLite trigger to abort onboarding transaction", caught)

            // Verify zero dirty provider in memory AND on disk
            assertTrue(store.current.providers.isEmpty())
            assertNull(store.current.chatModelId)
            val reopenedStore = DesktopSettingsStore(db)
            assertTrue(reopenedStore.current.providers.isEmpty())
            assertNull(reopenedStore.current.chatModelId)

            // Remove trigger and succeed atomically
            db.writeTransaction { conn ->
                conn.createStatement().use { it.execute("DROP TRIGGER fail_prefs_write") }
            }
            val result = store.applyOnboardingSetup(
                DesktopOnboardingSetupRequest(
                    type = "openai",
                    name = "Local Mock",
                    baseUrl = "http://127.0.0.1:18080/v1",
                    apiKey = "sk-onboarding-real-9999",
                    modelId = "mock-gpt-4",
                ),
            )
            assertEquals(1, result.settings.providers.size)
            assertEquals(result.model.id, result.settings.chatModelId)
            assertEquals(result.model.id, result.settings.fastModelId)
            assertEquals(result.model.id, result.settings.getCurrentAssistant().chatModelId)
            assertFalse(result.projectedSettings.toString().contains("sk-onboarding-real-9999"))
            assertEquals("", result.projectedProvider["apiKey"]?.jsonPrimitive?.content)
            assertEquals(true, result.projectedProvider["apiKeyConfigured"]?.jsonPrimitive?.boolean)

            // Update title / fast / assistant slots and verify persistence across store reload
            val m2 = store.addModel(
                result.provider.id,
                Model(modelId = "mock-fast", displayName = "Mock Fast", type = ModelType.CHAT),
            )
            store.updateModelSlot("fast", m2.id)
            store.updateModelSlot("title", m2.id)
            store.updateModelSlot("assistant", m2.id, assistantId = DEFAULT_DESKTOP_ASSISTANT_ID)

            val reloaded = DesktopSettingsStore(db)
            assertEquals(result.model.id, reloaded.current.chatModelId)
            assertEquals(m2.id, reloaded.current.fastModelId)
            assertEquals(m2.id, reloaded.current.titleModelId)
            assertEquals(m2.id, reloaded.getAssistant(DEFAULT_DESKTOP_ASSISTANT_ID)?.chatModelId)
        } finally {
            db.walCheckpointAndClose()
        }
    }
}
