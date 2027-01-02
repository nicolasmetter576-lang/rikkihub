package me.rerere.rikkihub.data.ai

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.ApiKeyEntry
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.providers.deepseek.DEEPSEEK_TITLE_BUILTIN_PROVIDER_ID
import me.rerere.ai.provider.providers.deepseek.DeepSeekTitleCredentialSource
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.cli.AGY_CONTENT_SAFETY_ERROR
import me.rerere.rikkihub.data.cli.AGY_CONSTRUCTION_ERROR
import me.rerere.rikkihub.data.cli.AGY_EXECUTOR_ERROR
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.db.dao.UsageGroupRow
import me.rerere.rikkihub.data.db.dao.UsageRecordDAO
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.model.toMessageNode
import me.rerere.rikkihub.service.ConversationSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class DeepSeekTitleGeneratorTest {

    // ---------- 凭据解析 ----------

    @Test
    fun `resolveDeepSeekTitleSource prefers dedicated key and falls back to enabled official provider`() {
        val flashModel = Model(modelId = "deepseek-flash")
        val proxyProvider = ProviderSetting.OpenAI(
            name = "ThirdParty",
            baseUrl = "https://proxy.example.com/v1",
            apiKey = "sk-proxy",
            enabled = true,
        )
        val disabledOfficial = ProviderSetting.OpenAI(
            name = "DisabledDS",
            baseUrl = "https://api.deepseek.com/v1",
            apiKey = "sk-disabled",
            enabled = false,
        )
        val blankKeyOfficial = ProviderSetting.OpenAI(
            name = "BlankDS",
            baseUrl = "https://api.deepseek.com/v1",
            apiKeys = listOf(ApiKeyEntry(id = "k1", key = "sk-off", enabled = false)),
            enabled = true,
        )
        val activeOfficial = ProviderSetting.Claude(
            name = "OfficialClaudeDS",
            baseUrl = "https://api.deepseek.com/anthropic/v1",
            apiKey = "sk-official",
            enabled = true,
            models = listOf(flashModel),
        )

        // 专用 key 优先
        val withDedicated = resolveDeepSeekTitleSource(
            Settings(
                deepSeekTitleApiKey = " sk-dedicated ",
                providers = listOf(activeOfficial),
            )
        )
        assertNotNull(withDedicated)
        assertTrue(withDedicated!!.credentialSource is DeepSeekTitleCredentialSource.DedicatedKey)
        assertNull(withDedicated.borrowedProvider)
        assertNull(withDedicated.matchedModelId)

        // 留空时跳过中转/禁用/空 key，复用首个合法官方提供商并绑定唯一 deepseek-flash UUID
        val withFallback = resolveDeepSeekTitleSource(
            Settings(
                deepSeekTitleApiKey = "   ",
                providers = listOf(proxyProvider, disabledOfficial, blankKeyOfficial, activeOfficial),
            )
        )
        assertNotNull(withFallback)
        assertEquals(activeOfficial.id, withFallback!!.borrowedProvider?.id)
        assertEquals(flashModel.id.toString(), withFallback.matchedModelId)

        // 全不可用时返回 null
        assertNull(
            resolveDeepSeekTitleSource(
                Settings(
                    deepSeekTitleApiKey = "",
                    providers = listOf(proxyProvider, disabledOfficial, blankKeyOfficial),
                )
            )
        )
    }

    // ---------- 消息抽取与清洗 ----------

    @Test
    fun `selectMessagesForDeepSeekTitle skips system, synthetic, checkpoints and strips assistant rk-title only`() {
        val checkpoint = UIMessage.user("上文摘要").copy(isContextCheckpoint = true)
        val messages = listOf(
            UIMessage.system("你是赛博朋克黑客"),
            UIMessage.assistant("酒馆开场白"),
            checkpoint,
            UIMessage.user("请解释 <rk-title> 标签怎么用").copy(isSynthetic = false),
            UIMessage.user("合成注入").copy(isSynthetic = true),
            UIMessage.assistant("直接写在末尾即可。\n<rk-title>标签用法</rk-title>"),
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Image("data:image/png;base64,AA=="))),
        )

        val selected = selectMessagesForDeepSeekTitle(messages)
        assertEquals(2, selected.size)
        assertEquals(MessageRole.USER, selected[0].role)
        assertEquals("请解释 <rk-title> 标签怎么用", selected[0].text)
        assertEquals(MessageRole.ASSISTANT, selected[1].role)
        assertEquals("直接写在末尾即可。", selected[1].text)
    }

    // ---------- 截字兜底 ----------

    @Test
    fun `fallbackTruncatedTitle picks first real user message, collapses whitespace, and preserves emoji boundaries`() {
        val checkpoint = UIMessage.user("不要拿检查点当标题").copy(isContextCheckpoint = true)
        val messages = listOf(
            UIMessage.system("system"),
            UIMessage.assistant("你好，欢迎使用"),
            checkpoint,
            UIMessage.user("合成消息").copy(isSynthetic = true),
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Image("data:image/png;base64,AA=="))),
            UIMessage.user("  第一行\n\n   第二行🚀🎉测试超长标题截断边界情况  "),
            UIMessage.user("第二条用户消息"),
        )

        val fallback = fallbackTruncatedTitle(messages, maxCodePoints = 10)
        // "第一行 第二行🚀🎉测" = 10 个 Unicode 码点，不把 emoji 拆成半个代理对
        assertEquals("第一行 第二行🚀🎉测", fallback)
        assertEquals(10, fallback!!.codePointCount(0, fallback.length))

        // 纯图片会话无用户文本 → 返回 null
        assertNull(
            fallbackTruncatedTitle(
                listOf(
                    UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Image("data:image/png;base64,AA=="))),
                    UIMessage.assistant("这张图里有一只猫"),
                )
            )
        )
    }

    // ---------- 统计归属 ----------

    @Test
    fun `UsageStatsService labels builtin DeepSeek title provider cleanly instead of DELETED`() = runTest {
        val fakeDao = object : UsageRecordDAO {
            override fun observeRevision() = kotlinx.coroutines.flow.flowOf(1L)
            override suspend fun insert(record: me.rerere.rikkihub.data.db.entity.UsageRecordEntity) = Unit
            override fun observeConversationTokens(source: String, conversationId: String) = kotlinx.coroutines.flow.flowOf(0L)
            override suspend fun getGroupedUsage(format: String, since: Long) = listOf(
                UsageGroupRow(
                    bucket = "2026-12-06",
                    providerId = DEEPSEEK_TITLE_BUILTIN_PROVIDER_ID,
                    modelId = null,
                    modelName = "deepseek-flash",
                    source = UsageSource.TITLE.name,
                    requests = 1,
                    promptTokens = 40,
                    completionTokens = 1,
                    cachedTokens = 0,
                    totalTokens = 41,
                )
            )
            override suspend fun getRequestCountPerDay(source: String, since: Long) = emptyList<me.rerere.rikkihub.data.db.dao.UsageDayCount>()
            override suspend fun getAccountUsage(accountKey: String, from: Long, to: Long, wholeRequestsOnly: Boolean) = emptyList<UsageGroupRow>()
            override suspend fun deleteUsage(providerId: String?, modelId: String?) = Unit
            override suspend fun deleteSnapshots(prefix: String) = Unit
            override suspend fun insertSnapshot(snapshot: me.rerere.rikkihub.data.db.entity.QuotaSnapshotEntity) = Unit
            override suspend fun getLatestSnapshot(accountKey: String, window: String) = null
            override suspend fun getSnapshots(prefix: String, since: Long) = emptyList<me.rerere.rikkihub.data.db.entity.QuotaSnapshotEntity>()
            override suspend fun getLatestSnapshotsByPrefix(prefix: String) = emptyList<me.rerere.rikkihub.data.db.entity.QuotaSnapshotEntity>()
            override suspend fun pruneSnapshotsBefore(beforeMillis: Long) = 0
        }
        val service = UsageStatsService(fakeDao)
        // 即使存在第三方网关也配了同名 deepseek-flash，内置 DeepSeek 标题记录也不得被误归到第三方网关
        val thirdParty = ProviderSetting.OpenAI(
            name = "ThirdPartyGateway",
            baseUrl = "https://gateway.example/v1",
            models = listOf(Model(modelId = "deepseek-flash")),
        )
        val report = service.report(UsageRange.D7, providers = listOf(thirdParty))
        assertEquals(1, report.providers.size)
        val stat = report.providers.single()
        assertEquals(DEEPSEEK_TITLE_BUILTIN_PROVIDER_ID, stat.providerId)
        assertEquals("DeepSeek Title", stat.name)
        assertEquals(UsageProviderKind.OTHER, stat.kind)
    }

    // ---------- 会话标题任务去重、抢占与删除取消 ----------

    @Test
    fun `ConversationSession deduplicates auto title jobs, lets manual supersede, and cancels on cleanup`() = runTest {
        val convId = Uuid.random()
        val session = ConversationSession(
            id = convId,
            initial = Conversation.ofId(convId),
            scope = backgroundScope,
            onIdle = {},
        )
        val gate1 = CompletableDeferred<Unit>()
        val auto1 = launch(start = CoroutineStart.LAZY) { gate1.await() }
        val auto2 = launch(start = CoroutineStart.LAZY) { gate1.await() }

        assertTrue(session.registerTitleJob(auto1, replaceExisting = false))
        auto1.start()
        // 已有活跃自动标题任务 → 第二个自动任务被去重取消
        assertFalse(session.registerTitleJob(auto2, replaceExisting = false))
        assertTrue(auto2.isCancelled)

        // 手动重新生成 → 取消旧自动任务并接管
        val gateManual = CompletableDeferred<Unit>()
        val manual = launch(start = CoroutineStart.LAZY) { gateManual.await() }
        assertTrue(session.registerTitleJob(manual, replaceExisting = true))
        manual.start()
        assertTrue(auto1.isCancelled)
        assertTrue(manual.isActive)

        // 删除会话清理 → 取消在途标题任务
        session.cleanup()
        assertTrue(manual.isCancelled)

        // 清理后拒绝新任务
        val afterCleanup = launch(start = CoroutineStart.LAZY) {}
        assertFalse(session.registerTitleJob(afterCleanup, replaceExisting = true))
        assertTrue(afterCleanup.isCancelled)
    }

    // ---------- CLI 标题筛选（AGY 与自定义 CLI 兼容） ----------

    @Test
    fun `selectCliTitleMessages filters AGY stopReason and error candidates while preserving custom CLI marker semantics`() {
        val agyConversation = Conversation.ofId(
            id = Uuid.random(),
            messages = listOf(
                UIMessage.user("请解释错误原因").toMessageNode(),
                UIMessage.assistant("$AGY_CONTENT_SAFETY_ERROR.").toMessageNode(),
                UIMessage.assistant("$AGY_CONSTRUCTION_ERROR bad config").toMessageNode(),
                UIMessage.assistant("被拦截但带有正文的草稿").copy(stopReason = MessageStopReason.CONTENT_FILTER).toMessageNode(),
                UIMessage.assistant("输出截断草稿").copy(stopReason = MessageStopReason.MAX_TOKENS).toMessageNode(),
                UIMessage.assistant("正常回答：\n原文引用 $AGY_EXECUTOR_ERROR 示例").toMessageNode(),
            ),
        )
        val agySelected = selectCliTitleMessages(agyConversation, emptySet(), AGY_EXECUTOR_ERROR)
        assertEquals(2, agySelected.size)
        assertEquals("请解释错误原因", agySelected[0].toText())
        assertEquals("正常回答：\n原文引用 $AGY_EXECUTOR_ERROR 示例", agySelected[1].toText())

        // Non-AGY custom CLI keeps substring internalErrorMarker check and does not alter stopReason filtering.
        val customMarker = "CUSTOM_CLI_ERR:"
        val customConversation = Conversation.ofId(
            id = Uuid.random(),
            messages = listOf(
                UIMessage.user("帮我分析日志").toMessageNode(),
                UIMessage.assistant("前文\n$customMarker timeout").toMessageNode(),
                UIMessage.assistant("部分回答").copy(stopReason = MessageStopReason.MAX_TOKENS).toMessageNode(),
            ),
        )
        val customSelected = selectCliTitleMessages(customConversation, emptySet(), customMarker)
        assertEquals(2, customSelected.size)
        assertEquals("帮我分析日志", customSelected[0].toText())
        assertEquals("部分回答", customSelected[1].toText())
    }
}
