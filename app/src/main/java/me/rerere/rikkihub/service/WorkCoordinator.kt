package me.rerere.rikkihub.service

import android.app.Application
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.board.WorkStage
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.ai.mcp.mcpAuthorization
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.board.WorkAction
import me.rerere.rikkihub.data.board.WorkDelivery
import me.rerere.rikkihub.data.board.WorkKind
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.entity.BoardStewardInboxEntity
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.ai.ui.limitContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid

internal class WorkCoordinator(
    val ledger: WorkLedger,
    private val app: Application,
    private val scope: AppScope,
    private val settings: SettingsStore,
    private val chat: ChatService,
) {
    private val foregroundJobs = ConcurrentHashMap<Uuid, Job>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val reserved = MutableStateFlow(emptySet<String>())
    private val active = MutableStateFlow(0)
    private val mainChannel = Mutex()
    private val process = Uuid.random().toString()
    private val ready = scope.async(Dispatchers.IO) {
        settings.settingsFlow.first { !it.init }
        removeAbandonedProjections()
        val pending = chat.boardSteward?.pendingAtStartup().orEmpty()
        for (row in pending) {
            if (ledger.get(row.id) != null) continue
            try {
                acceptInbox(row)
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                Log.w("WorkCoordinator", "Cannot attach pending item ${row.id}", failure)
            }
        }
        ledger.freezeOnStart()
    }

    private fun removeAbandonedProjections() {
        fun clean(profile: java.io.File) {
            if (java.nio.file.Files.isSymbolicLink(profile.toPath())) return
            profile.listFiles()?.forEach { file ->
                val name = file.name
                if (name.startsWith("result-") && name.endsWith(".txt") &&
                    Uuid.parseOrNull(name.removePrefix("result-").removeSuffix(".txt")) != null
                ) file.delete()
            }
        }
        val profiles = java.io.File(app.filesDir, me.rerere.rikkihub.data.cli.AgyProfileStore.DIR)
        profiles.listFiles()?.forEach { owner ->
            if (!java.nio.file.Files.isSymbolicLink(owner.toPath())) {
                owner.listFiles()?.filter { it.name.startsWith("v-") }?.forEach(::clean)
            }
        }
        clean(java.io.File(app.filesDir, "${me.rerere.rikkihub.data.board.BoardAgyHost.DIR}/profile"))
    }

    suspend fun awaitRecovery() = ready.await()

    suspend fun approvalCurrent(conversationId: String, messageId: String): Boolean {
        ready.await()
        return ledger.approvalCurrent(conversationId, messageId)
    }

    suspend fun submitInbox(row: BoardStewardInboxEntity): Boolean {
        ready.await()
        return acceptInbox(row)
    }

    private suspend fun acceptInbox(row: BoardStewardInboxEntity): Boolean {
        val source = route(row.conversationId) ?: return false
        if (source.mode == CollaborationMode.SOLO || source.legacyBoard) return false
        val anchor = source.conversation.currentMessages.lastOrNull { it.role == MessageRole.USER }?.id?.toString()
            ?: row.conversationId
        val destination = target(source, anchor, source.apiModel?.id?.toString())
            ?.copy(inboxId = row.id, identity = row.source) ?: return false
        ledger.enqueue(WorkLedger.Spec(
            row.conversationId, anchor, "companion", row.text,
            backend = if (source.usesAgy) "AGY" else source.apiModel?.displayName.orEmpty(),
            contextKey = destination.branch, label = source.specialist?.name ?: "总管",
            payload = JsonInstant.encodeToString(destination), id = row.id, autoWake = source.config.autoWake,
        ), "inbox:${row.id}")
        return true
    }

    init {
        scope.launch(Dispatchers.IO) {
            ready.await()
            combine(ledger.observeReady(), reserved) { tasks, busy -> tasks.filterNot { it.id in busy } }
                .collect { tasks -> tasks.forEach(::schedule) }
        }
    }

    private fun schedule(queued: WorkTask) {
        val worker = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val id = Uuid.parse(queued.conversationId)
            val foreground = Uuid.random()
            foregroundJobs[foreground] = currentCoroutineContext()[Job]!!
            val started = ChatGenerationForegroundService.acquire(app, foreground, id)
            try {
                if (queued.role == "main") chat.awaitMainSlot(id)
                permit(queued.role == "main" && queued.backend.startsWith("AGY")) {
                    if (queued.role == "main") {
                        chat.resumeMainWork(id) { generate ->
                            val task = ledger.claim(queued.id) ?: return@resumeMainWork
                            run(task) { _, _ -> generate() }
                        }
                    } else {
                        val task = ledger.claim(queued.id) ?: return@permit
                        run(task) { segment, route -> chat.executeAssignment(segment, route) }
                    }
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                Log.e("WorkCoordinator", "Task ${queued.id} could not settle", failure)
            } finally {
                foregroundJobs.remove(foreground)
                if (started) ChatGenerationForegroundService.release(app, foreground)
            }
        }
        if (jobs.putIfAbsent(queued.id, worker) != null) {
            worker.cancel()
            return
        }
        reserved.update { it + queued.id }
        worker.invokeOnCompletion {
            jobs.remove(queued.id, worker)
            reserved.update { it - queued.id }
        }
        worker.start()
    }

    private suspend fun <T> permit(agyMain: Boolean, block: suspend () -> T): T {
        if (agyMain) return mainChannel.withLock { permit(false, block) }
        while (true) {
            val count = combine(active, settings.settingsFlow) { n, state -> n to state.toolExecution.effectiveLimit() }
                .first { (n, limit) -> n < limit }.first
            if (active.compareAndSet(count, count + 1)) break
        }
        return try { block() } finally { active.update { it - 1 } }
    }

    private suspend fun route(id: String): CompanionRoute? {
        val conversation = chat.boardStewardView(Uuid.parse(id)) ?: return null
        return chat.boardSteward?.route(conversation)
    }

    private suspend fun target(route: CompanionRoute, anchor: String, model: String?): WorkTarget? {
        val conversation = route.conversation
        val cli = conversation.cliSession
        val mode = if (cli != null) chat.resolveCliProfileMode(conversation) else null
        if (cli != null && (cli.agentId != CliAgent.AGY || mode == AgyProfileMode.RAW_AGY)) return null
        val policy = ContextJournal.policy(conversation.id)
        val projected = policy.project(conversation)
        val messages = if (cli?.agentId == CliAgent.AGY) projected.messageNodes.withoutLocalCommands()
            .map { it.currentMessage } else projected.currentMessages
        val at = messages.indexOfFirst { it.id.toString() == anchor }
        if (at < 0 && anchor != conversation.id.toString() || messages.drop(at + 1).any { it.isClearContextCheckpoint }) return null
        val prefix = messages.take(at + 1)
        val dependencies = if (cli?.agentId == CliAgent.AGY) {
            prefix.limitContext(route.assistant.contextMessageLimit)
        } else prefix
        val branch = CliPrompts.hash(buildString {
            for (message in dependencies) {
                appendLine(message.id)
                appendLine(message.toRawText())
                for (tool in message.getTools()) appendLine(JsonInstant.encodeToString(tool))
            }
        })
        val actor = route.assistant
        val authorization = CliPrompts.hash(listOf(
            conversation.assistantId, conversation.generation, conversation.subagents,
            conversation.workspaceCwd, conversation.workspaceCwdScoped, conversation.customSystemPrompt,
            actor.workspaceId, actor.workspaceId?.let { chat.workFileAccess(it) },
            actor.subagents, actor.enabled, actor.enabledSkills,
            actor.localTools, actor.mcpServers, actor.enableMemory, actor.useGlobalMemory,
            actor.mcpServers.sortedBy { it.toString() }.map { route.settings.mcpAuthorization(it, actor.id) },
            route.config, route.board?.id, route.specialist?.executionRevision,
            actor.chatModelId ?: route.settings.chatModelId, mode, cli?.agentId, cli?.modelId, cli?.modeId,
            cli?.configValues?.toSortedMap(), cli?.permissionMode, policy.copy(compressionHint = null),
            ContextJournal.policy(conversation.id, "companion").copy(compressionHint = null),
        ).joinToString("\u0000"))
        return WorkTarget(branch, authorization, model = model, process = process,
            permissionEpoch = actor.workspaceId?.let(chat::workEpoch))
    }

    private fun dispatchFingerprint(message: UIMessage) = CliPrompts.hash(buildString {
        appendLine(message.id)
        appendLine(message.toRawText())
        for (tool in message.getTools()) {
            appendLine(tool.toolCallId)
            appendLine(tool.toolName)
            appendLine(tool.input)
            appendLine(JsonInstant.encodeToString(tool.output))
        }
    })

    private suspend fun protectDispatch(task: WorkTask, run: WorkRun) {
        val conversation = checkNotNull(chat.getConversationIfLoaded(Uuid.parse(task.conversationId)))
        val reply = checkNotNull(conversation.currentMessages.lastOrNull { it.id == run.replyId })
        val operation = "wait:${task.attempt}"
        check(ledger.beginOperation(task, operation, "WAIT", dispatchFingerprint(reply), reply.id.toString()))
        check(ledger.settleOperation(task, operation, WorkStage.PROCESSED))
    }

    private suspend fun checkDispatch(task: WorkTask, source: CompanionRoute) {
        if (task.role != "main" || task.attempt <= 1) return
        val wait = ledger.operations(task.id).filter { it.name == "WAIT" && it.stage == WorkStage.PROCESSED }
            .maxByOrNull { it.attempt } ?: return
        val current = source.conversation.currentMessages.singleOrNull { it.id.toString() == wait.scope }
        check(current != null && dispatchFingerprint(current) == wait.parametersHash) {
            "原派发消息已编辑、删除或不在当前分支。成果保留，未投递。"
        }
    }

    private suspend fun valid(task: WorkTask, destination: WorkTarget): Boolean {
        val source = route(task.conversationId) ?: return false
        val now = target(source, destination.deliveryAnchor ?: task.anchor, destination.model) ?: return false
        return now.branch == destination.branch && now.authorization == destination.authorization &&
            (destination.process != process || now.permissionEpoch == destination.permissionEpoch)
    }

    suspend fun main(
        conversation: Conversation,
        model: Uuid?,
        approval: String? = null,
        block: suspend () -> Unit,
    ) {
        ready.await()
        val anchor = conversation.cliHistoryMessages().lastOrNull { it.role == MessageRole.USER } ?: return block()
        val source = chat.boardSteward?.route(conversation) ?: return block()
        val destination = target(source, anchor.id.toString(), model?.toString()) ?: return block()
        val spec = WorkLedger.Spec(
            conversation.id.toString(), anchor.id.toString(), "main", anchor.toRawText(),
            backend = conversation.cliSession?.let { "AGY ${it.modelId ?: it.configValues["model"].orEmpty()}" } ?: model.toString(),
            contextKey = destination.branch, autoWake = source.config.autoWake, label = source.assistant.name.ifBlank { "主聊" },
            payload = JsonInstant.encodeToString(destination),
        )
        permit(conversation.cliSession != null) {
            val approved = approval?.let { ledger.claimApproved(spec.conversationId, it) }
            val task = approved ?: ledger.enqueueStarted(spec, spec.id) ?: return@permit
            val job = currentCoroutineContext()[Job]!!
            jobs[task.id] = job
            reserved.update { it + task.id }
            try {
                run(task, approved != null) { _, _ -> block() }
            } finally {
                jobs.remove(task.id, job)
                reserved.update { it - task.id }
            }
        }
    }

    private suspend fun run(task: WorkTask, approval: Boolean = false, execute: suspend (WorkRun, CompanionRoute) -> Unit) {
        var segment: WorkRun? = null
        try {
            val destination = JsonInstant.decodeFromString<WorkTarget>(task.payload)
            val source = checkNotNull(route(task.conversationId)) { "原会话已删除或角色不可用。" }
            check(valid(task, destination)) { "目标分支、角色、模型、上下文或权限已改变。原成果已保留。" }
            val resumeVersion = if (task.role == "main" && task.attempt > 1 && task.backend.startsWith("AGY")) {
                ledger.operations(task.id).singleOrNull { it.name == "RESUME_TEXT" && it.attempt == task.attempt }?.scope
            } else null
            val prefix = resumeVersion?.let { ledger.text(it) }
            if (!approval && prefix == null) checkDispatch(task, source)
            val events = ledger.inbox(task)
            val resuming = !approval && (task.attempt > 1 || events.isNotEmpty() || destination.version != null)
            val delivery = when {
                prefix != null -> buildJsonObject {
                    put("source", "RikkiHub")
                    put("type", "continue_truncated_text")
                    put("task", task.id)
                    put("instruction", "Continue the accepted text below. Return only new text after its last character. Do not use tools.")
                    put("progress", prefix.takeLast(8192).dropWhile { it.isLowSurrogate() })
                }.toString()
                resuming -> delivery(task, destination, events)
                else -> null
            }
            val run = WorkRun(ledger, task, destination, source.config, events, delivery, resuming,
                workspaceId = source.assistant.workspaceId?.toString(), resumedText = prefix, resumedVersion = resumeVersion) {
                valid(task, destination) && (delivery?.contains("\"files\":") != true ||
                    chat.canReadWorkFiles(checkNotNull(route(task.conversationId)), task.role, destination.model))
            }
            segment = run
            withContext(run) {
                currentCoroutineContext().ensureActive()
                check(ledger.get(task.id)?.status == WorkStatus.RUNNING)
                run.files.recording { run.recording { execute(run, source) } }
                run.failure?.let { error(it) }
                if (task.role == "main" && run.approvalMessage == null &&
                    (run.waiting || task.attempt > 1 && run.replyId != null)
                ) protectDispatch(task, run)
                when {
                    run.approvalMessage != null -> ledger.awaitApproval(task, checkNotNull(run.approvalMessage))
                    run.waiting -> ledger.park(task)
                    else -> ledger.finish(task, run.body.orEmpty())
                }
            }
        } catch (failure: Throwable) {
            withContext(NonCancellable) {
                val current = ledger.get(task.id)
                val reason = failure.message?.take(1000) ?: failure.javaClass.simpleName
                when {
                    current?.status == WorkStatus.STOPPING -> ledger.stopped(task, segment?.cancellationUnconfirmed == true)
                    failure is WorkFiles.SaveFailure -> ledger.fail(task, reason, unknown = true)
                    failure is ServiceTimeout -> ledger.interrupt(task, "FOREGROUND_SERVICE_TIMEOUT")
                    failure is CancellationException && task.role == "main" -> ledger.stopped(task, segment?.cancellationUnconfirmed == true)
                    segment?.received == true -> ledger.fail(task, "后续处理失败。$reason", segment.uncertain)
                    segment?.sent == true -> ledger.deliveryFailed(task, "投递后回执待核实。$reason", unknown = true)
                    ledger.inbox(task).isNotEmpty() -> ledger.deliveryFailed(task, "尚未送达。$reason")
                    else -> ledger.fail(task, reason, segment?.uncertain == true || segment?.waiting == true || failure is CancellationException)
                }
            }
            throw failure
        } finally {
            segment?.releaseDocuments()
        }
    }

    private suspend fun delivery(task: WorkTask, destination: WorkTarget, events: List<WorkDelivery>): String {
        val input = ledger.input(task)
        val materials = events.map { event ->
            val sender = event.senderId?.let { ledger.get(it) }
            val version = event.versionId?.let { checkNotNull(ledger.version(it)) }
            val text = version?.let { ledger.text(it.id) }
            val recipient = if (destination.forwardedFrom != null && sender?.parentId == destination.forwardedFrom) {
                ledger.get(destination.forwardedFrom)
            } else task
            val files = if (event.kind == WorkKind.RESULT && sender != null && sender.parentId == recipient?.id && recipient != null) {
                if (recipient.id == task.id) check(valid(sender, JsonInstant.decodeFromString<WorkTarget>(sender.payload))) {
                    "成果的来源授权或目标已变更，未自动转交。"
                }
                WorkFiles.forDelivery(ledger, sender, recipient) {
                    chat.canReadWorkFiles(checkNotNull(route(task.conversationId)), task.role, destination.model)
                }
            } else null
            buildJsonObject {
                if (!files.isNullOrEmpty()) put("files", files)
                put("id", event.id)
                put("kind", event.kind.name)
                put("sender", sender?.label ?: "user")
                sender?.let { put("task", it.id); put("status", it.status.name) }
                event.error?.let { put("error", it) }
                event.questionId?.let { put("question", it) }
                version?.let { put("version", it.id); put("sha256", it.sha256); put("text", text) }
            }
        }
        val forwarded = destination.version?.let { ledger.text(it) }
        val draft = task.draftId?.let { ledger.text(it) }
        return buildJsonObject {
            put("source", "RikkiHub")
            put("type", "internal_task_event")
            put("task", task.id)
            put("goal", input)
            draft?.let { put("progress", it) }
            forwarded?.let { put("document", it) }
            putJsonArray("events") { materials.forEach { add(it) } }
        }.toString()
    }

    internal class ServiceTimeout : CancellationException("FOREGROUND_SERVICE_TIMEOUT")

    suspend fun stopForeground(generation: Uuid, main: Job?): Boolean {
        val job = foregroundJobs[generation] ?: main ?: return false
        val entry = jobs.entries.firstOrNull { it.value === job } ?: return false
        val task = ledger.get(entry.key) ?: return false
        if (jobs[entry.key] === job) control(task, generation.toString(), WorkAction.STOP)
        return true
    }

    fun interrupt(generation: Uuid) {
        foregroundJobs[generation]?.cancel(ServiceTimeout())
    }

    suspend fun control(
        task: WorkTask, operationId: String, action: WorkAction, scope: Map<String, Long>? = null,
        redirect: Boolean = false,
    ): Boolean {
        ready.await()
        if (redirect) {
            if (action != WorkAction.RETRY) return false
            val source = route(task.conversationId) ?: return false
            return redirect(task, task.conversationId, WorkLedger.Recipient(source.conversation), false, operationId)
        }
        val changed = ledger.control(task.id, task.attempt, task.revision, operationId, action, scope) ?: return false
        for (affected in changed) {
            when (affected.status) {
                WorkStatus.STOPPING -> jobs[affected.id]?.cancel()
                WorkStatus.STOPPED -> {
                    jobs[affected.id]?.cancel()
                    ledger.stoppedApprovalMessage(affected)?.let {
                        chat.cancelWorkApproval(Uuid.parse(affected.conversationId), it)
                    }
                }
                WorkStatus.PAUSED -> jobs[affected.id]?.cancel()
                else -> Unit
            }
        }
        return true
    }

    suspend fun instruct(task: WorkTask, text: String, operationId: String): Boolean {
        ready.await()
        if (text.isBlank()) return false
        val question = task.questionId
        return ledger.message(null, task, text, operationId,
            if (question == null) WorkKind.INSTRUCTION else WorkKind.REPLY, wake = true, questionId = question) != null
    }

    /** Capture ownership before the deletion transaction removes task and approval records. */
    suspend fun beforeMessageDeletion(id: Uuid): suspend () -> Unit {
        val active = ledger.list(id.toString()).filterNot { it.status.terminal }
        val approvals = active.filter { it.status == WorkStatus.PAUSED || it.status == WorkStatus.INTERRUPTED }.associateWith { task ->
            ledger.operations(task.id).singleOrNull {
                it.name == "APPROVAL" && it.attempt == task.attempt && it.stage == WorkStage.PENDING
            }?.scope
        }
        return {
            for (previous in active) {
                val job = jobs[previous.id]
                val current = ledger.get(previous.id)
                if (current == null || current.status == WorkStatus.UNKNOWN && current.attempt == previous.attempt) {
                    job?.cancel()
                    approvals[previous]?.let { chat.cancelWorkApproval(id, it) }
                } else if (job != null && current.status == WorkStatus.RUNNING &&
                    !valid(current, JsonInstant.decodeFromString<WorkTarget>(current.payload))
                ) {
                    if (ledger.interrupt(current, "CONTEXT_CHANGED")) job.cancel()
                }
            }
        }
    }

    private fun deliveryQuestions(chat: Conversation): List<UIMessage> =
        ContextJournal.policy(chat.id).project(chat).cliHistoryMessages().afterContextClear()
            .filter { it.role == MessageRole.USER && !it.isContextCheckpoint && !it.isSynthetic }

    suspend fun anchors(id: String): Map<String, String> {
        val recipient = route(id)?.conversation ?: return emptyMap()
        return deliveryQuestions(recipient).asReversed().associate { message ->
            message.id.toString() to message.toRawText().trim().take(100)
        }
    }

    suspend fun redirect(
        task: WorkTask, conversationId: String, recipient: WorkLedger.Recipient, companion: Boolean, operation: String,
        selectedAnchor: String? = null,
    ): Boolean {
        ready.await()
        val source = route(conversationId) ?: return false
        if (recipient != WorkLedger.Recipient(source.conversation) || companion && source.mode == CollaborationMode.SOLO) return false
        val questions = deliveryQuestions(source.conversation)
        if (selectedAnchor != null && questions.none { it.id.toString() == selectedAnchor }) return false
        val anchor = selectedAnchor ?: questions.lastOrNull()?.id?.toString() ?: conversationId
        val model = source.assistant.chatModelId ?: source.settings.chatModelId
        val destination = target(source, anchor, model.toString())?.copy(
            version = task.draftId, deliveryAnchor = anchor, forwardedFrom = task.id,
        ) ?: return false
        val spec = WorkLedger.Spec(
            conversationId, anchor, if (companion) "companion" else "main", ledger.input(task),
            backend = if (if (companion) source.usesAgy else source.conversation.cliSession != null) "AGY" else model.toString(),
            label = task.label, contextKey = destination.branch, autoWake = source.config.autoWake,
            payload = JsonInstant.encodeToString(destination),
        )
        return ledger.redirect(task, recipient, spec, operation)
    }

    suspend fun transfer(
        versionId: String, conversationId: String, recipient: WorkLedger.Recipient, companion: Boolean, operationId: String,
    ): Boolean {
        ready.await()
        val version = ledger.version(versionId)?.takeIf { it.kind == "DOCUMENT" || it.kind == "VAULT" } ?: return false
        val source = route(conversationId) ?: return false
        if (recipient != WorkLedger.Recipient(source.conversation)) return false
        if (companion && source.mode == CollaborationMode.SOLO) return false
        val anchor = source.conversation.currentMessages.lastOrNull { it.role == MessageRole.USER }?.id?.toString() ?: conversationId
        val model = source.assistant.chatModelId ?: source.settings.chatModelId
        val destination = target(source, anchor, model.toString())?.copy(version = version.id) ?: return false
        val dispatch = WorkLedger.Spec(
            conversationId, anchor, if (companion) "companion" else "main", version.label,
            backend = if (if (companion) source.usesAgy else source.conversation.cliSession != null) "AGY" else model.toString(),
            label = version.label,
            contextKey = destination.branch, autoWake = source.config.autoWake, payload = JsonInstant.encodeToString(destination),
        )
        return ledger.reference(conversationId, versionId, recipient, dispatch, operationId)
    }
}
