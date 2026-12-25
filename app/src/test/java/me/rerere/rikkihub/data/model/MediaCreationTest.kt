package me.rerere.rikkihub.data.model

import me.rerere.mediagen.model.ImageRole
import me.rerere.mediagen.model.MediaGenerationInput
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.mediagen.provider.capabilities
import me.rerere.rikkihub.data.model.MediaCreationParams.Image26
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.uuid.Uuid

class MediaCreationTest {
    private val openAIImage = MediaGenerationProviderSetting.OpenAI().capabilities(MediaKind.IMAGE)!!
    private val image26 = MediaGenerationProviderSetting.OpenAI().capabilities(MediaKind.IMAGE, "gpt-image-2.6-flare")!!
    private val volcengineImage = MediaGenerationProviderSetting.Volcengine().capabilities(MediaKind.IMAGE)!!
    private val volcengineVideo = MediaGenerationProviderSetting.Volcengine().capabilities(MediaKind.VIDEO)!!
    private val miniMaxVideo = MediaGenerationProviderSetting.MiniMax().capabilities(MediaKind.VIDEO)!!

    private fun image(path: String, role: ImageRole = ImageRole.REFERENCE) =
        MediaCreationAsset(path = path, type = MediaCreationAssetType.IMAGE, role = role)

    private fun video(path: String) = MediaCreationAsset(path = path, type = MediaCreationAssetType.VIDEO)

    private fun mask(source: String, path: String = "mask.png") =
        image(path, ImageRole.MASK).copy(sourcePath = source, isolateMask = true)

    @Test
    fun `params keep only what the adapter supports`() {
        val params = MediaCreationParams(
            count = 2,
            resolution = "1536x1024",
            aspectRatio = "16:9",
            durationSeconds = 5,
            generateAudio = true,
            watermark = false,
            seed = 7,
            promptEnhancement = true,
        )

        assertEquals(MediaCreationParams(count = 2, resolution = "1536x1024"), params.supportedBy(openAIImage))
        assertEquals(
            MediaCreationParams(
                resolution = "1536x1024",
                aspectRatio = "16:9",
                durationSeconds = 5,
                generateAudio = true,
                watermark = false,
                seed = 7,
            ),
            params.supportedBy(volcengineVideo),
        )
    }

    @Test
    fun `blank text params fall back to the default`() {
        val params = MediaCreationParams(resolution = "  ", aspectRatio = "")

        assertEquals(MediaCreationParams(), params.supportedBy(volcengineVideo))
    }

    @Test
    fun `image models turn frames into references and drop videos`() {
        val assets = listOf(
            image("first.png", ImageRole.FIRST_FRAME),
            video("clip.mp4"),
            image("ref.png"),
        )

        assertEquals(listOf(image("first.png"), image("ref.png")), assets.supportedBy(volcengineImage))
    }

    @Test
    fun `video models keep one first frame and one last frame`() {
        val assets = listOf(
            image("first-old.png", ImageRole.FIRST_FRAME),
            image("ref-1.png"),
            image("last.png", ImageRole.LAST_FRAME),
            image("first-new.png", ImageRole.FIRST_FRAME),
            image("ref-2.png"),
            video("clip.mp4"),
        )

        assertEquals(
            listOf(
                image("ref-1.png"),
                image("last.png", ImageRole.LAST_FRAME),
                image("first-new.png", ImageRole.FIRST_FRAME),
                image("ref-2.png"),
                video("clip.mp4"),
            ),
            assets.supportedBy(volcengineVideo),
        )
    }

    @Test
    fun `each asset maps to what will be sent`() {
        val assets = listOf(
            image("first.png", ImageRole.FIRST_FRAME),
            mask("ref.png"),
            video("clip.mp4"),
            image("ref.png"),
        )

        assertEquals(listOf(image("first.png"), null, null, image("ref.png")), assets.adaptTo(openAIImage))
        assertEquals(listOf(image("first.png"), mask("ref.png"), null, image("ref.png")), assets.adaptTo(image26))
        assertEquals(listOf(assets[0], null, assets[2], assets[3]), assets.adaptTo(volcengineVideo))
    }

    @Test
    fun `mask and markup share one slot and the later one is used`() {
        val markup = image("markup.png", ImageRole.MARKUP).copy(sourcePath = "ref.png")
        val assets = listOf(image("ref.png"), mask("ref.png"), markup)

        assertEquals(listOf(image("ref.png"), null, markup), assets.adaptTo(image26))
    }

    @Test
    fun `an edit layer keeps its place between references`() {
        val assets = listOf(image("ref.png"), mask("ref.png"), image("other.png"))

        assertEquals(assets, assets.adaptTo(image26))
    }

    @Test
    fun `only the first sixteen references take part and slots do not count`() {
        val references = List(17) { image("ref-$it.png") }
        val layered = references + mask("ref-0.png")

        assertEquals(references.take(16) + null + mask("ref-0.png"), layered.adaptTo(image26))
        // 前面移掉一份，后面的补上
        assertEquals(layered.drop(1), layered.drop(1).adaptTo(image26))

        val frames = listOf(image("first.png", ImageRole.FIRST_FRAME), image("last.png", ImageRole.LAST_FRAME))
        assertEquals(frames + references.take(16) + null, (frames + references).adaptTo(volcengineVideo))
    }

    @Test
    fun `frames sent as references use up the limit`() {
        val frames = listOf(image("first.png", ImageRole.FIRST_FRAME), image("last.png", ImageRole.LAST_FRAME))
        val references = List(16) { image("ref-$it.png") }

        assertEquals(
            listOf(image("first.png"), image("last.png")) + references.take(14) + listOf(null, null),
            (frames + references).adaptTo(openAIImage),
        )
    }

    @Test
    fun `unusable assets do not take up the limit`() {
        val references = List(16) { image("ref-$it.png") }

        assertEquals(references, (listOf(video("clip.mp4")) + references).supportedBy(openAIImage))
    }

    @Test
    fun `new assets replace the same slot and leave the rest alone`() {
        val markup = image("markup.png", ImageRole.MARKUP)
        val draft = MediaCreationDraft().withAssets(
            listOf(
                image("first-old.png", ImageRole.FIRST_FRAME),
                mask("ref.png"),
                video("clip.mp4"),
                image("ref.png"),
                image("ref.png"),
                image("first-new.png", ImageRole.FIRST_FRAME),
                markup,
            )
        )

        assertEquals(
            listOf(video("clip.mp4"), image("ref.png"), image("first-new.png", ImageRole.FIRST_FRAME), markup),
            draft.assets,
        )
        val many = List(20) { image("ref-$it.png") }
        assertEquals(many, MediaCreationDraft().withAssets(many).assets)
    }

    // ---- 换模型 ----

    private val flare = Uuid.random()
    private val sunburst = Uuid.random()
    private val plain = Uuid.random()
    private val clip = Uuid.random()
    private val highQuality = MediaCreationParams(resolution = "1536x1024", image26 = Image26(quality = "high"))

    @Test
    fun `switching away and back restores assets and params`() {
        val draft = MediaCreationDraft(
            modelId = flare,
            assets = listOf(image("ref.png"), mask("ref.png"), image("last.png", ImageRole.LAST_FRAME)),
            params = highQuality,
        )

        val away = draft.withModel(clip, volcengineVideo, image26, sameShape = false)
        assertEquals(draft.assets, away.assets)
        assertEquals(MediaCreationParams(), away.params)
        assertEquals(mapOf(flare to highQuality), away.paramsByModel)

        val tuned = away.copy(params = MediaCreationParams(durationSeconds = 8))
        val back = tuned.withModel(flare, image26, volcengineVideo, sameShape = false)
        assertEquals(draft.copy(paramsByModel = mapOf(clip to tuned.params)), back)
    }

    @Test
    fun `same shape models carry params and give back what only 2_6 has`() {
        val draft = MediaCreationDraft(modelId = flare, params = highQuality)

        val away = draft.withModel(plain, openAIImage, image26, sameShape = true)
        assertEquals(MediaCreationParams(resolution = "1536x1024"), away.params)

        val tuned = away.copy(params = MediaCreationParams(resolution = "1024x1024"))
        assertEquals(
            highQuality.copy(resolution = "1024x1024"),
            tuned.withModel(flare, image26, openAIImage, sameShape = true).params,
        )
    }

    @Test
    fun `options cleared on another 2_6 model stay cleared`() {
        val draft = MediaCreationDraft(modelId = flare, params = highQuality)

        val carried = draft.withModel(sunburst, image26, image26, sameShape = true)
        assertEquals(highQuality, carried.params)

        val back = carried.copy(params = MediaCreationParams()).withModel(flare, image26, image26, sameShape = true)
        assertEquals(MediaCreationParams(), back.params)
    }

    @Test
    fun `default params clear the stored entry and the current model keeps none`() {
        val stale = MediaCreationDraft(modelId = clip, paramsByModel = mapOf(flare to highQuality))

        val entered = stale.withModel(flare, image26, volcengineVideo, sameShape = false)
        assertEquals(highQuality, entered.params)
        assertEquals(emptyMap<Uuid, MediaCreationParams>(), entered.paramsByModel)

        val left = entered.copy(params = MediaCreationParams()).withModel(clip, volcengineVideo, image26, sameShape = false)
        assertTrue(left.isEmpty)

        val dirty = MediaCreationDraft(modelId = flare, paramsByModel = mapOf(flare to highQuality))
        assertTrue(dirty.withModel(clip, volcengineVideo, image26, sameShape = false).isEmpty)
    }

    @Test
    fun `selecting the same model again drops params it no longer supports`() {
        val draft = MediaCreationDraft(modelId = flare, params = highQuality)

        val again = draft.withModel(flare, openAIImage, openAIImage, sameShape = true)

        assertEquals(MediaCreationParams(resolution = "1536x1024"), again.params)
        assertTrue(again.paramsByModel.isEmpty())
    }

    // ---- 提交之后 ----

    @Test
    fun `an unsent mask keeps its source and neither is sent again`() {
        val draft = MediaCreationDraft(
            modelId = plain,
            prompt = "a cat",
            assets = listOf(image("ref.png"), mask("ref.png"), image("other.png"), video("clip.mp4")),
            editingNodeId = Uuid.random(),
            inputRecordId = Uuid.random(),
        )

        val after = draft.afterSubmit(openAIImage)

        val kept = image("ref.png").copy(keptForLayer = true)
        assertEquals(
            MediaCreationDraft(modelId = plain, assets = listOf(kept, mask("ref.png"), video("clip.mp4"))),
            after,
        )
        assertEquals(listOf(null, null, null), after.assets.adaptTo(openAIImage))
        assertEquals(listOf(null, null, video("clip.mp4")), after.assets.adaptTo(volcengineVideo))
        // 接着又发了一次，原图和蒙版还在
        assertEquals(after, after.copy(prompt = "a dog").afterSubmit(openAIImage))
        // 换回支持蒙版的模型，一起恢复，标记不会带进记录
        assertEquals(listOf(image("ref.png"), mask("ref.png")), after.assets.supportedBy(image26))
        assertEquals(listOf(video("clip.mp4")), after.afterSubmit(image26).assets)
    }

    @Test
    fun `the source takes part again once its mask is gone or the user adds it back`() {
        val kept = image("ref.png").copy(keptForLayer = true)

        assertEquals(listOf(image("ref.png")), listOf(kept).supportedBy(openAIImage))

        val added = MediaCreationDraft().withAssets(listOf(kept, mask("ref.png"), image("ref.png")))
        assertEquals(listOf(mask("ref.png"), image("ref.png")), added.assets)
        assertEquals(listOf(image("ref.png")), added.assets.supportedBy(openAIImage))
    }

    @Test
    fun `removing an unsent edit layer clears keptForLayer so a new layer does not dim the source before submit`() {
        val originalMask = mask("ref.png", "mask-1.png")
        val after = MediaCreationDraft(
            modelId = plain,
            prompt = "a cat",
            assets = listOf(image("ref.png"), originalMask, image("other.png")),
        ).afterSubmit(openAIImage)
        assertEquals(listOf(image("ref.png").copy(keptForLayer = true), originalMask), after.assets)

        // 移除无关素材时，原图仍受蒙版牵连，继续保持 keptForLayer
        val withExtra = after.withAssets(after.assets + image("extra.png"))
        val afterRemovingExtra = withExtra.withAssets(withExtra.assets - image("extra.png"))
        assertEquals(listOf(image("ref.png").copy(keptForLayer = true), originalMask), afterRemovingExtra.assets)

        // 删掉灰蒙版后，原图不再被编辑图层引用，keptForLayer 复位为 false
        val afterRemovingMask = after.withAssets(after.assets - originalMask)
        assertEquals(listOf(image("ref.png")), afterRemovingMask.assets)
        assertFalse(afterRemovingMask.assets.single().keptForLayer)

        // 切回 2.6 重新画蒙版，再换回普通图模型（尚未发送）：原图仍参与发送，只有新蒙版变灰
        val redrawn = afterRemovingMask
            .withModel(flare, image26, openAIImage, sameShape = true)
            .let { it.withAssets(it.assets + mask("ref.png", "mask-2.png")) }
            .withModel(plain, openAIImage, image26, sameShape = true)
        assertEquals(listOf(image("ref.png"), null), redrawn.assets.adaptTo(openAIImage))
        assertEquals(listOf(image("ref.png")), redrawn.assets.supportedBy(openAIImage))

        // 标注（MARKUP）删掉后同样复位 keptForLayer
        val markup = image("markup.png", ImageRole.MARKUP).copy(sourcePath = "ref.png")
        val afterMarkup = MediaCreationDraft(
            modelId = plain,
            prompt = "a dog",
            assets = listOf(image("ref.png"), markup),
        ).afterSubmit(openAIImage)
        val afterRemovingMarkup = afterMarkup.withAssets(afterMarkup.assets - markup)
        assertEquals(listOf(image("ref.png")), afterRemovingMarkup.assets)
    }

    @Test
    fun `a source used as a frame is kept for its mask too`() {
        val first = image("ref.png", ImageRole.FIRST_FRAME)
        val draft = MediaCreationDraft(assets = listOf(first, mask("ref.png")))

        val after = draft.afterSubmit(volcengineVideo)

        assertEquals(listOf(first.copy(keptForLayer = true), mask("ref.png")), after.assets)
        assertTrue(after.assets.supportedBy(volcengineVideo).isEmpty())
        assertEquals(listOf(image("ref.png"), mask("ref.png")), after.assets.supportedBy(image26))
    }

    @Test
    fun `references over the limit are left for the next submit`() {
        val references = List(18) { image("ref-$it.png") }

        val after = MediaCreationDraft(assets = references).afterSubmit(openAIImage)

        assertEquals(references.drop(16), after.assets)
        assertEquals(references.drop(16), after.assets.supportedBy(openAIImage))
    }

    @Test
    fun `assets that take no part do not count towards submitting`() {
        val masked = listOf(image("ref.png").copy(keptForLayer = true), mask("ref.png"))

        assertFalse(MediaCreationDraft(assets = masked).canSubmit(volcengineVideo))
        assertTrue(MediaCreationDraft(prompt = "a cat", assets = masked).canSubmit(volcengineVideo))
        // 灰着的参考素材和首帧不算混用
        val frame = image("first.png", ImageRole.FIRST_FRAME)
        assertTrue(MediaCreationDraft(assets = masked + frame).canSubmit(volcengineVideo))
    }

    @Test
    fun `drafts from older versions load and new ones round trip`() {
        val old = JsonInstant.decodeFromString<MediaCreationDraft>(
            """{"modelId":"$flare","prompt":"a cat","assets":[{"path":"ref.png"}],"params":{}}""",
        )
        assertEquals(MediaCreationDraft(modelId = flare, prompt = "a cat", assets = listOf(image("ref.png"))), old)

        val draft = old.copy(
            assets = listOf(image("ref.png").copy(keptForLayer = true), mask("ref.png")),
            paramsByModel = mapOf(clip to MediaCreationParams(durationSeconds = 8)),
        )
        assertEquals(draft, JsonInstant.decodeFromString<MediaCreationDraft>(JsonInstant.encodeToString(draft)))
        assertFalse(MediaCreationDraft(paramsByModel = draft.paramsByModel).isEmpty)
        assertTrue(MediaCreationDraft(modelId = flare).isEmpty)
    }

    @Test
    fun `draft needs a prompt unless the adapter can work from assets alone`() {
        val promptOnly = MediaCreationDraft(prompt = "a cat")
        val assetsOnly = MediaCreationDraft(assets = listOf(image("first.png", ImageRole.FIRST_FRAME)))

        assertTrue(promptOnly.canSubmit(miniMaxVideo))
        assertTrue(assetsOnly.canSubmit(volcengineVideo))
        assertFalse(assetsOnly.canSubmit(miniMaxVideo))
        assertFalse(MediaCreationDraft(prompt = "  ").canSubmit(volcengineVideo))
    }

    @Test
    fun `frames and references cannot be mixed on video models`() {
        val frame = image("first.png", ImageRole.FIRST_FRAME)
        val framesOnly = listOf(frame, image("last.png", ImageRole.LAST_FRAME))
        val referencesOnly = listOf(image("ref.png"), video("clip.mp4"))

        assertFalse(framesOnly.mixesFramesWithReferences(volcengineVideo))
        assertFalse(referencesOnly.mixesFramesWithReferences(volcengineVideo))
        assertTrue((framesOnly + image("ref.png")).mixesFramesWithReferences(volcengineVideo))
        assertTrue(listOf(frame, video("clip.mp4")).mixesFramesWithReferences(miniMaxVideo))

        val mixed = MediaCreationDraft(prompt = "a cat", assets = listOf(frame, image("ref.png")))
        assertFalse(mixed.canSubmit(volcengineVideo))
        assertTrue(mixed.copy(assets = listOf(frame)).canSubmit(volcengineVideo))
    }

    @Test
    fun `image models need a prompt even with a reference image`() {
        val assetsOnly = MediaCreationDraft(assets = listOf(image("ref.png")))

        assertFalse(assetsOnly.canSubmit(openAIImage))
        assertFalse(assetsOnly.canSubmit(volcengineImage))
    }

    @Test
    fun `required params fall back to the given defaults`() {
        val defaults = MediaCreationParams(count = 1, resolution = "768P", aspectRatio = "16:9", durationSeconds = 5)

        // MiniMax 要求分辨率、比例、时长；数量不是必填，不会被补上
        assertEquals(
            MediaCreationParams(resolution = "768P", aspectRatio = "16:9", durationSeconds = 5),
            MediaCreationParams().withRequired(miniMaxVideo, defaults),
        )
        assertEquals(
            MediaCreationParams(resolution = "2K", aspectRatio = "16:9", durationSeconds = 10, watermark = true),
            MediaCreationParams(resolution = "2K", aspectRatio = " ", durationSeconds = 10, watermark = true)
                .withRequired(miniMaxVideo, defaults),
        )
        assertEquals(MediaCreationParams(), MediaCreationParams().withRequired(volcengineVideo, defaults))
    }

    @Test
    fun `request maps assets to inputs and drops unsupported params`() {
        val request = buildMediaGenerationRequest(
            prompt = "镜头缓慢推近",
            params = MediaCreationParams(count = 2, resolution = "1080p", durationSeconds = 5, promptEnhancement = true),
            assets = listOf(image("media/first.png", ImageRole.FIRST_FRAME), video("media/clip.mp4")),
            inputUrls = listOf("https://s3.example.com/first.png", "https://s3.example.com/clip.mp4"),
            capabilities = volcengineVideo,
        )

        assertEquals("镜头缓慢推近", request.prompt)
        assertEquals(
            listOf(
                MediaGenerationInput.Image(url = "https://s3.example.com/first.png", role = ImageRole.FIRST_FRAME),
                MediaGenerationInput.Video(url = "https://s3.example.com/clip.mp4"),
            ),
            request.inputs,
        )
        assertEquals("1080p", request.resolution)
        assertEquals(5, request.durationSeconds)
        // 火山视频不接受数量和提示词优化
        assertNull(request.count)
        assertNull(request.promptEnhancement)
    }

    @Test
    fun `request without a prompt sends none`() {
        val request = buildMediaGenerationRequest(
            prompt = "  ",
            params = MediaCreationParams(),
            assets = listOf(image("media/first.png", ImageRole.FIRST_FRAME)),
            inputUrls = listOf("https://s3.example.com/first.png"),
            capabilities = volcengineVideo,
        )

        assertNull(request.prompt)
    }

    @Test
    fun `title comes from the first non-blank line of the prompt`() {
        assertEquals("雪山下的小木屋", deriveMediaCreationTitle("\n  雪山下的小木屋  \n黄昏，暖色灯光"))
        assertEquals("a".repeat(24), deriveMediaCreationTitle("a".repeat(40)))
        assertEquals("", deriveMediaCreationTitle("   "))
    }
}
