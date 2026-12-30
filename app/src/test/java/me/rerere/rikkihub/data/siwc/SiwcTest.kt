package me.rerere.rikkihub.data.siwc

import java.security.KeyPairGenerator
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import me.rerere.ai.core.Tool
import me.rerere.ai.provider.*
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.oauth.OAuthCallback
import me.rerere.rikkihub.data.ai.UsageAccountSlot
import me.rerere.rikkihub.data.datastore.DEFAULT_SIWC_PROVIDER_ID
import me.rerere.rikkihub.service.MessageQueue
import me.rerere.rikkihub.service.QueuedMessage
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class SiwcTest {
    private val keys = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private fun encode(data: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(data)
    private val pub = keys.public as RSAPublicKey
    private var jwks = """{"keys":[{"kty":"RSA","kid":"k","n":"${encode(pub.modulus.toByteArray())}","e":"AQAB"}]}"""
    private val attempt = SiwcAttempt(null, "urn:uuid:test")
    private val redirect = "http://127.0.0.1:45322/auth/callback"
    private val callback = OAuthCallback("code", attempt.state, null, null, "issued")
    private val now = System.currentTimeMillis() / 1000
    private fun signed(
        sub: String = "one", nonce: String = attempt.nonce, aud: String = "issued",
        exp: Long = now + 300, issuer: String = "https://auth.openai.com",
    ): String {
        val claims = """{"iss":"$issuer","aud":"$aud","sub":"$sub","iat":$now,"exp":$exp,"nonce":"$nonce"}"""
        val header = encode("""{"alg":"RS256","kid":"k"}""".encodeToByteArray())
        val input = "$header.${encode(claims.encodeToByteArray())}"
        val signature = Signature.getInstance("SHA256withRSA")
        signature.initSign(keys.private)
        signature.update(input.encodeToByteArray())
        return "$input.${encode(signature.sign())}"
    }

    private val normal = """{"id_token":"${signed()}","scope":"openid $SIWC_DIRECT resource.invoke offline_access","access_token":"access","token_type":"Bearer","refresh_token":"first","expires_in":3600}"""
    private var token = normal
    private var keyStatus = 200
    private var code = 200
    private var revoked = 200
    private var frames = listOf(
        """{"type":"response.output_text.delta","item_id":"a","delta":"a"}""",
        """{"type":"response.completed","response":{"status":"completed","output":[{"id":"a","type":"message","content":[{"type":"output_text","text":"abc"}]}]}}""",
    )
    private val requests = CopyOnWriteArrayList<Request>()
    private val protocol = SiwcProtocol(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        requests += request
        val path = request.url.encodedPath
        val (status, data) = when (path) {
            "/.well-known/jwks.json" -> keyStatus to jwks
            "/.well-known/openid-configuration" -> 200 to """{"issuer":"https://auth.openai.com","revocation_endpoint":"https://auth.openai.com/api/accounts/oauth/revoke"}"""
            "/api/accounts/oauth/revoke" -> revoked to ""
            "/api/accounts/oauth/token" -> code to token
            "/v1/models" -> 200 to """{"models":[{"slug":"z","visibility":"list"},{"slug":"hidden","visibility":"hide"},{"slug":"a","visibility":"list"}]}"""
            "/v1/responses" -> 200 to frames.joinToString("") { "data: $it\n\n" }
            else -> error(path)
        }
        val mime = if (path == "/v1/responses") "text/event-stream" else "application/json"
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("test")
            .body(data.toResponseBody(mime.toMediaType())).build()
    }.build())
    private var disk = SiwcState(attempt.hostId)
    private var models = emptyList<Model>()
    private fun repository() = SiwcAccounts(protocol, { disk }, { disk = it }) { update ->
        models = update(models)
    }
    private val accounts = repository()
    private val provider = SiwcProvider(accounts)
    private val setting get() = ProviderSetting.Siwc(DEFAULT_SIWC_PROVIDER_ID, enabled = true, models = models)
    private val params get() = TextGenerationParams(models.first())
    private val input = listOf(UIMessage.user("hello"))

    private suspend fun login() {
        accounts.load()
        accounts.exchange(attempt, redirect, callback)
        accounts.refreshCatalog()
    }

    private fun Request.payload() = Buffer().also { body!!.writeTo(it) }.readUtf8()
    private suspend fun failure(block: suspend () -> Unit): String {
        try {
            block()
            error("Expected SIWC request to fail")
        } catch (error: SiwcFailure) {
            return error.code
        }
    }

    @Test fun dynamicRegistrationAndReturnUseSeparateClientIds() = runBlocking {
        val first = attempt.authorize(redirect, null, false).toHttpUrl()
        assertEquals("dynamic_agent_client", first.queryParameter("client_id"))
        assertEquals("RikkiHub", first.queryParameter("agent_name_hint"))
        assertEquals("S256", first.queryParameter("code_challenge_method"))
        assertEquals(redirect, first.queryParameter("redirect_uri"))
        assertFalse(first.toString().contains(attempt.verifier))
        login()
        val wire = requests.first().payload()
        assertTrue(wire.contains("client_id=issued"))
        assertTrue(wire.contains("code_verifier=${attempt.verifier}"))
        assertFalse(wire.contains("dynamic_agent_client"))
        val again = SiwcAttempt("issued", disk.host)
        val url = again.authorize(redirect, "hint", true).toHttpUrl()
        assertNull(url.queryParameter("agent_name_hint"))
        assertEquals("consent", url.queryParameter("prompt"))
        assertEquals("issued", again.issued(callback.copy(state = again.state, clientId = null)))
        assertEquals("invalid_client", failure { again.issued(callback.copy(state = again.state, clientId = "other")) })
        assertEquals("invalid_state", failure { again.issued(callback) })
        assertEquals("authorization_declined", failure { attempt.issued(callback.copy(error = "access_denied")) })
        assertEquals("invalid_client", failure { attempt.issued(callback.copy(clientId = null)) })
    }

    @Test fun signedClaimsAndSignatureMustMatchBeforeActivation() = runBlocking {
        val original = siwcTokens(normal.jsonObject())
        for (jwt in listOf(signed(sub = "two"), signed(nonce = "wrong"), signed(aud = "wrong"),
            signed(exp = now - 2), signed(issuer = "other"), signed().dropLast(6) + "AAAAAA")) {
            assertEquals("invalid_id_token", failure {
                protocol.verify(original.copy(idToken = jwt), "issued", attempt.nonce, "one")
            })
        }
    }

    @Test fun declinedGrantNeverSendsAndFailedExchangeRetainsIssuedId() = runBlocking {
        token = """{"error":"invalid_grant","error_description":"private"}"""
        code = 400
        accounts.load()
        assertEquals("invalid_grant", failure { accounts.exchange(attempt, redirect, callback) })
        assertNull(disk.active)
        assertEquals("issued", disk.accounts.single().clientId)
        code = 200
        token = """{"id_token":"${signed()}","scope":"openid email"}"""
        accounts.exchange(SiwcAttempt("issued", disk.host, attempt.state, attempt.nonce), redirect, callback)
        assertEquals("plan_permission_required", failure { accounts.refreshCatalog() })
        assertFalse(requests.any { it.url.host == "api.openai.com" })
    }

    @Test fun refreshIsSerializedAndRevokesOnlyTheLatestGrant() = runBlocking {
        token = normal.replace("3600}", "5}")
        accounts.load()
        accounts.exchange(attempt, redirect, callback)
        token = """{"access_token":"next","refresh_token":"replacement","expires_in":3600,"token_type":"Bearer"}"""
        (1..8).map { async { accounts.refreshCatalog() } }.awaitAll()
        assertEquals(2, requests.count { it.url.encodedPath.endsWith("/token") })
        assertEquals("next", disk.selected!!.tokens!!.access)
        assertTrue(accounts.signOut("issued"))
        assertTrue(requests.last().payload().contains("token=replacement"))
        assertNull(disk.selected!!.tokens)
        assertEquals("one", disk.selected!!.subject)
    }

    @Test fun rotationSurvivesJwksOutageAndRestart() = runBlocking {
        token = normal.replace("3600}", "5}")
        accounts.load()
        accounts.exchange(attempt, redirect, callback)
        token = normal.replace("first","successor")
        keyStatus = 503
        assertEquals("request_failed", failure { accounts.refreshCatalog() })
        assertEquals("successor", disk.selected!!.pending!!.refresh)
        keyStatus = 200
        repository().apply { load(); refreshCatalog() }
        assertNull(disk.selected!!.pending)
        assertEquals("successor", disk.selected!!.tokens!!.refresh)
        assertEquals(2, requests.count { it.url.encodedPath.endsWith("/token") })
    }

    @Test fun identityMismatchCannotOverwriteTheActiveProfile() = runBlocking {
        login()
        token = normal.replace(siwcTokens(normal.jsonObject()).idToken, signed(sub = "two"))
        val again = SiwcAttempt("issued", disk.host, attempt.state, attempt.nonce)
        val before = disk
        assertEquals("invalid_id_token", failure { accounts.exchange(again, redirect, callback) })
        assertEquals(before, disk)
    }

    @Test fun catalogOrderPermitAndStreamAreIndependentOfCodexAndCustomSettings() = runBlocking {
        login()
        assertEquals(listOf("z","a"), models.map { it.modelId })
        val id = models.first().id
        accounts.refreshCatalog()
        assertEquals(id, models.first().id)
        assertEquals("phone_chat_only", failure { provider.generateText(setting, input, params) })
        val slot = UsageAccountSlot().also { it.siwcPermit = accounts.permit(params.model) }
        withContext(slot) {
            val result = provider.generateText(setting, input, params.copy(
                maxTokens = 15, temperature = 1f, customHeaders = listOf(CustomHeader("X-Key", "wrong")),
                customBody = listOf(CustomBody("store", JsonPrimitive(true)), CustomBody("metadata", JsonPrimitive("wrong"))),
            ))
            assertEquals("abc", result.message.parts.filterIsInstance<UIMessagePart.Text>().single().text)
        }
        val request = requests.single { it.url.encodedPath == "/v1/responses" }
        assertTrue(request.body!!.isOneShot())
        assertEquals("Bearer access", request.header("Authorization"))
        assertNull(request.header("ChatGPT-Account-ID"))
        assertNull(request.header("X-Key"))
        val body = request.payload().jsonObject()
        assertEquals(setOf("input", "model", "stream", "store", "include", "prompt_cache_key"), body.keys)
        assertEquals(JsonPrimitive(true), body["stream"])
        assertEquals(JsonPrimitive(false), body["store"])
        val oldSetting = setting
        val oldRequest = params
        assertTrue(accounts.signOut("issued"))
        assertTrue(models.isEmpty())
        assertEquals("selection_changed", failure { withContext(slot) { provider.generateText(oldSetting, input, oldRequest) } })
    }

    @Test fun unsupportedToolsExcludedAndFunctionsNamespaced() = runBlocking {
        login()
        val body = provider.body(input, params.copy(
            model = params.model.copy(tools = setOf(BuiltInTools.ImageGeneration, BuiltInTools.Search)),
            tools = listOf(Tool("lookup", "Lookup", execute = { emptyList() })),
        ), disk.selected!!)
        assertFalse(body.toString().contains("image_generation"))
        assertEquals(listOf("namespace", "web_search"), body.getValue("tools").jsonArray.map { it.jsonObject.field("type") })
    }

    @Test fun incompleteAndLimitsNeverProduceSuccessfulFinishOrReplay() = runBlocking {
        login()
        val slot = UsageAccountSlot().also { it.siwcPermit = accounts.permit(params.model) }
        suspend fun request() = failure { withContext(slot) { provider.streamText(setting, input, params).toList() } }
        frames = frames.take(1)
        assertEquals("stream_interrupted", request())
        frames = listOf("""{"type":"response.incomplete"}""")
        assertEquals("stream_incomplete", request())
        frames = listOf("""{"type":"response.failed","response":{"error":{"code":"subscription_sharing_usage_limit_exceeded"}}}""")
        repeat(2) { assertEquals("subscription_sharing_usage_limit_exceeded", request()) }
        assertEquals(3, requests.count { it.url.encodedPath == "/v1/responses" })
        assertTrue(disk.selected!!.limited)
    }

    @Test fun citationsAndTerminalToolAreRecoveredOnce() = runBlocking {
        login()
        val citation = """{"type":"url_citation","url":"https://example.org","title":"Example"}"""
        val item = """{"id":"msg","type":"message","content":[{"type":"output_text","text":"web","annotations":[$citation]}]}"""
        val tool = """{"type":"function_call","id":"f","call_id":"c","name":"lookup","namespace":"rikkihub","arguments":"{}"}"""
        frames = listOf(
            """{"type":"response.output_text.annotation.added","annotation":$citation}""",
            """{"type":"response.completed","response":{"status":"completed","output":[$item,$tool]}}""",
        )
        val slot = UsageAccountSlot().also { it.siwcPermit = accounts.permit(params.model) }
        val result = withContext(slot) { provider.generateText(setting, input, params) }
        assertEquals(1, result.message.annotations.size)
        assertEquals("lookup", result.message.parts.filterIsInstance<UIMessagePart.Tool>().single().toolName)
    }

    @Test fun missingJwksKeyPreservesUnverifiedRotation() = runBlocking {
        token = normal.replace("3600}", "5}")
        accounts.load()
        accounts.exchange(attempt, redirect, callback)
        token = normal.replace("first", "rotated")
        jwks = """{"keys":[]}"""
        assertEquals("verification_unavailable", failure { accounts.refreshCatalog() })
        assertEquals("rotated", disk.selected!!.pending!!.refresh)
        assertTrue(accounts.signOut("issued"))
        assertTrue(requests.last().payload().contains("token=rotated"))
    }

    @Test fun malformedRotationDoesNotResubmitConsumedRefreshToken() = runBlocking {
        token = normal.replace("3600}", "5}")
        accounts.load()
        accounts.exchange(attempt, redirect, callback)
        token = """{"access_token":"next","expires_in":3600,"token_type":"Bearer"}"""
        assertEquals("invalid_token_response", failure { accounts.refreshCatalog() })
        assertEquals("sign_in_required", failure { accounts.refreshCatalog() })
        assertNull(disk.selected!!.tokens)
    }

    @Test fun editedQueueItemCannotInheritPhoneGrant() = runBlocking {
        login()
        val queue = MessageQueue()
        val item = QueuedMessage(parts = input.first().parts, siwcPermit = accounts.permit(params.model))
        queue.enqueue(item)
        queue.beginEdit(item.id)
        queue.finishEdit(item.id, listOf(UIMessagePart.Text("changed")))
        assertNull(queue.peekNext()!!.siwcPermit)
    }

    private fun String.jsonObject() = Json.parseToJsonElement(this).jsonObject
}
