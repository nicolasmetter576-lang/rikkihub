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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.board.WorkStage
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.ai.mcp.mcpAuthorization
import me.rerere.rikkihub.data.ai.mcp.workAction
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.board.WorkAction
import me.rerere.rikkihub.data.board.WorkDelivery
import me.rerere.rikkihub.data.board.WorkKind
import me.rerere.rikkihub.data.board.WorkLedger
import me.rerere.rikkihub.data.board.WorkLedger.RecoveryReason
import me.rerere.rikkihub.data.board.WorkStatus
import me.rerere.rikkihub.data.board.WorkTask
import me.rerere.rikkihub.data.board.evidence
import me.rerere.rikkihub.data.board.internalRecord
import me.rerere.rikkihub.data.board.expiredCall
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.entity.BoardStewardInboxEntity
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.SubagentPolicy
import me.rerere.rikkihub.data.model.PendingToolRef
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.ai.ui.limitContext
import java.util.concurrent.ConcurrentHashMap
import kotlin.uuid.Uuid
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

// DB60 included both policy strings in the task's authorization hash. A new grant
// cannot be represented by that format and must invalidate the old recipient.
internal fun SubagentPolicy.workAuthorization(format: Int): String {
    val current = toString()
    return if (format == 0 && current.endsWith(", externalGrants={})"))
        current.removeSuffix(", externalGrants={})") + ")" else current
}

internal class WorkCoordinator(
    val ledger: WorkLedger,
    private val app: Application,
    private val scope: AppScope,
    private val settings: SettingsStore,
    private val chat: ChatService,
) {
    private val foregroundJobs = ConcurrentHashMap<Uuid, Job>()
    private val jobs = ConcurrentHashMap<String, Job>()
    private val reserved = MutableStateFlow(emptyMap<String, String?>())
    private val active = MutableStateFlow(0)
    private val mainChannel = Mutex()
    private val process = Uuid.random().toString()
    private val ready = scope.async(Dispatchers.IO) {
        settings.settingsFlow.first { !it.init }
        removeAbandonedProjections()
        val pending = chat.boardSteward?.pendingAtStartup().orEmpty()
        for (row in pending) {
            if (ledger.get(row.id) != null || CompanionRoute.materialInput(row) != null) continue
            try {
                val text = chat.boardSteward?.inboxOriginal(Uuid.parse(row.conversationId), row.id) ?: continue
                acceptInbox(row.copy(text = text))
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                Log.w("WorkCoordinator", "Cannot attach pending item ${row.id}", failure)
            }
        }
        ledger.freezeOnStart()
        val interrupted = ledger.pendingRecovery().filter {
            it.role == "main" && !it.backend.startsWith("AGY") && it.status == WorkStatus.INTERRUPTED &&
                it.resumeStatus in setOf(WorkStatus.RUNNING, WorkStatus.PAUSED)
        }
        for (key in interrupted.map { it.conversationId }.distinct()) {
            val id = Uuid.parseOrNull(key) ?: continue
            try {
                val conversation = chat.boardStewardView(id) ?: continue
                val pending = ledger.restoreMainApprovals(conversation) { run ->
                    val page = ContextJournal.page(id, runId = run)
                    if (page.preferences.enabled && !page.preferences.optedOut)
                        page.records.singleOrNull { it.role == "main" && it.id == run }?.anchor else null
                }
                if (pending.isNotEmpty()) chat.restoreWorkApprovals(id, pending)
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                Log.w("WorkCoordinator", "Could not match interrupted approvals for $id", failure)
            }
        }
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

    suspend fun approvalCurrent(conversationId: String, messageId: String, target: PendingToolRef): Boolean {
        ready.await()
        return ledger.approvalCurrent(conversationId, messageId, target)
    }

    suspend fun submitInbox(row: BoardStewardInboxEntity): Boolean {
        ready.await()
        return acceptInbox(row, incoming = true)
    }

    private suspend fun acceptInbox(row: BoardStewardInboxEntity, incoming: Boolean = false): Boolean {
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
        ), "inbox:${row.id}", inbox = row.takeIf { incoming })
        return true
    }

    init {
        scope.launch(Dispatchers.IO) {
            ready.await()
            combine(ledger.observeReady(), reserved) { tasks, busy ->
                // A companion serializes its own history. Queue behind that lane before taking a model slot.
                val lanes = busy.values.filterNotNullTo(hashSetOf())
                tasks.filter { it.id !in busy && (it.role != "companion" || lanes.add(it.conversationId)) }
            }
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
                val isolated = queued.role == "main" && ledger.isolatedHistory(queued)
                val decision = if (queued.role == "main") ledger.savedDecision(queued) else null
                if (queued.role == "main") chat.awaitMainSlot(id, isolated)
                permit(queued.role == "main" && queued.backend.startsWith("AGY")) {
                    if (queued.role == "main") {
                        chat.resumeMainWork(id, isolated, decision) { generate ->
                            val task = ledger.claim(queued.id) ?: return@resumeMainWork
                            run(task, approval = decision != null) { _, _ -> generate() }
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
        reserved.update { it + (queued.id to queued.conversationId.takeIf { queued.role == "companion" }) }
        worker.invokeOnCompletion {
            jobs.remove(queued.id, worker)
            reserved.update { it - queued.id }
        }
        worker.start()
    }

    internal class Slot(
        private val acquire: suspend () -> Unit,
        private val release: () -> Unit,
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Slot>
        private val lock = Mutex()
        private var waiting = 0
        private var held = false

        suspend fun <T> use(block: suspend () -> T): T {
            acquire()
            held = true
            return try { withContext(this) { block() } } finally {
                if (held) release()
            }
        }

        suspend fun awaitDecision(block: suspend () -> Boolean): Boolean {
            lock.withLock {
                if (waiting++ == 0 && held) {
                    held = false
                    release()
                }
            }
            try {
                return block()
            } finally {
                lock.withLock {
                    if (--waiting == 0) {
                        acquire()
                        held = true
                    }
                }
            }
        }
    }

    private suspend fun <T> permit(agyMain: Boolean, block: suspend () -> T): T {
        if (agyMain) return mainChannel.withLock { permit(false, block) }
        return Slot(
            acquire = {
                while (true) {
                    val count = combine(active, settings.settingsFlow) { n, state -> n to state.toolExecution.effectiveLimit() }
                        .first { (n, limit) -> n < limit }.first
                    if (active.compareAndSet(count, count + 1)) break
                }
            },
            release = { active.update { it - 1 } },
        ).use(block)
    }

    private suspend fun route(id: String): CompanionRoute? {
        val conversation = chat.boardStewardView(Uuid.parse(id)) ?: return null
        return chat.boardSteward?.route(conversation)
    }

    internal suspend fun target(route: CompanionRoute, anchor: String, model: String?, format: Int = 1): WorkTarget? {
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
            conversation.assistantId, conversation.generation, conversation.subagents.workAuthorization(format),
            conversation.workspaceCwd, conversation.workspaceCwdScoped, conversation.customSystemPrompt,
            actor.workspaceId, actor.workspaceId?.let { chat.workFileAccess(it) },
            actor.subagents.workAuthorization(format), actor.enabled, actor.enabledSkills,
            actor.localTools, actor.mcpServers, actor.enableMemory, actor.useGlobalMemory,
            actor.mcpServers.sortedBy { it.toString() }.map { route.settings.mcpAuthorization(it, actor.id) },
            if (format == 0) {
                // DB60 persisted a hash of the complete, pre-overrideFields data class representation.
                val stored = conversation.collaborationOverride ?: actor.collaboration ?: route.config.copy(
                    peerMessaging = false, activeWake = false, allowRedispatch = false, companionSubagents = false,
                )
                if (stored.overrideFields == null) stored.toString().removeSuffix(", overrideFields=null)") + ")" else stored
            } else route.config.executionSettings(),
            route.board?.id, route.specialist?.executionRevision,
            actor.chatModelId ?: route.settings.chatModelId, mode, cli?.agentId, cli?.modelId, cli?.modeId,
            cli?.configValues?.toSortedMap(), cli?.permissionMode, policy.copy(compressionHint = null),
            ContextJournal.policy(conversation.id, "companion").copy(compressionHint = null),
        ).joinToString("\u0000"))
        return WorkTarget(branch, authorization, model = model, process = process, format = format,
            recipient = actor.id.toString(), directory = conversation.workspaceCwd,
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
        val wait = ledger.operations(task.id).filter {
            it.operationId == "wait:${it.attempt}" && it.name == "WAIT" && it.stage == WorkStage.PROCESSED
        }
            .maxByOrNull { it.attempt } ?: return
        val current = source.conversation.currentMessages.singleOrNull { it.id.toString() == wait.scope }
        check(current != null && dispatchFingerprint(current) == wait.parametersHash) {
            "原派发消息已编辑、删除或不在当前分支。成果保留，未投递。"
        }
    }

    private suspend fun targetChange(
        task: WorkTask, destination: WorkTarget, source: CompanionRoute,
    ): RecoveryReason? {
        if (task.role == "main" && (task.backend.startsWith("AGY") != (source.conversation.cliSession != null))) {
            return RecoveryReason.MODEL
        }
        val now = target(source, destination.deliveryAnchor ?: task.anchor, destination.model, destination.format)
            ?: return RecoveryReason.BRANCH
        return when {
            now.branch != destination.branch -> RecoveryReason.BRANCH
            destination.format > 0 && destination.directory != now.directory -> RecoveryReason.DIRECTORY
            task.role == "main" && destination.recipient?.let { Uuid.parseOrNull(it) } != null &&
                destination.recipient != now.recipient -> RecoveryReason.ROLE
            destination.process == process && now.permissionEpoch != destination.permissionEpoch -> RecoveryReason.GRANT
            now.authorization == destination.authorization -> null
            task.role == "main" && destination.model != null && destination.model !=
                (source.assistant.chatModelId ?: source.settings.chatModelId).toString() -> RecoveryReason.MODEL
            destination.format == 0 -> RecoveryReason.LEGACY
            else -> RecoveryReason.GRANT
        }
    }

    private suspend fun valid(task: WorkTask, destination: WorkTarget): Boolean {
        val source = route(task.conversationId) ?: return false
        return targetChange(task, destination, source) == null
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
            reserved.update { it + (task.id to null) }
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
                ledger.operations(task.id).singleOrNull { it.internalRecord && it.name == "RESUME_TEXT" && it.attempt == task.attempt }?.scope
            } else null
            val prefix = resumeVersion?.let { ledger.text(it) }
            if (!approval && prefix == null) checkDispatch(task, source)
            val events = ledger.inbox(task)
            val review = ledger.reviewed(task)
            val interruptedBatch = if (approval || task.attempt <= 1 || task.backend.startsWith("AGY") ||
                events.isNotEmpty() || review != null) emptyList() else ledger.operations(task.id)
                .filter { it.attempt == task.attempt - 1 }.takeIf { it.any { call -> call.expiredCall } }.orEmpty()
            // Until claim, the inbox itself still supplies the original request and its reading position.
            val unclaimed = task.attempt > 1 && destination.inboxId != null &&
                chat.boardSteward?.observeInbox(source)?.first()?.any { it.row.id == destination.inboxId } == true
            val resuming = !approval && (task.attempt > 1 && !unclaimed || events.isNotEmpty() || destination.version != null || review != null)
            val delivery = when {
                prefix != null -> buildJsonObject {
                    put("source", "RikkiHub")
                    put("type", "continue_truncated_text")
                    put("task", task.id)
                    put("instruction", "Continue the accepted text below. Return only new text after its last character. Do not use tools.")
                    put("progress", prefix.takeLast(8192).dropWhile { it.isLowSurrogate() })
                }.toString()
                resuming -> delivery(task, destination, events, review, unclaimed, source)
                else -> null
            }
            val run = WorkRun(ledger, task, destination, source.config, events, delivery, resuming,
                freehand = chat.freehandWorkspace(source.assistant) != null,
                lookupLocation = chat::workLookupLocation,
                filesScope = if (source.conversation.workspaceCwdScoped)
                    me.rerere.workspace.WorkspaceFilesScope.normalize(source.conversation.workspaceCwd) else null,
                workspaceId = source.assistant.workspaceId?.toString(), resumedText = prefix, resumedVersion = resumeVersion,
                deliveryVersion = review?.version ?: destination.version, slot = currentCoroutineContext()[Slot],
                interruptedBatch = interruptedBatch,
                withheld = if (resuming) ledger.withheld(task, destination.forwardedFrom) else emptySet()) {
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
                    segment?.deliveryHistoryFailed == true -> ledger.interrupt(task, "DELIVERY_HISTORY_NOT_SAVED")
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

    private suspend fun delivery(
        task: WorkTask, destination: WorkTarget, events: List<WorkDelivery>, review: WorkLedger.Decision?,
        unclaimed: Boolean, source: CompanionRoute,
    ): String {
        val input = if (unclaimed) null else ledger.input(task)
        val canReply = task.role != "main" || source.mode != CollaborationMode.SOLO || source.dispatchEnabled
        val materials = events.map { event ->
            val sender = event.senderId?.let { ledger.get(it) }
            val version = event.versionId?.let { checkNotNull(ledger.version(it)) }
            val text = version?.let { ledger.text(it.id) }
            val recipient = if (destination.forwardedFrom != null && sender?.parentId == destination.forwardedFrom) {
                ledger.get(destination.forwardedFrom)
            } else task
            val files = if (event.kind == WorkKind.RESULT && sender != null && sender.parentId == recipient?.id &&
                recipient != null && (review?.version == null || event.versionId != review.version)) {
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
                if (event.kind == WorkKind.QUESTION && canReply) {
                    put("reply", buildJsonObject {
                        put("action", "reply")
                        put("question", event.id)
                        put("text", "<answer>")
                    })
                }
                event.questionId?.let { put("question", it) }
                version?.let { put("version", it.id); put("sha256", it.sha256); put("text", text) }
            }
        }
        val selected = review?.version ?: destination.version
        val received = if (review?.version != null && !review.newTask) {
            ledger.deliveries(task.id).any { it.targetId == task.id && it.versionId == selected && it.receivedAt != null } &&
                ledger.history(task)?.contains(review.version) == true
        } else false
        val forwarded = selected?.takeUnless { received || events.any { event -> event.versionId == it } }?.let { ledger.text(it) }
        val resolutions = review?.let { decision ->
            ledger.reviewInstructions(task.id, decision) { action -> externalCurrent(source, action) }
        }
        val draft = task.draftId?.let { ledger.text(it) }
        return buildJsonObject {
            put("source", "RikkiHub")
            put("type", "internal_task_event")
            put("task", task.id)
            if (input != null) put("goal", input)
            if (review != null) {
                put("review", checkNotNull(resolutions))
                put("instruction", "Resume using the supplied evidence and progress. Do not rerun completed work or unfinished tool arguments. " +
                    "HOLD means leave unresolved and continue only unrelated work. SKIP means omit this step. ALREADY_DONE is a user decision, not a verified receipt. Only REPEAT with a complete request authorizes repeating that action. Preserve all fields in that request.")
                selected?.let { put("selectedVersion", it) }
            }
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
        evidence: String? = null,
    ): Boolean {
        ready.await()
        if (redirect) {
            if (action != WorkAction.RETRY) return false
            val source = route(task.conversationId) ?: return false
            return redirect(task, task.conversationId, WorkLedger.Recipient(source.conversation), false, operationId)
        }
        if (action == WorkAction.RESUME) {
            val current = ledger.get(task.id) ?: return false
            if (current.status == WorkStatus.INTERRUPTED && current.revision == task.revision && current.attempt == task.attempt &&
                !recovery(current).canResume(current)) return false
        }
        val changed = ledger.control(task.id, task.attempt, task.revision, operationId, action, scope, evidence) ?: return false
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

    internal suspend fun review(task: WorkTask): WorkLedger.Review {
        val saved = recovery(task)
        if (saved.recordOnly) return saved
        return saved.copy(
            request = ledger.excerpt(task.inputId, assignment = task.parentId != null),
            excerpts = saved.saved.associate { it.id to ledger.excerpt(it.id).orEmpty() },
            draftBytes = task.draftId?.let { ledger.version(it)?.bytes },
        )
    }

    private fun externalCurrent(source: CompanionRoute, action: WorkLedger.ExternalAction): Boolean =
        source.assistant.id == action.assistant &&
            chat.mcpManager.getLiveTools(source.assistant).singleOrNull {
                it.serverId == action.server && it.tool.name == action.action
            }?.workAction(action.assistant) == action

    internal suspend fun recovery(task: WorkTask): WorkLedger.Review {
        val saved = ledger.review(task)
        if (saved.recordOnly) return saved
        val route = if (Uuid.parseOrNull(task.conversationId) == null) null else route(task.conversationId)
        val view = saved.copy(issues = saved.issues.map { issue ->
            if (issue.external != null && (route == null || !externalCurrent(route, issue.external))) {
                issue.copy(canRepeat = false, missingRequest = true)
            } else issue
        })
        // Restoring a suspended approval only reopens the original card. It grants no action.
        if (task.resumeStatus == WorkStatus.PAUSED || task.resumeStatus == WorkStatus.STOPPING) return view
        if (route == null) return view.copy(newTask = true, reason = RecoveryReason.CHAT)
        val reason = try {
            val destination = JsonInstant.decodeFromString<WorkTarget>(task.payload)
            targetChange(task, destination, route) ?: run {
                checkDispatch(task.copy(attempt = task.attempt + 1), route)
                if (task.backend.startsWith("AGY")) return view
                val relevant = ledger.deliveries(task.id).filter {
                    (it.kind == WorkKind.RESULT || it.kind == WorkKind.REPLY) &&
                    it.targetId == task.id && it.receivedAt == null &&
                    it.error != "RESULT_NOT_SELECTED" &&
                    (it.stage == WorkStage.PENDING || it.stage == WorkStage.FAILED && it.attempt == task.attempt && it.sentAt == null) }
                if (relevant.isEmpty()) return view
                val history = ledger.history(task)?.let { JsonInstant.decodeFromString<List<UIMessage>>(it) }
                    ?: route.conversation.currentMessages
                when {
                    canPairPending(history, relevant) -> return view
                    view.saved.isNotEmpty() && canPairPending(history, relevant.filterNot { it.kind == WorkKind.RESULT }) ->
                        return view.copy(requireVersion = true, reason = RecoveryReason.HISTORY)
                    else -> RecoveryReason.HISTORY
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: kotlinx.serialization.SerializationException) {
            RecoveryReason.LEGACY
        } catch (_: IllegalStateException) {
            RecoveryReason.BRANCH
        } catch (_: Exception) {
            RecoveryReason.HISTORY
        }
        val recipients = buildMap {
            put(route.reviewRecipient("main"), route.assistant.name.ifBlank { "主聊" })
            if (route.mode != CollaborationMode.SOLO) put(route.reviewRecipient("companion"), route.specialist?.name ?: "总管")
        }
        return view.copy(newTask = true, recipients = recipients, reason = reason, issues = view.issues.map {
            if (it.external == null) it else it.copy(canRepeat = false, missingRequest = true)
        })
    }

    private fun CompanionRoute.reviewRecipient(role: String): String {
        val recipient = WorkLedger.Recipient(conversation)
        val fingerprint = CliPrompts.hash(JsonInstant.encodeToString(listOf(
            key, recipient.assistantId, recipient.generation.toString(), role, pathFingerprint,
            assistant.workspaceId?.toString(), conversation.workspaceCwd, conversation.workspaceCwdScoped.toString(),
            assistant.chatModelId?.toString() ?: settings.chatModelId.toString(), conversation.cliSession?.agentId,
            conversation.cliSession?.modelId, specialistId?.takeIf { role == "companion" },
            mode.name.takeIf { role == "companion" }, apiModel?.id?.toString()?.takeIf { role == "companion" },
        )))
        return "$role/$fingerprint"
    }

    internal suspend fun resolve(task: WorkTask, decision: WorkLedger.Decision): Boolean {
        ready.await()
        if (ledger.resolutionAccepted(task, decision)) return true
        val current = ledger.get(task.id) ?: return false
        val confirmed = recovery(current)
        if (confirmed.key != decision.key || confirmed.newTask != decision.newTask ||
            confirmed.requireVersion && decision.version == null ||
            decision.choices.any { (id, choice) ->
                choice == WorkLedger.Resolution.REPEAT && confirmed.issues.none { it.id == id && it.canRepeat }
            }) return false
        if (!confirmed.newTask) return ledger.resolve(task, decision)
        val source = route(task.conversationId) ?: return false
        val anchor = source.conversation.currentMessages.lastOrNull { it.role == MessageRole.USER }?.id?.toString()
            ?: task.conversationId
        val model = source.assistant.chatModelId ?: source.settings.chatModelId
        val selection = decision.recipient?.takeIf { it in confirmed.recipients } ?: return false
        val role = selection.substringBefore('/')
        if (selection != source.reviewRecipient(role)) return false
        val companion = role == "companion"
        if (companion && source.mode == CollaborationMode.SOLO) return false
        val target = target(source, anchor, model.toString())?.copy(
            version = decision.version, forwardedFrom = task.id, recipient = role,
        ) ?: return false
        val spec = WorkLedger.Spec(
            task.conversationId, anchor, role, ledger.input(current),
            backend = if (if (companion) source.usesAgy else source.conversation.cliSession != null) "AGY" else model.toString(),
            label = if (companion) source.specialist?.name ?: "总管" else source.assistant.name,
            contextKey = target.branch, autoWake = source.config.autoWake, payload = JsonInstant.encodeToString(target),
        )
        return ledger.resolve(task, decision, spec)
    }

    suspend fun instruct(task: WorkTask, text: String, operationId: String, question: String? = task.questionId): Boolean {
        ready.await()
        if (text.isBlank()) return false
        return ledger.message(null, task, text, operationId,
            if (question == null) WorkKind.INSTRUCTION else WorkKind.REPLY, wake = true, questionId = question) != null
    }

    /** Capture ownership before the deletion transaction removes task and approval records. */
    suspend fun beforeMessageDeletion(id: Uuid): suspend () -> Unit {
        val active = ledger.list(id.toString()).filterNot { it.status.terminal }
        val approvals = active.filter { it.status == WorkStatus.PAUSED || it.status == WorkStatus.INTERRUPTED }.associateWith { task ->
            ledger.operations(task.id).singleOrNull {
                it.internalRecord && it.name == "APPROVAL" && it.attempt == task.attempt && it.stage == WorkStage.PENDING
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

internal suspend fun WorkLedger.reviewInstructions(
    taskId: String, decision: WorkLedger.Decision, externalCurrent: (WorkLedger.ExternalAction) -> Boolean = { false },
): JsonArray {
    val records = operations(decision.originalTask ?: taskId).associateBy { it.operationId }
    return JsonArray(decision.choices.map { (id, choice) ->
        val record = records[id]
        val repeat = choice == WorkLedger.Resolution.REPEAT
        val external = record?.evidence()?.external
        val request = if (repeat && record?.stage == WorkStage.UNKNOWN &&
            (external == null || !decision.newTask && externalCurrent(external))) repeatArguments(record) else null
        val resolution = if (repeat && request == null) WorkLedger.Resolution.HOLD else choice
        buildJsonObject {
            put("operation", id)
            put("name", record?.name)
            put("decision", resolution.name)
            record?.evidence()?.target?.let { put("target", it) }
            if (request != null) {
                external?.let {
                    put("service", it.server.toString())
                    put("action", it.action)
                }
                put("request", request)
            }
        }
    })
}

internal fun canPairPending(history: List<UIMessage>, events: List<WorkDelivery>): Boolean {
    val pending = events.mapNotNull { event ->
        when (event.kind) {
            WorkKind.RESULT -> event.senderId
            WorkKind.REPLY -> event.questionId
            else -> null
        }
    }.toMutableSet()
    if (pending.isEmpty()) return true
    for (message in history) for (tool in message.getTools()) {
        for (output in tool.output) {
            val id = (output.metadata?.get(WorkRun.RECEIPT) as? kotlinx.serialization.json.JsonPrimitive)?.content
            if (id != null) pending.remove(id)
        }
    }
    return pending.isEmpty()
}
