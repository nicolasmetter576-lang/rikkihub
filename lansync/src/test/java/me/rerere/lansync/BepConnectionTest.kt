package me.rerere.lansync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Our connection against itself over loopback TLS. */
class BepConnectionTest {
    private val serverIdentity = Identity.generate()
    private val clientIdentity = Identity.generate()
    private fun hello(name: String) = Hello(name, "rikkihub", "test", 1, System.currentTimeMillis() * 1_000_000)
    private val emptyConfig = ClusterConfig(emptyList())

    private fun pair(
        clientPing: Duration = BepConnection.PING_INTERVAL,
        serverReceiveTimeout: Duration = BepConnection.RECEIVE_TIMEOUT,
        block: suspend CoroutineScope.(client: BepConnection, server: BepConnection) -> Unit,
    ) = runBlocking {
        BepConnection.listen(serverIdentity, 0, InetAddress.getLoopbackAddress()).use { listener ->
            val accepted = async { BepConnection.accept(listener, serverIdentity, hello("server")) }
            val client = BepConnection.dial(
                InetSocketAddress(InetAddress.getLoopbackAddress(), listener.localPort),
                clientIdentity, hello("client"), serverIdentity.deviceId, pingInterval = clientPing,
            )
            val pending = accepted.await()
            assertEquals(clientIdentity.deviceId, pending.peerId)
            assertEquals("client", pending.peerHello.deviceName)
            val server = pending.start(receiveTimeout = serverReceiveTimeout)
            try {
                withTimeout(30.seconds) { block(client, server) }
            } finally {
                client.close("test done")
                server.close("test done")
            }
        }
    }

    @Test
    fun `both sides learn each other's device ID and Hello`() = pair { client, _ ->
        assertEquals(serverIdentity.deviceId, client.peerId)
        assertEquals("server", client.peerHello.deviceName)
        assertEquals(1, client.peerHello.numConnections)
    }

    @Test
    fun `nothing but ClusterConfig may go first`() = pair { client, _ ->
        assertThrows(IllegalStateException::class.java) { runBlocking { client.send(Index("f", emptyList(), 0)) } }
    }

    @Test
    fun `messages arrive in order and a request gets its response`() = pair { client, server ->
        client.send(emptyConfig)
        server.send(emptyConfig)
        assertEquals(emptyConfig, server.incoming.receive())
        assertEquals(emptyConfig, client.incoming.receive())

        client.send(IndexUpdate("f", emptyList(), lastSequence = 2, prevSequence = 1))
        assertEquals(IndexUpdate("f", emptyList(), 2, 1), server.incoming.receive())

        val hash = ByteArray(32) { it.toByte() }
        val answer = async { client.request("f", "dir/a.txt", offset = 0, size = 5, hash = hash, blockNo = 0) }
        val request = server.incoming.receive() as Request
        assertEquals("dir/a.txt", request.name)
        assertArrayEquals(hash, request.hash)
        server.send(Response(request.id, "hello".encodeToByteArray(), ErrorCode.NO_ERROR))
        assertEquals("hello", answer.await().data.decodeToString())
    }

    @Test
    fun `a Close from the peer ends the connection and fails pending requests`() = pair { client, server ->
        client.send(emptyConfig)
        server.send(emptyConfig)
        server.incoming.receive()
        client.incoming.receive()

        val pending = async { runCatching { client.request("f", "a", 0, 1, ByteArray(32), 0) } }
        server.incoming.receive()
        server.close("bye")
        val cause = client.closed.await()
        assertTrue(cause is BepClosedException && cause.byPeer && cause.reason == "bye")
        assertTrue(pending.await().exceptionOrNull() is BepClosedException)
        assertTrue(client.incoming.receiveCatching().isClosed)
        assertThrows(IllegalStateException::class.java) { runBlocking { client.send(Ping) } }
    }

    @Test
    fun `pings keep a quiet connection open and silence times it out`() {
        pair(clientPing = 200.milliseconds, serverReceiveTimeout = 1.seconds) { client, server ->
            client.send(emptyConfig)
            server.send(emptyConfig)
            delay(2_500)
            assertFalse("pinged connection closed: ${server.closed}", server.closed.isCompleted)
        }
        pair(serverReceiveTimeout = 1.seconds) { client, server ->
            client.send(emptyConfig)
            assertTrue(server.closed.await() is BepTimeoutException)
        }
    }

    @Test
    fun `dialing checks the peer's device ID before sending anything`() {
        runBlocking {
            BepConnection.listen(serverIdentity, 0, InetAddress.getLoopbackAddress()).use { listener ->
                val accepted = async { runCatching { BepConnection.accept(listener, serverIdentity, hello("server")) } }
                val result = runCatching {
                    BepConnection.dial(
                        InetSocketAddress(InetAddress.getLoopbackAddress(), listener.localPort),
                        clientIdentity, hello("client"), Identity.generate().deviceId,
                    )
                }
                assertTrue(result.exceptionOrNull() is BepProtocolException)
                assertTrue("server must not get a Hello", accepted.await().isFailure)
            }
        }
    }

    @Test
    fun `file names must be canonical and stay inside the folder`() {
        listOf("a", "a/b.txt", "a b/c", ".hidden", "..a", "a..").forEach { BepConnection.checkFilename(it) }
        listOf("", ".", "..", "/a", "../a", "a/../b", "a/./b", "./a", "a//b", "a/", "a/..").forEach { name ->
            assertThrows("\"$name\"", BepProtocolException::class.java) { BepConnection.checkFilename(name) }
        }
    }

    @Test
    fun `cancelling dial mid-handshake closes the socket promptly and does not leak it`() {
        runBlocking {
            ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
                val accepted = async(Dispatchers.IO) { server.accept() }
                val job = launch {
                    runCatching {
                        BepConnection.dial(
                            InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort),
                            clientIdentity, hello("client"), serverIdentity.deviceId,
                        )
                    }
                }
                val peerSocket = withTimeout(5.seconds) { accepted.await() }
                peerSocket.use { sock ->
                    // Let the client enter TLS handshake, then cancel immediately.
                    delay(100)
                    withTimeout(3.seconds) { job.cancelAndJoin() }
                    sock.soTimeout = 2_000
                    // Drain any ClientHello bytes the client already wrote; the peer must see EOF immediately.
                    val buf = ByteArray(4096)
                    var eof = false
                    val deadline = System.nanoTime() + 2_000_000_000L
                    while (System.nanoTime() < deadline) {
                        val n = runCatching { sock.getInputStream().read(buf) }.getOrDefault(-1)
                        if (n == -1) {
                            eof = true
                            break
                        }
                    }
                    assertTrue("cancelled dial leaked an open TCP socket", eof)
                }
            }
        }
    }

    @Test
    fun `tlsContext caches SSLContext per identity and isolates different identities`() {
        val first = BepConnection.tlsContext(clientIdentity)
        val second = BepConnection.tlsContext(clientIdentity)
        val reloaded = Identity.load(clientIdentity.privateKeyPkcs8(), clientIdentity.certificate.encoded)
        val fromReloaded = BepConnection.tlsContext(reloaded)
        val other = BepConnection.tlsContext(serverIdentity)

        assertSame("repeated calls with same identity should reuse SSLContext", first, second)
        assertSame("reloaded identical key/cert should reuse cached SSLContext", first, fromReloaded)
        assertNotSame("distinct identity must get its own SSLContext", first, other)
    }
}
