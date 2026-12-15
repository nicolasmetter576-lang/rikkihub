package me.rerere.rikkihub.data.ai

import me.rerere.ai.core.TokenUsage

/** Only a verified suffix is appended. The original draft is never rewritten. */
internal class TextContinuation private constructor(val anchor: String) {
    val instruction = "The previous response hit its output limit. Continue the text without tools. " +
        "Begin by repeating exactly its last ${anchor.codePointCount(0, anchor.length)} Unicode code points, " +
        "including whitespace, then write the continuation immediately."

    fun suffix(candidate: String, reason: String?): String? {
        val finish = reason?.trim()?.lowercase()
        if (finish !in outputLimits && finish !in completed) return null
        if (!candidate.startsWith(anchor) || candidate.indexOf(anchor, 1) >= 0) return null
        return candidate.substring(anchor.length).takeIf { it.isNotBlank() && !it.first().isLowSurrogate() }
    }

    companion object {
        private val outputLimits = setOf("max_tokens", "length", "max_output_tokens", "incomplete:max_output_tokens")
        private val completed = setOf("stop", "end_turn", "completed", "stop_sequence")

        fun plan(
            draft: String,
            reason: String?,
            usage: TokenUsage?,
            outputLimit: Int?,
            contextLimit: Long?,
            used: Long? = null,
        ): TextContinuation? {
            val finish = reason?.trim()?.lowercase()
            if (finish !in outputLimits || usage == null || usage.completionTokens <= 0 || contextLimit == null) return null
            // OpenAI-compatible gateways also report "length" for a full context window.
            if (finish == "length" && outputLimit != usage.completionTokens) return null
            val occupied = maxOf(used ?: 0, usage.totalTokens.toLong(), usage.promptTokens.toLong() + usage.completionTokens)
            if (used == null && usage.promptTokens <= 0 || occupied >= contextLimit || draft.isBlank()) return null
            if (draft.last().isHighSurrogate() || draft.last() == '\uFFFD') return null
            val size = minOf(32, draft.codePointCount(0, draft.length))
            val start = draft.offsetByCodePoints(draft.length, -size)
            val anchor = draft.substring(start)
            if (draft.indexOf(anchor) != start) return null
            val plan = TextContinuation(anchor)
            val extra = plan.instruction.toByteArray().size + maxOf(outputLimit ?: 0, usage.completionTokens).toLong()
            return plan.takeIf { contextLimit - occupied > extra }
        }
    }
}
