package me.rerere.rikkihub.data.codex

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.Model
import me.rerere.ai.ui.UIMessagePart
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class CodexRoutingTest {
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
}
