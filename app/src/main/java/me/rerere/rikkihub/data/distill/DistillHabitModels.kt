package me.rerere.rikkihub.data.distill

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.rikkihub.data.datastore.Settings
import java.util.Locale

/**
 * Fixed cross-genre prompts, user-specified distillation instruction, and key normalization
 * for the optional Model Habit Reference (模型习惯参照) module.
 */
object DistillHabitDefaults {
    const val DEFAULT_SAMPLES_PER_PROMPT: Int = 2
    const val MIN_SAMPLES_PER_PROMPT: Int = 1
    const val MAX_SAMPLES_PER_PROMPT: Int = 4

    /**
     * Exact user-specified instruction prepended to the reference when enabled for distillation.
     * Never sent to writing models or included in exported style files.
     */
    const val REFERENCE_INSTRUCTION: String =
        "下面附有一份参照，归纳了写作模型在没有文风提示时的共同习惯，只用来帮助你判断哪些写法值得写入。" +
            "原文与参照一致的写法无须写入。" +
            "原文与参照不同的写法，即使在小说中十分常见，也应当写明原文怎样写。" +
            "成品不要提及这份参照，也不要写成对其中习惯的否定或禁令。"

    const val INDUCTION_SYSTEM_PROMPT: String =
        "你正在分析同一个写作模型在没有文风提示的情况下，面对多道不同题材题目写出的多篇短文。\n" +
            "请只归纳跨题目反复出现的写法共性，不要复述单篇情节，不要对这些写法做优劣评价，也不要写成写作建议或禁令。\n" +
            "重点观察以下几个方面：\n" +
            "1. 视角与叙述习惯（人称、聚焦方式、叙述者是否习惯总结或点题、开头与收尾常见写法）。\n" +
            "2. 句式与节奏（长短句分布、连接词与修饰语习惯、动作与心理穿插方式、段落结构）。\n" +
            "3. 描写与修辞（偏爱的感官、意象、比喻、高频词或固定搭配、环境与情绪的常见对应）。\n" +
            "4. 对白与格式（对白密度、说话动词和神态提示语习惯、标点与分段特点）。\n\n" +
            "只在确实跨越至少两道不同题目重复出现时才写入。如果某项没有明显共性，直接略过。\n" +
            "输出简洁清晰的中文分点说明，便于后续作为文风对比的客观参照。"

    /**
     * Five cross-genre fixed writing prompts covering daily life, historical/wuxia, near-future
     * sci-fi, urban mystery, and rural family scenes. Neutral and free of style prescriptions or
     * word-count constraints so only the writing model's own default habits emerge.
     */
    val PROMPTS: List<DistillHabitPrompt> = listOf(
        DistillHabitPrompt(
            id = "daily_repair_shop",
            genre = "现代日常",
            title = "晚高峰前的修车铺",
            prompt = "傍晚快下雨时，一位上班族推着后轮漏气的自行车走进巷口修车铺，铺子里只有正在收摊的老师傅。写下两人从进门、检查车胎到修好离开的经过。",
        ),
        DistillHabitPrompt(
            id = "wuxia_ferry_inn",
            genre = "古代江湖",
            title = "渡口客栈",
            prompt = "深秋傍晚，渡口停航，三名素不相识的旅人被迫同住一间通铺客栈。其中一人发现包袱里的信封被人动过，但门窗都从里面闩着。写下他们发现异常后的反应与交涉。",
        ),
        DistillHabitPrompt(
            id = "scifi_relay_shift",
            genre = "近未来科幻",
            title = "轨道中继站换班",
            prompt = "在远离地球的一座无人值守中继站里，负责例行巡检的两名维修员在换班前发现一块备用蓄电模块的温度读数持续偏高，但自检系统显示一切正常。写下他们排查故障的过程。",
        ),
        DistillHabitPrompt(
            id = "mystery_library_card",
            genre = "都市悬疑",
            title = "失踪的借阅卡",
            prompt = "旧城区图书馆准备闭馆清点时，管理员在地下书库最里层的阅览桌上发现一盏亮着的台灯、一本摊开的旧地方志，以及一张十年前早已注销的借阅卡。写下管理员沿着线索在馆内查看的经过。",
        ),
        DistillHabitPrompt(
            id = "rural_solstice_kitchen",
            genre = "乡土家庭",
            title = "冬至夜的灶间",
            prompt = "冬至傍晚，在外打工的姐姐临时提前一天回到老家，推开灶间门时，母亲正在生火煮饺子，弟弟蹲在门槛边剥蒜。写下这一家人在灶间准备晚饭时的日常片段。",
        ),
    )

    fun normalizeSamplesPerPrompt(value: Int?): Int =
        (value ?: DEFAULT_SAMPLES_PER_PROMPT).coerceIn(MIN_SAMPLES_PER_PROMPT, MAX_SAMPLES_PER_PROMPT)
}

/**
 * Deterministic storage key separating habit profiles by writing provider, model, and thinking
 * effort so different models or reasoning efforts never mix.
 */
object DistillHabitProfileKey {
    const val DEFAULT_EFFORT_TOKEN = "default"

    fun normalizeEffort(effort: String?): String =
        effort?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() } ?: DEFAULT_EFFORT_TOKEN

    fun of(
        providerId: String?,
        modelId: String?,
        thinkingEffort: String?,
    ): String {
        val provider = providerId?.trim().orEmpty()
        val model = modelId?.trim().orEmpty()
        val effort = normalizeEffort(thinkingEffort)
        return "$provider|$model|$effort"
    }

    fun fromSelection(selection: DistillModelSelection): String =
        of(
            providerId = selection.providerId,
            modelId = selection.modelId,
            thinkingEffort = selection.thinkingEffort,
        )

    fun resolve(
        settings: Settings,
        selection: DistillModelSelection?,
    ): String? {
        val resolution = DistillGeneration.resolveTarget(
            settings = settings,
            requestSelection = selection,
        )
        return when (resolution) {
            is DistillModelResolution.Ready -> fromSelection(resolution.target.selectionSnapshot)
            is DistillModelResolution.Unavailable -> {
                val snap = resolution.selectionSnapshot
                if (!snap.modelId.isNullOrBlank()) fromSelection(snap) else null
            }
        }
    }
}

@Serializable
data class DistillHabitPrompt(
    val id: String,
    val genre: String,
    val title: String,
    val prompt: String,
)

@Serializable
data class DistillHabitStatItem(
    val text: String,
    val count: Int,
    val sampleCount: Int,
    val promptCount: Int = 0,
)

@Serializable
data class DistillHabitSentenceStats(
    val sampleCount: Int = 0,
    val totalChars: Int = 0,
    val avgSampleChars: Int = 0,
    val sentenceCount: Int = 0,
    val avgSentenceLength: Double = 0.0,
    val shortSentenceRatio: Double = 0.0,
    val longSentenceRatio: Double = 0.0,
    val dialogueRatio: Double = 0.0,
    val paragraphCount: Int = 0,
    val avgParagraphLength: Double = 0.0,
)

@Serializable
data class DistillHabitStats(
    val sentence: DistillHabitSentenceStats = DistillHabitSentenceStats(),
    val repeatedWords: List<DistillHabitStatItem> = emptyList(),
    val repeatedPatterns: List<DistillHabitStatItem> = emptyList(),
    val summaryText: String = "",
)

/**
 * Saved habit reference profile for one `(providerId, modelId, thinkingEffort)` slot.
 * Shared across all books for distillation reference only.
 */
@Serializable
data class DistillHabitProfile(
    val key: String,
    val model: DistillModelSelection,
    val samplesPerPrompt: Int = DistillHabitDefaults.DEFAULT_SAMPLES_PER_PROMPT,
    val promptCount: Int = DistillHabitDefaults.PROMPTS.size,
    val sampleCount: Int = 0,
    val summary: String = "",
    val stats: DistillHabitStats = DistillHabitStats(),
    val summaryModel: DistillModelSelection? = null,
    val usage: DistillJobUsage = DistillJobUsage(),
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
) {
    fun formatReferenceBody(): String {
        val parts = ArrayList<String>(2)
        summary.trim().takeIf { it.isNotEmpty() }?.let { parts.add(it) }
        stats.summaryText.trim().takeIf { it.isNotEmpty() }?.let {
            parts.add("用词与句式统计：\n$it")
        }
        return parts.joinToString("\n\n")
    }

    val hasUsableContent: Boolean
        get() = summary.isNotBlank() || stats.summaryText.isNotBlank()
}

/**
 * Persisted inside `DistillConfig` JSON without altering Room schema.
 * Stores all saved per-(provider, model, effort) habit profiles alongside the active selection
 * and optional enable toggle.
 */
@Serializable
data class DistillHabitConfig(
    val enabled: Boolean = false,
    val activeProfileKey: String? = null,
    val selectedWritingModel: DistillModelSelection? = null,
    val samplesPerPrompt: Int = DistillHabitDefaults.DEFAULT_SAMPLES_PER_PROMPT,
    val profiles: Map<String, DistillHabitProfile> = emptyMap(),
) {
    val activeProfile: DistillHabitProfile?
        get() = activeProfileKey?.let { profiles[it] }

    /**
     * Full reference text to attach to extraction prompts when enabled, or empty string when
     * disabled or when no usable active profile exists.
     */
    fun buildEnabledReferenceText(): String {
        if (!enabled) return ""
        val profile = activeProfile ?: return ""
        val body = profile.formatReferenceBody()
        if (body.isBlank()) return ""
        return buildString {
            append(DistillHabitDefaults.REFERENCE_INSTRUCTION)
            append("\n\n【写作模型默认习惯参照】\n")
            append(body)
        }
    }
}

@Serializable
enum class DistillHabitRunStatus {
    @SerialName("idle")
    IDLE,

    @SerialName("running")
    RUNNING,

    @SerialName("stopping")
    STOPPING,

    @SerialName("completed")
    COMPLETED,

    @SerialName("stopped")
    STOPPED,

    @SerialName("failed")
    FAILED;

    val isActive: Boolean
        get() = this == RUNNING || this == STOPPING
}

@Serializable
enum class DistillHabitRunStage {
    @SerialName("idle")
    IDLE,

    @SerialName("writing")
    WRITING,

    @SerialName("analyzing")
    ANALYZING,

    @SerialName("summarizing")
    SUMMARIZING,

    @SerialName("done")
    DONE,
}

@Serializable
data class DistillHabitRunState(
    val runId: String = "",
    val status: DistillHabitRunStatus = DistillHabitRunStatus.IDLE,
    val stage: DistillHabitRunStage = DistillHabitRunStage.IDLE,
    val profileKey: String? = null,
    val model: DistillModelSelection? = null,
    val samplesPerPrompt: Int = DistillHabitDefaults.DEFAULT_SAMPLES_PER_PROMPT,
    val totalSamples: Int = 0,
    val completedSamples: Int = 0,
    val failedSamples: Int = 0,
    val usage: DistillJobUsage = DistillJobUsage(),
    val errorCode: String? = null,
    val errorHttpStatus: Int? = null,
    val startedAt: Long = 0L,
    val updatedAt: Long = 0L,
    val finishedAt: Long? = null,
)

@Serializable
data class DistillHabitSnapshot(
    val config: DistillHabitConfig = DistillHabitConfig(),
    val prompts: List<DistillHabitPrompt> = DistillHabitDefaults.PROMPTS,
    val run: DistillHabitRunState = DistillHabitRunState(),
    val enabledHabitReference: String = "",
)

@Serializable
data class DistillHabitGenerateRequest(
    val writingModel: DistillModelSelection? = null,
    val samplesPerPrompt: Int? = null,
    val forceRegenerate: Boolean = false,
)

sealed interface DistillHabitStartResult {
    data class Started(
        val run: DistillHabitRunState,
        val snapshot: DistillHabitSnapshot,
    ) : DistillHabitStartResult

    data class Reused(
        val profile: DistillHabitProfile,
        val config: DistillConfig,
        val snapshot: DistillHabitSnapshot,
    ) : DistillHabitStartResult

    data class Rejected(
        val errorCode: String,
        val selectionSnapshot: DistillModelSelection? = null,
    ) : DistillHabitStartResult
}
