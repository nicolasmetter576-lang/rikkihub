package me.rerere.workspace.sandbox

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.workspace.BoundedRootfsInputStream
import me.rerere.workspace.MAX_OUTPUT_CHARS
import me.rerere.workspace.WorkspaceCommandResult
import me.rerere.workspace.WorkspaceFileReadLimitExceededException
import me.rerere.workspace.workspaceTempFileName
import okhttp3.Call
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import okio.BufferedSource
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

data class EnvdEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long,
    val modifiedAt: Long,
    val isSymlink: Boolean = false,
    val symlinkTarget: String? = null,
    val mode: Int? = null,
)

/** 沙箱内原子写入选项 */
data class EnvdAtomicWriteOptions(
    /** 目标绝对路径（沙箱内 POSIX 路径，不解释为宿主 File） */
    val targetPath: String,
    /** 允许写入的根目录绝对路径（如 `/home/user` 或 `/`） */
    val allowedRoot: String,
    /** false 时目标已存在则抛 [SandboxFileExistsException] */
    val overwrite: Boolean = true,
    /** 非空时校验目标原文件 SHA-256（64 位小写 hex），不匹配或文件不存在抛 [SandboxRevisionConflictException] */
    val expectedRevision: String? = null,
    /** true 时自动创建缺失父目录（先校验已有最近祖先在 [allowedRoot] 内） */
    val createMissingParents: Boolean = true,
    /** true 时拒绝 [allowedRoot] 到父目录链路中的任意符号链接组件（用于严格创建与 filesScope） */
    val rejectSymlinkParents: Boolean = false,
    val timeoutMillis: Long = DEFAULT_ATOMIC_WRITE_TIMEOUT_MS,
) {
    companion object {
        const val DEFAULT_ATOMIC_WRITE_TIMEOUT_MS = 30_000L
    }
}

data class EnvdAtomicWriteResult(
    val path: String,
    val sizeBytes: Long,
    /** 写入后文件原始字节的 SHA-256（64 位小写 hex），沙箱无哈希工具且为流式写入时可能为 null */
    val revision: String?,
    /** 写入后文件的最后修改时间（毫秒，拿不到时为 0） */
    val modifiedAt: Long = 0L,
)

/** 沙箱内路径不存在，由调用方转换为带展示路径的异常 */
class EnvdNotFoundException(message: String) : SandboxException(message)

/**
 * 沙箱内 envd 数据面客户端：
 * - 命令与目录操作走 Connect RPC v1（`application/connect+json` 五字节帧头流式 / JSON unary）
 * - 文件内容走 `/files`（GET / 单次 multipart 上传）
 * - 仅携带 envd 的 `X-Access-Token` 及旧版所需的用户名 Basic，绝不持有或发送控制面 API Key
 * - 仅在当前活实例实际开启公网访问（[publicAccess] = true）时向用户命令注入 `SANDBOX_HOST`
 */
class E2bEnvd internal constructor(
    http: OkHttpClient,
    scheme: String,
    effectiveDomain: ParsedSandboxDomain,
    private val sandbox: E2bSandbox,
    private val publicAccess: Boolean,
) {
    // 流式命令使用心跳保活判断断线，禁用父级 callTimeout 防止误杀长命令
    private val streamHttp: OkHttpClient = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .readTimeout(KEEPALIVE_SECONDS * 2 + 20, TimeUnit.SECONDS)
        .build()

    private val unaryHttp: OkHttpClient = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(UNARY_CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    private val killHttp: OkHttpClient = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(KILL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .readTimeout(KILL_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        .build()

    val sandboxId: String = validateSandboxId(sandbox.sandboxID)

    /** 经校验的生效域名（规范化 host 或 host:port） */
    val effectiveDomain: String = effectiveDomain.canonical()

    private val sandboxHost: String = "$sandboxId.${this.effectiveDomain}"

    /** 仅活实例开启公网端口时非空，供提示词与调用方拼接 `https://<port>-<host>` */
    val publicSandboxHost: String? = if (publicAccess) sandboxHost else null

    private val baseUrl: HttpUrl = buildValidatedEnvdBaseUrl(scheme, sandboxId, effectiveDomain, ENVD_PORT)

    // envd < 0.4.0 没有默认用户，需显式附带 username=user 与 Basic user:
    private val username: String? = LEGACY_USER.takeIf { sandbox.envdVersion.isOlderThan(DEFAULT_USER_VERSION) }

    private val secretValues: List<String> = listOfNotNull(sandbox.envdAccessToken?.takeIf { it.isNotEmpty() })

    fun stat(path: String): EnvdEntry =
        rpc("filesystem.Filesystem", "Stat", pathMessage(path), mutating = false)
            .getValue("entry").jsonObject.toEntry()

    fun statOrNull(path: String): EnvdEntry? = try {
        stat(path)
    } catch (_: EnvdNotFoundException) {
        null
    }

    fun list(path: String, depth: Int = 1): List<EnvdEntry> {
        val message = buildJsonObject {
            put("path", path)
            put("depth", depth)
        }
        return rpc("filesystem.Filesystem", "ListDir", message, mutating = false)["entries"]?.jsonArray.orEmpty()
            .map { it.jsonObject.toEntry() }
    }

    fun makeDir(path: String) {
        rpc("filesystem.Filesystem", "MakeDir", pathMessage(path), mutating = true)
    }

    /** 删除文件或目录（目录会递归删除） */
    fun remove(path: String) {
        rpc("filesystem.Filesystem", "Remove", pathMessage(path), mutating = true)
    }

    fun download(path: String, output: OutputStream) {
        openDownload(path) { it.copyTo(output) }
    }

    /** 流式打开远端文件输入流并在回调结束后关闭响应 */
    internal fun <T> openDownload(path: String, read: (InputStream) -> T): T =
        streamHttp.newCall(request(filesUrl(path)).get().build()).executeInterruptibly { response ->
            response.use {
                it.requireSuccess()
                it.body.byteStream().use(read)
            }
        }

    /** 流式有界读取文件，超出 [maxBytes] 时抛 [WorkspaceFileReadLimitExceededException] */
    fun <T> downloadBounded(path: String, maxBytes: Long, read: (InputStream) -> T): T {
        require(maxBytes >= 0L) { "maxBytes must not be negative" }
        return streamHttp.newCall(request(filesUrl(path)).get().build()).executeInterruptibly { response ->
            response.use {
                it.requireSuccess()
                val contentLength = it.body.contentLength()
                if (contentLength > maxBytes) {
                    throw WorkspaceFileReadLimitExceededException(maxBytes + 1)
                }
                BoundedRootfsInputStream(it.body.byteStream(), maxBytes).use(read)
            }
        }
    }

    /** 有界读取文件原始字节，超过 [maxBytes] 立即中止避免 OOM */
    fun downloadBytes(path: String, maxBytes: Long): ByteArray {
        require(maxBytes >= 0L) { "maxBytes must not be negative" }
        return streamHttp.newCall(request(filesUrl(path)).get().build()).executeInterruptibly { response ->
            response.use {
                it.requireSuccess()
                val contentLength = it.body.contentLength()
                if (contentLength > maxBytes) {
                    throw SandboxException("File is too large to read: $contentLength bytes (limit $maxBytes)")
                }
                val out = ByteArrayOutputStream()
                val buffer = ByteArray(8192)
                var total = 0L
                it.body.byteStream().use { input ->
                    while (true) {
                        val allowance = (maxBytes - total + 1).coerceAtMost(buffer.size.toLong()).toInt()
                        val read = input.read(buffer, 0, allowance)
                        if (read < 0) break
                        if (read == 0) continue
                        total += read
                        if (total > maxBytes) {
                            throw SandboxException("File is too large to read (limit $maxBytes bytes)")
                        }
                        out.write(buffer, 0, read)
                    }
                }
                out.toByteArray()
            }
        }
    }

    /** 单次 multipart 上传到 [path]；用 OneShotBody 阻止 OkHttp 重放 */
    fun upload(path: String, content: RequestBody) {
        val body = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("file", "file", content)
            .build()
        streamHttp.newCall(request(filesUrl(path)).post(OneShotBody(body)).build()).executeInterruptibly { response ->
            response.use { it.requireSuccess() }
        }
    }

    /**
     * 沙箱内原子写入字节数组：
     * 先上传至唯一 `/tmp` 临时文件，再在沙箱内校验允许根目录、真实父路径、非软链与可选 revision，
     * 跨挂载复制到目标同目录临时文件并保留原权限，最后同目录原子替换，失败清理临时文件。
     */
    fun writeFileAtomically(bytes: ByteArray, options: EnvdAtomicWriteOptions): EnvdAtomicWriteResult {
        val expectedHash = sha256Hex(bytes)
        val result = writeFileAtomically(bytes.toRequestBody(), options)
        return if (result.revision != null) result else result.copy(revision = expectedHash)
    }

    /** 流式版本的沙箱内原子写入（支持大文件导入，同样先经 `/tmp` 暂存再同目录原子替换） */
    fun writeFileAtomically(content: RequestBody, options: EnvdAtomicWriteOptions): EnvdAtomicWriteResult {
        require(options.targetPath.startsWith('/')) { "Sandbox target path must be absolute: ${options.targetPath}" }
        require(options.allowedRoot.startsWith('/')) { "Sandbox allowedRoot must be absolute: ${options.allowedRoot}" }
        options.expectedRevision?.let { rev ->
            require(rev.matches(SHA256_HEX_REGEX)) { "Invalid expectedRevision format" }
        }
        val stagePath = "/tmp/.rikkihub-stage-${UUID.randomUUID()}"
        val siblingName = workspaceTempFileName()
        var uploaded = false
        try {
            upload(stagePath, content)
            uploaded = true
            val result = execInternal(
                args = listOf(
                    "/bin/sh",
                    "-c",
                    ATOMIC_WRITE_SCRIPT,
                    "sh",
                    stagePath,
                    options.targetPath,
                    options.allowedRoot,
                    options.overwrite.toString(),
                    options.expectedRevision.orEmpty(),
                    options.createMissingParents.toString(),
                    siblingName,
                    options.rejectSymlinkParents.toString(),
                ),
                timeoutMillis = options.timeoutMillis,
                stdin = null,
                extraEnv = emptyMap(),
                cwd = null,
                injectSandboxHost = false,
                maxOutputChars = MAX_OUTPUT_CHARS,
            )
            if (result.timedOut) {
                throw SandboxException("Timed out writing ${options.targetPath}")
            }
            when (result.exitCode) {
                0 -> {
                    val parts = result.stdout.trim().split(WHITESPACE_REGEX)
                    val size = parts.getOrNull(0)?.toLongOrNull() ?: 0L
                    val modifiedAt = (parts.getOrNull(1)?.toLongOrNull() ?: 0L) * 1000L
                    val revision = parts.getOrNull(2)?.takeIf { it.matches(SHA256_HEX_REGEX) }
                    return EnvdAtomicWriteResult(
                        path = options.targetPath,
                        sizeBytes = size,
                        revision = revision,
                        modifiedAt = modifiedAt,
                    )
                }
                EXIT_EXISTS -> throw SandboxFileExistsException(options.targetPath)
                EXIT_PARENT_MISSING -> throw EnvdNotFoundException("Parent directory does not exist: ${options.targetPath}")
                EXIT_ESCAPE -> throw SandboxPathEscapeException(options.targetPath)
                EXIT_SYMLINK -> throw SandboxSymlinkException(options.targetPath)
                EXIT_IS_DIR -> throw SandboxException("Target path is a directory: ${options.targetPath}")
                EXIT_CONFLICT -> throw SandboxRevisionConflictException(options.targetPath)
                EXIT_NO_HASH_TOOL -> throw SandboxException(
                    "Sandbox lacks a SHA-256 utility required to verify file revision for ${options.targetPath}"
                )
                else -> {
                    val err = sanitizeSecrets(result.stderr.trim(), secretValues)
                    throw SandboxException(
                        "Failed to write ${options.targetPath} (exit ${result.exitCode})" +
                            if (err.isNotEmpty()) ": $err" else ""
                    )
                }
            }
        } catch (t: Throwable) {
            if (uploaded) {
                // 正常脚本退出时 trap 已删 stage；此处仅在超时强杀或异常中断时尽最大努力清理
                daemon("sandbox-stage-cleanup") { runCatching { remove(stagePath) } }
            }
            throw t
        }
    }

    /**
     * 按位置参数执行 [args]（经独立进程组包装），超时或取消时走独立短请求清理整组子进程并断流。
     * 仅在活实例 [publicAccess] 开启时注入 `SANDBOX_HOST`。
     */
    fun exec(
        args: List<String>,
        timeoutMillis: Long,
        stdin: ByteArray? = null,
        extraEnv: Map<String, String> = emptyMap(),
        maxOutputChars: Int = MAX_OUTPUT_CHARS,
        cwd: String? = null,
    ): WorkspaceCommandResult {
        require(args.isNotEmpty()) { "Command arguments must not be empty" }
        require(timeoutMillis > 0L) { "Command timeout must be positive" }
        return execInternal(
            args = args,
            timeoutMillis = timeoutMillis,
            stdin = stdin,
            extraEnv = extraEnv,
            cwd = cwd,
            injectSandboxHost = publicAccess,
            maxOutputChars = maxOutputChars,
        )
    }

    /**
     * 内部文件算子专用命令执行：走独立进程组与取消清理，强制 `injectSandboxHost = false`，
     * 绝不向内部脚本暴露公网主机名环境变量。
     */
    internal fun execSystem(
        args: List<String>,
        timeoutMillis: Long,
        stdin: ByteArray? = null,
        extraEnv: Map<String, String> = emptyMap(),
        maxOutputChars: Int = MAX_OUTPUT_CHARS,
        cwd: String? = null,
    ): WorkspaceCommandResult {
        require(args.isNotEmpty()) { "Command arguments must not be empty" }
        require(timeoutMillis > 0L) { "Command timeout must be positive" }
        return execInternal(
            args = args,
            timeoutMillis = timeoutMillis,
            stdin = stdin,
            extraEnv = extraEnv,
            cwd = cwd,
            injectSandboxHost = false,
            maxOutputChars = maxOutputChars,
        )
    }

    /**
     * 只读计算沙箱内单个常规文件的 SHA-256（64 位小写 hex）：
     * 强制 `injectSandboxHost = false`、校验 [allowedRoot] 与非软链，遇缺失/非文件/软链/工具缺失或异常返回 null。
     */
    internal fun sha256RegularFileOrNull(
        targetPath: String,
        allowedRoot: String,
        rejectSymlinkParents: Boolean,
        timeoutMillis: Long = DEFAULT_HASH_TIMEOUT_MS,
    ): String? {
        if (!targetPath.startsWith('/') || !allowedRoot.startsWith('/') ||
            '\u0000' in targetPath || '\u0000' in allowedRoot
        ) {
            return null
        }
        val res = execSystem(
            args = listOf(
                "/bin/sh",
                "-c",
                READ_ONLY_SHA256_SCRIPT,
                "sh",
                targetPath,
                allowedRoot,
                rejectSymlinkParents.toString(),
            ),
            timeoutMillis = timeoutMillis,
            maxOutputChars = 256,
        )
        if (res.timedOut || res.truncated || res.exitCode != 0 || res.stderr.isNotEmpty()) {
            return null
        }
        val line = when {
            res.stdout.endsWith("\r\n") -> res.stdout.dropLast(2)
            res.stdout.endsWith("\n") -> res.stdout.dropLast(1)
            else -> return null
        }
        if ('\n' in line || '\r' in line) return null
        val lower = line.lowercase()
        return lower.takeIf { it.matches(SHA256_HEX_REGEX) }
    }

    private fun execInternal(
        args: List<String>,
        timeoutMillis: Long,
        stdin: ByteArray?,
        extraEnv: Map<String, String>,
        cwd: String?,
        injectSandboxHost: Boolean,
        maxOutputChars: Int,
    ): WorkspaceCommandResult {
        val execution = Execution(
            call = newStartCall(
                client = streamHttp,
                args = PROCESS_GROUP_WRAPPER + args,
                timeoutMillis = timeoutMillis,
                stdin = stdin != null,
                extraEnv = extraEnv,
                cwd = cwd,
                injectSandboxHost = injectSandboxHost,
            ),
            stdin = stdin,
            maxOutputChars = maxOutputChars,
        )
        execution.start()
        try {
            execution.awaitStarted()
            val exitCode = try {
                execution.exitCode.get(timeoutMillis, TimeUnit.MILLISECONDS)
            } catch (_: TimeoutException) {
                val cleanupConfirmed = execution.abandonForTimeout()
                return execution.result(
                    exitCode = -1,
                    timedOut = true,
                    cleanupUnconfirmedNote = if (cleanupConfirmed) null else UNCONFIRMED_CLEANUP_NOTE,
                )
            }
            return execution.result(exitCode, timedOut = false, cleanupUnconfirmedNote = null)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (e: InterruptedException) {
            execution.abandonForCancel()
            throw e
        }
    }

    private inner class Execution(
        private val call: Call,
        private val stdin: ByteArray?,
        maxOutputChars: Int,
    ) {
        private val started = CompletableFuture<Int>()
        val exitCode = CompletableFuture<Int>()
        private val stdout = OutputBuffer(maxOutputChars)
        private val stderr = OutputBuffer(maxOutputChars)
        private var abandoned = false
        private var disconnectScheduled = false

        fun start() = daemon("sandbox-exec") {
            try {
                val code = call.execute().use(::readEvents)
                started.complete(0)
                exitCode.complete(code)
            } catch (e: Throwable) {
                started.completeExceptionally(e)
                exitCode.completeExceptionally(e)
            }
        }

        fun awaitStarted() {
            try {
                started.get(START_TIMEOUT_SECONDS, TimeUnit.SECONDS)
            } catch (_: TimeoutException) {
                abandonImmediately()
                throw SandboxException("Timed out waiting for the command to start in the sandbox")
            }
        }

        /** 超时后主动清理进程组并断流；返回是否确认完成了远端终止请求 */
        fun abandonForTimeout(): Boolean {
            val pid = synchronized(this) {
                abandoned = true
                started.getNow(null)
            }
            return if (pid != null && pid > 1) {
                val killed = runCatching { killGroup(pid) }.isSuccess
                call.cancel()
                killed
            } else {
                call.cancel()
                false
            }
        }

        /** 协程/线程取消时异步清理并迅速返回；若尚未收到 pid，等待短窗口以便拿 pid 后清理，超时则直接断流 */
        fun abandonForCancel() {
            val pid = synchronized(this) {
                abandoned = true
                started.getNow(null)
            }
            if (pid != null) {
                killAndDisconnectAsync(pid)
            } else {
                scheduleGraceDisconnect()
            }
        }

        /** awaitStarted 已超时：立即标记放弃并断流 */
        private fun abandonImmediately() {
            val pid = synchronized(this) {
                abandoned = true
                started.getNow(null)
            }
            if (pid != null && pid > 1) {
                killAndDisconnectAsync(pid)
            } else {
                call.cancel()
            }
        }

        fun result(exitCode: Int, timedOut: Boolean, cleanupUnconfirmedNote: String?): WorkspaceCommandResult {
            val outSnap = stdout.snapshot()
            val errSnap = stderr.snapshot()
            val errText = if (cleanupUnconfirmedNote != null) {
                if (errSnap.text.isEmpty()) cleanupUnconfirmedNote else "${errSnap.text}\n$cleanupUnconfirmedNote"
            } else {
                errSnap.text
            }
            return WorkspaceCommandResult(
                exitCode = exitCode,
                stdout = outSnap.text,
                stderr = errText,
                timedOut = timedOut,
                truncated = outSnap.truncated || errSnap.truncated,
                stdoutTruncated = outSnap.truncated,
                stderrTruncated = errSnap.truncated,
            )
        }

        private fun readEvents(response: Response): Int {
            response.requireSuccess()
            val source = response.body.source()
            var result: Int? = null
            while (true) {
                val message = source.readMessage() ?: break
                val event = message["event"]?.jsonObject ?: continue
                event["start"]?.jsonObject?.let { startObj ->
                    onStarted(startObj["pid"]?.jsonPrimitive?.intOrNull ?: 0)
                }
                event["data"]?.jsonObject?.let { data ->
                    data["stdout"]?.jsonPrimitive?.contentOrNull?.let { stdout.append(decodeBase64(it)) }
                    data["stderr"]?.jsonPrimitive?.contentOrNull?.let { stderr.append(decodeBase64(it)) }
                }
                event["end"]?.jsonObject?.let { end ->
                    val endError = end["error"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                    val exited = end["exited"]?.jsonPrimitive?.booleanOrNull
                    val code = end["exitCode"]?.jsonPrimitive?.intOrNull
                    if (endError != null && exited != true && code == null) {
                        throw SandboxException("Sandbox command failed: ${sanitizeSecrets(endError, secretValues)}")
                    }
                    // proto3 JSON 省略零值：未返回 exitCode 表示 0
                    result = code ?: 0
                }
            }
            return result ?: throw SandboxException("Sandbox closed the connection before the command finished")
        }

        private fun onStarted(pid: Int) {
            val shouldKill = synchronized(this) {
                started.complete(pid)
                abandoned
            }
            if (shouldKill) {
                killAndDisconnectAsync(pid)
                return
            }
            // 独立线程写 stdin：命令不读 stdin 时可能阻塞，不能影响事件流读取
            if (pid > 0) {
                val input = stdin ?: return
                daemon("sandbox-stdin") { runCatching { sendStdin(pid, input) } }
            }
        }

        private fun killAndDisconnectAsync(pid: Int) = daemon("sandbox-kill") {
            if (pid > 1) {
                runCatching { killGroup(pid) }
            }
            call.cancel()
        }

        private fun scheduleGraceDisconnect() {
            synchronized(this) {
                if (disconnectScheduled) return
                disconnectScheduled = true
            }
            daemon("sandbox-cancel-grace") {
                val pid = runCatching { started.get(CANCEL_START_GRACE_MS, TimeUnit.MILLISECONDS) }.getOrNull()
                if (pid != null && pid > 1) {
                    runCatching { killGroup(pid) }
                }
                call.cancel()
            }
        }
    }

    private fun sendStdin(pid: Int, stdin: ByteArray) {
        val process = buildJsonObject { put("pid", pid) }
        for (offset in stdin.indices step STDIN_CHUNK_BYTES) {
            val chunk = stdin.copyOfRange(offset, minOf(offset + STDIN_CHUNK_BYTES, stdin.size))
            rpc(
                service = "process.Process",
                method = "SendInput",
                message = buildJsonObject {
                    put("process", process)
                    putJsonObject("input") { put("stdin", Base64.getEncoder().encodeToString(chunk)) }
                },
                mutating = true,
            )
        }
        rpc(
            service = "process.Process",
            method = "CloseStdin",
            message = buildJsonObject { put("process", process) },
            mutating = true,
        )
    }

    /**
     * 独立短请求清理目标进程组：
     * - 校验 pid > 1 且仅当该 pid 确为进程组组长（pgrp == pid）时才发 `kill -KILL -$pid`；
     * - 若进程组尚未建立（或镜像无 setsid），只终止已确认的本次 `$pid`，避免误伤其他进程。
     */
    private fun killGroup(pid: Int) {
        if (pid <= 1) return
        newStartCall(
            client = killHttp,
            args = listOf("/bin/sh", "-c", SAFE_KILL_SCRIPT, "sh", pid.toString()),
            timeoutMillis = KILL_TIMEOUT_MS,
            stdin = false,
            extraEnv = emptyMap(),
            cwd = null,
            injectSandboxHost = false,
        ).execute().use { response ->
            response.requireSuccess()
            val source = response.body.source()
            while (source.readMessage() != null) Unit
        }
    }

    private fun newStartCall(
        client: OkHttpClient,
        args: List<String>,
        timeoutMillis: Long,
        stdin: Boolean,
        extraEnv: Map<String, String>,
        cwd: String?,
        injectSandboxHost: Boolean,
    ): Call {
        val message = buildJsonObject {
            putJsonObject("process") {
                put("cmd", args.first())
                put("args", JsonArray(args.drop(1).map(::JsonPrimitive)))
                if (cwd != null) put("cwd", cwd)
                putJsonObject("envs") {
                    put("CI", "true")
                    put("NO_COLOR", "1")
                    put("PAGER", "cat")
                    extraEnv.forEach { (key, value) ->
                        if (key != SANDBOX_HOST_ENV) put(key, value)
                    }
                    // 仅活实例实际开启公网访问时注入 SANDBOX_HOST；关闭时不注入
                    if (injectSandboxHost) {
                        put(SANDBOX_HOST_ENV, sandboxHost)
                    }
                }
            }
            put("stdin", stdin)
        }
        val payload = message.toString().toByteArray()
        val envelope = Buffer().writeByte(0).writeInt(payload.size).write(payload).readByteArray()
        return client.newCall(
            request(rpcUrl("process.Process", "Start"))
                .header("Connect-Protocol-Version", "1")
                // 服务端兜底超时略大于客户端超时，App 意外被杀时由 envd 收尾
                .header("Connect-Timeout-Ms", (timeoutMillis + SERVER_TIMEOUT_MARGIN_MS).toString())
                .header("Keepalive-Ping-Interval", KEEPALIVE_SECONDS.toString())
                // 防止中间代理攒批压缩导致输出迟滞
                .header("Accept-Encoding", "identity")
                .post(OneShotBody(envelope.toRequestBody(CONNECT_STREAM_MEDIA_TYPE)))
                .build()
        )
    }

    private fun rpc(service: String, method: String, message: JsonObject, mutating: Boolean): JsonObject {
        val body = if (mutating) OneShotBody(message.toBody()) else message.toBody()
        val request = request(rpcUrl(service, method))
            .header("Connect-Protocol-Version", "1")
            .post(body)
            .build()
        return unaryHttp.newCall(request).executeInterruptibly { response ->
            response.use {
                it.requireSuccess()
                val rawBody = it.body.string()
                try {
                    SandboxJson.parseToJsonElement(rawBody).jsonObject
                } catch (_: Exception) {
                    throw SandboxException("Sandbox returned an invalid RPC response")
                }
            }
        }
    }

    private fun pathMessage(path: String) = buildJsonObject { put("path", path) }

    private fun rpcUrl(service: String, method: String): HttpUrl =
        baseUrl.newBuilder().addPathSegment(service).addPathSegment(method).build()

    private fun filesUrl(path: String): HttpUrl =
        baseUrl.newBuilder().addPathSegment("files").addQueryParameter("path", path)
            .apply { username?.let { addQueryParameter("username", it) } }
            .build()

    private fun request(url: HttpUrl): Request.Builder = Request.Builder().url(url).apply {
        sandbox.envdAccessToken?.let { header("X-Access-Token", it) }
        username?.let { header("Authorization", Credentials.basic(it, "")) }
    }

    private fun Response.requireSuccess() {
        if (isSuccessful) return
        redirectError()?.let { throw it }
        val detail = body.string().errorMessage(secretValues)
        throw when (code) {
            502 -> SandboxUnavailableException("Sandbox is not reachable: $detail")
            404 -> EnvdNotFoundException(detail)
            else -> SandboxRequestException(code, detail)
        }
    }

    /** 读一帧 Connect 流式消息（5 字节帧头）；结束帧返回 null，携带 error 时抛出 */
    private fun BufferedSource.readMessage(): JsonObject? {
        if (exhausted()) {
            throw SandboxException("Lost the connection to the sandbox. The command may still be running")
        }
        val flags = readByte().toInt() and 0xFF
        val size = readInt()
        if (flags and COMPRESSED_FRAME_FLAG != 0) {
            throw SandboxException("Compressed Connect stream frames are not supported")
        }
        if (size !in 0..MAX_MESSAGE_BYTES) {
            throw SandboxException("Unexpected response frame size from the sandbox")
        }
        val payload = readUtf8(size.toLong())
        val message = try {
            SandboxJson.parseToJsonElement(payload).jsonObject
        } catch (_: Exception) {
            throw SandboxException("Unexpected non-JSON Connect frame from the sandbox")
        }
        if (flags and END_STREAM_FLAG == 0) return message
        message["error"]?.jsonObject?.let { error ->
            val detail = error["message"]?.jsonPrimitive?.contentOrNull
                ?: error["code"]?.jsonPrimitive?.contentOrNull
            val sanitized = detail?.let { sanitizeSecrets(it, secretValues) } ?: "unknown error"
            throw SandboxException("Sandbox command failed: $sanitized")
        }
        return null
    }

    private fun JsonObject.toEntry(): EnvdEntry {
        val type = string("type")
        val symlinkTarget = string("symlinkTarget")?.takeIf { it.isNotEmpty() }
        return EnvdEntry(
            name = string("name").orEmpty(),
            path = string("path").orEmpty(),
            isDirectory = type == "FILE_TYPE_DIRECTORY",
            size = string("size")?.toLongOrNull() ?: this["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull() ?: 0L,
            modifiedAt = string("modifiedTime")?.let { runCatching { Instant.parse(it).toEpochMilli() }.getOrNull() } ?: 0L,
            isSymlink = type == "FILE_TYPE_SYMLINK" || symlinkTarget != null,
            symlinkTarget = symlinkTarget,
            mode = this["mode"]?.jsonPrimitive?.intOrNull,
        )
    }

    private fun JsonObject.string(name: String): String? = this[name]?.jsonPrimitive?.contentOrNull

    private fun decodeBase64(encoded: String): ByteArray = Base64.getDecoder().decode(encoded)

    private companion object {
        const val ENVD_PORT = 49983
        const val LEGACY_USER = "user"
        const val SANDBOX_HOST_ENV = "SANDBOX_HOST"
        val DEFAULT_USER_VERSION = listOf(0, 4, 0)
        const val KEEPALIVE_SECONDS = 50L
        const val UNARY_CALL_TIMEOUT_SECONDS = 60L
        const val START_TIMEOUT_SECONDS = 60L
        const val CANCEL_START_GRACE_MS = 5_000L
        const val SERVER_TIMEOUT_MARGIN_MS = 15_000L
        const val KILL_TIMEOUT_MS = 10_000L
        const val STDIN_CHUNK_BYTES = 256 * 1024
        const val MAX_MESSAGE_BYTES = 16 * 1024 * 1024
        const val COMPRESSED_FRAME_FLAG = 1
        const val END_STREAM_FLAG = 2
        val CONNECT_STREAM_MEDIA_TYPE = "application/connect+json".toMediaType()
        val SHA256_HEX_REGEX = Regex("[0-9a-f]{64}")
        val WHITESPACE_REGEX = Regex("\\s+")

        const val EXIT_EXISTS = 73
        const val EXIT_PARENT_MISSING = 74
        const val EXIT_ESCAPE = 75
        const val EXIT_SYMLINK = 76
        const val EXIT_IS_DIR = 77
        const val EXIT_CONFLICT = 78
        const val EXIT_NO_HASH_TOOL = 79
        const val DEFAULT_HASH_TIMEOUT_MS = 30_000L

        const val UNCONFIRMED_CLEANUP_NOTE =
            "[sandbox] Command timed out; remote process termination could not be confirmed."

        // 切到独立会话与进程组执行命令（pid 不变）；仅用参数展开解析 pgrp，绝不触碰 "$@"
        val PROCESS_GROUP_WRAPPER = listOf(
            "/bin/sh",
            "-c",
            "pgrp=\"\"; " +
                "if [ -r \"/proc/\$\$/stat\" ]; then " +
                "rest=\$(cat \"/proc/\$\$/stat\" 2>/dev/null || true); " +
                "rest=\${rest##*) }; rest=\${rest#* }; rest=\${rest#* }; pgrp=\${rest%% *}; " +
                "fi; " +
                "if [ \"\$pgrp\" != \"\$\$\" ] && command -v setsid >/dev/null 2>&1; then exec setsid \"\$@\"; fi; " +
                "exec \"\$@\"",
            "sh",
        )

        // 仅在确认 pid > 1 且 pgrp == pid 时按进程组终止，否则仅终止该 pid（不用 -- 以兼容 dash 内置 kill）
        val SAFE_KILL_SCRIPT = """
            pid="${'$'}1"
            case "${'$'}pid" in ''|*[!0-9]*) exit 1 ;; esac
            [ "${'$'}pid" -gt 1 ] || exit 1
            pgrp=""
            if [ -r "/proc/${'$'}pid/stat" ]; then
              rest=${'$'}(cat "/proc/${'$'}pid/stat" 2>/dev/null || true)
              rest=${'$'}{rest##*) }
              rest=${'$'}{rest#* }
              rest=${'$'}{rest#* }
              pgrp=${'$'}{rest%% *}
            fi
            if [ "${'$'}pgrp" = "${'$'}pid" ]; then
              kill -KILL "-${'$'}pid" 2>/dev/null || kill -KILL "${'$'}pid" 2>/dev/null || true
            else
              kill -KILL "${'$'}pid" 2>/dev/null || true
            fi
        """.trimIndent()

        val ATOMIC_WRITE_SCRIPT = """
            set -eu
            STAGE="${'$'}1"
            TARGET="${'$'}2"
            ROOT="${'$'}3"
            OVERWRITE="${'$'}4"
            EXPECTED_REV="${'$'}5"
            CREATE_PARENTS="${'$'}6"
            SIBLING_NAME="${'$'}7"
            REJECT_SYMLINK_PARENTS="${'$'}{8:-false}"
            SIBLING=""
            cleanup() {
              rm -f -- "${'$'}STAGE" 2>/dev/null || true
              if [ -n "${'$'}SIBLING" ]; then rm -f -- "${'$'}SIBLING" 2>/dev/null || true; fi
            }
            trap cleanup EXIT

            calc_sha256() {
              if command -v sha256sum >/dev/null 2>&1; then
                sha256sum -- "${'$'}1" | { read -r h _ && printf '%s\n' "${'$'}h"; }
              elif command -v shasum >/dev/null 2>&1; then
                shasum -a 256 -- "${'$'}1" | { read -r h _ && printf '%s\n' "${'$'}h"; }
              elif command -v openssl >/dev/null 2>&1; then
                openssl dgst -sha256 -r -- "${'$'}1" | { read -r h _ && printf '%s\n' "${'$'}h"; }
              elif command -v python3 >/dev/null 2>&1; then
                python3 -c 'import collections,hashlib,sys; h=hashlib.sha256(); f=open(sys.argv[1],"rb"); collections.deque(map(h.update,iter(lambda: f.read(65536),b"")),maxlen=0); f.close(); print(h.hexdigest())' "${'$'}1"
              else
                return 1
              fi
            }

            is_within_root() {
              p="${'$'}1"
              r="${'$'}2"
              if [ "${'$'}r" = "/" ]; then return 0; fi
              if [ "${'$'}p" = "${'$'}r" ]; then return 0; fi
              case "${'$'}p" in
                "${'$'}r"/*) return 0 ;;
                *) return 1 ;;
              esac
            }

            check_no_symlink_chain() {
              cur="${'$'}1"
              stop="${'$'}2"
              while [ "${'$'}cur" != "${'$'}stop" ] && [ "${'$'}cur" != "/" ]; do
                if [ -L "${'$'}cur" ]; then return 1; fi
                cur=${'$'}(dirname -- "${'$'}cur")
              done
              if [ -L "${'$'}stop" ]; then return 1; fi
              return 0
            }

            if [ ! -f "${'$'}STAGE" ]; then exit 80; fi
            if [ "${'$'}TARGET" = "/" ] || [ "${'$'}TARGET" = "${'$'}ROOT" ]; then exit $EXIT_ESCAPE; fi

            if [ ! -e "${'$'}ROOT" ]; then
              if [ "${'$'}CREATE_PARENTS" != "true" ]; then exit $EXIT_PARENT_MISSING; fi
              mkdir -p -- "${'$'}ROOT"
            fi
            if [ ! -d "${'$'}ROOT" ]; then exit $EXIT_ESCAPE; fi
            if [ "${'$'}REJECT_SYMLINK_PARENTS" = "true" ] && [ -L "${'$'}ROOT" ]; then exit $EXIT_SYMLINK; fi
            REAL_ROOT=${'$'}(cd -P -- "${'$'}ROOT" && pwd -P)

            PARENT=${'$'}(dirname -- "${'$'}TARGET")
            BASE=${'$'}(basename -- "${'$'}TARGET")
            if [ -z "${'$'}BASE" ] || [ "${'$'}BASE" = "." ] || [ "${'$'}BASE" = ".." ]; then exit $EXIT_ESCAPE; fi

            if [ "${'$'}REJECT_SYMLINK_PARENTS" = "true" ]; then
              if ! check_no_symlink_chain "${'$'}PARENT" "${'$'}ROOT"; then exit $EXIT_SYMLINK; fi
            fi

            if [ -e "${'$'}PARENT" ] || [ -L "${'$'}PARENT" ]; then
              if [ ! -d "${'$'}PARENT" ]; then exit $EXIT_PARENT_MISSING; fi
              REAL_PARENT=${'$'}(cd -P -- "${'$'}PARENT" && pwd -P)
              if ! is_within_root "${'$'}REAL_PARENT" "${'$'}REAL_ROOT"; then exit $EXIT_ESCAPE; fi
            else
              if [ "${'$'}CREATE_PARENTS" != "true" ]; then exit $EXIT_PARENT_MISSING; fi
              ANC="${'$'}PARENT"
              while [ "${'$'}ANC" != "/" ] && [ ! -e "${'$'}ANC" ] && [ ! -L "${'$'}ANC" ]; do
                ANC=${'$'}(dirname -- "${'$'}ANC")
              done
              if [ "${'$'}REJECT_SYMLINK_PARENTS" = "true" ] && [ -L "${'$'}ANC" ]; then exit $EXIT_SYMLINK; fi
              if [ ! -d "${'$'}ANC" ]; then exit $EXIT_PARENT_MISSING; fi
              REAL_ANC=${'$'}(cd -P -- "${'$'}ANC" && pwd -P)
              if ! is_within_root "${'$'}REAL_ANC" "${'$'}REAL_ROOT"; then exit $EXIT_ESCAPE; fi
              mkdir -p -- "${'$'}PARENT"
              REAL_PARENT=${'$'}(cd -P -- "${'$'}PARENT" && pwd -P)
              if ! is_within_root "${'$'}REAL_PARENT" "${'$'}REAL_ROOT"; then exit $EXIT_ESCAPE; fi
            fi

            REAL_TARGET="${'$'}REAL_PARENT/${'$'}BASE"
            if [ -L "${'$'}REAL_TARGET" ]; then exit $EXIT_SYMLINK; fi
            if [ -d "${'$'}REAL_TARGET" ]; then exit $EXIT_IS_DIR; fi

            TARGET_EXISTED=0
            if [ -e "${'$'}REAL_TARGET" ]; then
              TARGET_EXISTED=1
              if [ "${'$'}OVERWRITE" != "true" ]; then exit $EXIT_EXISTS; fi
              if [ -n "${'$'}EXPECTED_REV" ]; then
                CUR_REV=${'$'}(calc_sha256 "${'$'}REAL_TARGET") || exit $EXIT_NO_HASH_TOOL
                if [ "${'$'}CUR_REV" != "${'$'}EXPECTED_REV" ]; then exit $EXIT_CONFLICT; fi
              fi
            else
              if [ -n "${'$'}EXPECTED_REV" ]; then exit $EXIT_CONFLICT; fi
            fi

            SIBLING="${'$'}REAL_PARENT/${'$'}SIBLING_NAME"
            if [ -e "${'$'}SIBLING" ] || [ -L "${'$'}SIBLING" ]; then exit 81; fi
            cp -- "${'$'}STAGE" "${'$'}SIBLING"
            if [ "${'$'}TARGET_EXISTED" -eq 1 ]; then
              if ! chmod --reference="${'$'}REAL_TARGET" -- "${'$'}SIBLING" 2>/dev/null; then
                MODE=${'$'}(stat -c '%a' -- "${'$'}REAL_TARGET" 2>/dev/null || true)
                if [ -n "${'$'}MODE" ]; then chmod "${'$'}MODE" -- "${'$'}SIBLING" 2>/dev/null || true; fi
              fi
            fi

            if [ -L "${'$'}REAL_TARGET" ]; then exit $EXIT_SYMLINK; fi
            if [ -d "${'$'}REAL_TARGET" ]; then exit $EXIT_IS_DIR; fi
            if [ -n "${'$'}EXPECTED_REV" ]; then
              if [ ! -e "${'$'}REAL_TARGET" ]; then exit $EXIT_CONFLICT; fi
              CUR_REV=${'$'}(calc_sha256 "${'$'}REAL_TARGET") || exit $EXIT_NO_HASH_TOOL
              if [ "${'$'}CUR_REV" != "${'$'}EXPECTED_REV" ]; then exit $EXIT_CONFLICT; fi
            fi

            if [ "${'$'}OVERWRITE" != "true" ]; then
              if ln -- "${'$'}SIBLING" "${'$'}REAL_TARGET" 2>/dev/null; then
                rm -f -- "${'$'}SIBLING"
                SIBLING=""
              else
                if [ -e "${'$'}REAL_TARGET" ] || [ -L "${'$'}REAL_TARGET" ]; then exit $EXIT_EXISTS; fi
                mv -- "${'$'}SIBLING" "${'$'}REAL_TARGET"
                SIBLING=""
              fi
            else
              mv -f -- "${'$'}SIBLING" "${'$'}REAL_TARGET"
              SIBLING=""
            fi

            SIZE=${'$'}(wc -c < "${'$'}REAL_TARGET")
            MTIME=${'$'}(stat -c '%Y' -- "${'$'}REAL_TARGET" 2>/dev/null || printf '0')
            REV=${'$'}(calc_sha256 "${'$'}REAL_TARGET" 2>/dev/null || true)
            printf '%s %s %s\n' "${'$'}SIZE" "${'$'}MTIME" "${'$'}REV"
        """.trimIndent()

        val READ_ONLY_SHA256_SCRIPT = """
            set -eu
            TARGET="${'$'}1"
            ROOT="${'$'}2"
            REJECT_SYMLINK_PARENTS="${'$'}{3:-false}"

            calc_sha256() {
              if command -v sha256sum >/dev/null 2>&1; then
                sha256sum -- "${'$'}1" | { read -r h _ && printf '%s\n' "${'$'}h"; }
              elif command -v shasum >/dev/null 2>&1; then
                shasum -a 256 -- "${'$'}1" | { read -r h _ && printf '%s\n' "${'$'}h"; }
              elif command -v openssl >/dev/null 2>&1; then
                openssl dgst -sha256 -r -- "${'$'}1" | { read -r h _ && printf '%s\n' "${'$'}h"; }
              elif command -v python3 >/dev/null 2>&1; then
                python3 -c 'import collections,hashlib,sys; h=hashlib.sha256(); f=open(sys.argv[1],"rb"); collections.deque(map(h.update,iter(lambda: f.read(65536),b"")),maxlen=0); f.close(); print(h.hexdigest())' "${'$'}1"
              else
                return 1
              fi
            }

            is_within_root() {
              p="${'$'}1"
              r="${'$'}2"
              if [ "${'$'}r" = "/" ] || [ "${'$'}p" = "${'$'}r" ]; then return 0; fi
              case "${'$'}p" in
                "${'$'}r"/*) return 0 ;;
                *) return 1 ;;
              esac
            }

            check_no_symlink_chain() {
              cur="${'$'}1"
              stop="${'$'}2"
              while [ "${'$'}cur" != "${'$'}stop" ] && [ "${'$'}cur" != "/" ]; do
                if [ -L "${'$'}cur" ]; then return 1; fi
                cur=${'$'}(dirname -- "${'$'}cur")
              done
              if [ -L "${'$'}stop" ]; then return 1; fi
              return 0
            }

            if [ "${'$'}TARGET" = "/" ] || [ "${'$'}TARGET" = "${'$'}ROOT" ]; then exit $EXIT_ESCAPE; fi
            if [ ! -d "${'$'}ROOT" ]; then exit $EXIT_PARENT_MISSING; fi
            if [ "${'$'}REJECT_SYMLINK_PARENTS" = "true" ] && [ -L "${'$'}ROOT" ]; then exit $EXIT_SYMLINK; fi
            REAL_ROOT=${'$'}(cd -P -- "${'$'}ROOT" && pwd -P)

            PARENT=${'$'}(dirname -- "${'$'}TARGET")
            BASE=${'$'}(basename -- "${'$'}TARGET")
            if [ -z "${'$'}BASE" ] || [ "${'$'}BASE" = "." ] || [ "${'$'}BASE" = ".." ]; then exit $EXIT_ESCAPE; fi
            if [ "${'$'}REJECT_SYMLINK_PARENTS" = "true" ]; then
              if ! check_no_symlink_chain "${'$'}PARENT" "${'$'}ROOT"; then exit $EXIT_SYMLINK; fi
            fi
            if [ ! -d "${'$'}PARENT" ]; then exit $EXIT_PARENT_MISSING; fi
            REAL_PARENT=${'$'}(cd -P -- "${'$'}PARENT" && pwd -P)
            if ! is_within_root "${'$'}REAL_PARENT" "${'$'}REAL_ROOT"; then exit $EXIT_ESCAPE; fi

            REAL_TARGET="${'$'}REAL_PARENT/${'$'}BASE"
            if [ -L "${'$'}REAL_TARGET" ]; then exit $EXIT_SYMLINK; fi
            if [ ! -f "${'$'}REAL_TARGET" ]; then exit $EXIT_IS_DIR; fi
            calc_sha256 "${'$'}REAL_TARGET" || exit $EXIT_NO_HASH_TOOL
        """.trimIndent()

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 0xFF) }

        fun daemon(name: String, block: () -> Unit) {
            Thread({ block() }, name).apply { isDaemon = true }.start()
        }
    }
}

private data class OutputSnapshot(val text: String, val truncated: Boolean)

/** 累积原始字节并统一 UTF-8 解码，避免分块切断多字节字符或在上限处切半 UTF-16 代理对 */
private class OutputBuffer(private val maxChars: Int = MAX_OUTPUT_CHARS) {
    private val maxBytes: Int = (maxChars.toLong() * 4L).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    private val bytes = ByteArrayOutputStream()
    private var overflow = false

    @Synchronized
    fun append(chunk: ByteArray) {
        val accepted = minOf(chunk.size, maxBytes - bytes.size())
        if (accepted > 0) {
            bytes.write(chunk, 0, accepted)
        }
        if (accepted < chunk.size) {
            overflow = true
        }
    }

    @Synchronized
    fun snapshot(): OutputSnapshot {
        val raw = bytes.toByteArray()
        val length = if (overflow) trimIncompleteTrailingUtf8(raw) else raw.size
        val decoded = String(raw, 0, length, Charsets.UTF_8)
        val truncated = overflow || decoded.length > maxChars
        val text = if (decoded.length > maxChars) {
            val cut = decoded.substring(0, maxChars)
            if (cut.lastOrNull()?.isHighSurrogate() == true) cut.substring(0, cut.length - 1) else cut
        } else {
            decoded
        }
        return OutputSnapshot(text = text, truncated = truncated)
    }

    private fun trimIncompleteTrailingUtf8(data: ByteArray): Int {
        if (data.isEmpty()) return 0
        var end = data.size
        var continuationCount = 0
        while (end > 0 && (data[end - 1].toInt() and 0xC0) == 0x80 && continuationCount < 3) {
            end--
            continuationCount++
        }
        if (end == 0) return data.size
        val lead = data[end - 1].toInt() and 0xFF
        val expectedBytes = when {
            lead < 0x80 -> 1
            (lead and 0xE0) == 0xC0 -> 2
            (lead and 0xF0) == 0xE0 -> 3
            (lead and 0xF8) == 0xF0 -> 4
            else -> return data.size
        }
        return if (continuationCount + 1 < expectedBytes) end - 1 else data.size
    }
}

/** 版本号为空或无法解析时按新版处理 */
internal fun String.isOlderThan(version: List<Int>): Boolean {
    val parts = trim().removePrefix("v").substringBefore('-').split('.').map { it.toIntOrNull() ?: return false }
    version.forEachIndexed { index, expected ->
        val actual = parts.getOrElse(index) { 0 }
        if (actual != expected) return actual < expected
    }
    return false
}
