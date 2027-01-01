package me.rerere.rikkihub.ui.components.message

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.rikkihub.data.ai.tavern.ActiveCharacter
import me.rerere.rikkihub.data.ai.tavern.RegexScripts
import me.rerere.rikkihub.data.ai.tavern.TavernRegexes
import me.rerere.rikkihub.data.ai.tavern.TavernRuntime
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.tavern.macro.MacroEnvNames
import me.rerere.tavern.regex.RegexScript
import org.koin.compose.koinInject

internal const val DISPLAY_REGEX_CADENCE_MS = 48L

/**
 * 当前渲染的消息离聊天末尾几条（最新一条是 0）。聊天列表在每条消息外面提供；没有提供（分享、预览……）就不按深度过滤。
 * 「仅显示」脚本的深度范围按它判断。
 */
val LocalMessageDepthFromEnd = compositionLocalOf<Int?> { null }

/** 当前会话绑定的角色（及其生效的角色书、卡内正则是否放行）；聊天页提供，没有角色或不在聊天页是 null。 */
val LocalActiveCharacter = compositionLocalOf<ActiveCharacter?> { null }

internal data class DisplayResult(
    val text: String,
    val settled: Boolean,
)

internal data class DisplayRegexInput(
    val generation: Long,
    val seq: Long,
    val text: String,
    val streaming: Boolean,
)

private data class DisplayRegexConfig(
    val owner: Any?,
    val scripts: List<RegexScript>,
    val names: MacroEnvNames,
    val globalVars: JsonObject,
    val role: MessageRole,
    val isReasoning: Boolean,
    val depth: Int?,
    val runtime: TavernRuntime,
)

/**
 * Synchronous composition-phase state tracker for display regex coalescing.
 * Guarantees 0 frames of stale text on owner/config change or non-prefix rewrite,
 * and rejects late completions from older generations.
 */
internal class DisplayRegexSyncTracker {
    var generation: Long = 0L
        private set
    var seq: Long = 0L
        private set
    private var lastConfig: Any? = null
    private var lastInput: String? = null
    private var lastStreaming: Boolean = false

    private var committedGeneration: Long = -1L
    private var committedSeq: Long = -1L
    private var committedInput: String? = null
    private var committedOutput: String? = null
    private var committedSettled: Boolean = false

    fun acceptInput(config: Any, text: String, streaming: Boolean): DisplayRegexInput {
        val prevInput = lastInput
        val configChanged = lastConfig != config
        val exactSameInput = !configChanged && prevInput == text
        val isPrefixFromStreaming = !configChanged &&
            prevInput != null &&
            lastStreaming &&
            text.startsWith(prevInput)
        val inputChanged = configChanged || prevInput != text || lastStreaming != streaming

        if (configChanged) {
            generation++
            seq++
            clearCommitted()
        } else if (!exactSameInput && !isPrefixFromStreaming) {
            // Non-prefix edit, shrink, replacement, or rewrite after settling: reset synchronously (0 stale frames).
            generation++
            seq++
            clearCommitted()
        } else if (inputChanged) {
            seq++
        }

        lastConfig = config
        lastInput = text
        lastStreaming = streaming
        return DisplayRegexInput(
            generation = generation,
            seq = seq,
            text = text,
            streaming = streaming,
        )
    }

    fun latestInput(): DisplayRegexInput = DisplayRegexInput(
        generation = generation,
        seq = seq,
        text = lastInput ?: "",
        streaming = lastStreaming,
    )

    fun currentResult(text: String, streaming: Boolean): DisplayResult {
        if (committedGeneration != generation) {
            return DisplayResult(text = text, settled = false)
        }
        val out = committedOutput ?: return DisplayResult(text = text, settled = false)
        val input = committedInput ?: return DisplayResult(text = text, settled = false)
        if (!streaming) {
            return if (input == text) {
                DisplayResult(text = out, settled = committedSettled)
            } else {
                // Waiting for exact settled pass; never pass a stale streaming preview to settled consumers.
                DisplayResult(text = text, settled = false)
            }
        }
        return if (text.startsWith(input)) {
            DisplayResult(text = out, settled = false)
        } else {
            DisplayResult(text = text, settled = false)
        }
    }

    fun isExactSettled(config: Any, targetGeneration: Long, text: String): Boolean =
        lastConfig == config &&
            committedGeneration == targetGeneration &&
            committedInput == text &&
            committedOutput != null &&
            committedSettled

    fun tryReuseExactSettled(config: Any, targetGeneration: Long, targetSeq: Long, text: String): Boolean {
        if (lastConfig != config || targetGeneration != generation) return false
        if (committedGeneration == targetGeneration && committedInput == text && committedOutput != null) {
            committedSeq = maxOf(committedSeq, targetSeq)
            committedSettled = true
            return true
        }
        return false
    }

    fun tryCommit(
        config: Any,
        runGeneration: Long,
        runSeq: Long,
        runInput: String,
        output: String,
    ): Boolean {
        if (lastConfig != config || runGeneration != generation) return false
        if (runSeq < committedSeq) return false
        val latest = lastInput ?: return false
        if (!lastStreaming) {
            if (runInput != latest) return false
            committedGeneration = runGeneration
            committedSeq = runSeq
            committedInput = runInput
            committedOutput = output
            committedSettled = true
            return true
        }
        if (!latest.startsWith(runInput)) return false
        committedGeneration = runGeneration
        committedSeq = runSeq
        committedInput = runInput
        committedOutput = output
        committedSettled = false
        return true
    }

    private fun clearCommitted() {
        committedGeneration = -1L
        committedSeq = -1L
        committedInput = null
        committedOutput = null
        committedSettled = false
    }
}

/**
 * Single-consumer sequential display-regex coalescer with start-to-start [cadenceMs] pacing.
 * - Never cancels an in-flight QuickJS execution when newer streaming tokens arrive (no collectLatest).
 * - Immediately wakes from the cadence wait when `streaming` turns `false` or `generation` changes.
 * - Always runs (or reuses exact matching output for) the final settled text when `streaming -> false`.
 */
internal suspend fun runDisplayRegexLoop(
    config: Any,
    inputs: StateFlow<DisplayRegexInput>,
    tracker: DisplayRegexSyncTracker,
    onCommitted: () -> Unit,
    cadenceMs: Long = DISPLAY_REGEX_CADENCE_MS,
    clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    display: suspend (String) -> String,
) {
    var lastHandledGen = -1L
    var lastHandledSeq = -1L
    var hasStarted = false
    var lastStartMs = 0L

    while (true) {
        var pending = inputs.value
        val needsWork = pending.generation != lastHandledGen ||
            pending.seq != lastHandledSeq ||
            (!pending.streaming && !tracker.isExactSettled(config, pending.generation, pending.text))

        if (!needsWork) {
            pending = inputs.first {
                it.generation != lastHandledGen ||
                    it.seq != lastHandledSeq ||
                    (!it.streaming && !tracker.isExactSettled(config, it.generation, it.text))
            }
        }

        // Start-to-start cadence pacing while streaming in the same generation.
        if (hasStarted && pending.streaming && pending.generation == lastHandledGen) {
            val elapsed = clockMs() - lastStartMs
            val waitMs = cadenceMs - elapsed
            if (waitMs > 0L) {
                withTimeoutOrNull(waitMs) {
                    inputs.first { !it.streaming || it.generation != pending.generation }
                }
            }
            pending = inputs.value
        }

        if (!pending.streaming && tracker.tryReuseExactSettled(config, pending.generation, pending.seq, pending.text)) {
            lastHandledGen = pending.generation
            lastHandledSeq = pending.seq
            onCommitted()
            continue
        }

        val runInput = pending
        hasStarted = true
        lastStartMs = clockMs()

        val output = try {
            display(runInput.text)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            runInput.text
        }

        lastHandledGen = runInput.generation
        lastHandledSeq = runInput.seq
        if (tracker.tryCommit(config, runInput.generation, runInput.seq, runInput.text, output)) {
            onCommitted()
        }
    }
}

@Composable
internal fun rememberRegexedDisplay(
    text: String,
    role: MessageRole,
    settings: Settings,
    assistant: Assistant?,
    isReasoning: Boolean = false,
    depthFromEnd: Int? = LocalMessageDepthFromEnd.current,
    character: ActiveCharacter? = LocalActiveCharacter.current,
    streaming: Boolean = false,
    owner: Any? = null,
): DisplayResult {
    val runtime = koinInject<TavernRuntime>()
    val regexes = remember(runtime) { TavernRegexes(runtime) }
    val activeScripts = remember(settings.tavern.regexScripts, assistant?.promptPreset, character?.regexScripts) {
        RegexScripts.of(settings, assistant, character).filter { it.markdownOnly && !it.disabled }
    }
    if (activeScripts.isEmpty()) {
        return DisplayResult(text = text, settled = !streaming)
    }

    val names = regexes.namesFor(settings, assistant, character)
    val config = remember(
        owner,
        activeScripts,
        names,
        settings.tavern.globalVariables,
        role,
        isReasoning,
        depthFromEnd,
        runtime,
    ) {
        DisplayRegexConfig(
            owner = owner,
            scripts = activeScripts,
            names = names,
            globalVars = settings.tavern.globalVariables,
            role = role,
            isReasoning = isReasoning,
            depth = depthFromEnd,
            runtime = runtime,
        )
    }

    val tracker = remember { DisplayRegexSyncTracker() }
    val currentInput = tracker.acceptInput(config, text, streaming)
    val inputFlow = remember { MutableStateFlow(currentInput) }
    var commitTick by remember { mutableIntStateOf(0) }

    SideEffect {
        inputFlow.value = currentInput
    }

    LaunchedEffect(config) {
        inputFlow.value = tracker.latestInput()
        runDisplayRegexLoop(
            config = config,
            inputs = inputFlow,
            tracker = tracker,
            onCommitted = { commitTick++ },
            display = { source ->
                regexes.displayPrepared(
                    text = source,
                    role = config.role,
                    depth = config.depth,
                    scripts = config.scripts,
                    names = config.names,
                    globalVars = config.globalVars,
                    isReasoning = config.isReasoning,
                )
            },
        )
    }

    // Subscribe to worker commits while reading synchronous 0-stale-frame projection.
    @Suppress("UNUSED_VARIABLE")
    val tick = commitTick
    return tracker.currentResult(text, streaming)
}

/**
 * 渲染用的文本：跑「仅显示」（markdownOnly）正则，不改存储。没有这类脚本时原样返回，不起协程。
 * 流式期按 48ms 起点到起点单消费者顺序合流，定稿必跑精确最终值；切换归属/脚本或非前缀改写时组合期同步清脏。
 */
@Composable
fun rememberRegexedText(
    text: String,
    role: MessageRole,
    settings: Settings,
    assistant: Assistant?,
    isReasoning: Boolean = false,
    depthFromEnd: Int? = LocalMessageDepthFromEnd.current,
    character: ActiveCharacter? = LocalActiveCharacter.current,
    streaming: Boolean = false,
    owner: Any? = null,
): String = rememberRegexedDisplay(
    text = text,
    role = role,
    settings = settings,
    assistant = assistant,
    isReasoning = isReasoning,
    depthFromEnd = depthFromEnd,
    character = character,
    streaming = streaming,
    owner = owner,
).text
