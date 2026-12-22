package me.rerere.rikkihub.data.cli

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.UsageAccumulator
import me.rerere.ai.core.UsageUpdate
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelPricing
import me.rerere.rikkihub.data.ai.UsageStatsService
import me.rerere.rikkihub.data.ai.UsageProviderKind
import me.rerere.rikkihub.data.ai.UsageRange
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.UsageAccountSlot
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.ai.UsageSource
import me.rerere.rikkihub.data.ai.UsageTag
import me.rerere.rikkihub.data.ai.UsageTestDAO
import org.junit.Assert.*
import org.junit.Test

class AntigravityCliUsageTest {
    @Test fun windowOccupancyDoesNotCountAsConsumption() {
        val window = Json.parseToJsonElement("""{"size":1048576,"used":135}""").jsonObject
        assertNull(window.cliUsage())
        val partial = Json.parseToJsonElement("""{"inputTokens":10,"cachedReadTokens":0}""").jsonObject
        assertEquals(UsageUpdate(promptTokens = 10, cachedTokens = 0), partial.cliUsage())
    }

    @Test fun cancellationAndFailureKeepOneActualUsagePerAttempt() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val dao = UsageTestDAO()
            val model = Model(modelId = "same-as-api")
            val cli = ProviderSetting.AntigravityCli(models = listOf(model))
            val provider = object : Provider<ProviderSetting.AntigravityCli> {
                override suspend fun listModels(providerSetting: ProviderSetting.AntigravityCli) = listOf(model)
                suspend fun reported() {
                    currentCoroutineContext()[UsageAccountSlot]!!.cliUsage = UsageAccumulator().apply {
                        update(UsageUpdate(promptTokens = 7))
                    }
                }
                override suspend fun generateText(providerSetting: ProviderSetting.AntigravityCli,
                    messages: List<UIMessage>, params: TextGenerationParams): TextGenerationResult {
                    reported()
                    throw CancellationException()
                }
                override suspend fun streamText(providerSetting: ProviderSetting.AntigravityCli,
                    messages: List<UIMessage>, params: TextGenerationParams) = flow<StreamChunk> {
                    reported()
                    emit(StreamChunk.Usage(UsageUpdate(promptTokens = 7)))
                    error("failed")
                }
            }
            val wrapped = UsageRecorder(dao, scope).wrap(provider, UsageTag(UsageSource.TITLE))
            val params = TextGenerationParams(model)
            assertTrue(runCatching { wrapped.generateText(cli, emptyList(), params) }.exceptionOrNull() is CancellationException)
            assertTrue(runCatching { wrapped.streamText(cli, emptyList(), params).toList() }.isFailure)
            assertEquals(2, dao.records.size)
            val api = ProviderSetting.OpenAI(models = listOf(Model(modelId = model.modelId, pricing = ModelPricing(12.0))))
            dao.rows = dao.records.map {
                me.rerere.rikkihub.data.db.dao.UsageGroupRow("2026-12", it.providerId, it.modelId, it.modelName, it.source,
                    1, it.promptTokens, it.completionTokens, it.cachedTokens, it.totalTokens, 1)
            }
            val summary = UsageStatsService(dao).report(UsageRange.ALL, listOf(cli, api))
            assertEquals(UsageProviderKind.CLI, summary.providers.single().kind)
            assertFalse(summary.models.single().priced)
            assertNull(summary.models.single().pricingProviderId)
            assertEquals(0L, summary.total.pricedTokens)
            assertEquals(2L, summary.total.incompleteRequests)
            dao.records.forEach {
                assertEquals(7L, it.promptTokens)
                assertFalse(it.usageComplete)
                assertEquals(cli.id.toString(), it.providerId)
                assertEquals("TITLE", it.source)
            }
        } finally { scope.cancel() }
    }

    @Test fun modelSwitchReplacesTheEffortCatalogBeforeExplicitEffortIsChecked() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val agent = AcpSessionChannelTest.FakeAgent(Json.parseToJsonElement(
            """{"agentCapabilities":{"_meta":{"antigravity":{"systemPrompt":{"append":true}}}}}"""
        ).jsonObject)
        val session = agent.session(scope)
        fun options(family: String, level: String) = Json.parseToJsonElement(
            """{"configOptions":[
                {"id":"model","type":"select","category":"model","currentValue":"$family",
                 "options":[{"value":"small"},{"value":"large"}]},
                {"id":"effort","type":"select","category":"thought_level","currentValue":"$level",
                 "options":${if (family == "small") """[{"value":"low"}]""" else """[{"value":"medium"},{"value":"high"}]"""}}]}"""
        ).jsonObject
        try {
            session.initialize()
            val channel = session.open(null, "/workspace", null).channel
            channel.applySessionState(options("small", "low"))
            val selecting = async(Dispatchers.IO) { channel.selectCliModel("large", "high") }
            val model = agent.next { it.str("method") == "session/set_config_option" }
            assertEquals("model", model.obj("params")?.str("configId"))
            agent.reply(model.getValue("id"), options("large", "medium"))
            val effort = agent.next { it.str("method") == "session/set_config_option" }
            assertEquals("high", effort.obj("params")?.str("value"))
            agent.reply(effort.getValue("id"), options("large", "high"))
            assertEquals("high", selecting.await()?.currentValue)
            val rejected = async(Dispatchers.IO) { runCatching { channel.selectCliModel("large", "low") } }
            val unsupported = agent.next { it.str("method") == "session/set_config_option" }
            assertEquals("low", unsupported.obj("params")?.str("value"))
            agent.reply(unsupported.getValue("id"), options("large", "high"))
            assertTrue(rejected.await().isFailure)
            assertTrue(agent.received.isEmpty())
        } finally {
            session.close()
            scope.cancel()
        }
    }

    @Test fun simultaneousFreshChannelsNeverMixAndCancelledPromptStillReportsUsage() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val agent = AcpSessionChannelTest.FakeAgent()
        val session = agent.session(scope)
        try {
            session.initialize()
            val a = session.open(null, "/workspace", null).channel
            val b = session.open(null, "/workspace", null).channel
            assertNotEquals(a.sessionId, b.sessionId)
            val received = mutableListOf<JsonObject>()
            val answers = mutableListOf<String>()
            val cancelled = async(Dispatchers.IO) {
                a.providerPrompt(emptyList(), { fail("other reply crossed over") }, received::add) { AcpPermissionOutcome.Cancelled }
            }
            val aRequest = agent.next { it.str("method") == "session/prompt" }
            val complete = async(Dispatchers.IO) {
                b.providerPrompt(emptyList(), { answers += it.obj("content")!!.str("text")!! }, {}) { AcpPermissionOutcome.Cancelled }
            }
            val bRequest = agent.next { it.str("method") == "session/prompt" }
            cancelled.cancel()
            agent.next { it.str("method") == "session/cancel" }
            agent.update(b.sessionId, "only b")
            agent.reply(bRequest.getValue("id"), Json.parseToJsonElement("""{"stopReason":"end_turn"}""").jsonObject)
            agent.reply(aRequest.getValue("id"), Json.parseToJsonElement("""{"stopReason":"cancelled","usage":{"inputTokens":4}}""").jsonObject)
            cancelled.join()
            assertEquals("end_turn", complete.await().stopReason)
            assertEquals(listOf("only b"), answers)
            assertEquals(4, received.single().cliUsage()?.promptTokens)
        } finally {
            session.close()
            scope.cancel()
        }
    }
}
