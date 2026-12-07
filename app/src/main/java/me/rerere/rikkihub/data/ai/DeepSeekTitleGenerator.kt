package me.rerere.rikkihub.data.ai

import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.effectiveApiKeyEntries
import me.rerere.ai.provider.providers.deepseek.DEEPSEEK_TITLE_BUILTIN_PROVIDER_ID
import me.rerere.ai.provider.providers.deepseek.DEEPSEEK_TITLE_DEFAULT_MODEL
import me.rerere.ai.provider.providers.deepseek.DeepSeekTitleClient
import me.rerere.ai.provider.providers.deepseek.DeepSeekTitleCredentialSource
import me.rerere.ai.provider.providers.deepseek.DeepSeekTitleMessage
import me.rerere.ai.provider.providers.deepseek.DeepSeekTitleOutcome
import me.rerere.ai.provider.providers.deepseek.isDeepSeekOfficialHost
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.stripMessageTitle
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Conversation

private const val MAX_TITLE_MESSAGE_WINDOW = 4
private const val MAX_TITLE_MESSAGE_CODE_POINTS = 300
internal const val DEFAULT_FALLBACK_TITLE_CODE_POINTS = 18

internal data class ResolvedDeepSeekTitleSource(
    val credentialSource: DeepSeekTitleCredentialSource,
    val borrowedProvider: ProviderSetting?,
    val matchedModelId: String?,
)

/**
 * 解析方案一凭据来源：
 * 1. 优先使用设置页填写的专用 DeepSeek API Key；
 * 2. 留空时按提供商列表顺序复用首个已启用、指向官方 `api.deepseek.com` 且拥有启用非空 Key 的提供商。
 */
internal fun resolveDeepSeekTitleSource(settings: Settings): ResolvedDeepSeekTitleSource? {
    val dedicated = settings.deepSeekTitleApiKey.trim()
    if (dedicated.isNotEmpty()) {
        return ResolvedDeepSeekTitleSource(
            credentialSource = DeepSeekTitleCredentialSource.DedicatedKey(dedicated),
            borrowedProvider = null,
            matchedModelId = null,
        )
    }

    val provider = settings.providers.firstOrNull { candidate ->
        if (!candidate.enabled) return@firstOrNull false
        val baseUrl = when (candidate) {
            is ProviderSetting.OpenAI -> candidate.baseUrl
            is ProviderSetting.Claude -> candidate.baseUrl
            else -> return@firstOrNull false
        }
        isDeepSeekOfficialHost(baseUrl) &&
            candidate.effectiveApiKeyEntries().any { it.enabled && it.key.isNotBlank() }
    } ?: return null

    val matchedModelId = provider.models
        .filter { it.modelId == DEEPSEEK_TITLE_DEFAULT_MODEL }
        .singleOrNull()
        ?.id
        ?.toString()

    return ResolvedDeepSeekTitleSource(
        credentialSource = DeepSeekTitleCredentialSource.BorrowedProvider(provider),
        borrowedProvider = provider,
        matchedModelId = matchedModelId,
    )
}

/**
 * 从当前选中分支抽取给 DeepSeek 原生标题引擎的对话摘录：
 * - 跳过 system、tool、synthetic 与压缩检查点（检查点 role 也是 USER，必须排除）；
 * - 仅取纯文本 part，清除助手回复尾部的 `<rk-title>` 标签，保留用户原文；
 * - 先过滤空项再取最近窗口，按 Unicode 码点截断，最后归一化角色交替顺序。
 */
internal fun selectMessagesForDeepSeekTitle(
    messages: List<UIMessage>,
    maxWindow: Int = MAX_TITLE_MESSAGE_WINDOW,
    maxCodePointsPerMessage: Int = MAX_TITLE_MESSAGE_CODE_POINTS,
): List<DeepSeekTitleMessage> {
    val nonEmpty = messages.mapNotNull { message ->
        if (message.isSynthetic || message.isContextCheckpoint) return@mapNotNull null
        if (message.role != MessageRole.USER && message.role != MessageRole.ASSISTANT) return@mapNotNull null
        val rawText = message.toText()
        val text = if (message.role == MessageRole.ASSISTANT) {
            rawText.stripMessageTitle()
        } else {
            rawText
        }.trim()
        if (text.isEmpty()) return@mapNotNull null
        DeepSeekTitleMessage(
            role = message.role,
            text = truncateByCodePoints(text, maxCodePointsPerMessage),
        )
    }
    if (nonEmpty.isEmpty()) return emptyList()
    return DeepSeekTitleClient.normalizeConversationMessages(nonEmpty.takeLast(maxWindow))
}

/**
 * 截字兜底：扫描当前分支的**第一条**非空用户文本（跳过检查点与合成消息），
 * 折叠换行与多余空白后按 Unicode 码点截取前 [maxCodePoints] 字，避免截断表情符号。
 * 没有任何用户文本（如纯图片会话）时返回 null，保留原题或空题。
 */
internal fun fallbackTruncatedTitle(
    messages: List<UIMessage>,
    maxCodePoints: Int = DEFAULT_FALLBACK_TITLE_CODE_POINTS,
): String? {
    val firstUserText = messages.firstNotNullOfOrNull { message ->
        if (message.role != MessageRole.USER || message.isSynthetic || message.isContextCheckpoint) {
            return@firstNotNullOfOrNull null
        }
        message.toText()
            .replace(WHITESPACE_RUN_REGEX, " ")
            .trim()
            .takeIf { it.isNotEmpty() }
    } ?: return null
    return truncateByCodePoints(firstUserText, maxCodePoints).trim().takeIf { it.isNotEmpty() }
}

internal fun truncateByCodePoints(text: String, maxCodePoints: Int): String {
    if (maxCodePoints <= 0) return ""
    if (text.codePointCount(0, text.length) <= maxCodePoints) return text
    return text.substring(0, text.offsetByCodePoints(0, maxCodePoints))
}

internal suspend fun executeDeepSeekNativeTitle(
    providerManager: ProviderManager,
    usageRecorder: UsageRecorder?,
    conversation: Conversation,
    source: ResolvedDeepSeekTitleSource,
    messages: List<DeepSeekTitleMessage>,
): DeepSeekTitleOutcome {
    val startedAt = System.currentTimeMillis()
    val outcome = providerManager.deepSeekTitleClient.generateTitle(
        messages = messages,
        credentialSource = source.credentialSource,
        beforeBillableCall = {
            source.borrowedProvider?.let { usageRecorder?.spendGuard?.check(it) }
        },
    )
    val providerId = source.borrowedProvider?.id?.toString() ?: DEEPSEEK_TITLE_BUILTIN_PROVIDER_ID
    outcome.usages.forEach { usageEntry ->
        usageRecorder?.recordDirectUsage(
            source = UsageSource.TITLE,
            providerId = providerId,
            modelId = source.matchedModelId,
            modelName = DEEPSEEK_TITLE_DEFAULT_MODEL,
            assistantId = conversation.assistantId,
            conversationId = conversation.id,
            usage = usageEntry.usage,
            accountKey = usageEntry.credentialId,
            startedAt = startedAt,
            onRecorded = source.borrowedProvider?.let { borrowed ->
                { usageRecorder.spendGuard?.evaluate(borrowed) }
            },
        )
    }
    return outcome
}

private val WHITESPACE_RUN_REGEX = Regex("\\s+")
