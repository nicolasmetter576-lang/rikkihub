package me.rerere.rikkihub.data.ai.tools.codemode

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.ai.core.InputSchema
import me.rerere.tavern.token.TokenCounter
import kotlin.math.ln

data class CodemodeToolDescriptor(
    val stableId: String,
    val originalName: String,
    val jsIdentifier: String,
    val namespace: String,
    val description: String,
    val inputSchema: InputSchema?,
    val deferred: Boolean = false,
    val needsApproval: Boolean = false,
    val isSideEffecting: Boolean = false,
    val isHardExclusive: Boolean = false,
    val returnHint: String = "unknown",
)

object CodemodeIdentifier {
    /**
     * JS prototype / Object.prototype / Promise thenable property names that must NEVER be
     * exposed directly as properties on `tools`, preventing prototype clashes and Promise.resolve(tools)
     * thenable bugs. Such tools receive a deterministic `tool_<name>` alias and remain callable via
     * `callTool(originalName, args)`.
     */
    val RESERVED_TOOL_NAMES: Set<String> = setOf(
        "then",
        "catch",
        "finally",
        "constructor",
        "__proto__",
        "prototype",
        "toJSON",
        "valueOf",
        "toString",
        "toLocaleString",
        "hasOwnProperty",
        "isPrototypeOf",
        "propertyIsEnumerable",
        "__defineGetter__",
        "__defineSetter__",
        "__lookupGetter__",
        "__lookupSetter__",
        "call",
        "apply",
        "bind",
        "length",
        "name",
    )

    private val invalidCharsRegex = Regex("""[^A-Za-z0-9_$]""")

    fun sanitizeBase(rawName: String): String {
        val replaced = invalidCharsRegex.replace(rawName.trim(), "_")
            .replace(Regex("_+"), "_")
            .trim('_')
        val nonEmpty = if (replaced.isEmpty()) "tool" else replaced
        val startsValid = if (nonEmpty[0] in '0'..'9') "tool_$nonEmpty" else nonEmpty
        return if (startsValid in RESERVED_TOOL_NAMES) "tool_$startsValid" else startsValid
    }

    /**
     * Assigns deterministic, collision-free JS identifiers for a list of tool entries ordered
     * deterministically by (originalName, stableId).
     */
    fun assignIdentifiers(entries: List<Pair<String, String>>): Map<String, String> {
        val used = HashSet<String>(RESERVED_TOOL_NAMES)
        val result = LinkedHashMap<String, String>(entries.size)
        val sorted = entries.sortedWith(compareBy<Pair<String, String>>({ it.first }, { it.second }))
        for ((originalName, stableId) in sorted) {
            val base = sanitizeBase(originalName)
            var candidate = base
            var suffix = 2
            while (!used.add(candidate)) {
                candidate = "${base}_$suffix"
                suffix++
            }
            result[stableId] = candidate
        }
        return result
    }
}

object CodemodeDeclarationRenderer {
    const val DEFAULT_DECLARATION_BUDGET_TOKENS = 2_500
    private const val MAX_SINGLE_TOOL_CHARS = 1_400

    fun renderToolSignature(tool: CodemodeToolDescriptor, includeConstraints: Boolean = true): String {
        val argsType = renderInputSchema(tool.inputSchema, includeConstraints)
        val doc = tool.description.trim().replace(Regex("\\s+"), " ").take(180)
        val comment = if (doc.isNotEmpty()) "  /** $doc */\n" else ""
        val signature = "${comment}  ${tool.jsIdentifier}(args: $argsType): Promise<${tool.returnHint}>;"
        return if (signature.length <= MAX_SINGLE_TOOL_CHARS) {
            signature
        } else if (includeConstraints) {
            renderToolSignature(tool, includeConstraints = false)
        } else {
            "${comment}  ${tool.jsIdentifier}(args: Record<string, unknown>): Promise<${tool.returnHint}>;"
        }
    }

    fun renderToolDetail(tool: CodemodeToolDescriptor): String = buildString {
        appendLine("// tool: ${tool.originalName} (js: tools.${tool.jsIdentifier}, namespace: ${tool.namespace})")
        if (tool.description.isNotBlank()) {
            appendLine("// ${tool.description.trim().replace("\n", "\n// ")}")
        }
        appendLine("declare function ${tool.jsIdentifier}(args: ${renderInputSchema(tool.inputSchema, true)}): Promise<${tool.returnHint}>;")
        if (tool.originalName != tool.jsIdentifier) {
            appendLine("// Original name also callable via callTool(\"${escapeJsString(tool.originalName)}\", args)")
        }
    }.trimEnd()

    /**
     * Renders deterministic compact TS declarations for non-deferred tools within [budgetTokens]
     * measured by [TokenCounter.count], using round-robin selection across namespaces so every
     * namespace gets representation.
     */
    fun renderCatalogBlock(
        tools: List<CodemodeToolDescriptor>,
        budgetTokens: Int = DEFAULT_DECLARATION_BUDGET_TOKENS,
    ): String {
        val inlineCandidates = tools.filter { !it.deferred }
        val deferredNamespaces = tools.filter { it.deferred }.map { it.namespace }.distinct().sorted()
        if (inlineCandidates.isEmpty() && deferredNamespaces.isEmpty()) return ""

        val selected = selectByNamespaceRoundRobin(inlineCandidates, budgetTokens)
        val omittedCount = inlineCandidates.size - selected.size

        return buildString {
            if (selected.isNotEmpty()) {
                appendLine("declare const tools: {")
                for (tool in selected) {
                    appendLine(renderToolSignature(tool))
                }
                appendLine("};")
            }
            if (omittedCount > 0) {
                appendLine("// $omittedCount more tools omitted for budget; use searchTools(query) or describeTool(name).")
            }
            if (deferredNamespaces.isNotEmpty()) {
                appendLine("// Deferred namespaces (discover via searchTools / describeNamespace): ${deferredNamespaces.joinToString(", ")}")
            }
        }.trimEnd()
    }

    private fun selectByNamespaceRoundRobin(
        candidates: List<CodemodeToolDescriptor>,
        budgetTokens: Int,
    ): List<CodemodeToolDescriptor> {
        if (candidates.isEmpty() || budgetTokens <= 0) return emptyList()
        val byNamespace = candidates
            .groupBy { it.namespace }
            .toSortedMap()
            .mapValues { (_, list) ->
                list.sortedWith(
                    compareBy<CodemodeToolDescriptor>(
                        { renderToolSignature(it).length },
                        { it.jsIdentifier },
                        { it.stableId },
                    )
                ).toMutableList()
            }

        val chosen = mutableListOf<CodemodeToolDescriptor>()
        var usedTokens = TokenCounter.count("declare const tools: {\n};\n")
        var progressed = true
        while (progressed) {
            progressed = false
            for (queue in byNamespace.values) {
                if (queue.isEmpty()) continue
                val next = queue.first()
                val cost = TokenCounter.count(renderToolSignature(next) + "\n")
                if (usedTokens + cost <= budgetTokens || chosen.isEmpty()) {
                    queue.removeAt(0)
                    chosen += next
                    usedTokens += cost
                    progressed = true
                }
            }
        }
        return chosen.sortedWith(compareBy({ it.namespace }, { it.jsIdentifier }, { it.stableId }))
    }

    internal fun renderInputSchema(schema: InputSchema?, includeConstraints: Boolean): String {
        val obj = schema as? InputSchema.Obj ?: return "Record<string, unknown>"
        if (obj.properties.isEmpty()) return "{}"
        val requiredSet = obj.required.orEmpty().toSet()
        val entries = obj.properties.entries.sortedBy { it.key }.map { (propName, propElem) ->
            val optional = if (propName in requiredSet) "" else "?"
            val propObj = propElem as? JsonObject
            val tsType = renderSchemaNode(propObj, depth = 0, includeConstraints = includeConstraints)
            val key = if (isSimplePropKey(propName)) propName else "\"${escapeJsString(propName)}\""
            "$key$optional: $tsType"
        }
        return "{ ${entries.joinToString("; ")} }"
    }

    private fun renderSchemaNode(node: JsonObject?, depth: Int, includeConstraints: Boolean): String {
        if (node == null || depth > 4) return "unknown"
        val enumValues = (node["enum"] as? JsonArray)?.mapNotNull { elem ->
            when (elem) {
                is JsonPrimitive -> if (elem.isString) "\"${escapeJsString(elem.content)}\"" else elem.content
                else -> null
            }
        }
        if (!enumValues.isNullOrEmpty()) {
            return enumValues.joinToString(" | ")
        }
        val type = node["type"]?.jsonPrimitive?.contentOrNull
        val base = when (type) {
            "string" -> "string"
            "integer", "number" -> "number"
            "boolean" -> "boolean"
            "null" -> "null"
            "array" -> {
                val items = node["items"] as? JsonObject
                val itemType = renderSchemaNode(items, depth + 1, includeConstraints)
                if (itemType.contains(" | ")) "($itemType)[]" else "${itemType}[]"
            }
            "object" -> {
                val props = node["properties"] as? JsonObject
                if (props == null || props.isEmpty()) {
                    "Record<string, unknown>"
                } else {
                    val req = (node["required"] as? JsonArray)
                        ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                        ?.toSet()
                        .orEmpty()
                    val inner = props.entries.sortedBy { it.key }.map { (k, v) ->
                        val opt = if (k in req) "" else "?"
                        val renderedKey = if (isSimplePropKey(k)) k else "\"${escapeJsString(k)}\""
                        "$renderedKey$opt: ${renderSchemaNode(v as? JsonObject, depth + 1, includeConstraints)}"
                    }
                    "{ ${inner.joinToString("; ")} }"
                }
            }
            else -> "unknown"
        }
        if (!includeConstraints) return base
        val tags = buildList {
            if (type == "integer") add("@int")
            node["minimum"]?.jsonPrimitive?.contentOrNull?.let { add("@min $it") }
            node["maximum"]?.jsonPrimitive?.contentOrNull?.let { add("@max $it") }
            node["default"]?.let { def ->
                val text = def.toString().take(32)
                add("@default $text")
            }
            if (node["nullable"]?.jsonPrimitive?.booleanOrNull == true) add("@nullable")
        }
        return if (tags.isEmpty()) base else "$base /* ${tags.joinToString(" ")} */"
    }

    private fun isSimplePropKey(key: String): Boolean =
        key.isNotEmpty() &&
            (key[0].isLetter() || key[0] == '_' || key[0] == '$') &&
            key.all { it.isLetterOrDigit() || it == '_' || it == '$' }

    internal fun escapeJsString(s: String): String = buildString(s.length) {
        for (c in s) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(c)
            }
        }
    }
}

class CodemodeBm25Index(
    tools: List<CodemodeToolDescriptor>,
) {
    private data class Doc(
        val tool: CodemodeToolDescriptor,
        val termFreq: Map<String, Int>,
        val length: Int,
    )

    private val orderedTools: List<CodemodeToolDescriptor> =
        tools.sortedWith(compareBy({ it.namespace }, { it.jsIdentifier }, { it.stableId }))

    private val docs: List<Doc>
    private val docFreq: Map<String, Int>
    private val avgDocLen: Double

    init {
        val df = HashMap<String, Int>()
        val built = orderedTools.map { tool ->
            val rawText = buildString {
                append(tool.originalName).append(' ')
                append(tool.jsIdentifier).append(' ')
                append(tool.namespace).append(' ')
                append(tool.description).append(' ')
                (tool.inputSchema as? InputSchema.Obj)?.properties?.keys?.forEach {
                    append(it).append(' ')
                }
            }
            val tokens = tokenize(rawText)
            val tf = HashMap<String, Int>()
            for (t in tokens) tf[t] = (tf[t] ?: 0) + 1
            for (t in tf.keys) df[t] = (df[t] ?: 0) + 1
            Doc(tool, tf, tokens.size)
        }
        docs = built
        docFreq = df
        avgDocLen = if (built.isEmpty()) 1.0 else built.sumOf { it.length }.toDouble() / built.size
    }

    fun allTools(): List<CodemodeToolDescriptor> = orderedTools

    fun search(query: String, limit: Int = 8, namespace: String? = null): List<CodemodeToolDescriptor> {
        val clampedLimit = limit.coerceIn(1, 50)
        val filtered = if (namespace.isNullOrBlank()) docs else docs.filter {
            it.tool.namespace.equals(namespace.trim(), ignoreCase = true)
        }
        if (filtered.isEmpty()) return emptyList()
        val qTokens = tokenize(query)
        if (qTokens.isEmpty()) return filtered.take(clampedLimit).map { it.tool }

        val n = docs.size.toDouble().coerceAtLeast(1.0)
        val k1 = 1.5
        val b = 0.75

        return filtered.mapNotNull { doc ->
            var score = 0.0
            for (qt in qTokens) {
                val tf = doc.termFreq[qt] ?: 0
                if (tf > 0) {
                    val df = docFreq[qt] ?: 0
                    val idf = ln((n - df + 0.5) / (df + 0.5) + 1.0)
                    score += idf * ((tf * (k1 + 1.0)) / (tf + k1 * (1.0 - b + b * (doc.length / avgDocLen))))
                }
            }
            // Small exact-substring boost on tool name/namespace so exact lookups rank #1.
            val qLower = query.trim().lowercase()
            if (qLower.isNotEmpty()) {
                if (doc.tool.originalName.lowercase().contains(qLower) ||
                    doc.tool.jsIdentifier.lowercase().contains(qLower)
                ) {
                    score += 4.0
                } else if (doc.tool.namespace.lowercase().contains(qLower)) {
                    score += 1.5
                }
            }
            if (score > 0.0) doc.tool to score else null
        }
            .sortedWith(compareByDescending<Pair<CodemodeToolDescriptor, Double>> { it.second }.thenBy { it.first.jsIdentifier })
            .take(clampedLimit)
            .map { it.first }
    }

    fun findByName(name: String): CodemodeToolDescriptor? {
        val trimmed = name.trim()
        return orderedTools.firstOrNull { it.jsIdentifier == trimmed }
            ?: orderedTools.firstOrNull { it.originalName == trimmed }
            ?: orderedTools.firstOrNull { it.stableId == trimmed }
    }

    fun describeNamespace(namespace: String): List<CodemodeToolDescriptor> {
        val target = namespace.trim()
        return orderedTools.filter { it.namespace.equals(target, ignoreCase = true) }
    }

    companion object {
        internal fun tokenize(text: String): List<String> {
            val out = ArrayList<String>()
            val word = StringBuilder()
            fun flush() {
                if (word.isEmpty()) return
                // Split camelCase and snake_case segments for better BM25 recall.
                val raw = word.toString()
                word.setLength(0)
                val lower = raw.lowercase()
                out += lower
                val parts = raw.split(Regex("(?<=[a-z0-9])(?=[A-Z])|[_\\-:./]+"))
                    .map { it.lowercase() }
                    .filter { it.length >= 2 && it != lower }
                out.addAll(parts)
            }
            for (ch in text) {
                when {
                    ch.isLetterOrDigit() || ch == '_' -> {
                        if (ch.code >= 0x4E00 && ch.code <= 0x9FFF) {
                            flush()
                            out += ch.toString()
                        } else {
                            word.append(ch)
                        }
                    }
                    else -> flush()
                }
            }
            flush()
            return out
        }
    }
}
