package me.rerere.rikkihub.ui.pages

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import me.rerere.mediagen.model.ImageRole
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.rikkihub.R
import me.rerere.rikkihub.RouteActivity
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.entity.MediaCreationSessionEntity
import me.rerere.rikkihub.data.model.MediaCreationAsset
import me.rerere.rikkihub.data.model.MediaCreationAssetType
import me.rerere.rikkihub.data.model.MediaCreationDraft
import me.rerere.rikkihub.data.model.MediaCreationOutput
import me.rerere.rikkihub.data.model.MediaCreationParams
import me.rerere.rikkihub.data.model.MediaCreationRecord
import me.rerere.rikkihub.data.model.supportedBy
import me.rerere.rikkihub.data.repository.MediaCreationRepository
import me.rerere.rikkihub.service.MediaCreationService
import me.rerere.rikkihub.ui.components.ui.toast.rememberToasterState
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalSettings
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.context.Navigator
import me.rerere.rikkihub.ui.pages.mediacreation.MediaCreationComposer
import me.rerere.rikkihub.ui.pages.mediacreation.MediaCreationVM
import me.rerere.rikkihub.ui.theme.RikkihubTheme
import me.rerere.rikkihub.utils.JsonInstant
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.core.context.GlobalContext
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

/** 换模型时素材留在草稿里：真实的 Koin、Room、DataStore 和草稿目录，三个提供商都是假密钥，只有普通图像模型会真的提交，发给本机的假服务。 */
@RunWith(AndroidJUnit4::class)
class MediaCreationDraftInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val automation = instrumentation.uiAutomation
    private val koin = GlobalContext.get()
    private val settings = koin.get<SettingsStore>()
    private val repository = koin.get<MediaCreationRepository>()
    private val service = koin.get<MediaCreationService>()
    private val sessionId = Uuid.random()
    private var store = ViewModelStore()
    private val server = FakeImageServer()
    private var activity: RouteActivity? = null

    // 2.6 的能力只看地址和模型名，这个提供商下从不提交
    private val image26 = MediaGenerationProviderSetting.OpenAI(
        name = "Draft 2.6",
        apiKey = "offline-placeholder",
        models = listOf(
            MediaGenerationModel(modelId = "gpt-image-2.6-flare", kind = MediaKind.IMAGE),
            MediaGenerationModel(modelId = "gpt-image-2.6-sunburst", kind = MediaKind.IMAGE),
        ),
    )
    private val plain = MediaGenerationProviderSetting.OpenAI(
        name = "Draft plain",
        apiKey = "offline-placeholder",
        baseUrl = "http://127.0.0.1:${server.port}/v1",
        models = listOf(MediaGenerationModel(modelId = "gpt-image-1", kind = MediaKind.IMAGE)),
    )
    private val video = MediaGenerationProviderSetting.Volcengine(
        name = "Draft video",
        apiKey = "offline-placeholder",
        baseUrl = "http://127.0.0.1:9/api/v3",
        models = listOf(MediaGenerationModel(modelId = "draft-video", kind = MediaKind.VIDEO)),
    )
    private val providers = listOf(image26, plain, video)

    @Before
    fun setUp() = runBlocking {
        settings.update { it.copy(mediaGenerationProviders = providers + it.mediaGenerationProviders) }
        withTimeout(10_000) {
            settings.settingsFlow.first { current -> current.mediaGenerationProviders.take(3) == providers }
        }
        Unit
    }

    @After
    fun tearDown() = runBlocking {
        instrumentation.runOnMainSync {
            store.clear()
            activity?.finish()
        }
        server.close()
        service.deleteSession(sessionId)
        val ids = providers.map { it.id }
        settings.update { current ->
            current.copy(mediaGenerationProviders = current.mediaGenerationProviders.filterNot { it.id in ids })
        }
    }

    @Test
    fun maskSurvivesARoundTripThroughAPlainImageModel() {
        val source = image("source.png", Color.BLUE)
        val mask = mask("mask.png", source)
        val vm = open(image26, source, mask)

        select(vm, plain)
        select(vm, image26)

        assertEquals(listOf(source, mask), vm.draft.value!!.assets)
        assertFilesSurviveASweep(source, mask)
    }

    @Test
    fun framesAndVideoSurviveARoundTripThroughAnImageModel() {
        val first = image("first.png", Color.RED, ImageRole.FIRST_FRAME)
        val clip = clip("clip.mp4")
        val last = image("last.png", Color.GREEN, ImageRole.LAST_FRAME)
        val vm = open(video, first, clip, last)

        select(vm, plain)
        select(vm, video)

        assertEquals(listOf(first, clip, last), vm.draft.value!!.assets)
        assertFilesSurviveASweep(first, clip, last)
    }

    @Test
    fun assetsTheModelCannotUseSurviveReopening() {
        val source = image("source.png", Color.BLUE)
        val mask = mask("mask.png", source)
        var vm = open(image26, source, mask)
        select(vm, plain)

        vm = reopen(vm)

        assertEquals(plain.models.single().id, vm.draft.value!!.modelId)
        assertEquals(listOf(source, mask), vm.draft.value!!.assets)
        assertTrue(repository.resolve(source.path).isFile)
        assertTrue(repository.resolve(mask.path).isFile)
    }

    @Test
    fun switchingModelsAutomaticallyKeepsTheMask() {
        val source = image("source.png", Color.BLUE)
        val mask = mask("mask.png", source)
        val vm = open(image26, source, mask)
        val output = File(repository.sessionDir(sessionId), "result.png")
        repository.resolve(source.path).copyTo(output)

        instrumentation.runOnMainSync {
            vm.useImage(MediaCreationOutput(repository.relativePath(output), "image/png"), ImageRole.FIRST_FRAME)
        }
        await("the first frame") { vm.draft.value!!.assets.any { it.role == ImageRole.FIRST_FRAME } }

        assertEquals(MediaKind.VIDEO, vm.selection.value!!.model.kind)
        assertEquals(listOf(source, mask), vm.draft.value!!.assets.dropLast(1))
        assertFilesSurviveASweep(source, mask)
    }

    @Test
    fun turningTheSourceIntoAFrameKeepsTheMaskAttached() {
        val source = image("source.png", Color.BLUE)
        val mask = mask("mask.png", source)
        val other = image("other.png", Color.GREEN)
        val vm = open(image26, source, mask, other)
        select(vm, video)

        instrumentation.runOnMainSync { vm.setAssetRole(source, ImageRole.FIRST_FRAME) }
        select(vm, image26)

        assertEquals(
            listOf(source.copy(role = ImageRole.FIRST_FRAME), mask, other),
            vm.draft.value!!.assets,
        )
        assertEquals(listOf(source, mask, other), vm.sentAssets())
    }

    @Test
    fun editingAPastRecordRemembersTheParamsOfTheModelItLeaves() {
        val vm = open(image26)
        val params = MediaCreationParams(image26 = MediaCreationParams.Image26(quality = "high"))
        val record = MediaCreationRecord(
            sessionId = sessionId,
            providerId = plain.id,
            providerName = plain.name,
            modelId = plain.models.single().modelId,
            kind = MediaKind.IMAGE,
            prompt = "again",
            params = MediaCreationParams(count = 2),
        )

        instrumentation.runOnMainSync {
            vm.updateParams(params)
            vm.editFrom(record)
        }
        assertEquals(plain.models.single().id, vm.draft.value!!.modelId)
        assertEquals(record.params, vm.draft.value!!.params)
        select(vm, image26)

        assertEquals(record.params.copy(image26 = params.image26), vm.draft.value!!.params)
    }

    @Test
    fun aDeletedModelDoesNotPassItsParamsToTheReplacement() {
        val clip = clip("clip.mp4")
        val draft = MediaCreationDraft(
            modelId = Uuid.random(),
            assets = listOf(clip),
            params = MediaCreationParams(durationSeconds = 8, resolution = "1080p"),
        )

        val loaded = open(draft).draft.value!!

        assertEquals(image26.models.first().id, loaded.modelId)
        assertEquals(MediaCreationParams(), loaded.params)
        assertTrue(loaded.paramsByModel.isEmpty())
        assertEquals(listOf(clip), loaded.assets)
    }

    @Test
    fun onlySupportedAssetsAreSentAndTheRestStay() {
        launchActivity()
        val source = image("source.png", Color.BLUE)
        val mask = mask("mask.png", source)
        val clip = clip("clip.mp4")
        val sourceBytes = repository.resolve(source.path).readText(Charsets.ISO_8859_1)
        val maskBytes = repository.resolve(mask.path).readText(Charsets.ISO_8859_1)
        val vm = open(image26, source, mask, clip)
        select(vm, plain)

        generate(vm, "first prompt")
        await("the first request") { server.requests.size == 1 }
        await("the cleared prompt") { vm.promptState.text.isEmpty() && vm.draft.value!!.prompt.isEmpty() }

        val first = server.requests[0]
        assertEquals("/v1/images/edits", first.path)
        assertEquals(
            listOf("image" to "in_0.png"),
            Regex("name=\"([^\"]+)\"; filename=\"([^\"]+)\"").findAll(first.body)
                .map { it.groupValues[1] to it.groupValues[2] }.toList(),
        )
        assertTrue("The reference image is sent", sourceBytes in first.body)
        assertFalse("The mask must not be sent", maskBytes in first.body)
        assertFalse("The video must not be sent", CLIP_CONTENT in first.body)

        val kept = listOf(source.copy(keptForLayer = true), mask, clip)
        assertEquals(kept, vm.draft.value!!.assets)
        assertTrue(vm.sentAssets().isEmpty())
        val record = runBlocking { repository.getRecordsOfSession(sessionId).single() }
        assertEquals(listOf(ImageRole.REFERENCE), record.inputs.map { it.role })
        assertFilesSurviveASweep(source, mask, clip)

        // 原图留给蒙版，但不能再发第二次
        generate(vm, "second prompt")
        await("the second request") { server.requests.size == 2 }
        await("the cleared prompt") { vm.promptState.text.isEmpty() && vm.draft.value!!.prompt.isEmpty() }
        val second = server.requests[1]
        assertEquals("/v1/images/generations", second.path)
        assertTrue("second prompt" in second.body)
        assertFalse(sourceBytes in second.body)
        assertEquals(kept, vm.draft.value!!.assets)

        select(vm, image26)
        assertEquals(listOf(source, mask), vm.sentAssets())
        assertFilesSurviveASweep(source, mask, clip)

        instrumentation.runOnMainSync { vm.clearDraft() }
        assertTrue(vm.draft.value!!.assets.isEmpty())
        await("an empty draft directory") { repository.draftDir(sessionId).listFiles().isNullOrEmpty() }
    }

    @Test
    fun pausedAssetsAreCountedAndCanOnlyBeRemoved() {
        val source = image("source.png", Color.BLUE)
        val mask = mask("mask.png", source)
        val clip = clip("clip.mp4")
        val vm = open(image26, source, mask, clip)
        launchActivity()
        await("one paused asset") {
            mount(vm)
            waitFor(4_000) { hint(1) != null }
        }

        select(vm, plain)
        await("two paused assets") { hint(2) != null }

        // 灰格点了没有菜单，亮着的原图有
        val density = instrumentation.targetContext.resources.displayMetrics.density
        val removeButtons = nodes { it.contentDescription?.toString() == string(R.string.media_creation_page_remove) }
            .map(::bounds).sortedBy { it.centerX() }
            .fold(emptyList<Rect>()) { found, next ->
                if (found.isNotEmpty() && next.centerX() - found.last().centerX() < 30 * density) found else found + next
            }
        assertEquals(3, removeButtons.size)
        fun tap(x: Float, y: Float) = shell("input tap ${x.toInt()} ${y.toInt()}")
        // 叉在格子右上角，往左下偏一点就是图片本身
        fun openMenu(index: Int) =
            removeButtons[index].let { tap(it.centerX() - 20 * density, it.centerY() + 12 * density) }
        val menuItem = string(R.string.sketch_draw_on_image)
        openMenu(0)
        await("the menu of the active image") { nodes { it.text?.toString() == menuItem }.isNotEmpty() }
        automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK)
        await("the closed menu") { hint(2) != null }
        openMenu(1)
        openMenu(2)
        assertFalse(waitFor(1_500) { hint(2) == null })

        // 手动移除灰格：文件一起删掉，其余的不动
        removeButtons[1].let { tap(it.exactCenterX(), it.exactCenterY()) }
        await("one paused asset") { hint(1) != null }
        assertEquals(listOf(source, clip), vm.draft.value!!.assets)
        await("the removed mask file to go") { !repository.resolve(mask.path).exists() }
        assertFilesSurviveASweep(source, clip)

        select(vm, video)
        await("no hint once everything takes part") { hint(1) == null && hint(0) == null }
        assertEquals(listOf(source, clip), vm.sentAssets())
    }

    // ---- 草稿与文件 ----

    private fun draftFile(name: String) =
        File(repository.draftDir(sessionId).apply { mkdirs() }, name)

    private fun writePng(name: String, draw: (Bitmap) -> Unit): String {
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        draw(bitmap)
        val file = draftFile(name)
        file.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        bitmap.recycle()
        return repository.relativePath(file)
    }

    private fun image(name: String, color: Int, role: ImageRole = ImageRole.REFERENCE) =
        MediaCreationAsset(writePng(name) { it.eraseColor(color) }, role = role)

    /** 左半边透明，也就是要重绘的部分。 */
    private fun mask(name: String, source: MediaCreationAsset) = MediaCreationAsset(
        path = writePng(name) { bitmap ->
            for (x in 16 until 32) for (y in 0 until 32) bitmap.setPixel(x, y, Color.WHITE)
        },
        role = ImageRole.MASK,
        sourcePath = source.path,
        isolateMask = true,
    )

    private fun clip(name: String) = MediaCreationAsset(
        path = repository.relativePath(draftFile(name).apply { writeText(CLIP_CONTENT) }),
        type = MediaCreationAssetType.VIDEO,
    )

    // ---- 页面 ----

    private fun open(provider: MediaGenerationProviderSetting, vararg assets: MediaCreationAsset): MediaCreationVM =
        open(MediaCreationDraft(modelId = provider.models.first().id, assets = assets.toList()))

    private fun open(draft: MediaCreationDraft): MediaCreationVM {
        val entry = MediaCreationSessionEntity(sessionId.toString(), "Draft", JsonInstant.encodeToString(draft), 1, 1)
        runBlocking { koin.get<AppDatabase>().mediaCreationDao().insertSession(entry) }
        return createVm()
    }

    private fun createVm(): MediaCreationVM {
        lateinit var vm: MediaCreationVM
        instrumentation.runOnMainSync {
            val factory = viewModelFactory {
                initializer {
                    MediaCreationVM(
                        id = sessionId.toString(),
                        context = koin.get(),
                        settingsStore = settings,
                        repository = repository,
                        service = service,
                        remoteFileStore = koin.get(),
                        appScope = koin.get(),
                    )
                }
            }
            vm = ViewModelProvider(store, factory)[MediaCreationVM::class.java]
        }
        await("the draft") { vm.draft.value != null && vm.selection.value != null }
        return vm
    }

    /** 关掉页面再打开。哨兵文件消失，说明重开时的目录清扫确实跑过，而且旧页面的保护已经撤掉。 */
    private fun reopen(vm: MediaCreationVM): MediaCreationVM {
        await("the saved draft") {
            runBlocking { repository.getSession(sessionId)!!.draft } == vm.draft.value
        }
        instrumentation.runOnMainSync { store.clear() }
        await("the old page to let go of its files") { protectedPaths().isEmpty() }
        val sentinel = draftFile("sentinel.png").apply { writeText("unreferenced") }
        store = ViewModelStore()
        return createVm().also { await("the reopening sweep") { !sentinel.exists() } }
    }

    private fun protectedPaths(): Collection<*> {
        val field = MediaCreationService::class.java.getDeclaredField("activeVmDrafts").apply { isAccessible = true }
        val drafts = field.get(service) as Map<*, *>
        return drafts.values.filter { (it as Pair<*, *>).first == sessionId }
    }

    private fun select(vm: MediaCreationVM, provider: MediaGenerationProviderSetting, index: Int = 0) {
        val model = provider.models[index]
        instrumentation.runOnMainSync { vm.selectModel(provider, model) }
        await("the selected model") { vm.selection.value?.model?.id == model.id }
    }

    private fun MediaCreationVM.sentAssets() = draft.value!!.assets.supportedBy(selection.value!!.capabilities)

    private fun generate(vm: MediaCreationVM, prompt: String) = instrumentation.runOnMainSync {
        vm.promptState.setTextAndPlaceCursorAtEnd(prompt)
        vm.generate()
    }

    private fun launchActivity() {
        val intent = Intent(instrumentation.targetContext, RouteActivity::class.java)
        ActivityScenario.launch<RouteActivity>(intent).onActivity { activity = it }
    }

    private fun mount(vm: MediaCreationVM) = instrumentation.runOnMainSync {
        activity!!.setContent {
            RikkihubTheme {
                CompositionLocalProvider(
                    LocalNavController provides Navigator(mutableListOf()),
                    LocalSettings provides Settings(),
                    LocalToaster provides rememberToasterState(),
                ) {
                    val draft by vm.draft.collectAsState()
                    val selection by vm.selection.collectAsState()
                    Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.BottomCenter) {
                        MediaCreationComposer(
                            vm = vm,
                            draft = draft!!,
                            selection = selection,
                            providers = providers,
                            recentOutputs = emptyList(),
                            uploadConfigured = false,
                            onOpenMediaSettings = {},
                        )
                    }
                }
            }
        }
    }

    private fun string(id: Int, vararg args: Any) = activity!!.getString(id, *args)

    private fun hint(count: Int) =
        nodes { it.text?.toString() == string(R.string.media_creation_page_assets_paused, count) }.firstOrNull()

    private fun bounds(node: AccessibilityNodeInfo) = Rect().also(node::getBoundsInScreen)

    private fun nodes(matches: (AccessibilityNodeInfo) -> Boolean): List<AccessibilityNodeInfo> = buildList {
        fun visit(node: AccessibilityNodeInfo) {
            if (!node.refresh()) return
            if (matches(node)) add(node)
            for (i in 0 until node.childCount) node.getChild(i)?.let(::visit)
        }
        automation.rootInActiveWindow?.let(::visit)
    }

    private fun shell(command: String) {
        ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).use { it.readBytes() }
    }

    /** 立刻清扫一遍草稿目录：没有被当前页面登记的文件全部删掉，不必等后台清理。 */
    private fun assertFilesSurviveASweep(vararg assets: MediaCreationAsset) {
        val sentinel = draftFile("sentinel.png").apply { writeText("unreferenced") }
        runBlocking { service.pruneUnusedDraftFiles(sessionId, emptySet()) }
        assertFalse("The sweep must really run", sentinel.exists())
        assets.forEach { assertTrue("${it.path} must survive", repository.resolve(it.path).isFile) }
    }

    private fun await(label: String, check: () -> Boolean) {
        if (waitFor(15_000, check)) return
        val screen = if (activity == null) "" else nodes { it.text != null }.joinToString(prefix = ", screen: ") { "${it.text}" }
        error("Timed out waiting for $label$screen")
    }

    private fun waitFor(millis: Long, check: () -> Boolean): Boolean {
        val end = SystemClock.uptimeMillis() + millis
        while (SystemClock.uptimeMillis() < end) {
            if (check()) return true
            SystemClock.sleep(50)
        }
        return false
    }

    private class ImageRequest(val path: String, val body: String)

    /** 记下收到的请求，一律回一张 1×1 的图片。正文按字节原样读，图片不能当文本行处理。 */
    private class FakeImageServer : AutoCloseable {
        private val socket = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = socket.localPort
        val requests = CopyOnWriteArrayList<ImageRequest>()

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) runCatching { socket.accept().use(::answer) }
            }
        }

        private fun answer(client: Socket) {
            val input = DataInputStream(client.getInputStream().buffered())
            val head = StringBuilder()
            while (!head.endsWith("\r\n\r\n")) head.append(input.readUnsignedByte().toChar())
            val lines = head.lines()
            val length = lines.first { it.startsWith("Content-Length:", ignoreCase = true) }.substringAfter(':').trim()
            val body = ByteArray(length.toInt()).also(input::readFully)
            requests += ImageRequest(lines.first().split(' ')[1], String(body, Charsets.ISO_8859_1))
            val reply = """{"data":[{"b64_json":"$PIXEL"}]}""".toByteArray()
            client.getOutputStream().apply {
                write(
                    ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
                        "Content-Length: ${reply.size}\r\nConnection: close\r\n\r\n").toByteArray()
                )
                write(reply)
                flush()
            }
        }

        override fun close() = socket.close()
    }

    private companion object {
        const val CLIP_CONTENT = "not a real clip"
        const val PIXEL =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="
    }
}
