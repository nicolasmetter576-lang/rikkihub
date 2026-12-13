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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolExecutionContext
import me.rerere.ai.core.ToolProgressException
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.ui.toMetadata
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.ai.UsageSource
import me.rerere.rikkihub.data.board.BoardAgyHost
import me.rerere.rikkihub.data.board.CompanionRoute
import me.rerere.rikkihub.data.board.completedAgyTurn
import me.rerere.rikkihub.data.cli.AcpLocalBridge
import me.rerere.rikkihub.data.cli.AcpParts
import me.rerere.rikkihub.data.cli.BridgeTool
import me.rerere.rikkihub.data.files.FileFolders
import me.rerere.rikkihub.service.applyCliChoices
import me.rerere.rikkihub.service.ContextPolicy
import me.rerere.rikkihub.service.ContextRun
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.uuid.Uuid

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
    val title = request.description ?: request.prompt.replace('\n', ' ').take(80)
    val preamble = run.preamble(
        if (tools.any { it.workspaceIdentity != null }) SUBAGENT_WORKER_PREAMBLE else SPECIALIST_WORKER_PREAMBLE,
        agy = true,
    )
    val system = policy.instructions(preamble + "\n\n" + preset.systemPrompt)
    val prompt = run.prompt(request)
    currentCoroutineContext()[ContextRun]?.let { record ->
        record.add("prompt", preset.name, system, run.runId)
        record.add("history", "任务", prompt, run.runId)
    }
    val user = UIMessage.user(prompt)
    val lock = Any()
    val steps = AtomicInteger()
    var model = target.cli.modelId
    var totalTokens: Long? = null
    var reply = UIMessage(role = MessageRole.ASSISTANT, parts = emptyList())

    suspend fun record(status: String, error: String? = null): SubagentRunResult {
        val transcript = run.transcript(listOf(user, synchronized(lock) { reply }), status)
        val now = System.currentTimeMillis()
        val running = status == "running"
        val (used, paths) = collectSubagentStats(transcript, status == "step_limit")
        val report = if (running) "" else error ?: lastAssistantText(transcript)
        val result = SubagentRunResult(
            status = status,
            summary = report.take(4000),
            toolsUsed = used,
            editedPaths = paths,
            truncated = report.length > 4000,
            logPath = "/${FileFolders.SUBAGENT_RUNS}/${run.runId}.json",
            stepCount = steps.get().coerceAtMost(preset.maxSteps) + if (status == "ok") 1 else 0,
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
        progress?.publishMetadata(snapshot.toSubagentMetadata().toMetadata())
    }

    suspend fun turn() = host.lease(target) { lease ->
        run.requireCurrent()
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
                            check(steps.incrementAndGet() < preset.maxSteps) { "Specialist step limit reached." }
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
            val session = lease.open(null, "rikkihub-specialist-${run.runId}", system, exposed) { emptyList() }
            try {
                applyCliChoices(session.channel, target.cli)
                run.requireCurrent()
                val pending = async {
                    session.prompt(prompt) { change ->
                        synchronized(lock) { reply = AcpParts.fold(reply, change) }
                    }
                }
                while (withTimeoutOrNull(SUBAGENT_PROGRESS_FLUSH_INTERVAL_MS) { pending.join() } == null) {
                    check(steps.get() < preset.maxSteps)
                    update()
                }
                val result = pending.await()
                model = session.channel.runtime.value.currentModelId ?: target.cli.modelId
                result.tokenUsage()?.let { usage ->
                    totalTokens = usage.totalTokens.toLong()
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
                run.requireCurrent()
                synchronized(lock) {
                    check(steps.get() < preset.maxSteps && completedAgyTurn(result, reply))
                    check(lastAssistantText(listOf(reply)).isNotBlank())
                    reply = AcpParts.finishTools(reply, "[${result.stopReason}]")
                }
            } finally {
                coroutineContext.cancelChildren()
                withContext(NonCancellable) { session.close() }
            }
        }
    }

    val result = try {
        update()
        val completed = withTimeoutOrNull(150_000L) {
            turn()
            true
        } == true
        if (!completed) record("timeout", "The Antigravity specialist timed out.")
        else {
            val error = run.complete(listOf(user, synchronized(lock) { reply }))
            withContext(NonCancellable) {
                if (error == null) record("ok") else record("error", error)
            }
        }
    } catch (e: CancellationException) {
        withContext(NonCancellable) { record("cancelled", "The specialist was cancelled.") }
        throw e
    } catch (e: ToolProgressException) {
        withContext(NonCancellable) { record("interrupted", "Specialist progress was interrupted.") }
        throw e
    } catch (_: Exception) {
        if (steps.get() >= preset.maxSteps) record("step_limit", "The specialist reached its step limit.")
        else record("error", "The Antigravity specialist could not finish. Check the model and permissions, then retry.")
    }
    progress?.publishMetadata(result.toSubagentMetadata().toMetadata())
    return resultParts(result)
}
