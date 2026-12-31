package me.rerere.rikkihub.data.freehand

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.ToolExecutionContext
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.testChatModel
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDaoUpdateTest.FakeWorkspaceDAO
import me.rerere.rikkihub.data.db.dao.WorkspaceRemoteConfigDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceRemoteConfigEntity
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.ssh.SshConnectionPool
import me.rerere.workspace.ssh.SshEndpointConfig
import me.rerere.workspace.ssh.SshSecret
import me.rerere.workspace.ssh.SshTarget
import me.rerere.workspace.ssh.SshWorkspaceBackend
import org.apache.sshd.server.Environment
import org.apache.sshd.server.ExitCallback
import org.apache.sshd.server.SshServer
import org.apache.sshd.server.auth.password.PasswordAuthenticator
import org.apache.sshd.server.channel.ChannelSession
import org.apache.sshd.server.command.Command
import org.apache.sshd.server.command.CommandFactory
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider
import org.apache.sshd.sftp.server.SftpSubsystemFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

/** The same edit rules as on the phone, through a real SSH/SFTP server that runs real commands. */
class FreehandSshEditTest {
    @get:Rule val tmp = TemporaryFolder()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val messages = listOf(UIMessage.user("old"), UIMessage.assistant("history"), UIMessage.user("do work"))
    private val edit = """sed -i 's/history/short/' "${'$'}FREEHAND_DIR/transcript.json""""
    private lateinit var sshd: SshServer
    private lateinit var pool: SshConnectionPool
    private lateinit var row: WorkspaceEntity
    private lateinit var runtime: FreehandBashExecutor

    @Before fun setup() = runBlocking {
        sshd = SshServer.setUpDefaultServer().apply {
            host = "127.0.0.1"
            port = 0
            keyPairProvider = SimpleGeneratorHostKeyProvider(File(tmp.root, "hostkey.ser").toPath())
            passwordAuthenticator = PasswordAuthenticator { user, pass, _ -> user == "tester" && pass == "secret" }
            subsystemFactories = listOf(SftpSubsystemFactory.Builder().build())
            commandFactory = CommandFactory { _, command -> ShellCommand(command) }
        }
        sshd.start()
        val secret = SshSecret.Password("secret")
        var config = SshEndpointConfig("127.0.0.1", sshd.port, "tester", remotePath = tmp.newFolder("project").canonicalPath)
        pool = SshConnectionPool({ SshTarget(config, secret) })
        config = config.copy(trustedFingerprint = pool.probeAndBrowse(config, secret, acceptNewHostKey = true).fingerprint)
        val manager = WorkspaceManager(tmp.newFolder("workspaces"))
        val local = LocalWorkspaceBackend(manager, RootfsInstaller(manager), tmp.root, null)
        val dao = FakeWorkspaceDAO()
        val id = Uuid.random()
        row = WorkspaceEntity(id.toString(), "pc", "pc", createdAt = 1, updatedAt = 2, backendKind = me.rerere.workspace.ssh.WorkspaceBackendKind.SSH_DIRECT, freehand = true)
        dao.insert(row)
        val settings = SettingsStore.forTesting(
            PreferenceDataStoreFactory.create(scope = scope) { File(tmp.root, "settings.preferences_pb") },
            MutationRuntime(File(tmp.root, "mutation"), File(tmp.root, "restore.marker")), scope,
        )
        val repo = WorkspaceRepository(dao, local, settings,
            remoteConfigDao = RemoteConfig(WorkspaceRemoteConfigEntity(row.id, config.host, config.port, config.username,
                remotePath = config.remotePath, trustedFingerprint = config.trustedFingerprint, updatedAt = 1)),
            directSsh = SshWorkspaceBackend(pool, local, tmp.newFolder("ssh-tmp")))
        val assistant = Assistant(workspaceId = id)
        runtime = FreehandBashExecutor.create(tmp.root, tmp.root, repo, row,
            Conversation(assistantId = assistant.id, messageNodes = emptyList()), testChatModel(), assistant)
        runtime.preflight()
        runtime.project(messages, "bash")
        Unit
    }

    @After fun cleanup() {
        runBlocking { runtime.close() }
        pool.closeAll()
        runCatching { sshd.stop(true) }
        scope.cancel()
    }

    private suspend fun execute(command: String, seconds: Int = 20) = withContext(runtime) {
        val args = buildJsonObject { put("command", command); put("timeout_s", seconds) }
        val call = UIMessagePart.Tool(Uuid.random().toString(), "bash", args.toString())
        runtime.execute(row.id, args, ToolExecutionContext(call.toolCallId, {}, persistCheckpointCallback = { it(call) }))
    }

    @Test fun finishedEditsAreAdoptedAndTimedOutEditsAreExplained() = runBlocking {
        runtime.beginBatch(messages, "bash")
        execute("$edit; exec sleep 30", seconds = 1)
        assertEquals(FreehandEditDrop.TIMEOUT, runtime.finishBatch(1))
        assertEquals("history", runtime.store.project(messages)[1].toText())

        runtime.beginBatch(messages, "bash")
        execute("""cat "${'$'}FREEHAND_DIR/transcript.json" > /dev/null; exec sleep 30""", seconds = 1)
        assertNull(runtime.finishBatch(1))

        runtime.beginBatch(messages, "bash")
        execute("""rm "${'$'}FREEHAND_DIR/transcript.json"""")
        assertEquals(FreehandEditDrop.INVALID, runtime.finishBatch(1))

        runtime.beginBatch(messages, "bash")
        execute(edit)
        assertEquals(FreehandEditLoaded(3, 3, 0, 0), (runtime.finishBatch(1) as FreehandEditLoaded).copy(tokensBefore = 0, tokensAfter = 0))
        assertEquals("short", runtime.store.project(messages)[1].toText())
    }

    private suspend fun finishAfterDisconnect(command: String): FreehandEditResult? {
        runtime.beginBatch(messages, "bash")
        execute(command)
        sshd.stop(true)
        return runtime.finishBatch(1)
    }

    @Test fun lostConnectionStaysSilentWithoutATranscriptCommand() = runBlocking {
        assertNull(finishAfterDisconnect("true"))
    }

    @Test fun lostConnectionSaysAnEditCouldNotBeRead() = runBlocking {
        assertEquals(FreehandEditDrop.UNREADABLE, finishAfterDisconnect(edit))
    }

    private class RemoteConfig(private val config: WorkspaceRemoteConfigEntity) : WorkspaceRemoteConfigDAO {
        override fun observeByWorkspaceId(workspaceId: String): Flow<WorkspaceRemoteConfigEntity?> = flowOf(config)
        override fun observeAll() = flowOf(listOf(config))
        override suspend fun getByWorkspaceId(workspaceId: String) = config
        override suspend fun getRemotePathByWorkspaceId(workspaceId: String) = config.remotePath
        override suspend fun getAll() = listOf(config)
        override suspend fun upsert(entity: WorkspaceRemoteConfigEntity) = error("unused")
        override suspend fun updateTrustedHostKey(workspaceId: String, fingerprint: String, keyType: String?, updatedAt: Long) = error("unused")
        override suspend fun deleteByWorkspaceId(workspaceId: String) = error("unused")
    }

    private class ShellCommand(private val command: String) : Command {
        private lateinit var input: InputStream
        private lateinit var output: OutputStream
        private lateinit var err: OutputStream
        private lateinit var exit: ExitCallback
        private var process: Process? = null

        override fun setInputStream(`in`: InputStream) { input = `in` }
        override fun setOutputStream(out: OutputStream) { output = out }
        override fun setErrorStream(err: OutputStream) { this.err = err }
        override fun setExitCallback(callback: ExitCallback) { exit = callback }

        override fun start(channel: ChannelSession, env: Environment) {
            val proc = ProcessBuilder("/bin/sh", "-c", command).start().also { process = it }
            proc.outputStream.close()
            val drains = listOf(proc.inputStream to output, proc.errorStream to err).map { (from, to) ->
                thread(isDaemon = true) { runCatching { from.use { it.copyTo(to) }; to.flush() } }
            }
            thread(isDaemon = true) {
                val code = proc.waitFor()
                drains.forEach { it.join(1000) }
                exit.onExit(code)
            }
        }

        override fun destroy(channel: ChannelSession) {
            process?.destroyForcibly()
        }
    }
}
