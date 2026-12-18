package me.rerere.rikkihub.data.repository

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.ssh.RoutingWorkspaceBackend
import me.rerere.workspace.ssh.WorkspaceBackendKind
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

class WorkspaceRepositoryRemoteDeleteTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() {
        scope.cancel()
    }

    @Test
    fun `1A-12 deleting remote workspace must route deleteWorkspace to SSH backend and evict connection before DB row disappears`(): Unit = runBlocking {
        val base = temp.newFolder("ws-del-${System.nanoTime()}")
        val ws = WorkspaceEntity(
            id = "ws-remote-1",
            name = "RemotePC",
            root = "ws-remote-1",
            shellStatus = WorkspaceShellStatus.DISABLED.name,
            createdAt = 1L,
            updatedAt = 1L,
            remoteEnabled = true,
            bookMode = true,
        )
        val rows = ConcurrentHashMap<String, WorkspaceEntity>().apply { put(ws.id, ws) }
        val modeCache = ConcurrentHashMap<String, WorkspaceBackendKind>().apply {
            put(ws.root, WorkspaceBackendKind.SSH_SYNCED_BOOK)
        }
        val listFlow = MutableStateFlow(rows.values.toList())
        val dao = object : WorkspaceDAO {
            override fun listFlow() = listFlow
            override suspend fun getById(id: String) = rows[id]
            override suspend fun getAll() = rows.values.toList()
            override suspend fun insert(workspace: WorkspaceEntity) {
                rows[workspace.id] = workspace
                listFlow.value = rows.values.toList()
            }
            override suspend fun deleteById(id: String): Int {
                val removed = rows.remove(id) ?: return 0
                // Mimic RepositoryModule.kt listFlow collector retaining only live DB rows in modeCache.
                modeCache.remove(removed.root)
                listFlow.value = rows.values.toList()
                return 1
            }
            override suspend fun updateName(id: String, name: String, updatedAt: Long) = 0
            override suspend fun updateSubagentModelId(id: String, modelId: String?, updatedAt: Long) = 0
            override suspend fun updateSubagentAllowContext(id: String, allowContext: Boolean, updatedAt: Long) = 0
            override suspend fun updateSubagentPresetsJson(id: String, json: String, updatedAt: Long) = 0
            override suspend fun updateExposeUpload(id: String, exposed: Boolean, updatedAt: Long) = 0
            override suspend fun updateExposeSkills(id: String, exposed: Boolean, updatedAt: Long) = 0
            override suspend fun updateExposeToolOutputs(id: String, exposed: Boolean, updatedAt: Long) = 0
            override suspend fun updateToolApprovalsJson(id: String, json: String, updatedAt: Long) = 0
            override suspend fun updateToolEnablementJson(id: String, json: String, updatedAt: Long) = 0
            override suspend fun updateLastAccessAt(id: String, lastAccessAt: Long?, updatedAt: Long) = 0
            override suspend fun touchUpdatedAt(id: String, updatedAt: Long) = 1
            override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long) = 0
            override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long) = 0
            override suspend fun setFirstMessageFileSnapshot(id: String, enabled: Boolean, updatedAt: Long) = 0
            override suspend fun setFirstMessageFileSnapshotDepth(id: String, depth: Int, updatedAt: Long) = 0
            override suspend fun setBookMode(id: String, enabled: Boolean, updatedAt: Long) = 0
            override suspend fun setBookPromptLanguage(id: String, language: String, updatedAt: Long) = 0
            override suspend fun setRemoteEnabled(id: String, enabled: Boolean, updatedAt: Long) = 1
            override suspend fun setHarnessMinimal(id: String, enabled: Boolean, updatedAt: Long) = 0
            override suspend fun setFreehand(id: String, enabled: Boolean, updatedAt: Long): Int =
                if (rows.computeIfPresent(id) { _, row -> row.copy(freehand = enabled, updatedAt = updatedAt) } != null) 1 else 0
            override suspend fun setCodemodeMode(id: String, mode: String, updatedAt: Long) = 0
            override suspend fun setCodemodeApproval(id: String, approval: String, updatedAt: Long) = 0
            override suspend fun updateLinuxRuntimeId(id: String, runtimeId: String?, updatedAt: Long) = 0
            override suspend fun updateShellStatusForIds(ids: List<String>, shellStatus: String, updatedAt: Long) = 0
        }

        val manager = WorkspaceManager(File(base, "ws"))
        val tmpDir = File(base, "tmp").apply { mkdirs() }
        val localBackend = LocalWorkspaceBackend(manager, RootfsInstaller(manager), tmpDir, null)

        val remoteRoot = File(base, "remote-pc").apply { mkdirs() }
        val sshd = org.apache.sshd.server.SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider(File(base, "hostkey.ser").toPath())
            passwordAuthenticator = org.apache.sshd.server.auth.password.PasswordAuthenticator { u, p, _ -> u == "tester" && p == "pw" }
            subsystemFactories = listOf(org.apache.sshd.sftp.server.SftpSubsystemFactory())
            fileSystemFactory = org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory(remoteRoot.toPath())
            start()
        }
        var hostFp: String? = null
        val pool = me.rerere.workspace.ssh.SshConnectionPool({ root ->
            if (root != ws.root) null
            else me.rerere.workspace.ssh.SshTarget(
                config = me.rerere.workspace.ssh.SshEndpointConfig(
                    host = "127.0.0.1",
                    port = sshd.port,
                    username = "tester",
                    authType = me.rerere.workspace.ssh.SshAuthType.PASSWORD,
                    remotePath = "/",
                    trustedFingerprint = hostFp,
                ),
                secret = me.rerere.workspace.ssh.SshSecret.Password("pw"),
                isBookMode = true,
            )
        })
        hostFp = pool.probeAndBrowse(
            me.rerere.workspace.ssh.SshEndpointConfig(
                host = "127.0.0.1",
                port = sshd.port,
                username = "tester",
                authType = me.rerere.workspace.ssh.SshAuthType.PASSWORD,
                remotePath = "/",
            ),
            me.rerere.workspace.ssh.SshSecret.Password("pw"),
            acceptNewHostKey = true,
        ).fingerprint
        try {
            val sshBackend = me.rerere.workspace.ssh.SshWorkspaceBackend(pool, localBackend, tmpDir)
            val syncedBookBackend = me.rerere.workspace.ssh.SyncedBookSshBackend(pool, sshBackend, localBackend)

            // Establish a live pooled SSH connection for this remote workspace.
            sshBackend.listFiles(ws.root, "", me.rerere.workspace.WorkspaceStorageArea.FILES)
            val entriesField = me.rerere.workspace.ssh.SshConnectionPool::class.java.getDeclaredField("entries")
                .apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val poolEntries = entriesField.get(pool) as Map<String, *>
            assertTrue("Expected live SSH connection in pool before delete", poolEntries.containsKey(ws.root))

            val routing = RoutingWorkspaceBackend(
                local = localBackend,
                ssh = sshBackend,
                syncedBook = syncedBookBackend,
                selector = { root ->
                    modeCache[root] ?: rows.values.firstOrNull { it.root == root }?.let { entity ->
                        when {
                            !entity.remoteEnabled -> WorkspaceBackendKind.LOCAL
                            entity.bookMode -> WorkspaceBackendKind.SSH_SYNCED_BOOK
                            else -> WorkspaceBackendKind.SSH_DIRECT
                        }
                    } ?: WorkspaceBackendKind.LOCAL
                },
            )

            val ds = PreferenceDataStoreFactory.create(scope = scope) { File(base, "settings.preferences_pb") }
            val settings = SettingsStore.forTesting(ds, MutationRuntime(File(base, "mut"), File(base, "res")), scope)
            val repo = WorkspaceRepository(
                dao = dao,
                manager = routing,
                settingsStore = settings,
                runtimeGate = WorkspaceRuntimeGate(joinTimeoutMillis = 2_000L),
                syncedBookBackend = syncedBookBackend,
            )

            assertTrue(repo.delete(ws.id))
            org.junit.Assert.assertFalse(
                "Deleting remote workspace fell back to LOCAL backend and left live SSH session in SshConnectionPool!",
                poolEntries.containsKey(ws.root),
            )
        } finally {
            pool.closeAll()
            runCatching { sshd.stop(true) }
        }
    }
}
