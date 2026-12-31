package me.rerere.rikkihub.data.freehand

import android.content.Context
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolExecutionContext
import me.rerere.ai.core.ToolProgressException
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.WorkspaceToolMode
import me.rerere.ai.ui.limitContext
import me.rerere.common.prompt.PromptTexts
import me.rerere.rikkihub.data.ai.tools.isFreehandCommandEnabled
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.board.StewardRecord
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.service.cliVirtualModel
import me.rerere.rikkihub.data.ai.tools.issuedWorkspaceIdentity
import me.rerere.rikkihub.data.ai.transformers.DocumentAsPromptTransformer
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.BoundWorkspacePromptInfo
import me.rerere.rikkihub.data.workspace.deviceCpuArch
import me.rerere.rikkihub.data.workspace.isSafePromptPath
import me.rerere.rikkihub.data.workspace.resolveCliGuestPath
import me.rerere.rikkihub.data.workspace.resolveSafeLocalFile
import me.rerere.rikkihub.data.workspace.workspacePath
import me.rerere.rikkihub.service.ContextJournal
import me.rerere.rikkihub.service.knownContextWindow
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.workspace.WorkspaceFilesScope
import me.rerere.workspace.WorkspaceMountSelection
import me.rerere.workspace.WorkspaceSafeDelete
import me.rerere.workspace.ssh.SshEndpointConfig
import java.io.File
import java.io.InputStream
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

internal fun openFreehandFile(root: File, relative: String): InputStream {
    require(!relative.startsWith('/') && relative.split('/').none { it == ".." || it == "." || it.isEmpty() })
    val base = root.canonicalFile
    val file = File(base, relative)
    require(file.canonicalFile == file && file.isFile)
    return Files.newInputStream(file.toPath(), LinkOption.NOFOLLOW_LINKS)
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

internal suspend fun <T> withFreehandWorker(
    context: Context,
    repository: WorkspaceRepository,
    workspace: WorkspaceEntity?,
    route: CompanionRoute,
    model: Model?,
    tools: List<Tool>,
    runId: String,
    block: suspend () -> T,
): T {
    if (workspace?.mode != WorkspaceMode.FREEHAND ||
        model == null && tools.none { it.workspaceIdentity?.mode == WorkspaceToolMode.FREEHAND }
    ) {
        return block()
    }
    val task = currentCoroutineContext()[WorkRun]?.task
    val executor = FreehandBashExecutor.create(
        context.noBackupFilesDir, File(context.filesDir, FileFolders.UPLOAD), repository, workspace,
        route.conversation, model ?: cliVirtualModel(checkNotNull(route.conversation.cliSession)), route.assistant,
        workerId = task?.id ?: runId, role = task?.role ?: "companion", nativeContext = model == null,
    )
    return try {
        withContext(executor) { block() }
    } finally {
        executor.close()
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
    private val nativeContext: Boolean,
    private val distro: String,
    /** 是否把上下文用量告诉模型。 */
    val contextUsage: Boolean,
    /** 是否让模型整理 transcript.json。[nativeContext] 时由 CLI 自己管理。 */
    private val contextEditing: Boolean,
    historyStamp: String,
    private val isCurrent: () -> Boolean,
) : AbstractCoroutineContextElement(Key) {
    val store = FreehandTranscriptStore(root, workspace.id, conversationId, host, historyStamp, legacyPolicyStamp = stamp)
    private val outputs = FreehandOutputStore(root)
    private val token = Uuid.random().toString()
    private val remoteTarget = endpoint?.takeIf { mounts.filesScope == null }?.let {
        runCatching { repo.freehandRemote(workspace, it, cwd, mounts.filesScope, token) }
    }
    private val remote = remoteTarget?.getOrNull()
    private val pending = File(root, "freehand-remote/$host")
    private val directory = remote?.directory ?: "/.freehand"
    /** SSH 目录每条消息都换名字，直接写进系统提示会让提示词缓存失效。SSH 命令启动时会设置这个变量。 */
    private val promptDirectory = if (remote == null) directory else "\$FREEHAND_DIR"
    private val vision = Modality.IMAGE in model.inputModalities
    private var source: List<UIMessage>? = null
    private var outbound: List<UIMessage>? = null
    private var staged: FreehandTranscript? = null
    private var completed = 0
    private var interrupted = false
    private var timedOut = false
    private var touched = false
    private var created = false

    fun prompt(
        name: String?,
        tools: List<Tool>,
        texts: PromptTexts,
        boundWorkspaces: List<BoundWorkspacePromptInfo> = emptyList(),
    ): String {
        val multiWorkspaceBlock = if (boundWorkspaces.size >= 2 && name != null) {
            buildString {
                appendLine("<workspaces>")
                appendLine("Multiple workspaces are bound to this Freehand conversation (${boundWorkspaces.size} total).")
                appendLine("Every `$name` call MUST pass the required `workspace` parameter with the exact identifier below:")
                for (ws in boundWorkspaces) {
                    val roleTag = if (ws.isPrimary) "primary · Freehand" else if (ws.freehandMode) "extra · Freehand" else "extra · shell"
                    val kindTag = when {
                        ws.isSandbox -> "cloud sandbox"
                        ws.isSsh -> "SSH remote"
                        else -> "local"
                    }
                    val status = when {
                        ws.unavailableReason != null -> "unavailable (${ws.unavailableReason})"
                        !ws.shellReady -> "command backend not ready"
                        ws.availableToolNames.isEmpty() -> "command tool disabled"
                        ws.isPrimary -> if (contextEditing) "ready (supports transcript & commands)" else "ready (supports commands)"
                        else -> "ready (isolated command execution only; does not share primary process" +
                            (if (contextEditing) " or transcript)" else ")")
                    }
                    appendLine("- `${ws.label}` ($roleTag · $kindTag): $status")
                }
                append("</workspaces>")
            }
        } else null
        if (name != null) return listOfNotNull(
            FreehandPrompts.render(
                "$promptDirectory/transcript.json".takeIf { contextEditing }, name, tools.map { it.name }.filterNot { it == name }, texts,
            ),
            environmentLine(texts),
            multiWorkspaceBlock,
        ).joinToString("\n\n")
        val reason = when {
            !workspace.isFreehandCommandEnabled() -> "off"
            !workspace.shellReady -> "shell"
            workspace.remoteEnabled && mounts.filesScope != null -> "scope"
            workspace.remoteEnabled && remote == null -> "ssh"
            ModelAbility.TOOL !in model.abilities -> "model"
            else -> "other"
        }
        return texts.text(
            if (tools.isEmpty()) "prompt.freehand_no_command_answer" else "prompt.freehand_no_command_answer_tools",
            "reason" to texts.text("prompt.freehand_no_command_$reason"),
        )
    }

    private fun environmentLine(texts: PromptTexts): String? {
        if (remote != null) {
            return remote.working.takeIf(::isSafePromptPath)
                ?.let { texts.text("prompt.freehand_environment_remote", "cwd" to it) }
        }
        return deviceCpuArch?.let {
            texts.text(
                "prompt.freehand_environment_local",
                "distro" to distro,
                "arch" to it,
                "cwd" to (cwd?.let(WorkspaceFilesScope::guestPath) ?: "/workspace"),
            )
        }
    }

    private suspend fun verifyAuthorization() {
        val live = repo.getById(workspace.id)
        check(isCurrent() && live?.mode == WorkspaceMode.FREEHAND && !live.isSandbox && live.isFreehandCommandEnabled() &&
            live.root == workspace.root && live.linuxRuntimeId == workspace.linuxRuntimeId &&
            live.isSsh == (endpoint != null) && repo.freehandMounts(live, mounts.filesScope) == mounts &&
            (endpoint == null || repo.remoteSubagentTarget(live.id) == endpoint)) {
            "Freehand 目标或目录权限已变化，请重新发送。"
        }
    }

    suspend fun preflight() = withContext(Dispatchers.IO) {
        check(!workspace.isSandbox) { "云沙箱工作区不支持 Freehand 模式。" }
        check(nativeContext || ModelAbility.TOOL in model.abilities) { "当前模型不能运行命令。" }
        check(workspace.isFreehandCommandEnabled()) { "工作区的命令工具已禁用，请先启用 Bash 和工作区命令。" }
        check(workspace.filesReady && isCurrent()) { "工作区或目录授权已变化，请重新发送。" }
        verifyAuthorization()
        check(root.isDirectory && root.canWrite()) { "无法使用 Freehand 临时存储。" }
        if (workspace.isSsh && remote == null) {
            remoteTarget?.getOrThrow()
            error("当前 SSH 目标未就绪或限制在子目录，无法运行命令。")
        }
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

    suspend fun project(
        messages: List<UIMessage>,
        name: String?,
        readOnly: Boolean = false,
        trackReferences: Boolean = false,
    ): List<UIMessage> =
        withContext(Dispatchers.IO) {
            val history = messages.limitContext(limit)
            val projected = if (name == null) history else store.project(history, readOnly)
            val prepared = projected.map { message ->
                if (message.parts.none { it is UIMessagePart.Tool || it is UIMessagePart.Document || it is UIMessagePart.Image }) {
                    return@map message
                }
                val references = if (trackReferences) message.referenceSlots.toMutableSet() else null
                val parts = message.parts.mapIndexed { index, part ->
                    fun reference(text: String): UIMessagePart.Text {
                        references?.add(index)
                        return UIMessagePart.Text(text)
                    }
                    when {
                        part is UIMessagePart.Tool && part.issuedWorkspaceIdentity?.mode == WorkspaceToolMode.FREEHAND ->
                            replay(part, name ?: part.toolName, readOnly)
                        (part is UIMessagePart.Image || part is UIMessagePart.Document) && part.workspacePath != null &&
                            resolveCliGuestPath(part, mounts.filesScope, exposeUpload = false) == null ->
                            reference("[附件不在当前工作区授权范围内，未读取。]")
                        part is UIMessagePart.Image && !vision -> reference("[当前模型不支持图片输入]")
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
                                    reference("[附件 ${part.fileName} 路径不可用，未读取。]")
                                } else {
                                    val size = (info?.sizeBytes ?: file?.length())?.let { " · $it 字节" }.orEmpty()
                                    reference("[文件 ${part.fileName} · ${part.mime}$size · $path]")
                                }
                            } else if (file != null) {
                                UIMessagePart.Text("[文件 ${part.fileName}]\n" +
                                    DocumentAsPromptTransformer.readDocumentContent(part, file = file) { references?.add(index) })
                            } else reference("[附件 ${part.fileName} 已失效或超出授权范围，请重新选择该文件。]")
                        }
                        else -> part
                    }
                }
                message.copy(parts = parts, referenceSlots = references ?: message.referenceSlots)
            }
            source = history
            val delivered = prepared.map { item ->
                if (item.role == MessageRole.USER && item.parts.any { it.isFreehandDelivery }) item.copy(isSynthetic = true)
                else StewardRecord.withUserBlock(item)
            }
            outbound = delivered
            delivered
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
        outbound = messages.filterNot { it.isSynthetic && it.parts.none { part -> part.isFreehandDelivery } }
    }

    fun annotate(messages: List<UIMessage>, texts: PromptTexts, usage: Boolean = contextUsage) =
        messages.withFreehandNotes(source.orEmpty(), texts, usage, model.knownContextWindow())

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
        timedOut = false
        touched = false
        staged = null
    }

    private fun stage() {
        if (staged != null) return
        val task = source?.lastOrNull { it.role == MessageRole.USER && !it.isSynthetic && it.parts.none { part -> part.isFreehandDelivery } }?.id
        val transcript = if (nativeContext || !contextEditing) null else FreehandTranscript(checkNotNull(outbound), task)
        if (remote != null) {
            if (!created) {
                active += token
                pending.mkdirs()
                remote.create()
                created = true
                File(pending, token).createNewFile()
            }
        } else {
            val dir = store.exchange
            if (!created) {
                check(!Files.isSymbolicLink(dir.toPath()) && (dir.isDirectory || dir.mkdirs()))
                dir.listFiles().orEmpty().filter { it.name != "outputs" }
                    .forEach { check(WorkspaceSafeDelete.deleteTreeNoFollow(it)) }
                created = true
            }
        }
        if (transcript == null) return
        val temp = File.createTempFile("input-", ".tmp", if (remote == null) store.exchange else root)
        try {
            temp.outputStream().buffered().use(transcript::writeTo)
            if (remote != null) {
                temp.inputStream().use { remote.upload("transcript.json", it, temp.length()) }
            } else {
                Files.move(temp.toPath(), File(store.exchange, "transcript.json").toPath(),
                    StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            temp.delete()
        }
        staged = transcript
    }

    private fun readImage(path: String) = store.saveImage { output ->
        if (remote != null) return@saveImage remote.download(path, output)
        val source = when {
            path.startsWith("/.freehand/") -> openFreehandFile(store.exchange, path.removePrefix("/.freehand/"))
            path.startsWith("/workspace/") -> {
                val relative = path.removePrefix("/workspace/")
                mounts.filesScope?.let { require(WorkspaceFilesScope.contains(it, relative)) }
                openFreehandFile(checkNotNull(files), relative)
            }
            else -> {
                val mount = mounts.deviceMounts.single { path.startsWith("/device/${it.alias}/") }
                openFreehandFile(File(mount.sourcePath), path.removePrefix("/device/${mount.alias}/"))
            }
        }
        source.use { it.copyTo(output) }
    }

    /** 采用这一批命令对 transcript.json 的修改。没有改过或内容不变时返回 null。 */
    suspend fun finishBatch(expected: Int): FreehandEditResult? = withContext(Dispatchers.IO) {
        val before = staged ?: return@withContext null
        val drop = when {
            completed != expected -> if (timedOut) FreehandEditDrop.TIMEOUT else FreehandEditDrop.INCOMPLETE
            !isCurrent() || !repo.freehandContextEditing -> FreehandEditDrop.CHANGED
            else -> try {
                verifyAuthorization()
                null
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                FreehandEditDrop.CHANGED
            }
        }
        val temp = if (remote == null) null else File.createTempFile("transcript-", ".tmp", root)
        var readable = temp == null
        try {
            if (remote != null && temp != null) {
                temp.outputStream().buffered().use { remote.download("$directory/transcript.json", it) }
                readable = true
            }
            val open = { temp?.inputStream() ?: openFreehandFile(store.exchange, "transcript.json") }
            if (drop != null) return@withContext drop.takeUnless { before.isUnchanged(open) }
            val edit = before.parse(open, vision, ::readImage)
            edit?.let {
                store.propose(checkNotNull(source), it)
                it.loaded
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // 文件被删掉或换成别的东西也是修改。连不上 SSH 时无法核对，只在命令提到过它时说明。
            if (readable || e is IllegalArgumentException) drop ?: FreehandEditDrop.INVALID
            else FreehandEditDrop.UNREADABLE.takeIf { touched }
        } finally {
            temp?.delete()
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
            if (created) verifyAuthorization() else preflight()
            stage()
            val execution = Uuid.random().toString()
            var checkpointed = nativeContext
            try {
                if (!nativeContext) context.persistCheckpoint { part ->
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
            touched = touched || "transcript.json" in parsed.command || "FREEHAND_DIR" in parsed.command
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
                    if (status == "exited") completed++ else {
                        interrupted = true
                        timedOut = exit == null
                    }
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

        suspend fun create(
            root: File, upload: File, repo: WorkspaceRepository, workspace: WorkspaceEntity,
            conversation: Conversation, model: Model, assistant: Assistant,
            workerId: String? = null,
            role: String = "main",
            nativeContext: Boolean = false,
            isCurrent: () -> Boolean = { true },
        ): FreehandBashExecutor = withContext(Dispatchers.IO) {
            require(!workspace.isSandbox) { "云沙箱工作区不支持 Freehand 模式。" }
            val cwd = WorkspaceFilesScope.normalize(conversation.workspaceCwd)
            val scope = cwd.takeIf { conversation.workspaceCwdScoped }
            val mounts = repo.freehandMounts(workspace, scope)
            val endpoint = if (workspace.isSsh) repo.remoteSubagentTarget(workspace.id) else null
            val host = freehandDigest(listOf(workspace.id, workspace.root, workspace.linuxRuntimeId, endpoint).toString())
            val policy = ContextJournal.policy(conversation.id, role)
            val stamp = freehandDigest(listOf(host, cwd, scope, mounts, assistant.id, model.id, model.modelId,
                model.inputModalities, assistant.contextMessageLimit, conversation.generation,
                conversation.currentMessages.lastOrNull { it.isContextCheckpoint }?.id, JsonInstant.encodeToString(policy)).toString())
            // 工作稿不看模型，换模型后继续使用。命令授权和长输出回读仍按 [stamp] 区分模型。
            val historyStamp = freehandDigest(listOf("history", cwd, scope, mounts, assistant.id, assistant.contextMessageLimit,
                conversation.generation, conversation.currentMessages.lastOrNull { it.isContextCheckpoint }?.id,
                JsonInstant.encodeToString(policy)).toString())
            val owner = if (workerId == null) conversation.id.toString() else "${conversation.id}.task-$workerId"
            FreehandBashExecutor(root.canonicalFile, upload.canonicalFile, repo, workspace, owner, model, cwd, mounts,
                if (workspace.isLocal) repo.localFilesDir(workspace.id) else null, endpoint, host, stamp,
                if (workerId == null) assistant.contextMessageLimit else 0, nativeContext,
                repo.rootfsEnvironment(workspace)?.distro ?: "Linux", repo.freehandContextUsage, repo.freehandContextEditing,
                historyStamp,
                { isCurrent() && ContextJournal.policy(conversation.id, role) == policy })
        }
    }
}
