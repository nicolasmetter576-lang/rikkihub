package me.rerere.rikkihub.data.workspace

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.repository.workspaceConfigChangeSpec
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceRuntimeTxn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap

class SharedLinuxRuntimeBatch1Test {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeWorkspaceDao(initial: List<WorkspaceEntity> = emptyList()) : WorkspaceDAO {
        private val rows = LinkedHashMap<String, WorkspaceEntity>().apply {
            initial.forEach { put(it.id, it) }
        }
        private val flow = MutableStateFlow(rows.values.toList())
        private fun emit() { flow.value = rows.values.toList() }

        override fun listFlow(): Flow<List<WorkspaceEntity>> = flow
        override suspend fun getById(id: String): WorkspaceEntity? = rows[id]
        override suspend fun insert(workspace: WorkspaceEntity) { rows[workspace.id] = workspace; emit() }
        override suspend fun getAll(): List<WorkspaceEntity> = rows.values.toList()
        override suspend fun updateName(id: String, name: String, updatedAt: Long): Int = mutate(id) { it.copy(name = name, updatedAt = updatedAt) }
        override suspend fun updateSubagentModelId(id: String, modelId: String?, updatedAt: Long): Int = mutate(id) { it.copy(subagentModelId = modelId, updatedAt = updatedAt) }
        override suspend fun updateSubagentAllowContext(id: String, allowContext: Boolean, updatedAt: Long): Int = mutate(id) { it.copy(subagentAllowContext = allowContext, updatedAt = updatedAt) }
        override suspend fun updateSubagentPresetsJson(id: String, json: String, updatedAt: Long): Int = mutate(id) { it.copy(subagentPresets = json, updatedAt = updatedAt) }
        override suspend fun updateExposeUpload(id: String, exposed: Boolean, updatedAt: Long): Int = mutate(id) { it.copy(exposeUpload = exposed, updatedAt = updatedAt) }
        override suspend fun updateExposeSkills(id: String, exposed: Boolean, updatedAt: Long): Int = mutate(id) { it.copy(exposeSkills = exposed, updatedAt = updatedAt) }
        override suspend fun updateExposeToolOutputs(id: String, exposed: Boolean, updatedAt: Long): Int = mutate(id) { it.copy(exposeToolOutputs = exposed, updatedAt = updatedAt) }
        override suspend fun updateToolApprovalsJson(id: String, json: String, updatedAt: Long): Int = mutate(id) { it.copy(toolApprovals = json, updatedAt = updatedAt) }
        override suspend fun updateToolEnablementJson(id: String, json: String, updatedAt: Long): Int = mutate(id) { it.copy(toolEnablement = json, updatedAt = updatedAt) }
        override suspend fun updateLastAccessAt(id: String, lastAccessAt: Long?, updatedAt: Long): Int = mutate(id) { it.copy(lastAccessAt = lastAccessAt, updatedAt = updatedAt) }
        override suspend fun touchUpdatedAt(id: String, updatedAt: Long): Int = mutate(id) { it.copy(updatedAt = updatedAt) }
        override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long): Int = mutate(id) { it.copy(shellStatus = shellStatus, updatedAt = updatedAt) }
        override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long): Int = mutate(id) { it.copy(shellCompatibilityMode = enabled, updatedAt = updatedAt) }
        override suspend fun setFirstMessageFileSnapshot(id: String, enabled: Boolean, updatedAt: Long): Int = mutate(id) { it.copy(firstMessageFileSnapshot = enabled, updatedAt = updatedAt) }
        override suspend fun setFirstMessageFileSnapshotDepth(id: String, depth: Int, updatedAt: Long): Int = mutate(id) { it.copy(firstMessageFileSnapshotDepth = depth, updatedAt = updatedAt) }
        override suspend fun setBookMode(id: String, enabled: Boolean, updatedAt: Long): Int = mutate(id) { it.copy(bookMode = enabled, updatedAt = updatedAt) }
        override suspend fun setBookPromptLanguage(id: String, language: String, updatedAt: Long): Int = mutate(id) { it.copy(bookPromptLanguage = language, updatedAt = updatedAt) }
        override suspend fun setRemoteEnabled(id: String, enabled: Boolean, updatedAt: Long): Int = mutate(id) { it.copy(remoteEnabled = enabled, updatedAt = updatedAt) }
        override suspend fun setHarnessMinimal(id: String, enabled: Boolean, updatedAt: Long): Int = mutate(id) { it.copy(harnessMinimal = enabled, updatedAt = updatedAt) }
        override suspend fun setFreehand(id: String, enabled: Boolean, updatedAt: Long): Int = mutate(id) { it.copy(freehand = enabled, updatedAt = updatedAt) }
        override suspend fun setCodemodeMode(id: String, mode: String, updatedAt: Long): Int = mutate(id) { it.copy(codemodeMode = mode, updatedAt = updatedAt) }
        override suspend fun setCodemodeApproval(id: String, approval: String, updatedAt: Long): Int = mutate(id) { it.copy(codemodeApproval = approval, updatedAt = updatedAt) }
        override suspend fun updateLinuxRuntimeId(id: String, runtimeId: String?, updatedAt: Long): Int = mutate(id) { it.copy(linuxRuntimeId = runtimeId, updatedAt = updatedAt) }
        override suspend fun updateShellStatusForIds(ids: List<String>, shellStatus: String, updatedAt: Long): Int {
            var count = 0
            for (id in ids) {
                val cur = rows[id] ?: continue
                if (!cur.remoteEnabled && cur.shellStatus != WorkspaceShellStatus.BROKEN.name) {
                    rows[id] = cur.copy(shellStatus = shellStatus, updatedAt = updatedAt)
                    count++
                }
            }
            emit()
            return count
        }
        override suspend fun deleteById(id: String): Int = if (rows.remove(id) != null) { emit(); 1 } else 0

        private fun mutate(id: String, fn: (WorkspaceEntity) -> WorkspaceEntity): Int {
            val cur = rows[id] ?: return 0
            rows[id] = fn(cur)
            emit()
            return 1
        }
    }

    private fun makeUsableRootfs(dir: File): File {
        File(dir, "bin").mkdirs()
        File(dir, "etc").mkdirs()
        File(dir, "root").mkdirs()
        File(dir, "bin/sh").apply {
            writeText("#!/bin/sh\n")
            setExecutable(true, false)
        }
        return dir
    }

    private fun buildHarness(initial: List<WorkspaceEntity> = emptyList()): TestHarness {
        val filesRoot = tempFolder.newFolder("files")
        val cacheDir = tempFolder.newFolder("cache")
        val sharedLinuxDir = File(File(filesRoot, "workspace_runtimes"), "shared")
        val topology = ConcurrentHashMap<String, String>()
        fun updateTopo(ws: WorkspaceEntity) {
            if (ws.remoteEnabled || ws.linuxRuntimeId == null) topology.remove(ws.root)
            else topology[ws.root] = ws.linuxRuntimeId
        }
        initial.forEach { updateTopo(it) }
        val wsManager = WorkspaceManager(
            baseDir = File(filesRoot, "workspaces"),
            linuxDirResolver = { root ->
                if (topology[root] == WorkspaceRuntimeIds.SHARED) sharedLinuxDir
                else File(File(File(filesRoot, "workspaces"), root), "linux")
            },
            isSharedRuntimeResolver = { root -> topology[root] == WorkspaceRuntimeIds.SHARED },
            sharedLinuxDirProvider = { sharedLinuxDir },
        )
        val installer = RootfsInstaller(wsManager)
        val backend = LocalWorkspaceBackend(wsManager, installer, File("/tmp"), null)
        val dao = FakeWorkspaceDao(initial)
        val gate = WorkspaceRuntimeGate()
        val coordinator = WorkspaceRuntimeCoordinator()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rtManager = WorkspaceRuntimeManager(
            filesRoot = filesRoot,
            cacheDir = cacheDir,
            workspaceManager = wsManager,
            installer = installer,
            dao = dao,
            runtimeGate = gate,
            coordinator = coordinator,
            scope = scope,
            onTopologyChanged = { ws -> updateTopo(ws) },
        )
        val settingsStore = run {
            val field = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe")
            field.isAccessible = true
            val unsafe = field.get(null) as sun.misc.Unsafe
            unsafe.allocateInstance(SettingsStore::class.java) as SettingsStore
        }
        val repo = WorkspaceRepository(
            dao = dao,
            manager = backend,
            settingsStore = settingsStore,
            runtimeGate = gate,
            onBackendTopologyChanged = { ws -> updateTopo(ws) },
            runtimeCoordinator = coordinator,
            runtimeManagerProvider = { rtManager },
            localWorkspaceManager = wsManager,
            onTopologyDeleted = { root -> topology.remove(root) },
        )
        return TestHarness(filesRoot, cacheDir, wsManager, dao, gate, coordinator, rtManager, repo)
    }

    private data class TestHarness(
        val filesRoot: File,
        val cacheDir: File,
        val wsManager: WorkspaceManager,
        val dao: FakeWorkspaceDao,
        val gate: WorkspaceRuntimeGate,
        val coordinator: WorkspaceRuntimeCoordinator,
        val rtManager: WorkspaceRuntimeManager,
        val repo: WorkspaceRepository,
    )

    @Test
    fun coordinatorEnforcesMaintenanceExclusionAndLeaseDrain() = runBlocking {
        val coord = WorkspaceRuntimeCoordinator()
        val lease = coord.acquireLease(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED)
        assertEquals(1, coord.activeLeaseCount(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED))

        val token = coord.beginMaintenance(listOf(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED), RuntimeMaintenanceMode.INSTALLING)
        // New leases fail fast while in maintenance
        val busyErr = runCatching { coord.acquireLease(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED) }.exceptionOrNull()
        assertTrue(busyErr is WorkspaceRuntimeBusyException)

        // Drain completes once existing lease closes
        val drainJob = async { coord.awaitLeasesDrained(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED, 2_000L) }
        delay(50)
        assertFalse(drainJob.isCompleted)
        lease.close()
        assertTrue(drainJob.await())
        token.release()

        // Leases work again after release
        coord.acquireLease(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED).close()
    }

    @Test
    fun checkIntegrityPerformsOneShotLegacyMigrationAndHealsDb51BrokenRows() = runBlocking {
        val now = System.currentTimeMillis()
        val emptyLegacy = WorkspaceEntity(
            id = "w-empty", name = "Empty", root = "w-empty",
            shellStatus = WorkspaceShellStatus.DISABLED.name, createdAt = now, updatedAt = now,
            linuxRuntimeId = WorkspaceRuntimeIds.LEGACY_UNMIGRATED,
        )
        val brokenLegacy = WorkspaceEntity(
            id = "w-broken-dl", name = "BrokenDl", root = "w-broken-dl",
            shellStatus = WorkspaceShellStatus.BROKEN.name, createdAt = now, updatedAt = now,
            linuxRuntimeId = WorkspaceRuntimeIds.LEGACY_UNMIGRATED,
        )
        val isolatedLegacy = WorkspaceEntity(
            id = "w-iso", name = "Iso", root = "w-iso",
            shellStatus = WorkspaceShellStatus.READY.name, createdAt = now, updatedAt = now,
            linuxRuntimeId = WorkspaceRuntimeIds.LEGACY_UNMIGRATED,
        )
        val bookLegacy = WorkspaceEntity(
            id = "w-book", name = "Book", root = "w-book",
            shellStatus = WorkspaceShellStatus.DISABLED.name, createdAt = now, updatedAt = now,
            bookMode = true, linuxRuntimeId = WorkspaceRuntimeIds.LEGACY_UNMIGRATED,
        )
        val explicitFreshIsolated = WorkspaceEntity(
            id = "w-fresh-iso", name = "FreshIso", root = "w-fresh-iso",
            shellStatus = WorkspaceShellStatus.DISABLED.name, createdAt = now, updatedAt = now,
            linuxRuntimeId = null, // explicit isolated — MUST NOT be pulled into shared on restart!
        )
        val missingFiles = WorkspaceEntity(
            id = "w-missing", name = "Missing", root = "w-missing",
            shellStatus = WorkspaceShellStatus.READY.name, createdAt = now, updatedAt = now,
            linuxRuntimeId = WorkspaceRuntimeIds.SHARED,
        )

        val h = buildHarness(listOf(emptyLegacy, brokenLegacy, isolatedLegacy, bookLegacy, explicitFreshIsolated, missingFiles))
        listOf("w-empty", "w-broken-dl", "w-iso", "w-book", "w-fresh-iso").forEach {
            h.wsManager.filesDir(it).mkdirs()
        }
        // Only w-iso has a real private rootfs; w-empty has an empty legacy linux/ dir
        h.wsManager.privateLinuxDir("w-empty").mkdirs()
        makeUsableRootfs(h.wsManager.privateLinuxDir("w-iso"))
        // w-missing has outer folder only (no files/ subdir!) -> MUST be marked BROKEN
        h.wsManager.workspaceDir("w-missing").mkdirs()

        h.repo.checkIntegrity()

        assertEquals(WorkspaceRuntimeIds.SHARED, h.dao.getById("w-empty")!!.linuxRuntimeId)
        assertEquals(WorkspaceShellStatus.DISABLED.name, h.dao.getById("w-empty")!!.shellStatus)

        assertEquals(WorkspaceRuntimeIds.SHARED, h.dao.getById("w-broken-dl")!!.linuxRuntimeId)
        assertEquals(WorkspaceShellStatus.DISABLED.name, h.dao.getById("w-broken-dl")!!.shellStatus)

        assertNull(h.dao.getById("w-iso")!!.linuxRuntimeId)
        assertEquals(WorkspaceShellStatus.READY.name, h.dao.getById("w-iso")!!.shellStatus)

        assertNull(h.dao.getById("w-book")!!.linuxRuntimeId)
        assertNull("Explicit fresh isolated workspace must stay isolated across restarts", h.dao.getById("w-fresh-iso")!!.linuxRuntimeId)
        assertEquals(WorkspaceShellStatus.BROKEN.name, h.dao.getById("w-missing")!!.shellStatus)
    }

    @Test
    fun promoteMergeCloneAndCreateDuringInstallingWorkAtomically() = runBlocking {
        val now = System.currentTimeMillis()
        val w1 = WorkspaceEntity(
            id = "w1", name = "W1", root = "w1",
            shellStatus = WorkspaceShellStatus.READY.name, createdAt = now, updatedAt = now,
            linuxRuntimeId = null,
        )
        val w2 = WorkspaceEntity(
            id = "w2", name = "W2", root = "w2",
            shellStatus = WorkspaceShellStatus.READY.name, createdAt = now, updatedAt = now,
            linuxRuntimeId = null,
        )
        val h = buildHarness(listOf(w1, w2))
        h.wsManager.filesDir("w1").mkdirs()
        h.wsManager.filesDir("w2").mkdirs()
        makeUsableRootfs(h.wsManager.privateLinuxDir("w1")).also {
            File(it, "root/agy-token.txt").writeText("oauth-ok")
        }
        makeUsableRootfs(h.wsManager.privateLinuxDir("w2"))

        // 1. Zero-copy atomic promote w1 -> shared
        h.rtManager.promoteWorkspaceToShared("w1")
        assertTrue(h.rtManager.isSharedReady())
        assertEquals("oauth-ok", File(h.rtManager.sharedLinuxDir, "root/agy-token.txt").readText())
        assertFalse(h.wsManager.privateLinuxDir("w1").exists())
        assertEquals(WorkspaceRuntimeIds.SHARED, h.dao.getById("w1")!!.linuxRuntimeId)
        assertEquals(h.rtManager.sharedLinuxDir.canonicalFile, h.repo.localLinuxDir("w1")!!.canonicalFile)

        // 2. Merge w2 -> shared: W2/linux atomically renamed to trash before unseal
        h.rtManager.mergeIsolatedToShared("w2")
        assertEquals(WorkspaceRuntimeIds.SHARED, h.dao.getById("w2")!!.linuxRuntimeId)
        assertFalse("w2/linux must be displaced before merge returns", h.wsManager.privateLinuxDir("w2").exists())

        // 3. Clone w2 back to isolated copy preserving symlinks & excluding caches
        Files.createSymbolicLink(File(h.rtManager.sharedLinuxDir, "bin/sh_alias").toPath(), File("/bin/sh").toPath())
        File(h.rtManager.sharedLinuxDir, "root/.cache/pip").apply { mkdirs(); File(this, "big.whl").writeText("cache") }
        h.rtManager.detachSharedToIsolatedClone("w2")
        assertNull(h.dao.getById("w2")!!.linuxRuntimeId)
        assertEquals(WorkspaceShellStatus.READY.name, h.dao.getById("w2")!!.shellStatus)
        assertTrue(Files.isSymbolicLink(File(h.wsManager.privateLinuxDir("w2"), "bin/sh_alias").toPath()))
        assertFalse(File(h.wsManager.privateLinuxDir("w2"), "root/.cache/pip/big.whl").exists())

        // 4. Create new workspace while shared is in INSTALLING maintenance -> initializes INSTALLING, never READY!
        val maint = h.coordinator.beginMaintenance(
            listOf(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED),
            RuntimeMaintenanceMode.INSTALLING,
        )
        try {
            val w3 = h.repo.create("W3", mode = WorkspaceMode.NORMAL)
            assertEquals(WorkspaceRuntimeIds.SHARED, w3.linuxRuntimeId)
            assertEquals(WorkspaceShellStatus.INSTALLING.name, w3.shellStatus)
        } finally {
            maint.release()
        }

        // 5. Book workspace defaults to isolated (null) so it never inherits global coding /root/.agents/AGENTS.md
        val wBook = h.repo.create("Novel", mode = WorkspaceMode.BOOK)
        assertNull(wBook.linuxRuntimeId)

        // 6. Changing linuxRuntimeId on READY workspace produces structural WorkspaceChangeSpec
        val spec = workspaceConfigChangeSpec(
            w1.copy(linuxRuntimeId = null, shellStatus = WorkspaceShellStatus.READY.name),
            w1.copy(linuxRuntimeId = WorkspaceRuntimeIds.SHARED, shellStatus = WorkspaceShellStatus.READY.name),
        )
        assertNotNull(spec)
        assertTrue(spec!!.bumpPolicyEpoch && spec.bumpViewEpoch)
    }

    @Test
    fun cleanCacheRejectsSystemCacheWhenActiveLeaseHeldWithoutForce() = runBlocking {
        val h = buildHarness()
        makeUsableRootfs(h.rtManager.sharedLinuxDir)
        File(h.rtManager.sharedLinuxDir, "root/.cache/pip").apply { mkdirs(); File(this, "a.whl").writeText("12345") }

        val lease = h.coordinator.acquireLease(WorkspaceRuntimeIds.RUNTIME_KEY_SHARED)
        try {
            val err = runCatching {
                h.rtManager.cleanCache(CacheCleanScope.ALL, forceCloseSessions = false)
            }.exceptionOrNull()
            assertTrue("Expected WorkspaceRuntimeBusyException, got $err", err is WorkspaceRuntimeBusyException)
        } finally {
            lease.close()
        }

        val freed = h.rtManager.cleanCache(CacheCleanScope.ALL, forceCloseSessions = false)
        assertTrue("Expected bytes freed > 0, got $freed", freed >= 5L)
        assertFalse(File(h.rtManager.sharedLinuxDir, "root/.cache/pip/a.whl").exists())
    }
}
