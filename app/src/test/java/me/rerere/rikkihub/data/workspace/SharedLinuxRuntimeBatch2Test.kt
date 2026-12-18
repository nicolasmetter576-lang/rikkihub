package me.rerere.rikkihub.data.workspace

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.common.prompt.PromptRegistry
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.StrReplaceEditorArgs
import me.rerere.rikkihub.data.ai.tools.StrReplaceEditorCommand
import me.rerere.rikkihub.data.ai.tools.buildWorkspaceTools
import me.rerere.rikkihub.data.ai.tools.createWorkspaceToolSnapshot
import me.rerere.rikkihub.data.ai.tools.declaredWorkspaceToolIds
import me.rerere.rikkihub.data.ai.tools.executeStrReplaceEditor
import me.rerere.rikkihub.data.ai.tools.hasToolBackend
import me.rerere.rikkihub.data.ai.tools.maybeTruncateEditor
import me.rerere.rikkihub.data.ai.tools.oversizedFileReadMessage
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class SharedLinuxRuntimeBatch2Test {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class MemoryDao(initial: List<WorkspaceEntity>) : WorkspaceDAO {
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

    @Test
    fun disabledWorkspaceSupportsHostFileToolsAndBlocksReservedAndSystemPaths() = runBlocking {
        val baseDir = tempFolder.newFolder("ws-base")
        val wsManager = WorkspaceManager(baseDir)
        val ws = WorkspaceEntity(
            id = "ws-light",
            name = "Light",
            root = "light",
            shellStatus = WorkspaceShellStatus.DISABLED.name,
            createdAt = 1L,
            updatedAt = 1L,
            linuxRuntimeId = WorkspaceRuntimeIds.SHARED,
        )
        wsManager.ensureWorkspace(ws.root)
        val dao = MemoryDao(listOf(ws))
        val repo = WorkspaceRepository(
            dao = dao,
            manager = LocalWorkspaceBackend(wsManager, RootfsInstaller(wsManager), File("/tmp"), null),
            settingsStore = detachedSettingsStore(),
            runtimeGate = WorkspaceRuntimeGate(),
        )

        val tools = buildWorkspaceTools(
            workspace = ws,
            workspaceRepository = repo,
            loadWorkspace = { dao.getById(it) },
        )
        val names = tools.map { it.name }.toSet()
        assertTrue(BuiltinToolIds.WORKSPACE_READ_FILE in names)
        assertTrue(BuiltinToolIds.WORKSPACE_WRITE_FILE in names)
        assertTrue(BuiltinToolIds.WORKSPACE_EDIT_FILE in names)
        assertFalse(BuiltinToolIds.WORKSPACE_SHELL in names)

        // Write with overwrite=false creating missing parent directories succeeds without Linux
        val writeTool = tools.first { it.name == BuiltinToolIds.WORKSPACE_WRITE_FILE }
        writeTool.execute(buildJsonObject {
            put("path", "/workspace/deep/sub/hello.txt")
            put("text", "hello world")
            put("overwrite", false)
        })
        assertEquals("hello world", File(wsManager.filesDir(ws.root), "deep/sub/hello.txt").readText())

        // Edit & read succeed
        val editTool = tools.first { it.name == BuiltinToolIds.WORKSPACE_EDIT_FILE }
        editTool.execute(buildJsonObject {
            put("path", "/workspace/deep/sub/hello.txt")
            put("old_text", "world")
            put("new_text", "rikkihub")
        })
        val readTool = tools.first { it.name == BuiltinToolIds.WORKSPACE_READ_FILE }
        val readOut = readTool.execute(buildJsonObject { put("path", "/workspace/deep/sub/hello.txt") })
        assertTrue(readOut.toString().contains("hello rikkihub"))

        // System paths & reserved paths are refused
        for (badPath in listOf(
            "/etc/passwd",
            "/root/secret.txt",
            "/tmp/x.txt",
            "/run/rikkihub/open-url/x.json",
            "/run/rikkihub/ws_state/.bash_history",
            "/.rikkihub-agy/x",
        )) {
            val writeRes = runCatching {
                writeTool.execute(buildJsonObject {
                    put("path", badPath)
                    put("text", "nope")
                    put("overwrite", true)
                })
            }
            assertTrue("Expected failure writing $badPath", writeRes.isFailure)
        }

        // Dangling symlink inside /workspace must fail closed
        val escapeTarget = File(tempFolder.root, "outside-dangling.txt")
        Files.createSymbolicLink(
            File(wsManager.filesDir(ws.root), "dangling.txt").toPath(),
            escapeTarget.toPath(),
        )
        val symlinkWrite = runCatching {
            writeTool.execute(buildJsonObject {
                put("path", "/workspace/dangling.txt")
                put("text", "escaped")
                put("overwrite", true)
            })
        }
        assertTrue("Expected dangling symlink write to fail", symlinkWrite.isFailure)
        assertFalse("Host escape target must not be created", escapeTarget.exists())

        // Harness minimal str_replace_editor works without Linux and omits grep -n on truncation
        val createdMsg = executeStrReplaceEditor(
            workspaceId = ws.id,
            args = StrReplaceEditorArgs(
                command = StrReplaceEditorCommand.CREATE,
                path = "/workspace/hm/new.txt",
                fileText = "line1\nline2",
            ),
            workspaceRepository = repo,
            shellReady = false,
        )
        assertTrue(createdMsg.contains("New file created"))
        val clipped = maybeTruncateEditor("a".repeat(200), maxOutputChars = 50, shellReady = false)
        assertFalse(clipped.contains("grep -n"))
        assertTrue(clipped.contains("view_range"))
    }

    @Test
    fun brokenWorkspaceBlocksAllToolsAndOversizedMessageOmitsDisabledShell() {
        val broken = WorkspaceEntity(
            id = "w-broken",
            name = "Broken",
            root = "broken",
            shellStatus = WorkspaceShellStatus.BROKEN.name,
            createdAt = 1L,
            updatedAt = 1L,
            codemodeMode = CodemodeMode.HYBRID.id,
        )
        assertFalse(broken.filesReady)
        assertFalse(broken.shellReady)
        assertFalse(broken.hasToolBackend(BuiltinToolIds.CODEMODE))
        assertFalse(broken.hasToolBackend(BuiltinToolIds.WORKSPACE_READ_FILE))
        assertTrue(declaredWorkspaceToolIds(broken).isEmpty())

        val light = broken.copy(shellStatus = WorkspaceShellStatus.DISABLED.name)
        assertTrue(light.filesReady)
        assertFalse(light.shellReady)
        assertTrue(light.hasToolBackend(BuiltinToolIds.CODEMODE))
        assertFalse(light.hasToolBackend(BuiltinToolIds.WORKSPACE_SHELL))
        val msg = oversizedFileReadMessage(light, "/workspace/big.log", 20L * 1024 * 1024)
        assertFalse("Must not recommend unavailable workspace_shell: $msg", msg.contains("workspace_shell"))
    }

    @Test
    fun allFourBuiltinPromptPacksRenderLightReadyRemindersWithoutProotRootfsWording() {
        val data = PromptRegistry.data
        val lightNormal = WorkspaceEntity(
            id = "w-ln",
            name = "Notes",
            root = "notes",
            shellStatus = WorkspaceShellStatus.DISABLED.name,
            createdAt = 1L,
            updatedAt = 1L,
        )
        val lightHarness = lightNormal.copy(id = "w-lh", harnessMinimal = true)

        for (packId in listOf("original-en", "original-zh", "roleplay-en", "roleplay-zh")) {
            val texts = PromptTexts.of(data.builtins.getValue(packId), data, "Mika")
            for (ws in listOf(lightNormal, lightHarness)) {
                val snap = createWorkspaceToolSnapshot(
                    workspace = ws,
                    workspaceRepository = null,
                    cwd = "/workspace/sub",
                    loadWorkspace = { ws },
                    texts = texts,
                )
                val reminder = snap.capabilities.reminderPrompt.orEmpty()
                assertFalse("$packId (${ws.mode}) must not mention proot: $reminder", reminder.contains("proot", ignoreCase = true))
                assertFalse("$packId (${ws.mode}) must not mention rootfs: $reminder", reminder.contains("rootfs", ignoreCase = true))
                assertFalse("$packId (${ws.mode}) cwd_line must not mention shell commands: $reminder", reminder.contains("and shell commands"))
                assertFalse(snap.capabilities.shellReady)
                assertTrue(snap.capabilities.instructionsEligible)
            }
        }
    }
}
