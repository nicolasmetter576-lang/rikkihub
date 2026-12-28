package me.rerere.rikkihub.data.distill

import kotlinx.serialization.Serializable
import kotlin.uuid.Uuid

/** 一次炼制请求的完整内容，开炉时冻结。 */
@Serializable
internal data class DistillFurnaceRequest(
    val system: String,
    val user: String,
    /** 标记里的用词，按本炉材料避让后选定。 */
    val word: String,
    val markers: List<Marker>,
    /** `blockId` 存的是类块 id，与稿子里的 block 无关。 */
    val expected: List<DistillExpectedBlock>,
) {
    @Serializable
    data class Marker(val number: Int, val targetId: String?, val text: String)
}

/** 一次返回的核对结果，锁定处已经还原。 */
internal data class DistillFurnaceReading(
    val blocks: List<Block>,
    val missingTargetIds: List<String>,
    val unassignedText: String,
) {
    data class Block(val targetId: String, val text: String, val issues: List<DistillFurnaceLockIssue>) {
        val usable: Boolean get() = issues.all { it.problem == DistillFurnaceLockProblem.MOVED }
    }
}

/** 跨炼法共享的锁文占位标记协议，调用方须持久化选定的 word，禁止从已拼出的标记字符串反向拆词。 */
internal object DistillLockMarkers {
    fun marker(word: String, number: Int): String = "⟦$word$number⟧"

    fun looseMarker(word: String): Regex =
        Regex("""[⟦\[［【〔\{｛「<＜]{1,2}\s*${Regex.escape(word)}\s*[-—_#：:]?\s*([0-9０-９]{1,4})\s*[⟧\]］】〕\}｝」>＞]{1,2}""")

    fun exactMarker(word: String): Regex =
        Regex("""⟦${Regex.escape(word)}([0-9]{1,4})⟧""")

    /** 全角数字也按数值读取。 */
    fun number(match: MatchResult): Int =
        match.groupValues[1].fold(0) { value, digit -> value * 10 + Character.digit(digit, 10) }

    /** 材料、锁文和要求里已经出现过的写法都要避开，否则分不清哪个是标记。 */
    fun chooseWord(texts: List<String>): String {
        val words = sequenceOf("锁定", "定文", "留文", "存文") + generateSequence(2) { it + 1 }.map { "锁定$it" }
        return words.first { word ->
            val pattern = looseMarker(word)
            texts.none(pattern::containsMatchIn)
        }
    }
}

/** 炼丹炉的计算部分，不读数据库、不发请求。 */
internal object DistillFurnaceEngine {
    const val MIN_WEIGHT = 1
    const val MAX_WEIGHT = 100

    /** 模型漏写标记却逐字照写了原字时，短于这个长度不足以认定是同一处。 */
    private const val MIN_VERBATIM_LOCK_CHARS = 10

    data class WholeLock(val id: String, val text: String, val itemId: String?)

    data class Member(val item: DistillFurnaceItem, val parts: List<DistillFurnacePart>)

    data class TargetPlan(
        val target: DistillFurnaceTarget,
        val action: DistillFurnaceAction,
        val members: List<Member>,
        /** LOCKED 时为采用的锁文，CONFLICT 时为待选的锁文。 */
        val locks: List<WholeLock>,
        val shares: List<DistillFurnaceShare>,
    ) {
        fun preview() = DistillFurnaceTargetPreview(
            targetId = target.id,
            title = target.title,
            action = action,
            shares = shares,
            conflictLockIds = if (action == DistillFurnaceAction.CONFLICT) locks.map { it.id } else emptyList(),
        )
    }

    data class Plan(
        val recipe: DistillFurnaceRecipe,
        val targets: List<TargetPlan>,
        val unassignedMembers: List<Member>,
        val unassignedShares: List<DistillFurnaceShare>,
        val groups: List<List<TargetPlan>>,
        val requestCount: Int,
        val notices: List<DistillFurnaceNotice>,
        val blockingCode: String?,
    )

    // ---- 归类 ----

    /** 给还没有归类的材料找类块，对不上的自定义块追加为新类块。 */
    fun classify(
        items: List<DistillFurnaceItem>,
        targets: List<DistillFurnaceTarget>,
    ): Pair<List<DistillFurnaceItem>, List<DistillFurnaceTarget>> {
        val known = targets.toMutableList()
        val classified = items.map { item ->
            item.copy(parts = item.parts.map { part ->
                if (part.targetId != null) return@map part
                val title = part.title.trim()
                if (part.key == null && title.isEmpty()) return@map part
                val target = findTarget(known, part.key, title)
                    ?: DistillFurnaceTarget(
                        key = part.key,
                        title = title.ifEmpty { part.key?.let(DistillBlockKey::defaultTitle).orEmpty() },
                    ).also(known::add)
                part.copy(targetId = target.id)
            })
        }
        return classified to known
    }

    fun findTarget(targets: List<DistillFurnaceTarget>, key: String?, title: String): DistillFurnaceTarget? =
        if (key != null) targets.firstOrNull { it.key == key }
        else targets.firstOrNull { it.key == null && it.title.trim() == title.trim() }

    fun targetsOf(template: DistillTemplate): List<DistillFurnaceTarget> = template.enabledBlocks().map { block ->
        DistillFurnaceTarget(key = block.key, title = block.title, formatOverride = block.formatOverride)
    }

    /** 换模板时沿用对得上的类块 id，份数因此不丢。仍有材料或成品锁的旧类块接在后面。 */
    fun retarget(recipe: DistillFurnaceRecipe, template: DistillTemplate): DistillFurnaceRecipe {
        val remaining = recipe.targets.toMutableList()
        val next = targetsOf(template).map { target ->
            val previous = findTarget(remaining, target.key, target.title) ?: return@map target
            remaining.remove(previous)
            previous.copy(title = target.title, formatOverride = target.formatOverride)
        }
        val used = recipe.items.flatMap { it.parts }.mapNotNullTo(HashSet()) { it.targetId }
        recipe.outputLocks.mapTo(used) { it.targetId }
        return recipe.copy(targets = next + remaining.filter { it.id in used })
    }

    // ---- 规整 ----

    fun normalize(recipe: DistillFurnaceRecipe): DistillFurnaceRecipe {
        val targets = recipe.targets.distinctBy { it.id }
        val targetIds = targets.mapTo(HashSet()) { it.id }
        val usedIds = HashSet<String>()
        fun unique(id: String): String =
            id.takeIf { it.isNotBlank() && usedIds.add(it) } ?: Uuid.random().toString().also(usedIds::add)

        val items = recipe.items.map { item ->
            item.copy(
                id = unique(item.id),
                follow = item.follow && item.origin != null && canFollow(item.kind),
                overallWeight = item.overallWeight.coerceIn(MIN_WEIGHT, MAX_WEIGHT),
                blockWeights = item.blockWeights
                    .filterKeys { it.isEmpty() || it in targetIds }
                    .mapValues { it.value.coerceIn(MIN_WEIGHT, MAX_WEIGHT) },
                parts = item.parts.map { part ->
                    val targetId = part.targetId?.takeIf { it in targetIds }
                    // 选段和未归类文字没有整块可言，锁定全文等同于锁定整段区间。
                    val wholeAsRange = part.lockWhole && (item.kind == DistillFurnaceItemKind.EXCERPT || targetId == null)
                    val locks = if (wholeAsRange) {
                        listOf(DistillFurnaceLock(start = 0, end = part.text.length))
                    } else part.locks
                    part.copy(
                        id = unique(part.id),
                        targetId = targetId,
                        lockWhole = part.lockWhole && !wholeAsRange,
                        locks = normalizeLocks(part.text, locks).map { it.copy(id = unique(it.id)) },
                    )
                },
            )
        }
        val outputLocks = recipe.outputLocks
            .filter { it.targetId in targetIds && it.text.isNotBlank() }
            .map { it.copy(id = unique(it.id)) }
        val normalized = recipe.copy(items = items, targets = targets, outputLocks = outputLocks)
        return normalized.copy(targets = targets.map { target ->
            if (target.keepLockId == null || wholeLocks(normalized, target.id).any { it.id == target.keepLockId }) target
            else target.copy(keepLockId = null)
        })
    }

    fun canFollow(kind: DistillFurnaceItemKind): Boolean =
        kind == DistillFurnaceItemKind.STYLE || kind == DistillFurnaceItemKind.BLOCK

    private fun normalizeLocks(text: String, locks: List<DistillFurnaceLock>): List<DistillFurnaceLock> {
        val merged = ArrayList<DistillFurnaceLock>(locks.size)
        val snapped = locks.map { lock ->
            lock.copy(
                start = DistillEditing.snapSurrogateOffset(text, minOf(lock.start, lock.end)),
                end = DistillEditing.snapSurrogateOffset(text, maxOf(lock.start, lock.end), biasForward = true),
            )
        }.filter { it.start < it.end }.sortedBy { it.start }
        for (lock in snapped) {
            val last = merged.lastOrNull()
            if (last != null && lock.start <= last.end) {
                merged[merged.lastIndex] = last.copy(end = maxOf(last.end, lock.end))
            } else {
                merged.add(lock)
            }
        }
        return merged.map { it.copy(text = text.substring(it.start, it.end)) }
    }

    /** 新定稿里逐字恰好出现一次才移动锁定处，否则返回找不到的锁定编号。 */
    fun relocate(part: DistillFurnacePart, text: String): Pair<DistillFurnacePart?, List<String>> {
        if (part.lockWhole) return part.copy(text = text, locks = emptyList()) to emptyList()
        val starts = part.locks.associate { it.id to singleOccurrence(text, it.text) }
        val lost = starts.filterValues { it == null }.keys.toList()
        if (lost.isNotEmpty()) return null to lost
        val locks = part.locks.map { lock ->
            val start = starts.getValue(lock.id)!!
            lock.copy(start = start, end = start + lock.text.length)
        }
        return part.copy(text = text, locks = normalizeLocks(text, locks)) to emptyList()
    }

    private fun singleOccurrence(text: String, needle: String): Int? {
        if (needle.isEmpty()) return null
        val first = text.indexOf(needle)
        return first.takeIf { it >= 0 && text.indexOf(needle, it + 1) < 0 }
    }

    // ---- 计份与动作 ----

    /** 合计 100，余数按小数部分从大到小补，同大按投料顺序。 */
    fun percents(weights: List<Int>): List<Int> {
        val total = weights.sumOf { it.toLong() }
        if (total <= 0L) return weights.map { 0 }
        val result = weights.map { (it * 100L / total).toInt() }.toMutableList()
        weights.indices.sortedByDescending { weights[it] * 100L % total }
            .take(100 - result.sum())
            .forEach { result[it] += 1 }
        return result
    }

    fun wholeLocks(recipe: DistillFurnaceRecipe, targetId: String): List<WholeLock> =
        recipe.items.flatMap { item ->
            item.parts.filter { it.targetId == targetId && it.lockWhole && it.text.isNotBlank() }
                .map { WholeLock(it.id, it.text, item.id) }
        } + recipe.outputLocks.filter { it.targetId == targetId }.map { WholeLock(it.id, it.text, null) }

    fun plan(recipe: DistillFurnaceRecipe): Plan {
        val filled = recipe.items.filter { item -> item.parts.any { it.text.isNotBlank() } }
        val unassigned = members(filled, null)
        val onlyUnassigned = unassigned.isNotEmpty() &&
            filled.all { item -> item.parts.all { it.targetId == null || it.text.isBlank() } }
        val drafts = recipe.targets.mapNotNull { target ->
            val members = members(filled, target.id)
            val locks = wholeLocks(recipe, target.id)
            val enabled = target.enabled ?: (members.isNotEmpty() || locks.isNotEmpty() || onlyUnassigned)
            if (!enabled) return@mapNotNull null
            val chosen = when {
                target.keepAllLocks -> locks
                target.keepLockId != null -> locks.filter { it.id == target.keepLockId }
                else -> locks
            }
            val action = when {
                chosen.size > 1 && !target.keepAllLocks -> DistillFurnaceAction.CONFLICT
                chosen.isNotEmpty() -> DistillFurnaceAction.LOCKED
                recipe.method == DistillFurnaceMethod.TOGETHER -> DistillFurnaceAction.GENERATE
                members.isEmpty() -> DistillFurnaceAction.EMPTY
                canReuse(recipe, members) -> DistillFurnaceAction.REUSE
                else -> DistillFurnaceAction.GENERATE
            }
            TargetPlan(target, action, members, chosen, emptyList())
        }
        val generated = drafts.count { it.action == DistillFurnaceAction.GENERATE }
        val together = recipe.method == DistillFurnaceMethod.TOGETHER
        val sendsReference = together && generated > 0
        val targets = drafts.map { it.copy(shares = shares(recipe, filled, it, sendsReference)) }
        return Plan(
            recipe = recipe,
            targets = targets,
            unassignedMembers = unassigned,
            unassignedShares = percentsOf(recipe, filled, unassigned, "").mapIndexed { index, percent ->
                share(
                    unassigned[index], percent,
                    if (sendsReference) DistillFurnaceRole.ACTIVE else DistillFurnaceRole.UNUSED,
                )
            },
            groups = groups(targets, together),
            requestCount = if (together) minOf(generated, 1) else generated,
            notices = targets.flatMap(::inactiveLocks),
            blockingCode = when {
                filled.isEmpty() -> "furnace_empty"
                !together && unassigned.isNotEmpty() -> "unassigned_materials"
                targets.none { it.action != DistillFurnaceAction.EMPTY } -> DistillErrorCodes.NO_TARGET_BLOCKS
                else -> null
            },
        )
    }

    private fun members(items: List<DistillFurnaceItem>, targetId: String?): List<Member> = items.mapNotNull { item ->
        item.parts.filter { it.targetId == targetId && it.text.isNotBlank() }
            .takeIf { it.isNotEmpty() }?.let { Member(item, it) }
    }

    private fun canReuse(recipe: DistillFurnaceRecipe, members: List<Member>): Boolean {
        val only = members.singleOrNull()?.item ?: return false
        return only.kind != DistillFurnaceItemKind.EXCERPT && only.requirement.isBlank() && recipe.requirement.isBlank()
    }

    private fun percentsOf(
        recipe: DistillFurnaceRecipe,
        filled: List<DistillFurnaceItem>,
        members: List<Member>,
        targetId: String,
    ): List<Int> = when {
        recipe.weightMode == DistillFurnaceWeightMode.PER_BLOCK ->
            percents(members.map { it.item.blockWeights[targetId] ?: MIN_WEIGHT })
        recipe.method == DistillFurnaceMethod.TOGETHER -> {
            val overall = filled.map { it.id }.zip(percents(filled.map { it.overallWeight })).toMap()
            members.map { overall.getValue(it.item.id) }
        }
        else -> percents(members.map { it.item.overallWeight })
    }

    private fun shares(
        recipe: DistillFurnaceRecipe,
        filled: List<DistillFurnaceItem>,
        plan: TargetPlan,
        sendsReference: Boolean,
    ): List<DistillFurnaceShare> {
        val percents = percentsOf(recipe, filled, plan.members, plan.target.id)
        val lockOwners = plan.locks.mapNotNullTo(HashSet()) { it.itemId }
        return plan.members.mapIndexed { index, member ->
            val role = when (plan.action) {
                DistillFurnaceAction.GENERATE, DistillFurnaceAction.REUSE, DistillFurnaceAction.EMPTY ->
                    DistillFurnaceRole.ACTIVE
                DistillFurnaceAction.LOCKED -> when {
                    member.item.id in lockOwners -> DistillFurnaceRole.ACTIVE
                    sendsReference -> DistillFurnaceRole.REFERENCE
                    else -> DistillFurnaceRole.UNUSED
                }
                DistillFurnaceAction.CONFLICT ->
                    if (member.item.id in lockOwners) DistillFurnaceRole.ACTIVE else DistillFurnaceRole.UNUSED
            }
            share(member, percents[index], role)
        }
    }

    private fun share(member: Member, percent: Int, role: DistillFurnaceRole) =
        DistillFurnaceShare(member.item.id, percent.takeIf { role != DistillFurnaceRole.UNUSED }, role)

    private fun inactiveLocks(plan: TargetPlan): List<DistillFurnaceNotice> {
        if (plan.action != DistillFurnaceAction.LOCKED && plan.action != DistillFurnaceAction.CONFLICT) return emptyList()
        return plan.members.flatMap { member ->
            member.parts.filterNot { it.lockWhole }.flatMap { it.locks }
                .map { DistillFurnaceNotice(member.item.id, DistillFurnaceNoticeKind.LOCKS_INACTIVE, it.id) }
        }
    }

    private fun groups(targets: List<TargetPlan>, together: Boolean): List<List<TargetPlan>> {
        val generated = targets.filter { it.action == DistillFurnaceAction.GENERATE }
        return targets.mapNotNull { plan ->
            when {
                plan.action == DistillFurnaceAction.EMPTY -> null
                plan.action != DistillFurnaceAction.GENERATE || !together -> listOf(plan)
                plan === generated.first() -> generated
                else -> null
            }
        }
    }

    /** 同一份材料归入同一类块的几段以空行相连。 */
    fun joinedText(member: Member): String = member.parts.joinToString("\n\n") { it.text }

    // ---- 标记 ----

    /** 材料、锁文和要求里已经出现过的写法都要避开，否则分不清哪个是标记。 */
    fun chooseWord(recipe: DistillFurnaceRecipe): String {
        val texts = buildList<String> {
            add(recipe.requirement)
            recipe.targets.mapTo(this) { it.title }
            recipe.outputLocks.mapTo(this) { it.text }
            recipe.items.forEach { item ->
                add(item.requirement)
                item.parts.mapTo(this) { it.text }
            }
        }
        return DistillLockMarkers.chooseWord(texts)
    }

    // ---- 请求 ----

    fun request(plan: Plan, group: List<TargetPlan>, word: String): DistillFurnaceRequest {
        val recipe = plan.recipe
        val together = recipe.method == DistillFurnaceMethod.TOGETHER
        val sections = if (together) {
            plan.targets.filter { it.action == DistillFurnaceAction.GENERATE || it.action == DistillFurnaceAction.LOCKED }
        } else group
        val unassigned = if (together) plan.unassignedMembers else emptyList()
        val used = (sections.flatMap { it.members } + unassigned).mapTo(HashSet()) { it.item.id }
        val participants = recipe.items.filter { it.id in used }
        val numbers = participants.withIndex().associate { (index, item) -> item.id to index + 1 }
        val markers = ArrayList<DistillFurnaceRequest.Marker>()
        val expected = group.mapIndexed { index, target ->
            DistillExpectedBlock(target.target.id, target.target.key, target.target.title, index + 1)
        }

        fun material(member: Member, percent: Int?, text: String): String = buildString {
            append("材料 ").append(numbers.getValue(member.item.id))
            if (percent != null) append("（参考程度 ").append(percent).append("%）")
            append('\n').append(text)
        }

        fun marked(member: Member, targetId: String?): String = member.parts.joinToString("\n\n") { part ->
            mark(part, targetId, word, markers)
        }

        val user = buildList<String> {
            if (recipe.requirement.isNotBlank()) add("本炉要求\n${recipe.requirement}")
            participants.filter { it.requirement.isNotBlank() }.forEach {
                add("材料 ${numbers.getValue(it.id)} 的要求\n${it.requirement}")
            }
            for (section in sections) {
                val percents = section.shares.associate { it.itemId to it.percent }
                val locked = section.action == DistillFurnaceAction.LOCKED
                val keptIds = section.locks.mapTo(HashSet()) { it.id }
                val materials = section.members.mapNotNull { member ->
                    if (!locked) return@mapNotNull material(member, percents[member.item.id], marked(member, section.target.id))
                    val reference = member.parts.filterNot { it.id in keptIds }
                    if (reference.isEmpty()) null
                    else material(member, percents[member.item.id], joinedText(member.copy(parts = reference)))
                }
                when {
                    locked -> add(
                        (listOf("【${section.target.title}】（已确定）\n" + section.locks.joinToString("\n\n") { it.text }) + materials)
                            .joinToString("\n\n"),
                    )
                    materials.isNotEmpty() -> add("【${section.target.title}】\n" + materials.joinToString("\n\n"))
                }
            }
            if (unassigned.isNotEmpty()) {
                val percents = plan.unassignedShares.associate { it.itemId to it.percent }
                add("【未归类】\n" + unassigned.joinToString("\n\n") { member ->
                    material(member, percents[member.item.id], marked(member, null))
                })
            }
            if (markers.isNotEmpty()) {
                add("标记对应的文字\n" + markers.joinToString("\n\n") { "${DistillLockMarkers.marker(word, it.number)}\n${it.text}" })
            }
        }.joinToString("\n\n")

        return DistillFurnaceRequest(
            system = systemPrompt(
                recipe, group, word, hasMarkers = markers.isNotEmpty(),
                hasLocked = sections.any { it.action == DistillFurnaceAction.LOCKED },
            ),
            user = user,
            word = word,
            markers = markers,
            expected = expected,
        )
    }

    private fun mark(
        part: DistillFurnacePart,
        targetId: String?,
        word: String,
        markers: MutableList<DistillFurnaceRequest.Marker>,
    ): String = buildString {
        var cursor = 0
        for (lock in part.locks) {
            val entry = DistillFurnaceRequest.Marker(markers.size + 1, targetId, lock.text)
            markers.add(entry)
            append(part.text, cursor, lock.start).append(DistillLockMarkers.marker(word, entry.number))
            cursor = lock.end
        }
        append(part.text, cursor, part.text.length)
    }

    private fun systemPrompt(
        recipe: DistillFurnaceRecipe,
        group: List<TargetPlan>,
        word: String,
        hasMarkers: Boolean,
        hasLocked: Boolean,
    ): String {
        val notes = DistillPrompt.buildGlobalStyleNotes(recipe.outputFormat) + group.mapNotNull { plan ->
            val resolved = recipe.outputFormat.resolveForBlock(plan.target.formatOverride)
            DistillPrompt.buildBlockWritingStyleNote(resolved, recipe.outputFormat)?.let { "【${plan.target.title}】\n$it" }
        }
        return buildList<String> {
            if (recipe.method == DistillFurnaceMethod.TOGETHER) {
                add("下面是几份小说文风提示词，来自不同的作品或作者。请把它们融合成一份新的文风提示词，读起来出自同一位作者。")
            } else {
                val title = group.single().target.title
                add("下面是几份小说文风提示词中关于「$title」的部分，来自不同的作品或作者。请把它们融合成一段新的「$title」。")
            }
            add("每份材料标有参考程度，数值越大，成品越接近那一份的写法。材料附有要求时，按要求保留或舍弃。几种写法互相冲突时，以参考程度高的为准，写成一种明确的做法，不要并列两种说法。")
            if (hasMarkers) {
                add("形如 ${DistillLockMarkers.marker(word, 1)} 的位置是已经确定的文字，请原样保留标记，让前后文字与它衔接。")
            }
            val scope = "只写材料中已有的写法和它们融合后的结果。不要提及材料的来源与参考程度，也不要说明使用场合。"
            val order = group.withIndex().joinToString("", prefix = "按下列类块与顺序输出：") { (index, plan) ->
                "\n## ${index + 1}. ${plan.target.title}"
            }
            if (!hasLocked && notes.isEmpty()) {
                add(scope + order)
            } else {
                add(scope)
                if (hasLocked) add("标有“已确定”的类块不用输出，其余类块与它们保持协调。")
                addAll(notes)
                add(order)
            }
        }.joinToString("\n\n")
    }

    // ---- 收回 ----

    fun read(request: DistillFurnaceRequest, raw: String): DistillFurnaceReading {
        // 先统一写法再切类块，否则独占一行的【锁定1】会被当成标题。
        val canonical = DistillLockMarkers.looseMarker(request.word).replace(raw) { match ->
            DistillLockMarkers.marker(request.word, DistillLockMarkers.number(match))
        }
        val parsed = DistillPrompt.parseResultForExpectedBlocks(canonical, request.expected)
        val texts = parsed.matched.associate { it.blockId to it.content }
        val pattern = DistillLockMarkers.exactMarker(request.word)
        val found = texts.mapValues { (_, text) -> pattern.findAll(text).map(DistillLockMarkers::number).toList() }
        val counts = found.values.flatten().groupingBy { it }.eachCount()
        val byNumber = request.markers.associateBy { it.number }
        val issues = texts.keys.associateWith { mutableListOf<DistillFurnaceLockIssue>() }

        fun report(targetIds: Collection<String>, number: Int, problem: DistillFurnaceLockProblem, text: String) {
            val issue = DistillFurnaceLockIssue(DistillLockMarkers.marker(request.word, number), problem, text)
            targetIds.forEach { issues[it]?.add(issue) }
        }

        for (entry in request.markers) {
            val holders = found.filterValues { entry.number in it }.keys
            when (counts[entry.number] ?: 0) {
                0 -> {
                    val owners = if (entry.targetId == null) texts.keys else setOf(entry.targetId)
                    if (!wroteVerbatim(entry, owners.mapNotNull { texts[it] })) {
                        report(owners, entry.number, DistillFurnaceLockProblem.MISSING, entry.text)
                    }
                }
                1 -> if (entry.targetId != null && entry.targetId !in holders) {
                    report(holders, entry.number, DistillFurnaceLockProblem.MOVED, entry.text)
                }
                else -> report(
                    holders + setOfNotNull(entry.targetId),
                    entry.number, DistillFurnaceLockProblem.REPEATED, entry.text,
                )
            }
        }
        for (unknown in counts.keys - byNumber.keys) {
            report(found.filterValues { unknown in it }.keys, unknown, DistillFurnaceLockProblem.UNKNOWN, "")
        }

        return DistillFurnaceReading(
            blocks = texts.map { (targetId, text) ->
                // 只替换这一遍，换回的锁文里即使含有相同写法也不再处理。
                val restored = pattern.replace(text) { match ->
                    val value = DistillLockMarkers.number(match)
                    byNumber[value]?.text?.takeIf { counts[value] == 1 } ?: match.value
                }
                DistillFurnaceReading.Block(targetId, restored, issues.getValue(targetId))
            },
            missingTargetIds = parsed.missingBlockIds,
            unassignedText = if (texts.isEmpty()) canonical.trim()
            else parsed.unassigned.joinToString("\n\n") { it.rawText.trim() },
        )
    }

    private fun wroteVerbatim(entry: DistillFurnaceRequest.Marker, texts: List<String>): Boolean =
        entry.text.length >= MIN_VERBATIM_LOCK_CHARS &&
            texts.singleOrNull { entry.text in it }?.let { singleOccurrence(it, entry.text) } != null

    // ---- 状态 ----

    fun runStatus(groups: List<DistillFurnaceGroup>): DistillFurnaceRunStatus = when {
        groups.any { it.status.isActive } -> DistillFurnaceRunStatus.RUNNING
        groups.any { it.status == DistillFurnaceGroupStatus.UNCONFIRMED } -> DistillFurnaceRunStatus.NEEDS_VERIFICATION
        groups.all { it.status == DistillFurnaceGroupStatus.DONE } -> DistillFurnaceRunStatus.COMPLETED
        groups.any { group -> group.status == DistillFurnaceGroupStatus.CONFLICT || group.outputs.any { it.applied } } ->
            DistillFurnaceRunStatus.PARTIAL
        groups.any { it.status == DistillFurnaceGroupStatus.STOPPED } -> DistillFurnaceRunStatus.STOPPED
        else -> DistillFurnaceRunStatus.FAILED
    }
}
