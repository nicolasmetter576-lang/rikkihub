package me.rerere.rikkihub.data.ai.tools.codemode

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.CodemodeMetadata
import me.rerere.ai.ui.CodemodeNestedCallSummary
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.metadataAs
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.ToolConcurrencyDefaults
import me.rerere.rikkihub.data.ai.tools.ToolExecutionConfig
import me.rerere.rikkihub.data.ai.tools.isBuiltinParallel
import me.rerere.rikkihub.data.db.dao.WorkspaceConfigPatch
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.CodemodeApprovalPolicy
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.data.repository.workspaceConfigChangeSpec
import me.rerere.rikkihub.data.workspace.WorkspaceHandleClass
import me.rerere.rikkihub.data.workspace.WorkspaceOperationKind
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.rikkihub.web.WEB_FILE_ALLOWED_DIRS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class CodemodePhase1ATest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun workspace(
        id: String = "ws-1",
        harnessMinimal: Boolean = false,
        bookMode: Boolean = false,
        codemodeMode: String = CodemodeMode.OFF.id,
        codemodeApproval: String = CodemodeApprovalPolicy.FOLLOW_TOOLS.id,
    ) = WorkspaceEntity(
        id = id,
        name = "Test WS",
        root = id,
        createdAt = 1L,
        updatedAt = 1L,
        harnessMinimal = harnessMinimal,
        bookMode = bookMode,
        codemodeMode = codemodeMode,
        codemodeApproval = codemodeApproval,
    )

    private class InMemoryWorkspaceDAO : WorkspaceDAO {
        private val rows = LinkedHashMap<String, WorkspaceEntity>()
        private val flow = MutableStateFlow<List<WorkspaceEntity>>(emptyList())
        private val lock = Mutex()
        private fun publish() { flow.value = rows.values.toList() }
        override fun listFlow(): Flow<List<WorkspaceEntity>> = flow
        override suspend fun getById(id: String): WorkspaceEntity? = rows[id]
        override suspend fun getAll(): List<WorkspaceEntity> = rows.values.toList()
        override suspend fun insert(workspace: WorkspaceEntity) { rows[workspace.id] = workspace; publish() }
        override suspend fun updateName(id: String, name: String, updatedAt: Long) = patch(id, updatedAt) { it.copy(name = name) }
        override suspend fun updateSubagentModelId(id: String, modelId: String?, updatedAt: Long) = patch(id, updatedAt) { it.copy(subagentModelId = modelId) }
        override suspend fun updateSubagentAllowContext(id: String, allowContext: Boolean, updatedAt: Long) = patch(id, updatedAt) { it.copy(subagentAllowContext = allowContext) }
        override suspend fun updateExposeUpload(id: String, exposed: Boolean, updatedAt: Long) = patch(id, updatedAt) { it.copy(exposeUpload = exposed) }
        override suspend fun updateExposeSkills(id: String, exposed: Boolean, updatedAt: Long) = patch(id, updatedAt) { it.copy(exposeSkills = exposed) }
        override suspend fun updateExposeToolOutputs(id: String, exposed: Boolean, updatedAt: Long) = patch(id, updatedAt) { it.copy(exposeToolOutputs = exposed) }
        override suspend fun updateToolApprovalsJson(id: String, json: String, updatedAt: Long) = patch(id, updatedAt) { it.copy(toolApprovals = json) }
        override suspend fun updateToolEnablementJson(id: String, json: String, updatedAt: Long) = patch(id, updatedAt) { it.copy(toolEnablement = json) }
        override suspend fun updateSubagentPresetsJson(id: String, json: String, updatedAt: Long) = patch(id, updatedAt) { it.copy(subagentPresets = json) }
        override suspend fun updateLastAccessAt(id: String, lastAccessAt: Long?, updatedAt: Long) = patch(id, updatedAt) { it.copy(lastAccessAt = lastAccessAt) }
        override suspend fun touchUpdatedAt(id: String, updatedAt: Long) = patch(id, updatedAt) { it }
        override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long) = patch(id, updatedAt) { it.copy(shellStatus = shellStatus) }
        override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long) = patch(id, updatedAt) { it.copy(shellCompatibilityMode = enabled) }
        override suspend fun setFirstMessageFileSnapshot(id: String, enabled: Boolean, updatedAt: Long) = patch(id, updatedAt) { it.copy(firstMessageFileSnapshot = enabled) }
        override suspend fun setFirstMessageFileSnapshotDepth(id: String, depth: Int, updatedAt: Long) = patch(id, updatedAt) { it.copy(firstMessageFileSnapshotDepth = depth) }
        override suspend fun setBookMode(id: String, enabled: Boolean, updatedAt: Long) = patch(id, updatedAt) { it.copy(bookMode = enabled) }
        override suspend fun setBookPromptLanguage(id: String, language: String, updatedAt: Long) = patch(id, updatedAt) { it.copy(bookPromptLanguage = language) }
        override suspend fun setRemoteEnabled(id: String, enabled: Boolean, updatedAt: Long) = patch(id, updatedAt) { it.copy(remoteEnabled = enabled) }
        override suspend fun setHarnessMinimal(id: String, enabled: Boolean, updatedAt: Long) = patch(id, updatedAt) { it.copy(harnessMinimal = enabled) }
        override suspend fun setFreehand(id: String, enabled: Boolean, updatedAt: Long) = patch(id, updatedAt) { it.copy(freehand = enabled) }
        override suspend fun setCodemodeMode(id: String, mode: String, updatedAt: Long) = patch(id, updatedAt) { it.copy(codemodeMode = mode) }
        override suspend fun setCodemodeApproval(id: String, approval: String, updatedAt: Long) = patch(id, updatedAt) { it.copy(codemodeApproval = approval) }
        override suspend fun updateLinuxRuntimeId(id: String, runtimeId: String?, updatedAt: Long) = patch(id, updatedAt) { it.copy(linuxRuntimeId = runtimeId) }
        override suspend fun updateShellStatusForIds(ids: List<String>, shellStatus: String, updatedAt: Long) = ids.sumOf { patch(it, updatedAt) { ws -> ws.copy(shellStatus = shellStatus) } }
        override suspend fun deleteById(id: String) = if (rows.remove(id) != null) { publish(); 1 } else 0
        override suspend fun updateInTransaction(id: String, transform: suspend (WorkspaceEntity) -> WorkspaceEntity): WorkspaceEntity? =
            lock.withLock { super.updateInTransaction(id, transform) }
        private fun patch(id: String, updatedAt: Long, f: (WorkspaceEntity) -> WorkspaceEntity): Int {
            val row = rows[id] ?: return 0
            rows[id] = f(row).copy(updatedAt = updatedAt)
            publish()
            return 1
        }
    }

    @Test
    fun dao_allows3WayModeTransitions_andRejectsInvalidEnumsOrConflictingModes() = runBlocking {
        val dao = InMemoryWorkspaceDAO()
        dao.insert(workspace("w1"))

        // NORMAL -> HARNESS_MINIMAL -> BOOK -> NORMAL
        dao.updateInTransaction("w1") { it.copy(harnessMinimal = true, bookMode = false) }
        assertEquals(WorkspaceMode.HARNESS_MINIMAL, dao.getById("w1")!!.mode)

        dao.updateInTransaction("w1") { it.copy(harnessMinimal = false, bookMode = true) }
        assertEquals(WorkspaceMode.BOOK, dao.getById("w1")!!.mode)

        dao.updateInTransaction("w1") { it.copy(harnessMinimal = false, bookMode = false) }
        assertEquals(WorkspaceMode.NORMAL, dao.getById("w1")!!.mode)

        // Codemode mode + approval targeted updates
        dao.updateInTransaction("w1") {
            it.copy(codemodeMode = CodemodeMode.HYBRID.id, codemodeApproval = CodemodeApprovalPolicy.NEVER.id)
        }
        val updated = dao.getById("w1")!!
        assertEquals(CodemodeMode.HYBRID, updated.resolvedCodemodeMode)
        assertEquals(CodemodeApprovalPolicy.NEVER, updated.resolvedCodemodeApproval)

        // Reject simultaneous bookMode + harnessMinimal
        val conflictError = runCatching {
            dao.updateInTransaction("w1") { it.copy(harnessMinimal = true, bookMode = true) }
        }.exceptionOrNull()
        assertTrue("bookMode + harnessMinimal conflict must fail", conflictError is IllegalArgumentException)

        // Reject invalid enum values
        val badModeError = runCatching {
            dao.updateInTransaction("w1") { it.copy(codemodeMode = "turbo") }
        }.exceptionOrNull()
        assertTrue("invalid codemodeMode must fail", badModeError is IllegalArgumentException)

        val badApprovalError = runCatching {
            dao.updateInTransaction("w1") { it.copy(codemodeApproval = "yolo") }
        }.exceptionOrNull()
        assertTrue("invalid codemodeApproval must fail", badApprovalError is IllegalArgumentException)

        // WorkspaceConfigPatch diff detects all 3 new fields
        val diff = WorkspaceConfigPatch.diff(
            workspace(harnessMinimal = false, codemodeMode = "off", codemodeApproval = "follow_tools"),
            workspace(harnessMinimal = true, codemodeMode = "only", codemodeApproval = "always"),
        )
        assertTrue(diff.hasChanges)
        assertEquals(true, diff.harnessMinimal)
        assertEquals("only", diff.codemodeMode)
        assertEquals("always", diff.codemodeApproval)
    }

    @Test
    fun configPublication_codemodeTogglesNeverKillTerminalsOrRunningShells() {
        val off = workspace(codemodeMode = CodemodeMode.OFF.id)
        val hybrid = workspace(codemodeMode = CodemodeMode.HYBRID.id)
        val only = workspace(codemodeMode = CodemodeMode.ONLY.id)

        val offToHybrid = workspaceConfigChangeSpec(off, hybrid)
        assertNotNull(offToHybrid)
        assertEquals(emptySet<String>(), offToHybrid!!.affectedStableIds)
        assertEquals(setOf(WorkspaceHandleClass.MODEL_EXECUTION, WorkspaceHandleClass.CHILD), offToHybrid.handleClasses)
        assertTrue(offToHybrid.bumpPolicyEpoch)
        assertFalse(offToHybrid.bumpViewEpoch)

        val hybridToOnly = workspaceConfigChangeSpec(hybrid, only)
        assertNotNull(hybridToOnly)
        assertEquals(emptySet<String>(), hybridToOnly!!.affectedStableIds)
        assertEquals(setOf(WorkspaceHandleClass.MODEL_EXECUTION, WorkspaceHandleClass.CHILD), hybridToOnly.handleClasses)

        val onlyToOff = workspaceConfigChangeSpec(only, off)
        assertNotNull(onlyToOff)
        assertEquals(setOf(BuiltinToolIds.CODEMODE), onlyToOff!!.affectedStableIds)
        assertEquals(setOf(WorkspaceHandleClass.MODEL_EXECUTION, WorkspaceHandleClass.CHILD), onlyToOff.handleClasses)
        // Crucially, USER_TERMINAL, CLI_SESSION, FILE_OPERATION are NOT in handleClasses!
        val hc = onlyToOff.handleClasses!!
        assertFalse(WorkspaceHandleClass.USER_TERMINAL in hc)
        assertFalse(WorkspaceHandleClass.CLI_SESSION in hc)
        assertFalse(WorkspaceHandleClass.FILE_OPERATION in hc)

        // Structural mode switch remains structural (affectedStableIds == null)
        val normalToMinimal = workspaceConfigChangeSpec(workspace(), workspace(harnessMinimal = true))
        assertNotNull(normalToMinimal)
        assertNull(normalToMinimal!!.affectedStableIds)
    }

    @Test
    fun runtimeGate_separatesModelExecutionCliGenerationAndWriteMutex() = runBlocking {
        val gate = WorkspaceRuntimeGate()
        assertFalse(gate.hasActiveModelExecution("w1"))
        assertFalse(gate.hasActiveCliGeneration("w1"))

        val termEntered = CompletableDeferred<Unit>()
        val termRelease = CompletableDeferred<Unit>()
        val termJob = launch(Dispatchers.Default) {
            gate.withOperation(
                workspaceId = "w1",
                kind = WorkspaceOperationKind.HANDLE_CREATION,
                handleClass = WorkspaceHandleClass.USER_TERMINAL,
            ) {
                termEntered.complete(Unit)
                termRelease.await()
            }
        }
        termEntered.await()
        // Interactive user terminal must NOT trigger model-execution or CLI-generation alarms
        assertFalse(gate.hasActiveModelExecution("w1"))
        assertFalse(gate.hasActiveCliGeneration("w1"))
        termRelease.complete(Unit)
        termJob.join()

        val cliEntered = CompletableDeferred<Unit>()
        val cliRelease = CompletableDeferred<Unit>()
        val cliJob = launch(Dispatchers.Default) {
            gate.withOperation(
                workspaceId = "w1",
                kind = WorkspaceOperationKind.GENERATION,
                handleClass = WorkspaceHandleClass.CLI_SESSION,
            ) {
                cliEntered.complete(Unit)
                cliRelease.await()
            }
        }
        cliEntered.await()
        assertFalse(gate.hasActiveModelExecution("w1"))
        assertTrue(gate.hasActiveCliGeneration("w1"))
        cliRelease.complete(Unit)
        cliJob.join()
        assertFalse(gate.hasActiveCliGeneration("w1"))

        // Write mutex: reentrant inside same coroutine, non-blocking try returns null from another coroutine
        val writeHeld = CompletableDeferred<Unit>()
        val writeRelease = CompletableDeferred<Unit>()
        val writer = launch(Dispatchers.Default) {
            gate.withWorkspaceWriteAdmission("w1") {
                // Reentrant acquisition must NOT deadlock
                val nested = gate.withWorkspaceWriteAdmission("w1") { "reentrant-ok" }
                assertEquals("reentrant-ok", nested)
                writeHeld.complete(Unit)
                writeRelease.await()
            }
        }
        writeHeld.await()
        val contended = async(Dispatchers.Default) {
            gate.tryWithWorkspaceWriteAdmission("w1") { "should-not-run" }
        }.await()
        assertNull("tryWithWorkspaceWriteAdmission must fail fast while write lock is held", contended)
        writeRelease.complete(Unit)
        writer.join()
        assertEquals("now-free", gate.tryWithWorkspaceWriteAdmission("w1") { "now-free" })
    }

    @Test
    fun runLogStore_enforcesWholeNodeBudgetAndPreservesVendorMetadata() {
        val filesDir = tmp.newFolder("files")
        val bigText = "A".repeat(450_000)
        val branches = (1..4).map { idx ->
            val meta = CodemodeMetadata(
                runId = "run_$idx",
                codemodeStatus = "completed",
                calls = (1..10).map { c ->
                    CodemodeNestedCallSummary(
                        id = "c$c",
                        name = "workspace_read_file",
                        stableId = BuiltinToolIds.WORKSPACE_READ_FILE,
                        argsPreview = "path=/a/b/$c",
                        status = "ok",
                        durationMs = 12L,
                    )
                },
            )
            val existing = buildJsonObject { put("thoughtSignature", JsonPrimitive("sig_$idx")) }
            val merged = CodemodeRunLogStore.mergeCodemodeMetadataPreservingOthers(existing, meta)
            UIMessage(
                id = Uuid.random(),
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "call_$idx",
                        toolName = BuiltinToolIds.CODEMODE,
                        input = """{"code":"text('hi')"}""",
                        output = listOf(UIMessagePart.Text(bigText)),
                        metadata = merged,
                    ),
                ),
            )
        }

        // 4 * 450KB > 1.2 MiB: must externalize to codemode_runs/ (NOT tool_outputs/) and stay <= 1.2 MiB!
        val (compacted, rawJson) = CodemodeRunLogStore.enforceNodeUtf8Budget(filesDir, branches)
        assertTrue(
            "Final node UTF-8 bytes must be <= 1.2 MiB, got ${rawJson.toByteArray(Charsets.UTF_8).size}",
            rawJson.toByteArray(Charsets.UTF_8).size <= CodemodeRunLogStore.MAX_NODE_UTF8_BYTES,
        )
        val firstTool = compacted.first().parts.first() as UIMessagePart.Tool
        assertEquals("sig_1", firstTool.metadata?.get("thoughtSignature")?.jsonPrimitive?.content)
        val firstMeta = firstTool.metadataAs<CodemodeMetadata>()!!
        assertNotNull(firstMeta.overflowOutputPath)
        assertTrue(firstMeta.overflowOutputPath!!.startsWith("/${FileFolders.CODEMODE_RUNS}/"))
        assertEquals(bigText, CodemodeRunLogStore.readOverflowOutput(filesDir, firstMeta.overflowOutputPath!!))
        assertTrue(CodemodeRunLogStore.extractFileNamesFromRawJson(rawJson).contains("run_1.overflow.txt"))
    }

    @Test
    fun concurrencyAndWebPolicy_includeCodemodeConstraints() {
        assertFalse(BuiltinToolIds.CODEMODE in ToolConcurrencyDefaults.configurableIds())
        val allParallel = ToolExecutionConfig(parallelOverrides = mapOf(BuiltinToolIds.CODEMODE to true))
        assertFalse(allParallel.isBuiltinParallel(BuiltinToolIds.CODEMODE))
        assertTrue(FileFolders.CODEMODE_RUNS in WEB_FILE_ALLOWED_DIRS)
    }
}
