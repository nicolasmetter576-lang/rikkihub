package me.rerere.rikkihub.data.repository

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.data.book.history.BookHistory
import me.rerere.rikkihub.data.book.history.BookHistoryStore
import me.rerere.rikkihub.data.book.history.HistoryEntry
import me.rerere.rikkihub.data.book.history.HistorySource
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceChanges
import me.rerere.workspace.WorkspaceFileSystem
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceStorageArea
import me.rerere.workspace.ssh.RoutingWorkspaceBackend
import me.rerere.workspace.ssh.SshAuthType
import me.rerere.workspace.ssh.SshConnectionPool
import me.rerere.workspace.ssh.SshEndpointConfig
import me.rerere.workspace.ssh.SshSecret
import me.rerere.workspace.ssh.SshTarget
import me.rerere.workspace.ssh.SshWorkspaceBackend
import me.rerere.workspace.ssh.SyncedBookSshBackend
import me.rerere.workspace.ssh.WorkspaceBackendKind
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.server.shell.ProcessShellCommandFactory
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.After
import me.rerere.rikkihub.data.book.BookManifestException
import me.rerere.rikkihub.data.book.BookReplacer
import me.rerere.rikkihub.data.book.BookStore
import me.rerere.rikkihub.data.book.history.BookBranchActions
import me.rerere.rikkihub.data.book.history.LockNotice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Remote book (phone mirror of a PC folder): what the sync does must leave the version history and locks right. */
class RemoteBookSyncHistoryTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var sshd: SshServer
    private lateinit var pool: SshConnectionPool
    private lateinit var pc: File
    private lateinit var synced: SyncedBookSshBackend
    private lateinit var routing: RoutingWorkspaceBackend
    private lateinit var history: BookHistory
    private lateinit var repository: WorkspaceRepository

    @Before
    fun setUp() {
        pc = tmp.newFolder("pc")
        File(pc, ".book").mkdirs()
        File(pc, ".book/book.json").writeText("""{"format":"rikkihub-book","version":1,"items":[]}""")
        File(pc, "ch1.md").writeText("林默推开门，屋里一片漆黑。\n")

        val keyProvider = SimpleGeneratorHostKeyProvider(File(tmp.root, "hostkey.ser").toPath())
        sshd = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = keyProvider
            passwordAuthenticator = PasswordAuthenticator { user, pass, _ -> user == "tester" && pass == "secret" }
            subsystemFactories = listOf(SftpSubsystemFactory.Builder().build())
            fileSystemFactory = VirtualFileSystemFactory(pc.toPath())
            commandFactory = ProcessShellCommandFactory.INSTANCE
        }
        sshd.start()
        var config = SshEndpointConfig(
            host = "127.0.0.1",
            port = sshd.port,
            username = "tester",
            authType = SshAuthType.PASSWORD,
            remotePath = "/",
            trustedFingerprint = null,
        )
        val secret = SshSecret.Password("secret")
        pool = SshConnectionPool({ root -> if (root == "w") SshTarget(config, secret, isBookMode = true) else null })
        val fingerprint = pool.probeAndBrowse(config, secret, acceptNewHostKey = true, browsePath = "/").fingerprint
        config = config.copy(trustedFingerprint = fingerprint)
        val manager = WorkspaceManager(tmp.newFolder("workspaces"))
        val local = LocalWorkspaceBackend(manager, RootfsInstaller(manager), File("/nonexistent-native"), null)
        val ssh = SshWorkspaceBackend(pool, local, tmp.newFolder("ssh-tmp"))
        synced = SyncedBookSshBackend(pool, ssh, local)
        routing = RoutingWorkspaceBackend(local, ssh, synced) { WorkspaceBackendKind.SSH_SYNCED_BOOK }
        history = BookHistory(scope, freeSpace = { Long.MAX_VALUE })
        WorkspaceChanges.observers = listOf(history::onChange)
        synced.onRemotePulled = { scope.launch { history.scanBooks(setOf("w")) } }
        synced.beforePullReplaces = history::beforeExternalWrite
        history.writeBack = { _, path, compute ->
            synced.withWriteThrough("w") { files ->
                val file = File(files, path)
                compute(file.readText())?.let { file.writeText(it); true } ?: false
            }
        }
        history.withFilesRoot = { _, block ->
            synced.withWriteThrough("w") { files -> block(files) }
        }
        val dao = FakeWorkspaceDAO()
        runBlocking {
            dao.insert(
                WorkspaceEntity(
                    id = "w", name = "w", root = "w", createdAt = 1, updatedAt = 1,
                    shellStatus = WorkspaceShellStatus.READY.name, remoteEnabled = true, bookMode = true,
                )
            )
        }
        repository = WorkspaceRepository(
            dao = dao,
            manager = routing,
            settingsStore = detachedSettingsStore(),
            bookHistory = history,
            syncedBookBackend = synced,
        )
    }

    @After
    fun tearDown() {
        WorkspaceChanges.observers = emptyList()
        pool.closeAll()
        runCatching { sshd.stop(true) }
        scope.cancel()
    }

    private val fs = WorkspaceFileSystem()

    private suspend fun openBook(): File {
        synced.withWriteThrough("w") {}
        val files = routing.filesDir("w")
        history.setBooks(mapOf("w" to files))
        history.scanAll()
        return files
    }

    private fun versions(files: File, path: String) = BookHistoryStore(files.canonicalFile, { System.currentTimeMillis() }, { Long.MAX_VALUE }).let { store ->
        store.entries(path).filterIsInstance<HistoryEntry.Version>().mapNotNull { store.read(it.sha)?.decodeToString() }
    }

    @Test
    fun `a pull that rewrites or deletes a hand-edited chapter keeps the handwritten text`() = runBlocking {
        File(pc, "ch2.md").writeText("第二章原稿。\n")
        val files = openBook()
        synced.withWriteThrough("w") { dir ->
            fs.writeTextWithRevision(dir, "ch1.md", "第一章手写稿。\n", fs.readTextSnapshot(dir, "ch1.md").revision)
            fs.writeTextWithRevision(dir, "ch2.md", "第二章手写稿。\n", fs.readTextSnapshot(dir, "ch2.md").revision)
        }
        history.flush("w")
        assertEquals("第一章手写稿。\n", File(pc, "ch1.md").readText())

        File(pc, "ch1.md").writeText("电脑上整段改写。\n")
        File(pc, "ch2.md").delete()
        routing.listFiles("w", "", WorkspaceStorageArea.FILES)
        history.scan("w")

        assertTrue("第一章手写稿。\n" in versions(files, "ch1.md"))
        val trashed = history.trashed("w").single()
        assertEquals("ch2.md", trashed.path)
        assertEquals("第二章手写稿。\n", File(files.parentFile, "history/trash/${trashed.key}/${trashed.name}").readText())
    }

    @Test
    fun `a command after a pc edit keeps the pc edit of a locked chapter`() = runBlocking {
        openBook()
        val locked = File(routing.filesDir("w"), "ch1.md").readBytes()
        history.lockChapter("w", "ch1.md", locked, web = false)

        val pcEdit = "林默推开门，屋里亮着灯。\n"
        File(pc, "ch1.md").writeText(pcEdit)

        withContext(BookHistory.sourceElement(HistorySource.Ai("c", "m1", "t1"))) {
            repository.executeCommand("w", "true")
        }

        assertEquals(pcEdit, File(pc, "ch1.md").readText())
        assertEquals(pcEdit, File(routing.filesDir("w"), "ch1.md").readText())
    }

    @Test
    fun `1B-3 AI deleting locked file restores it back to PC via write-through`() = runBlocking {
        val original = "林默推开门，屋里一片漆黑。\n"
        openBook()
        history.lockChapter("w", "ch1.md", original.toByteArray(), web = false)

        withContext(BookHistory.sourceElement(HistorySource.Ai("c", "m2", "t2"))) {
            repository.watchingBook("w") {
                assertTrue(File(pc, "ch1.md").delete())
            }
        }

        assertTrue("Restored locked chapter must be pushed back to PC", File(pc, "ch1.md").isFile)
        assertEquals(original, File(pc, "ch1.md").readText())
    }

    @Test
    fun `1B-3 putBack of deleted locked file restores it back to PC`() = runBlocking {
        val original = "林默推开门，屋里一片漆黑。\n"
        openBook()
        history.lockChapter("w", "ch1.md", original.toByteArray(), web = false)

        val bookStore = BookStore(repository, tmp.newFolder("book-cache-putback"))
        withContext(BookHistory.lockElement(me.rerere.rikkihub.data.book.history.BookLockContext(foreign = true))) {
            bookStore.deleteFile("w", "ch1.md")
        }
        assertFalse(File(pc, "ch1.md").exists())
        val notice = history.notices("w").firstOrNull { it.kind == LockNotice.Kind.DELETED }
        assertNotNull("Expected DELETED lock notice", notice)

        assertTrue(history.putBack("w", notice!!.id))
        assertTrue("putBack must push restored chapter back to PC", File(pc, "ch1.md").isFile)
        assertEquals(original, File(pc, "ch1.md").readText())
    }

    @Test
    fun `1B-3 relock pulls latest PC content before locking`() = runBlocking {
        openBook()
        val original = "林默推开门，屋里一片漆黑。\n"
        history.lockChapter("w", "ch1.md", original.toByteArray(), web = false)

        val v2 = "电脑上第一次改写。\n"
        File(pc, "ch1.md").writeText(v2)
        synced.pull("w")
        history.scan("w")
        val notice = history.notices("w").firstOrNull { it.kind == LockNotice.Kind.CHANGED }
        assertNotNull("Expected CHANGED lock notice", notice)

        // PC edits the file again WITHOUT a local pull before relock().
        val v3 = "电脑上最新定稿内容。\n"
        File(pc, "ch1.md").writeText(v3)

        assertNotNull(history.relock("w", notice!!.id))
        val locks = history.locksOf("w", "ch1.md")
        assertNotNull(locks?.chapter)
        assertEquals(v3, history.read("w", locks!!.chapter!!.sha))
        assertEquals(v3, File(routing.filesDir("w"), "ch1.md").readText())
    }

    @Test
    fun `1B-3 BookBranchActions createReserved rollback removes remote branch file from PC`() = runBlocking {
        val files = openBook()
        val bookStore = BookStore(repository, tmp.newFolder("book-cache"))
        val replacer = BookReplacer(bookStore, tmp.newFolder("book-undo"), history)
        val branchActions = BookBranchActions(bookStore, history, replacer)
        val historyDir = File(files.parentFile, "history")
        val blocker = File(historyDir, ".index.json.tmp")

        val baseObserver = WorkspaceChanges.observers
        WorkspaceChanges.observers = baseObserver + { change ->
            if (change is me.rerere.workspace.WorkspaceChange.Created && change.file.invariantSeparatorsPath.contains("/.book/branches/")) {
                blocker.mkdirs()
                File(blocker, "hold").writeText("block commitBranch index save")
            }
        }
        try {
            try {
                branchActions.createFromCurrent("w", "ch1.md", "回滚测试稿")
                fail("Expected commitBranch to fail")
            } catch (_: Exception) {
                // expected
            }
        } finally {
            WorkspaceChanges.observers = baseObserver
            blocker.deleteRecursively()
        }

        val pcBranches = File(pc, ".book/branches")
        val leftoverOnPc = pcBranches.walkTopDown().filter { it.isFile }.toList()
        assertTrue("PC must not keep rolled-back branch files: $leftoverOnPc", leftoverOnPc.isEmpty())

        synced.pull("w")
        history.scan("w")
        assertTrue("Rolled-back branch must not resurrect after pull", history.activeBranches("w").isEmpty())
    }

    @Test
    fun `1B-4 remote book rebuild recreates manifest instead of throwing UNINITIALIZED`() = runBlocking {
        openBook()
        val bookStore = BookStore(repository, tmp.newFolder("book-cache-rebuild"))
        File(pc, ".book/book.json").writeText("{ corrupt json")

        try {
            bookStore.open("w")
            fail("Expected CORRUPT manifest")
        } catch (e: BookManifestException) {
            assertEquals(BookManifestException.Reason.CORRUPT, e.reason)
        }

        val rebuilt = bookStore.rebuild("w")
        assertEquals(listOf("ch1.md"), rebuilt.entries.map { it.path })
        assertTrue(File(pc, ".book/book.json").isFile)
        assertTrue(
            "Corrupt manifest must be backed up as .broken.json on PC",
            File(pc, ".book").listFiles().orEmpty().any { it.name.endsWith(".broken.json") },
        )
    }

    @Test
    fun `1B-4 remote book rebuild without manifest preserves UNINITIALIZED guard`() = runBlocking {
        openBook()
        val bookStore = BookStore(repository, tmp.newFolder("book-cache-uninit"))
        assertTrue(File(pc, ".book/book.json").delete())

        try {
            bookStore.rebuild("w")
            fail("Expected UNINITIALIZED when remote folder has no manifest")
        } catch (e: BookManifestException) {
            assertEquals(BookManifestException.Reason.UNINITIALIZED, e.reason)
        }
        assertFalse(File(pc, ".book/book.json").exists())
    }

    @Test
    fun `1B-3 trash restore preserves trash slot when remote push fails`() = runBlocking {
        openBook()
        val bookStore = BookStore(repository, tmp.newFolder("book-cache-trash-fail"))
        bookStore.deleteFile("w", "ch1.md")
        val trashed = history.trashed("w").single()

        assertTrue(pc.setWritable(false, false))
        try {
            try {
                history.restoreTrashed("w", trashed.key, trashed.name)
                fail("Expected restoreTrashed to fail when PC is read-only")
            } catch (_: Exception) {
                // expected
            }
        } finally {
            pc.setWritable(true, false)
        }

        // Trash slot must still exist and succeed once PC is writable again!
        assertEquals(1, history.trashed("w").size)
        val restoredPath = history.restoreTrashed("w", trashed.key, trashed.name)
        assertEquals("ch1.md", restoredPath)
        assertTrue(File(pc, "ch1.md").isFile)
        assertTrue(history.trashed("w").isEmpty())
    }

    private class FakeWorkspaceDAO : WorkspaceDAO {
        private val rows = LinkedHashMap<String, WorkspaceEntity>()
        private val flow = MutableStateFlow<List<WorkspaceEntity>>(emptyList())

        override fun listFlow(): Flow<List<WorkspaceEntity>> = flow
        override suspend fun getById(id: String): WorkspaceEntity? = rows[id]
        override suspend fun insert(workspace: WorkspaceEntity) {
            rows[workspace.id] = workspace; flow.value = rows.values.toList()
        }
        override suspend fun getAll(): List<WorkspaceEntity> = rows.values.toList()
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
        override suspend fun touchUpdatedAt(id: String, updatedAt: Long) = 0
        override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long) = 0
        override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long) = 0
        override suspend fun setFirstMessageFileSnapshot(id: String, enabled: Boolean, updatedAt: Long) = 0
        override suspend fun setFirstMessageFileSnapshotDepth(id: String, depth: Int, updatedAt: Long) = 0
        override suspend fun setBookMode(id: String, enabled: Boolean, updatedAt: Long) = 0
        override suspend fun setBookPromptLanguage(id: String, language: String, updatedAt: Long) = 0
        override suspend fun setRemoteEnabled(id: String, enabled: Boolean, updatedAt: Long) = 0
        override suspend fun setHarnessMinimal(id: String, enabled: Boolean, updatedAt: Long) = 0
        override suspend fun setFreehand(id: String, enabled: Boolean, updatedAt: Long): Int =
            if (rows.computeIfPresent(id) { _, row -> row.copy(freehand = enabled, updatedAt = updatedAt) } != null) 1 else 0
        override suspend fun setCodemodeMode(id: String, mode: String, updatedAt: Long) = 0
        override suspend fun setCodemodeApproval(id: String, approval: String, updatedAt: Long) = 0
        override suspend fun updateLinuxRuntimeId(id: String, runtimeId: String?, updatedAt: Long) = 0
        override suspend fun updateShellStatusForIds(ids: List<String>, shellStatus: String, updatedAt: Long) = 0
        override suspend fun deleteById(id: String): Int = if (rows.remove(id) != null) 1 else 0
    }

    private fun detachedSettingsStore(): SettingsStore {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, SettingsStore::class.java) as SettingsStore
    }
}
