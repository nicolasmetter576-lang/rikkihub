package me.rerere.rikkihub.data.ai.tools

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolExecutionContext
import me.rerere.ai.core.ToolProgressException
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.ai.UsageSource
import me.rerere.rikkihub.data.board.BoardAgyHost
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.board.completedAgyTurn
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.AcpOpenResult
import me.rerere.rikkihub.data.cli.AcpPromptResult
import me.rerere.rikkihub.data.cli.BridgeTool
import me.rerere.rikkihub.data.cli.CliHistory
import me.rerere.rikkihub.data.cli.CliPrompts
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.service.applyCliChoices
import me.rerere.rikkihub.service.ContextPolicy
import me.rerere.rikkihub.service.ContextRun
import me.rerere.rikkihub.service.WorkRun
import me.rerere.rikkihub.utils.JsonInstant
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.uuid.Uuid

@Serializable
private data class SpecialistCheckpoint(val binding: String, val messages: List<UIMessage>)

private class SpecialistOptionsException(message: String) : IllegalStateException(message)

/** Every worker has a new guarded session and a private bridge, even inside a steward's shared lease. */
internal suspend fun runAgySpecialist(
    context: Context,
    host: BoardAgyHost,
    usageRecorder: UsageRecorder?,
    route: CompanionRoute,
    target: BoardAgyHost.Target,
    preset: WorkspaceSubagentPreset,
    request: SubagentArgs,
    run: SpecialistRun,
    tools: List<Tool>,
    progress: ToolExecutionContext?,
    policy: ContextPolicy = ContextPolicy(),
): List<UIMessagePart> {
    val started = System.currentTimeMillis()
    val work = currentCoroutineContext()[WorkRun]
    val attempts = work?.let { it.ledger.attempts(it.task.id).filter { prior -> prior.attempt < it.task.attempt } }.orEmpty()
    val consumedSteps = attempts.sumOf { it.steps }
    work?.let { it.ledger.linkRecord(it.task, "SUBAGENT_LOG", run.runId) }
    val previous = attempts.filter { it.sessionId != null && it.historyId != null }.maxByOrNull { it.attempt }
    val remaining = preset.maxSteps - consumedSteps
    val title = request.description ?: request.prompt.replace('\n', ' ').take(80)
    val preamble = run.preamble(
        if (tools.any { it.workspaceIdentity != null }) SUBAGENT_WORKER_PREAMBLE else SPECIALIST_WORKER_PREAMBLE,
        agy = true,
    )
    val identity = buildString {
        append(preamble)
        if (preset.id != GENERIC_EXPERT_ID) append("\n\n").append(preset.systemPrompt)
        if (work?.task?.independent == true && tools.any { it.workspaceIdentity?.stableId == BuiltinToolIds.BASH }) {
            append(INDEPENDENT_COMMAND_REVIEW)
        }
    }
    val system = route.agyWorkspaceInstructions(policy.instructions(identity), tools)
    val assignment = run.prompt(request)
    val lookup = work?.assignmentLookup(tools, preset.acceptContext)
    val prompt = if (lookup == null) assignment else "$assignment\n\n$lookup"
    currentCoroutineContext()[ContextRun]?.let { record ->
        record.add("prompt", preset.name, system, run.runId)
        record.addSource("prompt", preset.name, policy.instructions(identity), "role/prompt", identity, "role/${record.role}")
        record.add("history", "任务", prompt, run.runId)
    }
    val user = UIMessage.user(prompt)
    val checkpoint = work?.takeIf { it.resuming }?.let { it.ledger.history(it.task) }?.let { saved ->
        if (saved.startsWith("[")) {
            SpecialistCheckpoint("", WorkRun.restoreMarkedPrivateDeliveries(JsonInstant.decodeFromString<List<UIMessage>>(saved)))
        } else {
            val decoded = JsonInstant.decodeFromString<SpecialistCheckpoint>(saved)
            decoded.copy(messages = WorkRun.restoreMarkedPrivateDeliveries(decoded.messages))
        }
    }
    var prior: List<UIMessage> = emptyList()
    var sessionBinding: String? = null
    val lock = Any()
    val steps = AtomicInteger()
    val revision = AtomicInteger()
    var model = target.cli.modelId ?: target.cli.configValues["model"]
    var totalTokens: Long? = null
    val reply = AcpParts.Transcript()

    suspend fun record(status: String, error: String? = null): SubagentRunResult {
        val transcript = run.transcript(listOf(user, synchronized(lock) { reply.snapshot() }), status)
        val now = System.currentTimeMillis()
        val running = status == "running" || status == "waiting"
        val (used, paths) = collectSubagentStats(transcript, status == "step_limit")
        val report = if (running) "" else error ?: lastAssistantText(transcript)
        val result = SubagentRunResult(
            status = status,
            summary = report.take(4000),
            toolsUsed = used,
            editedPaths = paths,
            truncated = report.length > 4000,
            logPath = "/${FileFolders.SUBAGENT_RUNS}/${run.runId}.json",
            stepCount = (consumedSteps + steps.get() + if (status == "ok") 1 else 0).coerceAtMost(preset.maxSteps),
            title = title,
            error = error,
            modelId = model,
            elapsedMs = now - started,
            totalTokens = totalTokens,
            startedAtEpochMs = started,
            completedAtEpochMs = now.takeUnless { running },
            completionReason = when (status) {
                "running" -> null
                "ok" -> "completed"
                else -> status
            },
            presetId = preset.id,
            presetKey = preset.key,
            presetName = preset.name,
            presetRevision = preset.executionRevision,
            runId = run.runId,
            resumedFromRunId = run.resumedFromRunId,
            capabilities = run.capabilities,
        )
        withContext(Dispatchers.IO) {
            runCatching {
                val content = writeSubagentLogFile(
                    File(context.filesDir, FileFolders.SUBAGENT_RUNS), run.runId, request, transcript, result, system,
                    buildJsonObject {
                        put("backend", "agy")
                        put("max_steps", preset.maxSteps)
                    },
                    preamble = preamble,
                )
                if (status == "ok") run.remember(content)
            }
        }
        return result
    }

    suspend fun update() {
        run.requireCurrent()
        val snapshot = record("running")
        if (work != null) {
            work.checkpoint(lastAssistantText(listOf(synchronized(lock) { reply.snapshot() })))
            work.ledger.recordSteps(work.task, steps.get())
        }
        progress?.publishMetadata(snapshot.toSubagentMetadata().toMetadata())
    }

    suspend fun turn() = host.lease(target) { lease ->
        run.requireCurrent()
        check(remaining > 0)
        supervisorScope {
            val turn = this
            val exposed = AcpLocalBridge.buildExposedTools(nativeTools = tools.map { tool ->
                BridgeTool.Native(
                    rawName = tool.name,
                    description = tool.description,
                    inputSchema = tool.parameters(),
                    needsApproval = false,
                    execute = { args ->
                        // Bridge requests originate outside the turn. Bind cancellation, write attribution and gate access.
                        val call = currentCoroutineContext()[AcpLocalBridge.McpCall]
                        val task = turn.async(call ?: EmptyCoroutineContext) {
                            run.requireCurrent()
                            check(!tool.needsApproval(args))
                            check(steps.incrementAndGet() < remaining) { "Specialist step limit reached." }
                            val execution = call?.execution ?: ToolExecutionContext(Uuid.random().toString()) {}
                            tool.executeWithContext?.invoke(args, execution) ?: tool.execute(args)
                        }
                        try {
                            task.await()
                        } finally {
                            withContext(NonCancellable) { task.cancelAndJoin() }
                        }
                    },
                )
            })
            val registered = AcpLocalBridge.withManagedTools(exposed, policy.disabledTools)
            val owner = work?.let {
                JsonInstant.encodeToString(listOf(
                    it.task.id, it.task.role, it.target.authorization, it.target.identity,
                    BoardAgyHost.promptHash(system, "specialist", registered), CliPrompts.hash(prompt),
                    JsonInstant.encodeToString(policy.copy(compressionHint = null)),
                ))
            }
            val resumeId = previous?.sessionId?.takeIf {
                target.localBinding != null && owner != null && checkpoint?.binding == target.binding(owner, it)
            }
            if (resumeId != null) prior = checkNotNull(checkpoint).messages.drop(1)
            val session = lease.open(resumeId, "rikkihub-specialist-${run.runId}", system, registered) { emptyList() }
            try {
                sessionBinding = owner?.let { target.binding(it, session.opened.sessionId) }
                val failed = applyCliChoices(session.channel, target.cli.reset())
                if (failed.isNotEmpty()) {
                    throw SpecialistOptionsException(context.getString(R.string.collab_status_agy_options, failed.joinToString()))
                }
                model = session.channel.runtime.value.effectiveModelId ?: model
                run.requireCurrent()
                val pending = async {
                    val limit = context.getString(R.string.collab_status_agy_limit)
                    fun accept(change: kotlinx.serialization.json.JsonObject) {
                        synchronized(lock) { reply.ingest(change) }
                        revision.incrementAndGet()
                    }
                    if (work?.resuming == true) {
                        val fresh = session.opened is AcpOpenResult.Created
                        if (previous != null && fresh) {
                            currentCoroutineContext()[ContextRun]?.add("status", "原会话不可用", "根据任务与已保存进度重建。", run.runId)
                        }
                        val history = if (fresh && prior.isNotEmpty()) {
                            val entries = CliPrompts.transcript(prior)
                            val maxHistoryBytes = if (target.agent.maxMessageBytes == null) {
                                CliHistory.INLINE_HISTORY_MAX_BYTES
                            } else {
                                work.historyRoom(target.agent, session.channel.systemAppend.orEmpty())
                            }
                            if (entries.isEmpty()) null else CliHistory.buildInlineHistory(
                                entries, maxBytes = maxHistoryBytes,
                                disabledTools = setOf("rk__history_read"),
                            ).blockText
                        } else null
                        val assignment = prompt.takeIf { fresh && run.resumedFromRunId != null }
                        val incoming = session.deliveryBlock(work, context = assignment, history = history)
                        session.prompt(listOf(incoming), directCommand = null, limitError = limit, onUpdate = ::accept)
                    } else session.prompt(prompt, limit, ::accept)
                }
                var published = 0
                while (withTimeoutOrNull(SUBAGENT_PROGRESS_FLUSH_INTERVAL_MS) { pending.join() } == null) {
                    check(steps.get() < remaining)
                    val current = revision.get()
                    if (current != published) {
                        update()
                        published = current
                    } else run.requireCurrent()
                }
                val result = pending.await()
                model = session.channel.runtime.value.effectiveModelId ?: model
                result.tokenUsage()?.let { usage ->
                    totalTokens = usage.totalTokens.toLong()
                    withContext(NonCancellable) {
                        usageRecorder?.recordCliUsage(
                            agentId = target.agent.id,
                            agentName = target.agent.name,
                            modelName = model,
                            conversationId = route.conversation.id,
                            usage = usage,
                            source = UsageSource.SUBAGENT,
                            assistantId = route.assistant.id,
                        )
                    }
                }
                work?.checkAgy(result)
                if (work != null) work.ledger.recordSteps(work.task, steps.get() + if (work.waiting) 0 else 1)
                run.requireCurrent()
                if (work?.waiting == true && result.parked &&
                    (result.agyEnd == null || result.agyEnd.kind == AcpPromptResult.AgyEnd.Kind.COMPLETE)
                ) return@supervisorScope
                synchronized(lock) {
                    val snapshot = reply.snapshot()
                    check(steps.get() < remaining && completedAgyTurn(result, snapshot))
                    check(lastAssistantText(listOf(snapshot)).isNotBlank())
                    reply.finish("[${result.stopReason}]")
                }
            } finally {
                coroutineContext.cancelChildren()
                withContext(NonCancellable) { session.close() }
            }
        }
    }

    val result = try {
        update()
        turn()
        val transcript = listOf(user, synchronized(lock) { reply.snapshot() })
        if (work?.waiting == true) {
            work.checkpoint(lastAssistantText(transcript))
            val messages = listOf(user) + prior + run.transcript(transcript, "waiting").drop(1)
            check(work.ledger.storeHistory(work.task, JsonInstant.encodeToString(
                SpecialistCheckpoint(checkNotNull(sessionBinding), messages),
            )))
            return resultParts(record("waiting"))
        }
        val error = run.complete(transcript)
        withContext(NonCancellable) {
            if (error == null) {
                work?.original(lastAssistantText(run.transcript(transcript, "ok")))
                record("ok")
            } else record("error", error)
        }
    } catch (e: CancellationException) {
        withContext(NonCancellable) {
            record("cancelled", "The specialist was cancelled.")
            work?.checkpoint(lastAssistantText(listOf(synchronized(lock) { reply.snapshot() })))
        }
        throw e
    } catch (e: ToolProgressException) {
        withContext(NonCancellable) { record("interrupted", "Specialist progress was interrupted.") }
        throw e
    } catch (failure: Exception) {
        if (work != null) {
            work.checkpoint(lastAssistantText(listOf(synchronized(lock) { reply.snapshot() })))
            if (work.waiting || work.uncertain || work.resuming) {
                record("interrupted", "The specialist's continuation could not be confirmed.")
                throw failure
            }
        }
        if (steps.get() >= remaining) record("step_limit", "The specialist reached its step limit.")
        else if (failure is SpecialistOptionsException) record("error", failure.message)
        else record("error", "The Antigravity specialist could not finish. Check the model and permissions, then retry.")
    }
    progress?.publishMetadata(result.toSubagentMetadata().toMetadata())
    if (work != null) return resultParts(result)
    return specialistResultParts(result) {
        run.transcript(listOf(user, synchronized(lock) { reply.snapshot() }), result.status)
    }
}
