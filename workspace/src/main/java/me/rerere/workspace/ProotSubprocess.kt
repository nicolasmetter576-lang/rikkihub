package me.rerere.workspace

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * A long-lived program inside the workspace rootfs on three plain pipes (no PTY: no echo, no
 * line discipline, stderr kept apart), e.g. an ACP agent speaking JSON-RPC on stdio.
 * [command] runs through the rootfs login shell, so `~/.profile` PATH additions apply, with
 * `~/.local/bin` prepended; anything the profile prints goes to stderr, never to stdout.
 */
data class WorkspaceSubprocessRequest(
    val command: List<String>,
    /** Guest working directory; null = the files scope root, or `/workspace`. */
    val cwd: String? = null,
    /** Extra variables inside the container (after the fixed non-interactive ones). */
    val env: Map<String, String> = emptyMap(),
    val mounts: WorkspaceMountSelection = WorkspaceMountSelection(),
    val shellCompatibilityMode: Boolean = false,
    val patchOptions: RootfsPatchOptionsSpec = RootfsPatchOptionsSpec(),
    /** Binds for this process only (not in the shared mount table), e.g. a conversation's history folder. */
    val extraBinds: List<WorkspaceBindMount> = emptyList(),
    /**
     * When true (shared-container pure-chat mode), mounts an isolated empty directory at `/workspace`
     * so the host workspace's real `filesDir` is never exposed to the container process.
     */
    val isolatedEmptyWorkspace: Boolean = false,
    /**
     * Explicit host directory mounted at `/workspace` (used by standalone shared runtime pure-chat /
     * env setup so ACP, `!command`, and setup each own a distinct workspace tree).
     */
    val explicitWorkspaceDir: File? = null,
    val freehandMountIsolation: Boolean = false,
    /** Private, per-launch host directory named after a verified local Antigravity session. */
    val agyRevisionInbox: File? = null,
) {
    init {
        require(command.isNotEmpty()) { "Subprocess command is required" }
    }
}

/**
 * A running [WorkspaceSubprocessRequest]. One waiter thread reaps the process; [close] is the
 * staged shutdown: stdin EOF, then SIGTERM after [TERM_AFTER_MS], then SIGKILL after [KILL_AFTER_MS].
 */
interface WorkspaceSubprocess : AutoCloseable {
    val stdin: OutputStream
    val stdout: InputStream
    val stderr: InputStream
    val exitCode: Int?
    val isAlive: Boolean

    suspend fun awaitExit(): Int

    /** True once the process has exited (it is not killed here; call [close] first). */
    suspend fun awaitClosed(timeoutMillis: Long): Boolean

    companion object {
        const val TERM_AFTER_MS = 500L
        const val KILL_AFTER_MS = 3_000L

        operator fun invoke(process: Process): WorkspaceSubprocess = ProcessWorkspaceSubprocess(process)

        /**
         * `sh -c` (no profile) parks the clean stdout on fd 3 and points fd 1 at stderr, then
         * execs the login shell, so profile output lands on stderr; the login shell restores
         * fd 1 and execs the program. The program and its arguments travel as positional
         * parameters, never through shell quoting.
         */
        internal const val LAUNCH_SCRIPT =
            "sh_=\$1; shift; exec 3>&1 1>&2; exec \"\$sh_\" -lc " +
                "'export PATH=\"\$HOME/.local/bin:\$PATH\"; exec 1>&3 3>&-; exec \"\$@\"' rikkihub \"\$@\""

        /** argv that runs [command] through [loginShell] as described in [LAUNCH_SCRIPT]. */
        fun launchCommand(loginShell: String, command: List<String>): List<String> =
            listOf("/bin/sh", "-c", LAUNCH_SCRIPT, "sh", loginShell) + command

        // Fixed variables for a program driven over pipes: no colours, pager or prompts.
        private val NON_INTERACTIVE_ENV = listOf("TERM=dumb", "NO_COLOR=1", "PAGER=cat", "CI=true")

        internal fun buildStartCommand(
            proot: File,
            filesDir: File,
            linuxDir: File,
            tempDir: File,
            shell: String,
            bindMounts: List<WorkspaceBindMount>,
            request: WorkspaceSubprocessRequest,
        ): Pair<List<String>, File> {
            val scope = if (request.isolatedEmptyWorkspace || request.explicitWorkspaceDir != null) null else request.mounts.filesScope
            val (workspaceBinds, processWorkingDir) = when {
                request.explicitWorkspaceDir != null -> {
                    val explicitDir = request.explicitWorkspaceDir.apply { mkdirs() }.canonicalFile
                    listOf(WorkspaceBindMount(explicitDir, WorkspaceManager.ROOTFS_WORKSPACE_DIR, required = true)) to explicitDir
                }
                request.isolatedEmptyWorkspace -> {
                    val emptyDir = File(tempDir, "cli-empty-workspace").apply { mkdirs() }.canonicalFile
                    listOf(WorkspaceBindMount(emptyDir, WorkspaceManager.ROOTFS_WORKSPACE_DIR, required = true)) to emptyDir
                }
                else -> {
                    scope?.let { WorkspaceFilesScope.workspaceBinds(filesDir, tempDir, it) } to filesDir
                }
            }
            val effectiveCwd = when {
                request.isolatedEmptyWorkspace -> WorkspaceManager.ROOTFS_WORKSPACE_DIR
                request.explicitWorkspaceDir != null -> request.cwd ?: WorkspaceManager.ROOTFS_WORKSPACE_DIR
                else -> request.cwd ?: scope?.let(WorkspaceFilesScope::guestPath) ?: WorkspaceManager.ROOTFS_WORKSPACE_DIR
            }
            val mounts = bindMounts + request.extraBinds
            val revision = request.agyRevisionInbox?.let { root ->
                require(root.isAbsolute && root.canonicalFile == root && UUID.fromString(root.name).toString() == root.name)
                require(root.list()?.toSet() == setOf("inbox", "notices"))
                val exposed = listOf(linuxDir, processWorkingDir) + mounts.map { it.source } +
                    workspaceBinds.orEmpty().map { it.source }
                require(exposed.none { root.toPath().startsWith(it.canonicalFile.toPath()) })
                val inbox = File(root, "inbox")
                for (dir in listOf(inbox, File(root, "notices"))) {
                    require(dir.canonicalFile == dir && dir.list()?.isEmpty() == true)
                }
                val target = "/root/.gemini/antigravity-cli/brain/${root.name}/.system_generated/messages"
                require(mounts.none { it.target.trimEnd('/') == target || it.target.startsWith("$target/") })
                WorkspaceBindMount(inbox, target, required = true)
            }
            val args = ProotLauncher.buildCommand(
                proot = proot,
                filesDir = filesDir,
                linuxDir = linuxDir,
                cwd = effectiveCwd,
                bindMounts = if (revision == null) mounts else mounts + revision,
                workspaceBinds = workspaceBinds,
                innerEnv = listOf("USER=root", "SHELL=$shell") + NON_INTERACTIVE_ENV +
                    request.env.map { (key, value) -> "$key=$value" },
                command = launchCommand(shell, request.command),
            )
            return args to processWorkingDir
        }

        fun start(
            nativeLibraryDir: File,
            filesDir: File,
            linuxDir: File,
            tempDir: File,
            bindMounts: List<WorkspaceBindMount>,
            request: WorkspaceSubprocessRequest,
            patcher: RootfsPatcher = RootfsPatcher(),
        ): WorkspaceSubprocess {
            require(WorkspaceManager.isUsableRootfs(linuxDir)) { "Rootfs is not installed" }
            val revision = request.agyRevisionInbox
            val proot = if (revision == null) ProotLauncher.prootExecutable(nativeLibraryDir)
                else File(nativeLibraryDir, "libproot_agy_exec.so")
            val loader = if (revision == null) ProotLauncher.prootLoader(nativeLibraryDir)
                else File(nativeLibraryDir, "libproot_agy_loader.so")
            require(proot.isFile) { "proot executable not found: ${proot.absolutePath}" }
            require(loader.isFile) { "proot loader not found: ${loader.absolutePath}" }

            if (!request.isolatedEmptyWorkspace && request.explicitWorkspaceDir == null) filesDir.mkdirs()
            val prootTempDir = File(tempDir, WorkspaceManager.PROOT_TEMP_SUBDIR).apply { mkdirs() }
            patcher.patch(linuxDir, RootfsPatchOptions(nameservers = request.patchOptions.nameservers.take(8)))
            val shell = WorkspaceManager.rootfsShell(linuxDir)
            val (args, processWorkingDir) = buildStartCommand(
                proot = proot,
                filesDir = filesDir,
                linuxDir = linuxDir,
                tempDir = tempDir,
                shell = shell,
                bindMounts = bindMounts,
                request = request,
            )
            val process = ProcessBuilder(args)
                .directory(processWorkingDir)
                .redirectErrorStream(false)
                .apply {
                    if (request.shellCompatibilityMode) {
                        environment()["PROOT_NO_SECCOMP"] = "1"
                    } else {
                        environment().remove("PROOT_NO_SECCOMP")
                    }
                    if (revision != null) environment()["RIKKIHUB_AGY_REVISION"] = revision.path
                    ProotLauncher.buildProcessEnv(loader, prootTempDir).forEach { entry ->
                        val separator = entry.indexOf('=')
                        environment()[entry.substring(0, separator)] = entry.substring(separator + 1)
                    }
                }
                .start()
            return ProcessWorkspaceSubprocess(process)
        }
    }
}

private class ProcessWorkspaceSubprocess(private val process: Process) : WorkspaceSubprocess {
    override val stdin: OutputStream get() = process.outputStream
    override val stdout: InputStream get() = process.inputStream
    override val stderr: InputStream get() = process.errorStream

    private val exitSignal = CompletableDeferred<Int>()
    private val closing = AtomicBoolean(false)

    @Volatile
    override var exitCode: Int? = null
        private set

    override val isAlive: Boolean get() = exitCode == null

    init {
        thread(name = "workspace-subprocess-wait", isDaemon = true) {
            val code = process.waitFor()
            exitCode = code
            exitSignal.complete(code)
        }
    }

    override suspend fun awaitExit(): Int = exitSignal.await()

    override suspend fun awaitClosed(timeoutMillis: Long): Boolean =
        withTimeoutOrNull(timeoutMillis) { exitSignal.await() } != null

    override fun close() {
        if (!closing.compareAndSet(false, true)) return
        runCatching { process.outputStream.close() }
        if (exitCode != null) return
        thread(name = "workspace-subprocess-close", isDaemon = true) {
            if (process.waitFor(WorkspaceSubprocess.TERM_AFTER_MS, TimeUnit.MILLISECONDS)) return@thread
            process.destroy()
            if (process.waitFor(WorkspaceSubprocess.KILL_AFTER_MS - WorkspaceSubprocess.TERM_AFTER_MS, TimeUnit.MILLISECONDS)) return@thread
            process.killForcibly()
        }
    }
}
