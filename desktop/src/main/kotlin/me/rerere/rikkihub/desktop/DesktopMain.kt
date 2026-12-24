package me.rerere.rikkihub.desktop

import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.netty.NettyApplicationEngine
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkihub.desktop.chat.DesktopChatCoordinator
import me.rerere.rikkihub.desktop.storage.DesktopConversationStore
import me.rerere.rikkihub.desktop.storage.DesktopDatabase
import me.rerere.rikkihub.desktop.storage.DesktopDraftStore
import me.rerere.rikkihub.desktop.storage.DesktopFileStore
import me.rerere.rikkihub.desktop.storage.DesktopFtsIndex
import me.rerere.rikkihub.desktop.storage.DesktopIdentityStore
import me.rerere.rikkihub.desktop.storage.DesktopSettingsStore
import me.rerere.rikkihub.desktop.storage.resolveDesktopDataDir
import me.rerere.rikkihub.desktop.web.DesktopFileUrlMapper
import me.rerere.rikkihub.desktop.web.configureDesktopWebApi
import me.rerere.rikkihub.web.startWebServer
import okhttp3.OkHttpClient
import org.slf4j.LoggerFactory
import java.io.File
import java.net.BindException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

data class DesktopCliArgs(
    val explicitPort: Int? = null,
    val dataDir: String? = null,
    val openBrowser: Boolean = false,
    val stdinWatchdog: Boolean = false,
) {
    companion object {
        const val DEFAULT_PORT = 18765
        const val MAX_AUTO_PORT = 18799

        fun parse(args: Array<String>): DesktopCliArgs {
            var explicitPort: Int? = null
            var dataDir: String? = null
            var openBrowser = false
            var stdinWatchdog = false

            var i = 0
            while (i < args.size) {
                when (val arg = args[i]) {
                    "--port" -> {
                        val next = args.getOrNull(++i)
                            ?: throw IllegalArgumentException("Missing value for --port")
                        val parsed = next.toIntOrNull()
                            ?: throw IllegalArgumentException("Invalid port: $next")
                        if (parsed !in 0..65535) {
                            throw IllegalArgumentException("Port out of range (0..65535): $parsed")
                        }
                        explicitPort = parsed
                    }

                    "--data-dir" -> {
                        val next = args.getOrNull(++i)
                            ?: throw IllegalArgumentException("Missing value for --data-dir")
                        if (next.isBlank()) throw IllegalArgumentException("--data-dir must not be blank")
                        dataDir = next
                    }

                    "--open-browser" -> openBrowser = true
                    "--stdin-watchdog" -> stdinWatchdog = true
                    else -> {
                        when {
                            arg.startsWith("--port=") -> {
                                val parsed = arg.removePrefix("--port=").toIntOrNull()
                                    ?: throw IllegalArgumentException("Invalid port: $arg")
                                if (parsed !in 0..65535) {
                                    throw IllegalArgumentException("Port out of range (0..65535): $parsed")
                                }
                                explicitPort = parsed
                            }

                            arg.startsWith("--data-dir=") -> {
                                val raw = arg.removePrefix("--data-dir=")
                                if (raw.isBlank()) throw IllegalArgumentException("--data-dir must not be blank")
                                dataDir = raw
                            }

                            else -> throw IllegalArgumentException("Unknown option: $arg")
                        }
                    }
                }
                i++
            }

            return DesktopCliArgs(
                explicitPort = explicitPort,
                dataDir = dataDir,
                openBrowser = openBrowser,
                stdinWatchdog = stdinWatchdog,
            )
        }
    }
}

/**
 * Self-contained pure-JVM desktop Ktor server, storage stack, and chat coordinator.
 *
 * Binds strictly to `127.0.0.1`, supports default port auto-increment (`18765..18799`, fallback `0`),
 * enforces ordered graceful shutdown (cancel active generations & await retention -> stop SSE &
 * reject new calls -> SQLite WAL checkpoint & close -> stop Netty), and produces the single-line
 * ready JSON payload for stdout/sidecar discovery.
 */
class DesktopServer private constructor(
    val dataDir: Path,
    val port: Int,
    val database: DesktopDatabase,
    val identityStore: DesktopIdentityStore,
    val settingsStore: DesktopSettingsStore,
    val ftsIndex: DesktopFtsIndex,
    val draftStore: DesktopDraftStore,
    val conversationStore: DesktopConversationStore,
    val fileStore: DesktopFileStore,
    val fileUrlMapper: DesktopFileUrlMapper,
    val providerManager: ProviderManager,
    val coordinator: DesktopChatCoordinator,
    private val okHttpClient: OkHttpClient,
    private val engine: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>,
    private val shuttingDown: AtomicBoolean,
    private val shutdownSignal: MutableStateFlow<Boolean>,
    private val shutdownComplete: CompletableDeferred<Unit>,
) {
    private val logger = LoggerFactory.getLogger(DesktopServer::class.java)
    private val shutdownStarted = AtomicBoolean(false)

    val url: String get() = "http://127.0.0.1:$port"
    val deviceId: String get() = identityStore.deviceId

    fun readyEventJson(): String = buildJsonObject {
        put("event", "ready")
        put("url", url)
        put("port", port)
        put("dataDir", dataDir.toAbsolutePath().normalize().toString())
        put("deviceId", deviceId)
    }.toString()

    /** Triggers asynchronous graceful shutdown (safe to call from HTTP handlers, hooks, or watchdogs). */
    fun requestShutdownAsync() {
        if (!shutdownStarted.compareAndSet(false, true)) return
        thread(name = "desktop-shutdown", isDaemon = false) {
            runBlocking(Dispatchers.IO) {
                executeShutdownSequence()
            }
        }
    }

    /** Synchronously executes graceful shutdown if not already finished. */
    suspend fun shutdown() {
        if (shutdownStarted.compareAndSet(false, true)) {
            executeShutdownSequence()
        } else {
            shutdownComplete.await()
        }
    }

    suspend fun awaitShutdown() {
        shutdownComplete.await()
    }

    private suspend fun executeShutdownSequence() {
        try {
            // 1. Cancel in-flight generations and wait for NonCancellable retention persistence (max 5s).
            runCatching { coordinator.shutdown(gracePeriodMs = 5_000L) }
                .onFailure { logger.warn("Error waiting for active generations during shutdown", it) }

            // 2. Reject new requests and close active SSE connections.
            shuttingDown.set(true)
            shutdownSignal.value = true

            // 3. Flush WAL checkpoint (TRUNCATE) and close SQLite connections cleanly.
            runCatching { database.walCheckpointAndClose() }
                .onFailure { logger.warn("Error checkpointing/closing SQLite during shutdown", it) }

            // 4. Stop Netty engine and release OkHttp threads.
            runCatching { engine.stop(gracePeriodMillis = 500L, timeoutMillis = 2_000L) }
                .onFailure { logger.warn("Error stopping Netty engine", it) }
            runCatching {
                okHttpClient.dispatcher.executorService.shutdownNow()
                okHttpClient.connectionPool.evictAll()
            }
        } finally {
            shutdownComplete.complete(Unit)
        }
    }

    companion object {
        const val LOOPBACK_HOST = "127.0.0.1"

        fun start(
            dataDir: Path,
            explicitPort: Int? = null,
            defaultStartPort: Int = DesktopCliArgs.DEFAULT_PORT,
            defaultMaxPort: Int = DesktopCliArgs.MAX_AUTO_PORT,
        ): DesktopServer {
            val logger = LoggerFactory.getLogger(DesktopServer::class.java)
            val normalizedDataDir = dataDir.toAbsolutePath().normalize()
            Files.createDirectories(normalizedDataDir)
            val cacheDir = normalizedDataDir.resolve("cache").toFile().apply { mkdirs() }
            val authSecretDir = normalizedDataDir.resolve("web-auth").toFile().apply { mkdirs() }

            val database = DesktopDatabase(normalizedDataDir)
            var okHttpClient: OkHttpClient? = null
            try {
                val identityStore = DesktopIdentityStore(normalizedDataDir).apply { loadOrCreate() }
                val ftsIndex = DesktopFtsIndex(database)
                val settingsStore = DesktopSettingsStore(database)
                val draftStore = DesktopDraftStore(database)
                val conversationStore = DesktopConversationStore(database, identityStore, ftsIndex)
                val fileStore = DesktopFileStore(
                    database = database,
                    dataDir = normalizedDataDir,
                    conversationReferencedPaths = conversationStore::referencedUploadRelativePaths,
                    conversationReferencedIds = conversationStore::referencedUploadIds,
                    draftReferencedPaths = draftStore::referencedUploadPaths,
                    draftReferencedIds = draftStore::referencedUploadIds,
                )
                val fileUrlMapper = DesktopFileUrlMapper(fileStore)

                // Plain OkHttpClient without HttpLoggingInterceptor (no secret leaks) and
                // without any loopback/LAN/HTTP restrictions.
                val client = OkHttpClient.Builder()
                    .connectTimeout(30, TimeUnit.SECONDS)
                    .readTimeout(5, TimeUnit.MINUTES)
                    .writeTimeout(60, TimeUnit.SECONDS)
                    .callTimeout(0, TimeUnit.MILLISECONDS)
                    .build()
                okHttpClient = client

                val providerManager = ProviderManager(
                    client = client,
                    cacheDir = cacheDir,
                    identityDir = identityStore.identityDir.toFile(),
                )
                val coordinator = DesktopChatCoordinator(
                    conversationStore = conversationStore,
                    settingsStore = settingsStore,
                    providerManager = providerManager,
                    fileUrlMapper = fileUrlMapper,
                )

                val shuttingDown = AtomicBoolean(false)
                val shutdownSignal = MutableStateFlow(false)
                val shutdownComplete = CompletableDeferred<Unit>()
                var serverRef: DesktopServer? = null

                val candidatePorts = buildList {
                    if (explicitPort != null) {
                        add(explicitPort)
                    } else {
                        for (p in defaultStartPort..defaultMaxPort) add(p)
                        add(0)
                    }
                }

                var boundEngine: EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration>? = null
                var actualPort = -1
                var lastBindError: Throwable? = null

                for (candidate in candidatePorts) {
                    val engine = startWebServer(port = candidate, host = LOOPBACK_HOST) {
                        configureDesktopWebApi(
                            settingsStore = settingsStore,
                            conversationStore = conversationStore,
                            ftsIndex = ftsIndex,
                            draftStore = draftStore,
                            fileStore = fileStore,
                            fileUrlMapper = fileUrlMapper,
                            providerManager = providerManager,
                            coordinator = coordinator,
                            authSecretDir = authSecretDir,
                            shuttingDown = shuttingDown,
                            shutdownSignal = shutdownSignal,
                            onShutdownRequested = { serverRef?.requestShutdownAsync() },
                        )
                    }
                    try {
                        engine.start(wait = false)
                        actualPort = runBlocking { engine.engine.resolvedConnectors().first().port }
                        boundEngine = engine
                        break
                    } catch (t: Throwable) {
                        runCatching { engine.stop(0L, 500L) }
                        if (explicitPort == null && t.hasBindException()) {
                            logger.info("Port {} unavailable, trying next port", candidate)
                            lastBindError = t
                            continue
                        }
                        throw t
                    }
                }

                val finalEngine = boundEngine
                    ?: throw IllegalStateException("Failed to bind desktop server", lastBindError)

                val instance = DesktopServer(
                    dataDir = normalizedDataDir,
                    port = actualPort,
                    database = database,
                    identityStore = identityStore,
                    settingsStore = settingsStore,
                    ftsIndex = ftsIndex,
                    draftStore = draftStore,
                    conversationStore = conversationStore,
                    fileStore = fileStore,
                    fileUrlMapper = fileUrlMapper,
                    providerManager = providerManager,
                    coordinator = coordinator,
                    okHttpClient = client,
                    engine = finalEngine,
                    shuttingDown = shuttingDown,
                    shutdownSignal = shutdownSignal,
                    shutdownComplete = shutdownComplete,
                )
                serverRef = instance
                logger.info("RikkiHub desktop server listening on {}", instance.url)
                return instance
            } catch (t: Throwable) {
                runCatching {
                    okHttpClient?.dispatcher?.executorService?.shutdownNow()
                    okHttpClient?.connectionPool?.evictAll()
                }
                runCatching { database.close() }
                throw t
            }
        }

        private fun Throwable.hasBindException(): Boolean =
            generateSequence(this) { it.cause }.take(12).any { it is BindException }
    }
}

fun main(args: Array<String>) {
    // Redirect all SLF4J Simple logs to stderr BEFORE any LoggerFactory initialization so stdout
    // remains 100% clean and carries ONLY the single-line ready JSON event.
    System.setProperty("org.slf4j.simpleLogger.logFile", "System.err")
    if (System.getProperty("org.slf4j.simpleLogger.defaultLogLevel").isNullOrBlank()) {
        System.setProperty("org.slf4j.simpleLogger.defaultLogLevel", "info")
    }

    val cliArgs = try {
        DesktopCliArgs.parse(args)
    } catch (e: IllegalArgumentException) {
        System.err.println("Error: ${e.message}")
        kotlin.system.exitProcess(2)
    }

    val dataDir = resolveDesktopDataDir(cliDataDir = cliArgs.dataDir)
    val server = try {
        DesktopServer.start(dataDir = dataDir, explicitPort = cliArgs.explicitPort)
    } catch (t: Throwable) {
        System.err.println("Failed to start RikkiHub desktop server: ${t.message}")
        kotlin.system.exitProcess(1)
    }

    Runtime.getRuntime().addShutdownHook(
        Thread({
            runBlocking { server.shutdown() }
        }, "desktop-signal-hook"),
    )

    if (cliArgs.stdinWatchdog) {
        thread(name = "desktop-stdin-watchdog", isDaemon = true) {
            try {
                while (System.`in`.read() != -1) {
                    // Drain any stdin bytes until EOF
                }
            } catch (_: Throwable) {
                // Pipe closed or stream broken -> trigger graceful shutdown
            } finally {
                server.requestShutdownAsync()
            }
        }
    }

    // Emit the single-line ready JSON on stdout and flush immediately.
    System.out.println(server.readyEventJson())
    System.out.flush()

    if (cliArgs.openBrowser) {
        runCatching {
            ProcessBuilder("xdg-open", server.url)
                .redirectOutput(ProcessBuilder.Redirect.DISCARD)
                .redirectError(ProcessBuilder.Redirect.DISCARD)
                .start()
        }
    }

    runBlocking {
        server.awaitShutdown()
    }
}
