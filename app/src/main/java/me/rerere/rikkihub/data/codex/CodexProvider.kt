package me.rerere.rikkihub.data.codex

import android.os.Build
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.GenerationTrace
import me.rerere.ai.provider.GenerationTrace.Companion.generationCalls
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.TextRequestCapture.Companion.captureTextRequest
import me.rerere.ai.provider.providers.openai.CodexEvents
import me.rerere.ai.provider.providers.openai.ResponseAPI
import me.rerere.ai.provider.stream.SseEvent
import me.rerere.ai.ui.CodexReceipt
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.StreamChunkHandler
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.configureSessionHeaders
import me.rerere.ai.util.mergeCustomHeaders
import me.rerere.ai.util.parseRetryAfterMillis
import me.rerere.ai.util.streamingJsonObjectBody
import me.rerere.ai.util.tagSensitiveIf
import me.rerere.common.http.SseEvent as SseEventRaw
import me.rerere.common.http.await
import me.rerere.common.http.sseFlow
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.ai.UsageAccountSlot
import me.rerere.rikkihub.data.ai.UsageSource
import me.rerere.rikkihub.data.ai.quotaReadings
import me.rerere.rikkihub.data.ai.reportUsageAccount
import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody.Companion.asResponseBody

class CodexProvider internal constructor(
    private val client: OkHttpClient,
    internal val repository: CodexAccountRepository,
    private val json: Json,
    private val scope: AppScope,
    internal val sessions: CodexSessions? = null,
    internal val sockets: CodexSockets = CodexSockets(client, scope),
    generationPool: ConnectionPool = GenerationTrace.newPool(),
) : Provider<ProviderSetting.Codex> {

    private val directoryLock = kotlinx.coroutines.sync.Mutex()

    override suspend fun listModels(providerSetting: ProviderSetting.Codex): List<Model> =
        withContext(Dispatchers.IO) {
            refreshCatalog(providerSetting, forced = true)
            val enabled = repository.accounts.value.filter { it.enabled }
            enabled.flatMap { it.models }.filter { it.listed }.groupBy { it.slug }.map { (slug, group) ->
                Model(
                    modelId = slug,
                    displayName = group.first().name,
                    inputModalities = if (group.any { it.image }) listOf(Modality.TEXT, Modality.IMAGE) else listOf(Modality.TEXT),
                    codexManualContext = false,
                    contextLength = group.mapNotNull { it.context }.maxOrNull()
                        ?: me.rerere.ai.provider.DEFAULT_MODEL_CONTEXT_LENGTH,
                    abilities = buildList {
                        add(ModelAbility.TOOL)
                        if (group.any { it.efforts.isNotEmpty() || it.summary == true }) add(ModelAbility.REASONING)
                    },
                )
            }
        }

    internal suspend fun refreshCatalog(providerSetting: ProviderSetting.Codex, forced: Boolean = false) =
        directoryLock.withLock {
            val enabled = repository.accounts.value.filter { it.enabled && it.tokenStatus != CodexTokenStatus.INVALID }
            var successes = 0
            for (candidate in enabled) {
                val started = System.currentTimeMillis()
                if (!forced && started - candidate.catalogAt in 0 until 3_600_000L) continue
                var account = candidate
                try {
                    account = repository.fresh(candidate)
                    var models = fetchCatalog(providerSetting, account)
                    if (models == null) {
                        account = repository.fresh(account, rejected = true)
                        models = fetchCatalog(providerSetting, account)
                    }
                    repository.catalog(account, checkNotNull(models), started)
                    successes++
                } catch (cancel: kotlinx.coroutines.CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    repository.catalog(account, null, started)
                }
            }
            if (forced && successes == 0) error("Codex model catalog unavailable")
        }

    private suspend fun fetchCatalog(
        providerSetting: ProviderSetting.Codex,
        account: CodexAccount,
    ): List<CodexCapability>? = withContext(Dispatchers.IO) {
        val request = Request.Builder()
                .url("$CODEX_API_BASE/models?client_version=$CLIENT_VERSION")
                .headers(providerSetting.mergeCustomHeaders())
                .codexHeaders(account)
                .get()
                .build()
        client.newCall(request).await().use {
            if (it.code == 401) return@use null
            check(it.isSuccessful) { "Codex catalog HTTP ${it.code}" }
            parseCodexModels(json.parseToJsonElement(it.body.string()).jsonObject)
        }
    }

    internal suspend fun prepare(
        setting: ProviderSetting.Codex,
        conversation: String,
        runId: String,
        model: Model,
        parts: List<UIMessagePart>,
        resume: Boolean = false,
    ): CodexTurn {
        val dialog = sessions?.get(conversation) ?: CodexDialog()
        val previous = dialog.turn?.takeIf { (resume || it.id == runId) && it.modelUuid == model.id.toString() }
        refreshCatalog(setting)
        val fast = !dialog.normalOnce && (previous?.fast ?: (model.id.toString() in dialog.fast))
        val requested = (if (previous == null) dialog else dialog.copy(search = previous.search)).modelFor(model)
        val turn = try {
            repository.select(CodexRequirements(requested, fast, parts), previous?.id ?: runId,
                previous?.key ?: dialog.account, task = false, approvedTrial = dialog.approvedTrial)
                .let { selected ->
                    selected.copy(
                        pinned = previous?.pinned ?: (dialog.account != null),
                        search = if (previous == null) dialog.search else previous.search,
                        contextLength = if (resume && previous != null) previous.contextLength else selected.contextLength,
                    )
                }
        } catch (e: CodexSelectionError) {
            sessions?.edit(conversation) {
                it.copy(conflict = e.reasons.joinToString(), turn = previous?.copy(paused = true), trial = e.trial)
            }
            throw e
        }
        sessions?.edit(conversation) { it.copy(turn = turn, normalOnce = false, conflict = null, trial = null, approvedTrial = null) }
        return turn
    }

    private suspend fun selectAccount(
        providerSetting: ProviderSetting.Codex,
        params: TextGenerationParams,
        messages: List<UIMessage>,
    ): CodexAccount {
        val task = currentCoroutineContext()[CodexTask]
            ?: currentCoroutineContext()[UsageAccountSlot]?.codexTask
        val owner = task?.owner
        val turn = task?.turn ?: run {
            val dialog = owner?.let { sessions?.get(it) }
            val auxiliary = task?.source in setOf(UsageSource.COMPRESSION, UsageSource.TITLE, UsageSource.SUGGESTION)
            val main = dialog?.turn
            val key = main?.takeIf { it.pinned && (auxiliary || task?.source == UsageSource.SUBAGENT || task?.source == UsageSource.BOARD) }?.key
                ?: dialog?.account
            refreshCatalog(providerSetting)
            repository.select(
                CodexRequirements(params.model, false, messages.lastOrNull()?.parts.orEmpty()),
                task?.session ?: java.util.UUID.randomUUID().toString(), key, task = true,
                preferred = if (auxiliary) main?.key else null,
            ).also { selected ->
                if (task != null) {
                    task.turn = selected
                    sessions?.track(task, selected)
                }
            }
        }
        val account = repository.byKey(turn.key)
        if (!account.isAvailable()) throw CodexSelectionError(listOf("account"))
        return repository.fresh(account).also {
            if (!it.isAvailable()) throw CodexSelectionError(listOf("account"))
        }
    }

    override suspend fun generateText(
        providerSetting: ProviderSetting.Codex,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): TextGenerationResult {
        val handler = StreamChunkHandler(params.model)
        val base = listOf(UIMessage.user(""))
        var finish: StreamChunk.Finish? = null
        streamText(providerSetting, messages, params).collect {
            handler.ingest(base, it)
            if (it is StreamChunk.Finish) finish = it
        }
        val terminal = checkNotNull(finish)
        return TextGenerationResult(
            id = terminal.responseId.orEmpty(), model = terminal.model ?: params.model.modelId,
            message = handler.snapshot().last(), usage = handler.usage, hasCompleteUsage = handler.hasCompleteUsage,
            finishReason = terminal.finishReason, conversationTitle = terminal.conversationTitle,
        )
    }

    private class Delivery(val account: CodexAccount, val slot: UsageAccountSlot?) {
        @Volatile var sent = false
    }

    private val transport by lazy {
        client.newBuilder()
            .retryOnConnectionFailure(false)
            .followRedirects(false)
            .eventListener(object : EventListener() {
                override fun requestHeadersStart(call: Call) {
                    call.request().tag(Delivery::class.java)?.sent = true
                }
            })
            .addNetworkInterceptor { chain ->
                val response = chain.proceed(chain.request())
                val delivery = chain.request().tag(Delivery::class.java)
                if (delivery != null) {
                    parseCodexUsage(response.headers)?.let { usage ->
                        delivery.slot?.quotaReadings = delivery.account.copy(usage = usage).quotaReadings()
                        scope.launch(Dispatchers.IO) { repository.updateUsage(delivery.account, usage) }
                    }
                }
                if (response.isSuccessful && response.header("Content-Type") == null) {
                    val body = response.body
                    response.newBuilder().header("Content-Type", "text/event-stream")
                        .body(body.source().asResponseBody("text/event-stream".toMediaType(), body.contentLength()))
                        .build()
                } else response
            }.build().generationCalls(generationPool)
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.Codex,
        messages: List<UIMessage>,
        params: TextGenerationParams,
    ): Flow<StreamChunk> = flow {
        val slot = currentCoroutineContext()[UsageAccountSlot]
        val task = currentCoroutineContext()[CodexTask] ?: slot?.codexTask
        var account = selectAccount(providerSetting, params, messages)
        val model = params.model.modelId
        val capability = account.models.find { it.slug == model }
        val fast = task?.turn?.fast == true
        val body = buildCodexBody(providerSetting, account, messages, params, fast)
        val effort = ((body["reasoning"] as? JsonObject)?.get("effort") as? JsonPrimitive)?.contentOrNull
        val inputs = buildSet {
            messages.filter { it.role == MessageRole.USER }.forEach { message ->
                message.parts.forEach { part ->
                    if (part is UIMessagePart.Audio) add("audio")
                    if (part is UIMessagePart.Image && part.originalDetail) add("original")
                }
            }
        }
        if ("audio" in inputs && capability?.audio != true || "original" in inputs && capability?.original != true) {
            throw CodexSelectionError(inputs.toList())
        }
        reportUsageAccount("codex:${account.id}")
        val headers = providerSetting.mergeCustomHeaders(params.customHeaders)
        val sessionId = params.resolvedSessionId(providerSetting)
        val capture = params.requestCapture?.takeUnless { params.sensitiveContent }
        for (attempt in 0..1) {
            val delivery = Delivery(account, slot)
            val request = Request.Builder()
                .url("$CODEX_API_BASE/responses")
                .headers(headers)
                .codexHeaders(account)
                .header("Accept", "text/event-stream")
                .configureSessionHeaders(CODEX_API_BASE, sessionId)
                .apply {
                    // ChatGPT routes prompt cache lookups by session-id, including on the upgrade GET.
                    if (!sessionId.isNullOrBlank() && headers["session-id"] == null && headers["session_id"] == null) {
                        header("session-id", sessionId)
                    }
                }
                .tag(Delivery::class.java, delivery)
                .tag(GenerationTrace::class.java, currentCoroutineContext()[GenerationTrace])
                .tagSensitiveIf(params.sensitiveContent)
                .post(json.streamingJsonObjectBody(body))
                .build()
            val decoder = CodexEvents(account.key, ::FinalAnswerInterruptedException)
            task?.receipt = CodexReceipt(account.key, model, effort, fast, "HTTP")
            var received = false
            try {
                suspend fun decode(raw: String): Boolean {
                    received = true
                    val result = decoder.accept(SseEvent(data = raw))
                    if (result.completed) {
                        task?.receipt = task?.receipt?.copy(
                            confirmedTier = decoder.confirmedTier, confirmedModel = decoder.confirmedModel,
                        )
                    }
                    for (chunk in result.chunks) {
                        if (chunk is StreamChunk.Finish && chunk.finishReason?.startsWith("incomplete") == true) {
                            throw IllegalStateException("Codex: ${chunk.finishReason}")
                        }
                        emit(chunk)
                    }
                    return !result.completed
                }
                val preferSocket = repository.preferences.value.transport == "websocket"
                val session = task?.session
                val fallback = if (preferSocket && session != null) {
                    task.receipt = task.receipt?.copy(transport = "WebSocket")
                    sockets.send(session, account.key, request, body, decoder, capture, ::decode)
                } else if (preferSocket) "standalone" else null
                if (!preferSocket || fallback != null) {
                    task?.receipt = task?.receipt?.copy(transport = "HTTP", fallback = fallback)
                    val post = if (capture == null) request else request.newBuilder()
                        .captureTextRequest(capture, "Codex") { capture.writeCodexProjection(body, it) }
                        .build()
                    httpStream(post, ::decode)
                }
                decoder.onClosed()
                capture?.completed(if (preferSocket && fallback == null) "Codex WebSocket" else "Codex POST")

                if (inputs.isNotEmpty() || model in account.deniedModels || capability == null) {
                    repository.verified(account, model, inputs)
                }
                return@flow
            } catch (error: HttpException) {
                if (!received && error.statusCode == 401 && attempt == 0) {
                    account = repository.fresh(account, rejected = true)
                    continue
                }
                if (error.statusCode == 404 && "model_not_found" in error.message.orEmpty()) {
                    repository.denied(account, model)
                }
                if (received || task?.executedTool == true || error.statusCode == 429 &&
                    "usage_limit_reached" in error.message.orEmpty()
                ) throw IllegalStateException(error.message)
                throw error
            } catch (error: IOException) {
                if (received || delivery.sent || task?.executedTool == true) {
                    throw DeliveryUncertain(error)
                }
                throw error
            }
        }
    }.flowOn(Dispatchers.IO)

    private suspend fun httpStream(request: Request, decode: suspend (String) -> Boolean) {
        transport.sseFlow(request, httpError = ::codexHttpError).takeWhile { event ->
            when (event) {
                is SseEventRaw.Event -> decode(event.data)
                is SseEventRaw.Failure -> throw event.throwable ?: IOException("Codex transport failed")
                SseEventRaw.Closed -> false
                SseEventRaw.Open -> {
                    request.tag(Delivery::class.java)?.sent = true
                    true
                }
            }
        }.collect()
    }

    private fun codexHttpError(response: okhttp3.Response): Throwable {
        val payload = runCatching { json.parseToJsonElement(response.body.string()).jsonObject }.getOrNull()
        val error = payload?.get("error") as? JsonObject
        val code = (error?.get("code") ?: error?.get("type")) as? JsonPrimitive
        val message = (error?.get("message") ?: payload?.get("detail")) as? JsonPrimitive
        val reason = if (response.code == 426) "Update RikkiHub to use a newer Codex client"
            else listOfNotNull(code?.contentOrNull, message?.contentOrNull?.take(360)).joinToString(" · ")
        return HttpException("Codex HTTP ${response.code} $reason", response.code,
            parseRetryAfterMillis(response.header("Retry-After")))
    }

    internal class DeliveryUncertain(
        cause: IOException? = null,
        message: String = "Codex delivery unconfirmed. Retrying may consume additional usage.",
    ) : IllegalStateException(message, cause)

    internal fun buildCodexBody(
        providerSetting: ProviderSetting.Codex,
        account: CodexAccount,
        messages: List<UIMessage>,
        params: TextGenerationParams,
        fast: Boolean,
    ): JsonObject {
        val capability = account.models.find { it.slug == params.model.modelId }
        val synthetic = syntheticSetting(providerSetting, account)
        val body = ResponseAPI(client, codexAccount = account.key).buildRequestBody(
            providerSetting = synthetic, messages = withDefaultInstructions(messages), params = params, stream = true,
        ).toMutableMap()
        body["model"] = JsonPrimitive(params.model.modelId)
        body["stream"] = JsonPrimitive(true)
        body["store"] = JsonPrimitive(false)
        body.keys.removeAll(setOf("temperature", "top_p", "max_tokens", "max_completion_tokens",
            "previous_response_id", "prompt_cache_retention", "user", "truncation"))
        if (fast) body["service_tier"] = JsonPrimitive("priority")
        else if ((body["service_tier"] as? JsonPrimitive)?.contentOrNull in setOf("fast", "priority")) {
            body.remove("service_tier")
        }
        if (ModelAbility.REASONING in params.model.abilities || !capability?.efforts.isNullOrEmpty()) {
            val reasoning = (body["reasoning"] as? JsonObject).orEmpty().toMutableMap()
            val effort = if (capability == null) codexReasoningEffort(params.reasoningLevel)
                else capability.effort(params.reasoningLevel)
            if (effort != null) reasoning["effort"] = JsonPrimitive(effort) else reasoning.remove("effort")
            if (capability?.summary == false) reasoning.remove("summary")
            if (reasoning.isEmpty()) body.remove("reasoning") else body["reasoning"] = JsonObject(reasoning)
        }
        return JsonObject(body).also { params.workspaceToolPolicy?.enforceResponsesApiBody(it) }
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams,
    ): Flow<ImageGenerationItem> {
        error("Image generation is not supported by the Codex provider")
    }

    private fun Request.Builder.codexHeaders(account: CodexAccount): Request.Builder {
        return header("Authorization", "Bearer ${account.accessToken}")
            .header("ChatGPT-Account-Id", account.chatgptAccountId)
            .header("OpenAI-Beta", "responses=experimental")
            .header("originator", "codex_cli_rs")
            .header("User-Agent", CODEX_USER_AGENT)
    }

    private fun syntheticSetting(providerSetting: ProviderSetting.Codex, account: CodexAccount) =
        ProviderSetting.OpenAI(
            id = providerSetting.id,
            enabled = providerSetting.enabled,
            name = providerSetting.name,
            models = providerSetting.models,
            customHeaders = providerSetting.customHeaders,
            baseUrl = CODEX_API_BASE,
            apiKey = account.accessToken,
            useResponseApi = true,
        )

    // The Codex backend needs a system/instructions item to behave; fall back to a generic one
    // when the caller didn't supply a leading system message (only leading ones become
    // `instructions`, later ones are sent as user input), same as the request body used to do
    // by hand via the `instructions` field.
    private fun withDefaultInstructions(messages: List<UIMessage>): List<UIMessage> =
        if (messages.firstOrNull()?.role == MessageRole.SYSTEM) {
            messages
        } else {
            listOf(UIMessage.system(DEFAULT_INSTRUCTIONS)) + messages
        }

    internal class FinalAnswerInterruptedException(cause: IOException) :
        IllegalStateException("Codex stream interrupted after the final answer", cause)

    companion object {
        const val CODEX_API_BASE = "${CodexAccountRepository.CODEX_BASE_URL}/codex"
        const val CLIENT_VERSION = "0.177.4"
        const val CHECKED_ON = "2026-12-13"

        // The Codex backend routes newer models (e.g. gpt-5.6-luna, which is gated on
        // minimal_client_version 0.144.0) by the codex version advertised in the User-Agent, not
        // just the `client_version` query param on /models. Without a codex-shaped UA the backend
        // resolves the public slug to an unavailable internal engine and returns 404 "Model not
        // found". Mirror the codex CLI's UA format: "<originator>/<version> (<os>; <arch>)".
        val CODEX_USER_AGENT =
            "codex_cli_rs/$CLIENT_VERSION (Android ${Build.VERSION.RELEASE}; " +
                "${Build.SUPPORTED_ABIS?.firstOrNull() ?: "arm64"})"
        const val DEFAULT_INSTRUCTIONS = "You are a helpful assistant."
    }
}

internal fun codexReasoningEffort(level: ReasoningLevel): String? {
    return when (level) {
        ReasoningLevel.AUTO -> null
        ReasoningLevel.LOW -> "low"
        ReasoningLevel.MEDIUM -> "medium"
        ReasoningLevel.HIGH -> "high"
        ReasoningLevel.XHIGH -> "xhigh"
        ReasoningLevel.MAX -> "max"
        ReasoningLevel.OFF -> "none"
    }
}
