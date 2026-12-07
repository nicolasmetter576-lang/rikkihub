package me.rerere.rikkihub.data.ai.mcp

import android.content.Context
import androidx.core.net.toUri
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.sse.SSE
import io.ktor.serialization.kotlinx.json.json
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.ui.UIMessagePart
import me.rerere.oauth.CustomTabsOAuthAuthorizationLauncher
import me.rerere.oauth.OAuthHttpClient
import me.rerere.oauth.OAuthLoopbackCallbackServer
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.getAssistantById
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.files.saveUploadFromBytes
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.utils.JsonInstant
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

private const val MAX_MCP_IMAGE_DECODED_BYTES = 8L * 1024 * 1024

data class LiveMcpToolPolicy(
    val serverId: Uuid,
    val serverName: String,
    val tool: McpTool,
    val needsApproval: Boolean,
)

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

    fun getAllAvailableTools(assistant: Assistant): List<Triple<Uuid, String, McpTool>> {
        val settings = settingsStore.settingsFlow.value
        return settings.mcpServers
            .filter { it.commonOptions.enable && it.id in assistant.mcpServers }
            .flatMap { server ->
                server.commonOptions.tools
                    .filter { tool -> tool.enable }
                    .map { tool -> Triple(server.id, server.commonOptions.name, tool) }
            }
    }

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
        )
    }

    suspend fun callToolStructured(
        serverId: Uuid,
        toolName: String,
        args: JsonObject,
        assistantId: Uuid? = null,
    ): McpStructuredToolResult {
        val live = findLiveToolPolicy(serverId, toolName, assistantId)
            ?: return McpStructuredToolResult(
                isError = true,
                texts = listOf("MCP tool '$toolName' is currently disabled or unbound."),
            )
        val result = try {
            sessionRegistry.callTool(live.serverId, live.tool.name, args)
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
        return McpStructuredToolResult(
            isError = result.isError == true,
            texts = texts,
            structuredContent = result.structuredContent,
            images = images,
            warnings = warnings,
        )
    }

    suspend fun callTool(serverId: Uuid, toolName: String, args: JsonObject): List<UIMessagePart> {
        val result = try {
            sessionRegistry.callTool(serverId, toolName, args)
        } catch (e: CancellationException) {
            throw e
        } catch (e: McpClientUnavailableException) {
            return listOf(UIMessagePart.Text("Failed to execute MCP tool: ${e.message ?: e.javaClass.name}"))
        }
        return result.content.map { content ->
            when (content) {
                is TextContent -> UIMessagePart.Text(content.text)
                is ImageContent -> convertImageContentToFilePart(content)
                else -> UIMessagePart.Text(JsonInstant.encodeToString(content))
            }
        }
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
    }
}
