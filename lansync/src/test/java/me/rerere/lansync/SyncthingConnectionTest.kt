package me.rerere.lansync

import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.time.Duration.Companion.seconds

/** Connections with a real Syncthing in both directions, up to the ClusterConfig exchange. */
class SyncthingConnectionTest {
    private val identity = Identity.generate()
    private fun hello() = Hello("rikkihub-test", "rikkihub", "test", 1, System.currentTimeMillis() * 1_000_000)

    @Test
    fun `we dial Syncthing and it reports us connected after ClusterConfig`() = withRig { st ->
        st.addDevice(identity.deviceId, "rikkihub-test")
        val connection = BepConnection.dial(
            InetSocketAddress(InetAddress.getLoopbackAddress(), st.listenPort), identity, hello(), st.deviceId,
        )
        assertEquals("syncthing", connection.peerHello.clientName)
        assertEquals("v2.1.7", connection.peerHello.clientVersion)
        assertTrue("Syncthing names itself to a device it knows", connection.peerHello.deviceName.isNotEmpty())

        connection.send(ClusterConfig(emptyList()))
        assertEquals(ClusterConfig(emptyList()), connection.incoming.receive())
        assertTrue("Syncthing never showed the device as connected", st.awaitConnected(identity.deviceId))

        connection.close("test done")
        assertTrue(waitUntil { !st.isConnected(identity.deviceId) })
    }

    @Test
    fun `Syncthing dials us and we accept it`() = withRig { st ->
        BepConnection.listen(identity, 0, InetAddress.getLoopbackAddress()).use { listener ->
            val accepted = async { BepConnection.accept(listener, identity, hello()) }
            st.addDevice(identity.deviceId, "rikkihub-test", "tcp://127.0.0.1:${listener.localPort}")
            val pending = accepted.await()
            assertEquals(st.deviceId, pending.peerId)
            assertEquals("syncthing", pending.peerHello.clientName)

            val connection = pending.start()
            connection.send(ClusterConfig(emptyList()))
            assertEquals(ClusterConfig(emptyList()), connection.incoming.receive())
            assertTrue("Syncthing never showed the device as connected", st.awaitConnected(identity.deviceId))
            connection.close("test done")
        }
    }

    private fun withRig(block: suspend kotlinx.coroutines.CoroutineScope.(SyncthingRig) -> Unit) {
        SyncthingRig.start().use { st ->
            try {
                runBlocking { withTimeout(60.seconds) { block(st) } }
            } catch (e: Throwable) {
                System.err.println("--- Syncthing log ---\n${st.log.readText()}")
                throw e
            }
        }
    }

    private fun waitUntil(timeoutMs: Long = 10_000, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(200)
        }
        return false
    }
}
