package me.rerere.rikkihub.data.ocr

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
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
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class PaddleOcrRuntimeTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: HttpServer
    private lateinit var serverExecutor: ExecutorService
    private lateinit var scope: CoroutineScope
    private lateinit var client: OkHttpClient
    private lateinit var baseDir: File

    private val detBytes = ByteArray(4096) { ((it * 31) and 0xFF).toByte() }
    private val recBytes = ByteArray(8192) { ((it * 17 + 5) and 0xFF).toByte() }
    private val dictBytes = """
        PostProcess:
          character_dict:
          - a
          - b
          - c
    """.trimIndent().toByteArray(Charsets.UTF_8)

    private val detSha by lazy { sha256(detBytes) }
    private val recSha by lazy { sha256(recBytes) }
    private val dictSha by lazy { sha256(dictBytes) }

    @Before
    fun setUp() {
        baseDir = tempFolder.newFolder("offline_ocr")
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        client = OkHttpClient.Builder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .build()
        serverExecutor = Executors.newCachedThreadPool()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = serverExecutor
            start()
        }
    }

    @After
    fun tearDown() {
        scope.cancel()
        server.stop(0)
        serverExecutor.shutdownNow()
        client.dispatcher.executorService.shutdownNow()
        client.connectionPool.evictAll()
    }

    private fun baseUrl(): String = "http://127.0.0.1:${server.address.port}"

    private fun testSpecs(
        primaryPrefix: String = "/primary",
        fallbackPrefix: String = "/fallback",
        includeFallback: Boolean = true,
    ): List<OfflineOcrModelFileSpec> {
        fun urls(name: String): List<String> = buildList {
            add("${baseUrl()}$primaryPrefix/$name")
            if (includeFallback) add("${baseUrl()}$fallbackPrefix/$name")
        }
        return listOf(
            OfflineOcrModelFileSpec(OfflineOcrModelSpec.DET_MODEL_FILE, detBytes.size.toLong(), detSha, urls("det.onnx")),
            OfflineOcrModelFileSpec(OfflineOcrModelSpec.REC_MODEL_FILE, recBytes.size.toLong(), recSha, urls("rec.onnx")),
            OfflineOcrModelFileSpec(OfflineOcrModelSpec.REC_DICT_FILE, dictBytes.size.toLong(), dictSha, urls("rec.yml")),
        )
    }

    private fun mountValidFiles(prefix: String, hitCounter: AtomicInteger? = null) {
        val map = mapOf(
            "det.onnx" to detBytes,
            "rec.onnx" to recBytes,
            "rec.yml" to dictBytes,
        )
        for ((name, bytes) in map) {
            server.createContext("$prefix/$name") { exchange ->
                hitCounter?.incrementAndGet()
                sendBytes(exchange, 200, bytes)
            }
        }
    }

    private fun sendBytes(exchange: HttpExchange, status: Int, bytes: ByteArray) {
        try {
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        } finally {
            exchange.close()
        }
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun stagingDirs(): List<File> =
        baseDir.listFiles()?.filter { it.name.startsWith(PaddleOcrRuntime.STAGING_DIR_PREFIX) }.orEmpty()

    private fun versionDirs(): List<File> =
        baseDir.listFiles()?.filter { it.name.startsWith(PaddleOcrRuntime.VERSION_DIR_PREFIX) }.orEmpty()

    @Test
    fun successfulDownloadVerifiesSha256AndCommitsAtomically() = runBlocking {
        mountValidFiles("/primary")
        val specs = testSpecs()
        val expectedTotal = specs.sumOf { it.expectedBytes }

        val runtime = PaddleOcrRuntime(baseDir, client, scope, modelFiles = specs)
        assertEquals(OfflineOcrModelState.NotInstalled, runtime.modelState.value)
        assertFalse(runtime.isInstalled())

        runtime.startDownload()
        val ready = withTimeout(10_000L) {
            runtime.modelState.first { it is OfflineOcrModelState.Ready }
        } as OfflineOcrModelState.Ready

        assertTrue(runtime.isInstalled())
        assertEquals(expectedTotal, ready.sizeBytes)
        assertTrue(stagingDirs().isEmpty())
        assertEquals(1, versionDirs().size)

        val pointer = File(baseDir, PaddleOcrRuntime.CURRENT_POINTER_FILE)
        assertTrue(pointer.isFile)
        val liveDir = runtime.currentInstalledDir()
        assertNotNull(liveDir)
        assertEquals(liveDir!!.name, pointer.readText().trim())
        assertTrue(File(liveDir, PaddleOcrRuntime.MANIFEST_FILE_NAME).isFile)
        assertArrayEquals(detBytes, File(liveDir, OfflineOcrModelSpec.DET_MODEL_FILE).readBytes())
        assertArrayEquals(recBytes, File(liveDir, OfflineOcrModelSpec.REC_MODEL_FILE).readBytes())
        assertArrayEquals(dictBytes, File(liveDir, OfflineOcrModelSpec.REC_DICT_FILE).readBytes())

        // A new runtime instance on the same directory starts directly in Ready.
        val restarted = PaddleOcrRuntime(baseDir, client, scope, modelFiles = specs)
        assertEquals(OfflineOcrModelState.Ready(expectedTotal), restarted.modelState.value)
    }

    @Test
    fun primaryHttp500FallsBackToSecondaryMirrorAndSucceeds() = runBlocking {
        val primaryHits = AtomicInteger(0)
        val fallbackHits = AtomicInteger(0)
        for (name in listOf("det.onnx", "rec.onnx", "rec.yml")) {
            server.createContext("/primary/$name") { exchange ->
                primaryHits.incrementAndGet()
                sendBytes(exchange, 500, "internal error".toByteArray())
            }
        }
        mountValidFiles("/fallback", hitCounter = fallbackHits)

        val specs = testSpecs()
        val runtime = PaddleOcrRuntime(baseDir, client, scope, modelFiles = specs)
        runtime.startDownload()

        val ready = withTimeout(10_000L) {
            runtime.modelState.first { it is OfflineOcrModelState.Ready }
        } as OfflineOcrModelState.Ready

        assertEquals(specs.sumOf { it.expectedBytes }, ready.sizeBytes)
        assertEquals(3, primaryHits.get())
        assertEquals(3, fallbackHits.get())
        assertTrue(stagingDirs().isEmpty())
    }

    @Test
    fun sha256MismatchDeletesStagingAndPreservesExistingValidInstall() = runBlocking {
        mountValidFiles("/good")
        val corruptDet = detBytes.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        server.createContext("/bad/det.onnx") { exchange -> sendBytes(exchange, 200, corruptDet) }
        server.createContext("/bad/rec.onnx") { exchange -> sendBytes(exchange, 200, recBytes) }
        server.createContext("/bad/rec.yml") { exchange -> sendBytes(exchange, 200, dictBytes) }

        val goodSpecs = testSpecs(primaryPrefix = "/good", includeFallback = false)
        val initialRuntime = PaddleOcrRuntime(baseDir, client, scope, modelFiles = goodSpecs)
        initialRuntime.startDownload()
        withTimeout(10_000L) {
            initialRuntime.modelState.first { it is OfflineOcrModelState.Ready }
        }
        val originalDir = initialRuntime.currentInstalledDir()!!
        val originalPointerText = File(baseDir, PaddleOcrRuntime.CURRENT_POINTER_FILE).readText()

        // Re-download against corrupt mirror on same baseDir.
        val badSpecs = testSpecs(primaryPrefix = "/bad", fallbackPrefix = "/bad", includeFallback = false)
        val reDownloadRuntime = PaddleOcrRuntime(baseDir, client, scope, modelFiles = badSpecs)
        assertTrue(reDownloadRuntime.modelState.value is OfflineOcrModelState.Ready)

        reDownloadRuntime.startDownload()
        val error = withTimeout(10_000L) {
            reDownloadRuntime.modelState.first { it is OfflineOcrModelState.Error }
        } as OfflineOcrModelState.Error

        assertEquals(OfflineOcrErrorReason.CHECKSUM_MISMATCH, error.reason)
        assertTrue("Staging directory must be deleted on mismatch", stagingDirs().isEmpty())
        assertEquals(originalPointerText, File(baseDir, PaddleOcrRuntime.CURRENT_POINTER_FILE).readText())
        assertEquals(originalDir, reDownloadRuntime.currentInstalledDir())
        assertArrayEquals(detBytes, File(originalDir, OfflineOcrModelSpec.DET_MODEL_FILE).readBytes())
    }

    @Test
    fun oversizedChunkedBodyFailsHardCapWithChecksumMismatch() = runBlocking {
        server.createContext("/oversized/det.onnx") { exchange ->
            try {
                exchange.sendResponseHeaders(200, 0) // chunked, unknown Content-Length
                exchange.responseBody.use { out ->
                    out.write(detBytes)
                    out.write(ByteArray(64) { 1 })
                }
            } catch (_: Throwable) {
                // Client aborts stream as soon as byte limit is exceeded.
            } finally {
                exchange.close()
            }
        }
        val specs = testSpecs(primaryPrefix = "/oversized", includeFallback = false)
        val runtime = PaddleOcrRuntime(baseDir, client, scope, modelFiles = specs)

        runtime.startDownload()
        val error = withTimeout(10_000L) {
            runtime.modelState.first { it is OfflineOcrModelState.Error }
        } as OfflineOcrModelState.Error

        assertEquals(OfflineOcrErrorReason.CHECKSUM_MISMATCH, error.reason)
        assertTrue(stagingDirs().isEmpty())
        assertNull(runtime.currentInstalledDir())
    }

    @Test
    fun cancelMidDownloadDoesNotTryFallbackAndCleansOnlyOwnStaging() = runBlocking {
        val firstChunkSent = CountDownLatch(1)
        val releaseServer = CountDownLatch(1)
        val fallbackHits = AtomicInteger(0)
        val requestCounter = AtomicInteger(0)

        server.createContext("/slow/det.onnx") { exchange ->
            val reqNum = requestCounter.incrementAndGet()
            if (reqNum == 1) {
                try {
                    exchange.sendResponseHeaders(200, detBytes.size.toLong())
                    exchange.responseBody.use { out ->
                        out.write(detBytes, 0, 128)
                        out.flush()
                        firstChunkSent.countDown()
                        releaseServer.await(5, TimeUnit.SECONDS)
                    }
                } catch (_: Throwable) {
                    // Expected when client cancels OkHttp call.
                } finally {
                    exchange.close()
                }
            } else {
                sendBytes(exchange, 200, detBytes)
            }
        }
        server.createContext("/slow/rec.onnx") { exchange -> sendBytes(exchange, 200, recBytes) }
        server.createContext("/slow/rec.yml") { exchange -> sendBytes(exchange, 200, dictBytes) }
        mountValidFiles("/fallback", hitCounter = fallbackHits)

        val specs = testSpecs(primaryPrefix = "/slow", fallbackPrefix = "/fallback")
        val runtime = PaddleOcrRuntime(baseDir, client, scope, modelFiles = specs)

        try {
            runtime.startDownload()
            assertTrue("First chunk did not start streaming", firstChunkSent.await(5, TimeUnit.SECONDS))

            // Wait briefly until first staging dir is visible on disk, then cancel.
            val cancelledStagingName = withTimeout(5_000L) {
                while (stagingDirs().isEmpty()) {
                    kotlinx.coroutines.delay(10)
                }
                stagingDirs().single().name
            }

            runtime.cancelDownload()
            assertEquals(OfflineOcrModelState.NotInstalled, runtime.modelState.value)

            // Immediately start a second download: first download's cleanup must not break the second.
            runtime.startDownload()
            val ready = withTimeout(10_000L) {
                runtime.modelState.first { it is OfflineOcrModelState.Ready }
            } as OfflineOcrModelState.Ready

            assertEquals(specs.sumOf { it.expectedBytes }, ready.sizeBytes)
            assertEquals("Cancelled download must never hit fallback mirror", 0, fallbackHits.get())
            withTimeout(5_000L) {
                while (File(baseDir, cancelledStagingName).exists()) {
                    kotlinx.coroutines.delay(10)
                }
            }
            assertTrue(stagingDirs().isEmpty())
        } finally {
            releaseServer.countDown()
        }
    }

    @Test
    fun cancelReDownloadRestoresReadyAndPreservesExistingLiveInstall() = runBlocking {
        mountValidFiles("/good")
        val goodSpecs = testSpecs(primaryPrefix = "/good", includeFallback = false)
        val initial = PaddleOcrRuntime(baseDir, client, scope, modelFiles = goodSpecs)
        initial.startDownload()
        withTimeout(10_000L) {
            initial.modelState.first { it is OfflineOcrModelState.Ready }
        }
        val originalDir = initial.currentInstalledDir()!!

        val streamStarted = CountDownLatch(1)
        val releaseStream = CountDownLatch(1)
        val fallbackHits = AtomicInteger(0)
        server.createContext("/slow2/det.onnx") { exchange ->
            try {
                exchange.sendResponseHeaders(200, detBytes.size.toLong())
                exchange.responseBody.use { out ->
                    out.write(detBytes, 0, 128)
                    out.flush()
                    streamStarted.countDown()
                    releaseStream.await(5, TimeUnit.SECONDS)
                }
            } catch (_: Throwable) {
                // Expected on cancellation.
            } finally {
                exchange.close()
            }
        }
        mountValidFiles("/fallback2", hitCounter = fallbackHits)

        val slowSpecs = testSpecs(primaryPrefix = "/slow2", fallbackPrefix = "/fallback2")
        val runtime = PaddleOcrRuntime(baseDir, client, scope, modelFiles = slowSpecs)
        assertTrue(runtime.modelState.value is OfflineOcrModelState.Ready)

        try {
            runtime.startDownload()
            assertTrue(streamStarted.await(5, TimeUnit.SECONDS))

            runtime.cancelDownload()

            assertEquals(OfflineOcrModelState.Ready(slowSpecs.sumOf { it.expectedBytes }), runtime.modelState.value)
            assertEquals(originalDir, runtime.currentInstalledDir())
            assertEquals(0, fallbackHits.get())
            withTimeout(5_000L) {
                while (stagingDirs().isNotEmpty()) {
                    kotlinx.coroutines.delay(10)
                }
            }
        } finally {
            releaseStream.countDown()
        }
    }

    @Test
    fun modelSpecMatchesPinnedHybridPackMetadata() {
        assertEquals("ppocrv6_hybrid_v1", OfflineOcrModelSpec.PACK_VERSION)
        assertEquals(3, OfflineOcrModelSpec.FILES.size)
        assertEquals(23_090_547L, OfflineOcrModelSpec.totalExpectedBytes)
        for (file in OfflineOcrModelSpec.FILES) {
            assertEquals(64, file.sha256.length)
            assertEquals(2, file.urls.size)
            assertTrue(file.urls[0].startsWith("https://modelscope.cn/"))
            assertTrue(file.urls[1].startsWith("https://huggingface.co/"))
        }
    }

    @Test
    fun deleteModelInvalidatesInFlightDownloadAndRemovesLiveInstall() = runBlocking {
        mountValidFiles("/good")
        val goodSpecs = testSpecs(primaryPrefix = "/good", includeFallback = false)
        val initial = PaddleOcrRuntime(baseDir, client, scope, modelFiles = goodSpecs)
        initial.startDownload()
        withTimeout(10_000L) {
            initial.modelState.first { it is OfflineOcrModelState.Ready }
        }
        assertNotNull(initial.currentInstalledDir())

        val stallStarted = CountDownLatch(1)
        val releaseStall = CountDownLatch(1)
        server.createContext("/stalled/det.onnx") { exchange -> sendBytes(exchange, 200, detBytes) }
        server.createContext("/stalled/rec.onnx") { exchange ->
            try {
                exchange.sendResponseHeaders(200, recBytes.size.toLong())
                exchange.responseBody.use { out ->
                    out.write(recBytes, 0, 256)
                    out.flush()
                    stallStarted.countDown()
                    releaseStall.await(5, TimeUnit.SECONDS)
                }
            } catch (_: Throwable) {
                // Expected when deleteModel cancels active call.
            } finally {
                exchange.close()
            }
        }
        server.createContext("/stalled/rec.yml") { exchange -> sendBytes(exchange, 200, dictBytes) }

        val stalledSpecs = testSpecs(primaryPrefix = "/stalled", includeFallback = false)
        val runtime = PaddleOcrRuntime(baseDir, client, scope, modelFiles = stalledSpecs)
        assertTrue(runtime.modelState.value is OfflineOcrModelState.Ready)

        try {
            runtime.startDownload()
            assertTrue("In-flight download did not reach rec.onnx", stallStarted.await(5, TimeUnit.SECONDS))

            runtime.deleteModel()

            assertEquals(OfflineOcrModelState.NotInstalled, runtime.modelState.value)
            assertNull(runtime.currentInstalledDir())
            assertFalse(File(baseDir, PaddleOcrRuntime.CURRENT_POINTER_FILE).exists())
            assertTrue(versionDirs().isEmpty())
            assertTrue(stagingDirs().isEmpty())
        } finally {
            releaseStall.countDown()
        }
    }

    @Test
    fun startupCleansOrphanedStagingTempAndOldVersionDirs() = runBlocking {
        mountValidFiles("/good")
        val specs = testSpecs(primaryPrefix = "/good", includeFallback = false)

        val installer = PaddleOcrRuntime(baseDir, client, scope, modelFiles = specs)
        installer.startDownload()
        withTimeout(10_000L) {
            installer.modelState.first { it is OfflineOcrModelState.Ready }
        }
        val liveDir = installer.currentInstalledDir()!!

        // Plant orphans simulating interrupted downloads & previous versions.
        val orphanStaging = File(baseDir, "staging-orphaned-123").apply { mkdirs(); File(this, "det.onnx.part").writeBytes(detBytes) }
        val orphanVersion = File(baseDir, "v1-old-version").apply { mkdirs(); File(this, "det.onnx").writeBytes(detBytes) }
        val orphanTmp = File(baseDir, "current-crashed.tmp").apply { writeText("v1-old-version") }

        val restarted = PaddleOcrRuntime(baseDir, client, scope, modelFiles = specs)

        assertEquals(OfflineOcrModelState.Ready(specs.sumOf { it.expectedBytes }), restarted.modelState.value)
        assertEquals(liveDir, restarted.currentInstalledDir())
        assertFalse(orphanStaging.exists())
        assertFalse(orphanVersion.exists())
        assertFalse(orphanTmp.exists())

        // Corrupt the live manifest version and confirm startup cleans up to NotInstalled.
        File(liveDir, PaddleOcrRuntime.MANIFEST_FILE_NAME).writeText("""{"packVersion":"obsolete_v0","files":[]}""")
        val afterCorruption = PaddleOcrRuntime(baseDir, client, scope, modelFiles = specs)
        assertEquals(OfflineOcrModelState.NotInstalled, afterCorruption.modelState.value)
        assertFalse(liveDir.exists())
        assertFalse(File(baseDir, PaddleOcrRuntime.CURRENT_POINTER_FILE).exists())
    }

    @Test
    fun releaseNowAndOnTrimMemoryWhenIdleCompleteCleanly() = runBlocking {
        val runtime = PaddleOcrRuntime(baseDir, client, scope, modelFiles = testSpecs(includeFallback = false))
        runtime.onTrimMemory()
        runtime.releaseNow()
        assertEquals(OfflineOcrModelState.NotInstalled, runtime.modelState.value)
    }
}
