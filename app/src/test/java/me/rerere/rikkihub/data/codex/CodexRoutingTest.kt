package me.rerere.rikkihub.data.codex

import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.CustomBody
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.WorkspaceToolWirePolicy
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.ai.UsageSource
import me.rerere.rikkihub.data.ai.transformers.OcrRecovery
import me.rerere.rikkihub.data.freehand.FreehandEditLoaded
import me.rerere.rikkihub.data.freehand.FreehandTranscript
import me.rerere.rikkihub.data.freehand.FreehandTranscriptStore
import me.rerere.rikkihub.service.codexContextHasInputImageWithProjection
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CodexRoutingTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private val model = Model("same")
    private fun account(name: String, fast: Boolean, audio: Boolean) = CodexAccount(
        id = name, name = name, chatgptAccountId = name, accessToken = "mock",
        refreshToken = "mock", expiresAt = Long.MAX_VALUE,
        models = listOf(CodexCapability("same", "same", context = 4000, fast = fast, audio = audio)),
    )
    private val a = account("a", false, true)
    private val b = account("b", true, false)
    private val repo = CodexAccountRepository(CodexAccountState(listOf(a, b)), OkHttpClient(), Json) {}
    private val normal = CodexRequirements(model, false, emptyList())

    @Test fun competingRequirementsDoNotConsumeTurn() = runBlocking {
        val both = normal.copy(fast = true, audio = true)
        val failed = runCatching { repo.select(both, "failed", null, false) }.exceptionOrNull()
        assertEquals(setOf("audio", "Fast"), (failed as CodexSelectionError).reasons.toSet())
        val selected = repo.select(normal, "first", null, false)
        assertEquals(a.key, selected.key)
        assertEquals(4000, selected.contextLength)
        assertEquals(a.key, repo.select(normal, "worker", null, true).key)
        assertEquals(a.key, repo.select(normal, "pinned", a.key, false).key)
        assertEquals(b.key, repo.select(normal, "second", null, false).key)
    }

    @Test fun unknownRequiresExplicitAccountAndKnownDenialStillWins() = runBlocking {
        val unknown = CodexRequirements(Model("custom"), false, emptyList())
        assertTrue(runCatching { repo.select(unknown, "auto", null, false) }.isFailure)
        assertTrue(repo.select(unknown, "pinned", b.key, false).pinned)
        repo.verified(b, "custom", emptySet())
        assertEquals(b.key, repo.select(unknown, "verified", null, false).key)
        repo.denied(b, "custom")
        assertTrue(runCatching { repo.select(unknown, "denied", b.key, false) }.isFailure)
    }

    @Test fun directoryKeepsModelSpecificEffortsAndOriginalInput() {
        val cap = parseCodexModels(Json.parseToJsonElement("""
            {"models":[{"slug":"a","visibility":"list","service_tiers":[{"id":"priority"}],
            "input_modalities":["text","audio","image"],"supports_image_detail_original":true,
            "supported_reasoning_levels":[{"effort":"low"},"xhigh","ultra","persistent"]}]}
        """).jsonObject).single()
        assertTrue(cap.fast && cap.audio && cap.original)
        assertEquals("xhigh", cap.effort(ReasoningLevel.MAX))
        assertEquals("low", cap.effort(ReasoningLevel.OFF))
        assertNull(cap.effort(ReasoningLevel.AUTO))
        assertTrue("original" in CodexRequirements(model, false, listOf(UIMessagePart.Image("x", originalDetail = true))).conflicts(a, false))
    }

    @Test fun unverifiedAudioNeedsConsentForThatModelAndAccount() = runBlocking {
        val request = normal.copy(audio = true)
        val consent = runCatching { repo.select(request, "trial", null, false) }.exceptionOrNull() as CodexSelectionError
        assertEquals(listOf("trial"), consent.reasons)
        assertEquals(0, repo.preferences.value.nextAccountIndex)
        assertEquals(a.key, repo.select(request, "trial", null, false, approvedTrial = consent.trial).key)
        repo.verified(a, "same", setOf("audio"))
        assertEquals(a.key, repo.select(request, "again", null, false).key)
        assertTrue(runCatching { repo.select(request, "wrong", b.key, false, approvedTrial = consent.trial) }.isFailure)
    }

    @Test fun searchOverrideDoesNotMutateModelDefaults() {
        val original = model.copy(tools = setOf(me.rerere.ai.provider.BuiltInTools.Search))
        assertTrue(CodexDialog(search = "off").modelFor(original).tools.isEmpty())
        assertEquals(original.tools, CodexDialog(search = "native").modelFor(model).tools)
        assertEquals(original, CodexDialog().modelFor(original))
        assertTrue(model.tools.isEmpty())
    }

    @Test fun inheritedSettingsDiscardTemporaryHandoffAndConflicts() {
        val original = CodexDialog(a.key, setOf("m"), "native",
            CodexTurn("one", b.key, "same", true, false, 4000, paused = true), "Fast", true)
        assertEquals(CodexDialog(a.key, setOf("m"), "native"), original.inherited())
        assertEquals(original, Json.decodeFromString<CodexDialog>(Json.encodeToString(original)))
    }

    @Test fun autoRoutingSkipsKnownFreeAndNoVisionAccountsForImageGeneration() = runBlocking {
        val imageModel = Model("same", tools = setOf(BuiltInTools.ImageGeneration))
        val freeAcc = account("free", fast = false, audio = false).copy(planType = "free")
        val noVisionAcc = CodexAccount(
            id = "novision", name = "novision", chatgptAccountId = "novision",
            accessToken = "mock", refreshToken = "mock", expiresAt = Long.MAX_VALUE,
            planType = "plus",
            models = listOf(CodexCapability("same", "same", context = 4000, image = false)),
        )
        val plusAcc = account("plus", fast = false, audio = false).copy(planType = "plus")
        val unknownAcc = account("unknown", fast = false, audio = false).copy(planType = null)
        val multiRepo = CodexAccountRepository(
            CodexAccountState(listOf(freeAcc, noVisionAcc, plusAcc, unknownAcc)), OkHttpClient(), Json,
        ) {}

        val imageReq = CodexRequirements(imageModel, false, emptyList())
        assertEquals(plusAcc.key, multiRepo.select(imageReq, "r1", null, false).key)
        assertEquals(unknownAcc.key, multiRepo.select(imageReq, "r2", null, false).key)
        assertEquals(plusAcc.key, multiRepo.select(imageReq, "r3", null, false).key)

        // When imageGeneration is off, Free account participates in normal round-robin again
        val plainReq = CodexRequirements(model, false, emptyList())
        assertEquals(unknownAcc.key, multiRepo.select(plainReq, "r4", null, false).key)
        assertEquals(freeAcc.key, multiRepo.select(plainReq, "r5", null, false).key)
    }

    @Test fun imageGenerationTrialIsRunIdFreeDoesNotAdvanceCursorOrPersistVerifiedInputs() = runBlocking {
        val imageModel = Model("same", tools = setOf(BuiltInTools.ImageGeneration))
        val freeAcc = account("free", fast = false, audio = false).copy(planType = "free")
        val noVisionAcc = CodexAccount(
            id = "novision", name = "novision", chatgptAccountId = "novision",
            accessToken = "mock", refreshToken = "mock", expiresAt = Long.MAX_VALUE,
            planType = "plus",
            models = listOf(CodexCapability("same", "same", context = 4000, image = false)),
        )
        val multiRepo = CodexAccountRepository(
            CodexAccountState(listOf(freeAcc, noVisionAcc)), OkHttpClient(), Json,
        ) {}
        val req = CodexRequirements(imageModel, false, emptyList())

        // Auto routing with no perfect candidate offers runId-free trial on first cursor candidate and keeps cursor at 0
        val autoTrial = runCatching { multiRepo.select(req, "run-A", null, false) }.exceptionOrNull() as CodexSelectionError
        assertEquals(listOf("trial"), autoTrial.reasons)
        assertEquals("${freeAcc.key}/${imageModel.id}/image_generation_plan", autoTrial.trial)
        assertEquals(0, multiRepo.preferences.value.nextAccountIndex)

        // approvedTrial (audio/original) MUST NOT satisfy image generation trial
        val wrongField = runCatching {
            multiRepo.select(req, "run-wrong", null, false, approvedTrial = autoTrial.trial)
        }.exceptionOrNull() as CodexSelectionError
        assertEquals(listOf("trial"), wrongField.reasons)
        assertEquals(0, multiRepo.preferences.value.nextAccountIndex)

        // Re-preparing with a DIFFERENT runId and approvedImageTrial succeeds without looping!
        val approvedTurn = multiRepo.select(req, "run-B-regenerated", null, false, approvedImageTrial = autoTrial.trial)
        assertEquals(freeAcc.key, approvedTurn.key)
        assertEquals(autoTrial.trial, approvedTurn.approvedImageTrial)
        assertEquals(1, multiRepo.preferences.value.nextAccountIndex)
        assertTrue(multiRepo.byKey(freeAcc.key).verifiedInputs.isEmpty())

        // Subsequent new turn without approval prompts again (one-time only, not persisted to verifiedInputs)
        val pinnedNoVisionTrial = runCatching {
            multiRepo.select(req, "run-C", noVisionAcc.key, false)
        }.exceptionOrNull() as CodexSelectionError
        assertEquals(listOf("trial"), pinnedNoVisionTrial.reasons)
        assertEquals("${noVisionAcc.key}/${imageModel.id}/image_generation_model", pinnedNoVisionTrial.trial)
        assertEquals(1, multiRepo.preferences.value.nextAccountIndex)

        // Pinned approval succeeds via approvedImageTrial and reuses across resume
        val pinnedTurn = multiRepo.select(req, "run-C", noVisionAcc.key, false, approvedImageTrial = pinnedNoVisionTrial.trial)
        assertEquals(noVisionAcc.key, pinnedTurn.key)
        assertEquals(pinnedNoVisionTrial.trial, pinnedTurn.approvedImageTrial)
        val resumedTurn = multiRepo.select(req, "run-C", noVisionAcc.key, false, approvedImageTrial = pinnedTurn.approvedImageTrial)
        assertEquals(noVisionAcc.key, resumedTurn.key)
        assertEquals(pinnedNoVisionTrial.trial, resumedTurn.approvedImageTrial)
    }

    @Test fun actualInputImageOnNoVisionModelIsAlwaysHardConflictNeverTrial() = runBlocking {
        val imageModel = Model("same", tools = setOf(BuiltInTools.ImageGeneration))
        val noVisionAcc = CodexAccount(
            id = "novision", name = "novision", chatgptAccountId = "novision",
            accessToken = "mock", refreshToken = "mock", expiresAt = Long.MAX_VALUE,
            planType = "plus",
            models = listOf(CodexCapability("same", "same", context = 4000, image = false)),
        )
        val singleRepo = CodexAccountRepository(CodexAccountState(listOf(noVisionAcc)), OkHttpClient(), Json) {}
        val reqWithInputImage = CodexRequirements(imageModel, false, listOf(UIMessagePart.Image("data:image/png;base64,QQ==")))

        val autoErr = runCatching { singleRepo.select(reqWithInputImage, "r1", null, false) }.exceptionOrNull() as CodexSelectionError
        assertEquals(listOf("image"), autoErr.reasons)
        assertNull(autoErr.trial)

        val pinnedErr = runCatching { singleRepo.select(reqWithInputImage, "r1", noVisionAcc.key, false) }.exceptionOrNull() as CodexSelectionError
        assertEquals(listOf("image"), pinnedErr.reasons)
        assertNull(pinnedErr.trial)
    }

    @Test fun prepareConsumesOneTimeImageTrialAndReusesItAcrossResume() = runBlocking {
        val imageModel = Model("same")
        val freeAcc = account("free", fast = false, audio = false).copy(
            planType = "free",
            catalogAt = System.currentTimeMillis(),
        )
        val repoSingle = CodexAccountRepository(CodexAccountState(listOf(freeAcc)), OkHttpClient(), Json) {}
        val dao = object : CodexDialogDao {
            private val state = MutableStateFlow<Map<String, String>>(emptyMap())
            override suspend fun get(id: String) = state.value[id]
            override fun observe(id: String): Flow<String?> = state.map { it[id] }
            override suspend fun all() = state.value.map { (k, v) -> CodexDialogEntity(k, v) }
            override suspend fun save(rows: List<CodexDialogEntity>) {
                state.value = state.value + rows.associate { it.conversation to it.data }
            }
            override suspend fun remove(id: String) { state.value = state.value - id }
        }
        val sessions = CodexSessions(dao)
        val scope = AppScope()
        try {
            val provider = CodexProvider(OkHttpClient(), repoSingle, Json, scope, sessions = sessions)
            sessions.change("conv-1", "image_allow", null, imageModel.id.toString(), repoSingle)

            val err = runCatching {
                provider.prepare(ProviderSetting.Codex(), "conv-1", "run-1", imageModel, emptyList())
            }.exceptionOrNull() as CodexSelectionError
            assertEquals(listOf("trial"), err.reasons)
            val expectedToken = "${freeAcc.key}/${imageModel.id}/image_generation_plan"
            assertEquals(expectedToken, err.trial)
            assertEquals(expectedToken, sessions.get("conv-1").trial)

            // Approve trial, then prepare with a NEW runId (e.g. regenerate)
            sessions.change("conv-1", "trial", null, null, repoSingle)
            assertEquals(expectedToken, sessions.get("conv-1").approvedImageTrial)
            assertNull(sessions.get("conv-1").approvedTrial)
            val turn = provider.prepare(ProviderSetting.Codex(), "conv-1", "run-2-new", imageModel, emptyList())
            assertEquals(CodexImagePolicy.PREFER, turn.imageGeneration)
            assertEquals(expectedToken, turn.approvedImageTrial)
            assertNull(sessions.get("conv-1").approvedTrial)
            assertNull(sessions.get("conv-1").approvedImageTrial)
            assertNull(sessions.get("conv-1").trial)
            assertNull(sessions.get("conv-1").conflict)

            // Resuming the same turn reuses turn.approvedImageTrial without re-prompting
            val resumed = provider.prepare(ProviderSetting.Codex(), "conv-1", "run-ignored", imageModel, emptyList(), resume = true)
            assertEquals(expectedToken, resumed.approvedImageTrial)
            assertEquals(CodexImagePolicy.PREFER, resumed.imageGeneration)
        } finally {
            scope.cancel()
        }
    }

    @Test fun p03ReprepareAfterDialogConfigChangeIgnoresStalePersistedTurnWithSameRunId() = runBlocking {
        val imageModel = Model("same")
        val freeAcc = account("free", fast = false, audio = false).copy(
            planType = "free",
            catalogAt = System.currentTimeMillis(),
        )
        val plusFastAcc = account("plus", fast = true, audio = false).copy(
            planType = "plus",
            catalogAt = System.currentTimeMillis(),
        )
        val multiRepo = CodexAccountRepository(CodexAccountState(listOf(freeAcc, plusFastAcc)), OkHttpClient(), Json) {}
        val sessions = CodexSessions(inMemoryDialogDao())
        val scope = AppScope()
        try {
            val provider = CodexProvider(OkHttpClient(), multiRepo, Json, scope, sessions = sessions)
            val runId = "queued-run-1"
            // First prepare selects freeAcc with OFF image policy, fast=false, search=null
            val firstTurn = provider.prepare(ProviderSetting.Codex(), "conv-p03", runId, imageModel, emptyList())
            assertEquals(freeAcc.key, firstTurn.key)
            assertEquals(CodexImagePolicy.OFF, firstTurn.imageGeneration)
            assertFalse(firstTurn.fast)
            assertTrue(sessions.isTurnConsistent("conv-p03", firstTurn, imageModel))

            // User changes imageGeneration, fast, and search while item is still queued
            sessions.change("conv-p03", "image_allow", null, imageModel.id.toString(), multiRepo)
            sessions.change("conv-p03", "fast", null, imageModel.id.toString(), multiRepo)
            sessions.change("conv-p03", "native", null, null, multiRepo)
            assertFalse(sessions.isTurnConsistent("conv-p03", firstTurn, imageModel))

            // Re-prepare with the SAME runId MUST ignore stale DB dialog.turn and re-select using latest dialog
            val reprepared = provider.prepare(
                setting = ProviderSetting.Codex(),
                conversation = "conv-p03",
                runId = runId,
                model = imageModel,
                parts = emptyList(),
                resume = false,
            )
            assertEquals(plusFastAcc.key, reprepared.key)
            assertEquals(CodexImagePolicy.PREFER, reprepared.imageGeneration)
            assertTrue(reprepared.fast)
            assertEquals("native", reprepared.search)
            assertTrue(sessions.isTurnConsistent("conv-p03", reprepared, imageModel))
            assertEquals(reprepared, sessions.get("conv-p03").turn)

            // Resuming a sent/paused turn (resume = true) still preserves the persisted turn
            sessions.change("conv-p03", "image_off", null, imageModel.id.toString(), multiRepo)
            val resumed = provider.prepare(
                setting = ProviderSetting.Codex(),
                conversation = "conv-p03",
                runId = "other-id",
                model = imageModel,
                parts = emptyList(),
                resume = true,
            )
            assertEquals(runId, resumed.id)
            assertEquals(plusFastAcc.key, resumed.key)
            assertEquals(CodexImagePolicy.PREFER, resumed.imageGeneration)
        } finally {
            scope.cancel()
        }
    }

    @Test fun p11SimultaneousImageTrialAndAudioOriginalTrialDoNotOverwriteEachOther() = runBlocking {
        val imageModel = Model("same", tools = setOf(BuiltInTools.ImageGeneration))
        val freeMultiCapAcc = CodexAccount(
            id = "free-audio",
            name = "free-audio",
            chatgptAccountId = "free-audio",
            accessToken = "mock",
            refreshToken = "mock",
            expiresAt = Long.MAX_VALUE,
            catalogAt = System.currentTimeMillis(),
            planType = "free",
            models = listOf(CodexCapability("same", "same", context = 4000, image = true, audio = true, original = true)),
        )
        val singleRepo = CodexAccountRepository(CodexAccountState(listOf(freeMultiCapAcc)), OkHttpClient(), Json) {}
        val sessions = CodexSessions(inMemoryDialogDao())
        val scope = AppScope()
        try {
            val provider = CodexProvider(OkHttpClient(), singleRepo, Json, scope, sessions = sessions)
            val parts = listOf(
                UIMessagePart.Audio("data:audio/wav;base64,QQ=="),
                UIMessagePart.Image("data:image/png;base64,Qg==", originalDetail = true),
            )
            // Step 1: First prepare asks for image generation trial
            val err1 = runCatching {
                provider.prepare(ProviderSetting.Codex(), "conv-p11", "run-1", imageModel, parts)
            }.exceptionOrNull() as CodexSelectionError
            val expectedImageToken = "${freeMultiCapAcc.key}/${imageModel.id}/$CODEX_IMAGE_PLAN_REASON"
            assertEquals(expectedImageToken, err1.trial)

            // User approves image trial -> saved in approvedImageTrial only
            sessions.change("conv-p11", "trial", null, null, singleRepo)
            assertEquals(expectedImageToken, sessions.get("conv-p11").approvedImageTrial)
            assertNull(sessions.get("conv-p11").approvedTrial)

            // Step 2: Second prepare passes image trial and asks for audio/original trial WITHOUT wiping approvedImageTrial
            val err2 = runCatching {
                provider.prepare(ProviderSetting.Codex(), "conv-p11", "run-1", imageModel, parts)
            }.exceptionOrNull() as CodexSelectionError
            val expectedAudioOriginalToken = "${freeMultiCapAcc.key}/${imageModel.id}/audio, original"
            assertEquals(expectedAudioOriginalToken, err2.trial)
            assertEquals(expectedImageToken, sessions.get("conv-p11").approvedImageTrial)

            // User approves audio/original trial -> both permits coexist
            sessions.change("conv-p11", "trial", null, null, singleRepo)
            assertEquals(expectedImageToken, sessions.get("conv-p11").approvedImageTrial)
            assertEquals(expectedAudioOriginalToken, sessions.get("conv-p11").approvedTrial)

            // Step 3: Third prepare succeeds and consumes BOTH permits
            val turn = provider.prepare(ProviderSetting.Codex(), "conv-p11", "run-1", imageModel, parts)
            assertEquals(freeMultiCapAcc.key, turn.key)
            assertEquals(expectedImageToken, turn.approvedImageTrial)
            val after = sessions.get("conv-p11")
            assertNull(after.approvedTrial)
            assertNull(after.approvedImageTrial)
            assertNull(after.trial)
            assertNull(after.conflict)
        } finally {
            scope.cancel()
        }
    }

    @Test fun p13EffectiveImageGenerationRespectsCustomBodyToolsClearedAndAuxiliaryTasks() = runBlocking {
        val imageModel = Model("same", tools = setOf(BuiltInTools.ImageGeneration))
        val plainModel = Model("same", tools = emptySet())
        val freeAcc = account("free", fast = false, audio = false).copy(
            planType = "free",
            catalogAt = System.currentTimeMillis(),
        )
        val plusAcc = account("plus", fast = false, audio = false).copy(
            planType = "plus",
            catalogAt = System.currentTimeMillis(),
        )
        val freeOnlyRepo = CodexAccountRepository(CodexAccountState(listOf(freeAcc)), OkHttpClient(), Json) {}
        val scope = AppScope()
        try {
            val provider = CodexProvider(OkHttpClient(), freeOnlyRepo, Json, scope, sessions = CodexSessions(inMemoryDialogDao()))

            // Model checked image_generation, but customBody overrides tools: [] -> no Free trial!
            val toolsEmptyTurn = provider.prepare(
                setting = ProviderSetting.Codex(),
                conversation = "c-custom-1",
                runId = "r1",
                model = imageModel,
                parts = emptyList(),
                customBody = listOf(CustomBody("tools", JsonArray(emptyList()))),
            )
            assertEquals(freeAcc.key, toolsEmptyTurn.key)
            assertNull(toolsEmptyTurn.approvedImageTrial)

            // Model checked image_generation, but customBody sets tool_choice: "none" -> no Free trial!
            val toolChoiceNoneTurn = provider.prepare(
                setting = ProviderSetting.Codex(),
                conversation = "c-custom-2",
                runId = "r2",
                model = imageModel,
                parts = emptyList(),
                customBody = listOf(CustomBody("tool_choice", JsonPrimitive("none"))),
            )
            assertEquals(freeAcc.key, toolChoiceNoneTurn.key)

            // Model NOT checked image_generation, but customBody manually adds image_generation -> triggers Free trial!
            val customImageTools = listOf(
                CustomBody(
                    "tools",
                    buildJsonArray { add(buildJsonObject { put("type", "image_generation") }) },
                )
            )
            val customAddErr = runCatching {
                provider.prepare(
                    setting = ProviderSetting.Codex(),
                    conversation = "c-custom-3",
                    runId = "r3",
                    model = plainModel,
                    parts = emptyList(),
                    customBody = customImageTools,
                )
            }.exceptionOrNull() as CodexSelectionError
            assertEquals(listOf("trial"), customAddErr.reasons)
            assertEquals("${freeAcc.key}/${plainModel.id}/$CODEX_IMAGE_PLAN_REASON", customAddErr.trial)

            // Freehand / toolsCleared path -> no Free trial even if model has ImageGeneration or customBody
            val freehandTurn = provider.prepare(
                setting = ProviderSetting.Codex(),
                conversation = "c-freehand",
                runId = "r4",
                model = imageModel,
                parts = emptyList(),
                customBody = customImageTools,
                toolsCleared = true,
            )
            assertEquals(freeAcc.key, freehandTurn.key)

            // Auxiliary task (task = true): prefers eligible Plus when available, and NEVER throws interactive trial on Free-only pool
            val multiRepo = CodexAccountRepository(CodexAccountState(listOf(freeAcc, plusAcc)), OkHttpClient(), Json) {}
            val auxPreferred = multiRepo.select(CodexRequirements(imageModel, false, emptyList()), "aux-1", null, task = true)
            assertEquals(plusAcc.key, auxPreferred.key)
            val auxFreeOnly = freeOnlyRepo.select(CodexRequirements(imageModel, false, emptyList()), "aux-2", null, task = true)
            assertEquals(freeAcc.key, auxFreeOnly.key)
            assertNull(auxFreeOnly.approvedImageTrial)
        } finally {
            scope.cancel()
        }
    }

    @Test fun p14ContextInputImageCoversAssistantAndToolOutputsAndExcludesOcrAndTextOnlyPaths() = runBlocking {
        val visionModel = Model("same", inputModalities = listOf(Modality.TEXT, Modality.IMAGE))
        val textOnlyModel = Model("same", inputModalities = listOf(Modality.TEXT))
        val assistantGeneratedImage = listOf(
            UIMessage.user("draw a cat"),
            UIMessage(role = MessageRole.ASSISTANT, parts = listOf(UIMessagePart.Image("file:///gen/cat.png"))),
            UIMessage.user("make it blue"),
        )
        val toolOutputImage = listOf(
            UIMessage.user("inspect chart"),
            UIMessage(
                role = MessageRole.ASSISTANT,
                parts = listOf(
                    UIMessagePart.Tool(
                        toolCallId = "call_1",
                        toolName = "render_chart",
                        input = "{}",
                        output = listOf(UIMessagePart.Image("file:///tool/chart.png")),
                    )
                ),
            ),
            UIMessage.user("summarize"),
        )
        val userFileImage = listOf(
            UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Image("file:///upload/a.png"))),
        )

        assertTrue(contextHasCodexInputImage(assistantGeneratedImage, visionModel))
        assertTrue(contextHasCodexInputImage(toolOutputImage, visionModel))
        assertTrue(contextHasCodexInputImage(userFileImage, visionModel))

        // Non-vision model routes file: images through OCR -> NOT counted as inputImage
        assertFalse(contextHasCodexInputImage(userFileImage, textOnlyModel))
        assertFalse(contextHasCodexInputImage(assistantGeneratedImage, textOnlyModel))
        // Tool output images bypass OcrTransformer and are still encoded as input_image
        assertTrue(contextHasCodexInputImage(toolOutputImage, textOnlyModel))

        // OcrRecovery.TextOnly strips top-level images (both file: and data:)
        assertFalse(contextHasCodexInputImage(userFileImage, visionModel, ocrRecovery = OcrRecovery.TextOnly))
        assertFalse(contextHasCodexInputImage(assistantGeneratedImage, visionModel, ocrRecovery = OcrRecovery.TextOnly))
        assertTrue(contextHasCodexInputImage(toolOutputImage, visionModel, ocrRecovery = OcrRecovery.TextOnly))

        // Freehand on text-only model degrades top-level images to text placeholder
        assertFalse(contextHasCodexInputImage(userFileImage, textOnlyModel, freehand = true))
        assertTrue(contextHasCodexInputImage(userFileImage, visionModel, freehand = true))

        // Pre-selection with contextInputImage = true blocks no-vision account before sending
        val noVisionAcc = CodexAccount(
            id = "novision",
            name = "novision",
            chatgptAccountId = "novision",
            accessToken = "mock",
            refreshToken = "mock",
            expiresAt = Long.MAX_VALUE,
            catalogAt = System.currentTimeMillis(),
            planType = "plus",
            models = listOf(CodexCapability("same", "same", context = 4000, image = false)),
        )
        val noVisionRepo = CodexAccountRepository(CodexAccountState(listOf(noVisionAcc)), OkHttpClient(), Json) {}
        val scope = AppScope()
        try {
            val provider = CodexProvider(OkHttpClient(), noVisionRepo, Json, scope, sessions = CodexSessions(inMemoryDialogDao()))
            val err = runCatching {
                provider.prepare(
                    setting = ProviderSetting.Codex(),
                    conversation = "c-p14",
                    runId = "r1",
                    model = visionModel,
                    parts = listOf(UIMessagePart.Text("make it blue")),
                    contextInputImage = contextHasCodexInputImage(assistantGeneratedImage, visionModel),
                )
            }.exceptionOrNull() as CodexSelectionError
            assertEquals(listOf("image"), err.reasons)

            // When OCR degrades user image (contextInputImage = false), no-vision account succeeds without false "image" conflict
            val ok = provider.prepare(
                setting = ProviderSetting.Codex(),
                conversation = "c-p14-ocr",
                runId = "r2",
                model = textOnlyModel,
                parts = listOf(UIMessagePart.Image("file:///upload/a.png", originalDetail = true)),
                contextInputImage = contextHasCodexInputImage(userFileImage, textOnlyModel),
            )
            assertEquals(noVisionAcc.key, ok.key)
        } finally {
            scope.cancel()
        }
    }

    @Test fun cP1CExplicitImageOffOverridesManualCustomBodyToolsWhileFollowModelRespectsThem() = runBlocking {
        val plainModel = Model("same", tools = emptySet())
        val freeAcc = account("free-p1c", fast = false, audio = false).copy(
            planType = "free",
            catalogAt = System.currentTimeMillis(),
        )
        val postedBodies = mutableListOf<String>()
        val mockClient = OkHttpClient.Builder().addInterceptor { chain ->
            val buf = okio.Buffer()
            chain.request().body!!.writeTo(buf)
            postedBodies += buf.readUtf8()
            val body = """data: {"type":"response.output_text.delta","item_id":"m1","delta":"ok"}

data: {"type":"response.output_item.done","output_index":0,"item":{"type":"message","id":"m1","phase":"final_answer","role":"assistant","status":"completed","content":[{"type":"output_text","text":"ok"}]}}

data: {"type":"response.completed","response":{"id":"r1","model":"same","status":"completed","output":[]}}

"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()
        val singleRepo = CodexAccountRepository(CodexAccountState(listOf(freeAcc)), mockClient, Json) {}
        val sessions = CodexSessions(inMemoryDialogDao())
        val scope = AppScope()
        try {
            val provider = CodexProvider(mockClient, singleRepo, Json, scope, sessions = sessions)
            val customBodyWithImageAndWebSearch = listOf(
                CustomBody(
                    "tools",
                    buildJsonArray {
                        add(buildJsonObject { put("type", "web_search") })
                        add(buildJsonObject { put("type", "image_generation") })
                    },
                ),
                CustomBody(
                    "tool_choice",
                    buildJsonObject { put("type", "image_generation") },
                ),
            )

            // 1. Follow model (unchecked) + manual customBody.tools -> respects manual customBody and triggers Free trial
            val followErr = runCatching {
                provider.prepare(
                    setting = ProviderSetting.Codex(),
                    conversation = "c-p1c",
                    runId = "r1",
                    model = plainModel,
                    parts = emptyList(),
                    customBody = customBodyWithImageAndWebSearch,
                )
            }.exceptionOrNull() as CodexSelectionError
            assertEquals(listOf("trial"), followErr.reasons)

            // 2. User explicitly disables image generation for this dialog -> prepare succeeds on Free account with no loop!
            sessions.change("c-p1c", "image_off", null, plainModel.id.toString(), singleRepo)
            val turn = provider.prepare(
                setting = ProviderSetting.Codex(),
                conversation = "c-p1c",
                runId = "r2",
                model = plainModel,
                parts = emptyList(),
                customBody = customBodyWithImageAndWebSearch,
            )
            assertEquals(freeAcc.key, turn.key)
            assertTrue(turn.imageGenerationDisabled)
            assertNull(turn.approvedImageTrial)

            // 3. buildCodexRequest with imageGenerationDisabled=true strips image_generation & tool_choice while keeping web_search
            val strippedBody = provider.buildCodexBody(
                providerSetting = ProviderSetting.Codex(),
                account = freeAcc,
                messages = listOf(UIMessage.user("hello")),
                params = TextGenerationParams(plainModel, customBody = customBodyWithImageAndWebSearch),
                fast = false,
                imagePolicy = CodexImagePolicy.OFF,
                imageGenerationDisabled = true,
            )
            assertFalse(hasOptionalImageGenerationTool(strippedBody))
            assertEquals(listOf("web_search"), strippedBody["tools"]!!.jsonArray.map { it.jsonObject["type"]!!.toString().trim('"') })
            assertNull("tool_choice pointing to image_generation must be removed", strippedBody["tool_choice"])

            // 4. buildCodexRequest with imageGenerationDisabled=false (follow model) keeps manual customBody.tools intact
            val preservedBody = provider.buildCodexBody(
                providerSetting = ProviderSetting.Codex(),
                account = freeAcc,
                messages = listOf(UIMessage.user("hello")),
                params = TextGenerationParams(plainModel, customBody = customBodyWithImageAndWebSearch),
                fast = false,
                imagePolicy = CodexImagePolicy.OFF,
                imageGenerationDisabled = false,
            )
            assertTrue(hasOptionalImageGenerationTool(preservedBody))

            // 5. End-to-end streamText with turn.imageGenerationDisabled=true sends cleanly on Free account without trial loop
            val task = CodexTask(owner = "c-p1c", source = UsageSource.CHAT, session = "c-p1c", turn = turn)
            val chunks = withContext(task) {
                provider.streamText(
                    ProviderSetting.Codex(),
                    listOf(UIMessage.user("hello")),
                    TextGenerationParams(plainModel, customBody = customBodyWithImageAndWebSearch),
                ).toList()
            }
            assertTrue(chunks.any { it is StreamChunk.Finish })
            assertEquals(1, postedBodies.size)
            assertFalse(hasOptionalImageGenerationTool(Json.parseToJsonElement(postedBodies.single()).jsonObject))

            // 6. Switching from follow-model-off to explicit-image-off invalidates turn consistency
            sessions.change("c-p1c", "image_default", null, plainModel.id.toString(), singleRepo)
            assertFalse(sessions.isTurnConsistent("c-p1c", turn, plainModel))
        } finally {
            scope.cancel()
        }
    }

    @Test fun cP1DFreehandReadOnlyProjectionDrivesCodexInputImageDetection() = runBlocking {
        val visionModel = Model("same", inputModalities = listOf(Modality.TEXT, Modality.IMAGE))
        val root = tempFolder.newFolder("freehand-p1d")
        val store = FreehandTranscriptStore(root, "ws-1", "conv-1", "host-1", "stamp-1")

        // Case 1: Original history has NO images, Freehand edited transcript ADDS an image -> true!
        val textOnlyHistory = listOf(UIMessage.user("inspect workspace"))
        store.propose(
            textOnlyHistory,
            FreehandTranscript.Edit(
                messages = listOf(
                    UIMessage(
                        role = MessageRole.USER,
                        parts = listOf(
                            UIMessagePart.Text("inspect workspace"),
                            UIMessagePart.Image("file:///freehand-images/ws-1/conv-1/added.png"),
                        ),
                    )
                ),
                omittedTurnCount = 0,
                customBlockCount = 0,
                attachedImageCount = 1,
                loaded = FreehandEditLoaded(0, 0, 0, 0),
            ),
        )
        assertFalse(contextHasCodexInputImage(textOnlyHistory, visionModel, freehand = true))
        assertTrue(
            "Freehand read-only projection must see image added in edited transcript",
            codexContextHasInputImageWithProjection(
                messages = textOnlyHistory,
                contextLimit = 0,
                model = visionModel,
                freehand = true,
                projectFreehandReadOnly = { msgs -> store.project(msgs, readOnly = true) },
            ),
        )

        // Case 2: Original history HAS an image, Freehand edited transcript REMOVED it -> false!
        val store2 = FreehandTranscriptStore(root, "ws-1", "conv-2", "host-1", "stamp-1")
        val historyWithImage = listOf(
            UIMessage(
                role = MessageRole.USER,
                parts = listOf(UIMessagePart.Text("old"), UIMessagePart.Image("file:///upload/old.png")),
            )
        )
        store2.propose(
            historyWithImage,
            FreehandTranscript.Edit(
                messages = listOf(UIMessage.user("pruned text only")),
                omittedTurnCount = 0,
                customBlockCount = 1,
                attachedImageCount = 0,
                loaded = FreehandEditLoaded(0, 0, 0, 0),
            ),
        )
        assertTrue(contextHasCodexInputImage(historyWithImage, visionModel, freehand = true))
        assertFalse(
            "Freehand read-only projection must NOT falsely flag image removed from edited transcript",
            codexContextHasInputImageWithProjection(
                messages = historyWithImage,
                contextLimit = 0,
                model = visionModel,
                freehand = true,
                projectFreehandReadOnly = { msgs -> store2.project(msgs, readOnly = true) },
            ),
        )

        // Case 3: Out-of-scope workspace image degraded to text by Freehand projection -> false!
        assertFalse(
            codexContextHasInputImageWithProjection(
                messages = historyWithImage,
                contextLimit = 0,
                model = visionModel,
                freehand = true,
                projectFreehandReadOnly = {
                    listOf(UIMessage.user("[附件不在当前工作区授权范围内，未读取。]"))
                },
            ),
        )

        // Case 4: Freehand projection failure falls back safely to regular history
        assertTrue(
            codexContextHasInputImageWithProjection(
                messages = historyWithImage,
                contextLimit = 0,
                model = visionModel,
                freehand = true,
                projectFreehandReadOnly = { throw IllegalStateException("workspace unavailable") },
            ),
        )
    }

    @Test fun n3FreehandCustomBodyImageGenerationStripsToolWithoutTrialLoop() = runBlocking {
        val plainModel = Model("same", tools = setOf(BuiltInTools.ImageGeneration))
        val freeAcc = account("free-n3", fast = false, audio = false).copy(
            planType = "free",
            catalogAt = System.currentTimeMillis(),
        )
        val noVisionAcc = CodexAccount(
            id = "novision-n3",
            name = "novision-n3",
            chatgptAccountId = "novision-n3",
            accessToken = "mock",
            refreshToken = "mock",
            expiresAt = Long.MAX_VALUE,
            catalogAt = System.currentTimeMillis(),
            planType = "plus",
            models = listOf(CodexCapability("same", "same", context = 4000, image = false)),
        )
        val postedBodies = mutableListOf<String>()
        val mockClient = OkHttpClient.Builder().addInterceptor { chain ->
            val buf = okio.Buffer()
            chain.request().body!!.writeTo(buf)
            postedBodies += buf.readUtf8()
            val body = """data: {"type":"response.output_text.delta","item_id":"m1","delta":"ok"}

data: {"type":"response.output_item.done","output_index":0,"item":{"type":"message","id":"m1","phase":"final_answer","role":"assistant","status":"completed","content":[{"type":"output_text","text":"ok"}]}}

data: {"type":"response.completed","response":{"id":"r1","model":"same","status":"completed","output":[]}}

"""
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body.toResponseBody("text/event-stream".toMediaType()))
                .build()
        }.build()

        val customImageBody = listOf(
            CustomBody(
                "tools",
                buildJsonArray { add(buildJsonObject { put("type", "image_generation") }) },
            ),
            CustomBody(
                "tool_choice",
                buildJsonObject { put("type", "image_generation") },
            ),
        )

        val scope = AppScope()
        try {
            // 1. Free account + Freehand (toolsCleared=true + freehandToolNames=emptySet) + customBody image_generation ->
            //    must NOT throw CodexSelectionError(trial) and posted body must strip image_generation & tool_choice
            val freeRepo = CodexAccountRepository(CodexAccountState(listOf(freeAcc)), mockClient, Json) {}
            val freeProvider = CodexProvider(mockClient, freeRepo, Json, scope, sessions = CodexSessions(inMemoryDialogDao()))
            val freeTurn = freeProvider.prepare(
                setting = ProviderSetting.Codex(),
                conversation = "c-n3-free",
                runId = "r-n3-free",
                model = plainModel,
                parts = emptyList(),
                customBody = customImageBody,
                toolsCleared = true,
            )
            assertEquals(freeAcc.key, freeTurn.key)
            assertNull(freeTurn.approvedImageTrial)

            val freeTask = CodexTask(owner = "c-n3-free", source = UsageSource.CHAT, session = "c-n3-free", turn = freeTurn)
            val freeChunks = withContext(freeTask) {
                freeProvider.streamText(
                    ProviderSetting.Codex(),
                    listOf(UIMessage.user("hello freehand")),
                    TextGenerationParams(
                        model = plainModel.copy(tools = emptySet()),
                        customBody = customImageBody,
                        workspaceToolPolicy = WorkspaceToolWirePolicy(freehandToolNames = emptySet()),
                    ),
                ).toList()
            }
            assertTrue(freeChunks.any { it is StreamChunk.Finish })
            val freePosted = Json.parseToJsonElement(postedBodies.last()).jsonObject
            assertFalse("Freehand request must strip image_generation", hasOptionalImageGenerationTool(freePosted))
            assertNull("Freehand request must strip image_generation tools array", freePosted["tools"])
            assertNull("Freehand request must strip image_generation tool_choice", freePosted["tool_choice"])

            // 2. No-vision Plus account + Freehand (toolsCleared=true, even without workspaceToolPolicy) -> no trial loop!
            val noVisionRepo = CodexAccountRepository(CodexAccountState(listOf(noVisionAcc)), mockClient, Json) {}
            val noVisionProvider = CodexProvider(mockClient, noVisionRepo, Json, scope, sessions = CodexSessions(inMemoryDialogDao()))
            val noVisionTurn = noVisionProvider.prepare(
                setting = ProviderSetting.Codex(),
                conversation = "c-n3-novision",
                runId = "r-n3-novision",
                model = plainModel,
                parts = emptyList(),
                customBody = customImageBody,
                toolsCleared = true,
            )
            assertEquals(noVisionAcc.key, noVisionTurn.key)
            assertNull(noVisionTurn.approvedImageTrial)

            val noVisionTask = CodexTask(owner = "c-n3-novision", source = UsageSource.CHAT, session = "c-n3-novision", turn = noVisionTurn)
            val noVisionChunks = withContext(noVisionTask) {
                noVisionProvider.streamText(
                    ProviderSetting.Codex(),
                    listOf(UIMessage.user("hello freehand novision")),
                    TextGenerationParams(
                        model = plainModel.copy(tools = emptySet()),
                        customBody = customImageBody,
                    ),
                ).toList()
            }
            assertTrue(noVisionChunks.any { it is StreamChunk.Finish })
            val noVisionPosted = Json.parseToJsonElement(postedBodies.last()).jsonObject
            assertFalse(hasOptionalImageGenerationTool(noVisionPosted))
            assertNull(noVisionPosted["tools"])

            // 3. Freehand with bash command + customBody containing [bash, image_generation] keeps bash and strips image_generation
            val bashAndImageBody = listOf(
                CustomBody(
                    "tools",
                    buildJsonArray {
                        add(buildJsonObject {
                            put("type", "function")
                            put("name", "bash")
                        })
                        add(buildJsonObject { put("type", "image_generation") })
                    },
                ),
            )
            val freehandBashBody = freeProvider.buildCodexBody(
                providerSetting = ProviderSetting.Codex(),
                account = freeAcc,
                messages = listOf(UIMessage.user("run ls")),
                params = TextGenerationParams(
                    model = plainModel.copy(tools = emptySet()),
                    customBody = bashAndImageBody,
                    workspaceToolPolicy = WorkspaceToolWirePolicy(
                        freehandCommandName = "bash",
                        freehandToolNames = setOf("bash"),
                    ),
                ),
                fast = false,
            )
            assertFalse(hasOptionalImageGenerationTool(freehandBashBody))
            assertEquals(
                listOf("function"),
                freehandBashBody["tools"]!!.jsonArray.map { it.jsonObject["type"]!!.toString().trim('"') },
            )
        } finally {
            scope.cancel()
        }
    }

    private fun inMemoryDialogDao() = object : CodexDialogDao {
        private val state = MutableStateFlow<Map<String, String>>(emptyMap())
        override suspend fun get(id: String) = state.value[id]
        override fun observe(id: String): Flow<String?> = state.map { it[id] }
        override suspend fun all() = state.value.map { (k, v) -> CodexDialogEntity(k, v) }
        override suspend fun save(rows: List<CodexDialogEntity>) {
            state.value = state.value + rows.associate { it.conversation to it.data }
        }
        override suspend fun remove(id: String) { state.value = state.value - id }
    }
}
