package me.rerere.rikkihub.data.distill

import android.content.Context
import android.content.res.AssetManager
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.io.File
import kotlin.uuid.Uuid

/** Extraction detail tier for the built-in raw templates and per-block overrides. */
@Serializable
enum class DistillTier {
    @SerialName("brief")
    BRIEF,

    @SerialName("detailed")
    DETAILED,

    @SerialName("professional")
    PROFESSIONAL,
}

/**
 * Fixed semantic keys shared across built-in tiers in canonical order.
 * Custom user-created blocks keep `key = null` and identify themselves solely by immutable `id`.
 */
object DistillBlockKey {
    const val POSITIONING = "positioning"
    const val EXAMPLES = "examples"
    const val NARRATION = "narration"
    const val PROSE = "prose"
    const val DESCRIPTION = "description"
    const val DIALOGUE = "dialogue"
    const val FORMAT = "format"

    val BUILT_IN_KEYS: List<String> = listOf(
        POSITIONING,
        EXAMPLES,
        NARRATION,
        PROSE,
        DESCRIPTION,
        DIALOGUE,
        FORMAT,
    )

    val BUILT_IN_TITLES: Map<String, String> = linkedMapOf(
        POSITIONING to "定位",
        EXAMPLES to "范例",
        NARRATION to "叙述",
        PROSE to "行文",
        DESCRIPTION to "描写",
        DIALOGUE to "对白",
        FORMAT to "格式",
    )

    fun defaultTitle(key: String): String? = BUILT_IN_TITLES[key]

    fun isBuiltIn(key: String?): Boolean = key != null && key in BUILT_IN_TITLES
}

/**
 * A single category block inside a [DistillTemplate].
 *
 * Identity is always [id] (never inferred from [title]), so blocks with identical titles remain
 * distinct. Built-in blocks carry one of [DistillBlockKey.BUILT_IN_KEYS] in [key] for cross-tier
 * correspondence; custom blocks leave [key] null and may optionally set an explicit [mappedKey].
 */
@Serializable
data class DistillTemplateBlock(
    val id: String,
    val key: String? = null,
    val title: String,
    val prompt: String,
    val enabled: Boolean = true,
    val tierOverride: DistillTier? = null,
    val tierPrompts: Map<DistillTier, String> = emptyMap(),
    val formatOverride: DistillBlockFormatOverride? = null,
    val mappedKey: String? = null,
) {
    /** Semantic key used solely for explicit cross-tier lookup, never guessed from [title]. */
    val semanticKey: String?
        get() = key ?: mappedKey

    fun effectiveTier(templateTier: DistillTier): DistillTier = tierOverride ?: templateTier

    /**
     * Resolve the extraction prompt text for [targetTier].
     * When [targetTier] matches this block's own effective tier, returns [prompt] verbatim.
     * Otherwise checks saved [tierPrompts], then built-in counterpart via [semanticKey], falling
     * back to [prompt].
     */
    fun effectivePromptForTier(
        targetTier: DistillTier,
        templateTier: DistillTier,
        builtIns: DistillBuiltInTemplates? = null,
    ): String {
        val ownTier = effectiveTier(templateTier)
        if (targetTier == ownTier) return prompt
        tierPrompts[targetTier]?.let { return it }
        val correspondence = semanticKey
        if (correspondence != null && builtIns != null) {
            builtIns.forTier(targetTier).findBlockByKey(correspondence)?.let { return it.prompt }
        }
        return prompt
    }
}

/**
 * Immutable style-extraction template definition (also directly serializable as a snapshot in
 * styles, versions, and jobs so template edits or deletions never retroactively mutate prior work).
 *
 * Built-in templates (`builtIn = true`) are read-only baselines parsed verbatim from APK assets.
 * No word-count or character-length limit is enforced on [generalPrompt] or block prompts.
 */
@Serializable
data class DistillTemplate(
    val id: String,
    val name: String,
    val tier: DistillTier = DistillTier.BRIEF,
    val builtIn: Boolean = false,
    val baseBuiltInId: String? = null,
    val generalPrompt: String,
    val blocks: List<DistillTemplateBlock>,
    val outputFormat: DistillOutputFormat = DistillOutputFormat(),
    val revision: Long = 1L,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
) {
    fun findBlock(blockId: String): DistillTemplateBlock? = blocks.firstOrNull { it.id == blockId }

    fun findBlockByKey(key: String): DistillTemplateBlock? = blocks.firstOrNull { it.key == key }

    fun enabledBlocks(): List<DistillTemplateBlock> = blocks.filter { it.enabled }

    /** Create an editable user copy preserving prompts, order, and formatting. */
    fun duplicateAsUserTemplate(
        newName: String,
        newId: String = Uuid.random().toString(),
        nowMs: Long = System.currentTimeMillis(),
    ): DistillTemplate = copy(
        id = newId,
        name = newName,
        builtIn = false,
        baseBuiltInId = if (builtIn) id else baseBuiltInId,
        revision = 1L,
        createdAt = nowMs,
        updatedAt = nowMs,
    )

    /**
     * Restore prompts, blocks, tier, and output format from a baseline (typically a built-in
     * template). Returning a new value lets callers support instant undo by retaining the prior
     * snapshot.
     */
    fun restoreFrom(
        baseline: DistillTemplate,
        preserveMetadata: Boolean = true,
        nowMs: Long = System.currentTimeMillis(),
    ): DistillTemplate = copy(
        name = if (preserveMetadata) name else baseline.name,
        tier = baseline.tier,
        builtIn = false,
        baseBuiltInId = if (baseline.builtIn) baseline.id else baseline.baseBuiltInId ?: baseBuiltInId,
        generalPrompt = baseline.generalPrompt,
        blocks = baseline.blocks,
        outputFormat = baseline.outputFormat,
        revision = revision + 1L,
        updatedAt = nowMs,
    )

    fun withGeneralPrompt(
        newPrompt: String,
        nowMs: Long = System.currentTimeMillis(),
    ): DistillTemplate = copy(
        generalPrompt = newPrompt,
        revision = revision + 1L,
        updatedAt = nowMs,
    )

    fun withOutputFormat(
        newFormat: DistillOutputFormat,
        nowMs: Long = System.currentTimeMillis(),
    ): DistillTemplate = copy(
        outputFormat = newFormat,
        revision = revision + 1L,
        updatedAt = nowMs,
    )

    fun withRenamed(
        newName: String,
        nowMs: Long = System.currentTimeMillis(),
    ): DistillTemplate = copy(
        name = newName,
        revision = revision + 1L,
        updatedAt = nowMs,
    )

    /** Add a custom block with a fresh unique [id]; never infers [DistillTemplateBlock.key] from [title]. */
    fun withAddedBlock(
        title: String,
        prompt: String,
        id: String = Uuid.random().toString(),
        enabled: Boolean = true,
        formatOverride: DistillBlockFormatOverride? = null,
        mappedKey: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): DistillTemplate = copy(
        blocks = blocks + DistillTemplateBlock(
            id = id,
            key = null,
            title = title,
            prompt = prompt,
            enabled = enabled,
            formatOverride = formatOverride,
            mappedKey = mappedKey,
        ),
        revision = revision + 1L,
        updatedAt = nowMs,
    )

    fun withRemovedBlock(
        blockId: String,
        nowMs: Long = System.currentTimeMillis(),
    ): DistillTemplate {
        val next = blocks.filterNot { it.id == blockId }
        if (next.size == blocks.size) return this
        return copy(blocks = next, revision = revision + 1L, updatedAt = nowMs)
    }

    fun withUpdatedBlock(
        blockId: String,
        nowMs: Long = System.currentTimeMillis(),
        transform: (DistillTemplateBlock) -> DistillTemplateBlock,
    ): DistillTemplate {
        var changed = false
        val next = blocks.map { block ->
            if (block.id == blockId) {
                val updated = transform(block)
                if (updated != block) changed = true
                updated
            } else {
                block
            }
        }
        return if (changed) copy(blocks = next, revision = revision + 1L, updatedAt = nowMs) else this
    }

    fun withBlockEnabled(
        blockId: String,
        enabled: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): DistillTemplate = withUpdatedBlock(blockId, nowMs) { it.copy(enabled = enabled) }

    fun withBlockRenamed(
        blockId: String,
        newTitle: String,
        nowMs: Long = System.currentTimeMillis(),
    ): DistillTemplate = withUpdatedBlock(blockId, nowMs) { it.copy(title = newTitle) }

    fun withBlockPrompt(
        blockId: String,
        newPrompt: String,
        nowMs: Long = System.currentTimeMillis(),
    ): DistillTemplate = withUpdatedBlock(blockId, nowMs) { block ->
        val activeTier = block.effectiveTier(tier)
        block.copy(
            prompt = newPrompt,
            tierPrompts = if (block.tierPrompts.isNotEmpty()) {
                block.tierPrompts + (activeTier to newPrompt)
            } else {
                block.tierPrompts
            },
        )
    }

    fun withBlockFormatOverride(
        blockId: String,
        override: DistillBlockFormatOverride?,
        nowMs: Long = System.currentTimeMillis(),
    ): DistillTemplate = withUpdatedBlock(blockId, nowMs) { block ->
        block.copy(formatOverride = override?.takeUnless { it.isEmpty })
    }

    /**
     * Switch a single block to [targetTier] ("局部选档"), preserving the previous tier's edited
     * prompt in [DistillTemplateBlock.tierPrompts] so switching back never loses user edits.
     */
    fun withBlockTier(
        blockId: String,
        targetTier: DistillTier,
        builtIns: DistillBuiltInTemplates? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): DistillTemplate = withUpdatedBlock(blockId, nowMs) { block ->
        val currentTier = block.effectiveTier(tier)
        if (currentTier == targetTier) return@withUpdatedBlock block
        val savedPrompts = block.tierPrompts + (currentTier to block.prompt)
        val nextPrompt = block.effectivePromptForTier(targetTier, tier, builtIns)
        block.copy(
            prompt = nextPrompt,
            tierOverride = if (targetTier == tier) null else targetTier,
            tierPrompts = savedPrompts + (targetTier to nextPrompt),
        )
    }

    /** Reorder blocks by [orderedBlockIds]; any unlisted blocks stay appended in original order. */
    fun withReorderedBlocks(
        orderedBlockIds: List<String>,
        nowMs: Long = System.currentTimeMillis(),
    ): DistillTemplate {
        val byId = blocks.associateBy { it.id }
        val seen = HashSet<String>(blocks.size)
        val next = ArrayList<DistillTemplateBlock>(blocks.size)
        for (id in orderedBlockIds) {
            val block = byId[id]
            if (block != null && seen.add(id)) {
                next.add(block)
            }
        }
        for (block in blocks) {
            if (seen.add(block.id)) {
                next.add(block)
            }
        }
        return if (next == blocks) this else copy(blocks = next, revision = revision + 1L, updatedAt = nowMs)
    }

    fun withMovedBlock(
        fromIndex: Int,
        toIndex: Int,
        nowMs: Long = System.currentTimeMillis(),
    ): DistillTemplate {
        if (fromIndex !in blocks.indices || toIndex !in blocks.indices || fromIndex == toIndex) {
            return this
        }
        val mutable = blocks.toMutableList()
        val moved = mutable.removeAt(fromIndex)
        mutable.add(toIndex, moved)
        return copy(blocks = mutable, revision = revision + 1L, updatedAt = nowMs)
    }

    /**
     * Returns true if differences from [other] affect what the extraction model would generate
     * (general prompt, tier, active block prompts, writing style, or block set). Pure presentation
     * tweaks (heading style, spacing, separators, list markers, block titles, or block display
     * order alone) return false and can be previewed locally without calling a model.
     */
    fun requiresReExtractionComparedTo(other: DistillTemplate): Boolean {
        if (tier != other.tier) return true
        if (generalPrompt != other.generalPrompt) return true
        if (outputFormat.requiresReExtractionComparedTo(other.outputFormat)) return true
        val thisEnabled = blocks.filter { it.enabled }.associateBy { it.id }
        val otherEnabled = other.blocks.filter { it.enabled }.associateBy { it.id }
        if (thisEnabled.keys != otherEnabled.keys) return true
        for ((id, a) in thisEnabled) {
            val b = otherEnabled.getValue(id)
            if (a.prompt != b.prompt) return true
            if (a.effectiveTier(tier) != b.effectiveTier(other.tier)) return true
            val styleA = outputFormat.resolveForBlock(a.formatOverride).writingStyle
            val styleB = other.outputFormat.resolveForBlock(b.formatOverride).writingStyle
            if (styleA != styleB) return true
        }
        return false
    }

    companion object {
        const val BUILTIN_BRIEF_ID = "builtin_brief"
        const val BUILTIN_DETAILED_ID = "builtin_detailed"
        const val BUILTIN_PROFESSIONAL_ID = "builtin_professional"
        const val BUILTIN_BRIEF_NAME = "简洁版"
        const val BUILTIN_DETAILED_NAME = "详细版"
        const val BUILTIN_PROFESSIONAL_NAME = "专业版"
        const val ASSET_BRIEF_PATH = "distill/brief.md"
        const val ASSET_DETAILED_PATH = "distill/detailed.md"
        const val ASSET_PROFESSIONAL_PATH = "distill/professional.md"

        fun isBuiltInId(id: String?): Boolean = DistillTier.entries.any { builtInIdFor(it) == id }

        fun builtInIdFor(tier: DistillTier): String = when (tier) {
            DistillTier.BRIEF -> BUILTIN_BRIEF_ID
            DistillTier.DETAILED -> BUILTIN_DETAILED_ID
            DistillTier.PROFESSIONAL -> BUILTIN_PROFESSIONAL_ID
        }

        fun builtInNameFor(tier: DistillTier): String = when (tier) {
            DistillTier.BRIEF -> BUILTIN_BRIEF_NAME
            DistillTier.DETAILED -> BUILTIN_DETAILED_NAME
            DistillTier.PROFESSIONAL -> BUILTIN_PROFESSIONAL_NAME
        }

        fun assetPathFor(tier: DistillTier): String = when (tier) {
            DistillTier.BRIEF -> ASSET_BRIEF_PATH
            DistillTier.DETAILED -> ASSET_DETAILED_PATH
            DistillTier.PROFESSIONAL -> ASSET_PROFESSIONAL_PATH
        }
    }
}

/** Read-only built-in templates loaded from the verbatim APK Markdown assets. */
data class DistillBuiltInTemplates(
    val brief: DistillTemplate,
    val detailed: DistillTemplate,
    val professional: DistillTemplate,
) {
    val all: List<DistillTemplate>
        get() = listOf(brief, detailed, professional)

    fun forTier(tier: DistillTier): DistillTemplate = when (tier) {
        DistillTier.BRIEF -> brief
        DistillTier.DETAILED -> detailed
        DistillTier.PROFESSIONAL -> professional
    }

    fun findById(id: String): DistillTemplate? = when (id) {
        DistillTemplate.BUILTIN_BRIEF_ID -> brief
        DistillTemplate.BUILTIN_DETAILED_ID -> detailed
        DistillTemplate.BUILTIN_PROFESSIONAL_ID -> professional
        else -> null
    }
}

/**
 * Loads and parses the trusted built-in Markdown assets into read-only [DistillTemplate] baselines.
 *
 * Accepts a composable asset reader so Android (`Context`/`AssetManager`) and pure JVM callers
 * (`File` or raw strings) share the exact same parser.
 */
class DistillTemplateLoader(
    private val readAsset: (String) -> String,
) {
    constructor(context: Context) : this(context.assets)

    constructor(assets: AssetManager) : this({ path ->
        assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
    })

    @Volatile
    private var cached: DistillBuiltInTemplates? = null

    fun loadBuiltIns(): DistillBuiltInTemplates {
        cached?.let { return it }
        return synchronized(this) {
            cached?.let { return@synchronized it }
            val briefRaw = readAsset(DistillTemplate.ASSET_BRIEF_PATH)
            val detailedRaw = readAsset(DistillTemplate.ASSET_DETAILED_PATH)
            val loaded = DistillBuiltInTemplates(
                brief = parseBuiltInMarkdown(DistillTier.BRIEF, briefRaw),
                detailed = parseBuiltInMarkdown(DistillTier.DETAILED, detailedRaw),
                professional = parseBuiltInMarkdown(DistillTier.PROFESSIONAL, readAsset(DistillTemplate.ASSET_PROFESSIONAL_PATH)),
            )
            cached = loaded
            loaded
        }
    }

    fun loadBuiltIn(tier: DistillTier): DistillTemplate = loadBuiltIns().forTier(tier)

    /**
     * Resolve a template ID across built-in baselines and [userTemplates], defaulting to the
     * built-in brief template when null or no longer present.
     */
    fun resolveTemplate(
        templateId: String?,
        userTemplates: List<DistillTemplate> = emptyList(),
    ): DistillTemplate {
        val builtIns = loadBuiltIns()
        if (templateId.isNullOrBlank()) return builtIns.brief
        builtIns.findById(templateId)?.let { return it }
        userTemplates.firstOrNull { it.id == templateId }?.let { return it }
        return builtIns.brief
    }

    /** Built-in read-only baselines first, followed by user-defined templates. */
    fun listAllTemplates(userTemplates: List<DistillTemplate>): List<DistillTemplate> {
        val builtIns = loadBuiltIns()
        return builtIns.all + userTemplates.filterNot {
            it.builtIn || DistillTemplate.isBuiltInId(it.id)
        }
    }

    companion object {
        private data class BuiltInSectionSpec(
            val key: String,
            val title: String,
            val expectedHeading: String,
        )

        private val EXPECTED_SECTIONS = listOf(
            BuiltInSectionSpec(DistillBlockKey.POSITIONING, "定位", "## 1. 定位"),
            BuiltInSectionSpec(DistillBlockKey.EXAMPLES, "范例", "## 2. 范例"),
            BuiltInSectionSpec(DistillBlockKey.NARRATION, "叙述", "## 3. 叙述"),
            BuiltInSectionSpec(DistillBlockKey.PROSE, "行文", "## 4. 行文"),
            BuiltInSectionSpec(DistillBlockKey.DESCRIPTION, "描写", "## 5. 描写"),
            BuiltInSectionSpec(DistillBlockKey.DIALOGUE, "对白", "## 6. 对白"),
            BuiltInSectionSpec(DistillBlockKey.FORMAT, "格式", "## 7. 格式"),
        )

        fun fromAssetsDirectory(assetsDir: File): DistillTemplateLoader = DistillTemplateLoader { path ->
            File(assetsDir, path).readText(Charsets.UTF_8)
        }

        fun fromRawMarkdown(
            briefMarkdown: String,
            detailedMarkdown: String,
            professionalMarkdown: String,
        ): DistillTemplateLoader = DistillTemplateLoader { path ->
            when (path) {
                DistillTemplate.ASSET_BRIEF_PATH -> briefMarkdown
                DistillTemplate.ASSET_DETAILED_PATH -> detailedMarkdown
                DistillTemplate.ASSET_PROFESSIONAL_PATH -> professionalMarkdown
                else -> error("Unknown built-in distill template asset: $path")
            }
        }

        /**
         * Strictly parses only the trusted built-in Markdown baseline containing the 7 fixed
         * sections in canonical order. Preserves every character and internal paragraph break.
         */
        fun parseBuiltInMarkdown(tier: DistillTier, markdown: String): DistillTemplate {
            val normalized = markdown
                .removePrefix("\uFEFF")
                .replace("\r\n", "\n")
                .replace('\r', '\n')
            val lines = normalized.split('\n')

            val titleLineIndex = lines.indexOfFirst { it.isNotBlank() }
            check(titleLineIndex >= 0 && lines[titleLineIndex].trim() == "# 文风提炼") {
                "Built-in distill template ($tier) missing top heading '# 文风提炼'"
            }

            val headingLineIndices = IntArray(EXPECTED_SECTIONS.size) { -1 }
            var expectedCursor = 0
            for (i in (titleLineIndex + 1) until lines.size) {
                val trimmed = lines[i].trim()
                if (!trimmed.startsWith("## ")) continue
                check(expectedCursor < EXPECTED_SECTIONS.size && trimmed == EXPECTED_SECTIONS[expectedCursor].expectedHeading) {
                    val expected = EXPECTED_SECTIONS.getOrNull(expectedCursor)?.expectedHeading ?: "<none>"
                    "Unexpected section heading '$trimmed' at line ${i + 1} in built-in distill template ($tier); expected '$expected'"
                }
                headingLineIndices[expectedCursor] = i
                expectedCursor++
            }
            check(expectedCursor == EXPECTED_SECTIONS.size) {
                "Built-in distill template ($tier) expected ${EXPECTED_SECTIONS.size} fixed sections, found $expectedCursor"
            }

            val generalPrompt = trimOuterBlankLines(lines.subList(titleLineIndex + 1, headingLineIndices[0]))
            check(generalPrompt.isNotBlank()) {
                "Built-in distill template ($tier) has empty general prompt"
            }

            val blocks = EXPECTED_SECTIONS.mapIndexed { idx, spec ->
                val startLine = headingLineIndices[idx] + 1
                val endLine = if (idx + 1 < headingLineIndices.size) headingLineIndices[idx + 1] else lines.size
                val body = trimOuterBlankLines(lines.subList(startLine, endLine))
                check(body.isNotBlank()) {
                    "Built-in distill template ($tier) section '${spec.expectedHeading}' is empty"
                }
                DistillTemplateBlock(
                    id = spec.key,
                    key = spec.key,
                    title = spec.title,
                    prompt = body,
                    enabled = true,
                )
            }

            return DistillTemplate(
                id = DistillTemplate.builtInIdFor(tier),
                name = DistillTemplate.builtInNameFor(tier),
                tier = tier,
                builtIn = true,
                baseBuiltInId = DistillTemplate.builtInIdFor(tier),
                generalPrompt = generalPrompt,
                blocks = blocks,
                outputFormat = DistillOutputFormat(),
                revision = 1L,
            )
        }

        private fun trimOuterBlankLines(lines: List<String>): String {
            var start = 0
            var end = lines.size
            while (start < end && lines[start].isBlank()) start++
            while (end > start && lines[end - 1].isBlank()) end--
            return if (start >= end) "" else lines.subList(start, end).joinToString("\n")
        }
    }
}

/**
 * Self-authored sample content used only for previews when a draft has no source text or no
 * extracted blocks yet. Always paired with `isSample = true` / `isSampleSource = true`.
 */
object DistillSamples {
    const val SAMPLE_SOURCE_TEXT: String =
        "雨刚停，巷口修表铺的玻璃门上还挂着半层水汽。老周把最后一只旧表盒放回柜台里，听见门铃响，抬头时手里那块擦镜布还没放下。\n\n" +
            "“还看表么？”来人站在门垫上甩了甩伞尖。\n\n" +
            "老周认出是斜对门搬走多年的陈师傅，便把台灯往外拧了一寸，说道：“进来吧，天黑得早，外头看不清。”"

    val SAMPLE_BLOCK_CONTENT: Map<String, String> = linkedMapOf(
        DistillBlockKey.POSITIONING to
            "面向偏爱日常烟火与克制人情的读者，属于市井写实题材。语言平净从容，习惯在寻常往来的小动作与短促寒暄里透出旧日情分。",
        DistillBlockKey.EXAMPLES to
            "可参考汪曾祺《受戒》一类散文化白描中的从容节奏与日常器物感，重在学习其不事雕琢、贴近生活质地的叙事分寸，不必刻意仿古。",
        DistillBlockKey.NARRATION to
            "采用跟镜第三人称。叙述者态度克制温和，极少直接评判人物心思，只在必要时轻点一笔人物背景，让情绪留在动作与对话的缝隙里。",
        DistillBlockKey.PROSE to
            "语体以自然书面语为底，夹入少量贴切口语。句子长短错落，常把动作与心理线索顺着同一口气接下去，善用“还”“便”等虚词缓和语气，少用浓烈修辞。",
        DistillBlockKey.DESCRIPTION to
            "着意捕捉雨后水汽、台灯微调、擦镜布等细小器物与日常动作。描写人物少做静态外貌罗列，多借手头营生和顺手动作带出熟稔感与分寸。",
        DistillBlockKey.DIALOGUE to
            "对白约占正文的三成。日常口语经过适度收束，问话与应答简短留白，熟人之间省去客套铺垫，借一句平常招呼交代远近关系。",
        DistillBlockKey.FORMAT to
            "- **分段**　叙述段简短明快，动作与对话转换时自然另起一段。\n" +
            "- **对白**　换人说话另起一段，使用中文双引号，短句对白可与动作并段。\n" +
            "- **标点**　句末标点克制，少用感叹号与连续省略号。",
    )

    fun sampleContentFor(block: DistillTemplateBlock): String =
        block.semanticKey?.let { SAMPLE_BLOCK_CONTENT[it] }
            ?: "（示例）此处将按当前排版展示「${block.title}」的提炼正文。"
}
