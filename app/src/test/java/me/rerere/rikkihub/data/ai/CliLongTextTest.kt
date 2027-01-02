package me.rerere.rikkihub.data.ai

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoConfig
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoEvent
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoHandler
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoPreparer
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoRequest
import me.rerere.rikkihub.data.ai.tuiqiao.TuiqiaoRole
import me.rerere.rikkihub.data.datastore.Settings
import okhttp3.OkHttpClient
import java.util.Locale
import me.rerere.ai.ui.UIMessage
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CliLongTextTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun fencedCodeTablesUnicodeAndRepeatedParagraphsRoundTrip() {
        for (fence in listOf("```", "~~~")) {
            val input = "第1章\n\n  段落👩\n\n  段落👩\n$fence" + "kt\n" +
                "    val x = \"汉字👒\"\n".repeat(50) + "$fence\n" +
                "| A | B |\n".repeat(200) + "👒".repeat(300) + "\n{{name}} [a](https://example.com/a)"
            val pieces = CliSegments(input)
            val ends = pieces.ends { it.input.encodeToByteArray().size <= 140 }
            val parts = ends.mapIndexed { index, end -> pieces.segment(index + 1, ends.getOrNull(index - 1) ?: 0, end) }
            assertTrue(parts.any { it.prefix.isNotEmpty() && it.suffix.isNotEmpty() })
            assertTrue(parts.all { it.input.encodeToByteArray().size <= 140 && !it.original.first().isLowSurrogate() })
            assertTrue(parts.any { "{{name}}" in it.original })
            assertTrue(parts.any { "https://example.com/a" in it.original })
            assertEquals(input, parts.joinToString("") { it.restore(it.input) })
        }
    }

    @Test fun failureResumesOnlyCommittedSegmentsAfterRestartAndExpires() = runTest {
        val input = "第一段。👒\n\n".repeat(12_000)
        val events = mutableListOf<LongTextProgress>()
        var calls = 0
        var fail = true
        val folder = temp.newFolder()
        suspend fun run(signature: String) = CliLongText(LongTextTask("id", "id", onProgress = { events += it }),
            LongTextCache(folder), "host-generation", 10_000) { messages, _, preview ->
            calls++
            if (fail && calls == 2) {
                preview("残段")
                error("额度不足")
            }
            messages.single().toText()
        }.run(input, signature, "翻译", forceSplit = true, prompt = { p, _ -> listOf(UIMessage.user(p.input)) })
        assertEquals("额度不足", runCatching { run("zh") }.exceptionOrNull()?.message)
        assertEquals(2, events.last().failedSegment)
        assertTrue(events.last().completedText.isNotBlank())
        assertFalse(events.last().completedText.contains("残段"))
        fail = false
        events.clear()
        assertEquals(input, run("zh"))
        assertEquals(2, events.first().current)
        events.clear()
        assertEquals(input, run("fr"))
        assertEquals(1, events.first().current)
        LongTextCache(folder).sweep(System.currentTimeMillis() + 86_401_000)
        assertTrue(folder.listFiles()!!.isEmpty())
    }

    @Test fun objectiveBackgroundNeverReadsDisabledAfterAndIgnoresRequirements() = runTest {
        val cache = LongTextCache(temp.newFolder())
        var calls = 0
        suspend fun ask(task: String, revision: String, includeAfter: Boolean): String {
            val runner = CliLongText(LongTextTask(task), cache, revision, 1000) { messages, _, _ ->
                calls++
                if (!includeAfter) assertFalse(messages.last().toText().contains("SPOILER"))
                "摘要"
            }
            return runner.background("前".repeat(50_000), "正文", "SPOILER".repeat(500), includeAfter).first
        }
        val first = ask("语气温柔", "v1", false)
        val count = calls
        assertEquals(1, count)
        assertEquals(first, ask("换一版", "v1", false))
        assertEquals(count, calls)
        ask("换一版", "v2", false)
        assertTrue(calls > count)
        ask("换一版", "v2", true)
        assertTrue(calls > count * 2)
    }

    @Test fun explicitTruncationRetriesSmallerAndNeverCommitsPartialResults() = runTest {
        val input = "同一句。\n".repeat(10)
        val sent = mutableListOf<String>()
        val runner = CliLongText(LongTextTask(), null, "v", 1000) { messages, _, _ ->
            sent += messages.last().toText()
            if (sent.size == 1) throw CliTruncated()
            sent.last()
        }
        assertEquals(input, runner.run(input, "cfg", "改写", prompt = { p, _ -> listOf(UIMessage.user(p.input)) }))
        assertTrue(sent[1].length < sent.first().length)
        assertEquals(input, sent.drop(1).joinToString(""))
        val part = CliSegment(1, 0, input.length, input)
        for (loose in listOf("<plan>未结束", "{\"text\":\"", "以下是译文：正文", "```\n未闭合")) {
            assertEquals(loose + "\n", part.restore(loose))
        }
        assertTrue(runCatching { part.restore("  ") }.isFailure)
    }

    @Test fun translationUsesOneRequestWhenItFitsAndCarriesTermsAfterSplitting() = runBlocking {
        val model = testChatModel()
        val provider = ScriptedProvider(ArrayDeque(listOf(
            textStepScript("译文", finishReason = "end_turn"),
            textStepScript("半截", finishReason = "max_tokens"),
            textStepScript("<translation-1>第一段</translation-1><terms>Ada=艾达</terms>", finishReason = "end_turn"),
            textStepScript("<translation-2>第二段</translation-2>", finishReason = "end_turn"),
        )))
        val manager = ProviderManager(OkHttpClient(), temp.newFolder()).apply {
            registerProvider("antigravity_cli", provider)
        }
        val settings = Settings(providers = listOf(ProviderSetting.AntigravityCli(models = listOf(model))),
            translateModeId = model.id, translateCliEffort = "high", translatePrompt = "翻译为 {target_lang}\n{source_text}")
        val handler = TranslationHandler(manager)
        assertEquals("译文", handler.translateText(settings, "test", Locale.CHINESE).toList().last())
        val events = mutableListOf<LongTextProgress>()
        val result = handler.translateText(settings, "词".repeat(38_000), Locale.CHINESE,
            task = LongTextTask(onProgress = { events += it })).toList()
        assertEquals("第一段第二段", result.last())
        assertEquals(4, provider.streamAttempts.size)
        assertTrue(provider.streamParams.all { it.cliEffort == "high" })
        assertTrue(provider.streamMessages.last().first().toText().contains("Ada=艾达"))
        assertTrue(events.any { it.current == 2 && it.completedText == "第一段" })
    }

    @Test fun cliLongTextResetsAttemptOnStreamResetAndShrinksOnOutputTruncatedException() = runBlocking {
        val model = testChatModel()
        val provider = ScriptedProvider(ArrayDeque(listOf(
            ScriptedAttempt(listOf(
                me.rerere.ai.ui.StreamChunk.TextStart("1"),
                me.rerere.ai.ui.StreamChunk.TextDelta("1", "HALF_DROP_1"),
                me.rerere.ai.ui.StreamChunk.Reset,
                me.rerere.ai.ui.StreamChunk.TextStart("2"),
                me.rerere.ai.ui.StreamChunk.TextDelta("2", "CLEAN_RETRY_OK"),
                me.rerere.ai.ui.StreamChunk.TextEnd("2"),
                me.rerere.ai.ui.StreamChunk.Finish("end_turn"),
            )),
            ScriptedAttempt(
                chunks = listOf(
                    me.rerere.ai.ui.StreamChunk.TextStart("1"),
                    me.rerere.ai.ui.StreamChunk.TextDelta("1", "TRUNCATED_HALF"),
                    me.rerere.ai.ui.StreamChunk.Reset,
                ),
                errorAfter = me.rerere.rikkihub.data.cli.CliOutputTruncatedException(),
            ),
            textStepScript("<translation-1>前半</translation-1>", finishReason = "end_turn"),
            textStepScript("<translation-2>后半</translation-2>", finishReason = "end_turn"),
        )))
        val manager = ProviderManager(OkHttpClient(), temp.newFolder()).apply {
            registerProvider("antigravity_cli", provider)
        }
        val settings = Settings(providers = listOf(ProviderSetting.AntigravityCli(models = listOf(model))),
            translateModeId = model.id, translatePrompt = "翻译为 {target_lang}\n{source_text}")
        val handler = TranslationHandler(manager)
        assertEquals("CLEAN_RETRY_OK", handler.translateText(settings, "hello", Locale.CHINESE).toList().last())
        assertEquals("前半\n后半", handler.translateText(settings, "第一句。\n第二句。", Locale.CHINESE).toList().last())

        val alwaysTruncated = ScriptedProvider(ArrayDeque(listOf(
            ScriptedAttempt(
                chunks = listOf(me.rerere.ai.ui.StreamChunk.TextDelta("1", "TRUNCATED_1"), me.rerere.ai.ui.StreamChunk.Reset),
                errorAfter = me.rerere.rikkihub.data.cli.CliOutputTruncatedException(),
            ),
            ScriptedAttempt(
                chunks = listOf(me.rerere.ai.ui.StreamChunk.TextDelta("1", "TRUNCATED_2"), me.rerere.ai.ui.StreamChunk.Reset),
                errorAfter = me.rerere.rikkihub.data.cli.CliOutputTruncatedException(),
            ),
        )))
        val failManager = ProviderManager(OkHttpClient(), temp.newFolder()).apply {
            registerProvider("antigravity_cli", alwaysTruncated)
        }
        val err = runCatching {
            TranslationHandler(failManager).translateText(settings, "第一句。\n第二句。", Locale.CHINESE).toList()
        }.exceptionOrNull()
        assertTrue("Expected CliTruncated, got $err", err is CliTruncated)

        val safetyProvider = ScriptedProvider(ArrayDeque(listOf(
            ScriptedAttempt(
                chunks = listOf(me.rerere.ai.ui.StreamChunk.TextDelta("1", "PARTIAL_BEFORE_SAFETY")),
                errorAfter = me.rerere.rikkihub.data.cli.CliContentSafetyException(),
            ),
            textStepScript("MUST_NOT_RETRY_SMALLER", finishReason = "end_turn"),
        )))
        val safetyManager = ProviderManager(OkHttpClient(), temp.newFolder()).apply {
            registerProvider("antigravity_cli", safetyProvider)
        }
        val safetyErr = runCatching {
            TranslationHandler(safetyManager).translateText(settings, "第一句。\n第二句。", Locale.CHINESE).toList()
        }.exceptionOrNull()
        assertTrue("Content safety must propagate without shrinking/retrying, got $safetyErr",
            safetyErr is me.rerere.rikkihub.data.cli.CliContentSafetyException)
        assertEquals("Safety failure must not trigger smaller segment retry", 1, safetyProvider.streamAttempts.size)
    }

    @Test fun mixedSlotsSendLongSelectionsToEveryModel() = runBlocking {
        val local = testChatModel()
        val remote = testChatModel().copy(modelId = "remote")
        val role = TuiqiaoRole(name = "旁白", prompt = "角色提示", modelId = remote.id)
        val config = TuiqiaoConfig(candidateCount = 2, defaultModelId = local.id, roles = listOf(role))
        val setting = Settings(providers = listOf(ProviderSetting.AntigravityCli(models = listOf(local)),
            testProviderSetting(remote)), tuiqiao = config)
        val provider = ScriptedProvider(ArrayDeque(listOf(
            textStepScript("""{"text":"第一稿。","tone":"明快"}""", finishReason = "end_turn"),
            textStepScript("""{"text":"第二稿。"}""", finishReason = "end_turn"),
        )))
        val api = ScriptedProvider(ArrayDeque(listOf(textStepScript("""{"text":"旁白稿。"}""", finishReason = "stop"))))
        val handler = TuiqiaoHandler(ProviderManager(OkHttpClient(), temp.newFolder()).apply {
            registerProvider("antigravity_cli", provider)
            registerProvider("openai", api)
        })
        val prepared = TuiqiaoPreparer.prepare(setting, TuiqiaoRequest("a.txt", "长。".repeat(2000), 0, 4000))
        val output = handler.events(setting, prepared).toList()
        assertTrue(output.none { it is TuiqiaoEvent.SlotFailed })
        assertEquals(setOf("第一稿。", "旁白稿。"), output.filterIsInstance<TuiqiaoEvent.Candidate>().map { it.candidate.text }.toSet())
        assertTrue(api.streamMessages.single().single().toText().contains("长。".repeat(2000)))
        val retry = handler.events(setting, prepared.only(role.id.toString())!!.copy(modelId = local.id, cliEffort = "high")).toList()
        assertEquals("第二稿。", (retry.single() as TuiqiaoEvent.Candidate).candidate.text)
        assertEquals("high", provider.streamParams.last().cliEffort)
        assertTrue(provider.streamMessages.last().single().toText().contains("角色提示"))
    }

    @Test fun planAndTermsShareOnePrivateSnapshotAndAreDiscardedTogether() = runTest {
        val folder = temp.newFolder()
        val first = LongTextTask("A", owner = "browser-one")
        val cache = LongTextCache(folder)
        cache.write(first, "plan", LongTextCache.Snapshot("new", listOf(2), listOf("构思"), "构思"))
        cache.write(first, "text", LongTextCache.Snapshot("new", listOf(12, 24), listOf("第一段"), "翻译", listOf("Ada=艾达")))
        assertEquals(1, folder.listFiles()!!.size)
        val restart = LongTextCache(folder)
        val resume = first.copy(resumeFromTaskId = first.taskId)
        assertEquals("Ada=艾达", restart.read(resume, "text", "new")!!.notes.single())
        assertEquals("构思", restart.read(resume, "plan", "new")!!.completed.single())
        assertNull(restart.read(resume, "text", "different"))
        assertNull(restart.read(resume.copy(owner = "browser-two"), "text", "new"))
        assertTrue(restart.pending("browser-two").isEmpty())
        assertEquals(1, restart.pending("browser-one").single().completed)
        restart.discard(first.taskId, first.owner)
        assertTrue(folder.listFiles()!!.isEmpty())
    }

    @Test fun translatedLayoutRetainsBlankLinesIndentationAndCrLf() {
        val original = "  第一段\r\n\r\n\t第二段  \r\n"
        val part = CliSegment(1, 0, original.length, original)
        assertEquals("  First\r\n\r\n\tSecond  \r\n", part.restore("First\nSecond"))
        assertEquals("  only one  \r\n", part.restore("only one"))
    }
}
