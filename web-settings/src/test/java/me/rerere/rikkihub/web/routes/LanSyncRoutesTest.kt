package me.rerere.rikkihub.web.routes

import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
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
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import me.rerere.lansync.Identity
import me.rerere.rikkihub.data.db.dao.LanSyncDAO
import me.rerere.rikkihub.data.db.entity.LanSyncDeviceEntity
import me.rerere.rikkihub.data.db.entity.LanSyncFolderEntity
import me.rerere.rikkihub.data.db.entity.LanSyncMetaEntity
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.workspace.WorkspaceShellStatus
import me.rerere.rikkihub.data.lansync.LanSyncManager
import me.rerere.rikkihub.data.workspace.LocalConversionRig
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.web.installWebApiStatusPages
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.rules.Timeout
import java.io.File

/** The Web LAN sync routes over the real [LanSyncManager] (engine not started), an in-memory DAO and real workspace directories. */
class LanSyncRoutesTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val timeout: Timeout = Timeout.seconds(60)

    private lateinit var rig: LocalConversionRig
    private lateinit var lanSync: LanSyncManager
    private val peer = Identity.generate().deviceId.toString()

    @Before
    fun setUp() = runBlocking {
        rig = LocalConversionRig(tmp.root)
        val dao = FakeLanSyncDAO()
        dao.upsertMeta(LanSyncMetaEntity(localDeviceId = "ME"))
        val context = object : android.content.ContextWrapper(null) {
            override fun getNoBackupFilesDir(): File = File(tmp.root, "nobackup")
        }
        lanSync = LanSyncManager(context, dao, rig.dao, rig.manager, rig.history, rig.scope)
        rig.dao.insert(
            WorkspaceEntity(id = "l", name = "Notes", root = "l", createdAt = 1, updatedAt = 1, shellStatus = WorkspaceShellStatus.DISABLED.name),
        )
        rig.manager.ensureWorkspace("l")
        Unit
    }

    @After
    fun tearDown() = rig.close()

    private fun routesTest(block: suspend ApplicationTestBuilder.() -> Unit) = testApplication {
        application {
            install(ContentNegotiation) { json(JsonInstant) }
            install(SSE)
            installWebApiStatusPages()
            routing { route("/api") { lanSyncRoutes(lanSync, rig.repository) } }
        }
        block()
    }

    private suspend fun HttpClient.send(method: String, path: String, body: String = "{}") = when (method) {
        "POST" -> post(path) { contentType(ContentType.Application.Json); setBody(body) }
        else -> put(path) { contentType(ContentType.Application.Json); setBody(body) }
    }

    private fun json(text: String): JsonObject = JsonInstant.parseToJsonElement(text).jsonObject

    @Test
    fun `settings and pairing - a malformed device ID is a bad request, a valid one is paired with dynamic discovery`() = routesTest {
        val settings = json(client.send("PUT", "/api/lansync/settings", """{"enabled":true,"deviceName":" Phone "}""").bodyAsText())
        assertEquals("true", settings.getValue("settings").jsonObject.getValue("enabled").jsonPrimitive.content)
        assertEquals("Phone", settings.getValue("settings").jsonObject.getValue("deviceName").jsonPrimitive.content)

        assertEquals(HttpStatusCode.BadRequest, client.send("POST", "/api/lansync/devices/NOT-AN-ID", """{"name":"PC"}""").status)
        assertEquals(HttpStatusCode.NoContent, client.send("POST", "/api/lansync/devices/$peer", """{"name":"PC"}""").status)
        val devices = JsonInstant.parseToJsonElement(client.get("/api/lansync/devices").bodyAsText()).jsonArray
        assertEquals(peer, devices.single().jsonObject.getValue("id").jsonPrimitive.content)
        assertEquals("dynamic", devices.single().jsonObject.getValue("addresses").jsonArray.single().jsonPrimitive.content)
        assertEquals("false", devices.single().jsonObject.getValue("online").jsonPrimitive.content)
    }

    @Test
    fun `a workspace is shared, configured within the allowed values, and unshared`() = routesTest {
        assertEquals("null", json(client.get("/api/workspaces/l/lansync").bodyAsText()).getValue("folder").toString())
        val shared = json(client.send("POST", "/api/workspaces/l/lansync").bodyAsText())
        val folderId = shared.getValue("folder").jsonObject.getValue("folderId").jsonPrimitive.content
        assertTrue(folderId, Regex("[a-z2-7]{5}-[a-z2-7]{5}").matches(folderId))

        val updated = json(
            client.send("PUT", "/api/workspaces/l/lansync", """{"syncMode":"scheduled","syncIntervalMinutes":60,"devices":["$peer"],"type":"receive_only"}""").bodyAsText(),
        ).getValue("folder").jsonObject
        assertEquals("scheduled", updated.getValue("syncMode").jsonPrimitive.content)
        assertEquals("60", updated.getValue("syncIntervalMinutes").jsonPrimitive.content)
        assertEquals(peer, updated.getValue("devices").jsonArray.single().jsonPrimitive.content)
        assertEquals("receive_only", updated.getValue("type").jsonPrimitive.content)

        assertEquals(HttpStatusCode.BadRequest, client.send("PUT", "/api/workspaces/l/lansync", """{"syncIntervalMinutes":7}""").status)
        assertEquals(HttpStatusCode.BadRequest, client.send("PUT", "/api/workspaces/l/lansync", """{"syncMode":"hourly"}""").status)
        assertEquals(HttpStatusCode.BadRequest, client.send("PUT", "/api/workspaces/l/lansync", """{"devices":["nope"]}""").status)

        assertEquals("l", json(client.get("/api/lansync/settings").bodyAsText()).getValue("sharedWorkspaceIds").jsonArray.single().jsonPrimitive.content)

        assertEquals(HttpStatusCode.NoContent, client.delete("/api/workspaces/l/lansync").status)
        assertEquals("null", json(client.get("/api/workspaces/l/lansync").bodyAsText()).getValue("folder").toString())
        assertTrue(json(client.get("/api/lansync/settings").bodyAsText()).getValue("sharedWorkspaceIds").jsonArray.isEmpty())
    }

    @Test
    fun `a PC-bound workspace cannot be shared`() = routesTest {
        rig.remoteWorkspace()
        assertEquals(HttpStatusCode.BadRequest, client.send("POST", "/api/workspaces/w/lansync").status)
    }

    @Test
    fun `conflict copies are listed and a sync backup is restored to its path`() = routesTest {
        client.send("POST", "/api/workspaces/l/lansync")
        val files = rig.manager.filesDir("l")
        File(files, "notes").mkdirs()
        File(files, "notes/a.sync-conflict-20261208-120803-MFRGGZD.txt").writeText("theirs")
        File(rig.manager.workspaceDir("l"), "sync-versions/notes").mkdirs()
        File(rig.manager.workspaceDir("l"), "sync-versions/notes/b~20261208-120000.txt").writeText("old b")

        assertEquals(
            "notes/a.sync-conflict-20261208-120803-MFRGGZD.txt",
            JsonInstant.parseToJsonElement(client.get("/api/workspaces/l/lansync/conflicts").bodyAsText()).jsonArray.single().jsonPrimitive.content,
        )
        assertEquals("1", json(client.get("/api/workspaces/l/lansync").bodyAsText()).getValue("conflicts").jsonPrimitive.content)

        val version = JsonInstant.parseToJsonElement(client.get("/api/workspaces/l/lansync/versions").bodyAsText()).jsonArray.single().jsonObject
        assertEquals("notes/b.txt", version.getValue("path").jsonPrimitive.content)
        val name = version.getValue("name").jsonPrimitive.content
        assertEquals(HttpStatusCode.NoContent, client.send("POST", "/api/workspaces/l/lansync/versions/restore", """{"name":"$name"}""").status)
        assertEquals("old b", File(files, "notes/b.txt").readText())
        assertEquals(HttpStatusCode.BadRequest, client.send("POST", "/api/workspaces/l/lansync/versions/restore", """{"name":"../../escape~20261208-120000.txt"}""").status)
    }

    private class FakeLanSyncDAO : LanSyncDAO {
        private val meta = MutableStateFlow<LanSyncMetaEntity?>(null)
        private val devices = MutableStateFlow<List<LanSyncDeviceEntity>>(emptyList())
        private val folders = MutableStateFlow<List<LanSyncFolderEntity>>(emptyList())

        override fun observeMeta(): Flow<LanSyncMetaEntity?> = meta
        override suspend fun getMeta() = meta.value
        override suspend fun upsertMeta(meta: LanSyncMetaEntity) { this.meta.value = meta }
        override fun observeDevices(): Flow<List<LanSyncDeviceEntity>> = devices
        override suspend fun getDevices() = devices.value
        override suspend fun getDevice(deviceId: String) = devices.value.firstOrNull { it.deviceId == deviceId }
        override suspend fun upsertDevice(device: LanSyncDeviceEntity) { devices.value = devices.value.filter { it.deviceId != device.deviceId } + device }
        override suspend fun deleteDevice(deviceId: String) { devices.value = devices.value.filter { it.deviceId != deviceId } }
        override fun observeFolders(): Flow<List<LanSyncFolderEntity>> = folders
        override suspend fun getFolders() = folders.value
        override suspend fun getFolderByWorkspace(workspaceId: String) = folders.value.firstOrNull { it.workspaceId == workspaceId }
        override suspend fun getFolder(folderId: String) = folders.value.firstOrNull { it.folderId == folderId }
        override suspend fun upsertFolder(folder: LanSyncFolderEntity) { folders.value = folders.value.filter { it.folderId != folder.folderId } + folder }
        override suspend fun deleteFolder(folderId: String) { folders.value = folders.value.filter { it.folderId != folderId } }
        override suspend fun setLastSynced(folderId: String, at: Long) { folders.value = folders.value.map { if (it.folderId == folderId) it.copy(lastSyncedAt = at) else it } }
        override suspend fun pauseWorkspace(workspaceId: String) { folders.value = folders.value.map { if (it.workspaceId == workspaceId) it.copy(paused = true) else it } }
        override suspend fun clearFolders() { folders.value = emptyList() }
        override suspend fun clearDevices() { devices.value = emptyList() }
    }
}
