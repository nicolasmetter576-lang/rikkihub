package me.rerere.rikkihub.data.ai

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.UsageUpdate
import me.rerere.ai.provider.EmbeddingGenerationParams
import me.rerere.ai.provider.EmbeddingGenerationResult
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.WorkspaceToolIdentity
import me.rerere.ai.ui.WorkspaceToolMode
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolEnablement
import me.rerere.rikkihub.data.ai.tools.createWorkspaceToolSnapshot
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceRequestCapabilities
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceBindMount
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import okhttp3.OkHttpClient
import java.io.Closeable
import java.io.File
import java.lang.reflect.Proxy
import kotlin.uuid.Uuid

/**
 * 单元测试用 Context。mockable android.jar 里 ContextWrapper 构造器可用,
 * 其余方法全部抛 "not mocked"; 这里只补齐测试路径实际触碰的方法:
 * - filesDir: 子代理 run 日志目录 / 工具输出截断目录
 * - cacheDir: 搜索 key 轮询缓存兜底
 *
 * 注意 `Context.getString` 是 final, 不能覆写; 生成循环的文案经
 * `GenerationLoop.statusStrings` 注入, 不走 Context。
 */
internal class FakeContext(
    private val filesDirOverride: File,
) : ContextWrapper(null) {
    override fun getFilesDir(): File = filesDirOverride
    override fun getCacheDir(): File = filesDirOverride
    override fun getNoBackupFilesDir(): File = filesDirOverride
}

/** 一次 provider 生成尝试的脚本: 正常发出 chunks 后以 [errorAfter] 异常收场(可空)。 */
internal data class ScriptedAttempt(
    val chunks: List<StreamChunk>,
    val errorAfter: Throwable? = null,
)

/** 顺序消费脚本的重放型 Provider, 模拟真实流式/非流式响应与网络故障。 */
internal class ScriptedProvider(
    private val attempts: ArrayDeque<ScriptedAttempt>,
    private val results: ArrayDeque<TextGenerationResult> = ArrayDeque(),
) : Provider<ProviderSetting> {
    val streamAttempts = mutableListOf<List<StreamChunk>>()
    val streamParams = mutableListOf<TextGenerationParams>()
    val streamMessages = mutableListOf<List<UIMessage>>()
    val generateParams = mutableListOf<TextGenerationParams>()
    val generateMessages = mutableListOf<List<UIMessage>>()
    var generateCalls = 0
        private set

    override suspend fun listModels(providerSetting: ProviderSetting): List<Model> = emptyList()

    override suspend fun generateText(
        providerSetting: ProviderSetting,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        generateCalls += 1
        generateParams += params
        generateMessages += messages
        return results.removeFirstOrNull()
            ?: error("ScriptedProvider: no scripted generateText result left")
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = flow {
        val attempt = attempts.removeFirstOrNull()
            ?: error("ScriptedProvider: no scripted stream attempt left")
        streamAttempts += attempt.chunks
        streamParams += params
        streamMessages += messages
        attempt.chunks.forEach { emit(it) }
        attempt.errorAfter?.let { throw it }
    }

    override suspend fun generateEmbedding(
        providerSetting: ProviderSetting,
        params: EmbeddingGenerationParams,
    ): EmbeddingGenerationResult = error("not used in tests")
}

internal fun testChatModel(): Model = Model(
    modelId = "scripted-chat",
    abilities = listOf(ModelAbility.TOOL),
)

internal fun testProviderSetting(model: Model): ProviderSetting.OpenAI = ProviderSetting.OpenAI(
    apiKey = "test",
    baseUrl = "http://localhost",
    models = listOf(model),
)

internal fun testSettings(model: Model): Settings = Settings(
    providers = listOf(testProviderSetting(model)),
)

internal fun testGenerationLoop(
    provider: Provider<ProviderSetting>,
    context: FakeContext,
): GenerationLoop = GenerationLoop(
    context = context,
    providerManager = ProviderManager(OkHttpClient(), context.cacheDir, context.filesDir).apply {
        registerProvider("openai", provider)
    },
    json = JsonInstant,
).apply {
    // Android Resources 在 JVM 单测不可用; 用确定性桩返回可断言文案
    statusStrings = StatusStringResolver { resId, args ->
        "status:$resId" + if (args.isNotEmpty()) ":" + args.joinToString(",") else ""
    }
}

// Fixture shorthand: a default total=0 means the test did not supply an upstream total.
// Explicit-zero and partial-field tests construct UsageUpdate directly instead.
private fun TokenUsage.fixtureUpdate() = UsageUpdate(
    promptTokens = promptTokens,
    completionTokens = completionTokens,
    cachedTokens = cachedTokens,
    totalTokens = totalTokens.takeIf { it > 0 },
)

/** 一轮工具调用步的脚本: toolCallStart -> 完整 input delta -> end -> usage -> finish */
internal fun toolStepScript(
    toolCallId: String,
    toolName: String,
    inputJson: String = "{}",
    usage: me.rerere.ai.core.TokenUsage? = null,
    finishReason: String = "tool_calls",
): ScriptedAttempt = ScriptedAttempt(
    buildList {
        add(StreamChunk.ToolCallStart(id = toolCallId, toolName = toolName))
        add(StreamChunk.ToolCallDelta(id = toolCallId, inputDelta = inputJson))
        add(StreamChunk.ToolCallEnd(id = toolCallId))
        if (usage != null) add(StreamChunk.Usage(usage.fixtureUpdate()))
        add(StreamChunk.Finish(finishReason = finishReason))
    }
)

/** 一轮纯文本步的脚本 */
internal fun textStepScript(
    text: String,
    id: String = "txt",
    usage: me.rerere.ai.core.TokenUsage? = null,
    finishReason: String = "stop",
): ScriptedAttempt = ScriptedAttempt(
    buildList {
        add(StreamChunk.TextStart(id = id))
        add(StreamChunk.TextDelta(id = id, text = text))
        add(StreamChunk.TextEnd(id = id))
        if (usage != null) add(StreamChunk.Usage(usage.fixtureUpdate()))
        add(StreamChunk.Finish(finishReason = finishReason))
    }
)

internal fun testWorkspaceIdentity(stableId: String = BuiltinToolIds.WORKSPACE_READ_FILE) =
    WorkspaceToolIdentity(
        workspaceId = "ws-1",
        stableId = stableId,
        implementationId = stableId,
        mode = WorkspaceToolMode.NORMAL,
    )

/** 回显参数的最小工具 (非写路径, 不产 edited_paths) */
internal fun echoTool(name: String = "echo_tool"): Tool = Tool(
    name = name,
    description = "echo input",
    parameters = { InputSchema.Obj(properties = JsonObject(emptyMap()), required = null) },
    execute = { args: JsonElement ->
        listOf(UIMessagePart.Text("""{"ok":true,"input":${args}}"""))
    },
)

/**
 * 写文件工具: 参数 {"path": "<abs path>", "content": "<text>"}, 实际落盘并回显大小。
 * 用于断言真实副作用链 (decoder/handler → loop dispatch → 文件内容)。
 */
internal fun fileWritingTool(name: String = "workspace_write_file"): Tool = Tool(
    name = name,
    description = "write a text file",
    parameters = { InputSchema.Obj(properties = JsonObject(emptyMap()), required = null) },
    execute = { args: JsonElement ->
        val obj = args.jsonObject
        val path = obj["path"]!!.jsonPrimitive.content
        val content = obj["content"]!!.jsonPrimitive.content
        val file = File(path).apply { parentFile?.mkdirs() }
        file.writeText(content)
        listOf(UIMessagePart.Text("""{"ok":true,"written":${file.length()}}"""))
    },
)

internal fun testAssistant(streamOutput: Boolean = true): Assistant = Assistant(streamOutput = streamOutput)

internal class WorkspaceToolFixture(val appFiles: File, enabledTool: String) : Closeable {
    val outputsDir = File(appFiles, FileFolders.TOOL_OUTPUTS).apply { mkdirs() }
    private val workspace = WorkspaceEntity(
        id = "w", name = "test", root = "w", shellStatus = WorkspaceShellStatus.READY.name,
        createdAt = 0, updatedAt = 0, exposeUpload = false, exposeSkills = false,
        toolEnablement = WorkspaceToolEnablement.validatedJson(
            WorkspaceToolEnablement.normalIds.associateWith { it == enabledTool },
        ),
    )
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val manager = WorkspaceManager(
        File(appFiles, "workspaces"),
        bindMounts = listOf(WorkspaceBindMount(outputsDir, WorkspaceRequestCapabilities.TOOL_OUTPUTS_GUEST_PATH)),
    ).apply { ensureWorkspace(workspace.root) }
    val workspaceFiles = manager.filesDir(workspace.root)

    private val dao = Proxy.newProxyInstance(
        WorkspaceDAO::class.java.classLoader, arrayOf(WorkspaceDAO::class.java),
    ) { _, method, args ->
        check(method.name == "getById") { "Unexpected DAO call: ${method.name}" }
        workspace.takeIf { args?.firstOrNull() == it.id }
    } as WorkspaceDAO
    private val settings = SettingsStore.forTesting(
        PreferenceDataStoreFactory.create(scope = scope) { File(appFiles, "settings.preferences_pb") },
        MutationRuntime(File(appFiles, "mutation"), File(appFiles, "restore.marker")),
        scope,
    )
    private val repository = WorkspaceRepository(
        dao, LocalWorkspaceBackend(manager, RootfsInstaller(manager), File(appFiles, "native"), null), settings,
    )

    suspend fun snapshot(
        overrides: Map<String, me.rerere.rikkihub.data.ai.tools.ToolOverride> = emptyMap(),
        filesScope: String? = null,
    ) = createWorkspaceToolSnapshot(
        workspace = workspace,
        overrides = overrides,
        filesScope = filesScope,
        workspaceRepository = repository,
        loadWorkspace = repository::getById,
        exposedTargets = repository.executionMountTargets(workspace.id),
    )

    override fun close() = scope.cancel()
}

internal fun ScriptedProvider.sentToolText(toolCallId: String): String = streamMessages.last()
    .flatMap { it.getTools() }
    .single { it.toolCallId == toolCallId }
    .output.filterIsInstance<UIMessagePart.Text>().single().text
