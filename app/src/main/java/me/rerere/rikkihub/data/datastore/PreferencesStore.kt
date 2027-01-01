package me.rerere.rikkihub.data.datastore

import me.rerere.rikkihub.R
import androidx.annotation.StringRes
import me.rerere.rikkihub.ui.theme.Appearance
import me.rerere.rikkihub.ui.theme.fromStorage
import me.rerere.rikkihub.data.ai.ProviderSpendLimit
import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import android.util.Log
import androidx.datastore.core.CorruptionException
import androidx.datastore.core.DataStore
import androidx.datastore.core.IOException
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.SharedPreferencesMigration
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import androidx.datastore.preferences.preferencesDataStoreFile
import io.pebbletemplates.pebble.PebbleEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.flow.first
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicInteger
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.ccdisguise.ClaudeCodeDisguiseConfig
import me.rerere.ai.claudelife.CacheKeepAliveConfig
import me.rerere.ai.util.ImageSendSetting
import me.rerere.ai.provider.Model
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.ai.mcp.McpServerConfig
import me.rerere.common.prompt.PromptRegistry
import me.rerere.common.prompt.PromptTemplate
import me.rerere.common.prompt.PromptTemplateCodec
import me.rerere.common.prompt.PromptTemplateListSerializer
import me.rerere.rikkihub.data.ai.tools.ToolOverride
import me.rerere.rikkihub.data.cli.CliEnvOverride
import me.rerere.rikkihub.data.cli.CliHistoryPrompt
import me.rerere.rikkihub.data.cli.CustomCliAgentConfig
import me.rerere.rikkihub.data.ai.tools.ToolExecutionConfig
import me.rerere.rikkihub.data.ai.CompressionConfig
import me.rerere.rikkihub.data.ai.MemoryDreamConfig
import me.rerere.rikkihub.data.ai.polish.PromptPolishConfig
import me.rerere.rikkihub.data.ai.qubagu.QubaguConfig
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoConfig
import me.rerere.rikkihub.data.ai.zaizao.ZaizaoConfig
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition
import me.rerere.rikkihub.data.creator.session.CreatorCanonicalizer
import kotlinx.serialization.builtins.ListSerializer
import me.rerere.rikkihub.data.datastore.SettingsLedger.WorkspaceOrigin
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.effectiveWorkspaceBindingId
import me.rerere.rikkihub.data.model.effectiveWorkspaceIds
import me.rerere.rikkihub.data.model.isWorkspaceSelectionCorrupted
import me.rerere.rikkihub.data.model.normalizeWorkspaceIds
import me.rerere.rikkihub.data.model.withWorkspaceIds
import me.rerere.rikkihub.data.model.workspaceIds
import me.rerere.rikkihub.data.datastore.migration.PreferenceStoreV5Migration
import me.rerere.rikkihub.data.datastore.migration.PreferenceStoreV6Migration
import me.rerere.rikkihub.data.datastore.migration.PreferenceStoreV7Migration
import me.rerere.rikkihub.data.assistive.AssistiveBallConfig
import me.rerere.rikkihub.data.cli.CliAgentDefaultConfig
import me.rerere.rikkihub.data.cli.CliPermissionMode
import me.rerere.rikkihub.data.datastore.migration.PreferenceStoreV10Migration
import me.rerere.rikkihub.data.datastore.migration.PreferenceStoreV11Migration
import me.rerere.rikkihub.data.datastore.migration.PreferenceStoreV9Migration
import me.rerere.rikkihub.data.model.AssistantPresets
import me.rerere.rikkihub.data.model.LibraryEntryMeta
import me.rerere.rikkihub.data.model.PromptEntrySerializer
import me.rerere.rikkihub.data.model.TavernSettings
import me.rerere.rikkihub.data.model.withLibraryMeta
import me.rerere.tavern.core.PromptRole
import me.rerere.tavern.prompt.PromptEntry
import me.rerere.rikkihub.data.mutation.ExpectedVersions
import me.rerere.rikkihub.data.mutation.MutationActor
import me.rerere.rikkihub.data.mutation.MutationConflictException
import me.rerere.rikkihub.data.mutation.MutationDomain
import me.rerere.rikkihub.data.mutation.MutationOutcome
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.mutation.MutationFencedException
import me.rerere.rikkihub.data.mutation.VersionToken
import me.rerere.rikkihub.data.ai.prompts.DEFAULT_MESSAGE_TITLE_PROMPT
import me.rerere.rikkihub.data.ai.prompts.DEFAULT_OCR_PROMPT
import me.rerere.rikkihub.data.ai.prompts.DEFAULT_SUGGESTION_PROMPT
import me.rerere.rikkihub.data.ai.prompts.DEFAULT_TITLE_PROMPT
import me.rerere.rikkihub.data.ai.prompts.DEFAULT_TRANSLATION_PROMPT
import me.rerere.rikkihub.data.ai.prompts.LEARNING_MODE_PROMPT
import me.rerere.asr.ASRProviderSetting
import me.rerere.rikkihub.data.datastore.migration.PreferenceStoreV1Migration
import me.rerere.rikkihub.data.datastore.migration.PreferenceStoreV2Migration
import me.rerere.rikkihub.data.datastore.migration.PreferenceStoreV3Migration
import me.rerere.rikkihub.data.datastore.migration.PreferenceStoreV4Migration
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.detachDistillLinks
import me.rerere.rikkihub.data.model.SubagentPolicy
import me.rerere.rikkihub.data.model.genericDefaultsFor
import me.rerere.rikkihub.data.model.mergeCollaborationEdit
import me.rerere.rikkihub.data.ai.tools.isToolEnabled
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.model.Avatar
import me.rerere.rikkihub.data.model.CollaborationConfig
import me.rerere.rikkihub.data.model.Dice
import me.rerere.rikkihub.data.model.Lorebook
import me.rerere.rikkihub.data.model.QuickMessage
import me.rerere.rikkihub.data.model.Tag
import me.rerere.rikkihub.data.sync.s3.S3Config
import me.rerere.rikkihub.ui.theme.CustomTheme
import me.rerere.rikkihub.ui.theme.PresetThemes
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.encodeBuffered
import me.rerere.rikkihub.utils.toMutableStateFlow
import me.rerere.search.SearchCommonOptions
import me.rerere.search.SearchServiceOptions
import me.rerere.tts.provider.TTSProviderSetting
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import kotlin.uuid.Uuid
import me.rerere.mediagen.provider.MediaGenerationProviderSetting

private const val TAG = "PreferencesStore"

private const val SETTINGS_STORE_NAME = "settings"

// 读取失败时的最大重试次数（重试不含首次读取，共最多 1+N 次）
internal const val SETTINGS_READ_MAX_RETRIES = 3

// 重试退避基数（毫秒）：第 i 次重试等待 base shl i，即 100/200/400ms
internal const val SETTINGS_READ_RETRY_BASE_DELAY_MS = 100L

@Volatile
private var settingsStoreFile: java.io.File? = null

private val Context.settingsStore by preferencesDataStore(
    name = SETTINGS_STORE_NAME,
    corruptionHandler = ReplaceFileCorruptionHandler { exception ->
        // 文件已损坏无法解析，先留一份原文件用于排查/抢救，再交给 DataStore 重建为空
        Log.e(TAG, "Settings datastore corrupted, resetting", exception)
        val file = settingsStoreFile
        if (file == null || backupCorruptedSettingsFile(file) == null) {
            Log.e(TAG, "Failed to backup corrupted settings file")
        }
        emptyPreferences()
    },
    produceMigrations = { context ->
        // 委托在 getValue 内先调 produceMigrations 再创建 DataStore，这里拿到的
        // 是 applicationContext；corruptionHandler 构造时还没有文件路径，只能
        // 借这里记录，损坏处理（发生在首次读取之后）时再使用。
        settingsStoreFile = context.preferencesDataStoreFile(SETTINGS_STORE_NAME)
        listOf(
            PreferenceStoreV1Migration(),
            PreferenceStoreV2Migration(),
            PreferenceStoreV3Migration(),
            PreferenceStoreV4Migration(),
            PreferenceStoreV5Migration(),
            PreferenceStoreV6Migration(),
            PreferenceStoreV7Migration(context),
            PreferenceStoreV9Migration(),
            PreferenceStoreV10Migration(),
            PreferenceStoreV11Migration(),
        )
    }
)

/**
 * 设置读取重试：仅对临时 IO 错误重试（有界，退避基数 [SETTINGS_READ_RETRY_BASE_DELAY_MS]
 * 的指数退避），重试耗尽后原异常继续向上抛出；绝不回退为空配置，否则默认值会被当成
 * 用户数据写回、覆盖全部设置。CorruptionException 走 corruptionHandler 不走重试；
 * 取消异常由 retryWhen 直接传播且不算一次失败。
 *
 * [delayMillis]/[report] 为可注入参数：生产调用方用默认实现（真实 delay + logcat），
 * 单元测试注入 no-op 以离线运行。
 */
internal fun Flow<Preferences>.withSettingsReadRetry(
    maxRetries: Int = SETTINGS_READ_MAX_RETRIES,
    baseDelayMs: Long = SETTINGS_READ_RETRY_BASE_DELAY_MS,
    delayMillis: suspend (Long) -> Unit = { delay(it) },
    report: (attempt: Long, cause: Throwable) -> Unit = { attempt, cause ->
        Log.w(TAG, "Failed to read settings, retrying (${attempt + 1}/$maxRetries)", cause)
    },
): Flow<Preferences> = retryWhen { cause, attempt ->
    val shouldRetry =
        cause is IOException && cause !is CorruptionException && attempt < maxRetries
    if (shouldRetry) {
        report(attempt, cause)
        delayMillis(baseDelayMs shl attempt.toInt())
    }
    shouldRetry
}

/**
 * DataStore 损坏重建前的抢救备份：把损坏文件原样复制为同目录
 * `<name>.corrupt-<timestampMillis>`。返回备份文件；失败返回 null（不抛异常，
 * 保证 handler 仍然返回空配置让 DataStore 重建）。
 */
internal fun backupCorruptedSettingsFile(
    file: java.io.File,
    timestampMillis: () -> Long = System::currentTimeMillis,
): java.io.File? {
    val parent = file.parentFile ?: return null
    val backup = java.io.File(parent, "${file.name}.corrupt-${timestampMillis()}")
    return runCatching {
        file.copyTo(backup)
        backup
    }.getOrNull()
}

class SettingsStore private constructor(
    private val dataStore: DataStore<Preferences>,
    private val mutationRuntime: MutationRuntime,
    scope: CoroutineScope,
    private val launchCounter: LaunchCounterStore = LaunchCounterStore(),
    private val templateInvalidator: (() -> Unit)? = null,
    private val workspaceExists: suspend SettingsStore.(String) -> Boolean = { get<WorkspaceDAO>().getById(it) != null },
    private val workspaceEntity: suspend SettingsStore.(String) -> WorkspaceEntity? = { get<WorkspaceDAO>().getById(it) },
) : KoinComponent {
    constructor(context: Context, scope: AppScope) : this(
        dataStore = context.settingsStore,
        mutationRuntime = MutationRuntime.forContext(context),
        scope = scope,
        launchCounter = LaunchCounterStore(LaunchCounterStore.defaultFile(context)),
    )
    companion object {
        // 版本号
        val VERSION = intPreferencesKey("data_version")

        // UI设置
        val DYNAMIC_COLOR = booleanPreferencesKey("dynamic_color")
        val THEME_ID = stringPreferencesKey("theme_id")
        val APPEARANCE = stringPreferencesKey("appearance")
        val CUSTOM_THEMES = stringPreferencesKey("custom_themes")
        val ASSISTIVE_BALL_CONFIG = stringPreferencesKey("assistive_ball_config")
        val DISPLAY_SETTING = stringPreferencesKey("display_setting")
        val NETWORK_SETTING = stringPreferencesKey("network_setting")
        val DEVELOPER_MODE = booleanPreferencesKey("developer_mode")

        // 模型选择
        val FAVORITE_MODELS = stringPreferencesKey("favorite_models")
        val SELECT_MODEL = stringPreferencesKey("chat_model")
        val FAST_MODEL = stringPreferencesKey("fast_model")
        val FAST_MODEL_REASONING_LEVEL = stringPreferencesKey("fast_model_reasoning_level")
        val TRANSLATE_MODEL = stringPreferencesKey("translate_model")
        val ENABLE_SUGGESTION = booleanPreferencesKey("enable_suggestion")
        val IMAGE_GENERATION_MODEL = stringPreferencesKey("image_generation_model")
        val ENABLE_AUTO_TITLE = booleanPreferencesKey("enable_auto_title")
        val ENABLE_DEEPSEEK_TITLE = booleanPreferencesKey("enable_deepseek_title")
        val DEEPSEEK_TITLE_API_KEY = stringPreferencesKey("deepseek_title_api_key")
        val TITLE_PROMPT = stringPreferencesKey("title_prompt")
        val TRANSLATION_PROMPT = stringPreferencesKey("translation_prompt")
        val TRANSLATE_THINKING_BUDGET = intPreferencesKey("translate_thinking_budget")
        val TRANSLATE_TARGET_LANGUAGE = stringPreferencesKey("translate_target_language")
        val SCREENSHOT_OCR_MODE = stringPreferencesKey("screenshot_ocr_mode")
        val TRANSLATE_VISION_MODEL = stringPreferencesKey("translate_vision_model")
        val SUGGESTION_PROMPT = stringPreferencesKey("suggestion_prompt")
        val OCR_MODEL = stringPreferencesKey("ocr_model")
        val OCR_PROMPT = stringPreferencesKey("ocr_prompt")
        val MESSAGE_TITLE_PROMPT = stringPreferencesKey("message_title_prompt")
        // 2.22.0 起不再使用，只在写入时清掉旧值
        val COMPRESS_MODEL = stringPreferencesKey("compress_model")
        val COMPRESS_PROMPT = stringPreferencesKey("compress_prompt")
        val TOOL_OVERRIDES = stringPreferencesKey("tool_overrides")
        val PROMPT_TEMPLATES = stringPreferencesKey("prompt_templates")
        val PROMPT_TEMPLATE_ID = stringPreferencesKey("prompt_template_id")

        // 提供商
        val TITLE_MODEL_ID = stringPreferencesKey("title_model_id")
        val CHAT_CLI_EFFORT = stringPreferencesKey("chat_cli_effort")
        val FAST_CLI_EFFORT = stringPreferencesKey("fast_cli_effort")
        val TITLE_CLI_EFFORT = stringPreferencesKey("title_cli_effort")
        val TRANSLATE_CLI_EFFORT = stringPreferencesKey("translate_cli_effort")
        val TRANSLATE_VISION_CLI_EFFORT = stringPreferencesKey("translate_vision_cli_effort")
        val OCR_CLI_EFFORT = stringPreferencesKey("ocr_cli_effort")
        val PROVIDERS = stringPreferencesKey("providers")

        // 助手
        val SELECT_ASSISTANT = stringPreferencesKey("select_assistant")
        val ASSISTANTS = stringPreferencesKey("assistants")
        val DELETED_ASSISTANT_IDS = stringPreferencesKey("deleted_assistant_ids")

        internal fun forTesting(
            dataStore: DataStore<Preferences>,
            runtime: MutationRuntime,
            scope: CoroutineScope,
            launchCountFile: java.io.File? = null,
            workspaceExists: suspend SettingsStore.(String) -> Boolean = { true },
            workspaceEntity: suspend SettingsStore.(String) -> WorkspaceEntity? = { null },
        ) = SettingsStore(
            dataStore = dataStore,
            mutationRuntime = runtime,
            scope = scope,
            launchCounter = LaunchCounterStore(launchCountFile),
            templateInvalidator = {},
            workspaceExists = workspaceExists,
            workspaceEntity = workspaceEntity,
        )
        private val SETTINGS_MUTATION_LEDGER = stringPreferencesKey("settings_mutation_ledger")
        internal const val DEFAULT_DISTILL_SETTINGS_RESTORE_GENERATION = "initial"
        private val DISTILL_SETTINGS_RESTORE_GENERATION = stringPreferencesKey("distill_settings_restore_generation")
        private const val RECEIPT_RETENTION_MILLIS = 30L * 24 * 60 * 60 * 1000
        private const val MAX_RETAINED_RECEIPTS = 4096
        val ASSISTANT_TAGS = stringPreferencesKey("assistant_tags")

        // 搜索
        val SEARCH_SERVICES = stringPreferencesKey("search_services")
        val SEARCH_COMMON = stringPreferencesKey("search_common")
        val SEARCH_SELECTED = intPreferencesKey("search_selected")

        // MCP
        val MCP_SERVERS = stringPreferencesKey("mcp_servers")

        // WebDAV
        val WEBDAV_CONFIG = stringPreferencesKey("webdav_config")

        // S3
        val S3_CONFIG = stringPreferencesKey("s3_config")
        val UPLOAD_S3_CONFIG = stringPreferencesKey("upload_s3_config")

        // 媒体生成
        val MEDIA_GENERATION_PROVIDERS = stringPreferencesKey("media_generation_providers")

        // TTS
        val TTS_PROVIDERS = stringPreferencesKey("tts_providers")
        val SELECTED_TTS_PROVIDER = stringPreferencesKey("selected_tts_provider")
        val DEFAULT_TTS_PLAYBACK_SPEED = floatPreferencesKey("default_tts_playback_speed")

        // ASR
        val ASR_PROVIDERS = stringPreferencesKey("asr_providers")
        val SELECTED_ASR_PROVIDER = stringPreferencesKey("selected_asr_provider")

        // Web Server
        val WEB_SERVER_ENABLED = booleanPreferencesKey("web_server_enabled")
        val WEB_SERVER_PORT = intPreferencesKey("web_server_port")
        val WEB_SERVER_JWT_ENABLED = booleanPreferencesKey("web_server_jwt_enabled")
        val WEB_SERVER_ACCESS_PASSWORD = stringPreferencesKey("web_server_access_password")
        val WEB_SERVER_LOCALHOST_ONLY = booleanPreferencesKey("web_server_localhost_only")
        val WEB_SERVER_MDNS_ENABLED = booleanPreferencesKey("web_server_mdns_enabled")
        val WEB_SERVER_HTTPS_ENABLED = booleanPreferencesKey("web_server_https_enabled")

        // 提示词注入
        // 旧键：V5 迁移把它的内容搬到 PROMPT_LIBRARY 后删除，迁移之外不再读写
        val MODE_INJECTIONS = stringPreferencesKey("mode_injections")
        val PROMPT_LIBRARY = stringPreferencesKey("prompt_library")
        val TAVERN_SETTINGS = stringPreferencesKey("tavern_settings")
        val LOREBOOKS = stringPreferencesKey("lorebooks")
        val QUICK_MESSAGES = stringPreferencesKey("quick_messages")
        val NOTE_PRESETS = stringPreferencesKey("note_presets")
        val DICE = stringPreferencesKey("dice")

        // 备份提醒
        val BACKUP_REMINDER_CONFIG = stringPreferencesKey("backup_reminder_config")

        // CC伪装配置
        val CC_DISGUISE_CONFIG = stringPreferencesKey("cc_disguise_config")

        // 全局缓存保活配置（claudelife）
        val CACHE_KEEP_ALIVE_CONFIG = stringPreferencesKey("cache_keep_alive_config")
        val TOOL_EXECUTION_CONFIG = stringPreferencesKey("tool_execution_config")
        val TUIQIAO_CONFIG = stringPreferencesKey("tuiqiao_config")
        val ZAIZAO_CONFIG = stringPreferencesKey("zaizao_config")
        val QUBAGU_CONFIG = stringPreferencesKey("qubagu_config")
        val PROMPT_POLISH_CONFIG = stringPreferencesKey("prompt_polish_config")
        val MEMORY_DREAM_CONFIG = stringPreferencesKey("memory_dream_config")
        val COMPRESSION_CONFIG = stringPreferencesKey("compression_config")
        val PROVIDER_SPEND_LIMITS = stringPreferencesKey("provider_spend_limits")
        val CUSTOM_CLI_AGENTS = stringPreferencesKey("custom_cli_agents")
        val BUILT_IN_CLI_ENV_OVERRIDES = stringPreferencesKey("built_in_cli_env_overrides")
        val SHARED_CLI_WORKSPACE_ID = stringPreferencesKey("shared_cli_workspace_id")
        val DEFAULT_CLI_PERMISSION_MODE = stringPreferencesKey("default_cli_permission_mode")
        val CLI_AGENT_DEFAULTS = stringPreferencesKey("cli_agent_defaults")
        val CLI_HISTORY_PROMPT = stringPreferencesKey("cli_history_prompt")

        // 统计
        val LAUNCH_COUNT = intPreferencesKey("launch_count")

        // 赞助提醒
        val SPONSOR_ALERT_DISMISSED_AT = intPreferencesKey("sponsor_alert_dismissed_at")

        internal suspend fun detachDistillLinksAfterDatabaseRestore(context: Context) {
            context.settingsStore.edit { preferences ->
                val stored = preferences[ASSISTANTS] ?: return@edit
                val assistants = JsonInstant.decodeFromString<List<Assistant>>(stored)
                if (assistants.any { a -> a.distillEntrySources.values.any { it.followFinalized } }) {
                    preferences[ASSISTANTS] = JsonInstant.encodeToString(assistants.map { it.detachDistillLinks(all = true) })
                    preferences[DISTILL_SETTINGS_RESTORE_GENERATION] = Uuid.random().toString()
                }
            }
        }

        // Uses the same DataStore singleton without starting settings flows or requiring Koin.
        internal suspend fun restoreBeforeInitialization(context: Context, settings: Settings, restoredDatabase: Boolean) {
            require(!settings.init) { "Cannot restore uninitialized settings" }
            val normalized = if (restoredDatabase) settings else settings.copy(
                assistants = settings.assistants.map { it.detachDistillLinks(all = true) },
            )
            val restored = normalized.withAssistantDefaults()
            context.settingsStore.edit { preferences ->
                val ledger = preferences[SETTINGS_MUTATION_LEDGER]?.let { JsonInstant.decodeFromString<SettingsLedger>(it) }
                    ?: SettingsLedger()
                // Only a retained database still owns the directories selected under the previous settings.
                val before = if (restoredDatabase) null else restored.copy(
                    assistants = preferences[ASSISTANTS]?.let {
                        runCatching { JsonInstant.decodeFromString<List<Assistant>>(it) }.getOrNull()
                    }.orEmpty(),
                    sharedCliWorkspaceId = preferences[SHARED_CLI_WORKSPACE_ID]?.trim()?.takeIf { it.isNotEmpty() },
                )
                persistSettingsIn(preferences, restored)
                preferences[DISTILL_SETTINGS_RESTORE_GENERATION] = Uuid.random().toString()
                preferences[SETTINGS_MUTATION_LEDGER] = JsonInstant.encodeToString(
                    ledger.withWorkspaceChanges(before, restored, WorkspaceOrigin.RESTORE)
                        .withAgyAuth(null, restored),
                )
            }
        }

        private fun persistSettingsIn(
            preferences: MutablePreferences,
            settings: Settings,
            old: Settings? = null,
        ) {
                if (old == null || old.dynamicColor != settings.dynamicColor)
                    preferences[DYNAMIC_COLOR] = settings.dynamicColor
                if (old == null || old.themeId != settings.themeId)
                    preferences[THEME_ID] = settings.themeId
                if (old == null || old.appearance != settings.appearance)
                    preferences[APPEARANCE] = JsonInstant.encodeToString(settings.appearance)
                if (old == null || old.customThemes != settings.customThemes)
                    preferences[CUSTOM_THEMES] = JsonInstant.encodeToString(settings.customThemes)
                if (old == null || old.developerMode != settings.developerMode)
                    preferences[DEVELOPER_MODE] = settings.developerMode
                if (old == null || old.assistiveBall != settings.assistiveBall)
                    preferences[ASSISTIVE_BALL_CONFIG] = JsonInstant.encodeToString(settings.assistiveBall.withDefaultNoteSlots().normalized())
                if (old == null || old.displaySetting != settings.displaySetting)
                    preferences[DISPLAY_SETTING] = JsonInstant.encodeToString(settings.displaySetting)
                if (old == null || old.networkSetting != settings.networkSetting)
                    preferences[NETWORK_SETTING] = JsonInstant.encodeToString(settings.networkSetting)

                if (old == null || old.favoriteModels != settings.favoriteModels)
                    preferences[FAVORITE_MODELS] = JsonInstant.encodeToString(settings.favoriteModels)
                if (old == null || old.chatModelId != settings.chatModelId)
                    preferences[SELECT_MODEL] = settings.chatModelId.toString()
                if (old == null || old.fastModelId != settings.fastModelId)
                    preferences[FAST_MODEL] = settings.fastModelId.toString()
                if (old == null || old.fastModelReasoningLevel != settings.fastModelReasoningLevel)
                    preferences[FAST_MODEL_REASONING_LEVEL] = settings.fastModelReasoningLevel.name
                if (old == null || old.translateModeId != settings.translateModeId)
                    preferences[TRANSLATE_MODEL] = settings.translateModeId.toString()
                if (old == null || old.enableSuggestion != settings.enableSuggestion)
                    preferences[ENABLE_SUGGESTION] = settings.enableSuggestion
                if (old == null || old.imageGenerationModelId != settings.imageGenerationModelId)
                    preferences[IMAGE_GENERATION_MODEL] = settings.imageGenerationModelId.toString()
                if (old == null || old.enableAutoTitle != settings.enableAutoTitle)
                    preferences[ENABLE_AUTO_TITLE] = settings.enableAutoTitle
                if (old == null || old.enableDeepSeekTitle != settings.enableDeepSeekTitle)
                    preferences[ENABLE_DEEPSEEK_TITLE] = settings.enableDeepSeekTitle
                if (old == null || old.deepSeekTitleApiKey != settings.deepSeekTitleApiKey)
                    preferences[DEEPSEEK_TITLE_API_KEY] = settings.deepSeekTitleApiKey
                if (old == null || old.titlePrompt != settings.titlePrompt)
                    preferences[TITLE_PROMPT] = settings.titlePrompt
                if (old == null || old.translatePrompt != settings.translatePrompt)
                    preferences[TRANSLATION_PROMPT] = settings.translatePrompt
                if (old == null || old.translateThinkingBudget != settings.translateThinkingBudget)
                    preferences[TRANSLATE_THINKING_BUDGET] = settings.translateThinkingBudget
                if (old == null || old.translateTargetLanguage != settings.translateTargetLanguage)
                    preferences[TRANSLATE_TARGET_LANGUAGE] = settings.translateTargetLanguage
                if (old == null || old.screenshotOcrMode != settings.screenshotOcrMode)
                    preferences[SCREENSHOT_OCR_MODE] = settings.screenshotOcrMode.storageValue
                if (old == null || old.translateVisionModelId != settings.translateVisionModelId) {
                    val visionId = settings.translateVisionModelId
                    if (visionId == null) preferences.remove(TRANSLATE_VISION_MODEL)
                    else preferences[TRANSLATE_VISION_MODEL] = visionId.toString()
                }
                if (old == null || old.suggestionPrompt != settings.suggestionPrompt)
                    preferences[SUGGESTION_PROMPT] = settings.suggestionPrompt
                if (old == null || old.ocrModelId != settings.ocrModelId)
                    preferences[OCR_MODEL] = settings.ocrModelId.toString()
                if (old == null || old.ocrPrompt != settings.ocrPrompt)
                    preferences[OCR_PROMPT] = settings.ocrPrompt
                if (old == null || old.messageTitlePrompt != settings.messageTitlePrompt)
                    preferences[MESSAGE_TITLE_PROMPT] = settings.messageTitlePrompt
                // 压缩改为复用会话的聊天模型和固定的结构化指令，旧版的压缩模型 / 压缩提示词不再保存
                preferences.remove(COMPRESS_MODEL)
                preferences.remove(COMPRESS_PROMPT)
                preferences.remove(LAUNCH_COUNT)
                if (old == null || old.toolOverrides != settings.toolOverrides)
                    preferences[TOOL_OVERRIDES] = JsonInstant.encodeToString(settings.toolOverrides)
                if (old == null || old.promptTemplates != settings.promptTemplates)
                    preferences[PROMPT_TEMPLATES] = JsonInstant.encodeToString(PromptTemplateListSerializer, settings.promptTemplates)
                if (old == null || old.promptTemplateId != settings.promptTemplateId)
                    preferences[PROMPT_TEMPLATE_ID] = settings.promptTemplateId

                if (old == null || old.titleModelId != settings.titleModelId) {
                    settings.titleModelId?.let { preferences[TITLE_MODEL_ID] = it.toString() } ?: preferences.remove(TITLE_MODEL_ID)
                }
                if (old == null || old.chatCliEffort != settings.chatCliEffort) {
                    settings.chatCliEffort?.let { preferences[CHAT_CLI_EFFORT] = it } ?: preferences.remove(CHAT_CLI_EFFORT)
                }
                if (old == null || old.fastCliEffort != settings.fastCliEffort) {
                    settings.fastCliEffort?.let { preferences[FAST_CLI_EFFORT] = it } ?: preferences.remove(FAST_CLI_EFFORT)
                }
                if (old == null || old.titleCliEffort != settings.titleCliEffort) {
                    settings.titleCliEffort?.let { preferences[TITLE_CLI_EFFORT] = it } ?: preferences.remove(TITLE_CLI_EFFORT)
                }
                if (old == null || old.translateCliEffort != settings.translateCliEffort) {
                    settings.translateCliEffort?.let { preferences[TRANSLATE_CLI_EFFORT] = it } ?: preferences.remove(TRANSLATE_CLI_EFFORT)
                }
                if (old == null || old.translateVisionCliEffort != settings.translateVisionCliEffort) {
                    settings.translateVisionCliEffort?.let { preferences[TRANSLATE_VISION_CLI_EFFORT] = it } ?: preferences.remove(TRANSLATE_VISION_CLI_EFFORT)
                }
                if (old == null || old.ocrCliEffort != settings.ocrCliEffort) {
                    settings.ocrCliEffort?.let { preferences[OCR_CLI_EFFORT] = it } ?: preferences.remove(OCR_CLI_EFFORT)
                }
                if (old == null || old.providers != settings.providers)
                    preferences[PROVIDERS] = JsonInstant.encodeToString(settings.providers)

                if (old == null || old.assistants != settings.assistants) {
                    preferences[ASSISTANTS] = JsonInstant.encodeBuffered(ListSerializer(Assistant.serializer()), settings.assistants)
                }
                if (old == null || old.deletedAssistantIds != settings.deletedAssistantIds)
                    preferences[DELETED_ASSISTANT_IDS] = JsonInstant.encodeToString(settings.deletedAssistantIds)
                if (old == null || old.assistantId != settings.assistantId)
                    preferences[SELECT_ASSISTANT] = settings.assistantId.toString()
                if (old == null || old.assistantTags != settings.assistantTags)
                    preferences[ASSISTANT_TAGS] = JsonInstant.encodeToString(settings.assistantTags)

                if (old == null || old.searchServices != settings.searchServices)
                    preferences[SEARCH_SERVICES] = JsonInstant.encodeToString(settings.searchServices)
                if (old == null || old.searchCommonOptions != settings.searchCommonOptions)
                    preferences[SEARCH_COMMON] = JsonInstant.encodeToString(settings.searchCommonOptions)
                val searchSelected = settings.searchServiceSelected
                    .coerceIn(0, (settings.searchServices.size - 1).coerceAtLeast(0))
                val oldSearchSelected = old?.searchServiceSelected
                    ?.coerceIn(0, (old.searchServices.size - 1).coerceAtLeast(0))
                if (old == null || oldSearchSelected != searchSelected)
                    preferences[SEARCH_SELECTED] = searchSelected

                if (old == null || old.mcpServers != settings.mcpServers)
                    preferences[MCP_SERVERS] = JsonInstant.encodeToString(settings.mcpServers)
                if (old == null || old.webDavConfig != settings.webDavConfig)
                    preferences[WEBDAV_CONFIG] = JsonInstant.encodeToString(settings.webDavConfig)
                if (old == null || old.s3Config != settings.s3Config)
                    preferences[S3_CONFIG] = JsonInstant.encodeToString(settings.s3Config)
                if (old == null || old.uploadS3Config != settings.uploadS3Config)
                    preferences[UPLOAD_S3_CONFIG] = JsonInstant.encodeToString(settings.uploadS3Config)
                if (old == null || old.mediaGenerationProviders != settings.mediaGenerationProviders)
                    preferences[MEDIA_GENERATION_PROVIDERS] = JsonInstant.encodeToString(settings.mediaGenerationProviders)
                if (old == null || old.ttsProviders != settings.ttsProviders)
                    preferences[TTS_PROVIDERS] = JsonInstant.encodeToString(settings.ttsProviders)
                if (old == null || old.selectedTTSProviderId != settings.selectedTTSProviderId)
                    settings.selectedTTSProviderId?.let {
                        preferences[SELECTED_TTS_PROVIDER] = it.toString()
                    } ?: preferences.remove(SELECTED_TTS_PROVIDER)
                val ttsSpeed = settings.defaultTTSPlaybackSpeed.coerceIn(0.5f, 2.0f)
                val oldTtsSpeed = old?.defaultTTSPlaybackSpeed?.coerceIn(0.5f, 2.0f)
                if (old == null || oldTtsSpeed != ttsSpeed)
                    preferences[DEFAULT_TTS_PLAYBACK_SPEED] = ttsSpeed
                if (old == null || old.asrProviders != settings.asrProviders)
                    preferences[ASR_PROVIDERS] = JsonInstant.encodeToString(settings.asrProviders)
                if (old == null || old.selectedASRProviderId != settings.selectedASRProviderId)
                    settings.selectedASRProviderId?.let {
                        preferences[SELECTED_ASR_PROVIDER] = it.toString()
                    } ?: preferences.remove(SELECTED_ASR_PROVIDER)
                if (old == null || old.promptLibrary != settings.promptLibrary)
                    preferences[PROMPT_LIBRARY] = JsonInstant.encodeToString(
                        ListSerializer(PromptEntrySerializer), settings.promptLibrary,
                    )
                if (old == null || old.tavern != settings.tavern)
                    preferences[TAVERN_SETTINGS] = JsonInstant.encodeBuffered(TavernSettings.serializer(), settings.tavern)
                if (old == null || old.lorebooks != settings.lorebooks)
                    preferences[LOREBOOKS] = JsonInstant.encodeBuffered(ListSerializer(Lorebook.serializer()), settings.lorebooks)
                if (old == null || old.quickMessages != settings.quickMessages)
                    preferences[QUICK_MESSAGES] = JsonInstant.encodeToString(settings.quickMessages)
                if (old == null || old.notePresets != settings.notePresets)
                    settings.notePresets?.let { preferences[NOTE_PRESETS] = JsonInstant.encodeToString(it) }
                        ?: preferences.remove(NOTE_PRESETS)
                if (old == null || old.dice != settings.dice)
                    preferences[DICE] = JsonInstant.encodeToString(settings.dice)
                if (old == null || old.webServerEnabled != settings.webServerEnabled)
                    preferences[WEB_SERVER_ENABLED] = settings.webServerEnabled
                if (old == null || old.webServerPort != settings.webServerPort)
                    preferences[WEB_SERVER_PORT] = settings.webServerPort
                if (old == null || old.webServerJwtEnabled != settings.webServerJwtEnabled)
                    preferences[WEB_SERVER_JWT_ENABLED] = settings.webServerJwtEnabled
                if (old == null || old.webServerAccessPassword != settings.webServerAccessPassword)
                    preferences[WEB_SERVER_ACCESS_PASSWORD] = settings.webServerAccessPassword
                if (old == null || old.webServerLocalhostOnly != settings.webServerLocalhostOnly)
                    preferences[WEB_SERVER_LOCALHOST_ONLY] = settings.webServerLocalhostOnly
                if (old == null || old.webServerMdnsEnabled != settings.webServerMdnsEnabled)
                    preferences[WEB_SERVER_MDNS_ENABLED] = settings.webServerMdnsEnabled
                if (old == null || old.webServerHttpsEnabled != settings.webServerHttpsEnabled)
                    preferences[WEB_SERVER_HTTPS_ENABLED] = settings.webServerHttpsEnabled
                if (old == null || old.backupReminderConfig != settings.backupReminderConfig)
                    preferences[BACKUP_REMINDER_CONFIG] = JsonInstant.encodeToString(settings.backupReminderConfig)
                if (old == null || old.ccDisguiseConfig != settings.ccDisguiseConfig)
                    preferences[CC_DISGUISE_CONFIG] = JsonInstant.encodeToString(settings.ccDisguiseConfig)
                if (old == null || old.cacheKeepAliveConfig != settings.cacheKeepAliveConfig)
                    preferences[CACHE_KEEP_ALIVE_CONFIG] = JsonInstant.encodeToString(settings.cacheKeepAliveConfig)
                if (old == null || old.toolExecution != settings.toolExecution)
                    preferences[TOOL_EXECUTION_CONFIG] = JsonInstant.encodeToString(settings.toolExecution)
                if (old == null || old.tuiqiao != settings.tuiqiao)
                    preferences[TUIQIAO_CONFIG] = JsonInstant.encodeToString(settings.tuiqiao)
                if (old == null || old.zaizao != settings.zaizao)
                    preferences[ZAIZAO_CONFIG] = JsonInstant.encodeToString(settings.zaizao)
                if (old == null || old.qubagu != settings.qubagu)
                    preferences[QUBAGU_CONFIG] = JsonInstant.encodeToString(settings.qubagu)
                if (old == null || old.promptPolish != settings.promptPolish)
                    preferences[PROMPT_POLISH_CONFIG] = JsonInstant.encodeToString(settings.promptPolish)
                if (old == null || old.memoryDream != settings.memoryDream)
                    preferences[MEMORY_DREAM_CONFIG] = JsonInstant.encodeToString(settings.memoryDream)
                if (old == null || old.compression != settings.compression)
                    preferences[COMPRESSION_CONFIG] = JsonInstant.encodeToString(settings.compression)
                if (old == null || old.providerSpendLimits != settings.providerSpendLimits)
                    preferences[PROVIDER_SPEND_LIMITS] = JsonInstant.encodeToString(settings.providerSpendLimits)
                if (old == null || old.customCliAgents != settings.customCliAgents)
                    preferences[CUSTOM_CLI_AGENTS] = JsonInstant.encodeToString(settings.customCliAgents)
                if (old == null || old.builtInCliEnvOverrides != settings.builtInCliEnvOverrides)
                    preferences[BUILT_IN_CLI_ENV_OVERRIDES] = JsonInstant.encodeToString(settings.builtInCliEnvOverrides)
                if (old == null || old.sharedCliWorkspaceId != settings.sharedCliWorkspaceId) {
                    preferences[SHARED_CLI_WORKSPACE_ID] = settings.sharedCliWorkspaceId.orEmpty().trim()
                }
                if (old == null || old.defaultCliPermissionMode != settings.defaultCliPermissionMode) {
                    preferences[DEFAULT_CLI_PERMISSION_MODE] = when (settings.defaultCliPermissionMode) {
                        CliPermissionMode.AUTO -> "auto"
                        CliPermissionMode.ASK -> "ask"
                    }
                }
                if (old == null || old.cliAgentDefaults != settings.cliAgentDefaults) {
                    preferences[CLI_AGENT_DEFAULTS] = JsonInstant.encodeToString(settings.cliAgentDefaults)
                }
                if (old == null || old.cliHistoryPrompt != settings.cliHistoryPrompt) {
                    preferences[CLI_HISTORY_PROMPT] = JsonInstant.encodeToString(settings.cliHistoryPrompt)
                }
                if (old == null || old.sponsorAlertDismissedAt != settings.sponsorAlertDismissedAt)
                    preferences[SPONSOR_ALERT_DISMISSED_AT] = settings.sponsorAlertDismissedAt
        }
    }

    private val updateMutex = Mutex()
    private val initializeMutex = Mutex()
    @Volatile private var initialized = false
    @Volatile private var lastCommitted: Pair<Preferences, Settings>? = null

    private data class NullableJsonBox<T>(val value: T?)

    /**
     * Reuses [RawJsonMemo] per preference key with three safety invariants:
     * 1. Removing the key (`raw == null`) drops the cached [RawJsonMemo] reference immediately.
     * 2. Invalid JSON throws inside [RawJsonMemo.get], so bad input NEVER overwrites the last
     *    good cache entry; keys with [fallback] return a fresh default (never stale good data).
     * 3. Each key owns its own memo instance (never shared across keys/accounts/generations).
     */
    private class KeyJsonMemo<T : Any>(
        val keyName: String,
        private val decode: (String) -> T,
        private val fallback: (() -> T)? = null,
    ) {
        private val decodes = AtomicInteger(0)

        @Volatile
        private var memo: RawJsonMemo<T>? = null

        val decodeCount: Int get() = decodes.get()
        val hasCachedEntry: Boolean get() = memo != null

        fun get(raw: String?): T? {
            if (raw == null) {
                if (memo != null) memo = null
                return null
            }
            val active = memo ?: synchronized(this) {
                memo ?: RawJsonMemo { input ->
                    decodes.incrementAndGet()
                    decode(input)
                }.also { memo = it }
            }
            return if (fallback == null) {
                active.get(raw)
            } else {
                runCatching { active.get(raw) }.getOrElse { fallback.invoke() }
            }
        }
    }

    private val allJsonMemos = LinkedHashMap<String, KeyJsonMemo<*>>()

    private fun <T : Any> keyJsonMemo(
        key: Preferences.Key<String>,
        fallback: (() -> T)? = null,
        decode: (String) -> T,
    ): KeyJsonMemo<T> = KeyJsonMemo(key.name, decode, fallback).also { allJsonMemos[key.name] = it }

    internal fun jsonMemoDecodeCountsForTest(): Map<String, Int> =
        allJsonMemos.mapValues { it.value.decodeCount }

    internal fun isJsonMemoCachedForTest(keyName: String): Boolean =
        allJsonMemos[keyName]?.hasCachedEntry == true

    // 大集合、设置账本与全部 JSON 配置键在原始 JSON 未变时直接复用上次解码出的不可变实例（见 RawJsonMemo）。
    // 全部 Memo 必须声明在 init 之前：init 启动的后台协程会立即调用 decodeSettings / readLedger。
    private val lorebooksMemo = keyJsonMemo<List<Lorebook>>(LOREBOOKS) { JsonInstant.decodeFromString(it) }
    private val providersMemo = keyJsonMemo<List<ProviderSetting>>(PROVIDERS) { raw ->
        JsonInstant.decodeFromString<List<ProviderSetting>>(raw).map(::backfillBuiltInProviderMeta)
    }
    // A single script edit re-decodes the whole assistant list. The 64 snapshots
    // used for optimistic merging can share immutable text, even across reorders.
    // Only the serialized assistantsMemo decoder accesses this weak index.
    private val presetText = WeakHashMap<String, WeakReference<String>>()

    private fun sharePresetText(value: JsonElement): JsonElement = when (value) {
        is JsonObject -> JsonObject(value.mapValues { (_, child) -> sharePresetText(child) })
        is JsonArray -> JsonArray(value.map(::sharePresetText))
        is JsonPrimitive -> {
            val text = value.content
            if (!value.isString || text.length < 4096) value else {
                val prior = presetText[text]?.get()
                if (prior == null) {
                    presetText[text] = WeakReference(text)
                    value
                } else JsonPrimitive(prior)
            }
        }
    }

    private val assistantsMemo = keyJsonMemo<List<Assistant>>(ASSISTANTS) { raw ->
        val entries = JsonInstant.parseToJsonElement(raw) as JsonArray
        entries.map { entry ->
            val element = if (raw.length < 1024 * 1024) entry else sharePresetText(entry)
            val owner = JsonInstant.decodeFromJsonElement(Assistant.serializer(), element)
            if ("subagents" in (element as JsonObject)) owner
            else owner.copy(subagents = SubagentPolicy(
                legacyWorkspaceId = owner.workspaceId?.toString(),
                legacySoloOptOut = owner.collaboration?.let {
                    it.mode == me.rerere.rikkihub.data.model.CollaborationMode.SOLO && !it.mainAware
                } == true,
                generic = if (owner.workspaceId == null) false else null,
            ))
        }
    }
    private val promptLibraryMemo = keyJsonMemo<List<PromptEntry>>(PROMPT_LIBRARY) {
        JsonInstant.decodeFromString(ListSerializer(PromptEntrySerializer), it)
    }
    private val tavernSettingsMemo = keyJsonMemo<TavernSettings>(TAVERN_SETTINGS) { JsonInstant.decodeFromString(it) }
    // 整串都解析不了时当作没有自定义模板，不让一个坏值挡住全部设置的读取
    private val promptTemplatesMemo = keyJsonMemo<List<PromptTemplate>>(PROMPT_TEMPLATES, fallback = { emptyList() }) {
        JsonInstant.decodeFromString(PromptTemplateListSerializer, it)
    }
    private val appearanceMemo = keyJsonMemo<Appearance>(APPEARANCE, fallback = { Appearance() }) { raw ->
        JsonInstant.decodeFromString<Appearance>(raw).fromStorage()
    }
    private val ledgerMemo = keyJsonMemo<SettingsLedger>(SETTINGS_MUTATION_LEDGER) { JsonInstant.decodeFromString(it) }

    // 剩余全部 35 处 JSON 设置键复用 RawJsonMemo，彻底消除每次设置切换时的重复反序列化。
    private val favoriteModelsMemo = keyJsonMemo<List<Uuid>>(FAVORITE_MODELS) { JsonInstant.decodeFromString(it) }
    private val toolOverridesMemo = keyJsonMemo<Map<String, ToolOverride>>(TOOL_OVERRIDES) { JsonInstant.decodeFromString(it) }
    private val deletedAssistantIdsMemo = keyJsonMemo<Set<Uuid>>(DELETED_ASSISTANT_IDS) { JsonInstant.decodeFromString(it) }
    private val assistantTagsMemo = keyJsonMemo<List<Tag>>(ASSISTANT_TAGS) { JsonInstant.decodeFromString(it) }
    private val customThemesMemo = keyJsonMemo<List<CustomTheme>>(CUSTOM_THEMES) { JsonInstant.decodeFromString(it) }
    private val assistiveBallMemo = keyJsonMemo<AssistiveBallConfig>(ASSISTIVE_BALL_CONFIG, fallback = { AssistiveBallConfig() }) {
        JsonInstant.decodeFromString<AssistiveBallConfig>(it).withDefaultNoteSlots().normalized()
    }
    private val displaySettingMemo = keyJsonMemo<DisplaySetting>(DISPLAY_SETTING) { JsonInstant.decodeFromString(it) }
    private val networkSettingMemo = keyJsonMemo<NetworkSetting>(NETWORK_SETTING) { JsonInstant.decodeFromString(it) }
    private val searchServicesMemo = keyJsonMemo<List<SearchServiceOptions>>(SEARCH_SERVICES) { JsonInstant.decodeFromString(it) }
    private val searchCommonMemo = keyJsonMemo<SearchCommonOptions>(SEARCH_COMMON) { JsonInstant.decodeFromString(it) }
    private val mcpServersMemo = keyJsonMemo<List<McpServerConfig>>(MCP_SERVERS) { JsonInstant.decodeFromString(it) }
    private val webDavConfigMemo = keyJsonMemo<WebDavConfig>(WEBDAV_CONFIG) { JsonInstant.decodeFromString(it) }
    private val s3ConfigMemo = keyJsonMemo<S3Config>(S3_CONFIG) { JsonInstant.decodeFromString(it) }
    private val uploadS3ConfigMemo = keyJsonMemo<S3Config>(UPLOAD_S3_CONFIG, fallback = { S3Config() }) { JsonInstant.decodeFromString(it) }
    private val mediaGenerationProvidersMemo =
        keyJsonMemo<List<MediaGenerationProviderSetting>>(MEDIA_GENERATION_PROVIDERS, fallback = { emptyList() }) {
            JsonInstant.decodeFromString(it)
        }
    private val ttsProvidersMemo = keyJsonMemo<List<TTSProviderSetting>>(TTS_PROVIDERS) { JsonInstant.decodeFromString(it) }
    private val asrProvidersMemo = keyJsonMemo<List<ASRProviderSetting>>(ASR_PROVIDERS) { JsonInstant.decodeFromString(it) }
    private val quickMessagesMemo = keyJsonMemo<List<QuickMessage>>(QUICK_MESSAGES) { JsonInstant.decodeFromString(it) }
    private val notePresetsMemo = keyJsonMemo<NullableJsonBox<List<QuickMessage>>>(NOTE_PRESETS) {
        NullableJsonBox(JsonInstant.decodeFromString<List<QuickMessage>?>(it))
    }
    private val diceMemo = keyJsonMemo<List<Dice>>(DICE) { JsonInstant.decodeFromString(it) }
    private val backupReminderConfigMemo = keyJsonMemo<BackupReminderConfig>(BACKUP_REMINDER_CONFIG) { JsonInstant.decodeFromString(it) }
    private val ccDisguiseConfigMemo = keyJsonMemo<ClaudeCodeDisguiseConfig>(CC_DISGUISE_CONFIG) { JsonInstant.decodeFromString(it) }
    private val cacheKeepAliveConfigMemo =
        keyJsonMemo<CacheKeepAliveConfig>(CACHE_KEEP_ALIVE_CONFIG, fallback = { CacheKeepAliveConfig() }) {
            JsonInstant.decodeFromString(it)
        }
    private val toolExecutionConfigMemo =
        keyJsonMemo<ToolExecutionConfig>(TOOL_EXECUTION_CONFIG, fallback = { ToolExecutionConfig() }) {
            JsonInstant.decodeFromString(it)
        }
    private val tuiqiaoConfigMemo = keyJsonMemo<TuiqiaoConfig>(TUIQIAO_CONFIG, fallback = { TuiqiaoConfig() }) {
        JsonInstant.decodeFromString(it)
    }
    private val zaizaoConfigMemo = keyJsonMemo<ZaizaoConfig>(ZAIZAO_CONFIG, fallback = { ZaizaoConfig() }) {
        JsonInstant.decodeFromString(it)
    }
    private val qubaguConfigMemo = keyJsonMemo<QubaguConfig>(QUBAGU_CONFIG, fallback = { QubaguConfig() }) {
        JsonInstant.decodeFromString(it)
    }
    private val promptPolishConfigMemo =
        keyJsonMemo<PromptPolishConfig>(PROMPT_POLISH_CONFIG, fallback = { PromptPolishConfig() }) {
            JsonInstant.decodeFromString(it)
        }
    private val memoryDreamConfigMemo =
        keyJsonMemo<MemoryDreamConfig>(MEMORY_DREAM_CONFIG, fallback = { MemoryDreamConfig() }) {
            JsonInstant.decodeFromString(it)
        }
    private val compressionConfigMemo =
        keyJsonMemo<CompressionConfig>(COMPRESSION_CONFIG, fallback = { CompressionConfig() }) {
            JsonInstant.decodeFromString(it)
        }
    private val providerSpendLimitsMemo =
        keyJsonMemo<Map<Uuid, ProviderSpendLimit>>(PROVIDER_SPEND_LIMITS, fallback = { emptyMap() }) {
            JsonInstant.decodeFromString(it)
        }
    private val customCliAgentsMemo =
        keyJsonMemo<List<CustomCliAgentConfig>>(CUSTOM_CLI_AGENTS, fallback = { emptyList() }) {
            JsonInstant.decodeFromString(it)
        }
    private val builtInCliEnvOverridesMemo =
        keyJsonMemo<List<CliEnvOverride>>(BUILT_IN_CLI_ENV_OVERRIDES, fallback = { emptyList() }) {
            JsonInstant.decodeFromString(it)
        }
    private val cliAgentDefaultsMemo =
        keyJsonMemo<List<CliAgentDefaultConfig>>(CLI_AGENT_DEFAULTS, fallback = { emptyList() }) {
            JsonInstant.decodeFromString(it)
        }
    private val cliHistoryPromptMemo =
        keyJsonMemo<CliHistoryPrompt>(CLI_HISTORY_PROMPT, fallback = { CliHistoryPrompt() }) {
            JsonInstant.decodeFromString(it)
        }

    // No consumer observes an unnormalized/unversioned legacy snapshot.
    val settingsFlowRaw = flow {
        ensureInitialized()
        emitAll(
            dataStore.data.withSettingsReadRetry()
                .distinctUntilChanged()
                .map { stamped(it) }
        )
    }.flowOn(Dispatchers.Default)

    // 启动次数独立存储在 noBackupFilesDir/launch_count.txt，不改写 settings.preferences_pb
    val launchCountFlow: Flow<Int> = flow {
        ensureLaunchCountSeeded()
        emitAll(launchCounter.flow)
    }.distinctUntilChanged()

    val settingsFlow = kotlinx.coroutines.flow.MutableStateFlow(Settings.dummy())

    // Exact published snapshots by (epoch, revision): legacy whole-snapshot callers
    // are merged against the snapshot they actually read, never the latest guess.
    private val publishedSnapshots = object : LinkedHashMap<Pair<Long, Long>, Settings>(16, 0.75f, false) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Pair<Long, Long>, Settings>?) = size > 64
    }

    private fun remember(settings: Settings): Settings {
        if (!settings.init && settings.readRevision >= 0) synchronized(publishedSnapshots) {
            publishedSnapshots[settings.readEpoch to settings.readRevision] = settings
        }
        return settings
    }

    private fun publishedBase(settings: Settings): Settings? = synchronized(publishedSnapshots) {
        publishedSnapshots[settings.readEpoch to settings.readRevision]
    }

    /** Fire-and-forget UI writes report conflicts/fences here instead of crashing the caller. */
    val writeFailures = kotlinx.coroutines.flow.MutableSharedFlow<SettingsWriteFailure>(extraBufferCapacity = 16)

    init {
        // 整份设置的比较（StateFlow 判等）和模板缓存的失效判断都不放在主线程
        scope.launch(Dispatchers.Default) {
            settingsFlowRaw.collect { next ->
                updateMutex.withLock {
                    val current = settingsFlow.value
                    if (current.init || next.readEpoch > current.readEpoch ||
                        next.readEpoch == current.readEpoch && next.readRevision >= current.readRevision
                    ) {
                        settingsFlow.value = remember(next)
                    }
                }
            }
        }
        // Pebble 模板缓存只在模板相关字段变化时失效：
        // 助手 messageTemplate / promptLibrary / lorebooks
        scope.launch(Dispatchers.Default) {
            settingsFlow
                .distinctUntilChangedBy { settings ->
                    Triple(
                        settings.assistants.map { it.id to it.messageTemplate },
                        settings.promptLibrary,
                        settings.lorebooks,
                    )
                }
                .collect {
                    if (templateInvalidator != null) templateInvalidator.invoke()
                    else get<PebbleEngine>().templateCache.invalidateAll()
                }
        }
    }

    private suspend fun ensureLaunchCountSeeded() {
        if (launchCounter.isSeeded) return
        launchCounter.ensureSeeded {
            dataStore.data.withSettingsReadRetry().first()[LAUNCH_COUNT]
        }
    }

    private fun needsBootstrapWrite(prefs: Preferences): Boolean {
        if (IMAGE_GENERATION_MODEL !in prefs ||
            OCR_MODEL !in prefs ||
            PROVIDERS !in prefs ||
            ASSISTANTS !in prefs ||
            SHARED_CLI_WORKSPACE_ID !in prefs ||
            SETTINGS_MUTATION_LEDGER !in prefs
        ) {
            return true
        }
        if (COMPRESS_MODEL in prefs || COMPRESS_PROMPT in prefs || LAUNCH_COUNT in prefs) {
            return true
        }
        val raw = prefs.decodeSettings()
        val normalized = raw.withDefaultBackfill().normalizedForPersistence()
        if (raw != normalized) return true
        val ledger = readLedger(prefs)
        return ledger.seed(normalized) != ledger
    }

    /** Normalization and legacy baseline publication happen before any consumer. */
    private suspend fun ensureInitialized() {
        if (initialized) { mutationRuntime.ensureReady(); return }
        initializeMutex.withLock {
            if (initialized) return@withLock
            mutationRuntime.ensureReady()
            val prefs = dataStore.data.withSettingsReadRetry().first()
            launchCounter.ensureSeeded { prefs[LAUNCH_COUNT] }
            if (needsBootstrapWrite(prefs)) {
                updateMutex.withLock {
                    dataStore.edit { preferences ->
                        // A corruption handler may have created a restore marker during this read.
                        mutationRuntime.ensureReady()
                        launchCounter.ensureSeeded { preferences[LAUNCH_COUNT] }
                        val raw = preferences.decodeSettings()
                        val ledger = readLedger(preferences).seed(raw)
                        // 旧版关闭共享时删除键。仅为从未改过这项设置的用户启用自动共享。
                        val defaults = if (SHARED_CLI_WORKSPACE_ID !in preferences &&
                            ledger.objects.getValue(SHARED_CLI_WORKSPACE_KEY).revision == 0L
                        ) {
                            raw.copy(sharedCliWorkspaceId = Settings.SHARED_CLI_WORKSPACE_AUTO)
                        } else raw
                        val normalized = defaults.withDefaultBackfill().normalizedForPersistence()
                        val next = if (raw != normalized) ledger.changed(raw, normalized) else ledger
                        // Full write once: decode defaults for absent keys include random
                        // model-slot UUIDs, which must become durable so every later read of
                        // the same revision is identical (field CAS compares exact snapshots).
                        persistSettingsIn(preferences, normalized, null)
                        preferences[SETTINGS_MUTATION_LEDGER] = JsonInstant.encodeToString(next.seed(normalized))
                    }
                }
            }
            initialized = true
        }
    }

    private fun readLedger(preferences: Preferences): SettingsLedger =
        ledgerMemo.get(preferences[SETTINGS_MUTATION_LEDGER]) ?: SettingsLedger()

    private fun Settings.stamped(ledger: SettingsLedger, epoch: Long): Settings = copy(
        readRevision = ledger.commitRevision,
        readEpoch = epoch,
        workspaceBindingIds = ledger.workspaceBindings.mapValues { it.value.id },
        workspaceBindingOperations = buildMap {
            for ((id, change) in ledger.workspaceBindings) {
                if (change.origin == WorkspaceOrigin.MANUAL.name && change.bindingOperation != null) {
                    put(id, change.bindingOperation)
                }
            }
        },
        agyAuthGeneration = ledger.agyAuthGeneration,
        mcpRevisions = ledger.collections.filterKeys { it.startsWith("mcpGrant:") || it.startsWith("mcpBinding:") },
    )

    private suspend fun stamped(preferences: Preferences): Settings {
        val currentEpoch = mutationRuntime.epochs.epoch(MutationDomain.SETTINGS)
        val cached = lastCommitted
        if (cached != null && cached.first === preferences && cached.second.readEpoch == currentEpoch) {
            return cached.second
        }
        val decoded = preferences.decodeSettings()
            .withDefaultBackfill()
            .normalizedForPersistence()
            .stamped(readLedger(preferences), currentEpoch)
        lastCommitted = preferences to decoded
        return decoded
    }

    suspend fun settingsSnapshot(): Settings {
        ensureInitialized()
        return remember(stamped(dataStore.data.first()))
    }

    internal suspend fun atomicReadSnapshot(): SettingsReadSnapshot {
        ensureInitialized()
        return updateMutex.withLock {
            val preferences = dataStore.data.first()
            val ledger = readLedger(preferences)
            val epoch = mutationRuntime.epochs.epoch(MutationDomain.SETTINGS)
            SettingsReadSnapshot(stamped(preferences), epoch,
                ledger.objects.keys.mapNotNull { key -> ledger.token(key, epoch)?.let { key to it } }.toMap(),
                ledger.collections, ledger.workspaceBindings)
        }
    }

    private suspend fun requireWorkspaceExists(id: Uuid?) {
        if (id != null && !workspaceExists(id.toString())) throw MutationConflictException("WORKSPACE_CHANGED")
    }

    private suspend fun requireWorkspacesExist(ids: Collection<Uuid>) {
        for (id in ids) {
            if (!workspaceExists(id.toString())) throw MutationConflictException("WORKSPACE_CHANGED")
        }
    }

    // Serialize removal with the existence check in a binding commit. No runtime or file work under this lock.
    internal suspend fun <T> withWorkspaceDeleteLock(block: suspend () -> T): T =
        updateMutex.withLock { block() }

    internal suspend fun deleteWorkspaceRow(dao: WorkspaceDAO, id: String): Int =
        withWorkspaceDeleteLock { dao.deleteById(id) }

    internal suspend fun <T> withCurrentWorkspaceBinding(
        assistantId: Uuid,
        bindingId: String,
        block: suspend (Settings) -> T,
    ): T = withWorkspaceBindingSnapshot(assistantId, bindingId) { current ->
        requireWorkspacesExist(current.getAssistantById(assistantId)?.workspaceIds.orEmpty())
        block(current)
    }

    // Loading the local draft must still work if a restored workspace is unavailable here.
    internal suspend fun <T> withWorkspaceBindingSnapshot(
        assistantId: Uuid,
        bindingId: String,
        block: suspend (Settings) -> T,
    ): T {
        ensureInitialized()
        return updateMutex.withLock {
            val current = stamped(dataStore.data.first())
            val assistant = current.getAssistantById(assistantId)
            if (assistant == null || current.workspaceBinding(assistantId) != bindingId) {
                throw MutationConflictException("WORKSPACE_CHANGED")
            }
            block(current)
        }
    }

    /** 会话作用域的强校验绑定锁：在设置写锁内基于最新设置重算会话有效绑定，并校验全部有效工作区实体仍存在。 */
    internal suspend fun <T> withCurrentWorkspaceBinding(
        conversation: Conversation,
        expectedBindingId: String,
        block: suspend (Settings) -> T,
    ): T = withWorkspaceBindingSnapshot(conversation, expectedBindingId) { current ->
        if (conversation.isWorkspaceSelectionCorrupted) throw MutationConflictException("WORKSPACE_CHANGED")
        requireWorkspacesExist(conversation.effectiveWorkspaceIds(current))
        block(current)
    }

    /** 会话作用域快照锁：校验会话有效绑定号未变（闭锁会话只看其自身锁态与助手存活，不把锁 changeId 当助手号比较）。 */
    internal suspend fun <T> withWorkspaceBindingSnapshot(
        conversation: Conversation,
        expectedBindingId: String,
        block: suspend (Settings) -> T,
    ): T {
        ensureInitialized()
        return updateMutex.withLock {
            val current = stamped(dataStore.data.first())
            val actual = conversation.effectiveWorkspaceBindingId(current)
            if (actual == null || actual != expectedBindingId) {
                throw MutationConflictException("WORKSPACE_CHANGED")
            }
            block(current)
        }
    }

    internal data class WorkspaceExpectation(
        val workspaceId: Uuid?,
        val bindingId: String?,
        val extraWorkspaceIds: List<Uuid>? = null,
    )

    internal data class WorkspaceCommit(val assistant: Assistant, val bindingId: String, val bindingOperation: String?)

    internal suspend fun changeWorkspace(
        assistantId: Uuid,
        workspaceId: Uuid?,
        expected: WorkspaceExpectation?,
        bindingOperation: Uuid?,
        edit: (Settings, Assistant) -> Assistant,
    ): WorkspaceCommit = changeWorkspace(assistantId, workspaceId, expected, bindingOperation, null, edit)

    internal suspend fun changeWorkspace(
        assistantId: Uuid,
        workspaceId: Uuid?,
        expected: WorkspaceExpectation?,
        bindingOperation: Uuid?,
        editRequest: JsonObject?,
        edit: (Settings, Assistant) -> Assistant,
    ): WorkspaceCommit {
        val write = WorkspaceWrite(assistantId, workspaceId, null, expected, bindingOperation?.toString(), editRequest, edit)
        mutateInternal(
            operationId = "workspace:${bindingOperation ?: Uuid.random()}",
            actor = MutationActor.APP,
            expected = ExpectedVersions.EMPTY,
            requestFingerprint = write.fingerprint,
            replaceAll = false,
            workspaceOrigin = WorkspaceOrigin.MANUAL,
            workspaceWrite = write,
        ) { current -> write.apply(current) }
        return write.commit
    }

    /** 多工作区有序绑定写接口：校验全部 ID 存在、按规则规范化（最多 1 本地置首 + 远程保序）并原子提交。 */
    internal suspend fun changeWorkspaces(
        assistantId: Uuid,
        workspaceIds: List<Uuid>,
        expected: WorkspaceExpectation?,
        bindingOperation: Uuid?,
        editRequest: JsonObject? = null,
        edit: (Settings, Assistant) -> Assistant = { _, assistant -> assistant },
    ): WorkspaceCommit {
        val distinctIds = workspaceIds.distinct()
        val write = WorkspaceWrite(
            assistantId = assistantId,
            workspaceId = distinctIds.firstOrNull(),
            workspaceIds = distinctIds,
            expected = expected,
            operation = bindingOperation?.toString(),
            editRequest = editRequest,
            edit = edit,
        )
        mutateInternal(
            operationId = "workspace:${bindingOperation ?: Uuid.random()}",
            actor = MutationActor.APP,
            expected = ExpectedVersions.EMPTY,
            requestFingerprint = write.fingerprint,
            replaceAll = false,
            workspaceOrigin = WorkspaceOrigin.MANUAL,
            workspaceWrite = write,
        ) { current -> write.apply(current) }
        return write.commit
    }

    private class WorkspaceWrite(
        val assistantId: Uuid,
        val workspaceId: Uuid?,
        val workspaceIds: List<Uuid>?,
        val expected: WorkspaceExpectation?,
        val operation: String?,
        val editRequest: JsonObject?,
        private val edit: (Settings, Assistant) -> Assistant,
    ) {
        lateinit var commit: WorkspaceCommit
        var normalizedIds: List<Uuid>? = workspaceIds
        var fingerprint = if (operation == null) "" else fingerprintOf(editRequest)
        var editKeys: Set<String> = emptySet()

        fun resolvedIds(): List<Uuid>? = normalizedIds ?: workspaceIds

        fun targetIdsToCheck(): List<Uuid> = resolvedIds() ?: listOfNotNull(workspaceId)

        private fun fingerprintOf(fields: JsonObject?) = CreatorCanonicalizer.canonicalDigest(buildJsonObject {
            put("assistantId", assistantId.toString())
            if (workspaceIds != null) {
                put("workspaceIds", buildJsonArray { workspaceIds.forEach { add(JsonPrimitive(it.toString())) } })
            } else {
                put("workspaceId", workspaceId?.toString())
            }
            if (expected != null) {
                put("expectedWorkspaceId", expected.workspaceId?.toString())
                if (expected.extraWorkspaceIds != null) {
                    put("expectedExtraWorkspaceIds", buildJsonArray {
                        expected.extraWorkspaceIds.forEach { add(JsonPrimitive(it.toString())) }
                    })
                }
                put("expectedWorkspaceBindingId", expected.bindingId)
            }
            if (fields != null) put(if (editRequest == null) "editedFields" else "request", fields)
        })

        fun apply(current: Settings, replay: SettingsOperationReceipt? = null): Settings {
            val original = current.getAssistantById(assistantId) ?: throw MutationConflictException("WORKSPACE_CHANGED")
            val binding = current.workspaceBinding(assistantId)
            val targetList = resolvedIds()
            if (replay != null) {
                val idsMatch = if (targetList != null) original.workspaceIds == targetList else original.workspaceId == workspaceId
                if (replay.workspaceBindingId != binding || !idsMatch) {
                    throw MutationConflictException("WORKSPACE_CHANGED")
                }
                // The typed request already includes every submitted field, including removals.
                if (editRequest != null) return current
            } else if (expected != null && (
                    original.workspaceId != expected.workspaceId ||
                        (expected.extraWorkspaceIds != null && original.extraWorkspaceIds != expected.extraWorkspaceIds) ||
                        (expected.bindingId != null && binding != expected.bindingId)
                    )
            ) {
                throw MutationConflictException("WORKSPACE_CHANGED")
            }

            val bound = if (targetList != null) original.withWorkspaceIds(targetList) else original.withWorkspace(workspaceId)
            val edited = edit(current, bound).let { result ->
                if (result === bound) bound else result.copy(
                    id = assistantId,
                    workspaceId = bound.workspaceId,
                    extraWorkspaceIds = bound.extraWorkspaceIds,
                    defaultCliAgentId = bound.defaultCliAgentId,
                    defaultCliPermissionMode = bound.defaultCliPermissionMode,
                    collaboration = bound.collaboration,
                    subagents = bound.subagents,
                    defaultGenericSubagentEnabled = bound.defaultGenericSubagentEnabled,
                )
            }
            // Local editors supply a transform. Fingerprint only its edited fields, even if they
            // already have their submitted values on replay, and never persist a second assistant.
            if (operation != null && editRequest == null && (edited != bound || !replay?.workspaceEditKeys.isNullOrEmpty())) {
                val before = JsonInstant.encodeToJsonElement(Assistant.serializer(), bound).jsonObject
                val after = JsonInstant.encodeToJsonElement(Assistant.serializer(), edited).jsonObject
                editKeys = (before.keys + after.keys).filterTo(mutableSetOf()) { before[it] != after[it] } +
                    replay?.workspaceEditKeys.orEmpty()
                fingerprint = fingerprintOf(JsonObject(editKeys.associateWith { after[it] ?: JsonNull }))
            }
            if (replay != null || original == edited) return current
            return current.copy(assistants = current.assistants.map { if (it.id == assistantId) edited else it })
        }

        fun capture(settings: Settings) {
            commit = WorkspaceCommit(
                assistant = settings.assistants.first { it.id == assistantId },
                bindingId = settings.workspaceBinding(assistantId),
                bindingOperation = settings.workspaceBindingOperation(assistantId),
            )
        }
    }

    // Capture generated IDs and normalized fields from the exact edit that will publish the receipt.
    internal class BeforeCommit(
        val operationId: String,
        val capture: suspend (Settings, Settings) -> Unit,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<BeforeCommit>
    }

    /**
     * The receipt is committed INSIDE the DataStore edit. A lost reply or a crash
     * after the edit cannot re-apply the operation. Fingerprints bind stable IDs
     * to their exact typed operations; ordinary edits use a fresh operation ID.
     */
    suspend fun mutate(
        operationId: String = Uuid.random().toString(),
        actor: MutationActor = MutationActor.APP,
        expected: ExpectedVersions = ExpectedVersions.EMPTY,
        requestFingerprint: String = "",
        block: (Settings) -> Settings,
    ): MutationOutcome = mutate(WorkspaceOrigin.OTHER, operationId, actor, expected, requestFingerprint, block)

    internal suspend fun mutate(
        workspaceOrigin: WorkspaceOrigin,
        operationId: String = Uuid.random().toString(),
        actor: MutationActor = MutationActor.APP,
        expected: ExpectedVersions = ExpectedVersions.EMPTY,
        requestFingerprint: String = "",
        block: (Settings) -> Settings,
    ): MutationOutcome = mutateInternal(
        operationId = operationId,
        actor = actor,
        expected = expected,
        requestFingerprint = requestFingerprint,
        replaceAll = false,
        workspaceOrigin = workspaceOrigin,
        block = block,
    )

    internal data class DistillSettingsSnapshot(
        val settings: Settings,
        val settingsEpoch: Long,
        val settingsRestoreGeneration: String,
        val receipt: SettingsOperationReceipt?,
    )

    private fun readDistillSettingsRestoreGeneration(preferences: Preferences): String =
        preferences[DISTILL_SETTINGS_RESTORE_GENERATION]
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_DISTILL_SETTINGS_RESTORE_GENERATION

    suspend fun distillSettingsRestoreGeneration(): String {
        ensureInitialized()
        return readDistillSettingsRestoreGeneration(dataStore.data.withSettingsReadRetry().first())
    }

    internal suspend fun readDistillSettingsSnapshot(operationId: String? = null): DistillSettingsSnapshot {
        ensureInitialized()
        return updateMutex.withLock {
            val preferences = dataStore.data.withSettingsReadRetry().first()
            val ledger = readLedger(preferences)
            val epoch = mutationRuntime.epochs.epoch(MutationDomain.SETTINGS)
            val generation = readDistillSettingsRestoreGeneration(preferences)
            val settings = stamped(preferences)
            DistillSettingsSnapshot(
                settings = settings,
                settingsEpoch = epoch,
                settingsRestoreGeneration = generation,
                receipt = operationId?.let { ledger.receipts[it] },
            )
        }
    }

    internal suspend fun mutateForDistill(
        operationId: String,
        requestFingerprint: String,
        expectedSettingsEpoch: Long,
        expectedSettingsRestoreGeneration: String,
        actor: MutationActor = MutationActor.APP,
        expected: ExpectedVersions = ExpectedVersions.EMPTY,
        block: (Settings) -> Settings,
    ): MutationOutcome = mutateInternal(
        operationId = operationId,
        actor = actor,
        expected = expected,
        requestFingerprint = requestFingerprint,
        replaceAll = false,
        workspaceOrigin = WorkspaceOrigin.OTHER,
        expectedSettingsEpoch = expectedSettingsEpoch,
        expectedDistillSettingsRestoreGeneration = expectedSettingsRestoreGeneration,
        block = block,
    )

    private suspend fun mutateInternal(
        operationId: String,
        actor: MutationActor,
        expected: ExpectedVersions,
        requestFingerprint: String,
        replaceAll: Boolean,
        workspaceOrigin: WorkspaceOrigin,
        workspaceWrite: WorkspaceWrite? = null,
        expectedSettingsEpoch: Long? = null,
        expectedDistillSettingsRestoreGeneration: String? = null,
        block: (Settings) -> Settings,
    ): MutationOutcome {
        require(operationId.isNotBlank() && operationId.length <= 512)
        ensureInitialized()
        val hook = currentCoroutineContext()[BeforeCommit]?.takeIf { it.operationId == operationId }
        var outcome = MutationOutcome.APPLIED
        updateMutex.withLock {
            if (replaceAll) mutationRuntime.epochs.bumpEpoch(MutationDomain.SETTINGS)
            var publication: Settings? = null
            var cleanBaseRef: Settings? = null
            val savedPrefs = dataStore.edit { preferences ->
                mutationRuntime.ensureReady()
                val epoch = mutationRuntime.epochs.epoch(MutationDomain.SETTINGS)
                val ledger = readLedger(preferences)
                if (expectedSettingsEpoch != null && epoch != expectedSettingsEpoch) {
                    throw MutationConflictException("DISTILL_SETTINGS_EPOCH_CHANGED")
                }
                if (expectedDistillSettingsRestoreGeneration != null &&
                    readDistillSettingsRestoreGeneration(preferences) != expectedDistillSettingsRestoreGeneration
                ) {
                    throw MutationConflictException("DISTILL_SETTINGS_GENERATION_CHANGED")
                }
                if (workspaceWrite != null && workspaceWrite.workspaceIds != null) {
                    val entities = workspaceWrite.workspaceIds.mapNotNull { id -> workspaceEntity(id.toString()) }
                    workspaceWrite.normalizedIds = normalizeWorkspaceIds(
                        workspaceWrite.workspaceIds,
                        entities,
                        preserveUnknown = true,
                    )
                }
                ledger.receipts[operationId]?.let { previous ->
                    if (workspaceWrite != null) {
                        if (previous.epoch != epoch) throw MutationConflictException("WORKSPACE_CHANGED")
                        val current = preferences.decodeSettings().withDefaultBackfill().normalizedForPersistence()
                            .stamped(ledger, epoch)
                        workspaceWrite.apply(current, previous)
                        if (previous.requestFingerprint != workspaceWrite.fingerprint) {
                            throw MutationConflictException("WORKSPACE_CHANGED")
                        }
                        requireWorkspacesExist(workspaceWrite.targetIdsToCheck())
                        workspaceWrite.capture(current)
                    } else if (previous.epoch != epoch || previous.requestFingerprint != requestFingerprint) {
                        throw MutationConflictException("operation identity or storage epoch changed")
                    }
                    outcome = MutationOutcome.REPLAYED
                    return@edit
                }
                ledger.assertExpected(epoch, expected)
                val base = preferences.decodeSettings().withDefaultBackfill().normalizedForPersistence()
                    .stamped(ledger, epoch)
                val proposed = block(base).let { if (replaceAll) it else it.reconcileCliEfforts(base) }
                require(!proposed.init) { "Cannot update dummy settings" }
                PromptTemplateCodec.check(proposed.promptTemplates, PromptRegistry.data)?.let {
                    throw IllegalArgumentException(it)
                }
                val afterIds = proposed.assistants.map { it.id }.toSet()
                val deleted = if (replaceAll) {
                    proposed.deletedAssistantIds - afterIds
                } else {
                    val beforeIds = base.assistants.map { it.id }.toSet()
                    (base.deletedAssistantIds + (beforeIds - afterIds) + proposed.deletedAssistantIds) - afterIds
                }
                val next = proposed.copy(deletedAssistantIds = deleted)
                    .withDefaultBackfill().normalizedForPersistence().copy(readRevision = -1, readEpoch = -1)
                val cleanBase = base.copy(readRevision = -1, readEpoch = -1)
                cleanBaseRef = cleanBase
                // 两张表在 cleanBase 与 next 上各只算一次，传给 ledger.changed 复用避免二次构建对象图
                val objectsBefore = settingsObjects(cleanBase)
                val objectsAfter = settingsObjects(next)
                val changedKeys = (objectsBefore.keys + objectsAfter.keys)
                    .filter { val b = objectsBefore[it]; val a = objectsAfter[it]; b !== a && b != a }.toSet()
                mutationRuntime.checkWriteAdmission(MutationDomain.SETTINGS, changedKeys, operationId, actor)
                if (workspaceWrite != null && workspaceWrite.editRequest == null) {
                    requireWorkspacesExist(workspaceWrite.targetIdsToCheck())
                } else if (!replaceAll) {
                    for (key in changedKeys) {
                        val assistant = objectsAfter[key] as? Assistant ?: continue
                        val old = objectsBefore[key] as? Assistant
                        // A legacy clone can carry an unavailable reference. Validate new choices, not copied data.
                        if (old == null && workspaceOrigin == WorkspaceOrigin.OTHER) continue
                        val oldSet = old?.workspaceIds?.toSet().orEmpty()
                        val addedIds = assistant.workspaceIds.filterNot { it in oldSet }
                        if (addedIds.isNotEmpty()) requireWorkspacesExist(addedIds)
                    }
                }
                val oldCollections = settingsCollections(cleanBase)
                val newCollections = settingsCollections(next)
                val nextLedger = ledger.changed(objectsBefore, objectsAfter, oldCollections, newCollections)
                    .withWorkspaceChanges(
                        cleanBase, next, workspaceOrigin, workspaceWrite?.operation,
                        legacyPickerCleanup = workspaceWrite != null &&
                            workspaceWrite.editRequest == null && workspaceWrite.operation == null,
                    )
                    .withAgyAuth(cleanBase.takeUnless { replaceAll }, next)
                val afterTokens = changedKeys.mapNotNull { key ->
                    nextLedger.token(key, epoch)?.let { key to it.encode() }
                }.toMap()
                val changedCollections = newCollections.keys.filter { key ->
                    val oc = oldCollections[key]; val nc = newCollections[key]; oc !== nc && oc != nc
                }.associateWith { nextLedger.collections[it] ?: 0L }
                val fingerprint = workspaceWrite?.fingerprint ?: requestFingerprint
                val committed = SettingsOperationReceipt(operationId, fingerprint,
                    System.currentTimeMillis(), epoch, afterTokens, changedCollections,
                    workspaceBindingId = workspaceWrite?.let { nextLedger.workspaceBindings[it.assistantId.toString()]?.id.orEmpty() },
                    workspaceEditKeys = workspaceWrite?.editKeys.orEmpty())
                hook?.capture(cleanBase, next)
                persistSettingsIn(preferences, next, cleanBase)
                if (replaceAll) {
                    preferences[DISTILL_SETTINGS_RESTORE_GENERATION] = Uuid.random().toString()
                }
                preferences[SETTINGS_MUTATION_LEDGER] = JsonInstant.encodeToString(
                    nextLedger.copy(receipts = retainedReceipts(ledger.receipts, committed, actor, fingerprint)))
                publication = next.stamped(nextLedger, epoch)
            }
            // Publish before releasing the writer lock. No older writer can
            // overtake a newer commit and install its obsolete snapshot.
            publication?.let { rawPub ->
                val prev = cleanBaseRef
                val canonicalPub = if (prev == null) {
                    rawPub
                } else {
                    var aligned = rawPub
                    if (prev.lorebooks != rawPub.lorebooks) {
                        aligned = aligned.copy(lorebooks = lorebooksMemo.get(savedPrefs[LOREBOOKS]) ?: emptyList())
                    }
                    if (prev.providers != rawPub.providers) {
                        aligned = aligned.copy(providers = providersMemo.get(savedPrefs[PROVIDERS]) ?: emptyList())
                    }
                    if (prev.assistants != rawPub.assistants) {
                        aligned = aligned.copy(assistants = assistantsMemo.get(savedPrefs[ASSISTANTS]) ?: emptyList())
                    }
                    if (prev.promptLibrary != rawPub.promptLibrary) {
                        aligned = aligned.copy(
                            promptLibrary = promptLibraryMemo.get(savedPrefs[PROMPT_LIBRARY]) ?: DEFAULT_PROMPT_LIBRARY
                        )
                    }
                    if (prev.tavern != rawPub.tavern) {
                        aligned = aligned.copy(
                            tavern = tavernSettingsMemo.get(savedPrefs[TAVERN_SETTINGS]) ?: TavernSettings()
                        )
                    }
                    if (prev.promptTemplates != rawPub.promptTemplates) {
                        aligned = aligned.copy(
                            promptTemplates = promptTemplatesMemo.get(savedPrefs[PROMPT_TEMPLATES]) ?: emptyList()
                        )
                    }
                    ledgerMemo.get(savedPrefs[SETTINGS_MUTATION_LEDGER])
                    aligned
                }
                lastCommitted = savedPrefs to canonicalPub
                settingsFlow.value = remember(canonicalPub)
                workspaceWrite?.capture(canonicalPub)
                if (prev != null && prev.providers !== canonicalPub.providers) {
                    val removedAvatars = prev.collectDedicatedAvatarPaths() - canonicalPub.collectDedicatedAvatarPaths()
                    if (removedAvatars.isNotEmpty()) {
                        onDedicatedAvatarsReleased?.invoke(removedAvatars)
                    }
                }
            }
        }
        return outcome
    }

    /** 设置提交后释放的专用头像相对路径通知回调（用于写入延迟清理保留表）。 */
    @Volatile
    var onDedicatedAvatarsReleased: ((Set<String>) -> Unit)? = null

    suspend fun currentSettingsToken(objectKey: String): VersionToken? {
        ensureInitialized()
        return readLedger(dataStore.data.first()).token(objectKey,
            mutationRuntime.epochs.epoch(MutationDomain.SETTINGS))
    }

    suspend fun currentCollectionRevision(key: String): Long {
        ensureInitialized()
        return readLedger(dataStore.data.first()).collections[key] ?: 0L
    }

    suspend fun settingsEpoch(): Long {
        ensureInitialized()
        return mutationRuntime.epochs.epoch(MutationDomain.SETTINGS)
    }

    internal suspend fun receiptFor(operationId: String): SettingsOperationReceipt? {
        ensureInitialized()
        return readLedger(dataStore.data.first()).receipts[operationId]
    }

    internal suspend fun removeManagementReceipts(operationIds: Set<String>) {
        ensureInitialized()
        updateMutex.withLock {
            dataStore.edit { preferences ->
                val ledger = readLedger(preferences)
                val retained = ledger.receipts - operationIds
                if (retained.size != ledger.receipts.size) {
                    preferences[SETTINGS_MUTATION_LEDGER] = JsonInstant.encodeToString(ledger.copy(receipts = retained))
                }
            }
        }
    }

    /**
     * Compatibility snapshot writes: field-scoped CAS against the exact snapshot the
     * caller read ([SettingsFieldMerge]). An unknown/evicted base is a conflict.
     */
    suspend fun update(settings: Settings) {
        if (settings.init) return
        val base = publishedBase(settings)
            ?: throw MutationConflictException("Settings changed; reload before saving")
        mutate { current ->
            if (current.readEpoch != base.readEpoch) throw MutationConflictException("Settings storage was replaced")
            SettingsFieldMerge.merge(base, settings, current)
        }
    }

    /** Non-throwing variant for UI callers; failures are published on [writeFailures]. */
    suspend fun tryUpdate(settings: Settings): Boolean = reportFailures { update(settings) }

    /** Non-throwing functional variant for UI callers. */
    suspend fun tryUpdate(fn: (Settings) -> Settings): Boolean = reportFailures { update(fn) }

    private suspend fun reportFailures(block: suspend () -> Unit): Boolean = try {
        block(); true
    } catch (e: CancellationException) {
        // CancellationException is an IllegalStateException: not a write failure, propagate it
        throw e
    } catch (e: Exception) {
        val failure = SettingsWriteFailure.of(e) ?: throw e
        Log.w(TAG, "Settings write failed: $failure", e)
        writeFailures.tryEmit(failure); false
    }

    /** Functional edits run against the latest durable state, including before Flow startup. */
    suspend fun update(fn: (Settings) -> Settings) {
        mutate { current -> fn(current).preservingAssistantCollaboration(current) }
    }

    /** Closed import/restore path: replace the storage epoch, invalidate all old baselines. */
    suspend fun replaceForImport(settings: Settings) {
        require(!settings.init)
        mutateInternal(
            operationId = Uuid.random().toString(),
            actor = MutationActor.MAINTENANCE,
            expected = ExpectedVersions.EMPTY,
            requestFingerprint = "",
            replaceAll = true,
            workspaceOrigin = WorkspaceOrigin.IMPORT,
        ) { settings.copy(appearance = settings.appearance.fromStorage()) }
    }

    /**
     * Only idempotent writers (management steps or callers that bind a request
     * fingerprint) need a durable replay receipt. Ordinary UI edits use a fresh
     * random operation ID and never replay, so they are not retained; otherwise the
     * ledger would grow with every edit inside one Preferences value.
     */
    private fun retainedReceipts(
        receipts: Map<String, SettingsOperationReceipt>,
        committed: SettingsOperationReceipt,
        actor: MutationActor,
        requestFingerprint: String,
    ): Map<String, SettingsOperationReceipt> {
        val retained = receipts.filterValues { committed.appliedAtMillis - it.appliedAtMillis < RECEIPT_RETENTION_MILLIS }
        if (actor != MutationActor.MANAGEMENT && requestFingerprint.isEmpty()) return retained
        check(retained.size < MAX_RETAINED_RECEIPTS) { "Settings receipt capacity reached; maintenance required" }
        return retained + (committed.operationId to committed)
    }

    private fun Preferences.decodeSettings(): Settings {
        val preferences = this
        return Settings(
                favoriteModels = favoriteModelsMemo.get(preferences[FAVORITE_MODELS]) ?: emptyList(),
                chatModelId = preferences[SELECT_MODEL]?.let { Uuid.parse(it) }
                    ?: DEFAULT_AUTO_MODEL_ID,
                fastModelId = preferences[FAST_MODEL]?.let { Uuid.parse(it) }
                    ?: DEFAULT_AUTO_MODEL_ID,
                fastModelReasoningLevel = preferences[FAST_MODEL_REASONING_LEVEL]
                    ?.let { value -> ReasoningLevel.entries.find { it.name == value } }
                    ?: ReasoningLevel.AUTO,
                translateModeId = preferences[TRANSLATE_MODEL]?.let { Uuid.parse(it) }
                    ?: DEFAULT_AUTO_MODEL_ID,
                enableSuggestion = preferences[ENABLE_SUGGESTION] != false,
                imageGenerationModelId = preferences[IMAGE_GENERATION_MODEL]?.let { Uuid.parse(it) } ?: Uuid.random(),
                enableAutoTitle = preferences[ENABLE_AUTO_TITLE] != false,
                enableDeepSeekTitle = preferences[ENABLE_DEEPSEEK_TITLE] == true,
                deepSeekTitleApiKey = preferences[DEEPSEEK_TITLE_API_KEY] ?: "",
                titlePrompt = preferences[TITLE_PROMPT] ?: DEFAULT_TITLE_PROMPT,
                translatePrompt = preferences[TRANSLATION_PROMPT] ?: DEFAULT_TRANSLATION_PROMPT,
                translateThinkingBudget = preferences[TRANSLATE_THINKING_BUDGET] ?: 0,
                translateTargetLanguage = preferences[TRANSLATE_TARGET_LANGUAGE] ?: DEFAULT_TRANSLATE_TARGET_LANGUAGE,
                screenshotOcrMode = ScreenshotOcrMode.fromStorage(preferences[SCREENSHOT_OCR_MODE]),
                translateVisionModelId = preferences[TRANSLATE_VISION_MODEL]?.let {
                    runCatching { Uuid.parse(it) }.getOrNull()
                },
                suggestionPrompt = preferences[SUGGESTION_PROMPT] ?: DEFAULT_SUGGESTION_PROMPT,
                ocrModelId = preferences[OCR_MODEL]?.let { Uuid.parse(it) } ?: Uuid.random(),
                ocrPrompt = preferences[OCR_PROMPT] ?: DEFAULT_OCR_PROMPT,
                messageTitlePrompt = preferences[MESSAGE_TITLE_PROMPT] ?: DEFAULT_MESSAGE_TITLE_PROMPT,
                toolOverrides = toolOverridesMemo.get(preferences[TOOL_OVERRIDES]) ?: emptyMap(),
                promptTemplates = promptTemplatesMemo.get(preferences[PROMPT_TEMPLATES]) ?: emptyList(),
                promptTemplateId = preferences[PROMPT_TEMPLATE_ID] ?: PromptRegistry.ORIGINAL_EN,
                assistantId = preferences[SELECT_ASSISTANT]?.let { Uuid.parse(it) }
                    ?: DEFAULT_ASSISTANT_ID,
                deletedAssistantIds = deletedAssistantIdsMemo.get(preferences[DELETED_ASSISTANT_IDS]) ?: emptySet(),
                assistantTags = assistantTagsMemo.get(preferences[ASSISTANT_TAGS]) ?: emptyList(),
                titleModelId = preferences[TITLE_MODEL_ID]?.let { Uuid.parse(it) },
                chatCliEffort = preferences[CHAT_CLI_EFFORT],
                fastCliEffort = preferences[FAST_CLI_EFFORT],
                titleCliEffort = preferences[TITLE_CLI_EFFORT],
                translateCliEffort = preferences[TRANSLATE_CLI_EFFORT],
                translateVisionCliEffort = preferences[TRANSLATE_VISION_CLI_EFFORT],
                ocrCliEffort = preferences[OCR_CLI_EFFORT],
                providers = providersMemo.get(preferences[PROVIDERS]) ?: emptyList(),
                assistants = assistantsMemo.get(preferences[ASSISTANTS]) ?: emptyList(),
                dynamicColor = preferences[DYNAMIC_COLOR] != false,
                themeId = preferences[THEME_ID] ?: PresetThemes[0].id,
                appearance = appearanceMemo.get(preferences[APPEARANCE]) ?: Appearance(),
                customThemes = customThemesMemo.get(preferences[CUSTOM_THEMES]) ?: emptyList(),
                developerMode = preferences[DEVELOPER_MODE] == true,
                assistiveBall = assistiveBallMemo.get(preferences[ASSISTIVE_BALL_CONFIG]) ?: AssistiveBallConfig(),
                displaySetting = displaySettingMemo.get(preferences[DISPLAY_SETTING]) ?: DisplaySetting(),
                networkSetting = networkSettingMemo.get(preferences[NETWORK_SETTING]) ?: NetworkSetting(),
                searchServices = searchServicesMemo.get(preferences[SEARCH_SERVICES])
                    ?: listOf(SearchServiceOptions.DEFAULT),
                searchCommonOptions = searchCommonMemo.get(preferences[SEARCH_COMMON]) ?: SearchCommonOptions(),
                searchServiceSelected = preferences[SEARCH_SELECTED] ?: 0,
                mcpServers = mcpServersMemo.get(preferences[MCP_SERVERS]) ?: emptyList(),
                webDavConfig = webDavConfigMemo.get(preferences[WEBDAV_CONFIG]) ?: WebDavConfig(),
                s3Config = s3ConfigMemo.get(preferences[S3_CONFIG]) ?: S3Config(),
                uploadS3Config = uploadS3ConfigMemo.get(preferences[UPLOAD_S3_CONFIG]) ?: S3Config(),
                mediaGenerationProviders = mediaGenerationProvidersMemo.get(preferences[MEDIA_GENERATION_PROVIDERS])
                    ?: emptyList(),
                ttsProviders = ttsProvidersMemo.get(preferences[TTS_PROVIDERS]) ?: emptyList(),
                selectedTTSProviderId = preferences[SELECTED_TTS_PROVIDER]?.let { Uuid.parse(it) }
                    ?: DEFAULT_SYSTEM_TTS_ID,
                defaultTTSPlaybackSpeed = preferences[DEFAULT_TTS_PLAYBACK_SPEED]?.coerceIn(0.5f, 2.0f) ?: 1.0f,
                asrProviders = asrProvidersMemo.get(preferences[ASR_PROVIDERS]) ?: emptyList(),
                selectedASRProviderId = preferences[SELECTED_ASR_PROVIDER]?.let { Uuid.parse(it) },
                // 新安装时键还不存在：退回内置默认（Learning Mode），不是空列表
                promptLibrary = promptLibraryMemo.get(preferences[PROMPT_LIBRARY])
                    ?: DEFAULT_PROMPT_LIBRARY,
                tavern = tavernSettingsMemo.get(preferences[TAVERN_SETTINGS]) ?: TavernSettings(),
                lorebooks = lorebooksMemo.get(preferences[LOREBOOKS]) ?: emptyList(),
                quickMessages = quickMessagesMemo.get(preferences[QUICK_MESSAGES]) ?: emptyList(),
                notePresets = notePresetsMemo.get(preferences[NOTE_PRESETS])?.value,
                dice = diceMemo.get(preferences[DICE]) ?: emptyList(),
                webServerEnabled = preferences[WEB_SERVER_ENABLED] == true,
                webServerPort = preferences[WEB_SERVER_PORT] ?: 8080,
                webServerJwtEnabled = preferences[WEB_SERVER_JWT_ENABLED] == true,
                webServerAccessPassword = preferences[WEB_SERVER_ACCESS_PASSWORD] ?: "",
                webServerLocalhostOnly = preferences[WEB_SERVER_LOCALHOST_ONLY] == true,
                webServerMdnsEnabled = preferences[WEB_SERVER_MDNS_ENABLED] ?: true,
                webServerHttpsEnabled = preferences[WEB_SERVER_HTTPS_ENABLED] == true,
                backupReminderConfig = backupReminderConfigMemo.get(preferences[BACKUP_REMINDER_CONFIG])
                    ?: BackupReminderConfig(),
                ccDisguiseConfig = ccDisguiseConfigMemo.get(preferences[CC_DISGUISE_CONFIG])
                    ?: ClaudeCodeDisguiseConfig(),
                cacheKeepAliveConfig = cacheKeepAliveConfigMemo.get(preferences[CACHE_KEEP_ALIVE_CONFIG])
                    ?: CacheKeepAliveConfig(),
                toolExecution = toolExecutionConfigMemo.get(preferences[TOOL_EXECUTION_CONFIG])
                    ?: ToolExecutionConfig(),
                tuiqiao = tuiqiaoConfigMemo.get(preferences[TUIQIAO_CONFIG]) ?: TuiqiaoConfig(),
                zaizao = zaizaoConfigMemo.get(preferences[ZAIZAO_CONFIG]) ?: ZaizaoConfig(),
                qubagu = qubaguConfigMemo.get(preferences[QUBAGU_CONFIG]) ?: QubaguConfig(),
                promptPolish = promptPolishConfigMemo.get(preferences[PROMPT_POLISH_CONFIG]) ?: PromptPolishConfig(),
                memoryDream = memoryDreamConfigMemo.get(preferences[MEMORY_DREAM_CONFIG]) ?: MemoryDreamConfig(),
                compression = compressionConfigMemo.get(preferences[COMPRESSION_CONFIG]) ?: CompressionConfig(),
                providerSpendLimits = providerSpendLimitsMemo.get(preferences[PROVIDER_SPEND_LIMITS]) ?: emptyMap(),
                customCliAgents = customCliAgentsMemo.get(preferences[CUSTOM_CLI_AGENTS]) ?: emptyList(),
                builtInCliEnvOverrides = builtInCliEnvOverridesMemo.get(preferences[BUILT_IN_CLI_ENV_OVERRIDES])
                    ?: emptyList(),
                sharedCliWorkspaceId = preferences[SHARED_CLI_WORKSPACE_ID]?.trim()?.takeIf { it.isNotEmpty() },
                defaultCliPermissionMode = when (preferences[DEFAULT_CLI_PERMISSION_MODE]?.trim()?.lowercase()) {
                    "auto" -> CliPermissionMode.AUTO
                    else -> CliPermissionMode.ASK
                },
                cliAgentDefaults = cliAgentDefaultsMemo.get(preferences[CLI_AGENT_DEFAULTS]) ?: emptyList(),
                cliHistoryPrompt = cliHistoryPromptMemo.get(preferences[CLI_HISTORY_PROMPT]) ?: CliHistoryPrompt(),
                sponsorAlertDismissedAt = preferences[SPONSOR_ALERT_DISMISSED_AT] ?: 0,
            )
    }

    private fun Settings.withDefaultBackfill(): Settings {
        val it = withAssistantDefaults()
        val baseProviders = it.providers.ifEmpty { DEFAULT_PROVIDERS }
        val missingProviders = DEFAULT_PROVIDERS.filter { defaultProvider ->
            baseProviders.none { existing -> existing.id == defaultProvider.id }
        }
        val combinedProviders = if (missingProviders.isEmpty()) {
            baseProviders
        } else {
            baseProviders + missingProviders.map { d -> d.copyProvider() }
        }
        val providers = combinedProviders.mapPreservingIdentity(::backfillBuiltInProviderMeta)

        val baseTtsProviders = it.ttsProviders.ifEmpty { DEFAULT_TTS_PROVIDERS }
        val missingTtsProviders = DEFAULT_TTS_PROVIDERS.filter { defaultTTSProvider ->
            baseTtsProviders.none { provider -> provider.id == defaultTTSProvider.id }
        }
        val ttsProviders = if (missingTtsProviders.isEmpty()) {
            baseTtsProviders
        } else {
            baseTtsProviders + missingTtsProviders.map { d -> d.copyProvider() }
        }

        return if (providers === it.providers && ttsProviders === it.ttsProviders) {
            it
        } else {
            it.copy(providers = providers, ttsProviders = ttsProviders)
        }
    }

    private fun Settings.normalizedForPersistence(): Settings {
        val settings = this
        // 去重并清理无效引用；元素未变化时保留原实例引用（===）以便下游判等 O(1) 短路
        val validMcpServerIds = settings.mcpServers.mapTo(HashSet()) { it.id }
        val validLibraryEntryIds = settings.promptLibrary.mapNotNullTo(HashSet()) {
            runCatching { Uuid.parse(it.identifier) }.getOrNull()
        }
        val validLorebookIds = settings.lorebooks.mapTo(HashSet()) { it.id }
        val validQuickMessageIds = settings.quickMessages.mapTo(HashSet()) { it.id }
        val validDiceIds = settings.dice.mapTo(HashSet()) { it.id }
        val asrProviders = settings.asrProviders.distinctByPreservingIdentity { it.id }

        fun List<Model>.stripOverwriteAvatars(): List<Model> =
            mapPreservingIdentity { model ->
                val overwrite = model.providerOverwrite
                if (overwrite?.avatar != null) {
                    model.copy(providerOverwrite = overwrite.copyProvider(avatar = null))
                } else {
                    model
                }
            }

        val providers = settings.providers
            .distinctByPreservingIdentity { it.id }
            .mapPreservingIdentity { rawProvider ->
                val provider = backfillBuiltInProviderMeta(rawProvider)
                when (provider) {
                    is ProviderSetting.OpenAI -> {
                        val models = provider.models.distinctByPreservingIdentity { model -> model.id }.stripOverwriteAvatars()
                        val apiKeys = provider.apiKeys.distinctByPreservingIdentity { entry -> entry.id }
                        if (models === provider.models && apiKeys === provider.apiKeys) provider
                        else provider.copy(models = models, apiKeys = apiKeys)
                    }

                    is ProviderSetting.Google -> {
                        val models = provider.models.distinctByPreservingIdentity { model -> model.id }.stripOverwriteAvatars()
                        val apiKeys = provider.apiKeys.distinctByPreservingIdentity { entry -> entry.id }
                        val serviceAccounts = provider.serviceAccounts.distinctByPreservingIdentity { account -> account.id }
                        if (models === provider.models && apiKeys === provider.apiKeys && serviceAccounts === provider.serviceAccounts) provider
                        else provider.copy(models = models, apiKeys = apiKeys, serviceAccounts = serviceAccounts)
                    }

                    is ProviderSetting.Claude -> {
                        val models = provider.models.distinctByPreservingIdentity { model -> model.id }.stripOverwriteAvatars()
                        val apiKeys = provider.apiKeys.distinctByPreservingIdentity { entry -> entry.id }
                        if (models === provider.models && apiKeys === provider.apiKeys) provider
                        else provider.copy(models = models, apiKeys = apiKeys)
                    }

                    is ProviderSetting.Siwc -> {
                        val models = provider.models.distinctByPreservingIdentity { it.id }.stripOverwriteAvatars()
                        if (models === provider.models && provider.customHeaders.isEmpty()) provider
                        else provider.copy(models = models, customHeaders = emptyList())
                    }

                    is ProviderSetting.Codex -> {
                        val models = provider.models.distinctByPreservingIdentity { model -> model.id }.stripOverwriteAvatars()
                        if (models === provider.models) provider else provider.copy(models = models)
                    }

                    is ProviderSetting.Devin -> {
                        val models = provider.models.distinctByPreservingIdentity { model -> model.id }.stripOverwriteAvatars()
                        if (models === provider.models) provider else provider.copy(models = models)
                    }

                    is ProviderSetting.AntigravityCli -> {
                        val models = provider.models.distinctByPreservingIdentity { it.modelId }
                            .mapPreservingIdentity { it.cliModelIdentity(keepCapabilities = true) }
                        if (models === provider.models) provider else provider.copy(models = models)
                    }

                    is ProviderSetting.Antigravity -> {
                        val models = provider.models.distinctByPreservingIdentity { model -> model.id }.stripOverwriteAvatars()
                        if (models === provider.models) provider else provider.copy(models = models)
                    }
                }
            }

        val assistants = settings.assistants
            .distinctByPreservingIdentity { it.id }
            .mapPreservingIdentity { rawAssistant ->
                val detached = rawAssistant.detachDistillLinks()
                val canonicalIds = detached.workspaceIds
                val expectedPrimary = canonicalIds.firstOrNull()
                val expectedExtras = if (canonicalIds.size > 1) canonicalIds.drop(1) else emptyList()
                val assistant = if (detached.workspaceId == expectedPrimary && detached.extraWorkspaceIds == expectedExtras) {
                    detached
                } else {
                    detached.copy(workspaceId = expectedPrimary, extraWorkspaceIds = expectedExtras)
                }
                val mcpServers = assistant.mcpServers.retainAllPreservingIdentity(validMcpServerIds)
                val libraryEntryIds = assistant.libraryEntryIds.retainAllPreservingIdentity(validLibraryEntryIds)
                val lorebookIds = assistant.lorebookIds.retainAllPreservingIdentity(validLorebookIds)
                val quickMessageIds = assistant.quickMessageIds.retainAllPreservingIdentity(validQuickMessageIds)
                val diceIds = assistant.diceIds.retainAllPreservingIdentity(validDiceIds)
                if (mcpServers === assistant.mcpServers &&
                    libraryEntryIds === assistant.libraryEntryIds &&
                    lorebookIds === assistant.lorebookIds &&
                    quickMessageIds === assistant.quickMessageIds &&
                    diceIds === assistant.diceIds
                ) {
                    assistant
                } else {
                    assistant.copy(
                        mcpServers = mcpServers,
                        libraryEntryIds = libraryEntryIds,
                        lorebookIds = lorebookIds,
                        quickMessageIds = quickMessageIds,
                        diceIds = diceIds,
                    )
                }
            }

        val ttsProviders = settings.ttsProviders.distinctByPreservingIdentity { it.id }
        val selectedASRProviderId = settings.selectedASRProviderId
            ?.takeIf { id -> asrProviders.any { provider -> provider.id == id } }
            ?: asrProviders.firstOrNull()?.id

        val favoriteModels = if (settings.favoriteModels.isEmpty()) {
            settings.favoriteModels
        } else {
            val validModelIds = HashSet<Uuid>()
            for (provider in providers) {
                for (model in provider.models) validModelIds.add(model.id)
            }
            if (settings.favoriteModels.all { it in validModelIds }) settings.favoriteModels
            else settings.favoriteModels.filter { it in validModelIds }
        }

        val promptLibrary = settings.promptLibrary.distinctByPreservingIdentity { it.identifier }
        val lorebooks = settings.lorebooks.distinctByPreservingIdentity { it.id }
        val quickMessages = settings.quickMessages.distinctByPreservingIdentity { it.id }
        val dice = settings.dice.distinctByPreservingIdentity { it.id }
        val normalizedBall = settings.assistiveBall.normalized()
        val assistiveBall = if (normalizedBall == settings.assistiveBall) settings.assistiveBall else normalizedBall
        val searchServiceSelected = settings.searchServiceSelected
            .coerceIn(0, (settings.searchServices.size - 1).coerceAtLeast(0))
        val defaultTTSPlaybackSpeed = settings.defaultTTSPlaybackSpeed.coerceIn(0.5f, 2.0f)
        // 逐项宽松解码后在这里净化并写回磁盘（启动归一化会比较 raw 与 normalized），冷恢复进来的坏模板也由此清掉
        val promptTemplates = PromptTemplateCodec.sanitize(settings.promptTemplates, PromptRegistry.data)
            .let { kept -> if (kept == settings.promptTemplates) settings.promptTemplates else kept }

        if (providers === settings.providers &&
            promptTemplates === settings.promptTemplates &&
            assistants === settings.assistants &&
            ttsProviders === settings.ttsProviders &&
            asrProviders === settings.asrProviders &&
            selectedASRProviderId == settings.selectedASRProviderId &&
            favoriteModels === settings.favoriteModels &&
            promptLibrary === settings.promptLibrary &&
            lorebooks === settings.lorebooks &&
            quickMessages === settings.quickMessages &&
            dice === settings.dice &&
            assistiveBall === settings.assistiveBall &&
            searchServiceSelected == settings.searchServiceSelected &&
            defaultTTSPlaybackSpeed == settings.defaultTTSPlaybackSpeed
        ) {
            return settings
        }

        return settings.copy(
            providers = providers,
            assistants = assistants,
            ttsProviders = ttsProviders,
            asrProviders = asrProviders,
            selectedASRProviderId = selectedASRProviderId,
            favoriteModels = favoriteModels,
            promptLibrary = promptLibrary,
            lorebooks = lorebooks,
            quickMessages = quickMessages,
            dice = dice,
            assistiveBall = assistiveBall,
            searchServiceSelected = searchServiceSelected,
            defaultTTSPlaybackSpeed = defaultTTSPlaybackSpeed,
            promptTemplates = promptTemplates,
        )
    }

    /** 启动次数写入独立文件，不触碰 settings.preferences_pb，也不升设置 revision */
    suspend fun incrementLaunchCount() {
        launchCounter.increment {
            dataStore.data.withSettingsReadRetry().first()[LAUNCH_COUNT]
        }
    }

    suspend fun setLaunchCount(count: Int) {
        launchCounter.set(count)
    }

    suspend fun updateSponsorAlertDismissedAt(value: Int) { update { it.copy(sponsorAlertDismissedAt = value) } }

    suspend fun updateAssistant(assistantId: Uuid) {
        update { current ->
            require(current.assistants.any { it.id == assistantId }) { "Unknown assistant" }
            current.copy(assistantId = assistantId)
        }
    }

    suspend fun tryUpdateAssistant(assistantId: Uuid): Boolean = reportFailures {
        updateAssistant(assistantId)
    }

    suspend fun updateAssistantModel(assistantId: Uuid, modelId: Uuid, cliEffort: String?) {
        update { it.withAssistantModel(assistantId, modelId, cliEffort) }
    }

    suspend fun updateAssistantModel(assistantId: Uuid, modelId: Uuid) {
        update { it.withAssistantModel(assistantId, modelId) }
    }

    internal suspend fun migrateSubagentDefaults(workspaces: WorkspaceRepository) {
        val pending = settingsSnapshot().assistants.mapNotNull { owner ->
            val policy = owner.subagents
            policy.legacyWorkspaceId?.takeIf { policy.generic == null || policy.genericDefaults == null }
        }.toSet()
        if (pending.isEmpty()) return
        val sources = pending.associateWith { workspaces.getById(it) }
        mutate { settings ->
            settings.copy(assistants = settings.assistants.map { owner ->
                val policy = owner.subagents
                val id = policy.legacyWorkspaceId ?: return@map owner
                if (id !in sources || owner.workspaceId?.toString() != id) return@map owner
                val row = sources[id]
                owner.copy(subagents = policy.copy(
                    generic = policy.generic ?: (row?.isToolEnabled(BuiltinToolIds.SUBAGENT) == true),
                    genericDefaults = policy.genericDefaults ?: row?.let(policy::genericDefaultsFor),
                    followWorkspaceDefaults = policy.followWorkspaceDefaults || policy.genericDefaults == null,
                ))
            })
        }
    }

    suspend fun updateAssistantCollaboration(
        assistantId: Uuid,
        config: CollaborationConfig?,
        expectedSource: Assistant? = null,
        displayed: CollaborationConfig? = null,
        chooseMode: Boolean = false,
        inherited: CollaborationConfig = CollaborationConfig(),
    ) {
        mutate { current ->
            val latest = requireNotNull(current.getAssistantById(assistantId)) { "Unknown assistant" }
            val next = latest.collaboration.mergeCollaborationEdit(
                (expectedSource ?: latest).collaboration, displayed, config,
                latest.collaboration?.over(inherited) ?: inherited, chooseMode,
            )
            if (next == latest.collaboration) return@mutate current
            current.copy(assistants = current.assistants.map { assistant ->
                if (assistant.id == assistantId) assistant.copy(collaboration = next) else assistant
            })
        }
    }

    suspend fun updateAssistantReasoningLevel(assistantId: Uuid, reasoningLevel: ReasoningLevel) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(reasoningLevel = reasoningLevel)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantWebSearch(assistantId: Uuid, enabled: Boolean) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(enableWebSearch = enabled)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantMcpServers(assistantId: Uuid, mcpServers: Set<Uuid>) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(mcpServers = mcpServers)
                    } else {
                        assistant
                    }
                }
            )
        }
    }

    suspend fun updateAssistantInjections(
        assistantId: Uuid,
        libraryEntryIds: Set<Uuid>,
        lorebookIds: Set<Uuid>,
        quickMessageIds: Set<Uuid>? = emptySet(),
        /** null = 不改（旧网页端不发这个字段）。 */
        diceIds: Set<Uuid>? = null,
    ) {
        update { settings ->
            settings.copy(
                assistants = settings.assistants.map { assistant ->
                    if (assistant.id == assistantId) {
                        assistant.copy(
                            libraryEntryIds = libraryEntryIds,
                            lorebookIds = lorebookIds,
                            quickMessageIds = quickMessageIds ?: assistant.quickMessageIds,
                            diceIds = diceIds ?: assistant.diceIds,
                        )
                    } else {
                        assistant
                    }
                }
            )
        }
    }
}

enum class SettingsWriteFailure(@StringRes val message: Int) {
    CONFLICT(R.string.settings_write_conflict),
    BUSY(R.string.settings_write_busy),
    REJECTED(R.string.settings_write_rejected),
    STORAGE(R.string.settings_write_storage_failed),
    UNAVAILABLE(R.string.settings_write_unavailable);

    companion object {
        /** 认不出的异常返回 null。取消异常也是 IllegalStateException，调用方要先放行。 */
        fun of(error: Exception): SettingsWriteFailure? = when (error) {
            is MutationConflictException -> CONFLICT
            is MutationFencedException -> BUSY
            is IllegalArgumentException -> REJECTED
            is IOException -> STORAGE
            is IllegalStateException -> UNAVAILABLE
            else -> null
        }
    }
}

@Serializable
data class Settings(
    @Transient
    val init: Boolean = false,
    val dynamicColor: Boolean = true,
    val themeId: String = PresetThemes[0].id,
    val appearance: Appearance = Appearance(),
    val customThemes: List<CustomTheme> = emptyList(),
    val developerMode: Boolean = false,
    val displaySetting: DisplaySetting = DisplaySetting(),
    val assistiveBall: AssistiveBallConfig = AssistiveBallConfig(),
    val networkSetting: NetworkSetting = NetworkSetting(),
    val favoriteModels: List<Uuid> = emptyList(),
    val chatModelId: Uuid = Uuid.random(),
    val fastModelId: Uuid = Uuid.random(),
    val titleModelId: Uuid? = null,
    val chatCliEffort: String? = null,
    val fastCliEffort: String? = null,
    val titleCliEffort: String? = null,
    val translateCliEffort: String? = null,
    val translateVisionCliEffort: String? = null,
    val ocrCliEffort: String? = null,
    val fastModelReasoningLevel: ReasoningLevel = ReasoningLevel.AUTO,
    val imageGenerationModelId: Uuid = Uuid.random(),
    val enableAutoTitle: Boolean = true,
    val enableDeepSeekTitle: Boolean = false,
    val deepSeekTitleApiKey: String = "",
    val titlePrompt: String = DEFAULT_TITLE_PROMPT,
    val translateModeId: Uuid = Uuid.random(),
    val translatePrompt: String = DEFAULT_TRANSLATION_PROMPT,
    val translateThinkingBudget: Int = 0,
    // App 翻译页的目标语言（BCP 47 语言标签）
    val translateTargetLanguage: String = DEFAULT_TRANSLATE_TARGET_LANGUAGE,
    val screenshotOcrMode: ScreenshotOcrMode = ScreenshotOcrMode.VISION_MODEL,
    val translateVisionModelId: Uuid? = null,
    val enableSuggestion: Boolean = true,
    val suggestionPrompt: String = DEFAULT_SUGGESTION_PROMPT,
    val ocrModelId: Uuid = Uuid.random(),
    val ocrPrompt: String = DEFAULT_OCR_PROMPT,
    // 每轮标题约定（开了「每轮标题」的助手追加在系统提示词末尾）
    val messageTitlePrompt: String = DEFAULT_MESSAGE_TITLE_PROMPT,
    val toolOverrides: Map<String, ToolOverride> = emptyMap(),
    /** 用户自定义的提示词模板（内置四套不存这里）。逐项宽松解码，坏项丢弃。 */
    @Serializable(with = PromptTemplateListSerializer::class)
    val promptTemplates: List<PromptTemplate> = emptyList(),
    /** 全局生效的模板 id，可以是内置 id 或自定义模板 id；找不到时按 [PromptRegistry.ORIGINAL_EN] 处理。 */
    val promptTemplateId: String = PromptRegistry.ORIGINAL_EN,
    val assistantId: Uuid = DEFAULT_ASSISTANT_ID,
    val providers: List<ProviderSetting> = DEFAULT_PROVIDERS,
    val assistants: List<Assistant> = DEFAULT_ASSISTANTS,
    val assistantTags: List<Tag> = emptyList(),
    val deletedAssistantIds: Set<Uuid> = emptySet(),
    @Transient val readRevision: Long = -1,
    @Transient val readEpoch: Long = -1,
    @Transient internal val mcpRevisions: Map<String, Long> = emptyMap(),
    @Transient internal val workspaceBindingIds: Map<String, String> = emptyMap(),
    val searchServices: List<SearchServiceOptions> = listOf(SearchServiceOptions.DEFAULT),
    val searchCommonOptions: SearchCommonOptions = SearchCommonOptions(),
    val searchServiceSelected: Int = 0,
    val mcpServers: List<McpServerConfig> = emptyList(),
    val webDavConfig: WebDavConfig = WebDavConfig(),
    val s3Config: S3Config = S3Config(),
    // 媒体创作上传临时素材用的桶，和备份的 s3Config 互不影响；items 字段在这里不使用
    val uploadS3Config: S3Config = S3Config(),
    val mediaGenerationProviders: List<MediaGenerationProviderSetting> = emptyList(),
    val ttsProviders: List<TTSProviderSetting> = DEFAULT_TTS_PROVIDERS,
    val selectedTTSProviderId: Uuid = DEFAULT_SYSTEM_TTS_ID,
    val defaultTTSPlaybackSpeed: Float = 1.0f,
    val asrProviders: List<ASRProviderSetting> = emptyList(),
    val selectedASRProviderId: Uuid? = null,
    // 提示词库（原模式注入）：酒馆格式的提示词条目，助手/会话按 id 选用
    val promptLibrary: List<@Serializable(with = PromptEntrySerializer::class) PromptEntry> = DEFAULT_PROMPT_LIBRARY,
    // 全局酒馆设置：世界书全局设置、全局变量、全局正则、允许名单
    val tavern: TavernSettings = TavernSettings(),
    val lorebooks: List<Lorebook> = emptyList(),
    val quickMessages: List<QuickMessage> = emptyList(),
    /** 批注时点一下就记下的常用意见，手机和网页共用。没改过时为 null，由界面按当前语言给出例子。 */
    val notePresets: List<QuickMessage>? = null,
    // 骰子库：列表顺序即优先级，助手/会话按 id 选用（规则同提示词库）
    val dice: List<Dice> = emptyList(),
    val webServerEnabled: Boolean = false,
    val webServerPort: Int = 8080,
    val webServerJwtEnabled: Boolean = false,
    val webServerAccessPassword: String = "",
    val webServerLocalhostOnly: Boolean = false,
    val webServerMdnsEnabled: Boolean = true,
    /** Off by default (intranet use): plain HTTP. On: TLS with the app's local CA. */
    val webServerHttpsEnabled: Boolean = false,
    val backupReminderConfig: BackupReminderConfig = BackupReminderConfig(),
    val ccDisguiseConfig: ClaudeCodeDisguiseConfig = ClaudeCodeDisguiseConfig(),
    // 全局缓存保活配置（claudelife）：默认关闭、270 秒、30 分钟
    val cacheKeepAliveConfig: CacheKeepAliveConfig = CacheKeepAliveConfig(),
    /** 工具调用并行执行（总开关、上限、逐工具覆盖）；独立于 toolOverrides。 */
    val toolExecution: ToolExecutionConfig = ToolExecutionConfig(),
    /** 推敲：候选数量、解释长度、三档提示词。 */
    val tuiqiao: TuiqiaoConfig = TuiqiaoConfig(),
    /** 再造：模型与推理参数、后文开关、默认类型、三种类型的提示词、最近用过的要求。 */
    val zaizao: ZaizaoConfig = ZaizaoConfig(),
    /** 去八股：模式、保护项、句式规则、词包开关、自定义规则、AI 精修。对哪个助手生效由助手上的开关决定。 */
    val qubagu: QubaguConfig = QubaguConfig(),
    /** 聊天框润色：模型、提示词、是否带对话上下文及条数。 */
    val promptPolish: PromptPolishConfig = PromptPolishConfig(),
    /** 各提供商的消费上限（提供商 id → 上限与状态）；没有条目 = 不限 */
    val providerSpendLimits: Map<Uuid, ProviderSpendLimit> = emptyMap(),
    /** 记忆库「做梦」（后台整理）：自动开关、触发时机、模型、步数与提示词。 */
    val memoryDream: MemoryDreamConfig = MemoryDreamConfig(),
    /** 上下文压缩：自动档位、触发 / 目标比例、保留条数、摘要模板与模型。会话可单独改档位和模板。 */
    val compression: CompressionConfig = CompressionConfig(),
    /** 用户添加的 ACP CLI（工作区 CLI 会话）。 */
    val customCliAgents: List<CustomCliAgentConfig> = emptyList(),
    /** 内置 CLI（agy、droid）的环境变量，例如 API Key；按 CLI 的 id 一项。 */
    val builtInCliEnvOverrides: List<CliEnvOverride> = emptyList(),
    /** 共享 CLI 运行环境：默认优先选已装 agy 的共享 Linux，再尝试本地工作区。null 表示关闭。 */
    val sharedCliWorkspaceId: String? = SHARED_CLI_WORKSPACE_AUTO,
    /** 全局默认的工作区 CLI 审批策略：新建或手动开启 CLI 会话时继承。 */
    val defaultCliPermissionMode: CliPermissionMode = CliPermissionMode.ASK,
    /** 每个 CLI 智能体的默认模型 / 模式 / 配置选项（按 agentId 一项，供新建 CLI 对话预填）。 */
    val cliAgentDefaults: List<CliAgentDefaultConfig> = emptyList(),
    /** 新开的 CLI 会话怎样拿到之前的聊天：开关和自定义引导语。 */
    val cliHistoryPrompt: CliHistoryPrompt = CliHistoryPrompt(),
    val sponsorAlertDismissedAt: Int = 0,
    @Transient internal val workspaceBindingOperations: Map<String, String> = emptyMap(),
    @Transient internal val agyAuthGeneration: String? = null,
) {
    // 备份暂存和最终安装都要读 settings.json，记录技能名已转换，避免再次添加 user:。
    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @kotlinx.serialization.EncodeDefault
    private val skillKeyVersion: Int = 1

    internal fun workspaceBinding(assistantId: Uuid): String = workspaceBindingIds[assistantId.toString()].orEmpty()
    internal fun workspaceBindingOperation(assistantId: Uuid): String? = workspaceBindingOperations[assistantId.toString()]

    companion object {
        const val SHARED_CLI_WORKSPACE_AUTO = "auto"

        // 构造一个用于初始化的settings, 但它不能用于保存，防止使用初始值存储
        fun dummy() = Settings(init = true)
    }
}

@Serializable
data class NetworkSetting(
    val userAgent: String = "",
    val proxyUrl: String = "",
    val proxyUsername: String = "",
    val proxyPassword: String = "",
    val enableAutoRetry: Boolean = true,
    val enableRateLimitRetry: Boolean = true,
    val enableModelHeartbeat: Boolean = true,
)

const val DEFAULT_TRANSLATE_TARGET_LANGUAGE = "zh-CN"

@Serializable
enum class ConversationSortOrder {
    @SerialName("update_time")
    UPDATE_TIME,

    @SerialName("create_time")
    CREATE_TIME,
}

@Serializable
enum class ChatFontFamily {
    @SerialName("default")
    DEFAULT,
    @SerialName("serif")
    SERIF,
    @SerialName("monospace")
    MONOSPACE,

    // Downloadable fonts (FontDownloadService); the system font until downloaded.
    @SerialName("harmonyos_sans_sc")
    HARMONYOS_SANS_SC,
    @SerialName("lxgw_wenkai_screen")
    LXGW_WENKAI_SCREEN,

    @SerialName("custom")
    CUSTOM,
}

@Serializable
enum class ChainOfThoughtStyle {
    CARD,
    TEXT,
}

enum class ChatScrollMode {
    FOLLOW_REPLY,
    PIN_MESSAGE,
    MANUAL;

    companion object {
        fun fromStorage(raw: String?): ChatScrollMode? = when (raw?.trim()?.uppercase()) {
            "FOLLOW_REPLY" -> FOLLOW_REPLY
            "PIN_MESSAGE" -> PIN_MESSAGE
            "MANUAL" -> MANUAL
            else -> null
        }
    }
}

@Serializable
data class DisplaySetting(
    val userAvatar: Avatar = Avatar.Dummy,
    val userNickname: String = "",
    val useAppIconStyleLoadingIndicator: Boolean = true,
    val showUserAvatar: Boolean = true,
    val showAssistantBubble: Boolean = false,
    val bubbleOpacity: Float = 1.0f,
    val showModelIcon: Boolean = true,
    val showModelName: Boolean = true,
    val showDateTimeInMessage: Boolean = false,
    val showTokenUsage: Boolean = true,
    val showThinkingContent: Boolean = true,
    val autoCloseThinking: Boolean = true,
    val chainOfThoughtStyle: ChainOfThoughtStyle = ChainOfThoughtStyle.CARD,
    // 超过 collapseLongUserMessageChars 字（至少 50）的用户消息折叠成几行，带展开按钮
    val collapseLongUserMessages: Boolean = false,
    val collapseLongUserMessageChars: Int = 500,
    val updateCheckDisabledUntilEpochMillis: Long = 0L,
    val autoCheckUpdate: Boolean = true,
    val showMessageJumper: Boolean = true,
    val messageJumperOnLeft: Boolean = false,
    val fontSizeRatio: Float = 1.0f,
    val chatFontWeight: Int = 400,
    val chatLineHeightRatio: Float = 1f,
    val chatParagraphSpacingRatio: Float = 1f,
    val chatLetterSpacingSp: Float = 0f,
    val renderChatMarkdown: Boolean = true,
    // Workspace Markdown source stays visible; changing semantic font sizes is opt-in.
    val workspaceMarkdownHeadingSizes: Boolean = false,
    // Workspace editor top toolbar: one scrolling row, or rows of workspaceEditorToolbarPerRow equal-width
    // buttons (the name is from when that meant two rows), and the button order by stable id
    // (WorkspaceEditorToolbarItem.id; empty = default order, missing ids appended).
    val workspaceEditorToolbarDoubleRow: Boolean = false,
    // Buttons per row in multi-row mode; clamped by WorkspaceEditorToolbar.
    val workspaceEditorToolbarPerRow: Int = 8,
    // The toolbar (with the find bar) below the text, next to the keyboard, instead of above it.
    val workspaceEditorToolbarAtBottom: Boolean = false,
    val workspaceEditorToolbarOrder: List<String> = emptyList(),
    // Buttons switched off in the order card (by stable id); hidden ones are not shown. A list of the
    // hidden rather than the shown, so buttons added later still appear.
    val workspaceEditorToolbarHidden: List<String> = emptyList(),
    // Toolbar row height by WorkspaceEditorToolbarSize.id ("standard" / "compact" / "mini"); unknown ids read as mini.
    val workspaceEditorToolbarSize: String = "mini",
    // Workspace editor: typing an opening symbol adds its closer and a fill box. One switch per editor, like
    // the typography: phone and desktop input methods differ (some close brackets themselves).
    val workspaceEditorAutoPair: Boolean = true,
    val webWorkspaceEditorAutoPair: Boolean = true,
    // Workspace reading mode: volume down / up turn to the next / previous page (off: they change the volume).
    val workspaceReaderVolumeKeys: Boolean = false,
    // Workspace reading mode: swipe/tap horizontally by page (false) or scroll continuously vertically (true).
    val workspaceReaderVerticalScroll: Boolean = false,
    // Workspace editor font/size/spacing: one for the App (sp), one for the Web (px).
    // Read them through appEditorTypography / webEditorTypography (clamped).
    val workspaceEditorTypography: EditorTypography = EditorTypography.APP_DEFAULT,
    val webWorkspaceEditorTypography: EditorTypography = EditorTypography.WEB_DEFAULT,
    val enableMessageGenerationHapticEffect: Boolean = false,
    val skipCropImage: Boolean = true,
    val imageSend: ImageSendSetting = ImageSendSetting(),
    val enableNotificationOnMessageGeneration: Boolean = false,
    val enableLiveUpdateNotification: Boolean = false,
    val codeBlockAutoWrap: Boolean = false,
    val codeBlockAutoCollapse: Boolean = false,
    val showLineNumbers: Boolean = false,
    val ttsOnlyReadQuoted: Boolean = false,
    val ttsOnlyReadOutsideBrackets: Boolean = false,
    val autoPlayTTSAfterGeneration: Boolean = false,
    // 语音模式：模型回复期间麦克风是否继续开着（关闭后一问一答）
    val voiceModeListenWhileReplying: Boolean = true,
    val pasteLongTextAsFile: Boolean = false,
    val pasteLongTextThreshold: Int = 1000,
    val sendOnEnter: Boolean = false,
    val enableAutoScroll: Boolean = true,
    val chatScrollMode: String? = null,
    val enableLatexRendering: Boolean = true,
    // 用主题色标出正文里引号括起来的文字（App 聊天消息）
    val enableQuoteHighlight: Boolean = false,
    val enableBlurEffect: Boolean = false,
    val chatFontFamily: ChatFontFamily = ChatFontFamily.DEFAULT,
    val chatCustomFontPath: String = "",
    val chatCustomFontName: String = "",
    val enableVolumeKeyScroll: Boolean = false,
    val volumeKeyScrollRatio: Float = 1.0f,
    // 抽屉会话列表的排序依据，只影响 App 抽屉；Web 与历史页仍按更新时间
    val conversationSortOrder: ConversationSortOrder = ConversationSortOrder.UPDATE_TIME,
) {
    fun resolvedChatScrollMode(): ChatScrollMode =
        ChatScrollMode.fromStorage(chatScrollMode)
            ?: if (enableAutoScroll) ChatScrollMode.FOLLOW_REPLY else ChatScrollMode.MANUAL

    fun withChatScrollMode(mode: ChatScrollMode): DisplaySetting = copy(
        chatScrollMode = mode.name,
        enableAutoScroll = mode == ChatScrollMode.FOLLOW_REPLY,
    )
}

@Serializable
data class WebDavConfig(
    val url: String = "",
    val username: String = "",
    val password: String = "",
    val path: String = "rikkihub_backups",
    val items: List<BackupItem> = listOf(
        BackupItem.DATABASE,
        BackupItem.FILES
    ),
) {
    @Serializable
    enum class BackupItem {
        DATABASE,
        FILES,
    }
}

@Serializable
enum class ScreenshotOcrMode(val storageValue: String) {
    @SerialName("vision_model")
    VISION_MODEL("vision_model"),

    @SerialName("offline_paddle")
    OFFLINE_PADDLE("offline_paddle");

    companion object {
        fun fromStorage(raw: String?): ScreenshotOcrMode =
            entries.firstOrNull { it.storageValue == raw || it.name == raw } ?: VISION_MODEL
    }
}

@Serializable
data class BackupReminderConfig(
    val enabled: Boolean = false,
    val intervalDays: Int = 7,
    val lastBackupTime: Long = 0L,
)

internal fun Model.cliModelIdentity(keepCapabilities: Boolean): Model {
    val clean = Model(
        id = id, modelId = modelId, displayName = displayName,
        inputModalities = if (keepCapabilities) inputModalities else listOf(me.rerere.ai.provider.Modality.TEXT),
        abilities = if (keepCapabilities) abilities else emptyList(),
        avatar = avatar,
    )
    return if (this == clean) this else clean
}

internal val ProviderSetting?.acceptsSavedSelection: Boolean
    get() = this is ProviderSetting.AntigravityCli || this?.enabled == true

fun Settings.chatEffort(assistant: Assistant = getCurrentAssistant()): String? =
    if (assistant.chatModelId == null) chatCliEffort else assistant.chatCliEffort

internal fun Settings.reconcileCliEfforts(old: Settings): Settings {
    fun retain(model: Uuid?, previous: Uuid?, effort: String?): String? {
        if (effort == null || model == previous) return effort
        val cli = providers.filterIsInstance<ProviderSetting.AntigravityCli>().firstOrNull() ?: return null
        val id = cli.models.find { it.id == model }?.modelId ?: return null
        val info = cli.catalog[id]
        if (cli.refreshError != null || info == null || info.efforts.isEmpty()) return effort
        return effort.takeIf { info.efforts.any { option -> option.id == effort } }
    }
    val loginChanged = builtInCliEnvOverrides.firstOrNull { it.id == CliAgent.AGY } !=
        old.builtInCliEnvOverrides.firstOrNull { it.id == CliAgent.AGY }
    val updated = copy(
        providers = if (!loginChanged) providers else providers.mapPreservingIdentity {
            if (it !is ProviderSetting.AntigravityCli || it.hostId == null) it
            else it.copy(sourceRevision = Uuid.random().toString())
        },
        chatCliEffort = retain(chatModelId, old.chatModelId, chatCliEffort),
        fastCliEffort = retain(fastModelId, old.fastModelId, fastCliEffort),
        titleCliEffort = retain(titleModelId, old.titleModelId, titleCliEffort),
        translateCliEffort = retain(translateModeId, old.translateModeId, translateCliEffort),
        translateVisionCliEffort = retain(translateVisionModelId, old.translateVisionModelId, translateVisionCliEffort),
        ocrCliEffort = retain(ocrModelId, old.ocrModelId, ocrCliEffort),
        assistants = if (assistants === old.assistants) assistants else assistants.mapPreservingIdentity { assistant ->
            val effort = retain(assistant.chatModelId, old.getAssistantById(assistant.id)?.chatModelId, assistant.chatCliEffort)
            if (effort == assistant.chatCliEffort) assistant else assistant.copy(chatCliEffort = effort)
        },
        tuiqiao = if (tuiqiao == old.tuiqiao) tuiqiao else tuiqiao.copy(
            defaultCliEffort = retain(tuiqiao.defaultModelId, old.tuiqiao.defaultModelId, tuiqiao.defaultCliEffort),
            roles = tuiqiao.roles.map { role ->
                role.copy(cliEffort = retain(role.modelId, old.tuiqiao.roles.find { it.id == role.id }?.modelId, role.cliEffort))
            },
        ),
        compression = compression.copy(cliEffort = retain(compression.modelId, old.compression.modelId, compression.cliEffort)),
        memoryDream = memoryDream.copy(cliEffort = retain(memoryDream.modelId, old.memoryDream.modelId, memoryDream.cliEffort)),
        zaizao = zaizao.copy(cliEffort = retain(zaizao.modelId, old.zaizao.modelId, zaizao.cliEffort)),
        promptPolish = promptPolish.copy(cliEffort = retain(promptPolish.modelId, old.promptPolish.modelId, promptPolish.cliEffort)),
        qubagu = qubagu.copy(refineCliEffort = retain(qubagu.refineModelId, old.qubagu.refineModelId, qubagu.refineCliEffort)),
    )
    return if (updated == this) this else updated
}

internal fun Settings.collectDedicatedAvatarPaths(): Set<String> = buildSet {
    providers.forEach { provider ->
        provider.avatar?.imagePathOrNull?.let(::add)
        provider.models.forEach { model ->
            model.avatar?.imagePathOrNull?.let(::add)
            model.providerOverwrite?.avatar?.imagePathOrNull?.let(::add)
        }
    }
}

fun Settings.isNotConfigured() = providers.all { it.models.isEmpty() }

/** Ordinary edits and recovery images may contain an older copy of an assistant's permissions. */
internal fun Settings.preservingAssistantCollaboration(current: Settings): Settings {
    if (assistants === current.assistants) return this
    val existing = current.assistants.associateBy { it.id }
    val merged = assistants.mapPreservingIdentity { assistant ->
        val latest = existing[assistant.id] ?: return@mapPreservingIdentity assistant
        val policy = if (assistant.workspaceId == latest.workspaceId) latest.subagents
            else latest.withWorkspace(assistant.workspaceId).subagents
        if (assistant.collaboration == latest.collaboration && assistant.subagents == policy &&
            assistant.defaultGenericSubagentEnabled == latest.defaultGenericSubagentEnabled
        ) assistant else assistant.copy(
            collaboration = latest.collaboration, subagents = policy,
            defaultGenericSubagentEnabled = latest.defaultGenericSubagentEnabled,
        )
    }
    return if (merged === assistants) this else copy(assistants = merged)
}

/** 把助手的聊天模型换成 [modelId]（App 内聊天页、悬浮面板和 Web 端换模型都是这个语义）。 */
fun Settings.withAssistantModel(
    assistantId: Uuid,
    modelId: Uuid,
    cliEffort: String? = getAssistantById(assistantId)?.takeIf { it.chatModelId == modelId }?.chatCliEffort,
): Settings = copy(
    assistants = assistants.map { if (it.id == assistantId) it.copy(chatModelId = modelId, chatCliEffort = cliEffort) else it },
)

fun Settings.findModelById(uuid: Uuid?, fallback: Uuid? = null): Model? {
    if (uuid == null && fallback == null) return null
    return uuid?.let { this.providers.findModelById(it) }
        ?: fallback?.let { this.providers.findModelById(it) }
}

fun List<ProviderSetting>.findModelById(uuid: Uuid): Model? {
    this.forEach { setting ->
        setting.models.forEach { model ->
            if (model.id == uuid) {
                return model
            }
        }
    }
    return null
}

fun Settings.getCurrentChatModel(): Model? {
    return findModelById(this.getCurrentAssistant().chatModelId ?: this.chatModelId)
}

internal fun Settings.withAssistantDefaults(): Settings {
    val legacyId = CreatorAssistantDefinition.ID
    val ordinary = if (assistants.any { it.id == legacyId }) assistants.filterNot { it.id == legacyId } else assistants
    val missing = DEFAULT_ASSISTANTS.filter { default ->
        default.id !in deletedAssistantIds && ordinary.none { it.id == default.id }
    }
    val available = when {
        missing.isNotEmpty() -> ordinary + missing.map { it.copy() }
        // 有的旧安装只剩固定助手，且已删除所有默认助手。新建普通助手，保留原删除记录。
        ordinary.isEmpty() -> listOf(Assistant())
        else -> ordinary
    }
    val selected = if (assistantId == legacyId || ordinary.isEmpty() && available.none { it.id == assistantId }) {
        available.first().id
    } else assistantId
    if (available === assistants && selected == assistantId && legacyId !in deletedAssistantIds) return this
    return copy(assistants = available, assistantId = selected, deletedAssistantIds = deletedAssistantIds - legacyId)
}

fun Settings.getCurrentAssistant(): Assistant =
    assistants.find { it.id == assistantId } ?: assistants.first()

fun Settings.getAssistantById(id: Uuid): Assistant? {
    return this.assistants.find { it.id == id }
}

fun Settings.getQuickMessagesOfAssistant(assistant: Assistant) =
    quickMessages.filter { it.id in assistant.quickMessageIds }

internal fun Settings.withQuickMessageEnabled(assistantId: Uuid, messageId: Uuid, enabled: Boolean): Settings =
    copy(assistants = assistants.map { assistant ->
        if (assistant.id != assistantId || (messageId in assistant.quickMessageIds) == enabled) assistant
        else assistant.copy(quickMessageIds = if (enabled) assistant.quickMessageIds + messageId else assistant.quickMessageIds - messageId)
    })

internal fun Settings.replaceQuickMessage(
    original: QuickMessage,
    owners: Set<Uuid>,
    replacement: QuickMessage?,
): Settings? {
    if (original !in quickMessages ||
        assistants.filter { original.id in it.quickMessageIds }.mapTo(mutableSetOf()) { it.id } != owners
    ) return null
    // SettingsStore also drops references to deleted messages during normalization.
    return copy(quickMessages = quickMessages.mapNotNull { if (it.id == original.id) replacement else it })
}

fun Settings.getSelectedTTSProvider(): TTSProviderSetting? {
    return selectedTTSProviderId?.let { id ->
        ttsProviders.find { it.id == id }
    } ?: ttsProviders.firstOrNull()
}

fun Settings.getSelectedASRProvider(): ASRProviderSetting? {
    return selectedASRProviderId?.let { id ->
        asrProviders.find { it.id == id }
    } ?: asrProviders.firstOrNull()
}

fun Model.findProvider(providers: List<ProviderSetting>, checkOverwrite: Boolean = true): ProviderSetting? {
    val provider = findModelProviderFromList(providers) ?: return null
    val providerOverwrite = this.providerOverwrite
    if (checkOverwrite && providerOverwrite != null && provider !is ProviderSetting.AntigravityCli &&
        providerOverwrite !is ProviderSetting.AntigravityCli
    ) {
        return providerOverwrite.copyProvider(models = emptyList(), avatar = null)
    }
    return provider
}

private fun Model.findModelProviderFromList(providers: List<ProviderSetting>): ProviderSetting? {
    providers.forEach { setting ->
        setting.models.forEach { model ->
            if (model.id == this.id) {
                return setting
            }
        }
    }
    return null
}

internal val DEFAULT_ASSISTANT_ID = Uuid.parse("0950e2dc-9bd5-4801-afa3-aa887aa36b4e")
internal val DEFAULT_ASSISTANTS = listOf(
    Assistant(
        id = DEFAULT_ASSISTANT_ID,
        name = "",
    ),
    Assistant(
        id = Uuid.parse("3d47790c-c415-4b90-9388-751128adb0a0"),
        name = "",
        promptPreset = AssistantPresets.withSystemPrompt("""
            You are a helpful assistant, called {{char}}, based on model {{model_name}}.

            ## Info
            - Date: {{cur_date}}
            - Locale: {{locale}}
            - Timezone: {{timezone}}
            - Device Info: {{device_info}}
            - System Version: {{system_version}}
            - User Nickname: {{user}}

            ## Hint
            - If the user does not specify a language, reply in the user's primary language.
            - Remember to use Markdown syntax for formatting, and use latex for mathematical expressions.
        """.trimIndent()),
    ),
)

val DEFAULT_SYSTEM_TTS_ID = Uuid.parse("026a01a2-c3a0-4fd5-8075-80e03bdef200")
private val DEFAULT_TTS_PROVIDERS = listOf(
    TTSProviderSetting.SystemTTS(
        id = DEFAULT_SYSTEM_TTS_ID,
        name = "",
    ),
)

internal val DEFAULT_ASSISTANTS_IDS = DEFAULT_ASSISTANTS.map { it.id }

val DEFAULT_PROMPT_LIBRARY: List<PromptEntry> = listOf(
    PromptEntry(
        identifier = "b87eaf16-f5cd-4ac1-9e4f-b11ae3a61d74",
        name = "Learning Mode",
        role = PromptRole.SYSTEM,
        content = LEARNING_MODE_PROMPT,
        systemPrompt = false,
        marker = false,
        injectionPosition = 0,
        injectionOrder = 0,
    ).withLibraryMeta(enabled = true, anchor = LibraryEntryMeta.AFTER_SYSTEM)
)

private val DEFAULT_PROVIDERS_BY_ID: Map<Uuid, ProviderSetting> = DEFAULT_PROVIDERS.associateBy { it.id }

internal fun backfillBuiltInProviderMeta(provider: ProviderSetting): ProviderSetting {
    val defaultProvider = DEFAULT_PROVIDERS_BY_ID[provider.id] ?: return provider
    var updated = if (provider.builtIn == defaultProvider.builtIn) {
        provider
    } else {
        provider.copyProvider(builtIn = defaultProvider.builtIn)
    }
    if (
        updated is ProviderSetting.OpenAI &&
        defaultProvider is ProviderSetting.OpenAI &&
        defaultProvider.quotaQuery != null &&
        updated.quotaQuery == null &&
        updated.balanceOption == me.rerere.ai.provider.BalanceOption()
    ) {
        updated = updated.copy(quotaQuery = defaultProvider.quotaQuery)
    }
    return updated
}

private inline fun <T, K> List<T>.distinctByPreservingIdentity(selector: (T) -> K): List<T> {
    if (size <= 1) return this
    val seen = HashSet<K>(size)
    for (element in this) {
        if (!seen.add(selector(element))) {
            return distinctBy(selector)
        }
    }
    return this
}

private inline fun <T> List<T>.mapPreservingIdentity(transform: (T) -> T): List<T> {
    if (isEmpty()) return this
    var copy: ArrayList<T>? = null
    for (i in indices) {
        val current = this[i]
        val mapped = transform(current)
        if (copy != null) {
            copy.add(mapped)
        } else if (mapped !== current) {
            copy = ArrayList<T>(size)
            for (j in 0 until i) copy.add(this[j])
            copy.add(mapped)
        }
    }
    return copy ?: this
}

private fun <T> Set<T>.retainAllPreservingIdentity(valid: Set<T>): Set<T> {
    if (isEmpty()) return this
    for (item in this) {
        if (item !in valid) {
            return filterTo(LinkedHashSet()) { it in valid }
        }
    }
    return this
}


