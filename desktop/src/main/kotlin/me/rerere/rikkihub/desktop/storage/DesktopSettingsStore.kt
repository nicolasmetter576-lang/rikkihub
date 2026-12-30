package me.rerere.rikkihub.desktop.storage

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.ApiKeyEntry
import me.rerere.ai.provider.CredentialRotationStrategy
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.MAX_MODEL_CONTEXT_LENGTH
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.VertexServiceAccount
import me.rerere.ai.provider.effectiveApiKeyEntries
import me.rerere.ai.provider.effectiveServiceAccounts
import me.rerere.ai.provider.legacyApiKeyId
import me.rerere.ai.provider.maskApiKeyPreview
import me.rerere.ai.provider.splitLegacyApiKeys
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.NotFoundException
import okhttp3.Headers
import java.net.URI
import java.sql.Connection
import kotlin.uuid.Uuid

/**
 * SQLite-backed settings store for `:desktop`.
 *
 * Persists `preferences` and `providers` as separate keys in `desktop_settings`, enforces
 * secret-free web projection for every outbound snapshot/provider/model/assistant payload,
 * supports presence-aware secret merging and `{ "changes", "removed" }` assistant diff patches,
 * and provides single-transaction atomic onboarding (`applyOnboardingSetup`).
 */
class DesktopSettingsStore(
    private val database: DesktopDatabase,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    companion object {
        internal const val KEY_PREFERENCES = "preferences"
        internal const val KEY_PROVIDERS = "providers"
        private const val CONFIGURED_SUFFIX = "Configured"
        private const val MAX_CREDENTIAL_POOL_SIZE = 200

        private val HTTP_HEADER_NAME = Regex("[!#$%&'*+.^_`|~0-9A-Za-z-]+")
        private val SECRET_STRING_FIELDS = setOf(
            "apiKey",
            "privateKey",
            "password",
            "proxyPassword",
            "secretAccessKey",
            "accessKeyId",
            "webServerAccessPassword",
            "deepSeekTitleApiKey",
        )
        private val SECRET_PAIR_LIST_FIELDS = setOf("customHeaders", "headers", "envVars")
        private val CREDENTIAL_PROVIDER_TYPES = setOf("openai", "google", "claude")

        private val KNOWN_ASSISTANT_KEYS = setOf(
            "id", "name", "enabled", "cardNote", "cardWide", "chatModelId", "chatCliEffort",
            "reasoningLevel", "tags", "promptPreset", "temperature", "topP", "topK",
            "frequencyPenalty", "presencePenalty", "repetitionPenalty", "minP", "topA", "seed",
            "contextMessageLimit", "streamOutput", "enableMessageTitle", "maxTokens",
            "messageTemplate", "allowConversationSystemPrompt", "allowConversationPromptInjection",
            "tavernMode", "tavernScriptsEnabled", "useAssistantAvatar", "enableWebSearch",
            "enableMemory", "useGlobalMemory", "autoConsolidateMemory", "enableRecentChatsReference",
            "enableTimeReminder", "timeReminderIntervalMinutes", "mcpServers", "libraryEntryIds",
            "lorebookIds", "diceIds", "quickMessageIds", "enabledSkills", "customHeaders",
            "customBodies", "extra",
            // Non-persisted web routing metadata ignored when round-tripping
            "expectedWorkspaceId", "expectedExtraWorkspaceIds", "expectedWorkspaceBindingId", "bindingOperation",
            "workspaceBindingId", "workspaceBindingOperation", "workspaceId", "extraWorkspaceIds", "localTools",
        )

        fun isDefaultAssistant(id: Uuid): Boolean = id == DEFAULT_DESKTOP_ASSISTANT_ID

        fun projectProviderForWeb(provider: ProviderSetting): JsonObject =
            projectSettingsTree(DesktopSettingsJson.encodeToJsonElement(ProviderSetting.serializer(), provider).jsonObject)

        fun projectModelForWeb(model: Model): JsonObject =
            projectSettingsTree(DesktopSettingsJson.encodeToJsonElement(Model.serializer(), model).jsonObject)

        fun projectAssistantForWeb(assistant: DesktopAssistant): JsonObject {
            val raw = DesktopSettingsJson.encodeToJsonElement(DesktopAssistant.serializer(), assistant).jsonObject
            val withoutOpen = JsonObject(raw - "promptPreset" - "extra")
            val projected = projectSettingsTree(withoutOpen)
            return buildJsonObject {
                for ((k, v) in assistant.extra) {
                    if (k !in projected && k != "promptPreset" && k != "extra") {
                        put(k, v)
                    }
                }
                for ((k, v) in projected) {
                    put(k, v)
                }
                put("promptPreset", assistant.promptPreset)
            }
        }

        fun projectAssistantsForWeb(assistants: List<DesktopAssistant>): JsonArray =
            JsonArray(assistants.map(::projectAssistantForWeb))

        fun projectSettingsForWeb(settings: DesktopSettings): JsonObject {
            val prefs = settings.preferences
            val displayJson = DesktopSettingsJson.encodeToJsonElement(
                DesktopDisplaySetting.serializer(),
                prefs.displaySetting,
            ).jsonObject
            val networkJson = projectSettingsTree(
                DesktopSettingsJson.encodeToJsonElement(
                    DesktopNetworkSetting.serializer(),
                    prefs.networkSetting,
                ).jsonObject,
            )
            val runtimeJson = DesktopSettingsJson.encodeToJsonElement(
                DesktopRuntimeInfo.serializer(),
                settings.runtime,
            ).jsonObject
            val polishJson = DesktopSettingsJson.encodeToJsonElement(
                DesktopPromptPolish.serializer(),
                prefs.promptPolish,
            ).jsonObject

            return buildJsonObject {
                put("assistantId", prefs.assistantId.toString())
                put("chatModelId", prefs.chatModelId?.toString() ?: "")
                put("fastModelId", prefs.fastModelId?.toString() ?: "")
                put("titleModelId", prefs.titleModelId?.toString()?.let(::JsonPrimitive) ?: JsonNull)
                put("chatCliEffort", prefs.chatCliEffort?.let(::JsonPrimitive) ?: JsonNull)
                put("fastCliEffort", prefs.fastCliEffort?.let(::JsonPrimitive) ?: JsonNull)
                put("titleCliEffort", prefs.titleCliEffort?.let(::JsonPrimitive) ?: JsonNull)
                put("enableAutoTitle", prefs.enableAutoTitle)
                put("providers", JsonArray(settings.providers.map(::projectProviderForWeb)))
                put("assistants", projectAssistantsForWeb(prefs.assistants))
                put(
                    "assistantTags",
                    DesktopSettingsJson.encodeToJsonElement(
                        ListSerializer(DesktopAssistantTag.serializer()),
                        prefs.assistantTags,
                    ),
                )
                put("mcpServers", JsonArray(emptyList()))
                put("searchServices", JsonArray(emptyList()))
                put("searchServiceSelected", 0)
                put("favoriteModels", buildJsonArray { prefs.favoriteModels.forEach { add(JsonPrimitive(it.toString())) } })
                prefs.notePresets?.let { presets ->
                    put(
                        "notePresets",
                        DesktopSettingsJson.encodeToJsonElement(ListSerializer(DesktopNotePreset.serializer()), presets),
                    )
                }
                put("dynamicColor", prefs.dynamicColor)
                put("themeId", prefs.themeId)
                put("developerMode", prefs.developerMode)
                put("promptPolish", polishJson)
                put("webServerJwtEnabled", prefs.webServerJwtEnabled)
                put("canUseSiwc", false)
                put("displaySetting", displayJson)
                put("networkSetting", networkJson)
                put("runtime", runtimeJson)
            }
        }

        internal fun projectSettingsTree(tree: JsonObject): JsonObject = buildJsonObject {
            val providerType = (tree["type"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            val isCredentialProvider = providerType in CREDENTIAL_PROVIDER_TYPES
            var rawApiKey = ""
            var rawApiKeysList: JsonArray? = null
            var projectedApiKeys = JsonArray(emptyList())
            var sawApiKeys = false
            var rawPrivateKey = ""
            var rawProjectId = ""
            var rawSaEmail = ""
            var projectedServiceAccounts = JsonArray(emptyList())
            var sawServiceAccounts = false

            for ((key, value) in tree) {
                when {
                    key in SECRET_STRING_FIELDS -> {
                        val raw = (value as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                        if (key == "apiKey") rawApiKey = raw
                        if (key == "privateKey") rawPrivateKey = raw
                        put(key, JsonPrimitive(""))
                        put(key + CONFIGURED_SUFFIX, JsonPrimitive(raw.isNotEmpty()))
                    }

                    key == "apiKeys" && value is JsonArray -> {
                        sawApiKeys = true
                        rawApiKeysList = value
                        projectedApiKeys = projectApiKeyEntries(value)
                        put(key, projectedApiKeys)
                    }

                    key == "serviceAccounts" && value is JsonArray -> {
                        sawServiceAccounts = true
                        projectedServiceAccounts = projectServiceAccounts(value)
                        put(key, projectedServiceAccounts)
                    }

                    key == "providerOverwrite" && value is JsonObject -> {
                        put(key, projectSettingsTree(value))
                    }

                    key in SECRET_PAIR_LIST_FIELDS && value is JsonArray -> {
                        put(key, projectSecretPairList(value, key))
                    }

                    key == "customBodies" && value is JsonArray -> {
                        put(key, projectCustomBodies(value))
                    }

                    key == "quotaQuery" && value is JsonObject -> {
                        put(key, projectQuotaQuery(value))
                    }

                    key == "proxyUrl" && value is JsonPrimitive && value.isString -> {
                        put(key, JsonPrimitive(sanitizeUrlUserinfo(value.content)))
                    }

                    value is JsonObject -> put(key, projectSettingsTree(value))
                    value is JsonArray -> put(
                        key,
                        JsonArray(value.map { el -> if (el is JsonObject) projectSettingsTree(el) else el }),
                    )

                    else -> {
                        if (isCredentialProvider) {
                            val str = (value as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                            if (key == "projectId") rawProjectId = str
                            if (key == "serviceAccountEmail") rawSaEmail = str
                        }
                        put(key, value)
                    }
                }
            }

            if (isCredentialProvider) {
                val effectiveApiKeys = if (projectedApiKeys.isEmpty() && rawApiKey.isNotBlank()) {
                    JsonArray(
                        splitLegacyApiKeys(rawApiKey).map { legacyKey ->
                            buildJsonObject {
                                put("id", JsonPrimitive(legacyApiKeyId(legacyKey)))
                                put("label", JsonPrimitive(""))
                                put("enabled", JsonPrimitive(true))
                                put("key", JsonPrimitive(""))
                                put("keyConfigured", JsonPrimitive(true))
                                put("keyPreview", JsonPrimitive(maskApiKeyPreview(legacyKey)))
                            }
                        },
                    )
                } else {
                    projectedApiKeys
                }
                if (!sawApiKeys || (projectedApiKeys.isEmpty() && effectiveApiKeys.isNotEmpty())) {
                    put("apiKeys", effectiveApiKeys)
                }
                val anyApiKeyConfigured = rawApiKey.isNotEmpty() || effectiveApiKeys.any {
                    ((it as? JsonObject)?.get("keyConfigured") as? JsonPrimitive)?.booleanOrNull == true
                }
                put("apiKeyConfigured", JsonPrimitive(anyApiKeyConfigured))

                val firstKeyPreview = effectiveApiKeys.firstNotNullOfOrNull { el ->
                    ((el as? JsonObject)?.get("keyPreview") as? JsonPrimitive)
                        ?.takeIf { it.isString && it.content.isNotEmpty() }?.content
                } ?: rawApiKeysList?.firstNotNullOfOrNull { el ->
                    ((el as? JsonObject)?.get("key") as? JsonPrimitive)
                        ?.takeIf { it.isString && it.content.isNotBlank() }?.content?.let(::maskApiKeyPreview)
                } ?: maskApiKeyPreview(rawApiKey)
                put("keyPreview", JsonPrimitive(firstKeyPreview))

                if (providerType == "google") {
                    val effectiveServiceAccounts = if (
                        projectedServiceAccounts.isEmpty() &&
                        (rawProjectId.isNotBlank() || rawSaEmail.isNotBlank() || rawPrivateKey.isNotBlank())
                    ) {
                        JsonArray(
                            listOf(
                                buildJsonObject {
                                    put("id", JsonPrimitive("legacy"))
                                    put("label", JsonPrimitive(""))
                                    put("projectId", JsonPrimitive(rawProjectId.trim()))
                                    put("serviceAccountEmail", JsonPrimitive(rawSaEmail.trim()))
                                    put("location", JsonPrimitive(""))
                                    put("enabled", JsonPrimitive(true))
                                    put("privateKey", JsonPrimitive(""))
                                    put("privateKeyConfigured", JsonPrimitive(rawPrivateKey.isNotBlank()))
                                },
                            ),
                        )
                    } else {
                        projectedServiceAccounts
                    }
                    if (!sawServiceAccounts || (projectedServiceAccounts.isEmpty() && effectiveServiceAccounts.isNotEmpty())) {
                        put("serviceAccounts", effectiveServiceAccounts)
                    }
                    val anyPrivateKeyConfigured = rawPrivateKey.isNotEmpty() || effectiveServiceAccounts.any {
                        ((it as? JsonObject)?.get("privateKeyConfigured") as? JsonPrimitive)?.booleanOrNull == true
                    }
                    put("privateKeyConfigured", JsonPrimitive(anyPrivateKeyConfigured))
                }
            }
        }

        private fun projectApiKeyEntries(list: JsonArray): JsonArray = JsonArray(
            list.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val rawKey = (obj["key"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                buildJsonObject {
                    put("id", obj["id"] ?: JsonPrimitive(""))
                    put("label", obj["label"] ?: JsonPrimitive(""))
                    put("enabled", obj["enabled"] ?: JsonPrimitive(true))
                    put("key", JsonPrimitive(""))
                    put("keyConfigured", JsonPrimitive(rawKey.isNotEmpty()))
                    put("keyPreview", JsonPrimitive(maskApiKeyPreview(rawKey)))
                }
            },
        )

        private fun projectServiceAccounts(list: JsonArray): JsonArray = JsonArray(
            list.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val rawPrivateKey = (obj["privateKey"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
                buildJsonObject {
                    put("id", obj["id"] ?: JsonPrimitive(""))
                    put("label", obj["label"] ?: JsonPrimitive(""))
                    put("projectId", obj["projectId"] ?: JsonPrimitive(""))
                    put("serviceAccountEmail", obj["serviceAccountEmail"] ?: JsonPrimitive(""))
                    put("location", obj["location"] ?: JsonPrimitive(""))
                    put("enabled", obj["enabled"] ?: JsonPrimitive(true))
                    put("privateKey", JsonPrimitive(""))
                    put("privateKeyConfigured", JsonPrimitive(rawPrivateKey.isNotEmpty()))
                }
            },
        )

        private fun projectSecretPairList(list: JsonArray, field: String): JsonArray {
            return JsonArray(
                list.mapNotNull { element ->
                    val obj = element as? JsonObject ?: return@mapNotNull null
                    val (nameKey, valueKey) = when {
                        field == "headers" && obj.containsKey("first") -> "first" to "second"
                        field == "headers" && obj.containsKey("name") -> "name" to "value"
                        field == "headers" -> return@mapNotNull null
                        obj.containsKey("name") -> "name" to "value"
                        else -> return@mapNotNull null
                    }
                    buildJsonObject {
                        for ((k, v) in obj) {
                            if (k == valueKey) {
                                put(valueKey, JsonPrimitive(""))
                                put("valueConfigured", JsonPrimitive(v.hasSecretContent()))
                            } else {
                                put(k, v)
                            }
                        }
                        if (!obj.containsKey(valueKey)) {
                            put(valueKey, JsonPrimitive(""))
                            put("valueConfigured", JsonPrimitive(false))
                        }
                    }
                },
            )
        }

        private fun projectQuotaQuery(query: JsonObject): JsonObject = buildJsonObject {
            for ((k, v) in query) {
                when {
                    k == "url" || k == "body" -> {
                        put(k, JsonPrimitive(""))
                        put(k + CONFIGURED_SUFFIX, JsonPrimitive(v.hasSecretContent()))
                    }

                    k == "headers" && v is JsonArray -> {
                        put(k, projectSecretPairList(v, "customHeaders"))
                    }

                    else -> put(k, v)
                }
            }
        }

        private fun projectCustomBodies(list: JsonArray): JsonArray = JsonArray(
            list.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                val keyValue = obj["key"] ?: return@mapNotNull null
                buildJsonObject {
                    put("key", keyValue)
                    put("value", JsonNull)
                    put("valueConfigured", JsonPrimitive((obj["value"] ?: JsonNull) != JsonNull))
                }
            },
        )

        private fun JsonElement.hasSecretContent(): Boolean =
            (this as? JsonPrimitive)?.let { it.isString && it.content.isNotEmpty() } == true

        internal fun sanitizeUrlUserinfo(url: String): String {
            if (url.isBlank()) return url
            val parsed = runCatching { URI(url.trim()) }.getOrNull() ?: return url
            val userinfo = parsed.userInfo ?: return url
            if (userinfo.isEmpty()) return url
            return runCatching {
                URI(
                    parsed.scheme,
                    null,
                    parsed.host,
                    parsed.port,
                    parsed.path,
                    parsed.query,
                    parsed.fragment,
                ).toString()
            }.getOrDefault(url.substringBefore('@').substringBefore("://") + "://" + url.substringAfter('@'))
        }

        // ---------- presence-aware credential merge ----------

        private data class HeaderValueDraft(val name: String, val newValue: String?)
        private data class BodyValueDraft(val key: String, val newValue: JsonElement?)
        private data class ApiKeyEntryDraft(val id: String, val label: String, val enabled: Boolean, val newKey: String?)
        private data class VertexServiceAccountDraft(
            val id: String,
            val label: String,
            val projectId: String,
            val serviceAccountEmail: String,
            val location: String,
            val enabled: Boolean,
            val newPrivateKey: String?,
        )

        private fun parseSecretStringField(obj: JsonObject, field: String): String? {
            if (!obj.containsKey(field)) return null
            val raw = obj[field] ?: return null
            if (raw is JsonNull) return null
            val primitive = raw as? JsonPrimitive ?: throw BadRequestException("$field must be a string")
            if (!primitive.isString) throw BadRequestException("$field must be a string")
            val configured = (obj[field + CONFIGURED_SUFFIX] as? JsonPrimitive)?.booleanOrNull == true
            if (configured && primitive.content.isEmpty()) return null
            return primitive.content
        }

        private fun parseHeaderDraftList(obj: JsonObject, field: String): List<HeaderValueDraft>? {
            if (!obj.containsKey(field)) return null
            val arr = obj[field] as? JsonArray ?: throw BadRequestException("$field must be an array")
            return arr.map { element ->
                val entry = element as? JsonObject ?: throw BadRequestException("$field entries must be objects")
                val namePrim = entry["name"] as? JsonPrimitive
                if (namePrim?.isString != true) throw BadRequestException("Header name must be a string")
                val name = namePrim.content
                if (name.any { it == '\r' || it == '\n' } || (name.isNotBlank() && !HTTP_HEADER_NAME.matches(name))) {
                    throw BadRequestException("Invalid custom header name")
                }
                if (!entry.containsKey("value")) {
                    throw BadRequestException("Header entries must include a value")
                }
                val valueEl = entry["value"]
                val configured = (entry["valueConfigured"] as? JsonPrimitive)?.booleanOrNull == true
                val newValue: String? = when {
                    valueEl is JsonNull -> null
                    else -> {
                        val p = valueEl as? JsonPrimitive ?: throw BadRequestException("Header value must be a string")
                        if (!p.isString) throw BadRequestException("Header value must be a string")
                        if (configured && p.content.isEmpty()) null else p.content
                    }
                }
                if (newValue != null) {
                    try {
                        Headers.Builder().add("X-Validation", newValue).build()
                    } catch (_: IllegalArgumentException) {
                        throw BadRequestException("Invalid custom header value")
                    }
                }
                HeaderValueDraft(name = name, newValue = newValue)
            }
        }

        private fun parseBodyDraftList(obj: JsonObject, field: String): List<BodyValueDraft>? {
            if (!obj.containsKey(field)) return null
            val arr = obj[field] as? JsonArray ?: throw BadRequestException("$field must be an array")
            return arr.map { element ->
                val entry = element as? JsonObject ?: throw BadRequestException("$field entries must be objects")
                val keyPrim = entry["key"] as? JsonPrimitive
                if (keyPrim?.isString != true) throw BadRequestException("$field entries need a string key")
                if (!entry.containsKey("value")) throw BadRequestException("$field entries must include a value")
                val valueEl = entry["value"]
                val configured = (entry["valueConfigured"] as? JsonPrimitive)?.booleanOrNull == true
                val newValue: JsonElement? = when {
                    valueEl == null || valueEl is JsonNull -> null
                    configured && valueEl is JsonPrimitive && valueEl.isString && valueEl.content.isEmpty() -> null
                    else -> valueEl
                }
                BodyValueDraft(key = keyPrim.content, newValue = newValue)
            }
        }

        private fun parseRotationStrategy(raw: JsonObject): CredentialRotationStrategy? {
            if (!raw.containsKey("rotationStrategy")) return null
            val value = raw["rotationStrategy"] as? JsonPrimitive
            if (value?.isString != true) throw BadRequestException("rotationStrategy must be a string")
            return when (value.content.lowercase()) {
                "round_robin" -> CredentialRotationStrategy.ROUND_ROBIN
                "failover" -> CredentialRotationStrategy.FAILOVER
                else -> throw BadRequestException("Invalid rotationStrategy")
            }
        }

        private fun parseApiKeyDraftList(obj: JsonObject, field: String): List<ApiKeyEntryDraft>? {
            if (!obj.containsKey(field)) return null
            val arr = obj[field] as? JsonArray ?: throw BadRequestException("$field must be an array")
            if (arr.size > MAX_CREDENTIAL_POOL_SIZE) {
                throw BadRequestException("$field cannot exceed $MAX_CREDENTIAL_POOL_SIZE entries")
            }
            return arr.map { element ->
                val entry = element as? JsonObject ?: throw BadRequestException("$field entries must be objects")
                val id = ((entry["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim())
                    ?.takeIf { it.isNotEmpty() } ?: Uuid.random().toString()
                val labelEl = entry["label"]
                val label = when {
                    labelEl == null || labelEl is JsonNull -> ""
                    labelEl is JsonPrimitive && labelEl.isString -> labelEl.content.trim()
                    else -> throw BadRequestException("$field[].label must be a string")
                }
                val enabledEl = entry["enabled"]
                val enabled = when {
                    enabledEl == null || enabledEl is JsonNull -> true
                    enabledEl is JsonPrimitive && !enabledEl.isString -> enabledEl.booleanOrNull
                        ?: throw BadRequestException("$field[].enabled must be a boolean")
                    else -> throw BadRequestException("$field[].enabled must be a boolean")
                }
                val configured = (entry["keyConfigured"] as? JsonPrimitive)?.booleanOrNull == true
                val newKey: String? = when (val keyEl = entry["key"]) {
                    null, JsonNull -> null
                    else -> {
                        val p = keyEl as? JsonPrimitive ?: throw BadRequestException("$field[].key must be a string")
                        if (!p.isString) throw BadRequestException("$field[].key must be a string")
                        if (configured && p.content.isEmpty()) null else p.content.trim()
                    }
                }
                ApiKeyEntryDraft(id = id, label = label, enabled = enabled, newKey = newKey)
            }
        }

        private fun parseServiceAccountDraftList(raw: JsonObject, field: String): List<VertexServiceAccountDraft>? {
            if (raw["type"] != JsonPrimitive("google") || !raw.containsKey(field)) return null
            val arr = raw[field] as? JsonArray ?: throw BadRequestException("$field must be an array")
            if (arr.size > MAX_CREDENTIAL_POOL_SIZE) {
                throw BadRequestException("$field cannot exceed $MAX_CREDENTIAL_POOL_SIZE entries")
            }
            fun optStr(entry: JsonObject, k: String): String {
                val el = entry[k] ?: return ""
                if (el is JsonNull) return ""
                val p = el as? JsonPrimitive ?: throw BadRequestException("$field[].$k must be a string")
                if (!p.isString) throw BadRequestException("$field[].$k must be a string")
                return p.content.trim()
            }
            return arr.map { element ->
                val entry = element as? JsonObject ?: throw BadRequestException("$field entries must be objects")
                val id = optStr(entry, "id").ifEmpty { Uuid.random().toString() }
                val enabledEl = entry["enabled"]
                val enabled = when {
                    enabledEl == null || enabledEl is JsonNull -> true
                    enabledEl is JsonPrimitive && !enabledEl.isString -> enabledEl.booleanOrNull
                        ?: throw BadRequestException("$field[].enabled must be a boolean")
                    else -> throw BadRequestException("$field[].enabled must be a boolean")
                }
                val configured = (entry["privateKeyConfigured"] as? JsonPrimitive)?.booleanOrNull == true
                val newPrivateKey: String? = when (val pkEl = entry["privateKey"]) {
                    null, JsonNull -> null
                    else -> {
                        val p = pkEl as? JsonPrimitive ?: throw BadRequestException("$field[].privateKey must be a string")
                        if (!p.isString) throw BadRequestException("$field[].privateKey must be a string")
                        if (configured && p.content.isEmpty()) null else p.content.trim()
                    }
                }
                VertexServiceAccountDraft(
                    id = id,
                    label = optStr(entry, "label"),
                    projectId = optStr(entry, "projectId"),
                    serviceAccountEmail = optStr(entry, "serviceAccountEmail"),
                    location = optStr(entry, "location"),
                    enabled = enabled,
                    newPrivateKey = newPrivateKey,
                )
            }
        }

        private fun sanitizeCredentialPayloadForDecode(obj: JsonObject): JsonObject {
            val out = LinkedHashMap<String, JsonElement>(obj.size)
            for ((key, value) in obj) {
                when {
                    key == "customHeaders" && value is JsonArray -> out[key] = JsonArray(
                        value.mapNotNull { el ->
                            val entry = el as? JsonObject ?: return@mapNotNull null
                            buildJsonObject {
                                put("name", entry["name"] ?: JsonPrimitive(""))
                                val v = entry["value"]
                                put("value", if (v is JsonPrimitive && v.isString) v else JsonPrimitive(""))
                            }
                        },
                    )

                    key == "customBodies" && value is JsonArray -> out[key] = JsonArray(
                        value.mapNotNull { el ->
                            val entry = el as? JsonObject ?: return@mapNotNull null
                            buildJsonObject {
                                put("key", entry["key"] ?: JsonPrimitive(""))
                                put("value", entry["value"] ?: JsonNull)
                            }
                        },
                    )

                    (key == "apiKey" || key == "privateKey") && value is JsonNull -> {
                        out[key] = JsonPrimitive("")
                    }

                    (key == "apiKeys" || key == "serviceAccounts") && value is JsonArray -> {
                        out[key] = JsonArray(emptyList())
                    }

                    key == "providerOverwrite" && value is JsonObject -> {
                        out[key] = sanitizeCredentialPayloadForDecode(value)
                    }

                    else -> out[key] = value
                }
            }
            return JsonObject(out)
        }

        private fun mergeHeaderDrafts(
            existing: List<CustomHeader>,
            drafts: List<HeaderValueDraft>,
        ): List<CustomHeader> = drafts.map { draft ->
            val resolved = draft.newValue ?: existing.firstOrNull { it.name == draft.name }?.value.orEmpty()
            CustomHeader(name = draft.name, value = resolved)
        }

        private fun mergeBodyDrafts(
            existing: List<CustomBody>,
            drafts: List<BodyValueDraft>,
        ): List<CustomBody> = drafts.map { draft ->
            val resolved = draft.newValue ?: existing.firstOrNull { it.key == draft.key }?.value ?: JsonNull
            CustomBody(key = draft.key, value = resolved)
        }

        fun mergeProviderUpdate(existing: ProviderSetting, rawBody: JsonObject): ProviderSetting {
            val customHeaders = parseHeaderDraftList(rawBody, "customHeaders")
            val apiKey = parseSecretStringField(rawBody, "apiKey")
            val privateKey = parseSecretStringField(rawBody, "privateKey")
            val apiKeys = parseApiKeyDraftList(rawBody, "apiKeys")
            val serviceAccounts = parseServiceAccountDraftList(rawBody, "serviceAccounts")
            val rotationStrategy = parseRotationStrategy(rawBody)

            val incoming = try {
                DesktopSettingsJson.decodeFromJsonElement(
                    ProviderSetting.serializer(),
                    sanitizeCredentialPayloadForDecode(rawBody),
                )
            } catch (_: IllegalArgumentException) {
                throw BadRequestException("Invalid provider payload")
            }

            if (existing::class != incoming::class) {
                throw BadRequestException("Cannot change provider type")
            }

            val mergedHeaders = customHeaders?.let { mergeHeaderDrafts(existing.customHeaders, it) }
                ?: existing.customHeaders

            fun mergeApiKeys(
                currentProvider: ProviderSetting,
                currentApiKey: String,
                currentApiKeys: List<ApiKeyEntry>,
            ): Pair<String, List<ApiKeyEntry>> {
                val drafts = apiKeys ?: return (apiKey ?: currentApiKey) to currentApiKeys
                if (drafts.isEmpty() && currentApiKeys.isEmpty()) {
                    return (apiKey ?: currentApiKey) to emptyList()
                }
                val existingById = currentProvider.effectiveApiKeyEntries().associateBy { it.id }
                val mergedList = drafts.map { item ->
                    val preserved = existingById[item.id]?.key.orEmpty()
                    ApiKeyEntry(
                        id = item.id,
                        key = item.newKey ?: preserved,
                        label = item.label,
                        enabled = item.enabled,
                    )
                }
                val nextLegacyKey = if (mergedList.isEmpty()) {
                    apiKey?.takeIf { it.isNotEmpty() } ?: ""
                } else {
                    ""
                }
                return nextLegacyKey to mergedList
            }

            fun parseGoogleFlag(field: String): Boolean? {
                if (rawBody["type"] != JsonPrimitive("google") || !rawBody.containsKey(field)) return null
                val p = rawBody[field] as? JsonPrimitive
                if (p == null || p.isString || p.content !in setOf("true", "false")) {
                    throw BadRequestException("$field must be a boolean")
                }
                return p.content == "true"
            }

            return when (existing) {
                is ProviderSetting.OpenAI -> {
                    val next = incoming as ProviderSetting.OpenAI
                    val (nextKey, nextKeys) = mergeApiKeys(existing, existing.apiKey, existing.apiKeys)
                    existing.copy(
                        enabled = if ("enabled" in rawBody) next.enabled else existing.enabled,
                        name = if ("name" in rawBody) next.name else existing.name,
                        customHeaders = mergedHeaders,
                        apiKey = nextKey,
                        apiKeys = nextKeys,
                        rotationStrategy = rotationStrategy ?: existing.rotationStrategy,
                        baseUrl = if ("baseUrl" in rawBody) next.baseUrl else existing.baseUrl,
                        chatCompletionsPath = if ("chatCompletionsPath" in rawBody) next.chatCompletionsPath else existing.chatCompletionsPath,
                        useResponseApi = if ("useResponseApi" in rawBody) next.useResponseApi else existing.useResponseApi,
                        includeHistoryReasoning = if ("includeHistoryReasoning" in rawBody) next.includeHistoryReasoning else existing.includeHistoryReasoning,
                        responsesPath = if ("responsesPath" in rawBody) next.responsesPath else existing.responsesPath,
                        models = existing.models,
                    )
                }

                is ProviderSetting.Claude -> {
                    val next = incoming as ProviderSetting.Claude
                    val (nextKey, nextKeys) = mergeApiKeys(existing, existing.apiKey, existing.apiKeys)
                    existing.copy(
                        enabled = if ("enabled" in rawBody) next.enabled else existing.enabled,
                        name = if ("name" in rawBody) next.name else existing.name,
                        customHeaders = mergedHeaders,
                        apiKey = nextKey,
                        apiKeys = nextKeys,
                        rotationStrategy = rotationStrategy ?: existing.rotationStrategy,
                        baseUrl = if ("baseUrl" in rawBody) next.baseUrl else existing.baseUrl,
                        promptCaching = if ("promptCaching" in rawBody) next.promptCaching else existing.promptCaching,
                        promptCacheTtl = if ("promptCacheTtl" in rawBody) next.promptCacheTtl else existing.promptCacheTtl,
                        models = existing.models,
                    )
                }

                is ProviderSetting.Google -> {
                    val next = incoming as ProviderSetting.Google
                    val (nextKey, nextKeys) = mergeApiKeys(existing, existing.apiKey, existing.apiKeys)
                    val saDrafts = serviceAccounts
                    val nextPriv: String
                    val nextEmail: String
                    val nextProj: String
                    val nextSas: List<VertexServiceAccount>
                    when {
                        saDrafts == null -> {
                            nextPriv = privateKey ?: existing.privateKey
                            nextEmail = if ("serviceAccountEmail" in rawBody) next.serviceAccountEmail else existing.serviceAccountEmail
                            nextProj = if ("projectId" in rawBody) next.projectId else existing.projectId
                            nextSas = existing.serviceAccounts
                        }

                        saDrafts.isEmpty() && existing.serviceAccounts.isEmpty() -> {
                            nextPriv = privateKey ?: existing.privateKey
                            nextEmail = if ("serviceAccountEmail" in rawBody) next.serviceAccountEmail else existing.serviceAccountEmail
                            nextProj = if ("projectId" in rawBody) next.projectId else existing.projectId
                            nextSas = emptyList()
                        }

                        else -> {
                            val existingById = existing.effectiveServiceAccounts().associateBy { it.id }
                            val mergedSas = saDrafts.map { item ->
                                val preserved = existingById[item.id]?.privateKey.orEmpty()
                                VertexServiceAccount(
                                    id = item.id,
                                    label = item.label,
                                    projectId = item.projectId,
                                    serviceAccountEmail = item.serviceAccountEmail,
                                    privateKey = item.newPrivateKey ?: preserved,
                                    location = item.location,
                                    enabled = item.enabled,
                                )
                            }
                            if (mergedSas.isEmpty()) {
                                nextPriv = privateKey ?: ""
                                nextEmail = ""
                                nextProj = ""
                                nextSas = emptyList()
                            } else {
                                nextPriv = ""
                                nextEmail = ""
                                nextProj = ""
                                nextSas = mergedSas
                            }
                        }
                    }
                    existing.copy(
                        enabled = if ("enabled" in rawBody) next.enabled else existing.enabled,
                        name = if ("name" in rawBody) next.name else existing.name,
                        customHeaders = mergedHeaders,
                        apiKey = nextKey,
                        apiKeys = nextKeys,
                        rotationStrategy = rotationStrategy ?: existing.rotationStrategy,
                        baseUrl = if ("baseUrl" in rawBody) next.baseUrl else existing.baseUrl,
                        vertexAI = if ("vertexAI" in rawBody) next.vertexAI else existing.vertexAI,
                        useInteractionsApi = parseGoogleFlag("useInteractionsApi") ?: existing.useInteractionsApi,
                        streamFunctionCallArguments = parseGoogleFlag("streamFunctionCallArguments")
                            ?: existing.streamFunctionCallArguments,
                        useServiceAccount = if ("useServiceAccount" in rawBody) next.useServiceAccount else existing.useServiceAccount,
                        privateKey = nextPriv,
                        serviceAccountEmail = nextEmail,
                        location = if ("location" in rawBody) next.location else existing.location,
                        projectId = nextProj,
                        serviceAccounts = nextSas,
                        models = existing.models,
                    )
                }

                else -> throw BadRequestException("Unsupported provider type on desktop")
            }
        }

        fun mergeModelUpdate(existing: Model, rawBody: JsonObject): Model {
            val customHeaders = parseHeaderDraftList(rawBody, "customHeaders")
            val customBodies = parseBodyDraftList(rawBody, "customBodies")
            val overwritePresent = rawBody.containsKey("providerOverwrite")
            val overwriteEl = if (overwritePresent) rawBody["providerOverwrite"] else null
            val incoming = try {
                DesktopSettingsJson.decodeFromJsonElement(
                    Model.serializer(),
                    sanitizeCredentialPayloadForDecode(rawBody),
                )
            } catch (_: IllegalArgumentException) {
                throw BadRequestException("Invalid model payload")
            }
            if (incoming.contextLength !in 1..MAX_MODEL_CONTEXT_LENGTH) {
                throw BadRequestException("contextLength must be 1..$MAX_MODEL_CONTEXT_LENGTH")
            }
            val mergedOverwrite: ProviderSetting? = when {
                !overwritePresent -> existing.providerOverwrite?.copyProvider(avatar = null)
                overwriteEl == null || overwriteEl is JsonNull -> null
                overwriteEl is JsonObject -> {
                    val base = existing.providerOverwrite ?: try {
                        DesktopSettingsJson.decodeFromJsonElement(
                            ProviderSetting.serializer(),
                            sanitizeCredentialPayloadForDecode(overwriteEl),
                        )
                    } catch (_: IllegalArgumentException) {
                        throw BadRequestException("Invalid providerOverwrite payload")
                    }
                    mergeProviderUpdate(base, overwriteEl).copyProvider(avatar = null)
                }

                else -> throw BadRequestException("providerOverwrite must be an object or null")
            }
            return incoming.copy(
                id = existing.id,
                avatar = existing.avatar,
                contextLength = if ("contextLength" in rawBody) incoming.contextLength else existing.contextLength,
                codexManualContext = incoming.codexManualContext ?: existing.codexManualContext,
                pricing = if ("pricing" in rawBody) incoming.pricing?.takeUnless { it.isEmpty } else existing.pricing,
                customHeaders = customHeaders?.let { mergeHeaderDrafts(existing.customHeaders, it) }
                    ?: existing.customHeaders,
                customBodies = customBodies?.let { mergeBodyDrafts(existing.customBodies, it) }
                    ?: existing.customBodies,
                providerOverwrite = mergedOverwrite,
            )
        }

        fun mergePromptPreset(existing: JsonObject, incoming: JsonObject): JsonObject {
            validatePromptPresetJson(incoming)
            return JsonObject(existing + incoming)
        }

        fun validatePromptPresetJson(preset: JsonObject) {
            val prompts = preset["prompts"] as? JsonArray ?: return
            val seen = HashSet<String>(prompts.size)
            for (el in prompts) {
                val obj = el as? JsonObject ?: continue
                val id = (obj["identifier"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                    ?: throw BadRequestException("promptPreset.prompts[].identifier must be a string")
                if (id.isBlank()) throw BadRequestException("promptPreset.prompts[].identifier must not be blank")
                if (!seen.add(id)) throw BadRequestException("promptPreset.prompts[].identifier must be unique")
            }
        }

        fun mergeAssistantPut(existing: DesktopAssistant, rawBody: JsonObject): DesktopAssistant =
            applyAssistantChanges(existing = existing, changes = rawBody, removed = null)

        fun mergeAssistantPatch(
            existing: DesktopAssistant,
            changes: JsonObject,
            removed: JsonObject,
        ): DesktopAssistant = applyAssistantChanges(existing = existing, changes = changes, removed = removed)

        private fun applyAssistantChanges(
            existing: DesktopAssistant,
            changes: JsonObject,
            removed: JsonObject?,
        ): DesktopAssistant {
            val isPatch = removed != null
            fun has(key: String): Boolean = key in changes

            fun stringField(key: String, current: String): String {
                if (!has(key)) return current
                val el = changes[key]
                if (el == null || el is JsonNull) return ""
                val p = el as? JsonPrimitive ?: throw BadRequestException("$key must be a string")
                if (!p.isString) throw BadRequestException("$key must be a string")
                return p.content
            }

            fun nullableStringField(key: String, current: String?): String? {
                if (!has(key)) return current
                val el = changes[key]
                if (el == null || el is JsonNull) return null
                val p = el as? JsonPrimitive ?: throw BadRequestException("$key must be a string or null")
                if (!p.isString) throw BadRequestException("$key must be a string or null")
                return p.content
            }

            fun booleanField(key: String, current: Boolean): Boolean {
                if (!has(key)) return current
                val el = changes[key] as? JsonPrimitive
                return el?.booleanOrNull ?: throw BadRequestException("$key must be a boolean")
            }

            fun intField(key: String, current: Int): Int {
                if (!has(key)) return current
                val el = changes[key] as? JsonPrimitive
                return el?.intOrNull ?: throw BadRequestException("$key must be an integer")
            }

            fun nullableIntField(key: String, current: Int?): Int? {
                if (!has(key)) return current
                val el = changes[key]
                if (el == null || el is JsonNull) return null
                val p = el as? JsonPrimitive
                return p?.intOrNull ?: throw BadRequestException("$key must be an integer or null")
            }

            fun nullableLongField(key: String, current: Long?): Long? {
                if (!has(key)) return current
                val el = changes[key]
                if (el == null || el is JsonNull) return null
                val p = el as? JsonPrimitive
                return p?.longOrNull ?: throw BadRequestException("$key must be a long or null")
            }

            fun nullableFloatField(key: String, current: Float?): Float? {
                if (!has(key)) return current
                val el = changes[key]
                if (el == null || el is JsonNull) return null
                val p = el as? JsonPrimitive
                return p?.floatOrNull ?: throw BadRequestException("$key must be a number or null")
            }

            fun nullableUuidField(key: String, current: Uuid?): Uuid? {
                if (!has(key)) return current
                val el = changes[key]
                if (el == null || el is JsonNull) return null
                val p = el as? JsonPrimitive
                val str = p?.takeIf { it.isString }?.content
                    ?: throw BadRequestException("$key must be a UUID string or null")
                if (str.isBlank()) return null
                return runCatching { Uuid.parse(str) }.getOrElse { throw BadRequestException("Invalid $key") }
            }

            fun parseUuidArray(obj: JsonObject?, key: String): List<Uuid>? {
                if (obj == null || key !in obj) return null
                val el = obj[key]
                if (el is JsonNull) return emptyList()
                val arr = el as? JsonArray ?: throw BadRequestException("$key must be an array")
                return arr.map { item ->
                    val str = (item as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?: throw BadRequestException("$key items must be UUID strings")
                    runCatching { Uuid.parse(str) }.getOrElse { throw BadRequestException("Invalid UUID in $key") }
                }
            }

            fun parseStringArray(obj: JsonObject?, key: String): List<String>? {
                if (obj == null || key !in obj) return null
                val el = obj[key]
                if (el is JsonNull) return emptyList()
                val arr = el as? JsonArray ?: throw BadRequestException("$key must be an array")
                return arr.map { item ->
                    (item as? JsonPrimitive)?.takeIf { it.isString }?.content
                        ?: throw BadRequestException("$key items must be strings")
                }
            }

            fun mergeUuidList(key: String, current: List<Uuid>): List<Uuid> {
                val added = parseUuidArray(changes, key)
                val deleted = parseUuidArray(removed, key)
                return if (!isPatch) {
                    added ?: current
                } else {
                    if (added == null && deleted == null) current
                    else {
                        val delSet = deleted.orEmpty().toSet()
                        val kept = current.filterNot { it in delSet }
                        kept + added.orEmpty().filterNot { it in kept }
                    }
                }
            }

            fun mergeUuidSet(key: String, current: Set<Uuid>): Set<Uuid> {
                val added = parseUuidArray(changes, key)
                val deleted = parseUuidArray(removed, key)
                return if (!isPatch) {
                    added?.toSet() ?: current
                } else {
                    if (added == null && deleted == null) current
                    else (current - deleted.orEmpty().toSet()) + added.orEmpty()
                }
            }

            fun mergeStringSet(key: String, current: Set<String>): Set<String> {
                val added = parseStringArray(changes, key)
                val deleted = parseStringArray(removed, key)
                return if (!isPatch) {
                    added?.toSet() ?: current
                } else {
                    if (added == null && deleted == null) current
                    else (current - deleted.orEmpty().toSet()) + added.orEmpty()
                }
            }

            val nextReasoning = if (has("reasoningLevel")) {
                val el = changes["reasoningLevel"]
                if (el == null || el is JsonNull) {
                    ReasoningLevel.AUTO
                } else {
                    try {
                        DesktopSettingsJson.decodeFromJsonElement(ReasoningLevel.serializer(), el)
                    } catch (_: IllegalArgumentException) {
                        throw BadRequestException("Invalid reasoningLevel")
                    }
                }
            } else {
                existing.reasoningLevel
            }

            val nextPromptPreset = if (has("promptPreset")) {
                val el = changes["promptPreset"] as? JsonObject
                    ?: throw BadRequestException("promptPreset must be an object")
                mergePromptPreset(existing.promptPreset, el)
            } else {
                existing.promptPreset
            }

            val nextChatModelId = nullableUuidField("chatModelId", existing.chatModelId)
            val nextChatCliEffort = when {
                has("chatCliEffort") -> nullableStringField("chatCliEffort", existing.chatCliEffort)
                has("chatModelId") && nextChatModelId != existing.chatModelId -> null
                else -> existing.chatCliEffort
            }

            val headerDrafts = parseHeaderDraftList(changes, "customHeaders")
            val bodyDrafts = parseBodyDraftList(changes, "customBodies")

            val unknownChanges = changes.filterKeys { it !in KNOWN_ASSISTANT_KEYS }
            val nextExtra = if (unknownChanges.isEmpty()) existing.extra else JsonObject(existing.extra + unknownChanges)

            val updated = existing.copy(
                name = stringField("name", existing.name),
                enabled = booleanField("enabled", existing.enabled),
                cardNote = stringField("cardNote", existing.cardNote),
                cardWide = booleanField("cardWide", existing.cardWide),
                chatModelId = nextChatModelId,
                chatCliEffort = nextChatCliEffort,
                reasoningLevel = nextReasoning,
                tags = mergeUuidList("tags", existing.tags),
                promptPreset = nextPromptPreset,
                temperature = nullableFloatField("temperature", existing.temperature),
                topP = nullableFloatField("topP", existing.topP),
                topK = nullableIntField("topK", existing.topK),
                frequencyPenalty = nullableFloatField("frequencyPenalty", existing.frequencyPenalty),
                presencePenalty = nullableFloatField("presencePenalty", existing.presencePenalty),
                repetitionPenalty = nullableFloatField("repetitionPenalty", existing.repetitionPenalty),
                minP = nullableFloatField("minP", existing.minP),
                topA = nullableFloatField("topA", existing.topA),
                seed = nullableLongField("seed", existing.seed),
                contextMessageLimit = intField("contextMessageLimit", existing.contextMessageLimit),
                streamOutput = booleanField("streamOutput", existing.streamOutput),
                enableMessageTitle = booleanField("enableMessageTitle", existing.enableMessageTitle),
                maxTokens = nullableIntField("maxTokens", existing.maxTokens),
                messageTemplate = stringField("messageTemplate", existing.messageTemplate),
                allowConversationSystemPrompt = booleanField(
                    "allowConversationSystemPrompt",
                    existing.allowConversationSystemPrompt,
                ),
                allowConversationPromptInjection = booleanField(
                    "allowConversationPromptInjection",
                    existing.allowConversationPromptInjection,
                ),
                tavernMode = booleanField("tavernMode", existing.tavernMode),
                tavernScriptsEnabled = booleanField("tavernScriptsEnabled", existing.tavernScriptsEnabled),
                useAssistantAvatar = booleanField("useAssistantAvatar", existing.useAssistantAvatar),
                enableWebSearch = booleanField("enableWebSearch", existing.enableWebSearch),
                enableMemory = booleanField("enableMemory", existing.enableMemory),
                useGlobalMemory = booleanField("useGlobalMemory", existing.useGlobalMemory),
                autoConsolidateMemory = booleanField("autoConsolidateMemory", existing.autoConsolidateMemory),
                enableRecentChatsReference = booleanField(
                    "enableRecentChatsReference",
                    existing.enableRecentChatsReference,
                ),
                enableTimeReminder = booleanField("enableTimeReminder", existing.enableTimeReminder),
                timeReminderIntervalMinutes = intField(
                    "timeReminderIntervalMinutes",
                    existing.timeReminderIntervalMinutes,
                ),
                mcpServers = mergeUuidSet("mcpServers", existing.mcpServers),
                libraryEntryIds = mergeUuidSet("libraryEntryIds", existing.libraryEntryIds),
                lorebookIds = mergeUuidSet("lorebookIds", existing.lorebookIds),
                diceIds = mergeUuidSet("diceIds", existing.diceIds),
                quickMessageIds = mergeUuidSet("quickMessageIds", existing.quickMessageIds),
                enabledSkills = mergeStringSet("enabledSkills", existing.enabledSkills),
                customHeaders = headerDrafts?.let { mergeHeaderDrafts(existing.customHeaders, it) }
                    ?: existing.customHeaders,
                customBodies = bodyDrafts?.let { mergeBodyDrafts(existing.customBodies, it) }
                    ?: existing.customBodies,
                extra = nextExtra,
            )

            validateAssistantValues(updated)
            return updated
        }

        private fun validateAssistantValues(assistant: DesktopAssistant) {
            assistant.temperature?.let { if (it !in 0f..2f) throw BadRequestException("temperature must be 0-2") }
            assistant.topP?.let { if (it !in 0f..1f) throw BadRequestException("topP must be 0-1") }
            assistant.topK?.let { if (it !in 1..100_000) throw BadRequestException("topK must be 1-100000") }
            assistant.frequencyPenalty?.let { if (it !in -2f..2f) throw BadRequestException("frequencyPenalty must be -2 to 2") }
            assistant.presencePenalty?.let { if (it !in -2f..2f) throw BadRequestException("presencePenalty must be -2 to 2") }
            assistant.repetitionPenalty?.let { if (it !in 0.01f..3f) throw BadRequestException("repetitionPenalty must be 0.01-3") }
            assistant.minP?.let { if (it !in 0f..1f) throw BadRequestException("minP must be 0-1") }
            assistant.topA?.let { if (it !in 0f..1f) throw BadRequestException("topA must be 0-1") }
            assistant.seed?.let { if (it < 0) throw BadRequestException("seed must be >= 0") }
            if (assistant.contextMessageLimit < 0) throw BadRequestException("contextMessageLimit must be >= 0")
            assistant.maxTokens?.let { if (it <= 0) throw BadRequestException("maxTokens must be > 0") }
            if (assistant.timeReminderIntervalMinutes < 1) {
                throw BadRequestException("timeReminderIntervalMinutes must be >= 1")
            }
            validatePromptPresetJson(assistant.promptPreset)
        }
    }

    private val _settingsFlow: MutableStateFlow<DesktopSettings>
    val settingsFlow: StateFlow<DesktopSettings>
    val current: DesktopSettings get() = _settingsFlow.value

    init {
        val initial = runBlocking { loadOrInitialize() }
        _settingsFlow = MutableStateFlow(initial)
        settingsFlow = _settingsFlow.asStateFlow()
    }

    fun projectedForWeb(): JsonObject = projectSettingsForWeb(current)

    fun findModelById(modelId: Uuid): Pair<ProviderSetting, Model>? = current.findModelById(modelId)

    fun resolveChatModel(assistantId: Uuid? = null): Pair<ProviderSetting, Model>? = current.resolveChatModel(assistantId)

    fun getAssistant(assistantId: Uuid): DesktopAssistant? = current.getAssistant(assistantId)

    fun getCurrentAssistant(): DesktopAssistant = current.getCurrentAssistant()

    /**
     * Single-transaction atomic onboarding: creates an enabled provider + chat model, sets it
     * as default `chatModelId` (and `fastModelId` if unset) and current assistant's model.
     * Any write error rolls back the entire transaction without leaving orphan providers.
     */
    suspend fun applyOnboardingSetup(request: DesktopOnboardingSetupRequest): DesktopOnboardingSetupResult {
        val type = request.type.trim().lowercase()
        val baseUrl = request.baseUrl.trim()
        val modelIdStr = request.modelId.trim()
        if (baseUrl.isEmpty()) throw BadRequestException("baseUrl must not be blank")
        if (modelIdStr.isEmpty()) throw BadRequestException("modelId must not be blank")

        val displayName = request.displayName?.trim()?.takeIf { it.isNotEmpty() } ?: modelIdStr
        val model = Model(
            id = Uuid.random(),
            modelId = modelIdStr,
            displayName = displayName,
            type = ModelType.CHAT,
            inputModalities = request.inputModalities,
            outputModalities = request.outputModalities,
            abilities = request.abilities,
        )
        val trimmedName = request.name.trim()
        val provider: ProviderSetting = when (type) {
            "openai" -> ProviderSetting.OpenAI(
                id = Uuid.random(),
                enabled = true,
                name = trimmedName.ifEmpty { "OpenAI" },
                apiKey = request.apiKey,
                baseUrl = baseUrl,
                customHeaders = request.customHeaders,
                models = listOf(model),
            )

            "claude" -> ProviderSetting.Claude(
                id = Uuid.random(),
                enabled = true,
                name = trimmedName.ifEmpty { "Claude" },
                apiKey = request.apiKey,
                baseUrl = baseUrl,
                customHeaders = request.customHeaders,
                models = listOf(model),
            )

            "google" -> ProviderSetting.Google(
                id = Uuid.random(),
                enabled = true,
                name = trimmedName.ifEmpty { "Google" },
                apiKey = request.apiKey,
                baseUrl = baseUrl,
                customHeaders = request.customHeaders,
                models = listOf(model),
            )

            else -> throw BadRequestException("Unsupported provider type: ${request.type}")
        }

        val updated = mutateInTransaction { state ->
            val nextProviders = state.providers + provider
            val activeAssistantId = state.preferences.assistantId
            val nextAssistants = state.preferences.assistants.map { assistant ->
                if (assistant.id == activeAssistantId) {
                    assistant.copy(chatModelId = model.id)
                } else {
                    assistant
                }
            }
            val nextPrefs = state.preferences.copy(
                chatModelId = model.id,
                fastModelId = state.preferences.fastModelId ?: model.id,
                assistants = nextAssistants,
            )
            state.copy(preferences = nextPrefs, providers = nextProviders)
        }

        return DesktopOnboardingSetupResult(
            provider = provider,
            model = model,
            settings = updated,
            projectedProvider = projectProviderForWeb(provider),
            projectedModel = projectModelForWeb(model),
            projectedSettings = projectSettingsForWeb(updated),
        )
    }

    // ---------- Providers CRUD ----------

    suspend fun createProvider(type: String, name: String? = null, rawOverrides: JsonObject? = null): ProviderSetting {
        val trimmedName = name?.trim().orEmpty()
        val base: ProviderSetting = when (type.trim().lowercase()) {
            "openai" -> ProviderSetting.OpenAI(name = trimmedName.ifEmpty { "OpenAI" })
            "claude" -> ProviderSetting.Claude(name = trimmedName.ifEmpty { "Claude" })
            "google" -> ProviderSetting.Google(name = trimmedName.ifEmpty { "Google" })
            else -> throw BadRequestException("Unsupported provider type: $type")
        }
        val created = if (rawOverrides != null) {
            mergeProviderUpdate(base, JsonObject(rawOverrides + ("type" to JsonPrimitive(type.trim().lowercase()))))
        } else {
            base
        }
        mutateInTransaction { state ->
            state.copy(providers = state.providers + created)
        }
        return created
    }

    suspend fun updateProvider(id: Uuid, rawBody: JsonObject): ProviderSetting {
        lateinit var saved: ProviderSetting
        mutateInTransaction { state ->
            val existing = state.providers.firstOrNull { it.id == id }
                ?: throw NotFoundException("Provider not found")
            val merged = mergeProviderUpdate(existing, rawBody)
            saved = merged
            state.copy(providers = state.providers.map { if (it.id == id) merged else it })
        }
        return saved
    }

    suspend fun setProviderEnabled(id: Uuid, enabled: Boolean): ProviderSetting {
        lateinit var saved: ProviderSetting
        mutateInTransaction { state ->
            val existing = state.providers.firstOrNull { it.id == id }
                ?: throw NotFoundException("Provider not found")
            val updated = existing.copyProvider(enabled = enabled)
            saved = updated
            state.copy(providers = state.providers.map { if (it.id == id) updated else it })
        }
        return saved
    }

    suspend fun reorderProviders(ids: List<Uuid>): List<ProviderSetting> {
        val updated = mutateInTransaction { state ->
            val reordered = reorderByIds(state.providers, ids) { it.id }
            state.copy(providers = reordered)
        }
        return updated.providers
    }

    suspend fun deleteProvider(id: Uuid): Boolean {
        var removed = false
        mutateInTransaction { state ->
            val target = state.providers.firstOrNull { it.id == id } ?: return@mutateInTransaction state
            removed = true
            val deletedModelIds = target.models.map { it.id }.toSet()
            val remainingProviders = state.providers.filterNot { it.id == id }
            val fallbackChat = remainingProviders
                .filter { it.enabled }
                .flatMap { it.models }
                .firstOrNull { it.type == ModelType.CHAT }
                ?.id
            val nextPrefs = state.preferences.copy(
                chatModelId = if (state.preferences.chatModelId in deletedModelIds) fallbackChat else state.preferences.chatModelId,
                fastModelId = if (state.preferences.fastModelId in deletedModelIds) fallbackChat else state.preferences.fastModelId,
                titleModelId = if (state.preferences.titleModelId in deletedModelIds) null else state.preferences.titleModelId,
                favoriteModels = state.preferences.favoriteModels.filterNot { it in deletedModelIds },
                assistants = state.preferences.assistants.map { assistant ->
                    if (assistant.chatModelId in deletedModelIds) assistant.copy(chatModelId = null) else assistant
                },
            )
            state.copy(preferences = nextPrefs, providers = remainingProviders)
        }
        return removed
    }

    // ---------- Models CRUD ----------

    suspend fun addModel(providerId: Uuid, model: Model): Model {
        val assigned = model.copy(id = model.id)
        mutateInTransaction { state ->
            val provider = state.providers.firstOrNull { it.id == providerId }
                ?: throw NotFoundException("Provider not found")
            val updatedProvider = provider.addModel(assigned)
            val nextPrefs = if (state.preferences.chatModelId == null && assigned.type == ModelType.CHAT && provider.enabled) {
                state.preferences.copy(
                    chatModelId = assigned.id,
                    fastModelId = state.preferences.fastModelId ?: assigned.id,
                )
            } else {
                state.preferences
            }
            state.copy(
                preferences = nextPrefs,
                providers = state.providers.map { if (it.id == providerId) updatedProvider else it },
            )
        }
        return assigned
    }

    suspend fun addModelFromJson(providerId: Uuid, rawBody: JsonObject): Model {
        val base = Model(id = Uuid.random())
        val created = mergeModelUpdate(base, rawBody)
        return addModel(providerId, created)
    }

    suspend fun updateModel(providerId: Uuid, modelId: Uuid, rawBody: JsonObject): Model {
        lateinit var saved: Model
        mutateInTransaction { state ->
            val provider = state.providers.firstOrNull { it.id == providerId }
                ?: throw NotFoundException("Provider not found")
            val existing = provider.models.firstOrNull { it.id == modelId }
                ?: throw NotFoundException("Model not found")
            val merged = mergeModelUpdate(existing, rawBody)
            saved = merged
            val updatedProvider = provider.editModel(merged)
            state.copy(providers = state.providers.map { if (it.id == providerId) updatedProvider else it })
        }
        return saved
    }

    suspend fun deleteModel(providerId: Uuid, modelId: Uuid): Boolean {
        var deleted = false
        mutateInTransaction { state ->
            val provider = state.providers.firstOrNull { it.id == providerId }
                ?: throw NotFoundException("Provider not found")
            if (provider.models.none { it.id == modelId }) return@mutateInTransaction state
            deleted = true
            val updatedProvider = provider.delModel(provider.models.first { it.id == modelId })
            val nextProviders = state.providers.map { if (it.id == providerId) updatedProvider else it }
            val fallbackChat = nextProviders
                .filter { it.enabled }
                .flatMap { it.models }
                .firstOrNull { it.type == ModelType.CHAT }
                ?.id
            val nextPrefs = state.preferences.copy(
                chatModelId = if (state.preferences.chatModelId == modelId) fallbackChat else state.preferences.chatModelId,
                fastModelId = if (state.preferences.fastModelId == modelId) fallbackChat else state.preferences.fastModelId,
                titleModelId = if (state.preferences.titleModelId == modelId) null else state.preferences.titleModelId,
                favoriteModels = state.preferences.favoriteModels.filterNot { it == modelId },
                assistants = state.preferences.assistants.map { assistant ->
                    if (assistant.chatModelId == modelId) assistant.copy(chatModelId = null) else assistant
                },
            )
            state.copy(preferences = nextPrefs, providers = nextProviders)
        }
        return deleted
    }

    // ---------- Model Slots & Quick Settings ----------

    suspend fun updateModelSlot(
        slot: String,
        modelId: Uuid?,
        assistantId: Uuid? = null,
        cliEffort: String? = null,
    ): DesktopSettings = mutateInTransaction { state ->
        if (modelId != null) {
            val found = state.findModelById(modelId)?.second
            if (found == null || found.type != ModelType.CHAT) {
                throw BadRequestException("Unknown chat model")
            }
        }
        val prefs = state.preferences
        val nextPrefs = when (slot) {
            "chat" -> prefs.copy(
                chatModelId = modelId ?: throw BadRequestException("Missing modelId"),
                chatCliEffort = cliEffort,
            )

            "fast" -> prefs.copy(
                fastModelId = modelId ?: throw BadRequestException("Missing modelId"),
                fastCliEffort = cliEffort,
            )

            "title" -> prefs.copy(titleModelId = modelId, titleCliEffort = cliEffort)

            "assistant" -> {
                val targetId = assistantId ?: throw BadRequestException("Missing assistant id")
                if (prefs.assistants.none { it.id == targetId }) {
                    throw NotFoundException("Assistant not found")
                }
                prefs.copy(
                    assistants = prefs.assistants.map { assistant ->
                        if (assistant.id == targetId) {
                            assistant.copy(chatModelId = modelId, chatCliEffort = cliEffort)
                        } else {
                            assistant
                        }
                    },
                )
            }

            else -> throw BadRequestException("Unknown model slot: $slot")
        }
        state.copy(preferences = nextPrefs)
    }

    suspend fun selectAssistant(assistantId: Uuid): DesktopSettings = mutateInTransaction { state ->
        if (state.preferences.assistants.none { it.id == assistantId }) {
            throw NotFoundException("Assistant not found")
        }
        state.copy(preferences = state.preferences.copy(assistantId = assistantId))
    }

    suspend fun updateAssistantModel(assistantId: Uuid, modelId: Uuid?): DesktopAssistant {
        lateinit var saved: DesktopAssistant
        mutateInTransaction { state ->
            if (modelId != null && state.findModelById(modelId) == null) {
                throw BadRequestException("Unknown chatModelId")
            }
            if (state.preferences.assistants.none { it.id == assistantId }) {
                throw NotFoundException("Assistant not found")
            }
            val nextAssistants = state.preferences.assistants.map { assistant ->
                if (assistant.id == assistantId) {
                    assistant.copy(chatModelId = modelId).also { saved = it }
                } else {
                    assistant
                }
            }
            state.copy(preferences = state.preferences.copy(assistants = nextAssistants))
        }
        return saved
    }

    suspend fun updateAssistantReasoningLevel(assistantId: Uuid, level: ReasoningLevel): DesktopAssistant {
        lateinit var saved: DesktopAssistant
        mutateInTransaction { state ->
            if (state.preferences.assistants.none { it.id == assistantId }) {
                throw NotFoundException("Assistant not found")
            }
            val nextAssistants = state.preferences.assistants.map { assistant ->
                if (assistant.id == assistantId) {
                    assistant.copy(reasoningLevel = level).also { saved = it }
                } else {
                    assistant
                }
            }
            state.copy(preferences = state.preferences.copy(assistants = nextAssistants))
        }
        return saved
    }

    suspend fun setFavoriteModels(modelIds: List<Uuid>): List<Uuid> {
        val updated = mutateInTransaction { state ->
            state.copy(preferences = state.preferences.copy(favoriteModels = modelIds.distinct()))
        }
        return updated.favoriteModels
    }

    // ---------- Assistants & Tags CRUD ----------

    suspend fun createAssistant(name: String = ""): DesktopAssistant {
        val assistant = DesktopAssistant(
            id = Uuid.random(),
            name = name.trim(),
            promptPreset = defaultDesktopPromptPreset(""),
        )
        mutateInTransaction { state ->
            state.copy(preferences = state.preferences.copy(assistants = state.preferences.assistants + assistant))
        }
        return assistant
    }

    suspend fun updateAssistant(id: Uuid, rawBody: JsonObject): DesktopAssistant {
        lateinit var saved: DesktopAssistant
        mutateInTransaction { state ->
            val existing = state.preferences.assistants.firstOrNull { it.id == id }
                ?: throw NotFoundException("Assistant not found")
            val merged = mergeAssistantPut(existing, rawBody)
            validateAssistantReferences(merged, state, onlyValidateKeys = null)
            saved = merged
            state.copy(
                preferences = state.preferences.copy(
                    assistants = state.preferences.assistants.map { if (it.id == id) merged else it },
                ),
            )
        }
        return saved
    }

    suspend fun patchAssistant(id: Uuid, changes: JsonObject, removed: JsonObject): DesktopAssistant {
        lateinit var saved: DesktopAssistant
        mutateInTransaction { state ->
            val existing = state.preferences.assistants.firstOrNull { it.id == id }
                ?: throw NotFoundException("Assistant not found")
            val merged = mergeAssistantPatch(existing, changes, removed)
            validateAssistantReferences(merged, state, onlyValidateKeys = changes.keys)
            saved = merged
            state.copy(
                preferences = state.preferences.copy(
                    assistants = state.preferences.assistants.map { if (it.id == id) merged else it },
                ),
            )
        }
        return saved
    }

    suspend fun deleteAssistant(id: Uuid): Boolean {
        if (isDefaultAssistant(id)) {
            throw BadRequestException("Cannot delete default assistant")
        }
        var deleted = false
        mutateInTransaction { state ->
            if (state.preferences.assistants.none { it.id == id }) return@mutateInTransaction state
            deleted = true
            val remaining = state.preferences.assistants.filterNot { it.id == id }
            val nextActive = if (state.preferences.assistantId == id) DEFAULT_DESKTOP_ASSISTANT_ID else state.preferences.assistantId
            state.copy(preferences = state.preferences.copy(assistants = remaining, assistantId = nextActive))
        }
        return deleted
    }

    suspend fun cloneAssistant(id: Uuid): DesktopAssistant {
        lateinit var cloned: DesktopAssistant
        mutateInTransaction { state ->
            val existing = state.preferences.assistants.firstOrNull { it.id == id }
                ?: throw NotFoundException("Assistant not found")
            cloned = existing.copy(
                id = Uuid.random(),
                name = if (existing.name.isBlank()) "Clone" else "${existing.name} (Clone)",
            )
            state.copy(preferences = state.preferences.copy(assistants = state.preferences.assistants + cloned))
        }
        return cloned
    }

    suspend fun reorderAssistants(ids: List<Uuid>): List<DesktopAssistant> {
        val updated = mutateInTransaction { state ->
            val reordered = reorderByIds(state.preferences.assistants, ids) { it.id }
            state.copy(preferences = state.preferences.copy(assistants = reordered))
        }
        return updated.assistants
    }

    suspend fun createAssistantTag(name: String): DesktopAssistantTag {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) throw BadRequestException("Tag name must not be blank")
        val tag = DesktopAssistantTag(id = Uuid.random(), name = trimmed)
        mutateInTransaction { state ->
            if (state.preferences.assistantTags.any { it.name.equals(trimmed, ignoreCase = true) }) {
                throw BadRequestException("Tag name already exists")
            }
            state.copy(
                preferences = state.preferences.copy(assistantTags = state.preferences.assistantTags + tag),
            )
        }
        return tag
    }

    suspend fun renameAssistantTag(id: Uuid, name: String): DesktopAssistantTag {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) throw BadRequestException("Tag name must not be blank")
        lateinit var saved: DesktopAssistantTag
        mutateInTransaction { state ->
            val existing = state.preferences.assistantTags.firstOrNull { it.id == id }
                ?: throw NotFoundException("Tag not found")
            if (state.preferences.assistantTags.any { it.id != id && it.name.equals(trimmed, ignoreCase = true) }) {
                throw BadRequestException("Tag name already exists")
            }
            saved = existing.copy(name = trimmed)
            state.copy(
                preferences = state.preferences.copy(
                    assistantTags = state.preferences.assistantTags.map { if (it.id == id) saved else it },
                ),
            )
        }
        return saved
    }

    suspend fun deleteAssistantTag(id: Uuid): Boolean {
        var deleted = false
        mutateInTransaction { state ->
            if (state.preferences.assistantTags.none { it.id == id }) return@mutateInTransaction state
            deleted = true
            state.copy(
                preferences = state.preferences.copy(
                    assistantTags = state.preferences.assistantTags.filterNot { it.id == id },
                    assistants = state.preferences.assistants.map { assistant ->
                        if (id in assistant.tags) assistant.copy(tags = assistant.tags.filterNot { it == id }) else assistant
                    },
                ),
            )
        }
        return deleted
    }

    suspend fun updateDisplaySetting(transform: (DesktopDisplaySetting) -> DesktopDisplaySetting): DesktopSettings =
        mutateInTransaction { state ->
            state.copy(preferences = state.preferences.copy(displaySetting = transform(state.preferences.displaySetting)))
        }

    suspend fun updatePreferences(transform: (DesktopPreferences) -> DesktopPreferences): DesktopSettings =
        mutateInTransaction { state ->
            state.copy(preferences = transform(state.preferences))
        }

    // ---------- Internal persistence ----------

    private suspend fun loadOrInitialize(): DesktopSettings {
        val existing = database.read { conn -> readSettingsFromConn(conn) }
        if (existing != null) return existing
        return database.writeTransaction { conn ->
            readSettingsFromConn(conn)?.let { return@writeTransaction it }
            val defaults = DesktopSettings(
                preferences = DesktopPreferences(),
                providers = emptyList(),
            )
            val now = nowMillis()
            upsertKey(
                conn,
                KEY_PREFERENCES,
                DesktopSettingsJson.encodeToString(DesktopPreferences.serializer(), defaults.preferences),
                now,
            )
            upsertKey(
                conn,
                KEY_PROVIDERS,
                DesktopSettingsJson.encodeToString(ListSerializer(ProviderSetting.serializer()), defaults.providers),
                now,
            )
            defaults
        }
    }

    private suspend fun mutateInTransaction(transform: (DesktopSettings) -> DesktopSettings): DesktopSettings {
        val updated = database.writeTransaction { conn ->
            val latest = readSettingsFromConn(conn) ?: DesktopSettings()
            val next = ensureDefaultAssistantPresent(transform(latest))
            val now = nowMillis()
            if (next.providers != latest.providers) {
                upsertKey(
                    conn,
                    KEY_PROVIDERS,
                    DesktopSettingsJson.encodeToString(ListSerializer(ProviderSetting.serializer()), next.providers),
                    now,
                )
            }
            if (next.preferences != latest.preferences) {
                upsertKey(
                    conn,
                    KEY_PREFERENCES,
                    DesktopSettingsJson.encodeToString(DesktopPreferences.serializer(), next.preferences),
                    now,
                )
            }
            next
        }
        _settingsFlow.value = updated
        return updated
    }

    private fun readSettingsFromConn(conn: Connection): DesktopSettings? {
        var prefsRaw: String? = null
        var providersRaw: String? = null
        conn.prepareStatement("SELECT key, value_json FROM desktop_settings WHERE key IN (?, ?)").use { ps ->
            ps.setString(1, KEY_PREFERENCES)
            ps.setString(2, KEY_PROVIDERS)
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    when (rs.getString(1)) {
                        KEY_PREFERENCES -> prefsRaw = rs.getString(2)
                        KEY_PROVIDERS -> providersRaw = rs.getString(2)
                    }
                }
            }
        }
        if (prefsRaw == null && providersRaw == null) return null
        val prefs = prefsRaw?.let {
            DesktopSettingsJson.decodeFromString(DesktopPreferences.serializer(), it)
        } ?: DesktopPreferences()
        val providers = providersRaw?.let {
            DesktopSettingsJson.decodeFromString(ListSerializer(ProviderSetting.serializer()), it)
        } ?: emptyList()
        return ensureDefaultAssistantPresent(DesktopSettings(preferences = prefs, providers = providers))
    }

    private fun ensureDefaultAssistantPresent(settings: DesktopSettings): DesktopSettings {
        val prefs = settings.preferences
        val assistants = if (prefs.assistants.any { it.id == DEFAULT_DESKTOP_ASSISTANT_ID }) {
            prefs.assistants
        } else {
            listOf(DesktopPreferences.defaultDesktopAssistant()) + prefs.assistants
        }
        val activeId = if (assistants.any { it.id == prefs.assistantId }) {
            prefs.assistantId
        } else {
            DEFAULT_DESKTOP_ASSISTANT_ID
        }
        return if (assistants === prefs.assistants && activeId == prefs.assistantId) {
            settings
        } else {
            settings.copy(preferences = prefs.copy(assistants = assistants, assistantId = activeId))
        }
    }

    private fun upsertKey(conn: Connection, key: String, valueJson: String, now: Long) {
        conn.prepareStatement(
            """
            INSERT INTO desktop_settings(key, value_json, updated_at)
            VALUES (?, ?, ?)
            ON CONFLICT(key) DO UPDATE SET
                value_json = excluded.value_json,
                updated_at = excluded.updated_at
            """.trimIndent(),
        ).use { ps ->
            ps.setString(1, key)
            ps.setString(2, valueJson)
            ps.setLong(3, now)
            ps.executeUpdate()
        }
    }

    private fun validateAssistantReferences(
        assistant: DesktopAssistant,
        state: DesktopSettings,
        onlyValidateKeys: Set<String>?,
    ) {
        if (onlyValidateKeys == null || "tags" in onlyValidateKeys) {
            val validTags = state.preferences.assistantTags.map { it.id }.toSet()
            if (!validTags.containsAll(assistant.tags)) {
                throw BadRequestException("tags contains unknown tag id")
            }
        }
        if (onlyValidateKeys == null || "chatModelId" in onlyValidateKeys) {
            assistant.chatModelId?.let { modelId ->
                if (state.findModelById(modelId) == null) {
                    throw BadRequestException("Unknown chatModelId")
                }
            }
        }
    }

    private fun <T> reorderByIds(existing: List<T>, ids: List<Uuid>, getId: (T) -> Uuid): List<T> {
        val existingIds = existing.map(getId)
        if (ids.size != existingIds.size || ids.toSet() != existingIds.toSet()) {
            throw BadRequestException("ids must be a permutation of existing ids")
        }
        val byId = existing.associateBy(getId)
        return ids.map { byId.getValue(it) }
    }
}
