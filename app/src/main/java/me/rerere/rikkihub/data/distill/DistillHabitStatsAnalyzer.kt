package me.rerere.rikkihub.data.distill

import java.util.Locale
import kotlin.math.roundToInt

/** One generated writing sample used for local habit statistics and cross-topic induction. */
data class DistillHabitSample(
    val promptId: String,
    val genre: String,
    val title: String,
    val sampleIndex: Int,
    val text: String,
)

/**
 * Deterministic, offline word & sentence-pattern statistics analyzer across multi-genre samples.
 *
 * Uses explicit ASCII/Unicode-safe regexes without unescaped braces so Android ICU and JVM
 * produce identical results.
 */
object DistillHabitStatsAnalyzer {
    private val PARAGRAPH_SPLIT = Regex("""\r?\n+""")
    private val SENTENCE_SPLIT = Regex("""[。！？!?]+|……+|\.{3,}""")
    private val DIALOGUE_QUOTE = Regex("“[^”\\n]+”|「[^」\\n]+」|『[^』\\n]+』|\"[^\"\\n]+\"")
    private val WHITESPACE = Regex("""\s+""")
    private val CJK_RUN = Regex("""[\u4E00-\u9FFF]+""")
    private val LATIN_WORD = Regex("""[A-Za-z][A-Za-z'-]{2,}""")
    private val PUNCTUATION_ONLY = Regex("""[\s\p{P}\p{S}]+""")

    private const val SHORT_SENTENCE_MAX_CHARS = 12
    private const val LONG_SENTENCE_MIN_CHARS = 35
    private const val MAX_REPEATED_WORDS = 16
    private const val MAX_REPEATED_PATTERNS = 10

    // Ultra-generic structural pronouns/particles excluded from repeated-word extraction;
    // classic LLM habit words (微微/淡淡/缓缓/仿佛/不禁/一丝/一抹/下意识/皱了皱眉 etc.) are kept.
    private val CJK_STOPWORDS = setOf(
        "一个", "一种", "一样", "一下", "一边", "一起", "一点", "一些", "一切",
        "我们", "你们", "他们", "她们", "它们", "自己", "大家", "别人",
        "这个", "那个", "这些", "那些", "这里", "那里", "这样", "那样", "这么", "那么",
        "什么", "怎么", "怎样", "为什么", "因为", "所以", "如果", "但是", "可是", "而且",
        "然后", "就是", "不是", "没有", "可以", "已经", "还是", "或者", "只是", "只有",
        "时候", "地方", "东西", "事情", "里面", "外面", "上面", "下面", "旁边", "面前",
        "起来", "出来", "过来", "下来", "进去", "回去", "上去", "下去", "过去",
        "看着", "说道", "问道", "笑着", "说着", "听着", "拿着", "走着", "站着", "坐着",
        "知道", "觉得", "看到", "听到", "想到", "发现", "开始", "准备", "继续",
    )

    private val CJK_EDGE_PARTICLES = setOf(
        '的', '了', '着', '过', '在', '是', '和', '与', '把', '被', '给', '向',
        '从', '对', '跟', '比', '让', '叫', '将', '得', '地', '啊', '呢', '吧',
        '吗', '哦', '呀', '嗯', '他', '她', '它', '我', '你', '这', '那',
        '来', '去', '上', '下', '里', '中', '后', '前', '时', '就', '也', '都',
        '又', '还', '才', '却', '但', '而', '并', '且', '或', '及', '已', '很',
        '太', '更', '最', '正', '刚', '先', '再', '只', '不', '没', '无', '有',
    )

    private val LATIN_STOPWORDS = setOf(
        "the", "and", "that", "this", "with", "from", "they", "them", "their",
        "there", "were", "have", "been", "into", "about", "would", "could",
        "should", "what", "when", "where", "which", "while", "after", "before",
        "over", "under", "through", "back", "just", "then", "than", "only",
        "some", "more", "very", "still", "even", "here", "like", "said",
    )

    private data class PatternSpec(
        val label: String,
        val regex: Regex,
    )

    private val PATTERN_SPECS = listOf(
        PatternSpec(
            label = "比喻/类比引导（仿佛/像是/宛如/如同）",
            regex = Regex("""仿佛|宛如|犹如|像是|好似|如同"""),
        ),
        PatternSpec(
            label = "先否后肯/转折对照（不是……而是 / 没有……只是）",
            regex = Regex("""不是[^。！？\n]{1,24}而是|没有[^。！？\n]{1,20}只是|并非[^。！？\n]{1,24}而是"""),
        ),
        PatternSpec(
            label = "弱修饰/模糊副词（微微/淡淡/缓缓/轻轻/悄然/隐约）",
            regex = Regex("""微微|淡淡|缓缓|轻轻|悄然|隐约|若隐若现|略微|些许"""),
        ),
        PatternSpec(
            label = "细微情绪量词（一丝/一抹/几分/一阵）",
            regex = Regex("""一丝|一抹|几分|一阵"""),
        ),
        PatternSpec(
            label = "习惯性生理/神态外化（皱眉/叹气/深吸一口气/喉结/指尖/目光/眼神）",
            regex = Regex("""皱了?皱?眉|叹了?一口?气|深吸了?一口气|喉结|指尖|目光|眼神|沉默了?片刻|嘴角"""),
        ),
        PatternSpec(
            label = "无意识动作过渡（不禁/不由得/下意识/忍不住）",
            regex = Regex("""不禁|不由得|下意识|忍不住|鬼使神差"""),
        ),
        PatternSpec(
            label = "顿号多项并列（同句含两处及以上顿号）",
            regex = Regex("""[^。！？\n]*、[^。！？\n]*、[^。！？\n]*"""),
        ),
        PatternSpec(
            label = "破折号补充说明（——）",
            regex = Regex("""——"""),
        ),
        PatternSpec(
            label = "省略号停顿（……）",
            regex = Regex("""……|\.{3,}"""),
        ),
        PatternSpec(
            label = "句首转折衔接（但/却/然而/不过）",
            regex = Regex("""(?:^|[。！？\n])\s*(?:但|然而|不过|可)"""),
        ),
        PatternSpec(
            label = "收尾感怀/点题词（或许/也许/命运/时间/生活/一切/心中）",
            regex = Regex("""(?:或许|也许|命运|时间|生活|世界|一切|意义|心中)[^。！？\n]{0,28}[。！？]?\s*$"""),
        ),
    )

    fun analyze(samples: List<DistillHabitSample>): DistillHabitStats {
        val usable = samples.filter { it.text.isNotBlank() }
        if (usable.isEmpty()) return DistillHabitStats()

        val sentenceStats = computeSentenceStats(usable)
        val repeatedWords = extractRepeatedWords(usable)
        val repeatedPatterns = extractRepeatedPatterns(usable)
        val summaryText = formatSummary(sentenceStats, repeatedWords, repeatedPatterns)

        return DistillHabitStats(
            sentence = sentenceStats,
            repeatedWords = repeatedWords,
            repeatedPatterns = repeatedPatterns,
            summaryText = summaryText,
        )
    }

    private fun computeSentenceStats(samples: List<DistillHabitSample>): DistillHabitSentenceStats {
        var totalChars = 0
        var totalDialogueChars = 0
        var paragraphCount = 0
        var sentenceCount = 0
        var sentenceCharSum = 0
        var shortSentences = 0
        var longSentences = 0

        for (sample in samples) {
            val cleaned = sample.text.trim()
            val nonWs = cleaned.replace(WHITESPACE, "")
            totalChars += nonWs.length

            for (match in DIALOGUE_QUOTE.findAll(cleaned)) {
                totalDialogueChars += match.value.replace(WHITESPACE, "").length
            }

            val paragraphs = cleaned.split(PARAGRAPH_SPLIT).map { it.trim() }.filter { it.isNotEmpty() }
            paragraphCount += paragraphs.size

            for (paragraph in paragraphs) {
                val parts = paragraph.split(SENTENCE_SPLIT)
                for (part in parts) {
                    val body = part.replace(PUNCTUATION_ONLY, "")
                    if (body.length < 2) continue
                    sentenceCount += 1
                    sentenceCharSum += body.length
                    if (body.length <= SHORT_SENTENCE_MAX_CHARS) shortSentences += 1
                    if (body.length >= LONG_SENTENCE_MIN_CHARS) longSentences += 1
                }
            }
        }

        val sampleCount = samples.size
        val avgSampleChars = if (sampleCount > 0) (totalChars.toDouble() / sampleCount).roundToInt() else 0
        val avgSentenceLength = if (sentenceCount > 0) round1(sentenceCharSum.toDouble() / sentenceCount) else 0.0
        val shortRatio = if (sentenceCount > 0) round3(shortSentences.toDouble() / sentenceCount) else 0.0
        val longRatio = if (sentenceCount > 0) round3(longSentences.toDouble() / sentenceCount) else 0.0
        val dialogueRatio = if (totalChars > 0) round3(totalDialogueChars.toDouble().coerceAtMost(totalChars.toDouble()) / totalChars) else 0.0
        val avgParagraphLength = if (paragraphCount > 0) round1(totalChars.toDouble() / paragraphCount) else 0.0

        return DistillHabitSentenceStats(
            sampleCount = sampleCount,
            totalChars = totalChars,
            avgSampleChars = avgSampleChars,
            sentenceCount = sentenceCount,
            avgSentenceLength = avgSentenceLength,
            shortSentenceRatio = shortRatio,
            longSentenceRatio = longRatio,
            dialogueRatio = dialogueRatio,
            paragraphCount = paragraphCount,
            avgParagraphLength = avgParagraphLength,
        )
    }

    private class WordAccumulator {
        var totalCount: Int = 0
        val sampleKeys = HashSet<String>()
        val promptIds = HashSet<String>()
    }

    private fun extractRepeatedWords(samples: List<DistillHabitSample>): List<DistillHabitStatItem> {
        val acc = HashMap<String, WordAccumulator>()
        val distinctPromptTotal = samples.mapTo(HashSet()) { it.promptId }.size
        val minPrompts = if (distinctPromptTotal >= 2) 2 else 1
        val minCount = if (samples.size >= 4) 3 else 2

        for (sample in samples) {
            val sampleKey = "${sample.promptId}#${sample.sampleIndex}"
            for (runMatch in CJK_RUN.findAll(sample.text)) {
                val run = runMatch.value
                val len = run.length
                if (len < 2) continue
                for (n in 2..4) {
                    if (len < n) break
                    for (i in 0..(len - n)) {
                        val gram = run.substring(i, i + n)
                        if (!isCandidateCjkGram(gram)) continue
                        val entry = acc.getOrPut(gram) { WordAccumulator() }
                        entry.totalCount += 1
                        entry.sampleKeys.add(sampleKey)
                        entry.promptIds.add(sample.promptId)
                    }
                }
            }

            for (wordMatch in LATIN_WORD.findAll(sample.text)) {
                val word = wordMatch.value.lowercase(Locale.ROOT)
                if (word.length < 4 || word in LATIN_STOPWORDS) continue
                val entry = acc.getOrPut(word) { WordAccumulator() }
                entry.totalCount += 1
                entry.sampleKeys.add(sampleKey)
                entry.promptIds.add(sample.promptId)
            }
        }

        val candidates = acc.entries
            .filter { (_, v) ->
                v.promptIds.size >= minPrompts &&
                    v.totalCount >= minCount &&
                    v.sampleKeys.size >= minOf(2, samples.size)
            }
            .map { (text, v) ->
                DistillHabitStatItem(
                    text = text,
                    count = v.totalCount,
                    sampleCount = v.sampleKeys.size,
                    promptCount = v.promptIds.size,
                )
            }

        // Suppress shorter sub-grams when a longer phrase explains >= 75% of their occurrences.
        val longerCandidates = candidates.filter { it.text.length >= 3 }
        val filtered = candidates.filter { item ->
            if (item.text.length >= 4) {
                true
            } else {
                longerCandidates.none { longer ->
                    longer.text.length > item.text.length &&
                        longer.text.contains(item.text) &&
                        longer.count * 4 >= item.count * 3
                }
            }
        }

        return filtered
            .sortedWith(
                compareByDescending<DistillHabitStatItem> { it.promptCount }
                    .thenByDescending { it.sampleCount }
                    .thenByDescending { it.count }
                    .thenByDescending { it.text.length }
                    .thenBy { it.text },
            )
            .take(MAX_REPEATED_WORDS)
    }

    private fun isCandidateCjkGram(gram: String): Boolean {
        if (gram in CJK_STOPWORDS) return false
        val first = gram.first()
        val last = gram.last()
        if (first in CJK_EDGE_PARTICLES || last in CJK_EDGE_PARTICLES) return false
        if (gram.length == 2 && first == last) {
            // Keep reduplicated modifiers like 微微/淡淡/缓缓/轻轻, skip generic 看看/想想/说说
            return gram !in setOf("看看", "想想", "说说", "走走", "听听", "问问", "试试")
        }
        return true
    }

    private fun extractRepeatedPatterns(samples: List<DistillHabitSample>): List<DistillHabitStatItem> {
        val minSamples = if (samples.size >= 3) 2 else 1
        val results = ArrayList<DistillHabitStatItem>()

        for (spec in PATTERN_SPECS) {
            var total = 0
            val matchedSamples = HashSet<String>()
            val matchedPrompts = HashSet<String>()
            for (sample in samples) {
                val hits = spec.regex.findAll(sample.text).count()
                if (hits > 0) {
                    total += hits
                    matchedSamples.add("${sample.promptId}#${sample.sampleIndex}")
                    matchedPrompts.add(sample.promptId)
                }
            }
            if (total >= 2 && matchedSamples.size >= minSamples) {
                results.add(
                    DistillHabitStatItem(
                        text = spec.label,
                        count = total,
                        sampleCount = matchedSamples.size,
                        promptCount = matchedPrompts.size,
                    ),
                )
            }
        }

        // Also detect consecutive short-sentence runs (2+ adjacent short sentences).
        var shortRunCount = 0
        val shortRunSamples = HashSet<String>()
        val shortRunPrompts = HashSet<String>()
        for (sample in samples) {
            var sampleHits = 0
            val sentences = sample.text.split(SENTENCE_SPLIT)
                .map { it.replace(PUNCTUATION_ONLY, "") }
                .filter { it.length >= 2 }
            var streak = 0
            for (s in sentences) {
                if (s.length <= SHORT_SENTENCE_MAX_CHARS) {
                    streak += 1
                    if (streak == 2) sampleHits += 1
                } else {
                    streak = 0
                }
            }
            if (sampleHits > 0) {
                shortRunCount += sampleHits
                shortRunSamples.add("${sample.promptId}#${sample.sampleIndex}")
                shortRunPrompts.add(sample.promptId)
            }
        }
        if (shortRunCount >= 2 && shortRunSamples.size >= minSamples) {
            results.add(
                DistillHabitStatItem(
                    text = "短句连排（连续两句及以上短句）",
                    count = shortRunCount,
                    sampleCount = shortRunSamples.size,
                    promptCount = shortRunPrompts.size,
                ),
            )
        }

        return results
            .sortedWith(
                compareByDescending<DistillHabitStatItem> { it.promptCount }
                    .thenByDescending { it.sampleCount }
                    .thenByDescending { it.count }
                    .thenBy { it.text },
            )
            .take(MAX_REPEATED_PATTERNS)
    }

    private fun formatSummary(
        sentence: DistillHabitSentenceStats,
        words: List<DistillHabitStatItem>,
        patterns: List<DistillHabitStatItem>,
    ): String {
        val lines = ArrayList<String>()
        val shortPct = (sentence.shortSentenceRatio * 100.0).roundToInt()
        val longPct = (sentence.longSentenceRatio * 100.0).roundToInt()
        val dialoguePct = (sentence.dialogueRatio * 100.0).roundToInt()
        lines.add(
            "样本 ${sentence.sampleCount} 篇，篇均约 ${sentence.avgSampleChars} 字，" +
                "平均句长 ${formatOneDecimal(sentence.avgSentenceLength)} 字" +
                "（短句占比 ${shortPct}%，长句占比 ${longPct}%），" +
                "段均约 ${formatOneDecimal(sentence.avgParagraphLength)} 字，对白占比约 ${dialoguePct}%。",
        )
        if (words.isNotEmpty()) {
            val wordList = words.joinToString("、") { item ->
                "${item.text}（${item.count}次/${item.promptCount}题）"
            }
            lines.add("跨题高频用词：$wordList")
        }
        if (patterns.isNotEmpty()) {
            val patternList = patterns.joinToString("；") { item ->
                "${item.text}（${item.count}次/${item.sampleCount}篇）"
            }
            lines.add("常见句式与表达习惯：$patternList")
        }
        return lines.joinToString("\n")
    }

    private fun round1(value: Double): Double = (value * 10.0).roundToInt() / 10.0
    private fun round3(value: Double): Double = (value * 1000.0).roundToInt() / 1000.0
    private fun formatOneDecimal(value: Double): String = String.format(Locale.US, "%.1f", value)
}
