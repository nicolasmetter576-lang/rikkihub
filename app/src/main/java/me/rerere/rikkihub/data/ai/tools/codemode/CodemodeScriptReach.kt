package me.rerere.rikkihub.data.ai.tools.codemode

/**
 * Lightweight JS lexical reach analyzer for Codemode pre-execution approval (`FOLLOW_TOOLS`).
 *
 * Design priorities:
 * - Zero false positives on ordinary user code (`lines[i]`, `obj[key]`, comments, string literals,
 *   regex literals, static template text).
 * - Full coverage of real bypass patterns: Unicode escapes (`\u0073`), template `${...}` expressions,
 *   aliases (`const t = tools; t.workspace_shell()`), destructuring (`const { workspace_shell } = tools`),
 *   `tools[expr]`, `callTool(...)`, `ALL_TOOLS`, `searchTools`, `describeTool`, `describeNamespace`,
 *   `Reflect`, `globalThis`, `eval`, `Function`, and `.constructor`.
 */
data class CodemodeReachAnalysis(
    val referencedToolKeys: Set<String>,
    val matchedGatedStableIds: Set<String>,
    val referencesSubagent: Boolean,
    val hasDynamicAccess: Boolean,
    val parseUncertain: Boolean = false,
)

object CodemodeScriptReach {
    private enum class TokKind { IDENT, STRING, PUNCT, NUMBER, OTHER }

    private data class Tok(val kind: TokKind, val text: String)

    private val dynamicGlobals = setOf(
        "ALL_TOOLS",
        "searchTools",
        "describeTool",
        "describeNamespace",
        "eval",
        "Function",
        "globalThis",
        "Reflect",
    )

    private val regexPrefixKeywords = setOf(
        "return", "case", "throw", "in", "of", "typeof", "void", "delete", "new", "await", "yield", "else", "do"
    )

    private val regexPrefixPuncts = setOf(
        "(", "[", "{", ",", ";", ":", "?", "=", "==", "===", "!=", "!==", "+", "-", "*", "%",
        "&&", "||", "??", "!", "~", "&", "|", "^", "<", ">", "<=", ">=", "=>", "??=", "&&=", "||=",
        "+=", "-=", "*=", "/=", "%=",
    )

    fun analyze(
        code: String,
        toolNameToStableId: Map<String, String>,
        gatedStableIds: Set<String>,
        subagentStableId: String = "subagent",
    ): CodemodeReachAnalysis {
        val (tokens, uncertain) = tokenize(code)
        val referenced = LinkedHashSet<String>()
        val toolsAliases = HashSet<String>().apply { add("tools") }
        val extractedProps = HashMap<String, String>() // localVar -> referenced tool name
        var hasDynamic = uncertain

        var i = 0
        while (i < tokens.size) {
            val tok = tokens[i]

            if (tok.kind == TokKind.IDENT) {
                if (tok.text in dynamicGlobals) {
                    hasDynamic = true
                }
                if (tok.text == "constructor" && i > 0 && tokens[i - 1].kind == TokKind.PUNCT && tokens[i - 1].text == ".") {
                    hasDynamic = true
                }

                // Track direct alias assignment: `const t = tools` / `t = tools`
                if (i + 2 < tokens.size &&
                    tokens[i + 1].kind == TokKind.PUNCT && tokens[i + 1].text == "=" &&
                    tokens[i + 2].kind == TokKind.IDENT && tokens[i + 2].text in toolsAliases
                ) {
                    // Only treat as alias if not followed by `.` or `[` (which would be property access)
                    val nextAfter = tokens.getOrNull(i + 3)
                    if (nextAfter == null || (nextAfter.text != "." && nextAfter.text != "[")) {
                        toolsAliases += tok.text
                    } else if (nextAfter.text == "." && i + 4 < tokens.size && tokens[i + 4].kind == TokKind.IDENT) {
                        val prop = tokens[i + 4].text
                        referenced += prop
                        extractedProps[tok.text] = prop
                    } else if (nextAfter.text == "[" && i + 5 < tokens.size &&
                        tokens[i + 4].kind == TokKind.STRING && tokens[i + 5].text == "]"
                    ) {
                        val prop = tokens[i + 4].text
                        referenced += prop
                        extractedProps[tok.text] = prop
                    } else if (nextAfter.text == "[") {
                        hasDynamic = true
                    }
                }

                // Track `callTool("name", ...)` vs indirect/aliased/dynamic `callTool` uses
                if (tok.text == "callTool") {
                    val prev = tokens.getOrNull(i - 1)
                    val next = tokens.getOrNull(i + 1)
                    val isPropertyAccess = prev?.kind == TokKind.PUNCT && (prev.text == "." || prev.text == "?.")
                    val isObjectKey = next?.kind == TokKind.PUNCT && next.text == ":"
                    if (!isPropertyAccess && !isObjectKey) {
                        if (next?.text == "(") {
                            val argTok = tokens.getOrNull(i + 2)
                            val afterArg = tokens.getOrNull(i + 3)
                            if (argTok?.kind == TokKind.STRING && (afterArg?.text == "," || afterArg?.text == ")")) {
                                referenced += argTok.text
                            } else {
                                hasDynamic = true
                            }
                        } else {
                            hasDynamic = true
                        }
                    }
                }

                // Member access on `tools` or any tracked alias: `tools.foo`, `tools["foo"]`, `tools[expr]`
                if (tok.text in toolsAliases) {
                    val next = tokens.getOrNull(i + 1)
                    when {
                        next?.kind == TokKind.PUNCT && (next.text == "." || next.text == "?.") -> {
                            val prop = tokens.getOrNull(i + 2)
                            if (prop?.kind == TokKind.IDENT) {
                                referenced += prop.text
                            } else {
                                hasDynamic = true
                            }
                        }
                        next?.kind == TokKind.PUNCT && (next.text == "[" || next.text == "?.[") -> {
                            val keyTok = tokens.getOrNull(i + 2)
                            val closeTok = tokens.getOrNull(i + 3)
                            if (keyTok?.kind == TokKind.STRING && closeTok?.text == "]") {
                                referenced += keyTok.text
                            } else {
                                hasDynamic = true
                            }
                        }
                        else -> {
                            // Bare reference to `tools` outside member access/destructure/alias (e.g., passed to fn, Object.values(tools))
                            val prev = tokens.getOrNull(i - 1)
                            val isAliasRhs = prev?.text == "="
                            val isMemberProp = prev?.text == "." || prev?.text == "?."
                            if (!isAliasRhs && !isMemberProp) {
                                hasDynamic = true
                            }
                        }
                    }
                }

                // Calling a previously extracted property variable (already recorded on extraction, keep safe)
                extractedProps[tok.text]?.let { referenced += it }
            }

            // Destructuring from `tools` or alias: `const { a, b: alias, ...rest } = tools`
            if (tok.kind == TokKind.PUNCT && tok.text == "{") {
                val closeIdx = findMatchingBrace(tokens, i)
                if (closeIdx > i &&
                    closeIdx + 2 < tokens.size &&
                    tokens[closeIdx + 1].text == "=" &&
                    tokens[closeIdx + 2].kind == TokKind.IDENT &&
                    tokens[closeIdx + 2].text in toolsAliases
                ) {
                    val nextAfterTools = tokens.getOrNull(closeIdx + 3)
                    if (nextAfterTools == null || (nextAfterTools.text != "." && nextAfterTools.text != "[")) {
                        val destructureDynamic = parseDestructureProps(tokens, i + 1, closeIdx, referenced)
                        if (destructureDynamic) hasDynamic = true
                    }
                }
            }

            i++
        }

        val resolvedStableIds = referenced.mapNotNull { key -> toolNameToStableId[key] }.toSet()
        val matchedGated = resolvedStableIds.intersect(gatedStableIds)
        val referencesSubagent = subagentStableId in resolvedStableIds

        return CodemodeReachAnalysis(
            referencedToolKeys = referenced,
            matchedGatedStableIds = matchedGated,
            referencesSubagent = referencesSubagent,
            hasDynamicAccess = hasDynamic,
            parseUncertain = uncertain,
        )
    }

    private fun findMatchingBrace(tokens: List<Tok>, openIdx: Int): Int {
        var depth = 0
        for (idx in openIdx until tokens.size) {
            when (tokens[idx].text) {
                "{" -> depth++
                "}" -> {
                    depth--
                    if (depth == 0) return idx
                }
            }
        }
        return -1
    }

    /**
     * Parses `{ a, b: c, "x-y": z }` inside a destructuring assignment from `tools`.
     * Returns true if computed keys `[expr]` or rest `...rest` are present (dynamic access).
     */
    private fun parseDestructureProps(
        tokens: List<Tok>,
        start: Int,
        end: Int,
        referenced: MutableSet<String>,
    ): Boolean {
        var dynamic = false
        var idx = start
        var expectKey = true
        var nestDepth = 0
        while (idx < end) {
            val t = tokens[idx]
            if (nestDepth > 0) {
                when (t.text) {
                    "(", "[", "{" -> nestDepth++
                    ")", "]", "}" -> nestDepth--
                }
                idx++
                continue
            }
            when {
                t.text == "," -> expectKey = true
                t.text == "..." -> {
                    dynamic = true
                    expectKey = false
                }
                expectKey && t.text == "[" -> {
                    dynamic = true
                    nestDepth = 1
                    expectKey = false
                }
                expectKey && (t.kind == TokKind.IDENT || t.kind == TokKind.STRING) -> {
                    referenced += t.text
                    expectKey = false
                }
                t.text == "(" || t.text == "[" || t.text == "{" -> nestDepth = 1
            }
            idx++
        }
        return dynamic
    }

    private fun tokenize(src: String): Pair<List<Tok>, Boolean> {
        val tokens = ArrayList<Tok>()
        var uncertain = false
        val len = src.length
        var pos = 0

        // Stack tracks active template literal `${...}` brace nesting depths so `}` resumes template text.
        val templateBraceDepths = ArrayDeque<Int>()
        var braceDepth = 0

        fun skipTemplateTail() {
            while (pos < len) {
                val c = src[pos]
                when {
                    c == '\\' -> pos += 2
                    c == '`' -> {
                        pos++
                        return
                    }
                    c == '$' && pos + 1 < len && src[pos + 1] == '{' -> {
                        pos += 2
                        tokens += Tok(TokKind.PUNCT, "(")
                        braceDepth++
                        templateBraceDepths.addLast(braceDepth)
                        return
                    }
                    else -> pos++
                }
            }
            uncertain = true
        }

        while (pos < len) {
            val c = src[pos]
            when {
                c.isWhitespace() -> pos++

                // Line comment
                c == '/' && pos + 1 < len && src[pos + 1] == '/' -> {
                    pos += 2
                    while (pos < len && src[pos] != '\n') pos++
                }

                // Block comment
                c == '/' && pos + 1 < len && src[pos + 1] == '*' -> {
                    pos += 2
                    var closed = false
                    while (pos + 1 < len) {
                        if (src[pos] == '*' && src[pos + 1] == '/') {
                            pos += 2
                            closed = true
                            break
                        }
                        pos++
                    }
                    if (!closed) {
                        uncertain = true
                        pos = len
                    }
                }

                // Regex literal vs division operator
                c == '/' && canStartRegex(tokens.lastOrNull()) -> {
                    pos++
                    var inClass = false
                    var closed = false
                    while (pos < len) {
                        val rc = src[pos]
                        when {
                            rc == '\\' -> pos += 2
                            rc == '[' -> {
                                inClass = true
                                pos++
                            }
                            rc == ']' && inClass -> {
                                inClass = false
                                pos++
                            }
                            rc == '/' && !inClass -> {
                                pos++
                                while (pos < len && src[pos].isLetter()) pos++
                                closed = true
                                break
                            }
                            rc == '\n' -> break
                            else -> pos++
                        }
                    }
                    if (!closed) uncertain = true
                    tokens += Tok(TokKind.OTHER, "/regex/")
                }

                // String literals
                c == '\'' || c == '"' -> {
                    val (decoded, nextPos, ok) = readQuotedString(src, pos, c)
                    pos = nextPos
                    if (!ok) uncertain = true
                    tokens += Tok(TokKind.STRING, decoded)
                }

                // Template literal: skip static text, recursively tokenize `${...}`
                c == '`' -> {
                    val startPos = pos + 1
                    pos++
                    // Check if it's a pure static template with no `${` so `tools[\`foo\`]` is recognized as literal!
                    val staticLiteral = tryReadStaticTemplate(src, startPos)
                    if (staticLiteral != null) {
                        tokens += Tok(TokKind.STRING, staticLiteral.first)
                        pos = staticLiteral.second
                    } else {
                        tokens += Tok(TokKind.OTHER, "`tpl`")
                        skipTemplateTail()
                    }
                }

                // Closing brace may end a template `${...}` interpolation
                c == '}' && templateBraceDepths.isNotEmpty() && templateBraceDepths.last() == braceDepth -> {
                    templateBraceDepths.removeLast()
                    braceDepth--
                    pos++
                    tokens += Tok(TokKind.PUNCT, ")")
                    skipTemplateTail()
                }

                // Identifiers (including Unicode escapes like \u0073 or \u{73})
                isIdentStart(c) || (c == '\\' && pos + 1 < len && src[pos + 1] == 'u') -> {
                    val (ident, nextPos, ok) = readIdentifier(src, pos)
                    if (!ok) uncertain = true
                    pos = nextPos
                    tokens += Tok(TokKind.IDENT, ident)
                }

                // Numbers
                c in '0'..'9' -> {
                    val start = pos
                    while (pos < len && (src[pos].isLetterOrDigit() || src[pos] == '_' || src[pos] == '.')) pos++
                    tokens += Tok(TokKind.NUMBER, src.substring(start, pos))
                }

                // Multi-char punctuation
                else -> {
                    val punct = readPunct(src, pos)
                    pos += punct.length
                    if (punct == "{") braceDepth++
                    if (punct == "}" && braceDepth > 0) braceDepth--
                    tokens += Tok(TokKind.PUNCT, punct)
                }
            }
        }
        return tokens to uncertain
    }

    private fun canStartRegex(prev: Tok?): Boolean {
        if (prev == null) return true
        return when (prev.kind) {
            TokKind.IDENT -> prev.text in regexPrefixKeywords
            TokKind.PUNCT -> prev.text in regexPrefixPuncts
            TokKind.STRING, TokKind.NUMBER, TokKind.OTHER -> false
        }
    }

    private fun tryReadStaticTemplate(src: String, startPos: Int): Pair<String, Int>? {
        val sb = StringBuilder()
        var p = startPos
        val len = src.length
        while (p < len) {
            val c = src[p]
            when {
                c == '`' -> return sb.toString() to (p + 1)
                c == '$' && p + 1 < len && src[p + 1] == '{' -> return null
                c == '\\' && p + 1 < len -> {
                    val (ch, nextP) = decodeEscape(src, p + 1)
                    sb.append(ch)
                    p = nextP
                }
                else -> {
                    sb.append(c)
                    p++
                }
            }
        }
        return null
    }

    private fun readQuotedString(src: String, startPos: Int, quote: Char): Triple<String, Int, Boolean> {
        val sb = StringBuilder()
        var p = startPos + 1
        val len = src.length
        while (p < len) {
            val c = src[p]
            when {
                c == quote -> return Triple(sb.toString(), p + 1, true)
                c == '\\' && p + 1 < len -> {
                    val (ch, nextP) = decodeEscape(src, p + 1)
                    sb.append(ch)
                    p = nextP
                }
                c == '\n' -> return Triple(sb.toString(), p, false)
                else -> {
                    sb.append(c)
                    p++
                }
            }
        }
        return Triple(sb.toString(), len, false)
    }

    private fun readIdentifier(src: String, startPos: Int): Triple<String, Int, Boolean> {
        val sb = StringBuilder()
        var p = startPos
        val len = src.length
        var ok = true
        while (p < len) {
            val c = src[p]
            if (isIdentPart(c)) {
                sb.append(c)
                p++
            } else if (c == '\\' && p + 1 < len && src[p + 1] == 'u') {
                val (decoded, nextP) = decodeUnicodeEscape(src, p + 2)
                if (decoded != null) {
                    sb.append(decoded)
                    p = nextP
                } else {
                    ok = false
                    p += 2
                }
            } else {
                break
            }
        }
        return Triple(sb.toString(), p, ok)
    }

    private fun decodeEscape(src: String, afterSlash: Int): Pair<String, Int> {
        val len = src.length
        if (afterSlash >= len) return "" to len
        return when (val c = src[afterSlash]) {
            'n' -> "\n" to (afterSlash + 1)
            'r' -> "\r" to (afterSlash + 1)
            't' -> "\t" to (afterSlash + 1)
            '\\' -> "\\" to (afterSlash + 1)
            '\'' -> "'" to (afterSlash + 1)
            '"' -> "\"" to (afterSlash + 1)
            '`' -> "`" to (afterSlash + 1)
            'x' -> {
                if (afterSlash + 2 < len) {
                    val hex = src.substring(afterSlash + 1, afterSlash + 3)
                    val code = hex.toIntOrNull(16)
                    if (code != null) return code.toChar().toString() to (afterSlash + 3)
                }
                "x" to (afterSlash + 1)
            }
            'u' -> {
                val (decoded, nextP) = decodeUnicodeEscape(src, afterSlash + 1)
                (decoded ?: "u") to nextP
            }
            else -> c.toString() to (afterSlash + 1)
        }
    }

    private fun decodeUnicodeEscape(src: String, pos: Int): Pair<String?, Int> {
        val len = src.length
        if (pos >= len) return null to pos
        return if (src[pos] == '{') {
            val close = src.indexOf('}', pos + 1)
            if (close < 0) return null to pos
            val code = src.substring(pos + 1, close).toIntOrNull(16) ?: return null to (close + 1)
            if (code in 0..0x10FFFF) String(Character.toChars(code)) to (close + 1) else null to (close + 1)
        } else if (pos + 4 <= len) {
            val code = src.substring(pos, pos + 4).toIntOrNull(16) ?: return null to pos
            code.toChar().toString() to (pos + 4)
        } else {
            null to pos
        }
    }

    private fun isIdentStart(c: Char): Boolean = c == '_' || c == '$' || Character.isJavaIdentifierStart(c)
    private fun isIdentPart(c: Char): Boolean = c == '_' || c == '$' || Character.isJavaIdentifierPart(c)

    private fun readPunct(src: String, pos: Int): String {
        val rem = src.length - pos
        if (rem >= 3) {
            val s3 = src.substring(pos, pos + 3)
            if (s3 in setOf("...", "===", "!==", "?.[" , "??=", "&&=", "||=")) return s3
        }
        if (rem >= 2) {
            val s2 = src.substring(pos, pos + 2)
            if (s2 in setOf("?.", "=>", "==", "!=", "<=", ">=", "&&", "||", "??", "+=", "-=", "*=", "/=", "%=")) return s2
        }
        return src[pos].toString()
    }
}
