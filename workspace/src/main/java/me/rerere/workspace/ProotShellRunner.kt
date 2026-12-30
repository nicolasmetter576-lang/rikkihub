package me.rerere.workspace

import android.os.ParcelFileDescriptor
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlin.concurrent.thread

data class WorkspaceBindMount(
    val source: File,
    val target: String,
    /**
     * required = true 时 source 缺失会让 [ProotLauncher.buildCommand] 直接报错,
     * 而不是像可选挂载那样静默跳过 (设备目录用此保证 /device 契约不被 bare 环境吞掉).
     */
    val required: Boolean = false,
) {
    init {
        require(target.startsWith("/")) { "Bind mount target must be absolute: $target" }
        require(!target.contains(":") && !target.contains('\u0000')) {
            "Bind mount target contains invalid character: $target"
        }
        require(!source.path.contains(":") && !source.path.contains('\u0000')) {
            "Bind mount source contains invalid character: ${source.path}"
        }
    }
}

class ProotShellRunner(
    private val nativeLibraryDir: File,
    private val patcher: RootfsPatcher = RootfsPatcher(),
) : WorkspaceShellRunner {
    override fun execute(context: WorkspaceShellContext): WorkspaceCommandResult {
        unavailableReason(context)?.let { reason ->
            return WorkspaceCommandResult(
                exitCode = 127,
                stdout = "",
                stderr = reason,
            )
        }

        val proot = ProotLauncher.prootExecutable(nativeLibraryDir)
        val loader = ProotLauncher.prootLoader(nativeLibraryDir)
        val prootTempDir = File(context.tempDir, WorkspaceManager.PROOT_TEMP_SUBDIR).apply { mkdirs() }
        patchOnce(context.linuxDir)
        val process = ProcessBuilder(buildCommand(context, proot))
            .directory(context.filesDir)
            .redirectErrorStream(false)
            .apply {
                if (context.shellCompatibilityMode) {
                    environment()["PROOT_NO_SECCOMP"] = "1"
                } else {
                    environment().remove("PROOT_NO_SECCOMP")
                }
                ProotLauncher.buildProcessEnv(loader, prootTempDir).forEach { entry ->
                    val separator = entry.indexOf('=')
                    environment()[entry.substring(0, separator)] = entry.substring(separator + 1)
                }
            }
            .start()

        return process.readResult(context.timeoutMillis, context.stdin)
    }

    override fun startBackground(
        context: WorkspaceShellContext,
        logFile: File,
        taskId: String,
        maxLogBytes: Long,
    ): WorkspaceBackgroundCommand {
        WorkspaceBackgroundLog.validateTaskId(taskId)
        require(logFile.name == "$taskId.log") {
            "Background log file name must match taskId ($taskId.log): ${logFile.name}"
        }
        require(maxLogBytes > 0L) { "maxLogBytes must be > 0: $maxLogBytes" }
        unavailableReason(context)?.let { error(it) }

        val ownerDirInput = requireNotNull(logFile.parentFile) {
            "Background log file must reside in an owner-scoped directory"
        }
        val ownerLogDir = WorkspaceBackgroundLog.resolveOwnerLogDir(ownerDirInput, createIfMissing = true)
        val canonicalLogFile = File(ownerLogDir, "$taskId.log")
        val existingBgMounts = context.bindMounts.filter {
            it.target.trimEnd('/') == WorkspaceManager.BACKGROUND_LOG_GUEST_DIR
        }
        val effectiveBindMounts = when {
            existingBgMounts.isEmpty() -> context.bindMounts + WorkspaceBindMount(
                source = ownerLogDir,
                target = WorkspaceManager.BACKGROUND_LOG_GUEST_DIR,
                required = true,
            )
            else -> {
                require(existingBgMounts.size == 1 && existingBgMounts.single().required) {
                    "Background log bind mount must be a single required owner mount"
                }
                require(existingBgMounts.single().source.canonicalFile == ownerLogDir) {
                    "Background log bind mount does not match logFile owner directory"
                }
                context.bindMounts
            }
        }
        val bindMountArg = "${ownerLogDir.absolutePath}:${WorkspaceManager.BACKGROUND_LOG_GUEST_DIR}"

        val proot = ProotLauncher.prootExecutable(nativeLibraryDir)
        val loader = ProotLauncher.prootLoader(nativeLibraryDir)
        val prootTempDir = File(context.tempDir, WorkspaceManager.PROOT_TEMP_SUBDIR).apply { mkdirs() }
        patchOnce(context.linuxDir)

        val fullCommand = buildCommand(
            context = context,
            proot = proot,
            bindMounts = effectiveBindMounts,
            extraInnerEnv = listOf(ProotProcessIdentity.cmdlineTaskToken(taskId)),
        )
        val envVars = buildList {
            addAll(ProotLauncher.buildProcessEnv(loader, prootTempDir))
            if (context.shellCompatibilityMode) {
                add(ProotLauncher.PROOT_NO_SECCOMP_ENV)
            }
        }

        // Claim the log file exclusively (CREATE_NEW | NOFOLLOW_LINKS) before spawning any process.
        val logChannel = WorkspaceBackgroundLog.createExclusiveLogChannel(canonicalLogFile)
        var controlPfd: ParcelFileDescriptor? = null
        var outputPfd: ParcelFileDescriptor? = null
        var rawOutputFd = -1
        var supervisorPid = -1
        try {
            val outResult = IntArray(4)
            val rc = WorkspaceBackgroundJni.createBackgroundSupervisor(
                cmd = proot.absolutePath,
                cwd = context.filesDir.absolutePath,
                args = fullCommand.drop(1).toTypedArray(),
                envVars = envVars.toTypedArray(),
                outResult = outResult,
            )
            if (rc != 0) {
                throw IOException("Failed to start PRoot background supervisor (errno=${-rc})")
            }
            supervisorPid = outResult[0]
            val prootPid = outResult[1]
            rawOutputFd = outResult[3]
            controlPfd = ParcelFileDescriptor.adoptFd(outResult[2])
            outputPfd = ParcelFileDescriptor.adoptFd(rawOutputFd)
            rawOutputFd = -1
            return ProotBackgroundCommand(
                taskId = taskId,
                logFile = canonicalLogFile,
                logPath = WorkspaceBackgroundLog.guestLogPath(taskId),
                supervisorPid = supervisorPid,
                prootPid = prootPid,
                controlPfd = controlPfd,
                outputPfd = outputPfd,
                logChannel = logChannel,
                bindMountArg = bindMountArg,
                maxLogBytes = maxLogBytes,
            )
        } catch (t: Throwable) {
            // Send explicit kill byte before closing control pipe so supervisor stops PRoot immediately.
            controlPfd?.let { pfd ->
                runCatching {
                    ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { out ->
                        out.write('K'.code)
                        out.flush()
                    }
                }.onFailure {
                    runCatching { pfd.close() }
                }
            }
            runCatching { outputPfd?.close() }
            if (rawOutputFd >= 0) {
                runCatching { ParcelFileDescriptor.adoptFd(rawOutputFd).close() }
            }
            runCatching { logChannel.close() }
            runCatching {
                val path = canonicalLogFile.toPath()
                if (!Files.isSymbolicLink(path)) Files.deleteIfExists(path)
            }
            if (supervisorPid > 0) {
                val pidToReap = supervisorPid
                thread(name = "bg-supervisor-reap-abort-$pidToReap", isDaemon = true) {
                    runCatching { WorkspaceBackgroundJni.waitForSupervisor(pidToReap) }
                }
            }
            throw t
        }
    }

    private fun unavailableReason(context: WorkspaceShellContext): String? {
        if (!WorkspaceManager.isUsableRootfs(context.linuxDir)) {
            return "Rootfs is not installed"
        }
        val proot = ProotLauncher.prootExecutable(nativeLibraryDir)
        if (!proot.isFile) {
            return "proot executable not found: ${proot.absolutePath}"
        }
        val loader = ProotLauncher.prootLoader(nativeLibraryDir)
        if (!loader.isFile) {
            return "proot loader not found: ${loader.absolutePath}"
        }
        return null
    }

    /**
     * patch 是对同一 rootfs 的幂等修正, 同一 linuxDir 只做一次,
     * 避免每条 shell 命令都重扫一遍 etc/ 下的一组文件。
     * 判重、修补与写标记全部在路径锁内完成，避免线程 B 跳过未完成的修补抢跑启动 PRoot。
     */
    private fun patchOnce(linuxDir: File) {
        val key = canonicalKey(linuxDir)
        if (key in patchedLinuxDirs) return
        RootfsPatcher.withPatchLock(linuxDir) {
            if (key !in patchedLinuxDirs) {
                patcher.patch(linuxDir)
                patchedLinuxDirs.add(key)
            }
        }
    }

    private fun buildCommand(
        context: WorkspaceShellContext,
        proot: File,
        bindMounts: List<WorkspaceBindMount> = context.bindMounts,
        extraInnerEnv: List<String> = emptyList(),
    ): List<String> = ProotLauncher.buildCommand(
        proot = proot,
        filesDir = context.filesDir,
        linuxDir = context.linuxDir,
        cwd = context.prootCwd(),
        // manager 已把 deviceMounts 合进 bindMounts; 这里再合一次 + distinct
        // 保证直接构造 context 的调用方也不会漏掉 required 的设备挂载
        bindMounts = (bindMounts + context.deviceMounts.map { it.toBindMount() }).distinct(),
        workspaceBinds = context.filesScope?.let {
            WorkspaceFilesScope.workspaceBinds(context.filesDir, context.tempDir, it)
        },
        // 非交互执行约定, 抑制各类 CLI 的交互行为 (确认提示/分页器/颜色转义)
        innerEnv = listOf(
            "CI=true",
            "NO_COLOR=1",
            "PAGER=cat",
        ) + extraInnerEnv,
        // 命令通过位置参数传入, 避免任何转义; eval "$2" 对命令文本只求值一次, 等价于 bash -c "$cmd"
        command = listOf(
            WorkspaceManager.rootfsShell(context.linuxDir),
            "-l",
            "-c",
            "cd -- \"\$1\" && eval \"\$2\"",
            "rikkihub",
            context.prootCwd(),
            context.command,
        ),
    )

    private fun WorkspaceShellContext.prootCwd(): String {
        val normalized = cwd.trim().trim('/')
        return if (normalized.isBlank()) {
            WorkspaceManager.ROOTFS_WORKSPACE_DIR
        } else {
            "${WorkspaceManager.ROOTFS_WORKSPACE_DIR}/$normalized"
        }
    }

    companion object {
        private val patchedLinuxDirs: MutableSet<String> = ConcurrentHashMap.newKeySet()

        private fun canonicalKey(linuxDir: File): String =
            runCatching { linuxDir.canonicalPath }.getOrDefault(linuxDir.absolutePath)

        fun invalidatePatchedLinuxDir(linuxDir: File) {
            patchedLinuxDirs.remove(canonicalKey(linuxDir))
            patchedLinuxDirs.remove(linuxDir.absolutePath)
        }
    }
}
