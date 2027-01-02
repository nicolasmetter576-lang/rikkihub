package me.rerere.rikkihub.data.distill

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.rerere.ai.core.TokenUsage
import me.rerere.ai.core.UsageUpdate
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.MessageStopReason
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.rikkihub.data.ai.ScriptedProvider
import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.ai.UsageTestDAO
import me.rerere.rikkihub.data.ai.testChatModel
import me.rerere.rikkihub.data.cli.AgyProviderAttempt
import me.rerere.rikkihub.data.cli.CliContentSafetyException
import me.rerere.rikkihub.data.cli.CliContextBudgetException
import me.rerere.rikkihub.data.cli.CliOutputTruncatedException
import me.rerere.rikkihub.data.cli.CliSourceException
import me.rerere.rikkihub.data.cli.CliStepLimitException
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.model.Assistant
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.uuid.Uuid

class DistillGenerationTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val usage = DistillJobUsage(promptTokens = 120, completionTokens = 45, totalTokens = 165)
    private val unverifiedReceipt = DistillInputReceipt(status = DistillReceiptStatus.UNVERIFIED, attempted = true)
    private val emptyNotices = DistillAgyNotices()

    private fun assertSameOutcomeIgnoringRawFinish(
        expected: DistillGenerationOutcome,
        actual: DistillGenerationOutcome,
        label: String,
    ) {
        assertEquals("$label: status", expected.status, actual.status)
        assertEquals("$label: visibleText", expected.visibleText, actual.visibleText)
        assertEquals("$label: stopReason", expected.stopReason, actual.stopReason)
        assertEquals("$label: outputConfirmed", expected.outputConfirmed, actual.outputConfirmed)
        assertEquals("$label: usage", expected.usage, actual.usage)
        assertEquals("$label: receipt", expected.receipt, actual.receipt)
        assertEquals("$label: notices", expected.notices, actual.notices)
        assertEquals("$label: transport", expected.transport, actual.transport)
        assertEquals("$label: errorCode", expected.errorCode, actual.errorCode)
        assertEquals("$label: errorHttpStatus", expected.errorHttpStatus, actual.errorHttpStatus)
        assertEquals("$label: canRetryNonStream", expected.canRetryNonStream, actual.canRetryNonStream)
        assertEquals("$label: canAutoApplyFirstExtract", expected.canAutoApplyFirstExtract, actual.canAutoApplyFirstExtract)
    }

    @Test
    fun contentSafetyExceptionMatchesNormalContentFilterFinishFieldByField() {
        val wrappedInGeneric = CliSourceException("maximum context length exceeded")
            .apply { initCause(CliContentSafetyException()) }
        val wrappedInRuntime = IllegalStateException("wrapper", CliContentSafetyException())

        for (visible in listOf("已生成的可读正文片段", "", "   \n")) {
            val fromFinish = DistillGeneration.classifyOutcome(
                visibleText = visible,
                finishReasonRaw = "content_filter",
                receivedFinishChunk = true,
                usage = usage,
                receipt = unverifiedReceipt,
                notices = emptyNotices,
                transport = DistillTransportMode.AGY_STREAM,
                error = null,
            )
            val expectedStatus = if (visible.isNotBlank()) DistillJobStatus.PARTIAL else DistillJobStatus.FAILED
            assertEquals(expectedStatus, fromFinish.status)
            assertEquals(MessageStopReason.CONTENT_FILTER, fromFinish.stopReason)
            assertEquals(DistillErrorCodes.CONTENT_FILTERED, fromFinish.errorCode)
            assertFalse(fromFinish.outputConfirmed)
            assertFalse(fromFinish.canRetryNonStream)
            assertFalse(fromFinish.canAutoApplyFirstExtract)

            for ((name, err) in listOf(
                "direct" to CliContentSafetyException(),
                "wrappedInCliSourceWithContextPhrase" to wrappedInGeneric,
                "wrappedInRuntime" to wrappedInRuntime,
            )) {
                val fromError = DistillGeneration.classifyOutcome(
                    visibleText = visible,
                    finishReasonRaw = null,
                    receivedFinishChunk = false,
                    usage = usage,
                    receipt = unverifiedReceipt,
                    notices = emptyNotices,
                    transport = DistillTransportMode.AGY_STREAM,
                    error = err,
                )
                assertNull("$name must keep finishReasonRaw null", fromError.finishReasonRaw)
                assertSameOutcomeIgnoringRawFinish(fromFinish, fromError, "$name(visible='${visible.trim()}')")
            }
        }
    }

    @Test
    fun outputTruncatedExceptionMatchesNormalMaxTokensFinishFieldByField() {
        val wrapped = CliSourceException("outer").apply { initCause(CliOutputTruncatedException()) }
        for (visible in listOf("半截文风总结", "")) {
            val fromFinish = DistillGeneration.classifyOutcome(
                visibleText = visible,
                finishReasonRaw = "max_tokens",
                receivedFinishChunk = true,
                usage = usage,
                receipt = unverifiedReceipt,
                notices = emptyNotices,
                transport = DistillTransportMode.AGY_STREAM,
                error = null,
            )
            assertEquals(DistillJobStatus.TRUNCATED, fromFinish.status)
            assertEquals(MessageStopReason.MAX_TOKENS, fromFinish.stopReason)
            assertEquals(DistillErrorCodes.OUTPUT_TRUNCATED, fromFinish.errorCode)
            assertFalse(fromFinish.outputConfirmed)
            assertFalse(fromFinish.canRetryNonStream)
            assertFalse(fromFinish.canAutoApplyFirstExtract)

            for ((name, err) in listOf("direct" to CliOutputTruncatedException(), "wrapped" to wrapped)) {
                val fromError = DistillGeneration.classifyOutcome(
                    visibleText = visible,
                    finishReasonRaw = null,
                    receivedFinishChunk = false,
                    usage = usage,
                    receipt = unverifiedReceipt,
                    notices = emptyNotices,
                    transport = DistillTransportMode.AGY_STREAM,
                    error = err,
                )
                assertNull(fromError.finishReasonRaw)
                assertSameOutcomeIgnoringRawFinish(fromFinish, fromError, "$name(visible='$visible')")
            }
        }
    }

    @Test
    fun stepLimitExceptionMatchesNormalStepLimitFinishFieldByField() {
        val wrapped = IllegalStateException("outer", CliStepLimitException())
        for (visible in listOf("已产出部分分析", "")) {
            val fromFinish = DistillGeneration.classifyOutcome(
                visibleText = visible,
                finishReasonRaw = "max_turn_requests",
                receivedFinishChunk = true,
                usage = usage,
                receipt = unverifiedReceipt,
                notices = emptyNotices,
                transport = DistillTransportMode.AGY_STREAM,
                error = null,
            )
            val expectedStatus = if (visible.isNotBlank()) DistillJobStatus.PARTIAL else DistillJobStatus.FAILED
            val expectedCode = if (visible.isNotBlank()) null else DistillErrorCodes.STEP_LIMIT_REACHED
            assertEquals(expectedStatus, fromFinish.status)
            assertEquals(MessageStopReason.STEP_LIMIT, fromFinish.stopReason)
            assertEquals(expectedCode, fromFinish.errorCode)
            assertFalse(fromFinish.outputConfirmed)
            assertFalse(fromFinish.canRetryNonStream)
            assertFalse(fromFinish.canAutoApplyFirstExtract)

            for ((name, err) in listOf("direct" to CliStepLimitException(), "wrapped" to wrapped)) {
                val fromError = DistillGeneration.classifyOutcome(
                    visibleText = visible,
                    finishReasonRaw = null,
                    receivedFinishChunk = false,
                    usage = usage,
                    receipt = unverifiedReceipt,
                    notices = emptyNotices,
                    transport = DistillTransportMode.AGY_STREAM,
                    error = err,
                )
                assertNull(fromError.finishReasonRaw)
                assertSameOutcomeIgnoringRawFinish(fromFinish, fromError, "$name(visible='$visible')")
            }
        }
    }

    @Test
    fun contextBudgetExceptionMapsToContextBudgetExceededAndNeverAutoApplies() {
        val wrapped = CliSourceException("outer").apply { initCause(CliContextBudgetException()) }
        for ((name, err) in listOf("direct" to CliContextBudgetException(), "wrapped" to wrapped)) {
            val classified = DistillGeneration.classifyError(err, DistillTransportMode.AGY_STREAM)
            assertEquals(name, DistillErrorCodes.CONTEXT_BUDGET_EXCEEDED, classified.errorCode)
            assertFalse(name, classified.isTruncation)
            assertFalse(name, classified.canRetryNonStream)

            val outcome = DistillGeneration.classifyOutcome(
                visibleText = "",
                finishReasonRaw = null,
                receivedFinishChunk = false,
                usage = usage,
                receipt = unverifiedReceipt,
                notices = emptyNotices,
                transport = DistillTransportMode.AGY_STREAM,
                error = err,
            )
            assertEquals(DistillJobStatus.FAILED, outcome.status)
            assertEquals(DistillErrorCodes.CONTEXT_BUDGET_EXCEEDED, outcome.errorCode)
            assertFalse(outcome.outputConfirmed)
            assertFalse(outcome.canRetryNonStream)
            assertFalse(outcome.canAutoApplyFirstExtract)
        }
    }

    @Test
    fun executeMessagesPreservesSensitivePrivacyAndHandlesSafetyResetUnverifiedReceiptAndCancellation() = runBlocking {
        val model = testChatModel()
        val providerSetting = ProviderSetting.AntigravityCli(
            id = ProviderSetting.AntigravityCli.ID,
            models = listOf(model),
            hostId = "local",
        )
        val assistant = Assistant(chatModelId = model.id)
        val settings = Settings(providers = listOf(providerSetting), assistants = listOf(assistant), chatModelId = model.id)
        val ready = DistillGeneration.resolveTarget(settings) as DistillModelResolution.Ready
        assertTrue("Distill must remain sensitiveContent = true", ready.target.params.sensitiveContent)

        val messageInput = DistillGeneration.MessageInput(
            messages = listOf(UIMessage.user("提炼这段素材")),
            sourceMessageId = Uuid.random(),
            sourceText = "素材正文",
        )

        fun managerWith(block: suspend (AgyProviderAttempt?, TextGenerationParams) -> Flow<StreamChunk>): ProviderManager {
            val provider = object : Provider<ProviderSetting> by ScriptedProvider(ArrayDeque()) {
                override suspend fun streamText(
                    providerSetting: ProviderSetting,
                    messages: List<UIMessage>,
                    params: TextGenerationParams,
                ): Flow<StreamChunk> {
                    val attempt = currentCoroutineContext()[AgyProviderAttempt]
                    return block(attempt, params)
                }
            }
            return ProviderManager(OkHttpClient(), tempFolder.newFolder()).apply {
                registerProvider("antigravity_cli", provider)
            }
        }

        // 1. Streaming visible text followed by CliContentSafetyException -> PARTIAL + CONTENT_FILTER, privacy intact.
        val usageDao = UsageTestDAO()
        val usageScope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        val usageRecorder = UsageRecorder(usageDao, usageScope)
        try {
            var observedAttempt: AgyProviderAttempt? = null
            val safetyOutcome = DistillGeneration.executeMessages(
                target = ready.target,
                assembled = messageInput,
                providerManager = managerWith { attempt, params ->
                    observedAttempt = attempt
                    assertTrue(params.sensitiveContent)
                    assertNull(attempt?.conversationId)
                    assertFalse(attempt?.allowGlobalArchive ?: true)
                    flow {
                        attempt?.writing()
                        emit(StreamChunk.Usage(UsageUpdate(promptTokens = 80, completionTokens = 15, totalTokens = 95)))
                        emit(StreamChunk.TextDelta("1", "前段可见总结"))
                        throw CliContentSafetyException()
                    }
                },
                usageRecorder = usageRecorder,
            )
            assertTrue("AGY distill attempt must be installed in coroutine context", observedAttempt != null)
            assertEquals(DistillJobStatus.PARTIAL, safetyOutcome.status)
            assertEquals("前段可见总结", safetyOutcome.visibleText)
            assertEquals(MessageStopReason.CONTENT_FILTER, safetyOutcome.stopReason)
            assertEquals(DistillErrorCodes.CONTENT_FILTERED, safetyOutcome.errorCode)
            assertFalse(safetyOutcome.outputConfirmed)
            assertFalse(safetyOutcome.canRetryNonStream)
            assertFalse(safetyOutcome.canAutoApplyFirstExtract)
            assertEquals(
                DistillJobUsage(promptTokens = 80, completionTokens = 15, totalTokens = 95, state = DistillUsageState.COMPLETE),
                safetyOutcome.usage,
            )

            // 2. Reset drops stale attempt text, keeps usage isolated to request 2, and UNVERIFIED receipt does NOT block COMPLETED adoption.
            val unverifiedSuccess = DistillGeneration.executeMessages(
                target = ready.target,
                assembled = messageInput,
                providerManager = managerWith { attempt, _ ->
                    flow {
                        attempt?.writing()
                        emit(StreamChunk.TextDelta("1", "旧试探文本"))
                        emit(StreamChunk.Usage(UsageUpdate(promptTokens = 50)))
                        emit(StreamChunk.Reset)
                        emit(StreamChunk.TextDelta("2", "最终完整提炼"))
                        emit(StreamChunk.Usage(UsageUpdate(completionTokens = 25)))
                        emit(StreamChunk.Finish("end_turn", "req-1", model.modelId))
                    }
                },
                usageRecorder = usageRecorder,
            )
            assertEquals(DistillJobStatus.COMPLETED, unverifiedSuccess.status)
            assertEquals("最终完整提炼", unverifiedSuccess.visibleText)
            assertEquals(DistillReceiptStatus.UNVERIFIED, unverifiedSuccess.receipt.status)
            assertTrue(unverifiedSuccess.outputConfirmed)
            assertTrue(unverifiedSuccess.canAutoApplyFirstExtract)
            assertEquals(
                DistillJobUsage(promptTokens = 50, completionTokens = 25, totalTokens = 75, state = DistillUsageState.COMPLETE),
                unverifiedSuccess.usage,
            )
            // Verify real per-request usage isolation across both executions via UsageRecorder DAO (no cross-request bleed).
            assertEquals(2, usageDao.records.size)
            assertEquals(80L, usageDao.records[0].promptTokens)
            assertEquals(15L, usageDao.records[0].completionTokens)
            assertEquals(95L, usageDao.records[0].totalTokens)
            assertEquals(50L, usageDao.records[1].promptTokens)
            assertEquals(25L, usageDao.records[1].completionTokens)
            assertEquals(75L, usageDao.records[1].totalTokens)

            // 3. CancellationException must propagate directly (never swallowed into FAILED).
            val capture = DistillAttemptCapture()
            val cancelErr = runCatching {
                DistillGeneration.executeMessages(
                    target = ready.target,
                    assembled = messageInput,
                    providerManager = managerWith { _, _ ->
                        flow {
                            emit(StreamChunk.TextDelta("1", "取消前文本"))
                            throw CancellationException("user cancelled")
                        }
                    },
                    usageRecorder = usageRecorder,
                    capture = capture,
                )
            }.exceptionOrNull()
            assertTrue("Expected CancellationException, got $cancelErr", cancelErr is CancellationException)
            assertEquals("取消前文本", capture.visibleText)
        } finally {
            usageScope.cancel()
        }
    }
}
