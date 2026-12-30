package me.rerere.rikkihub.service

import android.app.Application
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.isActive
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
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.board.WorkStage
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.ai.mcp.mcpAuthorization
import me.rerere.rikkihub.data.ai.mcp.workAction
import me.rerere.rikkihub.data.ai.tools.SubagentPresetModelSelection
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
import me.rerere.rikkihub.data.cli.AgyDispatch
import me.rerere.rikkihub.data.cli.AgyProfileMode
import me.rerere.rikkihub.data.cli.CliApprovalDecision
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.db.entity.BoardStewardInboxEntity
import me.rerere.rikkihub.data.model.CollaborationMode
import me.rerere.rikkihub.data.model.effectivePrimaryWorkspaceId
import me.rerere.rikkihub.data.model.effectiveWorkspaceBindingId
import me.rerere.rikkihub.data.model.effectiveWorkspaceIds
import me.rerere.rikkihub.data.model.SubagentPolicy
import me.rerere.rikkihub.data.model.PendingToolRef
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.repository.decodeSettings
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
    private val jobs = MutableStateFlow(emptyMap<String, Assignment>())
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

    suspend fun approvalCurrent(
        conversationId: String,
        messageId: String,
        target: PendingToolRef,
        publicMessageIds: Set<Uuid>? = null,
        publicMessage: UIMessage? = null,
        projectedPublicMessage: UIMessage? = null,
    ): Boolean {
        ready.await()
        return ledger.approvalCurrent(
            conversationId = conversationId,
            messageId = messageId,
            target = target,
            publicMessageIds = publicMessageIds,
            publicMessage = publicMessage,
            projectedPublicMessage = projectedPublicMessage,
        )
    }

    suspend fun submitInbox(row: BoardStewardInboxEntity): Boolean {
        ready.await()
        return acceptInbox(row, incoming = true)
    }

    private suspend fun acceptInbox(row: BoardStewardInboxEntity, incoming: Boolean = false): Boolean {
        val source = route(row.conversationId) ?: return false
        if (source.mode == CollaborationMode.SOLO || source.legacyBoard) return false
        val anchor = source.conversation.currentMessages
            .lastOrNull { it.role == MessageRole.USER && !it.isCancelledUnsent }?.id?.toString()
            ?: row.conversationId
        val destination = target(source, anchor, source.apiModel?.id?.toString(), role = "companion")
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
            combine(ledger.observeReady(), jobs) { tasks, busy ->
                // A companion serializes its own history. Queue behind that lane before taking a model slot.
                val lanes = busy.values.mapNotNullTo(hashSetOf()) { it.lane }
                tasks.filter { it.id !in busy && (it.role != "companion" || lanes.add(it.conversationId)) }
            }
                .collect { tasks -> tasks.forEach(::schedule) }
        }
    }

    private class Assignment(val job: Job, val queued: WorkTask? = null) {
        val lane = queued?.takeIf { it.role == "companion" }?.conversationId
        @Volatile var task: WorkTask? = null
        @Volatile var run: WorkRun? = null

        fun matches(current: WorkTask): Boolean {
            val active = task
            return if (active != null) {
                active.attempt == current.attempt && active.lease == current.lease
            } else queued != null && queued.attempt == current.attempt && queued.revision < current.revision
        }
    }

    private fun register(id: String, assignment: Assignment): Boolean =
        jobs.updateAndGet { busy ->
            if (assignment.queued != null && (id in busy || assignment.lane != null && busy.values.any {
                    it.lane == assignment.lane
                })
            ) busy else busy + (id to assignment)
        }[id] === assignment

    private fun remove(id: String, assignment: Assignment) {
        jobs.update { if (it[id] === assignment) it - id else it }
    }

    private fun schedule(queued: WorkTask) {
        lateinit var assignment: Assignment
        val worker = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val id = Uuid.parse(queued.conversationId)
            val foreground = Uuid.random()
            foregroundJobs[foreground] = assignment.job
            val started = ChatGenerationForegroundService.acquire(app, foreground, id)
            try {
                val main = queued.role == "main"
                val isolated = main && ledger.isolatedHistory(queued)
                val decision = if (main) ledger.savedDecision(queued) else null
                if (main) chat.awaitMainSlot(id, isolated)
                chat.workTurns.withTurn(id.takeIf { main }) {
                    suspend fun claim(): WorkTask? {
                        currentCoroutineContext().ensureActive()
                        return withContext(NonCancellable) {
                            ledger.claim(queued.id, queued.attempt, queued.revision)?.also { assignment.task = it }
                        }
                    }
                    if (main) {
                        chat.resumeMainWork(id, isolated, decision) { generate ->
                            val task = claim() ?: return@resumeMainWork
                            run(task, assignment, approval = decision != null) { _, _ -> generate() }
                        }
                    } else {
                        val task = claim() ?: return@withTurn
                        run(task, assignment) { segment, route -> chat.executeAssignment(segment, route) }
                    }
                }
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                Log.e("WorkCoordinator", "Task ${queued.id} could not settle", failure)
            } finally {
                foregroundJobs.remove(foreground, assignment.job)
                if (started) ChatGenerationForegroundService.release(app, foreground)
            }
        }
        assignment = Assignment(worker, queued)
        if (!register(queued.id, assignment)) {
            worker.cancel()
            return
        }
        worker.invokeOnCompletion { remove(queued.id, assignment) }
        worker.start()
    }

    /** A chat keeps its place while it lends the execution slot to another turn. */
    internal class Turns(private val settings: SettingsStore) {
        private class Ticket(val chat: Uuid?) {
            @Volatile var finished = false
        }

        private data class State(
            val active: Int = 0,
            val queue: List<Ticket> = emptyList(),
            val owners: Map<Uuid, Ticket> = emptyMap(),
            val waiting: Map<Ticket, String> = emptyMap(),
        ) {
            fun available(ticket: Ticket): Boolean {
                val owner = ticket.chat?.let(owners::get)
                return owner == null || owner === ticket
            }

            fun admit(ticket: Ticket) = copy(
                active = active + 1, queue = queue - ticket, waiting = waiting - ticket,
                owners = if (ticket.chat == null) owners else owners + (ticket.chat to ticket),
            )
        }

        private val state = MutableStateFlow(State())

        fun waitFor(chat: Uuid): Flow<String?> = state.map { snapshot ->
            val ticket = snapshot.owners[chat] ?: snapshot.queue.firstOrNull { it.chat == chat }
            ticket?.let(snapshot.waiting::get)
        }.distinctUntilChanged()

        private suspend fun acquire(ticket: Ticket) {
            currentCoroutineContext().ensureActive()
            val now = state.value
            if (!ticket.finished && now.queue.isEmpty() && now.available(ticket) &&
                now.active < settings.settingsFlow.value.toolExecution.effectiveLimit() && state.compareAndSet(now, now.admit(ticket))
            ) return
            state.update { it.copy(queue = it.queue + ticket, waiting = it.waiting + (ticket to "capacity")) }
            try {
                while (true) {
                    val (before, _) = combine(state, settings.settingsFlow) { snapshot, config ->
                        snapshot to config.toolExecution.effectiveLimit()
                    }.first { (snapshot, limit) ->
                        ticket.finished || snapshot.active < limit && snapshot.queue.firstOrNull(snapshot::available) === ticket
                    }
                    currentCoroutineContext().ensureActive()
                    if (ticket.finished) throw CancellationException("Turn ended")
                    if (before.active >= settings.settingsFlow.value.toolExecution.effectiveLimit()) continue
                    if (state.compareAndSet(before, before.admit(ticket))) return
                }
            } catch (failure: Throwable) {
                state.update { it.copy(queue = it.queue - ticket, waiting = it.waiting - ticket) }
                throw failure
            }
        }

        suspend fun <T> withTurn(chat: Uuid?, block: suspend () -> T): T {
            val ticket = Ticket(chat)
            val slot = Slot(
                acquire = { acquire(ticket) },
                release = { state.update { it.copy(active = it.active - 1) } },
                chat = chat,
                owner = currentCoroutineContext()[Job],
                onWait = { reason ->
                    state.update { it.copy(waiting = it.waiting + (ticket to reason)) }
                },
            )
            return try {
                slot.use(block)
            } finally {
                ticket.finished = true
                state.update {
                    it.copy(
                        owners = if (chat != null && it.owners[chat] === ticket) it.owners - chat else it.owners,
                        waiting = it.waiting - ticket, queue = it.queue - ticket,
                    )
                }
            }
        }
    }

    internal class Slot(
        private val acquire: suspend () -> Unit,
        private val release: () -> Unit,
        val chat: Uuid? = null,
        val owner: Job? = null,
        private val onWait: (String) -> Unit = {},
    ) : AbstractCoroutineContextElement(Key) {
        companion object Key : CoroutineContext.Key<Slot>
        private class Branch(val slot: Slot) : AbstractCoroutineContextElement(Key) {
            companion object Key : CoroutineContext.Key<Branch>
            var children = 0
            var waits = 0
        }

        private val resuming = Mutex()
        private val branches = mutableSetOf<Branch>()
        private val native = mutableSetOf<String>()
        private val issued = mutableSetOf<String>()
        private val waiting = linkedMapOf<Any, String>()
        private val paused = CompletableDeferred<Unit>()
        private var held = false
        private var closed = false

        private suspend fun resume() = resuming.withLock {
            owner?.ensureActive()
            synchronized(this) {
                if (closed) throw CancellationException("Turn ended")
                if (held) return@withLock
            }
            acquire()
            synchronized(this) {
                if (closed) {
                    release()
                    throw CancellationException("Turn ended")
                }
                held = true
            }
        }

        private fun yieldIfIdle() {
            // A tool and its workspace guard describe one call. Count its runnable leaves, including parallel children.
            if (!held || waiting.isEmpty() || native.isNotEmpty() || branches.any { it.children == 0 && it.waits == 0 }) return
            held = false
            onWait(waiting.values.first())
            release()
        }

        suspend fun <T> use(block: suspend () -> T): T {
            resume()
            return try {
                withContext(this) { block() }
            } finally {
                synchronized(this) {
                    closed = true
                    if (held) release()
                    held = false
                }
            }
        }

        suspend fun <T> branch(block: suspend () -> T): T {
            val branch = Branch(this)
            val enclosing = currentCoroutineContext()[Branch]
            val parent = synchronized(this) {
                val parent = enclosing?.takeIf { it.slot === this && it in branches }
                if (parent != null) parent.children++
                branches.add(branch)
                parent
            }
            return try {
                resume()
                val result = withContext(this + branch) { block() }
                // A timeout may have cancelled just the inner waiter and been handled as a refusal.
                currentCoroutineContext().ensureActive()
                owner?.ensureActive()
                resume()
                result
            } finally {
                synchronized(this) {
                    branches.remove(branch)
                    if (parent != null) parent.children--
                    yieldIfIdle()
                }
            }
        }

        @Synchronized
        fun nativeStarted(id: String) {
            if (closed || !held) throw CancellationException("Turn inactive")
            issued.add(id)
            native.add(id)
        }

        @Synchronized
        fun nativeIssued(id: String) = id in issued

        @Synchronized
        fun nativeFinished(id: String) {
            native.remove(id)
            yieldIfIdle()
        }

        suspend fun <T> awaitDecision(reason: String = "approval", block: suspend () -> T): T =
            whileWaiting(reason) { block() }

        fun pause() {
            paused.complete(Unit)
        }

        suspend fun awaitApproval(waiter: CompletableDeferred<CliApprovalDecision>, onPause: () -> Unit): CliApprovalDecision {
            val denial = CliApprovalDecision.Deny()
            val revoke = paused.invokeOnCompletion { waiter.complete(denial) }
            return try {
                val answer = awaitDecision { waiter.await() }
                if (answer === denial) onPause()
                answer
            } finally {
                revoke.dispose()
            }
        }

        /** Resume inside the provider queue, before its first request. All concurrent approvals share that acquisition. */
        suspend fun <T> whileWaiting(reason: String, block: suspend (suspend () -> Unit) -> T): T {
            val branch = currentCoroutineContext()[Branch]?.takeIf { it.slot === this }
            val key = Any()
            synchronized(this) {
                if (closed) throw CancellationException("Turn ended")
                if (branch != null) branch.waits++
                waiting[key] = reason
                yieldIfIdle()
            }
            suspend fun continueTurn() {
                currentCoroutineContext().ensureActive()
                synchronized(this) {
                    if (waiting.remove(key) == null) return
                    if (branch != null) branch.waits--
                }
                resume()
                currentCoroutineContext().ensureActive()
            }
            try {
                return block(::continueTurn)
            } finally {
                if (currentCoroutineContext().isActive) continueTurn()
                else synchronized(this) {
                    if (waiting.remove(key) != null && branch != null) branch.waits--
                }
            }
        }
    }

    private suspend fun route(id: String): CompanionRoute? {
        val conversation = chat.boardStewardView(Uuid.parse(id)) ?: return null
        return chat.boardSteward?.route(conversation)
    }

    private fun CompanionRoute.sourceKey(role: String, model: String?): String {
        val selected = when (role) {
            "companion" -> apiModel
            "board" -> board?.decodeSettings()?.writerModelId?.let(Uuid::parseOrNull)?.let { settings.findModelById(it) }
                ?: maintainer?.takeIf { it.modelSelection == SubagentPresetModelSelection.FIXED }?.modelId
                    ?.let(Uuid::parseOrNull)?.let { settings.findModelById(it) }
                ?: if (conversation.cliSession?.agentId == CliAgent.AGY) null
                else settings.findModelById(assistant.chatModelId ?: settings.chatModelId)
            else -> model?.let(Uuid::parseOrNull)?.let { settings.findModelById(it) }
        }
        val native = when (role) {
            "main" -> conversation.cliSession?.agentId == CliAgent.AGY
            "companion" -> usesAgy
            else -> selected == null && conversation.cliSession?.agentId == CliAgent.AGY
        }
        val provider = if (native) null else selected?.findProvider(settings.providers)
        val source = when {
            native -> listOf(CliAgent.AGY, settings.agyAuthGeneration)
            provider is ProviderSetting.AntigravityCli ->
                listOf(provider.id, provider.hostId, provider.generation, provider.sourceRevision, selected?.modelId)
            else -> listOf(provider?.id, selected?.modelId)
        }
        return CliPrompts.hash((listOf(conversation.effectiveWorkspaceBindingId(settings)) + source).joinToString("\u0000"))
    }

    internal suspend fun target(
        route: CompanionRoute, anchor: String, model: String?, format: Int = 2, role: String = "main",
        approvalMessageId: String? = null,
    ): WorkTarget? {
        val conversation = route.conversation
        val cli = conversation.cliSession?.let {
            if (format >= 2 && (it.agyBindingSource != null || it.agyForkFromSid != null ||
                    it.acpSessionId == null && it.needsHistorySeed)
            ) it.forWorkspacePermission(route.settings, route.assistant) else it
        }
        val mode = if (cli != null) chat.resolveCliProfileMode(conversation) else null
        if (cli != null && (cli.agentId != CliAgent.AGY || mode == AgyProfileMode.RAW_AGY)) return null
        val policy = ContextJournal.policy(conversation.id)
        val projected = policy.project(conversation)
        val messages = if (cli?.agentId == CliAgent.AGY) projected.messageNodes.withoutLocalCommands()
            .map { it.currentMessage } else projected.currentMessages
        val at = messages.indexOfFirst { it.id.toString() == anchor }
        val clearCheckMessages = if (approvalMessageId != null) {
            val approvalIdx = messages.indexOfFirst { it.id.toString() == approvalMessageId }
            if (approvalIdx < 0 || (at >= 0 && approvalIdx < at)) return null
            val from = (at + 1).coerceAtLeast(0)
            if (from <= approvalIdx) messages.subList(from, approvalIdx + 1) else emptyList()
        } else {
            messages.drop(at + 1)
        }
        if (at < 0 && anchor != conversation.id.toString() || clearCheckMessages.any { it.isClearContextCheckpoint }) return null
        val prefix = messages.take(at + 1)
        val dependencies = if (cli?.agentId == CliAgent.AGY) {
            prefix.limitContext(route.assistant.contextMessageLimit)
        } else prefix
        val branch = CliPrompts.hash(buildString {
            for (message in dependencies) {
                appendLine(message.id)
                appendLine(message.toRawText())
                for (tool in message.getTools()) {
                    val stable = if (format >= 2 && "tool_result" in tool.metadata.orEmpty())
                        tool.copy(metadata = (tool.metadata.orEmpty() - "tool_result").takeIf { it.isNotEmpty() }?.let(::JsonObject))
                    else tool
                    appendLine(JsonInstant.encodeToString(stable))
                }
            }
        })
        val actor = route.assistant
        val effectiveWorkspaceIds = conversation.effectiveWorkspaceIds(route.settings)
        val primaryWorkspaceId = effectiveWorkspaceIds.firstOrNull()
        val effectiveBindingId = conversation.effectiveWorkspaceBindingId(route.settings)
        val authorization = CliPrompts.hash(listOf(
            conversation.assistantId, conversation.generation, conversation.subagents.workAuthorization(format),
            conversation.workspaceCwd, conversation.workspaceCwdScoped, conversation.customSystemPrompt,
            primaryWorkspaceId, effectiveWorkspaceIds, effectiveBindingId,
            primaryWorkspaceId?.let { chat.workFileAccess(it) },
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
        val reply = if (format >= 2 && at >= 0) messages.drop(at + 1).takeWhile { it.role != MessageRole.USER }
            .firstOrNull { it.role == MessageRole.ASSISTANT }?.id?.toString() else null
        return WorkTarget(
            branch, authorization, model = model, process = process, format = format, reply = reply,
            recipient = actor.id.toString(), directory = conversation.workspaceCwd,
            source = if (format >= 2) route.sourceKey(role, model) else null,
            permissionEpoch = primaryWorkspaceId?.let(chat::workEpoch),
        )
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
        val records = ledger.operations(task.id)
        val wait = records.filter {
            it.operationId == "wait:${it.attempt}" && it.name == "WAIT" && it.stage == WorkStage.PROCESSED
        }
            .maxByOrNull { it.attempt }
        val selected = source.conversation.currentMessages
        val replies = records.filter { it.internalRecord && it.name == "REPLY" && it.stage == WorkStage.PROCESSED }
        if (replies.isNotEmpty()) {
            val ids = selected.mapTo(hashSetOf()) { it.id.toString() }
            check(replies.all { it.scope in ids }) { "原派发消息已编辑、删除或不在当前分支。成果保留，未投递。" }
        }
        if (wait == null) return
        val current = selected.singleOrNull { it.id.toString() == wait.scope }
        check(current != null && dispatchFingerprint(current) == wait.parametersHash) {
            "原派发消息已编辑、删除或不在当前分支。成果保留，未投递。"
        }
    }

    private suspend fun targetChange(
        task: WorkTask, destination: WorkTarget, source: CompanionRoute,
        approvalMessageId: String? = null,
    ): RecoveryReason? {
        if (task.role == "main" && (task.backend.startsWith("AGY") != (source.conversation.cliSession != null))) {
            return RecoveryReason.MODEL
        }
        val selectedModel = if (task.parentId == null) destination.model else destination.workerModel
        val now = target(source, destination.deliveryAnchor ?: task.anchor, selectedModel, destination.format, task.role, approvalMessageId)
            ?: return RecoveryReason.BRANCH
        return when {
            now.branch != destination.branch || destination.format >= 2 && task.contextKey != destination.branch -> RecoveryReason.BRANCH
            destination.reply != null && (chat.getConversationIfLoaded(source.conversation.id) ?: source.conversation)
                .currentMessages.none { it.id.toString() == destination.reply } -> RecoveryReason.BRANCH
            destination.format >= 2 && destination.source != now.source -> RecoveryReason.GRANT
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

    private suspend fun valid(
        task: WorkTask,
        destination: WorkTarget,
        approvalMessageId: String? = null,
    ): Boolean {
        val source = route(task.conversationId) ?: return false
        return targetChange(task, destination, source, approvalMessageId) == null
    }

    suspend fun main(
        conversation: Conversation,
        model: Uuid?,
        approval: String? = null,
        block: suspend () -> Unit,
    ) {
        ready.await()
        val parent = currentCoroutineContext()[Slot]?.takeIf { it.chat == conversation.id }
        val job = parent?.owner ?: currentCoroutineContext()[Job]!!
        suspend fun execute() {
            val history = conversation.cliHistoryMessages()
            val anchor = history.lastOrNull {
                it.role == MessageRole.USER &&
                    !it.isNoticeOnly() &&
                    !it.isClearContextCheckpoint &&
                    (!it.isContextCheckpoint || it.activeCheckpoint)
            }?.let { msg ->
                if (msg.isContextCheckpoint) {
                    if (msg.checkpointMeta?.isInTurnContinuationCheckpoint() == true) {
                        val targetId = msg.checkpointMeta.inTurnAnchor()
                        val clearIdx = history.indexOfLast { it.isClearContextCheckpoint }
                        history.subList(clearIdx + 1, history.size).lastOrNull {
                            it.role == MessageRole.USER &&
                                !it.isNoticeOnly() &&
                                !it.isContextCheckpoint &&
                                (targetId == null || it.id == targetId)
                        } ?: msg
                    } else msg
                } else msg
            } ?: return block()
            val source = chat.boardSteward?.route(conversation) ?: return block()
            val destination = target(source, anchor.id.toString(), model?.toString(), approvalMessageId = approval)?.copy(reply = null) ?: return block()
            val spec = WorkLedger.Spec(
                conversation.id.toString(), anchor.id.toString(), "main", anchor.toRawText(),
                backend = conversation.cliSession?.let { "AGY ${it.modelId ?: it.configValues["model"].orEmpty()}" } ?: model.toString(),
                contextKey = destination.branch, autoWake = source.config.autoWake, label = source.assistant.name.ifBlank { "主聊" },
                payload = JsonInstant.encodeToString(destination),
            )
            currentCoroutineContext().ensureActive()
            val assignment = Assignment(job)
            val task = withContext(NonCancellable) {
                val approved = approval?.let { ledger.claimApproved(spec.conversationId, it) }
                (approved ?: ledger.enqueueStarted(spec, spec.id))?.also {
                    assignment.task = it
                    check(register(it.id, assignment))
                }
            } ?: return
            try {
                run(task, assignment, task.id != spec.id, approvalMessageId = approval) { run, _ ->
                    block()
                    val dispatch = currentCoroutineContext()[AgyDispatch]
                    if (task.id == spec.id && dispatch?.waitingForHistoryChoice == true &&
                        dispatch.target?.id?.toString() == task.anchor && run.failure == null && !run.sent && run.replyId == null
                    ) ledger.deferMainForHistory(task)
                }
            } finally {
                remove(task.id, assignment)
            }
        }
        val cli = conversation.cliSession
        if (parent != null) execute()
        else if (cli != null && cli.agentId != CliAgent.AGY) block()
        else chat.workTurns.withTurn(conversation.id) { execute() }
    }

    private suspend fun run(
        task: WorkTask, assignment: Assignment, approval: Boolean = false,
        approvalMessageId: String? = null,
        execute: suspend (WorkRun, CompanionRoute) -> Unit,
    ) {
        var segment: WorkRun? = null
        try {
            val destination = JsonInstant.decodeFromString<WorkTarget>(task.payload)
            val source = checkNotNull(route(task.conversationId)) { "原会话已删除或角色不可用。" }
            val effectiveApprovalMessageId = approvalMessageId ?: if (approval && task.role == "main") {
                ledger.operations(task.id)
                    .lastOrNull { it.internalRecord && it.name == "APPROVAL" && it.attempt == task.attempt - 1 }
                    ?.scope
            } else {
                ledger.savedDecision(task)?.toString()
            }
            check(valid(task, destination, effectiveApprovalMessageId)) { "目标分支、角色、模型、上下文或权限已改变。原成果已保留。" }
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
                recipientSource = { role, model -> if (destination.format >= 2) source.sourceKey(role, model) else null },
                freehand = chat.freehandWorkspace(source.conversation, source.settings) != null,
                lookupLocation = chat::workLookupLocation,
                filesScope = if (source.conversation.workspaceCwdScoped)
                    me.rerere.workspace.WorkspaceFilesScope.normalize(source.conversation.workspaceCwd) else null,
                workspaceId = source.conversation.effectivePrimaryWorkspaceId(source.settings)?.toString(), resumedText = prefix, resumedVersion = resumeVersion,
                deliveryVersion = review?.version ?: destination.version, slot = currentCoroutineContext()[Slot],
                interruptedBatch = interruptedBatch,
                withheld = if (resuming) ledger.withheld(task, destination.forwardedFrom) else emptySet()) {
                valid(task, destination, effectiveApprovalMessageId) && (delivery?.contains("\"files\":") != true ||
                    chat.canReadWorkFiles(checkNotNull(route(task.conversationId)), task.role, destination.model))
            }
            segment = run
            assignment.run = run
            withContext(run) {
                currentCoroutineContext().ensureActive()
                run.checkRequest()
                run.files.recording { run.recording { execute(run, source) } }
                run.failure?.let { error(it) }
                if (task.role == "main" && run.approvalMessage == null && run.replyId != null &&
                    (run.waiting || task.attempt > 1)
                ) protectDispatch(task, run)
                val settled = when {
                    run.hasUnconfirmedNative -> ledger.fail(task, "未能核实工具执行结果，请核对原操作。", unknown = true)
                    run.approvalMessage != null -> ledger.awaitApproval(task, checkNotNull(run.approvalMessage))
                    run.waiting -> ledger.park(task)
                    else -> ledger.finish(task, run.body.orEmpty())
                }
                if (!settled && ledger.get(task.id)?.status == WorkStatus.STOPPING) {
                    ledger.stopped(task, run.cancellationUnconfirmed)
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
                if (!files.isNullOrEmpty()) put("files", files)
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
            if (review != null) {
                put("instruction", "Resume using the supplied evidence and progress. Do not rerun completed work or unfinished tool arguments. " +
                    "HOLD means leave unresolved and continue only unrelated work. SKIP means omit this step. ALREADY_DONE is a user decision, not a verified receipt. Only REPEAT with a complete request authorizes repeating that action. Preserve all fields in that request.")
                selected?.let { put("selectedVersion", it) }
                put("review", checkNotNull(resolutions))
            }
            if (input != null) put("goal", input)
            putJsonArray("events") { materials.forEach { add(it) } }
            forwarded?.let { put("document", it) }
            draft?.let { put("progress", it) }
        }.toString()
    }

    internal class ServiceTimeout : CancellationException("FOREGROUND_SERVICE_TIMEOUT")

    suspend fun stopForeground(generation: Uuid, main: Job?): Boolean {
        val job = foregroundJobs[generation] ?: main ?: return false
        fun Job.owns(candidate: Job): Boolean = this === candidate || children.any { it.owns(candidate) }
        val entry = jobs.value.entries.singleOrNull { job.owns(it.value.job) } ?: return false
        val task = ledger.get(entry.key) ?: return false
        if (jobs.value[entry.key] === entry.value && (entry.value.matches(task) || entry.value.queued == task)) {
            control(task, generation.toString(), WorkAction.STOP)
        }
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
            val owner = jobs.value[affected.id]?.takeIf { it.matches(affected) }
            when (affected.status) {
                WorkStatus.RUNNING -> if (affected.pauseRequested) owner?.run?.slot?.pause()
                WorkStatus.STOPPING -> {
                    if (affected.role == "main") owner?.run?.replyId?.let { reply ->
                        chat.markGenerationStopped(Uuid.parse(affected.conversationId), reply)
                    }
                    owner?.job?.cancel()
                }
                WorkStatus.STOPPED -> {
                    owner?.job?.cancel()
                    ledger.stoppedApprovalMessage(affected)?.let {
                        chat.cancelWorkApproval(Uuid.parse(affected.conversationId), it)
                    }
                }
                WorkStatus.PAUSED -> owner?.job?.cancel()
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
            conversation.effectiveWorkspaceIds(settings).joinToString(","),
            conversation.effectiveWorkspaceBindingId(settings),
            conversation.workspaceCwd, conversation.workspaceCwdScoped.toString(),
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
        val anchor = source.conversation.currentMessages
            .lastOrNull { it.role == MessageRole.USER && !it.isCancelledUnsent }?.id?.toString()
            ?: task.conversationId
        val model = source.assistant.chatModelId ?: source.settings.chatModelId
        val selection = decision.recipient?.takeIf { it in confirmed.recipients } ?: return false
        val role = selection.substringBefore('/')
        if (selection != source.reviewRecipient(role)) return false
        val companion = role == "companion"
        if (companion && source.mode == CollaborationMode.SOLO) return false
        val target = target(source, anchor, model.toString(), role = role)?.copy(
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
                val job = jobs.value[previous.id]?.takeIf { it.matches(previous) || it.queued == previous }?.job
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
        val destination = target(source, anchor, model.toString(), role = if (companion) "companion" else "main")?.copy(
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
        val anchor = source.conversation.currentMessages
            .lastOrNull { it.role == MessageRole.USER && !it.isCancelledUnsent }?.id?.toString() ?: conversationId
        val model = source.assistant.chatModelId ?: source.settings.chatModelId
        val destination = target(source, anchor, model.toString(), role = if (companion) "companion" else "main")
            ?.copy(version = version.id) ?: return false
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
