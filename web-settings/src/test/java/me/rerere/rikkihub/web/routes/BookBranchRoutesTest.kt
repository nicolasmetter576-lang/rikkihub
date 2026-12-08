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
import me.rerere.ai.provider.ProviderManager
import me.rerere.rikkihub.data.ai.FakeContext
import me.rerere.rikkihub.data.ai.book.BeatWriter
import me.rerere.rikkihub.data.ai.book.BookAi
import me.rerere.rikkihub.data.ai.book.BookOutliner
import me.rerere.rikkihub.data.book.BookReplacer
import me.rerere.rikkihub.data.book.BookStore
import me.rerere.rikkihub.data.book.BookUndoEntry
import me.rerere.rikkihub.data.book.BookUndoFile
import me.rerere.rikkihub.data.book.ReplacePair
import me.rerere.rikkihub.data.book.history.BookBranchActions
import me.rerere.rikkihub.data.book.history.BookHistory
import me.rerere.rikkihub.data.book.history.BookHistoryActions
import me.rerere.rikkihub.data.book.history.BranchBlockKind
import me.rerere.rikkihub.data.book.history.BranchListDto
import me.rerere.rikkihub.data.book.history.BranchMergeChoice
import me.rerere.rikkihub.data.book.history.BranchMergeDto
import me.rerere.rikkihub.data.book.history.BranchMergeRequest
import me.rerere.rikkihub.data.book.history.BranchReplacePreviewDto
import me.rerere.rikkihub.data.book.history.BranchSummaryDto
import me.rerere.rikkihub.data.book.history.BranchWriteOutcome
import me.rerere.rikkihub.data.book.history.BranchWriteResult
import me.rerere.rikkihub.data.book.history.HistoryEntry
import me.rerere.rikkihub.data.book.history.TurnReviewActions
import me.rerere.rikkihub.data.book.transfer.BookImporter
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.WEB_ERROR_BAD_REQUEST
import me.rerere.rikkihub.web.dto.ErrorResponse
import me.rerere.rikkihub.web.installWebApiStatusPages
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceChanges
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy

class BookBranchRoutesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val workspaceId = "book"
    private val book = "/api/workspaces/$workspaceId/book"
    private val branches = "$book/branches"
    private val chapter = "chapter.md"
    private val other = "other.md"
    private val original = "The gate was open.\n\nMira waited outside.\n\nThe train arrived."

    private fun withApi(block: suspend Api.() -> Unit) = testApplication {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val previousObserver = WorkspaceChanges.observers
        try {
            val base = tmp.root
            val manager = WorkspaceManager(base)
            val workspaces = listOf(workspaceId, "normal").associateWith { id ->
                manager.ensureWorkspace(id)
                WorkspaceEntity(
                    id = id, name = id, root = id, shellStatus = WorkspaceShellStatus.DISABLED.name,
                    createdAt = 1, updatedAt = 1, bookMode = id == workspaceId,
                )
            }
            val dao = Proxy.newProxyInstance(WorkspaceDAO::class.java.classLoader, arrayOf(WorkspaceDAO::class.java)) { _, method, args ->
                when (method.name) {
                    "getById" -> workspaces[args[0]]
                    else -> error("Unexpected ${method.name}")
                }
            } as WorkspaceDAO
            val dataStore = PreferenceDataStoreFactory.create(scope = scope, produceFile = { File(base, "settings.preferences_pb") })
            val settings = SettingsStore.forTesting(dataStore, MutationRuntime(File(base, "mutation"), File(base, "restore.marker")), scope)
            val repository = WorkspaceRepository(
                dao, LocalWorkspaceBackend(manager, RootfsInstaller(manager), File("/nonexistent-native"), null), settings,
            )
            val files = manager.filesDir(workspaceId)
            File(files, chapter).writeText(original)
            File(files, other).writeText("Another chapter.")
            val cache = File(base, "cache").apply { mkdirs() }
            val store = BookStore(repository, cache)
            val history = BookHistory(scope, freeSpace = { Long.MAX_VALUE })
            history.setBooks(mapOf(workspaceId to files))
            WorkspaceChanges.observers = listOf(history::onChange)
            val undoDir = File(base, "undo")
            val replacer = BookReplacer(store, undoDir, history)
            val ai = BookAi(ProviderManager(OkHttpClient(), FakeContext(cache)))
            val services = WebBookServices(
                store = store,
                replacer = replacer,
                importer = BookImporter(store),
                outliner = BookOutliner(store, ai, repository, scope) { error("Unexpected outline request") },
                writer = BeatWriter(store, ai, repository, scope) { error("Unexpected beat request") },
                tempDir = cache,
                history = history,
                historyActions = BookHistoryActions(store, history),
                turnActions = TurnReviewActions(store, history),
                branchActions = BookBranchActions(store, history, replacer),
                conversationTitle = { null },
            )
            application {
                install(ContentNegotiation) { json(JsonInstant) }
                installWebApiStatusPages()
                routing { route("/api") { bookRoutes(repository, services) } }
            }
            Api(client, files, store, history, undoDir).block()
        } finally {
            WorkspaceChanges.observers = previousObserver
            scope.cancel()
        }
    }

    private inner class Api(
        val client: HttpClient,
        val files: File,
        val store: BookStore,
        val history: BookHistory,
        val undoDir: File,
    ) {
        fun text(path: String) = File(files, path).readText()

        suspend fun edit(path: String, text: String) = store.write(workspaceId, path, text, store.read(workspaceId, path).revision)

        suspend fun post(path: String, body: String? = null): HttpResponse = client.post(path) {
            if (body != null) {
                contentType(ContentType.Application.Json)
                setBody(body)
            }
        }

        suspend fun fork(name: String, path: String = chapter, versionSha: String? = null): BranchSummaryDto =
            post(branches, JsonInstant.encodeToString(mapOf("path" to path, "name" to name, "versionSha" to versionSha)))
                .decode(HttpStatusCode.Created)

        suspend fun list(chapterKey: String? = null): BranchListDto =
            client.get(if (chapterKey == null) branches else "$branches?chapterKey=$chapterKey").decode()

        suspend fun versions(): BookHistoryDto = client.get("$book/history?path=$chapter").decode()

        suspend fun merge(branch: BranchSummaryDto): BranchMergeDto = client.get("$branches/${branch.id}/merge").decode()

        suspend fun replacePreview(branch: BranchSummaryDto): BranchReplacePreviewDto =
            client.get("$branches/${branch.id}/replace-preview").decode()

        suspend fun replaceMain(branch: BranchSummaryDto, preview: BranchReplacePreviewDto): BranchWriteResult =
            post("$branches/${branch.id}/replace-main", """{"chapterRevision":"${preview.chapterRevision}","branchRevision":"${preview.branchRevision}"}""")
                .decode()

        fun recordReplace(id: String, time: Long, branch: BranchSummaryDto, find: String, replacement: String) {
            val entry = BookUndoEntry(
                id, time, "$find → $replacement", 1,
                listOf(BookUndoFile(chapter, "0.txt", "previous-write", key = branch.chapterKey)),
                listOf(ReplacePair(find, replacement)),
            )
            val dir = File(undoDir, "$workspaceId/$id").apply { mkdirs() }
            File(dir, "undo.json").writeText(JsonInstant.encodeToString(entry))
        }
    }

    private suspend inline fun <reified T> HttpResponse.decode(status: HttpStatusCode = HttpStatusCode.OK): T {
        val body = bodyAsText()
        assertEquals(body, status, this.status)
        return JsonInstant.decodeFromString(body)
    }

    private suspend fun HttpResponse.assertError(status: HttpStatusCode, code: String?) {
        val error = decode<ErrorResponse>(status)
        assertEquals(error.error, code, error.errorCode)
    }

    @Test
    fun `creates from current and history and filters active and orphaned branches by chapter key`() = withApi {
        val current = fork("Current")
        val version = versions().entries.filterIsInstance<HistoryEntry.Version>().single()
        val revised = original.replace("open", "closed")
        edit(chapter, revised)
        val historical = fork("Historical", versionSha = version.sha)
        val unrelated = fork("Unrelated", path = other)
        assertNull(current.forkedFromHistoryAt)
        assertEquals(version.at, historical.forkedFromHistoryAt)
        assertEquals(original, text(current.path))
        assertEquals(original, text(historical.path))
        assertEquals(setOf(current.id, historical.id, unrelated.id), list().branches.map { it.id }.toSet())
        assertEquals(setOf(current.id, historical.id), list(current.chapterKey).branches.map { it.id }.toSet())
        assertTrue(list("unknown").branches.isEmpty())

        val renamed = post("$branches/${historical.id}/rename", """{"name":"Renamed"}""").decode<BranchSummaryDto>()
        assertEquals(historical.id, renamed.id)
        assertEquals("Renamed", renamed.name)
        assertEquals(original, text(renamed.path))
        assertFalse(File(files, historical.path).exists())

        store.deleteFile(workspaceId, chapter)
        assertEquals(listOf(unrelated.id), list().branches.map { it.id })
        val filtered = list(current.chapterKey)
        assertTrue(filtered.branches.isEmpty())
        assertEquals(setOf(current.id, historical.id), filtered.orphaned.map { it.id }.toSet())
        assertTrue(list(unrelated.chapterKey).orphaned.isEmpty())
        val promoted = post("$branches/${renamed.id}/promote", """{"name":"Recovered"}""").decode<Map<String, String>>()
        assertEquals("Recovered.md", promoted.getValue("path"))
        assertEquals(original, text(promoted.getValue("path")))
        assertEquals(original, text(renamed.path))
    }

    @Test
    fun `replaces chapter then undoes through deleted branch id and restores branch from trash`() = withApi {
        val branch = fork("Draft")
        val changed = original.replace("open", "closed")
        edit(branch.path, changed)
        val preview = replacePreview(branch)
        assertEquals(chapter, preview.chapterPath)
        assertEquals(0, preview.chapterChangesSinceFork)
        assertFalse(preview.chapterLocked)
        val written = replaceMain(branch, preview)
        assertEquals(BranchWriteOutcome.OK, written.outcome)
        assertEquals(changed, text(chapter))
        assertEquals(HttpStatusCode.NoContent, post("$branches/${branch.id}/delete").status)
        assertTrue(list().branches.isEmpty())
        assertFalse(File(files, branch.path).exists())
        val trash = client.get("$book/trash").decode<BookTrashDto>().items.single()
        assertEquals(branch.path, trash.path)
        assertTrue(versions().branchPinned.isNotEmpty())

        val undone = post(
            "$branches/${branch.id}/undo",
            """{"beforeSha":"${written.beforeSha}","writtenRevision":"${written.writtenRevision}","path":"$other"}""",
        ).decode<BranchWriteResult>()
        assertEquals(BranchWriteOutcome.OK, undone.outcome)
        assertEquals(original, text(chapter))
        assertEquals("Another chapter.", text(other))
        val restored = post(
            "$book/trash/restore",
            JsonInstant.encodeToString(BookTrashRestoreRequest(trash.key, trash.name, trash.path)),
        ).decode<BookTrashRestoredDto>()
        assertEquals(branch.path, restored.path)
        assertEquals(branch.id, list().branches.single().id)
        assertEquals(changed, text(restored.path))
    }

    @Test
    fun `loads and applies a selected merge block with revision and chapter lock guards`() = withApi {
        val branch = fork("Draft")
        val ours = original.replace("waited", "paced")
        val theirs = original.replace("waited", "rested")
        edit(chapter, ours)
        edit(branch.path, theirs)
        val preview = merge(branch)
        val block = preview.blocks.single()
        assertEquals(BranchBlockKind.CONFLICT, block.kind)
        val request = BranchMergeRequest(
            preview.chapterRevision, preview.branchRevision, preview.baseSha,
            mapOf(block.index to BranchMergeChoice.THEIRS),
        )
        val stale = post("$branches/${branch.id}/merge", JsonInstant.encodeToString(request.copy(branchRevision = preview.chapterRevision)))
            .decode<BranchWriteResult>()
        assertEquals(BranchWriteOutcome.CONFLICT, stale.outcome)
        assertEquals(ours, text(chapter))

        val written = post("$branches/${branch.id}/merge", JsonInstant.encodeToString(request)).decode<BranchWriteResult>()
        assertEquals(BranchWriteOutcome.OK, written.outcome)
        assertEquals(1, written.applied)
        assertEquals(theirs, text(chapter))

        edit(branch.path, original)
        val beforeLock = merge(branch)
        val locked = post("$book/locks/chapter", JsonInstant.encodeToString(BookLockChapterRequest(chapter, beforeLock.chapterRevision)))
            .decode<BookFileLockDto>()
        assertTrue(locked.chapter)
        assertTrue(merge(branch).chapterLocked)
        val replace = replacePreview(branch)
        assertTrue(replace.chapterLocked)
        assertEquals(BranchWriteOutcome.LOCKED, replaceMain(branch, replace).outcome)
        val mergeWhileLocked = BranchMergeRequest(beforeLock.chapterRevision, beforeLock.branchRevision, beforeLock.baseSha, emptyMap())
        assertEquals(
            BranchWriteOutcome.LOCKED,
            post("$branches/${branch.id}/merge", JsonInstant.encodeToString(mergeWhileLocked)).decode<BranchWriteResult>().outcome,
        )
        assertEquals(theirs, text(chapter))

        val kept = versions()
        assertEquals(setOf(beforeLock.baseSha), kept.branchPinned)
        assertEquals(setOf(history.locksOf(workspaceId, chapter)!!.chapter!!.sha), kept.pinned)
        assertTrue(kept.branchPinned.intersect(kept.pinned).isEmpty())
    }

    @Test
    fun `applies selected replacement hits and dismisses the next step`() = withApi {
        edit(chapter, "Mira met Mira.")
        val branch = fork("Draft")
        recordReplace("first", branch.baseAt + 1, branch, "Mira", "Ada")
        recordReplace("second", branch.baseAt + 2, branch, "Ada", "Lea")
        val preview = merge(branch)
        assertEquals(listOf("first", "second"), preview.pendingReplaces.map { it.id })
        assertEquals(listOf(0, 9), preview.pendingReplaces.first().hits.map { it.start })
        val apply = "$branches/${branch.id}/apply-replace"
        post(apply, """{"replaceId":"first","starts":[-1],"branchRevision":"${preview.branchRevision}"}""")
            .assertError(HttpStatusCode.Conflict, "FILE_REVISION_CONFLICT")
        val applied = post(apply, """{"replaceId":"first","starts":[9],"branchRevision":"${preview.branchRevision}"}""")
            .decode<BranchMergeDto>()
        assertEquals("Mira met Ada.", text(branch.path))
        assertEquals("second", applied.pendingReplaces.single().id)
        assertEquals(9, applied.pendingReplaces.single().hits.single().start)
        val dismissed = post("$branches/${branch.id}/dismiss-replace", """{"replaceIds":["second"]}""").decode<BranchMergeDto>()
        assertTrue(dismissed.pendingReplaces.isEmpty())
        assertEquals(applied.branchRevision, dismissed.branchRevision)
        assertEquals("Mira met Ada.", text(branch.path))
    }

    @Test
    fun `applies the entire replacement chain without a replace id`() = withApi {
        val branch = fork("Draft")
        recordReplace("first", branch.baseAt + 1, branch, "Mira", "Ada")
        recordReplace("second", branch.baseAt + 2, branch, "Ada", "Lea")
        val preview = merge(branch)
        assertTrue(preview.canApplyAllReplaces)
        val applied = post("$branches/${branch.id}/apply-replace", """{"all":true,"branchRevision":"${preview.branchRevision}"}""")
            .decode<BranchMergeDto>()
        assertTrue(applied.pendingReplaces.isEmpty())
        assertEquals(original.replace("Mira", "Lea"), text(branch.path))
    }

    @Test
    fun `reload shows damaged table then returns the recovered list`() = withApi {
        val branch = fork("Draft")
        val dir = File(files.parentFile, "history")
        val table = File(dir, "branches.json")
        val saved = table.readText()
        table.writeText("{ broken")
        File(dir, "branches.json.bak").writeText("{ broken")
        assertEquals(listOf(branch.id), list().branches.map { it.id })

        val broken = post("$branches/reload").decode<BranchListDto>()
        assertEquals(BranchListDto(emptyList(), emptyList(), broken = true), broken)
        client.get("$branches/${branch.id}/merge").assertError(HttpStatusCode.ServiceUnavailable, "BRANCH_TABLE_BROKEN")
        table.writeText(saved)
        val recovered = post("$branches/reload").decode<BranchListDto>()
        assertFalse(recovered.broken)
        assertEquals(listOf(branch.id), recovered.branches.map { it.id })
    }

    @Test
    fun `rejects ordinary workspaces malformed requests and refused branch operations`() = withApi {
        val normal = "/api/workspaces/normal/book/branches"
        client.get(normal).assertError(HttpStatusCode.Conflict, "NOT_A_BOOK")
        post(normal, """{"path":"$chapter","name":"Draft"}""").assertError(HttpStatusCode.Conflict, "NOT_A_BOOK")
        post(branches, """{"path":"$chapter"}""").assertError(HttpStatusCode.BadRequest, WEB_ERROR_BAD_REQUEST)
        post(branches, """{"path":"$chapter","name":".invalid"}""").assertError(HttpStatusCode.BadRequest, "BRANCH_INVALID_NAME")

        val branch = fork("Draft")
        post(branches, """{"path":"$chapter","name":"draft"}""").assertError(HttpStatusCode.Conflict, "BRANCH_DUPLICATE_NAME")
        post(branches, """{"path":"$chapter","name":"Lost","versionSha":"${"0".repeat(64)}"}""")
            .assertError(HttpStatusCode.Gone, "BRANCH_VERSION_MISSING")
        val missing = client.get("$branches/unknown/merge")
        assertEquals(HttpStatusCode.NotFound, missing.status)
        val preview = merge(branch)
        post("$branches/${branch.id}/apply-replace", """{"branchRevision":"${preview.branchRevision}","replaceId":""}""")
            .assertError(HttpStatusCode.BadRequest, null)
    }
}
