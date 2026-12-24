package me.rerere.rikkihub.ui.components.ai

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.LongTextCheckpoint
import me.rerere.rikkihub.data.ai.LongTextInputDelivery
import me.rerere.rikkihub.data.ai.LongTextProgress
import me.rerere.rikkihub.data.ai.LongTextTask
import me.rerere.rikkihub.data.ai.longTextKey
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.ui.pages.chat.cli.CliChoiceChip
import me.rerere.rikkihub.utils.writeClipboardText
import org.koin.compose.koinInject
import java.text.NumberFormat
import kotlin.uuid.Uuid

internal fun Settings.translationOwner(file: String, text: String, language: String): String =
    longTextKey("translation", file, text, language, translateModeId, translateCliEffort, translatePrompt,
        providers.cliFor(translateModeId)?.sourceRevision)

internal class LongTextRun(val owner: String, resume: String? = null, val variant: String? = null) {
    var progress by mutableStateOf<LongTextProgress?>(null)
        private set
    val slots = mutableStateMapOf<String, LongTextProgress>()
    val task = LongTextTask(
        taskId = resume ?: listOfNotNull(variant, Uuid.random().toString()).joinToString("-"),
        resumeFromTaskId = resume, owner = owner, sourceVersion = owner,
    ) { state ->
        withContext(Dispatchers.Main.immediate) {
            progress = state
            state.slot?.let { slots[it] = state }
        }
    }
}

@Composable
internal fun PendingLongText(owner: String, variant: String? = null, onResume: (LongTextCheckpoint) -> Unit) {
    val runtime = cliRuntime()
    val scope = koinInject<AppScope>()
    var pending by remember(owner, variant) { mutableStateOf<LongTextCheckpoint?>(null) }
    LaunchedEffect(owner, variant) {
        pending = runtime.pendingLongText(owner).firstOrNull { variant == null || it.taskId.startsWith("$variant-") }
    }
    pending?.let { previous ->
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            CliChoiceChip(stringResource(R.string.agy_checkpoint, previous.completed, previous.total), false, {
                pending = null
                onResume(previous)
            })
            CliChoiceChip(stringResource(R.string.delete), false, {
                pending = null
                scope.launch { runtime.discardLongText(previous.taskId, owner) }
            })
        }
    }
}

@Composable
internal fun LongTextProgress.label(): String {
    val stageName = stringResource(when (stage) {
        "翻译" -> R.string.translate
        "改写" -> R.string.agy_rewrite
        "提取情节点" -> R.string.agy_outline
        else -> R.string.agy_background
    })
    val title = candidate?.let { stringResource(R.string.agy_candidate, it) + " · " + stageName } ?: stageName
    return stringResource(R.string.agy_progress, title, current, total)
}

@Composable
internal fun LongTextDeliveryNotice(delivery: LongTextInputDelivery?, modifier: Modifier = Modifier) {
    if (delivery == null || delivery.status.equals("full", ignoreCase = true)) return
    val status = delivery.status.lowercase()
    val stateRes = when (status) {
        "missing" -> R.string.cli_delivery_state_missing
        "partial" -> R.string.cli_delivery_state_partial
        "reference" -> R.string.cli_delivery_state_reference
        else -> R.string.cli_delivery_state_unknown
    }
    val kindRes = when (delivery.kind) {
        "document" -> R.string.cli_delivery_kind_document
        "history" -> R.string.cli_delivery_kind_history
        "work" -> R.string.cli_delivery_kind_work
        "tool" -> R.string.cli_delivery_kind_tool
        "reference" -> R.string.cli_delivery_kind_reference
        "request" -> R.string.cli_delivery_kind_request
        "text" -> R.string.cli_delivery_kind_text
        else -> R.string.cli_delivery_kind_other
    }
    val isWarning = delivery.status == "partial" || delivery.status == "missing"
    val formatter = remember { NumberFormat.getIntegerInstance() }
    val detail = buildString {
        append(stringResource(kindRes))
        delivery.segment?.let { append(" #").append(it) }
        append(" · ").append(stringResource(stateRes))
        val retained = delivery.retainedBytes
        val total = delivery.totalBytes
        if (delivery.status == "partial" && retained != null && total != null && total > 0L) {
            append(" (")
            append(
                stringResource(
                    R.string.cli_delivery_bytes_ratio,
                    "${formatter.format(retained)} B",
                    "${formatter.format(total)} B",
                ),
            )
            append(")")
        }
    }
    Text(
        text = detail,
        modifier = modifier.fillMaxWidth().padding(vertical = 2.dp),
        color = if (isWarning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodySmall,
    )
}

@Composable
internal fun LongTextActions(state: LongTextProgress, retry: (() -> Unit)? = null) {
    val context = LocalContext.current
    Column(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(state.label(), style = MaterialTheme.typography.labelMedium)
        LongTextDeliveryNotice(state.inputDelivery)
        state.failedSegment?.let {
            Text(stringResource(R.string.agy_segment_failed, it, state.reason ?: stringResource(R.string.error_unknown)),
                color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            if (state.completedText.isNotBlank()) {
                CliChoiceChip(stringResource(R.string.agy_partial), false, { context.writeClipboardText(state.completedText) })
            }
            if (retry != null) CliChoiceChip(stringResource(R.string.agy_resume), false, retry)
        }
    }
}
