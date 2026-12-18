package me.rerere.rikkihub.web.routes

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import me.rerere.rikkihub.data.ai.tools.WorkspacePersistentBashSessionManager
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceRootfsInstallService
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeCoordinator
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeManager
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.dto.RuntimeModePreflightDto
import me.rerere.rikkihub.web.dto.SharedRuntimeDto
import me.rerere.rikkihub.web.dto.SharedRuntimeReplaceConflictDto
import me.rerere.rikkihub.web.dto.WorkspaceDto
import me.rerere.rikkihub.web.dto.WorkspaceFileListResponse
import me.rerere.rikkihub.web.installWebApiStatusPages
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class SharedLinuxRuntimeBatch4Test {

    @get:Rule
    val tmp = TemporaryFolder()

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

    private inline fun <reified T : Any> unusedService(): T {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, T::class.java) as T
    }

    private fun seedReadyRootfs(dir: File, markerText: String = "ready") {
        File(dir, "bin").mkdirs()
        File(dir, "etc").mkdirs()
        File(dir, "root").mkdirs()
        File(dir, "bin/sh").apply {
            writeText("#!/bin/sh\n")
            setExecutable(true, false)
        }
        File(dir, "etc/hostname").writeText(markerText)
        File(dir, "etc/plot.png").writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
    }

    private fun withApi(
        initial: List<WorkspaceEntity> = emptyList(),
        seedShared: Boolean = false,
        setupDisk: (WorkspaceManager, File, File) -> Unit = { _, _, _ -> },
        block: suspend HttpClient.(WorkspaceManager, WorkspaceRuntimeManager, File, File) -> Unit,
    ) = testApplication {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val filesRoot = tmp.newFolder()
            val cacheDir = tmp.newFolder()
            val sharedLinuxDir = File(File(filesRoot, "workspace_runtimes"), "shared")
            val topology = ConcurrentHashMap<String, String>()
            fun updateTopo(ws: WorkspaceEntity) {
                if (ws.remoteEnabled || ws.linuxRuntimeId == null) topology.remove(ws.root)
                else topology[ws.root] = ws.linuxRuntimeId
            }
            initial.forEach { updateTopo(it) }

            val manager = WorkspaceManager(
                baseDir = File(filesRoot, "workspaces"),
                linuxDirResolver = { root ->
                    if (topology[root] == WorkspaceRuntimeIds.SHARED) sharedLinuxDir
                    else File(File(File(filesRoot, "workspaces"), root), "linux")
                },
                isSharedRuntimeResolver = { root -> topology[root] == WorkspaceRuntimeIds.SHARED },
                sharedLinuxDirProvider = { sharedLinuxDir },
            )
            initial.forEach { manager.ensureWorkspace(it.root) }
            if (seedShared) {
                seedReadyRootfs(sharedLinuxDir, "shared-host")
            }
            setupDisk(manager, filesRoot, cacheDir)

            val installer = RootfsInstaller(manager)
            val backend = LocalWorkspaceBackend(manager, installer, File("/nonexistent-native"), null)
            val dao = FakeWorkspaceDao(initial)
            val dataStore = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(filesRoot, "settings.preferences_pb") })
            val settings = SettingsStore.forTesting(dataStore, MutationRuntime(File(filesRoot, "mutation"), File(filesRoot, "restore.marker")), scope)
            val gate = WorkspaceRuntimeGate()
            val coordinator = WorkspaceRuntimeCoordinator()
            val runtimeManager = WorkspaceRuntimeManager(
                filesRoot = filesRoot,
                cacheDir = cacheDir,
                workspaceManager = manager,
                installer = installer,
                dao = dao,
                runtimeGate = gate,
                coordinator = coordinator,
                scope = scope,
                onTopologyChanged = { ws -> updateTopo(ws) },
            )
            val repository = WorkspaceRepository(
                dao = dao,
                manager = backend,
                settingsStore = settings,
                runtimeGate = gate,
                onBackendTopologyChanged = { ws -> updateTopo(ws) },
                runtimeCoordinator = coordinator,
                runtimeManagerProvider = { runtimeManager },
                localWorkspaceManager = manager,
                onTopologyDeleted = { root -> topology.remove(root) },
            )
            val installService = WorkspaceRootfsInstallService(
                repository = repository,
                runtimeManager = runtimeManager,
                scope = scope,
                closeSessions = { _, _ -> },
            )
            val terminal = unusedService<WebWorkspaceTerminalManager>()
            val bash = unusedService<WorkspacePersistentBashSessionManager>()
            application {
                install(ContentNegotiation) { json(JsonInstant) }
                install(WebSockets)
                installWebApiStatusPages()
                routing {
                    route("/api") {
                        workspaceRoutes(
                            workspaceRepository = repository,
                            terminalManager = terminal,
                            persistentBashSessionManager = bash,
                            settingsStore = settings,
                            rootfsInstallService = installService,
                        )
                    }
                }
            }
            runtimeManager.refreshSharedSnapshot()
            client.block(manager, runtimeManager, sharedLinuxDir, cacheDir)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `shared runtime status settings and cache controls work without password`() {
        withApi(seedShared = true) { _, runtimeManager, sharedLinuxDir, cacheDir ->
            val rootfsCache = File(cacheDir, RootfsInstaller.CACHE_SUBDIR)
            rootfsCache.mkdirs()
            val cachedTar = File(rootfsCache, "ubuntu.tar.gz")
            cachedTar.writeBytes(ByteArray(2048))
            val aptCache = File(sharedLinuxDir, "var/cache/apt/archives")
            aptCache.mkdirs()
            val deb = File(aptCache, "pkg.deb")
            deb.writeBytes(ByteArray(1024))
            runtimeManager.computeStorageStats()

            val getResp = get("/api/workspace-runtimes/shared")
            assertEquals(HttpStatusCode.OK, getResp.status)
            val dto = JsonInstant.decodeFromString<SharedRuntimeDto>(getResp.bodyAsText())
            assertTrue(dto.ready)
            assertEquals("READY", dto.status)
            assertTrue((dto.rootfsCacheBytes ?: 0L) >= 2048L)

            val settingsResp = put("/api/workspace-runtimes/shared/settings") {
                contentType(ContentType.Application.Json)
                setBody("""{"shellCompatibilityMode":true,"mirror":"CHINA"}""")
            }
            assertEquals(HttpStatusCode.OK, settingsResp.status)
            val updated = JsonInstant.decodeFromString<SharedRuntimeDto>(settingsResp.bodyAsText())
            assertTrue(updated.shellCompatibilityMode)
            assertEquals("CHINA", updated.mirror)

            val cleanResp = post("/api/workspace-runtimes/shared/clean-cache") {
                contentType(ContentType.Application.Json)
                setBody("""{"scope":"download_and_system_cache"}""")
            }
            assertEquals(HttpStatusCode.OK, cleanResp.status)
            assertTrue(cleanResp.bodyAsText().contains("freedBytes"))
            assertFalse(cachedTar.exists())
            assertFalse(deb.exists())
        }

        withApi(seedShared = true) { _, _, _, _ ->
            val cleanResp = post("/api/workspace-runtimes/shared/clean-cache") {
                contentType(ContentType.Application.Json)
                setBody("""{"scope":"download_cache"}""")
            }
            assertEquals(HttpStatusCode.OK, cleanResp.status)
        }
    }

    @Test
    fun `PUT workspace rejects linuxRuntimeId direct patching`() {
        val ws = WorkspaceEntity(
            id = "w1", name = "W1", root = "w1",
            shellStatus = WorkspaceShellStatus.DISABLED.name,
            linuxRuntimeId = WorkspaceRuntimeIds.SHARED,
            createdAt = 1, updatedAt = 1,
        )
        withApi(initial = listOf(ws)) { _, _, _, _ ->
            val r1 = put("/api/workspaces/w1") {
                contentType(ContentType.Application.Json)
                setBody("""{"linuxRuntimeId":null}""")
            }
            assertEquals(HttpStatusCode.BadRequest, r1.status)

            val r2 = put("/api/workspaces/w1") {
                contentType(ContentType.Application.Json)
                setBody("""{"linux_runtime_id":"shared"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, r2.status)
        }
    }

    @Test
    fun `light-ready workspace blocks LINUX writes and rootfs-file returns 404 when not shellReady`() {
        val lightWs = WorkspaceEntity(
            id = "light", name = "Light", root = "light",
            shellStatus = WorkspaceShellStatus.DISABLED.name,
            linuxRuntimeId = WorkspaceRuntimeIds.SHARED,
            createdAt = 1, updatedAt = 1,
        )
        val readyWs = WorkspaceEntity(
            id = "ready", name = "Ready", root = "ready",
            shellStatus = WorkspaceShellStatus.READY.name,
            linuxRuntimeId = null,
            createdAt = 1, updatedAt = 1,
        )
        withApi(
            initial = listOf(lightWs, readyWs),
            setupDisk = { manager, _, _ ->
                seedReadyRootfs(manager.linuxDir("ready"), "isolated-host")
            },
        ) { _, _, _, _ ->
            val wsResp = get("/api/workspaces/light")
            assertEquals(HttpStatusCode.OK, wsResp.status)
            val dto = JsonInstant.decodeFromString<WorkspaceDto>(wsResp.bodyAsText())
            assertTrue(dto.filesReady)
            assertFalse(dto.shellReady)

            val listResp = get("/api/workspaces/light/files?area=LINUX")
            assertEquals(HttpStatusCode.OK, listResp.status)
            assertTrue(JsonInstant.decodeFromString<WorkspaceFileListResponse>(listResp.bodyAsText()).entries.isEmpty())

            val mkdirResp = post("/api/workspaces/light/files/mkdir?area=LINUX") {
                contentType(ContentType.Application.Json)
                setBody("""{"path":"foo"}""")
            }
            assertEquals(HttpStatusCode.BadRequest, mkdirResp.status)

            val rfLight = get("/api/workspaces/light/rootfs-file?path=/etc/plot.png")
            assertEquals(HttpStatusCode.NotFound, rfLight.status)

            val rfReady = get("/api/workspaces/ready/rootfs-file?path=/etc/plot.png")
            assertEquals(HttpStatusCode.OK, rfReady.status)
        }
    }

    @Test
    fun `legacy POST rootfs returns 409 SHARED_RUNTIME_CONFIRM_REQUIRED when shared runtime is ready`() {
        val sharedWs = WorkspaceEntity(
            id = "s1", name = "S1", root = "s1",
            shellStatus = WorkspaceShellStatus.READY.name,
            linuxRuntimeId = WorkspaceRuntimeIds.SHARED,
            createdAt = 1, updatedAt = 1,
        )
        withApi(initial = listOf(sharedWs), seedShared = true) { _, _, _, _ ->
            val resp = post("/api/workspaces/s1/rootfs") {
                contentType(ContentType.Application.Json)
                setBody("""{"url":"https://example.com/rootfs.tar.gz"}""")
            }
            assertEquals(HttpStatusCode.Conflict, resp.status)
            val conflict = JsonInstant.decodeFromString<SharedRuntimeReplaceConflictDto>(resp.bodyAsText())
            assertEquals("SHARED_RUNTIME_CONFIRM_REQUIRED", conflict.errorCode)
            assertTrue(conflict.sharedWorkspaceIds.contains("s1"))
        }
    }

    @Test
    fun `runtime-mode preflight and switching between isolated and shared work`() {
        val isoWs = WorkspaceEntity(
            id = "iso1", name = "Iso1", root = "iso1",
            shellStatus = WorkspaceShellStatus.READY.name,
            linuxRuntimeId = null,
            createdAt = 1, updatedAt = 1,
        )
        withApi(
            initial = listOf(isoWs),
            seedShared = false,
            setupDisk = { manager, _, _ ->
                seedReadyRootfs(manager.linuxDir("iso1"), "promoted-host")
            },
        ) { _, runtimeManager, _, _ ->
            val preflightResp = post("/api/workspaces/iso1/runtime-mode-preflight") {
                contentType(ContentType.Application.Json)
                setBody("""{"mode":"promote_to_shared"}""")
            }
            assertEquals(HttpStatusCode.OK, preflightResp.status)
            val pf = JsonInstant.decodeFromString<RuntimeModePreflightDto>(preflightResp.bodyAsText())
            assertTrue(pf.allowed)

            val promoteResp = post("/api/workspaces/iso1/runtime-mode") {
                contentType(ContentType.Application.Json)
                setBody("""{"mode":"promote_to_shared","confirm":true}""")
            }
            assertEquals(HttpStatusCode.OK, promoteResp.status)
            val promoted = JsonInstant.decodeFromString<WorkspaceDto>(promoteResp.bodyAsText())
            assertEquals(WorkspaceRuntimeIds.SHARED, promoted.linuxRuntimeId)
            assertTrue(promoted.shellReady)
            assertTrue(runtimeManager.isSharedReady())

            val cloneResp = post("/api/workspaces/iso1/runtime-mode") {
                contentType(ContentType.Application.Json)
                setBody("""{"mode":"isolated_clone","confirm":true}""")
            }
            assertEquals(HttpStatusCode.OK, cloneResp.status)
            val cloned = JsonInstant.decodeFromString<WorkspaceDto>(cloneResp.bodyAsText())
            assertNull(cloned.linuxRuntimeId)
            assertTrue(cloned.shellReady)
        }
    }

    @Test
    fun `sanitizeWorkspaceHostPaths scrubs shared and shared-cli runtime paths`() {
        val raw = "Error opening /data/user/0/me.rerere.rikkihub/files/workspace_runtimes/shared/rootfs/etc/passwd and /data/user/0/me.rerere.rikkihub/files/workspace_runtimes/shared-cli/pure_chat_workspace/a.txt"
        val sanitized = sanitizeWorkspaceHostPaths(raw, "w1")
        assertFalse(sanitized.contains("/data/user/0"))
        assertFalse(sanitized.contains("workspace_runtimes"))
    }

    @Test
    fun `rootfs-preview serves text, image metadata, binary detection, safe raw download, and enforces scope`() {
        val ws = WorkspaceEntity(
            id = "wprev", name = "PreviewWs", root = "wprev",
            shellStatus = WorkspaceShellStatus.DISABLED.name,
            linuxRuntimeId = WorkspaceRuntimeIds.SHARED,
            createdAt = 1, updatedAt = 1,
        )
        withApi(
            initial = listOf(ws),
            setupDisk = { manager, _, _ ->
                val filesDir = manager.filesDir("wprev")
                File(filesDir, "第14章").mkdirs()
                File(filesDir, "第14章/场景4.md").writeText("# 场景4\n线索内容", Charsets.UTF_8)
                File(filesDir, "第14章/note:12.md").writeText("含冒号文件名", Charsets.UTF_8)
                File(filesDir, "第14章/map.png").writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
                File(filesDir, "第14章/archive.bin").writeBytes(byteArrayOf(0x00, 0x01, 0xFF.toByte()))
                File(filesDir, "secret.md").writeText("秘密", Charsets.UTF_8)
            },
        ) { _, _, _, _ ->
            // 1. Scoped UTF-8 text preview
            val textResp = get("/api/workspaces/wprev/rootfs-preview?path=/workspace/%E7%AC%AC14%E7%AB%A0/%E5%9C%BA%E6%99%AF4.md&scope=%E7%AC%AC14%E7%AB%A0")
            assertEquals(HttpStatusCode.OK, textResp.status)
            val textDto = JsonInstant.decodeFromString<WorkspaceRootfsPreviewDto>(textResp.bodyAsText())
            assertEquals("text", textDto.kind)
            assertEquals("场景4.md", textDto.fileName)
            assertEquals("# 场景4\n线索内容", textDto.text)

            // 2. Colon filename fallbackPath resolution
            val fallbackResp = get("/api/workspaces/wprev/rootfs-preview?path=/workspace/%E7%AC%AC14%E7%AB%A0/note&fallbackPath=/workspace/%E7%AC%AC14%E7%AB%A0/note:12.md")
            assertEquals(HttpStatusCode.OK, fallbackResp.status)
            val fallbackDto = JsonInstant.decodeFromString<WorkspaceRootfsPreviewDto>(fallbackResp.bodyAsText())
            assertEquals("/workspace/第14章/note:12.md", fallbackDto.guestPath)
            assertEquals("含冒号文件名", fallbackDto.text)

            // 3. Image metadata classification
            val imgResp = get("/api/workspaces/wprev/rootfs-preview?path=/workspace/%E7%AC%AC14%E7%AB%A0/map.png")
            assertEquals(HttpStatusCode.OK, imgResp.status)
            val imgDto = JsonInstant.decodeFromString<WorkspaceRootfsPreviewDto>(imgResp.bodyAsText())
            assertEquals("image", imgDto.kind)
            assertNull(imgDto.text)

            // 4. Binary file classification
            val binResp = get("/api/workspaces/wprev/rootfs-preview?path=/workspace/%E7%AC%AC14%E7%AB%A0/archive.bin")
            assertEquals(HttpStatusCode.OK, binResp.status)
            val binDto = JsonInstant.decodeFromString<WorkspaceRootfsPreviewDto>(binResp.bodyAsText())
            assertEquals("binary", binDto.kind)
            assertNull(binDto.text)

            // 5. Raw attachment download locks Content-Type & CSP
            val rawResp = get("/api/workspaces/wprev/rootfs-preview?path=/workspace/%E7%AC%AC14%E7%AB%A0/%E5%9C%BA%E6%99%AF4.md&raw=1")
            assertEquals(HttpStatusCode.OK, rawResp.status)
            assertEquals(ContentType.Application.OctetStream, rawResp.contentType())
            assertTrue(rawResp.headers["Content-Disposition"].orEmpty().startsWith("attachment;"))
            assertEquals("default-src 'none'; sandbox", rawResp.headers["Content-Security-Policy"])
            assertEquals("nosniff", rawResp.headers["X-Content-Type-Options"])

            // 6. Out-of-scope returns 403 without leaking host filesystem path
            val forbiddenResp = get("/api/workspaces/wprev/rootfs-preview?path=/workspace/secret.md&scope=%E7%AC%AC14%E7%AB%A0")
            assertEquals(HttpStatusCode.Forbidden, forbiddenResp.status)
            assertFalse(forbiddenResp.bodyAsText().contains(tmp.root.absolutePath))

            // 7. Missing file returns 404 without leaking host filesystem path
            val missingResp = get("/api/workspaces/wprev/rootfs-preview?path=/workspace/%E7%AC%AC14%E7%AB%A0/missing.md")
            assertEquals(HttpStatusCode.NotFound, missingResp.status)
            assertFalse(missingResp.bodyAsText().contains(tmp.root.absolutePath))
        }
    }
}
