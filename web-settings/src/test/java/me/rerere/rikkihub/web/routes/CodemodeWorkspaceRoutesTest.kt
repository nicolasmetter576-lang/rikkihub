package me.rerere.rikkihub.web.routes

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.ktor.client.HttpClient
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import me.rerere.rikkihub.data.ai.tools.WorkspacePersistentBashSessionManager
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.CodemodeApprovalPolicy
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceHandleClass
import me.rerere.rikkihub.data.workspace.WorkspaceOperationKind
import me.rerere.rikkihub.service.ContextUsageBreakdown
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.dto.WorkspaceDto
import me.rerere.rikkihub.web.dto.WorkspaceModeChangeConflictDto
import me.rerere.rikkihub.web.dto.WorkspaceModeChangePreflightResponse
import me.rerere.rikkihub.web.installWebApiStatusPages
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class CodemodeWorkspaceRoutesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeWorkspaceDao : WorkspaceDAO {
        private val map = ConcurrentHashMap<String, WorkspaceEntity>()
        private val flow = MutableStateFlow<List<WorkspaceEntity>>(emptyList())
        private fun syncFlow() { flow.value = map.values.sortedBy { it.createdAt } }
        private fun mutate(id: String, fn: (WorkspaceEntity) -> WorkspaceEntity): Int {
            val prev = map[id] ?: return 0
            map[id] = fn(prev)
            syncFlow()
            return 1
        }

        override fun listFlow(): Flow<List<WorkspaceEntity>> = flow
        override suspend fun getById(id: String): WorkspaceEntity? = map[id]
        override suspend fun insert(workspace: WorkspaceEntity) { map[workspace.id] = workspace; syncFlow() }
        override suspend fun getAll(): List<WorkspaceEntity> = map.values.sortedBy { it.createdAt }
        override suspend fun updateInTransaction(
            id: String,
            transform: suspend (WorkspaceEntity) -> WorkspaceEntity,
        ): WorkspaceEntity? {
            val current = map[id] ?: return null
            val next = transform(current)
            map[id] = next
            syncFlow()
            return next
        }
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
        override suspend fun updateShellStatusForIds(ids: List<String>, shellStatus: String, updatedAt: Long) = ids.sumOf { mutate(it) { ws -> ws.copy(shellStatus = shellStatus, updatedAt = updatedAt) } }
        override suspend fun deleteById(id: String): Int = if (map.remove(id) != null) { syncFlow(); 1 } else 0
    }

    private inline fun <reified T : Any> unusedService(): T {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, T::class.java) as T
    }

    private fun withApi(block: suspend (HttpClient, WorkspaceRepository) -> Unit) = testApplication {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val base = tmp.root
            val manager = WorkspaceManager(base)
            val dao = FakeWorkspaceDao()
            val dataStore = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(base, "settings.preferences_pb") })
            val settings = SettingsStore.forTesting(dataStore, MutationRuntime(File(base, "mutation"), File(base, "restore.marker")), scope)
            val repository = WorkspaceRepository(dao, LocalWorkspaceBackend(manager, RootfsInstaller(manager), File("/nonexistent-native"), null), settings)
            val terminal = unusedService<WebWorkspaceTerminalManager>()
            val bash = unusedService<WorkspacePersistentBashSessionManager>()
            application {
                install(ContentNegotiation) { json(JsonInstant) }
                install(WebSockets)
                installWebApiStatusPages()
                routing { route("/api") { workspaceRoutes(repository, terminal, bash, settings) } }
            }
            block(client, repository)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `create and put support unified 3-way mode and codemode settings`() = withApi { client, _ ->
        val createResp = client.post("/api/workspaces") {
            contentType(ContentType.Application.Json)
            setBody("""{"name":"Alpha","mode":"harness_minimal","codemodeMode":"hybrid","codemodeApproval":"never"}""")
        }
        assertEquals(createResp.bodyAsText(), HttpStatusCode.Created, createResp.status)
        val created = JsonInstant.decodeFromString<WorkspaceDto>(createResp.bodyAsText())
        assertEquals(WorkspaceMode.HARNESS_MINIMAL.id, created.mode)
        assertTrue(created.harnessMinimal)
        assertFalse(created.bookMode)
        assertEquals(CodemodeMode.HYBRID.id, created.codemodeMode)
        assertEquals(CodemodeApprovalPolicy.NEVER.id, created.codemodeApproval)

        // Unlock harnessMinimal post-creation: switch harness_minimal -> book -> normal
        val toBook = client.put("/api/workspaces/${created.id}") {
            contentType(ContentType.Application.Json)
            setBody("""{"mode":"book","codemodeMode":"only","codemodeApproval":"always"}""")
        }
        assertEquals(toBook.bodyAsText(), HttpStatusCode.OK, toBook.status)
        val bookDto = JsonInstant.decodeFromString<WorkspaceDto>(toBook.bodyAsText())
        assertEquals(WorkspaceMode.BOOK.id, bookDto.mode)
        assertTrue(bookDto.bookMode)
        assertFalse(bookDto.harnessMinimal)
        assertEquals(CodemodeMode.ONLY.id, bookDto.codemodeMode)
        assertEquals(CodemodeApprovalPolicy.ALWAYS.id, bookDto.codemodeApproval)

        val invalid = client.put("/api/workspaces/${created.id}") {
            contentType(ContentType.Application.Json)
            setBody("""{"codemodeMode":"bogus"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, invalid.status)
    }

    @Test
    fun `preflight ignores user terminal and put admission rechecks active model execution`() = withApi { client, repo ->
        val created = repo.create(name = "Live", mode = WorkspaceMode.NORMAL, codemodeMode = CodemodeMode.HYBRID)

        // 1. Idle -> 0 confirmation
        val idleResp = client.post("/api/workspaces/${created.id}/mode-change-preflight") {
            contentType(ContentType.Application.Json)
            setBody("""{"mode":"book"}""")
        }
        assertEquals(HttpStatusCode.OK, idleResp.status)
        val idle = JsonInstant.decodeFromString<WorkspaceModeChangePreflightResponse>(idleResp.bodyAsText())
        assertFalse(idle.requiresConfirmation)
        assertTrue(idle.reasons.isEmpty())

        // 2. Active USER_TERMINAL -> NEVER triggers confirmation
        val termStarted = CompletableDeferred<Unit>()
        val termRelease = CompletableDeferred<Unit>()
        val termJob = CoroutineScope(Dispatchers.IO).launch {
            repo.runtimeGate.withOperation(
                created.id,
                kind = WorkspaceOperationKind.HANDLE_CREATION,
                handleClass = WorkspaceHandleClass.USER_TERMINAL,
            ) {
                termStarted.complete(Unit)
                termRelease.await()
            }
        }
        termStarted.await()
        try {
            val withTerm = JsonInstant.decodeFromString<WorkspaceModeChangePreflightResponse>(
                client.post("/api/workspaces/${created.id}/mode-change-preflight") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"mode":"harness_minimal"}""")
                }.bodyAsText()
            )
            assertFalse("User terminal must never trigger confirmation", withTerm.requiresConfirmation)
        } finally {
            termRelease.complete(Unit)
            termJob.join()
        }

        // 3. Active MODEL_EXECUTION -> turning codemode to ONLY is 0 confirmation, turning OFF requires confirmation & unconfirmed PUT gets 409
        val modelStarted = CompletableDeferred<Unit>()
        val modelRelease = CompletableDeferred<Unit>()
        val modelJob = CoroutineScope(Dispatchers.IO).launch {
            repo.runtimeGate.withOperation(
                created.id,
                kind = WorkspaceOperationKind.TOOL,
                handleClass = WorkspaceHandleClass.MODEL_EXECUTION,
            ) {
                modelStarted.complete(Unit)
                modelRelease.await()
            }
        }
        modelStarted.await()
        try {
            val toOnly = JsonInstant.decodeFromString<WorkspaceModeChangePreflightResponse>(
                client.post("/api/workspaces/${created.id}/mode-change-preflight") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"codemodeMode":"only"}""")
                }.bodyAsText()
            )
            assertFalse("Enabling/switching to ONLY should not require confirmation", toOnly.requiresConfirmation)

            val toOff = JsonInstant.decodeFromString<WorkspaceModeChangePreflightResponse>(
                client.post("/api/workspaces/${created.id}/mode-change-preflight") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"codemodeMode":"off"}""")
                }.bodyAsText()
            )
            assertTrue(toOff.requiresConfirmation)
            assertTrue(toOff.hasActiveModelExecution)

            val unconfirmedPut = client.put("/api/workspaces/${created.id}") {
                contentType(ContentType.Application.Json)
                setBody("""{"codemodeMode":"off","confirmModeChange":false}""")
            }
            assertEquals(HttpStatusCode.Conflict, unconfirmedPut.status)
            val conflict = JsonInstant.decodeFromString<WorkspaceModeChangeConflictDto>(unconfirmedPut.bodyAsText())
            assertEquals("MODE_CHANGE_CONFIRMATION_REQUIRED", conflict.errorCode)
            assertTrue(conflict.preflight.hasActiveModelExecution)
            // Workspace was NOT mutated
            assertEquals(CodemodeMode.HYBRID.id, repo.getById(created.id)?.codemodeMode)
        } finally {
            modelRelease.complete(Unit)
            modelJob.join()
        }
    }

    @Test
    fun `context usage breakdown dto maps codemode managed and deferred counts`() {
        val dto = ContextUsageBreakdown(
            totalTokens = 1000,
            totalExact = false,
            reportedContextTokens = null,
            estimatedTotalTokens = 1000,
            contextLength = 32000,
            inputBudgetTokens = 28000,
            systemPromptTokens = 200,
            memoryTokens = 0,
            lorebookAndTavernTokens = 0,
            toolsLocalTokens = 100,
            toolsMcpTokens = 50,
            toolsSkillsTokens = 0,
            toolsWorkspaceTokens = 300,
            historyCheckpointTokens = 0,
            historyMessagesTokens = 350,
            attachmentsTokens = 0,
            draftTokens = 0,
            toolsLocalCount = 1,
            toolsMcpCount = 1,
            toolsSkillsCount = 0,
            toolsWorkspaceCount = 1,
            historyMessageCount = 2,
            hasActiveCheckpoint = false,
            attachmentCount = 0,
            activeLorebookCount = 0,
            memoryFileCount = 0,
            codemodeManagedToolCount = 12,
            codemodeDeferredMcpCount = 4,
        ).toDto()
        assertEquals(12, dto.codemodeManagedToolCount)
        assertEquals(4, dto.codemodeDeferredMcpCount)
    }
}
