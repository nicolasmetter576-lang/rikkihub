package me.rerere.rikkihub.web.routes

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import me.rerere.rikkihub.data.ai.tools.WorkspacePersistentBashSessionManager
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDAO
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.dto.WorkspaceFileListResponse
import me.rerere.rikkihub.web.installWebApiStatusPages
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import me.rerere.workspace.WorkspaceShellStatus
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.lang.reflect.Proxy

class WorkspaceFilesRoutesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun withApi(block: suspend HttpClient.() -> Unit) = testApplication {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val base = tmp.root
            val manager = WorkspaceManager(base)
            val workspaces = listOf("book", "normal").associateWith { id ->
                manager.ensureWorkspace(id)
                val files = manager.filesDir(id)
                File(files, ".book/branches").mkdirs()
                File(files, "drafts/.book").mkdirs()
                File(files, "chapter.md").writeText("chapter")
                File(manager.linuxDir(id), ".book").mkdirs()
                WorkspaceEntity(
                    id = id, name = id, root = id, shellStatus = WorkspaceShellStatus.DISABLED.name,
                    createdAt = 1, updatedAt = 1, bookMode = id == "book",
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
            val repository = WorkspaceRepository(dao, LocalWorkspaceBackend(manager, RootfsInstaller(manager), File("/nonexistent-native"), null), settings)
            val terminal = unusedService<WebWorkspaceTerminalManager>()
            val bash = unusedService<WorkspacePersistentBashSessionManager>()
            application {
                install(ContentNegotiation) { json(JsonInstant) }
                install(WebSockets)
                installWebApiStatusPages()
                routing { route("/api") { workspaceRoutes(repository, terminal, bash, settings) } }
            }
            client.block()
        } finally {
            scope.cancel()
        }
    }

    private inline fun <reified T : Any> unusedService(): T {
        val unsafeClass = Class.forName("sun.misc.Unsafe")
        val unsafe = unsafeClass.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return unsafeClass.getMethod("allocateInstance", Class::class.java).invoke(unsafe, T::class.java) as T
    }

    private suspend fun HttpClient.names(id: String, query: String = ""): Set<String> {
        val response = get("/api/workspaces/$id/files$query")
        val body = response.bodyAsText()
        assertEquals(body, HttpStatusCode.OK, response.status)
        return JsonInstant.decodeFromString<WorkspaceFileListResponse>(body).entries.map { it.name }.toSet()
    }

    @Test
    fun `book files root hides the book directory`() = withApi {
        assertEquals(setOf("chapter.md", "drafts"), names("book", "?area=FILES"))
    }

    @Test
    fun `ordinary workspace files root shows the book directory`() = withApi {
        assertEquals(setOf(".book", "chapter.md", "drafts"), names("normal"))
    }

    @Test
    fun `book workspace subdirectories and Linux root show the book directory`() = withApi {
        assertEquals(setOf(".book"), names("book", "?area=FILES&path=drafts"))
        assertEquals(setOf("branches"), names("book", "?area=FILES&path=.book"))
        assertEquals(setOf(".book"), names("book", "?area=LINUX"))
    }
}
