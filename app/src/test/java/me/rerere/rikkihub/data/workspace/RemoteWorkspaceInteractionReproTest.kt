package me.rerere.rikkihub.data.workspace

import android.content.SharedPreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.data.ai.tools.BookPromptLanguage
import me.rerere.rikkihub.data.ai.tools.BookToolPrompts
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.WorkspaceToolEnablement
import me.rerere.rikkihub.data.ai.tools.createWorkspaceToolSnapshot
import me.rerere.rikkihub.data.ai.tools.oversizedFileReadMessage
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.dao.WorkspaceRemoteConfigDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceRemoteConfigEntity
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.ui.components.ai.formatWorkspaceStatusLabel
import me.rerere.rikkihub.ui.pages.extensions.workspace.MAX_PRIVATE_KEY_IMPORT_BYTES
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceBrowserRefreshAction
import me.rerere.rikkihub.ui.pages.extensions.workspace.WorkspaceBrowserTopology
import me.rerere.rikkihub.ui.pages.extensions.workspace.readBoundedPrivateKeyText
import me.rerere.rikkihub.ui.pages.extensions.workspace.resolveWorkspaceBrowserUpdate
import me.rerere.rikkihub.ui.pages.extensions.workspace.shouldCheckWorkspaceEnv
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.ssh.SshAuthType
import me.rerere.workspace.ssh.SshConnectionPool
import me.rerere.workspace.ssh.SshRemotePaths
import me.rerere.workspace.ssh.SshSecret
import java.io.ByteArrayInputStream
import kotlinx.coroutines.CancellationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class RemoteWorkspaceInteractionReproTest {
    private lateinit var base: File
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        base = Files.createTempDirectory("remote-interaction-repro").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        scope.cancel()
        base.deleteRecursively()
    }

    private fun newRepoEnv(
        initialWorkspace: WorkspaceEntity,
        executeCounter: AtomicInteger = AtomicInteger(0),
        onTopologyChanged: (WorkspaceEntity) -> Unit = {},
    ): Triple<WorkspaceRepository, InMemoryDao, WorkspaceRemoteConfigDAO> {
        val dao = InMemoryDao(initialWorkspace)
        val remoteConfigs = ConcurrentHashMap<String, WorkspaceRemoteConfigEntity>()
        val remoteDao = Proxy.newProxyInstance(
            WorkspaceRemoteConfigDAO::class.java.classLoader,
            arrayOf(WorkspaceRemoteConfigDAO::class.java),
        ) { _, method, args ->
            when (method.name) {
                "upsert" -> {
                    val entity = args[0] as WorkspaceRemoteConfigEntity
                    remoteConfigs[entity.workspaceId] = entity
                    Unit
                }
                "getByWorkspaceId" -> remoteConfigs[args[0] as String]
                "getRemotePathByWorkspaceId" -> remoteConfigs[args[0] as String]?.remotePath
                "deleteByWorkspaceId" -> {
                    remoteConfigs.remove(args[0] as String)
                    Unit
                }
                else -> error("Unexpected WorkspaceRemoteConfigDAO method: ${method.name}")
            }
        } as WorkspaceRemoteConfigDAO

        val manager = WorkspaceManager(File(base, "ws-${initialWorkspace.id}"))
        val localBackend = LocalWorkspaceBackend(manager, RootfsInstaller(manager), File(base, "tmp-${initialWorkspace.id}"), null)
        val proxyBackend = Proxy.newProxyInstance(
            WorkspaceBackend::class.java.classLoader,
            arrayOf(WorkspaceBackend::class.java),
        ) { _, method, args ->
            if (method.name == "executeCommand") {
                executeCounter.incrementAndGet()
                return@newProxyInstance WorkspaceCommandResult(exitCode = 0, stdout = "", stderr = "")
            }
            method.invoke(localBackend, *(args ?: emptyArray()))
        } as WorkspaceBackend

        val dataStore = PreferenceDataStoreFactory.create(
            scope = scope,
            produceFile = { File(base, "settings-${initialWorkspace.id}.preferences_pb") },
        )
        val settings = SettingsStore.forTesting(
            dataStore,
            MutationRuntime(File(base, "mut-${initialWorkspace.id}"), File(base, "res-${initialWorkspace.id}")),
            scope,
        )
        val repo = WorkspaceRepository(
            dao = dao,
            manager = proxyBackend,
            settingsStore = settings,
            runtimeGate = WorkspaceRuntimeGate(joinTimeoutMillis = 2_000L),
            onBackendTopologyChanged = onTopologyChanged,
        )
        return Triple(repo, dao, remoteDao)
    }

    @Test
    fun `1B-11 envSetupService check rejects remote workspace even when legacy shellStatus is READY`() = runBlocking {
        val ws = WorkspaceEntity(
            id = "ws-remote-ready",
            name = "LegacyReadyNowRemote",
            root = "ws-remote-ready",
            shellStatus = WorkspaceShellStatus.READY.name,
            createdAt = 1L,
            updatedAt = 1L,
            remoteEnabled = true,
        )
        val execCount = AtomicInteger(0)
        val (repo, _, _) = newRepoEnv(ws, executeCounter = execCount)
        val rootfsInstaller = WorkspaceRootfsInstallService(repo, scope, closeSessions = { _, _ -> })
        val prefs = Proxy.newProxyInstance(
            SharedPreferences::class.java.classLoader,
            arrayOf(SharedPreferences::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getString" -> args[1]
                else -> null
            }
        } as SharedPreferences
        val envSetupService = WorkspaceEnvSetupService(repo, rootfsInstaller, scope, prefs)

        try {
            envSetupService.check(ws.id)
            fail("Expected envSetupService.check() to refuse remote workspaces instead of running checkScript over SSH")
        } catch (_: IllegalStateException) {
            // expected
        }
        assertEquals("Remote workspace must never execute local env check script", 0, execCount.get())
    }

    @Test
    fun `1B-12 remote workspace tool snapshot skips shell for tool_outputs readback and refuses saving when no file reader enabled`() {
        val normalRemote = WorkspaceEntity(
            id = "ws-remote-normal",
            name = "RemoteNormal",
            root = "ws-remote-normal",
            shellStatus = WorkspaceShellStatus.DISABLED.name,
            createdAt = 1L,
            updatedAt = 1L,
            remoteEnabled = true,
            exposeToolOutputs = true,
        )
        val normalSnap = createWorkspaceToolSnapshot(
            workspace = normalRemote,
            workspaceRepository = null,
            loadWorkspace = { normalRemote },
        )
        assertEquals(
            "Remote normal workspace must pick workspace_read_file instead of workspace_shell for /tool_outputs readback",
            BuiltinToolIds.WORKSPACE_READ_FILE,
            normalSnap.capabilities.readbackStableId,
        )
        val normalReminder = normalSnap.capabilities.reminderPrompt.orEmpty()
        assertFalse(
            "Remote reminder must not instruct using shell to read /tool_outputs: $normalReminder",
            normalReminder.contains("Use the shell to read"),
        )
        val normalPlan = planToolOutputTruncation(
            totalChars = 100_000,
            maxOutputChars = 32 * 1024,
            capabilities = normalSnap.capabilities,
            fallbackCanSave = false,
        )!!
        assertTrue(normalPlan.persistFullOutput)
        val normalNotice = normalPlan.renderNotice("out.txt", "preview")
        assertTrue(normalNotice.contains("workspace_read_file"))
        assertFalse(normalNotice.contains("head -n 200"))

        val minimalRemote = normalRemote.copy(
            id = "ws-remote-minimal",
            harnessMinimal = true,
        )
        val (minimalRepo, _, _) = newRepoEnv(minimalRemote)
        val minimalMgr = WorkspaceManager(File(base, "ws-minimal-bash"))
        val minimalBackend = LocalWorkspaceBackend(minimalMgr, RootfsInstaller(minimalMgr), File(base, "tmp-minimal-bash"), null)
        val minimalContext = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = base
            override fun getCacheDir(): File = base
            override fun getApplicationContext(): android.content.Context = this
        }
        val minimalBash = me.rerere.rikkihub.data.ai.tools.WorkspacePersistentBashSessionManager(
            minimalContext,
            minimalRepo,
            minimalBackend,
        )
        val minimalSnap = createWorkspaceToolSnapshot(
            workspace = minimalRemote,
            workspaceRepository = minimalRepo,
            persistentBashSessionManager = minimalBash,
            loadWorkspace = { minimalRemote },
        )
        assertEquals(
            "Remote minimal workspace must pick str_replace_editor instead of bash for /tool_outputs readback",
            BuiltinToolIds.STR_REPLACE_EDITOR,
            minimalSnap.capabilities.readbackStableId,
        )
        val minimalNotice = planToolOutputTruncation(
            totalChars = 100_000,
            maxOutputChars = 32 * 1024,
            capabilities = minimalSnap.capabilities,
            fallbackCanSave = false,
        )!!.renderNotice("out.txt", "preview")
        assertTrue(minimalNotice.contains("str_replace_editor"))
        assertFalse(minimalNotice.contains("bash tool"))

        val shellOnlyRemote = normalRemote.copy(
            id = "ws-remote-shell-only",
            toolEnablement = WorkspaceToolEnablement.validatedJson(
                mapOf(
                    BuiltinToolIds.WORKSPACE_READ_FILE to false,
                    BuiltinToolIds.WORKSPACE_SHELL to true,
                ),
            ),
        )
        val shellOnlySnap = createWorkspaceToolSnapshot(
            workspace = shellOnlyRemote,
            workspaceRepository = null,
            loadWorkspace = { shellOnlyRemote },
        )
        assertNull(
            "Remote workspace with only shell enabled has no tool that can read phone-local /tool_outputs",
            shellOnlySnap.capabilities.readbackStableId,
        )
        assertFalse(
            "Remote workspace with only shell enabled must not save /tool_outputs",
            shellOnlySnap.capabilities.canSaveToolOutputs,
        )
        val shellOnlyPlan = planToolOutputTruncation(
            totalChars = 100_000,
            maxOutputChars = 32 * 1024,
            capabilities = shellOnlySnap.capabilities,
            fallbackCanSave = true,
        )!!
        assertFalse(shellOnlyPlan.persistFullOutput)
    }

    @Test
    fun `1B-13 applyConfigPatch changing bookMode notifies backend topology and saveAndEnable closes active sessions`() = runBlocking {
        val ws = WorkspaceEntity(
            id = "ws-remote-topology",
            name = "RemoteTopology",
            root = "ws-remote-topology",
            shellStatus = WorkspaceShellStatus.DISABLED.name,
            createdAt = 1L,
            updatedAt = 1L,
            remoteEnabled = true,
            bookMode = false,
        )
        val topologyEvents = mutableListOf<WorkspaceEntity>()
        val (repo, dao, remoteDao) = newRepoEnv(ws, onTopologyChanged = { topologyEvents += it })

        // Web PUT /workspaces/{id} toggles bookMode through applyConfigPatch directly.
        val patched = repo.applyConfigPatch(ws.id) { it.copy(bookMode = true) }
        assertTrue(patched?.bookMode == true)
        assertEquals(
            "applyConfigPatch changing bookMode must synchronously invoke onBackendTopologyChanged",
            1,
            topologyEvents.size,
        )
        assertTrue(topologyEvents.single().bookMode)

        // Updating an already-enabled remote workspace must still close registered terminal & bash sessions.
        val closedOwners = mutableListOf<String>()
        repo.sessionInvalidation.register("test-web-terminal") { id, _ ->
            if (id == ws.id) closedOwners += "web-terminal"
        }
        repo.sessionInvalidation.register("test-model-bash", setOf(BuiltinToolIds.BASH)) { id, _ ->
            if (id == ws.id) closedOwners += "model-bash"
        }
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val secretStore = WorkspaceRemoteSecretStore(
            secretsDir = File(base, "secrets-1b13"),
            keyProvider = object : WorkspaceRemoteSecretStore.SecretKeyProvider {
                override fun getOrCreateKey(): SecretKey = key
            },
        )
        val pool = SshConnectionPool(targetProvider = { null })
        val remoteService = WorkspaceRemoteService(dao, remoteDao, secretStore, pool, repo)
        try {
            remoteService.saveAndEnable(
                workspaceId = ws.id,
                draft = WorkspaceRemoteDraft(
                    host = "192.168.1.99",
                    port = 2222,
                    username = "bob",
                    authType = SshAuthType.PASSWORD,
                    remotePath = "/new-folder",
                    trustedFingerprint = "SHA256:abc",
                    trustedKeyType = "ssh-ed25519",
                ),
                secretInput = SshSecret.Password("pw"),
            )
            assertEquals(setOf("web-terminal", "model-bash"), closedOwners.toSet())
            assertEquals(2, topologyEvents.size)
        } finally {
            pool.closeAll()
        }
    }

    @Test
    fun `1B-11 browser topology resolver resets LINUX area on remote bind, preserves initial dir, and refuses remote rootfs install`() = runBlocking {
        val localReady = WorkspaceEntity(
            id = "ws-local", name = "Local", root = "ws-local",
            shellStatus = WorkspaceShellStatus.READY.name, createdAt = 1L, updatedAt = 1L, remoteEnabled = false,
        )
        val remoteReady = localReady.copy(remoteEnabled = true)
        assertTrue(shouldCheckWorkspaceEnv(localReady, setupRunning = false))
        assertFalse(shouldCheckWorkspaceEnv(localReady, setupRunning = true))
        assertFalse(shouldCheckWorkspaceEnv(remoteReady, setupRunning = false))

        // First real load on remote in FILES/chapters preserves initial directory.
        val remoteTopoA = WorkspaceBrowserTopology(
            remoteEnabled = true, bookMode = false, host = "10.0.0.1", port = 22, username = "u", remotePath = "/proj", configUpdatedAt = 10L,
        )
        assertEquals(
            WorkspaceBrowserRefreshAction.REFRESH_IN_PLACE,
            resolveWorkspaceBrowserUpdate(null, remoteTopoA, WorkspaceStorageArea.FILES, "chapters"),
        )
        // Binding remote while viewing LINUX area forces reset to FILES root.
        val localTopo = WorkspaceBrowserTopology(remoteEnabled = false, bookMode = false)
        assertEquals(
            WorkspaceBrowserRefreshAction.RESET_TO_FILES_ROOT,
            resolveWorkspaceBrowserUpdate(localTopo, remoteTopoA, WorkspaceStorageArea.LINUX, "etc"),
        )
        // Changing remote folder resets to root; updating credentials on same endpoint refreshes in place.
        val remoteTopoB = remoteTopoA.copy(remotePath = "/other", configUpdatedAt = 20L)
        assertEquals(
            WorkspaceBrowserRefreshAction.RESET_TO_FILES_ROOT,
            resolveWorkspaceBrowserUpdate(remoteTopoA, remoteTopoB, WorkspaceStorageArea.FILES, "sub"),
        )
        val remoteTopoNewSecret = remoteTopoA.copy(configUpdatedAt = 30L)
        assertEquals(
            WorkspaceBrowserRefreshAction.REFRESH_IN_PLACE,
            resolveWorkspaceBrowserUpdate(remoteTopoA, remoteTopoNewSecret, WorkspaceStorageArea.FILES, "sub"),
        )

        // Rootfs install service must refuse remote workspaces before closing sessions or mutating shellStatus.
        val (repo, _, _) = newRepoEnv(remoteReady)
        var closeCalls = 0
        val installer = WorkspaceRootfsInstallService(repo, scope, closeSessions = { _, _ -> closeCalls++ })
        try {
            installer.start(remoteReady.id, "https://example.invalid/rootfs.tar.gz")
            fail("Expected remote rootfs install to be rejected")
        } catch (_: IllegalStateException) {
            // expected
        }
        assertEquals(0, closeCalls)
    }

    @Test
    fun `1B-12 reserved phone mounts stay local even when PC folder matches mount name and error and ZH prompts avoid remote shell`() {
        // Even if PC folder is /tool_outputs, /tool_outputs/x must return null (fall back to phone localBackend),
        // while /workspace/x still maps to the PC folder.
        assertNull(SshRemotePaths.resolveRemoteRelativeFromGuestPath("/tool_outputs", "/tool_outputs/out.txt", null))
        assertNull(SshRemotePaths.resolveRemoteRelativeFromGuestPath("/subagent_runs", "/subagent_runs/run.json", null))
        assertEquals("out.txt", SshRemotePaths.resolveRemoteRelativeFromGuestPath("/tool_outputs", "/workspace/out.txt", null))

        val remoteWs = WorkspaceEntity(
            id = "ws-remote-err", name = "Remote", root = "ws-remote-err",
            shellStatus = WorkspaceShellStatus.DISABLED.name, createdAt = 1L, updatedAt = 1L,
            remoteEnabled = true, exposeToolOutputs = true,
        )
        val phoneLocalErr = oversizedFileReadMessage(remoteWs, "/tool_outputs/huge.txt", 20L * 1024 * 1024)
        assertFalse("Must not recommend remote shell for phone-local /tool_outputs: $phoneLocalErr", phoneLocalErr.contains("workspace_shell"))
        assertTrue(phoneLocalErr.contains("cannot be accessed by remote shell"))

        // Remote PC file under /workspace still recommends shell as expected.
        val pcFileErr = oversizedFileReadMessage(remoteWs, "/workspace/huge.log", 20L * 1024 * 1024)
        assertTrue(pcFileErr.contains("workspace_shell"))

        // Chinese book prompts describe SSH environment accurately instead of local Linux.
        val sshEnv = rootfsEnvironmentPromptLines(me.rerere.workspace.RootfsEnvironment(shell = "ssh", distro = null))
        val zhRootfs = BookToolPrompts.zhRootfsLines(sshEnv)
        assertTrue(zhRootfs.contains("SSH/SFTP"))
        assertFalse(zhRootfs.contains("已装 Linux 环境"))
        val zhMounts = BookToolPrompts.zhMountLines(setOf("/tool_outputs"), canReadFiles = true, remoteEnabled = true)
        assertTrue(zhMounts.contains("远程电脑命令无法访问"))
    }

    @Test
    fun `1B-14 bounded private key reader enforces 256KB limit, strict UTF-8, non-empty, cancellation, and status label shows SSH badge`() {
        val exact = ByteArray(MAX_PRIVATE_KEY_IMPORT_BYTES) { 'A'.code.toByte() }
        assertEquals(MAX_PRIVATE_KEY_IMPORT_BYTES, readBoundedPrivateKeyText(ByteArrayInputStream(exact)).length)

        val over = ByteArray(MAX_PRIVATE_KEY_IMPORT_BYTES + 1) { 'A'.code.toByte() }
        try {
            readBoundedPrivateKeyText(ByteArrayInputStream(over))
            fail("Expected oversized key file to be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("256 KB"))
        }

        val badUtf8 = byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x00)
        try {
            readBoundedPrivateKeyText(ByteArrayInputStream(badUtf8))
            fail("Expected invalid UTF-8 binary file to be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("UTF-8"))
        }

        try {
            readBoundedPrivateKeyText(ByteArrayInputStream("   \n\t ".toByteArray()))
            fail("Expected blank key file to be rejected")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("empty"))
        }

        try {
            readBoundedPrivateKeyText(ByteArrayInputStream("key".toByteArray())) {
                throw CancellationException("cancelled")
            }
            fail("Expected CancellationException to propagate")
        } catch (_: CancellationException) {
            // expected
        }

        val remoteBook = WorkspaceEntity(
            id = "ws-remote-book", name = "Novel", root = "ws-remote-book",
            shellStatus = WorkspaceShellStatus.DISABLED.name, createdAt = 1L, updatedAt = 1L,
            remoteEnabled = true, bookMode = true,
        )
        val remoteLabel = formatWorkspaceStatusLabel(
            workspace = remoteBook,
            remoteHost = "192.168.1.9",
            formatRemoteBadge = { "SSH · $it" },
            formatShellStatus = { "未安装 Rootfs" },
            formatModeBadge = { "作品" },
        )
        assertEquals("SSH · 192.168.1.9 · 作品", remoteLabel)

        val fallbackHostLabel = formatWorkspaceStatusLabel(
            workspace = remoteBook.copy(bookMode = false),
            remoteHost = null,
            formatRemoteBadge = { "SSH · $it" },
            formatShellStatus = { "未安装 Rootfs" },
            formatModeBadge = { "作品" },
        )
        assertEquals("SSH · PC", fallbackHostLabel)

        val localLabel = formatWorkspaceStatusLabel(
            workspace = remoteBook.copy(remoteEnabled = false, bookMode = false),
            remoteHost = "192.168.1.9",
            formatRemoteBadge = { "SSH · $it" },
            formatShellStatus = { "未安装 Rootfs" },
            formatModeBadge = { "作品" },
        )
        assertEquals("未安装 Rootfs", localLabel)
    }

    private class InMemoryDao(initial: WorkspaceEntity) : WorkspaceDAO {
        private val map = ConcurrentHashMap<String, WorkspaceEntity>().apply { put(initial.id, initial) }
        private val flow = MutableStateFlow(listOf(initial))

        private fun publish() { flow.value = map.values.toList() }

        override fun listFlow(): Flow<List<WorkspaceEntity>> = flow
        override suspend fun getById(id: String): WorkspaceEntity? = map[id]
        override suspend fun insert(workspace: WorkspaceEntity) { map[workspace.id] = workspace; publish() }
        override suspend fun getAll(): List<WorkspaceEntity> = map.values.toList()
        override suspend fun updateName(id: String, name: String, updatedAt: Long) = update(id, updatedAt) { it.copy(name = name) }
        override suspend fun updateSubagentModelId(id: String, modelId: String?, updatedAt: Long) = update(id, updatedAt) { it.copy(subagentModelId = modelId) }
        override suspend fun updateSubagentAllowContext(id: String, allowContext: Boolean, updatedAt: Long) = update(id, updatedAt) { it.copy(subagentAllowContext = allowContext) }
        override suspend fun updateSubagentPresetsJson(id: String, json: String, updatedAt: Long) = update(id, updatedAt) { it.copy(subagentPresets = json) }
        override suspend fun updateExposeUpload(id: String, exposed: Boolean, updatedAt: Long) = update(id, updatedAt) { it.copy(exposeUpload = exposed) }
        override suspend fun updateExposeSkills(id: String, exposed: Boolean, updatedAt: Long) = update(id, updatedAt) { it.copy(exposeSkills = exposed) }
        override suspend fun updateExposeToolOutputs(id: String, exposed: Boolean, updatedAt: Long) = update(id, updatedAt) { it.copy(exposeToolOutputs = exposed) }
        override suspend fun updateToolApprovalsJson(id: String, json: String, updatedAt: Long) = update(id, updatedAt) { it.copy(toolApprovals = json) }
        override suspend fun updateToolEnablementJson(id: String, json: String, updatedAt: Long) = update(id, updatedAt) { it.copy(toolEnablement = json) }
        override suspend fun updateLastAccessAt(id: String, lastAccessAt: Long?, updatedAt: Long) = update(id, updatedAt) { it.copy(lastAccessAt = lastAccessAt) }
        override suspend fun touchUpdatedAt(id: String, updatedAt: Long) = update(id, updatedAt) { it }
        override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long) = update(id, updatedAt) { it.copy(shellStatus = shellStatus) }
        override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long) = update(id, updatedAt) { it.copy(shellCompatibilityMode = enabled) }
        override suspend fun setFirstMessageFileSnapshot(id: String, enabled: Boolean, updatedAt: Long) = update(id, updatedAt) { it.copy(firstMessageFileSnapshot = enabled) }
        override suspend fun setFirstMessageFileSnapshotDepth(id: String, depth: Int, updatedAt: Long) = update(id, updatedAt) { it.copy(firstMessageFileSnapshotDepth = depth) }
        override suspend fun setBookMode(id: String, enabled: Boolean, updatedAt: Long) = update(id, updatedAt) { it.copy(bookMode = enabled) }
        override suspend fun setBookPromptLanguage(id: String, language: String, updatedAt: Long) = update(id, updatedAt) { it.copy(bookPromptLanguage = language) }
        override suspend fun setRemoteEnabled(id: String, enabled: Boolean, updatedAt: Long) = update(id, updatedAt) { it.copy(remoteEnabled = enabled) }
        override suspend fun setHarnessMinimal(id: String, enabled: Boolean, updatedAt: Long) = update(id, updatedAt) { it.copy(harnessMinimal = enabled) }
        override suspend fun setFreehand(id: String, enabled: Boolean, updatedAt: Long) = update(id, updatedAt) { it.copy(freehand = enabled) }
        override suspend fun setCodemodeMode(id: String, mode: String, updatedAt: Long) = update(id, updatedAt) { it.copy(codemodeMode = mode) }
        override suspend fun setCodemodeApproval(id: String, approval: String, updatedAt: Long) = update(id, updatedAt) { it.copy(codemodeApproval = approval) }
        override suspend fun updateLinuxRuntimeId(id: String, runtimeId: String?, updatedAt: Long) = update(id, updatedAt) { it.copy(linuxRuntimeId = runtimeId) }
        override suspend fun updateShellStatusForIds(ids: List<String>, shellStatus: String, updatedAt: Long) = ids.sumOf { update(it, updatedAt) { ws -> ws.copy(shellStatus = shellStatus) } }
        override suspend fun deleteById(id: String): Int = if (map.remove(id) != null) { publish(); 1 } else 0

        private fun update(id: String, updatedAt: Long, f: (WorkspaceEntity) -> WorkspaceEntity): Int {
            val cur = map[id] ?: return 0
            map[id] = f(cur).copy(updatedAt = updatedAt)
            publish()
            return 1
        }
    }
}
