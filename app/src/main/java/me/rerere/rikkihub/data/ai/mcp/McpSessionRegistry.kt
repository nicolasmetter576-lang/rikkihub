package me.rerere.rikkihub.data.ai.mcp

import android.util.Log
import io.ktor.client.HttpClient
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.util.StringValues
import io.modelcontextprotocol.kotlin.sdk.client.Client
import io.modelcontextprotocol.kotlin.sdk.client.SseClientTransport
import io.modelcontextprotocol.kotlin.sdk.client.StreamableHttpClientTransport
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.RequestOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequest
import io.modelcontextprotocol.kotlin.sdk.types.CallToolRequestParams
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.McpException
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import me.rerere.rikkihub.data.ai.tools.isParallel
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.service.WorkCoordinator
import me.rerere.rikkihub.service.WorkRun
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

private const val TAG = "McpSessionRegistry"
private const val MAX_RECONNECT_ATTEMPTS = 5
private const val BASE_RECONNECT_DELAY_MS = 1000L
private const val MAX_RECONNECT_DELAY_MS = 30000L
internal const val MCP_BACKGROUND_IDLE_SUSPEND_MS = 60_000L
internal const val MCP_BACKGROUND_BUSY_RECHECK_MS = 30_000L

/** 单个 MCP Server 的全部运行时状态。 */
private class McpSession(initialConfig: McpServerConfig) {
    @Volatile
    var config: McpServerConfig = initialConfig

    @Volatile
    var client: Client? = null

    @Volatile
    var connectedConfig: McpServerConfig? = null

    val lifecycleMutex = Mutex()
    var reconnectJob: Job? = null
    var reconnectAttempt: Int = 0
}

private sealed interface ConnectResult {
    data object Success : ConnectResult
    data object Stale : ConnectResult
    data object NeedsAuthorization : ConnectResult
    data object Failed : ConnectResult
}

internal const val MCP_STALE_GRANT = "MCP authorization changed. No call was made."
internal const val MCP_REVOKED_RESULT = "MCP authorization changed after dispatch. Result withheld. Verify any changes before retrying."
internal class McpClientUnavailableException(message: String) : IllegalStateException(message)

internal class McpStatusStore {
    private val _status = MutableStateFlow<Map<Uuid, McpStatus>>(emptyMap())
    val status: StateFlow<Map<Uuid, McpStatus>> = _status.asStateFlow()

    fun get(configId: Uuid): Flow<McpStatus> =
        status.map { it[configId] ?: McpStatus.Idle }.distinctUntilChanged()

    fun update(configId: Uuid, status: McpStatus) {
        _status.update { current -> current + (configId to status) }
    }

    fun remove(configId: Uuid) {
        _status.update { current -> current - configId }
    }
}

/**
 * MCP 连接运行时注册表。
 *
 * 每个 serverId 对应一个 [McpSession]，该 Session 的连接、同步、关闭和重连通过同一把 Mutex 串行执行。
 * Client 只有在 connect 与首次工具同步都成功后才对外可见。
 */
internal class McpSessionRegistry(
    private val settingsStore: SettingsStore,
    private val appScope: CoroutineScope,
    private val httpClient: HttpClient,
    private val oauthCoordinator: McpOAuthCoordinator,
    private val statusStore: McpStatusStore,
    private val hasActiveExternalWork: () -> Boolean = { false },
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val transportFactory: ((McpServerConfig) -> AbstractTransport)? = null,
) {
    private val sessions = ConcurrentHashMap<Uuid, McpSession>()
    private val activeToolCalls = AtomicInteger(0)
    private val writers = mutableMapOf<String, LinkedHashSet<CompletableDeferred<Unit>>>()
    private val suspendScheduleLock = Any()

    @Volatile
    private var inForeground: Boolean = true

    @Volatile
    private var backgroundSuspended: Boolean = false

    private var backgroundSuspendJob: Job? = null

    private fun hasActiveWork(): Boolean =
        oauthCoordinator.hasPendingAuthorization() || hasActiveExternalWork()

    fun getClient(configId: Uuid): Client? = sessions[configId]?.client

    fun getStatus(configId: Uuid): Flow<McpStatus> = statusStore.get(configId)

    fun onAppForegroundChanged(inForeground: Boolean) {
        val shouldResume: Boolean
        synchronized(suspendScheduleLock) {
            this.inForeground = inForeground
            backgroundSuspendJob?.cancel()
            backgroundSuspendJob = null
            if (inForeground) {
                shouldResume = backgroundSuspended
                backgroundSuspended = false
            } else {
                shouldResume = false
                scheduleBackgroundSuspendLocked()
            }
        }
        if (shouldResume) {
            resumeSuspendedSessions()
        }
    }

    private fun scheduleBackgroundSuspendLocked() {
        backgroundSuspendJob?.cancel()
        backgroundSuspendJob = appScope.launch {
            delay(MCP_BACKGROUND_IDLE_SUSPEND_MS)
            while (!inForeground) {
                if (activeToolCalls.get() == 0 && !hasActiveWork()) {
                    suspendIdleSessions()
                    if (sessions.values.all { it.client == null }) {
                        break
                    }
                }
                delay(MCP_BACKGROUND_BUSY_RECHECK_MS)
            }
        }
    }

    private suspend fun suspendIdleSessions() {
        // 复查与置位放在同一把锁里：回到前台（onAppForegroundChanged）或工具调用开始（callTool）
        // 不会插在两者之间，把前台留在挂起态，或让刚开始的调用拿到即将被关的客户端。
        synchronized(suspendScheduleLock) {
            if (inForeground || activeToolCalls.get() > 0 || hasActiveWork()) return
            backgroundSuspended = true
        }
        val snapshot = sessions.values.toList()
        withContext(ioDispatcher) {
            coroutineScope {
                snapshot.forEach { session -> launch { suspendSession(session) } }
            }
        }
    }

    /**
     * Closes [session]'s connection if the registry is still background-suspended and idle; false when
     * it left the session alone (back in the foreground, a tool call or other work started, or the
     * session was replaced).
     */
    private suspend fun suspendSession(session: McpSession): Boolean = withContext(ioDispatcher) {
        session.lifecycleMutex.withLock {
            if (sessions[session.config.id] !== session) return@withLock false
            // 摘下客户端之后再回到前台的，resumeSuspendedSessions 能看到 client == null 并重连
            val sdkClient = synchronized(suspendScheduleLock) {
                if (inForeground || !backgroundSuspended || activeToolCalls.get() > 0 || hasActiveWork()) {
                    return@withLock false
                }
                session.reconnectJob?.cancel()
                session.reconnectJob = null
                session.reconnectAttempt = 0
                session.client.also {
                    session.client = null
                    session.connectedConfig = null
                }
            }
            // 已经摘下就要关完：回到前台会取消挂起任务，关到一半会漏掉连接
            sdkClient?.let { withContext(NonCancellable) { closeClient(it, session.config.commonOptions.name) } }
            if (statusStore.status.value[session.config.id] != McpStatus.NeedsAuthorization) {
                statusStore.update(session.config.id, McpStatus.Idle)
            }
            true
        }
    }

    private fun resumeSuspendedSessions() {
        sessions.values.toList().forEach { session ->
            if (session.client == null &&
                statusStore.status.value[session.config.id] != McpStatus.NeedsAuthorization
            ) {
                appScope.launch { addClient(session.config, isExplicitSync = false) }
            }
        }
    }

    fun reconcile(configs: List<McpServerConfig>) {
        val activeConfigs = configs
            .filter { it.commonOptions.enable && it.commonOptions.name.isNotBlank() }
            .associateBy { it.id }

        (sessions.keys - activeConfigs.keys).forEach { configId ->
            val detached = sessions.remove(configId) ?: return@forEach
            oauthCoordinator.forget(configId)
            statusStore.remove(configId)
            appScope.launch { closeSession(detached) }
        }

        activeConfigs.values.forEach { newConfig ->
            val existing = sessions[newConfig.id]
            if (existing == null) {
                val session = McpSession(newConfig)
                if (sessions.putIfAbsent(newConfig.id, session) == null) {
                    if (backgroundSuspended) {
                        statusStore.update(newConfig.id, McpStatus.Idle)
                    } else {
                        appScope.launch { addClient(newConfig, isExplicitSync = false) }
                    }
                }
                return@forEach
            }

            val mustReconnect = !hasSameConnectionParameters(existing.config, newConfig)
            existing.config = newConfig
            if (mustReconnect) {
                // 挂起期间有工具调用在跑（按需唤醒、刷新了令牌）时照前台处理，不能关掉它刚建的连接
                if (backgroundSuspended && activeToolCalls.get() == 0) {
                    appScope.launch {
                        // 排队期间回到前台或开始了工具调用：照前台按新配置核对连接（恢复扫描会跳过非空的旧客户端）
                        if (!suspendSession(existing) && sessions[newConfig.id] === existing) {
                            addClient(newConfig, isExplicitSync = false)
                        }
                    }
                } else {
                    appScope.launch { addClient(newConfig, isExplicitSync = false) }
                }
            }
        }
    }

    /** MCP has no general write-path contract. Use the actual endpoint across aliases and reconnects. */
    private suspend fun exclusiveCall(config: McpServerConfig, send: suspend () -> CallToolResult): CallToolResult {
        val endpoint = McpOAuthDiscoveryClient.canonicalResource(config.serverUrl).ifBlank { config.id.toString() }
        val key = CliPrompts.hash(endpoint)
        val ticket = CompletableDeferred<Unit>()
        val first = synchronized(writers) {
            val queue = writers.getOrPut(key) { linkedSetOf() }
            queue.add(ticket)
            queue.first() === ticket
        }
        try {
            if (!first) {
                val slot = currentCoroutineContext()[WorkCoordinator.Slot]
                if (slot == null) ticket.await() else slot.awaitDecision("write") { ticket.await() }
            }
            return send()
        } finally {
            val next = synchronized(writers) {
                val queue = writers.getValue(key)
                val head = queue.first() === ticket
                queue.remove(ticket)
                if (queue.isEmpty()) writers.remove(key)
                if (head) queue.firstOrNull() else null
            }
            next?.complete(Unit)
        }
    }

    suspend fun callTool(
        serverId: Uuid,
        toolName: String,
        args: JsonObject,
        assistantId: Uuid? = null,
        authorization: String? = null,
    ): CallToolResult {
        synchronized(suspendScheduleLock) { activeToolCalls.incrementAndGet() }
        try {
            val session = sessions[serverId]
                ?: throw McpClientUnavailableException("No MCP session for server $serverId")
            val freshConfig = oauthCoordinator.ensureFreshToken(session.config)
            if (!hasSameConnectionParameters(session.connectedConfig, freshConfig)) {
                session.config = freshConfig
                addClient(freshConfig, isExplicitSync = false)
            }

            val sdkClient = session.client
                ?: throw McpClientUnavailableException("MCP client $serverId is not connected")
            val config = session.connectedConfig ?: session.config
            val snapshot = settingsStore.settingsFlow.value
            val issued = authorization ?: snapshot.mcpAuthorization(serverId, assistantId)
            val tool = snapshot.mcpServers.singleOrNull { it.id == serverId }?.commonOptions?.tools?.firstOrNull { it.name == toolName }
            fun authorized(): Boolean {
                val settings = settingsStore.settingsFlow.value
                val server = settings.mcpServers.singleOrNull { it.id == serverId } ?: return false
                return server.commonOptions.enable && tool?.enable != false &&
                    server.commonOptions.tools.firstOrNull { it.name == toolName } == tool &&
                    settings.mcpAuthorization(serverId, assistantId) == issued &&
                    hasSameConnectionParameters(server, config) && sessions[serverId] === session && session.client === sdkClient
            }
            if (!authorized()) throw McpClientUnavailableException(MCP_STALE_GRANT)
            val context = currentCoroutineContext()
            val work = context[WorkRun]
            suspend fun send(): CallToolResult {
                if (work?.approvalCurrent() == false) throw McpClientUnavailableException(MCP_STALE_GRANT)
                currentCoroutineContext().ensureActive()
                if (!authorized()) throw McpClientUnavailableException(MCP_STALE_GRANT)
                Log.i(TAG, "Calling tool $toolName on $serverId (${config.commonOptions.name})")
                return try {
                    sdkClient.callTool(
                        request = CallToolRequest(
                            params = CallToolRequestParams(name = toolName, arguments = args),
                        ),
                        options = RequestOptions(timeout = 120.seconds),
                    ).also {
                        if (!authorized()) throw McpClientUnavailableException(MCP_REVOKED_RESULT)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (!authorized()) throw McpClientUnavailableException(MCP_REVOKED_RESULT)
                    if (e is java.net.SocketTimeoutException || e is McpException &&
                        e.code in setOf(RPCError.ErrorCode.REQUEST_TIMEOUT, RPCError.ErrorCode.CONNECTION_CLOSED)
                    ) {
                        throw McpClientUnavailableException("MCP transport ended without a receipt. Outcome unknown. Verify before retrying.")
                    }
                    if (oauthCoordinator.needsAuthorization(config, e)) {
                        statusStore.update(config.id, McpStatus.NeedsAuthorization)
                    }
                    throw e
                }
            }
            suspend fun dispatch() = if (tool?.isParallel == true) send() else exclusiveCall(config, ::send)
            val slot = context[WorkCoordinator.Slot]
            return if (slot == null || work?.slot === slot) dispatch() else slot.branch { dispatch() }
        } finally {
            if (activeToolCalls.decrementAndGet() == 0 && !inForeground) {
                synchronized(suspendScheduleLock) {
                    if (!inForeground && backgroundSuspendJob?.isActive != true) {
                        scheduleBackgroundSuspendLocked()
                    }
                }
            }
        }
    }

    suspend fun addClient(configInput: McpServerConfig, isExplicitSync: Boolean = false) {
        // SettingsStore 是配置真源。旧任务排队后可能晚于新配置执行，不能再写回旧快照。
        val storedConfig = settingsStore.settingsFlow.value.mcpServers.find { it.id == configInput.id }
        if (storedConfig == null) {
            removeClient(configInput)
            return
        }
        val storedOauth = storedConfig.commonOptions.oauth
        val inputOauth = configInput.commonOptions.oauth
        val desiredConfig = if (
            storedOauth?.enabled == true &&
            inputOauth?.enabled == true &&
            inputOauth.expiresAt > storedOauth.expiresAt
        ) {
            storedConfig.clone(
                commonOptions = storedConfig.commonOptions.copy(oauth = inputOauth)
            )
        } else {
            storedConfig
        }
        if (!desiredConfig.commonOptions.enable || desiredConfig.commonOptions.name.isBlank()) {
            removeClient(desiredConfig)
            return
        }

        val session = sessions.computeIfAbsent(desiredConfig.id) { McpSession(desiredConfig) }
        session.config = desiredConfig
        connectSession(
            session = session,
            requestedConfig = desiredConfig,
            cancelPendingReconnect = true,
            forceReconnect = false,
            isExplicitSync = isExplicitSync,
        )
    }

    suspend fun removeClient(config: McpServerConfig) {
        val session = sessions.remove(config.id)
        oauthCoordinator.forget(config.id)
        if (session != null) closeSession(session)
        statusStore.remove(config.id)
    }

    suspend fun syncAll() {
        sessions.values.toList().forEach { session -> syncSession(session) }
    }

    private suspend fun connectSession(
        session: McpSession,
        requestedConfig: McpServerConfig,
        cancelPendingReconnect: Boolean,
        forceReconnect: Boolean,
        isExplicitSync: Boolean = false,
    ): ConnectResult = withContext(ioDispatcher) {
        session.lifecycleMutex.withLock {
            if (sessions[requestedConfig.id] !== session) return@withLock ConnectResult.Stale
            if (!hasSameConnectionParameters(session.config, requestedConfig)) {
                return@withLock ConnectResult.Stale
            }
            if (backgroundSuspended && activeToolCalls.get() == 0 && !isExplicitSync) {
                if (session.client == null &&
                    statusStore.status.value[requestedConfig.id] != McpStatus.NeedsAuthorization
                ) {
                    statusStore.update(requestedConfig.id, McpStatus.Idle)
                }
                return@withLock ConnectResult.Stale
            }

            if (cancelPendingReconnect) {
                session.reconnectJob?.cancel()
                session.reconnectJob = null
                session.reconnectAttempt = 0
            }

            val config = oauthCoordinator.ensureFreshToken(session.config)
            session.config = config
            if (!forceReconnect &&
                session.client != null &&
                hasSameConnectionParameters(session.connectedConfig, config)
            ) {
                return@withLock ConnectResult.Success
            }

            statusStore.update(config.id, McpStatus.Connecting)
            val oldClient = session.client
            session.client = null
            session.connectedConfig = null
            oldClient?.let { closeClient(it, config.commonOptions.name) }

            val sdkClient = createSdkClient(config)
            val transport = createTransport(config)
            installTransportCallbacks(config, sdkClient, transport)

            try {
                sdkClient.connect(transport)
                val syncedConfig = syncTools(session, sdkClient, config)
                if (sessions[config.id] !== session ||
                    !hasSameConnectionParameters(config, syncedConfig)
                ) {
                    closeClient(sdkClient, config.commonOptions.name)
                    return@withLock ConnectResult.Stale
                }
                if (backgroundSuspended && activeToolCalls.get() == 0 && !isExplicitSync) {
                    session.config = syncedConfig
                    closeClient(sdkClient, config.commonOptions.name)
                    statusStore.update(config.id, McpStatus.Idle)
                    return@withLock ConnectResult.Stale
                }

                session.config = syncedConfig
                session.connectedConfig = syncedConfig
                session.client = sdkClient
                session.reconnectAttempt = 0
                statusStore.update(config.id, McpStatus.Connected)
                Log.i(TAG, "Connected MCP server ${config.id} (${config.commonOptions.name})")
                ConnectResult.Success
            } catch (e: CancellationException) {
                closeClient(sdkClient, config.commonOptions.name)
                throw e
            } catch (e: Exception) {
                closeClient(sdkClient, config.commonOptions.name)
                Log.e(TAG, "Failed to connect MCP server ${config.id}", e)
                if (oauthCoordinator.needsAuthorization(config, e)) {
                    statusStore.update(config.id, McpStatus.NeedsAuthorization)
                    ConnectResult.NeedsAuthorization
                } else {
                    statusStore.update(config.id, McpStatus.Error.from(e))
                    ConnectResult.Failed
                }
            }
        }
    }

    private suspend fun syncSession(session: McpSession) {
        val config = session.config
        if (session.client == null) {
            addClient(config, isExplicitSync = true)
            return
        }

        var reconnectConfig: McpServerConfig? = null
        withContext(ioDispatcher) {
            session.lifecycleMutex.withLock {
                val sdkClient = session.client ?: return@withLock
                val connectedConfig = session.connectedConfig ?: return@withLock
                statusStore.update(config.id, McpStatus.Connecting)
                try {
                    val syncedConfig = syncTools(session, sdkClient, session.config)
                    session.config = syncedConfig
                    if (hasSameConnectionParameters(connectedConfig, syncedConfig)) {
                        session.connectedConfig = syncedConfig
                        statusStore.update(config.id, McpStatus.Connected)
                    } else {
                        reconnectConfig = syncedConfig
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (oauthCoordinator.needsAuthorization(config, e)) {
                        statusStore.update(config.id, McpStatus.NeedsAuthorization)
                    } else {
                        statusStore.update(config.id, McpStatus.Error.from(e))
                    }
                }
            }
        }
        reconnectConfig?.let { addClient(it, isExplicitSync = true) }
    }

    private suspend fun syncTools(
        session: McpSession,
        sdkClient: Client,
        connectionConfig: McpServerConfig,
    ): McpServerConfig {
        val serverTools = sdkClient.listTools().tools
        Log.i(TAG, "Synced ${serverTools.size} tools from ${connectionConfig.id}")
        val stored = settingsStore.settingsFlow.value.mcpServers.find { it.id == connectionConfig.id }
        val merged = mergeTools(
            storedTools = stored?.commonOptions?.tools ?: connectionConfig.commonOptions.tools,
            serverTools = serverTools,
        )
        if (stored != null && merged == stored.commonOptions.tools) {
            val unchangedConfig = connectionConfig.clone(
                commonOptions = connectionConfig.commonOptions.copy(tools = merged)
            )
            session.config = unchangedConfig
            return unchangedConfig
        }

        var updatedConfig = connectionConfig.clone(
            commonOptions = connectionConfig.commonOptions.copy(tools = merged)
        )
        settingsStore.update { old ->
            val currentStored = old.mcpServers.find { it.id == connectionConfig.id } ?: return@update old
            val latestTools = mergeTools(currentStored.commonOptions.tools, serverTools)
            if (latestTools == currentStored.commonOptions.tools) {
                updatedConfig = connectionConfig.clone(
                    commonOptions = connectionConfig.commonOptions.copy(tools = latestTools)
                )
                return@update old
            }
            old.copy(
                mcpServers = old.mcpServers.map { storedConfig ->
                    if (storedConfig.id != connectionConfig.id) return@map storedConfig
                    val freshOauth = connectionConfig.commonOptions.oauth
                    val storedOauth = storedConfig.commonOptions.oauth
                    val effectiveOauth = if (
                        storedOauth?.enabled == true &&
                        freshOauth?.enabled == true &&
                        freshOauth.expiresAt >= storedOauth.expiresAt
                    ) {
                        freshOauth
                    } else {
                        storedOauth
                    }
                    storedConfig.clone(
                        commonOptions = storedConfig.commonOptions.copy(
                            tools = latestTools,
                            oauth = effectiveOauth,
                        )
                    ).also { updatedConfig = it }
                }
            )
        }
        session.config = updatedConfig
        return updatedConfig
    }

    private fun installTransportCallbacks(
        config: McpServerConfig,
        sdkClient: Client,
        transport: AbstractTransport,
    ) {
        transport.onClose {
            Log.i(TAG, "Transport closed for ${config.id} (${config.commonOptions.name})")
            requestReconnect(config.id, sdkClient)
        }
        transport.onError { error ->
            Log.e(TAG, "Transport error for ${config.id}: ${error.message}")
            if (!isSseStreamGiveUpError(error)) requestReconnect(config.id, sdkClient)
        }
    }

    /** 合并重复的 onError/onClose 通知，并保证每个 Session 最多只有一个重连任务。 */
    private fun requestReconnect(
        configId: Uuid,
        sourceClient: Client?,
        retryAfterFailure: Boolean = false,
    ) {
        appScope.launch {
            val session = sessions[configId] ?: return@launch
            session.lifecycleMutex.withLock {
                if (sessions[configId] !== session) return@withLock
                if (backgroundSuspended && activeToolCalls.get() == 0) return@withLock
                if (sourceClient != null && session.client !== sourceClient) return@withLock
                if (!retryAfterFailure && statusStore.status.value[configId] != McpStatus.Connected) {
                    return@withLock
                }
                if (session.reconnectJob?.isActive == true) return@withLock

                val attempt = session.reconnectAttempt + 1
                if (attempt > MAX_RECONNECT_ATTEMPTS) {
                    val failedClient = session.client
                    session.client = null
                    session.connectedConfig = null
                    failedClient?.let { closeClient(it, session.config.commonOptions.name) }
                    statusStore.update(configId, McpStatus.Error("连接断开，已达最大重连次数"))
                    return@withLock
                }

                session.reconnectAttempt = attempt
                statusStore.update(configId, McpStatus.Reconnecting(attempt, MAX_RECONNECT_ATTEMPTS))
                session.reconnectJob = appScope.launch {
                    reconnectAfterDelay(session, calculateBackoffDelay(attempt))
                }
            }
        }
    }

    private suspend fun reconnectAfterDelay(session: McpSession, delayMs: Long) {
        val runningJob = currentCoroutineContext().job
        var retry = false
        try {
            delay(delayMs)
            if (backgroundSuspended && activeToolCalls.get() == 0) return
            val latestConfig = settingsStore.settingsFlow.value.mcpServers.find {
                it.id == session.config.id &&
                    it.commonOptions.enable &&
                    it.commonOptions.name.isNotBlank()
            } ?: return
            session.config = latestConfig
            retry = connectSession(
                session = session,
                requestedConfig = latestConfig,
                cancelPendingReconnect = false,
                forceReconnect = true,
                isExplicitSync = false,
            ) == ConnectResult.Failed
        } catch (e: CancellationException) {
            throw e
        } finally {
            withContext(NonCancellable) {
                session.lifecycleMutex.withLock {
                    if (session.reconnectJob === runningJob) session.reconnectJob = null
                }
            }
        }

        if (retry) requestReconnect(session.config.id, sourceClient = null, retryAfterFailure = true)
    }

    private suspend fun closeSession(session: McpSession) = withContext(ioDispatcher) {
        session.lifecycleMutex.withLock {
            session.reconnectJob?.cancel()
            session.reconnectJob = null
            session.reconnectAttempt = 0
            val sdkClient = session.client
            session.client = null
            session.connectedConfig = null
            sdkClient?.let { closeClient(it, session.config.commonOptions.name) }
        }
    }

    private suspend fun closeClient(client: Client, serverName: String) {
        runCatching { client.close() }
            .onFailure { Log.w(TAG, "Failed to close MCP client $serverName", it) }
    }

    private fun createSdkClient(config: McpServerConfig): Client = Client(
        clientInfo = Implementation(name = config.commonOptions.name, version = "1.0")
    )

    private fun createTransport(config: McpServerConfig): AbstractTransport =
        transportFactory?.invoke(config) ?: when (config) {
            is McpServerConfig.SseTransportServer -> SseClientTransport(
                urlString = config.url,
                client = httpClient,
                requestBuilder = { appendResolvedHeaders(config) },
            )

            is McpServerConfig.StreamableHTTPServer -> StreamableHttpClientTransport(
                url = config.url,
                client = httpClient,
                requestBuilder = { appendResolvedHeaders(config) },
            )
        }

    private fun HttpRequestBuilder.appendResolvedHeaders(config: McpServerConfig) {
        headers.appendAll(StringValues.build {
            config.resolvedHeaders().forEach { (name, value) -> append(name, value) }
        })
    }

    private fun calculateBackoffDelay(attempt: Int): Long {
        val exponentialDelay = BASE_RECONNECT_DELAY_MS * (1L shl (attempt - 1).coerceAtMost(10))
        return exponentialDelay.coerceAtMost(MAX_RECONNECT_DELAY_MS)
    }

    private fun isSseStreamGiveUpError(error: Throwable): Boolean {
        val message = generateSequence(error) { it.cause }
            .mapNotNull { it.message }
            .joinToString(" ")
        return message.contains("Maximum reconnection attempts exceeded", ignoreCase = true)
    }
}

/** 只包含会影响实际连接的字段；工具开关和 Schema 变化不会触发重连。 */
internal data class McpConnectionKey(
    val transportType: String,
    val serverUrl: String,
    val clientName: String,
    val headers: List<Pair<String, String>>,
)

internal fun McpServerConfig.connectionKey(): McpConnectionKey = McpConnectionKey(
    transportType = when (this) {
        is McpServerConfig.SseTransportServer -> "sse"
        is McpServerConfig.StreamableHTTPServer -> "streamable_http"
    },
    serverUrl = serverUrl,
    clientName = commonOptions.name,
    headers = resolvedHeaders(),
)

private fun hasSameConnectionParameters(
    left: McpServerConfig?,
    right: McpServerConfig?,
): Boolean = left != null && right != null && left.connectionKey() == right.connectionKey()

private fun McpServerConfig.resolvedHeaders(): List<Pair<String, String>> {
    // 设置页“添加请求头”后未填写会留下空名称，OkHttp 会直接抛出 "name is empty"
    val base = commonOptions.headers.filter { it.first.isNotBlank() }
    val token = commonOptions.oauth?.takeIf { it.enabled }?.accessToken
    val hasAuthorization = base.any { it.first.equals("Authorization", ignoreCase = true) }
    return if (!token.isNullOrBlank() && !hasAuthorization) {
        base + ("Authorization" to "Bearer $token")
    } else {
        base
    }
}

private fun mergeTools(storedTools: List<McpTool>, serverTools: List<Tool>): List<McpTool> {
    val toolsByName = storedTools.associateBy { it.name }
    return serverTools.map { serverTool ->
        // readOnlyHint 每次同步按服务器最新声明刷新；用户的 parallel 覆盖保留
        toolsByName[serverTool.name]?.copy(
            description = serverTool.description,
            inputSchema = serverTool.inputSchema.toSchema(),
            readOnlyHint = serverTool.annotations?.readOnlyHint,
        ) ?: McpTool(
            name = serverTool.name,
            description = serverTool.description,
            enable = true,
            inputSchema = serverTool.inputSchema.toSchema(),
            readOnlyHint = serverTool.annotations?.readOnlyHint,
        )
    }
}
