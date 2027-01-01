package me.rerere.highlight.core

import java.util.regex.Matcher
import java.util.regex.Pattern

internal enum class MatchType { BEGIN, END, ILLEGAL }

/** Metadata registered alongside a terminator regex, mirroring the `opts` object upstream. */
internal class RuleInfo(
    val rule: Mode?,
    val type: MatchType,
) {
    var position: Int = 0

    fun copy(): RuleInfo = RuleInfo(rule, type)
}

/** The result of a terminator scan: a regex match enriched with the rule that produced it. */
internal class MultiMatch(
    override val index: Int,
    override val input: String,
    private val matchedText: String,
    private val subGroups: Array<String?>?,
    val rule: Mode?,
    val type: MatchType,
    val position: Int,
) : MatchData {
    override fun get(group: Int): String? = when {
        group == 0 -> matchedText
        subGroups != null && group in 1..subGroups.size -> subGroups[group - 1]
        else -> null
    }

    /** Number of capture groups still addressable through [get], excluding the full match. */
    val groupCount: Int get() = subGroups?.size ?: 0
}

/** Per-frame mutable scanning state externalized from [ResumableMultiRegex]. */
internal class ScanCursor(
    var lastIndex: Int = 0,
    var regexIndex: Int = 0,
) {
    fun considerAll() {
        regexIndex = 0
    }
}

/**
 * Per-scan pool of reusable [Matcher]s bound to one immutable [input] string.
 *
 * Kept on a single highlighting run so scanning reuses matchers without cross-thread contention.
 */
internal class ScanMatcherCache(val input: String) {
    private val matchers = HashMap<Pattern, Matcher>()

    fun matcherFor(pattern: Pattern, target: String): Matcher {
        if (target !== input) return pattern.matcher(target)
        return matchers.getOrPut(pattern) { pattern.matcher(input) }
    }
}

/**
 * Stores multiple regular expressions and searches for all of them simultaneously, returning the
 * first match. Mirrors `MultiRegex` in `highlight.js`.
 *
 * Every expression is wrapped in its own capture group and joined with `|`; whichever group carries
 * content identifies the rule that matched.
 */
private class MultiRegex(
    private val caseInsensitive: Boolean,
    private val unicodeRegex: Boolean,
) {
    private class Compiled(
        val pattern: Pattern,
        val ruleGroupStarts: IntArray,
        val ruleGroupCounts: IntArray,
        val ruleInfos: Array<RuleInfo>,
    )

    private val pendingRules = mutableListOf<Triple<Int, Int, RuleInfo>>()
    private val pendingRegexes = mutableListOf<String>()
    private var matchAt = 1
    private var position = 0
    private var compiled: Compiled? = null

    fun addRule(re: String, info: RuleInfo) {
        info.position = position++
        val innerGroups = countMatchGroups(re)
        pendingRules += Triple(matchAt, innerGroups, info)
        pendingRegexes += re
        matchAt += innerGroups + 1
    }

    fun compile() {
        if (pendingRegexes.isEmpty()) return
        val pattern = compilePattern(
            source = rewriteBackreferences(pendingRegexes, joinWith = "|"),
            caseInsensitive = caseInsensitive,
            unicode = unicodeRegex,
        )
        val count = pendingRules.size
        compiled = Compiled(
            pattern = pattern,
            ruleGroupStarts = IntArray(count) { pendingRules[it].first },
            ruleGroupCounts = IntArray(count) { pendingRules[it].second },
            ruleInfos = Array(count) { pendingRules[it].third },
        )
        pendingRules.clear()
        pendingRegexes.clear()
    }

    fun exec(input: String, startIndex: Int, matcherCache: ScanMatcherCache? = null): MultiMatch? {
        val state = compiled ?: return null
        if (startIndex > input.length) return null

        val matcher = matcherCache?.matcherFor(state.pattern, input) ?: state.pattern.matcher(input)
        if (!matcher.find(startIndex)) return null

        // Check only each rule's outer wrapper group using start() to avoid allocating strings for non-matches.
        val starts = state.ruleGroupStarts
        var matchedSlot = -1
        for (i in starts.indices) {
            if (matcher.start(starts[i]) != -1) {
                matchedSlot = i
                break
            }
        }
        if (matchedSlot < 0) return null

        val startGroup = starts[matchedSlot]
        val innerCount = state.ruleGroupCounts[matchedSlot]
            .coerceAtMost((matcher.groupCount() - startGroup).coerceAtLeast(0))
        val info = state.ruleInfos[matchedSlot]
        val matchedText = matcher.group(startGroup) ?: return null
        val subGroups = if (innerCount == 0) {
            null
        } else {
            Array(innerCount) { offset -> matcher.group(startGroup + 1 + offset) }
        }

        return MultiMatch(
            index = matcher.start(),
            input = input,
            matchedText = matchedText,
            subGroups = subGroups,
            rule = info.rule,
            type = info.type,
            position = info.position,
        )
    }
}

/**
 * Creates [MultiRegex] instances on demand so that scanning can resume at the same position while
 * skipping the rules that were already tried. Mirrors `ResumableMultiRegex` in `highlight.js`.
 *
 * Unlike upstream, every generated matcher receives its own copy of the rule metadata: upstream
 * shares one metadata object across matchers, so building a second matcher renumbers the positions
 * the first one still refers to.
 */
internal class ResumableMultiRegex(
    private val caseInsensitive: Boolean,
    private val unicodeRegex: Boolean,
) {
    private val rules = mutableListOf<Pair<String, RuleInfo>>()
    private val multiRegexes = HashMap<Int, MultiRegex>()
    @Volatile
    private var fullMatcher: MultiRegex? = null
    private var count = 0

    fun addRule(re: String, info: RuleInfo) {
        rules += re to info
        if (info.type == MatchType.BEGIN) count++
    }

    private fun getMatcher(index: Int): MultiRegex {
        if (index == 0) fullMatcher?.let { return it }
        return synchronized(multiRegexes) {
            multiRegexes.getOrPut(index) {
                MultiRegex(caseInsensitive, unicodeRegex).apply {
                    rules.drop(index).forEach { (re, info) -> addRule(re, info.copy()) }
                    compile()
                }
            }.also { if (index == 0) fullMatcher = it }
        }
    }

    fun exec(
        input: String,
        cursor: ScanCursor,
        matcherCache: ScanMatcherCache? = null,
    ): MultiMatch? {
        val matcher = getMatcher(cursor.regexIndex)
        var result = matcher.exec(input, cursor.lastIndex, matcherCache)

        // There is no way to say "resume at this position but skip only the rule we just ignored";
        // resuming skips every earlier rule too. So when resuming we also run the full matcher one
        // character further along and keep whichever match comes first.
        if (cursor.regexIndex != 0 && !(result != null && result.index == cursor.lastIndex)) {
            val fullMatcher = getMatcher(0)
            result = fullMatcher.exec(input, cursor.lastIndex + 1, matcherCache)
        }

        if (result != null) {
            cursor.regexIndex += result.position + 1
            if (cursor.regexIndex == count) cursor.considerAll()
        }
        return result
    }
}
