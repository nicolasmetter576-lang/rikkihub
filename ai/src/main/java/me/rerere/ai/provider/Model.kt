package me.rerere.ai.provider

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

@Serializable
data class AIAvatar(
    val kind: String,
    val value: String,
) {
    val imagePathOrNull: String?
        get() = value.takeIf { kind == KIND_IMAGE && isValidImagePath(it) }

    val emojiOrNull: String?
        get() = value.trim().takeIf {
            kind == KIND_EMOJI && it.isNotEmpty() && it.length <= MAX_EMOJI_LENGTH &&
                it.none { ch -> ch.isISOControl() }
        }

    val iconKeyOrNull: String?
        get() = value.trim().takeIf {
            kind == KIND_ICON && it in BUILTIN_AI_ICON_KEYS
        }

    /** 跨设备分享或导入时剥离本地图片引用，仅允许安全的 emoji 或随包内置图标 key。 */
    fun sanitizedForShare(): AIAvatar? = when (kind) {
        KIND_EMOJI -> emojiOrNull?.let(::emoji)
        KIND_ICON -> iconKeyOrNull?.let(::icon)
        else -> null
    }

    companion object {
        const val KIND_IMAGE = "image"
        const val KIND_EMOJI = "emoji"
        const val KIND_ICON = "icon"

        const val MAX_EMOJI_LENGTH = 32
        const val FILE_PREFIX = "ai-avatar-"
        const val UPLOAD_PATH_PREFIX = "upload/ai-avatar-"
        val FILE_NAME_REGEX = Regex("^ai-avatar-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.png$")
        val IMAGE_PATH_REGEX = Regex("^upload/ai-avatar-[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}\\.png$")

        fun image(relativePath: String) = AIAvatar(KIND_IMAGE, relativePath)
        fun emoji(emoji: String) = AIAvatar(KIND_EMOJI, emoji)
        fun icon(iconKey: String) = AIAvatar(KIND_ICON, iconKey)

        fun isValidImagePath(path: String): Boolean = IMAGE_PATH_REGEX.matches(path)
        fun isValidFileName(fileName: String): Boolean = FILE_NAME_REGEX.matches(fileName)
        fun isDedicatedAvatarPrefix(nameOrPath: String): Boolean {
            val normalized = nameOrPath.removePrefix("/")
            return normalized.startsWith(FILE_PREFIX) || normalized.startsWith(UPLOAD_PATH_PREFIX)
        }
    }
}

/** 随包内置的 AI/搜索图标资产白名单（与 app/src/main/assets/icons 一一对应）。 */
val BUILTIN_AI_ICON_KEYS: Set<String> = linkedSetOf(
    "openai.svg",
    "claude-color.svg",
    "anthropic.svg",
    "gemini-color.svg",
    "google-color.svg",
    "gemma-color.svg",
    "deepseek-color.svg",
    "qwen-color.svg",
    "alibabacloud-color.svg",
    "doubao-color.svg",
    "bytedance-color.svg",
    "zhipu-color.svg",
    "kimi-color.svg",
    "moonshot.svg",
    "xai.svg",
    "grok.svg",
    "meta-color.svg",
    "mistral-color.svg",
    "hunyuan-color.svg",
    "minimax-color.svg",
    "stepfun-color.svg",
    "internlm-color.svg",
    "cohere-color.svg",
    "perplexity-color.svg",
    "nvidia-color.svg",
    "sensenova-color.svg",
    "thinkingmachines.svg",
    "ling.png",
    "xiaomimimo.svg",
    "longcat-color.svg",
    "openrouter.svg",
    "siliconflow.svg",
    "ollama.svg",
    "github.svg",
    "cloudflare-color.svg",
    "cerebras-color.svg",
    "groq.svg",
    "vercel.svg",
    "ppio-color.svg",
    "302ai.svg",
    "tokenpony.svg",
    "juhenext.png",
    "codex.svg",
    "devin.svg",
    "rikkihub.svg",
    "tavern.png",
    "elevenlabs.svg",
    "fish-audio.svg",
    "anysearch-color.svg",
    "bing.png",
    "brave.svg",
    "exa.png",
    "firecrawl.svg",
    "jina.svg",
    "linkup.png",
    "metaso.svg",
    "searxng.svg",
    "tavily.png",
)

@Serializable
data class Model(
    val modelId: String = "",
    val displayName: String = "",
    val id: Uuid = Uuid.random(),
    val type: ModelType = ModelType.CHAT,
    val customHeaders: List<CustomHeader> = emptyList(),
    val customBodies: List<CustomBody> = emptyList(),
    val inputModalities: List<Modality> = listOf(Modality.TEXT),
    val outputModalities: List<Modality> = listOf(Modality.TEXT),
    val abilities: List<ModelAbility> = emptyList(),
    val tools: Set<BuiltInTools> = emptySet(),
    val providerOverwrite: ProviderSetting? = null,
    val ccDisguise: Boolean = false,
    // 上下文窗口大小（token），输入区的用量环和统计详情按它计算占比
    val contextLength: Int = DEFAULT_MODEL_CONTEXT_LENGTH,
    // 价格（每百万 token，货币由设置里的统计货币决定），只用于统计页估算花费
    val pricing: ModelPricing? = null,
    // 旧版只保存了数字，无法区分手动选择与目录初值。
    val codexManualContext: Boolean? = null,
    val avatar: AIAvatar? = null,
)

/**
 * 按空格分隔的关键词筛选模型：忽略大小写，每个关键词都要命中模型 ID 或显示名称的一部分，
 * 关键词之间不要求顺序。没有关键词时返回原列表。
 */
fun List<Model>.filterByKeywords(query: String): List<Model> {
    val keywords = query.split(" ").filter { it.isNotBlank() }
    if (keywords.isEmpty()) return this
    return filter { model ->
        keywords.all { keyword ->
            model.modelId.contains(keyword, ignoreCase = true) ||
                model.displayName.contains(keyword, ignoreCase = true)
        }
    }
}

/**
 * 每百万 token 的价格。未填的项不计入已知花费/覆盖率，不代表免费；
 * [cachedInput] 未填时缓存命中按 [input] 计。
 * 输入 token 已包含缓存命中的部分，输出已包含思考 token。
 */
@Serializable
data class ModelPricing(
    val input: Double? = null,
    val output: Double? = null,
    val cachedInput: Double? = null,
) {
    val isEmpty: Boolean get() = input == null && output == null && cachedInput == null

    /** 有明确价格的计费 token；未填价格不是免费，明确的 0 价格仍算已知。 */
    fun pricedTokens(promptTokens: Long, completionTokens: Long, cachedTokens: Long): Long {
        val cached = cachedTokens.coerceIn(0, promptTokens.coerceAtLeast(0))
        return (if (input != null) (promptTokens - cached).coerceAtLeast(0) else 0) +
            (if (cachedInput != null || input != null) cached else 0) +
            (if (output != null) completionTokens.coerceAtLeast(0) else 0)
    }

    /** 按这份价格算一笔用量的花费 */
    fun cost(promptTokens: Long, completionTokens: Long, cachedTokens: Long): Double {
        val cached = cachedTokens.coerceIn(0, promptTokens.coerceAtLeast(0))
        val uncached = (promptTokens - cached).coerceAtLeast(0)
        val inputPrice = input ?: 0.0
        return (uncached * inputPrice + cached * (cachedInput ?: inputPrice) + completionTokens * (output ?: 0.0)) / 1_000_000.0
    }
}

const val DEFAULT_MODEL_CONTEXT_LENGTH = 1_000_000

/** 上下文窗口的上限（界面与创造助手的校验用） */
const val MAX_MODEL_CONTEXT_LENGTH = 100_000_000

@Serializable
enum class ModelType {
    CHAT,
    IMAGE,
    EMBEDDING,
}

@Serializable
enum class Modality {
    TEXT,
    IMAGE,
}

@Serializable
enum class ModelAbility {
    TOOL,
    REASONING,
}

// 模型(提供商)提供的内置工具选项
@Serializable
sealed class BuiltInTools {
    // https://ai.google.dev/gemini-api/docs/google-search?hl=zh-cn
    @Serializable
    @SerialName("search")
    data object Search : BuiltInTools()

    // https://ai.google.dev/gemini-api/docs/url-context?hl=zh-cn
    @Serializable
    @SerialName("url_context")
    data object UrlContext : BuiltInTools()

    @Serializable
    @SerialName("image_generation")
    data object ImageGeneration : BuiltInTools()
}



