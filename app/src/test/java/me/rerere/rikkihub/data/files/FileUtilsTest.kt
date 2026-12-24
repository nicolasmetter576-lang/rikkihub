package me.rerere.rikkihub.data.files

import android.content.ContextWrapper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.providers.openai.ResponseApiStreamDecoder
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.IMAGE_STAGE_PREVIEW
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.imageStageMetadata
import me.rerere.ai.ui.isTemporaryImagePreview
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.db.dao.ManagedFileDAO
import me.rerere.rikkihub.data.db.entity.ManagedFileEntity
import me.rerere.rikkihub.data.repository.FilesRepository
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URI
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import javax.imageio.ImageIO

class FileUtilsTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `sniffImageFormat detects jpeg png webp gif magic bytes and rejects non-standard headers`() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(), 0x00, 0x10)
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00)
        val webp = "RIFF\u0010\u0000\u0000\u0000WEBPVP8 ".toByteArray(Charsets.ISO_8859_1)
        val gif89 = "GIF89a\u0001\u0000".toByteArray(Charsets.US_ASCII)
        val gif87 = "GIF87a\u0001\u0000".toByteArray(Charsets.US_ASCII)
        val wav = "RIFF\u0010\u0000\u0000\u0000WAVEfmt ".toByteArray(Charsets.ISO_8859_1)
        val bmp = byteArrayOf(0x42, 0x4D, 0x36, 0x00, 0x00, 0x00)

        assertEquals("image/jpeg" to "jpg", FileUtils.sniffImageFormat(jpeg))
        assertEquals("image/png" to "png", FileUtils.sniffImageFormat(png))
        assertEquals("image/webp" to "webp", FileUtils.sniffImageFormat(webp))
        assertEquals("image/gif" to "gif", FileUtils.sniffImageFormat(gif89))
        assertEquals("image/gif" to "gif", FileUtils.sniffImageFormat(gif87))

        assertNull(FileUtils.sniffImageFormat(ByteArray(0)))
        assertNull(FileUtils.sniffImageFormat(byteArrayOf(0xFF.toByte(), 0xD8.toByte())))
        assertNull(FileUtils.sniffImageFormat(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)))
        assertNull(FileUtils.sniffImageFormat(wav))
        assertNull(FileUtils.sniffImageFormat(bmp))

        val jpegFile = temp.newFile("disguised.png").apply { writeBytes(jpeg) }
        assertEquals("image/jpeg" to "jpg", FileUtils.sniffImageFormat(jpegFile))
    }

    @Test
    fun `buildUuidFileName normalizes safe extensions and falls back on unsafe or missing extensions`() {
        assertTrue(FileUtils.buildUuidFileName("Photo.JPG", "image/png").endsWith(".jpg"))
        assertTrue(FileUtils.buildUuidFileName("clip.WEBM", null).endsWith(".webm"))
        assertTrue(FileUtils.buildUuidFileName("x.1234567890abcdef", null).endsWith(".1234567890abcdef"))

        // Unsafe characters (spaces, CJK, '+', '%', >16 chars) must NOT leak into upload file extensions
        assertTrue(FileUtils.buildUuidFileName("2026.11.30 会议纪要", "text/plain").endsWith(".txt"))
        assertTrue(FileUtils.buildUuidFileName("大纲.第一章 序幕", "text/markdown").endsWith(".md"))
        assertTrue(FileUtils.buildUuidFileName("v1.0+patch", null).endsWith(".bin"))
        assertTrue(FileUtils.buildUuidFileName("bad.ext%20name", "image/jpeg").endsWith(".jpg"))
        assertTrue(FileUtils.buildUuidFileName("too_long.1234567890abcdefg", "image/webp").endsWith(".webp"))
        assertTrue(FileUtils.buildUuidFileName("README", "application/pdf").endsWith(".pdf"))
        assertTrue(FileUtils.buildUuidFileName("trailing.", "image/png; charset=binary").endsWith(".png"))
        assertTrue(FileUtils.buildUuidFileName(null, null).endsWith(".bin"))
    }

    private fun realPngBytes(): ByteArray = ByteArrayOutputStream().use { out ->
        ImageIO.write(BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "png", out)
        out.toByteArray()
    }

    private fun realJpegBytes(): ByteArray = ByteArrayOutputStream().use { out ->
        ImageIO.write(BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "jpg", out)
        out.toByteArray()
    }

    private fun realGifBytes(): ByteArray = ByteArrayOutputStream().use { out ->
        ImageIO.write(BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB), "gif", out)
        out.toByteArray()
    }

    // Canonical 1x1 lossless WebP (VP8L)
    private fun validWebpVp8lBytes(): ByteArray = byteArrayOf(
        0x52, 0x49, 0x46, 0x46, 0x12, 0x00, 0x00, 0x00,
        0x57, 0x45, 0x42, 0x50, 0x56, 0x50, 0x38, 0x4C,
        0x06, 0x00, 0x00, 0x00, 0x2F, 0x00, 0x00, 0x00,
        0x00, 0x00,
    )

    // Canonical 1x1 lossy WebP (VP8 keyframe)
    private fun validWebpVp8Bytes(): ByteArray = byteArrayOf(
        0x52, 0x49, 0x46, 0x46, 0x1E, 0x00, 0x00, 0x00,
        0x57, 0x45, 0x42, 0x50, 0x56, 0x50, 0x38, 0x20,
        0x12, 0x00, 0x00, 0x00, 0x30, 0x01, 0x00, 0x9D.toByte(),
        0x01, 0x2A, 0x01, 0x00, 0x01, 0x00, 0x02, 0x00,
        0x34, 0x25, 0xA4.toByte(), 0x00, 0x03, 0x70,
    )

    @Test
    fun `validateImageBytes accepts valid png jpeg webp gif and rejects magic-only truncated payloads`() {
        val validPng = realPngBytes()
        val validJpeg = realJpegBytes()
        val validGif = realGifBytes()
        val validWebpLossless = validWebpVp8lBytes()
        val validWebpLossy = validWebpVp8Bytes()

        assertEquals("image/png" to "png", FileUtils.validateImageBytes(validPng))
        assertEquals("image/jpeg" to "jpg", FileUtils.validateImageBytes(validJpeg))
        assertEquals("image/gif" to "gif", FileUtils.validateImageBytes(validGif))
        assertEquals("image/webp" to "webp", FileUtils.validateImageBytes(validWebpLossless))
        assertEquals("image/webp" to "webp", FileUtils.validateImageBytes(validWebpLossy))

        // Valid magic headers with truncated/corrupt payloads MUST be rejected
        val truncatedPng = validPng.copyOf(validPng.size - 8)
        val corruptedPngCrc = validPng.clone().apply { this[size - 1] = (this[size - 1].toInt() xor 0xFF).toByte() }
        val magicOnlyPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00)
        val truncatedJpeg = validJpeg.copyOf(validJpeg.size - 4)
        val magicOnlyJpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
            0x00, 0x10, 0x4A, 0x46, 0x49, 0x46, 0x00, 0x01, 0x11, 0x22, 0x33, 0x44,
        )
        val truncatedWebp = validWebpLossy.copyOf(validWebpLossy.size - 6)
        val bogusWebp = "RIFF\u0014\u0000\u0000\u0000WEBPVP8 \u0008\u0000\u0000\u000012345678".toByteArray(Charsets.ISO_8859_1)
        val truncatedGif = validGif.copyOf(validGif.size - 2)

        assertNull(FileUtils.validateImageBytes(truncatedPng))
        assertNull(FileUtils.validateImageBytes(corruptedPngCrc))
        assertNull(FileUtils.validateImageBytes(magicOnlyPng))
        assertNull(FileUtils.validateImageBytes(truncatedJpeg))
        assertNull(FileUtils.validateImageBytes(magicOnlyJpeg))
        assertNull(FileUtils.validateImageBytes(truncatedWebp))
        assertNull(FileUtils.validateImageBytes(bogusWebp))
        assertNull(FileUtils.validateImageBytes(truncatedGif))

        // Injected platformDecoder seam can reject structurally plausible bytes
        assertNull(FileUtils.validateImageBytes(validPng) { false })
        assertEquals("image/png" to "png", FileUtils.validateImageBytes(validPng) { true })

        // real RuntimeException from Android decoder MUST fail closed (null),
        // only JVM stub "not mocked" or UnsatisfiedLinkError falls back to container check.
        assertNull(
            "Real RuntimeException must NOT be treated as valid image",
            FileUtils.validateImageBytes(validPng) { throw IllegalStateException("Skia native decode failed") },
        )
        assertEquals(
            "image/png" to "png",
            FileUtils.validateImageBytes(validPng) {
                throw RuntimeException("Method decodeByteArray in android.graphics.BitmapFactory not mocked.")
            },
        )
        assertEquals(
            "image/png" to "png",
            FileUtils.validateImageBytes(validPng) { throw UnsatisfiedLinkError("libskia.so") },
        )

        // C-P2-B: On real Android device/emulator fingerprint (non-null, non-robolectric),
        // UnsatisfiedLinkError MUST fail closed (null); only JVM (null), robolectric, or "not mocked" falls back.
        val realDeviceFingerprint = "google/panther/panther:15/AP3A.241005.015/123456:user/release-keys"
        assertNull(
            "Real Android UnsatisfiedLinkError must fail closed",
            FileUtils.validateImageBytes(validPng, buildFingerprint = realDeviceFingerprint) {
                throw UnsatisfiedLinkError("dlopen failed: libhwui.so")
            },
        )
        assertNull(
            "Real Android RuntimeException must fail closed",
            FileUtils.validateImageBytes(validPng, buildFingerprint = realDeviceFingerprint) {
                throw IllegalStateException("Skia decode failed")
            },
        )
        assertEquals(
            "image/png" to "png",
            FileUtils.validateImageBytes(validPng, buildFingerprint = realDeviceFingerprint) {
                throw RuntimeException("Method decodeByteArray not mocked.")
            },
        )
        assertEquals(
            "image/png" to "png",
            FileUtils.validateImageBytes(validPng, buildFingerprint = null) {
                throw UnsatisfiedLinkError("libskia.so")
            },
        )
        assertEquals(
            "image/png" to "png",
            FileUtils.validateImageBytes(validPng, buildFingerprint = "robolectric") {
                throw UnsatisfiedLinkError("libskia.so")
            },
        )
    }

    @Test
    fun `convertBase64ImagePartToLocalFile stays compatible for quirky standard-magic images while saveBase64ImagePart stays strict`() =
        runBlocking {
            val filesDir = temp.newFolder("files-compat")
            val context = object : ContextWrapper(null) {
                override fun getFilesDir(): File = filesDir
            }
            val dao = InMemoryManagedFileDAO()
            val manager = FilesManager(context, FilesRepository(dao), AppScope())

            // Quirky JPEG magic payload that fails strict structure check (e.g. missing EOI from third-party gateway)
            val quirkyJpeg = realJpegBytes().let { it.copyOf(it.size - 4) }
            val quirkyPart = UIMessagePart.Image(
                url = "data:image/jpeg;base64,${Base64.getEncoder().encodeToString(quirkyJpeg)}",
            )

            // Strict saveBase64ImagePart (Codex/Responses streaming) MUST reject it
            val strictResult = manager.saveBase64ImagePart(quirkyPart, validator = { true }) {
                Triple(validWebpVp8lBytes(), "image/webp", "webp")
            }
            assertTrue("saveBase64ImagePart must stay strict", strictResult.isFailure)

            // Legacy convertBase64ImagePartToLocalFile (Google/ChatCompletions):
            // 1) If fallbackTranscoder decodes it, persist transcoded bytes
            val transcodedBytes = validWebpVp8lBytes()
            val msg = UIMessage.assistant("compat").copy(parts = listOf(quirkyPart))
            val transcodedMsg = manager.convertBase64ImagePartToLocalFile(msg, validator = { true }) {
                Triple(transcodedBytes, "image/webp", "webp")
            }
            val transcodedImg = transcodedMsg.parts.single() as UIMessagePart.Image
            assertTrue("convertBase64ImagePartToLocalFile should persist transcoded fallback", transcodedImg.url.startsWith("file:///"))
            assertFalse(transcodedMsg.hasBase64Part())
            assertArrayEquals(transcodedBytes, File(URI(transcodedImg.url)).readBytes())

            // 2) If fallbackTranscoder returns null but sniffImageFormat matched, fall back to sniffed raw bytes (pre-PR compatibility)
            val sniffFallbackMsg = manager.convertBase64ImagePartToLocalFile(msg, validator = { true }) { null }
            val sniffImg = sniffFallbackMsg.parts.single() as UIMessagePart.Image
            assertTrue("convertBase64ImagePartToLocalFile should fall back to sniffed bytes instead of crashing DB assertion", sniffImg.url.startsWith("file:///"))
            assertTrue(sniffImg.url.endsWith(".jpg"))
            assertFalse(sniffFallbackMsg.hasBase64Part())
            assertArrayEquals(quirkyJpeg, File(URI(sniffImg.url)).readBytes())
        }

    @Test
    fun `convertBase64ImagePartToLocalFile writes standard formats raw tolerates MIME wraps and handles fallback`() = runBlocking {
        val filesDir = temp.newFolder("files")
        val context = object : ContextWrapper(null) {
            override fun getFilesDir(): File = filesDir
        }
        val dao = InMemoryManagedFileDAO()
        val manager = FilesManager(context, FilesRepository(dao), AppScope())

        val jpegPayload = realJpegBytes()
        // MIME Base64 with \r\n line wraps AND mislabeled declared MIME (data:image/png for JPEG bytes)
        val wrappedJpegB64 = Base64.getMimeEncoder(8, "\r\n".toByteArray()).encodeToString(jpegPayload)
        val webpPayload = validWebpVp8lBytes()
        val gifPayload = realGifBytes()
        val bmpPayload = byteArrayOf(0x42, 0x4D, 0x1A, 0x00, 0x00, 0x00)

        val inputMessage = UIMessage.assistant("generated").copy(
            parts = listOf(
                UIMessagePart.Text("caption"),
                UIMessagePart.Image("data:image/png;base64,$wrappedJpegB64"),
                UIMessagePart.Image("data:image/webp;base64,${Base64.getEncoder().encodeToString(webpPayload)}"),
                UIMessagePart.Image("data:image/gif;base64,${Base64.getEncoder().encodeToString(gifPayload)}"),
                UIMessagePart.Image("data:image/bmp;base64,${Base64.getEncoder().encodeToString(bmpPayload)}"),
                UIMessagePart.Image("https://example.com/remote.png"),
            )
        )

        var fallbackInvocations = 0
        val transcodedWebp = validWebpVp8Bytes()
        val converted = manager.convertBase64ImagePartToLocalFile(inputMessage) { raw ->
            fallbackInvocations++
            assertArrayEquals(bmpPayload, raw)
            Triple(transcodedWebp, "image/webp", "webp")
        }

        // Standard JPEG/WebP/GIF must bypass fallbackTranscoder completely (zero Bitmap decode!)
        assertEquals(1, fallbackInvocations)

        val jpgPart = converted.parts[1] as UIMessagePart.Image
        assertTrue(jpgPart.url.startsWith("file:///"))
        assertTrue(jpgPart.url.endsWith(".jpg"))
        val savedJpg = File(URI(jpgPart.url))
        assertArrayEquals(jpegPayload, savedJpg.readBytes())
        assertTrue(manager.attachmentLeases.isLeased("upload/${savedJpg.name}"))

        val webpPart = converted.parts[2] as UIMessagePart.Image
        assertTrue(webpPart.url.endsWith(".webp"))
        assertArrayEquals(webpPayload, File(URI(webpPart.url)).readBytes())

        val gifPart = converted.parts[3] as UIMessagePart.Image
        assertTrue(gifPart.url.endsWith(".gif"))
        assertArrayEquals(gifPayload, File(URI(gifPart.url)).readBytes())

        val bmpPart = converted.parts[4] as UIMessagePart.Image
        assertTrue(bmpPart.url.endsWith(".webp"))
        assertArrayEquals(transcodedWebp, File(URI(bmpPart.url)).readBytes())

        val remotePart = converted.parts[5] as UIMessagePart.Image
        assertEquals("https://example.com/remote.png", remotePart.url)

        // Null decode / corrupt payload safely keeps original part without throwing
        val corruptMsg = UIMessage.assistant("").copy(
            parts = listOf(UIMessagePart.Image("data:image/bmp;base64,${Base64.getEncoder().encodeToString(bmpPayload)}"))
        )
        val preserved = manager.convertBase64ImagePartToLocalFile(corruptMsg) { null }
        assertEquals(corruptMsg.parts, preserved.parts)

        // Managed entity is inserted synchronously by saveManagedUpload
        val trackedJpg = dao.getByPath("upload/${savedJpg.name}")
        assertNotNull(trackedJpg)
        assertEquals("image/jpeg", trackedJpg!!.mimeType)
        assertEquals("image.jpg", trackedJpg.displayName)
    }

    @Test
    fun `saveBase64ImagePart rejects truncated standard images without persisting files or DB rows`() = runBlocking {
        val filesDir = temp.newFolder("files-reject")
        val context = object : ContextWrapper(null) {
            override fun getFilesDir(): File = filesDir
        }
        val dao = InMemoryManagedFileDAO()
        val manager = FilesManager(context, FilesRepository(dao), AppScope())

        val truncatedPng = realPngBytes().let { it.copyOf(it.size - 10) }
        val truncatedJpeg = realJpegBytes().let { it.copyOf(it.size - 6) }
        val truncatedWebp = validWebpVp8Bytes().let { it.copyOf(it.size - 4) }

        var fallbackCalls = 0
        for ((mime, bytes) in listOf(
            "image/png" to truncatedPng,
            "image/jpeg" to truncatedJpeg,
            "image/webp" to truncatedWebp,
        )) {
            val part = UIMessagePart.Image(
                url = "data:$mime;base64,${Base64.getEncoder().encodeToString(bytes)}",
                metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW),
            )
            val result = manager.saveBase64ImagePart(part, validator = { true }) {
                fallbackCalls++
                Triple(validWebpVp8lBytes(), "image/webp", "webp")
            }
            assertTrue("expected failure for truncated $mime", result.isFailure)
        }
        assertEquals(0, fallbackCalls)
        assertTrue(dao.getAllByFolder(FileFolders.UPLOAD).isEmpty())
        val uploadDir = File(filesDir, FileFolders.UPLOAD)
        assertTrue(uploadDir.listFiles().orEmpty().isEmpty())

        // Valid image succeeds, strips image_stage metadata, writes file & DB row & lease synchronously
        val validPart = UIMessagePart.Image(
            url = "data:image/png;base64,${Base64.getEncoder().encodeToString(realPngBytes())}",
            metadata = imageStageMetadata(IMAGE_STAGE_PREVIEW),
        )
        val persisted = manager.saveBase64ImagePart(validPart, validator = { true }).getOrThrow()
        assertTrue(persisted.url.startsWith("file:///"))
        assertFalse(persisted.isTemporaryImagePreview())
        assertNull(persisted.metadata)
        val savedFile = File(URI(persisted.url))
        assertTrue(savedFile.exists())
        assertTrue(manager.attachmentLeases.isLeased("upload/${savedFile.name}"))
        assertNotNull(dao.getByPath("upload/${savedFile.name}"))
    }

    @Test
    fun `saveManagedUpload rolls back disk file DB row and lease when cancelled mid insert`() = runBlocking {
        val filesDir = temp.newFolder("files-cancel")
        val context = object : ContextWrapper(null) {
            override fun getFilesDir(): File = filesDir
        }
        val insertEntered = CompletableDeferred<Unit>()
        val allowInsertFinish = CompletableDeferred<Unit>()
        var insertedRelativePath: String? = null
        val dao = InMemoryManagedFileDAO(
            onBeforeInsert = { file ->
                insertedRelativePath = file.relativePath
                insertEntered.complete(Unit)
                allowInsertFinish.await()
            }
        )
        val manager = FilesManager(context, FilesRepository(dao), AppScope())
        val png = realPngBytes()

        val job = launch(start = CoroutineStart.UNDISPATCHED) {
            manager.saveManagedUpload("image.png", "image/png") { out ->
                out.write(png)
            }
        }
        insertEntered.await()
        // Cancel while Room insert is in flight inside NonCancellable
        job.cancel()
        allowInsertFinish.complete(Unit)
        job.join()

        assertTrue(job.isCancelled)
        assertNotNull(insertedRelativePath)
        assertFalse("Lease must be released after rollback", manager.attachmentLeases.isLeased(insertedRelativePath!!))
        assertTrue("DB must have zero orphan rows after cancellation", dao.getAllByFolder(FileFolders.UPLOAD).isEmpty())
        val uploadDir = File(filesDir, FileFolders.UPLOAD)
        assertTrue("Disk must have zero orphan files after cancellation", uploadDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `syncFolder batches inserts and orphan deletes in 500-item chunks without per-file queries`() = runBlocking {
        val filesDir = temp.newFolder("sync-batch-files")
        val uploadDir = File(filesDir, FileFolders.UPLOAD).apply { mkdirs() }
        val context = object : ContextWrapper(null) {
            override fun getFilesDir(): File = filesDir
        }
        val dao = InMemoryManagedFileDAO()
        val manager = FilesManager(context, FilesRepository(dao), AppScope())

        val createdFiles = (1..1_050).map { index ->
            File(uploadDir, "item_$index.txt").apply { writeText("payload-$index") }
        }

        val firstSync = manager.syncFolder(FileFolders.UPLOAD)
        assertEquals(1_050, firstSync.inserted)
        assertEquals(0, firstSync.removed)
        assertEquals(1, dao.getAllByFolderCalls)
        assertEquals(0, dao.getByPathCalls)
        assertEquals(listOf(500, 500, 50), dao.insertAllBatchSizes)
        assertEquals(emptyList<Int>(), dao.deleteByIdsBatchSizes)

        // Steady-state cold start: 1 query, 0 inserts, 0 deletes
        dao.resetCounters()
        val steadySync = manager.syncFolder(FileFolders.UPLOAD)
        assertEquals(0, steadySync.inserted)
        assertEquals(0, steadySync.removed)
        assertEquals(1, dao.getAllByFolderCalls)
        assertEquals(0, dao.getByPathCalls)
        assertEquals(emptyList<Int>(), dao.insertAllBatchSizes)
        assertEquals(emptyList<Int>(), dao.deleteByIdsBatchSizes)

        // Remove 600 disk files -> 2 deleteByIds chunks (500 + 100)
        createdFiles.take(600).forEach { it.delete() }
        dao.resetCounters()
        val cleanupSync = manager.syncFolder(FileFolders.UPLOAD)
        assertEquals(0, cleanupSync.inserted)
        assertEquals(600, cleanupSync.removed)
        assertEquals(1, dao.getAllByFolderCalls)
        assertEquals(listOf(500, 100), dao.deleteByIdsBatchSizes)
        assertEquals(450, dao.getAllByFolder(FileFolders.UPLOAD).size)
    }

    @Test
    fun `syncFolder insertAll IGNORE preserves concurrent upload displayName and row id`() = runBlocking {
        val filesDir = temp.newFolder("sync-ignore-files")
        val uploadDir = File(filesDir, FileFolders.UPLOAD).apply { mkdirs() }
        val diskFile = File(uploadDir, "uuid_contract.pdf").apply { writeBytes("%PDF-1.7".toByteArray()) }

        var simulatedConcurrentUploadId = -1L
        val dao = InMemoryManagedFileDAO(
            onAfterGetAllByFolder = { self ->
                if (simulatedConcurrentUploadId < 0L) {
                    simulatedConcurrentUploadId = self.insert(
                        ManagedFileEntity(
                            id = 42L,
                            folder = FileFolders.UPLOAD,
                            relativePath = "upload/${diskFile.name}",
                            displayName = "Quarterly_Report_Final.pdf",
                            mimeType = "application/pdf",
                            sizeBytes = diskFile.length(),
                            createdAt = 1_000L,
                            updatedAt = 1_000L,
                        )
                    )
                }
            }
        )
        val context = object : ContextWrapper(null) {
            override fun getFilesDir(): File = filesDir
        }
        val manager = FilesManager(context, FilesRepository(dao), AppScope())

        val syncResult = manager.syncFolder(FileFolders.UPLOAD)
        assertEquals(0, syncResult.inserted)
        assertEquals(0, syncResult.removed)

        val preserved = dao.getByPath("upload/${diskFile.name}")
        assertNotNull(preserved)
        assertEquals(42L, preserved!!.id)
        assertEquals("Quarterly_Report_Final.pdf", preserved.displayName)
    }

    @Test
    fun `saveBase64ImagePart persists normalized standard Base64 decoded from URL-safe gateway payload`() =
        runBlocking {
            val filesDir = temp.newFolder("files-urlsafe")
            val context = object : ContextWrapper(null) {
                override fun getFilesDir(): File = filesDir
            }
            val dao = InMemoryManagedFileDAO()
            val manager = FilesManager(context, FilesRepository(dao), AppScope())

            val jpegBytes = realJpegBytes()
            val urlSafeUnpadded = Base64.getUrlEncoder().withoutPadding().encodeToString(jpegBytes)
            assertTrue("Expected URL-safe JPEG payload to contain '_'", '_' in urlSafeUnpadded)

            val decoder = ResponseApiStreamDecoder()
            val handler = StreamChunkHandler()
            var messages = listOf(UIMessage.user("draw"))
            decoder.accept(
                SseEvent(
                    data = """{"type":"response.output_item.done","output_index":0,"item":{"type":"image_generation_call","id":"im_url","status":"completed","result":"$urlSafeUnpadded"}}"""
                )
            ).chunks.forEach { messages = handler.handle(messages, it) }
            decoder.accept(
                SseEvent(data = """{"type":"response.completed","response":{"id":"r_urlsafe","status":"completed","output":[]}}""")
            ).chunks.forEach { messages = handler.handle(messages, it) }

            val imagePart = messages.last().parts.filterIsInstance<UIMessagePart.Image>().single()
            val saved = manager.saveBase64ImagePart(imagePart, validator = { true }).getOrThrow()
            assertTrue(saved.url.startsWith("file:///"))
            assertTrue(saved.url.endsWith(".jpg"))
            assertArrayEquals(jpegBytes, File(URI(saved.url)).readBytes())
        }

    private suspend fun <T> withRetry(attempts: Int = 100, block: suspend () -> T?): T? {
        repeat(attempts) {
            block()?.let { return it }
            kotlinx.coroutines.delay(10)
        }
        return block()
    }

    private class InMemoryManagedFileDAO(
        private val onAfterGetAllByFolder: (suspend (InMemoryManagedFileDAO) -> Unit)? = null,
        private val onBeforeInsert: (suspend (ManagedFileEntity) -> Unit)? = null,
    ) : ManagedFileDAO {
        private val seq = AtomicLong(100L)
        private val rows = MutableStateFlow<Map<Long, ManagedFileEntity>>(emptyMap())

        var getAllByFolderCalls = 0
            private set
        var getByPathCalls = 0
            private set
        val insertAllBatchSizes = mutableListOf<Int>()
        val deleteByIdsBatchSizes = mutableListOf<Int>()

        fun resetCounters() {
            getAllByFolderCalls = 0
            getByPathCalls = 0
            insertAllBatchSizes.clear()
            deleteByIdsBatchSizes.clear()
        }

        override suspend fun insert(file: ManagedFileEntity): Long {
            onBeforeInsert?.invoke(file)
            val existing = rows.value.values.firstOrNull { it.relativePath == file.relativePath }
            val id = file.id.takeIf { it > 0L } ?: seq.getAndIncrement()
            rows.update { current ->
                val base = if (existing != null) current - existing.id else current
                base + (id to file.copy(id = id))
            }
            return id
        }

        override suspend fun insertAll(files: List<ManagedFileEntity>): List<Long> {
            insertAllBatchSizes += files.size
            val result = ArrayList<Long>(files.size)
            rows.update { current ->
                val mutable = LinkedHashMap(current)
                val knownPaths = mutable.values.mapTo(HashSet()) { it.relativePath }
                for (file in files) {
                    if (!knownPaths.add(file.relativePath)) {
                        result += -1L
                    } else {
                        val id = file.id.takeIf { it > 0L } ?: seq.getAndIncrement()
                        mutable[id] = file.copy(id = id)
                        result += id
                    }
                }
                mutable
            }
            return result
        }

        override suspend fun update(file: ManagedFileEntity) {
            rows.update { it + (file.id to file) }
        }

        override suspend fun getById(id: Long): ManagedFileEntity? = rows.value[id]

        override suspend fun getByPath(relativePath: String): ManagedFileEntity? {
            getByPathCalls++
            return rows.value.values.firstOrNull { it.relativePath == relativePath }
        }

        override suspend fun getAllByFolder(folder: String): List<ManagedFileEntity> {
            getAllByFolderCalls++
            val snapshot = rows.value.values.filter { it.folder == folder }
            onAfterGetAllByFolder?.invoke(this)
            return snapshot
        }

        override fun listByFolder(folder: String): Flow<List<ManagedFileEntity>> =
            rows.map { map -> map.values.filter { it.folder == folder }.sortedByDescending { it.createdAt } }

        override suspend fun deleteById(id: Long): Int {
            var existed = false
            rows.update { current ->
                existed = id in current
                current - id
            }
            return if (existed) 1 else 0
        }

        override suspend fun deleteByIds(ids: List<Long>): Int {
            deleteByIdsBatchSizes += ids.size
            val idSet = ids.toSet()
            var removed = 0
            rows.update { current ->
                removed = current.keys.count { it in idSet }
                current - idSet
            }
            return removed
        }

        override suspend fun deleteByPath(relativePath: String): Int {
            val target = rows.value.values.firstOrNull { it.relativePath == relativePath } ?: return 0
            return deleteById(target.id)
        }

        override suspend fun deleteByFolder(folder: String): Int {
            var removed = 0
            rows.update { current ->
                val ids = current.values.filter { it.folder == folder }.map { it.id }.toSet()
                removed = ids.size
                current - ids
            }
            return removed
        }
    }
}
