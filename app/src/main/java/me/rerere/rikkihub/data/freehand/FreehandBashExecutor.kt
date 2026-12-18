package me.rerere.rikkihub.data.freehand

import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ToolExecutionContext
import me.rerere.ai.core.ToolProgressException
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.WorkspaceToolMode
import me.rerere.ai.ui.limitContext
import me.rerere.rikkihub.data.ai.tools.isFreehandCommandEnabled
import me.rerere.rikkihub.data.ai.tools.issuedWorkspaceIdentity
import me.rerere.rikkihub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.resolveCliGuestPath
import me.rerere.rikkihub.data.workspace.resolveSafeLocalFile
import me.rerere.rikkihub.data.workspace.workspacePath
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.WorkspaceFilesScope
import me.rerere.workspace.WorkspaceMountSelection
import me.rerere.workspace.WorkspaceSafeDelete
import me.rerere.workspace.ssh.SshEndpointConfig
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.time.Clock
import kotlin.uuid.Uuid

internal data class FreehandCommand(val command: String, val timeoutSeconds: Int) {
    companion object {
        fun parse(args: JsonElement): FreehandCommand {
            require(args is JsonObject && args.keys.all { it == "command" || it == "timeout_s" }) { "只接受 command 和 timeout_s。" }
            val command = (args["command"] as? JsonPrimitive)?.takeIf { it.isString }?.content
            require(!command.isNullOrBlank() && '\u0000' !in command) { "command 必须是非空 Bash 命令。" }
            val seconds = when (val raw = args["timeout_s"]) {
                null, JsonNull -> 120
                else -> (raw as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull
            }
            require(seconds != null && seconds in 1..86_400) { "timeout_s 必须是 1..86400 的整数秒。" }
            return FreehandCommand(command, seconds)
        }
    }
}

internal fun readFreehandFile(root: File, relative: String, limit: Int): ByteArray {
    require(!relative.startsWith('/') && relative.split('/').none { it == ".." || it == "." || it.isEmpty() })
    val base = root.canonicalFile
    val file = File(base, relative)
    require(file.canonicalFile == file && file.isFile && file.length() <= limit)
    return Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS).use { input ->
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            require(out.size() + n <= limit)
            out.write(buffer, 0, n)
        }
        out.toByteArray()
    }
}

internal fun freehandImageExtension(bytes: ByteArray): String {
    fun has(vararg signature: Int) = bytes.size > signature.size && signature.indices.all { bytes[it] == signature[it].toByte() }
    return when {
        has(137, 80, 78, 71, 13, 10, 26, 10) -> "png"
        has(255, 216, 255) -> "jpg"
        has(71, 73, 70, 56) -> "gif"
        has(82, 73, 70, 70) && bytes.size > 12 && bytes.decodeToString(8, 12) == "WEBP" -> "webp"
        else -> error("不支持的图片格式")
    }
}

internal class FreehandBashExecutor private constructor(
    private val root: File,
    private val upload: File,
    private val repo: WorkspaceRepository,
    private val workspace: WorkspaceEntity,
    private val conversationId: String,
    private val model: Model,
    private val cwd: String?,
    private val mounts: WorkspaceMountSelection,
    private val files: File?,
    private val endpoint: SshEndpointConfig?,
    private val host: String,
    val stamp: String,
    private val limit: Int,
    private val isCurrent: () -> Boolean,
) : AbstractCoroutineContextElement(Key) {
    val store = FreehandTranscriptStore(root, workspace.id, conversationId, host, stamp)
    private val outputs = FreehandOutputStore(root)
    private val token = Uuid.random().toString()
    private val remote = endpoint?.let { repo.freehandRemote(workspace, it, cwd, mounts.filesScope, token) }
    private val pending = File(root, "freehand-remote/$host")
    private val directory = remote?.directory ?: "/.freehand"
    private val vision = Modality.IMAGE in model.inputModalities
    private var source: List<UIMessage>? = null
    private var outbound: List<UIMessage>? = null
    private var staged: FreehandTranscript? = null
    private var completed = 0
    private var interrupted = false
    private var created = false

    fun prompt(name: String) = FreehandPrompts.render("$directory/transcript.json", name)

    private suspend fun verifyAuthorization() {
        val live = repo.getById(workspace.id)
        check(isCurrent() && live?.mode == WorkspaceMode.FREEHAND && live.isFreehandCommandEnabled() &&
            live.root == workspace.root && live.linuxRuntimeId == workspace.linuxRuntimeId &&
            live.remoteEnabled == (endpoint != null) && repo.freehandMounts(live, mounts.filesScope) == mounts &&
            (endpoint == null || repo.remoteSubagentTarget(live.id) == endpoint)) {
            "Freehand 目标或目录权限已变化，请重新发送。"
        }
    }

    suspend fun preflight() = withContext(Dispatchers.IO) {
        check(ModelAbility.TOOL in model.abilities) { "Freehand 需要支持工具调用的模型。" }
        check(workspace.isFreehandCommandEnabled()) { "工作区的命令工具已禁用，请先启用 Bash 和工作区命令。" }
        check(workspace.filesReady && isCurrent()) { "工作区或目录授权已变化，请重新发送。" }
        verifyAuthorization()
        check(root.isDirectory && root.canWrite()) { "无法使用 Freehand 临时存储。" }
        if (remote == null) repo.freehandBash(workspace, cwd) else {
            remote.preflight()
            for (marker in pending.listFiles().orEmpty()) {
                if (marker.name in active) continue
                runCatching {
                    repo.freehandRemote(workspace, checkNotNull(endpoint), cwd, mounts.filesScope, marker.name).cleanup()
                    marker.delete()
                }
            }
        }
    }

    suspend fun project(messages: List<UIMessage>, name: String, readOnly: Boolean = false): List<UIMessage> =
        withContext(Dispatchers.IO) {
            if (!readOnly) verifyAuthorization()
            val history = messages.limitContext(limit)
            val projected = store.project(history, readOnly)
            val prepared = projected.map { message ->
                if (message.parts.none { it is UIMessagePart.Tool || it is UIMessagePart.Document || it is UIMessagePart.Image }) message
                else message.copy(parts = message.parts.map { part ->
                    when {
                        part is UIMessagePart.Tool && part.issuedWorkspaceIdentity?.mode == WorkspaceToolMode.FREEHAND ->
                            replay(part, name, readOnly)
                        (part is UIMessagePart.Image || part is UIMessagePart.Document) && part.workspacePath != null &&
                            resolveCliGuestPath(part, mounts.filesScope, exposeUpload = false) == null ->
                            UIMessagePart.Text("[附件不在当前工作区授权范围内，未读取。]")
                        part is UIMessagePart.Image && !vision -> UIMessagePart.Text("[当前模型不支持图片输入]")
                        part is UIMessagePart.Document -> {
                            val guest = resolveCliGuestPath(part, mounts.filesScope, exposeUpload = false) ?: files?.let { root ->
                                val selected = resolveSafeLocalFile(part.url, listOf(root)) ?: return@let null
                                val path = selected.relativeTo(root.canonicalFile).invariantSeparatorsPath
                                if (mounts.filesScope?.let { !WorkspaceFilesScope.contains(it, path) } == true) null
                                else WorkspaceFilesScope.guestPath(path)
                            }
                            val file = resolveSafeLocalFile(part.url, listOf(upload))
                            if (guest != null) {
                                val path = remote?.let { it.base + guest.removePrefix("/workspace") } ?: guest
                                val info = if (readOnly && remote != null) null else try {
                                    repo.statRootfs(workspace.id, guest, mounts.filesScope)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    null
                                }
                                if (info?.isFile != true && !(readOnly && remote != null)) {
                                    UIMessagePart.Text("[附件 ${part.fileName} 路径不可用，未读取。]")
                                } else {
                                    val size = (info?.sizeBytes ?: file?.length())?.let { " · $it 字节" }.orEmpty()
                                    UIMessagePart.Text("[文件 ${part.fileName} · ${part.mime}$size · $path]")
                                }
                            } else if (file != null && file.length() <= 8L * 1024 * 1024) {
                                UIMessagePart.Text("[文件 ${part.fileName}]\n" +
                                    DocumentAsPromptTransformer.readDocumentContent(part, 32_000))
                            } else UIMessagePart.Text("[附件 ${part.fileName} 未读取，请提供工作区路径或文字。]")
                        }
                        else -> part
                    }
                })
            }
            source = history
            outbound = prepared
            prepared
        }

    private fun replay(tool: UIMessagePart.Tool, name: String, readOnly: Boolean): UIMessagePart.Tool {
        val renamed = if (tool.toolName == name) tool else tool.copy(toolName = name)
        val text = tool.output.firstOrNull() as? UIMessagePart.Text ?: return renamed
        if ("_path" !in text.text) return renamed
        val receipt = runCatching { Json.parseToJsonElement(text.text).jsonObject }.getOrNull() ?: return renamed
        val id = (tool.metadata?.get("freehand_execution_id") as? JsonPrimitive)?.content ?: return renamed
        val sameTarget = tool.metadata?.get("freehand_target") == JsonPrimitive(stamp)
        val next = receipt.toMutableMap()
        for (stream in listOf("stdout", "stderr")) {
            val key = "${stream}_path"
            val path = (receipt[key] as? JsonPrimitive)?.content ?: continue
            val fileName = "$id.$stream"
            val relative = "outputs/$fileName"
            val available = sameTarget && path == "$directory/$relative" && (
                if (remote != null) created
                else outputs.ensureReadback(workspace.id, conversationId, fileName, store.exchange, materialize = !readOnly)
                )
            if (available) continue
            next.remove(key)
            next["${stream}_notice"] = JsonPrimitive("原临时回读文件已失效。")
        }
        if (next == receipt) return renamed
        return renamed.copy(output = listOf(text.copy(text = JsonObject(next).toString())) + tool.output.drop(1))
    }

    fun recordOutbound(messages: List<UIMessage>) {
        outbound = messages.filterNot { it.isSynthetic }
    }

    suspend fun beginBatch(messages: List<UIMessage>, name: String) {
        if (source == null) {
            val last = messages.last()
            val prior = last.parts.indexOfLast { it is UIMessagePart.Tool && it.isExecuted }
            val history = if (prior < 0) messages.dropLast(1) else
                messages.dropLast(1) + last.copy(parts = last.parts.take(prior + 1))
            project(history, name)
        }
        completed = 0
        interrupted = false
        staged = null
    }

    private fun stage() {
        if (staged != null) return
        val task = source?.lastOrNull { it.role == MessageRole.USER }?.id
        val transcript = FreehandTranscript(checkNotNull(outbound), task)
        require(transcript.bytes.size <= FreehandTranscript.MAX_BYTES) { "发送副本超过 8 MiB，无法暂存。" }
        if (remote != null) {
            if (!created) {
                active += token
                pending.mkdirs()
                remote.create()
                created = true
                File(pending, token).createNewFile()
            }
            transcript.bytes.inputStream().use { remote.upload("transcript.json", it, transcript.bytes.size.toLong()) }
        } else {
            val dir = store.exchange
            if (!created) {
                check(!Files.isSymbolicLink(dir.toPath()) && (dir.isDirectory || dir.mkdirs()))
                dir.listFiles().orEmpty().filter { it.name != "outputs" }
                    .forEach { check(WorkspaceSafeDelete.deleteTreeNoFollow(it)) }
                created = true
            }
            val temp = File.createTempFile("input-", ".tmp", dir)
            temp.writeBytes(transcript.bytes)
            Files.move(temp.toPath(), File(dir, "transcript.json").toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        }
        staged = transcript
    }

    private fun readImage(path: String): UIMessagePart.Image {
        val bytes = when {
            remote != null -> remote.download(path, IMAGE_LIMIT.toLong())
            path.startsWith("/.freehand/") -> readFreehandFile(store.exchange, path.removePrefix("/.freehand/"), IMAGE_LIMIT)
            path.startsWith("/workspace/") -> {
                val relative = path.removePrefix("/workspace/")
                mounts.filesScope?.let { require(WorkspaceFilesScope.contains(it, relative)) }
                readFreehandFile(checkNotNull(files), relative, IMAGE_LIMIT)
            }
            else -> {
                val mount = mounts.deviceMounts.single { path.startsWith("/device/${it.alias}/") }
                readFreehandFile(File(mount.sourcePath), path.removePrefix("/device/${mount.alias}/"), IMAGE_LIMIT)
            }
        }
        return store.saveImage(bytes, freehandImageExtension(bytes))
    }

    suspend fun finishBatch(expected: Int): String? = withContext(Dispatchers.IO) {
        val before = staged ?: return@withContext null
        if (completed != expected || !isCurrent()) {
            staged = null
            return@withContext null
        }
        try {
            verifyAuthorization()
            val bytes = remote?.download("$directory/transcript.json", FreehandTranscript.MAX_BYTES.toLong())
                ?: readFreehandFile(store.exchange, "transcript.json", FreehandTranscript.MAX_BYTES)
            val edit = before.parse(bytes, vision, ::readImage)
            if (edit != null) store.propose(checkNotNull(source), edit)
            null
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            "transcript.json 无法读取或结构无效，已保留上次工作记忆和本批执行结果。"
        } finally {
            staged = null
        }
    }

    suspend fun close(): Boolean = withContext(NonCancellable + Dispatchers.IO) {
        try {
            store.pruneUnusedImages()
            if (!created) true else if (remote == null) {
                store.exchange.listFiles().orEmpty().filter { it.name != "outputs" }
                    .all(WorkspaceSafeDelete::deleteTreeNoFollow)
            } else runCatching {
                remote.cleanup()
                File(pending, token).delete()
                true
            }.getOrDefault(false)
        } finally {
            active -= token
        }
    }

    suspend fun execute(id: String, args: JsonElement, context: ToolExecutionContext): List<UIMessagePart> =
        withContext(Dispatchers.IO) {
            val parsed = try {
                FreehandCommand.parse(args)
            } catch (e: IllegalArgumentException) {
                return@withContext listOf(UIMessagePart.Text(buildJsonObject {
                    put("status", "invalid_arguments")
                    put("error", e.message)
                }.toString()))
            }
            if (interrupted) return@withContext listOf(UIMessagePart.Text(
                """{"status":"unavailable","started":false,"error":"同批命令已中断，本条未启动。"}"""
            ))
            check(workspace.id == id)
            verifyAuthorization()
            stage()
            val execution = Uuid.random().toString()
            var checkpointed = false
            try {
                context.persistCheckpoint { part ->
                    check(part.startedAt == null && !part.isExecuted && part.toolCallId == context.toolCallId && part.inputAsJson() == args)
                    checkpointed = true
                    part.copy(startedAt = Clock.System.now(), metadata = JsonObject(part.metadata.orEmpty() + mapOf(
                        "freehand_execution_id" to JsonPrimitive(execution),
                        "freehand_target" to JsonPrimitive(stamp),
                    )))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw ToolProgressException(e)
            }
            check(checkpointed) { "执行检查点未保存，命令未启动。" }
            currentCoroutineContext().ensureActive()
            check(isCurrent()) { "执行授权已变化，命令未启动。" }
            repo.withFreehandProcess(workspace, cwd, mounts, store.exchange, remote, execution, parsed.command) { proc ->
                coroutineScope {
                    val start = System.nanoTime()
                    val drain = async { outputs.capture(id, conversationId, execution, proc.stdout, proc.stderr) }
                    val exit = try {
                        withTimeoutOrNull(parsed.timeoutSeconds * 1000L) { proc.awaitExit() }
                    } finally {
                        if (proc.isAlive) proc.close()
                    }
                    val elapsed = (System.nanoTime() - start) / 1_000_000
                    val (out, err) = drain.await()
                    val status = when {
                        exit == null && remote == null -> "timeout"
                        exit == null || exit < 0 -> "outcome_unknown"
                        else -> "exited"
                    }
                    if (status == "exited") completed++ else interrupted = true
                    listOf(UIMessagePart.Text(buildJsonObject {
                        put("execution_id", execution)
                        put("status", status)
                        if (exit == null) put("timed_out", true)
                        if (exit != null && exit >= 0) put("exit_code", exit)
                        put("elapsed_ms", elapsed)
                        fun stream(key: String, stream: FreehandOutputStore.Stream, budget: Int) {
                            put(key, stream.preview(budget))
                            put("${key}_bytes", stream.bytes)
                            if (stream.partial) {
                                put("${key}_partial", true)
                                put("${key}_saved_bytes", stream.saved)
                                put("${key}_notice", "未完整保存，无法回读全文。")
                            } else if (stream.binary || stream.chars > budget) {
                                val path = "outputs/${stream.file.name}"
                                val ready = status == "exited" && runCatching {
                                    if (remote == null) outputs.copyReadback(stream, store.exchange)
                                    else stream.file.inputStream().use { remote.upload(path, it, stream.bytes) }
                                }.isSuccess
                                if (ready) put("${key}_path", "$directory/$path")
                                else put("${key}_notice", "完整输出暂时无法回读。")
                            }
                        }
                        stream("stdout", out, out.budget(err))
                        stream("stderr", err, err.budget(out))
                    }.toString()))
                }
            }
        }

    companion object Key : CoroutineContext.Key<FreehandBashExecutor> {
        private val active = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        private const val IMAGE_LIMIT = 20 * 1024 * 1024

        suspend fun create(
            root: File, upload: File, repo: WorkspaceRepository, workspace: WorkspaceEntity,
            conversation: Conversation, model: Model, assistant: Assistant,
            isCurrent: () -> Boolean = { true },
        ): FreehandBashExecutor = withContext(Dispatchers.IO) {
            val cwd = WorkspaceFilesScope.normalize(conversation.workspaceCwd)
            val scope = cwd.takeIf { conversation.workspaceCwdScoped }
            val mounts = repo.freehandMounts(workspace, scope)
            val endpoint = if (workspace.remoteEnabled) checkNotNull(repo.remoteSubagentTarget(workspace.id)) {
                "请先连接并核对 SSH 主机。"
            } else null
            val host = freehandDigest(listOf(workspace.id, workspace.root, workspace.linuxRuntimeId, endpoint).toString())
            val policy = ContextJournal.policy(conversation.id)
            val stamp = freehandDigest(listOf(host, cwd, scope, mounts, assistant.id, model.id, model.modelId,
                model.inputModalities, assistant.contextMessageLimit, conversation.generation,
                conversation.currentMessages.lastOrNull { it.isContextCheckpoint }?.id, JsonInstant.encodeToString(policy)).toString())
            FreehandBashExecutor(root.canonicalFile, upload.canonicalFile, repo, workspace, conversation.id.toString(), model, cwd, mounts,
                if (endpoint == null) repo.localFilesDir(workspace.id) else null, endpoint, host, stamp, assistant.contextMessageLimit,
                { isCurrent() && ContextJournal.policy(conversation.id) == policy })
        }
    }
}
