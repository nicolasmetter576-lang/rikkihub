package me.rerere.rikkihub.ui.pages

import android.content.res.Configuration
import android.view.View
import android.view.ViewGroup
import android.view.inspector.WindowInspector
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.ai.TranslationRunner
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.ui.ComposeTestHost
import me.rerere.rikkihub.ui.clickable
import me.rerere.rikkihub.ui.isCut
import me.rerere.rikkihub.ui.label
import me.rerere.rikkihub.ui.pages.translator.TranslatorDraftStore
import me.rerere.rikkihub.ui.pages.translator.TranslatorPage
import me.rerere.rikkihub.ui.pages.translator.TranslatorVM
import me.rerere.rikkihub.ui.textLayout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.File
import java.util.Locale
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class TranslatorModelEntryInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val english = context.createConfigurationContext(
        Configuration(context.resources.configuration).apply { setLocale(Locale.ENGLISH) },
    )
    private val host = ComposeTestHost()
    private val root = File(context.cacheDir, "translator_model_${Uuid.random()}")
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val first = Model(modelId = "mock-chat", displayName = "Harbor")
    private val second = Model(modelId = "mock-chat", displayName = "Lantern")
    private val long = Model(modelId = "mock-chat", displayName = "A very long custom gateway model name for translation")
    private var requests = 0
    private val vm = TranslatorVM(
        settingsStore(),
        TranslationRunner(
            readSettings = { Settings() },
            streamTranslation = { _, _, _ -> flow { requests++; awaitCancellation() } },
            recordHistory = { _, _, _, _ -> },
        ),
        GlobalContext.get().get(),
        TranslatorDraftStore(dir = File(root, "draft").apply { mkdirs() }, appScope = scope),
    )

    private fun settingsStore(): SettingsStore {
        val data = File(root, "datastore").apply { mkdirs() }
        val store = SettingsStore.forTesting(
            PreferenceDataStoreFactory.create(scope = scope) { File(data, "settings.preferences_pb") },
            MutationRuntime(File(root, "mutation"), File(root, "restore.marker")),
            scope,
        )
        runBlocking {
            store.update {
                it.copy(
                    providers = it.providers + ProviderSetting.OpenAI(name = "Test", models = listOf(first, second, long)),
                    translateModeId = Uuid.random(),
                )
            }
            store.settingsFlow.first { settings -> !settings.init && settings.providers.any { it.name == "Test" } }
        }
        return store
    }

    @After fun close() {
        host.close()
        vm.viewModelScope.cancel()
        scope.cancel()
        root.deleteRecursively()
    }

    private fun string(id: Int, vararg args: Any) = english.getString(id, *args)
    private fun choose(model: Model) = vm.updateSettings { it.copy(translateModeId = model.id) }
    private fun entry(model: Model) = string(R.string.translator_page_switch_model, model.displayName)
    private fun clickableLabels() = host.read { nodes -> nodes.filter { it.clickable() != null }.map { it.label() } }

    /** 读取宿主窗口合并后的语义树，对齐 TalkBack 实际朗读到的控件描述与文本，避开弹层窗口干扰。 */
    private fun mergedNodes(): List<SemanticsNode> {
        fun collectViews(view: View): List<ViewRootForTest> = buildList {
            if (view is ViewRootForTest) add(view)
            if (view is ViewGroup) for (i in 0 until view.childCount) addAll(collectViews(view.getChildAt(i)))
        }
        fun SemanticsNode.tree(): List<SemanticsNode> = listOf(this) + children.flatMap { it.tree() }
        var result: Result<List<SemanticsNode>>? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            result = runCatching {
                WindowInspector.getGlobalWindowViews().flatMap(::collectViews)
                    .map { it.semanticsOwner.rootSemanticsNode.tree() }
                    .firstOrNull { nodes ->
                        nodes.any { it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("host-") == true }
                    }
                    .orEmpty()
            }
        }
        return result!!.getOrThrow()
    }

    private fun mergedClickableNodes() = mergedNodes().filter { SemanticsActions.OnClick in it.config }

    private fun SemanticsNode.descriptions() = config.getOrNull(SemanticsProperties.ContentDescription)

    private fun SemanticsNode.texts() = config.getOrNull(SemanticsProperties.Text)?.map { it.text }

    @Test fun wideMainButtonSaysWhatItDoesBeforeAndAfterChoosingAModel() {
        val select = string(R.string.model_list_select_model)
        val translate = string(R.string.translator_page_translate)
        host.mount(widthDp = 900, heightDp = 520) { TranslatorPage(vm) }
        host.await("wide translator") { host.has(string(R.string.tuiqiao_original)) }
        assertEquals("Model entry and main button", 2, clickableLabels().count { it == select })
        assertFalse(translate in clickableLabels())

        vm.updateInputText("渡口")
        host.click(select, last = true)
        assertEquals("Opening the picker must not translate", 0, requests)

        choose(first)
        host.await("translate action") { translate in clickableLabels() }
        assertEquals("Choosing a model must not translate", 0, requests)
        assertEquals("渡口", vm.inputText.value)
        val wideEntry = mergedClickableNodes().single { it.texts()?.contains(first.displayName) == true }
        assertEquals("Fallback icon initial must not leak into accessibility text", listOf(first.displayName), wideEntry.texts())
        assertNull(wideEntry.descriptions())

        host.click(translate)
        host.await("stop action") { requests == 1 && string(R.string.translator_page_cancel) in clickableLabels() }
    }

    @Test fun narrowModelEntryCoversUnselectedAndSwitchedModelsWithoutDuplicatingSpeech() {
        val select = string(R.string.model_list_select_model)
        val translate = string(R.string.translator_page_translate)
        host.mount(widthDp = 360) { TranslatorPage(vm) }
        host.await("narrow translator unselected") { host.has(string(R.string.translator_page_title)) }
        val unselectedEntries = mergedClickableNodes().filter { it.label() == select }
        assertEquals("Top icon and main button both say select model", 2, unselectedEntries.size)
        assertTrue(unselectedEntries.any { it.descriptions() == listOf(select) && it.texts() == null })
        assertTrue(unselectedEntries.any { it.texts() == listOf(select) && it.descriptions() == null })
        assertFalse(translate in clickableLabels())

        choose(first)
        host.await("first model") { mergedClickableNodes().any { it.descriptions() == listOf(entry(first)) } }
        val firstNode = mergedClickableNodes().single { it.descriptions() == listOf(entry(first)) }
        assertNull("Child Text must not duplicate the model name for TalkBack", firstNode.texts())

        choose(second)
        host.await("second model with the same icon") {
            mergedClickableNodes().any { it.descriptions() == listOf(entry(second)) }
        }
        val secondNode = mergedClickableNodes().single { it.descriptions() == listOf(entry(second)) }
        assertNull("Child Text must not duplicate the model name for TalkBack", secondNode.texts())
        assertFalse(mergedClickableNodes().any { it.descriptions() == listOf(entry(first)) })
    }

    @Test fun longModelNameLeavesTheTitleAndActionsWhole() {
        choose(long)
        vm.updateInputText("渡口")
        for (width in listOf(360, 320)) {
            host.mount(widthDp = width) { TranslatorPage(vm) }
            host.await("long model at $width") { mergedClickableNodes().any { it.descriptions() == listOf(entry(long)) } }
            val modelNode = mergedClickableNodes().single { it.descriptions() == listOf(entry(long)) }
            assertNull(modelNode.texts())
            for (id in listOf(R.string.translator_page_title, R.string.translator_page_translate)) {
                val whole = host.read { nodes ->
                    nodes.first { it.label() == string(id) && it.textLayout() != null }.textLayout()!!.isCut().not()
                }
                assertTrue("${string(id)} at ${width}dp", whole)
            }
        }
    }
}
