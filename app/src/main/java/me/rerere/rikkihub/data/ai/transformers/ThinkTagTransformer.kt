package me.rerere.rikkihub.data.ai.transformers

import me.rerere.ai.ui.ThinkTagClosedCache
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.transformThinkTags as aiTransformThinkTags
import kotlin.time.Clock
import kotlin.time.Instant

// 部分供应商不会返回reasoning parts, 所以需要这个transformer
object ThinkTagTransformer : OutputMessageTransformer {
    private val closedCache = ThinkTagClosedCache()

    internal fun clearCache() {
        closedCache.clear()
    }

    override suspend fun visualTransform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return messages.aiTransformThinkTags(
            now = Clock.System.now(),
            generationFinished = false,
            closedCache = closedCache,
        )
    }

    override suspend fun onGenerationFinish(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> {
        return messages.aiTransformThinkTags(
            now = Clock.System.now(),
            generationFinished = true,
            closedCache = null,
        )
    }
}

internal fun List<UIMessage>.transformThinkTags(
    now: Instant,
    generationFinished: Boolean,
): List<UIMessage> = aiTransformThinkTags(
    now = now,
    generationFinished = generationFinished,
    closedCache = null,
)
