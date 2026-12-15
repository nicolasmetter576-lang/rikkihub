package me.rerere.rikkihub.ui.components.message

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import me.rerere.rikkihub.ui.components.ui.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.dice.DiceResult
import me.rerere.rikkihub.data.model.DicePosition
import me.rerere.rikkihub.ui.components.ui.ModalBottomSheet

/** 聊天页给骰子结果用的操作：只有 [latestUserMessageId] 那条消息能重掷。 */
class DiceActions(val latestUserMessageId: kotlin.uuid.Uuid?, val reroll: (kotlin.uuid.Uuid) -> Unit)

val LocalDiceActions = compositionLocalOf<DiceActions?> { null }

/** 一个结果标签上的文字：「🎲 名称 · 点数 · 档名」，结果为空时档名换成「无事发生」。 */
@Composable
internal fun diceChipText(result: DiceResult): String {
    val outcome = if (result.text.isEmpty()) stringResource(R.string.dice_result_nothing) else result.label
    return listOf(result.name.ifBlank { stringResource(R.string.dice_unnamed) }, result.value.toString(), outcome)
        .filter { it.isNotBlank() }
        .joinToString(" · ", prefix = "🎲 ")
}

/** 用户消息下方的结果标签，每个骰子一个，点任意一个打开详情。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DiceBar(results: List<DiceResult>, onClick: () -> Unit, modifier: Modifier = Modifier) {
    FlowRow(
        modifier = modifier.testTag("dice-bar"),
        horizontalArrangement = Arrangement.spacedBy(6.dp, androidx.compose.ui.Alignment.End),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        results.forEach { result ->
            Surface(
                onClick = onClick,
                shape = RoundedCornerShape(8.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                Text(
                    text = diceChipText(result),
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }
        }
    }
}

/** 掷骰详情：每个骰子的掷法、每颗点数、落在哪一档，以及实际插进请求的完整文本。 */
@Composable
fun DiceResultSheet(results: List<DiceResult>, onReroll: (() -> Unit)?, onDismiss: () -> Unit) {
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberBottomSheetState(initialValue = SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp)
                .padding(bottom = 12.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                stringResource(R.string.dice_result_title),
                style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.5.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold),
            )
            results.forEach { result ->
                Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Text(diceChipText(result), style = MaterialTheme.typography.titleSmall)
                        Text(
                            text = rollDetail(result),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (result.text.isNotEmpty()) {
                            Text(
                                text = stringResource(dicePositionLabel(result.position)),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            SelectionContainer {
                                Text(
                                    text = "<${result.tag}>\n${result.text}\n</${result.tag}>",
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                )
                            }
                        }
                    }
                }
            }
            if (onReroll != null) {
                Button(onClick = onReroll, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.dice_reroll))
                }
            }
        }
    }
}

/** `2d6+3 = 4 + 5 + 3 = 12`；区间骰是 `1–20 → 17`。 */
private fun rollDetail(result: DiceResult): String {
    if (result.faces.isEmpty()) return "${result.roll} → ${result.value}"
    val modifier = result.value - result.faces.sum()
    val terms = result.faces.map { it.toString() } + when {
        modifier > 0 -> listOf(modifier.toString())
        modifier < 0 -> listOf("($modifier)")
        else -> emptyList()
    }
    return "${result.roll} = ${terms.joinToString(" + ")} = ${result.value}"
}

internal fun dicePositionLabel(position: DicePosition): Int = when (position) {
    DicePosition.SYSTEM_TOP -> R.string.dice_position_system_top
    DicePosition.SYSTEM_END -> R.string.dice_position_system_end
    DicePosition.USER_TOP -> R.string.dice_position_user_top
    DicePosition.USER_BOTTOM -> R.string.dice_position_user_bottom
}
