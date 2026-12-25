package me.rerere.rikkihub.ui.pages.setting

import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.data.datastore.Settings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class SettingSearchTest {
    private val pageFiles = mapOf<Screen, String>(
        Screen.SettingPreferencesTheme to "SettingPreferencesThemePage",
        Screen.SettingMessageDisplay to "SettingMessageDisplayPage",
        Screen.SettingPreferencesUI to "SettingPreferencesUIPage",
        Screen.SettingPreferencesGeneral to "SettingPreferencesGeneralPage",
        Screen.SettingPreferencesNotification to "SettingPreferencesNotificationPage",
        Screen.SettingAssistiveBall to "SettingAssistiveBallPage",
        Screen.SettingRootPrivilege to "SettingRootPrivilegePage",
        Screen.SettingPreferencesWorkspace to "SettingPreferencesWorkspacePage",
        Screen.SettingPreferencesNetwork to "SettingPreferencesNetworkPage",
        Screen.SettingLanSync to "SettingLanSyncPage",
        Screen.SettingModels to "SettingModelPage",
        Screen.SettingTranslate to "SettingTranslatePage",
        Screen.SettingCli to "SettingCliPage",
        Screen.SettingAbout to "SettingAboutPage",
        Screen.SettingPromptPolish to "SettingPromptPolishPage",
        Screen.SettingMemoryDream to "SettingMemoryDreamPage",
        Screen.SettingCompression to "SettingCompressionPage",
        Screen.SettingImageSend to "SettingImageSendPage",
        Screen.SettingTools to "SettingToolsPage",
        Screen.SettingTuiqiao to "SettingTuiqiaoPage",
        Screen.SettingZaizao to "SettingZaizaoPage",
        Screen.SettingBook to "SettingBookPage",
        Screen.SettingQubagu to "SettingQubaguPage",
        Screen.SettingWeb to "SettingWebPage",
    )

    private fun repoRoot(): File {
        var dir = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (!File(dir, "settings.gradle.kts").isFile) dir = dir.parentFile
        return dir
    }

    @Test
    fun `every toggle flips exactly its own setting`() {
        val toggles = settingSearchItems.mapNotNull { it.toggle }
        val failures = mutableListOf<String>()
        settingSearchItems.forEachIndexed { index, item ->
            val toggle = item.toggle ?: return@forEachIndexed
            for (start in listOf(false, true)) {
                val base = toggle.set(Settings(), start)
                val flipped = toggle.set(base, !start)
                if (toggle.get(flipped) != !start) failures += "#$index does not read back what it wrote"
                toggles.filter { it !== toggle }.forEachIndexed { other, t ->
                    if (t.get(flipped) != t.get(base)) failures += "#$index also changed toggle #$other"
                }
            }
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun `every item is tagged with its searchKey on its page and the page has a home entry`() {
        val homeScreens = settingBlocks.flatMap { it.entries }.map { it.screen }.toSet()
        val pageDir = File(repoRoot(), "app/src/main/java/me/rerere/rikkihub/ui/pages/setting")
        val failures = mutableListOf<String>()
        settingSearchItems.forEachIndexed { index, item ->
            if (item.screen !in homeScreens) failures += "#$index: ${item.screen} has no settings home entry"
            val file = pageFiles[item.screen]
            if (file == null) {
                failures += "#$index: no page file mapped for ${item.screen}"
                return@forEachIndexed
            }
            val source = File(pageDir, "$file.kt").readText()
            val name = stringResourceNames.getValue(item.title)
            // 去八股页的开关经本地 switchItem(title, …) 传 searchKey = title
            val tagged = "searchKey = R.string.$name" in source || "switchItem(R.string.$name," in source ||
                ("formItem(searchKey = title)" in source &&
                    Regex("""displaySlider\(\s*title = R\.string\.$name,""").containsMatchIn(source)) ||
                ("searchKey = collaborationLabel(spec.id)" in source && "-> R.string.$name" in source) ||
                ("searchKey = plan.title()" in source && "-> R.string.$name" in source)
            if (!tagged) failures += "#$index: $file has no row tagged $name"
        }
        assertEquals(emptyList<String>(), failures)
    }

    @Test
    fun `items appear once per page`() {
        val dupes = settingSearchItems.groupBy { it.screen to it.title }.filterValues { it.size > 1 }.keys
        assertTrue("duplicates: $dupes", dupes.isEmpty())
    }

    private fun c(title: String, path: String) = SettingSearchCandidate(title, path, Screen.SettingWeb)

    @Test
    fun `title prefix ranks first, then title contains, then path only`() {
        val candidates = listOf(
            c("显示模型名称", "界面"),
            c("界面", "外观与交互"),
            c("代码块自动换行", "界面"),
            c("自定义界面字体", "界面"),
        )
        assertEquals(
            listOf("界面", "自定义界面字体", "显示模型名称", "代码块自动换行"),
            matchSettingSearch(candidates, "界面").map { it.title },
        )
    }

    private val stringResourceNames: Map<Int, String> by lazy {
        R.string::class.java.fields
            .filter { it.type == Int::class.javaPrimitiveType }
            .associate { it.getInt(null) to it.name }
    }

    private fun loadStrings(resDir: String): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File(repoRoot(), "app/src/main/res/$resDir/strings.xml"))
        val nodes = doc.getElementsByTagName("string")
        return (0 until nodes.length).associate { i ->
            val element = nodes.item(i) as Element
            element.getAttribute("name") to unescapeXmlString(element.textContent)
        }
    }

    private fun unescapeXmlString(text: String): String = text.trim()
        .let { if (it.length > 1 && it.startsWith('"') && it.endsWith('"')) it.drop(1).dropLast(1) else it }
        .replace("\\'", "'")
        .replace("\\\"", "\"")
        .replace("\\n", " ")
        .replace("\\@", "@")
        .replace("\\?", "?")

    private fun stringLookup(resDir: String): (Int) -> String {
        val english = loadStrings("values")
        val local = if (resDir == "values") english else loadStrings(resDir)
        return { id ->
            val name = stringResourceNames.getValue(id)
            local[name] ?: english.getValue(name)
        }
    }

    @Test
    fun `every word must match somewhere, case-insensitive, blank finds nothing`() {
        val candidates = listOf(c("Send on Enter", "General"), c("Auto scroll", "General"), c("Proxy", "Network"))
        assertEquals(listOf("Send on Enter"), matchSettingSearch(candidates, "general  ENTER").map { it.title })
        assertEquals(emptyList<String>(), matchSettingSearch(candidates, "   ").map { it.title })
        assertEquals(emptyList<String>(), matchSettingSearch(candidates, "proxy general").map { it.title })
    }

    @Test
    fun `production search candidates match codex and codex oauth in English and Chinese while keeping agy api key and catalog entries`() {
        val cliScreen = Screen.SettingProviderDetail(ProviderSetting.AntigravityCli.ID.toString())
        for (resDir in listOf("values", "values-zh")) {
            val lookup = stringLookup(resDir)
            val candidates = settingSearchCandidates(lookup)
            val providersTitle = lookup(R.string.setting_page_providers)

            for (query in listOf("Codex", "codex", "Codex OAuth", "oauth codex")) {
                val results = matchSettingSearch(candidates, query)
                assertTrue("$resDir/$query should hit Codex provider entry", results.isNotEmpty())
                val first = results.first()
                assertEquals("$resDir/$query screen", Screen.SettingProvider, first.screen)
                assertEquals("$resDir/$query searchKey", R.string.codex_provider, first.searchKey)
                assertEquals("$resDir/$query path", providersTitle, first.path)
            }

            val agyResults = matchSettingSearch(candidates, "AGY")
            assertTrue(
                "$resDir/AGY should hit Antigravity CLI detail",
                agyResults.any { it.screen == cliScreen && it.searchKey == null },
            )
            assertEquals("$resDir/AGY first screen", cliScreen, agyResults.first().screen)

            val apiKeyResults = matchSettingSearch(candidates, "API Key")
            assertTrue(
                "$resDir/API Key should hit SettingProvider without searchKey",
                apiKeyResults.any { it.screen == Screen.SettingProvider && it.searchKey == null },
            )
            assertEquals("$resDir/API Key first screen", Screen.SettingProvider, apiKeyResults.first().screen)
            assertNull("$resDir/API Key first searchKey", apiKeyResults.first().searchKey)

            val catalogQueries = if (resDir == "values-zh") listOf("参考模型目录", "pricing") else listOf("pricing")
            for (query in catalogQueries) {
                val catalogResults = matchSettingSearch(candidates, query)
                assertTrue(
                    "$resDir/$query should hit reference model catalog",
                    catalogResults.any {
                        it.screen == Screen.SettingModels &&
                            it.searchKey == R.string.setting_provider_page_catalog
                    },
                )
                assertEquals("$resDir/$query first screen", Screen.SettingModels, catalogResults.first().screen)
                assertEquals(
                    "$resDir/$query first searchKey",
                    R.string.setting_provider_page_catalog,
                    catalogResults.first().searchKey,
                )
            }
        }
    }
}
