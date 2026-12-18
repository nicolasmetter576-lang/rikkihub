package me.rerere.rikkihub.data.workspace

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkihub.data.book.history.BookHistory
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.ssh.RoutingWorkspaceBackend
import me.rerere.workspace.ssh.SshConnectionPool
import me.rerere.workspace.ssh.SshEndpointConfig
import me.rerere.workspace.ssh.SshFolderTransfer
import me.rerere.workspace.ssh.SshSecret
import me.rerere.workspace.ssh.SshTarget
import me.rerere.workspace.ssh.SshWorkspaceBackend
import me.rerere.workspace.ssh.SyncedBookSshBackend
import me.rerere.workspace.ssh.WorkspaceBackendKind
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import java.io.File

/**
 * A [WorkspaceLocalConversion] as the App wires it, against a real SFTP server serving `<base>/pc` and real workspace
 * directories under [base]; workspace `w` binds to `/proj` on the PC ([pc]). Shared by the conversion and Web route tests.
 */
internal class LocalConversionRig(base: File) : AutoCloseable {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pcRoot = File(base, "pc").apply { mkdirs() }
    val pc = File(pcRoot, "proj").apply { mkdirs() }
    private val sshd: SshServer = SshServer.setUpDefaultServer().apply {
        host = "127.0.0.1"
        port = 0
        keyPairProvider = SimpleGeneratorHostKeyProvider(File(base, "hostkey.ser").toPath())
        passwordAuthenticator = PasswordAuthenticator { user, pass, _ -> user == "tester" && pass == "secret" }
        subsystemFactories = listOf(SftpSubsystemFactory.Builder().build())
        fileSystemFactory = VirtualFileSystemFactory(pcRoot.toPath())
    }.also { it.start() }
    val dao = FakeWorkspaceDAO()
    val secret = SshSecret.Password("secret")
    var config = SshEndpointConfig(host = "127.0.0.1", port = sshd.port, username = "tester", remotePath = "/proj")
    val pool = SshConnectionPool({ root ->
        runBlocking { dao.getAll().firstOrNull { it.root == root && it.remoteEnabled } }?.let { SshTarget(config, secret, isBookMode = it.bookMode) }
    })
    /** What the saved PC connection resolves to; tests change it to simulate an edited connection. */
    var savedTarget: () -> SshTarget? = { SshTarget(config, secret) }
    val manager = WorkspaceManager(File(base, "workspaces").apply { mkdirs() })
    private val local = LocalWorkspaceBackend(manager, RootfsInstaller(manager), File("/nonexistent-native"), null)
    private val ssh = SshWorkspaceBackend(pool, local, File(base, "ssh-tmp").apply { mkdirs() })
    val synced = SyncedBookSshBackend(pool, ssh, local)
    val history = BookHistory(scope, freeSpace = { Long.MAX_VALUE })
    val backend = RoutingWorkspaceBackend(local, ssh, synced) { root ->
        val ws = runBlocking { dao.getAll().firstOrNull { it.root == root } }
        when {
            ws == null || !ws.remoteEnabled -> WorkspaceBackendKind.LOCAL
            ws.bookMode -> WorkspaceBackendKind.SSH_SYNCED_BOOK
            else -> WorkspaceBackendKind.SSH_DIRECT
        }
    }
    /** Allocated without its DataStore: only for code paths that never read settings. */
    val settingsStore = detachedSettingsStore()
    val repository = WorkspaceRepository(
        dao = dao,
        manager = backend,
        settingsStore = settingsStore,
        bookHistory = history,
        syncedBookBackend = synced,
    )
    val conversion = WorkspaceLocalConversion(
        repository = repository,
        storedTarget = { savedTarget() },
        pool = pool,
        transfer = SshFolderTransfer(pool, ssh, reconnectDelayMs = 0),
        manager = manager,
        syncedBook = synced,
        bookHistory = history,
        scope = scope,
        asideName = { "$it (before)" },
    )

    init {
        config = config.copy(trustedFingerprint = pool.probeAndBrowse(config, secret, acceptNewHostKey = true).fingerprint)
    }

    override fun close() {
        pool.closeAll()
        runCatching { sshd.stop(true) }
        scope.cancel()
    }

    suspend fun remoteWorkspace(book: Boolean = false) = WorkspaceEntity(
        id = "w", name = "Novel", root = "w", createdAt = 1, updatedAt = 1,
        shellStatus = WorkspaceShellStatus.DISABLED.name, remoteEnabled = true, bookMode = book,
    ).also { dao.insert(it) }

    fun pcFile(rel: String, text: String) = File(pc, rel).apply { parentFile.mkdirs(); writeText(text) }

    fun files(root: String = "w") = manager.filesDir(root)

    fun phoneEdit(rel: String, text: String) = File(files(), rel).apply {
        parentFile.mkdirs()
        writeText(text)
        setLastModified(lastModified() + 60_000)
    }

    suspend fun awaitDone(id: String = "w"): WorkspaceTransferState = withTimeout(60_000) {
        conversion.states.first { it[id]?.status != null && it[id]?.status != WorkspaceTransferState.Status.RUNNING }.getValue(id)
    }

    suspend fun convert(excludeNodeModules: Boolean = true): WorkspaceTransferState {
        conversion.startConversion("w", excludeNodeModules)
        return awaitDone()
    }

    class FakeWorkspaceDAO : WorkspaceDAO {
        private val rows = LinkedHashMap<String, WorkspaceEntity>()
        private val flow = MutableStateFlow<List<WorkspaceEntity>>(emptyList())

        override fun listFlow(): Flow<List<WorkspaceEntity>> = flow
        override suspend fun getById(id: String): WorkspaceEntity? = synchronized(rows) { rows[id] }
        override suspend fun insert(workspace: WorkspaceEntity) {
            synchronized(rows) { rows[workspace.id] = workspace; flow.value = rows.values.toList() }
        }
        override suspend fun getAll(): List<WorkspaceEntity> = synchronized(rows) { rows.values.toList() }
        override suspend fun updateName(id: String, name: String, updatedAt: Long) = 0
        override suspend fun updateSubagentModelId(id: String, modelId: String?, updatedAt: Long) = 0
        override suspend fun updateSubagentAllowContext(id: String, allowContext: Boolean, updatedAt: Long) = 0
        override suspend fun updateExposeUpload(id: String, exposed: Boolean, updatedAt: Long) = 0
        override suspend fun updateExposeSkills(id: String, exposed: Boolean, updatedAt: Long) = 0
        override suspend fun updateExposeToolOutputs(id: String, exposed: Boolean, updatedAt: Long) = 0
        override suspend fun updateToolApprovalsJson(id: String, json: String, updatedAt: Long) = 0
        override suspend fun updateToolEnablementJson(id: String, json: String, updatedAt: Long) = 0
        override suspend fun updateSubagentPresetsJson(id: String, json: String, updatedAt: Long) = 0
        override suspend fun updateLastAccessAt(id: String, lastAccessAt: Long?, updatedAt: Long) = 0
        override suspend fun touchUpdatedAt(id: String, updatedAt: Long) = patch(id) { it.copy(updatedAt = updatedAt) }
        override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long) =
            patch(id) { it.copy(shellStatus = shellStatus, updatedAt = updatedAt) }
        override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long) = 0
        override suspend fun setFirstMessageFileSnapshot(id: String, enabled: Boolean, updatedAt: Long) = 0
        override suspend fun setFirstMessageFileSnapshotDepth(id: String, depth: Int, updatedAt: Long) = 0
        override suspend fun setBookMode(id: String, enabled: Boolean, updatedAt: Long) = 0
        override suspend fun setBookPromptLanguage(id: String, language: String, updatedAt: Long) = 0
        override suspend fun setRemoteEnabled(id: String, enabled: Boolean, updatedAt: Long) =
            patch(id) { it.copy(remoteEnabled = enabled, updatedAt = updatedAt) }
        override suspend fun setHarnessMinimal(id: String, enabled: Boolean, updatedAt: Long) = 0
        override suspend fun setFreehand(id: String, enabled: Boolean, updatedAt: Long): Int =
            patch(id) { it.copy(freehand = enabled, updatedAt = updatedAt) }
        override suspend fun setCodemodeMode(id: String, mode: String, updatedAt: Long) = 0
        override suspend fun setCodemodeApproval(id: String, approval: String, updatedAt: Long) = 0
        override suspend fun updateLinuxRuntimeId(id: String, runtimeId: String?, updatedAt: Long) = 0
        override suspend fun updateShellStatusForIds(ids: List<String>, shellStatus: String, updatedAt: Long) = 0
        private fun patch(id: String, change: (WorkspaceEntity) -> WorkspaceEntity): Int = synchronized(rows) {
            val row = rows[id] ?: return 0
            rows[id] = change(row)
            flow.value = rows.values.toList()
            1
        }

        override suspend fun deleteById(id: String): Int = synchronized(rows) {
            if (rows.remove(id) != null) { flow.value = rows.values.toList(); 1 } else 0
        }
    }

    private fun detachedSettingsStore(): SettingsStore {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, SettingsStore::class.java) as SettingsStore
    }
}
