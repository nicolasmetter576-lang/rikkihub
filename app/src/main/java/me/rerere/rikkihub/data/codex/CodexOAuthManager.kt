package me.rerere.rikkihub.data.codex

import android.content.Context
import android.content.Intent
import android.net.Uri
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.common.http.await
import me.rerere.rikkihub.data.oauth.OAuthCallbackDecision
import me.rerere.rikkihub.data.oauth.OAuthPkceSession
import me.rerere.rikkihub.data.oauth.awaitNetworkUnblocked
import me.rerere.rikkihub.data.oauth.claimCallback
import me.rerere.rikkihub.data.oauth.oauthCallbackPage
import me.rerere.rikkihub.data.oauth.oauthUnknownCallbackPage
import me.rerere.rikkihub.data.oauth.randomUrlSafe
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class CodexOAuthStatus(
    val phase: String = "idle",
    val attempt: String = "",
    val target: String? = null,
    val userCode: String? = null,
    val identity: String? = null,
    val expiresAt: Long = 0,
) {
    val busy get() = phase in setOf("phone", "waiting", "device", "confirm", "saving")
}

class CodexOAuthManager(
    private val context: Context,
    private val scope: CoroutineScope,
    client: OkHttpClient,
    internal val repository: CodexAccountRepository,
    private val onConnected: suspend () -> Unit = {},
) {
    private val client = client.newBuilder().retryOnConnectionFailure(false).build()
    private val _status = MutableStateFlow(CodexOAuthStatus())
    val status = _status.asStateFlow()
    private var job: Job? = null
    private var confirmation: CompletableDeferred<Unit>? = null

    @Synchronized
    fun startLogin(target: String? = null, device: Boolean = false, fromWeb: Boolean = false) {
        if (_status.value.busy) return
        val id = randomUrlSafe(16)
        val timeout = if (device) 900_000L else 600_000L
        val initial = CodexOAuthStatus(
            if (fromWeb && !device) "phone" else "waiting", id, target,
            expiresAt = System.currentTimeMillis() + timeout,
        )
        _status.value = initial
        val proceed = CompletableDeferred<Unit>()
        confirmation = proceed
        job = scope.launch(Dispatchers.IO) {
            try {
                val candidate = withTimeout(timeout) {
                    val raw = if (device) {
                        deviceLogin(client) { publish(initial.copy(phase = "device", userCode = it)) }
                    } else {
                        if (fromWeb) proceed.await()
                        publish(initial.copy(phase = "waiting"))
                        browserLogin()
                    }
                    repository.loginCandidate(raw)
                }
                val mismatch = target != null && target != candidate.key
                if (mismatch) {
                    val accepted = CompletableDeferred<Unit>()
                    synchronized(this@CodexOAuthManager) {
                        if (_status.value.attempt != id) return@launch
                        confirmation = accepted
                        publish(initial.copy(
                            phase = "confirm",
                            identity = candidate.displayIdentity(),
                            expiresAt = System.currentTimeMillis() + 120_000,
                        ))
                    }
                    withTimeout(120_000) { accepted.await() }
                }
                synchronized(this@CodexOAuthManager) {
                    if (_status.value.attempt != id) return@launch
                    publish(initial.copy(phase = "saving"))
                }
                if (target != null) repository.byKey(target)
                val account = repository.saveLogin(candidate, mismatch)
                publish(initial.copy(phase = "success", identity = account.displayIdentity()))
                try {
                    onConnected()
                    repository.refreshAccount(account.id)
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: Exception) {
                    publish(initial.copy(phase = "partial", identity = account.displayIdentity()))
                }
            } catch (timeoutError: TimeoutCancellationException) {
                publish(initial.copy(phase = "expired"))
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                publish(initial.copy(phase = when (error.message) {
                    PORT_ERROR -> "ports"
                    DEVICE_UNAVAILABLE -> "unavailable"
                    else -> "error"
                }))
            }
        }
    }

    @Synchronized
    fun confirm(id: String) {
        val current = _status.value
        if (id == current.attempt && current.phase in setOf("confirm", "phone")) confirmation?.complete(Unit)
    }

    @Synchronized
    fun cancel(id: String) {
        val current = _status.value
        if (current.attempt != id || current.phase == "saving") return
        _status.value = CodexOAuthStatus()
        if (current.busy) job?.cancel()
        confirmation = null
    }

    @Synchronized
    private fun publish(value: CodexOAuthStatus) {
        if (_status.value.attempt == value.attempt) _status.value = value
    }

    private suspend fun browserLogin(): String {
        val state = randomUrlSafe(32)
        val verifier = randomUrlSafe(64)
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.encodeToByteArray())
        )
        val sessions = ConcurrentHashMap<String, OAuthPkceSession>()
        val callback = CompletableDeferred<OAuthCallbackDecision>()
        val (server, port) = listOf(1455, 1457).firstNotNullOfOrNull { port ->
            try {
                embeddedServer(CIO, host = "127.0.0.1", port = port) {
                    routing {
                        get("/auth/callback") {
                            val query = call.request.queryParameters
                            val decision = sessions.claimCallback(query["state"], query["code"], query["error"])
                            if (decision == OAuthCallbackDecision.Unknown) {
                                call.respondText(oauthUnknownCallbackPage(TITLE), ContentType.Text.Html, HttpStatusCode.BadRequest)
                            } else {
                                try {
                                    call.respondText(oauthCallbackPage(
                                        decision is OAuthCallbackDecision.Exchange, "rikkihub://codex/oauth", TITLE,
                                    ), ContentType.Text.Html)
                                } finally {
                                    callback.complete(decision)
                                }
                            }
                        }
                    }
                }.start(wait = false) to port
            } catch (_: java.io.IOException) {
                null
            }
        } ?: error(PORT_ERROR)
        val redirect = "http://127.0.0.1:$port/auth/callback"
        sessions[state] = OAuthPkceSession(verifier, redirect)
        val result = try {
            val url = Uri.parse("https://auth.openai.com/oauth/authorize").buildUpon()
                .appendQueryParameter("response_type", "code")
                .appendQueryParameter("client_id", CLIENT_ID)
                .appendQueryParameter("redirect_uri", redirect)
                .appendQueryParameter("scope", "openid profile email offline_access")
                .appendQueryParameter("state", state)
                .appendQueryParameter("code_challenge", challenge)
                .appendQueryParameter("code_challenge_method", "S256")
                .appendQueryParameter("id_token_add_organizations", "true")
                .appendQueryParameter("codex_cli_simplified_flow", "true")
                .appendQueryParameter("originator", "codex_cli_rs")
                .build()
            withContext(Dispatchers.Main) {
                context.startActivity(Intent(Intent.ACTION_VIEW, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
            callback.await() as? OAuthCallbackDecision.Exchange ?: error("Login rejected")
        } finally {
            sessions.clear()
            server.stop(500, 1_000)
        }
        context.awaitNetworkUnblocked()
        return exchange(client, result.code, result.session)
    }

    companion object {
        private const val TITLE = "RikkiHub Codex OAuth"
        private const val PORT_ERROR = "Codex callback ports unavailable"
        private const val DEVICE_UNAVAILABLE = "Codex device login unavailable"
        const val DEVICE_URL = "https://auth.openai.com/codex/device"
        const val CLIENT_ID = "app_EMoamEEZ73f0CkXaXp7hrann"
        const val TOKEN_URL = "https://auth.openai.com/oauth/token"
        const val REFRESH_SCOPES = "openid profile email"

        internal suspend fun deviceLogin(client: OkHttpClient, show: (String) -> Unit): String {
            suspend fun post(path: String, data: JsonObject): JsonObject? {
                val request = Request.Builder().url("https://auth.openai.com/api/accounts/deviceauth/$path")
                    .post(data.toString().toRequestBody("application/json".toMediaType())).build()
                return client.newCall(request).await().use { response ->
                    if (response.code in setOf(403, 404)) {
                        if (path == "token") return@use null
                        error(DEVICE_UNAVAILABLE)
                    }
                    check(response.isSuccessful)
                    Json.parseToJsonElement(response.body.string()).jsonObject
                }
            }
            val issued = checkNotNull(post("usercode", buildJsonObject { put("client_id", CLIENT_ID) }))
            val code = (issued["user_code"] ?: issued.getValue("usercode")).jsonPrimitive.content
            val interval = issued["interval"]?.jsonPrimitive?.contentOrNull?.trim()?.toLongOrNull() ?: 5L
            show(code)
            val poll = buildJsonObject {
                put("device_auth_id", issued.getValue("device_auth_id"))
                put("user_code", code)
            }
            while (true) {
                val grant = post("token", poll)
                if (grant != null) return exchange(
                    client, grant.getValue("authorization_code").jsonPrimitive.content,
                    OAuthPkceSession(grant.getValue("code_verifier").jsonPrimitive.content,
                        "https://auth.openai.com/deviceauth/callback"),
                )
                delay(interval.coerceAtLeast(1L) * 1000)
            }
        }

        private suspend fun exchange(client: OkHttpClient, code: String, session: OAuthPkceSession): String {
            val body = FormBody.Builder()
                .add("grant_type", "authorization_code").add("client_id", CLIENT_ID)
                .add("code", code).add("redirect_uri", session.redirectUri)
                .add("code_verifier", session.verifier).build()
            return client.newCall(Request.Builder().url(TOKEN_URL).post(body).build()).await().use {
                check(it.isSuccessful) { "Token exchange HTTP ${it.code}" }
                it.body.string()
            }
        }
    }
}

internal fun CodexAccount.displayIdentity() = "${email.ifBlank { name }} · ${chatgptAccountId.takeLast(8)}"
