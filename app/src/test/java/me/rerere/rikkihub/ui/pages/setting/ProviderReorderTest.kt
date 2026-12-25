package me.rerere.rikkihub.ui.pages.setting

import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.Model
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import kotlin.uuid.Uuid

class ProviderReorderTest {
    private val a = ProviderSetting.OpenAI(name = "Alpha")
    private val b = ProviderSetting.OpenAI(name = "Beta")
    private val c = ProviderSetting.OpenAI(name = "Alpha proxy")
    private val d = ProviderSetting.OpenAI(name = "Delta")
    private val providers = listOf(a, b, c, d)

    @Test fun pendingProviderDraftPreservesIndependentDirectoryAndModelChanges() {
        val base = a.copy(builtIn = true, apiKey = "local-test", name = "A")
        val pending = ProviderDraft<ProviderSetting>(base, base.copy(name = "Renamed"))
        val changed = base.copy(enabled = false, models = listOf(Model(modelId = "added")))
        val merged = pending.mergeConfiguration(changed)
        assertEquals(changed.copy(name = "Renamed"), merged)
        assertTrue(runCatching { pending.mergeConfiguration(b) }.isFailure)
        assertTrue(runCatching { pending.mergeConfiguration(ProviderSetting.Claude(id = base.id)) }.isFailure)
    }

    @Test fun `filtered search never applies subset indices to full list`() {
        assertNull(reorderProvidersByKey(providers, "Alpha", a.id, c.id))
        assertEquals(listOf(a, b, c, d), providers)
    }

    @Test fun `nonblank search disables reordering even when every item matches`() {
        assertNull(reorderProvidersByKey(providers, "a", a.id, d.id))
    }

    @Test fun `empty search preserves forward drag behavior`() {
        assertEquals(listOf(b, c, a, d), reorderProvidersByKey(providers, "", a.id, c.id))
    }

    @Test fun `whitespace search uses unfiltered drag behavior`() {
        assertEquals(listOf(d, a, b, c), reorderProvidersByKey(providers, " \t\n", d.id, a.id))
    }

    @Test fun `backward drag moves only selected provider and preserves objects`() {
        val reordered = reorderProvidersByKey(providers, "", c.id, a.id)!!
        assertEquals(listOf(c, a, b, d), reordered)
        assertSame(c, reordered[0])
        assertSame(a, reordered[1])
        assertSame(b, reordered[2])
        assertSame(d, reordered[3])
        assertEquals(listOf(a, b, c, d), providers)
    }

    @Test fun `keys resolve on latest list after an insertion instead of stale indices`() {
        val inserted = ProviderSetting.OpenAI(name = "New")
        val latest = listOf(inserted) + providers
        assertEquals(listOf(inserted, b, c, a, d), reorderProvidersByKey(latest, "", a.id, c.id))
    }

    @Test fun `keys resolve on latest list after a removal`() {
        assertEquals(listOf(c, a, d), reorderProvidersByKey(listOf(a, c, d), "", c.id, a.id))
    }

    @Test fun `removed source or target rejects late callbacks`() {
        assertNull(reorderProvidersByKey(listOf(b, c, d), "", a.id, c.id))
        assertNull(reorderProvidersByKey(listOf(a, b, d), "", a.id, c.id))
    }

    @Test fun `missing or malformed keys never fall back to another provider`() {
        listOf(null, "0", a.id.toString(), Uuid.random(), 0).forEach {
            assertNull(reorderProvidersByKey(providers, "", it, c.id))
            assertNull(reorderProvidersByKey(providers, "", a.id, it))
        }
        assertNull(reorderProvidersByKey(emptyList(), "", a.id, b.id))
    }

    @Test fun `identical keys produce no persistence request`() {
        assertNull(reorderProvidersByKey(providers, "", a.id, a.id))
    }

    @Test fun `ambiguous duplicate IDs fail closed`() {
        assertNull(reorderProvidersByKey(listOf(a, b, a.copy(name = "Duplicate")), "", a.id, b.id))
    }

    @Test fun `provider search trims outer whitespace but preserves inner spaces and original names`() {
        val codex = ProviderSetting.Codex(name = "Codex")
        val spaced = ProviderSetting.OpenAI(name = "  My Proxy  ")
        val list = listOf(a, b, c, codex, spaced)

        assertEquals(list, filterProviders(list, "", "Codex"))
        assertEquals(list, filterProviders(list, "   \t\n ", "Codex"))
        for (query in listOf(" Codex", "Codex ", "  Codex  ", "codex", "  cOdEx ")) {
            assertEquals(listOf(codex), filterProviders(list, query, "Codex"))
        }
        assertEquals(listOf(c), filterProviders(list, "Alpha proxy", "Codex"))
        assertEquals(listOf(c), filterProviders(list, "  alpha proxy  ", "Codex"))
        assertEquals(emptyList<ProviderSetting>(), filterProviders(list, "Alpha  proxy", "Codex"))
        assertEquals(listOf(spaced), filterProviders(list, " My Proxy ", "Codex"))
        assertEquals("  My Proxy  ", filterProviders(list, "My Proxy", "Codex").single().name)
        assertEquals("Alpha proxy", filterProviders(list, "  Alpha proxy ", "Codex").single().name)
    }

    @Test fun `provider search matches renamed codex provider by codex label and returns empty on miss`() {
        val renamedCodex = ProviderSetting.Codex(name = "Work")
        val list = listOf(a, renamedCodex, b)

        assertEquals(listOf(renamedCodex), filterProviders(list, "Codex", "Codex"))
        assertEquals(listOf(renamedCodex), filterProviders(list, "  codex  ", "Codex"))
        assertEquals(listOf(renamedCodex), filterProviders(list, "work", "Codex"))
        assertEquals(emptyList<ProviderSetting>(), filterProviders(list, "XYZ", "Codex"))
        assertEquals("Work", renamedCodex.name)
    }

    @Test fun `codex search target highlights single enabled disabled or renamed codex provider`() {
        val enabledCodex = ProviderSetting.Codex(enabled = true, name = "Codex")
        val disabledCodex = ProviderSetting.Codex(enabled = false, name = "Codex")
        val renamedCodex = ProviderSetting.Codex(enabled = false, name = "Work")
        val customNamedCodex = ProviderSetting.OpenAI(enabled = true, name = " Codex ")

        assertEquals(
            ProviderSearchResolution(searchQuery = "", scrollIndex = 2, highlightId = enabledCodex.id),
            resolveCodexProviderSearch(listOf(a, b, enabledCodex, d), "Codex"),
        )
        assertEquals(
            ProviderSearchResolution(searchQuery = "", scrollIndex = 1, highlightId = disabledCodex.id),
            resolveCodexProviderSearch(listOf(a, disabledCodex, b), "Codex"),
        )
        assertFalse(disabledCodex.enabled)
        assertEquals(
            ProviderSearchResolution(searchQuery = "", scrollIndex = 2, highlightId = renamedCodex.id),
            resolveCodexProviderSearch(listOf(a, b, renamedCodex), "Codex"),
        )
        assertFalse(renamedCodex.enabled)
        assertEquals(
            ProviderSearchResolution(searchQuery = "", scrollIndex = 1, highlightId = customNamedCodex.id),
            resolveCodexProviderSearch(listOf(a, customNamedCodex, b), "Codex"),
        )
    }

    @Test fun `codex search target filters list when multiple codex matches exist`() {
        val firstNamed = ProviderSetting.OpenAI(name = "Codex")
        val secondNamed = ProviderSetting.OpenAI(name = "codex")
        val sameNameList = listOf(a, firstNamed, b, secondNamed)
        val sameNameRes = resolveCodexProviderSearch(sameNameList, "Codex")
        assertEquals(
            ProviderSearchResolution(searchQuery = "Codex", scrollIndex = 0, highlightId = null),
            sameNameRes,
        )
        assertEquals(
            listOf(firstNamed, secondNamed),
            filterProviders(sameNameList, sameNameRes.searchQuery, "Codex"),
        )

        val renamedCodex = ProviderSetting.Codex(name = "Work")
        val openAiCodex = ProviderSetting.OpenAI(name = "Codex")
        val mixedList = listOf(a, renamedCodex, b, openAiCodex)
        val mixedRes = resolveCodexProviderSearch(mixedList, "Codex")
        assertEquals(
            ProviderSearchResolution(searchQuery = "Codex", scrollIndex = 0, highlightId = null),
            mixedRes,
        )
        assertEquals(
            listOf(renamedCodex, openAiCodex),
            filterProviders(mixedList, mixedRes.searchQuery, "Codex"),
        )
    }

    @Test fun `codex search target opens plain provider list when absent`() {
        val partialCodex = ProviderSetting.OpenAI(name = "Codex Proxy")
        assertEquals(
            ProviderSearchResolution(searchQuery = "", scrollIndex = 0, highlightId = null),
            resolveCodexProviderSearch(providers + partialCodex, "Codex"),
        )
        assertEquals(
            ProviderSearchResolution(searchQuery = "", scrollIndex = 0, highlightId = null),
            resolveCodexProviderSearch(emptyList(), "Codex"),
        )
    }

    @Test fun `step reorder moves adjacent items up and down by id on latest list`() {
        val movedUp = reorderProvidersByStep(providers, "", b.id, -1)!!
        assertEquals(listOf(b, a, c, d), movedUp)
        assertSame(b, movedUp[0])
        assertSame(a, movedUp[1])

        assertEquals(listOf(b, a, c, d), reorderProvidersByStep(providers, "", a.id, 1))
        assertEquals(listOf(a, b, d, c), reorderProvidersByStep(providers, "", c.id, 1))
        assertEquals(listOf(a, b, d, c), reorderProvidersByStep(providers, "", d.id, -1))
        assertEquals(listOf(b, a, c, d), reorderProvidersByStep(providers, " \t\n", b.id, -1))

        val inserted = ProviderSetting.OpenAI(name = "New")
        val latest = listOf(inserted) + providers
        assertEquals(listOf(inserted, b, a, c, d), reorderProvidersByStep(latest, "", b.id, -1))
    }

    @Test fun `step reorder rejects boundary moves single provider zero step missing id active search and duplicates`() {
        assertNull(reorderProvidersByStep(providers, "", a.id, -1))
        assertNull(reorderProvidersByStep(providers, "", d.id, 1))
        assertNull(reorderProvidersByStep(providers, "", b.id, -5))
        assertNull(reorderProvidersByStep(providers, "", b.id, 5))
        assertNull(reorderProvidersByStep(listOf(a), "", a.id, -1))
        assertNull(reorderProvidersByStep(listOf(a), "", a.id, 1))
        assertNull(reorderProvidersByStep(emptyList(), "", a.id, 1))
        assertNull(reorderProvidersByStep(providers, "", b.id, 0))
        assertNull(reorderProvidersByStep(providers, "", Uuid.random(), 1))
        assertNull(reorderProvidersByStep(providers, "Alpha", b.id, -1))
        assertNull(reorderProvidersByStep(providers, "a", b.id, 1))

        val withDuplicate = listOf(a, b, a.copy(name = "Duplicate"))
        assertNull(reorderProvidersByStep(withDuplicate, "", b.id, -1))
        assertNull(reorderProvidersByStep(withDuplicate, "", a.id, 1))
    }

    @Test fun `topProviderIdAfterReorder detects both moving into and moving out of index zero`() {
        assertEquals(
            b.id,
            topProviderIdAfterReorder(providers, reorderProvidersByStep(providers, "", b.id, -1)),
        )
        assertEquals(
            c.id,
            topProviderIdAfterReorder(providers, reorderProvidersByKey(providers, "", c.id, a.id)),
        )
        assertEquals(
            b.id,
            topProviderIdAfterReorder(providers, reorderProvidersByStep(providers, "", a.id, 1)),
        )
        assertEquals(
            b.id,
            topProviderIdAfterReorder(providers, reorderProvidersByKey(providers, "", a.id, c.id)),
        )
        assertNull(
            topProviderIdAfterReorder(providers, reorderProvidersByStep(providers, "", b.id, 1)),
        )
        assertNull(topProviderIdAfterReorder(providers, providers))
        assertNull(topProviderIdAfterReorder(providers, null))
        assertNull(topProviderIdAfterReorder(providers, emptyList()))
    }
}
