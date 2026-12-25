package me.rerere.rikkihub.ui.components.ai

import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelType
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.filterByKeywords
import me.rerere.rikkihub.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModelListTest {

    private fun chatModel() = Model(modelId = "m", displayName = "m", type = ModelType.CHAT)

    private fun imageModel() = Model(modelId = "i", displayName = "i", type = ModelType.IMAGE)

    @Test
    fun `empty provider list reports NO_PROVIDERS`() {
        assertEquals(
            ModelListEmptyReason.NO_PROVIDERS,
            modelListEmptyReason(emptyList(), ModelType.CHAT)
        )
    }

    @Test
    fun `all providers disabled reports ALL_DISABLED`() {
        val providers = listOf(
            ProviderSetting.OpenAI(enabled = false, models = listOf(chatModel())),
            ProviderSetting.Google(enabled = false, models = listOf(chatModel())),
        )
        assertEquals(
            ModelListEmptyReason.ALL_DISABLED,
            modelListEmptyReason(providers, ModelType.CHAT)
        )
    }

    @Test
    fun `enabled providers without matching model type report NO_MATCHING_MODELS`() {
        val providers = listOf(
            ProviderSetting.OpenAI(enabled = true, models = listOf(imageModel())),
        )
        assertEquals(
            ModelListEmptyReason.NO_MATCHING_MODELS,
            modelListEmptyReason(providers, ModelType.CHAT)
        )
    }

    @Test
    fun `enabled provider with empty models reports NO_MATCHING_MODELS`() {
        val providers = listOf(ProviderSetting.OpenAI(enabled = true, models = emptyList()))
        assertEquals(
            ModelListEmptyReason.NO_MATCHING_MODELS,
            modelListEmptyReason(providers, ModelType.CHAT)
        )
    }

    @Test
    fun `disabled provider holding the only chat model still reports ALL_DISABLED`() {
        // 回归: 停用的提供商不影响已选模型对话, 但必须让选择器说清原因
        val providers = listOf(
            ProviderSetting.OpenAI(enabled = false, models = listOf(chatModel())),
            ProviderSetting.OpenAI(enabled = true, models = listOf(imageModel())),
        )
        assertEquals(
            ModelListEmptyReason.NO_MATCHING_MODELS,
            modelListEmptyReason(providers, ModelType.CHAT)
        )
    }

    @Test
    fun `enabled provider with a matching model reports null`() {
        val providers = listOf(
            ProviderSetting.OpenAI(enabled = false, models = listOf(chatModel())),
            ProviderSetting.OpenAI(enabled = true, models = listOf(chatModel())),
        )
        assertNull(modelListEmptyReason(providers, ModelType.CHAT))
    }

    @Test
    fun `image type uses matching image models`() {
        val providers = listOf(
            ProviderSetting.OpenAI(enabled = true, models = listOf(chatModel())),
        )
        assertEquals(
            ModelListEmptyReason.NO_MATCHING_MODELS,
            modelListEmptyReason(providers, ModelType.IMAGE)
        )
        assertNull(
            modelListEmptyReason(
                listOf(ProviderSetting.OpenAI(enabled = true, models = listOf(imageModel()))),
                ModelType.IMAGE
            )
        )
    }

    @Test
    fun `currentModel follows update`() {
        // 回归: update() 后 currentModel 必须立即反映新 modelId
        // (此前 derivedStateOf 缓存导致聊天页底部模型图标不随切换更新)
        val m1 = chatModel()
        val m2 = chatModel().copy(modelId = "other", displayName = "other")
        val providers = listOf(ProviderSetting.OpenAI(models = listOf(m1, m2)))
        val state = ModelListState(modelId = m1.id, providers = providers, type = ModelType.CHAT)
        assertEquals(m1.id, state.currentModel?.id)
        state.update(m2.id, providers, ModelType.CHAT)
        assertEquals(m2.id, state.currentModel?.id)
        assertEquals(m2.modelId, state.currentModel?.modelId)
    }

    @Test
    fun `filteredProviders follows provider updates`() {
        val m1 = chatModel()
        val enabled = ProviderSetting.OpenAI(models = listOf(m1))
        val disabled = ProviderSetting.Google(enabled = false, models = listOf(m1))
        val state = ModelListState(modelId = m1.id, providers = listOf(enabled, disabled), type = ModelType.CHAT)
        assertEquals(1, state.filteredProviders.size)
        state.update(m1.id, listOf(enabled, disabled.copyProvider(enabled = true)), ModelType.CHAT)
        assertEquals(2, state.filteredProviders.size)
    }

    @Test
    fun `unconfigured default list with empty cli shows unconfigured setup banner`() {
        val openai = ProviderSetting.OpenAI(enabled = true, models = emptyList())
        val cli = ProviderSetting.AntigravityCli(enabled = true, models = emptyList())
        val allProviders = listOf(openai, cli)
        val selectable = allProviders.selectableFor(ModelType.CHAT)

        assertEquals(listOf(cli), selectable)
        assertNull(modelListEmptyReason(allProviders, ModelType.CHAT))
        assertEquals(
            ModelListSetupBanner.UNCONFIGURED,
            modelListSetupBanner(allProviders, selectable, ModelType.CHAT),
        )

        val idle = modelListHeaderState(
            allProviders = allProviders,
            selectableProviders = selectable,
            visibleProviders = selectable,
            modelType = ModelType.CHAT,
            searchKeywords = "",
        )
        assertEquals(
            ModelListHeaderState(
                showNoSearchResults = false,
                setupBanner = ModelListSetupBanner.UNCONFIGURED,
                showClearInBanner = false,
                emptyReason = null,
            ),
            idle,
        )
        assertTrue(idle.hasContent)

        val gptVisible = filterVisibleModelListProviders(selectable, emptyMap(), "GPT")
        assertTrue(gptVisible.isEmpty())
        val gptSearch = modelListHeaderState(
            allProviders = allProviders,
            selectableProviders = selectable,
            visibleProviders = gptVisible,
            modelType = ModelType.CHAT,
            searchKeywords = "GPT",
        )
        assertEquals(
            ModelListHeaderState(
                showNoSearchResults = true,
                setupBanner = ModelListSetupBanner.UNCONFIGURED,
                showClearInBanner = false,
                emptyReason = null,
            ),
            gptSearch,
        )
        assertTrue(gptSearch.hasContent)

        val cliVisible = filterVisibleModelListProviders(selectable, emptyMap(), "CLI")
        assertEquals(listOf(cli), cliVisible)
        val cliSearch = modelListHeaderState(
            allProviders = allProviders,
            selectableProviders = selectable,
            visibleProviders = cliVisible,
            modelType = ModelType.CHAT,
            searchKeywords = "CLI",
        )
        assertEquals(
            ModelListHeaderState(
                showNoSearchResults = false,
                setupBanner = ModelListSetupBanner.UNCONFIGURED,
                showClearInBanner = false,
                emptyReason = null,
            ),
            cliSearch,
        )
    }

    @Test
    fun `unconfigured list with disabled cli still shows unconfigured setup banner`() {
        val allProviders = listOf(
            ProviderSetting.OpenAI(enabled = true, models = emptyList()),
            ProviderSetting.AntigravityCli(enabled = false, models = emptyList()),
        )
        val selectable = allProviders.selectableFor(ModelType.CHAT)

        assertTrue(selectable.isEmpty())
        assertEquals(
            ModelListEmptyReason.NO_MATCHING_MODELS,
            modelListEmptyReason(allProviders, ModelType.CHAT),
        )
        assertEquals(
            ModelListSetupBanner.UNCONFIGURED,
            modelListSetupBanner(allProviders, selectable, ModelType.CHAT),
        )
        assertEquals(
            ModelListHeaderState(
                showNoSearchResults = false,
                setupBanner = ModelListSetupBanner.UNCONFIGURED,
                showClearInBanner = false,
                emptyReason = null,
            ),
            modelListHeaderState(allProviders, selectable, emptyList(), ModelType.CHAT, ""),
        )
        assertEquals(
            ModelListHeaderState(
                showNoSearchResults = true,
                setupBanner = ModelListSetupBanner.UNCONFIGURED,
                showClearInBanner = false,
                emptyReason = null,
            ),
            modelListHeaderState(allProviders, selectable, emptyList(), ModelType.CHAT, "GPT"),
        )
    }

    @Test
    fun `ready chat model suppresses setup banner even alongside empty cli`() {
        val gpt = Model(modelId = "gpt-4.1", displayName = "GPT-4.1", type = ModelType.CHAT)
        val openai = ProviderSetting.OpenAI(enabled = true, models = listOf(gpt))
        val cli = ProviderSetting.AntigravityCli(enabled = true, models = emptyList())
        val allProviders = listOf(openai, cli)
        val selectable = allProviders.selectableFor(ModelType.CHAT)

        assertEquals(
            ModelListSetupBanner.NONE,
            modelListSetupBanner(allProviders, selectable, ModelType.CHAT),
        )
        val idle = modelListHeaderState(allProviders, selectable, selectable, ModelType.CHAT, "")
        assertEquals(
            ModelListHeaderState(
                showNoSearchResults = false,
                setupBanner = ModelListSetupBanner.NONE,
                showClearInBanner = false,
                emptyReason = null,
            ),
            idle,
        )
        assertFalse(idle.hasContent)

        val miss = modelListHeaderState(allProviders, selectable, emptyList(), ModelType.CHAT, "XYZ")
        assertEquals(
            ModelListHeaderState(
                showNoSearchResults = true,
                setupBanner = ModelListSetupBanner.NONE,
                showClearInBanner = false,
                emptyReason = null,
            ),
            miss,
        )
        assertTrue(miss.hasContent)
    }

    @Test
    fun `empty provider list with allowProviderSetup true reports NO_PROVIDERS and never UNCONFIGURED`() {
        assertEquals(
            ModelListSetupBanner.NONE,
            modelListSetupBanner(
                allProviders = emptyList(),
                selectableProviders = emptyList(),
                modelType = ModelType.CHAT,
                allowProviderSetup = true,
            ),
        )
        for (query in listOf("", "GPT")) {
            val state = modelListHeaderState(
                allProviders = emptyList(),
                selectableProviders = emptyList(),
                visibleProviders = emptyList(),
                modelType = ModelType.CHAT,
                searchKeywords = query,
                allowProviderSetup = true,
            )
            assertEquals(
                ModelListHeaderState(
                    showNoSearchResults = false,
                    setupBanner = ModelListSetupBanner.NONE,
                    showClearInBanner = false,
                    emptyReason = ModelListEmptyReason.NO_PROVIDERS,
                ),
                state,
            )
            assertTrue(state.hasContent)
        }
    }

    @Test
    fun `disabled providers never show duplicate no-search-results or setup banner`() {
        val cases = listOf(
            listOf(
                ProviderSetting.OpenAI(enabled = false, models = listOf(chatModel())),
                ProviderSetting.AntigravityCli(enabled = false, models = listOf(chatModel())),
            ),
            listOf(
                ProviderSetting.OpenAI(enabled = false, models = emptyList()),
                ProviderSetting.AntigravityCli(enabled = false, models = emptyList()),
            ),
        )
        for (allProviders in cases) {
            val selectable = allProviders.selectableFor(ModelType.CHAT)
            assertTrue(selectable.isEmpty())
            assertEquals(
                ModelListSetupBanner.NONE,
                modelListSetupBanner(allProviders, selectable, ModelType.CHAT),
            )
            for (query in listOf("", "GPT")) {
                assertEquals(
                    ModelListHeaderState(
                        showNoSearchResults = false,
                        setupBanner = ModelListSetupBanner.NONE,
                        showClearInBanner = false,
                        emptyReason = ModelListEmptyReason.ALL_DISABLED,
                    ),
                    modelListHeaderState(allProviders, selectable, emptyList(), ModelType.CHAT, query),
                )
            }
        }
    }

    @Test
    fun `capability filtered chat models with empty cli avoid duplicate no-matching-models when searching`() {
        val visionFilter: (Model, ProviderSetting) -> Boolean = { model, _ ->
            Modality.IMAGE in model.inputModalities
        }
        val textOnly = Model(
            modelId = "gpt-4.1",
            displayName = "GPT-4.1",
            type = ModelType.CHAT,
            inputModalities = listOf(Modality.TEXT),
        )
        val openai = ProviderSetting.OpenAI(enabled = true, models = listOf(textOnly))
        val cli = ProviderSetting.AntigravityCli(enabled = true, models = emptyList())

        val withCli = listOf(openai, cli)
        val selectableWithCli = withCli.selectableFor(ModelType.CHAT, visionFilter)
        assertEquals(listOf(cli), selectableWithCli)
        assertEquals(
            ModelListSetupBanner.NO_MATCHING_MODELS,
            modelListSetupBanner(withCli, selectableWithCli, ModelType.CHAT, visionFilter),
        )
        assertEquals(
            ModelListHeaderState(
                showNoSearchResults = false,
                setupBanner = ModelListSetupBanner.NO_MATCHING_MODELS,
                showClearInBanner = false,
                emptyReason = null,
            ),
            modelListHeaderState(withCli, selectableWithCli, selectableWithCli, ModelType.CHAT, "", visionFilter),
        )
        assertEquals(
            ModelListHeaderState(
                showNoSearchResults = false,
                setupBanner = ModelListSetupBanner.NO_MATCHING_MODELS,
                showClearInBanner = true,
                emptyReason = null,
            ),
            modelListHeaderState(withCli, selectableWithCli, emptyList(), ModelType.CHAT, "GPT", visionFilter),
        )

        val withoutCli = listOf(openai)
        val selectableWithoutCli = withoutCli.selectableFor(ModelType.CHAT, visionFilter)
        assertTrue(selectableWithoutCli.isEmpty())
        assertEquals(
            ModelListSetupBanner.NONE,
            modelListSetupBanner(withoutCli, selectableWithoutCli, ModelType.CHAT, visionFilter),
        )
        for (query in listOf("", "GPT")) {
            assertEquals(
                ModelListHeaderState(
                    showNoSearchResults = false,
                    setupBanner = ModelListSetupBanner.NONE,
                    showClearInBanner = false,
                    emptyReason = ModelListEmptyReason.NO_MATCHING_MODELS,
                ),
                modelListHeaderState(withoutCli, selectableWithoutCli, emptyList(), ModelType.CHAT, query, visionFilter),
            )
        }
    }

    @Test
    fun `non-chat model types and non-cli empty chat providers suppress search-no-result duplication`() {
        val emptyWithCli = listOf(
            ProviderSetting.OpenAI(enabled = true, models = emptyList()),
            ProviderSetting.AntigravityCli(enabled = true, models = emptyList()),
        )
        for (type in listOf(ModelType.IMAGE, ModelType.EMBEDDING)) {
            val selectable = emptyWithCli.selectableFor(type)
            assertTrue(selectable.isEmpty())
            assertEquals(
                ModelListSetupBanner.NONE,
                modelListSetupBanner(emptyWithCli, selectable, type),
            )
            for (query in listOf("", "GPT")) {
                assertEquals(
                    ModelListHeaderState(
                        showNoSearchResults = false,
                        setupBanner = ModelListSetupBanner.NONE,
                        showClearInBanner = false,
                        emptyReason = ModelListEmptyReason.NO_MATCHING_MODELS,
                    ),
                    modelListHeaderState(emptyWithCli, selectable, emptyList(), type, query),
                )
            }
        }

        val imageOnlyProviders = listOf(
            ProviderSetting.OpenAI(enabled = true, models = listOf(imageModel())),
        )
        val selectableChat = imageOnlyProviders.selectableFor(ModelType.CHAT)
        assertTrue(selectableChat.isEmpty())
        assertEquals(
            ModelListSetupBanner.NONE,
            modelListSetupBanner(imageOnlyProviders, selectableChat, ModelType.CHAT),
        )
        for (query in listOf("", "GPT")) {
            assertEquals(
                ModelListHeaderState(
                    showNoSearchResults = false,
                    setupBanner = ModelListSetupBanner.NONE,
                    showClearInBanner = false,
                    emptyReason = ModelListEmptyReason.NO_MATCHING_MODELS,
                ),
                modelListHeaderState(imageOnlyProviders, selectableChat, emptyList(), ModelType.CHAT, query),
            )
        }
    }

    @Test
    fun `allowProviderSetup false suppresses setup banner for single empty provider in connection tester`() {
        val singleOpenAi = listOf(ProviderSetting.OpenAI(enabled = true, models = emptyList()))
        val selectableOpenAi = singleOpenAi.selectableFor(ModelType.CHAT)
        assertEquals(
            ModelListSetupBanner.NONE,
            modelListSetupBanner(singleOpenAi, selectableOpenAi, ModelType.CHAT, allowProviderSetup = false),
        )
        for (query in listOf("", "GPT")) {
            assertEquals(
                ModelListHeaderState(
                    showNoSearchResults = false,
                    setupBanner = ModelListSetupBanner.NONE,
                    showClearInBanner = false,
                    emptyReason = ModelListEmptyReason.NO_MATCHING_MODELS,
                ),
                modelListHeaderState(
                    allProviders = singleOpenAi,
                    selectableProviders = selectableOpenAi,
                    visibleProviders = emptyList(),
                    modelType = ModelType.CHAT,
                    searchKeywords = query,
                    allowProviderSetup = false,
                ),
            )
        }

        val singleEmptyCli = listOf(ProviderSetting.AntigravityCli(enabled = true, models = emptyList()))
        val selectableCli = singleEmptyCli.selectableFor(ModelType.CHAT)
        assertEquals(
            ModelListSetupBanner.NONE,
            modelListSetupBanner(singleEmptyCli, selectableCli, ModelType.CHAT, allowProviderSetup = false),
        )
        val cliIdle = modelListHeaderState(
            allProviders = singleEmptyCli,
            selectableProviders = selectableCli,
            visibleProviders = selectableCli,
            modelType = ModelType.CHAT,
            searchKeywords = "",
            allowProviderSetup = false,
        )
        assertFalse(cliIdle.hasContent)
        assertEquals(
            ModelListHeaderState(
                showNoSearchResults = true,
                setupBanner = ModelListSetupBanner.NONE,
                showClearInBanner = false,
                emptyReason = null,
            ),
            modelListHeaderState(
                allProviders = singleEmptyCli,
                selectableProviders = selectableCli,
                visibleProviders = emptyList(),
                modelType = ModelType.CHAT,
                searchKeywords = "GPT",
                allowProviderSetup = false,
            ),
        )
    }

    @Test
    fun `cli with models needing host rebind suppresses setup banner`() {
        val cliModel = Model(modelId = "gemini-2.5", displayName = "Gemini 2.5", type = ModelType.CHAT)
        val cli = ProviderSetting.AntigravityCli(
            enabled = true,
            hostId = null,
            needsBinding = true,
            models = listOf(cliModel),
        )
        val allProviders = listOf(
            ProviderSetting.OpenAI(enabled = true, models = emptyList()),
            cli,
        )
        val selectable = allProviders.selectableFor(ModelType.CHAT)

        assertEquals(R.string.agy_bind, cli.issue(cliModel.modelId, null))
        assertEquals(listOf(cli), selectable)
        assertEquals(
            ModelListSetupBanner.NONE,
            modelListSetupBanner(allProviders, selectable, ModelType.CHAT),
        )
        val idle = modelListHeaderState(allProviders, selectable, selectable, ModelType.CHAT, "")
        assertFalse(idle.hasContent)
        assertEquals(
            ModelListHeaderState(
                showNoSearchResults = true,
                setupBanner = ModelListSetupBanner.NONE,
                showClearInBanner = false,
                emptyReason = null,
            ),
            modelListHeaderState(allProviders, selectable, emptyList(), ModelType.CHAT, "XYZ"),
        )
    }

    @Test
    fun `model list search excludes unrelated cli install group and matches multi-word cli name in any order`() {
        assertTrue(matchesKeywords("Antigravity CLI", ""))
        assertTrue(matchesKeywords("Antigravity CLI", "   \t "))
        assertTrue(matchesKeywords("Antigravity CLI", "CLI"))
        assertTrue(matchesKeywords("Antigravity CLI", "cli antigravity"))
        assertTrue(matchesKeywords("Antigravity CLI", "  Antigravity   CLI  "))
        assertFalse(matchesKeywords("Antigravity CLI", "GPT"))
        assertFalse(matchesKeywords("Antigravity CLI", "cli gpt"))

        val gpt = Model(modelId = "gpt-4.1", displayName = "GPT-4.1", type = ModelType.CHAT)
        val claude = Model(modelId = "claude-4", displayName = "Claude 4", type = ModelType.CHAT)
        val openai = ProviderSetting.OpenAI(enabled = true, models = listOf(gpt))
        val anthropic = ProviderSetting.Claude(enabled = true, models = listOf(claude))
        val emptyCli = ProviderSetting.AntigravityCli(enabled = true, models = emptyList())
        val selectable = listOf(openai, anthropic, emptyCli)
        val allFavorites = listOf(gpt to openai, claude to anthropic)

        fun visibleFor(query: String): Pair<List<ProviderSetting>, List<Model>> {
            val matching = selectable.associate { it.id to it.models.filterByKeywords(query) }
            val providers = filterVisibleModelListProviders(selectable, matching, query)
            val favorites = if (query.isBlank()) {
                allFavorites.map { it.first }
            } else {
                allFavorites.filter { (model, provider) ->
                    matching[provider.id]?.any { it.id == model.id } == true
                }.map { it.first }
            }
            return providers to favorites
        }

        assertEquals(selectable to listOf(gpt, claude), visibleFor(""))
        assertEquals(selectable to listOf(gpt, claude), visibleFor("   "))
        assertEquals(listOf(openai) to listOf(gpt), visibleFor("GPT"))
        assertEquals(listOf(emptyCli) to emptyList<Model>(), visibleFor("CLI"))
        assertEquals(listOf(emptyCli) to emptyList<Model>(), visibleFor("cli antigravity"))
        assertEquals(listOf(emptyCli) to emptyList<Model>(), visibleFor("  Antigravity   CLI  "))
        assertEquals(emptyList<ProviderSetting>() to emptyList<Model>(), visibleFor("XYZ"))

        val cliModel = Model(modelId = "gemini-2.5", displayName = "Gemini 2.5", type = ModelType.CHAT)
        val populatedCli = ProviderSetting.AntigravityCli(enabled = true, models = listOf(cliModel))
        val cliMatching = mapOf(populatedCli.id to populatedCli.models.filterByKeywords("gemini"))
        assertEquals(
            listOf(populatedCli),
            filterVisibleModelListProviders(listOf(populatedCli), cliMatching, "gemini"),
        )
    }

    @Test
    fun `setup or no-result prefix shifts projection indices for badges and initial scroll`() {
        val m1 = Model(modelId = "gpt-4.1", displayName = "GPT-4.1", type = ModelType.CHAT)
        val m2 = Model(modelId = "gpt-4.1-mini", displayName = "GPT-4.1 Mini", type = ModelType.CHAT)
        val m3 = Model(modelId = "gemini-2.5", displayName = "Gemini 2.5", type = ModelType.CHAT)
        val openai = ProviderSetting.OpenAI(enabled = true, models = listOf(m1, m2))
        val google = ProviderSetting.Google(enabled = true, models = listOf(m3))
        val cli = ProviderSetting.AntigravityCli(enabled = true, models = emptyList())

        val setupProjection = projectModelListVisibility(
            providers = listOf(cli),
            matchingModelsByProvider = mapOf(cli.id to emptyList()),
            collapsedProviders = emptySet(),
            searchKeywords = "",
            favoriteModelIds = emptyList(),
            prefixItemCount = 1,
        )
        assertEquals(mapOf(cli.id to 1), setupProjection.providerPositions)
        assertEquals(0, setupProjection.initialScrollIndex(setupProjection.selectedIndex(null)))

        val collapsed = setOf(openai.id)
        val fullMatching = mapOf(openai.id to listOf(m1, m2), google.id to listOf(m3), cli.id to emptyList())
        val withPrefix = projectModelListVisibility(
            providers = listOf(openai, google, cli),
            matchingModelsByProvider = fullMatching,
            collapsedProviders = collapsed,
            searchKeywords = "",
            favoriteModelIds = listOf(m3.id),
            prefixItemCount = 1,
        )
        assertEquals(2, withPrefix.favoriteStartIndex)
        assertEquals(mapOf(openai.id to 3, google.id to 4, cli.id to 6), withPrefix.providerPositions)
        assertEquals(2, withPrefix.selectedIndex(m3.id))
        assertEquals(1, withPrefix.initialScrollIndex(withPrefix.selectedIndex(m3.id)))
        assertEquals(3, withPrefix.selectedIndex(m1.id))
        assertEquals(3, withPrefix.initialScrollIndex(withPrefix.selectedIndex(m1.id)))

        val expandedWithPrefix = projectModelListVisibility(
            providers = listOf(openai, google),
            matchingModelsByProvider = mapOf(openai.id to listOf(m1, m2), google.id to listOf(m3)),
            collapsedProviders = emptySet(),
            searchKeywords = "",
            favoriteModelIds = emptyList(),
            prefixItemCount = 1,
        )
        assertEquals(mapOf(openai.id to 1, google.id to 4), expandedWithPrefix.providerPositions)
        assertEquals(1, expandedWithPrefix.initialScrollIndex(expandedWithPrefix.selectedIndex(m1.id)))
        assertEquals(2, expandedWithPrefix.initialScrollIndex(expandedWithPrefix.selectedIndex(m2.id)))
        assertEquals(4, expandedWithPrefix.initialScrollIndex(expandedWithPrefix.selectedIndex(m3.id)))

        val allSelectable = listOf(openai, google, cli)
        val searchMatching = allSelectable.associate { it.id to it.models.filterByKeywords("4.1-mini") }
        val searchVisible = filterVisibleModelListProviders(allSelectable, searchMatching, "4.1-mini")
        assertEquals(listOf(openai), searchVisible)
        val searchProjection = projectModelListVisibility(
            providers = searchVisible,
            matchingModelsByProvider = searchMatching,
            collapsedProviders = collapsed,
            searchKeywords = "4.1-mini",
            favoriteModelIds = emptyList(),
            prefixItemCount = 0,
        )
        assertFalse(searchProjection.sections.single().collapsed)
        assertEquals(listOf(m2), searchProjection.sections.single().visibleModels)
        assertEquals(mapOf(openai.id to 0), searchProjection.providerPositions)
        assertEquals(0, searchProjection.initialScrollIndex(searchProjection.selectedIndex(m2.id)))

        val clearedVisible = filterVisibleModelListProviders(allSelectable, fullMatching, "")
        assertEquals(allSelectable, clearedVisible)
        val restoredProjection = projectModelListVisibility(
            providers = clearedVisible,
            matchingModelsByProvider = fullMatching,
            collapsedProviders = collapsed,
            searchKeywords = "",
            favoriteModelIds = listOf(m3.id),
            prefixItemCount = 0,
        )
        assertTrue(restoredProjection.sections[0].collapsed)
        assertEquals(1, restoredProjection.favoriteStartIndex)
        assertEquals(mapOf(openai.id to 2, google.id to 3, cli.id to 5), restoredProjection.providerPositions)
    }
}
