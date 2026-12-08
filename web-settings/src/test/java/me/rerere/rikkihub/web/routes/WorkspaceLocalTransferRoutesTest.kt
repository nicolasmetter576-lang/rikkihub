package me.rerere.rikkihub.web.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets
import io.ktor.utils.io.readUTF8Line
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.rikkihub.data.ai.tools.WorkspacePersistentBashSessionManager
import me.rerere.rikkihub.data.workspace.LocalConversionRig
import me.rerere.rikkihub.data.workspace.WorkspaceTransferState
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.dto.WorkspaceRemoteStatusResponse
import me.rerere.rikkihub.web.installWebApiStatusPages
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File

/** The Web convert / sync-back / reconnect routes over the real conversion service, SFTP server and directories. */
class WorkspaceLocalTransferRoutesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val timeout: Timeout = Timeout.seconds(120)

    private lateinit var rig: LocalConversionRig

    @Before
    fun setUp() {
        rig = LocalConversionRig(tmp.root)
    }

    @After
    fun tearDown() = rig.close()

    private fun routesTest(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        val testContext = object : android.content.ContextWrapper(null) {
            override fun getFilesDir(): File = tmp.root
            override fun getCacheDir(): File = tmp.root
            override fun getApplicationContext(): android.content.Context = this
        }
        application {
            install(ContentNegotiation) { json(JsonInstant) }
            install(WebSockets)
            install(SSE)
            installWebApiStatusPages()
            routing {
                route("/api") {
                    workspaceRoutes(
                        rig.repository,
                        WebWorkspaceTerminalManager(testContext, rig.repository),
                        WorkspacePersistentBashSessionManager(testContext, rig.repository, rig.backend),
                        rig.settingsStore,
                        localConversion = rig.conversion,
                    )
                }
            }
        }
        block()
    }

    private suspend fun HttpClient.postJson(path: String, body: String) = post(path) {
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private suspend fun HttpClient.remoteStatus() =
        JsonInstant.decodeFromString<WorkspaceRemoteStatusResponse>(get("/api/workspaces/w/remote").bodyAsText())

    private fun errorCode(body: String) = JsonInstant.parseToJsonElement(body).jsonObject["errorCode"]?.jsonPrimitive?.content

    @Test
    fun `conversion over HTTP reports its result on the events stream and the remote card shows it converted`() = routesTest {
        rig.remoteWorkspace()
        rig.pcFile("a.md", "from PC")
        rig.pcFile("node_modules/x/index.js", "dep")

        val preflight = JsonInstant.parseToJsonElement(client.post("/api/workspaces/w/convert-local/preflight").bodyAsText()).jsonObject
        assertEquals(1, preflight.getValue("fileCount").jsonPrimitive.content.toInt())
        assertEquals("node_modules", preflight.getValue("nodeModulesDirs").jsonArray.single().jsonPrimitive.content)

        assertEquals(HttpStatusCode.Accepted, client.postJson("/api/workspaces/w/convert-local/start", """{"excludeNodeModules":true}""").status)

        val done = client.prepareGet("/api/workspaces/w/convert-local/events").execute { response ->
            val channel = response.bodyAsChannel()
            withTimeout(60_000) {
                var state: WorkspaceTransferState? = null
                while (state?.status != WorkspaceTransferState.Status.DONE) {
                    val line = channel.readUTF8Line() ?: break
                    if (line.startsWith("data: ") && line != "data: null") state = JsonInstant.decodeFromString(line.removePrefix("data: "))
                }
                state
            }
        }
        assertEquals(1, done?.conversion?.downloadedFiles)
        assertEquals("from PC", File(rig.files(), "a.md").readText())
        assertFalse(File(rig.files(), "node_modules").exists())

        val status = client.remoteStatus()
        assertFalse(status.enabled)
        assertTrue(status.converted)
        assertEquals(HttpStatusCode.NotFound, client.get("/api/workspaces/missing/convert-local/events").status)
    }

    @Test
    fun `sync back previews and runs once, a reused preview id or an unknown mode is refused`() = routesTest {
        rig.remoteWorkspace()
        rig.pcFile("a.md", "from PC")
        rig.convert()
        rig.conversion.clearFinished("w")
        rig.phoneEdit("a.md", "edited on phone")

        val bogus = client.postJson("/api/workspaces/w/pushback/preview", """{"mode":"everything"}""")
        assertEquals(HttpStatusCode.BadRequest, bogus.status)

        val preview = JsonInstant.parseToJsonElement(
            client.postJson("/api/workspaces/w/pushback/preview", """{"mode":"sync_only"}""").bodyAsText(),
        ).jsonObject
        val item = preview.getValue("items").jsonArray.single().jsonObject
        assertEquals("UPLOAD_MODIFIED", item.getValue("action").jsonPrimitive.content)
        val previewId = preview.getValue("previewId").jsonPrimitive.content

        val start = """{"previewId":"$previewId","unchecked":[]}"""
        assertEquals(HttpStatusCode.Accepted, client.postJson("/api/workspaces/w/pushback/start", start).status)
        val report = checkNotNull(rig.awaitDone().pushback)
        assertEquals(0, report.failedCount)
        assertEquals("edited on phone", File(rig.pc, "a.md").readText())

        val again = client.postJson("/api/workspaces/w/pushback/start", start)
        assertEquals(HttpStatusCode.Conflict, again.status)
        assertEquals("PREVIEW_EXPIRED", errorCode(again.bodyAsText()))
        assertEquals(HttpStatusCode.NoContent, client.delete("/api/workspaces/w/pushback").status)
        assertEquals(null, rig.conversion.state("w"))
    }

    @Test
    fun `reconnect stops at phone changes unless skipped, and then keeps the phone copy`() = routesTest {
        rig.remoteWorkspace()
        rig.pcFile("a.md", "from PC")
        rig.convert()
        rig.phoneEdit("notes.md", "only on the phone")

        val refused = client.postJson("/api/workspaces/w/remote/reconnect", "{}")
        assertEquals(HttpStatusCode.Conflict, refused.status)
        assertEquals("LOCAL_CHANGES", errorCode(refused.bodyAsText()))
        assertFalse(client.remoteStatus().enabled)

        assertEquals(HttpStatusCode.NoContent, client.postJson("/api/workspaces/w/remote/reconnect", """{"skipPushback":true}""").status)
        assertTrue(client.remoteStatus().enabled)
        assertEquals("only on the phone", File(rig.files(), "notes.md").readText())
        assertFalse(File(rig.pc, "notes.md").exists())
    }

    @Test
    fun `reconnect without phone changes drops the phone copy`() = routesTest {
        rig.remoteWorkspace()
        rig.pcFile("a.md", "from PC")
        rig.convert()

        assertEquals(HttpStatusCode.NoContent, client.postJson("/api/workspaces/w/remote/reconnect", "{}").status)
        assertTrue(client.remoteStatus().enabled)
        assertTrue(rig.files().list().isNullOrEmpty())
        assertFalse(client.remoteStatus().converted)
    }
}
