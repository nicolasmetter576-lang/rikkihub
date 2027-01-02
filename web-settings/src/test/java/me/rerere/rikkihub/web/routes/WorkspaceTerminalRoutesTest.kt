package me.rerere.rikkihub.web.routes

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.server.application.Application
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import io.ktor.util.AttributeKey
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketExtension
import io.ktor.websocket.WebSocketExtensionFactory
import io.ktor.websocket.WebSocketExtensionHeader
import io.ktor.websocket.close
import io.ktor.websocket.readBytes
import io.ktor.websocket.send
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.startWebServer
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspacePendingCloses
import me.rerere.workspace.WorkspacePty
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import java.io.File
import java.io.IOException
import java.lang.reflect.Proxy
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets

/** Drives both real terminal routes with the real session manager; only the PTY is fake. */
@RunWith(Parameterized::class)
class WorkspaceTerminalRoutesTest(private val target: TerminalRoute) {
    enum class TerminalRoute(val ownerId: String, private val prefix: String) {
        SHARED(WorkspaceRuntimeIds.SHARED_CLI_HOST_ID, "/api/workspace-runtimes/shared"),
        WORKSPACE("ws-1", "/api/workspaces/ws-1");

        val other: TerminalRoute get() = entries.first { it != this }

        fun path(sessionId: String) = "$prefix/terminal/sessions/$sessionId"
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun routes(): List<TerminalRoute> = TerminalRoute.entries
    }

    @get:Rule
    val temp = TemporaryFolder()

    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ptys = mutableListOf<BlockingPty>()
    private lateinit var repository: WorkspaceRepository
    private lateinit var settings: SettingsStore
    private lateinit var manager: WebWorkspaceTerminalManager

    /**
     * [read] parks its thread like the native PTY: only the command ending or [close] releases it.
     * With [blockWrites], [write] parks too, like a foreground program that never reads its input.
     */
    private class BlockingPty(
        blockWrites: Boolean = false,
        private val closeReleasesWrite: Boolean = true,
    ) : WorkspacePty {
        val writeGate = CountDownLatch(if (blockWrites) 1 else 0)
        val writeEntered = CompletableDeferred<Unit>()
        private val output = LinkedBlockingQueue<ByteArray>()
        private val exit = CompletableDeferred<Int>()
        val readEntered = CompletableDeferred<Unit>()

        /** The manager waits for the exit only after it has dropped the session. */
        val exitAwaited = CompletableDeferred<Unit>()
        val input = Channel<String>(Channel.UNLIMITED)
        val sizes = Channel<Pair<Int, Int>>(Channel.UNLIMITED)

        fun print(text: String) = output.put(text.toByteArray())

        fun exitCommand() {
            exit.complete(0)
            output.put(ByteArray(0))
        }

        override val exitCode: Int? get() = if (exit.isCompleted) 0 else null

        override suspend fun write(bytes: ByteArray) {
            writeEntered.complete(Unit)
            withContext(Dispatchers.IO) { writeGate.await() }
            input.send(bytes.decodeToString())
        }

        override fun available(): Int = 0

        override fun read(buffer: ByteArray): Int {
            readEntered.complete(Unit)
            val chunk = output.take()
            if (chunk.isEmpty()) {
                output.put(chunk)
                return -1
            }
            chunk.copyInto(buffer)
            return chunk.size
        }

        override fun resize(rows: Int, columns: Int) {
            sizes.trySend(rows to columns)
        }

        override suspend fun awaitExit(): Int {
            exitAwaited.complete(Unit)
            return exit.await()
        }

        override suspend fun awaitClosed(timeoutMillis: Long): Boolean =
            withTimeoutOrNull(timeoutMillis) { exit.await() } != null

        /** Like the native PTY, unread output is gone once it is closed. */
        override fun close() {
            output.clear()
            if (closeReleasesWrite) writeGate.countDown()
            exitCommand()
        }
    }

    private class Terminal(val live: WebWorkspaceTerminalManager.LiveSession, val pty: BlockingPty)

    @Before
    fun setUp() {
        val base = temp.root
        val dao = Proxy.newProxyInstance(
            WorkspaceDAO::class.java.classLoader,
            arrayOf(WorkspaceDAO::class.java),
        ) { _, method, _ -> error("Unexpected ${method.name}") } as WorkspaceDAO
        val workspaces = WorkspaceManager(base)
        val backend = LocalWorkspaceBackend(workspaces, RootfsInstaller(workspaces), File("/nonexistent-native"), null)
        val dataStore = PreferenceDataStoreFactory.create(scope = scope) { File(base, "settings.preferences_pb") }
        settings = SettingsStore.forTesting(
            dataStore,
            MutationRuntime(File(base, "mutation"), File(base, "restore.marker")),
            scope,
        )
        repository = WorkspaceRepository(dao, backend, settings)
        manager = WebWorkspaceTerminalManager(
            object : ContextWrapper(null) {
                override fun getApplicationContext(): Context = this
            },
            repository,
        )
    }

    @After
    fun tearDown() {
        ptys.forEach { it.close() }
        scope.cancel()
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> managerField(name: String): T =
        WebWorkspaceTerminalManager::class.java.getDeclaredField(name)
            .apply { isAccessible = true }
            .get(manager) as T

    /** The shared host can only be opened through native code, so sessions go straight into the manager. */
    private fun openTerminal(owner: TerminalRoute = target, pty: BlockingPty = BlockingPty()): Terminal {
        ptys += pty
        val live = WebWorkspaceTerminalManager.LiveSession(
            id = UUID.randomUUID().toString(),
            workspaceId = owner.ownerId,
            createdAt = 0L,
            cols = 80,
            rows = 24,
            pty = pty,
        )
        managerField<MutableMap<String, WebWorkspaceTerminalManager.LiveSession>>("sessions")[live.id] = live
        return Terminal(live, pty)
    }

    private fun Application.terminalApi() {
        routing { route("/api") { workspaceRoutes(repository, manager, settings) } }
    }

    private fun terminalTest(block: suspend HttpClient.() -> Unit) = testApplication {
        application {
            install(WebSockets)
            terminalApi()
        }
        try {
            createClient { install(ClientWebSockets) }.block()
        } finally {
            // A stuck read would otherwise hold up the server shutdown.
            ptys.forEach { it.close() }
        }
    }

    private suspend fun <T> waitFor(what: String, block: suspend () -> T): T = try {
        withTimeout(10_000L) { block() }
    } catch (error: TimeoutCancellationException) {
        throw AssertionError("Timed out waiting for $what", error)
    }

    private suspend fun HttpClient.connect(terminal: Terminal, through: TerminalRoute = target) =
        webSocketSession("ws://localhost${through.path(terminal.live.id)}")

    private suspend fun DefaultClientWebSocketSession.nextOutput(): String =
        waitFor("terminal output") { incoming.receive().readBytes().decodeToString() }

    private suspend fun assertReleased(terminal: Terminal) {
        waitFor("the session to be closed") { terminal.pty.exitAwaited.await() }
        assertThrows(NotFoundException::class.java) { manager.get(terminal.live.id) }
        val pending = managerField<WorkspacePendingCloses<*>>("pendingCloses")
        waitFor("the pending close to drain") { while (!pending.isEmpty()) delay(10) }
    }

    @Test
    fun `command ending delivers its last output and closes with the shell exited reason`() = terminalTest {
        val terminal = openTerminal()
        val session = connect(terminal)
        terminal.pty.print("bye")
        terminal.pty.exitCommand()

        assertEquals("bye", session.nextOutput())
        assertEquals(
            CloseReason(CloseReason.Codes.NORMAL, "Shell exited"),
            waitFor("the close reason") { session.closeReason.await() },
        )
        assertReleased(terminal)
    }

    @Test
    fun `client closing first releases a terminal blocked in read`() = terminalTest {
        val terminal = openTerminal()
        val session = connect(terminal)
        waitFor("the terminal read") { terminal.pty.readEntered.await() }
        assertTrue(terminal.live.attached.get())

        session.close()

        assertReleased(terminal)
    }

    @Test
    fun `resize is clamped and malformed control frames are ignored`() = terminalTest {
        val terminal = openTerminal()
        val session = connect(terminal)
        suspend fun nextSize() = waitFor("a resize") { terminal.pty.sizes.receive() }

        session.send("""{"type":"resize","cols":100,"rows":30}""")
        assertEquals(30 to 100, nextSize())
        session.send("""{"type":"resize","cols":9999,"rows":1}""")
        assertEquals(8 to 300, nextSize())
        session.send("""{"type":"resize","cols":1,"rows":9999}""")
        assertEquals(120 to 20, nextSize())

        listOf(
            "not json",
            "[]",
            """{"type":"resize","cols":100}""",
            """{"type":"resize","cols":"wide","rows":30}""",
            """{"type":"other","cols":100,"rows":30}""",
        ).forEach { session.send(it) }
        // Frames are handled in order, so this input arriving means the bad ones were already consumed.
        session.send("ls\n".toByteArray())
        assertEquals("ls\n", waitFor("terminal input") { terminal.pty.input.receive() })
        assertTrue(terminal.pty.sizes.tryReceive().isFailure)

        session.close()
        assertReleased(terminal)
    }

    @Test
    fun `session of another owner is rejected and stays usable`() = terminalTest {
        val terminal = openTerminal(owner = target.other)

        val rejected = connect(terminal, through = target)
        assertEquals(
            CloseReason(CloseReason.Codes.CANNOT_ACCEPT, "Workspace mismatch"),
            waitFor("the rejection") { rejected.closeReason.await() },
        )
        assertSame(terminal.live, manager.get(terminal.live.id))
        assertFalse(terminal.live.attached.get())
        assertNull(terminal.pty.exitCode)

        val accepted = connect(terminal, through = target.other)
        terminal.pty.print("still here")
        assertEquals("still here", accepted.nextOutput())
        accepted.close()
        assertReleased(terminal)
    }

    @Test
    fun `connection dropped without a close frame releases the session`() = runBlocking<Unit> {
        val terminal = openTerminal()
        val server = startWebServer(0, "127.0.0.1") { terminalApi() }.start(wait = false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            Socket("127.0.0.1", port).use { socket ->
                socket.upgrade(terminal)
                waitFor("the terminal read") { terminal.pty.readEntered.await() }
            }
            assertReleased(terminal)
        } finally {
            terminal.pty.close()
            server.stop(0, 500)
        }
    }

    @Test
    fun `peer that stops answering pings releases an idle terminal`() = runBlocking<Unit> {
        val terminal = openTerminal()
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") {
            install(WebSockets) {
                pingPeriodMillis = 200
                timeoutMillis = 200
            }
            terminalApi()
        }.start(wait = false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            // The socket stays open but never answers a ping, like a laptop that went to sleep.
            Socket("127.0.0.1", port).use { socket ->
                socket.upgrade(terminal)
                waitFor("the terminal read") { terminal.pty.readEntered.await() }
                assertReleased(terminal)
            }
        } finally {
            terminal.pty.close()
            server.stop(0, 500)
        }
    }

    /** Fails every terminal output frame, as a send on a lost connection does. */
    private class FailingOutput : WebSocketExtension<Unit> {
        companion object : WebSocketExtensionFactory<Unit, FailingOutput> {
            override val key = AttributeKey<FailingOutput>("failing-output")
            override val rsv1 = false
            override val rsv2 = false
            override val rsv3 = false
            override fun install(config: Unit.() -> Unit) = FailingOutput()
        }

        override val factory = Companion
        override val protocols = listOf(WebSocketExtensionHeader("failing-output", emptyList()))
        override fun clientNegotiation(negotiatedProtocols: List<WebSocketExtensionHeader>) = true
        override fun serverNegotiation(requestedProtocols: List<WebSocketExtensionHeader>) = protocols
        override fun processIncomingFrame(frame: Frame) = frame
        override fun processOutgoingFrame(frame: Frame): Frame =
            if (frame is Frame.Binary) throw IOException("connection lost") else frame
    }

    private fun Socket.sendFrame(opcode: Int, payload: ByteArray) = getOutputStream().write(
        byteArrayOf((0x80 or opcode).toByte(), (0x80 or payload.size).toByte(), 0, 0, 0, 0) + payload,
    )

    /** Leaves [pty] blocked in a write, runs [end], and expects the session to go while the socket stays open. */
    private fun blockedWriteTest(
        pty: BlockingPty = BlockingPty(blockWrites = true),
        webSockets: WebSockets.WebSocketOptions.() -> Unit = {},
        end: (Socket) -> Unit,
    ) = runBlocking<Unit> {
        val terminal = openTerminal(pty = pty)
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") {
            install(WebSockets, webSockets)
            terminalApi()
        }.start(wait = false)
        try {
            val port = server.engine.resolvedConnectors().single().port
            Socket("127.0.0.1", port).use { socket ->
                socket.upgrade(terminal)
                socket.sendFrame(opcode = 0x2, payload = "pasted".toByteArray())
                waitFor("the blocked write") { pty.writeEntered.await() }
                end(socket)
                assertReleased(terminal)
            }
        } finally {
            pty.writeGate.countDown()
            pty.close()
            server.stop(0, 500)
        }
    }

    private fun Socket.sendClose() = sendFrame(opcode = 0x8, payload = byteArrayOf(0x03, 0xE8.toByte()))

    @Test
    fun `failed send releases a terminal blocked in write`() {
        val pty = BlockingPty(blockWrites = true)
        blockedWriteTest(pty, webSockets = { extensions { install(FailingOutput) } }) { pty.print("echo") }
    }

    @Test
    fun `peer that stops answering pings releases a terminal blocked in write`() = blockedWriteTest(
        webSockets = {
            pingPeriodMillis = 200
            timeoutMillis = 200
        },
    ) {}

    @Test
    fun `client closing first releases a terminal blocked in write`() = blockedWriteTest { it.sendClose() }

    @Test
    fun `write that outlives the close does not keep the session`() = blockedWriteTest(
        BlockingPty(blockWrites = true, closeReleasesWrite = false),
    ) { it.sendClose() }

    private fun Socket.upgrade(terminal: Terminal) {
        soTimeout = 10_000
        getOutputStream().write(
            listOf(
                "GET ${target.path(terminal.live.id)} HTTP/1.1",
                "Host: 127.0.0.1:$port",
                "Connection: Upgrade",
                "Upgrade: websocket",
                "Sec-WebSocket-Version: 13",
                "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==",
                "",
                "",
            ).joinToString("\r\n").toByteArray(),
        )
        assertEquals("HTTP/1.1 101 Switching Protocols", getInputStream().bufferedReader().readLine())
    }
}
