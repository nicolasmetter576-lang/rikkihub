package me.rerere.rikkihub.web.routes

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.rikkihub.data.ai.MemoryConsolidationRun
import me.rerere.rikkihub.data.ai.MemoryConsolidationScheduler
import me.rerere.rikkihub.data.ai.MemoryConsolidationStatus
import me.rerere.rikkihub.data.ai.MemoryConsolidationWorker
import me.rerere.rikkihub.data.ai.MemoryDreamConfig
import me.rerere.rikkihub.data.ai.PendingMemoryConversation
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.Conversation
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.FakeMemoryDAO
import me.rerere.rikkihub.data.repository.MemoryConflictStrategy
import me.rerere.rikkihub.data.repository.MemoryMigrationResult
import me.rerere.rikkihub.data.repository.MemoryRepository
import me.rerere.rikkihub.data.repository.memoryId
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.CodedApiException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.installWebApiStatusPages
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.uuid.Uuid

class MemoryRoutesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After
    fun tearDown() {
        scope.cancel()
    }

    private val own = Assistant(name = "own")
    private val other = Assistant(name = "other")
    private val global = Assistant(name = "global", useGlobalMemory = true)
    private val assistants = listOf(own, other, global)

    @Test
    fun `scope follows the saved useGlobalMemory flag`() {
        assertEquals(own.id.toString(), memoryAssistantOf(own.id.toString(), assistants).memoryId)
        assertEquals(MemoryRepository.GLOBAL_MEMORY_ID, memoryAssistantOf(global.id.toString(), assistants).memoryId)
        assertEquals(MEMORY_SCOPE_GLOBAL, memoryScopeLabel(global.memoryId))
        assertEquals(MEMORY_SCOPE_ASSISTANT, memoryScopeLabel(own.memoryId))
    }

    @Test
    fun `unknown or malformed assistant ids are rejected`() {
        assertThrows(NotFoundException::class.java) { memoryAssistantOf(Assistant().id.toString(), assistants) }
        assertThrows(BadRequestException::class.java) { memoryAssistantOf("not-a-uuid", assistants) }
        assertThrows(BadRequestException::class.java) { memoryAssistantOf(null, assistants) }
    }

    @Test
    fun `paths are normalized and invalid ones rejected`() {
        assertEquals("/topics/food.md", requireMemoryPath("topics/food.md"))
        assertEquals("/profile.md", requireMemoryPath("/profile.md"))
        listOf(null, "", "/notes.txt", "/../x.md", "/a//b.md", "/.hidden.md").forEach { raw ->
            assertThrows(BadRequestException::class.java) { requireMemoryPath(raw) }
        }
    }

    @Test
    fun `a file is only reachable through its own store`() = runBlocking<Unit> {
        val repo = MemoryRepository(FakeMemoryDAO())
        repo.writeFile(own.memoryId, "/profile.md", "mine\n", MemoryRepository.NEW_FILE_VERSION)

        assertEquals("mine\n", repo.getFile(own.memoryId, "/profile.md")?.content)
        // 同一路径从别的助手或全局记忆库看不到
        assertNull(repo.getFile(other.memoryId, "/profile.md"))
        assertNull(repo.getFile(global.memoryId, "/profile.md"))
    }

    @Test
    fun `write results map to http errors`() = runBlocking<Unit> {
        val repo = MemoryRepository(FakeMemoryDAO())
        val created = repo.writeFile(own.memoryId, "/a.md", "one\n", MemoryRepository.NEW_FILE_VERSION).orThrow(isNew = true)!!

        // 路径已被占用
        val taken = assertThrows(CodedApiException::class.java) {
            runBlocking { repo.writeFile(own.memoryId, "/a.md", "two\n", MemoryRepository.NEW_FILE_VERSION).orThrow(isNew = true) }
        }
        assertEquals(HttpStatusCode.Conflict, taken.status)
        assertEquals(MEMORY_VERSION_CONFLICT, taken.errorCode)

        // 编辑期间被改过（比如后台做梦），旧版本写不进去，内容不变
        repo.writeFile(own.memoryId, "/a.md", "dreamed\n", created.version)
        val stale = assertThrows(CodedApiException::class.java) {
            runBlocking { repo.writeFile(own.memoryId, "/a.md", "mine\n", created.version).orThrow(isNew = false) }
        }
        assertEquals(HttpStatusCode.Conflict, stale.status)
        assertEquals("dreamed\n", repo.getFile(own.memoryId, "/a.md")?.content)

        // 不存在的文件改不了，也删不了
        assertThrows(NotFoundException::class.java) {
            runBlocking { repo.writeFile(own.memoryId, "/missing.md", "x\n", "abc").orThrow(isNew = false) }
        }
        assertThrows(NotFoundException::class.java) {
            runBlocking { repo.deleteFile(own.memoryId, "/missing.md", null).orThrow(isNew = false) }
        }

        // 超过大小上限是请求本身的问题
        assertThrows(BadRequestException::class.java) {
            runBlocking {
                repo.writeFile(own.memoryId, "/big.md", "x".repeat(60 * 1024), MemoryRepository.NEW_FILE_VERSION)
                    .orThrow(isNew = true)
            }
        }

        assertNull(repo.deleteFile(own.memoryId, "/a.md", null).orThrow(isNew = false))
        assertNull(repo.getFile(own.memoryId, "/a.md"))
    }

    @Test
    fun `dream status reports whether dreaming runs on its own`() {
        val status = MemoryConsolidationStatus(
            pendingTurns = 3,
            running = false,
            lastRun = MemoryConsolidationRun(
                memoryId = own.memoryId,
                finishedAt = 42,
                fullReview = false,
                changedPaths = listOf("/profile.md"),
                error = null,
            ),
        )
        val memoryOn = own.copy(enableMemory = true)

        val auto = status.toDto(memoryOn, Settings())
        assertTrue(auto.enabled)
        assertTrue(auto.automatic)
        assertEquals(3, auto.pendingTurns)
        assertEquals(42L, auto.lastFinishedAt)
        assertEquals(listOf("/profile.md"), auto.lastChangedPaths)

        assertFalse(status.toDto(memoryOn, Settings(memoryDream = MemoryDreamConfig(autoDream = false))).automatic)
        assertFalse(status.toDto(memoryOn.copy(autoConsolidateMemory = false), Settings()).automatic)
        assertFalse(status.toDto(own, Settings()).enabled)
    }

    @Test
    fun `a web client that does not know auto dreaming keeps the saved value`() {
        val existing = own.copy(autoConsolidateMemory = false)
        val incoming = own.copy(name = "renamed")

        val kept = mergeAssistant(existing, incoming, presentKeys = setOf("name"))
        assertEquals("renamed", kept.name)
        assertFalse(kept.autoConsolidateMemory)

        val changed = mergeAssistant(existing, incoming.copy(autoConsolidateMemory = true), presentKeys = setOf("autoConsolidateMemory"))
        assertTrue(changed.autoConsolidateMemory)
    }

    @Test
    fun `migration strategy and backfill day parameters are validated`() {
        assertEquals(MemoryConflictStrategy.MERGE, parseConflictStrategy(null))
        assertEquals(MemoryConflictStrategy.MERGE, parseConflictStrategy("MERGE"))
        assertEquals(MemoryConflictStrategy.SKIP, parseConflictStrategy("skip"))
        assertEquals(MemoryConflictStrategy.OVERWRITE, parseConflictStrategy("overwrite"))
        assertThrows(BadRequestException::class.java) { parseConflictStrategy("invalid") }

        assertEquals(30, parseBackfillDays(null))
        assertEquals(7, parseBackfillDays("7"))
        assertThrows(BadRequestException::class.java) { parseBackfillDays("0") }
        assertThrows(BadRequestException::class.java) { parseBackfillDays("999") }
        assertThrows(BadRequestException::class.java) { parseBackfillDays("abc") }
    }

    @Test
    fun `executeMigrationToGlobal migrates private files safely without touching source`() = runBlocking {
        val repo = MemoryRepository(FakeMemoryDAO())
        repo.writeFile(own.id.toString(), "/profile.md", "- [stated] Name is Lin\n", MemoryRepository.NEW_FILE_VERSION)
        repo.writeFile(MemoryRepository.GLOBAL_MEMORY_ID, "/profile.md", "- [stated] Lives in Hangzhou\n", MemoryRepository.NEW_FILE_VERSION)

        val result = executeMigrationToGlobal(
            assistant = own,
            request = MemoryMigrationRequest(strategy = "merge", syncMarks = false),
            memoryRepo = repo,
            scheduler = null,
        ) as MemoryMigrationResult
        assertEquals(1, result.merged)
        val merged = repo.getFile(MemoryRepository.GLOBAL_MEMORY_ID, "/profile.md")!!.content
        assertTrue(merged.contains("Name is Lin"))
        assertTrue(merged.contains("Lives in Hangzhou"))
        assertEquals("- [stated] Name is Lin\n", repo.getFile(own.id.toString(), "/profile.md")?.content)
    }

    // ---------------------------------------------------------------- 迁移到全局：经 HTTP

    private class MarksWorker : MemoryConsolidationWorker {
        val copied = mutableListOf<Uuid>()

        override suspend fun copyMarksToGlobal(assistantId: Uuid) {
            copied += assistantId
        }

        override suspend fun pendingOf(conversation: Conversation): PendingMemoryConversation? = null
        override suspend fun memoryIdsWithUpdates(): List<String> = emptyList()
        override suspend fun findPending(memoryId: String): List<PendingMemoryConversation> = emptyList()
        override suspend fun markConsolidated(conversation: Conversation) = Unit
        override suspend fun consolidate(
            memoryId: String,
            conversationIds: Set<Uuid>,
            fullReview: Boolean,
        ): MemoryConsolidationRun? = null
    }

    private inner class MigrationApi(val client: HttpClient, val repo: MemoryRepository, val worker: MarksWorker) {
        /** 两个入口：助手记忆页、全局记忆页。(预览, 执行) */
        val entries = listOf(
            "/api/assistants/${own.id}/memories/migrate-to-global/preview" to
                "/api/assistants/${own.id}/memories/migrate-to-global",
            "/api/memories/global/import/${own.id}/preview" to "/api/memories/global/import/${own.id}",
        )

        suspend fun write(private: String?, global: String?) {
            repo.deleteFilesOfAssistant(own.id.toString())
            repo.deleteFilesOfAssistant(MemoryRepository.GLOBAL_MEMORY_ID)
            private?.let { repo.writeFile(own.id.toString(), "/a.md", it) }
            global?.let { editGlobal(it) }
        }

        suspend fun editGlobal(content: String) {
            repo.writeFile(MemoryRepository.GLOBAL_MEMORY_ID, "/a.md", content)
        }

        suspend fun globalContent() = repo.getFile(MemoryRepository.GLOBAL_MEMORY_ID, "/a.md")?.content

        suspend fun seen(previewUrl: String): JsonElement = client.get(previewUrl).obj().getValue("seen")

        suspend fun migrate(url: String, body: String?): HttpResponse = client.post(url) {
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }
    }

    private suspend fun HttpResponse.obj(): JsonObject = JsonInstant.parseToJsonElement(bodyAsText()).jsonObject

    private fun overwrite(seen: JsonElement) = buildJsonObject {
        put("strategy", "overwrite")
        put("syncMarks", true)
        put("seen", seen)
    }.toString()

    private fun withMigrationApi(block: suspend MigrationApi.() -> Unit) = testApplication {
        val root = tmp.newFolder()
        val dataStore = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(root, "settings.preferences_pb") })
        val store = SettingsStore.forTesting(dataStore, MutationRuntime(File(root, "runtime"), File(root, "restore.marker")), scope)
        store.update { it.copy(assistants = listOf(own)) }
        withTimeout(10_000) { store.settingsFlow.first { s -> s.assistants.any { it.id == own.id } } }
        val repo = MemoryRepository(FakeMemoryDAO())
        val worker = MarksWorker()
        application {
            install(ContentNegotiation) { json(JsonInstant) }
            installWebApiStatusPages()
            routing { route("/api") { memoryRoutes(store, repo, MemoryConsolidationScheduler(scope, worker)) } }
        }
        MigrationApi(client, repo, worker).block()
    }

    @Test
    fun `a migration is held back when memory changed and goes ahead with the new preview`() = withMigrationApi {
        entries.forEach { (previewUrl, url) ->
            worker.copied.clear()
            write(private = "private\n", global = "global\n")
            val reviewed = seen(previewUrl)
            editGlobal("edited\n")

            val held = migrate(url, overwrite(reviewed))
            assertEquals(HttpStatusCode.Conflict, held.status)
            val body = held.obj()
            assertEquals(MEMORY_MIGRATION_CHANGED, body.getValue("errorCode").jsonPrimitive.content)
            val preview = body.getValue("preview").jsonObject
            assertEquals(listOf("/a.md"), preview.getValue("changedPaths").jsonArray.map { it.jsonPrimitive.content })
            assertEquals(1, preview.getValue("conflicts").jsonArray.size)
            assertEquals("edited\n", globalContent())
            // 没写进去的内容不能标成已整理，否则以后不会再整理
            assertEquals(emptyList<Uuid>(), worker.copied)

            val done = migrate(url, overwrite(preview.getValue("seen")))
            assertEquals(HttpStatusCode.OK, done.status)
            assertEquals("1", done.obj().getValue("overwritten").jsonPrimitive.content)
            assertEquals("private\n", globalContent())
            assertEquals(listOf(own.id), worker.copied)
        }
    }

    @Test
    fun `an empty version list still notices a file that appeared after the preview`() = withMigrationApi {
        entries.forEach { (previewUrl, url) ->
            write(private = "private\n", global = null)
            val reviewed = seen(previewUrl)
            assertEquals(JsonObject(emptyMap()), reviewed)
            editGlobal("appeared\n")

            assertEquals(HttpStatusCode.Conflict, migrate(url, overwrite(reviewed)).status)
            assertEquals("appeared\n", globalContent())
        }
    }

    @Test
    fun `requests from older pages keep working after memory changed`() = withMigrationApi {
        entries.forEach { (previewUrl, url) ->
            worker.copied.clear()
            write(private = "private\n", global = "global\n")
            seen(previewUrl)
            editGlobal("edited\n")

            assertEquals(HttpStatusCode.OK, migrate(url, """{"strategy":"overwrite","syncMarks":false}""").status)
            assertEquals("private\n", globalContent())
            assertEquals(emptyList<Uuid>(), worker.copied)

            // 空请求体：合并并同步进度
            editGlobal("edited\n")
            assertEquals(HttpStatusCode.OK, migrate(url, null).status)
            assertEquals("edited\n\nprivate\n", globalContent())
            assertEquals(listOf(own.id), worker.copied)
        }
    }
}
