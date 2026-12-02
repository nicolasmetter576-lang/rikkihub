package me.rerere.rikkihub.web

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Cross-version contract for web credentials: tokens minted by the 2.68.1 build
 * (Auth0 java-jwt) and still sitting in browsers must keep the exact same
 * accept/reject behavior. The literals below were produced by that build with
 * [SECRET] at [T0]; edge cases mirror what Auth0 enforced.
 */
class WebAuthTokenCompatTest {

    @get:Rule
    val tmp: TemporaryFolder = TemporaryFolder()

    private val active = WebAuthConfig(jwtEnabled = true, accessPassword = "s3cret")

    private fun newSecurity(now: AtomicLong): WebAuthSecurity {
        val dir = tmp.newFolder()
        File(dir, "web-auth-secret.bin").writeBytes(SECRET)
        return WebAuthSecurity(dir, nowMillis = now::get)
    }

    private fun withServer(
        now: AtomicLong,
        block: suspend HttpClient.(WebAuthSecurity) -> Unit,
    ) = testApplication {
        val security = newSecurity(now)
        application {
            install(ContentNegotiation) { json(JsonInstant) }
            installWebApiStatusPages()
            install(Authentication) { installWebJwtAuth(security) { active } }
            routing {
                route("/api") {
                    authenticate(WEB_OPEN_PROVIDER, WEB_JWT_PROVIDER) {
                        authenticatedWebAuthRoutes(security) { active }
                        get("/settings") { call.respondText("ok") }
                    }
                }
            }
        }
        client.block(security)
    }

    private suspend fun HttpClient.viaCookie(token: String) =
        get("/api/settings") { header(HttpHeaders.Cookie, "$WEB_SESSION_COOKIE=$token") }.status

    private suspend fun HttpClient.viaBearer(token: String) =
        get("/api/settings") { header(HttpHeaders.Authorization, "Bearer $token") }.status

    // ---- tokens minted by 2.68.1 ----

    @Test
    fun `old session cookie and bearer are still admitted`() = withServer(AtomicLong(T0 + 3_600_000)) {
        assertEquals(HttpStatusCode.OK, viaCookie(GOLDEN_SESSION))
        assertEquals(HttpStatusCode.OK, viaBearer(GOLDEN_SESSION))
    }

    @Test
    fun `old session expires at its exp second`() {
        val exp = claims(GOLDEN_SESSION)["exp"]!!.jsonPrimitive.long * 1000
        withServer(AtomicLong(exp - 1)) { assertEquals(HttpStatusCode.OK, viaCookie(GOLDEN_SESSION)) }
        withServer(AtomicLong(exp)) { assertEquals(HttpStatusCode.Unauthorized, viaCookie(GOLDEN_SESSION)) }
    }

    @Test
    fun `old session is refused before its iat second`() {
        val iat = claims(GOLDEN_SESSION)["iat"]!!.jsonPrimitive.long * 1000
        withServer(AtomicLong(iat)) { assertEquals(HttpStatusCode.OK, viaCookie(GOLDEN_SESSION)) }
        withServer(AtomicLong(iat - 1)) { assertEquals(HttpStatusCode.Unauthorized, viaCookie(GOLDEN_SESSION)) }
    }

    @Test
    fun `old session can mint a ticket capped by its own expiry and can log out`() {
        val now = AtomicLong(claims(GOLDEN_SESSION)["exp"]!!.jsonPrimitive.long * 1000 - 10_000)
        withServer(now) { security ->
            val minted = post("/api/auth/ticket") {
                header(HttpHeaders.Cookie, "$WEB_SESSION_COOKIE=$GOLDEN_SESSION")
                contentType(ContentType.Application.Json)
                setBody("""{"scope":"ws","target":"/api/terminal"}""")
            }
            assertEquals(HttpStatusCode.OK, minted.status)
            val body = JsonInstant.parseToJsonElement(minted.bodyAsText()).jsonObject
            assertEquals(now.get() + 10_000, body["expiresAt"]!!.jsonPrimitive.long)
            val ticket = body["ticket"]!!.jsonPrimitive.content
            assertTrue(security.consumeTicket(ticket, active, WebTicketScope.WS, "/api/terminal"))

            assertEquals(HttpStatusCode.OK, post("/api/auth/logout") {
                header(HttpHeaders.Cookie, "$WEB_SESSION_COOKIE=$GOLDEN_SESSION")
            }.status)
            assertEquals(HttpStatusCode.Unauthorized, viaCookie(GOLDEN_SESSION))
        }
    }

    @Test
    fun `old ticket is consumed once at its target and never as a cookie`() {
        val security = newSecurity(AtomicLong(T0 + 1_000))
        assertFalse(security.consumeTicket(GOLDEN_TICKET, active, WebTicketScope.WS, "/api/other"))
        assertTrue(security.consumeTicket(GOLDEN_TICKET, active, WebTicketScope.WS, "/api/terminal"))
        assertFalse(security.consumeTicket(GOLDEN_TICKET, active, WebTicketScope.WS, "/api/terminal"))
        withServer(AtomicLong(T0 + 1_000)) { assertEquals(HttpStatusCode.Unauthorized, viaCookie(GOLDEN_TICKET)) }
    }

    @Test
    fun `old ticket expires at its exp second`() {
        val exp = claims(GOLDEN_TICKET)["exp"]!!.jsonPrimitive.long * 1000
        assertTrue(newSecurity(AtomicLong(exp - 1)).consumeTicket(GOLDEN_TICKET, active, WebTicketScope.WS, "/api/terminal"))
        assertFalse(newSecurity(AtomicLong(exp)).consumeTicket(GOLDEN_TICKET, active, WebTicketScope.WS, "/api/terminal"))
    }

    // ---- hand-made variants signed with the same key ----

    @Test
    fun `audience may be a string or an array containing ours`() = withServer(AtomicLong(T0 + 1_000)) {
        val base = claims(GOLDEN_SESSION)
        val aud = (base["aud"] as? JsonArray)?.single() ?: base["aud"]!!
        assertEquals(HttpStatusCode.OK, viaCookie(sign(base + ("aud" to aud))))
        assertEquals(HttpStatusCode.OK, viaCookie(sign(base + ("aud" to JsonArray(listOf(JsonPrimitive("x"), aud))))))
        assertEquals(HttpStatusCode.Unauthorized, viaCookie(sign(base + ("aud" to JsonPrimitive("x")))))
        assertEquals(HttpStatusCode.Unauthorized, viaCookie(sign(base - "aud")))
    }

    @Test
    fun `issuer subject and not-before are enforced`() = withServer(AtomicLong(T0 + 1_000)) {
        val base = claims(GOLDEN_SESSION)
        assertEquals(HttpStatusCode.OK, viaCookie(sign(base)))
        assertEquals(HttpStatusCode.Unauthorized, viaCookie(sign(base + ("iss" to JsonPrimitive("x")))))
        assertEquals(HttpStatusCode.Unauthorized, viaCookie(sign(base - "iss")))
        assertEquals(HttpStatusCode.Unauthorized, viaCookie(sign(base + ("sub" to JsonPrimitive("x")))))
        assertEquals(HttpStatusCode.Unauthorized, viaCookie(sign(base - "sub")))
        assertEquals(HttpStatusCode.Unauthorized, viaCookie(sign(base + ("nbf" to JsonPrimitive((T0 + 60_000) / 1000)))))
        assertEquals(HttpStatusCode.OK, viaCookie(sign(base + ("nbf" to JsonPrimitive(T0 / 1000)))))
    }

    @Test
    fun `signature and algorithm are enforced`() = withServer(AtomicLong(T0 + 1_000)) {
        val base = claims(GOLDEN_SESSION)
        val (h, p, s) = GOLDEN_SESSION.split('.')
        val flipped = (if (s[0] == 'A') 'B' else 'A') + s.substring(1)
        assertEquals(HttpStatusCode.Unauthorized, viaCookie("$h.$p.$flipped"))
        assertEquals(HttpStatusCode.Unauthorized, viaCookie("$h.$p."))
        assertEquals(HttpStatusCode.Unauthorized, viaCookie(sign(base, header = """{"alg":"none","typ":"JWT"}""")))
        assertEquals(HttpStatusCode.Unauthorized, viaCookie(sign(base, header = """{"alg":"HS512","typ":"JWT"}""")))
        assertEquals(HttpStatusCode.Unauthorized, viaCookie(sign(base, key = ByteArray(32))))
    }

    @Test
    fun `malformed tokens are refused`() = withServer(AtomicLong(T0 + 1_000)) {
        val (h, p, s) = GOLDEN_SESSION.split('.')
        // "$h.!!!.$s" (undecodable payload) answered 500 under Auth0; it is a plain 401 now.
        for (bad in listOf("$h.$p", "$h.$p.$s.$s", "garbage", "a.b.c", ".$p.$s", "$h.!!!.$s")) {
            assertEquals(bad, HttpStatusCode.Unauthorized, viaCookie(bad))
        }
    }

    private companion object {
        val SECRET = ByteArray(32) { it.toByte() }
        const val T0 = 1_780_000_000_123L

        const val GOLDEN_SESSION =
            "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJyaWtraWh1Yi13ZWIiLCJhdWQiOiJyaWtraWh1Yi13ZWItY2xpZW50Iiwic3ViIjoid2ViLWFjY2VzcyIsInR5cCI6IndlYl9zZXNzaW9uIiwiZXBvIjoiNDUwY2Q0ZGE4M2ExYjhkYjRiNWVlNmZhMThiMzg5OTIwMWMzOTVjOGY3NDI3YjVlMWMwZjI3YjYwYzVkNDI0YiIsImp0aSI6Ijk3ODA3MmIzLTU5ZWItNDQ0NS04YmU4LWY0OWQyNTQ5YjE1NCIsImlhdCI6MTc4MDAwMDAwMCwiZXhwIjoxNzgyNTkyMDAwfQ.ndNzUBq5Abnb01ZmKbWpwGo2w2ofKalf-Kx0OgHE2Ho"
        const val GOLDEN_TICKET =
            "eyJhbGciOiJIUzI1NiIsInR5cCI6IkpXVCJ9.eyJpc3MiOiJyaWtraWh1Yi13ZWIiLCJhdWQiOiJyaWtraWh1Yi13ZWItY2xpZW50Iiwic3ViIjoid2ViLWFjY2VzcyIsInR5cCI6IndlYl90aWNrZXQiLCJlcG8iOiI0NTBjZDRkYTgzYTFiOGRiNGI1ZWU2ZmExOGIzODk5MjAxYzM5NWM4Zjc0MjdiNWUxYzBmMjdiNjBjNWQ0MjRiIiwic2NwIjoid3MiLCJ0Z3QiOiIvYXBpL3Rlcm1pbmFsIiwic2lkIjoiOTc4MDcyYjMtNTllYi00NDQ1LThiZTgtZjQ5ZDI1NDliMTU0IiwianRpIjoiOGQzNTM4MDgtNmQ0NC00NGU5LTliNTgtZDE5MTNlZGM4YTNmIiwiaWF0IjoxNzgwMDAwMDAwLCJleHAiOjE3ODAwMDAwOTB9.OmrzsxWj5NKSi5Ur1y1-xmbD54_WWiJiU1puD8qWI6Y"

        private val b64 = Base64.getUrlEncoder().withoutPadding()

        fun claims(token: String): JsonObject =
            JsonInstant.parseToJsonElement(String(Base64.getUrlDecoder().decode(token.split('.')[1]))).jsonObject

        fun sign(
            claims: Map<String, kotlinx.serialization.json.JsonElement>,
            header: String = """{"alg":"HS256","typ":"JWT"}""",
            key: ByteArray = SECRET,
        ): String {
            val signingInput = b64.encodeToString(header.toByteArray()) + "." +
                b64.encodeToString(JsonObject(claims).toString().toByteArray())
            val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(key, "HmacSHA256")) }
            return signingInput + "." + b64.encodeToString(mac.doFinal(signingInput.toByteArray()))
        }
    }
}
