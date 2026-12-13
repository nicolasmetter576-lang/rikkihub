package me.rerere.rikkihub.data.codex

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import me.rerere.rikkihub.web.WebAuthConfig
import me.rerere.rikkihub.web.canManageCodex
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class CodexSessionTest {
    private val first = CodexAccount("a", name = "A", chatgptAccountId = "one",
        accessToken = "old", refreshToken = "initial", expiresAt = 0L)
    private val second = first.copy(id = "b", chatgptAccountId = "two", expiresAt = Long.MAX_VALUE)

    private fun mock(answer: (Request) -> Pair<Int, String>) = OkHttpClient.Builder().addInterceptor {
        val (code, body) = answer(it.request())
        Response.Builder().request(it.request()).code(code).message("mock").protocol(Protocol.HTTP_1_1)
            .body(body.toResponseBody()).build()
    }.build()

    @Test fun simultaneousRefreshUsesOneGrantAndDoesNotBlockSecondAccount() = runBlocking {
        val called = AtomicInteger()
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val repo = CodexAccountRepository(CodexAccountState(listOf(first, second)), mock {
            called.incrementAndGet()
            started.complete(Unit)
            release.await(5, TimeUnit.SECONDS)
            200 to """{"access_token":"new","refresh_token":"rotated","expires_in":3600}"""
        }, Json) {}
        val requests = List(12) { async { repo.fresh(first) } }
        started.await()
        try {
            withTimeout(2000) { repo.setEnabled(second.id, false) }
        } finally {
            release.countDown()
        }
        assertTrue(requests.awaitAll().all { it.refreshToken == "rotated" })
        assertEquals(1, called.get())
        repo.markInvalid(first)
        assertEquals(CodexTokenStatus.AVAILABLE, repo.byKey(first.key).tokenStatus)
        assertFalse(repo.byKey(second.key).enabled)
    }

    @Test fun failedSaveIsNotPublished() = runBlocking {
        val repo = CodexAccountRepository(CodexAccountState(listOf(second)), mock { error("no HTTP") }, Json) {
            throw IOException("storage")
        }
        assertTrue(runCatching { repo.setEnabled(second.id, false) }.exceptionOrNull() is IOException)
        assertTrue(repo.byKey(second.key).enabled)
    }

    @Test fun differentLoginAddedDisabledWithOriginalUntouched() = runBlocking {
        val repo = CodexAccountRepository(CodexAccountState(listOf(second)), mock { error("no HTTP") }, Json) {}
        repo.saveLogin(first, mismatched = true)
        assertFalse(repo.byKey(first.key).enabled)
        assertEquals(second, repo.byKey(second.key))
    }

    @Test fun deviceFlowPollsAndUsesDeviceCallback() = runBlocking {
        var poll = 0
        val client = mock { request ->
            when (request.url.encodedPath) {
                "/api/accounts/deviceauth/usercode" -> 200 to """{"usercode":"demo","device_auth_id":"d","interval":"1"}"""
                "/api/accounts/deviceauth/token" -> if (poll++ == 0) 403 to "" else
                    200 to """{"authorization_code":"c","code_verifier":"test"}"""
                "/oauth/token" -> {
                    val form = request.body as okhttp3.FormBody
                    assertEquals("https://auth.openai.com/deviceauth/callback", form.value(3))
                    200 to "mock-login"
                }
                else -> error("unexpected request")
            }
        }
        assertEquals("mock-login", CodexOAuthManager.deviceLogin(client) { assertEquals("demo", it) })
        assertEquals(2, poll)
    }

@Test fun obsoleteUnauthorizedResponseCannotInvalidateANewerLogin() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val repo = CodexAccountRepository(CodexAccountState(listOf(first)), mock {
            started.complete(Unit)
            release.await(5, TimeUnit.SECONDS)
            400 to """{"error":{"code":"refresh_token_reused"}}"""
        }, Json) {}
        val request = async { runCatching { repo.fresh(first) } }
        started.await()
        try {
            repo.saveLogin(first.copy(accessToken = "replacement", refreshToken = "new",
                expiresAt = Long.MAX_VALUE, tokenStatus = CodexTokenStatus.AVAILABLE), false)
        } finally {
            release.countDown()
        }
        assertTrue(request.await().isFailure)
        assertEquals(CodexTokenStatus.AVAILABLE, repo.byKey(first.key).tokenStatus)
        assertEquals("replacement", repo.byKey(first.key).accessToken)
    }

    @Test fun persistedDisabledAccountStaysDisabledDuringRefresh() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val repo = CodexAccountRepository(CodexAccountState(listOf(first)), mock {
            started.complete(Unit)
            release.await(5, TimeUnit.SECONDS)
            200 to """{"access_token":"renewed","refresh_token":"next","expires_in":3600}"""
        }, Json) {}
        val request = async { repo.fresh(first) }
        started.await()
        try {
            repo.setEnabled(first.id, false)
        } finally {
            release.countDown()
        }
        assertFalse(request.await().enabled)
        assertFalse(repo.byKey(first.key).enabled)
    }

    @Test fun quotaSnapshotsDoNotLoseWindowsOrMoveBackwards() = runBlocking {
        val repo = CodexAccountRepository(CodexAccountState(listOf(second)), mock { error("Unexpected HTTP") }, Json) {}
        repo.updateUsage(second, CodexUsageSnapshot(secondary = CodexUsageWindow(20.0), updatedAt = 10))
        repo.updateUsage(second, CodexUsageSnapshot(primary = CodexUsageWindow(30.0), updatedAt = 15))
        repo.updateUsage(second, CodexUsageSnapshot(primary = CodexUsageWindow(5.0), updatedAt = 13))
        val result = repo.byKey(second.key).usage!!
        assertEquals(30.0, result.primary?.usedPercent)
        assertEquals(20.0, result.secondary?.usedPercent)
    }

    @Test fun remoteManagementNeedsBothTlsAndAuthenticatedSession() {
        val config = WebAuthConfig(true, "mock")
        assertTrue(canManageCodex(config, secure = true, authenticated = true))
        assertFalse(canManageCodex(config, secure = false, authenticated = true))
        assertFalse(canManageCodex(config, secure = true, authenticated = false))
        assertFalse(canManageCodex(config.copy(jwtEnabled = false), true, true))
        assertTrue(canManageCodex(config.copy(localhostOnly = true), false, false))
    }
}
