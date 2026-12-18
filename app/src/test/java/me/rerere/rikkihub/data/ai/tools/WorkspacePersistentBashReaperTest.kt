package me.rerere.rikkihub.data.ai.tools

import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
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
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class WorkspacePersistentBashReaperTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() {
        scope.cancel()
    }

    private class FakeBashPty(
        private val failFirstAwaitClosed: Boolean = true,
    ) : WorkspacePty {
        private val exited = CompletableDeferred<Int>()
        private val awaitCalls = AtomicInteger(0)
        private val outPipe = PipedOutputStream()
        private val inPipe = PipedInputStream(outPipe, 64 * 1024)
        private val closedFlag = AtomicBoolean(false)

        override val exitCode: Int?
            get() = if (exited.isCompleted) 0 else null

        fun signalExitNow() {
            closedFlag.set(true)
            runCatching { outPipe.close() }
            exited.complete(0)
        }

        override suspend fun write(bytes: ByteArray) {
            val text = String(bytes, Charsets.UTF_8)
            // Answer the persistent bash readiness/command sentinels cleanly.
            val readyMatch = Regex("(__DSH_PERSISTENT_BASH_READY_[^'\\s]+:)").find(text)
            if (readyMatch != null) {
                val token = readyMatch.groupValues[1]
                outPipe.write("${token}0\n".toByteArray(Charsets.UTF_8))
                outPipe.flush()
                return
            }
            val startMatch = Regex("(__DSH_PERSISTENT_BASH_START_[^'\\s\"\\n]+__)").find(text)
            val endMatch = Regex("(__DSH_PERSISTENT_BASH_END_[^'\\s\"\\n]+:)").find(text)
            if (startMatch != null && endMatch != null) {
                val resp = "${startMatch.groupValues[1]}\nok\n${endMatch.groupValues[1]}0\n"
                outPipe.write(resp.toByteArray(Charsets.UTF_8))
                outPipe.flush()
            }
        }

        override fun available(): Int = runCatching { inPipe.available() }.getOrDefault(0)
        override fun read(buffer: ByteArray): Int = runCatching { inPipe.read(buffer) }.getOrDefault(-1)
        override fun resize(rows: Int, columns: Int) = Unit
        override suspend fun awaitExit(): Int = exited.await()
        override suspend fun awaitClosed(timeoutMillis: Long): Boolean {
            if (failFirstAwaitClosed && awaitCalls.incrementAndGet() == 1) {
                return false
            }
            return exited.isCompleted
        }
        override fun close() {
            if (!failFirstAwaitClosed) {
                signalExitNow()
            }
        }
    }

    @Test
    fun `补-12 persistent bash closeWorkspaceAndAwait timeout must still drain pendingCloses once PTY exits`(): Unit = runBlocking {
        withTimeout(10_000L) {
            val base = temp.newFolder("pbash-reaper-${System.nanoTime()}")
            val ws = WorkspaceEntity(
                id = "ws-bash", name = "LocalBash", root = "ws-bash",
                shellStatus = WorkspaceShellStatus.READY.name, createdAt = 1L, updatedAt = 1L, remoteEnabled = false,
            )
            val wsMap = ConcurrentHashMap<String, WorkspaceEntity>().apply { put(ws.id, ws) }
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
            val fakePty = FakeBashPty(failFirstAwaitClosed = true)
            val baseManager = WorkspaceManager(File(base, "ws"))
            val localBackend = LocalWorkspaceBackend(baseManager, RootfsInstaller(baseManager), File(base, "tmp"), null)
            val proxyBackend = Proxy.newProxyInstance(
                WorkspaceBackend::class.java.classLoader,
                arrayOf(WorkspaceBackend::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "hasRootfs" -> true
                    "openShell" -> fakePty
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
            val mgr = WorkspacePersistentBashSessionManager(fakeContext, repo, proxyBackend)

            // Execute one command so a persistent bash session is created and registered.
            val out = mgr.execute("ws-bash", "echo hi")
            assertTrue("Expected command output 'ok', got: $out", out.contains("ok"))

            // Now closeWorkspaceAndAwait hits awaitClosed timeout on first try.
            try {
                mgr.closeWorkspaceAndAwait("ws-bash")
                fail("Expected WorkspaceGateCleanupException on awaitClosed timeout")
            } catch (_: WorkspaceGateCleanupException) {
                // expected
            }

            // Shortly afterward the underlying PTY exits.
            fakePty.signalExitNow()
            delay(200L)

            val pendingField = WorkspacePersistentBashSessionManager::class.java.getDeclaredField("pendingCloses")
                .apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            val pendingCloses = pendingField.get(mgr) as WorkspacePendingCloses<*>
            assertTrue(
                "pendingCloses leaked exited bash session forever after closeWorkspaceAndAwait timeout",
                pendingCloses.isEmpty(),
            )
        }
    }
}
