package me.rerere.lansync

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.DataInputStream
import java.security.MessageDigest

/**
 * Frames Syncthing 2.1.7 sent while sharing a folder with us (recorded by [BepGoldenCapture]). Each must decode to
 * what the capture set up, and our encoder must give back the same bytes Syncthing produced.
 */
class BepGoldenTest {
    private class Frame(val header: ByteArray, val type: Int, val lz4: Boolean, val body: ByteArray, val message: BepMessage)

    private fun frame(name: String): Frame {
        val input = DataInputStream(javaClass.getResourceAsStream("/golden/bep/$name.frame")!!)
        val header = ByteArray(input.readUnsignedShort()).also(input::readFully)
        val raw = ByteArray(input.readInt()).also(input::readFully)
        assertEquals("trailing bytes in $name", -1, input.read())
        val (type, compression) = Bep.decodeHeader(header)
        val body = if (compression == 1) Lz4.decompressMessage(raw, 64 shl 20) else raw
        return Frame(header, type, compression == 1, body, Bep.decode(type, body)!!)
    }

    private fun sha256(text: String) = MessageDigest.getInstance("SHA-256").digest(text.encodeToByteArray())

    /** Re-encoding gives Syncthing's bytes back: field order, zero values and nested messages all match. */
    private fun assertRoundTrip(frame: Frame) {
        assertArrayEquals(frame.header, Bep.encodeHeader(frame.type, frame.lz4))
        assertEquals(frame.type, Bep.typeOf(frame.message))
        assertArrayEquals(frame.body, Bep.encode(frame.message))
    }

    @Test
    fun `ClusterConfig lists the folder with both devices`() {
        val frame = frame("01-clusterconfig")
        assertRoundTrip(frame)
        val folder = (frame.message as ClusterConfig).folders.single()
        assertEquals("golden", folder.id)
        assertEquals("Golden", folder.label)
        assertEquals(FolderType.SEND_RECEIVE, folder.type)
        assertEquals(FolderStopReason.RUNNING, folder.stopReason)
        assertEquals(2, folder.devices.size)
        val us = folder.devices.single { it.name == "rikkihub-golden" }
        assertEquals(listOf("dynamic"), us.addresses)
        val syncthing = folder.devices.single { it != us }
        assertTrue("Syncthing announces its own sequence", syncthing.maxSequence > 0)
        assertNotEquals(0L, syncthing.indexId)
    }

    @Test
    fun `an LZ4 Index carries files, a directory and a symlink`() {
        val frame = frame("02-index-lz4")
        assertTrue(frame.lz4)
        assertRoundTrip(frame)
        val index = frame.message as Index
        assertEquals("golden", index.folder)
        index.files.forEach(BepConnection::checkFileInfo)
        val byName = index.files.associateBy { it.name }
        assertEquals(setOf("hello.txt", "big.bin", "sub", "sub/note.md", "link"), byName.keys)

        val hello = byName.getValue("hello.txt")
        assertEquals(FileInfoType.FILE, hello.type)
        assertEquals(12L, hello.size)
        assertArrayEquals(sha256("hello world\n"), hello.blocks.single().hash)
        assertTrue(hello.version.counters.single().id == hello.modifiedBy)

        val big = byName.getValue("big.bin")
        assertEquals(300L * 1024, big.size)
        assertEquals(128 * 1024, big.blockSize)
        assertEquals(listOf(0L, 131072L, 262144L), big.blocks.map { it.offset })
        assertEquals(listOf(131072, 131072, 45056), big.blocks.map { it.size })

        assertEquals(FileInfoType.DIRECTORY, byName.getValue("sub").type)
        val link = byName.getValue("link")
        assertEquals(FileInfoType.SYMLINK, link.type)
        assertEquals("hello.txt", link.symlinkTarget.decodeToString())
        assertEquals(index.files.maxOf { it.sequence }, index.lastSequence)
    }

    @Test
    fun `Syncthing requests the block we announced`() {
        val frame = frame("03-request")
        assertRoundTrip(frame)
        val request = frame.message as Request
        assertEquals("from-us.txt", request.name)
        assertEquals(0L, request.offset)
        assertEquals(19, request.size)
        assertEquals(0, request.blockNo)
        assertArrayEquals(sha256("sent from rikkihub\n"), request.hash)
    }

    @Test
    fun `the IndexUpdate after pulling keeps our version and authorship`() {
        val frame = frame("04-indexupdate")
        assertRoundTrip(frame)
        val update = frame.message as IndexUpdate
        val file = update.files.single { it.name == "from-us.txt" }
        assertEquals(Counter(file.modifiedBy, 1), file.version.counters.single())
        assertTrue(update.prevSequence < update.lastSequence)
    }

    @Test
    fun `responses carry data or an error code`() {
        frame("05-response").let {
            assertRoundTrip(it)
            assertEquals("hello world\n", (it.message as Response).data.decodeToString())
            assertEquals(ErrorCode.NO_ERROR, it.message.code)
        }
        frame("06-response").let {
            assertRoundTrip(it)
            assertEquals(ErrorCode.NO_SUCH_FILE, (it.message as Response).code)
            assertEquals(0, it.message.data.size)
        }
    }

    @Test
    fun `an LZ4 IndexUpdate carries an edit and a deletion`() {
        val frame = frame("07-indexupdate-lz4")
        assertTrue(frame.lz4)
        assertRoundTrip(frame)
        val files = (frame.message as IndexUpdate).files.associateBy { it.name }
        files.values.forEach(BepConnection::checkFileInfo)
        assertEquals(19L, files.getValue("hello.txt").size)
        val note = files.getValue("sub/note.md")
        assertTrue(note.deleted)
        assertTrue(note.blocks.isEmpty())
    }

    @Test
    fun `removing our device closes with a reason`() {
        val frame = frame("08-close")
        assertRoundTrip(frame)
        assertEquals(Close("device is paused"), frame.message)
    }

    @Test
    fun `messages Syncthing didn't send round-trip through our codec`() {
        val progress = DownloadProgress(
            "f",
            listOf(FileDownloadProgressUpdate(FileDownloadProgressUpdateType.FORGET, "a", Vector(listOf(Counter(-1, 2))), listOf(0, 3, 300), 131072)),
        )
        assertEquals(progress, Bep.decode(5, Bep.encode(progress)))
        assertEquals(Ping, Bep.decode(6, Bep.encode(Ping)))
        assertEquals(0, Bep.encode(Ping).size)
        val hello = Hello("phone", "rikkihub", "2.89.0", 1, 1_796_731_683_000_000_000)
        assertEquals(hello, Bep.decodeHello(Bep.encodeHello(hello)))
        assertEquals(null, Bep.decode(42, ByteArray(0)))
    }

    @Test
    fun `LZ4 handles overlapping matches and rejects corrupt blocks`() {
        // "a", then a match of 10 at offset 1 (overlapping itself), then the final literal "b".
        val block = byteArrayOf(0, 0, 0, 12, 0x16, 'a'.code.toByte(), 1, 0, 0x10, 'b'.code.toByte())
        assertEquals("aaaaaaaaaaab", Lz4.decompressMessage(block, 100).decodeToString())
        val badOffset = block.copyOf().also { it[6] = 0 }
        assertThrows(BepProtocolException::class.java) { Lz4.decompressMessage(badOffset, 100) }
        assertThrows(BepProtocolException::class.java) { Lz4.decompressMessage(block.copyOf(8), 100) }
        assertThrows(BepProtocolException::class.java) { Lz4.decompressMessage(block, 11) }
    }

    @Test
    fun `truncated or malformed protobuf is a protocol error`() {
        val body = frame("03-request").body
        assertThrows(BepProtocolException::class.java) { Bep.decode(3, body.copyOf(body.size - 3)) }
        assertThrows(BepProtocolException::class.java) { Bep.decode(3, byteArrayOf(0x08, 0x80.toByte())) }
        assertThrows(BepProtocolException::class.java) { Bep.decode(4, byteArrayOf(0x18, 9)) } // ErrorCode 9
    }
}
