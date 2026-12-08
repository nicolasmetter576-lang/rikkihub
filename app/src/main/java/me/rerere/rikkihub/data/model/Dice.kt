package me.rerere.rikkihub.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.random.Random
import kotlin.uuid.Uuid

/**
 * 骰子：发送消息前掷一次，点数落在哪一档，就把那一档的提示词用 XML 标签包起来插进请求。
 * 骰子库的顺序就是优先级（靠前优先）。规则在 [DiceRules]，网页端 `lib/dice.ts` 逐条对应。
 */
@Serializable
data class Dice(
    val id: Uuid = Uuid.random(),
    val name: String = "",
    val enabled: Boolean = true,
    val roll: DiceRoll = DiceRoll.Range(1, 20),
    val position: DicePosition = DicePosition.USER_BOTTOM,
    val tag: String = DiceRules.DEFAULT_TAG,
    val outcomes: List<DiceOutcome> = emptyList(),
)

@Serializable
sealed interface DiceRoll {
    /** 整数区间 [min, max]，每个点数机会均等。 */
    @Serializable
    @SerialName("range")
    data class Range(val min: Int, val max: Int) : DiceRoll

    /** `NdM±K`：[count] 颗 [sides] 面骰的点数之和再加 [modifier]。 */
    @Serializable
    @SerialName("expression")
    data class Expression(val count: Int, val sides: Int, val modifier: Int = 0) : DiceRoll
}

@Serializable
enum class DicePosition { SYSTEM_TOP, SYSTEM_END, USER_TOP, USER_BOTTOM }

/** 一档结果：点数在 [from]..[to]（含两端）时插入 [prompt]；[prompt] 为空表示这一档什么都不插。 */
@Serializable
data class DiceOutcome(
    val from: Int,
    val to: Int,
    val label: String = "",
    val prompt: String = "",
)

/** 一次掷骰：总点数和每颗骰子的点数（区间骰没有单颗点数）。 */
data class DiceThrow(val value: Int, val faces: List<Int> = emptyList())

sealed interface DiceProblem {
    data object InvalidTag : DiceProblem
    data object InvalidRoll : DiceProblem
    data object TooManyOutcomes : DiceProblem
    /** 第 [index] 档的从大于到，或者超出了骰子的取值范围。 */
    data class OutcomeOutOfRange(val index: Int) : DiceProblem
    /** 第 [index] 档和第 [other] 档有重叠的点数。 */
    data class OutcomeOverlap(val index: Int, val other: Int) : DiceProblem
}

object DiceRules {
    const val DEFAULT_TAG = "dice"
    const val MAX_OUTCOMES = 100
    const val MAX_TAG_LENGTH = 64
    const val MAX_COUNT = 100
    const val MIN_SIDES = 2
    const val MAX_SIDES = 1000
    const val MAX_MODIFIER = 1000
    const val MAX_RANGE_VALUE = 1_000_000
    const val MAX_RANGE_SPAN = 100_000

    // 字母（含中文）或下划线开头，之后可以有字母、数字、下划线、连字符、点
    private val TAG = Regex("^[\\p{L}_][\\p{L}\\p{N}_.-]*$")
    private val EXPRESSION = Regex("^\\s*(\\d*)\\s*[dD]\\s*(\\d+)\\s*(?:([+-])\\s*(\\d+))?\\s*$")

    fun isValidTag(tag: String): Boolean = tag.length <= MAX_TAG_LENGTH && TAG.matches(tag)

    /** `2d6+3`、`d20`、`3D6 - 1`；写法不对返回 null（数值是否越界由 [validate] 判断）。 */
    fun parseExpression(text: String): DiceRoll.Expression? {
        val match = EXPRESSION.matchEntire(text) ?: return null
        val (count, sides, sign, modifier) = match.destructured
        return DiceRoll.Expression(
            count = if (count.isEmpty()) 1 else count.toIntOrNull() ?: return null,
            sides = sides.toIntOrNull() ?: return null,
            modifier = if (modifier.isEmpty()) 0 else (modifier.toIntOrNull() ?: return null).let { if (sign == "-") -it else it },
        )
    }

    fun format(roll: DiceRoll): String = when (roll) {
        is DiceRoll.Range -> "${roll.min}–${roll.max}"
        is DiceRoll.Expression -> buildString {
            append(roll.count).append('d').append(roll.sides)
            if (roll.modifier > 0) append('+').append(roll.modifier)
            if (roll.modifier < 0) append('-').append(-roll.modifier)
        }
    }

    fun isValidRoll(roll: DiceRoll): Boolean = when (roll) {
        is DiceRoll.Range -> roll.min <= roll.max &&
            roll.min >= -MAX_RANGE_VALUE && roll.max <= MAX_RANGE_VALUE &&
            roll.max - roll.min <= MAX_RANGE_SPAN
        is DiceRoll.Expression -> roll.count in 1..MAX_COUNT && roll.sides in MIN_SIDES..MAX_SIDES &&
            roll.modifier in -MAX_MODIFIER..MAX_MODIFIER
    }

    /** 能掷出的最小、最大点数。 */
    fun bounds(roll: DiceRoll): IntRange = when (roll) {
        is DiceRoll.Range -> roll.min..roll.max
        is DiceRoll.Expression -> (roll.count + roll.modifier)..(roll.count * roll.sides + roll.modifier)
    }

    /** 保存前的全部问题；空列表表示可以保存。 */
    fun validate(dice: Dice): List<DiceProblem> = buildList {
        if (!isValidTag(dice.tag)) add(DiceProblem.InvalidTag)
        val rollValid = isValidRoll(dice.roll)
        if (!rollValid) add(DiceProblem.InvalidRoll)
        if (dice.outcomes.size > MAX_OUTCOMES) add(DiceProblem.TooManyOutcomes)
        val bounds = if (rollValid) bounds(dice.roll) else null
        dice.outcomes.forEachIndexed { index, outcome ->
            if (outcome.from > outcome.to || (bounds != null && (outcome.from < bounds.first || outcome.to > bounds.last))) {
                add(DiceProblem.OutcomeOutOfRange(index))
            }
        }
        dice.outcomes.forEachIndexed { index, outcome ->
            if (outcome.from > outcome.to) return@forEachIndexed
            for (other in 0 until index) {
                val earlier = dice.outcomes[other]
                if (earlier.from <= earlier.to && outcome.from <= earlier.to && earlier.from <= outcome.to) {
                    add(DiceProblem.OutcomeOverlap(index, other))
                    break
                }
            }
        }
    }

    fun roll(roll: DiceRoll, random: Random): DiceThrow = when (roll) {
        is DiceRoll.Range -> DiceThrow(random.nextInt(roll.min, roll.max + 1))
        is DiceRoll.Expression -> {
            val faces = List(roll.count) { random.nextInt(1, roll.sides + 1) }
            DiceThrow(faces.sum() + roll.modifier, faces)
        }
    }

    /** 点数落在的那一档；落在空隙里返回 null。 */
    fun outcomeOf(dice: Dice, value: Int): DiceOutcome? = dice.outcomes.firstOrNull { value in it.from..it.to }

    /** 导入的骰子追加到库末尾；和已有骰子（或同批里更早的）重名时依次加「 (2)」「 (3)」。 */
    fun appendImported(existing: List<Dice>, imported: List<Dice>): List<Dice> {
        val names = existing.mapTo(HashSet()) { it.name }
        return existing + imported.map { die ->
            var name = die.name
            var n = 2
            while (name in names) name = "${die.name} (${n++})"
            names += name
            die.copy(name = name)
        }
    }

    /** 精确概率分布：下标 i 是点数 `bounds.first + i` 的概率。表达式按逐颗卷积计算。 */
    fun distribution(roll: DiceRoll): DoubleArray = when (roll) {
        is DiceRoll.Range -> DoubleArray(roll.max - roll.min + 1) { 1.0 / (roll.max - roll.min + 1) }
        is DiceRoll.Expression -> {
            // ways[s] = 已掷骰子点数和为 (已掷颗数 + s) 的概率；每加一颗用前缀和做滑动窗口，O(颗数 × 取值数)
            var ways = DoubleArray(1) { 1.0 }
            repeat(roll.count) {
                val next = DoubleArray(ways.size + roll.sides - 1)
                var window = 0.0
                for (s in next.indices) {
                    if (s < ways.size) window += ways[s]
                    if (s - roll.sides >= 0) window -= ways[s - roll.sides]
                    next[s] = window / roll.sides
                }
                ways = next
            }
            ways
        }
    }

    /** 每一档的概率（0..1），和 [Dice.outcomes] 一一对应；越界或倒置的档按能覆盖到的部分算。 */
    fun outcomeProbabilities(dice: Dice): List<Double> {
        if (!isValidRoll(dice.roll)) return dice.outcomes.map { 0.0 }
        val bounds = bounds(dice.roll)
        val distribution = distribution(dice.roll)
        val prefix = DoubleArray(distribution.size + 1).also { p -> distribution.forEachIndexed { i, v -> p[i + 1] = p[i] + v } }
        return dice.outcomes.map { outcome ->
            val from = maxOf(outcome.from, bounds.first) - bounds.first
            val to = minOf(outcome.to, bounds.last) - bounds.first
            if (from > to) 0.0 else (prefix[to + 1] - prefix[from]).coerceIn(0.0, 1.0)
        }
    }
}
