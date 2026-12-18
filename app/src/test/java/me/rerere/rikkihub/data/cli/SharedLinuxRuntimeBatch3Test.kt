package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.CliHostTarget
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeCoordinator
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeIds
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeManager
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicReference

class SharedLinuxRuntimeBatch3Test {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class MemoryDao(initial: List<WorkspaceEntity> = emptyList()) : WorkspaceDAO {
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
        override suspend fun updateShellStatusForIds(ids: List<String>, shellStatus: String, updatedAt: Long): Int = ids.sumOf { mutate(it) { cur -> cur.copy(shellStatus = shellStatus, updatedAt = updatedAt) } }
        override suspend fun deleteById(id: String): Int = if (rows.remove(id) != null) { emit(); 1 } else 0
    }

    private fun detachedSettingsStore(): SettingsStore {
        val field = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe")
        field.isAccessible = true
        val unsafe = field.get(null) as sun.misc.Unsafe
        return unsafe.allocateInstance(SettingsStore::class.java) as SettingsStore
    }

    private fun makeUsableRootfs(dir: File, withAgy: Boolean = false) {
        File(dir, "bin").mkdirs()
        File(dir, "etc").mkdirs()
        File(dir, "root").mkdirs()
        File(dir, "bin/sh").apply { writeText("#!/bin/sh\n"); setExecutable(true, false) }
        if (withAgy) {
            File(dir, "root/.local/bin").mkdirs()
            File(dir, "root/.local/bin/agy").apply { writeText("#!/bin/sh\n"); setExecutable(true, false) }
        }
    }

    @Test
    fun zeroWorkspaceAutoAndExplicitResolveToGlobalSharedRuntimeAndSeparateDirs() = runBlocking {
        val filesRoot = tempFolder.newFolder("files")
        val cacheDir = tempFolder.newFolder("cache")
        val sharedLinuxDir = File(File(filesRoot, "workspace_runtimes"), "shared")
        val wsManager = WorkspaceManager(
            baseDir = File(filesRoot, "workspaces"),
            sharedLinuxDirProvider = { sharedLinuxDir },
        )
        val installer = RootfsInstaller(wsManager)
        val backend = LocalWorkspaceBackend(wsManager, installer, File("/tmp"), null)
        val dao = MemoryDao() // ZERO workspaces!
        val gate = WorkspaceRuntimeGate()
        val coord = WorkspaceRuntimeCoordinator()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val rtManager = WorkspaceRuntimeManager(
            filesRoot = filesRoot,
            cacheDir = cacheDir,
            workspaceManager = wsManager,
            installer = installer,
            dao = dao,
            runtimeGate = gate,
            coordinator = coord,
            scope = scope,
        )
        val repo = WorkspaceRepository(
            dao = dao,
            manager = backend,
            settingsStore = detachedSettingsStore(),
            runtimeGate = gate,
            runtimeCoordinator = coord,
            runtimeManagerProvider = { rtManager },
            localWorkspaceManager = wsManager,
        )

        // Before shared runtime is installed: auto & explicit both resolve to null
        assertNull(repo.resolveSharedCliTarget(Settings.SHARED_CLI_WORKSPACE_AUTO))
        assertNull(repo.resolveSharedCliTarget(WorkspaceRuntimeIds.SHARED_CLI_HOST_ID))

        // Install shared rootfs without agy: explicit works, auto requires agy
        makeUsableRootfs(sharedLinuxDir, withAgy = false)
        assertEquals(CliHostTarget.SharedRuntime, repo.resolveSharedCliTarget(WorkspaceRuntimeIds.SHARED_CLI_HOST_ID))
        assertNull(repo.resolveSharedCliTarget(Settings.SHARED_CLI_WORKSPACE_AUTO))

        // Install agy in shared rootfs: auto resolves to SharedRuntime with 0 workspaces
        makeUsableRootfs(sharedLinuxDir, withAgy = true)
        assertEquals(CliHostTarget.SharedRuntime, repo.resolveSharedCliTarget(Settings.SHARED_CLI_WORKSPACE_AUTO))
        assertEquals(WorkspaceRuntimeIds.SHARED_CLI_HOST_ID, repo.resolveSharedCliWorkspaceId(Settings.SHARED_CLI_WORKSPACE_AUTO))
        assertTrue(repo.rootfsReady(WorkspaceRuntimeIds.SHARED_CLI_HOST_ID))
        assertTrue(repo.hasInstalledAgy(WorkspaceRuntimeIds.SHARED_CLI_HOST_ID))
        assertNotNull(repo.localWorkspaceDir(WorkspaceRuntimeIds.SHARED_CLI_HOST_ID))
        assertNull(repo.localFilesDir(WorkspaceRuntimeIds.SHARED_CLI_HOST_ID))

        // Prompt temp file roundtrip inside shared-cli/tmp/guest-tmp
        repo.writeRootfsText(WorkspaceRuntimeIds.SHARED_CLI_HOST_ID, "/tmp/prompt.md", "hello", overwrite = true)
        val hostTemp = repo.resolveRootfsFile(WorkspaceRuntimeIds.SHARED_CLI_HOST_ID, "/tmp/prompt.md")
        assertNotNull(hostTemp)
        assertEquals("hello", hostTemp!!.readText())
        assertTrue(repo.deleteRootfsFile(WorkspaceRuntimeIds.SHARED_CLI_HOST_ID, "/tmp/prompt.md"))
        assertFalse(hostTemp.exists())

        // Preparing pure_chat_workspace never wipes admin_workspace or agy_guard config
        rtManager.ensureSharedCliDirs()
        val adminNote = File(rtManager.adminWorkspaceDir, "keep.txt").apply { writeText("admin") }
        val pureJunk = File(rtManager.pureChatWorkspaceDir, "junk.txt").apply { writeText("junk") }
        rtManager.preparePureChatWorkspace()
        assertTrue(adminNote.exists())
        assertFalse(pureJunk.exists())
    }

    @Test
    fun sharedRuntimeAgyGuardBlocksCrossSessionBrainLogsAndCredsWithDynamicSessionId() {
        val activeSession = AtomicReference<String?>(null)
        val ctx = AgyGuardEvalContext(
            workspaceId = "ws-shared-1",
            hostFilesDir = tempFolder.newFolder("ws1-files"),
            usesSharedWorkspace = false,
            isSharedRuntime = true,
            currentAcpSessionIdProvider = { activeSession.get() },
            allowedBuiltinTools = setOf("read_file", "write_file", "edit_file", "run_command"),
        )
        fun eval(tool: String, key: String, value: String): String {
            val payload = buildJsonObject {
                put("hookEventName", "PreToolUse")
                putJsonObject("toolCall") {
                    put("id", "t1")
                    put("name", tool)
                    putJsonObject("args") { put(key, value) }
                }
            }
            return AgyGuardEvaluator.evaluate(payload, ctx)["decision"]!!.jsonPrimitive.content
        }

        // Before session id is known, any /brain/ read is denied
        assertEquals("deny", eval("read_file", "Path", "/root/.gemini/antigravity/brain/sess-A/plan.md"))
        // Once active session is sess-A, own session brain is allowed while sess-B, log, and OAuth creds remain denied
        activeSession.set("sess-A")
        assertEquals("allow", eval("read_file", "Path", "/root/.gemini/antigravity/brain/sess-A/plan.md"))
        assertEquals("deny", eval("read_file", "Path", "/root/.gemini/antigravity/brain/sess-B/plan.md"))
        assertEquals("deny", eval("read_file", "Path", "~/.gemini/antigravity/brain/sess-B/plan.md"))
        assertEquals("deny", eval("list_dir", "DirectoryPath", "\$HOME/.gemini/antigravity/brain"))
        assertEquals("deny", eval("grep_search", "SearchDirectory", "/root/.gemini/antigravity/log"))
        assertEquals("deny", eval("read_file", "Path", "/root/.gemini/oauth_creds.json"))
        assertEquals("deny", eval("run_command", "CommandLine", "cat ~/.gemini/antigravity/brain/sess-B/plan.md"))
    }

    @Test
    fun pureChatStandaloneSelfTestExpectsIronCurtainDenies() = runBlocking {
        val pureChatCtx = AgyGuardEvalContext(
            workspaceId = WorkspaceRuntimeIds.SHARED_CLI_HOST_ID,
            hostFilesDir = null,
            usesSharedWorkspace = true,
            isSharedRuntime = true,
            allowedBuiltinTools = emptySet(),
            allowedMcpToolNames = setOf("search_web"),
        )
        val report = AgyGuardEvaluator.runSelfTest(pureChatCtx)
        assertEquals("All pure-chat selftest items must pass: ${report.items}", report.total, report.passed)
        assertTrue(report.items.any { it.id == "shared_runtime_cross_brain_deny" && it.passed })
        assertTrue(report.items.any { it.id == "normal_read" && it.expected == "deny" && it.passed })
    }
}
