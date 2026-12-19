package me.rerere.rikkihub.ui.components.ai

import kotlin.uuid.Uuid
import me.rerere.ai.provider.CliEffortOption
import me.rerere.ai.provider.CliModelInfo
import me.rerere.ai.provider.CliVision
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting.AntigravityCli
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.supportsScreenshotVision
import me.rerere.rikkihub.data.cli.AntigravityCliQueue.Stage
import me.rerere.rikkihub.data.cli.AntigravityCliQueue.State
import me.rerere.rikkihub.data.cli.CliHandoffException
import me.rerere.rikkihub.data.cli.withCatalog
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.service.ChatError
import me.rerere.rikkihub.ui.pages.chat.recoverableCause
import me.rerere.rikkihub.ui.pages.chat.waitingFor
import me.rerere.rikkihub.ui.pages.setting.components.cliReferenceCount
import org.junit.Assert.*
import org.junit.Test

class AntigravityCliModelListTest {
    private val info = CliModelInfo(
        efforts = listOf(CliEffortOption("fast", "Fast"), CliEffortOption("high", "High")),
        defaultEffortId = "fast", vision = CliVision.UNSUPPORTED,
    )
    private val provider = AntigravityCli(hostId = "local", sourceRevision = "A")
        .withCatalog(mapOf("native" to ("Neon" to info)))
    private val model = provider.models.single()
    private val settings = Settings(providers = listOf(provider), chatModelId = model.id, translateModeId = model.id,
        titleModelId = model.id, translateVisionModelId = model.id)

    @Test fun emptyCatalogHasAnActionableChatGroupButNeverOffersImagesOrEmbeddings() {
        val empty = listOf(AntigravityCli())
        assertNull(modelListEmptyReason(empty, ModelType.CHAT))
        assertEquals(empty, empty.selectableFor(ModelType.CHAT))
        assertTrue(empty.selectableFor(ModelType.IMAGE).isEmpty())
        assertTrue(empty.selectableFor(ModelType.EMBEDDING).isEmpty())
    }

    @Test fun rejectedVisionModelRemainsVisibleAndUnknownCanBeChosen() {
        assertFalse(model.supportsScreenshotVision(provider))
        assertEquals(listOf(provider), listOf(provider).selectableFor(ModelType.CHAT, Model::supportsScreenshotVision))
        assertNull(modelListEmptyReason(listOf(provider), ModelType.CHAT, Model::supportsScreenshotVision))
        val refreshed = provider.withCatalog(mapOf("native" to ("Neon" to info.copy(vision = CliVision.UNKNOWN))))
        assertTrue(refreshed.models.single().supportsScreenshotVision(refreshed))
    }

    @Test fun hiddenProviderRetainsSelectionAndCountsEachUseSeparately() {
        val hidden = provider.copy(enabled = false)
        val picker = ModelListState(model.id, listOf(hidden), ModelType.CHAT)
        assertTrue(picker.filteredProviders.isEmpty())
        assertEquals(model, picker.currentModel)
        assertEquals(hidden, picker.providers.cliFor(model.id))
        assertEquals(4, settings.cliReferenceCount(hidden))
        assertEquals(2, settings.copy(titleModelId = null, translateVisionModelId = null).cliReferenceCount(hidden))
    }

    @Test fun repairsAnUnavailableLevelOnlyWhenModelAndSourceAreHealthy() {
        assertNull(provider.issue("native", "high"))
        assertEquals(R.string.agy_effort_removed, provider.issue("native", "removed"))
        assertEquals(R.string.agy_removed, provider.withCatalog(emptyMap()).issue("native", "removed"))
        assertEquals(R.string.agy_sign_in, provider.copy(refreshError = "请登录 Antigravity CLI").issue("native", "removed"))
        assertEquals(R.string.agy_bind, provider.copy(hostId = null, needsBinding = true).issue("native", "removed"))
    }

    @Test fun waitingStatusIsLimitedToThisForegroundRequest() {
        val first = State(Uuid.random(), "chat", true, Stage.STARTING)
        val foreground = first.copy(id = Uuid.random(), background = false, stage = Stage.WAITING)
        val tasks = listOf(first, foreground.copy(owner = "other"), foreground.copy(stage = Stage.RUNNING))
        assertNull(tasks.waitingFor("chat"))
        assertEquals(foreground, (tasks + foreground).waitingFor("chat"))
    }

    @Test fun recoverableReplyFailureSurvivesWrappingButBackgroundFailureDoesNotBlockChat() {
        val cause = CliHandoffException("Stop")
        val error = ChatError(error = IllegalStateException("failed", cause))
        assertSame(cause, error.recoverableCause())
        assertNull(error.copy(affectsReply = false).recoverableCause())
    }

    @Test fun longTextOwnerSeparatesFilesSelectionsLanguagesAndSources() {
        val owner = settings.translationOwner("book", "text", "en")
        assertEquals(owner, settings.copy(titleCliEffort = "fast").translationOwner("book", "text", "en"))
        assertNotEquals(owner, settings.translationOwner("draft", "text", "en"))
        assertNotEquals(owner, settings.translationOwner("book", "changed", "en"))
        assertNotEquals(owner, settings.translationOwner("book", "text", "de"))
        assertNotEquals(owner, settings.copy(translateCliEffort = "high").translationOwner("book", "text", "en"))
        assertNotEquals(owner, settings.copy(providers = listOf(provider.copy(sourceRevision = "B"))).translationOwner("book", "text", "en"))
        assertEquals("segment-6", LongTextRun(owner, "segment-6").task.resumeFromTaskId)
    }
}
