package me.rerere.rikkihub.data.ai.mcp

import android.content.Context
import androidx.core.net.toUri
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.serialization.kotlinx.json.json
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.oauth.CustomTabsOAuthAuthorizationLauncher
import me.rerere.oauth.OAuthHttpClient
import me.rerere.oauth.OAuthLoopbackCallbackServer
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.ai.util.withImageSend
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.files.saveUploadFromBytes
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.utils.JsonInstant
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

private const val MAX_MCP_IMAGE_DECODED_BYTES = 8L * 1024 * 1024

data class LiveMcpToolPolicy(
    val serverId: Uuid,
    val serverName: String,
    val tool: McpTool,
    val needsApproval: Boolean,
    val authorization: String,
)

internal fun Settings.mcpRecipient(serverId: Uuid, name: String): String {
    val address = mcpServers.firstOrNull { it.id == serverId }?.serverUrl?.toHttpUrlOrNull()
    val host = address?.let { "${it.host}:${it.port}" }
    val id = serverId.toString()
    val prefix = generateSequence(8) { it + 4 }.first { length ->
        mcpServers.none { it.id != serverId && it.id.toString().take(length) == id.take(length) }
    }
    return listOfNotNull(name, host, "#${id.take(prefix)}").joinToString(" · ")
}

internal fun LiveMcpToolPolicy.workAction(assistant: Uuid) = WorkLedger.ExternalAction(
    assistant, serverId, tool.name, CliPrompts.hash(authorization + "\u0000" + JsonInstant.encodeToString(tool)),
)

private val INVALID_MCP_WIRE_NAME_REGEX = Regex("[^A-Za-z0-9_-]")

// Keep existing provider-compatible names stable. Only disambiguate collisions or adapt unsupported names.
internal fun List<LiveMcpToolPolicy>.byWireName(): Map<String, LiveMcpToolPolicy> {
    val names = map { "mcp__${it.serverName}__${it.tool.name}" }
    val counts = names.groupingBy { it }.eachCount()
    return buildMap {
        this@byWireName.forEachIndexed { index, policy ->
            val raw = names[index]
            val name = if (counts[raw] == 1 && raw.length <= 64 && !INVALID_MCP_WIRE_NAME_REGEX.containsMatchIn(raw)) raw else {
                val base = raw.replace(INVALID_MCP_WIRE_NAME_REGEX, "_").take(49)
                var attempt = 0
                var alias: String
                do {
                    val key = "${policy.serverId}:${policy.tool.name}:${attempt++}"
                    alias = base + "_" + MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray()).toHexString(0, 7)
                } while (alias in counts || alias in this)
                alias
            }
            put(name, policy)
        }
    }
}

internal fun Settings.mcpAuthorization(serverId: Uuid, assistantId: Uuid?): String {
    val server = mcpRevisions["mcpGrant:$serverId"] ?: 0L
    val assistant = mcpRevisions["mcpBinding:$assistantId"] ?: 0L
    return "$readEpoch/$server/$assistant"
}

internal fun isOfferedMcpToolsSnapshotCurrent(
    currentSettings: Settings,
    capturedSettings: Settings,
    assistant: Assistant,
    capturedEntries: List<LiveMcpToolPolicy>,
): Boolean {
    if (currentSettings === capturedSettings) return true
    return currentSettings.offeredMcpTools(assistant) == capturedEntries
}

internal fun Settings.offeredMcpTools(assistant: Assistant): List<LiveMcpToolPolicy> {
    val bound = getAssistantById(assistant.id)?.mcpServers.orEmpty()
    return mcpServers
        .filter { it.commonOptions.enable && it.commonOptions.name.isNotBlank() &&
            it.id in assistant.mcpServers && it.id in bound }
        .flatMap { server ->
            val grant = mcpAuthorization(server.id, assistant.id)
            server.commonOptions.tools.filter { it.enable }.map { tool ->
                LiveMcpToolPolicy(server.id, server.commonOptions.name, tool, tool.needsApproval, grant)
            }
        }
}

data class McpStructuredImage(
    val mimeType: String,
    val bytes: ByteArray,
)

data class McpStructuredToolResult(
    val isError: Boolean,
    val texts: List<String> = emptyList(),
    val structuredContent: JsonElement? = null,
    val images: List<McpStructuredImage> = emptyList(),
    val warnings: List<String> = emptyList(),
)

/**
 * MCP 子系统的公共入口。
 *
 * 这里仅协调配置、OAuth、连接注册表与 UI 内容转换；单个服务器的连接状态机由
 * [McpSessionRegistry] 管理，OAuth 协议细节由 [McpOAuthCoordinator] 管理。
 */
class McpManager(
    private val settingsStore: SettingsStore,
    private val appScope: AppScope,
    private val filesManager: FilesManager,
    baseOkHttpClient: OkHttpClient? = null,
    hasActiveExternalWork: () -> Boolean = { false },
) {
    private val okHttpClient = baseOkHttpClient ?: OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.MINUTES)
        .writeTimeout(120, TimeUnit.SECONDS)
        .followSslRedirects(true)
        .followRedirects(true)
        .build()

    private val httpClient = HttpClient(OkHttp) {
        engine {
            preconfigured = okHttpClient
        }
        install(ContentNegotiation) {
            json(Json {
                isLenient = true
            })
        }
        install(SSE)
    }

    private val statusStore = McpStatusStore()
    private val oauthCallbackServer = OAuthLoopbackCallbackServer(
        port = MCP_OAUTH_CALLBACK_PORT,
        callbackPath = MCP_OAUTH_CALLBACK_PATH,
        redirectHost = "localhost",
    )
    private val oauthCoordinator = McpOAuthCoordinator(
        settingsStore = settingsStore,
        appScope = appScope,
        oauthClient = OAuthHttpClient(okHttpClient),
        discoveryClient = McpOAuthDiscoveryClient(okHttpClient),
        callbackServer = oauthCallbackServer,
        authorizationLauncher = CustomTabsOAuthAuthorizationLauncher,
        updateStatus = statusStore::update,
    )
    private val sessionRegistry = McpSessionRegistry(
        settingsStore = settingsStore,
        appScope = appScope,
        httpClient = httpClient,
        oauthCoordinator = oauthCoordinator,
        statusStore = statusStore,
        hasActiveExternalWork = hasActiveExternalWork,
    )

    init {
        appScope.launch {
            settingsStore.settingsFlow
                .map { settings -> settings.mcpServers }
                .distinctUntilChanged()
                .collect(sessionRegistry::reconcile)
        }
    }

    val syncingStatus: StateFlow<Map<Uuid, McpStatus>>
        get() = statusStore.status

    fun getClient(config: McpServerConfig): Client? = sessionRegistry.getClient(config.id)

    fun getStatus(config: McpServerConfig): Flow<McpStatus> = sessionRegistry.getStatus(config.id)

    fun getLiveTools(assistant: Assistant): List<LiveMcpToolPolicy> =
        settingsStore.settingsFlow.value.offeredMcpTools(assistant)

    internal fun captureLiveTools(assistant: Assistant): Pair<Settings, List<LiveMcpToolPolicy>> {
        val snapshot = settingsStore.settingsFlow.value
        return snapshot to snapshot.offeredMcpTools(assistant)
    }

    internal fun isLiveToolsSnapshotCurrent(
        capturedSettings: Settings,
        assistant: Assistant,
        capturedEntries: List<LiveMcpToolPolicy>,
    ): Boolean = isOfferedMcpToolsSnapshotCurrent(
        currentSettings = settingsStore.settingsFlow.value,
        capturedSettings = capturedSettings,
        assistant = assistant,
        capturedEntries = capturedEntries,
    )

    fun findLiveToolPolicy(
        serverId: Uuid,
        toolName: String,
        assistantId: Uuid?,
    ): LiveMcpToolPolicy? {
        val settings = settingsStore.settingsFlow.value
        val server = settings.mcpServers.firstOrNull { it.id == serverId } ?: return null
        if (!server.commonOptions.enable) return null
        if (assistantId != null) {
            val assistant = settings.getAssistantById(assistantId) ?: return null
            if (serverId !in assistant.mcpServers) return null
        }
        val tool = server.commonOptions.tools.firstOrNull { it.name == toolName && it.enable } ?: return null
        return LiveMcpToolPolicy(
            serverId = server.id,
            serverName = server.commonOptions.name,
            tool = tool,
            needsApproval = tool.needsApproval,
            authorization = settings.mcpAuthorization(serverId, assistantId),
        )
    }

    suspend fun callToolStructured(
        issued: LiveMcpToolPolicy,
        args: JsonObject,
        assistantId: Uuid?,
    ): McpStructuredToolResult {
        val serverId = issued.serverId
        val toolName = issued.tool.name
        val live = findLiveToolPolicy(serverId, toolName, assistantId)?.takeIf { it == issued }
            ?: return McpStructuredToolResult(
                isError = true,
                texts = listOf("MCP tool '$toolName' is currently disabled or unbound."),
            )
        val result = try {
            sessionRegistry.callTool(live.serverId, live.tool.name, args, assistantId, live.authorization)
        } catch (e: CancellationException) {
            throw e
        } catch (e: McpClientUnavailableException) {
            return McpStructuredToolResult(
                isError = true,
                texts = listOf("Failed to execute MCP tool: ${e.message ?: e.javaClass.name}"),
            )
        }
        val texts = ArrayList<String>()
        val images = ArrayList<McpStructuredImage>()
        val warnings = ArrayList<String>()
        for (content in result.content) {
            when (content) {
                is TextContent -> texts += content.text
                is ImageContent -> {
                    val estimatedBytes = estimateBase64DecodedBytes(content.data)
                    if (estimatedBytes > MAX_MCP_IMAGE_DECODED_BYTES) {
                        warnings += "Skipped oversized MCP image (${estimatedBytes / (1024 * 1024)} MiB > 8 MiB limit)."
                    } else {
                        val decoded = runCatching { Base64.decode(content.data.trim()) }.getOrNull()
                        if (decoded == null) {
                            warnings += "Skipped malformed Base64 MCP image."
                        } else if (decoded.size.toLong() > MAX_MCP_IMAGE_DECODED_BYTES) {
                            warnings += "Skipped oversized MCP image (${decoded.size / (1024 * 1024)} MiB > 8 MiB limit)."
                        } else {
                            images += McpStructuredImage(
                                mimeType = content.mimeType.ifBlank { "application/octet-stream" },
                                bytes = decoded,
                            )
                        }
                    }
                }
                else -> texts += JsonInstant.encodeToString(content)
            }
        }
        if (findLiveToolPolicy(serverId, toolName, assistantId) != live) {
            return McpStructuredToolResult(isError = true, texts = listOf(MCP_REVOKED_RESULT))
        }
        return McpStructuredToolResult(
            isError = result.isError == true,
            texts = texts,
            structuredContent = result.structuredContent,
            images = images,
            warnings = warnings,
        )
    }

    suspend fun callTool(
        assistantId: Uuid,
        issued: LiveMcpToolPolicy,
        args: JsonObject,
        receiveImage: suspend (ImageContent) -> UIMessagePart.Image = ::convertImageContentToFilePart,
    ): List<UIMessagePart> {
        if (findLiveToolPolicy(issued.serverId, issued.tool.name, assistantId) != issued) {
            return listOf(mcpFailure(MCP_STALE_GRANT))
        }
        val work = currentCoroutineContext()[WorkRun]
        if (work != null && !work.bindExternal(issued.workAction(assistantId), "${issued.serverName} · ${issued.tool.name}", args)) {
            return listOf(mcpFailure(MCP_STALE_GRANT))
        }
        if (work != null && findLiveToolPolicy(issued.serverId, issued.tool.name, assistantId) != issued) {
            return listOf(mcpFailure(MCP_STALE_GRANT))
        }
        val result = try {
            sessionRegistry.callTool(issued.serverId, issued.tool.name, args, assistantId, issued.authorization)
        } catch (e: CancellationException) {
            throw e
        } catch (e: McpClientUnavailableException) {
            return listOf(mcpFailure(e.message ?: e.javaClass.simpleName))
        }
        val parts = result.toMessageParts(receiveImage)
        return if (findLiveToolPolicy(issued.serverId, issued.tool.name, assistantId) == issued) parts
        else listOf(mcpFailure(MCP_REVOKED_RESULT))
    }

    internal suspend fun callBridgedTool(
        assistantId: Uuid,
        issued: LiveMcpToolPolicy,
        args: JsonObject,
    ): List<UIMessagePart> = callTool(assistantId, issued, args) { image ->
        // The receiver cannot resolve Android's private content URIs.
        UIMessagePart.Image("data:${image.mimeType};base64,${image.data.trim()}")
    }

    private fun estimateBase64DecodedBytes(raw: String): Long {
        val len = raw.length.toLong()
        return (len * 3L) / 4L
    }

    fun onAppForegroundChanged(inForeground: Boolean) {
        sessionRegistry.onAppForegroundChanged(inForeground)
    }

    suspend fun addClient(config: McpServerConfig) =
        sessionRegistry.addClient(config, isExplicitSync = true)

    suspend fun removeClient(config: McpServerConfig) = sessionRegistry.removeClient(config)

    suspend fun syncAll() = sessionRegistry.syncAll()

    fun startAuthorization(config: McpServerConfig, context: Context) {
        oauthCoordinator.startAuthorization(config, context)
    }

    fun cancelAuthorization(config: McpServerConfig) {
        oauthCoordinator.cancelAuthorization(config.id)
    }

    suspend fun clearAuthorization(config: McpServerConfig) {
        val freshConfig = oauthCoordinator.clearAuthorization(config)
        sessionRegistry.addClient(freshConfig, isExplicitSync = true)
    }

    private suspend fun convertImageContentToFilePart(image: ImageContent): UIMessagePart.Image {
        val bytes = Base64.decode(image.data)
        val extension = android.webkit.MimeTypeMap.getSingleton()
            .getExtensionFromMimeType(image.mimeType) ?: "bin"
        val entity = filesManager.saveUploadFromBytes(
            bytes = bytes,
            displayName = "mcp_image.$extension",
            mimeType = image.mimeType,
        )
        return UIMessagePart.Image(url = filesManager.getFile(entity).toUri().toString())
            .withImageSend(settingsStore.settingsFlow.value.displaySetting.imageSend)
    }
}

internal const val MCP_FAILURE = "rk_mcp_error"
internal const val MCP_STRUCTURE = "rk_mcp_structured"

private fun mcpFailure(detail: String) = UIMessagePart.Text(
    buildJsonObject { put("isError", true); put("error", detail) }.toString(),
    buildJsonObject { put(MCP_FAILURE, true) },
)

internal suspend fun CallToolResult.toMessageParts(
    receiveImage: suspend (ImageContent) -> UIMessagePart.Image,
): List<UIMessagePart> = buildList {
    if (isError == true) {
        val detail = content.filterIsInstance<TextContent>().joinToString("\n") { it.text }
        add(mcpFailure(detail.ifBlank { structuredContent?.toString() ?: "The MCP tool failed." }))
    }
    for (item in content) when (item) {
        is TextContent -> if (isError != true) add(UIMessagePart.Text(item.text))
        is ImageContent -> {
            if (item.data.length.toLong() * 3 / 4 > MAX_MCP_IMAGE_DECODED_BYTES + 2 ||
                !item.mimeType.startsWith("image/") || runCatching {
                    Base64.decode(item.data.trim()).size.toLong() !in 1..MAX_MCP_IMAGE_DECODED_BYTES
                }.getOrDefault(true)
            ) add(mcpFailure("Invalid or oversized MCP image."))
            else add(receiveImage(item))
        }
        else -> add(UIMessagePart.Text(JsonInstant.encodeToString(item)))
    }
    structuredContent?.let { data ->
        val text = data.toString()
        val meta = buildJsonObject { put(MCP_STRUCTURE, data) }
        val previous = indexOfFirst { it is UIMessagePart.Text && it.text == text }
        if (previous < 0) add(UIMessagePart.Text(text, meta)) else set(previous, UIMessagePart.Text(text, meta))
    }
}
