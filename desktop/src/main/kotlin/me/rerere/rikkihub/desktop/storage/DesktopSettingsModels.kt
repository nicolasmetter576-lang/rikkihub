package me.rerere.rikkihub.desktop.storage

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.CustomHeader
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.util.ImageSendSetting
import kotlin.uuid.Uuid

val DEFAULT_DESKTOP_ASSISTANT_ID: Uuid = Uuid.parse("0950e2dc-9bd5-4801-afa3-aa887aa36b4e")
const val PROMPT_PRESET_GLOBAL_ORDER_ID: Int = 100001
const val PROMPT_PRESET_MAIN_ID: String = "main"

val DesktopSettingsJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = true
}

fun defaultDesktopPromptPreset(mainPrompt: String = ""): JsonObject = buildJsonObject {
    put("prompts", buildJsonArray {
        add(buildJsonObject {
            put("identifier", PROMPT_PRESET_MAIN_ID)
            put("name", "Main Prompt")
            put("role", "system")
            put("content", mainPrompt)
            put("system_prompt", true)
            put("marker", false)
        })
    })
    put("prompt_order", buildJsonArray {
        add(buildJsonObject {
            put("character_id", PROMPT_PRESET_GLOBAL_ORDER_ID)
            put("order", buildJsonArray {
                add(buildJsonObject {
                    put("identifier", PROMPT_PRESET_MAIN_ID)
                    put("enabled", true)
                })
            })
        })
    })
}

@Serializable
data class DesktopRuntimeInfo(
    val host: String = "desktop",
    val draftStorage: String = "server",
    val capabilities: List<String> = DEFAULT_CAPABILITIES,
) {
    companion object {
        val DEFAULT_CAPABILITIES: List<String> = listOf(
            "chat",
            "providers",
            "models",
            "assistants",
            "folders",
            "search",
            "attachments",
            "desktopDrafts",
        )
    }
}

@Serializable
data class DesktopDisplaySetting(
    val userNickname: String = "",
    val showUserAvatar: Boolean = true,
    val showModelIcon: Boolean = true,
    val showModelName: Boolean = true,
    val showTokenUsage: Boolean = true,
    val showThinkingContent: Boolean = true,
    val autoCloseThinking: Boolean = true,
    val codeBlockAutoWrap: Boolean = false,
    val codeBlockAutoCollapse: Boolean = false,
    val showLineNumbers: Boolean = false,
    val sendOnEnter: Boolean = false,
    val enableAutoScroll: Boolean = true,
    val chatScrollMode: String? = null,
    val fontSizeRatio: Float = 1.0f,
    val pasteLongTextAsFile: Boolean = false,
    val pasteLongTextThreshold: Int = 1000,
    val showUpdates: Boolean = false,
    val chatFontFamily: String = "default",
    val renderChatMarkdown: Boolean = true,
    val enableLatexRendering: Boolean = true,
    val imageSend: ImageSendSetting = ImageSendSetting(),
) {
    fun resolvedChatScrollMode(): String =
        normalizeChatScrollMode(chatScrollMode)
            ?: if (enableAutoScroll) "FOLLOW_REPLY" else "MANUAL"

    fun withChatScrollMode(mode: String): DesktopDisplaySetting {
        val normalized = requireNotNull(normalizeChatScrollMode(mode)) { "Invalid chatScrollMode: $mode" }
        return copy(
            chatScrollMode = normalized,
            enableAutoScroll = normalized == "FOLLOW_REPLY",
        )
    }

    companion object {
        fun normalizeChatScrollMode(raw: String?): String? = when (raw?.trim()?.uppercase()) {
            "FOLLOW_REPLY" -> "FOLLOW_REPLY"
            "PIN_MESSAGE" -> "PIN_MESSAGE"
            "MANUAL" -> "MANUAL"
            else -> null
        }
    }
}

@Serializable
data class DesktopNetworkSetting(
    val userAgent: String = "",
    val proxyUrl: String = "",
    val proxyUsername: String = "",
    val proxyPassword: String = "",
    val enableAutoRetry: Boolean = true,
    val enableRateLimitRetry: Boolean = true,
    val enableModelHeartbeat: Boolean = true,
)

@Serializable
data class DesktopPromptPolish(
    val enabled: Boolean = false,
)

@Serializable
data class DesktopAssistantTag(
    val id: Uuid = Uuid.random(),
    val name: String,
)

@Serializable
data class DesktopNotePreset(
    val id: Uuid = Uuid.random(),
    val title: String = "",
    val content: String = "",
)

@Serializable
data class DesktopAssistant(
    val id: Uuid = Uuid.random(),
    val name: String = "",
    val enabled: Boolean = true,
    val cardNote: String = "",
    val cardWide: Boolean = false,
    val chatModelId: Uuid? = null,
    val chatCliEffort: String? = null,
    val reasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val tags: List<Uuid> = emptyList(),
    val promptPreset: JsonObject = defaultDesktopPromptPreset(""),
    val temperature: Float? = null,
    val topP: Float? = null,
    val topK: Int? = null,
    val frequencyPenalty: Float? = null,
    val presencePenalty: Float? = null,
    val repetitionPenalty: Float? = null,
    val minP: Float? = null,
    val topA: Float? = null,
    val seed: Long? = null,
    val contextMessageLimit: Int = 0,
    val streamOutput: Boolean = true,
    val enableMessageTitle: Boolean = false,
    val maxTokens: Int? = null,
    val messageTemplate: String = "{{ message }}",
    val allowConversationSystemPrompt: Boolean = false,
    val allowConversationPromptInjection: Boolean = false,
    val tavernMode: Boolean = false,
    val tavernScriptsEnabled: Boolean = false,
    val useAssistantAvatar: Boolean = false,
    val enableWebSearch: Boolean = false,
    val enableMemory: Boolean = false,
    val useGlobalMemory: Boolean = false,
    val autoConsolidateMemory: Boolean = true,
    val enableRecentChatsReference: Boolean = false,
    val enableTimeReminder: Boolean = false,
    val timeReminderIntervalMinutes: Int = 60,
    val mcpServers: Set<Uuid> = emptySet(),
    val libraryEntryIds: Set<Uuid> = emptySet(),
    val lorebookIds: Set<Uuid> = emptySet(),
    val diceIds: Set<Uuid> = emptySet(),
    val quickMessageIds: Set<Uuid> = emptySet(),
    val enabledSkills: Set<String> = emptySet(),
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBodies: List<CustomBody> = emptyList(),
    val extra: JsonObject = JsonObject(emptyMap()),
)

val DesktopAssistant.mainPromptText: String
    get() {
        val prompts = promptPreset["prompts"] as? JsonArray ?: return ""
        for (item in prompts) {
            val obj = item as? JsonObject ?: continue
            val identifier = (obj["identifier"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (identifier == PROMPT_PRESET_MAIN_ID) {
                return (obj["content"] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()
            }
        }
        return ""
    }

fun DesktopAssistant.withMainPromptText(text: String): DesktopAssistant {
    val existingPrompts = (promptPreset["prompts"] as? JsonArray).orEmpty()
    val hasMain = existingPrompts.any { element ->
        val obj = element as? JsonObject ?: return@any false
        (obj["identifier"] as? JsonPrimitive)?.takeIf { it.isString }?.content == PROMPT_PRESET_MAIN_ID
    }
    val nextPrompts = if (hasMain) {
        JsonArray(existingPrompts.map { element ->
            val obj = element as? JsonObject ?: return@map element
            val id = (obj["identifier"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (id == PROMPT_PRESET_MAIN_ID) {
                JsonObject(obj + ("content" to JsonPrimitive(text)))
            } else {
                element
            }
        })
    } else {
        val mainEntry = buildJsonObject {
            put("identifier", PROMPT_PRESET_MAIN_ID)
            put("name", "Main Prompt")
            put("role", "system")
            put("content", text)
            put("system_prompt", true)
            put("marker", false)
        }
        JsonArray(listOf(mainEntry) + existingPrompts)
    }

    val existingOrders = (promptPreset["prompt_order"] as? JsonArray).orEmpty()
    val hasGlobalOrder = existingOrders.any { element ->
        val obj = element as? JsonObject ?: return@any false
        (obj["character_id"] as? JsonPrimitive)?.content == PROMPT_PRESET_GLOBAL_ORDER_ID.toString()
    }
    val nextOrders = if (hasGlobalOrder) {
        JsonArray(existingOrders.map { element ->
            val obj = element as? JsonObject ?: return@map element
            if ((obj["character_id"] as? JsonPrimitive)?.content != PROMPT_PRESET_GLOBAL_ORDER_ID.toString()) {
                return@map element
            }
            val orderArr = (obj["order"] as? JsonArray).orEmpty()
            val hasMainOrder = orderArr.any { item ->
                val itemObj = item as? JsonObject ?: return@any false
                (itemObj["identifier"] as? JsonPrimitive)?.takeIf { it.isString }?.content == PROMPT_PRESET_MAIN_ID
            }
            if (hasMainOrder) {
                element
            } else {
                val mainOrder = buildJsonObject {
                    put("identifier", PROMPT_PRESET_MAIN_ID)
                    put("enabled", true)
                }
                JsonObject(obj + ("order" to JsonArray(listOf(mainOrder) + orderArr)))
            }
        })
    } else {
        JsonArray(existingOrders + buildJsonObject {
            put("character_id", PROMPT_PRESET_GLOBAL_ORDER_ID)
            put("order", buildJsonArray {
                add(buildJsonObject {
                    put("identifier", PROMPT_PRESET_MAIN_ID)
                    put("enabled", true)
                })
            })
        })
    }

    val mergedPreset = JsonObject(promptPreset + mapOf("prompts" to nextPrompts, "prompt_order" to nextOrders))
    return copy(promptPreset = mergedPreset)
}

/**
 * Matches Android `Assistant.legacyMainPrompt(conversationSystemPrompt)`:
 * uses conversation override when allowed and non-blank, otherwise falls back to `promptPreset` `main` entry.
 */
fun DesktopAssistant.legacyMainPrompt(conversationSystemPrompt: String?): String =
    if (allowConversationSystemPrompt && !conversationSystemPrompt.isNullOrBlank()) {
        conversationSystemPrompt
    } else {
        mainPromptText
    }

@Serializable
data class DesktopPreferences(
    val assistantId: Uuid = DEFAULT_DESKTOP_ASSISTANT_ID,
    val chatModelId: Uuid? = null,
    val fastModelId: Uuid? = null,
    val titleModelId: Uuid? = null,
    val chatCliEffort: String? = null,
    val fastCliEffort: String? = null,
    val titleCliEffort: String? = null,
    val enableAutoTitle: Boolean = true,
    val assistants: List<DesktopAssistant> = listOf(defaultDesktopAssistant()),
    val assistantTags: List<DesktopAssistantTag> = emptyList(),
    val favoriteModels: List<Uuid> = emptyList(),
    val notePresets: List<DesktopNotePreset>? = null,
    val dynamicColor: Boolean = false,
    val themeId: String = "default",
    val developerMode: Boolean = false,
    val displaySetting: DesktopDisplaySetting = DesktopDisplaySetting(),
    val networkSetting: DesktopNetworkSetting = DesktopNetworkSetting(),
    val promptPolish: DesktopPromptPolish = DesktopPromptPolish(enabled = false),
    val webServerJwtEnabled: Boolean = false,
) {
    companion object {
        fun defaultDesktopAssistant(): DesktopAssistant = DesktopAssistant(
            id = DEFAULT_DESKTOP_ASSISTANT_ID,
            name = "",
            promptPreset = defaultDesktopPromptPreset(""),
        )
    }
}

data class DesktopSettings(
    val preferences: DesktopPreferences = DesktopPreferences(),
    val providers: List<ProviderSetting> = emptyList(),
    val runtime: DesktopRuntimeInfo = DesktopRuntimeInfo(),
) {
    val assistantId: Uuid get() = preferences.assistantId
    val chatModelId: Uuid? get() = preferences.chatModelId
    val fastModelId: Uuid? get() = preferences.fastModelId
    val titleModelId: Uuid? get() = preferences.titleModelId
    val assistants: List<DesktopAssistant> get() = preferences.assistants
    val assistantTags: List<DesktopAssistantTag> get() = preferences.assistantTags
    val favoriteModels: List<Uuid> get() = preferences.favoriteModels
    val displaySetting: DesktopDisplaySetting get() = preferences.displaySetting
    val networkSetting: DesktopNetworkSetting get() = preferences.networkSetting

    fun findModelById(modelId: Uuid): Pair<ProviderSetting, Model>? {
        for (provider in providers) {
            val model = provider.models.firstOrNull { it.id == modelId }
            if (model != null) return provider to model
        }
        return null
    }

    fun getAssistant(id: Uuid): DesktopAssistant? = assistants.firstOrNull { it.id == id }

    fun getCurrentAssistant(): DesktopAssistant =
        getAssistant(assistantId) ?: assistants.firstOrNull() ?: DesktopPreferences.defaultDesktopAssistant()

    fun resolveChatModel(assistantId: Uuid? = null): Pair<ProviderSetting, Model>? {
        val assistant = assistantId?.let(::getAssistant) ?: getCurrentAssistant()
        val preferred = assistant.chatModelId ?: chatModelId
        if (preferred != null) {
            val resolved = findModelById(preferred)
            if (resolved != null && resolved.first.enabled) return resolved
        }
        for (provider in providers) {
            if (!provider.enabled) continue
            val firstChat = provider.models.firstOrNull { it.type == ModelType.CHAT }
            if (firstChat != null) return provider to firstChat
        }
        return null
    }
}

data class DesktopOnboardingSetupRequest(
    val type: String,
    val name: String,
    val baseUrl: String,
    val apiKey: String,
    val modelId: String,
    val displayName: String? = null,
    val customHeaders: List<CustomHeader> = emptyList(),
    val inputModalities: List<Modality> = listOf(Modality.TEXT),
    val outputModalities: List<Modality> = listOf(Modality.TEXT),
    val abilities: List<ModelAbility> = emptyList(),
)

data class DesktopOnboardingSetupResult(
    val provider: ProviderSetting,
    val model: Model,
    val settings: DesktopSettings,
    val projectedProvider: JsonObject,
    val projectedModel: JsonObject,
    val projectedSettings: JsonObject,
)
