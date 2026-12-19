package me.rerere.rikkihub.ui.pages.extensions.workspace

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flow
import me.rerere.ai.provider.CliModelInfo
import me.rerere.ai.provider.ProviderSetting.AntigravityCli
import me.rerere.rikkihub.data.ai.LongTextTask
import me.rerere.rikkihub.data.ai.tuiqiao.*
import me.rerere.rikkihub.data.ai.zaizao.ZaizaoConfig
import me.rerere.rikkihub.data.ai.zaizao.ZaizaoType
import me.rerere.rikkihub.data.cli.withCatalog
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.ui.components.ai.LongTextRun
import org.junit.Assert.*
import org.junit.Test

class WorkspaceLongTextTest {
    private val provider = AntigravityCli(hostId = "linux", sourceRevision = "one")
        .withCatalog(mapOf("local" to ("Local" to CliModelInfo())))
    private val model = provider.models.single()
    private val settings = Settings(providers = listOf(provider), zaizao = ZaizaoConfig(modelId = model.id))
    private val entry = WorkspaceZaizaoEntry("chapter", "chapter.md", "before selected after", 7..14, true, ZaizaoType.MODIFY)

    @Test fun differentInstructionsAndAnotherDraftShareBackgroundButNotTheirCheckpoints() {
        val first = entry.owner(settings)
        val changed = settings.copy(zaizao = settings.zaizao.copy(modifyPrompt = "Simplify"))
        assertEquals(first, entry.owner(changed))
        val variant = entry.variant(settings, "short", entry.type, null, emptyList())
        assertNotEquals(variant, entry.variant(changed, "short", entry.type, null, emptyList()))
        assertNotEquals(variant, entry.variant(settings, "long", entry.type, null, emptyList()))
        assertNotEquals(variant, entry.variant(settings, "short", entry.type, null, listOf("draft")))
        assertNotEquals(first, entry.owner(settings.copy(providers = listOf(provider.copy(sourceRevision = "two")))))
        entry.includeAfter = false
        assertNotEquals(first, entry.owner(settings))
    }

    @Test fun partialCliOutputIsNeitherAReplacementNorTheNextRoundBase() {
        val round = WorkspaceZaizaoRound(1, entry.type, "short", null)
        entry.rounds += round
        val draft = entry.newDraft(round)
        draft.work = LongTextRun(entry.owner(settings))
        draft.result = "first six parts"
        draft.status = WorkspaceZaizaoStatus.Stopped
        assertFalse(draft.usable)
        assertNull(entry.base)
        draft.status = WorkspaceZaizaoStatus.Failed(null, "part 7")
        assertFalse(draft.usable)
        assertEquals("first six parts", draft.result)
        draft.status = WorkspaceZaizaoStatus.Done
        assertTrue(draft.usable)
        assertSame(draft, entry.base)
    }

    @Test fun retryOfASingleRoleKeepsItsPromptAndTemporaryCliModel() {
        val role = TuiqiaoRole(name = "Editor", prompt = "Keep names")
        val prepared = TuiqiaoPreparer.prepare(TuiqiaoConfig(roles = listOf(role)),
            TuiqiaoRequest("a.md", "some paragraph", 0, 14, TuiqiaoMode.PARAGRAPH))
        val slot = prepared.slots.first { it.role != null }
        val requests = mutableListOf<Pair<TuiqiaoPrepared, LongTextTask>>()
        val cache = WorkspaceTuiqiaoCache(CoroutineScope(Dispatchers.Unconfined)) { error("Unexpected legacy request") }
        val work = LongTextRun("owner")
        val item = cache.start("file", "a.md", prepared, work) { target, task ->
            requests += target to task
            flow {
                emit(TuiqiaoEvent.SlotFailed(slot.key, TuiqiaoException.Reason.SELECTION_TOO_LONG, null))
            }
        }
        cache.retrySlot(item, slot.key, model)
        cache.retrySlot(item, slot.key)
        assertEquals(3, requests.size)
        assertEquals(slot, requests.last().first.slots.single())
        assertEquals(model.id, requests.last().first.modelId)
        assertEquals(work.task.taskId, requests.last().second.resumeFromTaskId)
        assertNull(item.prepared.modelId)
    }
}
