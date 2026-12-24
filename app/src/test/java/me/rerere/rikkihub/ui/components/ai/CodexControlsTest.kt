package me.rerere.rikkihub.ui.components.ai

import me.rerere.ai.core.ReasoningLevel
import me.rerere.ai.provider.BuiltInTools
import me.rerere.ai.provider.Model
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.codex.CODEX_IMAGE_MODEL_REASON
import me.rerere.rikkihub.data.codex.CODEX_IMAGE_PLAN_REASON
import me.rerere.rikkihub.data.codex.CodexAccount
import me.rerere.rikkihub.data.codex.CodexCapability
import me.rerere.rikkihub.data.codex.CodexDialog
import me.rerere.rikkihub.data.codex.CodexTokenStatus
import me.rerere.rikkihub.data.codex.CodexTurn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodexControlsTest {
    private fun account(
        id: String,
        planType: String? = "plus",
        slug: String = "gpt-6.3-astra",
        image: Boolean = true,
        useResponsesLite: Boolean? = null,
    ) = CodexAccount(
        id = id,
        name = id,
        chatgptAccountId = id,
        accessToken = "tok",
        refreshToken = "ref",
        expiresAt = Long.MAX_VALUE,
        tokenStatus = CodexTokenStatus.AVAILABLE,
        models = listOf(
            CodexCapability(
                slug = slug,
                name = slug,
                image = image,
                useResponsesLite = useResponsesLite,
            )
        ),
        planType = planType,
    )

    @Test
    fun `parses and deduplicates comma and slash separated conflict codes`() {
        assertEquals(emptyList<String>(), parseCodexConflictCodes(null))
        assertEquals(emptyList<String>(), parseCodexConflictCodes("  "))
        assertEquals(
            listOf("image_generation_plan", "Fast", "model"),
            parseCodexConflictCodes("image_generation_plan, Fast / fast, model"),
        )
    }

    @Test
    fun `maps every known conflict code to a localized string resource`() {
        assertEquals(R.string.codex_conflict_image_plan, codexConflictReasonRes(CODEX_IMAGE_PLAN_REASON))
        assertEquals(R.string.codex_conflict_image_model, codexConflictReasonRes(CODEX_IMAGE_MODEL_REASON))
        assertEquals(R.string.codex_conflict_image, codexConflictReasonRes("image"))
        assertEquals(R.string.codex_conflict_model, codexConflictReasonRes("model"))
        assertEquals(R.string.codex_conflict_fast, codexConflictReasonRes("Fast"))
        assertEquals(R.string.codex_conflict_search, codexConflictReasonRes("search"))
        assertEquals(R.string.codex_conflict_audio, codexConflictReasonRes("audio"))
        assertEquals(R.string.codex_conflict_original, codexConflictReasonRes("original"))
        assertEquals(R.string.codex_conflict_account, codexConflictReasonRes("account"))
        assertEquals(R.string.codex_conflict_relink, codexConflictReasonRes("relink"))
        assertEquals(R.string.codex_retry_warning, codexConflictReasonRes("interrupted"))
        assertNull(codexConflictReasonRes("some_future_reason"))
    }

    @Test
    fun `detects image generation conflicts without confusing input image conflict`() {
        assertTrue(hasImageGenConflict(CODEX_IMAGE_PLAN_REASON))
        assertTrue(hasImageGenConflict("model, $CODEX_IMAGE_MODEL_REASON"))
        assertFalse(hasImageGenConflict("image"))
        assertFalse(hasImageGenConflict("Fast / model"))
        assertFalse(hasImageGenConflict(null))
    }

    @Test
    fun `parses image generation trial separately from legacy audio or original trials`() {
        val plan = parseCodexTrial("acc-key/model-uuid/$CODEX_IMAGE_PLAN_REASON")
        assertEquals(
            ParsedCodexTrial("acc-key", "model-uuid", CODEX_IMAGE_PLAN_REASON, CodexTrialKind.IMAGE_GENERATION_PLAN),
            plan,
        )

        val model = parseCodexTrial("acc-key/model-uuid/$CODEX_IMAGE_MODEL_REASON")
        assertEquals(
            ParsedCodexTrial("acc-key", "model-uuid", CODEX_IMAGE_MODEL_REASON, CodexTrialKind.IMAGE_GENERATION_MODEL),
            model,
        )

        assertEquals(CodexTrialKind.LEGACY, parseCodexTrial("acc-key/model-uuid/audio")?.kind)
        assertEquals(CodexTrialKind.LEGACY, parseCodexTrial("acc-key/model-uuid/original")?.kind)
        assertEquals(CodexTrialKind.LEGACY, parseCodexTrial("acc-key/model-uuid/audio, original")?.kind)
        assertNull(parseCodexTrial(null))
        assertNull(parseCodexTrial(""))
    }

    @Test
    fun `steady state shows zero hints when image generation is disabled`() {
        val model = Model(modelId = "gpt-6.3-astra", tools = emptySet())
        val freeAccount = account("free", planType = "free", useResponsesLite = true)
        val hints = evaluateCodexImageHints(
            model = model,
            dialog = CodexDialog(account = freeAccount.key),
            reasoningLevel = ReasoningLevel.HIGH,
            accounts = listOf(freeAccount),
            usable = listOf(freeAccount),
        )
        assertNull(hints.liteHint)
        assertNull(hints.accountHint)
    }

    @Test
    fun `lite hints respect catalog useResponsesLite flag before slug heuristics`() {
        val model = Model(modelId = "gpt-6.3-astra", tools = setOf(BuiltInTools.ImageGeneration))

        // Explicit catalog false suppresses hint even for gpt-6* slug
        val nonLiteAccount = account("non-lite", useResponsesLite = false)
        assertNull(
            evaluateCodexImageHints(
                model = model,
                dialog = CodexDialog(imageGeneration = mapOf(model.id.toString() to true)),
                reasoningLevel = ReasoningLevel.HIGH,
                accounts = listOf(nonLiteAccount),
                usable = listOf(nonLiteAccount),
            ).liteHint
        )

        // Explicit catalog true shows AUTO when ALLOW and FOLLOW when DEFAULT with explicit effort
        val liteAccount = account("lite", slug = "custom-slug", useResponsesLite = true)
        val customModel = Model(modelId = "custom-slug", tools = setOf(BuiltInTools.ImageGeneration))
        assertEquals(
            CodexLiteHint.AUTO,
            evaluateCodexImageHints(
                model = customModel,
                dialog = CodexDialog(imageGeneration = mapOf(customModel.id.toString() to true)),
                reasoningLevel = ReasoningLevel.HIGH,
                accounts = listOf(liteAccount),
                usable = listOf(liteAccount),
            ).liteHint,
        )
        assertEquals(
            CodexLiteHint.FOLLOW,
            evaluateCodexImageHints(
                model = customModel,
                dialog = CodexDialog(),
                reasoningLevel = ReasoningLevel.HIGH,
                accounts = listOf(liteAccount),
                usable = listOf(liteAccount),
            ).liteHint,
        )
        assertNull(
            evaluateCodexImageHints(
                model = customModel,
                dialog = CodexDialog(),
                reasoningLevel = ReasoningLevel.AUTO,
                accounts = listOf(liteAccount),
                usable = listOf(liteAccount),
            ).liteHint,
        )

        // Mixed Lite + non-Lite or unknown catalog useResponsesLite shows non-deterministic SOFT hint under ALLOW
        val unknownLiteAccount = account("unknown-lite", slug = "gpt-6.3-astra", useResponsesLite = null)
        assertEquals(
            CodexLiteHint.SOFT,
            evaluateCodexImageHints(
                model = model,
                dialog = CodexDialog(imageGeneration = mapOf(model.id.toString() to true)),
                reasoningLevel = ReasoningLevel.HIGH,
                accounts = listOf(unknownLiteAccount),
                usable = listOf(unknownLiteAccount),
            ).liteHint,
        )
        val confirmedLiteAstra = account("confirmed-lite", slug = "gpt-6.3-astra", useResponsesLite = true)
        assertEquals(
            CodexLiteHint.SOFT,
            evaluateCodexImageHints(
                model = model,
                dialog = CodexDialog(imageGeneration = mapOf(model.id.toString() to true)),
                reasoningLevel = ReasoningLevel.HIGH,
                accounts = listOf(confirmedLiteAstra, nonLiteAccount),
                usable = listOf(confirmedLiteAstra, nonLiteAccount),
            ).liteHint,
        )
        // All rotation candidates confirmed Lite -> deterministic AUTO
        val confirmedLiteAstra2 = account("confirmed-lite-2", slug = "gpt-6.3-astra", useResponsesLite = true)
        assertEquals(
            CodexLiteHint.AUTO,
            evaluateCodexImageHints(
                model = model,
                dialog = CodexDialog(imageGeneration = mapOf(model.id.toString() to true)),
                reasoningLevel = ReasoningLevel.HIGH,
                accounts = listOf(confirmedLiteAstra, confirmedLiteAstra2),
                usable = listOf(confirmedLiteAstra, confirmedLiteAstra2),
            ).liteHint,
        )

        // Unknown catalog falls back to known Lite slugs only
        assertTrue(isKnownLiteModelSlug("gpt-6.3-astra"))
        assertTrue(isKnownLiteModelSlug("gpt-5.6-sol"))
        assertTrue(isKnownLiteModelSlug("gpt-5.6-terra-preview"))
        assertTrue(isKnownLiteModelSlug("gpt-5.6-luna"))
        assertFalse(isKnownLiteModelSlug("gpt-5.5"))
        assertFalse(isKnownLiteModelSlug("gpt-5.6-other"))
        assertFalse(isKnownLiteModelSlug("gpt-5.6-solaris"))
    }

    @Test
    fun `paused trial shows account switcher only when another available account exists`() {
        val acc1 = account("acc1", planType = "free", slug = "gpt-5.5")
        val acc2 = account("acc2", planType = "plus", slug = "gpt-5.5")
        val pausedTurn = CodexTurn(
            id = "run-1",
            key = acc1.key,
            model = "gpt-5.5",
            pinned = true,
            fast = false,
            contextLength = 8000,
            paused = true,
        )
        val pausedDialog = CodexDialog(turn = pausedTurn, conflict = "trial", trial = "${acc1.key}/m1/$CODEX_IMAGE_PLAN_REASON")
        assertTrue(shouldShowPausedCodexAccountSwitcher(pausedDialog, listOf(acc1, acc2), isTrial = true))
        assertFalse(shouldShowPausedCodexAccountSwitcher(pausedDialog, listOf(acc1), isTrial = true))
        assertTrue(shouldShowPausedCodexAccountSwitcher(pausedDialog.copy(conflict = "Fast", trial = null), listOf(acc1), isTrial = false))
        assertFalse(shouldShowPausedCodexAccountSwitcher(pausedDialog.copy(turn = pausedTurn.copy(paused = false)), listOf(acc1, acc2), isTrial = true))
    }

    @Test
    fun `account eligibility hints surface free, no-vision, and mixed ineligible pools`() {
        val model = Model(modelId = "gpt-5.5", tools = setOf(BuiltInTools.ImageGeneration))
        val freeAcc = account("a1", planType = "free", slug = "gpt-5.5", image = true, useResponsesLite = false)
        val noVisionAcc = account("a2", planType = "plus", slug = "gpt-5.5", image = false, useResponsesLite = false)
        val okAcc = account("a3", planType = "plus", slug = "gpt-5.5", image = true, useResponsesLite = false)

        assertEquals(
            CodexAccountImageHint.FREE,
            evaluateCodexImageHints(model, CodexDialog(account = freeAcc.key), ReasoningLevel.AUTO, listOf(freeAcc, okAcc), listOf(freeAcc, okAcc)).accountHint,
        )
        assertEquals(
            CodexAccountImageHint.NO_VISION,
            evaluateCodexImageHints(model, CodexDialog(account = noVisionAcc.key), ReasoningLevel.AUTO, listOf(noVisionAcc, okAcc), listOf(noVisionAcc, okAcc)).accountHint,
        )
        assertEquals(
            CodexAccountImageHint.INELIGIBLE,
            evaluateCodexImageHints(model, CodexDialog(), ReasoningLevel.AUTO, listOf(freeAcc, noVisionAcc), listOf(freeAcc, noVisionAcc)).accountHint,
        )
        assertNull(
            evaluateCodexImageHints(model, CodexDialog(), ReasoningLevel.AUTO, listOf(freeAcc, okAcc), listOf(freeAcc, okAcc)).accountHint,
        )
    }
}
