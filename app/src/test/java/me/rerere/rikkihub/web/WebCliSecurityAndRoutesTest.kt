package me.rerere.rikkihub.web

import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.auth.Authentication
import io.ktor.server.auth.authenticate
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WebCliSecurityAndRoutesTest {

    @get:Rule
    val tmp: TemporaryFolder = TemporaryFolder()

    private fun testCliBoundary(
        config: WebAuthConfig,
        block: suspend HttpClient.() -> Unit,
    ) = testApplication {
        val security = WebAuthSecurity(tmp.newFolder("web-auth"))
        application {
            install(ContentNegotiation) { json(JsonInstant) }
            installWebApiStatusPages()
            install(Authentication) { installWebJwtAuth(security) { config } }
            installWebApiBoundary { config }
            routing {
                route("/api") {
                    publicWebApiRoutes(
                        security = security,
                        rateLimiter = WebAuthRateLimiter(globalAttemptLimit = 1000, hostFailureLimit = 1000),
                    ) { config }
                    authenticate(WEB_OPEN_PROVIDER, WEB_JWT_PROVIDER) {
                        post("/conversations/{id}/cli") {
                            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
                        }
                        post("/conversations/{id}/cli/restart") {
                            call.respond(HttpStatusCode.OK, mapOf("status" to "restarted"))
                        }
                        for (operation in listOf("shell", "catalog", "option", "compact")) {
                            post("/conversations/{id}/cli/$operation") {
                                call.respond(HttpStatusCode.Accepted, mapOf("status" to "accepted"))
                            }
                        }
                    }
                }
            }
        }
        createClient {}.block()
    }

    @Test
    fun `open LAN uses the normal web boundary for conversation CLI controls`() =
        testCliBoundary(WebAuthConfig(jwtEnabled = false, accessPassword = "")) {
            val convId = "00000000-0000-0000-0000-000000000001"
            val endpoints = listOf(
                "/api/conversations/$convId/cli" to """{"agentId":"claude-code"}""",
                "/api/conversations/$convId/cli/restart" to "{}",
                "/api/conversations/$convId/cli/shell" to """{"command":"ls"}""",
                "/api/conversations/$convId/cli/catalog" to "{}",
                "/api/conversations/$convId/cli/option" to "{}",
                "/api/conversations/$convId/cli/compact" to "{}",
            )
            for ((path, body) in endpoints) {
                val res = post(path) {
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
                assertTrue("$path returned ${res.status}", res.status.isSuccess())
            }
        }

    @Test
    fun `authenticated JWT allows conversation CLI controls`() =
        testCliBoundary(WebAuthConfig(jwtEnabled = true, accessPassword = "secret")) {
            val tokenRes = post("/api/auth/token") {
                contentType(ContentType.Application.Json)
                setBody("""{"password":"secret"}""")
            }
            assertEquals(HttpStatusCode.OK, tokenRes.status)
            val token = JsonInstant.parseToJsonElement(tokenRes.bodyAsText())
                .jsonObject["token"]!!.jsonPrimitive.content

            val convId = "00000000-0000-0000-0000-000000000001"
            val cliRes = post("/api/conversations/$convId/cli") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"agentId":"claude-code"}""")
            }
            assertEquals(HttpStatusCode.OK, cliRes.status)

            val restartRes = post("/api/conversations/$convId/cli/restart") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("{}")
            }
            assertEquals(HttpStatusCode.OK, restartRes.status)

            val shellRes = post("/api/conversations/$convId/cli/shell") {
                header(HttpHeaders.Authorization, "Bearer $token")
                contentType(ContentType.Application.Json)
                setBody("""{"command":"ls"}""")
            }
            assertEquals(HttpStatusCode.Accepted, shellRes.status)
        }
}
