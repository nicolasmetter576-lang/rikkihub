package me.rerere.rikkihub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.cli.AgyGuardEvaluator
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.cli.obj
import me.rerere.rikkihub.data.cli.str
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate
import me.rerere.rikkihub.data.workspace.WorkspaceRuntimeGate.WriteTarget
import me.rerere.rikkihub.utils.workspaceEditDiff
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.sandbox.SandboxNotCreatedException
import me.rerere.workspace.sandbox.SandboxPausedException
import me.rerere.workspace.ssh.SshRemotePaths
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext
import kotlin.uuid.Uuid

internal const val TOOL_REVIEW = "agy_approval"

internal val UIMessagePart.Tool.review get() = metadata?.obj(TOOL_REVIEW)
internal val UIMessagePart.Tool.decisionId get() = review?.str("decisionId") ?: toolCallId

internal fun JsonObject.refreshedReview() = JsonObject(
    this + mapOf(
        "decisionId" to JsonPrimitive(Uuid.random().toString()),
        "refreshed" to JsonPrimitive(true),
    ),
)

internal fun JsonObject.matchesApprovalTarget(other: JsonObject?): Boolean =
    other != null &&
        this["target"] == other["target"] &&
        this["operation"] == other["operation"] &&
        this["path"] == other["path"] &&
        this["recipient"] == other["recipient"] &&
        this["tool"] == other["tool"]

internal fun externalReview(recipient: String, tool: String) = buildJsonObject {
    put("operation", "mcp")
    put("recipient", recipient)
    put("tool", tool)
}

internal class ToolReview(
    val display: JsonObject,
    val relative: String? = null,
    val before: String? = null,
    val after: String? = null,
    val revision: String? = null,
    val edit: ReplaceTextResult? = null,
) {
    val writing get() = display.str("operation") in setOf("write", "create", "edit", "append")

    class Execution(
        val approved: JsonObject,
        private val verify: (suspend (ToolReview) -> JsonObject?)? = null,
        val authorized: () -> Boolean,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Execution>
        var target: ToolReview? = null
        var written: Boolean = false
        var verified: JsonObject? = null
            private set

        suspend fun verifyWrite() {
            if (written) verified = target?.let { verify?.invoke(it) }
        }

        suspend fun check(
            repository: WorkspaceRepository, workspace: WorkspaceEntity, tool: String, args: JsonObject, scope: String?, cwd: String?,
        ) {
            val actual = capture(repository, workspace, tool, args, scope, cwd)
            check(authorized() && actual != null && approved.matchesApprovalTarget(actual.display)) {
                "审批对象或授权已变更，本次操作未执行。"
            }
            target = actual
        }
    }

    companion object {
        suspend fun reserveNativeWrite(
            repository: WorkspaceRepository,
            workspace: WorkspaceEntity,
            tool: String,
            args: JsonObject,
            scope: String?,
            cwd: String?,
        ): WorkspaceRuntimeGate.WriteLease? {
            if (tool != "write_file" && tool != "edit_file" && tool != "run_command") return null
            return repository.runtimeGate.reserveNativeWrite(workspace.id, command = tool == "run_command") {
                writeTargets(repository, workspace, tool, args, scope, cwd)
            }
        }

        private fun File.key(): Any? = try {
            Files.readAttributes(toPath(), BasicFileAttributes::class.java).fileKey()
        } catch (_: IOException) {
            null
        }

        private fun File.writeTarget(tree: Boolean): WriteTarget {
            val file = canonicalFile
            return WriteTarget(file.path, tree, file.key(), file.parentFile?.key()?.let { it to file.name })
        }

        suspend fun writeTargets(
            repository: WorkspaceRepository,
            workspace: WorkspaceEntity,
            tool: String,
            args: JsonObject,
            scope: String?,
            cwd: String?,
        ): List<WriteTarget> = withContext(Dispatchers.IO) {
            if (workspace.isSandbox) {
                // Serialize writes within the same cloud sandbox workspace without probing the cloud.
                return@withContext listOf(WriteTarget("sandbox:${workspace.id}", tree = true))
            }
            if (workspace.isSsh) {
                // Without a remote inode, serialize potentially aliased writes within this endpoint/root.
                val remote = repository.remoteSubagentTarget(workspace.id) ?: return@withContext emptyList()
                val base = SshRemotePaths.toSftpPath(SshRemotePaths.normalizeRemoteBase(remote.remotePath))
                val root = if (SshRemotePaths.isWindowsDrivePath(base)) base.lowercase() else base
                val directory = root.trimEnd('/')
                return@withContext listOfNotNull(
                    WriteTarget("ssh:${remote.host.lowercase()}:${remote.port}$directory", tree = true),
                    remote.trustedFingerprint?.let { WriteTarget("ssh-key:$it$directory", tree = true) },
                )
            }
            val root = WorkspaceManager.ROOTFS_WORKSPACE_DIR
            val command = tool == "run_command" || tool == BuiltinToolIds.WORKSPACE_SHELL || tool == BuiltinToolIds.BASH
            if (!command) {
                val path = if (tool == "write_file" || tool == "edit_file") {
                    AgyGuardEvaluator.normalizeGuestPath(checkNotNull(AgyGuardEvaluator.argPath(args)), cwd ?: root)
                } else args.absolutePath("path", exactName = true)
                return@withContext listOfNotNull(repository.approvalFile(workspace, path, scope)?.writeTarget(tree = false))
            }

            // A command may write outside its cwd. Use the actual exposed trees, never the guest name alone.
            val mounts = if (workspace.mode == WorkspaceMode.FREEHAND) repository.freehandMounts(workspace, scope)
                else repository.executionMounts(workspace.id, scope)
            buildList {
                repository.localFilesDir(workspace.id)?.let { files ->
                    add((scope?.let { File(files, it) } ?: files).writeTarget(tree = true))
                }
                repository.localLinuxDir(workspace.id)?.let { add(it.writeTarget(tree = true)) }
                for (mount in mounts.deviceMounts) add(File(mount.sourcePath).writeTarget(tree = true))
                val roots = if (workspace.isSharedRuntime) mounts.exposedTargets + listOf("/tmp", "/var/tmp")
                    else mounts.exposedTargets
                for (target in roots) {
                    repository.approvalFile(workspace, target, scope)?.let { add(it.writeTarget(tree = true)) }
                }
            }
        }

        suspend fun capture(
            repository: WorkspaceRepository,
            workspace: WorkspaceEntity,
            tool: String,
            args: JsonObject,
            scope: String?,
            cwd: String?,
        ): ToolReview? = withContext(Dispatchers.IO) {
            if (tool == BuiltinToolIds.WORKSPACE_SHELL_KILL) {
                val taskId = args.str("task_id")?.trim()?.takeIf { it.isNotEmpty() } ?: return@withContext null
                val owner = CliPrompts.hash(
                    listOf(workspace.id, workspace.createdAt, workspace.root, workspace.linuxRuntimeId, scope, tool, taskId)
                        .joinToString("\u0000"),
                )
                val display = buildJsonObject {
                    put("recipient", workspace.name)
                    put("operation", "stop_background")
                    put("path", taskId)
                    put("taskId", taskId)
                    if (scope != null) put("scope", scope)
                    put("target", owner)
                }
                return@withContext ToolReview(display)
            }
            val native = tool in setOf("run_command", "write_file", "edit_file", "read_file", "view_file")
            val operation = when (tool) {
                "run_command", BuiltinToolIds.WORKSPACE_SHELL, BuiltinToolIds.BASH -> "command"
                "read_file", "view_file", BuiltinToolIds.WORKSPACE_READ_FILE -> "read"
                "edit_file", BuiltinToolIds.WORKSPACE_EDIT_FILE -> "edit"
                "write_file" -> if (args["Append"] == JsonPrimitive(true) || args["append"] == JsonPrimitive(true)) "append" else "write"
                BuiltinToolIds.WORKSPACE_WRITE_FILE -> "write"
                else -> return@withContext null
            }
            val root = WorkspaceManager.ROOTFS_WORKSPACE_DIR
            val base = cwd?.takeIf { it.isNotBlank() } ?: root
            val path = try {
                when {
                    operation == "command" -> {
                        val requested = args.str("Cwd") ?: args.str("cwd") ?: args.str("WorkingDirectory")
                        if (native) AgyGuardEvaluator.normalizeGuestPath(requested ?: base, base)
                        else if (workspace.remoteEnabled) requested ?: base
                        else AgyGuardEvaluator.normalizeGuestPath(requested ?: base, root)
                    }
                    native -> AgyGuardEvaluator.normalizeGuestPath(AgyGuardEvaluator.argPath(args) ?: return@withContext null, base)
                    operation == "read" -> repository.readPath(workspace, args, scope, withoutWake = true)
                    else -> args.absolutePath("path", remoteEnabled = workspace.isSsh, exactName = true)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@withContext null
            }
            val remote = if (workspace.isSsh) repository.remoteSubagentTarget(workspace.id) else null
            val sandboxIdentity = if (workspace.isSandbox) repository.sandboxIdentityFingerprint(workspace.id) else null
            val recipient = when {
                remote != null -> "${workspace.name} · SSH · ${remote.host}:${remote.port}"
                workspace.isSandbox -> "${workspace.name} · Cloud Sandbox"
                else -> workspace.name
            }
            val runInBackground = tool == BuiltinToolIds.WORKSPACE_SHELL &&
                (args["run_in_background"] as? JsonPrimitive)?.content?.equals("true", ignoreCase = true) == true
            fun description(action: String, target: String? = null) = buildJsonObject {
                put("recipient", recipient)
                put("operation", action)
                put("path", path)
                if (runInBackground) put("runInBackground", true)
                if (scope != null) put("scope", scope)
                if (target != null) put("target", target)
            }
            try {
                if (workspace.isSandbox && operation == "command") {
                    // Cloud sandbox command approvals depend on workspace/sandbox revision & args,
                    // not transient sandbox lifecycle (uncreated/paused/running), so first lazy-create
                    // or first wakeup in a multi-card turn does not invalidate subsequent approved commands.
                    val relative = repository.filesRelativePath(workspace.id, path, scope)
                    val location = listOf(
                        workspace.id, workspace.createdAt, workspace.root, workspace.backendKind.dbCode,
                        workspace.linuxRuntimeId, sandboxIdentity, scope, path, relative,
                    ).joinToString("\u0000")
                    val owner = CliPrompts.hash("$location\u0000$tool\u0000$args")
                    return@withContext ToolReview(description(operation, owner))
                }
                val file = if (workspace.remoteEnabled) null else repository.approvalFile(workspace, path, scope)
                val stat = try {
                    if (workspace.isSandbox) {
                        repository.statRootfsWithoutWake(workspace.id, path, scope)
                    } else {
                        repository.statRootfs(workspace.id, path, scope)
                    }
                } catch (_: SandboxNotCreatedException) {
                    me.rerere.workspace.WorkspacePathInfo(path, exists = false, isDirectory = false, isFile = false, sizeBytes = 0L, updatedAt = 0L)
                } catch (_: SandboxPausedException) {
                    val pausedOwner = CliPrompts.hash(
                        listOf(
                            workspace.id, workspace.createdAt, workspace.root, workspace.backendKind.dbCode,
                            sandboxIdentity, scope, path, "paused", tool, args,
                        ).joinToString("\u0000"),
                    )
                    return@withContext ToolReview(description(operation, pausedOwner))
                }
                val attrs = file?.takeIf { stat.exists }?.let {
                    Files.readAttributes(it.toPath(), BasicFileAttributes::class.java)
                }
                val relative = repository.filesRelativePath(workspace.id, path, scope)
                val location = listOf(
                    workspace.id, workspace.createdAt, workspace.root, workspace.backendKind.dbCode,
                    workspace.linuxRuntimeId, remote, sandboxIdentity, scope, path, relative,
                    file?.canonicalPath, attrs?.fileKey() ?: attrs?.creationTime(), stat.exists, stat.isDirectory,
                ).joinToString("\u0000")
                val owner = CliPrompts.hash("$location\u0000$tool\u0000$args")
                if (operation == "command" || operation == "read" || stat.isDirectory) {
                    val target = if (operation == "command") owner else CliPrompts.hash(
                        "$owner/${stat.sizeBytes}/${attrs?.lastModifiedTime() ?: stat.updatedAt}",
                    )
                    return@withContext ToolReview(description(operation, target))
                }
                val action = if (operation == "write" && !stat.exists) "create" else operation
                // Resolve through the tool's own mounts. Never wake a PAUSED cloud sandbox for previews.
                val content = if (stat.isFile && stat.sizeBytes <= AgyGuardEvaluator.MAX_LOCK_PREVIEW_BYTES) {
                    if (workspace.isSandbox) {
                        repository.readRootfsBytesBoundedWithoutWake(workspace.id, path, AgyGuardEvaluator.MAX_LOCK_PREVIEW_BYTES, scope)
                    } else {
                        repository.readRootfsBytesBounded(workspace.id, path, AgyGuardEvaluator.MAX_LOCK_PREVIEW_BYTES, scope)
                    }
                } else null
                val revision = if (stat.isFile) {
                    val digest = MessageDigest.getInstance("SHA-256")
                    if (content != null) digest.update(content)
                    else {
                        val readFn: suspend ((java.io.InputStream) -> Unit) -> Unit = { consume ->
                            if (workspace.isSandbox) {
                                repository.readRootfsBoundedWithoutWake(workspace.id, path, Long.MAX_VALUE, scope, consume)
                            } else {
                                repository.readRootfsBounded(workspace.id, path, Long.MAX_VALUE, scope, read = consume)
                            }
                        }
                        readFn { input ->
                            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                            while (true) {
                                val n = input.read(buffer)
                                if (n < 0) break
                                digest.update(buffer, 0, n)
                            }
                        }
                    }
                    digest.digest().toHexString()
                } else null
                val before = content?.let { bytes ->
                    runCatching { bytes.decodeToString(throwOnInvalidSequence = true) }.getOrNull()?.takeUnless { '\u0000' in it }
                }
                val text = before ?: "".takeUnless { stat.exists }
                val proposed = if (native) args.str("Content") ?: args.str("content") else args.str("text")
                var edit: ReplaceTextResult? = null
                var count = 0
                val matches = MessageDigest.getInstance("SHA-256")
                fun match(start: Int, end: Int) {
                    val source = checkNotNull(text)
                    // Compare the actual matched span and its neighbourhood, independently of preceding line shifts.
                    val left = maxOf(start - 96, source.lastIndexOf('\n', start - 1) + 1)
                    val right = minOf(end + 96, source.indexOf('\n', end).takeIf { it >= 0 } ?: source.length)
                    val context = source.substring(left, right).encodeToByteArray()
                    matches.update("${start - left}:${end - start}:${context.size}:".encodeToByteArray())
                    matches.update(context)
                    count++
                }
                val after = when (operation) {
                    "write" -> proposed
                    "append" -> if (text != null && proposed != null) text + proposed else null
                    else -> when {
                        text == null -> null
                        native -> (AgyGuardEvaluator.simulateEditFile(text, args, ::match)
                            as? AgyGuardEvaluator.EditSimulation.Simulated)?.proposedText
                        else -> {
                            val old = args.str("old_text")
                            val new = args.str("new_text")
                            if (old != null && new != null) edit = runCatching {
                                replaceText(text, old, new, args["replace_all"] == JsonPrimitive(true), onMatch = ::match)
                            }.getOrNull()
                            edit?.updated
                        }
                    }
                }
                val boundary = when {
                    operation == "edit" && after != null && count > 0 -> matches.digest().toHexString()
                    operation == "append" && text != null -> "${text.length}/${text.takeLast(256)}"
                    else -> revision
                }
                val target = CliPrompts.hash("$owner/$boundary")
                val display = buildJsonObject {
                    description(action, target).forEach { (key, value) -> put(key, value) }
                    if (count > 0 && after != null) put("count", count)
                    if (text != null && after != null) {
                        workspaceEditDiff(text, after, path)?.let { put("diff", it) }
                        if (maxOf(text.length, after.length) > 256 * 1024) put("excerpt", true)
                    }
                }
                ToolReview(display, relative, before, after, revision, edit)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                ToolReview(description(operation))
            }
        }
    }
}
