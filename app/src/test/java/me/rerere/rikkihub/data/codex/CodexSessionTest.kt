package me.rerere.rikkihub.data.codex

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.web.refreshCodexAccountAndCatalog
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

    @Test fun dialogImagePolicyThreeStatesForwardCompatibilityAndToolIndependence() = runBlocking {
        val baseModel = Model("gpt-6-lite")
        val modelWithImageAndSearch = baseModel.copy(tools = setOf(BuiltInTools.Search, BuiltInTools.ImageGeneration))
        val id = baseModel.id.toString()

        // Default (follow model)
        val follow = CodexDialog()
        assertEquals(CodexImagePolicy.OFF, follow.effectiveImagePolicy(baseModel))
        assertEquals(CodexImagePolicy.MODEL, follow.effectiveImagePolicy(modelWithImageAndSearch))
        assertEquals(modelWithImageAndSearch.tools, follow.modelFor(modelWithImageAndSearch).tools)

        // Allow + search off do not clobber each other
        val allowNoSearch = CodexDialog(search = "off", imageGeneration = mapOf(id to true))
        assertEquals(CodexImagePolicy.PREFER, allowNoSearch.effectiveImagePolicy(baseModel))
        assertEquals(setOf(BuiltInTools.ImageGeneration), allowNoSearch.modelFor(modelWithImageAndSearch).tools)

        // Off + search native do not clobber each other
        val offNativeSearch = CodexDialog(search = "native", imageGeneration = mapOf(id to false))
        assertEquals(CodexImagePolicy.OFF, offNativeSearch.effectiveImagePolicy(modelWithImageAndSearch))
        assertEquals(setOf(BuiltInTools.Search), offNativeSearch.modelFor(modelWithImageAndSearch).tools)

        // inherited() preserves imageGeneration alongside account/fast/search
        val full = CodexDialog(
            account = first.key,
            fast = setOf(id),
            search = "native",
            turn = CodexTurn("r1", first.key, "gpt-6-lite", true, true, 16000, modelUuid = id, imageGeneration = CodexImagePolicy.PREFER, approvedImageTrial = "tok"),
            conflict = "trial",
            normalOnce = true,
            trial = "tok",
            approvedTrial = "tok",
            imageGeneration = mapOf(id to true),
        )
        assertEquals(CodexDialog(first.key, setOf(id), "native", imageGeneration = mapOf(id to true)), full.inherited())

        // CodexTurn.modelFor applies frozen imageGeneration and search
        val frozenOff = CodexTurn("t1", first.key, "gpt-6-lite", false, false, 8000, modelUuid = id, search = "native", imageGeneration = CodexImagePolicy.OFF)
        assertEquals(setOf(BuiltInTools.Search), frozenOff.modelFor(modelWithImageAndSearch).tools)
        assertEquals(8000, frozenOff.modelFor(modelWithImageAndSearch).contextLength)
        val legacyNull = CodexTurn("t2", first.key, "gpt-6-lite", false, false, 9000, modelUuid = id, search = "off", imageGeneration = null)
        assertEquals(setOf(BuiltInTools.ImageGeneration), legacyNull.modelFor(modelWithImageAndSearch).tools)

        // Forward-compatible decode ignores unknown fields in dialog and nested turn
        val dao = InMemoryCodexDialogDao()
        dao.save(listOf(CodexDialogEntity(
            "conv-future",
            """{"account":"k1","imageGeneration":{"$id":true},"futureField":123,"turn":{"id":"t1","key":"k1","model":"m","pinned":true,"fast":false,"contextLength":4000,"futureTurnField":"abc"}}""",
        )))
        val sessions = CodexSessions(dao)
        val loaded = sessions.get("conv-future")
        assertEquals("k1", loaded.account)
        assertEquals(mapOf(id to true), loaded.imageGeneration)
        assertEquals("t1", loaded.turn?.id)
    }

    @Test fun sessionsChangeImageActionsAndTurnConsistency() = runBlocking {
        val dao = InMemoryCodexDialogDao()
        val sessions = CodexSessions(dao)
        val repo = CodexAccountRepository(CodexAccountState(listOf(first, second)), mock { error("no HTTP") }, Json) {}
        val model = Model("gpt-6-lite")
        val modelId = model.id.toString()

        sessions.edit("c1") { it.copy(conflict = "trial", trial = "${first.key}/$modelId/image_generation_plan") }
        sessions.change("c1", "image_allow", null, modelId, repo)
        val afterAllow = sessions.get("c1")
        assertEquals(mapOf(modelId to true), afterAllow.imageGeneration)
        assertNull(afterAllow.conflict)
        assertNull(afterAllow.trial)

        // Turn matches current dialog, then becomes inconsistent on image_off
        val turn = CodexTurn("run-1", second.key, model.modelId, pinned = false, fast = false, contextLength = 4000, modelUuid = modelId, imageGeneration = CodexImagePolicy.PREFER)
        assertTrue(sessions.isTurnConsistent("c1", turn, model))

        sessions.change("c1", "image_off", null, modelId, repo)
        assertEquals(mapOf(modelId to false), sessions.get("c1").imageGeneration)
        assertFalse(sessions.isTurnConsistent("c1", turn, model))

        sessions.change("c1", "image_default", null, modelId, repo)
        assertTrue(sessions.get("c1").imageGeneration.isEmpty())

        // Paused turn keeps its conflict when settings change
        sessions.edit("c2") {
            it.copy(turn = turn.copy(paused = true), conflict = "interrupted")
        }
        sessions.change("c2", "account", second.key, null, repo)
        assertEquals("interrupted", sessions.get("c2").conflict)
        assertEquals(second.key, sessions.get("c2").account)

        // normalOnce turn remains consistent until fast is modified
        sessions.edit("c3") { it.copy(fast = setOf(modelId), normalOnce = false) }
        val normalTurn = CodexTurn("run-normal", second.key, model.modelId, pinned = false, fast = false, contextLength = 4000, modelUuid = modelId, imageGeneration = CodexImagePolicy.OFF)
        sessions.markNormalOnceTurn("c3", "run-normal")
        assertTrue(sessions.isTurnConsistent("c3", normalTurn, model))
        sessions.change("c3", "fast", null, modelId, repo)
        sessions.change("c3", "fast", null, modelId, repo)
        assertFalse(sessions.isTurnConsistent("c3", normalTurn, model))

        // image trial and audio/original trial write to independent fields and invalidate turn consistency
        val imageToken = "${first.key}/$modelId/$CODEX_IMAGE_PLAN_REASON"
        val audioToken = "${first.key}/$modelId/audio"
        sessions.edit("c4") { it.copy(conflict = "trial", trial = imageToken) }
        sessions.change("c4", "trial", null, null, repo)
        assertEquals(imageToken, sessions.get("c4").approvedImageTrial)
        assertNull(sessions.get("c4").approvedTrial)
        assertFalse(sessions.isTurnConsistent("c4", normalTurn, model))

        sessions.edit("c4") { it.copy(conflict = "trial", trial = audioToken) }
        sessions.change("c4", "trial", null, null, repo)
        assertEquals(imageToken, sessions.get("c4").approvedImageTrial)
        assertEquals(audioToken, sessions.get("c4").approvedTrial)

        // clearStaleConflict wipes both approvedTrial and approvedImageTrial when no turn is paused
        sessions.change("c4", "image_off", null, modelId, repo)
        val afterClear = sessions.get("c4")
        assertNull(afterClear.approvedTrial)
        assertNull(afterClear.approvedImageTrial)
        assertNull(afterClear.trial)
        assertNull(afterClear.conflict)
    }

    @Test fun parseCodexModelsReadsUseResponsesLiteAndRequirementsDistinguishInputVsGeneration() {
        val caps = parseCodexModels(Json.parseToJsonElement("""
            {
              "models": [
                {"slug": "gpt-6-lite", "visibility": "list", "use_responses_lite": true, "input_modalities": ["text", "image"]},
                {"slug": "gpt-5.5", "visibility": "list", "use_responses_lite": false, "input_modalities": ["text"]},
                {"slug": "gpt-legacy", "visibility": "list"}
              ]
            }
        """.trimIndent()).jsonObject)
        assertEquals(true, caps.first { it.slug == "gpt-6-lite" }.useResponsesLite)
        assertEquals(false, caps.first { it.slug == "gpt-5.5" }.useResponsesLite)
        assertNull(caps.first { it.slug == "gpt-legacy" }.useResponsesLite)

        val noVisionAccount = second.copy(models = caps, planType = "plus")
        val freeVisionAccount = second.copy(id = "free", models = caps, planType = "free")
        val textOnlyImageGenModel = Model("gpt-5.5", tools = setOf(BuiltInTools.ImageGeneration))
        val visionImageGenModel = Model("gpt-6-lite", tools = setOf(BuiltInTools.ImageGeneration))

        // No input image -> no hard conflict, soft image_generation_model reason
        val genOnly = CodexRequirements(textOnlyImageGenModel, false, emptyList())
        assertTrue(genOnly.conflicts(noVisionAccount, pinned = false).isEmpty())
        assertEquals(CODEX_IMAGE_MODEL_REASON, genOnly.imageGenerationReason(noVisionAccount))

        // Actual input image -> hard "image" conflict
        val withInputImage = CodexRequirements(textOnlyImageGenModel, false, listOf(UIMessagePart.Image("data:image/png;base64,QQ==")))
        assertTrue("image" in withInputImage.conflicts(noVisionAccount, pinned = false))

        // Free account with vision model -> soft image_generation_plan reason
        val onFree = CodexRequirements(visionImageGenModel, false, emptyList())
        assertTrue(onFree.conflicts(freeVisionAccount, pinned = false).isEmpty())
        assertEquals(CODEX_IMAGE_PLAN_REASON, onFree.imageGenerationReason(freeVisionAccount))
    }

    @Test fun cP2AWebRefreshAccountAlsoForceRefreshesCatalogUpdatingUseResponsesLiteAndImageCapability() = runBlocking {
        val now = System.currentTimeMillis()
        val staleAcc = CodexAccount(
            id = "web-acc-1",
            name = "Web 1",
            chatgptAccountId = "acct-web-1",
            accessToken = "tok-1",
            refreshToken = "ref-1",
            expiresAt = Long.MAX_VALUE,
            catalogAt = now, // Fresh within 1h window; must STILL force-refresh!
            catalogFailed = true,
            models = listOf(CodexCapability("gpt-6-lite", "Lite", image = false, useResponsesLite = false)),
        )
        val otherAcc = staleAcc.copy(
            id = "web-acc-2",
            name = "Web 2",
            chatgptAccountId = "acct-web-2",
            accessToken = "tok-2",
        )
        val hitPaths = mutableListOf<Pair<String, String?>>()
        val client = mock { req ->
            hitPaths += req.url.encodedPath to req.header("ChatGPT-Account-Id")
            when {
                req.url.encodedPath.endsWith("/wham/usage") ->
                    200 to """{"rate_limit":{"primary_window":{"used_percent":12.5,"limit_window_seconds":18000,"reset_at":9999999999}}}"""
                req.url.encodedPath.endsWith("/models") ->
                    200 to """{"models":[{"slug":"gpt-6-lite","visibility":"list","use_responses_lite":true,"input_modalities":["text","image"]}]}"""
                else -> error("unexpected request: ${req.url}")
            }
        }
        val repo = CodexAccountRepository(CodexAccountState(listOf(staleAcc, otherAcc)), client, Json) {}
        val scope = AppScope()
        try {
            val provider = CodexProvider(client, repo, Json, scope)
            refreshCodexAccountAndCatalog(provider, staleAcc.id, settingsStore = null)

            val updated = repo.byKey(staleAcc.key)
            assertEquals(12.5, updated.usage?.primary?.usedPercent)
            assertFalse(updated.catalogFailed)
            val cap = updated.models.single { it.slug == "gpt-6-lite" }
            assertEquals(true, cap.useResponsesLite)
            assertTrue(cap.image)

            // Only the refreshed target account's catalog was requested (not unrelated account 2)
            assertEquals(listOf("acct-web-1"), hitPaths.filter { it.first.endsWith("/models") }.map { it.second })
            assertEquals(false, repo.byKey(otherAcc.key).models.single().useResponsesLite)
        } finally {
            scope.cancel()
        }
    }

    private class InMemoryCodexDialogDao : CodexDialogDao {
        private val rows = MutableStateFlow<Map<String, String>>(emptyMap())
        override suspend fun get(id: String): String? = rows.value[id]
        override fun observe(id: String): Flow<String?> = rows.map { it[id] }
        override suspend fun all(): List<CodexDialogEntity> = rows.value.map { (k, v) -> CodexDialogEntity(k, v) }
        override suspend fun save(rows: List<CodexDialogEntity>) {
            this.rows.value = this.rows.value + rows.associate { it.conversation to it.data }
        }
        override suspend fun remove(id: String) {
            rows.value = rows.value - id
        }
    }
}
