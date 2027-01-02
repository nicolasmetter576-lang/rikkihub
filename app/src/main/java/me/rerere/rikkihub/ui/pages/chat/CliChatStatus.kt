package me.rerere.rikkihub.ui.pages.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.ui.MessageStopReason
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.qubagu.QubaguProgress
import me.rerere.rikkihub.data.ai.supportsScreenshotVision
import me.rerere.rikkihub.data.ai.transformers.OcrFailureException
import me.rerere.rikkihub.data.ai.transformers.OcrRecovery
import me.rerere.rikkihub.data.cli.*
import me.rerere.rikkihub.data.cli.AntigravityCliQueue.Stage
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.ocr.OfflineOcrModelState
import me.rerere.rikkihub.data.ocr.PaddleOcrRuntime
import me.rerere.rikkihub.service.ChatService
import me.rerere.rikkihub.service.ChatError
import me.rerere.rikkihub.service.ChatRequestRecovery
import me.rerere.rikkihub.ui.components.ai.*
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import org.koin.compose.koinInject
import kotlin.uuid.Uuid

internal class ChatWait(val state: ChatService.Wait, val cancel: (() -> Unit)?) {
    val label = when (state.reason) {
        "command" -> R.string.cli_wait_command
        "connection" -> R.string.cli_wait_connection
        "write" -> R.string.cli_wait_write
        "approval" -> R.string.cli_wait_approval
        else -> R.string.cli_wait_capacity
    }
}

internal val LocalChatWait = compositionLocalOf<ChatWait?> { null }

private fun Throwable.isSpecificCliSourceFailure(): Boolean =
    this is CliContentSafetyException ||
        this is CliOutputTruncatedException ||
        this is CliContextBudgetException ||
        this is CliStepLimitException

internal fun ChatError.recoverableCause(): Throwable? {
    if (!affectsReply) return null
    val first = generateSequence(error) { current -> current.cause?.takeUnless { it === current } }
        .take(8)
        .firstOrNull {
            it is CliToolsUnavailableException || it is CliInputTooLargeException || it is OcrFailureException ||
                it is CliHandoffException || it is CliSourceException
        } ?: return null
    if (first is CliSourceException && !first.isSpecificCliSourceFailure()) {
        val specific = generateSequence(first.cause) { current -> current.cause?.takeUnless { it === current } }
            .take(8)
            .firstOrNull { it.isSpecificCliSourceFailure() }
        if (specific != null) return specific
    }
    return first
}

internal fun List<AntigravityCliQueue.State>.waitingFor(owner: String) =
    firstOrNull { it.owner == owner && !it.background && it.stage != Stage.RUNNING }

@Composable
internal fun CliQueueStatus(owner: String) {
    val queue = cliRuntime().queue
    val states by queue.states.collectAsStateWithLifecycle()
    val request = states.waitingFor(owner) ?: return
    var visible by remember(request) { mutableStateOf(false) }
    LaunchedEffect(request) {
        delay(1000L - (System.nanoTime() - request.sinceNanos) / 1_000_000L)
        visible = true
    }
    if (!visible) return
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp).heightIn(min = 42.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(if (request.stage == Stage.WAITING) R.string.agy_wait else R.string.agy_start),
            Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        if (request.stage == Stage.WAITING && states.any { it.background && it.stage != Stage.WAITING }) {
            CliChoiceChip(stringResource(R.string.agy_preempt), false, { queue.preempt(request.id) })
        }
    }
}

@Composable
internal fun RefineStatus(progress: QubaguProgress, skip: () -> Unit, resume: () -> Unit) {
    if (!progress.active && progress.notice == null) return
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp).heightIn(min = 42.dp), verticalAlignment = Alignment.CenterVertically) {
        val text = when {
            progress.active -> stringResource(R.string.agy_refining, progress.batch, progress.batches, progress.sentences, progress.total)
            progress.notice?.contains("超时") == true -> stringResource(R.string.agy_timeout)
            else -> stringResource(R.string.agy_interrupted)
        }
        Text(text, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (progress.active) CliChoiceChip(stringResource(R.string.agy_skip), false, skip)
        else CliChoiceChip(stringResource(R.string.agy_manual), false, resume)
    }
}

@Composable
internal fun CliRecoveryBar(
    failure: Throwable,
    settings: Settings,
    model: Model?,
    effort: String?,
    retry: (ChatRequestRecovery) -> Unit,
    change: (Model, String?) -> Unit,
    compress: () -> Unit,
    dismiss: () -> Unit,
) {
    val picker = rememberModelListState(model?.id, settings.providers, ModelType.CHAT)
    var details by remember(failure) { mutableStateOf(false) }
    val cli = settings.providers.cliFor(model?.id)
    val stopReason = failure.agyFailureStopReason()
    val isSpecificFailure = stopReason != null || failure is CliContextBudgetException
    val reset = !isSpecificFailure && model != null && effort != null && cli != null &&
        (cli.resetUnavailableEffort(model.modelId, effort) == null || failure.message?.contains("档位已下架") == true)
    Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            val title = when {
                failure is CliToolsUnavailableException -> stringResource(R.string.agy_tools_error, failure.toolCount)
                failure is CliInputTooLargeException -> stringResource(R.string.agy_large,
                    (failure.actualBytes + 999) / 1000, failure.limitBytes / 1000)
                failure is CliHandoffException -> stringResource(R.string.agy_handoff)
                failure is OcrFailureException -> {
                    val reason = failure.message.orEmpty()
                    val label = when {
                        "429" in reason || "额度" in reason || "quota" in reason.lowercase() -> R.string.agy_quota
                        "登录" in reason || "401" in reason || "auth" in reason.lowercase() -> R.string.agy_sign_in
                        else -> R.string.agy_ocr_check
                    }
                    stringResource(R.string.agy_ocr, stringResource(label))
                }
                stopReason == MessageStopReason.CONTENT_FILTER ->
                    stringResource(R.string.chat_message_stop_reason_content_filter)
                stopReason == MessageStopReason.MAX_TOKENS ->
                    stringResource(R.string.chat_message_stop_reason_max_tokens)
                stopReason == MessageStopReason.STEP_LIMIT ->
                    stringResource(R.string.chat_message_stop_reason_step_limit)
                failure is CliContextBudgetException ->
                    failure.message?.takeIf { it.isNotBlank() } ?: stringResource(R.string.agy_check)
                else -> stringResource(if (reset) R.string.agy_effort_removed
                    else model?.let { cli?.issue(it.modelId, effort) } ?: R.string.agy_check)
            }
            Text(title, Modifier.weight(1f).clickable { details = !details }, style = MaterialTheme.typography.bodySmall)
            Text("×", Modifier.clickable(onClickLabel = stringResource(R.string.cancel), onClick = dismiss).padding(8.dp))
        }
        if (details) SelectionContainer {
            Text(if (failure is CliHandoffException) failure.diagnostic else failure.message.orEmpty(),
                style = MaterialTheme.typography.labelSmall, maxLines = 5)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            when (failure) {
                is CliToolsUnavailableException -> if (failure.canSendWithoutTools) {
                    CliChoiceChip(stringResource(R.string.agy_plain_send), false, { retry(ChatRequestRecovery(pureTextWithoutTools = true)) })
                }
                is CliInputTooLargeException -> {
                    CliChoiceChip(stringResource(R.string.agy_compress), false, compress)
                    CliChoiceChip(stringResource(R.string.agy_recent), false, { retry(ChatRequestRecovery(recentOnly = true)) })
                }
                is OcrFailureException -> {
                    val ocr = rememberModelListState(failure.modelId, settings.providers, ModelType.CHAT, Model::supportsScreenshotVision)
                    CliChoiceChip(stringResource(R.string.agy_ocr_retry), false, { retry(ChatRequestRecovery()) })
                    CliChoiceChip(stringResource(R.string.agy_ocr_change), false, ocr::open)
                    CliChoiceChip(stringResource(R.string.agy_ocr_skip), false, { retry(ChatRequestRecovery(ocr = OcrRecovery.TextOnly)) })
                    ModelListSheet(ocr, header = {
                        val state by koinInject<PaddleOcrRuntime>().modelState.collectAsStateWithLifecycle()
                        if (state is OfflineOcrModelState.Ready) {
                            CliChoiceChip(stringResource(R.string.agy_offline), false, {
                                ocr.close()
                                retry(ChatRequestRecovery(ocr = OcrRecovery.Offline))
                            })
                        }
                    }, currentCliEffort = settings.ocrCliEffort, onSelectWithEffort = { selected, level ->
                        retry(ChatRequestRecovery(ocr = OcrRecovery.Model(selected.id, level)))
                    })
                }
                is CliHandoffException -> {
                    CliChoiceChip(stringResource(R.string.agy_again), false, { retry(ChatRequestRecovery()) })
                    CliChoiceChip(stringResource(R.string.board_label_details), details, { details = !details })
                }
                else -> if (reset) {
                    CliChoiceChip(stringResource(R.string.agy_reset_send), false, { change(model!!, null) })
                } else {
                    CliChoiceChip(stringResource(R.string.agy_again), false, { retry(ChatRequestRecovery()) })
                }
            }
            if (failure !is OcrFailureException && failure !is CliHandoffException) {
                CliChoiceChip(stringResource(R.string.agy_change), false, picker::open)
            }
        }
    }
    ModelListSheet(picker, currentCliEffort = effort, onSelectWithEffort = change)
}
