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

    private val dao = FakeWorkspaceDAO()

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
                dao, LocalWorkspaceBackend(manager, RootfsInstaller(manager), File(base, "native"), null),
                settings,
            )
            application {
                install(ContentNegotiation) { json(JsonInstant) }
                install(WebSockets)
                installWebApiStatusPages()
                routing {
                    workspaceRoutes(
                        repo, unusedService<WebWorkspaceTerminalManager>(),
                        settings,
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
            """{"bookMode":true}""" to "normal",
            """{"harnessMinimal":true}""" to "normal",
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
        }
        val id = repo.list().first().id
        val before = repo.list()
        for (fields in listOf(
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
    fun legacyEditorReleasesOnlyRestrictionsInheritedFromTheCombinedSwitch() = withApi { repo ->
        val id = repo.create("old").id
        val settings = """{"workspace_write_file":true,"workspace_edit_file":false,"str_replace_editor":false}"""
        val approvals = """{"workspace_write_file":false,"workspace_edit_file":true,"str_replace_editor":true}"""
        val saved = JsonInstant.encodeToString(mapOf("mode" to "HARNESS_MINIMAL", "enablement" to settings, "approvals" to approvals))
        val original = requireNotNull(repo.getById(id))
        val migrated = original.copy(
            previousWorkspaceConfig = saved,
            toolEnablement = """{"workspace_read_file":false,"workspace_write_file":false,"workspace_edit_file":false}""",
            toolApprovals = """{"workspace_read_file":true,"workspace_write_file":true,"workspace_edit_file":true}""",
        )
        dao.deleteById(id)
        dao.insert(migrated)
        val updated = update(id, """{"expectedMode":"harness_minimal","toolEnablement":{"str_replace_editor":true},
            "toolApprovals":{"str_replace_editor":false}}""").read<WorkspaceDto>()
        val enabled = requireNotNull(updated.toolEnablement)
        for (key in listOf("workspace_read_file", "workspace_write_file")) {
            assertEquals(true, enabled[key])
            assertEquals(false, updated.toolApprovals[key])
        }
        assertEquals(false, enabled["workspace_edit_file"])
        assertEquals(true, updated.toolApprovals["workspace_edit_file"])
    }

    @Test
    fun legacySingleSwitchPutsUseExpectedModeAndKeepIndividualRestrictions() = withApi { repo ->
        val id = repo.create("old").id
        repo.applyConfigPatch(id) { it.copy(
            toolEnablement = """{"workspace_shell":true,"workspace_write_file":false,"workspace_edit_file":false,"plugin":{"sys":33}}""",
            toolApprovals = """{"workspace_shell":false,"workspace_write_file":true,"workspace_edit_file":true}""",
        ) }
        suspend fun put(field: String, key: String, value: Boolean, mode: String = "harness_minimal"): WorkspaceDto {
            val current = requireNotNull(repo.getById(id))
            return update(id, """{"$field":{"$key":$value},"expectedMode":"$mode","expectedUpdatedAt":${current.updatedAt}}""")
                .read<WorkspaceDto>()
        }
        assertEquals(false, put("toolEnablement", "bash", false).toolEnablement?.get("workspace_shell"))
        assertEquals(true, put("toolApprovals", "bash", true).toolApprovals["workspace_shell"])
        val enabled = requireNotNull(put("toolEnablement", "str_replace_editor", true).toolEnablement)
        val approvals = put("toolApprovals", "str_replace_editor", false).toolApprovals
        for (key in listOf("workspace_write_file", "workspace_edit_file")) {
            assertEquals(false, enabled[key])
            assertEquals(true, approvals[key])
        }
        assertFalse("bash" in enabled || "bash" in approvals)
        assertEquals(true, enabled["workspace_read_file"])
        assertEquals(false, approvals["workspace_read_file"])
        assertEquals(true, put("toolEnablement", "workspace_edit_file", true, "normal").toolEnablement?.get("workspace_edit_file"))
        assertEquals(false, put("toolApprovals", "workspace_write_file", false, "normal").toolApprovals["workspace_write_file"])
        assertTrue(requireNotNull(repo.getById(id)).toolEnablement.contains(""""plugin":{"sys":33}"""))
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
            """"mode":"normal"""" to "normal", """"mode":"book"""" to "normal",
            """"mode":"harness_minimal"""" to "normal", """"freehand":false""" to "normal",
            """"bookMode":true""" to "normal", """"harnessMinimal":true""" to "normal",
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
                """"expectedMode":"freehand"""", """"expectedUpdatedAt":${row.updatedAt}""", """"expectedPolicyEpoch":0""",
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
        assertEquals("normal", update(id, """{"bookMode":true}""").read<WorkspaceDto>().mode)
        assertEquals("normal", update(id, """{"harnessMinimal":true}""").read<WorkspaceDto>().mode)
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
