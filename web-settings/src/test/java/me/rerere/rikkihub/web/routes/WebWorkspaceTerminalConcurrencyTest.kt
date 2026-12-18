package me.rerere.rikkihub.web.routes

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceGateCleanupException
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspacePendingCloses
import me.rerere.workspace.WorkspacePty
import me.rerere.workspace.WorkspaceShellStatus
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class WebWorkspaceTerminalConcurrencyTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() {
        scope.cancel()
    }

    private class FakeWebPty(
        private val failFirstAwaitClosed: Boolean = false,
    ) : WorkspacePty {
        private val exited = CompletableDeferred<Int>()
        private val closedFlag = AtomicBoolean(false)
        private val awaitClosedCalls = java.util.concurrent.atomic.AtomicInteger(0)

        override val exitCode: Int?
            get() = if (exited.isCompleted) 0 else null

        fun signalExitNow() {
            exited.complete(0)
        }

        override suspend fun write(bytes: ByteArray) = Unit
        override fun available(): Int = 0
        override fun read(buffer: ByteArray): Int = -1
        override fun resize(rows: Int, columns: Int) = Unit
        override suspend fun awaitExit(): Int = exited.await()
        override suspend fun awaitClosed(timeoutMillis: Long): Boolean {
            if (failFirstAwaitClosed && awaitClosedCalls.incrementAndGet() == 1) {
                return false
            }
            return exited.isCompleted
        }
        override fun close() {
            closedFlag.set(true)
            if (!failFirstAwaitClosed) {
                exited.complete(0)
            }
        }
    }

    private fun buildManager(
        workspaces: List<WorkspaceEntity>,
        openShellHandler: (String) -> WorkspacePty,
    ): Pair<WebWorkspaceTerminalManager, WorkspaceRepository> {
        val base = temp.newFolder("web-term-${System.nanoTime()}")
        val wsMap = ConcurrentHashMap<String, WorkspaceEntity>().apply {
            workspaces.forEach { put(it.id, it) }
        }
        val dao = object : WorkspaceDAO {
            override fun listFlow() = flowOf(wsMap.values.toList())
            override suspend fun getById(id: String) = wsMap[id]
            override suspend fun getAll() = wsMap.values.toList()
            override suspend fun insert(workspace: WorkspaceEntity) { wsMap[workspace.id] = workspace }
            override suspend fun deleteById(id: String) = 0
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
                if (wsMap.computeIfPresent(id) { _, row -> row.copy(freehand = enabled, updatedAt = updatedAt) } != null) 1 else 0
            override suspend fun setCodemodeMode(id: String, mode: String, updatedAt: Long) = 0
            override suspend fun setCodemodeApproval(id: String, approval: String, updatedAt: Long) = 0
            override suspend fun updateLinuxRuntimeId(id: String, runtimeId: String?, updatedAt: Long) = 0
            override suspend fun updateShellStatusForIds(ids: List<String>, shellStatus: String, updatedAt: Long) = 0
        }
        val baseManager = WorkspaceManager(File(base, "ws"))
        val localBackend = LocalWorkspaceBackend(baseManager, RootfsInstaller(baseManager), File(base, "tmp"), null)
        val proxyBackend = Proxy.newProxyInstance(
            WorkspaceBackend::class.java.classLoader,
            arrayOf(WorkspaceBackend::class.java),
        ) { _, method, args ->
            when (method.name) {
                "hasRootfs" -> true
                "openShell" -> openShellHandler(args!![0] as String)
                else -> method.invoke(localBackend, *(args ?: emptyArray()))
            }
        } as WorkspaceBackend
        val ds = PreferenceDataStoreFactory.create(scope = scope) { File(base, "settings.preferences_pb") }
        val settings = SettingsStore.forTesting(ds, MutationRuntime(File(base, "mut"), File(base, "res")), scope)
        val repo = WorkspaceRepository(
            dao = dao,
            manager = proxyBackend,
            settingsStore = settings,
            runtimeGate = WorkspaceRuntimeGate(joinTimeoutMillis = 2_000L),
        )
        val fakeContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getSystemService(name: String): Any? = null
        }
        return WebWorkspaceTerminalManager(fakeContext, repo) to repo
    }

    @Test
    fun `补-13 slow remote openShell in workspace A must not block createSession in workspace B`(): Unit = runBlocking {
        withTimeout(10_000L) {
            val enteredSlowOpen = CompletableDeferred<Unit>()
            val releaseSlowOpen = CountDownLatch(1)
            val wsSlow = WorkspaceEntity(
                id = "ws-slow", name = "SlowRemote", root = "ws-slow",
                shellStatus = WorkspaceShellStatus.DISABLED.name, createdAt = 1L, updatedAt = 1L, remoteEnabled = true,
            )
            val wsFast = WorkspaceEntity(
                id = "ws-fast", name = "FastLocal", root = "ws-fast",
                shellStatus = WorkspaceShellStatus.READY.name, createdAt = 1L, updatedAt = 1L, remoteEnabled = false,
            )
            val (manager, _) = buildManager(listOf(wsSlow, wsFast)) { root ->
                if (root == "ws-slow") {
                    enteredSlowOpen.complete(Unit)
                    releaseSlowOpen.await(5, TimeUnit.SECONDS)
                }
                FakeWebPty()
            }

            val slowDeferred = async(Dispatchers.IO) {
                manager.createSession("ws-slow", cols = 80, rows = 24)
            }
            enteredSlowOpen.await()

            try {
                // Workspace B must open its terminal promptly without waiting for ws-slow's SSH/SFTP I/O.
                val fastSession = withTimeout(500L) {
                    manager.createSession("ws-fast", cols = 80, rows = 24)
                }
                assertTrue(fastSession.workspaceId == "ws-fast")
                manager.close(fastSession.id)
            } finally {
                releaseSlowOpen.countDown()
                val slow = slowDeferred.await()
                manager.close(slow.id)
            }
        }
    }

    @Test
    fun `补-12 timed-out closeWorkspaceAndAwait must still drain pendingCloses once PTY exits`(): Unit = runBlocking {
        withTimeout(10_000L) {
            val ws = WorkspaceEntity(
                id = "ws-1", name = "Local", root = "ws-1",
                shellStatus = WorkspaceShellStatus.READY.name, createdAt = 1L, updatedAt = 1L, remoteEnabled = false,
            )
            val slowPty = FakeWebPty(failFirstAwaitClosed = true)
            val (manager, _) = buildManager(listOf(ws)) { slowPty }
            manager.createSession("ws-1", cols = 80, rows = 24)

            try {
                manager.closeWorkspaceAndAwait("ws-1")
                fail("Expected WorkspaceGateCleanupException when awaitClosed times out")
            } catch (_: WorkspaceGateCleanupException) {
                // expected
            }

            // Now the process actually exits shortly after timeout.
            slowPty.signalExitNow()
            delay(150L)

            val pendingField = WebWorkspaceTerminalManager::class.java.getDeclaredField("pendingCloses")
                .apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val pendingCloses = pendingField.get(manager) as WorkspacePendingCloses<*>
            assertTrue(
                "pendingCloses leaked exited session forever after closeWorkspaceAndAwait timeout",
                pendingCloses.isEmpty(),
            )
        }
    }
}
