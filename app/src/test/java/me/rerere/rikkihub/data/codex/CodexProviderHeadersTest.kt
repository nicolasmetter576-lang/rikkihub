package me.rerere.rikkihub.data.codex

import java.io.File
import java.util.Base64
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.*
import me.rerere.ai.provider.providers.openai.CodexExplicitFailureException
import me.rerere.ai.provider.providers.openai.CodexExplicitFailureKind
import me.rerere.ai.provider.providers.openai.IMAGE_GENERATION_FAILED_FINISH_REASON
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.ai.UsageSource
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class CodexProviderHeadersTest {
    private val account = CodexAccount("id", name = "test", chatgptAccountId = "account", accessToken = "token",
        refreshToken = "unused", expiresAt = Long.MAX_VALUE, catalogAt = System.currentTimeMillis(),
        models = listOf(CodexCapability("m", "M", listOf("low", "high"))))
    private val setting = ProviderSetting.Codex(customHeaders = listOf(
        CustomHeader("X-Provider", "provider"), CustomHeader("X-Override", "provider"),
        CustomHeader("Authorization", "wrong"), CustomHeader("ChatGPT-Account-Id", "wrong"),
        CustomHeader("originator", "wrong"), CustomHeader("OpenAI-Beta", "wrong"), CustomHeader("User-Agent", "wrong"),
    ))
    private val scope = AppScope()
    private val captured = mutableListOf<Request>()
    private val answer = """{"type":"message","id":"a","phase":"final_answer","role":"assistant","status":"completed","content":[{"type":"output_text","text":"abc","annotations":[{"type":"url_citation","url":"https://example.org","title":"Source"}]}]}"""
    private val terminal = """{"type":"response.completed","response":{"id":"r","model":"m","status":"completed","output":[$answer]}}"""
    private val delta = """{"type":"response.output_text.delta","item_id":"a","delta":"ab"}"""
    private val done = """{"type":"response.output_item.done","output_index":0,"item":$answer}"""
    private var frames = listOf(delta, done, terminal)
    private val client = OkHttpClient.Builder().addInterceptor { chain ->
        captured += chain.request()
        val catalog = chain.request().url.encodedPath.endsWith("/models")
        val data = if (catalog) """{"models":[{"slug":"m","visibility":"list"}]}"""
            else frames.joinToString("") { "data: $it\n\n" }
        Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            .body(data.toResponseBody((if (catalog) "application/json" else "text/event-stream").toMediaType())).build()
    }.build()
    private val repo = CodexAccountRepository(CodexAccountState(listOf(account)), client, Json) {}
    private val provider = CodexProvider(client, repo, Json, scope)
    private val params = TextGenerationParams(Model("m"), reasoningLevel = ReasoningLevel.MAX,
        customHeaders = listOf(CustomHeader("x-override", "request"), CustomHeader("authorization", "bad")))

    @After fun close() = scope.cancel()

    private fun assertAuth(request: Request) {
        assertEquals("provider", request.header("X-Provider"))
        assertEquals(listOf("Bearer token"), request.headers.values("Authorization"))
        assertEquals(listOf("account"), request.headers.values("ChatGPT-Account-Id"))
        assertEquals(listOf("codex_cli_rs"), request.headers.values("originator"))
        assertEquals(listOf("responses=experimental"), request.headers.values("OpenAI-Beta"))
        assertTrue(request.header("User-Agent")!!.contains(CodexProvider.CLIENT_VERSION))
    }

    @Test fun catalogDoesNotMoveCursorAndOwnsAuthentication() = runBlocking {
        assertEquals("m", provider.listModels(setting).single().modelId)
        assertAuth(captured.single())
        assertEquals(CodexProvider.CLIENT_VERSION, captured.single().url.queryParameter("client_version"))
        assertEquals(0, repo.preferences.value.nextAccountIndex)
    }

    @Test fun bothInterfacesUseOneStreamAndKeepPhaseAndCitation() = runBlocking {
        val input = listOf(UIMessage.user("test"))
        val result = provider.generateText(setting, input, params)
        val text = result.message.parts.filterIsInstance<UIMessagePart.Text>().single()
        assertEquals("abc", text.text)
        assertEquals(JsonPrimitive("final_answer"), text.metadata?.get("phase"))
        assertEquals(1, result.message.annotations.size)
        provider.streamText(setting, input, params).toList()
        assertEquals(2, captured.size)
        for (request in captured) {
            assertAuth(request)
            assertEquals(listOf("request"), request.headers.values("X-Override"))
            assertEquals(params.sessionId, request.header("X-Session-ID"))
            assertEquals("text/event-stream", request.header("Accept"))
        }
        val body = provider.buildCodexBody(setting, account, input + result.message, params, false)
        assertTrue(body["input"].toString().contains("final_answer"))
        assertEquals(JsonPrimitive("high"), body["reasoning"]!!.jsonObject["effort"])
    }

    @Test fun terminalOnlyAndEarlyEofAreDistinct() = runBlocking {
        frames = listOf(terminal)
        val input = listOf(UIMessage.user("test"))
        assertEquals("r", provider.generateText(setting, input, params).id)
        frames = listOf(delta)
        val error = runCatching { provider.generateText(setting, input, params) }.exceptionOrNull()
        assertTrue(error.toString(), error is CodexProvider.DeliveryUncertain)
        assertEquals(2, captured.size)
    }

    @Test fun originalImageAndAudioStayInOneUserItem() {
        val image = UIMessagePart.Image("data:image/png;base64,QQ==", originalDetail = true)
        val audio = UIMessagePart.Audio("data:audio/wav;base64,Qg==")
        val message = UIMessage.user("hello").copy(parts = listOf(UIMessagePart.Text("hello"), image, audio))
        val body = provider.buildCodexBody(setting, account, listOf(message), params, true)
        val input = body["input"].toString()
        assertTrue(input.contains("data:audio/wav;base64,Qg=="))
        assertTrue(input.contains("original"))
        assertTrue(input.contains("hello"))
        assertEquals(JsonPrimitive("priority"), body["service_tier"])
    }

    @Test fun devinAdapterStillPropagatesHeaders() {
        val path = "app/src/main/java/me/rerere/rikkihub/data/devin/DevinProvider.kt"
        val devin = sequenceOf(File(path), File("../$path")).first { it.isFile }.readText()
        assertTrue(devin.contains("customHeaders = providerSetting.mergeCustomHeaders(),"))
        assertTrue(devin.contains("customHeaders = providerSetting.mergeCustomHeaders(params.customHeaders),"))
    }

    @Test fun liteReasoningAdjudicationRespectsPolicySummaryAndCustomBody() {
        val liteCap = CodexCapability("gpt-6-lite", "Lite", efforts = listOf("low", "high"), summary = true, useResponsesLite = true)
        val liteNoSummaryCap = liteCap.copy(summary = false)
        val nonLiteCap = liteCap.copy(useResponsesLite = false)
        val unknownLiteCap = liteCap.copy(useResponsesLite = null)
        val liteAccount = account.copy(models = listOf(liteCap))
        val imageModel = Model("gpt-6-lite", abilities = listOf(ModelAbility.REASONING), tools = setOf(BuiltInTools.ImageGeneration))
        val input = listOf(UIMessage.user("draw a cat"))

        // Lite + PREFER -> omits app effort (HIGH and OFF->low), keeps summary & include, imageAutoEffort = true
        val preferHigh = provider.buildCodexRequest(
            setting, liteAccount, input,
            TextGenerationParams(imageModel, reasoningLevel = ReasoningLevel.HIGH),
            fast = false, imagePolicy = CodexImagePolicy.PREFER,
        )
        assertNull(preferHigh.effort)
        assertTrue(preferHigh.imageAutoEffort)
        assertNull(preferHigh.body["reasoning"]!!.jsonObject["effort"])
        assertEquals(JsonPrimitive("auto"), preferHigh.body["reasoning"]!!.jsonObject["summary"])
        assertEquals(listOf(JsonPrimitive("reasoning.encrypted_content")), preferHigh.body["include"]!!.jsonArray.toList())

        val preferOffMappedToLow = provider.buildCodexRequest(
            setting, liteAccount, input,
            TextGenerationParams(imageModel, reasoningLevel = ReasoningLevel.OFF),
            fast = false, imagePolicy = CodexImagePolicy.PREFER,
        )
        assertNull(preferOffMappedToLow.effort)
        assertTrue(preferOffMappedToLow.imageAutoEffort)

        // Lite + PREFER + summary=false -> drops empty reasoning object while preserving include
        val preferNoSummary = provider.buildCodexRequest(
            setting, account.copy(models = listOf(liteNoSummaryCap)), input,
            TextGenerationParams(imageModel, reasoningLevel = ReasoningLevel.HIGH),
            fast = false, imagePolicy = CodexImagePolicy.PREFER,
        )
        assertNull(preferNoSummary.body["reasoning"])
        assertNotNull(preferNoSummary.body["include"])
        assertTrue(preferNoSummary.imageAutoEffort)

        // Lite + MODEL (follow) -> preserves app effort, imageAutoEffort = false
        val followModel = provider.buildCodexRequest(
            setting, liteAccount, input,
            TextGenerationParams(imageModel, reasoningLevel = ReasoningLevel.HIGH),
            fast = false, imagePolicy = CodexImagePolicy.MODEL,
        )
        assertEquals("high", followModel.effort)
        assertFalse(followModel.imageAutoEffort)
        assertEquals(JsonPrimitive("high"), followModel.body["reasoning"]!!.jsonObject["effort"])

        // Lite + PREFER + explicit customBody reasoning.effort -> preserves user value, imageAutoEffort = false
        val customEffort = provider.buildCodexRequest(
            setting, liteAccount, input,
            TextGenerationParams(
                imageModel,
                reasoningLevel = ReasoningLevel.HIGH,
                customBody = listOf(CustomBody("reasoning", buildJsonObject { put("effort", "medium") })),
            ),
            fast = false, imagePolicy = CodexImagePolicy.PREFER,
        )
        assertEquals("medium", customEffort.effort)
        assertFalse(customEffort.imageAutoEffort)
        assertEquals(JsonPrimitive("medium"), customEffort.body["reasoning"]!!.jsonObject["effort"])

        // Lite + PREFER + customBody removing image_generation tool or tool_choice=none -> keeps effort
        val customToolsRemoved = provider.buildCodexRequest(
            setting, liteAccount, input,
            TextGenerationParams(
                imageModel,
                reasoningLevel = ReasoningLevel.HIGH,
                customBody = listOf(CustomBody("tools", JsonArray(emptyList()))),
            ),
            fast = false, imagePolicy = CodexImagePolicy.PREFER,
        )
        assertEquals("high", customToolsRemoved.effort)
        assertFalse(customToolsRemoved.imageAutoEffort)

        val customToolChoiceNone = provider.buildCodexRequest(
            setting, liteAccount, input,
            TextGenerationParams(
                imageModel,
                reasoningLevel = ReasoningLevel.HIGH,
                customBody = listOf(CustomBody("tool_choice", JsonPrimitive("none"))),
            ),
            fast = false, imagePolicy = CodexImagePolicy.PREFER,
        )
        assertEquals("high", customToolChoiceNone.effort)
        assertFalse(customToolChoiceNone.imageAutoEffort)

        // Non-Lite (false or null) + PREFER -> keeps effort, imageAutoEffort = false
        for (cap in listOf(nonLiteCap, unknownLiteCap)) {
            val built = provider.buildCodexRequest(
                setting, account.copy(models = listOf(cap)), input,
                TextGenerationParams(imageModel, reasoningLevel = ReasoningLevel.HIGH),
                fast = false, imagePolicy = CodexImagePolicy.PREFER,
            )
            assertEquals("high", built.effort)
            assertFalse(built.imageAutoEffort)
        }
    }

    @Test fun stream401RefreshRebuildsBodyAndReceiptWithoutKillingApprovedTrial() = runBlocking {
        val imageModel = Model("gpt-6-lite", abilities = listOf(ModelAbility.REASONING), tools = setOf(BuiltInTools.ImageGeneration))
        val initialAcc = account.copy(
            accessToken = "expired-tok",
            refreshToken = "refresh-tok",
            planType = null,
            models = listOf(CodexCapability("gpt-6-lite", "Lite", efforts = listOf("low", "high"), summary = true, useResponsesLite = false)),
        )
        val freeJwt = listOf(
            "{}",
            """{"https://api.openai.com/auth":{"chatgpt_account_id":"account","chatgpt_plan_type":"free"}}""",
            "sig",
        ).joinToString(".") { Base64.getUrlEncoder().withoutPadding().encodeToString(it.encodeToByteArray()) }

        val postedBodies = mutableListOf<String>()
        var responsesAttempt = 0
        lateinit var localRepo: CodexAccountRepository
        val localClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            if (req.url.encodedPath == "/oauth/token") {
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("""{"access_token":"$freeJwt","refresh_token":"refresh-2","expires_in":3600}""".toResponseBody("application/json".toMediaType()))
                    .build()
            } else {
                val buf = okio.Buffer()
                req.body!!.writeTo(buf)
                postedBodies += buf.readUtf8()
                if (responsesAttempt++ == 0) {
                    // Simulate catalog update arriving before/with refresh so rebuilt body sees useResponsesLite=true
                    runBlocking {
                        localRepo.catalog(
                            initialAcc,
                            listOf(CodexCapability("gpt-6-lite", "Lite", efforts = listOf("low", "high"), summary = true, useResponsesLite = true)),
                            System.currentTimeMillis() + 1000,
                        )
                    }
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized")
                        .body("""{"error":{"code":"token_expired","message":"expired"}}""".toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    val data = listOf(delta, done, terminal).joinToString("") { "data: $it\n\n" }
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(data.toResponseBody("text/event-stream".toMediaType()))
                        .build()
                }
            }
        }.build()
        localRepo = CodexAccountRepository(CodexAccountState(listOf(initialAcc)), localClient, Json) {}
        val localProvider = CodexProvider(localClient, localRepo, Json, scope)
        val task = CodexTask(
            owner = "conv-1",
            source = UsageSource.CHAT,
            session = "conv-1",
            turn = CodexTurn(
                id = "run-1",
                key = initialAcc.key,
                model = imageModel.modelId,
                pinned = true,
                fast = false,
                contextLength = 8000,
                modelUuid = imageModel.id.toString(),
                imageGeneration = CodexImagePolicy.PREFER,
                approvedImageTrial = "${initialAcc.key}/${imageModel.id}/image_generation_plan",
            ),
        ).apply { executedTool = true }

        val chunks = withContext(task) {
            localProvider.streamText(
                setting,
                listOf(UIMessage.user("draw")),
                TextGenerationParams(imageModel, reasoningLevel = ReasoningLevel.HIGH),
            ).toList()
        }
        assertTrue(chunks.any { it is StreamChunk.Finish })
        assertEquals(2, postedBodies.size)
        val firstReasoning = Json.parseToJsonElement(postedBodies[0]).jsonObject["reasoning"]!!.jsonObject
        val secondReasoning = Json.parseToJsonElement(postedBodies[1]).jsonObject["reasoning"]!!.jsonObject
        assertEquals(JsonPrimitive("high"), firstReasoning["effort"])
        assertNull(secondReasoning["effort"])
        assertEquals(JsonPrimitive("auto"), secondReasoning["summary"])
        assertEquals(true, task.receipt?.imageAutoEffort)
        assertNull(task.receipt?.effort)
        assertEquals("free", localRepo.byKey(initialAcc.key).planType)
        assertTrue(task.executedTool)
    }

    @Test fun partialImageFailurePassesThroughWhileOtherIncompleteThrowsAnd400DoesNotDenyModel() = runBlocking {
        // 1. Partial image failure (1 good image + 1 failed image) emits incomplete:image_generation_failed and does NOT throw
        val partialCompleted = """{"type":"response.completed","response":{"id":"r-partial","model":"m","status":"completed","output":[{"type":"image_generation_call","id":"img-1","status":"completed","result":"QQ=="},{"type":"image_generation_call","id":"img-2","status":"failed"}]}}"""
        frames = listOf(partialCompleted)
        val partialChunks = provider.streamText(setting, listOf(UIMessage.user("two cats")), params).toList()
        val finish = partialChunks.filterIsInstance<StreamChunk.Finish>().single()
        assertEquals(IMAGE_GENERATION_FAILED_FINISH_REASON, finish.finishReason)

        // 2. Other incomplete reasons still throw IllegalStateException
        frames = listOf("""{"type":"response.incomplete","response":{"id":"r-inc","status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"output":[]}}""")
        val incompleteError = runCatching {
            provider.streamText(setting, listOf(UIMessage.user("hello")), params).toList()
        }.exceptionOrNull()
        assertTrue(incompleteError is IllegalStateException)

        // 3. HTTP 400 complexity / image_generation_user_error does NOT add to deniedModels or invalidate account, and redacts raw data URL
        val errClient = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(400).message("Bad Request")
                .body("""{"error":{"type":"image_generation_user_error","code":"invalid_value","param":"complexity","message":"Invalid complexity for data:image/png;base64,ABCDEF123456"}}""".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val errRepo = CodexAccountRepository(CodexAccountState(listOf(account)), errClient, Json) {}
        val errProvider = CodexProvider(errClient, errRepo, Json, scope)
        val err = runCatching {
            errProvider.streamText(setting, listOf(UIMessage.user("draw")), params).toList()
        }.exceptionOrNull() as HttpException
        assertEquals(400, err.statusCode)
        assertTrue(err.message!!.contains("image_generation_user_error"))
        assertTrue(err.message!!.contains("param=complexity"))
        assertFalse(err.message!!.contains("ABCDEF123456"))
        assertTrue(errRepo.byKey(account.key).deniedModels.isEmpty())
        assertEquals(account.tokenStatus, errRepo.byKey(account.key).tokenStatus)
        assertNotEquals(CodexTokenStatus.INVALID, errRepo.byKey(account.key).tokenStatus)
    }

    @Test fun historicalContextInputImageIsBlockedOnNoVisionAccountBeforeHttp() = runBlocking {
        val noVisionAccount = account.copy(
            models = listOf(CodexCapability("m", "M", efforts = listOf("low", "high"), image = false)),
        )
        val noVisionRepo = CodexAccountRepository(CodexAccountState(listOf(noVisionAccount)), client, Json) {}
        val noVisionProvider = CodexProvider(client, noVisionRepo, Json, scope)
        val task = CodexTask(
            owner = "c1",
            source = UsageSource.CHAT,
            session = "c1",
            turn = CodexTurn("r1", noVisionAccount.key, "m", pinned = true, fast = false, contextLength = 4000),
        )
        val historyWithAssistantImage = listOf(
            UIMessage.user("draw a cat"),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Image("data:image/png;base64,QQ=="))),
            UIMessage.user("make it blue"),
        )
        val err = runCatching {
            withContext(task) {
                noVisionProvider.streamText(setting, historyWithAssistantImage, params).toList()
            }
        }.exceptionOrNull() as CodexSelectionError
        assertEquals(listOf("image"), err.reasons)
        assertTrue(captured.isEmpty())
    }

    @Test fun p12Stream401RefreshToFreeReverifiesImageTrialWithoutSendingRetryOrAdvancingCursor() = runBlocking {
        val imageModel = Model("gpt-6-lite", abilities = listOf(ModelAbility.REASONING), tools = setOf(BuiltInTools.ImageGeneration))
        val initialAcc = account.copy(
            accessToken = "expired-tok",
            refreshToken = "refresh-tok",
            planType = null,
            models = listOf(CodexCapability("gpt-6-lite", "Lite", efforts = listOf("low", "high"), summary = true, useResponsesLite = true)),
        )
        val freeJwt = listOf(
            "{}",
            """{"https://api.openai.com/auth":{"chatgpt_account_id":"account","chatgpt_plan_type":"free"}}""",
            "sig",
        ).joinToString(".") { Base64.getUrlEncoder().withoutPadding().encodeToString(it.encodeToByteArray()) }

        var responseCalls = 0
        val localClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            if (req.url.encodedPath == "/oauth/token") {
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("""{"access_token":"$freeJwt","refresh_token":"refresh-2","expires_in":3600}""".toResponseBody("application/json".toMediaType()))
                    .build()
            } else {
                responseCalls++
                if (responseCalls == 1) {
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized")
                        .body("""{"error":{"code":"token_expired","message":"expired"}}""".toResponseBody("application/json".toMediaType()))
                        .build()
                } else {
                    val data = listOf(delta, done, terminal).joinToString("") { "data: $it\n\n" }
                    Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(data.toResponseBody("text/event-stream".toMediaType()))
                        .build()
                }
            }
        }.build()
        val localRepo = CodexAccountRepository(CodexAccountState(listOf(initialAcc)), localClient, Json) {}
        val localProvider = CodexProvider(localClient, localRepo, Json, scope)
        val unapprovedTask = CodexTask(
            owner = "conv-p12",
            source = UsageSource.CHAT,
            session = "conv-p12",
            turn = CodexTurn(
                id = "run-p12",
                key = initialAcc.key,
                model = imageModel.modelId,
                pinned = false,
                fast = false,
                contextLength = 8000,
                modelUuid = imageModel.id.toString(),
                imageGeneration = CodexImagePolicy.PREFER,
                approvedImageTrial = null,
            ),
        )

        val err = runCatching {
            withContext(unapprovedTask) {
                localProvider.streamText(
                    setting,
                    listOf(UIMessage.user("draw a cat")),
                    TextGenerationParams(imageModel, reasoningLevel = ReasoningLevel.HIGH),
                ).toList()
            }
        }.exceptionOrNull() as CodexSelectionError
        assertEquals(listOf("trial"), err.reasons)
        assertEquals("${initialAcc.key}/${imageModel.id}/$CODEX_IMAGE_PLAN_REASON", err.trial)
        assertEquals("Must block BEFORE retry HTTP call", 1, responseCalls)
        assertEquals(0, localRepo.preferences.value.nextAccountIndex)
        assertEquals("free", localRepo.byKey(initialAcc.key).planType)

        // Auxiliary task (e.g., TITLE) on the same Free account with imageModel MUST NOT throw interactive trial
        val auxTask = CodexTask(owner = "conv-p12", source = UsageSource.TITLE, session = "conv-p12")
        val auxChunks = withContext(auxTask) {
            localProvider.streamText(
                setting,
                listOf(UIMessage.user("title this")),
                TextGenerationParams(imageModel),
            ).toList()
        }
        assertTrue(auxChunks.any { it is StreamChunk.Finish })
    }

    @Test fun p19ContentFilterAndPostReceiveErrorPreserveStructuredExplicitFailureAndRedactionAndStripPreviews() = runBlocking {
        // 1. incomplete:content_filter throws structured CodexExplicitFailureException(CONTENT_REJECTED)
        frames = listOf("""{"type":"response.incomplete","response":{"id":"r-cf","status":"incomplete","incomplete_details":{"reason":"content_filter"},"output":[]}}""")
        val cfErr = runCatching {
            provider.streamText(setting, listOf(UIMessage.user("blocked")), params).toList()
        }.exceptionOrNull() as CodexExplicitFailureException
        assertEquals(CodexExplicitFailureKind.CONTENT_REJECTED, cfErr.kind)

        // 2. Post-receive SSE error preserves HttpException + CodexExplicitFailureException cause chain
        frames = listOf(
            delta,
            """{"type":"error","error":{"code":"content_policy_violation","message":"Blocked by safety policy"}}""",
        )
        val postReceiveErr = runCatching {
            provider.streamText(setting, listOf(UIMessage.user("blocked after delta")), params).toList()
        }.exceptionOrNull() as IllegalStateException
        val causeChain = generateSequence<Throwable>(postReceiveErr) { it.cause }.toList()
        assertTrue("Must retain HttpException cause", causeChain.any { it is HttpException })
        assertTrue(
            "Must retain CodexExplicitFailureException(CONTENT_REJECTED) cause",
            causeChain.any { it is CodexExplicitFailureException && it.kind == CodexExplicitFailureKind.CONTENT_REJECTED },
        )

        // 3. codexHttpError redacts data URI, bare base64, revised_prompt and chatgpt_account_id while keeping safe structured fields + explicit cause
        val bareBase64 = "A".repeat(96) + "=="
        val errClient = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(400).message("Bad Request")
                .body(
                    """{"error":{"type":"image_generation_user_error","code":"invalid_value","param":"complexity","message":"Bad param with data:image/png;base64,SECRET_MEDIA_123 and $bareBase64 and {\"revised_prompt\":\"secret prompt text\",\"chatgpt_account_id\":\"acct_secret_99\"} and revised_prompt: secret plain prompt, chatgpt_account_id=acct_plain_88"}}"""
                        .toResponseBody("application/json".toMediaType())
                )
                .build()
        }.build()
        val errRepo = CodexAccountRepository(CodexAccountState(listOf(account)), errClient, Json) {}
        val errProvider = CodexProvider(errClient, errRepo, Json, scope)
        val httpErr = runCatching {
            errProvider.streamText(setting, listOf(UIMessage.user("draw")), params).toList()
        }.exceptionOrNull() as HttpException
        val msg = httpErr.message!!
        assertTrue(msg.contains("image_generation_user_error"))
        assertTrue(msg.contains("invalid_value"))
        assertTrue(msg.contains("param=complexity"))
        assertFalse(msg.contains("SECRET_MEDIA_123"))
        assertFalse(msg.contains(bareBase64))
        assertFalse(msg.contains("secret prompt text"))
        assertFalse(msg.contains("acct_secret_99"))
        assertFalse(msg.contains("secret plain prompt"))
        assertFalse(msg.contains("acct_plain_88"))
        val explicitCause = httpErr.cause as? CodexExplicitFailureException
        assertNotNull("HTTP 400 explicit image/param rejection must attach CodexExplicitFailureException cause", explicitCause)
        assertEquals(CodexExplicitFailureKind.IMAGE_GENERATION_FAILED, explicitCause!!.kind)

        // 4. generateText strips temporary image previews on partial image failure
        frames = listOf(
            """{"type":"response.output_text.delta","item_id":"a","delta":"done"}""",
            """{"type":"response.output_item.done","output_index":0,"item":{"type":"message","id":"a","phase":"final_answer","role":"assistant","status":"completed","content":[{"type":"output_text","text":"done"}]}}""",
            """{"type":"response.image_generation_call.partial_image","item_id":"img-fail","output_index":1,"partial_image_index":0,"partial_image_b64":"QQ=="}""",
            """{"type":"response.completed","response":{"id":"r-partial-gen","model":"m","status":"completed","output":[{"type":"message","id":"a","phase":"final_answer","role":"assistant","status":"completed","content":[{"type":"output_text","text":"done"}]},{"type":"image_generation_call","id":"img-fail","status":"failed"}]}}""",
        )
        val generated = provider.generateText(setting, listOf(UIMessage.user("draw")), params)
        assertEquals(IMAGE_GENERATION_FAILED_FINISH_REASON, generated.finishReason)
        assertTrue(
            "generateText must strip temporary image previews",
            generated.message.parts.filterIsInstance<UIMessagePart.Image>().isEmpty(),
        )
        assertEquals("done", generated.message.parts.filterIsInstance<UIMessagePart.Text>().single().text)
    }

    @Test fun cP1AToolAndUsageLimitErrorsThrowNonRetryablePreservingCauseChain() = runBlocking {
        // 1. 429 usage_limit_reached throws NonRetryableException keeping HttpException(429) cause
        val limitClient = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(429).message("Too Many Requests")
                .body("""{"error":{"type":"usage_limit_reached","message":"Weekly limit reached"}}""".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val limitRepo = CodexAccountRepository(CodexAccountState(listOf(account)), limitClient, Json) {}
        val limitProvider = CodexProvider(limitClient, limitRepo, Json, scope)
        val limitErr = runCatching {
            limitProvider.streamText(setting, listOf(UIMessage.user("hi")), params).toList()
        }.exceptionOrNull()
        assertTrue("Expected NonRetryableException, got $limitErr", limitErr is CodexProvider.NonRetryableException)
        val limitHttp = generateSequence<Throwable>(limitErr) { it.cause }.filterIsInstance<HttpException>().firstOrNull()
        assertEquals(429, limitHttp?.statusCode)

        // 2. Post-tool 503 throws NonRetryableException keeping HttpException(503) cause
        val tool503Client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(503).message("Service Unavailable")
                .body("""{"error":{"message":"overloaded"}}""".toResponseBody("application/json".toMediaType()))
                .build()
        }.build()
        val tool503Repo = CodexAccountRepository(CodexAccountState(listOf(account)), tool503Client, Json) {}
        val tool503Provider = CodexProvider(tool503Client, tool503Repo, Json, scope)
        val executedTask = CodexTask(
            owner = "c1",
            source = UsageSource.CHAT,
            session = "c1",
            turn = CodexTurn("r1", account.key, "m", pinned = true, fast = false, contextLength = 4000),
        ).apply { executedTool = true }
        val toolErr = runCatching {
            withContext(executedTask) {
                tool503Provider.streamText(setting, listOf(UIMessage.user("after tool")), params).toList()
            }
        }.exceptionOrNull()
        assertTrue("Expected NonRetryableException after executedTool, got $toolErr", toolErr is CodexProvider.NonRetryableException)
        val toolHttp = generateSequence<Throwable>(toolErr) { it.cause }.filterIsInstance<HttpException>().firstOrNull()
        assertEquals(503, toolHttp?.statusCode)
    }

    @Test fun cP1BToolContinuation401RefreshToFreeReverifiesImageTrialAndBlocksSecondRequest() = runBlocking {
        val imageModel = Model("gpt-6-lite", abilities = listOf(ModelAbility.REASONING), tools = setOf(BuiltInTools.ImageGeneration))
        val initialAcc = account.copy(
            accessToken = "expired-tok",
            refreshToken = "refresh-tok",
            planType = null,
            models = listOf(CodexCapability("gpt-6-lite", "Lite", efforts = listOf("low", "high"), summary = true, useResponsesLite = true)),
        )
        val freeJwt = listOf(
            "{}",
            """{"https://api.openai.com/auth":{"chatgpt_account_id":"account","chatgpt_plan_type":"free"}}""",
            "sig",
        ).joinToString(".") { Base64.getUrlEncoder().withoutPadding().encodeToString(it.encodeToByteArray()) }

        var responseCalls = 0
        val localClient = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            if (req.url.encodedPath == "/oauth/token") {
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body("""{"access_token":"$freeJwt","refresh_token":"refresh-2","expires_in":3600}""".toResponseBody("application/json".toMediaType()))
                    .build()
            } else {
                responseCalls++
                Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(401).message("Unauthorized")
                    .body("""{"error":{"code":"token_expired","message":"expired"}}""".toResponseBody("application/json".toMediaType()))
                    .build()
            }
        }.build()
        val localRepo = CodexAccountRepository(CodexAccountState(listOf(initialAcc)), localClient, Json) {}
        val localProvider = CodexProvider(localClient, localRepo, Json, scope)
        val toolContinuationTask = CodexTask(
            owner = "conv-p1b",
            source = UsageSource.CHAT,
            session = "conv-p1b",
            turn = CodexTurn(
                id = "run-p1b",
                key = initialAcc.key,
                model = imageModel.modelId,
                pinned = false,
                fast = false,
                contextLength = 8000,
                modelUuid = imageModel.id.toString(),
                imageGeneration = CodexImagePolicy.PREFER,
                approvedImageTrial = null,
            ),
        ).apply { executedTool = true }

        val err = runCatching {
            withContext(toolContinuationTask) {
                localProvider.streamText(
                    setting,
                    listOf(UIMessage.user("continue after tool")),
                    TextGenerationParams(imageModel, reasoningLevel = ReasoningLevel.HIGH),
                ).toList()
            }
        }.exceptionOrNull() as CodexSelectionError
        assertEquals(listOf("trial"), err.reasons)
        assertEquals("${initialAcc.key}/${imageModel.id}/$CODEX_IMAGE_PLAN_REASON", err.trial)
        assertEquals("Tool continuation 401 refresh to Free MUST block before 2nd HTTP request", 1, responseCalls)

        // Standalone streamText (task == null) on Free account with image_generation must also block before HTTP
        val standaloneErr = runCatching {
            localProvider.streamText(
                setting,
                listOf(UIMessage.user("standalone draw")),
                TextGenerationParams(imageModel),
            ).toList()
        }.exceptionOrNull() as CodexSelectionError
        assertEquals(listOf("trial"), standaloneErr.reasons)
        assertEquals("Standalone Free request must block before HTTP", 1, responseCalls)
    }

    @Test fun cP1HTopLevel403ClassifiesContentRejectedAndHttpErrorUses7FieldWhitelistRedaction() = runBlocking {
        val errClient = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(403).message("Forbidden")
                .body(
                    """{"code":"content_policy_violation","message":"Blocked {\"type\":\"image_generation_call\",\"id\":\"im_http_secret_1\",\"status\":\"failed\",\"output_format\":\"png\",\"result\":\"QQ==\",\"revised_prompt\":\"secret http prompt\"}"}"""
                        .toResponseBody("application/json".toMediaType())
                )
                .build()
        }.build()
        val errRepo = CodexAccountRepository(CodexAccountState(listOf(account)), errClient, Json) {}
        val errProvider = CodexProvider(errClient, errRepo, Json, scope)

        val err = runCatching {
            errProvider.streamText(setting, listOf(UIMessage.user("draw")), params).toList()
        }.exceptionOrNull() as HttpException
        assertEquals(403, err.statusCode)
        val explicit = err.cause as? CodexExplicitFailureException
        assertNotNull("Top-level 403 content_policy_violation must attach CodexExplicitFailureException", explicit)
        assertEquals(CodexExplicitFailureKind.CONTENT_REJECTED, explicit!!.kind)
        assertEquals("content_policy_violation", explicit.errorCode)

        val msg = err.message.orEmpty()
        assertTrue(msg.contains("content_policy_violation"))
        assertTrue(msg.contains("output_format"))
        assertFalse("Short result in image_generation_call must be stripped: $msg", msg.contains("QQ=="))
        assertFalse("Proprietary id in image_generation_call must be stripped: $msg", msg.contains("im_http_secret_1"))
        assertFalse("revised_prompt must be stripped: $msg", msg.contains("secret http prompt"))
    }
}
