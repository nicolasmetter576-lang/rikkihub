package me.rerere.lansync

import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.InetAddress
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLSocket
import kotlin.random.Random
import kotlin.concurrent.thread

/**
 * Records the frames a real Syncthing sends while sharing a folder with us, as golden data for [BepGoldenTest].
 * Run on purpose only: `LANSYNC_CAPTURE=1 ./gradlew --offline :lansync:test --tests '*BepGoldenCapture*'`.
 * Output: `src/test/resources/golden/bep/<n>-<type>.frame`, each one whole frame as it came off the wire.
 */
class BepGoldenCapture {
    private val out = File("src/test/resources/golden/bep")
    private val identity = Identity.generate()
    private val folderId = "golden"

    @Test
    fun capture() {
        assumeTrue("set LANSYNC_CAPTURE=1 to record golden frames", System.getenv("LANSYNC_CAPTURE") == "1")
        out.deleteRecursively()
        out.mkdirs()
        SyncthingRig.start().use { st ->
            try {
                record(st)
            } finally {
                File("build/bep-capture-syncthing.log").writeText(st.log.readText())
            }
        }
    }

    private fun record(st: SyncthingRig) {
        val data = File(st.log.parentFile, "data").apply { mkdirs() }
        File(data, "hello.txt").writeText("hello world\n")
        File(data, "big.bin").writeBytes(Random(7).nextBytes(300 * 1024))
        File(data, "sub").mkdirs()
        File(data, "sub/note.md").writeText("# note\n")
        java.nio.file.Files.createSymbolicLink(File(data, "link").toPath(), java.nio.file.Paths.get("hello.txt"))

        st.addDevice(identity.deviceId, "rikkihub-golden")
        st.post(
            "/rest/config/folders",
            """{"id":"$folderId","label":"Golden","path":"${data.absolutePath}","rescanIntervalS":3600,
               "fsWatcherEnabled":false,"devices":[{"deviceID":"${st.deviceId}"},{"deviceID":"${identity.deviceId}"}]}""",
        )
        awaitIdle(st)

        val plain = Socket(InetAddress.getLoopbackAddress(), st.listenPort)
        val socket = BepConnection.tlsContext(identity).socketFactory
            .createSocket(plain, "127.0.0.1", st.listenPort, true) as SSLSocket
        socket.useClientMode = true
        check(BepConnection.handshake(socket, identity) == st.deviceId)
        BepConnection.exchangeHello(socket, Hello("rikkihub-golden", "rikkihub", "golden", 1, System.currentTimeMillis() * 1_000_000))
        socket.soTimeout = 0
        val output = DataOutputStream(socket.outputStream)
        val input = DataInputStream(socket.inputStream)
        val frames = LinkedBlockingQueue<BepMessage>()
        var count = 0
        val reader = thread {
            runCatching {
                while (true) {
                    val header = ByteArray(input.readUnsignedShort()).also(input::readFully)
                    val body = ByteArray(input.readInt()).also(input::readFully)
                    val (type, compression) = Bep.decodeHeader(header)
                    val message = Bep.decode(type, if (compression == 1) Lz4.decompressMessage(body, 64 shl 20) else body)!!
                    val name = message::class.simpleName!!.lowercase() + if (compression == 1) "-lz4" else ""
                    val frame = ByteArrayOutputStream().apply {
                        DataOutputStream(this).apply { writeShort(header.size); write(header); writeInt(body.size); write(body) }
                    }.toByteArray()
                    File(out, "%02d-%s.frame".format(++count, name)).writeBytes(frame)
                    println("<- $name ${message.toString().take(300)}")
                    frames.put(message)
                }
            }.onFailure { println("reader stopped: $it") }
        }
        fun send(message: BepMessage) = synchronized(output) {
            val body = Bep.encode(message)
            val header = Bep.encodeHeader(Bep.typeOf(message), lz4 = false)
            output.writeShort(header.size); output.write(header); output.writeInt(body.size); output.write(body); output.flush()
        }
        fun <T : BepMessage> await(type: Class<T>, what: String = type.simpleName, predicate: (T) -> Boolean = { true }): T {
            val deadline = System.currentTimeMillis() + 30_000
            while (System.currentTimeMillis() < deadline) {
                val next = frames.poll(500, TimeUnit.MILLISECONDS) ?: continue
                if (type.isInstance(next) && predicate(type.cast(next))) return type.cast(next)
            }
            error("no $what within 30 s")
        }

        val ours = identity.deviceId
        val content = "sent from rikkihub\n".encodeToByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(content)
        val now = System.currentTimeMillis()
        send(
            ClusterConfig(
                listOf(
                    Folder(
                        folderId, "Golden", FolderType.SEND_RECEIVE, FolderStopReason.RUNNING,
                        listOf(
                            Device(ours, "rikkihub-golden", listOf("dynamic"), Compression.METADATA, "", 1, false, 0x1234, false),
                            Device(st.deviceId, "", emptyList(), Compression.METADATA, "", 0, false, 0, false),
                        ),
                    ),
                ),
            ),
        )
        await(ClusterConfig::class.java)
        val index = await(Index::class.java)
        send(
            Index(
                folderId,
                listOf(
                    FileInfo(
                        "from-us.txt", FileInfoType.FILE, content.size.toLong(), 420, now / 1000, 0, ours.shortId,
                        false, false, false, Vector(listOf(Counter(ours.shortId, 1))), 1, 128 * 1024,
                        listOf(BlockInfo(0, content.size, hash)), ByteArray(0), ByteArray(0), ByteArray(0),
                    ),
                ),
                lastSequence = 1,
            ),
        )
        val request = await(Request::class.java)
        send(Response(request.id, content, ErrorCode.NO_ERROR))
        await(IndexUpdate::class.java, "IndexUpdate with from-us.txt") { u -> u.files.any { it.name == "from-us.txt" } }

        val hello = index.files.single { it.name == "hello.txt" }
        send(Request(1, folderId, "hello.txt", 0, hello.blocks[0].size, hello.blocks[0].hash, false, 0))
        await(Response::class.java)
        send(Request(2, folderId, "missing.txt", 0, 10, ByteArray(32), false, 0))
        await(Response::class.java, "error Response")

        File(data, "hello.txt").writeText("hello again, world\n")
        File(data, "sub/note.md").delete()
        st.post("/rest/db/scan?folder=$folderId", "")
        await(IndexUpdate::class.java, "IndexUpdate with the edit and the delete") { u ->
            u.files.any { it.name == "sub/note.md" && it.deleted } || u.files.any { it.name == "hello.txt" }
        }
        Thread.sleep(1_000)

        st.delete("/rest/config/devices/$ours")
        runCatching { await(Close::class.java) }.onFailure { println("no Close after removing the device: $it") }
        socket.close()
        reader.join(5_000)
    }

    private fun awaitIdle(st: SyncthingRig) {
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            val status = st.get("/rest/db/status?folder=$folderId").jsonObject
            if (status["state"]?.jsonPrimitive?.content == "idle" && status["localFiles"]!!.jsonPrimitive.int >= 3) return
            Thread.sleep(200)
        }
        error("folder never became idle")
    }
}
