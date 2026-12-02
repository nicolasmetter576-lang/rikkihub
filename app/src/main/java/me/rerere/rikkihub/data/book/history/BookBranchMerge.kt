package me.rerere.rikkihub.data.book.history

import com.github.difflib.DiffUtils
import com.github.difflib.algorithm.DiffAlgorithmListener

/** 按非空段合并分叉点、正文和平行稿，写回时保留正文的排版习惯。 */
internal object BookBranchMerge {
    enum class Kind { ONLY_THEIRS, CONFLICT }

    enum class Choice { OURS, THEIRS, BOTH_OURS_FIRST, BOTH_THEIRS_FIRST, NEITHER, MOVE_MERGED }

    /** 三份行切片保留块内空行。[oursRows] 是正文行号，插入缝用空区间表示。 */
    data class Block(
        val index: Int,
        val kind: Kind,
        val base: List<String>,
        val ours: List<String>,
        val theirs: List<String>,
        val oursRows: IntRange?,
        val locked: Boolean,
        val nearOursEdit: Boolean,
        val nearOursPreview: String?,
        val moveGroupId: Int?,
        val sameTextLink: Boolean,
        val allowNeither: Boolean,
        val allowMoveMerged: Boolean,
    ) {
        val defaultChoice: Choice?
            get() = when {
                kind == Kind.CONFLICT -> null
                locked -> Choice.OURS
                else -> Choice.THEIRS
            }
    }

    data class Analysis(
        val blocks: List<Block> = emptyList(),
        val noChange: Boolean = false,
        val alreadySame: Boolean = false,
        val layoutOnly: Boolean = false,
        val layoutDiff: Boolean = false,
        val wholeOnly: Boolean = false,
    )

    data class ApplyResult(val text: String?, val appliedCount: Int, val failure: String? = null)

    fun analyze(
        base: String,
        ours: String,
        theirs: String,
        activePassages: List<PassageLock> = emptyList(),
        isMarkdown: Boolean = true,
    ): Analysis = Merge(base, ours, theirs, isMarkdown).prepare(activePassages).analysis

    fun apply(
        base: String,
        ours: String,
        theirs: String,
        choices: Map<Int, Choice>,
        activePassages: List<PassageLock> = emptyList(),
        isMarkdown: Boolean = true,
    ): ApplyResult = apply(base, ours, theirs, choices, activePassages, isMarkdown) { it }

    /** 测试用的编辑注入点，用来核对两层自检。 */
    internal fun apply(
        base: String,
        ours: String,
        theirs: String,
        choices: Map<Int, Choice>,
        activePassages: List<PassageLock>,
        isMarkdown: Boolean,
        editLines: (List<Edit>) -> List<Edit>,
    ): ApplyResult = Merge(base, ours, theirs, isMarkdown).apply(choices, activePassages, editLines)

    fun changesBetween(base: String, current: String): Int? = try {
        diff(Text(base), Text(current), deadline()).size
    } catch (_: DiffLimit) {
        null
    }

    private const val SHORT_CHARS = 6
    private const val REWRITE_MIN_LINES = 20
    private const val MOVE_MERGED_SIMILAR = 0.3

    /** 非空段下标，右端不含。 */
    private data class Span(val start: Int, val end: Int) {
        val size get() = end - start
        val empty get() = start == end
    }

    private class Text(raw: String) {
        val joined = BookLocks.normalize(raw)
        val lines = joined.split('\n')
        val pos: IntArray
        val keys: List<String>
        val freq by lazy(LazyThreadSafetyMode.NONE) { keys.groupingBy { it }.eachCount() }
        val chars by lazy(LazyThreadSafetyMode.NONE) { keys.map { it.codePoints().toArray() } }

        init {
            val rows = IntArray(lines.size)
            keys = buildList {
                for ((row, line) in lines.withIndex()) {
                    val key = BookLocks.key(line)
                    if (key.isEmpty()) continue
                    rows[size] = row
                    add(key)
                }
            }
            pos = rows.copyOf(keys.size)
        }

        fun keys(span: Span) = keys.subList(span.start, span.end)

        fun lines(span: Span): List<String> =
            if (span.empty) emptyList() else lines.subList(pos[span.start], pos[span.end - 1] + 1)

        fun seam(at: Int): Int = when {
            pos.isEmpty() -> 0
            at == 0 -> pos[0]
            else -> pos[at - 1] + 1
        }

        fun rows(span: Span): IntRange {
            if (!span.empty) return pos[span.start]..pos[span.end - 1]
            val at = seam(span.start)
            return at until at
        }

        fun mostlyTight(): Boolean {
            val tight = (1 until pos.size).count { pos[it] == pos[it - 1] + 1 }
            return tight * 2 > pos.size - 1
        }
    }

    private class DiffLimit : RuntimeException(null, null, false, false)

    private fun deadline() = System.nanoTime() + BookLocks.MAX_DIFF_MS * 1_000_000L

    private fun Long.checkTime() {
        if (System.nanoTime() > this) throw DiffLimit()
    }

    private class Hunk(val base: Span, val edited: Span)

    private fun diff(base: Text, edited: Text, deadline: Long): List<Hunk> {
        val x = base.keys
        val y = edited.keys
        if (maxOf(x.size, y.size) > BookLocks.MAX_DIFF_LINES) throw DiffLimit()
        if (x == y) return emptyList()
        if (x.size == y.size && pairable(base, edited, 0, 0, x.size, deadline)) {
            return buildList {
                addPairs(base, edited, 0, 0, x.size)
                deadline.checkTime()
            }
        }
        val listener = object : DiffAlgorithmListener {
            override fun diffStart() = deadline.checkTime()
            override fun diffStep(value: Int, max: Int) = deadline.checkTime()
            override fun diffEnd() = deadline.checkTime()
        }
        val deltas = DiffUtils.diff(x, y, listener).deltas.sortedBy { it.source.position }
        return buildList {
            for (delta in deltas) {
                val bs = delta.source.position
                val ns = delta.target.position
                val n = delta.source.size()
                val m = delta.target.size()
                if (n > 1 && n == m && pairable(base, edited, bs, ns, n, deadline)) {
                    addPairs(base, edited, bs, ns, n)
                } else {
                    add(Hunk(Span(bs, bs + n), Span(ns, ns + m)))
                }
            }
            deadline.checkTime()
        }
    }

    private fun MutableList<Hunk>.addPairs(base: Text, edited: Text, bs: Int, ns: Int, size: Int) {
        for (i in 0 until size) {
            if (base.keys[bs + i] != edited.keys[ns + i]) {
                add(Hunk(Span(bs + i, bs + i + 1), Span(ns + i, ns + i + 1)))
            }
        }
    }

    /** 跨全文筛掉移动行，再检查逐行配对与相邻两段之间的文字流动。 */
    private fun pairable(base: Text, edited: Text, bs: Int, ns: Int, size: Int, deadline: Long): Boolean {
        val same = IntArray(size)
        for (i in 0 until size) {
            val old = base.keys[bs + i]
            val new = edited.keys[ns + i]
            val x = base.chars[bs + i]
            if (old == new) {
                same[i] = x.size
                continue
            }
            if (old in edited.freq || new in base.freq) return false
            deadline.checkTime()
            val y = edited.chars[ns + i]
            same[i] = lcs(x, y, deadline)
            if (ratio(same[i], x, y) < BookLocks.SIMILAR) return false
        }
        for (i in 0 until size - 1) {
            val firstChanged = base.keys[bs + i] != edited.keys[ns + i]
            if (!firstChanged && base.keys[bs + i + 1] == edited.keys[ns + i + 1]) continue
            deadline.checkTime()
            val x0 = base.chars[bs + i]
            val x1 = base.chars[bs + i + 1]
            val y0 = edited.chars[ns + i]
            val y1 = edited.chars[ns + i + 1]
            if (firstChanged) {
                val own = ratio(same[i], x0, y0)
                if (ratio(lcs(x1, y0, deadline), x1, y0) > own || ratio(lcs(x0, y1, deadline), x0, y1) > own) return false
            }
            if (lcs(x0 + x1, y0 + y1, deadline) - same[i] - same[i + 1] > 2) return false
        }
        return true
    }

    private fun ratio(common: Int, x: IntArray, y: IntArray) = 2.0 * common / (x.size + y.size)

    private fun lcs(x: IntArray, y: IntArray, deadline: Long): Int {
        val minSize = minOf(x.size, y.size)
        var prefix = 0
        while (prefix < minSize && x[prefix] == y[prefix]) prefix++
        var suffix = 0
        while (prefix + suffix < minSize && x[x.lastIndex - suffix] == y[y.lastIndex - suffix]) suffix++
        if (prefix + suffix == minSize) return minSize

        val (longer, shorter) = if (x.size >= y.size) x to y else y to x
        val width = shorter.size - prefix - suffix
        var previous = IntArray(width + 1)
        var current = IntArray(width + 1)
        for (i in prefix until longer.size - suffix) {
            if ((i - prefix) % 64 == 0) deadline.checkTime()
            for (j in 0 until width) {
                current[j + 1] = if (longer[i] == shorter[prefix + j]) previous[j] + 1 else maxOf(previous[j + 1], current[j])
            }
            val swap = previous
            previous = current
            current = swap
        }
        return prefix + suffix + previous[width]
    }

    private enum class Side { OURS, THEIRS }

    private enum class GroupKind { ONLY_OURS, ONLY_THEIRS, BOTH_SAME, CONFLICT }

    private class Group(val base: Span, val ours: Span, val theirs: Span, var kind: GroupKind) {
        var linkage: Linkage? = null

        fun span(side: Side) = if (side == Side.OURS) ours else theirs
    }

    private class MoveLink(val key: String, val side: Side, val source: Hunk, val target: Hunk)

    private class MovedRewrite(val target: Group, val text: Text, val span: Span)

    private class Linkage(val id: Int, val moves: List<MoveLink>, val rewrite: MovedRewrite?)

    private class UnionFind(size: Int) {
        private val parent = IntArray(size) { it }

        fun find(index: Int): Int {
            var root = index
            while (parent[root] != root) {
                parent[root] = parent[parent[root]]
                root = parent[root]
            }
            return root
        }

        fun union(a: Int, b: Int) {
            parent[find(a)] = find(b)
        }
    }

    private fun strictOverlaps(a: Span, b: Span): Boolean = when {
        a.empty && b.empty -> a.start == b.start
        a.empty -> b.start < a.start && a.start < b.end
        b.empty -> a.start < b.start && b.start < a.end
        else -> a.start < b.end && b.start < a.end
    }

    private fun mappedSpan(base: Span, within: List<Hunk>, all: List<Hunk>): Span {
        if (within.isNotEmpty()) {
            val first = within.first()
            val last = within.last()
            return Span(first.edited.start - (first.base.start - base.start), last.edited.end + (base.end - last.base.end))
        }
        // 没有同侧改动时，底稿起点只需加上此前最后一条差异造成的净偏移。
        var low = 0
        var high = all.size
        while (low < high) {
            val mid = (low + high) / 2
            if (all[mid].base.end <= base.start) low = mid + 1 else high = mid
        }
        val last = all.getOrNull(low - 1)
        val shift = if (last == null) 0 else last.edited.end - last.base.end
        return Span(base.start + shift, base.end + shift)
    }

    private fun moves(base: Text, edited: Text, hunks: List<Hunk>, side: Side): List<MoveLink> {
        val removed = HashMap<String, Hunk>()
        val inserted = HashMap<String, Hunk>()
        for (hunk in hunks) {
            val before = base.keys(hunk.base)
            val after = edited.keys(hunk.edited)
            val oldKeys = before.toHashSet()
            val newKeys = after.toHashSet()
            fun movable(key: String) = base.freq[key] == 1 && edited.freq[key] == 1 && visible(key) >= SHORT_CHARS
            for (key in before) if (key !in newKeys && movable(key)) removed[key] = hunk
            for (key in after) if (key !in oldKeys && movable(key)) inserted[key] = hunk
        }
        return removed.mapNotNull { (key, source) -> inserted[key]?.let { MoveLink(key, side, source, it) } }
    }

    private data class Prepared(val analysis: Analysis, val groups: List<Group> = emptyList())

    private class Merge(rawBase: String, private val rawOurs: String, rawTheirs: String, private val isMarkdown: Boolean) {
        private val base = Text(rawBase)
        private val ours = Text(rawOurs)
        private val theirs = Text(rawTheirs)

        fun prepare(activePassages: List<PassageLock>): Prepared {
            when {
                base.joined == theirs.joined -> return Prepared(Analysis(noChange = true))
                ours.joined == theirs.joined -> return Prepared(Analysis(alreadySame = true))
                base.keys == theirs.keys -> return Prepared(Analysis(layoutOnly = true))
                ours.keys == theirs.keys -> return Prepared(Analysis(alreadySame = true, layoutDiff = true))
            }
            val deadline = deadline()
            val groups = try {
                val ho = if (base.keys == ours.keys) emptyList() else diff(base, ours, deadline)
                val ht = diff(base, theirs, deadline)
                groups(ho, ht, deadline)
            } catch (_: DiffLimit) {
                return Prepared(Analysis(wholeOnly = true))
            }
            val shown = groups.flatMap { group ->
                when (group.kind) {
                    GroupKind.ONLY_OURS, GroupKind.BOTH_SAME -> emptyList()
                    GroupKind.ONLY_THEIRS -> splitStandalone(group)
                    GroupKind.CONFLICT -> listOf(group)
                }
            }
            if (maxOf(ours.keys.size, theirs.keys.size) >= REWRITE_MIN_LINES && ours.keys.isNotEmpty() &&
                shown.any {
                    (it.kind == GroupKind.CONFLICT || !it.ours.empty && !it.theirs.empty) &&
                        it.ours.size * 10 >= ours.keys.size * 9
                }
            ) {
                return Prepared(Analysis(wholeOnly = true))
            }
            return Prepared(Analysis(blocks = display(groups, shown, activePassages)), shown)
        }

        private fun groups(ho: List<Hunk>, ht: List<Hunk>, deadline: Long): List<Group> {
            val all = ho + ht
            val overlaps = UnionFind(all.size)
            var first = 0
            for ((i, hunk) in ho.withIndex()) {
                while (first < ht.size && ht[first].base.end < hunk.base.start) first++
                for (j in first until ht.size) {
                    val other = ht[j]
                    if (other.base.start > hunk.base.end) break
                    if (strictOverlaps(hunk.base, other.base)) overlaps.union(i, ho.size + j)
                }
            }
            val hunkGroups = HashMap<Hunk, Group>()
            val groups = all.indices.groupBy(overlaps::find).values.map { members ->
                val withinOurs = members.filter { it < ho.size }.map(all::get)
                val withinTheirs = members.filter { it >= ho.size }.map(all::get)
                val b = Span(members.minOf { all[it].base.start }, members.maxOf { all[it].base.end })
                val o = mappedSpan(b, withinOurs, ho)
                val t = mappedSpan(b, withinTheirs, ht)
                val kind = when {
                    withinTheirs.isEmpty() -> GroupKind.ONLY_OURS
                    withinOurs.isEmpty() -> GroupKind.ONLY_THEIRS
                    ours.keys(o) == theirs.keys(t) -> GroupKind.BOTH_SAME
                    else -> GroupKind.CONFLICT
                }
                Group(b, o, t, kind).also { group -> members.forEach { hunkGroups[all[it]] = group } }
            }.sortedWith(compareBy({ it.base.start }, { it.base.end }))

            val moveLinks = moves(base, ours, ho, Side.OURS) + moves(base, theirs, ht, Side.THEIRS)
            linkGroups(groups, hunkGroups, moveLinks, deadline)
            return groups
        }

        private fun linkGroups(groups: List<Group>, hunkGroups: Map<Hunk, Group>, moves: List<MoveLink>, deadline: Long) {
            val ids = groups.withIndex().associate { it.value to it.index }
            val linked = UnionFind(groups.size)
            val introducedOurs = introductions(groups, ours, Side.OURS)
            val introducedTheirs = introductions(groups, theirs, Side.THEIRS)
            for (move in moves) {
                val source = ids.getValue(hunkGroups.getValue(move.source))
                linked.union(source, ids.getValue(hunkGroups.getValue(move.target)))
                val opposite = if (move.side == Side.OURS) introducedTheirs else introducedOurs
                opposite[move.key]?.let { linked.union(source, it) }
            }
            val sameTextSources = ArrayList<Int>()
            for ((key, source) in introducedOurs) {
                val target = introducedTheirs[key] ?: continue
                if (source != target && key !in base.freq && visible(key) >= SHORT_CHARS) {
                    linked.union(source, target)
                    sameTextSources += source
                }
            }
            val sameTextRoots = sameTextSources.mapTo(HashSet(), linked::find)
            val movesByRoot = moves.groupBy { linked.find(ids.getValue(hunkGroups.getValue(it.source))) }
            var nextId = 0
            for ((root, members) in groups.indices.groupBy(linked::find, groups::get)) {
                if (members.size < 2 || members.all { it.kind == GroupKind.ONLY_OURS } || members.all { it.kind == GroupKind.BOTH_SAME }) continue
                val links = movesByRoot[root].orEmpty()
                val hasSameText = root in sameTextRoots
                val onlyTheirs = !hasSameText && links.all { it.side == Side.THEIRS } && members.all { it.kind == GroupKind.ONLY_THEIRS }
                val rewrite = if (!onlyTheirs && !hasSameText && members.size == 2 && links.isNotEmpty()) {
                    movedRewrite(links, hunkGroups, deadline)
                } else {
                    null
                }
                val linkage = Linkage(nextId++, links, rewrite)
                for (member in members) {
                    if (!onlyTheirs) member.kind = GroupKind.CONFLICT
                    member.linkage = linkage
                }
            }
        }

        /** 只给全稿恰有一份、且在这组新出现的键建索引。 */
        private fun introductions(groups: List<Group>, text: Text, side: Side): Map<String, Int> = buildMap {
            for ((i, group) in groups.withIndex()) {
                val before = base.keys(group.base).toHashSet()
                for (key in text.keys(group.span(side))) {
                    if (text.freq[key] == 1 && key !in before) put(key, i)
                }
            }
        }

        private fun movedRewrite(links: List<MoveLink>, groups: Map<Hunk, Group>, deadline: Long): MovedRewrite? {
            val first = links.first()
            val source = groups.getValue(first.source)
            val target = groups.getValue(first.target)
            val side = first.side
            if (source === target || !target.base.empty || links.any {
                    it.side != side || groups.getValue(it.source) !== source || groups.getValue(it.target) !== target
                }
            ) return null
            val original = base.keys(source.base)
            val moved = links.mapTo(HashSet()) { it.key }
            if (moved.size != original.size || !moved.containsAll(original)) return null

            val opposite = if (side == Side.OURS) Side.THEIRS else Side.OURS
            val moving = if (side == Side.OURS) ours else theirs
            val rewriting = if (side == Side.OURS) theirs else ours
            val from = source.span(opposite)
            val rewritten = rewriting.keys(from)
            if (!source.span(side).empty || !target.span(opposite).empty || moving.keys(target.span(side)) != original ||
                rewritten.isEmpty() || rewritten == original
            ) return null
            val x = original.joinToString("\n").codePoints().toArray()
            val y = rewritten.joinToString("\n").codePoints().toArray()
            if (ratio(lcs(x, y, deadline), x, y) < MOVE_MERGED_SIMILAR) return null
            return MovedRewrite(target, rewriting, from)
        }

        private fun splitStandalone(group: Group): List<Group> {
            if (group.linkage != null || group.ours.empty == group.theirs.empty) return listOf(group)
            val insert = group.ours.empty
            val span = if (insert) group.theirs else group.ours
            val pos = if (insert) theirs.pos else ours.pos
            return buildList {
                var start = span.start
                for (end in span.start + 1..span.end) {
                    if (end < span.end && pos[end] == pos[end - 1] + 1) continue
                    val part = Span(start, end)
                    add(
                        if (insert) Group(group.base, group.ours, part, group.kind)
                        else {
                            val offset = group.base.start - group.ours.start
                            Group(Span(start + offset, end + offset), part, group.theirs, group.kind)
                        },
                    )
                    start = end
                }
            }
        }

        private fun display(all: List<Group>, shown: List<Group>, activePassages: List<PassageLock>): List<Block> {
            val lockRows = if (activePassages.isEmpty()) emptyList() else {
                val doc = BookLocks.Doc(rawOurs)
                activePassages.mapNotNull { BookLocks.locate(it, doc) }
            }
            val rows = shown.map { ours.rows(it.ours) }
            val locked = rows.map { span ->
                lockRows.any {
                    if (span.isEmpty()) span.first in it.first + 1..it.last
                    else span.first <= it.last && it.first <= span.last
                }
            }
            val lockedLinks = shown.indices.filter { locked[it] }.mapNotNullTo(HashSet()) { shown[it].linkage }
            val starts = HashMap<Int, Group>()
            val ends = HashMap<Int, Group>()
            for (group in all) {
                if (group.kind != GroupKind.ONLY_OURS) continue
                starts.putIfAbsent(group.base.start, group)
                ends.putIfAbsent(group.base.end, group)
            }
            return shown.mapIndexed { index, group ->
                val before = ends[group.base.start]
                val neighbor = before ?: starts[group.base.end]
                val preview = neighbor?.let {
                    val text = if (it.ours.empty) base else ours
                    val span = if (it.ours.empty) it.base else it.ours
                    val paragraph = if (before != null) span.end - 1 else span.start
                    text.lines[text.pos[paragraph]]
                }
                val linkage = group.linkage
                val kind = if (group.kind == GroupKind.CONFLICT) Kind.CONFLICT else Kind.ONLY_THEIRS
                Block(
                    index = index,
                    kind = kind,
                    base = base.lines(group.base),
                    ours = ours.lines(group.ours),
                    theirs = theirs.lines(group.theirs),
                    oursRows = rows[index],
                    locked = locked[index] || linkage in lockedLinks,
                    nearOursEdit = neighbor != null,
                    nearOursPreview = preview,
                    moveGroupId = linkage?.id,
                    sameTextLink = linkage?.moves?.isEmpty() == true,
                    allowNeither = kind == Kind.CONFLICT && linkage == null,
                    allowMoveMerged = linkage?.rewrite != null,
                )
            }
        }

        fun apply(
            choices: Map<Int, Choice>,
            activePassages: List<PassageLock>,
            editLines: (List<Edit>) -> List<Edit>,
        ): ApplyResult {
            val (analysis, groups) = prepare(activePassages)
            if (analysis.wholeOnly) return failed("WHOLE_ONLY")
            if (choices.keys.any { it !in groups.indices }) return failed("INVALID_BLOCK_INDEX")
            if (groups.isEmpty()) return ApplyResult(ours.joined, 0)

            val tight = when {
                ours.keys.size >= 2 -> ours.mostlyTight()
                base.keys.size >= 2 -> base.mostlyTight()
                theirs.keys.size >= 2 -> theirs.mostlyTight()
                else -> !isMarkdown
            }
            val linkChoices = HashMap<Linkage, Choice>()
            val droppedByNeither = HashSet<String>()
            val expected = ArrayList<String>()
            val ops = ArrayList<Operation>()
            var at = 0
            for ((index, group) in groups.withIndex()) {
                val block = analysis.blocks[index]
                val choice = choices[index] ?: block.defaultChoice ?: return failed("CHOICE_REQUIRED")
                val linkage = group.linkage
                if (linkage != null) {
                    val previous = linkChoices.putIfAbsent(linkage, choice)
                    if (previous != null && previous != choice) return failed("MOVE_GROUP_MISMATCH")
                }
                expected += ours.keys.subList(at, group.ours.start)
                at = group.ours.end
                val lines = when (choice) {
                    Choice.OURS -> {
                        expected += ours.keys(group.ours)
                        continue
                    }
                    Choice.THEIRS -> {
                        expected += theirs.keys(group.theirs)
                        adaptIndent(group)
                    }
                    Choice.NEITHER -> {
                        if (!block.allowNeither) return failed("NEITHER_FORBIDDEN")
                        droppedByNeither += base.keys(group.base)
                        droppedByNeither += ours.keys(group.ours)
                        droppedByNeither += theirs.keys(group.theirs)
                        emptyList()
                    }
                    Choice.MOVE_MERGED -> {
                        val rewrite = linkage?.rewrite ?: return failed("MOVE_MERGED_FORBIDDEN")
                        if (rewrite.target === group) {
                            expected += rewrite.text.keys(rewrite.span)
                            rewrite.text.lines(rewrite.span)
                        } else {
                            emptyList()
                        }
                    }
                    Choice.BOTH_OURS_FIRST, Choice.BOTH_THEIRS_FIRST -> {
                        if (!block.allowNeither) return failed("BOTH_FORBIDDEN")
                        val oursFirst = choice == Choice.BOTH_OURS_FIRST
                        val oursKeys = ours.keys(group.ours)
                        val theirsKeys = theirs.keys(group.theirs)
                        // 两个版本共享的唯一长段只保留在先选的一侧，作者的重复段照留。
                        val shared = theirsKeys.toHashSet()
                        val keepOnce = oursKeys.filterTo(HashSet()) { it in shared && uniqueInAll(it) }
                        val first = if (oursFirst) oursKeys else theirsKeys
                        val second = if (oursFirst) theirsKeys else oursKeys
                        expected += first
                        expected += second.filterNot { it in keepOnce }
                        val incoming = adaptIndent(group)
                        val firstLines = if (oursFirst) block.ours else incoming
                        val secondLines = withoutShared(if (oursFirst) incoming else block.ours, keepOnce, tight)
                        if (firstLines.isNotEmpty() && secondLines.isNotEmpty() && !tight) firstLines + "" + secondLines
                        else firstLines + secondLines
                    }
                }
                if (lines != block.ours) ops += Operation(group.ours, index, lines)
            }
            expected += ours.keys.subList(at, ours.keys.size)

            val edits = editLines(buildEdits(ops, tight)).sortedWith(compareBy({ it.from }, { it.to }))
            val built = ArrayList<String>()
            var row = 0
            for (edit in edits) {
                if (edit.from < 0 || edit.to < edit.from || edit.to > ours.lines.size) return failed("L1_BOUNDS")
                if (edit.from < row) return failed("L1_OVERLAP")
                built += ours.lines.subList(row, edit.from)
                built += edit.lines
                row = edit.to
            }
            built += ours.lines.subList(row, ours.lines.size)
            val reversed = ours.lines.toMutableList()
            for (edit in edits.asReversed()) {
                reversed.subList(edit.from, edit.to).clear()
                reversed.addAll(edit.from, edit.lines)
            }
            if (built != reversed) return failed("L1_SPLICE_MISMATCH")

            val text = built.joinToString("\n")
            val result = Text(text)
            if (result.keys != expected) return failed("L2_STRUCTURE")
            for ((key, count) in result.freq) if (count > 1 && uniqueInAll(key)) return failed("L2_DUPLICATE")
            for ((key, count) in base.freq) {
                if (count == 1 && ours.freq[key] == 1 && theirs.freq[key] == 1 && visible(key) >= SHORT_CHARS &&
                    key !in droppedByNeither && result.freq[key] != 1
                ) return failed("L2_MISSING")
            }
            for ((linkage, choice) in linkChoices) {
                val side = when (choice) {
                    Choice.OURS -> Side.OURS
                    Choice.THEIRS -> Side.THEIRS
                    else -> continue
                }
                if (linkage.moves.any { it.side == side && it.key !in result.freq }) return failed("L2_MOVE_MISSING")
            }
            return ApplyResult(text, ops.size)
        }

        private fun uniqueInAll(key: String): Boolean =
            (base.freq[key] ?: 0) <= 1 && (ours.freq[key] ?: 0) <= 1 && (theirs.freq[key] ?: 0) <= 1 && visible(key) >= SHORT_CHARS

        private fun adaptIndent(group: Group): List<String> {
            val lines = theirs.lines(group.theirs)
            if (lines.isEmpty()) return lines
            val count = group.base.size
            if (count == group.ours.size && count == group.theirs.size) {
                val start = theirs.pos[group.theirs.start]
                val out = lines.toMutableList()
                for (i in 0 until count) {
                    val before = indent(base.lines[base.pos[group.base.start + i]])
                    val now = indent(ours.lines[ours.pos[group.ours.start + i]])
                    val row = theirs.pos[group.theirs.start + i] - start
                    val incoming = out[row]
                    if (before != now && indent(incoming) == before) out[row] = now + incoming.substring(before.length)
                }
                return out
            }
            fun added(bs: Int, os: Int): String? {
                val key = base.keys.getOrNull(bs) ?: return null
                if (key != ours.keys.getOrNull(os)) return null
                val current = indent(ours.lines[ours.pos[os]])
                return current.takeIf { it.isNotEmpty() && it != indent(base.lines[base.pos[bs]]) }
            }
            val added = added(group.base.start - 1, group.ours.start - 1) ?: added(group.base.end, group.ours.end)
                ?: return lines
            return lines.map { if (it.isNotEmpty() && !it.first().isWhitespace()) added + it else it }
        }

        private fun buildEdits(ops: List<Operation>, tight: Boolean): List<Edit> {
            val ordered = ops.sortedWith(compareBy({ it.span.start }, { !it.span.empty }, { it.index }))
            return buildList {
                var i = 0
                while (i < ordered.size) {
                    val start = ordered[i].span.start
                    var end = ordered[i].span.end
                    var previous: Operation? = null
                    val merged = ArrayList<String>()
                    while (i < ordered.size && ordered[i].span.start <= end) {
                        val current = ordered[i++]
                        end = maxOf(end, current.span.end)
                        if (current.lines.isEmpty()) continue
                        if (previous != null) {
                            if (!previous.span.empty && !current.span.empty && previous.span.end == current.span.start) {
                                merged += ours.lines.subList(ours.pos[previous.span.end - 1] + 1, ours.pos[current.span.start])
                            } else if (!tight) {
                                merged += ""
                            }
                        }
                        merged += current.lines
                        previous = current
                    }
                    add(runEdit(Span(start, end), merged, tight))
                }
            }
        }

        private fun runEdit(span: Span, lines: List<String>, tight: Boolean): Edit {
            if (ours.keys.isEmpty()) return Edit(0, ours.lines.size, lines)
            if (span.empty) {
                val at = ours.seam(span.start)
                val insertion = if (tight) lines else buildList {
                    if (span.start > 0) add("")
                    addAll(lines)
                    if (span.start == 0 || ours.pos.getOrNull(span.start) == at) add("")
                }
                return Edit(at, at, insertion)
            }
            var from = ours.pos[span.start]
            var to = ours.pos[span.end - 1] + 1
            if (span.start == 0 && span.end == ours.keys.size) {
                val replacement = if (lines.isEmpty()) listOf("") else lines + ours.lines.subList(to, ours.lines.size)
                return Edit(0, ours.lines.size, replacement)
            }
            if (lines.isEmpty()) {
                if (span.end < ours.keys.size && to < ours.pos[span.end]) to++
                else if (span.start > 0 && from > ours.pos[span.start - 1] + 1) from--
            }
            return Edit(from, to, lines)
        }
    }

    private data class Operation(val span: Span, val index: Int, val lines: List<String>)

    internal data class Edit(val from: Int, val to: Int, val lines: List<String>)

    private fun withoutShared(lines: List<String>, shared: Set<String>, tight: Boolean): List<String> {
        if (shared.isEmpty()) return lines
        return buildList {
            var previous = -1
            var skipped = false
            for ((row, line) in lines.withIndex()) {
                val key = BookLocks.key(line)
                if (key.isEmpty()) continue
                if (key in shared) {
                    skipped = true
                    continue
                }
                if (previous >= 0) {
                    if (!skipped) addAll(lines.subList(previous + 1, row))
                    else if (!tight) add("")
                }
                add(line)
                previous = row
                skipped = false
            }
        }
    }

    private fun indent(line: String) = line.takeWhile { it.isWhitespace() }

    private fun visible(key: String) = key.count { !it.isWhitespace() }

    private fun failed(reason: String) = ApplyResult(null, 0, reason)
}
