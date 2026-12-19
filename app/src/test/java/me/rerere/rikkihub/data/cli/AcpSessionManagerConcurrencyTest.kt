package me.rerere.rikkihub.data.cli

import android.content.ComponentCallbacks
import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.AppScope
import me.rerere.ai.provider.ProviderSetting.AntigravityCli
import kotlinx.coroutines.async
import kotlinx.serialization.json.JsonArray
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceBackend
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.WorkspaceSubprocess
import me.rerere.workspace.WorkspaceSubprocessRequest
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.lang.reflect.Proxy
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

class AcpSessionManagerConcurrencyTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() {
        scope.cancel()
    }

    private class FakeAcpSubprocess(
        private val onInitRequest: (() -> Unit)? = null,
        private val initGate: CompletableDeferred<Unit>? = null,
    ) : WorkspaceSubprocess {
        private val clientToAgentIn = PipedInputStream(64 * 1024)
        override val stdin: OutputStream = PipedOutputStream(clientToAgentIn)
        private val agentToClientOut = PipedOutputStream()
        override val stdout: InputStream = PipedInputStream(agentToClientOut, 64 * 1024)
        override val stderr: InputStream = ByteArrayInputStream(ByteArray(0))

        private val closedFlag = AtomicBoolean(false)
        private val exited = CompletableDeferred<Int>()

        override val exitCode: Int?
            get() = if (exited.isCompleted) 0 else null
        override val isAlive: Boolean
            get() = !closedFlag.get()
        val wasClosed: Boolean
            get() = closedFlag.get()

        init {
            thread(isDaemon = true, name = "fake-acp-subprocess") {
                try {
                    val reader = BufferedReader(InputStreamReader(clientToAgentIn, Charsets.UTF_8))
                    var channel = 0
                    while (!closedFlag.get()) {
                        val line = reader.readLine() ?: break
                        val idMatch = Regex("\"id\"\\s*:\\s*(\\d+)").find(line)
                        val id = idMatch?.groupValues?.get(1) ?: "1"
                        if (line.contains("\"initialize\"")) {
                            onInitRequest?.invoke()
                            if (initGate != null) {
                                runBlocking { initGate.await() }
                            }
                            val resp =
                                """{"jsonrpc":"2.0","id":$id,"result":{"agentInfo":{"name":"fake","version":"1.0"},"agentCapabilities":{"sessionCapabilities":{"close":{}}},"authMethods":[]}}""" + "\n"
                            agentToClientOut.write(resp.toByteArray(Charsets.UTF_8))
                            agentToClientOut.flush()
                        } else if (line.contains("\"session/new\"") || line.contains("\"session/set_config_option\"")) {
                            val model = if (line.contains("\"session/new\"")) {
                                channel++
                                "m1"
                            } else "m2"
                            val resp =
                                """{"jsonrpc":"2.0","id":$id,"result":{"sessionId":"probe-sess-$channel","configOptions":[{"id":"model","name":"Model","type":"select","category":"model","currentValue":"$model","options":[{"value":"m1","name":"Model One"},{"value":"m2","name":"Model Two"}]}]}}""" + "\n"
                            agentToClientOut.write(resp.toByteArray(Charsets.UTF_8))
                            agentToClientOut.flush()
                        } else if (line.contains("\"session/close\"")) {
                            val resp = """{"jsonrpc":"2.0","id":$id,"result":{}}""" + "\n"
                            agentToClientOut.write(resp.toByteArray(Charsets.UTF_8))
                            agentToClientOut.flush()
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    closedFlag.set(true)
                    runCatching { agentToClientOut.close() }
                    exited.complete(0)
                }
            }
        }

        override fun close() {
            if (closedFlag.compareAndSet(false, true)) {
                runCatching { stdin.close() }
                runCatching { clientToAgentIn.close() }
                runCatching { agentToClientOut.close() }
                exited.complete(0)
            }
        }

        override suspend fun awaitExit(): Int = exited.await()

        override suspend fun awaitClosed(timeoutMillis: Long): Boolean {
            return exited.isCompleted || kotlinx.coroutines.withTimeoutOrNull(timeoutMillis) {
                exited.await()
                true
            } == true
        }
    }

    private fun buildFixture(
        onRequest: (WorkspaceSubprocessRequest) -> Unit = {},
        onSettings: (SettingsStore, Context) -> Unit = { _, _ -> },
        subprocessFactory: () -> FakeAcpSubprocess,
    ): Triple<AcpSessionManager, WorkspaceRepository, CopyOnWriteArrayList<FakeAcpSubprocess>> {
        val base = temp.newFolder("acp-mgr-${System.nanoTime()}")
        val wsRow = WorkspaceEntity(
            id = "ws-local",
            name = "Local",
            root = "ws-local",
            shellStatus = WorkspaceShellStatus.READY.name,
            createdAt = 1L,
            updatedAt = 1L,
            remoteEnabled = false,
        )
        val wsMap = ConcurrentHashMap<String, WorkspaceEntity>().apply { put(wsRow.id, wsRow) }
        val wsDao = object : WorkspaceDAO {
            override fun listFlow() = flowOf(wsMap.values.toList())
            override suspend fun getById(id: String) = wsMap[id]
            override suspend fun insert(workspace: WorkspaceEntity) { wsMap[workspace.id] = workspace }
            override suspend fun getAll() = wsMap.values.toList()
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
            override suspend fun deleteById(id: String) = 0
        }
        val spawned = CopyOnWriteArrayList<FakeAcpSubprocess>()
        val baseManager = WorkspaceManager(File(base, "ws-base"))
        val localBackend = LocalWorkspaceBackend(baseManager, RootfsInstaller(baseManager), File(base, "tmp"), null)
        val proxyBackend = Proxy.newProxyInstance(
            WorkspaceBackend::class.java.classLoader,
            arrayOf(WorkspaceBackend::class.java),
        ) { _, method, args ->
            when (method.name) {
                "openSubprocess" -> {
                    onRequest(args!![1] as WorkspaceSubprocessRequest)
                    subprocessFactory().also { spawned += it }
                }
                else -> method.invoke(localBackend, *(args ?: emptyArray()))
            }
        } as WorkspaceBackend

        val dataStore = PreferenceDataStoreFactory.create(scope = scope) {
            File(base, "settings.preferences_pb")
        }
        val settings = SettingsStore.forTesting(
            dataStore,
            MutationRuntime(File(base, "mut"), File(base, "res")),
            scope,
        )
        val repository = WorkspaceRepository(
            dao = wsDao,
            manager = proxyBackend,
            settingsStore = settings,
            runtimeGate = WorkspaceRuntimeGate(joinTimeoutMillis = 2_000L),
        )
        val cacheDir = File(base, "cache").apply { mkdirs() }
        val fakeContext = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getCacheDir(): File = cacheDir
            override fun getNoBackupFilesDir(): File = File(base, "no-backup")
            override fun registerComponentCallbacks(callback: ComponentCallbacks?) = Unit
            override fun getSystemService(name: String): Any? = null
        }
        onSettings(settings, fakeContext)
        val catalogStore = CliCatalogStore(File(base, CliCatalogStore.FILE_NAME))
        val acpManager = AcpSessionManager(
            context = fakeContext,
            workspaceRepository = repository,
            history = CliHistory(File(base, "antihistory")),
            catalogStore = catalogStore,
        )
        return Triple(acpManager, repository, spawned)
    }

    @Test
    fun testAntigravityCliProbeReusesChannelsWhileSensitiveAndRefreshedProcessesAreIsolated() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val proceed = CompletableDeferred<Unit>()
        lateinit var store: SettingsStore
        lateinit var context: Context
        val (manager, repository, processes) = buildFixture(onSettings = { settings, ctx ->
            store = settings
            context = ctx
        }) { FakeAcpSubprocess({ entered.complete(Unit) }, proceed) }
        val root = checkNotNull(repository.localLinuxDir("ws-local"))
        val binary = File(root, "usr/bin/agy").apply { parentFile.mkdirs(); writeText("stub") }
        store.settingsSnapshot()
        store.update { current -> current.copy(providers = current.providers.map {
            if (it is AntigravityCli) it.copy(hostId = "ws-local") else it
        }) }
        val app = AppScope()
        try {
            withTimeout(15_000L) {
                val runtime = AntigravityCliRuntime(context, store, repository, manager, app)
                val probe = async(Dispatchers.IO) { runtime.ensureCatalogIfNeeded() }
                entered.await()
                assertTrue(runtime.refreshing.value)
                assertEquals(null, store.settingsSnapshot().cliProvider().refreshError)
                proceed.complete(Unit)
                val provider = probe.await()
                assertFalse(runtime.refreshing.value)
                assertTrue(provider.models.isNotEmpty())
                val agent = runtime.requireCurrent(provider)
                val model = provider.models.first()
                val oldCatalog = provider.copy(catalog = provider.catalog + (model.modelId to
                    me.rerere.ai.provider.CliModelInfo(efforts = listOf(me.rerere.ai.provider.CliEffortOption("retired", "旧档")))))
                val failed = runCatching {
                    AntigravityCliProvider(runtime).generateText(oldCatalog, listOf(me.rerere.ai.ui.UIMessage.user("测试")),
                        me.rerere.ai.provider.TextGenerationParams(model, cliEffort = "retired"))
                }.exceptionOrNull()
                assertEquals("思考档位已下架，请改用此型号默认档", failed?.message)
                suspend fun turn(sensitive: Boolean) = runtime.process(provider, agent, sensitive) { session, _, _ ->
                    open(null, JsonArray(emptyList()))
                    session
                }
                val a = turn(false)
                val b = turn(false)
                assertTrue(a === b)
                val ready = CompletableDeferred<String>()
                val other = CompletableDeferred<Unit>()
                val first = async(Dispatchers.IO) {
                    runtime.process(provider, agent) { _, _, _ ->
                        ready.complete(open(null, JsonArray(emptyList())).sessionId)
                        other.await()
                    }
                }
                val one = ready.await()
                val two = runtime.process(provider, agent) { _, _, _ -> open(null, JsonArray(emptyList())).sessionId }
                assertFalse(one == two)
                other.complete(Unit)
                first.await()
                assertEquals(1, processes.size)
                assertFalse(a === turn(true))
                assertTrue(processes[1].wasClosed)
                assertFalse(processes[0].wasClosed)
                assertEquals(1, File(context.noBackupFilesDir, "antigravity-provider").listFiles()!!.size)
                val latest = runtime.refresh()
                assertTrue(processes[0].wasClosed)
                assertFalse(latest.sourceRevision == provider.sourceRevision)
                assertTrue(runCatching { turn(false) }.exceptionOrNull() is CliSourceException)
                assertTrue(binary.delete())
                assertTrue(runCatching { runtime.refresh() }.exceptionOrNull() is CliSourceException)
                assertEquals("尚未安装 Antigravity CLI", store.settingsSnapshot().cliProvider().refreshError)
                assertFalse(runtime.refreshing.value)
                while (!processes.last().wasClosed) delay(10)
            }
        } finally {
            proceed.complete(Unit)
            app.cancel()
        }
    }

    private fun testLaunch(conversationId: Uuid) = CliLaunch(
        conversationId = conversationId,
        agent = CliAgent(
            id = "test-cli",
            name = "Test CLI",
            executable = "test-cli",
            args = listOf("--prompt-file", CliAgent.PROMPT_FILE_PLACEHOLDER),
            envVars = emptyList(),
            loginCommand = "",
            installCommand = "",
        ),
        workspaceId = "ws-local",
        filesScope = null,
        cwd = "/workspace",
        promptFileText = "system prompt",
    )

    @Test
    fun probingAnotherWorkspaceKeepsTheIdleAgyChannelAndUsesOnlyItsOwnCatalog() = runBlocking {
        withTimeout(10_000L) {
            val (manager, _, spawned) = buildFixture { FakeAcpSubprocess() }
            val id = Uuid.random()
            val agent = CliAgent.BUILT_IN.single { it.id == CliAgent.AGY }
            val channel = manager.withAgent(testLaunch(id).copy(agent = agent, promptFileText = null)) { live ->
                live.session.open(null, "/workspace", null).channel.also(live::useMainChannel)
            }
            try {
                val here = manager.probeCatalog("ws-local", agent)
                val missing = runCatching { manager.probeCatalog("ws-other", agent) }.exceptionOrNull()
                assertTrue("A different host cannot borrow this channel's catalogue", missing is CliBusyException)
                val other = AcpRuntimeInfo(models = listOf(AcpChoice("other-model", "Other")))
                manager.recordRuntimeCatalog(agent.id, "ws-other", other)
                assertEquals(other, manager.probeCatalog("ws-other", agent))
                assertEquals(here, manager.probeCatalog("ws-local", agent))
                manager.withCurrentChannel(id, channel.sessionId) { assertTrue(it === channel) }
                assertEquals(1, spawned.size)
                assertFalse(spawned.single().wasClosed)
            } finally {
                manager.closeConversation(id)
            }
        }
    }

    @Test
    fun anUnopenedRevisionCanOnlyBeRetiredAfterItsLeaseEndsAndItsIdMatches() = runBlocking {
        withTimeout(10_000L) {
            val (manager, _, spawned) = buildFixture { FakeAcpSubprocess() }
            val id = Uuid.random()
            val launch = testLaunch(id).copy(agent = CliAgent.BUILT_IN.single { it.id == CliAgent.AGY },
                promptFileText = null, agyRevisionSession = "sealed")
            try {
                manager.withAgent(launch) {
                    assertTrue(runCatching { manager.retireForRevision(id, "sealed") }.exceptionOrNull() is IllegalStateException)
                }
                assertTrue(runCatching { manager.retireForRevision(id, "other") }.exceptionOrNull() is IllegalStateException)
                assertFalse(spawned.single().wasClosed)
                manager.retireForRevision(id, "sealed")
                assertTrue(spawned.single().wasClosed)
                assertTrue(manager.liveSession(id) == null)
            } finally {
                manager.closeConversation(id)
            }
        }
    }

    @Test
    fun currentChannelLeaseNeverStartsOrReplacesTheProcess() = runBlocking {
        withTimeout(10_000L) {
            val (manager, _, spawned) = buildFixture { FakeAcpSubprocess() }
            val id = Uuid.random()
            suspend fun errorFor(sid: String) =
                runCatching { manager.withCurrentChannel(id, sid) { Unit } }.exceptionOrNull()
            assertTrue(errorFor("missing") is AcpClosedException)
            assertEquals(0, spawned.size)
            val opened = manager.withAgent(testLaunch(id)) { live ->
                live.session.open(null, "/workspace", null).channel.also(live::useMainChannel)
            }
            try {
                assertTrue(errorFor("another") is AcpClosedException)
                manager.withCurrentChannel(id, opened.sessionId) {
                    assertTrue(it === opened)
                    assertTrue(manager.isRunning(id))
                    assertTrue(errorFor(opened.sessionId) is CliBusyException)
                }
                assertFalse(manager.isRunning(id))
                opened.close()
                assertTrue(errorFor(opened.sessionId) is AcpClosedException)
                assertEquals(1, spawned.size)
            } finally {
                manager.closeConversation(id)
            }
        }
    }

    @Test
    fun `every agent process gets its conversation's history and skills folders bound`(): Unit = runBlocking {
        withTimeout(10_000L) {
            val requests = CopyOnWriteArrayList<WorkspaceSubprocessRequest>()
            val (manager, _, _) = buildFixture(onRequest = { requests += it }) { FakeAcpSubprocess() }
            val conversation = Uuid.random()
            manager.withAgent(testLaunch(conversation)) { Unit }
            val binds = requests.single().extraBinds.associateBy { it.target }
            assertEquals(setOf(CliHistory.GUEST_DIR, CliSkills.GUEST_DIR), binds.keys)
            assertEquals(manager.history.filesDir(conversation.toString()).canonicalFile, binds.getValue(CliHistory.GUEST_DIR).source)
            assertEquals(manager.history.skillsMountSource(conversation), binds.getValue(CliSkills.GUEST_DIR).source)
            for (bind in binds.values) {
                assertTrue(bind.required)
                // Created empty before anything is written, so the bind is never skipped
                assertTrue(bind.source.isDirectory)
            }
            manager.closeConversation(conversation)
        }
    }

    @Test
    fun `补-8 cancelling withAgent while waiting for registration lock must clean starting and retire subprocess`(): Unit = runBlocking {
        withTimeout(10_000L) {
            val initStarted = CompletableDeferred<Unit>()
            val allowInitFinish = CompletableDeferred<Unit>()
            var callIndex = 0
            val (manager, _, spawned) = buildFixture {
                callIndex++
                if (callIndex == 1) {
                    FakeAcpSubprocess(
                        onInitRequest = { initStarted.complete(Unit) },
                        initGate = allowInitFinish,
                    )
                } else {
                    FakeAcpSubprocess()
                }
            }

            val convA = Uuid.random()
            val convB = Uuid.random()
            val jobA = launch(Dispatchers.Default) {
                manager.withAgent(testLaunch(convA)) {
                    Unit
                }
            }

            // Wait until convA is inside start() -> initialize().
            initStarted.await()

            // Hold manager's internal mutex so convA suspends at the post-start registration lock.
            val mutexField = AcpSessionManager::class.java.getDeclaredField("mutex").apply { isAccessible = true }
            val mutex = mutexField.get(manager) as Mutex
            mutex.lock()
            try {
                allowInitFinish.complete(Unit)
                // Give convA a moment to finish initialize() and suspend on mutex.withLock.
                delay(150L)
                // Cancel convA while it is waiting to register the already-started process.
                jobA.cancel(CancellationException("turn cancelled while registering"))
                delay(100L)
            } finally {
                mutex.unlock()
            }
            jobA.join()

            // First subprocess must have been retired (closed), not leaked.
            val firstProcess = spawned.first()
            assertTrue("Leaked subprocess was not closed after cancellation", firstProcess.wasClosed)

            // Another conversation must NOT hit permanent CliBusyException.
            val resultB = manager.withAgent(testLaunch(convB)) { live ->
                live.launch.conversationId
            }
            assertTrue("Another conversation should acquire CLI agent cleanly", resultB == convB)
            manager.closeConversation(convB)
        }
    }

    @Test
    fun `补-11 returning to foreground cancels background timeout and switches to foreground idle timeout`(): Unit = runBlocking {
        withTimeout(10_000L) {
            val base = temp.newFolder("acp-fg-${System.nanoTime()}")
            val wsRow = WorkspaceEntity(
                id = "ws-local",
                name = "Local",
                root = "ws-local",
                shellStatus = WorkspaceShellStatus.READY.name,
                createdAt = 1L,
                updatedAt = 1L,
                remoteEnabled = false,
            )
            val wsMap = ConcurrentHashMap<String, WorkspaceEntity>().apply { put(wsRow.id, wsRow) }
            val wsDao = object : WorkspaceDAO {
                override fun listFlow() = flowOf(wsMap.values.toList())
                override suspend fun getById(id: String) = wsMap[id]
                override suspend fun insert(workspace: WorkspaceEntity) { wsMap[workspace.id] = workspace }
                override suspend fun getAll() = wsMap.values.toList()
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
                override suspend fun deleteById(id: String) = 0
            }
            val spawned = CopyOnWriteArrayList<FakeAcpSubprocess>()
            val baseManager = WorkspaceManager(File(base, "ws-base"))
            val localBackend = LocalWorkspaceBackend(baseManager, RootfsInstaller(baseManager), File(base, "tmp"), null)
            val proxyBackend = Proxy.newProxyInstance(
                WorkspaceBackend::class.java.classLoader,
                arrayOf(WorkspaceBackend::class.java),
            ) { _, method, args ->
                when (method.name) {
                    "openSubprocess" -> FakeAcpSubprocess().also { spawned += it }
                    else -> method.invoke(localBackend, *(args ?: emptyArray()))
                }
            } as WorkspaceBackend
            val dataStore = PreferenceDataStoreFactory.create(scope = scope) {
                File(base, "settings.preferences_pb")
            }
            val settings = SettingsStore.forTesting(
                dataStore,
                MutationRuntime(File(base, "mut"), File(base, "res")),
                scope,
            )
            val repository = WorkspaceRepository(
                dao = wsDao,
                manager = proxyBackend,
                settingsStore = settings,
                runtimeGate = WorkspaceRuntimeGate(joinTimeoutMillis = 2_000L),
            )
            val fakeContext = object : ContextWrapper(null) {
                override fun getApplicationContext(): Context = this
                override fun registerComponentCallbacks(callback: ComponentCallbacks?) = Unit
                override fun getSystemService(name: String): Any? = null
            }

            // Use short deterministic timeouts: 120ms background vs 550ms foreground.
            val manager = AcpSessionManager(
                context = fakeContext,
                workspaceRepository = repository,
                history = CliHistory(File(base, "antihistory")),
                idleTimeoutMs = 550L,
                backgroundIdleTimeoutMs = 120L,
            )
            val conv = Uuid.random()

            // Turn finishes while in background -> 120ms background timer scheduled.
            manager.onAppBackgroundChanged(true)
            manager.withAgent(testLaunch(conv)) { Unit }

            // Return to foreground before 120ms elapses, plus simulate a late TRIM_MEMORY_UI_HIDDEN.
            delay(30L)
            manager.onAppBackgroundChanged(false)
            manager.onSystemTrimMemory(android.content.ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)

            // Past 120ms background timeout (now ~260ms): process MUST still be alive in foreground!
            delay(230L)
            assertTrue("Process was prematurely killed by stale background timer", manager.liveSession(conv) != null)
            assertFalse("Subprocess must remain alive in foreground before foreground timeout", spawned.first().wasClosed)

            // Past 550ms foreground timeout: process MUST retire cleanly.
            delay(450L)
            assertTrue("Process did not retire after foreground idle timeout", spawned.first().wasClosed)
            assertTrue("liveSession should be null after foreground idle retire", manager.liveSession(conv) == null)
        }
    }

    @Test
    fun `probeCatalog isolates workspace, skips CliHistory, caches options, cleans up, and respects busy lock`(): Unit = runBlocking {
        val requests = CopyOnWriteArrayList<WorkspaceSubprocessRequest>()
        val (manager, _, spawned) = buildFixture(onRequest = { requests += it }) { FakeAcpSubprocess() }
        val agent = testLaunch(Uuid.random()).agent

        val runtime = manager.probeCatalog("ws-local", agent)
        assertEquals(1, runtime.configOptions.size)
        assertEquals(listOf("m1", "m2"), runtime.configOptions.single().options.map { it.id })
        assertTrue("probe process must be closed after probing", spawned.single().wasClosed)
        assertTrue("probe must not publish live conversation state", manager.state.value == null)

        val req = requests.single()
        assertTrue("probe must keep isolatedEmptyWorkspace=true for mount filtering", req.isolatedEmptyWorkspace)
        assertTrue("probe must supply its own explicitWorkspaceDir", req.explicitWorkspaceDir != null)
        assertFalse("probe temp workspace dir must be deleted after exit", req.explicitWorkspaceDir!!.exists())
        assertTrue("probe must not bind CliHistory", req.extraBinds.none { it.target == CliHistory.GUEST_DIR })
        assertTrue(
            "agents with {system_prompt_file} must receive a real temp path, not empty arg",
            req.command.any { it.startsWith("/tmp/rikki-cli-prompt-") },
        )
        assertTrue(
            "CliCatalogStore must record discovered options for (agentId, hostKey)",
            manager.catalogStore!!.resolve(agent.id, "ws-local")?.configOptions?.size == 1,
        )

        // While a real turn is active, probeCatalog must reject with CliBusyException without killing the turn.
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val turnJob = launch {
            manager.withAgent(testLaunch(Uuid.random())) {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        var busyThrown = false
        try {
            manager.probeCatalog("ws-local", agent)
        } catch (_: CliBusyException) {
            busyThrown = true
        }
        assertTrue("probeCatalog must fail with CliBusyException while a turn is busy", busyThrown)
        release.complete(Unit)
        turnJob.join()
    }
}
