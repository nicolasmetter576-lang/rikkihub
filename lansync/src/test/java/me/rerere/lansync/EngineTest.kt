package me.rerere.lansync

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.time.Duration.Companion.seconds

/** Our engine without Syncthing: two engines syncing each other (S17), and a hand-driven peer for Request rules. */
class EngineTest {
    private class Node(val name: String) {
        val identity = Identity.generate()
        val port = SyncthingRig.freePort()
        val root: File = Files.createTempDirectory("lansync-$name").toFile()
        val indexDir: File = Files.createTempDirectory("lansync-$name-index").toFile()
        val engine = SyncEngine(identity, name, "test", port, InetAddress.getLoopbackAddress(), dialInterval = 1.seconds)
        val status get() = engine.status.value.folders[F]
    }

    @Test
    fun `S17a two engines sync creates, edits and deletes both ways`() = twoEngines { a, b ->
        write(a.root, "x/a.txt", "from a")
        a.engine.scan(F)
        converge(a, b)
        assertEquals("from a", File(b.root, "x/a.txt").readText())

        write(b.root, "x/a.txt", "edited on b")
        write(b.root, "b.txt", "")
        File(b.root, "empty-dir").mkdirs()
        b.engine.scan(F)
        converge(a, b)
        assertEquals("edited on b", File(a.root, "x/a.txt").readText())
        assertTrue(File(a.root, "empty-dir").isDirectory)

        File(a.root, "x").deleteRecursively()
        a.engine.scan(F)
        converge(a, b)
        assertFalse(File(b.root, "x").exists())
    }

    @Test
    fun `S17b concurrent edits between two engines leave one conflict copy`() = twoEngines { a, b ->
        write(a.root, "n.md", "base", mtime = System.currentTimeMillis() - 120_000)
        a.engine.scan(F)
        converge(a, b)
        a.engine.setPaused(F, true)
        delay(500)
        write(a.root, "n.md", "a edit", mtime = System.currentTimeMillis() + 60_000)
        a.engine.scan(F)
        write(b.root, "n.md", "b edit", mtime = System.currentTimeMillis() - 60_000)
        b.engine.scan(F)
        a.engine.setPaused(F, false)
        converge(a, b)
        assertEquals("a edit", File(b.root, "n.md").readText())
        val copies = SyncScenarioTest.conflicts(b.root)
        assertEquals(copies.toString(), 1, copies.size)
        assertTrue(copies[0].contains(a.identity.deviceId.shortString))
        assertEquals("b edit", File(b.root, copies[0]).readText())
    }

    @Test
    fun `S17c simultaneous dialling settles on one stable connection`() = twoEngines { a, b ->
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline && !(connected(a, b) && connected(b, a))) delay(100)
        assertTrue("never connected", connected(a, b) && connected(b, a))
        // Stays up: every check over the next few seconds sees the connection, and data still flows.
        repeat(20) {
            delay(200)
            assertTrue("connection dropped", connected(a, b) && connected(b, a))
        }
        write(a.root, "after.txt", "x")
        a.engine.scan(F)
        converge(a, b)
    }

    @Test
    fun `requests are answered with Syncthing's checks and error codes`() = withPeer { node, peer ->
        write(node.root, "a.txt", "hello")
        write(node.root, ".stignore", "secret*\n")
        write(node.root, "secret.txt", "s")
        write(node.root, "real/f.txt", "f")
        Files.createSymbolicLink(File(node.root, "ln").toPath(), File("real").toPath())
        node.engine.scan(F)
        val hello = sha("hello")

        suspend fun ask(name: String, hash: ByteArray = hello, folder: String = F, offset: Long = 0, size: Int = 5) =
            withTimeout(10.seconds) { peer.request(folder, name, offset, size, hash, 0) }

        ask("a.txt").let {
            assertEquals(ErrorCode.NO_ERROR, it.code)
            assertArrayEquals("hello".toByteArray(), it.data)
        }
        assertEquals("hash mismatch", ErrorCode.NO_SUCH_FILE, ask("a.txt", hash = sha("other")).code)
        assertEquals(ErrorCode.NO_SUCH_FILE, ask("missing.txt").code)
        assertEquals("ignored", ErrorCode.INVALID_FILE, ask("secret.txt", hash = sha("s"), size = 1).code)
        assertEquals("internal", ErrorCode.INVALID_FILE, ask(".stignore").code)
        assertEquals("through a symlink", ErrorCode.NO_SUCH_FILE, ask("ln/f.txt", hash = sha("f"), size = 1).code)
        assertEquals("negative offset", ErrorCode.INVALID_FILE, ask("a.txt", offset = -1).code)
        assertEquals("unknown folder", ErrorCode.GENERIC, ask("a.txt", folder = "nope").code)
        // Not scanned yet: the bytes on disk decide, not the index.
        write(node.root, "later.txt", "hello")
        assertEquals(ErrorCode.NO_ERROR, ask("later.txt").code)
        // A short read at the end of the file is fine as long as the hash matches what was read.
        assertEquals(ErrorCode.NO_ERROR, ask("a.txt", size = 1000).code)

        node.engine.setPaused(F, true)
        assertEquals("paused", ErrorCode.GENERIC, ask("a.txt").code)
    }

    @Test
    fun `a share using encryption is refused before any index is sent`() = withPeer(encryptedToken = byteArrayOf(1, 2, 3)) { node, peer ->
        write(node.root, "a.txt", "plain")
        node.engine.scan(F)
        val deadline = System.currentTimeMillis() + 5_000
        while (System.currentTimeMillis() < deadline && node.status?.error == null) delay(100)
        assertTrue(node.status.toString(), node.status?.error?.contains("encrypt") == true)
        val sent = withTimeoutOrNull(2.seconds) {
            while (true) {
                val m = peer.incoming.receive()
                if (m is Index || m is IndexUpdate) return@withTimeoutOrNull m
            }
            @Suppress("UNREACHABLE_CODE") null
        }
        assertEquals(null, sent)
    }

    // ---- harness ----

    private fun connected(from: Node, to: Node) = to.identity.deviceId in from.engine.status.value.connected

    private fun twoEngines(block: suspend CoroutineScope.(Node, Node) -> Unit) {
        val a = Node("a")
        val b = Node("b")
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            runBlocking {
                for ((self, other) in listOf(a to b, b to a)) {
                    self.engine.configure(
                        listOf(SyncEngine.DeviceConfig(other.identity.deviceId, other.name, listOf("tcp://127.0.0.1:${other.port}"))),
                        listOf(SyncEngine.FolderConfig(F, F, FolderType.SEND_RECEIVE, setOf(other.identity.deviceId), false, FolderIo(self.root, self.root), self.indexDir)),
                    )
                    scope.launch { self.engine.run() }
                }
                withTimeout(90.seconds) { block(a, b) }
            }
        } catch (e: Throwable) {
            System.err.println("a: ${a.engine.status.value}\nb: ${b.engine.status.value}")
            throw e
        } finally {
            scope.cancel()
            listOf(a, b).forEach {
                it.root.deleteRecursively()
                it.indexDir.deleteRecursively()
            }
        }
    }

    private suspend fun converge(a: Node, b: Node) {
        val deadline = System.currentTimeMillis() + 30_000
        fun settled(n: Node) = n.status?.let { it.needFiles == 0 && it.failed.isEmpty() && it.state == SyncEngine.FolderState.IDLE && it.activePeers.isNotEmpty() } == true
        while (System.currentTimeMillis() < deadline) {
            if (SyncScenarioTest.tree(a.root) == SyncScenarioTest.tree(b.root) && settled(a) && settled(b)) return
            delay(200)
        }
        throw AssertionError("no convergence\na: ${SyncScenarioTest.tree(a.root)}\nb: ${SyncScenarioTest.tree(b.root)}")
    }

    /** One engine and a peer we drive by hand over a real connection, past the ClusterConfig exchange. */
    private fun withPeer(encryptedToken: ByteArray = ByteArray(0), block: suspend CoroutineScope.(Node, BepConnection) -> Unit) {
        val node = Node("node")
        val peerIdentity = Identity.generate()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            runBlocking {
                node.engine.configure(
                    listOf(SyncEngine.DeviceConfig(peerIdentity.deviceId, "peer", emptyList())),
                    listOf(SyncEngine.FolderConfig(F, F, FolderType.SEND_RECEIVE, setOf(peerIdentity.deviceId), false, FolderIo(node.root, node.root), node.indexDir)),
                )
                scope.launch { node.engine.run() }
                var peer: BepConnection? = null
                val deadline = System.currentTimeMillis() + 10_000
                while (peer == null && System.currentTimeMillis() < deadline) {
                    peer = runCatching {
                        BepConnection.dial(
                            InetSocketAddress(InetAddress.getLoopbackAddress(), node.port), peerIdentity,
                            Hello("peer", "test-peer", "test", 1, System.currentTimeMillis() * 1_000_000), node.identity.deviceId,
                        )
                    }.getOrNull() ?: run { delay(100); null }
                }
                checkNotNull(peer) { "could not connect" }
                fun device(id: DeviceId, token: ByteArray = ByteArray(0)) = Device(
                    id, "", listOf("dynamic"), Compression.METADATA, "", 0, false, 0, false, token,
                )
                peer.send(
                    ClusterConfig(listOf(Folder(F, F, FolderType.SEND_RECEIVE, FolderStopReason.RUNNING, listOf(device(peerIdentity.deviceId, encryptedToken), device(node.identity.deviceId))))),
                )
                assertTrue(peer.incoming.receive() is ClusterConfig)
                withTimeout(60.seconds) { block(node, peer) }
                peer.close("done")
            }
        } finally {
            scope.cancel()
            node.root.deleteRecursively()
            node.indexDir.deleteRecursively()
        }
    }

    private companion object {
        const val F = "work"

        fun write(root: File, rel: String, text: String, mtime: Long? = null) = SyncScenarioTest.write(root, rel, text, mtime)

        fun sha(text: String): ByteArray = MessageDigest.getInstance("SHA-256").digest(text.toByteArray())
    }
}
