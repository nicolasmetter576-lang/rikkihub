package me.rerere.rikkihub.data.repository

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.paging.PagingSource
import androidx.room.Room
import androidx.room.withTransaction
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import io.requery.android.database.sqlite.RequerySQLiteOpenHelperFactory
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import me.rerere.mediagen.model.ImageRole
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationManager
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.rikkihub.AppScope
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.AppDatabase
import me.rerere.rikkihub.data.db.dao.MediaCreationDAO
import me.rerere.rikkihub.data.model.MediaCreationAsset
import me.rerere.rikkihub.data.model.MediaCreationDraft
import me.rerere.rikkihub.data.model.MediaCreationOutput
import me.rerere.rikkihub.data.model.MediaCreationParams
import me.rerere.rikkihub.data.model.MediaCreationRecord
import me.rerere.rikkihub.data.model.MediaCreationSession
import me.rerere.rikkihub.data.model.MediaCreationStatus
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.remote.RemoteFileStore
import me.rerere.rikkihub.service.MediaCreationService
import me.rerere.rikkihub.service.MediaCreationSubmission
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Pipe
import okio.buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.time.Instant
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

@RunWith(AndroidJUnit4::class)
class MediaCreationRepositoryTest {
    private lateinit var database: AppDatabase
    private lateinit var dao: MediaCreationDAO
    private lateinit var repository: MediaCreationRepository
    private lateinit var session: MediaCreationSession
    private var clock = 0L

    @Before
    fun setUp() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .openHelperFactory(RequerySQLiteOpenHelperFactory())
            .build()
        dao = database.mediaCreationDao()
        repository = MediaCreationRepository(context, database, dao, Json)
        session = repository.getOrCreateEmptySession(MediaCreationDraft())
    }

    @After
    fun tearDown() {
        database.close()
    }

    @Test
    fun aNewVersionStaysInPlaceAndBecomesTheShownOne() = runBlocking {
        val first = insert("a1")
        insert("b1")
        insert("a2", nodeId = first.nodeId)

        assertEquals(listOf("b1 1/1", "a2 2/2"), timeline())
        assertEquals(1, repository.getNodePosition(first.nodeId))
        assertEquals(2, repository.observeSessions().first().single().nodeCount)
    }

    @Test
    fun switchingStopsAtBothEnds() = runBlocking {
        // 创建时间相同的版本按写入顺序排
        val first = insert("a1", at = 1)
        insert("a2", nodeId = first.nodeId, at = 1)
        insert("a3", nodeId = first.nodeId, at = 1)
        assertEquals(listOf("a3 3/3"), timeline())

        repository.switchVersion(first.nodeId, 1)
        assertEquals(listOf("a3 3/3"), timeline())

        repository.switchVersion(first.nodeId, -1)
        assertEquals(listOf("a2 2/3"), timeline())

        repository.switchVersion(first.nodeId, -1)
        repository.switchVersion(first.nodeId, -1)
        assertEquals(listOf("a1 1/3"), timeline())

        repository.switchVersion(first.nodeId, 1)
        assertEquals(listOf("a2 2/3"), timeline())
    }

    @Test
    fun deletingTheShownVersionFallsBackToANeighbour() = runBlocking {
        val first = insert("a1")
        val second = insert("a2", nodeId = first.nodeId)
        val third = insert("a3", nodeId = first.nodeId)

        repository.deleteRecord(third)
        assertEquals(listOf("a2 2/2"), timeline())

        repository.switchVersion(first.nodeId, -1)
        repository.deleteRecord(first)
        assertEquals(listOf("a2 1/1"), timeline())

        repository.deleteRecord(second)
        assertEquals(emptyList<String>(), timeline())
        assertFalse(repository.hasNode(first.nodeId))
    }

    @Test
    fun deletingAHiddenVersionKeepsTheShownOne() = runBlocking {
        val first = insert("a1")
        insert("a2", nodeId = first.nodeId)
        insert("a3", nodeId = first.nodeId)

        repository.deleteRecord(first)

        assertEquals(listOf("a3 2/2"), timeline())
        assertTrue(repository.hasNode(first.nodeId))
    }

    @Test
    fun aVersionOfAVanishedItemStartsANewItem() = runBlocking {
        val first = insert("a1")
        insert("b1")
        repository.deleteRecord(first)

        insert("a2", nodeId = first.nodeId)

        assertEquals(listOf("a2 1/1", "b1 1/1"), timeline())
    }

    @Test
    fun deletingASessionRemovesItsItemsAndVersions() = runBlocking {
        val first = insert("a1")
        val second = insert("a2", nodeId = first.nodeId)

        repository.deleteSession(session.id)

        assertFalse(repository.hasNode(first.nodeId))
        assertNull(repository.getRecord(first.id))
        assertNull(repository.getRecord(second.id))
    }

    @Test
    fun theCoverIsTheNewestShownResult() = runBlocking {
        assertNull(cover())

        val first = insert("a1", output = "a1.png")
        assertEquals("a1.png", cover())

        // 还没出结果的项不参与
        insert("b1")
        assertEquals("a1.png", cover())

        // 封面跟着这一项显示的版本走
        insert("a2", nodeId = first.nodeId, output = "a2.png")
        assertEquals("a2.png", cover())
        repository.switchVersion(first.nodeId, -1)
        assertEquals("a1.png", cover())

        insert("c1", output = "c1.png")
        assertEquals("c1.png", cover())
    }

    @Test
    fun maskedStreamKeepsPreviewUntilStorageAndReleasesItOnCancellation() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val root = repository.sessionDir(session.id).apply { mkdirs() }
        val scope = AppScope()
        val pipe = Pipe(1024 * 1024)
        val sink = pipe.sink.buffer()
        val second = Pipe(1024 * 1024)
        var calls = 0
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val stream = if (++calls == 1) pipe else second
            Response.Builder().request(chain.request()).code(200).message("OK").protocol(Protocol.HTTP_1_1)
                .body(stream.source.buffer().asResponseBody("text/event-stream".toMediaType())).build()
        }.build()
        try {
            withTimeout(30_000) {
                val store = SettingsStore.forTesting(
                    PreferenceDataStoreFactory.create(scope = scope) { File(root, "settings.preferences_pb") },
                    MutationRuntime(File(root, "runtime"), File(root, "restore.marker")), scope,
                )
                val model = MediaGenerationModel("gpt-image-2.6-flare", MediaKind.IMAGE)
                val provider = MediaGenerationProviderSetting.OpenAI(models = listOf(model))
                store.update { it.copy(mediaGenerationProviders = listOf(provider)) }
                store.settingsFlow.first { !it.init && it.mediaGenerationProviders.any { p -> p.id == provider.id } }
                val service = MediaCreationService(
                    context, scope, store, repository, MediaGenerationManager(client),
                    RemoteFileStore(scope, { error("No S3") }, { error("No S3") }), client,
                )
                fun png(w: Int, color: Int): ByteArray {
                    val bitmap = Bitmap.createBitmap(w, w, Bitmap.Config.ARGB_8888)
                    bitmap.eraseColor(color)
                    if (color == Color.WHITE) bitmap.setPixel(16, 16, Color.TRANSPARENT)
                    return ByteArrayOutputStream().use {
                        bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)
                        it.toByteArray()
                    }
                }
                val source = File(root, "base.png").apply { writeBytes(png(32, Color.RED)) }
                val mask = File(root, "alpha.png").apply { writeBytes(png(32, Color.WHITE)) }
                val base = MediaCreationAsset(repository.relativePath(source))
                val layer = MediaCreationAsset(
                    repository.relativePath(mask), role = ImageRole.MASK, sourcePath = base.path, isolateMask = true,
                )
                val submission = MediaCreationSubmission(
                    sessionId = session.id, provider = provider, model = model, prompt = "blue",
                    params = MediaCreationParams(image26 = MediaCreationParams.Image26(partialImages = 1)),
                    assets = listOf(base, layer),
                )
                val stale = submission.copy(assets = listOf(base, layer.copy(sourcePath = "previous.png")))
                assertTrue(runCatching { service.submit(stale) }.exceptionOrNull() is IllegalArgumentException)
                val id = service.submit(submission).id
                val data = Base64.encode(png(1024, Color.BLUE))
                val frame = "data: {\"type\":\"image_edit.partial_image\",\"b64_json\":\"$data\"}\n\n"
                sink.writeUtf8(frame).flush()
                val preview = service.observePreview(id).first { it != null }!!
                assertEquals(Color.BLUE, preview.getPixel(16, 16))
                assertEquals(Color.RED, preview.getPixel(15, 16))
                database.withTransaction {
                    sink.writeUtf8(frame.replace("partial_image", "completed")).flush()
                    sink.close()
                    delay(300)
                    assertTrue(service.observePreview(id).first() === preview)
                }
                val saved = repository.observeRecord(id).first { it?.status?.isActive == false }!!
                assertEquals(saved.error, MediaCreationStatus.SUCCEEDED, saved.status)
                assertEquals(saved.inputs.first().path, saved.inputs.last().sourcePath)
                val output = saved.outputs.single()
                assertTrue(repository.resolve(output.patchPath!!).isFile)
                assertTrue(BitmapFactory.decodeFile(repository.resolve(output.path).path).sameAs(preview))
                service.observePreview(id).first { it == null }

                val retry = service.submit(submission.copy(assets = saved.inputs, inputRecordId = id, nodeId = saved.nodeId))
                val otherSink = second.sink.buffer()
                otherSink.writeUtf8(frame).flush()
                service.observePreview(retry.id).first { it != null }
                service.cancel(retry.id)
                otherSink.close()
                assertNull(service.observePreview(retry.id).first())
                assertEquals(MediaCreationStatus.CANCELLED, repository.getRecord(retry.id)?.status)
                assertEquals(2, calls)
            }
        } finally {
            pipe.cancel()
            second.cancel()
            scope.coroutineContext[Job]!!.cancelAndJoin()
            root.deleteRecursively()
        }
    }

    private suspend fun cover(): String? = repository.observeSessions().first().single().cover?.path

    // 给了 [output] 的记录是已经成功、带这一项产出的，否则还在进行中
    private suspend fun insert(
        prompt: String,
        nodeId: Uuid = Uuid.random(),
        at: Long = ++clock,
        output: String? = null,
    ): MediaCreationRecord {
        val record = MediaCreationRecord(
            sessionId = session.id,
            nodeId = nodeId,
            providerId = Uuid.random(),
            providerName = "provider",
            modelId = "model",
            kind = MediaKind.IMAGE,
            prompt = prompt,
            status = if (output != null) MediaCreationStatus.SUCCEEDED else MediaCreationStatus.PREPARING,
            outputs = listOfNotNull(output?.let { MediaCreationOutput(path = it, mimeType = "image/png") }),
            createAt = Instant.ofEpochMilli(at),
        )
        repository.insertRecord(record)
        return record
    }

    // 时间线上每一项显示的提示词和「第几个 / 共几个」版本，顺序和界面一致（最新的一项在前）
    private suspend fun timeline(): List<String> {
        val result = dao.nodePagingSource(session.id.toString())
            .load(PagingSource.LoadParams.Refresh(key = null, loadSize = 50, placeholdersEnabled = true))
        return (result as PagingSource.LoadResult.Page).data.map {
            "${it.record.prompt} ${it.versionIndex + 1}/${it.versionCount}"
        }
    }
}
