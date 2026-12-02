package me.rerere.rikkihub.data.book.history

import me.rerere.rikkihub.data.book.history.BookBranchMerge.Block
import me.rerere.rikkihub.data.book.history.BookBranchMerge.Choice
import me.rerere.rikkihub.data.book.history.BookBranchMerge.Choice.BOTH_OURS_FIRST
import me.rerere.rikkihub.data.book.history.BookBranchMerge.Choice.BOTH_THEIRS_FIRST
import me.rerere.rikkihub.data.book.history.BookBranchMerge.Choice.MOVE_MERGED
import me.rerere.rikkihub.data.book.history.BookBranchMerge.Choice.NEITHER
import me.rerere.rikkihub.data.book.history.BookBranchMerge.Choice.OURS
import me.rerere.rikkihub.data.book.history.BookBranchMerge.Choice.THEIRS
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.Random

class BookBranchMergeFuzzTest {
    private enum class Layout { TIGHT, SPACED, MIXED }

    private data class Scenario(
        val layout: Layout,
        val trials: Int = 1000,
        val repeated: Boolean = false,
        val move: Boolean = false,
        val deleteHeavy: Boolean = false,
        val sameText: Boolean = false,
    )

    private data class Line(val key: String, val origin: Int)

    private class Draft(val paragraphs: List<Line>, layout: Layout) {
        val keys = paragraphs.map { it.key }
        val freq = keys.groupingBy { it }.eachCount()
        val rows = ArrayList<Int>()
        val text = buildString {
            var row = 0
            for ((index, line) in paragraphs.withIndex()) {
                if (index > 0) {
                    append('\n')
                    row++
                    if (layout == Layout.SPACED || layout == Layout.MIXED && index % 4 != 1) {
                        append('\n')
                        row++
                    }
                }
                rows += row
                append(line.key)
            }
        }

        fun at(rows: IntRange): IntRange {
            val start = this.rows.count { it < rows.first }
            return start until start + this.rows.count { it in rows }
        }
    }

    private data class Drafts(val base: Draft, val ours: Draft, val theirs: Draft, val layout: Layout) {
        val markdown get() = layout != Layout.TIGHT
    }

    private val pool = listOf(
        "雨下了一整夜，镇上的石板路泛着冷光。", "他推开院门，院子里积着一洼洼的水。",
        "远处传来几声狗叫，又很快安静下来。", "她把伞靠在门边，抖了抖袖口的水珠。",
        "灯芯噼啪响了一声，屋里暗了一瞬。", "第二天一早，镇口来了一辆马车。",
        "河面上起了雾，对岸的灯一盏一盏亮起来。", "老板娘端来一碗热汤，什么也没问。",
        "他把信折好塞进怀里，起身付了账。", "巷口的槐树下站着一个穿灰衣的人。",
        "木楼梯咯吱响了两声，楼上有人推开窗。", "桌上的茶早已凉透，杯壁凝着一层水珠。",
        "风卷着落叶掠过墙头，打在糊窗的纸上。", "他低声报出一个名字，掌柜的手顿了一下。",
        "远处钟声敲过三下，巷子里再无脚步声。", "她把铜镜翻扣在桌上，吹熄了油灯。",
    )
    private val short = listOf("“嗯。”", "“好。”", "* * *", "“走吧。”")

    private class Generator(private val random: Random, private val short: List<String>) {
        private var nextNew = -1

        fun newLine(key: String): Line = Line(key, nextNew--)

        fun rewrite(line: Line): Line {
            val key = line.key
            if (!long(key)) return line.copy(key = short[random.nextInt(short.size)])
            val suffix = "甲乙丙丁戊己庚辛壬癸"[random.nextInt(10)]
            return line.copy(key = key.dropLast(1) + "，$suffix。")
        }

        fun mutate(base: List<Line>, side: String, repeated: Boolean, move: Boolean, deleteHeavy: Boolean): MutableList<Line> {
            val lines = base.toMutableList()
            repeat(1 + random.nextInt(4)) { step ->
                val op = when {
                    lines.isEmpty() -> 1
                    move && step == 0 -> 4
                    deleteHeavy -> random.nextInt(4)
                    else -> random.nextInt(7)
                }
                when (op) {
                    0 -> {
                        val at = random.nextInt(lines.size)
                        lines[at] = if (random.nextInt(4) == 0) {
                            lines[at].copy(key = "彻底重写$side${nextNew--}：山谷里忽然起了大风。")
                        } else {
                            rewrite(lines[at])
                        }
                    }
                    1 -> {
                        var at = random.nextInt(lines.size + 1)
                        repeat(1 + random.nextInt(2)) {
                            val key = when {
                                repeated && random.nextInt(4) == 0 -> short[random.nextInt(short.size)]
                                repeated && base.isNotEmpty() && random.nextInt(5) == 0 -> base[random.nextInt(base.size)].key
                                else -> "新加$side$nextNew：风从河面上吹过来，带着潮气。"
                            }
                            lines.add(at++, newLine(key))
                        }
                    }
                    2 -> lines.removeAt(random.nextInt(lines.size))
                    3 -> {
                        if (deleteHeavy) {
                            lines.removeAt(random.nextInt(lines.size))
                        } else if (lines.size >= 2 && random.nextBoolean()) {
                            val at = random.nextInt(lines.size - 1)
                            val a = lines[at]
                            val b = lines.removeAt(at + 1)
                            lines[at] = a.copy(key = a.key + b.key)
                        } else {
                            val at = random.nextInt(lines.size)
                            val a = lines[at]
                            val mid = a.key.length / 2
                            lines[at] = a.copy(key = a.key.take(mid) + "。")
                            lines.add(at + 1, newLine("半句续写$nextNew：" + a.key.drop(mid)))
                        }
                    }
                    4 -> if (lines.size >= 3) {
                        val length = if (random.nextInt(3) == 0) 2 else 1
                        val at = random.nextInt(lines.size - length + 1)
                        val slice = lines.subList(at, at + length)
                        val moved = slice.toList()
                        slice.clear()
                        lines.addAll(random.nextInt(lines.size + 1), moved)
                    }
                    5 -> Collections.swap(lines, random.nextInt(lines.size), random.nextInt(lines.size))
                    6 -> if (lines.size >= 3) {
                        val at = random.nextInt(lines.size)
                        val moved = lines.removeAt(at)
                        val neighbor = minOf(at, lines.lastIndex)
                        lines[neighbor] = rewrite(lines[neighbor])
                        lines.add(random.nextInt(lines.size + 1), moved)
                    }
                }
            }
            return lines
        }

        fun sameInsert() = newLine("同文新段$nextNew：长街尽头灯火渐次熄灭。")
    }

    private fun generate(scenario: Scenario, random: Random, trial: Int, generator: Generator): Drafts {
        val n = when {
            scenario.sameText && trial % 10 == 0 -> 6
            scenario.deleteHeavy -> if (trial % 20 == 0) 0 else 1 + random.nextInt(6)
            else -> 5 + random.nextInt(6)
        }
        val base = if (scenario.repeated) {
            List(n) { i -> Line(if (random.nextInt(4) == 0) short[random.nextInt(short.size)] else pool[random.nextInt(6)], i) }
        } else {
            pool.shuffled(random).take(n).mapIndexed { i, key -> Line(key, i) }
        }
        val ours: List<Line>
        val theirs: List<Line>
        when {
            scenario.sameText && trial % 10 == 0 -> {
                // 两个独立冲突各有五种选项，覆盖它们的全部搭配。
                ours = base.mapIndexed { i, line -> if (i == 1 || i == 4) line.copy(key = line.key + "正文改。") else line }
                theirs = base.mapIndexed { i, line -> if (i == 1 || i == 4) line.copy(key = line.key + "平行改。") else line }
            }
            scenario.move && !scenario.repeated && trial % 20 == 0 -> {
                val edited = base.toMutableList().apply { this[3] = generator.rewrite(this[3]) }
                val moved = base.toMutableList().apply { add(1, removeAt(3)) }
                val reverse = random.nextBoolean()
                ours = if (reverse) moved else edited
                theirs = if (reverse) edited else moved
            }
            else -> {
                val o = generator.mutate(base, "正", scenario.repeated, scenario.move && random.nextBoolean(), scenario.deleteHeavy)
                val t = generator.mutate(base, "平", scenario.repeated, scenario.move, scenario.deleteHeavy)
                if (base.isNotEmpty() && (random.nextInt(10) == 0 || scenario.sameText && random.nextBoolean())) {
                    val original = base[random.nextInt(base.size)]
                    val shared = generator.rewrite(original)
                    o.replaceAll { if (it.origin == original.origin) shared else it }
                    t.replaceAll { if (it.origin == original.origin) shared else it }
                }
                if (scenario.sameText) {
                    repeat(1 + random.nextInt(2)) {
                        val shared = generator.sameInsert()
                        o.add(random.nextInt(o.size + 1), shared)
                        t.add(random.nextInt(t.size + 1), shared)
                    }
                }
                ours = o
                theirs = t
            }
        }
        val layout = if (scenario.sameText && random.nextBoolean()) Layout.SPACED else scenario.layout
        return Drafts(Draft(base, layout), Draft(ours, layout), Draft(theirs, layout), layout)
    }

    private fun eachChoice(blocks: List<Block>, run: (Map<Int, Choice>) -> Unit) {
        val units = blocks.groupBy { it.moveGroupId?.let { id -> -1 - id } ?: it.index }.values.map { unit ->
            val options = buildList {
                add(OURS)
                add(THEIRS)
                if (unit.all { it.allowNeither }) addAll(listOf(NEITHER, BOTH_OURS_FIRST, BOTH_THEIRS_FIRST))
                if (unit.all { it.allowMoveMerged }) add(MOVE_MERGED)
            }
            unit to options
        }
        val choices = HashMap<Int, Choice>()
        fun visit(index: Int) {
            if (index == units.size) {
                run(choices)
                return
            }
            val (blocksInUnit, options) = units[index]
            for (choice in options) {
                for (block in blocksInUnit) choices[block.index] = choice
                visit(index + 1)
            }
        }
        visit(0)
    }

    private data class Positioned(val key: String, val oursIndex: Int? = null, val edit: Int? = null)

    /** 从生成器的正文段和真实行号逆向套用选择，核对位置、段的来源与未失去的原有接缝。 */
    private fun expected(drafts: Drafts, blocks: List<Block>, choices: Map<Int, Choice>): List<Positioned> {
        val out = drafts.ours.paragraphs.mapIndexed { i, line -> Positioned(line.key, i) }.toMutableList()
        for (block in blocks.asReversed()) {
            val choice = choices.getValue(block.index)
            if (choice == OURS) continue
            val rows = drafts.ours.at(block.oursRows!!)
            val ours = drafts.ours.paragraphs.slice(rows).map { it.key }
            val theirs = keys(block.theirs)
            val chosen = when (choice) {
                OURS -> ours
                THEIRS -> theirs
                NEITHER -> emptyList()
                MOVE_MERGED -> {
                    if (block.base.isNotEmpty()) emptyList()
                    else {
                        val source = blocks.single { it.moveGroupId == block.moveGroupId && it.base.isNotEmpty() }
                        keys(source.ours.ifEmpty { source.theirs })
                    }
                }
                BOTH_OURS_FIRST, BOTH_THEIRS_FIRST -> {
                    val first = if (choice == BOTH_OURS_FIRST) ours else theirs
                    val second = if (choice == BOTH_OURS_FIRST) theirs else ours
                    first + second.filter { key ->
                        key !in first || !long(key) || listOf(drafts.base, drafts.ours, drafts.theirs).any { (it.freq[key] ?: 0) > 1 }
                    }
                }
            }
            out.subList(rows.first, rows.last + 1).clear()
            out.addAll(rows.first, chosen.mapIndexed { i, key ->
                val position = if (choice == THEIRS && chosen.size == ours.size) rows.first + i else null
                Positioned(key, position, block.index)
            })
        }
        return out
    }

    private enum class Problem { CRASH, REJECT, LAYER1, LAYER2, WRONG_KEYS, DUPLICATE, MISSING, LAYOUT }

    private class Audit {
        val problems = IntArray(Problem.entries.size)
        val samples = ArrayList<String>()
        val usedChoices = HashSet<Choice>()
        var cases = 0
        var active = 0
        var applied = 0
        var combinations = 0
        var sameText = 0

        fun report(problem: Problem, describe: () -> String) {
            problems[problem.ordinal]++
            if (samples.size < 10) samples += "${problem.name} ${describe()}"
        }
    }

    private fun auditText(
        text: String,
        drafts: Drafts,
        blocks: List<Block>,
        choices: Map<Int, Choice>,
        audit: Audit,
        describe: () -> String,
    ) {
        val lines = text.split('\n')
        val rows = lines.indices.filter { lines[it].isNotBlank() }
        val keys = rows.map { lines[it].trim() }
        val truth = expected(drafts, blocks, choices)
        if (keys != truth.map { it.key }) audit.report(Problem.WRONG_KEYS) { "${describe()}\n应为 ${truth.map { it.key }}\n实际 $keys" }

        val outFreq = keys.groupingBy { it }.eachCount()
        for ((key, count) in outFreq) {
            if (count > 1 && long(key) && listOf(drafts.base, drafts.ours, drafts.theirs).all { (it.freq[key] ?: 0) < 2 }) {
                audit.report(Problem.DUPLICATE) { "${describe()}\n$key 出现 $count 次" }
            }
        }
        val explicitlyDropped = blocks.filter { choices[it.index] == NEITHER }.flatMap { keys(it.base + it.ours + it.theirs) }.toSet()
        for (line in drafts.base.paragraphs) {
            val key = line.key
            if (long(key) && drafts.base.freq[key] == 1 && drafts.ours.freq[key] == 1 && drafts.theirs.freq[key] == 1 &&
                key !in explicitlyDropped && outFreq[key] != 1
            ) audit.report(Problem.MISSING) { "${describe()}\n底稿来源 ${line.origin} 的 $key 应出现一次" }
        }

        val badEdge = text.isNotEmpty() && (rows.firstOrNull() != 0 || rows.lastOrNull() != lines.lastIndex)
        val gaps = rows.zipWithNext { a, b -> b - a - 1 }
        val badGap = when (drafts.layout) {
            Layout.TIGHT -> gaps.any { it != 0 }
            Layout.SPACED -> gaps.any { it != 1 }
            Layout.MIXED -> gaps.any { it > 1 } || truth.zipWithNext().withIndex().any { (i, pair) ->
                val (before, after) = pair
                val first = before.oursIndex
                val next = after.oursIndex
                first != null && next == first + 1 && (before.edit == null || before.edit != after.edit) &&
                    gaps.getOrNull(i) != drafts.ours.rows[next] - drafts.ours.rows[first] - 1
            }
        }
        if (badEdge || badGap) audit.report(Problem.LAYOUT) { "${describe()}\n空行分布 $gaps，结果 ${text.replace("\n", "⏎")}" }
    }

    @Test
    fun `eight thousand source tracked drafts preserve keys positions and layout for every legal choice`() {
        val scenarios = listOf(
            Scenario(Layout.TIGHT, move = true),
            Scenario(Layout.SPACED, move = true),
            Scenario(Layout.TIGHT, repeated = true),
            Scenario(Layout.SPACED, repeated = true),
            Scenario(Layout.MIXED, move = true),
            Scenario(Layout.SPACED, deleteHeavy = true),
            Scenario(Layout.MIXED, trials = 2000, move = true, sameText = true),
        )
        val audit = Audit()
        for ((i, scenario) in scenarios.withIndex()) {
            val seed = 2026112701L + i * 1009L
            val random = Random(seed)
            val generator = Generator(random, short)
            repeat(scenario.trials) { trial ->
                audit.cases++
                val drafts = generate(scenario, random, trial, generator)
                val (base, ours, theirs) = drafts
                fun describe() = "种子 $seed 第 $trial 组 ${drafts.layout}\n底稿 ${base.paragraphs}\n正文 ${ours.paragraphs}\n平行稿 ${theirs.paragraphs}"
                try {
                    val analysis = BookBranchMerge.analyze(base.text, ours.text, theirs.text, isMarkdown = drafts.markdown)
                    if (analysis.wholeOnly) {
                        audit.report(Problem.REJECT) { "${describe()}\n短章不应只能整稿替换" }
                        return@repeat
                    }
                    if (analysis.blocks.isNotEmpty()) audit.active++
                    if (analysis.blocks.any { it.sameTextLink }) audit.sameText++
                    if (scenario.sameText && trial % 10 == 0) {
                        val origins = analysis.blocks.flatMap { block ->
                            ours.paragraphs.slice(ours.at(block.oursRows!!)).map { it.origin }
                        }
                        if (origins != listOf(1, 4) || !analysis.blocks.all { it.allowNeither }) {
                            audit.report(Problem.WRONG_KEYS) { "${describe()}\n两处独立改写应对应原段 1 和 4，实际 $origins" }
                        }
                    }
                    val moveTruth = if (!scenario.sameText && scenario.move && !scenario.repeated && trial % 20 == 0) {
                        val (moving, rewriting) = if (ours.paragraphs[1].origin == 3) ours to theirs else theirs to ours
                        moving.paragraphs.map { rewriting.paragraphs[it.origin].key }
                    } else {
                        null
                    }
                    if (moveTruth != null && analysis.blocks.count { it.allowMoveMerged } != 2) {
                        audit.report(Problem.REJECT) { "${describe()}\n精确移动与改写应在两处提供 MOVE_MERGED" }
                    }
                    var written = false
                    eachChoice(analysis.blocks) { choices ->
                        audit.combinations++
                        audit.usedChoices += choices.values
                        try {
                            val result = BookBranchMerge.apply(base.text, ours.text, theirs.text, choices, isMarkdown = drafts.markdown)
                            if (result.text == null) {
                                val problem = when (result.failure?.substringBefore('_')) {
                                    "L1" -> Problem.LAYER1
                                    "L2" -> Problem.LAYER2
                                    else -> Problem.REJECT
                                }
                                audit.report(problem) { "${describe()}\n选择 $choices\n${result.failure}" }
                            } else {
                                written = written || result.appliedCount > 0
                                auditText(result.text, drafts, analysis.blocks, choices, audit) { "${describe()}\n选择 $choices" }
                                if (moveTruth != null && MOVE_MERGED in choices.values && keys(result.text.split('\n')) != moveTruth) {
                                    audit.report(Problem.WRONG_KEYS) { "${describe()}\n改写段没有按来源移动到目标位置" }
                                }
                            }
                        } catch (error: Exception) {
                            audit.report(Problem.CRASH) { "${describe()}\n选择 $choices\n$error" }
                        }
                    }
                    if (written) audit.applied++
                } catch (error: Exception) {
                    audit.report(Problem.CRASH) { "${describe()}\n$error" }
                }
            }
        }
        val summary = Problem.entries.joinToString("，") { "${it.name}=${audit.problems[it.ordinal]}" }
        println("BookBranchMerge 随机对抗 ${audit.cases} 组，${audit.active} 组有块，${audit.applied} 组实际改写，${audit.combinations} 种选择组合，同文异位 ${audit.sameText} 组，$summary")
        assertEquals(8000, audit.cases)
        assertEquals(Choice.entries.toSet(), audit.usedChoices)
        assertTrue("只写了 ${audit.applied} 组，同文异位 ${audit.sameText} 组", audit.applied > 7000 && audit.sameText > 0)
        assertTrue(summary + "\n" + audit.samples.joinToString("\n\n"), audit.problems.all { it == 0 })
    }

    private companion object {
        fun long(key: String) = key.count { !it.isWhitespace() } >= 6
        fun keys(lines: List<String>) = lines.map { it.trim() }.filter { it.isNotEmpty() }
    }
}
