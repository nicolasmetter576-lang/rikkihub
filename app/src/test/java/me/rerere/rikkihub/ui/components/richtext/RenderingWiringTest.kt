package me.rerere.rikkihub.ui.components.richtext

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import java.io.File
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.ModelSnapshot
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.cli.displayModelOrNull
import me.rerere.rikkihub.ui.components.message.isReasoningStepLoading
import me.rerere.rikkihub.ui.components.message.resolveReasoningDuration
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** source guards only. Device selection, alpha composition and typography remain unverified. */
class RenderingWiringTest {
    private fun source(relative: String): String {
        val base = File("src/main/java/me/rerere/rikkihub/ui/components")
            .takeIf { it.isDirectory } ?: File("app/src/main/java/me/rerere/rikkihub/ui/components")
        return File(base, relative).readText()
    }

    private fun appSource(relative: String): String {
        val base = File("src/main/java/me/rerere/rikkihub")
            .takeIf { it.isDirectory } ?: File("app/src/main/java/me/rerere/rikkihub")
        return File(base, relative).readText()
    }

    @Test fun `thought nodes use per step segments not a second card fill or Clear layer`() {
        val chain = source("ui/ChainOfThought.kt")
        assertTrue(chain.contains("chainOfThoughtHeaderSegments(size.height, 10.dp.toPx(), isFirst, isLast)"))
        assertTrue(chain.contains("val isFirst = index == 0"))
        assertTrue(chain.contains("val isLast = index == items.lastIndex"))
        assertTrue(chain.contains("ChainOfThoughtStyle.CARD -> stepList(visibleSteps)"))
        assertTrue(chain.contains("if (!isLast)"))
        assertFalse(chain.contains("LocalCardColor"))
        assertFalse(chain.contains("BlendMode.Clear"))
        assertFalse(chain.contains("CompositingStrategy.Offscreen"))
    }

    @Test fun `controlled content and adaptive collapse retain fork contracts`() {
        val chain = source("ui/ChainOfThought.kt")
        assertTrue(chain.contains("fillMaxWidth = style == ChainOfThoughtStyle.TEXT || expanded || !collapsedAdaptiveWidth"))
        assertTrue(chain.contains("val shouldFillMaxWidth = !collapsedAdaptiveWidth || contentVisible"))
        assertTrue(chain.contains("items.fastForEachIndexed"))
        assertTrue(chain.contains("ChainOfThoughtStyle.CARD -> stepList(visibleSteps)"))
        assertTrue(chain.contains("contentVisible = expanded"))
        assertTrue(chain.contains("if (contentVisible && hasContent)"))
        assertTrue(chain.contains("onExpandedChange(!expanded)"))
        val chat = source("message/ChatMessage.kt")
        assertTrue(chat.contains("ThinkingStep.ServerToolStep"))
        assertTrue(chat.contains("collapsedAdaptiveWidth = isReasoningOnlyBlock"))
    }

    @Test fun `inline code disables ligatures in both Text and SpanStyle paths`() {
        val markdown = source("richtext/Markdown.kt")
        val flags = "fontFeatureSettings = \"'calt' 0, 'liga' 0, 'clig' 0\""
        assertEquals(2, Regex(Regex.escape(flags)).findAll(markdown).count())
        assertTrue(markdown.substringAfter("MarkdownElementTypes.CODE_SPAN ->")
            .substringBefore("MarkdownElementTypes.CODE_BLOCK ->").contains(flags))
        assertTrue(markdown.substringAfter("node.type == MarkdownElementTypes.CODE_SPAN ->")
            .substringBefore("node.type == GFMElementTypes.INLINE_MATH ->").contains(flags))
    }

    @Test fun `wrapped and default line numbers disable selection without disabling code`() {
        val highlight = source("richtext/HighlightCodeBlock.kt")
        assertTrue(highlight.contains("private fun AsyncCodeHighlightText("))
        val wrapped = highlight.substringAfter("private fun CodeBlockWithLineNumbersWrapped(")
            .substringBefore("private fun CodeBlockDefault(")
        val default = highlight.substringAfter("private fun CodeBlockDefault(").substringBefore("private fun CodeBlockHeader(")
        assertTrue(wrapped.contains("DisableSelection {"))
        assertTrue(default.contains("DisableSelection {"))
        assertTrue(wrapped.contains("SelectionContainer {"))
        assertTrue(default.contains("SelectionContainer {\n            AsyncCodeHighlightText("))
        assertEquals(2, Regex("DisableSelection \\{").findAll(highlight).count())
    }

    @Test fun `idle avatar skips infinite transition and rotating avatar avoids circle double clip`() {
        val avatarHook = appSource("ui/hooks/AvatarShape.kt")
        val rotationBody = avatarHook.substringAfter("fun rememberAvatarRotation(")
            .substringBefore("fun Modifier.avatarOutlineClip(")
        assertTrue(rotationBody.indexOf("if (!loading) return null") < rotationBody.indexOf("rememberInfiniteTransition"))
        assertTrue(avatarHook.contains("rotatedAndroidPath.set(baseAndroidPath)"))
        assertTrue(avatarHook.contains("rotatedAndroidPath.transform(matrix)"))

        val uiAvatar = source("ui/UIAvatar.kt")
        val uiAvatarBody = uiAvatar.substringAfter("fun UIAvatar(")
            .substringBefore("private fun ProceduralAvatar(")
        assertTrue(uiAvatarBody.contains("val rotationState = rememberAvatarRotation(loading)"))
        assertTrue(uiAvatarBody.contains("val surfaceShape = if (rotationState == null) CircleShape else RectangleShape"))
        val surfaceModifierBlock = uiAvatarBody.substringAfter("val surfaceModifier = if (rotationState == null) {")
            .substringBefore("val interactive =")
        assertFalse(surfaceModifierBlock.substringBefore("} else {").contains("avatarOutlineClip"))
        assertTrue(surfaceModifierBlock.substringAfter("} else {").contains("Modifier.fillMaxSize().avatarOutlineClip(rotationState)"))
        val surfaceBranches = uiAvatarBody.substringAfter("if (interactive) {")
            .substringBefore("// Show edit icon")
        val interactiveBranch = surfaceBranches.substringBefore("} else {")
        val staticBranch = surfaceBranches.substringAfter("} else {")
        assertTrue(interactiveBranch.contains("Surface(") && interactiveBranch.contains("shape = surfaceShape") && interactiveBranch.contains("modifier = surfaceModifier"))
        assertTrue(staticBranch.contains("Surface(") && staticBranch.contains("shape = surfaceShape") && staticBranch.contains("modifier = surfaceModifier"))
    }

    @Test fun `reasoning and server tool steps gate on parent loading and preserve exact finished duration`() {
        val chat = source("message/ChatMessage.kt")
        assertTrue(chat.contains("parentLoading = loading"))
        assertTrue(
            chat.substringAfter("is ThinkingStep.ServerToolStep ->")
                .substringBefore("is MessagePartBlock.ChartBlock ->")
                .contains("loading = loading")
        )
        val userBranch = chat.substringAfter("if (role == MessageRole.USER) {")
            .substringBefore("val assistantStreaming = loading && role == MessageRole.ASSISTANT")
        assertFalse(userBranch.contains("isStreaming ="))

        val reasoningSrc = source("message/ChatMessageReasoning.kt")
        assertTrue(reasoningSrc.contains("LaunchedEffect(loading, reasoning.finishedAt)"))
        assertTrue(reasoningSrc.contains("!scrollState.isScrollInProgress"))

        val created = Instant.fromEpochMilliseconds(1_700_000_000_000L)
        val interrupted = UIMessagePart.Reasoning(reasoning = "aborted", createdAt = created, finishedAt = null)
        val later = created + 9_999.seconds
        assertFalse(isReasoningStepLoading(interrupted, parentLoading = false))
        assertEquals(Duration.ZERO, resolveReasoningDuration(interrupted, loading = false, now = later))
        assertTrue(isReasoningStepLoading(interrupted, parentLoading = true))
        assertEquals(9_999.seconds, resolveReasoningDuration(interrupted, loading = true, now = later))

        val shortFinished = UIMessagePart.Reasoning(
            reasoning = "quick",
            createdAt = created,
            finishedAt = created + 65.milliseconds,
        )
        assertFalse(isReasoningStepLoading(shortFinished, parentLoading = true))
        assertEquals(65.milliseconds, resolveReasoningDuration(shortFinished, loading = false, now = later))
    }

    @Test fun `aurora background caches shaders with zero-size guard and drawer guards empty paging save`() {
        val aurora = appSource("ui/pages/chat/MeshGradientBackground.kt")
        assertTrue(aurora.contains("if (size.width <= 0f || size.height <= 0f) return@onDrawBehind"))
        assertTrue(aurora.contains("drawWithCache"))
        assertTrue(aurora.contains("shader.setLocalMatrix(matrix)"))

        val drawer = appSource("ui/pages/chat/ChatDrawer.kt")
        assertTrue(drawer.contains("if (!contentVisible) return"))
        assertTrue(drawer.contains("if (itemCount > 0)"))
        val drawerHost = appSource("ui/pages/chat/ChatWorkspaceFilesDrawer.kt")
        assertTrue(drawerHost.contains("ConversationDrawerMaxWidth = 300.dp"))
        assertTrue(drawerHost.contains("displayedOffset.floatValue > closedOffsetPx + 0.5f"))
    }

    @Test fun `displayModelOrNull map overload matches provider list resolution`() {
        val liveModel = Model(modelId = "gpt-5", displayName = "GPT-5")
        val providers = listOf(ProviderSetting.OpenAI(models = listOf(liveModel)))
        val modelsById = mapOf(liveModel.id to liveModel)

        val hitMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = emptyList(),
            modelId = liveModel.id,
            modelSnapshot = ModelSnapshot("gpt-5", "Old Label"),
        )
        assertEquals(liveModel, hitMsg.displayModelOrNull(modelsById))
        assertEquals(hitMsg.displayModelOrNull(providers), hitMsg.displayModelOrNull(modelsById))

        val deletedModelId = Uuid.random()
        val snapshotFallbackMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = emptyList(),
            modelId = deletedModelId,
            modelSnapshot = ModelSnapshot("deleted-m", "Deleted Model"),
        )
        assertEquals(
            snapshotFallbackMsg.displayModelOrNull(providers),
            snapshotFallbackMsg.displayModelOrNull(modelsById),
        )

        val cliMsg = UIMessage(
            role = MessageRole.ASSISTANT,
            parts = emptyList(),
            modelId = null,
            modelSnapshot = ModelSnapshot("claude-code", "Claude Code"),
        )
        val resolvedCli = cliMsg.displayModelOrNull(modelsById)
        assertEquals(Uuid.NIL, resolvedCli?.id)
        assertEquals(cliMsg.displayModelOrNull(providers), resolvedCli)

        val plainUserMsg = UIMessage.user("hello")
        assertNull(plainUserMsg.displayModelOrNull(modelsById))
    }

    @Test fun `code line splitting preserves multiline spans and normalizes crlf`() {
        assertEquals("a\nb\nc\n", normalizeCodeBlockLineEndings("a\r\nb\rc\r\n"))

        val commentColor = Color(0xFF5C6370)
        val full = buildAnnotatedString {
            withStyle(SpanStyle(color = commentColor)) {
                append("/* first\nsecond */")
            }
            append("\nval x = 1\n")
        }
        val lines = splitHighlightedLines(full)
        assertEquals(listOf("/* first", "second */", "val x = 1", ""), lines.map { it.text })
        assertEquals(commentColor, lines[0].spanStyles.single().item.color)
        assertEquals(commentColor, lines[1].spanStyles.single().item.color)
        assertTrue(lines[2].spanStyles.isEmpty())
    }

    @Test fun `mermaid downsampling, webview lifecycle, export recycle and trim memory hooks are wired`() {
        assertEquals(4, computeMermaidSampleSize(2560, 1800, maxDimensionPx = 1080))
        assertEquals(2, computeMermaidSampleSize(2160, 1080, maxDimensionPx = 1080))
        assertEquals(1, computeMermaidSampleSize(1080, 720, maxDimensionPx = 1080))
        assertEquals(1, computeMermaidSampleSize(0, 0, maxDimensionPx = 1080))

        val mermaid = source("richtext/Mermaid.kt")
        assertTrue(mermaid.contains("fun onPreviewReady(base64Png: String, svgWidth: Float, svgHeight: Float)"))
        assertTrue(mermaid.contains("fun onPreviewFailed()"))
        assertTrue(mermaid.contains("heightIn(min = 80.dp, max = 240.dp)"))
        assertTrue(mermaid.contains("bitmap.recycle()"))
        assertFalse(mermaid.contains("pauseTimers"))

        val app = appSource("RikkihubApp.kt")
        assertTrue(app.contains("SettledMarkdownAstCache.clear()"))
        assertTrue(app.contains("CodeHighlightCache.clear()"))
        assertTrue(app.contains("MermaidSnapshotCache.clear()"))
    }
}
