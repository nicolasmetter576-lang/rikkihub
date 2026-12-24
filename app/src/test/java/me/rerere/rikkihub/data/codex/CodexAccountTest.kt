package me.rerere.rikkihub.data.codex

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import me.rerere.ai.core.ReasoningLevel
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger

class CodexAccountTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `identity is parsed from OAuth ID token`() {
        val payload = """
            {
              "sub": "user-1",
              "email": "user@example.com",
              "name": "Test User",
              "https://api.openai.com/auth": {
                "chatgpt_account_id": "account-1",
                "chatgpt_user_id": "user-1"
              }
            }
        """.trimIndent()
        val token = listOf("{}", payload, "signature")
            .joinToString(".") { Base64.getUrlEncoder().withoutPadding().encodeToString(it.encodeToByteArray()) }

        val identity = parseCodexIdentity(token, json)

        assertEquals("account-1", identity.accountId)
        assertEquals("user-1", identity.userId)
        assertEquals("user@example.com", identity.email)
        assertEquals("Test User", identity.name)
    }

    @Test
    fun `usage JSON exposes five hour and weekly windows`() {
        val usage = parseCodexUsage(
            json.parseToJsonElement(
                """
                    {
                      "rate_limit": {
                        "primary_window": {
                          "used_percent": 25.5,
                          "limit_window_seconds": 18000,
                          "reset_at": 2000000000
                        },
                        "secondary_window": {
                          "used_percent": 70,
                          "limit_window_seconds": 604800,
                          "reset_at": 2000600000
                        }
                      }
                    }
                """.trimIndent()
            ).let { it as kotlinx.serialization.json.JsonObject }
        )

        assertEquals(300L, usage.primary?.windowMinutes)
        assertEquals(25.5, usage.primary?.usedPercent ?: 0.0, 0.0)
        assertEquals(10_080L, usage.secondary?.windowMinutes)
        assertEquals(70.0, usage.secondary?.usedPercent ?: 0.0, 0.0)
    }

    @Test
    fun `usage headers support reset after seconds`() {
        val before = System.currentTimeMillis() / 1000
        val usage = parseCodexUsage(
            Headers.headersOf(
                "x-codex-primary-used-percent", "50",
                "x-codex-primary-reset-after-seconds", "60",
            )
        )

        assertNotNull(usage)
        assertTrue(usage!!.primary!!.resetsAt!! >= before + 60)
    }

    @Test
    fun `free usage exposes monthly limit without empty secondary window`() {
        val usage = parseCodexUsage(
            json.parseToJsonElement(
                """
                    {
                      "rate_limit": {
                        "primary_window": {
                          "used_percent": 12,
                          "limit_window_seconds": 2592000
                        },
                        "secondary_window": null
                      }
                    }
                """.trimIndent()
            ).let { it as kotlinx.serialization.json.JsonObject }
        )

        assertEquals(43_200L, usage.primary?.windowMinutes)
        assertNull(usage.secondary)
    }

    @Test
    fun `round robin skips disabled invalid and exhausted accounts`() {
        val accounts = listOf(
            account("disabled", enabled = false),
            account("invalid", status = CodexTokenStatus.INVALID),
            account(
                "exhausted",
                usage = CodexUsageSnapshot(
                    primary = CodexUsageWindow(usedPercent = 100.0, resetsAt = 2_000_000_000)
                )
            ),
            account("available"),
        )

        assertEquals(3, selectCodexAccountIndex(accounts, startIndex = 0, nowMillis = 1_000))
        assertNull(selectCodexAccountIndex(accounts.dropLast(1), startIndex = 0, nowMillis = 1_000))
    }

    @Test
    fun `auto reasoning omits Codex effort`() {
        assertNull(codexReasoningEffort(ReasoningLevel.AUTO))
        assertEquals("high", codexReasoningEffort(ReasoningLevel.HIGH))
    }

    @Test
    fun `only authentication rejection invalidates refreshed account`() {
        assertTrue(
            isCodexRefreshAuthenticationFailure(
                statusCode = 400,
                responseBody = """{"error":"invalid_grant"}""",
                json = json,
            )
        )
        assertTrue(isCodexRefreshAuthenticationFailure(401, "", json))
        assertEquals(
            false,
            isCodexRefreshAuthenticationFailure(
                statusCode = 500,
                responseBody = """{"error":"server_error"}""",
                json = json,
            )
        )
        assertEquals(
            false,
            isCodexRefreshAuthenticationFailure(
                statusCode = 400,
                responseBody = "temporarily malformed",
                json = json,
            )
        )
    }

    @Test
    fun `refresh rejection can carry a nested revoked token code`() {
        assertTrue(isCodexRefreshAuthenticationFailure(
            400, """{"error":{"code":"refresh_token_invalidated"}}""", json,
        ))
    }

    @Test
    fun `max uses the actual max effort when available`() {
        assertEquals("max", codexReasoningEffort(ReasoningLevel.MAX))
    }

    @Test
    fun `plan type parses from id token first then same-account access token and normalizes case`() {
        val freeIdToken = jwt("""{"sub":"u1","email":"a@b.c","https://api.openai.com/auth":{"chatgpt_account_id":"acc-1","chatgpt_plan_type":"  FREE  "}}""")
        val plusAccessToken = jwt("""{"https://api.openai.com/auth":{"chatgpt_account_id":"acc-1","chatgpt_plan_type":"Plus"}}""")
        val noPlanIdToken = jwt("""{"sub":"u1","email":"a@b.c","https://api.openai.com/auth":{"chatgpt_account_id":"acc-1"}}""")
        val proAccessToken = jwt("""{"https://api.openai.com/auth":{"chatgpt_account_id":"acc-1","chatgpt_plan_type":"PRO"}}""")
        val wrongAccountAccessToken = jwt("""{"https://api.openai.com/auth":{"chatgpt_account_id":"acc-2","chatgpt_plan_type":"free"}}""")

        val fromId = parseCodexIdentity(freeIdToken, json, plusAccessToken)
        assertEquals("free", fromId.planType)

        val fromAccess = parseCodexIdentity(noPlanIdToken, json, proAccessToken)
        assertEquals("pro", fromAccess.planType)

        // Opaque, corrupted, or cross-account access_token silently returns null and never fails login
        assertNull(parseCodexIdentity(noPlanIdToken, json, "opaque-token").planType)
        assertNull(parseCodexIdentity(noPlanIdToken, json, "a.!!!not-base64!!!.c").planType)
        assertNull(parseCodexIdentity(noPlanIdToken, json, wrongAccountAccessToken).planType)
        assertNull(parseCodexIdentity(noPlanIdToken, json, null).planType)

        assertEquals(true, account("free", planType = "Free").freePlan())
        assertTrue(account("free", planType = "Free").isKnownFreePlan())
        assertEquals(false, account("plus", planType = "plus").freePlan())
        assertFalse(account("plus", planType = "plus").isKnownFreePlan())
        assertNull(account("unknown", planType = null).freePlan())
        assertFalse(account("unknown", planType = null).isKnownFreePlan())
    }

    @Test
    fun `legacy stored account json loads compatibly and hints plan in memory without persisting`() {
        val accessJwt = jwt("""{"https://api.openai.com/auth":{"chatgpt_account_id":"acc-live","chatgpt_plan_type":"Free"}}""")
        val expiredJwt = jwt("""{"https://api.openai.com/auth":{"chatgpt_account_id":"acc-expired","chatgpt_plan_type":"free"}}""")
        val mismatchedJwt = jwt("""{"https://api.openai.com/auth":{"chatgpt_account_id":"acc-other","chatgpt_plan_type":"free"}}""")
        val legacyJson = """
            {
              "accounts": [
                {
                  "id": "u1:acc-live",
                  "name": "Live",
                  "chatgptAccountId": "acc-live",
                  "accessToken": "$accessJwt",
                  "refreshToken": "r1",
                  "expiresAt": ${Long.MAX_VALUE},
                  "tokenStatus": "AVAILABLE",
                  "models": [{"slug": "gpt-5.5", "name": "GPT-5.5"}]
                },
                {
                  "id": "u2:acc-expired",
                  "name": "Expired",
                  "chatgptAccountId": "acc-expired",
                  "accessToken": "$expiredJwt",
                  "refreshToken": "r2",
                  "expiresAt": 1,
                  "tokenStatus": "AVAILABLE"
                },
                {
                  "id": "u3:acc-mismatch",
                  "name": "Mismatch",
                  "chatgptAccountId": "acc-mismatch",
                  "accessToken": "$mismatchedJwt",
                  "refreshToken": "r3",
                  "expiresAt": ${Long.MAX_VALUE},
                  "tokenStatus": "AVAILABLE"
                }
              ]
            }
        """.trimIndent()
        val decoded = json.decodeFromString<CodexAccountState>(legacyJson)
        assertNull(decoded.accounts[0].planType)
        assertNull(decoded.accounts[0].models.single().useResponsesLite)

        val writes = AtomicInteger()
        val repo = CodexAccountRepository(decoded, OkHttpClient(), json) { writes.incrementAndGet() }

        assertEquals(0, writes.get())
        assertEquals("free", repo.accounts.value[0].planType)
        assertNull(repo.accounts.value[1].planType)
        assertEquals(CodexTokenStatus.EXPIRED, repo.accounts.value[1].tokenStatus)
        assertNull(repo.accounts.value[2].planType)
    }

    @Test
    fun `refresh updates plan type and clears stale free plan when claim is absent`() = runBlocking {
        val upgradedId = jwt("""{"sub":"u1","https://api.openai.com/auth":{"chatgpt_account_id":"acc-1"}}""")
        val upgradedPlus = jwt("""{"sub":"u1","https://api.openai.com/auth":{"chatgpt_account_id":"acc-1","chatgpt_plan_type":"Plus"}}""")
        var responseBody = """{"access_token":"opaque-after-upgrade","id_token":"$upgradedId","refresh_token":"r2","expires_in":3600}"""
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).code(200).message("OK").protocol(Protocol.HTTP_1_1)
                .body(responseBody.toResponseBody()).build()
        }.build()
        val initial = account("free-user", planType = "free").copy(chatgptAccountId = "acc-1", expiresAt = 0L)
        val repo = CodexAccountRepository(CodexAccountState(listOf(initial)), client, json) {}

        val unknownAfterUpgrade = repo.fresh(initial)
        assertNull(unknownAfterUpgrade.planType)
        assertNull(unknownAfterUpgrade.freePlan())

        responseBody = """{"access_token":"opaque-2","id_token":"$upgradedPlus","refresh_token":"r3","expires_in":3600}"""
        val plusAfterRefresh = repo.fresh(unknownAfterUpgrade, rejected = true)
        assertEquals("plus", plusAfterRefresh.planType)
        assertEquals(false, plusAfterRefresh.freePlan())
    }

    private fun jwt(payload: String): String = listOf("{}", payload, "sig")
        .joinToString(".") { Base64.getUrlEncoder().withoutPadding().encodeToString(it.encodeToByteArray()) }

    private fun account(
        id: String,
        enabled: Boolean = true,
        status: CodexTokenStatus = CodexTokenStatus.AVAILABLE,
        usage: CodexUsageSnapshot? = null,
        planType: String? = null,
    ) = CodexAccount(
        id = id,
        name = id,
        chatgptAccountId = "workspace-$id",
        accessToken = "token",
        refreshToken = "refresh",
        expiresAt = Long.MAX_VALUE,
        enabled = enabled,
        tokenStatus = status,
        usage = usage,
        planType = planType,
    )
}
