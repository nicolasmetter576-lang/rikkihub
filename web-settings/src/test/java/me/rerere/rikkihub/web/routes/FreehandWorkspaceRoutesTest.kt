package me.rerere.rikkihub.web.routes

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import io.ktor.client.HttpClient
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import me.rerere.rikkihub.data.ai.tools.WorkspacePersistentBashSessionManager
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.db.dao.WorkspaceDaoUpdateTest.FakeWorkspaceDAO
import me.rerere.rikkihub.data.db.entity.CodemodeMode
import me.rerere.rikkihub.data.db.entity.WorkspaceMode
import me.rerere.rikkihub.data.mutation.MutationRuntime
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.data.workspace.WorkspaceHandleClass
import me.rerere.rikkihub.data.workspace.WorkspaceOperationKind
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.dto.WorkspaceDto
import me.rerere.rikkihub.web.dto.WorkspaceModeChangeConflictDto
import me.rerere.rikkihub.web.dto.WorkspaceModeChangePreflightResponse
import me.rerere.rikkihub.web.installWebApiStatusPages
import me.rerere.workspace.LocalWorkspaceBackend
import me.rerere.workspace.RootfsInstaller
import me.rerere.workspace.WorkspaceManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FreehandWorkspaceRoutesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private inline fun <reified T : Any> unusedService(): T {
        val type = Class.forName("sun.misc.Unsafe")
        val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
        return type.getMethod("allocateInstance", Class::class.java).invoke(unsafe, T::class.java) as T
    }

    private fun withApi(block: suspend HttpClient.(WorkspaceRepository) -> Unit) = testApplication {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val base = tmp.root
            val manager = WorkspaceManager(base)
            val settings = SettingsStore.forTesting(
                PreferenceDataStoreFactory.create(scope = scope) { File(base, "settings.preferences_pb") },
                MutationRuntime(File(base, "mutation"), File(base, "restore.marker")), scope,
            )
            val repo = WorkspaceRepository(
                FakeWorkspaceDAO(), LocalWorkspaceBackend(manager, RootfsInstaller(manager), File(base, "native"), null),
                settings,
            )
            application {
                install(ContentNegotiation) { json(JsonInstant) }
                install(WebSockets)
                installWebApiStatusPages()
                routing {
                    workspaceRoutes(
                        repo, unusedService<WebWorkspaceTerminalManager>(),
                        unusedService<WorkspacePersistentBashSessionManager>(), settings,
                    )
                }
            }
            client.block(repo)
        } finally {
            scope.cancel()
        }
    }

    private suspend fun HttpClient.update(id: String, data: String) = put("/workspaces/$id") {
        contentType(ContentType.Application.Json)
        setBody(data)
    }

    private suspend fun HttpClient.preflight(id: String, data: String) = post("/workspaces/$id/mode-change-preflight") {
        contentType(ContentType.Application.Json)
        setBody(data)
    }

    private suspend inline fun <reified T> HttpResponse.read(expected: HttpStatusCode = HttpStatusCode.OK): T {
        val body = bodyAsText()
        assertEquals(body, expected, status)
        return JsonInstant.decodeFromString<T>(body)
    }

    @Test
    fun `new and legacy clients can create all modes while conflicts are rejected`() = withApi { repo ->
        val cases = listOf(
            """{"bookMode":false,"harnessMinimal":false}""" to "normal",
            """{"bookMode":true}""" to "book",
            """{"harnessMinimal":true}""" to "harness_minimal",
            """{"mode":"freehand","bookMode":false,"harnessMinimal":false}""" to "freehand",
            """{"freehand":true}""" to "freehand",
        )
        for ((index, case) in cases.withIndex()) {
            val (fields, mode) = case
            val row = post("/workspaces") {
                contentType(ContentType.Application.Json)
                setBody("""{"name":"ws-$index",${fields.drop(1)}""")
            }.read<WorkspaceDto>(HttpStatusCode.Created)
            assertEquals(fields, mode, row.mode)
            assertEquals(mode == "freehand", row.freehand)
            assertEquals(mode == "book", row.bookMode)
            assertEquals(mode == "harness_minimal", row.harnessMinimal)
            assertFalse(row.modeConflict)
        }
        val id = repo.list().first().id
        val before = repo.list()
        for (fields in listOf(
            """{"bookMode":true,"harnessMinimal":true}""",
            """{"bookMode":true,"freehand":true}""",
            """{"freehand":true,"harnessMinimal":true}""",
            """{"mode":"freehand","bookMode":true}""",
            """{"mode":"normal","freehand":true}""",
            """{"mode":"future"}""",
        )) {
            assertEquals(fields, HttpStatusCode.BadRequest, post("/workspaces") {
                contentType(ContentType.Application.Json)
                setBody(fields)
            }.status)
            assertEquals(fields, HttpStatusCode.BadRequest, preflight(id, fields).status)
            assertEquals(fields, HttpStatusCode.BadRequest, update(id, fields).status)
        }
        assertEquals(before, repo.list())
    }

    @Test
    fun `rename and legacy double false retain Freehand and saved Codemode`() = withApi { repo ->
        val id = repo.create("Draft", codemodeMode = CodemodeMode.ONLY).id
        val entered = update(id, """{"mode":"freehand","bookMode":false,"harnessMinimal":false}""").read<WorkspaceDto>()
        assertTrue(entered.freehand)
        assertTrue(entered.exposeSkills && entered.exposeUpload && entered.exposeToolOutputs)
        update(id, """{"name":"Renamed"}""").read<WorkspaceDto>()
        val row = update(id, """{"harnessMinimal":false,"bookMode":false}""").read<WorkspaceDto>()
        assertEquals("Renamed", row.name)
        assertEquals("freehand", row.mode)
        assertTrue(row.freehand)
        assertFalse(row.bookMode || row.harnessMinimal)
        assertEquals("only", row.codemodeMode)
        assertEquals(CodemodeMode.OFF, repo.getById(id)!!.effectiveCodemodeMode)
    }

    @Test
    fun `every exit needs a current version even with confirmation and rejects the whole stale form`() = withApi { repo ->
        val row = repo.create("Original", WorkspaceMode.FREEHAND)
        val id = row.id
        val gate = repo.runtimeGate
        val prior = gate.snapshot(id)
        val form = """"name":"Wrong","exposeUpload":true,"toolEnablement":{"bash":false},"confirmModeChange":true"""
        val expected = """"expectedMode":"freehand","expectedUpdatedAt":${row.updatedAt}"""
        for (request in listOf(
            """"mode":"normal"""", """"mode":"book"""", """"mode":"harness_minimal"""",
            """"bookMode":true""", """"harnessMinimal":true""", """"freehand":false""",
            """"mode":"normal","expectedMode":"freehand"""",
            """"mode":"normal","expectedUpdatedAt":${row.updatedAt}""",
            """"mode":"normal","expectedMode":"normal","expectedUpdatedAt":${row.updatedAt}""",
            """"mode":"normal","expectedMode":"freehand","expectedUpdatedAt":1""",
            """"mode":"normal",$expected,"expectedPolicyEpoch":99""",
        )) {
            val result = update(id, "{$request,$form}").read<WorkspaceModeChangeConflictDto>(HttpStatusCode.Conflict)
            assertEquals(request, "WORKSPACE_MODE_STALE_OR_UNCONFIRMED", result.errorCode)
            assertEquals("freehand", result.preflight.currentMode)
            assertEquals(row.updatedAt, result.preflight.currentUpdatedAt)
            assertEquals(prior.epochs.policyEpoch, result.preflight.currentPolicyEpoch)
            assertEquals(request, row, repo.getById(id))
            assertEquals(request, prior.epochs, gate.currentEpochs(id))
        }
    }

    @Test
    fun `confirmed exits via old and new fields honor the version returned by preflight`() = withApi { repo ->
        val id = repo.create("Switch", WorkspaceMode.FREEHAND).id
        for ((target, mode) in listOf(
            """"mode":"normal"""" to "normal", """"mode":"book"""" to "book",
            """"mode":"harness_minimal"""" to "harness_minimal", """"freehand":false""" to "normal",
            """"bookMode":true""" to "book", """"harnessMinimal":true""" to "harness_minimal",
        )) {
            val check = preflight(id, "{$target}").read<WorkspaceModeChangePreflightResponse>()
            assertEquals("freehand", check.currentMode)
            assertFalse(check.requiresConfirmation)
            val body = """{$target,"expectedMode":"${check.currentMode}","expectedUpdatedAt":${check.currentUpdatedAt},
                "expectedPolicyEpoch":${check.currentPolicyEpoch}}"""
            val changed = update(id, body).read<WorkspaceDto>()
            assertEquals(target, mode, changed.mode)
            assertFalse(changed.freehand)
            update(id, """{"freehand":true}""").read<WorkspaceDto>()
        }
    }

    @Test
    fun `new optional expectations protect legacy switches and entry after concurrent changes`() = withApi { repo ->
        val row = repo.create("Original")
        val id = row.id
        repo.rename(id, "Updated")
        val updated = repo.getById(id)!!
        for (target in listOf("book", "freehand")) {
            for (expected in listOf(
                """"expectedMode":"book"""", """"expectedUpdatedAt":${row.updatedAt}""", """"expectedPolicyEpoch":0""",
            )) {
                val result = update(id, """{"mode":"$target","name":"Lost",$expected}""")
                    .read<WorkspaceModeChangeConflictDto>(HttpStatusCode.Conflict)
                assertEquals("WORKSPACE_MODE_STALE_OR_UNCONFIRMED", result.errorCode)
                assertEquals(updated.updatedAt, result.preflight.currentUpdatedAt)
                assertEquals(updated, repo.getById(id))
            }
        }
        for (invalid in listOf(
            """"expectedUpdatedAt":"123"""", """"expectedPolicyEpoch":0.5""", """"expectedMode":"future"""",
            """"mode":"freehand","freehand":false""", """"freehand":"true"""",
        )) assertEquals(invalid, HttpStatusCode.BadRequest, update(id, """{"name":"Bad",$invalid}""").status)
        assertEquals(updated, repo.getById(id))
        assertTrue(update(id, """{"bookMode":true}""").read<WorkspaceDto>().bookMode)
        assertTrue(update(id, """{"harnessMinimal":true}""").read<WorkspaceDto>().harnessMinimal)
    }

    @Test
    fun `execution started after idle preflight requires confirmation in both directions`() = withApi { repo ->
        val id = repo.create("Active", codemodeMode = CodemodeMode.ONLY).id
        for (mode in listOf("freehand", "normal")) coroutineScope {
            val check = preflight(id, """{"mode":"$mode"}""").read<WorkspaceModeChangePreflightResponse>()
            assertFalse(check.requiresConfirmation)
            val entered = CompletableDeferred<Unit>()
            val job = launch(Dispatchers.IO) {
                repo.runtimeGate.withOperation(
                    id, WorkspaceOperationKind.TOOL, handleClass = WorkspaceHandleClass.MODEL_EXECUTION,
                ) {
                    entered.complete(Unit)
                    awaitCancellation()
                }
            }
            entered.await()
            try {
                val before = repo.getById(id)
                val body = """"mode":"$mode","expectedMode":"${check.currentMode}","expectedUpdatedAt":${check.currentUpdatedAt}"""
                val conflict = update(id, """{$body,"name":"Partial"}""")
                    .read<WorkspaceModeChangeConflictDto>(HttpStatusCode.Conflict)
                assertEquals("MODE_CHANGE_CONFIRMATION_REQUIRED", conflict.errorCode)
                assertTrue(conflict.preflight.hasActiveModelExecution)
                assertEquals(before, repo.getById(id))
                assertTrue(job.isActive)
                if (mode == "normal") {
                    val paused = preflight(id, """{"codemodeMode":"off"}""").read<WorkspaceModeChangePreflightResponse>()
                    assertFalse(paused.requiresConfirmation)
                }
                val saved = update(id, """{$body,"confirmModeChange":true}""").read<WorkspaceDto>()
                assertEquals(mode, saved.mode)
            } finally {
                job.cancel()
                job.join()
            }
        }
    }
}
