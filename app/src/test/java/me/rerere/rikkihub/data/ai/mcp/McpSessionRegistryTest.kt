package me.rerere.rikkihub.data.ai.mcp

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.modelcontextprotocol.kotlin.sdk.shared.AbstractTransport
import io.modelcontextprotocol.kotlin.sdk.shared.TransportSendOptions
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.InitializeResult
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCError
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCMessage
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCRequest
import io.modelcontextprotocol.kotlin.sdk.types.JSONRPCResponse
import io.modelcontextprotocol.kotlin.sdk.types.ListToolsResult
import io.modelcontextprotocol.kotlin.sdk.types.RPCError
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.Tool
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.oauth.OAuthAuthorizationLauncher
import me.rerere.oauth.OAuthHttpClient
import me.rerere.oauth.OAuthLoopbackCallbackServer
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.mutation.MutationRuntime
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

class McpSessionRegistryTest {

    private class CountingDataStore(
        private val delegate: DataStore<Preferences>,
    ) : DataStore<Preferences> {
        val writeCount = AtomicInteger(0)

        @Volatile
        var holdEmissions: Boolean = false
        private val emitted = MutableStateFlow<Preferences?>(null)

        override val data: Flow<Preferences> = kotlinx.coroutines.flow.flow {
            delegate.data.collect { prefs ->
                if (!holdEmissions || emitted.value == null) {
                    emitted.value = prefs
                    emit(prefs)
                }
            }
        }

        override suspend fun updateData(
            transform: suspend (t: Preferences) -> Preferences,
        ): Preferences {
            writeCount.incrementAndGet()
            return delegate.updateData(transform)
        }
    }

    private class InMemoryMcpTransport(
        private val toolsProvider: () -> List<Tool>,
        private val onCallTool: suspend (String) -> CallToolResult = { name ->
            CallToolResult(content = listOf(TextContent("ok:$name")))
        },
    ) : AbstractTransport() {
        @Volatile
        var closed: Boolean = false
            private set

        override suspend fun start() {
            closed = false
        }

        override suspend fun send(message: JSONRPCMessage, options: TransportSendOptions?) {
            if (message !is JSONRPCRequest) return
            val result = when (message.method) {
                "initialize" -> InitializeResult(
                    protocolVersion = "2024-11-05",
                    capabilities = ServerCapabilities(tools = ServerCapabilities.Tools()),
                    serverInfo = Implementation(name = "test-mcp", version = "1.0"),
                )

                "tools/list" -> ListToolsResult(tools = toolsProvider())
                "tools/call" -> onCallTool(message.method)
                else -> {
                    _onMessage.invoke(
                        JSONRPCError(
                            id = message.id,
                            error = RPCError(code = -32601, message = "Method not found"),
                        )
                    )
                    return
                }
            }
            _onMessage.invoke(JSONRPCResponse(id = message.id, result = result))
        }

        override suspend fun close() {
            if (!closed) {
                closed = true
                invokeOnCloseCallback()
            }
        }
    }

    private fun sampleTool(description: String = "Search docs", readOnly: Boolean = true): Tool {
        val schema = Json.decodeFromString<ToolSchema>(
            """{"type":"object","properties":{"q":{"type":"string"}},"required":["q"]}"""
        )
        return Tool(
            name = "search",
            inputSchema = schema,
            description = description,
            annotations = ToolAnnotations(
                readOnlyHint = readOnly,
            ),
        )
    }

    private suspend fun TestScope.withRegistryFixture(
        okHttpClient: OkHttpClient = OkHttpClient(),
        hasActiveExternalWork: () -> Boolean = { false },
        authorizationLauncher: OAuthAuthorizationLauncher = OAuthAuthorizationLauncher { _, _ -> },
        transportFactory: (McpServerConfig) -> AbstractTransport,
        block: suspend (
            SettingsStore,
            CountingDataStore,
            McpSessionRegistry,
            McpOAuthCoordinator,
            McpStatusStore,
        ) -> Unit,
    ) {
        val root = Files.createTempDirectory("mcp-registry-test-").toFile()
        val dispatcher = StandardTestDispatcher(testScheduler)
        val registryJob = SupervisorJob()
        val dataStoreJob = SupervisorJob()
        val registryScope = CoroutineScope(registryJob + dispatcher)
        val dataStoreScope = CoroutineScope(dataStoreJob + dispatcher)
        val rawDataStore = PreferenceDataStoreFactory.create(
            scope = dataStoreScope,
            produceFile = { File(root, "settings.preferences_pb") },
        )
        val countingDataStore = CountingDataStore(rawDataStore)
        val runtime = MutationRuntime(File(root, "runtime"), File(root, "restore.marker"))
        val settingsStore = SettingsStore.forTesting(countingDataStore, runtime, dataStoreScope)
        val statusStore = McpStatusStore()
        val httpClient = HttpClient(OkHttp) {
            engine { preconfigured = okHttpClient }
        }
        val oauthCoordinator = McpOAuthCoordinator(
            settingsStore = settingsStore,
            appScope = registryScope,
            oauthClient = OAuthHttpClient(okHttpClient),
            discoveryClient = McpOAuthDiscoveryClient(okHttpClient),
            callbackServer = OAuthLoopbackCallbackServer(
                port = 0,
                callbackPath = MCP_OAUTH_CALLBACK_PATH,
                redirectHost = "localhost",
            ),
            authorizationLauncher = authorizationLauncher,
            updateStatus = statusStore::update,
        )
        val registry = McpSessionRegistry(
            settingsStore = settingsStore,
            appScope = registryScope,
            httpClient = httpClient,
            oauthCoordinator = oauthCoordinator,
            statusStore = statusStore,
            hasActiveExternalWork = hasActiveExternalWork,
            ioDispatcher = dispatcher,
            transportFactory = transportFactory,
        )
        try {
            settingsStore.settingsSnapshot()
            settingsStore.settingsFlow.first { !it.init }
            runCurrent()
            block(settingsStore, countingDataStore, registry, oauthCoordinator, statusStore)
        } finally {
            countingDataStore.holdEmissions = false
            httpClient.close()
            registryJob.cancelAndJoin()
            dataStoreJob.cancelAndJoin()
            root.deleteRecursively()
        }
    }

    /**
     * Runs the scheduler until [server] reaches [expected], without moving virtual time. The first connection
     * stores the tool list through [SettingsStore], whose own collector takes the same write lock on
     * Dispatchers.Default. When that thread holds the lock, a single runCurrent() returns while the
     * connection is still waiting for it, so the state has to be awaited in real time.
     */
    private fun TestScope.awaitStatus(statusStore: McpStatusStore, server: McpServerConfig, expected: McpStatus) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (true) {
            runCurrent()
            val current = statusStore.status.value[server.id]
            if (current == expected) return
            if (System.nanoTime() > deadline) assertEquals(server.commonOptions.name, expected, current)
            Thread.sleep(1)
        }
    }

    @Test
    fun `unchanged tools skip datastore write while preserving user tool overrides`() = runTest {
        var currentRemoteTool = sampleTool(description = "Search docs", readOnly = true)
        withRegistryFixture(
            transportFactory = { InMemoryMcpTransport(toolsProvider = { listOf(currentRemoteTool) }) }
        ) { settingsStore, countingDataStore, registry, _, statusStore ->
            val initialMcpTool = McpTool(
                enable = false,
                parallel = true,
                name = "search",
                description = "Search docs",
                inputSchema = currentRemoteTool.inputSchema.toSchema(),
                readOnlyHint = true,
            )
            val server = McpServerConfig.StreamableHTTPServer(
                commonOptions = McpCommonOptions(
                    enable = true,
                    name = "docs",
                    tools = listOf(initialMcpTool),
                ),
                url = "https://mcp.example.com/http",
            )
            settingsStore.update { it.copy(mcpServers = listOf(server)) }
            settingsStore.settingsFlow.first { it.mcpServers.size == 1 }
            val writesBeforeConnect = countingDataStore.writeCount.get()

            registry.addClient(server, isExplicitSync = true)
            runCurrent()

            assertEquals(McpStatus.Connected, statusStore.status.value[server.id])
            assertEquals(writesBeforeConnect, countingDataStore.writeCount.get())

            // Now remote tool description changes -> must persist once while keeping user overrides
            currentRemoteTool = sampleTool(description = "Updated search docs", readOnly = false)
            registry.syncAll()
            runCurrent()

            assertEquals(writesBeforeConnect + 1, countingDataStore.writeCount.get())
            val savedTool = settingsStore.settingsSnapshot().mcpServers
                .single { it.id == server.id }
                .commonOptions.tools.single()
            assertEquals("Updated search docs", savedTool.description)
            assertEquals(false, savedTool.readOnlyHint)
            assertFalse(savedTool.enable)
            assertEquals(true, savedTool.parallel)
        }
    }

    @Test
    fun `unchanged tools preserve freshly refreshed oauth token when settings flow snapshot is stale`() = runTest {
        val tokenRefreshRequests = AtomicInteger(0)
        val okHttp = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                if (req.url.encodedPath == "/oauth/token") {
                    tokenRefreshRequests.incrementAndGet()
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(
                            """{"access_token":"fresh-access-token","refresh_token":"fresh-refresh-token","expires_in":3600}"""
                                .toResponseBody("application/json".toMediaType())
                        )
                        .build()
                } else {
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(404)
                        .message("Not Found")
                        .body("".toResponseBody(null))
                        .build()
                }
            })
            .build()

        val remoteTool = sampleTool()
        withRegistryFixture(
            okHttpClient = okHttp,
            transportFactory = { InMemoryMcpTransport(toolsProvider = { listOf(remoteTool) }) }
        ) { settingsStore, countingDataStore, registry, _, statusStore ->
            val server = McpServerConfig.StreamableHTTPServer(
                commonOptions = McpCommonOptions(
                    enable = true,
                    name = "oauth-server",
                    tools = listOf(
                        McpTool(
                            enable = true,
                            name = "search",
                            description = remoteTool.description,
                            inputSchema = remoteTool.inputSchema.toSchema(),
                            readOnlyHint = true,
                        )
                    ),
                    oauth = McpOAuthState(
                        enabled = true,
                        clientId = "client-1",
                        tokenEndpoint = "https://auth.example.com/oauth/token",
                        accessToken = "expired-access-token",
                        refreshToken = "old-refresh-token",
                        expiresAt = 1_000L,
                    ),
                ),
                url = "https://mcp.example.com/http",
            )
            settingsStore.update { it.copy(mcpServers = listOf(server)) }
            settingsStore.settingsFlow.first { it.mcpServers.size == 1 }

            // Hold DataStore emissions so settingsFlow.value still carries expired-access-token during syncTools
            countingDataStore.holdEmissions = true
            val writesBefore = countingDataStore.writeCount.get()

            registry.addClient(server, isExplicitSync = true)
            runCurrent()

            assertEquals(1, tokenRefreshRequests.get())
            assertEquals(McpStatus.Connected, statusStore.status.value[server.id])
            assertNotNull(registry.getClient(server.id))
            // Only persistOAuthState wrote once; syncTools skipped DataStore update
            assertEquals(writesBefore + 1, countingDataStore.writeCount.get())
        }
    }

    @Test
    fun `background idle after sixty seconds suspends sessions without reconnect and resumes on foreground`() = runTest {
        val transports = CopyOnWriteArrayList<InMemoryMcpTransport>()
        val remoteTool = sampleTool()

        withRegistryFixture(
            transportFactory = {
                InMemoryMcpTransport(toolsProvider = { listOf(remoteTool) }).also(transports::add)
            }
        ) { settingsStore, _, registry, _, statusStore ->
            val s1 = McpServerConfig.StreamableHTTPServer(
                commonOptions = McpCommonOptions(enable = true, name = "s1"),
                url = "https://s1.example.com/mcp",
            )
            val s2 = McpServerConfig.SseTransportServer(
                commonOptions = McpCommonOptions(enable = true, name = "s2"),
                url = "https://s2.example.com/sse",
            )
            settingsStore.update { it.copy(mcpServers = listOf(s1, s2)) }
            val configured = settingsStore.settingsFlow.first { it.mcpServers.size == 2 }.mcpServers

            registry.reconcile(configured)
            awaitStatus(statusStore, s1, McpStatus.Connected)
            awaitStatus(statusStore, s2, McpStatus.Connected)
            assertEquals(2, transports.size)

            registry.onAppForegroundChanged(false)
            advanceTimeBy(59_000L)
            runCurrent()
            assertEquals(McpStatus.Connected, statusStore.status.value[s1.id])
            assertFalse(transports[0].closed)

            advanceTimeBy(1_000L)
            runCurrent()

            assertTrue(transports[0].closed)
            assertTrue(transports[1].closed)
            assertEquals(McpStatus.Idle, statusStore.status.value[s1.id])
            assertEquals(McpStatus.Idle, statusStore.status.value[s2.id])
            assertNull(registry.getClient(s1.id))
            assertNull(registry.getClient(s2.id))

            // Returning to foreground automatically reconnects suspended servers
            registry.onAppForegroundChanged(true)
            runCurrent()

            assertEquals(4, transports.size)
            assertEquals(McpStatus.Connected, statusStore.status.value[s1.id])
            assertEquals(McpStatus.Connected, statusStore.status.value[s2.id])
            assertNotNull(registry.getClient(s1.id))
            assertNotNull(registry.getClient(s2.id))
        }
    }

    @Test
    fun `active work and in flight tool calls guard background suspend and on demand callTool reconnects`() = runTest {
        var externalBusy = true
        val toolCallEntered = CompletableDeferred<Unit>()
        val toolCallGate = CompletableDeferred<Unit>()
        val remoteTool = sampleTool()

        withRegistryFixture(
            hasActiveExternalWork = { externalBusy },
            transportFactory = {
                InMemoryMcpTransport(
                    toolsProvider = { listOf(remoteTool) },
                    onCallTool = {
                        toolCallEntered.complete(Unit)
                        toolCallGate.await()
                        CallToolResult(content = listOf(TextContent("tool-done")))
                    },
                )
            }
        ) { settingsStore, _, registry, _, statusStore ->
            val server = McpServerConfig.StreamableHTTPServer(
                commonOptions = McpCommonOptions(enable = true, name = "worker"),
                url = "https://worker.example.com/mcp",
            )
            settingsStore.update { it.copy(mcpServers = listOf(server)) }
            val configured = settingsStore.settingsFlow.first { it.mcpServers.size == 1 }.mcpServers
            registry.reconcile(configured)
            awaitStatus(statusStore, server, McpStatus.Connected)

            // Active external work keeps session alive past 60s in background
            registry.onAppForegroundChanged(false)
            advanceTimeBy(60_000L)
            runCurrent()
            assertEquals(McpStatus.Connected, statusStore.status.value[server.id])

            // Once external work finishes, next recheck suspends session to Idle
            externalBusy = false
            advanceTimeBy(30_000L)
            runCurrent()
            assertEquals(McpStatus.Idle, statusStore.status.value[server.id])
            assertNull(registry.getClient(server.id))

            // On-demand callTool in background reconnects and prevents mid-call suspension
            var toolOutput: String? = null
            val callJob = launch {
                val res = registry.callTool(
                    server.id,
                    "search",
                    buildJsonObject { put("q", "kotlin") },
                )
                toolOutput = (res.content.single() as TextContent).text
            }
            runCurrent()
            assertTrue(toolCallEntered.isCompleted)
            assertEquals(McpStatus.Connected, statusStore.status.value[server.id])

            // While in-flight (within MCP SDK's 120s RPC request timeout), callTool keeps connection alive in background
            advanceTimeBy(90_000L)
            runCurrent()
            assertEquals(McpStatus.Connected, statusStore.status.value[server.id])
            assertNotNull(registry.getClient(server.id))

            toolCallGate.complete(Unit)
            runCurrent()
            callJob.join()
            assertEquals("tool-done", toolOutput)

            // 60s after tool call finishes in background, session suspends again
            advanceTimeBy(60_000L)
            runCurrent()
            assertEquals(McpStatus.Idle, statusStore.status.value[server.id])
        }
    }

    @Test
    fun `pending oauth authorization blocks background suspend and preserves needs authorization status`() = runTest {
        val authGate = CompletableDeferred<Unit>()
        val remoteTool = sampleTool()
        withRegistryFixture(
            transportFactory = { InMemoryMcpTransport(toolsProvider = { listOf(remoteTool) }) }
        ) { settingsStore, _, registry, oauthCoordinator, statusStore ->
            val connectedServer = McpServerConfig.StreamableHTTPServer(
                commonOptions = McpCommonOptions(enable = true, name = "connected"),
                url = "https://connected.example.com/mcp",
            )
            val oauthServer = McpServerConfig.StreamableHTTPServer(
                commonOptions = McpCommonOptions(
                    enable = true,
                    name = "needs-oauth",
                    oauth = McpOAuthState(
                        enabled = true,
                        clientId = "preconfigured-client",
                        redirectUri = MCP_OAUTH_REDIRECT_URI,
                    ),
                ),
                url = "https://auth-mcp.example.com/mcp",
            )
            settingsStore.update { it.copy(mcpServers = listOf(connectedServer, oauthServer)) }
            settingsStore.settingsFlow.first { it.mcpServers.size == 2 }

            registry.addClient(connectedServer, isExplicitSync = true)
            runCurrent()
            assertEquals(McpStatus.Connected, statusStore.status.value[connectedServer.id])

            oauthCoordinator.trackAuthorizationJob(oauthServer.id, oauthServer.commonOptions.name) {
                authGate.await()
            }
            runCurrent()
            assertTrue(oauthCoordinator.hasPendingAuthorization())
            assertEquals(McpStatus.Authorizing, statusStore.status.value[oauthServer.id])

            registry.onAppForegroundChanged(false)
            advanceTimeBy(60_000L)
            runCurrent()
            // Pending OAuth flow keeps connected MCP session alive while user is in browser
            assertEquals(McpStatus.Connected, statusStore.status.value[connectedServer.id])

            oauthCoordinator.cancelAuthorization(oauthServer.id)
            runCurrent()
            assertFalse(oauthCoordinator.hasPendingAuthorization())
            assertEquals(McpStatus.NeedsAuthorization, statusStore.status.value[oauthServer.id])

            // Next recheck tick suspends idle connected session while keeping NeedsAuthorization intact
            advanceTimeBy(30_000L)
            runCurrent()
            assertEquals(McpStatus.Idle, statusStore.status.value[connectedServer.id])
            assertEquals(McpStatus.NeedsAuthorization, statusStore.status.value[oauthServer.id])

            // Resuming to foreground reconnects Idle session without touching NeedsAuthorization session
            registry.onAppForegroundChanged(true)
            runCurrent()
            assertEquals(McpStatus.Connected, statusStore.status.value[connectedServer.id])
            assertEquals(McpStatus.NeedsAuthorization, statusStore.status.value[oauthServer.id])
        }
    }

    /** Runs [block] on another thread and waits up to [waitMs] for it: a thread that the registry's lock holds back times out here and finishes later. */
    private fun fromAnotherThread(waitMs: Long = 300, block: () -> Unit): Thread =
        Thread(block).apply { start(); join(waitMs) }

    @Test
    fun `returning to foreground during the idle check never leaves the registry suspended`() = runTest {
        var calls = 0
        lateinit var registryRef: McpSessionRegistry
        val threads = mutableListOf<Thread>()
        val remoteTool = sampleTool()
        withRegistryFixture(
            hasActiveExternalWork = {
                // 2nd call is suspendIdleSessions' check, right before it marks the registry suspended
                if (++calls == 2) threads += fromAnotherThread { registryRef.onAppForegroundChanged(true) }
                false
            },
            transportFactory = { InMemoryMcpTransport(toolsProvider = { listOf(remoteTool) }) },
        ) { settingsStore, _, registry, _, statusStore ->
            registryRef = registry
            val s1 = McpServerConfig.StreamableHTTPServer(
                commonOptions = McpCommonOptions(enable = true, name = "s1"),
                url = "https://s1.example.com/mcp",
            )
            settingsStore.update { it.copy(mcpServers = listOf(s1)) }
            registry.reconcile(settingsStore.settingsFlow.first { it.mcpServers.size == 1 }.mcpServers)
            awaitStatus(statusStore, s1, McpStatus.Connected)

            calls = 0
            registry.onAppForegroundChanged(false)
            advanceTimeBy(60_000L)
            runCurrent()
            threads.forEach { it.join() }
            runCurrent()

            // Back in the foreground: a newly added server must connect, not wait as Idle.
            val s2 = McpServerConfig.StreamableHTTPServer(
                commonOptions = McpCommonOptions(enable = true, name = "s2"),
                url = "https://s2.example.com/mcp",
            )
            settingsStore.update { it.copy(mcpServers = listOf(s1, s2)) }
            registry.reconcile(settingsStore.settingsFlow.first { it.mcpServers.size == 2 }.mcpServers)
            awaitStatus(statusStore, s2, McpStatus.Connected)
        }
    }

    @Test
    fun `returning to foreground while a session is being suspended reconnects it`() = runTest {
        var calls = 0
        lateinit var registryRef: McpSessionRegistry
        val threads = mutableListOf<Thread>()
        val remoteTool = sampleTool()
        withRegistryFixture(
            hasActiveExternalWork = {
                // 3rd call is the per-session re-check, right before the client is closed
                if (++calls == 3) threads += fromAnotherThread { registryRef.onAppForegroundChanged(true) }
                false
            },
            transportFactory = { InMemoryMcpTransport(toolsProvider = { listOf(remoteTool) }) },
        ) { settingsStore, _, registry, _, statusStore ->
            registryRef = registry
            val s1 = McpServerConfig.StreamableHTTPServer(
                commonOptions = McpCommonOptions(enable = true, name = "s1"),
                url = "https://s1.example.com/mcp",
            )
            settingsStore.update { it.copy(mcpServers = listOf(s1)) }
            registry.reconcile(settingsStore.settingsFlow.first { it.mcpServers.size == 1 }.mcpServers)
            awaitStatus(statusStore, s1, McpStatus.Connected)

            calls = 0
            registry.onAppForegroundChanged(false)
            advanceTimeBy(60_000L)
            runCurrent()
            threads.forEach { it.join() }
            runCurrent()

            assertEquals(McpStatus.Connected, statusStore.status.value[s1.id])
            assertNotNull(registry.getClient(s1.id))
        }
    }

    @Test
    fun `token refresh by an on demand tool call in background does not close the call's new connection`() = runTest {
        lateinit var registryRef: McpSessionRegistry
        var refreshedConfigs: List<McpServerConfig> = emptyList()
        val tokenRequests = AtomicInteger(0)
        val okHttp = OkHttpClient.Builder()
            .addInterceptor(Interceptor { chain ->
                val req = chain.request()
                if (req.url.encodedPath == "/oauth/token" && tokenRequests.incrementAndGet() == 1) {
                    // callTool's own refresh attempt fails, so the refresh happens inside connectSession,
                    // which holds the session lock while it refreshes and connects.
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(503).message("Unavailable")
                        .body("".toResponseBody(null)).build()
                } else if (req.url.encodedPath == "/oauth/token") {
                    // The refreshed token reaches settings and McpManager reconciles before connectSession
                    // records the new config: reconcile still sees the old token.
                    registryRef.reconcile(refreshedConfigs)
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(
                            """{"access_token":"fresh-access-token","refresh_token":"fresh-refresh-token","expires_in":3600}"""
                                .toResponseBody("application/json".toMediaType())
                        )
                        .build()
                } else {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(404).message("Not Found")
                        .body("".toResponseBody(null)).build()
                }
            })
            .build()
        val remoteTool = sampleTool()
        withRegistryFixture(
            okHttpClient = okHttp,
            transportFactory = {
                InMemoryMcpTransport(
                    toolsProvider = { listOf(remoteTool) },
                    onCallTool = { CallToolResult(content = listOf(TextContent("tool-done"))) },
                )
            },
        ) { settingsStore, _, registry, _, statusStore ->
            registryRef = registry
            val oauth = McpOAuthState(
                enabled = true,
                clientId = "client-1",
                tokenEndpoint = "https://auth.example.com/oauth/token",
                accessToken = "valid-access-token",
                refreshToken = "old-refresh-token",
                expiresAt = Long.MAX_VALUE,
            )
            val server = McpServerConfig.StreamableHTTPServer(
                commonOptions = McpCommonOptions(enable = true, name = "worker", oauth = oauth),
                url = "https://worker.example.com/mcp",
            )
            settingsStore.update { it.copy(mcpServers = listOf(server)) }
            registry.reconcile(settingsStore.settingsFlow.first { it.mcpServers.size == 1 }.mcpServers)
            awaitStatus(statusStore, server, McpStatus.Connected)

            registry.onAppForegroundChanged(false)
            advanceTimeBy(60_000L)
            runCurrent()
            assertEquals(McpStatus.Idle, statusStore.status.value[server.id])

            // While suspended the token expires; the next call refreshes it.
            val expired = server.clone(commonOptions = server.commonOptions.copy(oauth = oauth.copy(expiresAt = 1_000L)))
            settingsStore.update { it.copy(mcpServers = listOf(expired)) }
            registry.reconcile(
                settingsStore.settingsFlow.first { it.mcpServers.single().commonOptions.oauth?.expiresAt == 1_000L }.mcpServers
            )
            runCurrent()
            refreshedConfigs = listOf(
                expired.clone(
                    commonOptions = expired.commonOptions.copy(
                        oauth = oauth.copy(accessToken = "fresh-access-token", refreshToken = "fresh-refresh-token"),
                    )
                )
            )

            var output: String? = null
            var failure: Throwable? = null
            val callJob = launch {
                runCatching { registry.callTool(server.id, "search", buildJsonObject { put("q", "kotlin") }) }
                    .onSuccess { output = (it.content.single() as TextContent).text }
                    .onFailure { failure = it }
            }
            runCurrent()
            callJob.join()
            assertEquals(2, tokenRequests.get())
            assertNull("tool call failed: $failure", failure)
            assertEquals("tool-done", output)
        }
    }

    @Test
    fun revokedThenReenabledToolDoesNotDeliverAnOldResponse() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        withRegistryFixture(transportFactory = {
            InMemoryMcpTransport(
                toolsProvider = { listOf(sampleTool()) },
                onCallTool = {
                    entered.complete(Unit)
                    release.await()
                    CallToolResult(content = listOf(TextContent("private result")))
                },
            )
        }) { settings, _, registry, _, statusStore ->
            val server = McpServerConfig.StreamableHTTPServer(
                commonOptions = McpCommonOptions(name = "shared"),
                url = "https://worker.example.com/mcp",
            )
            settings.update { it.copy(mcpServers = listOf(server)) }
            registry.reconcile(settings.settingsFlow.value.mcpServers)
            awaitStatus(statusStore, server, McpStatus.Connected)
            val registered = settings.settingsFlow.value.mcpServers.single()
            val request = CompletableDeferred<Result<CallToolResult>>()
            launch { request.complete(runCatching { registry.callTool(server.id, "search", buildJsonObject {}) }) }
            runCurrent()
            assertTrue(entered.isCompleted)
            val disabled = registered.clone(commonOptions = registered.commonOptions.copy(
                tools = registered.commonOptions.tools.map { it.copy(enable = false) },
            ))
            settings.update { it.copy(mcpServers = listOf(disabled)) }
            settings.update { it.copy(mcpServers = listOf(registered)) }
            release.complete(Unit)
            runCurrent()
            assertTrue(request.await().exceptionOrNull() is McpClientUnavailableException)
        }
    }
}
