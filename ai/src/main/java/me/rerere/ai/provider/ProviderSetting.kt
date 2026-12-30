package me.rerere.ai.provider

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.util.ConcatenatedJsonObjects
import me.rerere.ai.util.json
import java.security.MessageDigest
import kotlin.uuid.Uuid

@Serializable
enum class CredentialRotationStrategy {
    @SerialName("round_robin")
    ROUND_ROBIN,

    @SerialName("failover")
    FAILOVER,
}

@Serializable
data class ApiKeyEntry(
    val id: String = Uuid.random().toString(),
    val key: String = "",
    val label: String = "",
    val enabled: Boolean = true,
)

@Serializable
data class VertexServiceAccount(
    val id: String = Uuid.random().toString(),
    val label: String = "",
    val projectId: String = "",
    val serviceAccountEmail: String = "",
    val privateKey: String = "",
    /** 留空时继承提供商默认 location。 */
    val location: String = "",
    val enabled: Boolean = true,
)

data class VertexSaImportResult(
    val accounts: List<VertexServiceAccount>,
    val skippedCount: Int,
)

private val SPLIT_API_KEY_REGEX = "[\\s,]+".toRegex()
private const val MAX_IMPORTED_SA_COUNT = 200

fun splitLegacyApiKeys(raw: String): List<String> =
    raw.split(SPLIT_API_KEY_REGEX)
        .map { it.trim() }
        .filter { it.isNotBlank() }
        .distinct()

fun legacyApiKeyId(key: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(key.toByteArray(Charsets.UTF_8))
    val hex = digest.take(6).joinToString("") { "%02x".format(it) }
    return "legacy:$hex"
}

/** 仅用于展示的脱敏尾号预览，不暴露前缀或完整密钥。 */
fun maskApiKeyPreview(key: String): String {
    val trimmed = key.trim()
    if (trimmed.isEmpty()) return ""
    return if (trimmed.length >= 12) "••••${trimmed.takeLast(4)}" else "••••"
}

fun ApiKeyEntry.displayLabel(index: Int): String =
    label.trim().ifEmpty {
        maskApiKeyPreview(key).ifEmpty { "Key #${index + 1}" }
    }

fun VertexServiceAccount.displayLabel(index: Int): String =
    label.trim().ifEmpty {
        projectId.trim().ifEmpty {
            serviceAccountEmail.trim().substringBefore('@').ifEmpty { "SA #${index + 1}" }
        }
    }

fun VertexServiceAccount.resolvedLocation(defaultLocation: String): String =
    location.trim().ifEmpty { defaultLocation.trim().ifEmpty { "us-central1" } }

fun ProviderSetting.effectiveApiKeyEntries(): List<ApiKeyEntry> {
    val (rawLegacy, structured) = when (this) {
        is ProviderSetting.OpenAI -> apiKey to apiKeys
        is ProviderSetting.Google -> apiKey to apiKeys
        is ProviderSetting.Claude -> apiKey to apiKeys
        else -> return emptyList()
    }
    if (structured.isNotEmpty()) return structured
    return splitLegacyApiKeys(rawLegacy).map { k ->
        ApiKeyEntry(id = legacyApiKeyId(k), key = k)
    }
}

fun ProviderSetting.Google.effectiveServiceAccounts(): List<VertexServiceAccount> {
    if (serviceAccounts.isNotEmpty()) return serviceAccounts
    val proj = projectId.trim()
    val email = serviceAccountEmail.trim()
    val key = privateKey.trim()
    if (proj.isEmpty() && email.isEmpty() && key.isEmpty()) return emptyList()
    return listOf(
        VertexServiceAccount(
            id = "legacy",
            projectId = proj,
            serviceAccountEmail = email,
            privateKey = key,
            location = "",
            enabled = true,
        )
    )
}

// Vertex 上的 Interactions API 只开放 global 和 us/eu 多区域，不支持 us-central1 这类单区域
val VERTEX_INTERACTIONS_LOCATIONS: Set<String> = setOf("global", "us", "eu")

fun isVertexInteractionsLocation(location: String): Boolean =
    location.trim().lowercase() in VERTEX_INTERACTIONS_LOCATIONS

/**
 * 判断当前 Google 提供商配置是否应走 Gemini Interactions API。
 * 非 Vertex 直接看开关；Vertex 仅服务账号模式且满足区域条件时启用：
 * - 无启用凭证时看默认区域；
 * - FAILOVER 策略看主凭证（首个启用凭证）区域，避免静默跳过单区域主凭证；
 * - ROUND_ROBIN 策略要求全部启用凭证均处于 global/us/eu，避免混合池静默丢弃单区域轮询凭证。
 */
fun ProviderSetting.Google.usesInteractionsApi(): Boolean {
    if (!useInteractionsApi) return false
    if (!vertexAI) return true
    if (!useServiceAccount) return false
    val enabled = effectiveServiceAccounts().filter { it.enabled }
    return when {
        enabled.isEmpty() -> isVertexInteractionsLocation(location)
        rotationStrategy == CredentialRotationStrategy.FAILOVER ->
            isVertexInteractionsLocation(enabled.first().resolvedLocation(location))
        else ->
            enabled.all { isVertexInteractionsLocation(it.resolvedLocation(location)) }
    }
}

fun ProviderSetting.rotationStrategyOrDefault(): CredentialRotationStrategy = when (this) {
    is ProviderSetting.OpenAI -> rotationStrategy
    is ProviderSetting.Google -> rotationStrategy
    is ProviderSetting.Claude -> rotationStrategy
    else -> CredentialRotationStrategy.ROUND_ROBIN
}

/**
 * 解析单条 JSON 对象、JSON 数组 `[{...}]`，或连续/换行分隔的多段服务账号 JSON。
 */
fun parseVertexServiceAccountJsons(raw: String): VertexSaImportResult {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return VertexSaImportResult(emptyList(), 0)

    fun extractAccount(obj: JsonObject): VertexServiceAccount? {
        val projectId = (obj["project_id"] ?: obj["projectId"])?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val email = (obj["client_email"] ?: obj["serviceAccountEmail"])?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val privateKey = (obj["private_key"] ?: obj["privateKey"])?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        if (projectId.isEmpty() || email.isEmpty() || privateKey.isEmpty()) return null
        val location = obj["location"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        val label = obj["label"]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
        return VertexServiceAccount(
            label = label,
            projectId = projectId,
            serviceAccountEmail = email,
            privateKey = privateKey,
            location = location,
            enabled = true,
        )
    }

    val direct = runCatching { json.parseToJsonElement(trimmed) }.getOrNull()
    if (direct is JsonObject) {
        val acc = extractAccount(direct)
        return if (acc != null) VertexSaImportResult(listOf(acc), 0) else VertexSaImportResult(emptyList(), 1)
    }
    if (direct is JsonArray) {
        val accounts = mutableListOf<VertexServiceAccount>()
        var skipped = 0
        for (element in direct.take(MAX_IMPORTED_SA_COUNT)) {
            val acc = (element as? JsonObject)?.let(::extractAccount)
            if (acc != null) accounts += acc else skipped++
        }
        return VertexSaImportResult(accounts, skipped)
    }

    val ranges = scanTopLevelJsonObjects(trimmed) ?: return VertexSaImportResult(emptyList(), 1)
    if (ranges.isEmpty()) return VertexSaImportResult(emptyList(), 1)
    val accounts = mutableListOf<VertexServiceAccount>()
    var skipped = 0
    for (range in ranges) {
        val obj = runCatching { json.parseToJsonElement(trimmed.substring(range)) as? JsonObject }.getOrNull()
        val acc = obj?.let(::extractAccount)
        if (acc != null) accounts += acc else skipped++
    }
    return VertexSaImportResult(accounts, skipped)
}

private fun scanTopLevelJsonObjects(input: String): List<IntRange>? {
    val ranges = mutableListOf<IntRange>()
    var i = 0
    var commaSinceLast = false
    while (i < input.length) {
        val c = input[i]
        when {
            c.isWhitespace() -> i++
            c == ',' -> {
                if (ranges.isEmpty() || commaSinceLast) return null
                commaSinceLast = true
                i++
            }
            c == '{' -> {
                if (ranges.size >= MAX_IMPORTED_SA_COUNT) break
                val end = ConcatenatedJsonObjects.findContainerEnd(input, i) ?: return null
                ranges += i..end
                commaSinceLast = false
                i = end + 1
            }
            else -> return null
        }
    }
    if (commaSinceLast) return null
    return ranges
}

@Serializable
data class BalanceOption(
    val enabled: Boolean = false, // 是否开启余额获取功能
    val apiPath: String = "/credits", // 余额获取API路径
    val resultPath: String = "data.total_usage", // 余额获取JSON路径
)

@Serializable
enum class ClaudePromptCacheTtl(val apiValue: String?) {
    @SerialName("5m")
    FIVE_MINUTES(null),

    @SerialName("1h")
    ONE_HOUR("1h")
}

@Serializable
data class CliEffortOption(val id: String, val label: String)

@Serializable
enum class CliVision { UNKNOWN, SUPPORTED, UNSUPPORTED }

@Serializable
data class CliModelInfo(
    val efforts: List<CliEffortOption> = emptyList(),
    val defaultEffortId: String? = null,
    val vision: CliVision = CliVision.UNKNOWN,
    val toolHandoff: Boolean = false,
    val unavailableReason: String? = null,
)

@Serializable
sealed class ProviderSetting {
    abstract val id: Uuid
    abstract val enabled: Boolean
    abstract val name: String
    abstract val models: List<Model>
    abstract val balanceOption: BalanceOption
    abstract val customHeaders: List<CustomHeader>
    abstract val avatar: AIAvatar?

    abstract val builtIn: Boolean

    abstract fun addModel(model: Model): ProviderSetting
    abstract fun editModel(model: Model): ProviderSetting
    abstract fun delModel(model: Model): ProviderSetting
    abstract fun moveMove(from: Int, to: Int): ProviderSetting
    abstract fun copyProvider(
        id: Uuid = this.id,
        enabled: Boolean = this.enabled,
        name: String = this.name,
        models: List<Model> = this.models,
        balanceOption: BalanceOption = this.balanceOption,
        customHeaders: List<CustomHeader> = this.customHeaders,
        builtIn: Boolean = this.builtIn,
        avatar: AIAvatar? = this.avatar,
    ): ProviderSetting

    @Serializable
    @SerialName("openai")
    data class OpenAI(
        override val id: Uuid = Uuid.random(),
        override val enabled: Boolean = true,
        override val name: String = "OpenAI",
        override val models: List<Model> = emptyList(),
        override val balanceOption: BalanceOption = BalanceOption(),
        val quotaQuery: QuotaQuery? = null,
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = false,
        val apiKey: String = "",
        val apiKeys: List<ApiKeyEntry> = emptyList(),
        val rotationStrategy: CredentialRotationStrategy = CredentialRotationStrategy.ROUND_ROBIN,
        val baseUrl: String = "https://api.openai.com/v1",
        val chatCompletionsPath: String = "/chat/completions",
        val useResponseApi: Boolean = false,
        val includeHistoryReasoning: Boolean = true,
        val responsesPath: String = "/responses",
        override val avatar: AIAvatar? = null,
    ) : ProviderSetting() {
        override fun addModel(model: Model): ProviderSetting {
            return copy(models = models + model)
        }

        override fun editModel(model: Model): ProviderSetting {
            return copy(models = models.map { if (it.id == model.id) model.copy() else it })
        }

        override fun delModel(model: Model): ProviderSetting {
            return copy(models = models.filter { it.id != model.id })
        }

        override fun moveMove(
            from: Int,
            to: Int
        ): ProviderSetting {
            return copy(models = models.toMutableList().apply {
                val model = removeAt(from)
                add(to, model)
            })
        }

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            balanceOption: BalanceOption,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
            avatar: AIAvatar?,
        ): ProviderSetting {
            return this.copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                customHeaders = customHeaders,
                builtIn = builtIn,
                balanceOption = balanceOption,
                avatar = avatar,
            )
        }
    }

    @Serializable
    @SerialName("google")
    data class Google(
        override val id: Uuid = Uuid.random(),
        override val enabled: Boolean = true,
        override val name: String = "Google",
        override val models: List<Model> = emptyList(),
        override val balanceOption: BalanceOption = BalanceOption(),
        val quotaQuery: QuotaQuery? = null,
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = false,
        val apiKey: String = "",
        val apiKeys: List<ApiKeyEntry> = emptyList(),
        val baseUrl: String = "https://generativelanguage.googleapis.com/v1beta",
        val vertexAI: Boolean = false,
        val useServiceAccount: Boolean = false,
        val privateKey: String = "", // only for vertex AI service account
        val serviceAccountEmail: String = "", // only for vertex AI service account
        val location: String = "us-central1", // only for vertex AI service account
        val projectId: String = "", // only for vertex AI service account
        val serviceAccounts: List<VertexServiceAccount> = emptyList(),
        val rotationStrategy: CredentialRotationStrategy = CredentialRotationStrategy.ROUND_ROBIN,
        val useInteractionsApi: Boolean = false,
        /** Vertex streaming only: ask Gemini 3+ to stream function-call arguments (`partialArgs`). */
        val streamFunctionCallArguments: Boolean = true,
        override val avatar: AIAvatar? = null,
    ) : ProviderSetting() {
        override fun addModel(model: Model): ProviderSetting {
            return copy(models = models + model)
        }

        override fun editModel(model: Model): ProviderSetting {
            return copy(models = models.map { if (it.id == model.id) model.copy() else it })
        }

        override fun delModel(model: Model): ProviderSetting {
            return copy(models = models.filter { it.id != model.id })
        }

        override fun moveMove(
            from: Int,
            to: Int
        ): ProviderSetting {
            return copy(models = models.toMutableList().apply {
                val model = removeAt(from)
                add(to, model)
            })
        }

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            balanceOption: BalanceOption,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
            avatar: AIAvatar?,
        ): ProviderSetting {
            return this.copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                customHeaders = customHeaders,
                builtIn = builtIn,
                balanceOption = balanceOption,
                avatar = avatar,
            )
        }
    }

    @Serializable
    @SerialName("claude")
    data class Claude(
        override val id: Uuid = Uuid.random(),
        override val enabled: Boolean = true,
        override val name: String = "Claude",
        override val models: List<Model> = emptyList(),
        override val balanceOption: BalanceOption = BalanceOption(),
        val quotaQuery: QuotaQuery? = null,
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = false,
        val apiKey: String = "",
        val apiKeys: List<ApiKeyEntry> = emptyList(),
        val rotationStrategy: CredentialRotationStrategy = CredentialRotationStrategy.ROUND_ROBIN,
        val baseUrl: String = "https://api.anthropic.com/v1",
        val promptCaching: Boolean = false,
        val promptCacheTtl: ClaudePromptCacheTtl = ClaudePromptCacheTtl.FIVE_MINUTES,
        override val avatar: AIAvatar? = null,
    ) : ProviderSetting() {
        override fun addModel(model: Model): ProviderSetting {
            return copy(models = models + model)
        }

        override fun editModel(model: Model): ProviderSetting {
            return copy(models = models.map { if (it.id == model.id) model.copy() else it })
        }

        override fun delModel(model: Model): ProviderSetting {
            return copy(models = models.filter { it.id != model.id })
        }

        override fun moveMove(
            from: Int,
            to: Int
        ): ProviderSetting {
            return copy(models = models.toMutableList().apply {
                val model = removeAt(from)
                add(to, model)
            })
        }

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            balanceOption: BalanceOption,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
            avatar: AIAvatar?,
        ): ProviderSetting {
            return this.copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                customHeaders = customHeaders,
                balanceOption = balanceOption,
                builtIn = builtIn,
                avatar = avatar,
            )
        }
    }

    @Serializable
    @SerialName("codex")
    data class Codex(
        override val id: Uuid = Uuid.random(),
        override val enabled: Boolean = false,
        override val name: String = "Codex",
        override val models: List<Model> = emptyList(),
        override val balanceOption: BalanceOption = BalanceOption(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = true,
        override val avatar: AIAvatar? = null,
    ) : ProviderSetting() {
        override fun addModel(model: Model): ProviderSetting = copy(models = models + model)

        override fun editModel(model: Model): ProviderSetting =
            copy(models = models.map { if (it.id == model.id) model.copy() else it })

        override fun delModel(model: Model): ProviderSetting =
            copy(models = models.filter { it.id != model.id })

        override fun moveMove(from: Int, to: Int): ProviderSetting {
            return copy(models = models.toMutableList().apply {
                val model = removeAt(from)
                add(to, model)
            })
        }

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            balanceOption: BalanceOption,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
            avatar: AIAvatar?,
        ): ProviderSetting {
            return copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                customHeaders = customHeaders,
                balanceOption = balanceOption,
                builtIn = builtIn,
                avatar = avatar,
            )
        }
    }

    @Serializable
    @SerialName("siwc")
    data class Siwc(
        override val id: Uuid = Uuid.random(),
        override val enabled: Boolean = false,
        override val name: String = "ChatGPT (SIWC)",
        override val models: List<Model> = emptyList(),
        override val balanceOption: BalanceOption = BalanceOption(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = true,
        override val avatar: AIAvatar? = null,
    ) : ProviderSetting() {
        override fun addModel(model: Model) = copy(models = models + model)
        override fun editModel(model: Model) = copy(models = models.map { if (it.id == model.id) model else it })
        override fun delModel(model: Model) = copy(models = models.filterNot { it.id == model.id })
        override fun moveMove(from: Int, to: Int) = copy(models = models.toMutableList().apply { add(to, removeAt(from)) })

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            balanceOption: BalanceOption,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
            avatar: AIAvatar?,
        ) = copy(
            id = id,
            enabled = enabled,
            name = name,
            models = models,
            balanceOption = balanceOption,
            customHeaders = customHeaders,
            builtIn = builtIn,
            avatar = avatar,
        )
    }

    @Serializable
    @SerialName("devin")
    data class Devin(
        override val id: Uuid = Uuid.random(),
        override val enabled: Boolean = false,
        override val name: String = "Devin",
        override val models: List<Model> = emptyList(),
        override val balanceOption: BalanceOption = BalanceOption(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = true,
        val clientVersion: String = "3000.10.23",
        val deviceSeed: String = "",
        override val avatar: AIAvatar? = null,
    ) : ProviderSetting() {
        override fun addModel(model: Model): ProviderSetting = copy(models = models + model)

        override fun editModel(model: Model): ProviderSetting =
            copy(models = models.map { if (it.id == model.id) model.copy() else it })

        override fun delModel(model: Model): ProviderSetting =
            copy(models = models.filter { it.id != model.id })

        override fun moveMove(from: Int, to: Int): ProviderSetting {
            return copy(models = models.toMutableList().apply {
                val model = removeAt(from)
                add(to, model)
            })
        }

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            balanceOption: BalanceOption,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
            avatar: AIAvatar?,
        ): ProviderSetting {
            return copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                customHeaders = customHeaders,
                balanceOption = balanceOption,
                builtIn = builtIn,
                avatar = avatar,
            )
        }
    }

    @Serializable
    @SerialName("antigravity")
    data class Antigravity(
        override val id: Uuid = Uuid.random(),
        override val enabled: Boolean = false,
        override val name: String = "Antigravity",
        override val models: List<Model> = emptyList(),
        override val balanceOption: BalanceOption = BalanceOption(),
        override val customHeaders: List<CustomHeader> = emptyList(),
        @Transient override val builtIn: Boolean = true,
        /** 上报的 Antigravity 客户端版本；空 = 自动（auto-updater manifest，取不到用 2.9.1）。 */
        val clientVersion: String = "",
        override val avatar: AIAvatar? = null,
    ) : ProviderSetting() {
        override fun addModel(model: Model): ProviderSetting = copy(models = models + model)

        override fun editModel(model: Model): ProviderSetting =
            copy(models = models.map { if (it.id == model.id) model.copy() else it })

        override fun delModel(model: Model): ProviderSetting =
            copy(models = models.filter { it.id != model.id })

        override fun moveMove(from: Int, to: Int): ProviderSetting {
            return copy(models = models.toMutableList().apply {
                val model = removeAt(from)
                add(to, model)
            })
        }

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            balanceOption: BalanceOption,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
            avatar: AIAvatar?,
        ): ProviderSetting {
            return copy(
                id = id,
                enabled = enabled,
                name = name,
                models = models,
                customHeaders = customHeaders,
                balanceOption = balanceOption,
                builtIn = builtIn,
                avatar = avatar,
            )
        }
    }

    @Serializable
    @SerialName("antigravity_cli")
    data class AntigravityCli(
        override val id: Uuid = ID,
        override val enabled: Boolean = true,
        override val name: String = "Antigravity CLI",
        override val models: List<Model> = emptyList(),
        val hostId: String? = null,
        val generation: String? = null,
        val sourceRevision: String? = null,
        val needsBinding: Boolean = false,
        val catalog: Map<String, CliModelInfo> = emptyMap(),
        val refreshError: String? = null,
        @Transient override val builtIn: Boolean = true,
        override val avatar: AIAvatar? = null,
    ) : ProviderSetting() {
        override val customHeaders get() = emptyList<CustomHeader>()
        override val balanceOption get() = BalanceOption()

        fun unavailableReason(modelId: String, effort: String?): String? =
            if (hostId == null) "请绑定本机 CLI 环境" else null

        /** Called by a slot's explicit “use model default” action, never by a catalogue refresh. */
        fun resetUnavailableEffort(modelId: String, effort: String?): String? {
            if (effort == null) return null
            val info = catalog[modelId] ?: return effort
            return effort.takeUnless { hostId != null && info.efforts.none { option -> option.id == it } }
        }

        // Only a local discovery can change the identity or capabilities of a CLI model.
        override fun addModel(model: Model) = this
        override fun delModel(model: Model) = this
        override fun editModel(model: Model) = copy(models = models.map {
            if (it.id == model.id) it.copy(displayName = model.displayName, avatar = model.avatar) else it
        })
        override fun moveMove(from: Int, to: Int) = copy(models = models.toMutableList().apply {
            add(to, removeAt(from))
        })

        override fun copyProvider(
            id: Uuid,
            enabled: Boolean,
            name: String,
            models: List<Model>,
            balanceOption: BalanceOption,
            customHeaders: List<CustomHeader>,
            builtIn: Boolean,
            avatar: AIAvatar?,
        ) = copy(enabled = enabled, name = name, avatar = avatar)

        companion object {
            val ID = Uuid.parse("85a25e1e-8035-49fb-a51d-23bc9ecbcac0")
        }
    }

    companion object {
        val Types by lazy {
            listOf(
                OpenAI::class,
                Google::class,
                Claude::class,
            )
        }
    }
}
