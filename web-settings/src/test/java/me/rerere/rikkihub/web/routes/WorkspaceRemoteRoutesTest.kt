package me.rerere.rikkihub.web.routes

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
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
import kotlinx.coroutines.flow.map
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkihub.data.ai.FakeContext
import me.rerere.rikkihub.data.ai.book.BeatWriter
import me.rerere.rikkihub.data.ai.book.BookAi
import me.rerere.rikkihub.data.ai.book.BookOutliner
import me.rerere.rikkihub.data.ai.tools.WorkspacePersistentBashSessionManager
import me.rerere.rikkihub.data.book.BookManifest
import me.rerere.rikkihub.data.book.BookReplacer
import me.rerere.rikkihub.data.book.BookStore
import me.rerere.rikkihub.data.book.history.BookBranchActions
import me.rerere.rikkihub.data.book.history.BookHistory
import me.rerere.rikkihub.data.book.history.BookHistoryActions
import me.rerere.rikkihub.data.book.history.TurnReviewActions
import me.rerere.rikkihub.data.book.transfer.BookImporter
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.dao.WorkspaceRemoteConfigDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceRemoteConfigEntity
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteSecretStore
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteService
import me.rerere.rikkihub.data.workspace.WorkspaceRemoteTargetResolver
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.dto.ErrorResponse
import me.rerere.rikkihub.web.dto.WorkspaceDto
import me.rerere.rikkihub.web.dto.WorkspaceRemoteHostKeyConflictDto
import me.rerere.rikkihub.web.dto.WorkspaceRemoteProbeResponse
import me.rerere.rikkihub.web.dto.WorkspaceRemoteStatusResponse
import me.rerere.rikkihub.web.installWebApiStatusPages
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceChanges
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.ssh.RoutingWorkspaceBackend
import me.rerere.workspace.ssh.SshConnectionPool
import me.rerere.workspace.ssh.SshWorkspaceBackend
import me.rerere.workspace.ssh.SyncedBookSshBackend
import me.rerere.workspace.ssh.WorkspaceBackendKind
import okhttp3.OkHttpClient
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.KeyGenerator

class WorkspaceRemoteRoutesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `remote probe TOFU, remote book manual initialization, missing files repair, and safe unbind`() = testApplication {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val previousObserver = WorkspaceChanges.observers
        val base = tmp.root
        val remoteRoot = File(base, "pc-novel").apply { mkdirs() }
        val hostSubDir = File(remoteRoot, "chapters").apply { mkdirs() }
        File(remoteRoot, "ch1.md").writeText("# Chapter 1\n\nOpening line on PC.")

        val hostKeyFile = File(base, "sshd-hostkey.ser")
        val sshd = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = SimpleGeneratorHostKeyProvider(hostKeyFile.toPath())
            passwordAuthenticator = PasswordAuthenticator { user, pass, _ ->
                user == "alice" && pass == "s3cret-pass!"
            }
            subsystemFactories = listOf(SftpSubsystemFactory.Builder().build())
            fileSystemFactory = VirtualFileSystemFactory(remoteRoot.toPath())
        }
        sshd.start()

        val keyGen = KeyGenerator.getInstance("AES").apply { init(256) }
        val aesKey = keyGen.generateKey()
        val secretStore = WorkspaceRemoteSecretStore(
            secretsDir = File(base, "secrets"),
            keyProvider = object : WorkspaceRemoteSecretStore.SecretKeyProvider {
                override fun getOrCreateKey() = aesKey
            },
        )

        val workspaceDao = InMemoryWorkspaceDao()
        val remoteDao = InMemoryRemoteConfigDao()
        val targetResolver = WorkspaceRemoteTargetResolver(workspaceDao, remoteDao, secretStore)
        val pool = SshConnectionPool(
            targetProvider = { root -> runBlocking { targetResolver.resolveByRoot(root) } },
        )

        try {
            val wsDir = File(base, "workspaces")
            val manager = WorkspaceManager(wsDir)
            val localBackend = LocalWorkspaceBackend(manager, RootfsInstaller(manager), File("/nonexistent-native"), null)
            val sshBackend = SshWorkspaceBackend(pool, localBackend, File(base, "ssh-tmp"))
            val syncedBookBackend = SyncedBookSshBackend(pool, sshBackend, localBackend)
            val routingBackend = RoutingWorkspaceBackend(localBackend, sshBackend, syncedBookBackend) { root ->
                val entity = workspaceDao.all().firstOrNull { it.root == root }
                when {
                    entity?.remoteEnabled == true && entity.bookMode -> WorkspaceBackendKind.SSH_SYNCED_BOOK
                    entity?.remoteEnabled == true -> WorkspaceBackendKind.SSH_DIRECT
                    else -> WorkspaceBackendKind.LOCAL
                }
            }

            val dataStore = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(base, "settings.preferences_pb") })
            val settings = SettingsStore.forTesting(dataStore, MutationRuntime(File(base, "mutation"), File(base, "restore")), scope)
            val repository = WorkspaceRepository(
                dao = workspaceDao,
                manager = routingBackend,
                settingsStore = settings,
                syncedBookBackend = syncedBookBackend,
            )
            val remoteService = WorkspaceRemoteService(workspaceDao, remoteDao, secretStore, pool, repository)
            val cache = File(base, "cache").apply { mkdirs() }
            val store = BookStore(repository, cache)
            val history = BookHistory(scope, freeSpace = { Long.MAX_VALUE })
            WorkspaceChanges.observers = listOf(history::onChange)
            val replacer = BookReplacer(store, File(base, "undo"), history)
            val ai = BookAi(ProviderManager(OkHttpClient(), FakeContext(cache)))
            val bookServices = WebBookServices(
                store = store,
                replacer = replacer,
                importer = BookImporter(store),
                outliner = BookOutliner(store, ai, repository, scope) { error("Unexpected outline") },
                writer = BeatWriter(store, ai, repository, scope) { error("Unexpected beat") },
                tempDir = cache,
                history = history,
                historyActions = BookHistoryActions(store, history),
                turnActions = TurnReviewActions(store, history),
                branchActions = BookBranchActions(store, history, replacer),
                conversationTitle = { null },
            )
            val testContext = object : android.content.ContextWrapper(null) {
                override fun getFilesDir(): File = base
                override fun getCacheDir(): File = cache
                override fun getApplicationContext(): android.content.Context = this
            }
            val terminal = WebWorkspaceTerminalManager(testContext, repository)
            val bash = WorkspacePersistentBashSessionManager(testContext, repository, routingBackend)

            application {
                install(ContentNegotiation) { json(JsonInstant) }
                install(WebSockets)
                installWebApiStatusPages()
                routing {
                    route("/api") {
                        workspaceRoutes(repository, terminal, bash, settings, remoteService = remoteService)
                        bookRoutes(repository, bookServices)
                    }
                }
            }

            val port = sshd.port

            // 1. Probe without trusted fingerprint -> 409 SSH_HOST_KEY_UNTRUSTED
            val untrustedResp = client.post("/api/workspaces/remote/test") {
                contentType(ContentType.Application.Json)
                setBody("""{"host":"127.0.0.1","port":$port,"username":"alice","authType":"PASSWORD","password":"s3cret-pass!","remotePath":"/"}""")
            }
            assertEquals(HttpStatusCode.Conflict, untrustedResp.status)
            val conflict = JsonInstant.decodeFromString<WorkspaceRemoteHostKeyConflictDto>(untrustedResp.bodyAsText())
            assertEquals("SSH_HOST_KEY_UNTRUSTED", conflict.errorCode)
            assertTrue(conflict.fingerprint.startsWith("SHA256:"))

            // 2. Probe with acceptNewHostKey=true -> 200 OK with directory listing
            val trustedResp = client.post("/api/workspaces/remote/test") {
                contentType(ContentType.Application.Json)
                setBody("""{"host":"127.0.0.1","port":$port,"username":"alice","authType":"PASSWORD","password":"s3cret-pass!","remotePath":"/","acceptNewHostKey":true}""")
            }
            assertEquals(HttpStatusCode.OK, trustedResp.status)
            val probe = JsonInstant.decodeFromString<WorkspaceRemoteProbeResponse>(trustedResp.bodyAsText())
            assertEquals(conflict.fingerprint, probe.fingerprint)
            assertTrue(probe.directories.any { it.name == "chapters" })

            // 3. Probe with mismatched trustedFingerprint -> 409 SSH_HOST_KEY_CHANGED
            val changedResp = client.post("/api/workspaces/remote/test") {
                contentType(ContentType.Application.Json)
                setBody("""{"host":"127.0.0.1","port":$port,"username":"alice","authType":"PASSWORD","password":"s3cret-pass!","remotePath":"/","trustedFingerprint":"SHA256:WrongFingerprint"}""")
            }
            assertEquals(HttpStatusCode.Conflict, changedResp.status)
            val changed = JsonInstant.decodeFromString<WorkspaceRemoteHostKeyConflictDto>(changedResp.bodyAsText())
            assertEquals("SSH_HOST_KEY_CHANGED", changed.errorCode)
            assertEquals("SHA256:WrongFingerprint", changed.expectedFingerprint)
            assertEquals(conflict.fingerprint, changed.fingerprint)

            // 4. Create remote book workspace; secret never leaks in response
            val createResp = client.post("/api/workspaces") {
                contentType(ContentType.Application.Json)
                setBody(
                    """
                    {
                      "name": "RemoteNovel",
                      "bookMode": true,
                      "bookPromptLanguage": "zh",
                      "remote": {
                        "host": "127.0.0.1",
                        "port": $port,
                        "username": "alice",
                        "authType": "PASSWORD",
                        "remotePath": "/",
                        "password": "s3cret-pass!",
                        "trustedFingerprint": "${conflict.fingerprint}",
                        "trustedKeyType": "${conflict.keyType}"
                      }
                    }
                    """.trimIndent(),
                )
            }
            assertEquals(HttpStatusCode.Created, createResp.status)
            val createRaw = createResp.bodyAsText()
            assertFalse(createRaw.contains("s3cret-pass!"))
            val createdWs = JsonInstant.decodeFromString<WorkspaceDto>(createRaw)
            assertTrue(createdWs.remoteEnabled)
            assertTrue(createdWs.bookMode)
            assertNotNull(createdWs.remote)
            assertTrue(createdWs.remote!!.hasSecret)

            val wsId = createdWs.id
            val statusResp = client.get("/api/workspaces/$wsId/remote")
            assertEquals(HttpStatusCode.OK, statusResp.status)
            val remoteStatus = JsonInstant.decodeFromString<WorkspaceRemoteStatusResponse>(statusResp.bodyAsText())
            assertTrue(remoteStatus.enabled)
            assertTrue(remoteStatus.remote!!.hasSecret)

            // 5. Opening uninitialized remote book returns 409 BOOK_UNINITIALIZED and does NOT create .book/book.json on PC
            val uninitBookResp = client.get("/api/workspaces/$wsId/book")
            assertEquals(HttpStatusCode.Conflict, uninitBookResp.status)
            val uninitErr = JsonInstant.decodeFromString<ErrorResponse>(uninitBookResp.bodyAsText())
            assertEquals("BOOK_UNINITIALIZED", uninitErr.errorCode)
            assertFalse(File(remoteRoot, ".book/book.json").exists())

            // 6. Manual initialization creates .book/book.json & folders on PC and scans ch1.md
            val initResp = client.post("/api/workspaces/$wsId/book/initialize")
            assertEquals(HttpStatusCode.OK, initResp.status)
            val initializedBook = JsonInstant.decodeFromString<BookDto>(initResp.bodyAsText())
            assertEquals(listOf("ch1.md"), initializedBook.items.mapNotNull { it.path })
            assertTrue(File(remoteRoot, ".book/book.json").isFile)
            assertTrue(File(remoteRoot, ".book/chapters").isDirectory)
            assertTrue(File(remoteRoot, ".book/branches").isDirectory)

            // 7. Missing chapter file completion creates missing file without touching ch1.md
            store.edit(wsId) { current ->
                current.manifest.addChapters(
                    listOf(me.rerere.rikkihub.data.book.BookChapter(BookManifest.newId(), "chapters/ch2.md", "Chapter 2")),
                    afterId = current.entries.first().id,
                )
            }
            assertFalse(File(remoteRoot, "chapters/ch2.md").exists())
            val missingResp = client.post("/api/workspaces/$wsId/book/initialize-missing")
            assertEquals(HttpStatusCode.OK, missingResp.status)
            val missingBody = JsonInstant.decodeFromString<BookInitializeMissingResponse>(missingResp.bodyAsText())
            assertEquals(listOf("chapters/ch2.md"), missingBody.createdPaths)
            assertTrue(File(remoteRoot, "chapters/ch2.md").isFile)
            assertEquals("# Chapter 1\n\nOpening line on PC.", File(remoteRoot, "ch1.md").readText())

            // 8. Unbind remote preserves PC files and clears stored phone secret
            val deleteRemoteResp = client.delete("/api/workspaces/$wsId/remote")
            assertEquals(HttpStatusCode.OK, deleteRemoteResp.status)
            val disabledStatus = JsonInstant.decodeFromString<WorkspaceRemoteStatusResponse>(deleteRemoteResp.bodyAsText())
            assertFalse(disabledStatus.enabled)
            assertNull(disabledStatus.remote)
            assertFalse(secretStore.hasSecret(wsId))
            assertTrue(File(remoteRoot, "ch1.md").isFile)
            assertEquals("# Chapter 1\n\nOpening line on PC.", File(remoteRoot, "ch1.md").readText())
        } finally {
            WorkspaceChanges.observers = previousObserver
            pool.closeAll()
            runCatching { sshd.stop(true) }
            scope.cancel()
        }
    }

    @Test
    fun `1B-9 remote probe, browse, and files routes map SSH and area errors without 500`() = testApplication {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val base = tmp.root
        val remoteRoot = File(base, "pc-err").apply { mkdirs() }
        val hostKeyFile = File(base, "sshd-err-hostkey.ser")
        val sshd = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = SimpleGeneratorHostKeyProvider(hostKeyFile.toPath())
            passwordAuthenticator = PasswordAuthenticator { user, pass, _ ->
                user == "alice" && pass == "pass123"
            }
            subsystemFactories = listOf(SftpSubsystemFactory.Builder().build())
            fileSystemFactory = VirtualFileSystemFactory(remoteRoot.toPath())
        }
        sshd.start()

        val aesKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val secretStore = WorkspaceRemoteSecretStore(
            secretsDir = File(base, "secrets-err"),
            keyProvider = object : WorkspaceRemoteSecretStore.SecretKeyProvider {
                override fun getOrCreateKey() = aesKey
            },
        )
        val workspaceDao = InMemoryWorkspaceDao()
        val remoteDao = InMemoryRemoteConfigDao()
        val targetResolver = WorkspaceRemoteTargetResolver(workspaceDao, remoteDao, secretStore)
        val pool = SshConnectionPool(
            targetProvider = { root -> runBlocking { targetResolver.resolveByRoot(root) } },
            connectTimeoutMs = 2_000,
        )

        try {
            val manager = WorkspaceManager(File(base, "ws-err"))
            val localBackend = LocalWorkspaceBackend(manager, RootfsInstaller(manager), File("/nonexistent-native"), null)
            val sshBackend = SshWorkspaceBackend(pool, localBackend, File(base, "ssh-tmp-err"))
            val syncedBookBackend = SyncedBookSshBackend(pool, sshBackend, localBackend)
            val routingBackend = RoutingWorkspaceBackend(localBackend, sshBackend, syncedBookBackend) { root ->
                val entity = workspaceDao.all().firstOrNull { it.root == root }
                if (entity?.remoteEnabled == true) WorkspaceBackendKind.SSH_DIRECT else WorkspaceBackendKind.LOCAL
            }
            val dataStore = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(base, "settings-err.preferences_pb") })
            val settings = SettingsStore.forTesting(dataStore, MutationRuntime(File(base, "mut-err"), File(base, "res-err")), scope)
            val repository = WorkspaceRepository(workspaceDao, routingBackend, settings, syncedBookBackend = syncedBookBackend)
            val remoteService = WorkspaceRemoteService(workspaceDao, remoteDao, secretStore, pool, repository)
            val cache = File(base, "cache-err").apply { mkdirs() }
            val testContext = object : android.content.ContextWrapper(null) {
                override fun getFilesDir(): File = base
                override fun getCacheDir(): File = cache
                override fun getApplicationContext(): android.content.Context = this
            }
            val terminal = WebWorkspaceTerminalManager(testContext, repository)
            val bash = WorkspacePersistentBashSessionManager(testContext, repository, routingBackend)

            application {
                install(ContentNegotiation) { json(JsonInstant) }
                install(WebSockets)
                installWebApiStatusPages()
                routing {
                    route("/api") {
                        workspaceRoutes(repository, terminal, bash, settings, remoteService = remoteService)
                    }
                }
            }

            // 1. Unreachable host/port -> 502 SSH_CONNECTION_FAILED (not 500)
            val closedPort = java.net.ServerSocket(0).use { it.localPort }
            val unreachableResp = client.post("/api/workspaces/remote/test") {
                contentType(ContentType.Application.Json)
                setBody("""{"host":"127.0.0.1","port":$closedPort,"username":"alice","authType":"PASSWORD","password":"pass123","remotePath":"/","acceptNewHostKey":true}""")
            }
            assertEquals(HttpStatusCode.BadGateway, unreachableResp.status)
            assertEquals("SSH_CONNECTION_FAILED", JsonInstant.decodeFromString<ErrorResponse>(unreachableResp.bodyAsText()).errorCode)

            // 2. Malformed PEM private key -> 400 SSH_INVALID_KEY (not 500)
            val badKeyResp = client.post("/api/workspaces/remote/test") {
                contentType(ContentType.Application.Json)
                setBody("""{"host":"127.0.0.1","port":${sshd.port},"username":"alice","authType":"PRIVATE_KEY","privateKey":"not-a-valid-pem","remotePath":"/","acceptNewHostKey":true}""")
            }
            assertEquals(HttpStatusCode.BadRequest, badKeyResp.status)
            assertEquals("SSH_INVALID_KEY", JsonInstant.decodeFromString<ErrorResponse>(badKeyResp.bodyAsText()).errorCode)

            // 3. Missing browsePath -> 404 SSH_PATH_NOT_FOUND (not 500)
            val missingPathResp = client.post("/api/workspaces/remote/browse") {
                contentType(ContentType.Application.Json)
                setBody("""{"host":"127.0.0.1","port":${sshd.port},"username":"alice","authType":"PASSWORD","password":"pass123","remotePath":"/","browsePath":"/does-not-exist-xyz","acceptNewHostKey":true}""")
            }
            assertEquals(HttpStatusCode.NotFound, missingPathResp.status)
            assertEquals("SSH_PATH_NOT_FOUND", JsonInstant.decodeFromString<ErrorResponse>(missingPathResp.bodyAsText()).errorCode)

            // Create a valid remote workspace to test GET /{id}/files error mapping
            val probeResp = client.post("/api/workspaces/remote/test") {
                contentType(ContentType.Application.Json)
                setBody("""{"host":"127.0.0.1","port":${sshd.port},"username":"alice","authType":"PASSWORD","password":"pass123","remotePath":"/","acceptNewHostKey":true}""")
            }
            assertEquals(HttpStatusCode.OK, probeResp.status)
            val probe = JsonInstant.decodeFromString<WorkspaceRemoteProbeResponse>(probeResp.bodyAsText())
            val createResp = client.post("/api/workspaces") {
                contentType(ContentType.Application.Json)
                setBody(
                    """
                    {
                      "name": "RemoteFilesErr",
                      "remote": {
                        "host": "127.0.0.1",
                        "port": ${sshd.port},
                        "username": "alice",
                        "authType": "PASSWORD",
                        "remotePath": "/",
                        "password": "pass123",
                        "trustedFingerprint": "${probe.fingerprint}",
                        "trustedKeyType": "${probe.keyType}"
                      }
                    }
                    """.trimIndent(),
                )
            }
            assertEquals(HttpStatusCode.Created, createResp.status)
            val wsId = JsonInstant.decodeFromString<WorkspaceDto>(createResp.bodyAsText()).id

            // 4. GET /{id}/files?area=LINUX on remote workspace -> 400 (not 500)
            val linuxAreaResp = client.get("/api/workspaces/$wsId/files?area=LINUX")
            assertEquals(HttpStatusCode.BadRequest, linuxAreaResp.status)

            // 5. GET /{id}/files?path=no-such-dir -> 404 FILE_NOT_FOUND (not 500)
            val missingDirResp = client.get("/api/workspaces/$wsId/files?path=no-such-dir")
            assertEquals(HttpStatusCode.NotFound, missingDirResp.status)

            // 6. Stop SSH server -> GET /{id}/files -> 502 SSH_CONNECTION_FAILED (not 500)
            pool.closeAll()
            sshd.stop(true)
            val offlineResp = client.get("/api/workspaces/$wsId/files")
            assertEquals(HttpStatusCode.BadGateway, offlineResp.status)
            assertEquals("SSH_CONNECTION_FAILED", JsonInstant.decodeFromString<ErrorResponse>(offlineResp.bodyAsText()).errorCode)
        } finally {
            pool.closeAll()
            runCatching { sshd.stop(true) }
            scope.cancel()
        }
    }

    private class InMemoryWorkspaceDao : WorkspaceDAO {
        private val map = ConcurrentHashMap<String, WorkspaceEntity>()
        private val flow = MutableStateFlow<List<WorkspaceEntity>>(emptyList())

        fun all(): List<WorkspaceEntity> = map.values.toList()

        private fun syncFlow() {
            flow.value = map.values.sortedBy { it.createdAt }
        }

        override fun listFlow(): Flow<List<WorkspaceEntity>> = flow

        override suspend fun getById(id: String): WorkspaceEntity? = map[id]

        override suspend fun insert(workspace: WorkspaceEntity) {
            map[workspace.id] = workspace
            syncFlow()
        }

        override suspend fun getAll(): List<WorkspaceEntity> = map.values.sortedBy { it.createdAt }

        private fun mutate(id: String, fn: (WorkspaceEntity) -> WorkspaceEntity): Int {
            val prev = map[id] ?: return 0
            map[id] = fn(prev)
            syncFlow()
            return 1
        }

        override suspend fun updateName(id: String, name: String, updatedAt: Long) =
            mutate(id) { it.copy(name = name, updatedAt = updatedAt) }

        override suspend fun updateSubagentModelId(id: String, modelId: String?, updatedAt: Long) =
            mutate(id) { it.copy(subagentModelId = modelId, updatedAt = updatedAt) }

        override suspend fun updateSubagentAllowContext(id: String, allowContext: Boolean, updatedAt: Long) =
            mutate(id) { it.copy(subagentAllowContext = allowContext, updatedAt = updatedAt) }

        override suspend fun updateSubagentPresetsJson(id: String, json: String, updatedAt: Long) =
            mutate(id) { it.copy(subagentPresets = json, updatedAt = updatedAt) }

        override suspend fun updateExposeUpload(id: String, exposed: Boolean, updatedAt: Long) =
            mutate(id) { it.copy(exposeUpload = exposed, updatedAt = updatedAt) }

        override suspend fun updateExposeSkills(id: String, exposed: Boolean, updatedAt: Long) =
            mutate(id) { it.copy(exposeSkills = exposed, updatedAt = updatedAt) }

        override suspend fun updateExposeToolOutputs(id: String, exposed: Boolean, updatedAt: Long) =
            mutate(id) { it.copy(exposeToolOutputs = exposed, updatedAt = updatedAt) }

        override suspend fun updateToolApprovalsJson(id: String, json: String, updatedAt: Long) =
            mutate(id) { it.copy(toolApprovals = json, updatedAt = updatedAt) }

        override suspend fun updateToolEnablementJson(id: String, json: String, updatedAt: Long) =
            mutate(id) { it.copy(toolEnablement = json, updatedAt = updatedAt) }

        override suspend fun updateLastAccessAt(id: String, lastAccessAt: Long?, updatedAt: Long) =
            mutate(id) { it.copy(lastAccessAt = lastAccessAt, updatedAt = updatedAt) }

        override suspend fun touchUpdatedAt(id: String, updatedAt: Long) =
            mutate(id) { it.copy(updatedAt = updatedAt) }

        override suspend fun updateShellStatus(id: String, shellStatus: String, updatedAt: Long) =
            mutate(id) { it.copy(shellStatus = shellStatus, updatedAt = updatedAt) }

        override suspend fun setShellCompatibilityMode(id: String, enabled: Boolean, updatedAt: Long) =
            mutate(id) { it.copy(shellCompatibilityMode = enabled, updatedAt = updatedAt) }

        override suspend fun setFirstMessageFileSnapshot(id: String, enabled: Boolean, updatedAt: Long) =
            mutate(id) { it.copy(firstMessageFileSnapshot = enabled, updatedAt = updatedAt) }

        override suspend fun setFirstMessageFileSnapshotDepth(id: String, depth: Int, updatedAt: Long) =
            mutate(id) { it.copy(firstMessageFileSnapshotDepth = depth, updatedAt = updatedAt) }

        override suspend fun setBookMode(id: String, enabled: Boolean, updatedAt: Long) =
            mutate(id) { it.copy(bookMode = enabled, updatedAt = updatedAt) }

        override suspend fun setBookPromptLanguage(id: String, language: String, updatedAt: Long) =
            mutate(id) { it.copy(bookPromptLanguage = language, updatedAt = updatedAt) }

        override suspend fun setRemoteEnabled(id: String, enabled: Boolean, updatedAt: Long) =
            mutate(id) { it.copy(remoteEnabled = enabled, updatedAt = updatedAt) }

        override suspend fun setHarnessMinimal(id: String, enabled: Boolean, updatedAt: Long) =
            mutate(id) { it.copy(harnessMinimal = enabled, updatedAt = updatedAt) }
        override suspend fun setFreehand(id: String, enabled: Boolean, updatedAt: Long) =
            mutate(id) { it.copy(freehand = enabled, updatedAt = updatedAt) }

        override suspend fun setCodemodeMode(id: String, mode: String, updatedAt: Long) =
            mutate(id) { it.copy(codemodeMode = mode, updatedAt = updatedAt) }

        override suspend fun setCodemodeApproval(id: String, approval: String, updatedAt: Long) =
            mutate(id) { it.copy(codemodeApproval = approval, updatedAt = updatedAt) }
        override suspend fun updateLinuxRuntimeId(id: String, runtimeId: String?, updatedAt: Long) =
            mutate(id) { it.copy(linuxRuntimeId = runtimeId, updatedAt = updatedAt) }
        override suspend fun updateShellStatusForIds(ids: List<String>, shellStatus: String, updatedAt: Long) =
            ids.sumOf { mutate(it) { ws -> ws.copy(shellStatus = shellStatus, updatedAt = updatedAt) } }

        override suspend fun deleteById(id: String): Int {
            val removed = map.remove(id) ?: return 0
            syncFlow()
            return 1
        }
    }

    private class InMemoryRemoteConfigDao : WorkspaceRemoteConfigDAO {
        private val map = ConcurrentHashMap<String, WorkspaceRemoteConfigEntity>()
        private val flow = MutableStateFlow<List<WorkspaceRemoteConfigEntity>>(emptyList())

        override fun observeByWorkspaceId(workspaceId: String): Flow<WorkspaceRemoteConfigEntity?> =
            flow.map { map[workspaceId] }

        override fun observeAll(): Flow<List<WorkspaceRemoteConfigEntity>> = flow

        override suspend fun getByWorkspaceId(workspaceId: String): WorkspaceRemoteConfigEntity? = map[workspaceId]

        override suspend fun getRemotePathByWorkspaceId(workspaceId: String): String? = map[workspaceId]?.remotePath

        override suspend fun getAll(): List<WorkspaceRemoteConfigEntity> = map.values.toList()

        override suspend fun upsert(entity: WorkspaceRemoteConfigEntity) {
            map[entity.workspaceId] = entity
            flow.value = map.values.toList()
        }

        override suspend fun updateTrustedHostKey(
            workspaceId: String,
            fingerprint: String,
            keyType: String?,
            updatedAt: Long,
        ): Int {
            val prev = map[workspaceId] ?: return 0
            map[workspaceId] = prev.copy(
                trustedFingerprint = fingerprint,
                trustedKeyType = keyType,
                updatedAt = updatedAt,
            )
            flow.value = map.values.toList()
            return 1
        }

        override suspend fun deleteByWorkspaceId(workspaceId: String): Int {
            val removed = map.remove(workspaceId) ?: return 0
            flow.value = map.values.toList()
            return 1
        }
    }
}
