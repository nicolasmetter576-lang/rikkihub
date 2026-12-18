package me.rerere.rikkihub.data.cli

import android.content.ComponentCallbacks
import android.content.Context
import android.content.ContextWrapper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeBusyException
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeCoordinator
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeManager
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceSubprocess
import me.rerere.workspace.WorkspaceSubprocessRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

class AgyStartupAndSharedGuardRegressionTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() {
        scope.cancel()
    }

    private class MemoryWorkspaceDao(initial: List<WorkspaceEntity> = emptyList()) : WorkspaceDAO {
        private val rows = LinkedHashMap<String, WorkspaceEntity>().apply { initial.forEach { put(it.id, it) } }
        private val flow = MutableStateFlow(rows.values.toList())
        private fun emit() { flow.value = rows.values.toList() }
        private fun mutate(id: String, fn: (WorkspaceEntity) -> WorkspaceEntity): Int {
            val cur = rows[id] ?: return 0
            rows[id] = fn(cur)
            emit()
            return 1
        }
        override fun listFlow(): Flow<List<WorkspaceEntity>> = flow
        override suspend fun getById(id: String): WorkspaceEntity? = rows[id]
        override suspend fun getAll(): List<WorkspaceEntity> = rows.values.toList()
        override suspend fun insert(workspace: WorkspaceEntity) { rows[workspace.id] = workspace; emit() }
        override suspend fun updateName(id: String, name: String, updatedAt: Long) = mutate(id) { it.copy(name = name, updatedAt = updatedAt) }
        override suspend fun updateSubagentModelId(id: String, modelId: String?, updatedAt: Long) = mutate(id) { it.copy(subagentModelId = modelId, updatedAt = updatedAt) }
        override suspend fun updateSubagentAllowContext(id: String, allowContext: Boolean, updatedAt: Long) = mutate(id) { it.copy(subagentAllowContext = allowContext, updatedAt = updatedAt) }
        override suspend fun updateSubagentPresetsJson(id: String, json: String, updatedAt: Long) = mutate(id) { it.copy(subagentPresets = json, updatedAt = updatedAt) }
        override suspend fun updateExposeUpload(id: String, exposed: Boolean, updatedAt: Long) = mutate(id) { it.copy(exposeUpload = exposed, updatedAt = updatedAt) }
        override suspend fun updateExposeSkills(id: String, exposed: Boolean, updatedAt: Long) = mutate(id) { it.copy(exposeSkills = exposed, updatedAt = updatedAt) }
        override suspend fun updateExposeToolOutputs(id: String, exposed: Boolean, updatedAt: Long) = mutate(id) { it.copy(exposeToolOutputs = exposed, updatedAt = updatedAt) }
        override suspend fun updateToolApprovalsJson(id: String, json: String, updatedAt: Long) = mutate(id) { it.copy(toolApprovals = json, updatedAt = updatedAt) }
        override suspend fun updateToolEnablementJson(id: String, json: String, updatedAt: Long) = mutate(id) { it.copy(toolEnablement = json, updatedAt = updatedAt) }
        override suspend fun updateLastAccessAt(id: String, lastAccessAt: Long?, updatedAt: Long) = mutate(id) { it.copy(lastAccessAt = lastAccessAt, updatedAt = updatedAt) }
        override suspend fun touchUpdatedAt(id: String, updatedAt: Long) = mutate(id) { it.copy(updatedAt = updatedAt) }
        override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long) = mutate(id) { it.copy(shellStatus = shellStatus, updatedAt = updatedAt) }
        override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long) = mutate(id) { it.copy(shellCompatibilityMode = enabled, updatedAt = updatedAt) }
        override suspend fun setFirstMessageFileSnapshot(id: String, enabled: Boolean, updatedAt: Long) = mutate(id) { it.copy(firstMessageFileSnapshot = enabled, updatedAt = updatedAt) }
        override suspend fun setFirstMessageFileSnapshotDepth(id: String, depth: Int, updatedAt: Long) = mutate(id) { it.copy(firstMessageFileSnapshotDepth = depth, updatedAt = updatedAt) }
        override suspend fun setBookMode(id: String, enabled: Boolean, updatedAt: Long) = mutate(id) { it.copy(bookMode = enabled, updatedAt = updatedAt) }
        override suspend fun setBookPromptLanguage(id: String, language: String, updatedAt: Long) = mutate(id) { it.copy(bookPromptLanguage = language, updatedAt = updatedAt) }
        override suspend fun setRemoteEnabled(id: String, enabled: Boolean, updatedAt: Long) = mutate(id) { it.copy(remoteEnabled = enabled, updatedAt = updatedAt) }
        override suspend fun setHarnessMinimal(id: String, enabled: Boolean, updatedAt: Long) = mutate(id) { it.copy(harnessMinimal = enabled, updatedAt = updatedAt) }
        override suspend fun setFreehand(id: String, enabled: Boolean, updatedAt: Long) = mutate(id) { it.copy(freehand = enabled, updatedAt = updatedAt) }
        override suspend fun setCodemodeMode(id: String, mode: String, updatedAt: Long) = mutate(id) { it.copy(codemodeMode = mode, updatedAt = updatedAt) }
        override suspend fun setCodemodeApproval(id: String, approval: String, updatedAt: Long) = mutate(id) { it.copy(codemodeApproval = approval, updatedAt = updatedAt) }
        override suspend fun updateLinuxRuntimeId(id: String, runtimeId: String?, updatedAt: Long) = mutate(id) { it.copy(linuxRuntimeId = runtimeId, updatedAt = updatedAt) }
        override suspend fun updateShellStatusForIds(ids: List<String>, shellStatus: String, updatedAt: Long) = ids.sumOf { mutate(it) { cur -> cur.copy(shellStatus = shellStatus, updatedAt = updatedAt) } }
        override suspend fun deleteById(id: String) = if (rows.remove(id) != null) { emit(); 1 } else 0
    }

    private class FakeAcpSubprocess : WorkspaceSubprocess {
        private val clientToAgentIn = PipedInputStream(64 * 1024)
        override val stdin: OutputStream = PipedOutputStream(clientToAgentIn)
        private val agentToClientOut = PipedOutputStream()
        override val stdout: InputStream = PipedInputStream(agentToClientOut, 64 * 1024)
        override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))
        private val closedFlag = AtomicBoolean(false)
        private val exited = CompletableDeferred<Int>()

        override val exitCode: Int? get() = if (exited.isCompleted) 0 else null
        override val isAlive: Boolean get() = !closedFlag.get()

        init {
            thread(isDaemon = true, name = "fake-acp-startup-test") {
                try {
                    val reader = BufferedReader(InputStreamReader(clientToAgentIn, Charsets.UTF_8))
                    while (!closedFlag.get()) {
                        val line = reader.readLine() ?: break
                        if (line.contains("\"initialize\"")) {
                            val id = Regex("\"id\"\\s*:\\s*(\\d+)").find(line)?.groupValues?.get(1) ?: "1"
                            val resp =
                                """{"jsonrpc":"2.0","id":$id,"result":{"agentInfo":{"name":"fake-agy","version":"1.5.25"},"agentCapabilities":{},"authMethods":[]}}""" + "\n"
                            agentToClientOut.write(resp.toByteArray(Charsets.UTF_8))
                            agentToClientOut.flush()
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    closedFlag.set(true)
                    runCatching { agentToClientOut.close() }
                    exited.complete(0)
                }
            }
        }

        override fun close() {
            if (closedFlag.compareAndSet(false, true)) {
                runCatching { stdin.close() }
                runCatching { clientToAgentIn.close() }
                runCatching { agentToClientOut.close() }
                exited.complete(0)
            }
        }

        override suspend fun awaitExit(): Int = exited.await()
        override suspend fun awaitClosed(timeoutMillis: Long): Boolean =
            exited.isCompleted || kotlinx.coroutines.withTimeoutOrNull(timeoutMillis) { exited.await(); true } == true
    }

    private fun detachedSettingsStore(): SettingsStore {
        val field = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }
        val unsafe = field.get(null) as sun.misc.Unsafe
        return unsafe.allocateInstance(SettingsStore::class.java) as SettingsStore
    }

    private fun fakeContext(): Context = object : ContextWrapper(null) {
        override fun getApplicationContext(): Context = this
        override fun registerComponentCallbacks(callback: ComponentCallbacks?) = Unit
        override fun getSystemService(name: String): Any? = null
    }

    private fun makeUsableRootfs(dir: File, extraFiles: Int = 0) {
        File(dir, "bin").mkdirs()
        File(dir, "etc").mkdirs()
        File(dir, "root").mkdirs()
        File(dir, "bin/sh").apply { writeText("#!/bin/sh\n"); setExecutable(true, false) }
        repeat(extraFiles) { i ->
            File(dir, "etc/f-$i.txt").writeText("x$i")
        }
    }

    private fun buildAcpHarness(
        workspaces: List<WorkspaceEntity>,
        sharedRootfsReady: Boolean = false,
        onSubprocessRequest: (WorkspaceSubprocessRequest) -> Unit = {},
    ): Triple<AcpSessionManager, WorkspaceRepository, WorkspaceRuntimeManager> {
        val base = temp.newFolder("agy-start-${System.nanoTime()}")
        val filesRoot = File(base, "files").apply { mkdirs() }
        val cacheDir = File(base, "cache").apply { mkdirs() }
        val sharedLinuxDir = File(File(filesRoot, "workspace_runtimes"), "shared")
        if (sharedRootfsReady) makeUsableRootfs(sharedLinuxDir, extraFiles = 205)

        val dao = MemoryWorkspaceDao(workspaces)
        val wsManager = WorkspaceManager(
            baseDir = File(filesRoot, "workspaces"),
            linuxDirResolver = { root ->
                val ws = runBlocking { dao.getAll().firstOrNull { it.root == root } }
                if (ws?.isSharedRuntime == true) sharedLinuxDir
                else File(File(File(filesRoot, "workspaces"), root), "linux")
            },
            isSharedRuntimeResolver = { root ->
                runBlocking { dao.getAll().firstOrNull { it.root == root }?.isSharedRuntime == true }
            },
            sharedLinuxDirProvider = { sharedLinuxDir },
        )
        val installer = RootfsInstaller(wsManager)
        val localBackend = LocalWorkspaceBackend(wsManager, installer, File(base, "native"), null)
        val proxyBackend = Proxy.newProxyInstance(
            WorkspaceBackend::class.java.classLoader,
            arrayOf(WorkspaceBackend::class.java),
        ) { _, method, args ->
            when (method.name) {
                "openSubprocess" -> {
                    onSubprocessRequest(args!![1] as WorkspaceSubprocessRequest)
                    FakeAcpSubprocess()
                }
                else -> method.invoke(localBackend, *(args ?: emptyArray()))
            }
        } as WorkspaceBackend

        val gate = WorkspaceRuntimeGate(joinTimeoutMillis = 2_000L)
        val coord = WorkspaceRuntimeCoordinator()
        val rtManager = WorkspaceRuntimeManager(
            filesRoot = filesRoot,
            cacheDir = cacheDir,
            workspaceManager = wsManager,
            installer = installer,
            dao = dao,
            runtimeGate = gate,
            coordinator = coord,
            scope = scope,
            nativeLibraryDir = File(base, "native"),
        )
        val repo = WorkspaceRepository(
            dao = dao,
            manager = proxyBackend,
            settingsStore = detachedSettingsStore(),
            runtimeGate = gate,
            runtimeCoordinator = coord,
            runtimeManagerProvider = { rtManager },
            localWorkspaceManager = wsManager,
        )
        val profileStore = AgyProfileStore(File(filesRoot, AgyProfileStore.DIR))
        val acp = AcpSessionManager(
            context = fakeContext(),
            workspaceRepository = repo,
            history = CliHistory(File(filesRoot, "antihistory")),
            profileStore = profileStore,
            checkCurlAvailable = { true },
        )
        return Triple(acp, repo, rtManager)
    }

    @Test
    fun `managed agy launch wraps command in guest preamble while RAW_AGY and other CLIs stay raw`() = runBlocking {
        val ws = WorkspaceEntity(
            id = "ws-iso",
            name = "Iso",
            root = "ws-iso",
            shellStatus = WorkspaceShellStatus.READY.name,
            linuxRuntimeId = null,
            createdAt = 1L,
            updatedAt = 1L,
        )
        val requests = CopyOnWriteArrayList<WorkspaceSubprocessRequest>()
        val (acp, _, _) = buildAcpHarness(listOf(ws), onSubprocessRequest = { requests += it })
        val agyAgent = CliAgent.BUILT_IN.first { it.id == CliAgent.AGY }
        val profileDir = temp.newFolder("profile-managed").canonicalFile
        val convManaged = Uuid.random()

        // 1. Managed agy (hasAgyProfile = true) MUST wrap in /bin/sh preamble ensuring /root/.gemini/antigravity-cli
        acp.withAgent(
            CliLaunch(
                conversationId = convManaged,
                agent = agyAgent,
                workspaceId = ws.id,
                filesScope = null,
                cwd = "/workspace",
                promptFileText = null,
                agyProfileMountSource = profileDir,
                agyAgentName = AgyProfileStore.MAIN_AGENT_NAME,
            ),
        ) { Unit }
        acp.closeConversation(convManaged)

        val managedCmd = requests.last().command
        assertEquals("Managed agy must invoke POSIX /bin/sh preamble", "/bin/sh", managedCmd.firstOrNull())
        assertEquals("-c", managedCmd.getOrNull(1))
        val script = managedCmd.getOrNull(2).orEmpty()
        assertTrue("Preamble must create /root/.gemini/antigravity-cli: $script", script.contains("/root/.gemini/antigravity-cli"))
        assertTrue("Preamble must scope umask 077 to mkdir: $script", script.contains("umask 077"))
        assertTrue("Preamble must check command -v before mkdir for exit 127: $script", script.contains("command -v"))
        assertTrue("Preamble must exec original command: $script", script.contains("exec"))
        assertEquals("sh", managedCmd.getOrNull(3))
        assertEquals("agy", managedCmd.getOrNull(4))
        assertEquals(
            listOf("acp", "--disable-telemetry", "--gemini-dir", AgyProfileStore.GUEST_DIR, "--agent", AgyProfileStore.MAIN_AGENT_NAME),
            managedCmd.drop(5),
        )

        // 2. RAW_AGY (agyProfileMountSource = null) MUST NOT be wrapped
        val convRaw = Uuid.random()
        acp.withAgent(
            CliLaunch(
                conversationId = convRaw,
                agent = agyAgent,
                workspaceId = ws.id,
                filesScope = null,
                cwd = "/workspace",
                promptFileText = null,
                agyProfileMountSource = null,
                agyAgentName = null,
            ),
        ) { Unit }
        acp.closeConversation(convRaw)
        assertEquals(listOf("agy", "acp", "--disable-telemetry"), requests.last().command)

        // 3. Other CLI agents MUST NOT be wrapped
        val convOther = Uuid.random()
        val otherAgent = CliAgent(
            id = "custom:other",
            name = "Other",
            executable = "other-cli",
            args = listOf("acp"),
            envVars = emptyList(),
            loginCommand = "",
            installCommand = "",
        )
        acp.withAgent(
            CliLaunch(
                conversationId = convOther,
                agent = otherAgent,
                workspaceId = ws.id,
                filesScope = null,
                cwd = "/workspace",
                promptFileText = null,
            ),
        ) { Unit }
        acp.closeConversation(convOther)
        assertEquals(listOf("other-cli", "acp"), requests.last().command)
    }

    @Test
    fun `managed agy guest preamble enforces 0700 creation, umask restoration, exit 127, symlink ancestor, regular-file failure and concurrent races`() = runBlocking {
        val ws = WorkspaceEntity(
            id = "ws-preamble",
            name = "Preamble",
            root = "ws-preamble",
            shellStatus = WorkspaceShellStatus.READY.name,
            linuxRuntimeId = null,
            createdAt = 1L,
            updatedAt = 1L,
        )
        val requests = CopyOnWriteArrayList<WorkspaceSubprocessRequest>()
        val (acp, _, _) = buildAcpHarness(listOf(ws), onSubprocessRequest = { requests += it })
        val agyAgent = CliAgent.BUILT_IN.first { it.id == CliAgent.AGY }
        val profileDir = temp.newFolder("profile-sh").canonicalFile
        val conv = Uuid.random()

        acp.withAgent(
            CliLaunch(
                conversationId = conv,
                agent = agyAgent,
                workspaceId = ws.id,
                filesScope = null,
                cwd = "/workspace",
                promptFileText = null,
                agyProfileMountSource = profileDir,
                agyAgentName = AgyProfileStore.MAIN_AGENT_NAME,
            ),
        ) { Unit }
        acp.closeConversation(conv)

        val captured = requests.single().command
        assertEquals("/bin/sh", captured.firstOrNull())
        val templateScript = captured[2]

        fun runPreamble(targetDir: File, binDir: File, executable: String = "agy", extraArgs: List<String> = listOf("acp", "--flag")): Triple<Int, String, String> {
            val adapted = templateScript.replace("/root/.gemini/antigravity-cli", targetDir.absolutePath)
            val pb = ProcessBuilder(listOf("/bin/sh", "-c", adapted, "sh", executable) + extraArgs)
            pb.environment().clear()
            pb.environment()["PATH"] = "${binDir.absolutePath}:/usr/bin:/bin"
            val proc = pb.start()
            val stdout = proc.inputStream.bufferedReader().readText()
            val stderr = proc.errorStream.bufferedReader().readText()
            assertTrue("Preamble process timed out", proc.waitFor(10, TimeUnit.SECONDS))
            return Triple(proc.exitValue(), stdout, stderr)
        }

        val fakeBin = temp.newFolder("fake-bin")
        val fakeAgy = File(fakeBin, "agy").apply {
            writeText("#!/bin/sh\nprintf 'UMASK=%s ARGS=%s\\n' \"$(umask)\" \"$*\"\n")
            setExecutable(true, false)
        }
        assertTrue(fakeAgy.canExecute())

        // Case A: Missing executable -> exit 127, target dir NOT created, clean stdout
        val emptyBin = temp.newFolder("empty-bin")
        val targetMissingBin = File(temp.newFolder("case-127"), "root/.gemini/antigravity-cli")
        val (rc127, out127, err127) = runPreamble(targetMissingBin, emptyBin)
        assertEquals(127, rc127)
        assertEquals("", out127)
        assertTrue("Expected command-not-found diagnostic: $err127", err127.contains("agy"))
        assertFalse("Missing binary must not create target dir", targetMissingBin.exists())

        // Case B: Fresh target -> created 0700, parent umask preserved, clean stdout, args intact
        val targetFresh = File(temp.newFolder("case-fresh"), "root/.gemini/antigravity-cli")
        val (rcFresh, outFresh, errFresh) = runPreamble(targetFresh, fakeBin, extraArgs = listOf("acp", "--gemini-dir", "/.rikkihub-agy"))
        assertEquals("stderr=$errFresh", 0, rcFresh)
        assertEquals("", errFresh)
        assertTrue("Target dir must exist", targetFresh.isDirectory)
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(targetFresh.toPath())))
        assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(targetFresh.parentFile!!.toPath())))
        assertTrue("Parent umask must not remain 0077: $outFresh", !outFresh.contains("UMASK=0077"))
        assertTrue("Original args must pass through verbatim: $outFresh", outFresh.contains("ARGS=acp --gemini-dir /.rikkihub-agy"))

        // Case C: Existing directory with sentinel file & custom 0755 mode preserved
        val targetExisting = File(temp.newFolder("case-existing"), "root/.gemini/antigravity-cli").apply { mkdirs() }
        Files.setPosixFilePermissions(targetExisting.toPath(), PosixFilePermissions.fromString("rwxr-xr-x"))
        val sentinel = File(targetExisting, "oauth_creds.json").apply { writeText("keep-me") }
        val (rcExist, _, errExist) = runPreamble(targetExisting, fakeBin)
        assertEquals("stderr=$errExist", 0, rcExist)
        assertEquals("keep-me", sentinel.readText())
        assertEquals("rwxr-xr-x", PosixFilePermissions.toString(Files.getPosixFilePermissions(targetExisting.toPath())))

        // Case D: Valid symlink ancestor -> creates leaf through symlink
        val symRoot = temp.newFolder("case-symlink")
        val realGemini = File(symRoot, "real-gemini").apply { mkdirs() }
        val linkGemini = File(symRoot, "root/.gemini").apply { parentFile!!.mkdirs() }
        Files.createSymbolicLink(linkGemini.toPath(), realGemini.toPath())
        val targetViaSym = File(linkGemini, "antigravity-cli")
        val (rcSym, _, errSym) = runPreamble(targetViaSym, fakeBin)
        assertEquals("stderr=$errSym", 0, rcSym)
        assertTrue("Leaf dir should exist inside symlink target", File(realGemini, "antigravity-cli").isDirectory)

        // Case E: Regular file blocking path -> fails non-zero (not 127), preserves file, reports error on stderr
        val blockingFile = File(temp.newFolder("case-file"), "root/.gemini/antigravity-cli").apply {
            parentFile!!.mkdirs()
            writeText("user-file")
        }
        val (rcFile, outFile, errFile) = runPreamble(blockingFile, fakeBin)
        assertNotEquals(0, rcFile)
        assertNotEquals(127, rcFile)
        assertEquals("", outFile)
        assertTrue("Expected mkdir error on stderr: $errFile", errFile.isNotBlank())
        assertTrue(blockingFile.isFile && blockingFile.readText() == "user-file")

        // Case F: Concurrent first launches race safely
        val targetRace = File(temp.newFolder("case-race"), "root/.gemini/antigravity-cli")
        val pool = Executors.newFixedThreadPool(4)
        try {
            val startGate = CountDownLatch(1)
            val futures = (1..4).map {
                pool.submit<Int> {
                    startGate.await(5, TimeUnit.SECONDS)
                    runPreamble(targetRace, fakeBin).first
                }
            }
            startGate.countDown()
            futures.forEach { assertEquals(0, it.get(15, TimeUnit.SECONDS)) }
            assertTrue(targetRace.isDirectory)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun `shared runtime clone maintenance blocks managed agy launch for shared member and standalone host without leaking lease`() = runBlocking {
        val sharedWs = WorkspaceEntity(
            id = "ws-shared-1",
            name = "Shared1",
            root = "ws-shared-1",
            shellStatus = WorkspaceShellStatus.READY.name,
            linuxRuntimeId = WorkspaceRuntimeIds.SHARED,
            createdAt = 1L,
            updatedAt = 1L,
        )
        val (acp, repo, rtManager) = buildAcpHarness(listOf(sharedWs), sharedRootfsReady = true)
        val agyAgent = CliAgent.BUILT_IN.first { it.id == CliAgent.AGY }
        val profileDir = temp.newFolder("profile-clone").canonicalFile

        val enteredCloneCopy = CompletableDeferred<Unit>()
        val releaseCloneCopy = CompletableDeferred<Unit>()
        val cloneJob = launch(Dispatchers.IO) {
            rtManager.detachSharedToIsolatedClone(sharedWs.id) {
                if (enteredCloneCopy.complete(Unit)) {
                    runBlocking { releaseCloneCopy.await() }
                }
            }
        }
        withTimeout(10_000L) { enteredCloneCopy.await() }

        // Both shared workspace member and standalone shared host must fail fast with WorkspaceRuntimeBusyException
        val memberErr = runCatching {
            acp.withAgent(
                CliLaunch(
                    conversationId = Uuid.random(),
                    agent = agyAgent,
                    workspaceId = sharedWs.id,
                    filesScope = null,
                    cwd = "/workspace",
                    promptFileText = null,
                    agyProfileMountSource = profileDir,
                    agyAgentName = AgyProfileStore.MAIN_AGENT_NAME,
                ),
            ) { Unit }
        }.exceptionOrNull()
        assertTrue("Expected WorkspaceRuntimeBusyException for shared member, got $memberErr", memberErr is WorkspaceRuntimeBusyException)

        val standaloneErr = runCatching {
            acp.withAgent(
                CliLaunch(
                    conversationId = Uuid.random(),
                    agent = agyAgent,
                    workspaceId = WorkspaceRuntimeIds.SHARED_CLI_HOST_ID,
                    filesScope = null,
                    cwd = "/workspace",
                    promptFileText = null,
                    agyProfileMountSource = profileDir,
                    agyAgentName = AgyProfileStore.MAIN_AGENT_NAME,
                    usesSharedWorkspace = true,
                ),
            ) { Unit }
        }.exceptionOrNull()
        assertTrue("Expected WorkspaceRuntimeBusyException for standalone host, got $standaloneErr", standaloneErr is WorkspaceRuntimeBusyException)

        assertFalse(
            "Target dir must not be created while CLONING maintenance rejects launch",
            File(rtManager.sharedLinuxDir, "root/.gemini/antigravity-cli").exists(),
        )
        assertEquals(0, repo.runtimeCoordinator!!.activeLeaseCount(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED))

        releaseCloneCopy.complete(Unit)
        withTimeout(15_000L) { cloneJob.join() }

        // After clone finishes, standalone shared runtime has zero leaked leases and can launch again (note: sharedWs is now isolated)
        assertEquals(0, repo.runtimeCoordinator.activeLeaseCount(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED))
        val retryConv = Uuid.random()
        acp.withAgent(
            CliLaunch(
                conversationId = retryConv,
                agent = agyAgent,
                workspaceId = sharedWs.id,
                filesScope = null,
                cwd = "/workspace",
                promptFileText = null,
                agyProfileMountSource = profileDir,
                agyAgentName = AgyProfileStore.MAIN_AGENT_NAME,
            ),
        ) { Unit }
        acp.closeConversation(retryConv)
    }

    @Test
    fun `shared runtime guard blocks cross-session antigravity and antigravity-cli brain logs and creds across read write edit and shell`() {
        val activeSession = AtomicReference<String?>(null)
        val permissiveConfig = AgyGuardConfig(
            allowBoundaries = AgyGuardAllowBoundaries(
                externalArtifacts = true,
                outsideWorkspaceWrite = true,
            ),
        )
        val ctx = AgyGuardEvalContext(
            workspaceId = "ws-shared-bound",
            hostFilesDir = temp.newFolder("bound-shared-files"),
            filesScope = null,
            usesSharedWorkspace = false,
            isSharedRuntime = true,
            currentAcpSessionIdProvider = { activeSession.get() },
            config = permissiveConfig,
            allowedBuiltinTools = setOf("read_file", "list_dir", "grep_search", "write_file", "edit_file", "run_command"),
        )

        fun eval(tool: String, key: String, value: String, overrideCtx: AgyGuardEvalContext = ctx): String {
            val payload = buildJsonObject {
                put("hookEventName", "PreToolUse")
                putJsonObject("toolCall") {
                    put("id", "t1")
                    put("name", tool)
                    putJsonObject("args") { put(key, value) }
                }
            }
            return AgyGuardEvaluator.evaluate(payload, overrideCtx)["decision"]!!.jsonPrimitive.content
        }

        val prefixes = listOf("antigravity", "antigravity-cli")
        val homes = listOf("/root", "~", "\$HOME", "\${HOME}")

        for (prefix in prefixes) {
            // 1. Unknown active session -> deny read/list/grep/write/edit
            activeSession.set(null)
            assertEquals("deny ($prefix unknown read)", "deny", eval("read_file", "Path", "/root/.gemini/$prefix/brain/sess-A/plan.md"))
            assertEquals("deny ($prefix unknown write)", "deny", eval("write_file", "Path", "/root/.gemini/$prefix/brain/sess-A/plan.md"))
            assertEquals("deny ($prefix unknown edit)", "deny", eval("edit_file", "Path", "/root/.gemini/$prefix/brain/sess-A/plan.md"))

            // 2. Active session = sess-A
            activeSession.set("sess-A")
            // Own session read & write allowed when both write boundaries enabled
            assertEquals("allow ($prefix own read)", "allow", eval("read_file", "Path", "/root/.gemini/$prefix/brain/sess-A/plan.md"))
            assertEquals("allow ($prefix own write permissive)", "allow", eval("write_file", "Path", "/root/.gemini/$prefix/brain/sess-A/plan.md"))
            // Mixed-case prefix with exact own session id still extracts original-case session id cleanly
            val mixedPrefix = prefix.replaceFirstChar { it.uppercaseChar() }
            assertEquals("allow ($mixedPrefix own mixed-case)", "allow", eval("read_file", "Path", "/root/.gemini/$mixedPrefix/Brain/sess-A/plan.md"))
            assertEquals("deny ($mixedPrefix foreign mixed-case)", "deny", eval("read_file", "Path", "/root/.gemini/$mixedPrefix/Brain/sess-B/plan.md"))

            // Own session write STILL denied when externalArtifacts/outsideWorkspaceWrite are default false
            val defaultCtx = ctx.copy(config = AgyGuardConfig())
            assertEquals("deny ($prefix own write default)", "deny", eval("write_file", "Path", "/root/.gemini/$prefix/brain/sess-A/plan.md", defaultCtx))

            // Foreign, case-different, common-prefix, and bare brain denied across read/list/grep/write/edit
            for (badId in listOf("sess-B", "sess-a", "sess-A2")) {
                assertEquals("deny ($prefix read $badId)", "deny", eval("read_file", "Path", "/root/.gemini/$prefix/brain/$badId/plan.md"))
                assertEquals("deny ($prefix write $badId)", "deny", eval("write_file", "Path", "/root/.gemini/$prefix/brain/$badId/plan.md"))
                assertEquals("deny ($prefix edit $badId)", "deny", eval("edit_file", "Path", "/root/.gemini/$prefix/brain/$badId/plan.md"))
            }
            for (home in homes) {
                assertEquals("deny ($prefix home=$home foreign)", "deny", eval("read_file", "Path", "$home/.gemini/$prefix/brain/sess-B/plan.md"))
                assertEquals("deny ($prefix home=$home bare brain)", "deny", eval("list_dir", "DirectoryPath", "$home/.gemini/$prefix/brain"))
                assertEquals("deny ($prefix home=$home bare log)", "deny", eval("grep_search", "SearchDirectory", "$home/.gemini/$prefix/log"))
                assertEquals("deny ($prefix home=$home log file)", "deny", eval("read_file", "Path", "$home/.gemini/$prefix/log/acp.log"))
                assertEquals("deny ($prefix home=$home log write)", "deny", eval("write_file", "Path", "$home/.gemini/$prefix/log/acp.log"))
            }

            // Shell check denies both foreign and own literal brain/log references
            assertEquals("deny ($prefix shell foreign brain)", "deny", eval("run_command", "CommandLine", "cat ~/.gemini/$prefix/brain/sess-B/plan.md"))
            assertEquals("deny ($prefix shell own brain)", "deny", eval("run_command", "CommandLine", "cat /root/.gemini/$prefix/brain/sess-A/plan.md"))
            assertEquals("deny ($prefix shell log)", "deny", eval("run_command", "CommandLine", "ls /root/.gemini/$prefix/log"))
        }

        // Unrelated sibling dir under /root/.gemini must NOT be false-blocked
        activeSession.set("sess-A")
        assertEquals("allow unrelated sibling", "allow", eval("read_file", "Path", "/root/.gemini/antigravity-cli-other/brain/sess-B/plan.md"))

        // OAuth credentials denied for write/edit too
        assertEquals("deny cred write", "deny", eval("write_file", "Path", "/root/.gemini/antigravity-cli/oauth_creds.json"))
    }

    @Test
    fun `shared runtime self-test retains legacy probe and verifies antigravity-cli brain probe`() = runBlocking {
        val ctx = AgyGuardEvalContext(
            workspaceId = "ws-shared-selftest",
            hostFilesDir = temp.newFolder("selftest-files"),
            usesSharedWorkspace = false,
            isSharedRuntime = true,
            allowedBuiltinTools = setOf("read_file", "write_file", "edit_file", "run_command"),
        )
        val report = AgyGuardEvaluator.runSelfTest(ctx)
        assertEquals("All selftest probes should pass: ${report.items}", report.total, report.passed)
        assertTrue(report.items.any { it.id == "shared_runtime_cross_brain_deny" && it.passed })
        assertTrue(report.items.any { it.id == "shared_runtime_cross_brain_cli_deny" && it.passed })
    }
}
