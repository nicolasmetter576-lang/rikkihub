package me.rerere.workspace.sandbox

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceFileOperationException
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceMountSelection
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.workspaceRevision
import okhttp3.Dns
import okhttp3.OkHttpClient
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.attribute.BasicFileAttributes
import java.time.Instant
import java.util.Base64
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

class SandboxBatchAndHashOptimizationTest {
    private lateinit var tempBase: File
    private lateinit var localBase: File
    private lateinit var tempRoot: File
    private lateinit var sandboxFsRoot: File
    private lateinit var fakeServer: FakeE2bServer
    private lateinit var sessions: SandboxSessions
    private lateinit var backend: SandboxWorkspaceBackend
    private lateinit var target: SandboxWorkspaceTarget

    @Before
    fun setUp() {
        tempBase = Files.createTempDirectory("sandbox-opt-test-").toFile()
        localBase = File(tempBase, "local-ws").apply { mkdirs() }
        tempRoot = File(tempBase, "local-tmp").apply { mkdirs() }
        sandboxFsRoot = File(tempBase, "sandbox-workspace").apply { mkdirs() }
        fakeServer = FakeE2bServer(sandboxFsRoot)
        fakeServer.start()

        val http = OkHttpClient.Builder()
            .dns(object : Dns {
                override fun lookup(hostname: String): List<InetAddress> =
                    listOf(InetAddress.getByName("127.0.0.1"))
            })
            .build()

        val store = InMemorySandboxIdStore(
            mutableMapOf(
                "ws1" to SandboxRecord(
                    sandboxId = "sb1",
                    appliedDomain = "sandbox.localhost:${fakeServer.port}",
                    appliedPublicAccess = true,
                ),
            ),
        )
        sessions = SandboxSessions(http = http, store = store)
        target = SandboxWorkspaceTarget(
            workspaceId = "ws1",
            config = SandboxConnectionConfig(
                apiUrl = "http://127.0.0.1:${fakeServer.port}",
                domain = "sandbox.localhost:${fakeServer.port}",
                apiKey = "test-api-key",
                template = "base",
                workspaceDir = sandboxFsRoot.canonicalPath,
                publicAccess = true,
            ),
        )
        val manager = WorkspaceManager(localBase)
        val localBackend = LocalWorkspaceBackend(manager, RootfsInstaller(manager), tempRoot, null)
        backend = SandboxWorkspaceBackend(
            sessions = sessions,
            targetProvider = { root -> if (root == "ws1") target else null },
            localBackend = localBackend,
            localTempRoot = tempRoot,
        )
    }

    @After
    fun tearDown() {
        runCatching { fakeServer.close() }
        runCatching { tempBase.deleteRecursively() }
    }

    @Test
    fun `E2bEnvd chunked Python SHA-256 hashes multi-chunk files without full read and never injects SANDBOX_HOST`() {
        // Construct a restricted bin dir containing ONLY sh/coreutils basics + python3 (NO sha256sum/shasum/openssl)
        // to force calc_sha256 down the Python 3 chunked fallback path.
        val pythonOnlyBin = File(tempBase, "python-only-bin").apply { mkdirs() }
        for (tool in listOf("sh", "dirname", "basename", "mkdir", "cp", "mv", "rm", "ln", "chmod", "stat", "wc", "cat", "python3")) {
            val found = findSystemBinary(tool)
            if (found != null) {
                Files.createSymbolicLink(File(pythonOnlyBin, tool).toPath(), found.toPath())
            }
        }
        fakeServer.overridePathEnv = pythonOnlyBin.canonicalPath

        // 300 KiB payload (> 4 x 64 KiB chunks) to verify multi-chunk hashing.
        val payload = ByteArray(300 * 1024) { i -> ((i * 31 + 17) and 0xFF).toByte() }
        val expectedSha = workspaceRevision(payload)

        // Write via SandboxWorkspaceBackend.writeText (uses E2bEnvd.writeFileAtomically) + read-only sha256RegularFileOrNull.
        val textPayload = ("chunk-line-0123456789abcdef\n").repeat(10_000) // ~280 KiB
        val expectedTextSha = workspaceRevision(textPayload.toByteArray(StandardCharsets.UTF_8))

        val entry = backend.writeText("ws1", "big.txt", textPayload, overwrite = true)
        assertEquals(textPayload.toByteArray(StandardCharsets.UTF_8).size.toLong(), entry.sizeBytes)

        // Verify atomic write script used chunked Python read and did NOT inject SANDBOX_HOST despite publicAccess = true.
        val atomicExec = fakeServer.recordedExecs.last()
        assertFalse("Internal atomic write must NOT receive SANDBOX_HOST", atomicExec.envs.containsKey("SANDBOX_HOST"))
        val scriptArg = atomicExec.args.firstOrNull { it.contains("calc_sha256") }
        assertNotNull("Expected ATOMIC_WRITE_SCRIPT in exec args", scriptArg)
        assertTrue(
            "ATOMIC_WRITE_SCRIPT must use 64 KiB chunked reader",
            scriptArg!!.contains("iter(lambda: f.read(65536),b\"\")"),
        )
        assertFalse(
            "ATOMIC_WRITE_SCRIPT must NOT call full-file .read()",
            scriptArg.contains("open(sys.argv[1],\"rb\").read()"),
        )

        // Verify revision check (read + CAS write) and read-only rootfsFileSha256OrNull on the python-only PATH.
        val remoteSha = backend.rootfsFileSha256OrNull("ws1", "/workspace/big.txt", WorkspaceMountSelection())
        assertEquals(expectedTextSha, remoteSha)
        assertFalse(
            "Read-only SHA-256 helper must NOT receive SANDBOX_HOST",
            fakeServer.recordedExecs.last().envs.containsKey("SANDBOX_HOST"),
        )

        // Also exercise binary 300 KiB file via rootfsFileSha256OrNull.
        File(sandboxFsRoot, "binary.bin").writeBytes(payload)
        assertEquals(expectedSha, backend.rootfsFileSha256OrNull("ws1", "/workspace/binary.bin", WorkspaceMountSelection()))
    }

    @Test
    fun `deleteFiles executes controlled single-RPC batch delete with symlink blocking and no rm -rf`() = runBlocking {
        File(sandboxFsRoot, "a.txt").writeText("alpha")
        File(sandboxFsRoot, "b.txt").writeText("beta")
        File(sandboxFsRoot, "folder/sub").mkdirs()
        File(sandboxFsRoot, "folder/sub/c.txt").writeText("gamma")
        val externalTarget = File(tempBase, "outside-secret.txt").apply { writeText("must survive") }
        Files.createSymbolicLink(File(sandboxFsRoot, "folder/inner-link").toPath(), externalTarget.toPath())

        fakeServer.resetRecords()
        val result = backend.deleteFiles(
            root = "ws1",
            paths = listOf("a.txt", "b.txt", "folder", "folder/sub/c.txt", "already-missing.txt"),
            area = WorkspaceStorageArea.FILES,
        )

        assertTrue("Expected zero failures: ${result.failures}", result.failures.isEmpty())
        assertEquals(setOf("a.txt", "b.txt", "folder", "already-missing.txt"), result.deletedPaths.toSet())
        assertFalse(File(sandboxFsRoot, "a.txt").exists())
        assertFalse(File(sandboxFsRoot, "b.txt").exists())
        assertFalse(File(sandboxFsRoot, "folder").exists())
        assertEquals("Symlink inside deleted folder must never follow target", "must survive", externalTarget.readText())

        // Must execute in a SINGLE exec RPC, never inject SANDBOX_HOST, and never use rm -rf.
        assertEquals("Batch delete of >=2 items should use exactly 1 exec RPC", 1, fakeServer.recordedExecs.size)
        val exec = fakeServer.recordedExecs.single()
        assertFalse("Internal batch delete must NOT receive SANDBOX_HOST", exec.envs.containsKey("SANDBOX_HOST"))
        assertFalse("Batch delete must NEVER construct rm -rf", exec.args.any { it.contains("rm -rf") })

        // Case 2: Upfront symlink in selection is rejected before deleting anything.
        File(sandboxFsRoot, "keep.txt").writeText("keep")
        Files.createSymbolicLink(File(sandboxFsRoot, "top-link.txt").toPath(), externalTarget.toPath())
        try {
            backend.deleteFiles("ws1", listOf("keep.txt", "top-link.txt"), WorkspaceStorageArea.FILES)
            fail("Expected SYMLINK_NOT_ALLOWED")
        } catch (e: WorkspaceFileOperationException) {
            assertEquals(WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED, e.code)
        }
        assertTrue("Regular sibling must remain untouched when upfront symlink check fails", File(sandboxFsRoot, "keep.txt").exists())
        assertTrue("Top-level symlink must remain untouched", Files.isSymbolicLink(File(sandboxFsRoot, "top-link.txt").toPath()))

        // Case 3: Race-injected symlink (swapped after upfront statOrNull, before batch Python runs) is blocked per-item.
        File(sandboxFsRoot, "victim.txt").writeText("will-swap-to-link")
        File(sandboxFsRoot, "ok.txt").writeText("delete-me")
        fakeServer.resetRecords()
        fakeServer.beforeNextExec = {
            File(sandboxFsRoot, "victim.txt").delete()
            Files.createSymbolicLink(File(sandboxFsRoot, "victim.txt").toPath(), externalTarget.toPath())
        }
        val raced = backend.deleteFiles("ws1", listOf("ok.txt", "victim.txt"), WorkspaceStorageArea.FILES)
        assertEquals(listOf("ok.txt"), raced.deletedPaths)
        assertEquals(1, raced.failures.size)
        assertEquals("victim.txt", raced.failures.single().path)
        assertEquals(WorkspaceFileOperationException.SYMLINK_NOT_ALLOWED, raced.failures.single().errorCode)
        assertTrue("Race-injected symlink must NOT be unlinked", Files.isSymbolicLink(File(sandboxFsRoot, "victim.txt").toPath()))
        assertEquals("must survive", externalTarget.readText())
    }

    @Test
    fun `deleteFiles falls back when python3 is absent and never replays on protocol error`() = runBlocking {
        // Case 1: Missing python3 (exit 86 before mutation) -> falls back to DELETE_ENTRY_SCRIPT per item.
        File(sandboxFsRoot, "f1.txt").writeText("1")
        File(sandboxFsRoot, "f2.txt").writeText("2")
        fakeServer.resetRecords()
        fakeServer.execInterceptor = { args, _ ->
            if (args.any { it.contains("python3") }) {
                FakeExecOverride(exitCode = SandboxWorkspaceBackend.EXIT_NO_PYTHON, stdout = "", stderr = "")
            } else {
                null
            }
        }
        val fallbackRes = backend.deleteFiles("ws1", listOf("f1.txt", "f2.txt"), WorkspaceStorageArea.FILES)
        assertTrue(fallbackRes.failures.isEmpty())
        assertEquals(setOf("f1.txt", "f2.txt"), fallbackRes.deletedPaths.toSet())
        assertFalse(File(sandboxFsRoot, "f1.txt").exists())
        assertFalse(File(sandboxFsRoot, "f2.txt").exists())
        // 1 failed python probe (exit 86) + 2 sequential DELETE_ENTRY_SCRIPT calls = 3.
        assertEquals(3, fakeServer.recordedExecs.size)

        // Case 2: Malformed / truncated protocol response -> MUST NOT blindly replay via DELETE_ENTRY_SCRIPT.
        File(sandboxFsRoot, "g1.txt").writeText("1")
        File(sandboxFsRoot, "g2.txt").writeText("2")
        fakeServer.resetRecords()
        fakeServer.execInterceptor = { _, _ ->
            FakeExecOverride(exitCode = 0, stdout = """{"v":1,"batch":"wrong-token","count":2,"results":[]}""", stderr = "")
        }
        val unconfirmed = backend.deleteFiles("ws1", listOf("g1.txt", "g2.txt"), WorkspaceStorageArea.FILES)
        assertTrue(unconfirmed.deletedPaths.isEmpty())
        assertEquals(setOf("g1.txt", "g2.txt"), unconfirmed.failures.map { it.path }.toSet())
        assertEquals("Protocol mismatch must NOT replay the batch", 1, fakeServer.recordedExecs.size)
    }

    @Test
    fun `extractArchive uses single USTAR upload to 0700 staging for pure multi-file archives and falls back for symlinks`() = runBlocking {
        // Pure USTAR header helper checks: zeroed uid/gid/special bits and >100 byte prefix splitting.
        val longRel = "a".repeat(60) + "/" + "b".repeat(50) + "/file.txt"
        val split = SandboxWorkspaceBackend.splitUstarPath(longRel)
        assertNotNull("Expected >100 byte path with slash to split into USTAR prefix+name", split)
        val header = SandboxWorkspaceBackend.buildPureUstarHeader(
            prefix = split!!.first,
            name = split.second,
            mode = 0b111_111_101_101, // includes setuid/setgid/sticky bits that MUST be stripped
            size = 42L,
            mtimeSec = 1_700_000_000L,
            typeFlag = '0'.code.toByte(),
        )
        assertEquals(512, header.size)
        assertEquals("0000755\u0000", String(header, 100, 8, StandardCharsets.US_ASCII))
        assertEquals("0000000\u0000", String(header, 108, 8, StandardCharsets.US_ASCII)) // uid = 0
        assertEquals("0000000\u0000", String(header, 116, 8, StandardCharsets.US_ASCII)) // gid = 0
        assertEquals("ustar\u000000", String(header, 257, 8, StandardCharsets.US_ASCII))
        assertNull("Path exceeding USTAR limits must be rejected", SandboxWorkspaceBackend.splitUstarPath("x".repeat(260)))

        // Case 1: ZIP with 10 regular files + empty subdir + existing target folder name clash ("bundle" already exists).
        File(sandboxFsRoot, "bundle").mkdirs()
        File(sandboxFsRoot, "bundle/existing.txt").writeText("do not overwrite")
        val bundleZip = File(sandboxFsRoot, "bundle.zip")
        ZipOutputStream(bundleZip.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("empty_sub/"))
            zos.closeEntry()
            for (i in 1..10) {
                zos.putNextEntry(ZipEntry("sub/file_%02d.txt".format(i)))
                zos.write("payload-$i-内容".toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }
        }

        fakeServer.resetRecords()
        val ustarResult = backend.extractArchive(
            root = "ws1",
            path = "bundle.zip",
            area = WorkspaceStorageArea.FILES,
            password = null,
            nameEncoding = null,
            onProgress = {},
        )

        assertEquals("bundle (1)", ustarResult.path)
        assertEquals("bundle (1)", ustarResult.name)
        assertTrue(ustarResult.isDirectory)
        assertEquals(10, ustarResult.files)
        assertEquals("do not overwrite", File(sandboxFsRoot, "bundle/existing.txt").readText())
        assertTrue(File(sandboxFsRoot, "bundle (1)/empty_sub").isDirectory)
        for (i in 1..10) {
            assertEquals("payload-$i-内容", File(sandboxFsRoot, "bundle (1)/sub/file_%02d.txt".format(i)).readText())
        }
        // Only ONE /files upload (the USTAR archive), zero per-file /tmp/.rikkihub-stage- uploads!
        assertEquals(
            "Expected single USTAR upload, uploads=${fakeServer.recordedUploads}",
            1,
            fakeServer.recordedUploads.size,
        )
        assertTrue(fakeServer.recordedUploads.single().startsWith("/tmp/.rikkihub-ustar-"))
        assertEquals(1, fakeServer.recordedExecs.size)
        assertFalse("USTAR unpack must NOT receive SANDBOX_HOST", fakeServer.recordedExecs.single().envs.containsKey("SANDBOX_HOST"))
        // Temp staging dir inside workspace must be cleaned up.
        assertFalse(sandboxFsRoot.list().orEmpty().any { it.startsWith(".rikkihub-tmp-") })

        // Case 2: Archive containing an internal symlink must automatically fall back to per-file upload path.
        val symlinkTar = File(sandboxFsRoot, "with-link.tar")
        TarArchiveOutputStream(symlinkTar.outputStream()).use { tos ->
            for (i in 1..9) {
                val data = "regular-$i".toByteArray(StandardCharsets.UTF_8)
                val entry = TarArchiveEntry("with-link/f$i.txt").apply { size = data.size.toLong() }
                tos.putArchiveEntry(entry)
                tos.write(data)
                tos.closeArchiveEntry()
            }
            val linkEntry = TarArchiveEntry("with-link/alias.txt", TarArchiveEntry.LF_SYMLINK).apply {
                linkName = "f1.txt"
            }
            tos.putArchiveEntry(linkEntry)
            tos.closeArchiveEntry()
        }

        fakeServer.resetRecords()
        val fallbackResult = backend.extractArchive(
            root = "ws1",
            path = "with-link.tar",
            area = WorkspaceStorageArea.FILES,
            password = null,
            nameEncoding = null,
            onProgress = {},
        )
        assertEquals("with-link", fallbackResult.path)
        assertTrue(
            "Archive with symlink must NOT use USTAR batch upload, uploads=${fakeServer.recordedUploads}",
            fakeServer.recordedUploads.none { it.startsWith("/tmp/.rikkihub-ustar-") },
        )
        assertTrue(
            "Fallback must upload extracted regular files via standard /tmp/.rikkihub-stage-* path",
            fakeServer.recordedUploads.count { it.startsWith("/tmp/.rikkihub-stage-") } == 9,
        )
        assertEquals("regular-1", File(sandboxFsRoot, "with-link/f1.txt").readText())
        assertFalse("Symlink entry is skipped by per-file uploadLocalTree", File(sandboxFsRoot, "with-link/alias.txt").exists())
    }

    private fun findSystemBinary(name: String): File? {
        val dirs = (System.getenv("PATH") ?: "/usr/bin:/bin").split(':')
        for (dir in dirs) {
            val f = File(dir, name)
            if (f.exists() && f.canExecute()) return f
        }
        return null
    }

    private data class RecordedExec(
        val cmd: String,
        val args: List<String>,
        val envs: Map<String, String>,
    )

    private data class FakeExecOverride(
        val exitCode: Int,
        val stdout: String,
        val stderr: String,
    )

    private class InMemorySandboxIdStore(
        private val records: MutableMap<String, SandboxRecord>,
    ) : SandboxIdStore {
        override fun load(workspaceId: String): SandboxRecord? = records[workspaceId]
        override fun saveCreated(workspaceId: String, expectedRevision: String, record: SandboxRecord): Boolean {
            if (workspaceId in records) return false
            records[workspaceId] = record
            return true
        }
        override fun clear(workspaceId: String, expectedSandboxId: String): Boolean {
            if (records[workspaceId]?.sandboxId != expectedSandboxId) return false
            records.remove(workspaceId)
            return true
        }
        override fun revision(workspaceId: String): String = ""
    }

    /** Minimal local E2B control-plane + envd Connect RPC / `/files` test server backed by the local filesystem. */
    private class FakeE2bServer(private val workspaceDir: File) : AutoCloseable {
        private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        private val pool = Executors.newCachedThreadPool()
        private val nextPid = AtomicInteger(10_000)
        private val activeProcesses = ConcurrentHashMap<Int, RunningProc>()

        val port: Int get() = server.address.port
        val recordedExecs: MutableList<RecordedExec> = Collections.synchronizedList(mutableListOf())
        val recordedUploads: MutableList<String> = Collections.synchronizedList(mutableListOf())

        @Volatile var overridePathEnv: String? = null
        @Volatile var beforeNextExec: (() -> Unit)? = null
        @Volatile var execInterceptor: ((args: List<String>, envs: Map<String, String>) -> FakeExecOverride?)? = null

        private class RunningProc(
            val process: Process,
            val stdinClosed: CountDownLatch = CountDownLatch(1),
        )

        fun resetRecords() {
            recordedExecs.clear()
            recordedUploads.clear()
            beforeNextExec = null
            execInterceptor = null
        }

        fun start() {
            server.executor = pool
            server.createContext("/") { ex ->
                try {
                    handle(ex)
                } catch (t: Throwable) {
                    runCatching {
                        val bytes = (t.message ?: t.javaClass.simpleName).toByteArray(StandardCharsets.UTF_8)
                        ex.sendResponseHeaders(500, bytes.size.toLong())
                        ex.responseBody.use { it.write(bytes) }
                    }
                }
            }
            server.start()
        }

        override fun close() {
            activeProcesses.values.forEach { runCatching { it.process.destroyForcibly() } }
            runCatching { server.stop(0) }
            runCatching { pool.shutdownNow() }
        }

        private fun handle(ex: HttpExchange) {
            val path = ex.requestURI.path
            val method = ex.requestMethod
            when {
                method == "POST" && path.endsWith("/connect") -> {
                    ex.requestBody.readBytes()
                    sendJson(
                        ex,
                        200,
                        buildJsonObject {
                            put("sandboxID", "sb1")
                            put("envdVersion", "0.4.0")
                            put("envdAccessToken", "tok-test")
                            put("domain", "sandbox.localhost:$port")
                        },
                    )
                }
                method == "POST" && path.endsWith("/timeout") -> {
                    ex.requestBody.readBytes()
                    ex.sendResponseHeaders(204, -1)
                    ex.close()
                }
                method == "GET" && path.startsWith("/sandboxes/") -> {
                    sendJson(ex, 200, buildJsonObject { put("state", "running") })
                }
                method == "POST" && path == "/filesystem.Filesystem/Stat" -> handleStat(ex)
                method == "POST" && path == "/filesystem.Filesystem/ListDir" -> handleListDir(ex)
                method == "POST" && path == "/filesystem.Filesystem/MakeDir" -> handleMakeDir(ex)
                method == "POST" && path == "/filesystem.Filesystem/Remove" -> handleRemove(ex)
                path == "/files" && method == "GET" -> handleDownload(ex)
                path == "/files" && method == "POST" -> handleUpload(ex)
                method == "POST" && path == "/process.Process/Start" -> handleProcessStart(ex)
                method == "POST" && path == "/process.Process/SendInput" -> handleSendInput(ex)
                method == "POST" && path == "/process.Process/CloseStdin" -> handleCloseStdin(ex)
                else -> {
                    val msg = "Unhandled $method $path".toByteArray(StandardCharsets.UTF_8)
                    ex.sendResponseHeaders(404, msg.size.toLong())
                    ex.responseBody.use { it.write(msg) }
                }
            }
        }

        private fun handleStat(ex: HttpExchange) {
            val req = SandboxJson.parseToJsonElement(ex.requestBody.readBytes().decodeToString()).jsonObject
            val filePath = req["path"]!!.jsonPrimitive.content
            val entry = toEnvdEntryJson(File(filePath))
            if (entry == null) {
                val msg = """{"message":"not found"}""".toByteArray(StandardCharsets.UTF_8)
                ex.sendResponseHeaders(404, msg.size.toLong())
                ex.responseBody.use { it.write(msg) }
            } else {
                sendJson(ex, 200, buildJsonObject { put("entry", entry) })
            }
        }

        private fun handleListDir(ex: HttpExchange) {
            val req = SandboxJson.parseToJsonElement(ex.requestBody.readBytes().decodeToString()).jsonObject
            val dir = File(req["path"]!!.jsonPrimitive.content)
            if (!dir.isDirectory) {
                val msg = """{"message":"not found"}""".toByteArray(StandardCharsets.UTF_8)
                ex.sendResponseHeaders(404, msg.size.toLong())
                ex.responseBody.use { it.write(msg) }
                return
            }
            val entries = buildJsonArray {
                for (child in dir.listFiles().orEmpty()) {
                    toEnvdEntryJson(child)?.let { add(it) }
                }
            }
            sendJson(ex, 200, buildJsonObject { put("entries", entries) })
        }

        private fun handleMakeDir(ex: HttpExchange) {
            val req = SandboxJson.parseToJsonElement(ex.requestBody.readBytes().decodeToString()).jsonObject
            File(req["path"]!!.jsonPrimitive.content).mkdirs()
            sendJson(ex, 200, buildJsonObject {})
        }

        private fun handleRemove(ex: HttpExchange) {
            val req = SandboxJson.parseToJsonElement(ex.requestBody.readBytes().decodeToString()).jsonObject
            val f = File(req["path"]!!.jsonPrimitive.content)
            if (Files.isSymbolicLink(f.toPath())) Files.deleteIfExists(f.toPath()) else f.deleteRecursively()
            sendJson(ex, 200, buildJsonObject {})
        }

        private fun handleDownload(ex: HttpExchange) {
            val targetPath = queryParam(ex.requestURI.rawQuery, "path") ?: ""
            val file = File(targetPath)
            if (!file.isFile) {
                val msg = "not found".toByteArray(StandardCharsets.UTF_8)
                ex.sendResponseHeaders(404, msg.size.toLong())
                ex.responseBody.use { it.write(msg) }
                return
            }
            val bytes = file.readBytes()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }

        private fun handleUpload(ex: HttpExchange) {
            val targetPath = queryParam(ex.requestURI.rawQuery, "path") ?: ""
            recordedUploads += targetPath
            val contentType = ex.requestHeaders.getFirst("Content-Type").orEmpty()
            val boundary = contentType.substringAfter("boundary=", "").trim().trim('"')
            val raw = ex.requestBody.readBytes()
            val fileBytes = extractSingleMultipartBody(raw, boundary)
            val dest = File(targetPath)
            dest.parentFile?.mkdirs()
            dest.writeBytes(fileBytes)
            ex.sendResponseHeaders(200, 0)
            ex.responseBody.close()
        }

        private fun handleProcessStart(ex: HttpExchange) {
            val raw = ex.requestBody.readBytes()
            val dis = DataInputStream(raw.inputStream())
            dis.readUnsignedByte() // flags
            val len = dis.readInt()
            val payloadBytes = ByteArray(len)
            dis.readFully(payloadBytes)
            val req = SandboxJson.parseToJsonElement(payloadBytes.decodeToString()).jsonObject
            val procObj = req["process"]!!.jsonObject
            val cmd = procObj["cmd"]!!.jsonPrimitive.content
            val args = procObj["args"]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }
            val cwd = procObj["cwd"]?.jsonPrimitive?.contentOrNull
            val envs = procObj["envs"]?.jsonObject.orEmpty().mapValues { it.value.jsonPrimitive.content }
            val expectStdin = req["stdin"]?.jsonPrimitive?.booleanOrNull == true

            recordedExecs += RecordedExec(cmd = cmd, args = args, envs = envs)
            beforeNextExec?.let { hook ->
                beforeNextExec = null
                hook()
            }

            ex.responseHeaders.add("Content-Type", "application/connect+json")
            ex.sendResponseHeaders(200, 0)
            val out = ex.responseBody

            val override = execInterceptor?.invoke(args, envs)
            if (override != null) {
                val pid = nextPid.incrementAndGet()
                writeConnectFrame(out, 0, buildJsonObject {
                    putJsonObject("event") { putJsonObject("start") { put("pid", pid) } }
                })
                if (override.stdout.isNotEmpty()) {
                    writeConnectFrame(out, 0, buildJsonObject {
                        putJsonObject("event") {
                            putJsonObject("data") {
                                put("stdout", Base64.getEncoder().encodeToString(override.stdout.toByteArray(StandardCharsets.UTF_8)))
                            }
                        }
                    })
                }
                if (override.stderr.isNotEmpty()) {
                    writeConnectFrame(out, 0, buildJsonObject {
                        putJsonObject("event") {
                            putJsonObject("data") {
                                put("stderr", Base64.getEncoder().encodeToString(override.stderr.toByteArray(StandardCharsets.UTF_8)))
                            }
                        }
                    })
                }
                writeConnectFrame(out, 0, buildJsonObject {
                    putJsonObject("event") {
                        putJsonObject("end") {
                            put("exited", true)
                            put("exitCode", override.exitCode)
                        }
                    }
                })
                writeConnectFrame(out, 2, buildJsonObject {})
                out.close()
                return
            }

            val pb = ProcessBuilder(listOf(cmd) + args)
            if (cwd != null) pb.directory(File(cwd)) else pb.directory(workspaceDir)
            envs.forEach { (k, v) -> pb.environment()[k] = v }
            overridePathEnv?.let { pb.environment()["PATH"] = it }

            val process = pb.start()
            val pid = nextPid.incrementAndGet()
            val running = RunningProc(process)
            activeProcesses[pid] = running
            if (!expectStdin) {
                runCatching { process.outputStream.close() }
                running.stdinClosed.countDown()
            }

            val frameLock = Any()
            synchronized(frameLock) {
                writeConnectFrame(out, 0, buildJsonObject {
                    putJsonObject("event") { putJsonObject("start") { put("pid", pid) } }
                })
            }

            val stdoutThread = thread(isDaemon = true) {
                val buf = ByteArray(8192)
                process.inputStream.use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n > 0) {
                            val b64 = Base64.getEncoder().encodeToString(buf.copyOf(n))
                            synchronized(frameLock) {
                                writeConnectFrame(out, 0, buildJsonObject {
                                    putJsonObject("event") { putJsonObject("data") { put("stdout", b64) } }
                                })
                            }
                        }
                    }
                }
            }
            val stderrThread = thread(isDaemon = true) {
                val buf = ByteArray(8192)
                process.errorStream.use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        if (n > 0) {
                            val b64 = Base64.getEncoder().encodeToString(buf.copyOf(n))
                            synchronized(frameLock) {
                                writeConnectFrame(out, 0, buildJsonObject {
                                    putJsonObject("event") { putJsonObject("data") { put("stderr", b64) } }
                                })
                            }
                        }
                    }
                }
            }

            val exitCode = process.waitFor()
            stdoutThread.join(2_000)
            stderrThread.join(2_000)
            activeProcesses.remove(pid)

            synchronized(frameLock) {
                writeConnectFrame(out, 0, buildJsonObject {
                    putJsonObject("event") {
                        putJsonObject("end") {
                            put("exited", true)
                            put("exitCode", exitCode)
                        }
                    }
                })
                writeConnectFrame(out, 2, buildJsonObject {})
            }
            out.close()
        }

        private fun handleSendInput(ex: HttpExchange) {
            val req = SandboxJson.parseToJsonElement(ex.requestBody.readBytes().decodeToString()).jsonObject
            val pid = req["process"]!!.jsonObject["pid"]!!.jsonPrimitive.intOrNull!!
            val b64 = req["input"]!!.jsonObject["stdin"]!!.jsonPrimitive.content
            val running = activeProcesses[pid]
            if (running != null) {
                synchronized(running) {
                    runCatching {
                        running.process.outputStream.write(Base64.getDecoder().decode(b64))
                        running.process.outputStream.flush()
                    }
                }
            }
            sendJson(ex, 200, buildJsonObject {})
        }

        private fun handleCloseStdin(ex: HttpExchange) {
            val req = SandboxJson.parseToJsonElement(ex.requestBody.readBytes().decodeToString()).jsonObject
            val pid = req["process"]!!.jsonObject["pid"]!!.jsonPrimitive.intOrNull!!
            val running = activeProcesses[pid]
            if (running != null) {
                synchronized(running) {
                    runCatching { running.process.outputStream.close() }
                    running.stdinClosed.countDown()
                }
            }
            sendJson(ex, 200, buildJsonObject {})
        }

        private fun writeConnectFrame(out: OutputStream, flags: Int, json: JsonObject) {
            val bytes = json.toString().toByteArray(StandardCharsets.UTF_8)
            val bos = ByteArrayOutputStream(5 + bytes.size)
            val dos = DataOutputStream(bos)
            dos.writeByte(flags)
            dos.writeInt(bytes.size)
            dos.write(bytes)
            dos.flush()
            out.write(bos.toByteArray())
            out.flush()
        }

        private fun sendJson(ex: HttpExchange, status: Int, json: JsonObject) {
            val bytes = json.toString().toByteArray(StandardCharsets.UTF_8)
            ex.responseHeaders.add("Content-Type", "application/json")
            ex.sendResponseHeaders(status, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }

        private fun toEnvdEntryJson(file: File): JsonObject? {
            val path = file.toPath()
            val attrs = try {
                Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: Exception) {
                return null
            }
            val type = when {
                attrs.isSymbolicLink -> "FILE_TYPE_SYMLINK"
                attrs.isDirectory -> "FILE_TYPE_DIRECTORY"
                else -> "FILE_TYPE_FILE"
            }
            val linkTarget = if (attrs.isSymbolicLink) runCatching { Files.readSymbolicLink(path).toString() }.getOrNull() else null
            return buildJsonObject {
                put("name", file.name)
                put("path", file.path)
                put("type", type)
                put("size", if (attrs.isDirectory) "0" else attrs.size().toString())
                put("modifiedTime", Instant.ofEpochMilli(attrs.lastModifiedTime().toMillis()).toString())
                if (linkTarget != null) put("symlinkTarget", linkTarget)
            }
        }

        private fun queryParam(rawQuery: String?, key: String): String? {
            if (rawQuery.isNullOrEmpty()) return null
            for (pair in rawQuery.split('&')) {
                val eq = pair.indexOf('=')
                if (eq > 0 && pair.substring(0, eq) == key) {
                    return URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8.name())
                }
            }
            return null
        }

        private fun extractSingleMultipartBody(raw: ByteArray, boundary: String): ByteArray {
            val sep = "\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
            val headerEnd = indexOfBytes(raw, sep, 0)
            require(headerEnd >= 0) { "Malformed multipart upload" }
            val bodyStart = headerEnd + sep.size
            val closing = "\r\n--$boundary".toByteArray(StandardCharsets.US_ASCII)
            val bodyEnd = indexOfBytes(raw, closing, bodyStart)
            require(bodyEnd >= bodyStart) { "Missing multipart closing boundary" }
            return raw.copyOfRange(bodyStart, bodyEnd)
        }

        private fun indexOfBytes(haystack: ByteArray, needle: ByteArray, fromIndex: Int): Int {
            outer@ for (i in fromIndex..(haystack.size - needle.size)) {
                for (j in needle.indices) {
                    if (haystack[i + j] != needle[j]) continue@outer
                }
                return i
            }
            return -1
        }
    }
}
