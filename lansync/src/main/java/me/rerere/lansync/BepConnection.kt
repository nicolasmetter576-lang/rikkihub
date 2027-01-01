package me.rerere.lansync

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.resumeWithException
import org.bouncycastle.asn1.ASN1String
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x500.style.BCStyle
import org.bouncycastle.jce.provider.BouncyCastleProvider
import org.bouncycastle.jsse.BCSSLSocket
import org.bouncycastle.jsse.provider.BouncyCastleJsseProvider
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.KeyStore
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509TrustManager
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * One BEP connection to a peer, after the TLS handshake and the Hello exchange, following Syncthing's
 * `lib/protocol/protocol.go` and `lib/connections/service.go`:
 *
 * - The first message each side sends is a [ClusterConfig]; [send] refuses anything else before it, and a peer that
 *   starts with something else is a protocol error.
 * - [Ping]s go out when nothing was written for half of [pingInterval]; the connection closes when nothing at all
 *   was read for [receiveTimeout].
 * - [Response]s are matched to [request] calls; [Ping]s and [Close] are handled here. Everything else arrives on
 *   [incoming]; answer a [Request] there with [send].
 */
class BepConnection private constructor(
    private val socket: SSLSocket,
    val peerId: DeviceId,
    val peerHello: Hello,
    private val pingInterval: Duration,
    receiveTimeout: Duration,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val input = DataInputStream(socket.inputStream.buffered(STREAM_BUFFER_SIZE))
    private val output = DataOutputStream(socket.outputStream.buffered(STREAM_BUFFER_SIZE))
    private val writeLock = Mutex()
    @Volatile private var clusterConfigSent = false
    @Volatile private var lastWriteNanos = System.nanoTime()

    // Unlimited, so that a caller waiting in request() never blocks the reader that would deliver the response.
    // The peer is a paired device and Syncthing batches its indexes, so this stays small in practice.
    private val inbox = Channel<BepMessage>(Channel.UNLIMITED)
    private val awaiting = ConcurrentHashMap<Int, CompletableDeferred<Response>>()
    private val nextRequestId = AtomicInteger()
    private val closedWith = CompletableDeferred<Throwable>()
    @Volatile private var closeCause: Throwable? = null

    /** [ClusterConfig], [Index], [IndexUpdate], [Request] and [DownloadProgress] from the peer, in order. */
    val incoming: ReceiveChannel<BepMessage> get() = inbox

    /** Completes with why the connection ended: [BepClosedException] for a [Close] from either side. */
    val closed: Deferred<Throwable> get() = closedWith

    init {
        socket.soTimeout = receiveTimeout.inWholeMilliseconds.toInt()
        scope.launch { readLoop() }
        scope.launch { pingLoop() }
    }

    suspend fun send(message: BepMessage) {
        writeLock.withLock {
            closeCause?.let { throw IllegalStateException("connection is closed", it) }
            check(clusterConfigSent || message is ClusterConfig || message is Close) {
                "the first message on a connection must be a ClusterConfig"
            }
            try {
                withContext(Dispatchers.IO) { writeFrame(message) }
            } catch (e: Exception) {
                shutdown(e)
                throw e
            }
            if (message is ClusterConfig) clusterConfigSent = true
        }
    }

    /** Asks the peer for one block and waits for its answer. */
    suspend fun request(
        folder: String,
        name: String,
        offset: Long,
        size: Int,
        hash: ByteArray,
        blockNo: Int,
        fromTemporary: Boolean = false,
    ): Response {
        val id = nextRequestId.getAndUpdate { (it + 1) and Int.MAX_VALUE }
        val answer = CompletableDeferred<Response>()
        awaiting[id] = answer
        try {
            send(Request(id, folder, name, offset, size, hash, fromTemporary, blockNo))
            return answer.await()
        } finally {
            awaiting.remove(id)
        }
    }

    /** Sends [Close] (waiting at most ten seconds, as Syncthing does) and then drops the connection. */
    suspend fun close(reason: String) {
        if (closeCause != null) return
        try {
            withTimeoutOrNull(CLOSE_TIMEOUT) { runCatching { send(Close(reason)) } }
        } finally {
            shutdown(BepClosedException(reason, byPeer = false))
        }
    }

    /** Immediately drops the socket and internal coroutines without suspending; safe in cancellation handlers. */
    fun closeNow(reason: String = "closed") = shutdown(BepClosedException(reason, byPeer = false))

    private fun writeFrame(message: BepMessage) {
        val body = Bep.encode(message)
        val header = Bep.encodeHeader(Bep.typeOf(message), lz4 = false)
        output.writeShort(header.size)
        output.write(header)
        output.writeInt(body.size)
        output.write(body)
        output.flush()
        lastWriteNanos = System.nanoTime()
    }

    private fun readLoop() {
        var clusterConfigReceived = false
        try {
            while (true) {
                val header = ByteArray(input.readUnsignedShort()).also(input::readFully)
                val (type, compression) = Bep.decodeHeader(header)
                val length = input.readInt()
                if (length < 0 || length > MAX_MESSAGE_SIZE) throw BepProtocolException("message length $length")
                val raw = ByteArray(length).also(input::readFully)
                val body = when (compression) {
                    0 -> raw
                    1 -> Lz4.decompressMessage(raw, MAX_MESSAGE_SIZE)
                    else -> throw BepProtocolException("unknown message compression $compression")
                }
                val message = Bep.decode(type, body) ?: continue
                when (message) {
                    is ClusterConfig -> clusterConfigReceived = true
                    is Close -> throw BepClosedException(message.reason, byPeer = true)
                    else -> if (!clusterConfigReceived) {
                        throw BepProtocolException("${message::class.simpleName} before ClusterConfig")
                    }
                }
                when (message) {
                    Ping -> Unit
                    is Response -> awaiting[message.id]?.complete(message)
                    is Index, is IndexUpdate -> {
                        val files = if (message is Index) message.files else (message as IndexUpdate).files
                        files.forEach(::checkFileInfo)
                        inbox.trySend(message)
                    }
                    is Request -> {
                        checkFilename(message.name)
                        if (message.size !in 0..MAX_REQUEST_SIZE) throw BepProtocolException("request size ${message.size}")
                        if (message.hash.isEmpty()) throw BepProtocolException("request missing block hash")
                        inbox.trySend(message)
                    }
                    else -> inbox.trySend(message)
                }
            }
        } catch (e: SocketTimeoutException) {
            shutdown(BepTimeoutException())
        } catch (e: Exception) {
            shutdown(e)
        }
    }

    private suspend fun pingLoop() {
        val half = pingInterval / 2
        while (scope.isActive) {
            delay(half)
            val idle = (System.nanoTime() - lastWriteNanos) / 1_000_000
            if (clusterConfigSent && idle >= half.inWholeMilliseconds) runCatching { send(Ping) }
        }
    }

    private fun shutdown(cause: Throwable) {
        synchronized(this) {
            if (closeCause != null) return
            closeCause = cause
        }
        runCatching { socket.close() }
        inbox.close()
        awaiting.values.forEach { it.completeExceptionally(cause) }
        closedWith.complete(cause)
        scope.cancel()
    }

    /** A peer that finished the handshake and Hello on an accepted socket, waiting for [start] or [reject]. */
    class Pending internal constructor(private val socket: SSLSocket, val peerId: DeviceId, val peerHello: Hello) {
        fun start(pingInterval: Duration = PING_INTERVAL, receiveTimeout: Duration = RECEIVE_TIMEOUT) =
            BepConnection(socket, peerId, peerHello, pingInterval, receiveTimeout)

        fun reject() = runCatching { socket.close() }
    }

    companion object {
        const val ALPN = "bep/1.0"
        val PING_INTERVAL = 90.seconds
        val RECEIVE_TIMEOUT = 300.seconds
        private val CLOSE_TIMEOUT = 10.seconds
        private const val HELLO_MAGIC = 0x2EA7D90B
        private const val HANDSHAKE_TIMEOUT_MS = 20_000

        // Syncthing allows 500 MB. Its index batches stop at 1000 files or 5000 blocks and a request asks for at
        // most 32 MiB, so 64 MiB fits what Syncthing sends without letting a peer make a phone allocate 500 MB.
        private const val MAX_MESSAGE_SIZE = 64 shl 20
        private const val MAX_REQUEST_SIZE = 32 shl 20
        private const val STREAM_BUFFER_SIZE = 64 * 1024
        private const val TLS_CONTEXT_CACHE_MAX = 8

        private val bc = BouncyCastleProvider()
        private val jsse = BouncyCastleJsseProvider(bc)

        private class TlsContextKey(
            private val certDer: ByteArray,
            private val keyDer: ByteArray,
        ) {
            private val hash = 31 * certDer.contentHashCode() + keyDer.contentHashCode()
            override fun equals(other: Any?): Boolean =
                other is TlsContextKey && certDer.contentEquals(other.certDer) && keyDer.contentEquals(other.keyDer)
            override fun hashCode(): Int = hash
        }

        private val tlsContextCache = object : LinkedHashMap<TlsContextKey, SSLContext>(TLS_CONTEXT_CACHE_MAX, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<TlsContextKey, SSLContext>?): Boolean =
                size > TLS_CONTEXT_CACHE_MAX
        }

        /** Connects to [address] and proves the peer is [expectedPeer] before anything is sent. */
        suspend fun dial(
            address: InetSocketAddress,
            identity: Identity,
            hello: Hello,
            expectedPeer: DeviceId,
            pingInterval: Duration = PING_INTERVAL,
            receiveTimeout: Duration = RECEIVE_TIMEOUT,
        ): BepConnection = suspendCancellableCoroutine { cont ->
            val plainRef = AtomicReference<Socket?>()
            val sslRef = AtomicReference<SSLSocket?>()
            fun closeSockets() {
                // Close the underlying raw Socket first: BCSSLSocket.close() synchronizes on the same lock held by
                // startHandshake(), so closing plain first unblocks the handshake immediately without deadlocking.
                runCatching { plainRef.getAndSet(null)?.close() }
                runCatching { sslRef.getAndSet(null)?.close() }
            }
            cont.invokeOnCancellation {
                runCatching { plainRef.getAndSet(null)?.close() }
            }
            Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                if (!cont.isActive) return@dispatch
                val plain = Socket()
                plainRef.set(plain)
                if (!cont.isActive) {
                    closeSockets()
                    return@dispatch
                }
                try {
                    plain.connect(address, HANDSHAKE_TIMEOUT_MS)
                    if (!cont.isActive) {
                        closeSockets()
                        return@dispatch
                    }
                    val socket = tlsContext(identity).socketFactory.createSocket(plain, address.hostString, address.port, true) as SSLSocket
                    sslRef.set(socket)
                    if (!cont.isActive) {
                        closeSockets()
                        return@dispatch
                    }
                    socket.useClientMode = true
                    val peerId = handshake(socket, identity)
                    if (peerId != expectedPeer) throw BepProtocolException("expected device $expectedPeer, connected to $peerId")
                    val peerHello = exchangeHello(socket, hello)
                    if (!cont.isActive) {
                        closeSockets()
                        return@dispatch
                    }
                    sslRef.set(null)
                    plainRef.set(null)
                    val connection = BepConnection(socket, peerId, peerHello, pingInterval, receiveTimeout)
                    cont.resume(connection) { _, value, _ -> value.closeNow("dial cancelled") }
                } catch (e: Throwable) {
                    closeSockets()
                    if (cont.isActive) cont.resumeWithException(e)
                }
            }
        }

        /** A TLS server socket that requires a client certificate, as Syncthing's listener does. */
        fun listen(identity: Identity, port: Int, bindAddress: InetAddress? = null): SSLServerSocket =
            (tlsContext(identity).serverSocketFactory.createServerSocket(port, 50, bindAddress) as SSLServerSocket).apply {
                needClientAuth = true
                enabledProtocols = arrayOf(TLS_VERSION)
            }

        /**
         * Accepts one peer: TLS handshake and Hello. The caller decides whether to [Pending.start] it; unknown
         * devices are worth the Hello because it carries the name to show when asking the user.
         */
        suspend fun accept(server: SSLServerSocket, identity: Identity, hello: Hello): Pending = suspendCancellableCoroutine { cont ->
            val sslRef = AtomicReference<SSLSocket?>()
            fun closeSocket() {
                runCatching { sslRef.getAndSet(null)?.close() }
            }
            cont.invokeOnCancellation {
                val sock = sslRef.getAndSet(null) ?: return@invokeOnCancellation
                Dispatchers.IO.dispatch(EmptyCoroutineContext) { runCatching { sock.close() } }
            }
            Dispatchers.IO.dispatch(EmptyCoroutineContext) {
                if (!cont.isActive) return@dispatch
                try {
                    val socket = server.accept() as SSLSocket
                    sslRef.set(socket)
                    if (!cont.isActive) {
                        closeSocket()
                        return@dispatch
                    }
                    val peerId = handshake(socket, identity)
                    val peerHello = exchangeHello(socket, hello)
                    if (!cont.isActive) {
                        closeSocket()
                        return@dispatch
                    }
                    sslRef.set(null)
                    val pending = Pending(socket, peerId, peerHello)
                    cont.resume(pending) { _, value, _ -> value.reject() }
                } catch (e: Throwable) {
                    closeSocket()
                    if (cont.isActive) cont.resumeWithException(e)
                }
            }
        }

        internal fun tlsContext(identity: Identity): SSLContext {
            val key = TlsContextKey(identity.certificate.encoded, identity.privateKey.encoded ?: ByteArray(0))
            synchronized(tlsContextCache) {
                tlsContextCache[key]?.let { return it }
            }
            val keyStore = KeyStore.getInstance("PKCS12", bc).apply {
                load(null, null)
                setKeyEntry("device", identity.privateKey, CharArray(0), arrayOf(identity.certificate))
            }
            val keyManagers = KeyManagerFactory.getInstance("PKIX", jsse).apply { init(keyStore, CharArray(0)) }.keyManagers
            val created = SSLContext.getInstance(TLS_VERSION, jsse).apply {
                init(keyManagers, arrayOf(PinnedAfterHandshake), SecureRandom())
            }
            synchronized(tlsContextCache) {
                return tlsContextCache.getOrPut(key) { created }
            }
        }

        /** Completes TLS and returns the peer's device ID, checked the way Syncthing checks it. */
        internal fun handshake(socket: SSLSocket, identity: Identity): DeviceId {
            socket.soTimeout = HANDSHAKE_TIMEOUT_MS
            // Through bctls' own API: SSLParameters.applicationProtocols needs Android 10.
            (socket as BCSSLSocket).parameters = socket.parameters.apply {
                protocols = arrayOf(TLS_VERSION)
                applicationProtocols = arrayOf(ALPN)
            }
            socket.startHandshake()
            val chain = socket.session.peerCertificates
            if (chain.size != 1) throw BepProtocolException("peer sent ${chain.size} certificates, expected 1")
            val certificate = chain[0] as X509Certificate
            val peerId = DeviceId.fromCertificate(certificate.encoded)
            if (peerId == identity.deviceId) throw BepProtocolException("connected to ourselves")
            if (commonName(certificate) != Identity.COMMON_NAME &&
                certificate.subjectAlternativeNames.orEmpty().none { it[0] == 2 && it[1] == Identity.COMMON_NAME }
            ) {
                throw BepProtocolException("peer certificate is not issued to ${Identity.COMMON_NAME}")
            }
            return peerId
        }

        private fun commonName(certificate: X509Certificate): String? =
            X500Name.getInstance(certificate.subjectX500Principal.encoded).getRDNs(BCStyle.CN)
                .firstOrNull()?.first?.value?.let { (it as? ASN1String)?.string }

        internal fun exchangeHello(socket: SSLSocket, hello: Hello): Hello {
            val out = DataOutputStream(socket.outputStream)
            val body = Bep.encodeHello(hello)
            out.writeInt(HELLO_MAGIC)
            out.writeShort(body.size)
            out.write(body)
            out.flush()
            val input = DataInputStream(socket.inputStream)
            val magic = input.readInt()
            if (magic != HELLO_MAGIC) throw BepProtocolException("unknown hello magic 0x%08x".format(magic))
            val size = input.readUnsignedShort()
            if (size > 32767) throw BepProtocolException("hello of $size bytes is too big")
            return Bep.decodeHello(ByteArray(size).also(input::readFully))
        }

        internal fun checkFileInfo(file: FileInfo) {
            checkFilename(file.name)
            val isFile = file.type == FileInfoType.FILE
            val isDirectory = file.type == FileInfoType.DIRECTORY
            val problem = when {
                file.deleted && file.blocks.isNotEmpty() -> "deleted file with non-empty block list"
                !isFile && file.blocks.isNotEmpty() -> "non-file type with non-empty block list"
                isDirectory && file.size != 0L && file.size != 128L -> "non-file type with nonzero size"
                !isFile && !isDirectory && file.size != 0L -> "non-file type with nonzero size"
                !file.deleted && !file.invalid && isFile && file.blocks.isEmpty() -> "file with empty block list"
                else -> null
            }
            if (problem != null) throw BepProtocolException("\"${file.name}\": $problem")
        }

        /** Syncthing's `checkFilename`: names on the wire are canonical, relative and never climb out of the folder. */
        internal fun checkFilename(name: String) {
            val invalid = name.isEmpty() || name == "." || name == ".." || name.startsWith("/") ||
                name.split('/').any { it.isEmpty() || it == "." || it == ".." }
            if (invalid) throw BepProtocolException("invalid or unclean file name \"$name\"")
        }

        private const val TLS_VERSION = "TLSv1.3"
    }

    /**
     * Accepts any certificate during the handshake: peers are self-signed and identified by the device ID derived
     * from the certificate afterwards, as in Syncthing.
     */
    private object PinnedAfterHandshake : X509TrustManager {
        override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) = Unit
        override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
    }
}

class BepClosedException(val reason: String, val byPeer: Boolean) :
    Exception(if (byPeer) "closed by remote: $reason" else "closed: $reason")

class BepTimeoutException : Exception("nothing received for the receive timeout")
