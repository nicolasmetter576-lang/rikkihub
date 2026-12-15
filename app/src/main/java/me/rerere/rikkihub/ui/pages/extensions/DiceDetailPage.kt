package me.rerere.rikkihub.ui.pages.extensions

import me.rerere.rikkihub.ui.components.ui.Button
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import me.rerere.rikkihub.ui.components.ui.AppBarAction
import me.rerere.rikkihub.ui.theme.LocalFinishes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import me.rerere.rikkihub.ui.components.ui.Card
import androidx.compose.material3.CardDefaults
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.material3.Scaffold
import me.rerere.rikkihub.ui.components.ui.SegmentedButton
import me.rerere.rikkihub.ui.components.ui.segmentShape
import me.rerere.rikkihub.ui.components.ui.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import me.rerere.rikkihub.ui.components.ui.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import me.rerere.rikkihub.ui.components.ui.AppTopBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Add01
import me.rerere.hugeicons.stroke.Delete01
import me.rerere.hugeicons.stroke.Dices
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.model.Dice
import me.rerere.rikkihub.data.model.DiceOutcome
import me.rerere.rikkihub.data.model.DicePosition
import me.rerere.rikkihub.data.model.DiceProblem
import me.rerere.rikkihub.data.model.DiceRoll
import me.rerere.rikkihub.data.model.DiceRules
import me.rerere.rikkihub.data.model.DiceThrow
import me.rerere.rikkihub.ui.components.nav.BackButton
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import me.rerere.rikkihub.ui.theme.AppSpacing
import me.rerere.rikkihub.ui.theme.CustomColors
import me.rerere.rikkihub.utils.plus
import org.koin.androidx.compose.koinViewModel
import kotlin.random.Random
import kotlin.uuid.Uuid

/**
 * 一个骰子的编辑页。改动先放在草稿里，草稿合规则（[DiceRules.validate]）时自动存到最新的设置上；
 * 不合规则的改动标红、不保存，离开页面就丢掉。
 */
@Composable
fun DiceDetailPage(id: String, vm: PromptVM = koinViewModel()) {
    val settings by vm.settings.collectAsStateWithLifecycle()
    val diceId = remember(id) { runCatching { Uuid.parse(id) }.getOrNull() }
    val stored = settings.dice.firstOrNull { it.id == diceId }
    val scrollBehavior = TopAppBarDefaults.pinnedScrollBehavior()

    // 草稿只从存着的骰子初始化一次；设置还没加载出来（dummy）时等它出现
    var draft by remember(diceId) { mutableStateOf<DiceDraft?>(null) }
    if (draft == null && stored != null) draft = DiceDraft.of(stored)
    val current = draft
    val parsed = current?.toDice(diceId ?: Uuid.random())
    val problems = parsed?.let(DiceRules::validate)
    val valid = parsed != null && problems.isNullOrEmpty()

    val latestParsed by rememberUpdatedState(parsed.takeIf { valid })
    fun save(die: Dice) {
        vm.updateSettings { latest -> latest.copy(dice = latest.dice.map { if (it.id == die.id) die else it }) }
    }
    LaunchedEffect(parsed, valid) {
        val die = parsed.takeIf { valid } ?: return@LaunchedEffect
        if (die == stored) return@LaunchedEffect
        delay(400)
        save(die)
    }
    DisposableEffect(Unit) {
        onDispose { latestParsed?.let(::save) }
    }

    var testResult by remember { mutableStateOf<Pair<DiceThrow, DiceOutcome?>?>(null) }

    Scaffold(
        topBar = {
            AppTopBar(
                navigationIcon = { BackButton() },
                title = {
                    Text(
                        text = current?.name?.ifEmpty { null } ?: stringResource(R.string.dice_unnamed),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                actions = {
                    if (parsed != null && valid) {
                        AppBarAction(onClick = { testResult = DiceRules.roll(parsed.roll, Random.Default).let { it to DiceRules.outcomeOf(parsed, it.value) } }) {
                            Icon(HugeIcons.Dices, null)
                            Text(stringResource(R.string.dice_test_roll), modifier = Modifier.padding(start = 4.dp))
                        }
                    }
                },
                scrollBehavior = scrollBehavior,
            )
        },
        floatingActionButton = {
            if (current != null && current.outcomes.size < DiceRules.MAX_OUTCOMES) {
                Button(
                    onClick = { draft = current.withNewOutcome(parsed) },
                ) {
                    Icon(HugeIcons.Add01, null)
                    Spacer(Modifier.width(6.dp))
                    Text(stringResource(R.string.dice_outcome_add))
                }
            }
        },
        modifier = Modifier.nestedScroll(scrollBehavior.nestedScrollConnection),
        containerColor = LocalFinishes.current.linen,
    ) { innerPadding ->
        if (current == null) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Text(stringResource(R.string.dice_not_found), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            return@Scaffold
        }
        val probabilities = remember(parsed) { parsed?.let(DiceRules::outcomeProbabilities) }
        val rollValid = parsed != null && problems?.none { it == DiceProblem.InvalidRoll } == true

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
            contentPadding = PaddingValues(AppSpacing.sm) + PaddingValues(bottom = 96.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            item(key = "header") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (!valid) {
                        Text(
                            text = stringResource(R.string.dice_unsaved),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    OutlinedTextField(
                        value = current.name,
                        onValueChange = { draft = current.copy(name = it) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text(stringResource(R.string.prompt_page_name)) },
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = stringResource(R.string.prompt_page_enabled),
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.weight(1f),
                        )
                        Switch(checked = current.enabled, onCheckedChange = { draft = current.copy(enabled = it) })
                    }
                    SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                        listOf(false to R.string.dice_type_range, true to R.string.dice_type_expression).forEachIndexed { index, (expression, label) ->
                            SegmentedButton(
                                selected = current.expression == expression,
                                onClick = { draft = current.copy(expression = expression) },
                                shape = segmentShape(index, 2),
                            ) { Text(stringResource(label)) }
                        }
                    }
                    if (current.expression) {
                        OutlinedTextField(
                            value = current.expressionText,
                            onValueChange = { draft = current.copy(expressionText = it) },
                            modifier = Modifier.fillMaxWidth(),
                            singleLine = true,
                            isError = !rollValid,
                            label = { Text(stringResource(R.string.dice_type_expression)) },
                            placeholder = { Text("2d6+3") },
                            supportingText = {
                                Text(
                                    if (rollValid) DiceRules.bounds(parsed!!.roll).let { "${it.first} – ${it.last}" }
                                    else stringResource(R.string.dice_expression_invalid, DiceRules.MAX_COUNT, DiceRules.MAX_SIDES, DiceRules.MAX_MODIFIER)
                                )
                            },
                        )
                    } else {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            NumberField(current.minText, { draft = current.copy(minText = it) }, R.string.dice_range_min, !rollValid, Modifier.weight(1f))
                            NumberField(current.maxText, { draft = current.copy(maxText = it) }, R.string.dice_range_max, !rollValid, Modifier.weight(1f))
                        }
                        if (!rollValid) {
                            Text(
                                stringResource(R.string.dice_range_invalid, DiceRules.MAX_RANGE_SPAN),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                            )
                        }
                    }
                    Text(stringResource(R.string.dice_position), style = MaterialTheme.typography.titleSmall)
                    // 四个位置分两组（系统提示词 / 用户消息）各一行「顶部 | 尾部」，四项里只选一项；短标签在各语言里都放得下
                    listOf(
                        R.string.dice_position_group_system to listOf(DicePosition.SYSTEM_TOP, DicePosition.SYSTEM_END),
                        R.string.dice_position_group_user to listOf(DicePosition.USER_TOP, DicePosition.USER_BOTTOM),
                    ).forEach { (group, positions) ->
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Text(stringResource(group), style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                            SingleChoiceSegmentedButtonRow(modifier = Modifier.weight(2f)) {
                                positions.forEachIndexed { index, position ->
                                    SegmentedButton(
                                        selected = current.position == position,
                                        onClick = { draft = current.copy(position = position) },
                                        shape = segmentShape(index, positions.size),
                                    ) {
                                        Text(stringResource(if (index == 0) R.string.dice_position_top else R.string.dice_position_bottom))
                                    }
                                }
                            }
                        }
                    }
                    val cacheHint = when (current.position) {
                        DicePosition.SYSTEM_TOP -> R.string.dice_system_top_cache_hint
                        DicePosition.SYSTEM_END -> R.string.dice_system_end_cache_hint
                        DicePosition.USER_TOP, DicePosition.USER_BOTTOM -> null
                    }
                    if (cacheHint != null) {
                        Text(
                            stringResource(cacheHint),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    OutlinedTextField(
                        value = current.tag,
                        onValueChange = { draft = current.copy(tag = it.trim()) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        isError = problems?.contains(DiceProblem.InvalidTag) == true,
                        label = { Text(stringResource(R.string.dice_tag)) },
                        supportingText = { Text(stringResource(R.string.dice_tag_hint)) },
                    )
                    Text(
                        text = stringResource(R.string.dice_outcomes) +
                            if (problems?.contains(DiceProblem.TooManyOutcomes) == true) " · " + stringResource(R.string.dice_too_many_outcomes, DiceRules.MAX_OUTCOMES) else "",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    if (current.outcomes.isEmpty()) {
                        Text(
                            stringResource(R.string.dice_outcomes_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
            itemsIndexed(current.outcomes, key = { _, outcome -> outcome.key }) { index, outcome ->
                val problem = problems?.firstOrNull {
                    (it is DiceProblem.OutcomeOutOfRange && it.index == index) || (it is DiceProblem.OutcomeOverlap && it.index == index)
                }
                OutcomeCard(
                    outcome = outcome,
                    probability = probabilities?.getOrNull(index)?.takeIf { rollValid },
                    error = when (problem) {
                        is DiceProblem.OutcomeOutOfRange -> stringResource(R.string.dice_outcome_out_of_range)
                        is DiceProblem.OutcomeOverlap -> stringResource(R.string.dice_outcome_overlap, problem.other + 1)
                        else -> null
                    },
                    numberError = outcome.from.toIntOrNull() == null || outcome.to.toIntOrNull() == null || problem != null,
                    onChange = { changed -> draft = current.copy(outcomes = current.outcomes.map { if (it.key == outcome.key) changed else it }) },
                    onDelete = { draft = current.copy(outcomes = current.outcomes.filter { it.key != outcome.key }) },
                )
            }
        }
    }

    testResult?.let { (thrown, outcome) ->
        AlertDialog(
            onDismissRequest = { testResult = null },
            title = { Text(stringResource(R.string.dice_test_result, thrown.value)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (thrown.faces.isNotEmpty()) Text(thrown.faces.joinToString(" + "), style = MaterialTheme.typography.bodySmall)
                    Text(
                        outcome?.takeIf { it.prompt.isNotBlank() }?.let { it.label.ifBlank { "#" } }
                            ?: stringResource(R.string.dice_result_nothing),
                        style = MaterialTheme.typography.titleSmall,
                    )
                    outcome?.prompt?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = { TextButton(onClick = { testResult = null }) { Text(stringResource(R.string.confirm)) } },
        )
    }
}

@Composable
private fun NumberField(value: String, onChange: (String) -> Unit, label: Int, error: Boolean, modifier: Modifier = Modifier) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        modifier = modifier,
        singleLine = true,
        isError = error || value.toIntOrNull() == null,
        label = { Text(stringResource(label)) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
    )
}

@Composable
private fun OutcomeCard(
    outcome: OutcomeDraft,
    probability: Double?,
    error: String?,
    numberError: Boolean,
    onChange: (OutcomeDraft) -> Unit,
    onDelete: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = CustomColors.listItemColors.containerColor),
    ) {
        Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                NumberField(outcome.from, { onChange(outcome.copy(from = it)) }, R.string.dice_outcome_from, numberError, Modifier.weight(1f))
                NumberField(outcome.to, { onChange(outcome.copy(to = it)) }, R.string.dice_outcome_to, numberError, Modifier.weight(1f))
                IconButton(onClick = onDelete) { Icon(HugeIcons.Delete01, stringResource(R.string.prompt_page_delete)) }
            }
            if (error != null) {
                Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            } else if (probability != null) {
                Surface(shape = RoundedCornerShape(6.dp), color = MaterialTheme.colorScheme.secondaryContainer) {
                    Text(
                        stringResource(R.string.dice_outcome_probability, formatPercent(probability)),
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
            OutlinedTextField(
                value = outcome.label,
                onValueChange = { onChange(outcome.copy(label = it)) },
                modifier = Modifier.fillMaxWidth(),
                singleLine = true,
                label = { Text(stringResource(R.string.dice_outcome_label)) },
            )
            OutlinedTextField(
                value = outcome.prompt,
                onValueChange = { onChange(outcome.copy(prompt = it)) },
                modifier = Modifier.fillMaxWidth(),
                minLines = 2,
                maxLines = 8,
                label = { Text(stringResource(R.string.dice_outcome_prompt)) },
                placeholder = { Text(stringResource(R.string.dice_outcome_prompt_hint)) },
            )
        }
    }
}

private fun formatPercent(p: Double): String = when {
    p <= 0.0 -> "0%"
    p < 0.0001 -> "<0.01%"
    else -> "%.2f".format(p * 100).trimEnd('0').trimEnd('.') + "%"
}

/** 编辑中的一档：数字先当文字存着，输入到一半（`-`、空）也不会被改掉。[key] 只给列表用。 */
private data class OutcomeDraft(val key: Long, val from: String, val to: String, val label: String, val prompt: String)

/** 编辑中的骰子：两种掷法的输入都留着，来回切换不丢。 */
private data class DiceDraft(
    val name: String,
    val enabled: Boolean,
    val expression: Boolean,
    val minText: String,
    val maxText: String,
    val expressionText: String,
    val position: DicePosition,
    val tag: String,
    val outcomes: List<OutcomeDraft>,
) {
    fun toDice(id: Uuid): Dice? {
        val roll = if (expression) DiceRules.parseExpression(expressionText) ?: return null
        else DiceRoll.Range(minText.toIntOrNull() ?: return null, maxText.toIntOrNull() ?: return null)
        return Dice(
            id = id,
            name = name.trim(),
            enabled = enabled,
            roll = roll,
            position = position,
            tag = tag,
            outcomes = outcomes.map { DiceOutcome(it.from.toIntOrNull() ?: return null, it.to.toIntOrNull() ?: return null, it.label.trim(), it.prompt) },
        )
    }

    /** 新的一档接在最后一档后面：从上一档的「到 + 1」开始，到骰子的最大值。 */
    fun withNewOutcome(parsed: Dice?): DiceDraft {
        val bounds = parsed?.roll?.takeIf(DiceRules::isValidRoll)?.let(DiceRules::bounds)
        val start = outcomes.lastOrNull()?.to?.toIntOrNull()?.plus(1) ?: bounds?.first ?: 1
        val end = bounds?.last?.coerceAtLeast(start) ?: start
        val key = (outcomes.maxOfOrNull { it.key } ?: 0) + 1
        return copy(outcomes = outcomes + OutcomeDraft(key, start.toString(), end.toString(), "", ""))
    }

    companion object {
        fun of(die: Dice): DiceDraft {
            val range = die.roll as? DiceRoll.Range
            return DiceDraft(
                name = die.name,
                enabled = die.enabled,
                expression = die.roll is DiceRoll.Expression,
                minText = (range?.min ?: 1).toString(),
                maxText = (range?.max ?: 20).toString(),
                expressionText = (die.roll as? DiceRoll.Expression)?.let(DiceRules::format) ?: "1d20",
                position = die.position,
                tag = die.tag,
                outcomes = die.outcomes.mapIndexed { index, it -> OutcomeDraft(index.toLong(), it.from.toString(), it.to.toString(), it.label, it.prompt) },
            )
        }
    }
}
