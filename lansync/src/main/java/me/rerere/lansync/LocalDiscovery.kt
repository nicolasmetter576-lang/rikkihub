package me.rerere.lansync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random
import kotlin.time.Duration.Companion.seconds

/**
 * Syncthing local discovery over IPv4 broadcast (`lib/discover/local.go`, `lib/beacon/broadcast.go`): an
 * `Announce` with our device ID and addresses goes to every interface's broadcast address every 30 seconds, and
 * announcements heard from others are kept for 90 seconds.
 *
 * Like Syncthing, sending and receiving use separate sockets. The receiving port may already be taken (Syncthing
 * binds it without `SO_REUSEADDR`, for one, and may be running on the same phone); then we keep announcing and retry
 * the bind every 30 seconds.
 *
 * Syncthing also announces over IPv6 multicast; every Syncthing does IPv4 broadcast too, which is what we use.
 */
class LocalDiscovery(
    private val myId: DeviceId,
    private val port: Int = DEFAULT_PORT,
    private val clock: () -> Long = System::nanoTime,
) {
    private class Entry(val addresses: List<String>, val seenNanos: Long, val instanceId: Long)

    private val cache = ConcurrentHashMap<DeviceId, Entry>()
    private val instanceId = Random.nextLong() and Long.MAX_VALUE
    private val announceNow = Channel<Unit>(Channel.CONFLATED)

    /** The addresses [id] announced within the last 90 seconds; empty if it hasn't. */
    fun lookup(id: DeviceId): List<String> = cache[id]?.takeIf { fresh(it) }?.addresses.orEmpty()

    /** Every device heard within the last 90 seconds. */
    fun nearby(): Map<DeviceId, List<String>> = cache.filterValues(::fresh).mapValues { it.value.addresses }

    /** Announces and listens until cancelled. [addresses] is asked again before each announcement. */
    suspend fun run(addresses: () -> List<String>) = coroutineScope {
        launch(Dispatchers.IO) { receiveLoop() }
        withContext(Dispatchers.IO) { sendLoop(addresses) }
    }

    private suspend fun sendLoop(addresses: () -> List<String>) {
        DatagramSocket().use { socket ->
            socket.broadcast = true
            while (true) {
                val current = addresses()
                if (current.isNotEmpty()) {
                    val packet = packet(current)
                    broadcastAddresses().forEach { target ->
                        runCatching { socket.send(DatagramPacket(packet, packet.size, target, port)) }
                    }
                }
                withTimeoutOrNull(BROADCAST_INTERVAL) { announceNow.receive() }
            }
        }
    }

    private suspend fun receiveLoop() = coroutineScope {
        val buffer = ByteArray(65536)
        while (isActive) {
            try {
                DatagramSocket(null).use { socket ->
                    socket.reuseAddress = true
                    socket.bind(InetSocketAddress(port))
                    socket.soTimeout = 1000
                    while (isActive) {
                        val datagram = DatagramPacket(buffer, buffer.size)
                        try {
                            socket.receive(datagram)
                        } catch (_: SocketTimeoutException) {
                            continue
                        }
                        val isNew = register(datagram.data.copyOf(datagram.length), datagram.address)
                        if (isNew) announceNow.trySend(Unit)
                    }
                }
            } catch (_: IOException) {
                delay(BROADCAST_INTERVAL)
            }
        }
    }

    internal fun packet(addresses: List<String>): ByteArray {
        val announce = ProtoWriter().apply {
            bytes(1, myId.bytes)
            strings(2, addresses)
            long(3, instanceId)
        }.toByteArray()
        return MAGIC + announce
    }

    /**
     * Records an announcement heard from [source]. Returns whether the device is new, came back after expiring, or
     * restarted (new instance ID), in which case we announce right away so it learns about us too.
     */
    internal fun register(packet: ByteArray, source: InetAddress): Boolean {
        if (packet.size < 4 || !packet.copyOf(4).contentEquals(MAGIC)) return false
        var id: DeviceId? = null
        val announced = ArrayList<String>()
        var announcedInstance = 0L
        try {
            val r = ProtoReader(packet, 4)
            while (true) when (r.next()) {
                ProtoReader.END -> break
                1 -> id = r.bytes().takeIf { it.size == 32 }?.let(DeviceId::fromBytes)
                2 -> announced += r.string()
                3 -> announcedInstance = r.long()
                else -> r.skip()
            }
        } catch (_: BepProtocolException) {
            return false
        }
        if (id == null || id == myId) return false

        val previous = cache[id]
        val isNew = previous == null || !fresh(previous) || previous.instanceId != announcedInstance
        cache[id] = Entry(announced.mapNotNull { resolve(it, source) }, clock(), announcedInstance)
        return isNew
    }

    private fun fresh(entry: Entry) = clock() - entry.seenNanos < CACHE_LIFETIME_NANOS

    private companion object {
        const val DEFAULT_PORT = 21027
        val BROADCAST_INTERVAL = 30.seconds
        val CACHE_LIFETIME_NANOS = (BROADCAST_INTERVAL * 3).inWholeNanoseconds
        val MAGIC = byteArrayOf(0x2E, 0xA7.toByte(), 0xD9.toByte(), 0x0B)

        /**
         * An address with no host or an unspecified one (`tcp://0.0.0.0:22000`, `tcp://:22000`) means "where this
         * packet came from". Host names are kept as they are and never looked up here.
         */
        fun resolve(address: String, source: InetAddress): String? {
            val uri = runCatching { URI(address) }.getOrNull() ?: return null
            // Split the authority by hand, as Go's net.SplitHostPort does: java.net.URI gives no port for "tcp://:22000".
            val authority = uri.rawAuthority ?: return null
            val port = authority.substringAfterLast(':').toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            val host = authority.substringBeforeLast(':').removeSurrounding("[", "]")
            val unspecified = host.isEmpty() || (isIpLiteral(host) && InetAddress.getByName(host).isAnyLocalAddress)
            if (!unspecified) return address
            if (uri.scheme == "tcp4" && source !is Inet4Address) return null
            if (uri.scheme == "tcp6" && source !is Inet6Address) return null
            val sourceHost = source.hostAddress.substringBefore('%')
            return URI(uri.scheme, null, sourceHost, port, uri.path, uri.query, uri.fragment).toString()
        }

        fun isIpLiteral(host: String) = ':' in host || host.all { it.isDigit() || it == '.' }

        /** Broadcast addresses of running, non point-to-point interfaces with a unicast IPv4 address. */
        fun broadcastAddresses(): List<InetAddress> {
            val found = runCatching {
                NetworkInterface.getNetworkInterfaces().toList()
                    .filter { it.isUp && !it.isLoopback && !it.isPointToPoint }
                    .flatMap { it.interfaceAddresses }
                    .filter { a ->
                        val ip = a.address
                        ip is Inet4Address && !ip.isLoopbackAddress && !ip.isLinkLocalAddress && !ip.isMulticastAddress
                    }
                    .mapNotNull { it.broadcast }
                    .distinct()
            }.getOrDefault(emptyList())
            return found.ifEmpty { listOf(InetAddress.getByName("255.255.255.255")) }
        }
    }
}
