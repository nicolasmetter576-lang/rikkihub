package me.rerere.rikkihub.data.siwc

import java.math.BigInteger
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.RSAPublicKeySpec
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.common.http.await
import me.rerere.oauth.OAuthCallback
import me.rerere.rikkihub.data.oauth.randomUrlSafe
import me.rerere.rikkihub.di.applyForceHttp1
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink

internal const val SIWC_RESOURCE = "https://api.openai.com/v1"
internal const val SIWC_USAGE = "https://chatgpt.com/settings/usage"
internal const val SIWC_DIRECT = "chatgpt.tokens.use.direct"
private const val ISSUER = "https://auth.openai.com"
private const val NEW_CLIENT = "dynamic_agent_client"
private const val SCOPES = "openid profile email offline_access resource.invoke $SIWC_DIRECT"

internal fun JsonObject.field(key: String) = (get(key) as? JsonPrimitive)?.contentOrNull

internal class SiwcFailure(
    val code: String,
    status: Int? = null,
    param: String? = null,
    requestId: String? = null,
    message: String = listOfNotNull("ChatGPT", status, code, param, requestId).joinToString(" · "),
) : IllegalStateException(message) {
    val limited get() = code == "subscription_sharing_usage_limit_exceeded"
    val terminalRefresh get() = code in setOf(
        "invalid_grant", "invalid_refresh_token", "token_expired", "refresh_token_expired",
        "refresh_token_invalidated", "refresh_token_reused",
    )
}

internal fun siwcError(data: JsonObject, status: Int? = null, requestId: String? = null): SiwcFailure {
    val error = data["error"] as? JsonObject ?: data
    val code = error.field("code") ?: data.field("error")
    val safeCode = code?.takeIf { it.matches(Regex("[a-z][a-z0-9_]{0,95}")) }
        ?: if ("detail" in data) "admission_error" else "request_failed"
    return SiwcFailure(safeCode, status,
        error.field("param")?.takeIf { it.matches(Regex("[a-zA-Z0-9_.\\[\\]-]{1,80}")) },
        requestId?.takeIf { it.matches(Regex("[a-zA-Z0-9_-]{1,100}")) })
}

internal fun siwcHttpError(response: Response): SiwcFailure {
    val body = runCatching { Json.parseToJsonElement(response.peekBody(65536).string()).jsonObject }
        .getOrElse { JsonObject(emptyMap()) }
    return siwcError(body, response.code, response.header("x-request-id"))
}

// Even with transport retries disabled OkHttp can replay a 503 with Retry-After: 0.
internal fun RequestBody.once() = object : RequestBody() {
    override fun isOneShot() = true
    override fun contentType() = this@once.contentType()
    override fun contentLength() = this@once.contentLength()
    override fun writeTo(sink: BufferedSink) = this@once.writeTo(sink)
}

internal class SiwcAttempt(
    val clientId: String?,
    val hostId: String,
    val state: String = randomUrlSafe(32),
    val nonce: String = randomUrlSafe(32),
    val verifier: String = randomUrlSafe(64),
) {
    fun authorize(redirect: String, hint: String?, reconsent: Boolean): String {
        val challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(
            MessageDigest.getInstance("SHA-256").digest(verifier.encodeToByteArray())
        )
        return "$ISSUER/api/accounts/authorize".toHttpUrl().newBuilder().apply {
            addQueryParameter("client_id", clientId ?: NEW_CLIENT)
            if (clientId == null) addQueryParameter("agent_name_hint", "RikkiHub")
            else if (hint != null) addQueryParameter("id_token_hint", hint)
            if (reconsent) addQueryParameter("prompt", "consent")
            addQueryParameter("ext_agent_host_id", hostId)
            addQueryParameter("redirect_uri", redirect)
            addQueryParameter("response_type", "code")
            addQueryParameter("scope", SCOPES)
            addQueryParameter("resource", SIWC_RESOURCE)
            addQueryParameter("state", state)
            addQueryParameter("nonce", nonce)
            addQueryParameter("code_challenge_method", "S256")
            addQueryParameter("code_challenge", challenge)
        }.build().toString()
    }

    fun issued(callback: OAuthCallback): String {
        if (callback.state != state) throw SiwcFailure("invalid_state")
        if (callback.error != null || callback.code.isNullOrBlank()) throw SiwcFailure("authorization_declined")
        val issued = callback.clientId ?: clientId
        if (issued.isNullOrBlank() || issued == NEW_CLIENT || clientId != null && issued != clientId ||
            !issued.matches(Regex("[A-Za-z0-9._-]{1,256}"))) throw SiwcFailure("invalid_client")
        return issued
    }
}

@Serializable
internal data class SiwcTokens(
    val access: String?,
    val refresh: String?,
    val idToken: String,
    val scopes: List<String>,
    val expires: Long,
    val earliest: Long,
    val received: Long,
) {
    val granted get() = SIWC_DIRECT in scopes && "resource.invoke" in scopes && access != null

    override fun toString() = "SiwcTokens(redacted)"
}

internal fun siwcTokens(body: JsonObject, previous: SiwcTokens? = null, now: Long = System.currentTimeMillis()): SiwcTokens {
    val scope = body.field("scope")?.split(Regex("\\s+")) ?: previous?.scopes ?: throw SiwcFailure("missing_scope")
    val access = body.field("access_token")?.takeIf { it.isNotBlank() }
    val refresh = body.field("refresh_token")?.takeIf { it.isNotBlank() }
    val expires = body.field("expires_in")?.toLongOrNull() ?: 0L
    if (previous != null || "offline_access" in scope || SIWC_DIRECT in scope || access != null) {
        if (access == null || !body.field("token_type").equals("Bearer", true) || expires !in 1..31_536_000 ||
            (previous != null || "offline_access" in scope) && refresh == null) throw SiwcFailure("invalid_token_response")
    }
    val token = if ("id_token" in body) body.field("id_token") else previous?.idToken
    if (token.isNullOrBlank()) throw SiwcFailure("invalid_id_token")
    val earliest = body.field("earliest_refresh_at")?.let { raw ->
        raw.toLongOrNull()?.let { if (it < 10_000_000_000L) it * 1000 else it }
            ?: runCatching { Instant.parse(raw).toEpochMilli() }.getOrNull()
    } ?: 0
    return SiwcTokens(access, refresh, token, scope, now + 1000 * expires, earliest, now)
}

internal class SiwcProtocol(
    val client: OkHttpClient = defaultClient(),
) {
    companion object {
        fun defaultClient(forceHttp1: Boolean = false): OkHttpClient =
            OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .retryOnConnectionFailure(false)
                .connectTimeout(20, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.MINUTES)
                .writeTimeout(120, TimeUnit.SECONDS)
                .applyForceHttp1(forceHttp1)
                .build()
    }
    val auth = client.newBuilder().callTimeout(25, TimeUnit.SECONDS).build()

    private suspend fun get(url: String): JsonObject =
        auth.newCall(Request.Builder().url(url).build()).await().use {
            if (!it.isSuccessful) throw siwcHttpError(it)
            Json.parseToJsonElement(it.body.string()).jsonObject
        }

    suspend fun token(clientId: String, grant: FormBody.Builder): JsonObject {
        val body = grant.add("client_id", clientId).add("resource", SIWC_RESOURCE).build()
        val request = Request.Builder().url("$ISSUER/api/accounts/oauth/token").post(body.once()).build()
        return auth.newCall(request).await().use {
            if (!it.isSuccessful) throw siwcHttpError(it)
            Json.parseToJsonElement(it.body.string()).jsonObject
        }
    }

    suspend fun revoke(clientId: String, refresh: String): Boolean {
        val body = FormBody.Builder().add("token", refresh).add("token_type_hint", "refresh_token")
            .add("client_id", clientId).build()
        repeat(2) { attempt ->
            if (attempt > 0) delay(1000)
            try {
                val discovery = get("$ISSUER/.well-known/openid-configuration")
                val endpoint = discovery.field("revocation_endpoint")
                if (discovery.field("issuer") != ISSUER || endpoint != "$ISSUER/api/accounts/oauth/revoke") return false
                val request = Request.Builder().url(endpoint).post(body.once()).build()
                auth.newCall(request).await().use {
                    if (it.code < 500) return it.code == 200
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                // One bounded retry before completing local sign-out.
            }
        }
        return false
    }

    suspend fun verify(tokens: SiwcTokens, clientId: String, nonce: String?, expectedSub: String?): Pair<String, String?> {
        val keys = get("$ISSUER/.well-known/jwks.json")["keys"] as JsonArray
        try {
            val parts = tokens.idToken.split('.')
            require(parts.size == 3)
            val decoder = Base64.getUrlDecoder()
            fun decode(part: String) = Json.parseToJsonElement(decoder.decode(part).decodeToString()).jsonObject
            val header = decode(parts[0])
            val kid = requireNotNull(header.field("kid"))
            require(header.field("alg") == "RS256" && "crit" !in header)
            val rsa = try {
                val key = keys.filterIsInstance<JsonObject>().single {
                    it.field("kid") == kid && it.field("kty") == "RSA" &&
                        (it.field("use") ?: "sig") == "sig" && (it.field("alg") ?: "RS256") == "RS256"
                }
                fun integer(name: String) = BigInteger(1, decoder.decode(key.field(name)))
                KeyFactory.getInstance("RSA").generatePublic(RSAPublicKeySpec(integer("n"), integer("e")))
            } catch (_: Exception) {
                throw SiwcFailure("verification_unavailable")
            }
            val signature = Signature.getInstance("SHA256withRSA")
            signature.initVerify(rsa)
            signature.update("${parts[0]}.${parts[1]}".encodeToByteArray())
            require(signature.verify(decoder.decode(parts[2])))
            val claims = decode(parts[1])
            val seconds = tokens.received / 1000
            val aud = claims["aud"]
            val audience = if (aud is JsonArray) aud.map { (it as JsonPrimitive).content } else listOf(claims.field("aud"))
            require(claims.field("iss") == ISSUER && clientId in audience)
            if (audience.size > 1 || "azp" in claims) require(claims.field("azp") == clientId)
            require(claims.field("exp")!!.toLong() > seconds && claims.field("iat")!!.toLong() <= seconds + 60)
            if ("nbf" in claims) require(claims.field("nbf")!!.toLong() <= seconds + 60)
            if (nonce != null) require(claims.field("nonce") == nonce)
            val sub = requireNotNull(claims.field("sub"))
            require(sub.isNotBlank() && (expectedSub == null || sub == expectedSub))
            return sub to claims.field("email")
        } catch (failure: SiwcFailure) {
            throw failure
        } catch (_: Exception) {
            throw SiwcFailure("invalid_id_token")
        }
    }
}
