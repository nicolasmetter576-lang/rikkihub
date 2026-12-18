package me.rerere.rikkihub.data.workspace

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import me.rerere.rikkihub.data.ai.tools.BuiltinToolIds
import me.rerere.rikkihub.data.ai.tools.buildWorkspaceTools
import me.rerere.rikkihub.data.ai.tools.resolveWorkspaceToolApproval
import me.rerere.rikkihub.data.book.BookManifest
import me.rerere.rikkihub.data.book.BookManifestException
import me.rerere.rikkihub.data.book.BookStore
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceConfigPatch
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.repository.workspaceConfigChangeSpec
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.workspace.ssh.SshSecret
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.nio.file.Files
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

class WorkspaceRemoteFeatureTest {
    private lateinit var base: File
    private lateinit var scope: CoroutineScope

    @Before
    fun setUp() {
        base = Files.createTempDirectory("ws-remote-feature-test").toFile()
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    @After
    fun tearDown() {
        scope.cancel()
        base.deleteRecursively()
    }

    @Test
    fun `secret store encrypts at rest and round-trips password and private key`() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val provider = object : WorkspaceRemoteSecretStore.SecretKeyProvider {
            override fun getOrCreateKey(): SecretKey = key
        }
        val secretsDir = File(base, "secrets")
        val store = WorkspaceRemoteSecretStore(secretsDir, keyProvider = provider)

        assertFalse(store.hasSecret("ws-1"))
        assertNull(store.loadSecret("ws-1"))

        store.saveSecret("ws-1", SshSecret.Password("super-secret-pass"))
        assertTrue(store.hasSecret("ws-1"))
        val rawCipher = File(secretsDir, "ws-1.enc").readBytes()
        assertFalse(rawCipher.decodeToString().contains("super-secret-pass"))
        assertEquals(SshSecret.Password("super-secret-pass"), store.loadSecret("ws-1"))

        val pem = "-----BEGIN OPENSSH PRIVATE KEY-----\nAAAA-KEY-BODY\n-----END OPENSSH PRIVATE KEY-----"
        store.saveSecret("ws-1", SshSecret.PrivateKey(pem, passphrase = "p4ss"))
        val loaded = store.loadSecret("ws-1") as SshSecret.PrivateKey
        assertEquals(pem, loaded.pem)
        assertEquals("p4ss", loaded.passphrase)

        assertTrue(store.deleteSecret("ws-1"))
        assertFalse(store.hasSecret("ws-1"))
        assertNull(store.loadSecret("ws-1"))
    }

    @Test
    fun `1A-11 secret store loadSecret catches keystore failures and quarantines unreadable ciphertext`() {
        val key1 = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val key2 = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        var mode = "key1"
        val provider = object : WorkspaceRemoteSecretStore.SecretKeyProvider {
            override fun getOrCreateKey(): SecretKey = when (mode) {
                "key1" -> key1
                "key2" -> key2
                "unrecoverable" -> throw java.security.UnrecoverableKeyException("KeyStore invalidated")
                "bad-key" -> javax.crypto.spec.SecretKeySpec(byteArrayOf(1), "AES")
                else -> key1
            }
        }
        val secretsDir = File(base, "secrets-heal")
        val store = WorkspaceRemoteSecretStore(secretsDir, keyProvider = provider)
        store.saveSecret("ws-1", SshSecret.Password("pw-1"))
        assertTrue(store.hasSecret("ws-1"))

        // KeyStore retrieval failure must not crash loadSecret.
        mode = "unrecoverable"
        assertNull(store.loadSecret("ws-1"))

        // Cipher.init invalid key failure must not crash loadSecret.
        mode = "bad-key"
        assertNull(store.loadSecret("ws-1"))

        // Wrong key (AEADBadTagException) must return null AND quarantine the broken .enc file so hasSecret turns false.
        mode = "key2"
        assertNull(store.loadSecret("ws-1"))
        assertFalse("Unreadable ciphertext must be quarantined so hasSecret returns false", store.hasSecret("ws-1"))
        assertTrue(File(secretsDir, "ws-1.enc.corrupt").isFile)
    }

    @Test
    fun `1A-11 secret store saveSecret resets permanently invalidated key and quarantines sibling enc files`() {
        val oldKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val newKey = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        var invalidated = false
        var resetCalls = 0
        val provider = object : WorkspaceRemoteSecretStore.SecretKeyProvider {
            override fun getOrCreateKey(): SecretKey {
                if (invalidated && resetCalls == 0) {
                    throw java.security.UnrecoverableKeyException("Key permanently invalidated")
                }
                return if (resetCalls == 0) oldKey else newKey
            }

            override fun getExistingKey(): SecretKey? = getOrCreateKey()

            override fun resetKey() {
                resetCalls++
                invalidated = false
            }
        }
        val secretsDir = File(base, "secrets-self-heal")
        val store = WorkspaceRemoteSecretStore(secretsDir, keyProvider = provider)
        store.saveSecret("ws-other", SshSecret.Password("old-pw"))
        assertTrue(store.hasSecret("ws-other"))

        // Simulate AndroidKeyStore key permanent invalidation.
        invalidated = true
        store.saveSecret("ws-new", SshSecret.Password("fresh-pw"))
        assertEquals(1, resetCalls)
        assertEquals(SshSecret.Password("fresh-pw"), store.loadSecret("ws-new"))
        assertFalse("Sibling .enc encrypted under old dead key must be quarantined", store.hasSecret("ws-other"))
        assertTrue(File(secretsDir, "ws-other.enc.corrupt").isFile)
    }

    @Test
    fun `1B-10 remote host key pin resets when endpoint changes and restores saved host pin when returning`() {
        val savedA = me.rerere.rikkihub.ui.pages.extensions.workspace.EndpointHostKeyPin(
            endpointKey = me.rerere.rikkihub.ui.pages.extensions.workspace.normalizeRemoteEndpointKey("HostA.local", "22")!!,
            fingerprint = "SHA256:aaa",
            keyType = "ssh-ed25519",
        )
        // Same host (case-insensitive) & port -> keeps saved pin.
        assertEquals(
            savedA,
            me.rerere.rikkihub.ui.pages.extensions.workspace.resolveEffectiveHostKeyPin(
                me.rerere.rikkihub.ui.pages.extensions.workspace.normalizeRemoteEndpointKey(" hosta.local ", "22"),
                verifiedPin = savedA,
                initialPin = savedA,
            ),
        )
        // Changed host or port -> never sends A's fingerprint to B.
        assertNull(
            me.rerere.rikkihub.ui.pages.extensions.workspace.resolveEffectiveHostKeyPin(
                me.rerere.rikkihub.ui.pages.extensions.workspace.normalizeRemoteEndpointKey("hostb.local", "22"),
                verifiedPin = savedA,
                initialPin = savedA,
            ),
        )
        assertNull(
            me.rerere.rikkihub.ui.pages.extensions.workspace.resolveEffectiveHostKeyPin(
                me.rerere.rikkihub.ui.pages.extensions.workspace.normalizeRemoteEndpointKey("HostA.local", "2222"),
                verifiedPin = savedA,
                initialPin = savedA,
            ),
        )
        // Invalid port produces null endpoint key and no pin.
        assertNull(me.rerere.rikkihub.ui.pages.extensions.workspace.normalizeRemoteEndpointKey("HostA.local", "99999"))
        // After verifying B, switching back to saved A restores A's saved pin so real MITM on A is still detected.
        val verifiedB = me.rerere.rikkihub.ui.pages.extensions.workspace.EndpointHostKeyPin("hostb.local:22", "SHA256:bbb", "ssh-ed25519")
        assertEquals(
            savedA,
            me.rerere.rikkihub.ui.pages.extensions.workspace.resolveEffectiveHostKeyPin(
                me.rerere.rikkihub.ui.pages.extensions.workspace.normalizeRemoteEndpointKey("hosta.local", "22"),
                verifiedPin = verifiedB,
                initialPin = savedA,
            ),
        )
    }

    @Test
    fun `1A-10 WorkspaceRemoteService saveAndEnable runs resolveSecret off caller thread`() = runBlocking {
        val wsRow = WorkspaceEntity(
            id = "ws-io", name = "RemoteIO", root = "ws-io",
            shellStatus = WorkspaceShellStatus.DISABLED.name,
            createdAt = 1L, updatedAt = 1L, remoteEnabled = false,
        )
        val wsMap = java.util.concurrent.ConcurrentHashMap<String, WorkspaceEntity>().apply { put("ws-io", wsRow) }
        val wsDao = object : WorkspaceDAO {
            override fun listFlow() = kotlinx.coroutines.flow.flowOf(wsMap.values.toList())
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
            override suspend fun setRemoteEnabled(id: String, enabled: Boolean, updatedAt: Long): Int {
                wsMap[id]?.let { wsMap[id] = it.copy(remoteEnabled = enabled, updatedAt = updatedAt) }
                return 1
            }
            override suspend fun setHarnessMinimal(id: String, enabled: Boolean, updatedAt: Long): Int {
                wsMap[id]?.let { wsMap[id] = it.copy(harnessMinimal = enabled, updatedAt = updatedAt) }
                return 1
            }
            override suspend fun setFreehand(id: String, enabled: Boolean, updatedAt: Long): Int {
                wsMap[id]?.let { wsMap[id] = it.copy(freehand = enabled, updatedAt = updatedAt) }
                return 1
            }
            override suspend fun setCodemodeMode(id: String, mode: String, updatedAt: Long): Int {
                wsMap[id]?.let { wsMap[id] = it.copy(codemodeMode = mode, updatedAt = updatedAt) }
                return 1
            }
            override suspend fun setCodemodeApproval(id: String, approval: String, updatedAt: Long): Int {
                wsMap[id]?.let { wsMap[id] = it.copy(codemodeApproval = approval, updatedAt = updatedAt) }
                return 1
            }
            override suspend fun updateLinuxRuntimeId(id: String, runtimeId: String?, updatedAt: Long): Int {
                wsMap[id]?.let { wsMap[id] = it.copy(linuxRuntimeId = runtimeId, updatedAt = updatedAt) }
                return 1
            }
            override suspend fun updateShellStatusForIds(ids: List<String>, shellStatus: String, updatedAt: Long): Int =
                ids.count { id -> wsMap[id]?.let { wsMap[id] = it.copy(shellStatus = shellStatus, updatedAt = updatedAt); true } == true }
            override suspend fun deleteById(id: String) = if (wsMap.remove(id) != null) 1 else 0
        }
        val remoteMap = java.util.concurrent.ConcurrentHashMap<String, me.rerere.rikkihub.data.db.entity.WorkspaceRemoteConfigEntity>()
        val remoteDao = Proxy.newProxyInstance(
            me.rerere.rikkihub.data.db.dao.WorkspaceRemoteConfigDAO::class.java.classLoader,
            arrayOf(me.rerere.rikkihub.data.db.dao.WorkspaceRemoteConfigDAO::class.java),
        ) { _, method, args ->
            when (method.name) {
                "upsert" -> {
                    val entity = args[0] as me.rerere.rikkihub.data.db.entity.WorkspaceRemoteConfigEntity
                    remoteMap[entity.workspaceId] = entity
                    Unit
                }
                "getByWorkspaceId" -> remoteMap[args[0]]
                "getRemotePathByWorkspaceId" -> remoteMap[args[0]]?.remotePath
                "updateTrustedHostKey" -> 1
                else -> error("Unexpected remoteDao method: ${method.name}")
            }
        } as me.rerere.rikkihub.data.db.dao.WorkspaceRemoteConfigDAO

        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val keyCallThreads = java.util.Collections.synchronizedList(mutableListOf<Thread>())
        val secretStore = WorkspaceRemoteSecretStore(
            secretsDir = File(base, "secrets-io"),
            keyProvider = object : WorkspaceRemoteSecretStore.SecretKeyProvider {
                override fun getOrCreateKey(): SecretKey {
                    keyCallThreads += Thread.currentThread()
                    return key
                }
            },
        )
        secretStore.saveSecret("ws-io", SshSecret.Password("stored-pw"))
        keyCallThreads.clear()

        val dataStore = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(base, "settings-io.preferences_pb") })
        val settings = SettingsStore.forTesting(dataStore, MutationRuntime(File(base, "mut-io"), File(base, "res-io")), scope)
        val manager = WorkspaceManager(File(base, "ws-io-base"))
        val repository = WorkspaceRepository(
            dao = wsDao,
            manager = LocalWorkspaceBackend(manager, RootfsInstaller(manager), File("/nonexistent"), null),
            settingsStore = settings,
            runtimeGate = WorkspaceRuntimeGate(joinTimeoutMillis = 2_000L),
        )
        val pool = me.rerere.workspace.ssh.SshConnectionPool(targetProvider = { null })
        val service = WorkspaceRemoteService(wsDao, remoteDao, secretStore, pool, repository)
        val fakeMainThreadRef = java.util.concurrent.atomic.AtomicReference<Thread>()
        val fakeMainExecutor = java.util.concurrent.Executors.newSingleThreadExecutor {
            Thread(it, "fake-main").also { t -> fakeMainThreadRef.set(t) }
        }
        val fakeMainDispatcher = fakeMainExecutor.asCoroutineDispatcher()
        try {
            kotlinx.coroutines.withContext(fakeMainDispatcher) {
                service.saveAndEnable(
                    workspaceId = "ws-io",
                    draft = WorkspaceRemoteDraft(
                        host = "127.0.0.1",
                        port = 22,
                        username = "tester",
                        authType = me.rerere.workspace.ssh.SshAuthType.PASSWORD,
                        remotePath = "/work",
                        trustedFingerprint = "SHA256:abc",
                    ),
                    secretInput = null,
                )
            }
            assertTrue("Expected key lookup during saveAndEnable", keyCallThreads.isNotEmpty())
            assertTrue(
                "resolveSecret/KeyStore must run off fake-main thread, saw ${keyCallThreads.map { it.name }}",
                keyCallThreads.none { it === fakeMainThreadRef.get() },
            )
            // 1A-7: saveAndEnable must reject unresolved tilde or relative remotePath.
            for (badPath in listOf("~", "~/novel", "relative/dir")) {
                try {
                    service.saveAndEnable(
                        workspaceId = "ws-io",
                        draft = WorkspaceRemoteDraft(
                            host = "127.0.0.1",
                            port = 22,
                            username = "tester",
                            authType = me.rerere.workspace.ssh.SshAuthType.PASSWORD,
                            remotePath = badPath,
                            trustedFingerprint = "SHA256:abc",
                        ),
                        secretInput = null,
                    )
                    fail("Expected IllegalArgumentException for unresolved remotePath=$badPath")
                } catch (_: IllegalArgumentException) {
                    // expected
                }
            }
        } finally {
            fakeMainExecutor.shutdownNow()
            pool.closeAll()
        }
    }

    @Test
    fun `remote workspace defaults shell and bash approvals to true and hides local mounts`() {
        val localWs = WorkspaceEntity(
            id = "w-local", name = "Local", root = "w-local",
            shellStatus = WorkspaceShellStatus.READY.name,
            createdAt = 1L, updatedAt = 1L, remoteEnabled = false,
        )
        val remoteNormalWs = localWs.copy(
            id = "w-remote",
            root = "w-remote",
            shellStatus = WorkspaceShellStatus.DISABLED.name,
            remoteEnabled = true,
        )
        val remoteHarnessWs = remoteNormalWs.copy(harnessMinimal = true, exposeUpload = true, exposeSkills = true, exposeToolOutputs = true)

        assertTrue(remoteNormalWs.filesReady)
        assertTrue(remoteNormalWs.shellReady)
        assertTrue(remoteHarnessWs.filesReady)
        assertTrue(remoteHarnessWs.shellReady)
        assertEquals(setOf("/tool_outputs", "/subagent_runs"), remoteHarnessWs.exposedMountTargets())

        assertFalse(resolveWorkspaceToolApproval(BuiltinToolIds.WORKSPACE_SHELL, emptyMap(), remoteEnabled = false))
        assertTrue(resolveWorkspaceToolApproval(BuiltinToolIds.WORKSPACE_SHELL, emptyMap(), remoteEnabled = true))
        assertFalse(resolveWorkspaceToolApproval(BuiltinToolIds.WORKSPACE_SHELL, mapOf(BuiltinToolIds.WORKSPACE_SHELL to false), remoteEnabled = true))

        assertFalse(resolveWorkspaceToolApproval(BuiltinToolIds.BASH, emptyMap(), remoteEnabled = false))
        assertTrue(resolveWorkspaceToolApproval(BuiltinToolIds.BASH, emptyMap(), remoteEnabled = true))
        assertFalse(resolveWorkspaceToolApproval(BuiltinToolIds.SUBAGENT, emptyMap(), remoteEnabled = false))
        assertTrue(resolveWorkspaceToolApproval(BuiltinToolIds.SUBAGENT, emptyMap(), remoteEnabled = true))
        assertFalse(resolveWorkspaceToolApproval(BuiltinToolIds.SUBAGENT, mapOf(BuiltinToolIds.SUBAGENT to false), remoteEnabled = true))
        assertFalse(resolveWorkspaceToolApproval(BuiltinToolIds.WORKSPACE_READ_FILE, emptyMap(), remoteEnabled = true))

        val built = buildWorkspaceTools(
            workspace = remoteNormalWs,
            workspaceRepository = null,
            loadWorkspace = { remoteNormalWs },
        )
        val shellTool = built.first { it.workspaceIdentity?.stableId == BuiltinToolIds.WORKSPACE_SHELL }
        val readTool = built.first { it.workspaceIdentity?.stableId == BuiltinToolIds.WORKSPACE_READ_FILE }
        val emptyArgs = kotlinx.serialization.json.buildJsonObject {}
        assertTrue(shellTool.needsApproval(emptyArgs))
        assertFalse(readTool.needsApproval(emptyArgs))
    }

    @Test
    fun `1B-8 AcpSessionManager rejects remote workspace before writing prompt file or spawning subprocess`() = runBlocking {
        val wsRow = WorkspaceEntity(
            id = "ws-remote-cli", name = "RemoteCli", root = "ws-remote-cli",
            shellStatus = WorkspaceShellStatus.DISABLED.name,
            createdAt = 1L, updatedAt = 1L, remoteEnabled = true,
        )
        val wsMap = java.util.concurrent.ConcurrentHashMap<String, WorkspaceEntity>().apply { put(wsRow.id, wsRow) }
        val wsDao = object : WorkspaceDAO {
            override fun listFlow() = kotlinx.coroutines.flow.flowOf(wsMap.values.toList())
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
        val wrotePrompt = java.util.concurrent.atomic.AtomicBoolean(false)
        val spawnedSubprocess = java.util.concurrent.atomic.AtomicBoolean(false)
        val baseManager = WorkspaceManager(File(base, "ws-remote-cli-base"))
        val localBackend = LocalWorkspaceBackend(baseManager, RootfsInstaller(baseManager), File(base, "tmp-cli"), null)
        val spyBackend = Proxy.newProxyInstance(
            me.rerere.workspace.WorkspaceBackend::class.java.classLoader,
            arrayOf(me.rerere.workspace.WorkspaceBackend::class.java),
        ) { _, method, args ->
            when (method.name) {
                "writeRootfsText" -> {
                    wrotePrompt.set(true)
                    throw AssertionError("Must not write local prompt file for remote workspace CLI")
                }
                "openSubprocess" -> {
                    spawnedSubprocess.set(true)
                    throw AssertionError("Must not spawn subprocess for remote workspace CLI")
                }
                else -> method.invoke(localBackend, *(args ?: emptyArray()))
            }
        } as me.rerere.workspace.WorkspaceBackend

        val dataStore = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(base, "settings-cli.preferences_pb") })
        val settings = SettingsStore.forTesting(dataStore, MutationRuntime(File(base, "mut-cli"), File(base, "res-cli")), scope)
        val repository = WorkspaceRepository(
            dao = wsDao,
            manager = spyBackend,
            settingsStore = settings,
            runtimeGate = WorkspaceRuntimeGate(joinTimeoutMillis = 2_000L),
        )
        val fakeContext = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
            override fun registerComponentCallbacks(callback: android.content.ComponentCallbacks?) = Unit
            override fun getResources(): android.content.res.Resources =
                @Suppress("DEPRECATION")
                object : android.content.res.Resources(null, null, null) {
                    override fun getString(id: Int): String = "CLI mode is not supported on remote workspaces"
                }
        }
        val acpManager = me.rerere.rikkihub.data.cli.AcpSessionManager(fakeContext, repository, me.rerere.rikkihub.data.cli.CliHistory(File(base, "antihistory")))
        val agent = me.rerere.rikkihub.data.cli.CliAgent(
            id = "test-cli",
            name = "Test CLI",
            executable = "test-cli",
            args = listOf("--prompt-file", me.rerere.rikkihub.data.cli.CliAgent.PROMPT_FILE_PLACEHOLDER),
            envVars = emptyList(),
            loginCommand = "",
            installCommand = "",
        )
        try {
            acpManager.withAgent(
                me.rerere.rikkihub.data.cli.CliLaunch(
                    conversationId = kotlin.uuid.Uuid.random(),
                    agent = agent,
                    workspaceId = wsRow.id,
                    filesScope = null,
                    cwd = "/workspace",
                    promptFileText = "system prompt",
                ),
            ) {
                fail("Should never enter withAgent block on remote workspace")
            }
            fail("Expected CliRemoteWorkspaceUnsupportedException for remote workspace CLI")
        } catch (_: me.rerere.rikkihub.data.cli.CliRemoteWorkspaceUnsupportedException) {
            // expected
        }
        assertFalse("Prompt file must never be written for remote workspace", wrotePrompt.get())
        assertFalse("Subprocess must never be spawned for remote workspace", spawnedSubprocess.get())
    }

    @Test
    fun `config patch and publication detect remoteEnabled transition as structural`() {
        val before = WorkspaceEntity(
            id = "w1", name = "Test", root = "w1",
            shellStatus = WorkspaceShellStatus.DISABLED.name,
            createdAt = 1L, updatedAt = 1L, remoteEnabled = false,
        )
        val after = before.copy(remoteEnabled = true)
        val patch = WorkspaceConfigPatch.diff(before, after)
        assertTrue(patch.hasChanges)
        assertEquals(true, patch.remoteEnabled)

        val spec = workspaceConfigChangeSpec(before, after)
        assertNotNull(spec)
        assertEquals(WorkspaceChangeSpec.structural(), spec)
    }

    @Test
    fun `remote book workspace requires manual initialization and supports missing chapter completion`() = runBlocking {
        val remoteRow = WorkspaceEntity(
            id = "wr", name = "远程小说", root = "wr",
            shellStatus = WorkspaceShellStatus.DISABLED.name,
            createdAt = 1L, updatedAt = 1L, bookMode = true, remoteEnabled = true,
        )
        val localRow = WorkspaceEntity(
            id = "wl", name = "本地小说", root = "wl",
            shellStatus = WorkspaceShellStatus.DISABLED.name,
            createdAt = 1L, updatedAt = 1L, bookMode = true, remoteEnabled = false,
        )
        val remoteFiles = File(base, "wr/files").apply { mkdirs() }
        val localFiles = File(base, "wl/files").apply { mkdirs() }
        File(remoteFiles, "第1章.md").writeText("第一章已有正文")

        val dao = Proxy.newProxyInstance(WorkspaceDAO::class.java.classLoader, arrayOf(WorkspaceDAO::class.java)) { _, method, args ->
            when (method.name) {
                "getById" -> when (args[0]) {
                    "wr" -> remoteRow
                    "wl" -> localRow
                    else -> null
                }
                else -> error("Unexpected DAO method: ${method.name}")
            }
        } as WorkspaceDAO

        val dataStore = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(base, "settings.preferences_pb") })
        val settings = SettingsStore.forTesting(dataStore, MutationRuntime(File(base, "mutation"), File(base, "restore")), scope)
        val manager = WorkspaceManager(base)
        val repository = WorkspaceRepository(
            dao = dao,
            manager = LocalWorkspaceBackend(manager, RootfsInstaller(manager), File("/nonexistent"), null),
            settingsStore = settings,
            runtimeGate = WorkspaceRuntimeGate(joinTimeoutMillis = 2_000L),
        )
        val store = BookStore(repository, File(base, "book-cache"))

        // Remote book without .book/book.json must fail cleanly with UNINITIALIZED instead of auto-creating.
        try {
            store.open("wr")
            fail("Expected BookManifestException(UNINITIALIZED)")
        } catch (e: BookManifestException) {
            assertEquals(BookManifestException.Reason.UNINITIALIZED, e.reason)
        }
        assertFalse(File(remoteFiles, ".book/book.json").exists())

        // Manual initialize creates .book/book.json, .book/chapters, .book/branches and scans existing files.
        val initialized = store.initialize("wr")
        assertTrue(File(remoteFiles, ".book/book.json").isFile)
        assertTrue(File(remoteFiles, ".book/chapters").isDirectory)
        assertTrue(File(remoteFiles, ".book/branches").isDirectory)
        assertEquals(listOf("第1章.md"), initialized.entries.map { it.path })

        // Add a missing chapter reference in manifest and verify initializeMissingFiles only creates missing file.
        store.edit("wr") { book ->
            book.manifest.addChapters(
                listOf(me.rerere.rikkihub.data.book.BookChapter(BookManifest.newId(), "sub/第2章.md", "第二章")),
                afterId = book.entries.first().id,
            )
        }
        assertTrue(store.open("wr").entries.first { it.path == "sub/第2章.md" }.missing)
        val filled = store.initializeMissingFiles("wr")
        assertEquals(listOf("sub/第2章.md"), filled.createdPaths)
        assertTrue(File(remoteFiles, "sub/第2章.md").isFile)
        assertEquals("", File(remoteFiles, "sub/第2章.md").readText())
        assertEquals("第一章已有正文", File(remoteFiles, "第1章.md").readText())

        // Local workspace preserves legacy automatic initialization.
        val localBook = store.open("wl")
        assertTrue(File(localFiles, ".book/book.json").isFile)
        assertEquals(0, localBook.entries.size)
    }

    @Test
    fun `1A-8 disableRemote clears remote sync state while preserving remote history`() = runBlocking {
        val wsRow = WorkspaceEntity(
            id = "ws-sync-clear", name = "RemoteBook", root = "ws-sync-clear",
            shellStatus = WorkspaceShellStatus.DISABLED.name,
            createdAt = 1L, updatedAt = 1L, remoteEnabled = true, bookMode = true,
        )
        val wsMap = java.util.concurrent.ConcurrentHashMap<String, WorkspaceEntity>().apply { put(wsRow.id, wsRow) }
        val wsDao = object : WorkspaceDAO {
            override fun listFlow() = kotlinx.coroutines.flow.flowOf(wsMap.values.toList())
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
            override suspend fun setRemoteEnabled(id: String, enabled: Boolean, updatedAt: Long): Int {
                wsMap[id]?.let { wsMap[id] = it.copy(remoteEnabled = enabled, updatedAt = updatedAt) }
                return 1
            }
            override suspend fun setHarnessMinimal(id: String, enabled: Boolean, updatedAt: Long): Int {
                wsMap[id]?.let { wsMap[id] = it.copy(harnessMinimal = enabled, updatedAt = updatedAt) }
                return 1
            }
            override suspend fun setFreehand(id: String, enabled: Boolean, updatedAt: Long): Int {
                wsMap[id]?.let { wsMap[id] = it.copy(freehand = enabled, updatedAt = updatedAt) }
                return 1
            }
            override suspend fun setCodemodeMode(id: String, mode: String, updatedAt: Long): Int {
                wsMap[id]?.let { wsMap[id] = it.copy(codemodeMode = mode, updatedAt = updatedAt) }
                return 1
            }
            override suspend fun setCodemodeApproval(id: String, approval: String, updatedAt: Long): Int {
                wsMap[id]?.let { wsMap[id] = it.copy(codemodeApproval = approval, updatedAt = updatedAt) }
                return 1
            }
            override suspend fun updateLinuxRuntimeId(id: String, runtimeId: String?, updatedAt: Long): Int {
                wsMap[id]?.let { wsMap[id] = it.copy(linuxRuntimeId = runtimeId, updatedAt = updatedAt) }
                return 1
            }
            override suspend fun updateShellStatusForIds(ids: List<String>, shellStatus: String, updatedAt: Long): Int =
                ids.count { id -> wsMap[id]?.let { wsMap[id] = it.copy(shellStatus = shellStatus, updatedAt = updatedAt); true } == true }
            override suspend fun deleteById(id: String) = if (wsMap.remove(id) != null) 1 else 0
        }
        val remoteDao = Proxy.newProxyInstance(
            me.rerere.rikkihub.data.db.dao.WorkspaceRemoteConfigDAO::class.java.classLoader,
            arrayOf(me.rerere.rikkihub.data.db.dao.WorkspaceRemoteConfigDAO::class.java),
        ) { _, method, _ ->
            when (method.name) {
                "deleteByWorkspaceId" -> Unit
                "getRemotePathByWorkspaceId" -> null
                else -> error("Unexpected remoteDao method: ${method.name}")
            }
        } as me.rerere.rikkihub.data.db.dao.WorkspaceRemoteConfigDAO

        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val secretStore = WorkspaceRemoteSecretStore(
            secretsDir = File(base, "secrets-disable"),
            keyProvider = object : WorkspaceRemoteSecretStore.SecretKeyProvider {
                override fun getOrCreateKey(): SecretKey = key
            },
        )
        val dataStore = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(base, "settings-disable.preferences_pb") })
        val settings = SettingsStore.forTesting(dataStore, MutationRuntime(File(base, "mut-disable"), File(base, "res-disable")), scope)
        val manager = WorkspaceManager(File(base, "ws-disable-base"))
        val localBackend = LocalWorkspaceBackend(manager, RootfsInstaller(manager), File(base, "tmp-disable"), null)
        val pool = me.rerere.workspace.ssh.SshConnectionPool(targetProvider = { null })
        val sshBackend = me.rerere.workspace.ssh.SshWorkspaceBackend(pool, localBackend, File(base, "ssh-tmp-disable"))
        val syncedBackend = me.rerere.workspace.ssh.SyncedBookSshBackend(pool, sshBackend, localBackend)
        val repository = WorkspaceRepository(
            dao = wsDao,
            manager = localBackend,
            settingsStore = settings,
            runtimeGate = WorkspaceRuntimeGate(joinTimeoutMillis = 2_000L),
            syncedBookBackend = syncedBackend,
        )
        val service = WorkspaceRemoteService(wsDao, remoteDao, secretStore, pool, repository)
        try {
            val mirrorParent = syncedBackend.filesDir(wsRow.root).parentFile!!
            mirrorParent.mkdirs()
            val syncStateFile = File(mirrorParent, ".remote_sync_state.json").apply {
                writeText("""{"remoteBase":"/novel","anchorMtimeSec":1,"entries":{}}""")
            }
            val historyMarker = File(mirrorParent, "history/keep.txt").apply {
                parentFile?.mkdirs()
                writeText("preserve remote book history")
            }

            service.disableRemote(wsRow.id, clearCredentials = false)

            assertFalse("disableRemote must clear .remote_sync_state.json", syncStateFile.exists())
            assertTrue("disableRemote must preserve remote book history", historyMarker.isFile)
        } finally {
            pool.closeAll()
        }
    }
}
