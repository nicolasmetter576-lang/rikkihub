package me.rerere.lansync

import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.time.Duration.Companion.seconds

class LocalDiscoveryTest {
    private val a = Identity.generate().deviceId
    private val b = Identity.generate().deviceId
    private val lan = InetAddress.getByName("192.168.1.9")

    @Test
    fun `unspecified hosts become the sender's address and the rest is kept as announced`() {
        val sender = LocalDiscovery(a)
        val receiver = LocalDiscovery(b)
        val packet = sender.packet(
            listOf("tcp://0.0.0.0:22000", "tcp://:22001", "tcp://192.168.1.5:22000", "quic://[::]:22000", "tcp6://:22000", "no-port"),
        )
        assertTrue(receiver.register(packet, lan))
        assertEquals(
            listOf("tcp://192.168.1.9:22000", "tcp://192.168.1.9:22001", "tcp://192.168.1.5:22000", "quic://192.168.1.9:22000"),
            receiver.lookup(a),
        )
        assertFalse("the same instance again is not news", receiver.register(packet, lan))
        assertEquals(setOf(a), receiver.nearby().keys)
    }

    @Test
    fun `our own announcements and foreign packets are ignored`() {
        val discovery = LocalDiscovery(a)
        assertFalse(discovery.register(discovery.packet(listOf("tcp://0.0.0.0:22000")), lan))
        assertFalse(discovery.register(byteArrayOf(1, 2, 3, 4, 5), lan))
        assertFalse(discovery.register(byteArrayOf(0x2E, 0xA7.toByte(), 0xD9.toByte(), 0x0B, 0x0A, 0x7F), lan))
        assertTrue(discovery.nearby().isEmpty())
    }

    @Test
    fun `entries expire after 90 seconds and a restarted peer counts as new`() {
        var now = 0L
        val receiver = LocalDiscovery(b, clock = { now })
        val packet = LocalDiscovery(a).packet(listOf("tcp://0.0.0.0:22000"))
        assertTrue(receiver.register(packet, lan))
        now += 89.seconds.inWholeNanoseconds
        assertEquals(1, receiver.lookup(a).size)
        now += 2.seconds.inWholeNanoseconds
        assertTrue(receiver.lookup(a).isEmpty())
        assertTrue("expired, so news again", receiver.register(packet, lan))
        assertTrue("new instance ID", receiver.register(LocalDiscovery(a).packet(listOf("tcp://0.0.0.0:22000")), lan))
    }

    @Test
    fun `we hear Syncthing's announcement`() {
        val port = DatagramSocket(0).use { it.localPort }
        val discovery = LocalDiscovery(a, port)
        runBlocking {
            val job = launch { discovery.run { emptyList() } }
            delay(500) // bind before Syncthing does, or it takes the port
            SyncthingRig.start(localAnnouncePort = port).use { st ->
                // Syncthing skips announcing until its listener is up, then waits for the next 30 s tick.
                val heard = withTimeoutOrNull(70.seconds) {
                    while (discovery.lookup(st.deviceId).isEmpty()) delay(200)
                    discovery.lookup(st.deviceId)
                }
                assertNotNull("no announcement from Syncthing", heard)
                assertTrue("$heard", heard!!.any { it.startsWith("tcp://") && it.endsWith(":${st.listenPort}") })
            }
            job.cancelAndJoin()
        }
    }

    @Test
    fun `Syncthing hears ours even though it holds the port`() {
        val port = DatagramSocket(0).use { it.localPort }
        SyncthingRig.start(localAnnouncePort = port).use { st ->
            runBlocking {
                val job = launch { LocalDiscovery(a, port).run { listOf("tcp://0.0.0.0:23456") } }
                val addresses = withTimeoutOrNull(20.seconds) {
                    while (true) {
                        val entry = st.get("/rest/system/discovery").jsonObject[a.toString()]
                        val found = entry?.jsonObject?.get("addresses")?.jsonArray?.map { it.jsonPrimitive.content }
                        if (!found.isNullOrEmpty()) return@withTimeoutOrNull found
                        delay(300)
                    }
                    @Suppress("UNREACHABLE_CODE") null
                }
                job.cancelAndJoin()
                assertNotNull("Syncthing never listed us", addresses)
                assertTrue("$addresses", addresses!!.any { it.startsWith("tcp://") && it.endsWith(":23456") && "0.0.0.0" !in it })
            }
        }
    }
}
