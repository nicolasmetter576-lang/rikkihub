package me.rerere.ai.util

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

class ImageEncodeCacheTest {

    @Rule
    @JvmField
    val tempFolder = TemporaryFolder()

    @Before
    fun setUp() {
        resetCacheDir()
    }

    @After
    fun tearDown() {
        resetCacheDir()
    }

    private fun resetCacheDir() {
        ImageEncodeCache.resetForTesting()
    }

    private fun sha256Hex(input: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(input.toByteArray())
            .joinToString("") { "%02x".format(it) }

    @Test
    fun `uninitialized cache safely no ops get and put`() {
        assertNull(ImageEncodeCache.get("uninitialized-key"))
        ImageEncodeCache.put("uninitialized-key", byteArrayOf(1, 2, 3))
        assertNull(ImageEncodeCache.get("uninitialized-key"))
    }

    @Test
    fun `put and get store sha256 of version and key without leftover temp files`() {
        val cacheRoot = tempFolder.newFolder("cache-root")
        ImageEncodeCache.init(cacheRoot)

        val key = "/tmp/sample.png|1000|2048|10000|16000000|85"
        val payload = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x01, 0x02, 0x03)
        ImageEncodeCache.put(key, payload)

        val expectedFile = cacheRoot
            .resolve("encoded_images")
            .resolve("${sha256Hex("2|$key")}.jpg")
        assertTrue(expectedFile.isFile)
        assertArrayEquals(payload, expectedFile.readBytes())

        val cached = ImageEncodeCache.get(key)
        assertNotNull(cached)
        assertEquals(expectedFile.absolutePath, cached!!.absolutePath)
        assertArrayEquals(payload, cached.readBytes())

        assertNull(ImageEncodeCache.get("missing-key"))

        val leftoverParts = cacheRoot.resolve("encoded_images")
            .listFiles { _, name -> name.endsWith(".part") }
            .orEmpty()
        assertTrue(leftoverParts.isEmpty())
    }

    @Test
    fun `zero byte entry is treated as miss and overwrite replaces atomically`() {
        val cacheRoot = tempFolder.newFolder("cache-atomic")
        ImageEncodeCache.init(cacheRoot)

        val key = "/tmp/photo.jpg|1234|5678|10000|16000000|85"
        val cacheDir = cacheRoot.resolve("encoded_images").apply { mkdirs() }
        val target = cacheDir.resolve("${sha256Hex("2|$key")}.jpg")
        target.writeBytes(ByteArray(0))
        assertTrue(target.isFile)
        assertEquals(0L, target.length())

        assertNull(ImageEncodeCache.get(key))

        val firstBytes = byteArrayOf(10, 20, 30, 40)
        ImageEncodeCache.put(key, firstBytes)
        assertArrayEquals(firstBytes, ImageEncodeCache.get(key)?.readBytes())

        val secondBytes = byteArrayOf(50, 60, 70, 80, 90)
        ImageEncodeCache.put(key, secondBytes)
        assertArrayEquals(secondBytes, ImageEncodeCache.get(key)?.readBytes())

        val leftoverParts = cacheDir.listFiles { _, name -> name.endsWith(".part") }.orEmpty()
        assertTrue(leftoverParts.isEmpty())
    }

    @Test
    fun `get refreshes mtime and put trims least recently used jpg entries above 128MB`() {
        val cacheRoot = tempFolder.newFolder("cache-lru")
        val cacheDir = cacheRoot.resolve("encoded_images").apply { mkdirs() }

        val k1 = "key-1"
        val k2 = "key-2"
        val k3 = "key-3"
        val k4 = "key-4"

        val f1 = cacheDir.resolve("${sha256Hex("2|$k1")}.jpg")
        val f2 = cacheDir.resolve("${sha256Hex("2|$k2")}.jpg")
        val f3 = cacheDir.resolve("${sha256Hex("2|$k3")}.jpg")
        val sentinel = cacheDir.resolve("keep.png").apply {
            writeBytes(byteArrayOf(7, 8, 9))
            setLastModified(500_000L)
        }

        val fiftyMb = 50L * 1024 * 1024
        listOf(f1 to 1_000_000L, f2 to 2_000_000L, f3 to 3_000_000L).forEach { (file, mtime) ->
            RandomAccessFile(file, "rw").use { it.setLength(fiftyMb) }
            assertTrue(file.setLastModified(mtime))
        }

        ImageEncodeCache.init(cacheRoot)

        // 命中 f1 会刷新其 mtime，使 f2 成为最久未使用的条目
        val hit = ImageEncodeCache.get(k1)
        assertNotNull(hit)
        assertTrue(f1.lastModified() > f3.lastModified())

        ImageEncodeCache.put(k4, byteArrayOf(4, 5, 6))
        val f4 = cacheDir.resolve("${sha256Hex("2|$k4")}.jpg")

        assertFalse("LRU oldest entry f2 should be evicted above 128MB", f2.exists())
        assertTrue("Refreshed entry f1 should be preserved", f1.exists())
        assertTrue("Newer entry f3 should be preserved", f3.exists())
        assertTrue("Newly written entry f4 should exist", f4.exists())
        assertTrue("Non-jpg file should not be touched by trim", sentinel.exists())
        assertEquals(3 to (fiftyMb * 2 + 3L), ImageEncodeCache.ledgerSnapshotForTesting())
    }

    @Test
    fun `in-memory ledger tracks overwrites missing files and init switches without full directory scans`() {
        val rootA = tempFolder.newFolder("ledger-a")
        val rootB = tempFolder.newFolder("ledger-b")
        ImageEncodeCache.init(rootA)

        ImageEncodeCache.put("k1", ByteArray(100) { 1 })
        assertEquals(1 to 100L, ImageEncodeCache.ledgerSnapshotForTesting())

        // Overwriting same key updates ledger delta accurately
        ImageEncodeCache.put("k1", ByteArray(40) { 2 })
        assertEquals(1 to 40L, ImageEncodeCache.ledgerSnapshotForTesting())

        ImageEncodeCache.put("k2", ByteArray(60) { 3 })
        assertEquals(2 to 100L, ImageEncodeCache.ledgerSnapshotForTesting())

        // External eviction of k1 self-heals ledger on get() miss
        val f1 = rootA.resolve("encoded_images").resolve("${sha256Hex("2|k1")}.jpg")
        assertTrue(f1.delete())
        assertNull(ImageEncodeCache.get("k1"))
        assertEquals(1 to 60L, ImageEncodeCache.ledgerSnapshotForTesting())

        // Switching cache root resets ledger cleanly
        ImageEncodeCache.init(rootB)
        assertEquals(0 to 0L, ImageEncodeCache.ledgerSnapshotForTesting())
        ImageEncodeCache.put("b1", ByteArray(25) { 4 })
        assertEquals(1 to 25L, ImageEncodeCache.ledgerSnapshotForTesting())
    }

    @Test
    fun `trim keeps the 64MB size bound while readers refresh entries concurrently`() {
        val cacheRoot = tempFolder.newFolder("cache-concurrent")
        val cacheDir = cacheRoot.resolve("encoded_images").apply { mkdirs() }

        // 320 个 256KiB 稀疏文件 = 80MiB，超过 64MiB 上限；读线程不停 get() 刷新修改时间
        val keys = (0 until 320).map { "entry-$it" }
        keys.forEachIndexed { i, key ->
            val file = cacheDir.resolve("${sha256Hex("2|$key")}.jpg")
            RandomAccessFile(file, "rw").use { it.setLength(256L * 1024) }
            file.setLastModified(1_000_000L + i)
        }
        ImageEncodeCache.init(cacheRoot)

        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val readers = (0 until 8).map { t ->
            Thread {
                var i = t
                while (!stop.get()) {
                    ImageEncodeCache.get(keys[i % keys.size])
                    i += 7
                }
            }.apply { start() }
        }
        val oversized = mutableListOf<String>()
        val fillerPayload = ByteArray(256 * 1024)
        try {
            repeat(12) { iter ->
                // 每轮经 put 塞入 4MiB 新条目，触发超限淘汰并在并发 get() 下排序
                repeat(16) { j ->
                    ImageEncodeCache.put("filler-$iter-$j", fillerPayload)
                }
                val total = cacheDir.listFiles()!!.filter { it.extension == "jpg" }.sumOf { it.length() }
                if (total > ImageEncodeCache.MAX_TOTAL_BYTES) oversized += "iter=$iter total=$total"
            }
        } finally {
            stop.set(true)
            readers.forEach { it.join() }
        }
        assertTrue("trim() gave up while readers refreshed entries: $oversized", oversized.isEmpty())
    }

    @Test
    fun `put failure does not throw when cache root is a regular file`() {
        val regularFile = tempFolder.newFile("not-a-directory")
        ImageEncodeCache.init(regularFile)

        ImageEncodeCache.put("any-key", byteArrayOf(1, 2, 3))
        assertNull(ImageEncodeCache.get("any-key"))
    }

    private fun File.send(quality: Int, mimeType: String = "image/webp", render: File.(ImageCompression, Long) -> ByteArray): SendableImage =
        sendableImage(ImageSend(ImageCompression(quality = quality, format = ImageSendFormat.JPEG)), mimeType, render)

    private fun SendableImage.content(): ByteArray = when (this) {
        is SendableImage.Stored -> file.readBytes()
        is SendableImage.Encoded -> bytes
    }

    @Test
    fun `rendered image is cached until the file or the compression changes`() {
        ImageEncodeCache.init(tempFolder.newFolder("cache-encoder"))
        val source = tempFolder.newFile("sample.webp").apply {
            writeBytes(byteArrayOf(1, 2, 3, 4))
            setLastModified(1_700_000_000_000L)
        }
        var renders = 0
        val render: File.(ImageCompression, Long) -> ByteArray = { compression, _ ->
            renders++
            "jpeg-q${compression.quality}-len${length()}-mtime${lastModified()}".toByteArray()
        }

        val first = source.send(85, render = render)
        assertEquals("image/jpeg", first.mimeType)
        assertArrayEquals(first.content(), source.send(85, render = render).content())
        assertEquals(1, renders)

        assertTrue(source.setLastModified(1_700_000_100_000L))
        source.send(85, render = render)
        assertEquals(2, renders)

        source.send(70, render = render)
        assertEquals(3, renders)

        val modified = source.lastModified()
        source.writeBytes(byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))
        source.setLastModified(modified)
        source.send(70, render = render)
        assertEquals(4, renders)
    }

    @Test
    fun `cached image keeps its own mime type and is rebuilt after deletion`() {
        val cacheRoot = tempFolder.newFolder("cache-recovery")
        ImageEncodeCache.init(cacheRoot)
        val source = tempFolder.newFile("photo.webp").apply { writeBytes(byteArrayOf(9, 8, 7, 6)) }
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x42, 0x43)
        var renders = 0
        val render: File.(ImageCompression, Long) -> ByteArray = { _, _ -> renders++; png }

        assertEquals("image/png", source.send(85, render = render).mimeType)
        val cached = source.send(85, render = render)
        assertTrue(cached is SendableImage.Stored)
        assertEquals("image/png", cached.mimeType)
        assertEquals(1, renders)

        val cacheDir = cacheRoot.resolve("encoded_images")
        assertTrue(cacheDir.listFiles().orEmpty().single().delete())
        assertArrayEquals(png, source.send(85, render = render).content())
        assertEquals(2, renders)
        assertEquals(1, cacheDir.listFiles().orEmpty().size)
    }

    @Test
    fun `gif is sent as is whatever the choice`() {
        val gif = tempFolder.newFile("anim.gif").apply { writeBytes("GIF89a_animated_payload".toByteArray()) }
        for (send in listOf(null, ImageSend(), ImageSend(ImageCompression(maxEdge = 10)))) {
            val sent = gif.sendableImage(send, "image/gif") { _, _ -> error("GIF must not be rendered") }
            assertEquals("image/gif", sent.mimeType)
            assertArrayEquals(gif.readBytes(), sent.content())
        }
    }

    @Test
    fun `unmarked image keeps the original limits`() {
        val source = tempFolder.newFile("old.png").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        source.sendableImage(null, "image/png") { compression, maxPixels ->
            assertEquals(10_000, compression.maxEdge)
            assertEquals(85, compression.quality)
            assertEquals(16_000_000L, maxPixels)
            byteArrayOf(0xFF.toByte(), 0xD8.toByte())
        }
    }
}
