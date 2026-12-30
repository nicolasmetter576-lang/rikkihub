package me.rerere.rikkihub.data.ai

import me.rerere.ai.provider.GenerationTrace
import me.rerere.ai.provider.GenerationTrace.Failure
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.usesInteractionsApi
import me.rerere.ai.provider.providers.devin.DevinApiException
import me.rerere.ai.provider.providers.devin.DevinStreamTruncatedException
import me.rerere.ai.provider.providers.google.StreamedArgumentsFallbackException
import me.rerere.ai.provider.stream.ToolStreamProtocolException
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.UpstreamStreamRateLimitException
import me.rerere.common.android.Logging
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.codex.CodexProvider
import me.rerere.rikkihub.data.datastore.NetworkSetting
import me.rerere.rikkihub.data.siwc.SiwcFailure
import java.io.IOException
import java.net.SocketTimeoutException

internal class GenerationDiagnostics(
    provider: ProviderSetting,
    network: NetworkSetting,
    private val strings: StatusStringResolver,
) {
    private val api = when (provider) {
        is ProviderSetting.OpenAI -> if (provider.useResponseApi) "Responses" else "Chat Completions"
        is ProviderSetting.Google -> when {
            provider.vertexAI && provider.usesInteractionsApi() -> "Vertex Interactions"
            provider.vertexAI -> "Vertex"
            provider.usesInteractionsApi() -> "Interactions"
            else -> "Gemini"
        }
        is ProviderSetting.Claude -> "Claude"
        is ProviderSetting.Antigravity -> "Antigravity"
        is ProviderSetting.AntigravityCli -> "Antigravity CLI"
        is ProviderSetting.Codex -> "Codex"
        is ProviderSetting.Devin -> "Devin"
        is ProviderSetting.Siwc -> "ChatGPT"
    }
    private var networkAtStart = networkVersion
    private var attempt = 0
    private var withoutPings = !network.enableModelHeartbeat
    private lateinit var trace: GenerationTrace

    fun begin(): GenerationTrace {
        networkAtStart = networkVersion
        attempt++
        trace = GenerationTrace(withoutPings)
        return trace
    }

    class Report(val reason: String, val detail: String) {
        // Keep provider-specific retry and delivery semantics without exposing the original exception chain.
        fun terminalError(error: Throwable): Throwable = when (error) {
            is CodexProvider.DeliveryUncertain -> CodexProvider.DeliveryUncertain(message = detail)
            is DevinStreamTruncatedException -> DevinStreamTruncatedException(detail)
            is DevinApiException -> DevinApiException(error.statusCode, detail)
            is SiwcFailure -> SiwcFailure(error.code, message = detail)
            is HttpException -> HttpException(detail, error.statusCode, error.retryAfterMillis)
            is UpstreamStreamRateLimitException -> UpstreamStreamRateLimitException(detail, error.statusCode)
            is SocketTimeoutException -> SocketTimeoutException(detail)
            is IOException -> IOException(detail)
            else -> error
        }
    }

    fun report(error: Throwable, retrying: Boolean): Report? {
        val exchange = trace.exchange ?: return null
        val status = exchange.status
        val failure = exchange.failure
        val upstream = error as? GenerationTrace.UpstreamFailure
        val uncertain = error is CodexProvider.DeliveryUncertain
        val incomplete = error is GenerationTrace.IncompleteStream || error is DevinStreamTruncatedException ||
            error is ToolStreamProtocolException && error.code == "interactions_unexpected_eof" ||
            error is SiwcFailure && error.code == "stream_interrupted" ||
            (uncertain || error is CodexProvider.FinalAnswerInterruptedException) && error.cause is GenerationTrace.IncompleteStream
        val reasonId = when {
            error is StreamedArgumentsFallbackException -> return null
            status == 504 || upstream?.code == 504 || upstream?.status == "DEADLINE_EXCEEDED" ->
                R.string.chat_generation_network_upstream_timeout
            upstream != null || error is UpstreamStreamRateLimitException -> R.string.chat_generation_network_upstream_error
            incomplete -> R.string.chat_generation_network_incomplete
            error !is IOException && !uncertain && error !is SiwcFailure &&
                error !is CodexProvider.FinalAnswerInterruptedException -> return null
            failure == Failure.DNS -> R.string.chat_generation_network_unknown_host
            failure == Failure.CONNECT -> R.string.chat_generation_network_unreachable
            failure == Failure.TLS -> R.string.chat_generation_network_tls
            failure == Failure.TIMEOUT || error is SocketTimeoutException -> R.string.chat_generation_network_timeout
            failure == null && !uncertain && error !is CodexProvider.FinalAnswerInterruptedException -> return null
            exchange.lastReadMs != null -> R.string.chat_generation_network_stream_interrupted
            else -> R.string.chat_generation_network_disconnected
        }
        val fallback = retrying && !withoutPings && exchange.protocol == "HTTP/2" &&
            failure == Failure.INTERRUPTED && !incomplete && upstream == null &&
            error !is UpstreamStreamRateLimitException && status != 504
        if (fallback) withoutPings = true

        val changed = networkAtStart != networkVersion
        val reason = buildList {
            add(strings.resolve(reasonId))
            if (changed) add(strings.resolve(R.string.chat_generation_network_changed))
            if (fallback) add(strings.resolve(R.string.chat_generation_network_compat_retry))
        }.joinToString(" · ")
        val elapsed = exchange.elapsedMs
        val lastRead = exchange.lastReadMs
        val detail = buildList {
            add(reason)
            if (uncertain || error is SiwcFailure && exchange.sent) {
                add(strings.resolve(R.string.chat_generation_network_delivery_uncertain))
            }
            add(listOfNotNull(api, exchange.protocol, status).joinToString(" · "))
            val code = upstream?.code ?: (error as? UpstreamStreamRateLimitException)?.statusCode
            if (code != null) add("API $code")
            if (upstream?.status == "DEADLINE_EXCEEDED") add("DEADLINE_EXCEEDED")
            add(strings.resolve(R.string.chat_generation_network_elapsed, elapsed))
            add(when {
                lastRead != null -> strings.resolve(R.string.chat_generation_network_silent, elapsed - lastRead)
                exchange.headersMs != null -> strings.resolve(R.string.chat_generation_network_before_data)
                exchange.sent -> strings.resolve(R.string.chat_generation_network_before_headers)
                else -> strings.resolve(R.string.chat_generation_network_connecting)
            })
        }.joinToString(" · ")
        if (Logging.isRequestLoggingEnabled()) {
            val ping = when (exchange.protocol) {
                "HTTP/2", "WebSocket" -> if (trace.withoutPings) 0 else GenerationTrace.PING_SECONDS
                else -> 0
            }
            val timings = listOfNotNull(
                "#$attempt",
                exchange.headersMs?.let { "headers=${it}ms" },
                lastRead?.let { "last=${it}ms" },
                "ping=${ping}s",
            )
            Logging.log(strings.resolve(R.string.chat_generation_network_report), "$detail\n${timings.joinToString(" · ")}")
        }
        return Report(reason, detail)
    }

    companion object {
        @Volatile private var networkVersion = 0L

        fun defaultNetworkChanged() {
            networkVersion++
        }
    }
}
