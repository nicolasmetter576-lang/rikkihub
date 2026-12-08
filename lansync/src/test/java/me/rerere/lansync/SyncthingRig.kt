package me.rerere.lansync

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import java.io.File
import java.net.ServerSocket
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.util.UUID

/**
 * A throwaway Syncthing for tests: its own home (and `HOME`) in a temp directory, loopback only, no discovery,
 * relays, NAT or reporting. Tests that use it are skipped when the binary isn't there; set `LANSYNC_SYNCTHING`, or
 * keep one under `debug-artifacts/lansync/dist/`.
 */
class SyncthingRig private constructor(
    private val home: File,
    private val process: Process,
    private val apiPort: Int,
    val listenPort: Int,
    private val apiKey: String,
) : AutoCloseable {
    private val http = HttpClient.newHttpClient()

    val deviceId: DeviceId by lazy { DeviceId.parse(get("/rest/system/status").jsonObject.string("myID")) }

    val log: File get() = File(home, "syncthing.log")

    fun addDevice(id: DeviceId, name: String, address: String = "dynamic") {
        post("/rest/config/devices", """{"deviceID":"$id","name":"$name","addresses":["$address"]}""")
    }

    /** Shares folder [id] at [path] with [devices]; no watcher and an hourly rescan, so tests scan explicitly. */
    fun addFolder(id: String, path: File, devices: List<DeviceId>, type: String = "sendreceive", paused: Boolean = false) {
        val json = buildJsonObject {
            put("id", id)
            put("label", id)
            put("path", path.absolutePath)
            put("type", type)
            put("paused", paused)
            put("rescanIntervalS", 3600)
            put("fsWatcherEnabled", false)
            putJsonArray("devices") { (devices + deviceId).forEach { add(buildJsonObject { put("deviceID", it.toString()) }) } }
        }
        post("/rest/config/folders", json.toString())
    }

    /** Scans and waits for the scan to finish. */
    fun scan(folder: String) {
        post("/rest/db/scan?folder=$folder", "")
    }

    fun pauseDevice(id: DeviceId, paused: Boolean) {
        patch("/rest/config/devices/$id", """{"paused":$paused}""")
    }

    fun pauseFolder(id: String, paused: Boolean) {
        patch("/rest/config/folders/$id", """{"paused":$paused}""")
    }

    /** `/rest/db/completion` of [device] for [folder]: completion, needItems, needDeletes, ... */
    fun completion(folder: String, device: DeviceId): JsonObject = get("/rest/db/completion?folder=$folder&device=$device").jsonObject

    fun folderStatus(folder: String): JsonObject = get("/rest/db/status?folder=$folder").jsonObject

    fun file(folder: String, name: String): JsonObject =
        get("/rest/db/file?folder=$folder&file=${URLEncoder.encode(name, Charsets.UTF_8).replace("+", "%20")}").jsonObject

    /** Bytes Syncthing has sent to [id] over all connections so far. */
    fun outBytes(id: DeviceId): Long = get("/rest/system/connections").jsonObject["connections"]?.jsonObject?.get(id.toString())
        ?.jsonObject?.get("outBytesTotal")?.jsonPrimitive?.long ?: 0

    fun isConnected(id: DeviceId): Boolean {
        val connections = get("/rest/system/connections").jsonObject["connections"]?.jsonObject ?: return false
        return connections[id.toString()]?.jsonObject?.get("connected")?.jsonPrimitive?.boolean == true
    }

    fun awaitConnected(id: DeviceId, timeoutMs: Long = 15_000): Boolean = poll(timeoutMs) { isConnected(id) }

    fun get(path: String): JsonElement = Json.parseToJsonElement(send(request(path).GET()))

    fun post(path: String, json: String): String =
        send(request(path).header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(json)))

    fun delete(path: String): String = send(request(path).DELETE())

    fun patch(path: String, json: String): String =
        send(request(path).header("Content-Type", "application/json").method("PATCH", HttpRequest.BodyPublishers.ofString(json)))

    override fun close() {
        runCatching { post("/rest/system/shutdown", "") }
        if (!process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) process.destroyForcibly().waitFor()
        home.deleteRecursively()
    }

    private fun request(path: String) =
        HttpRequest.newBuilder(URI("http://127.0.0.1:$apiPort$path")).header("X-API-Key", apiKey)

    private fun send(builder: HttpRequest.Builder): String {
        val response = http.send(builder.build(), HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() in 200..299) { "${response.statusCode()}: ${response.body()}" }
        return response.body()
    }

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content

    companion object {
        private val binary: File? = (System.getenv("LANSYNC_SYNCTHING")
            ?: "../../../debug-artifacts/lansync/dist/syncthing-linux-amd64-v2.1.7/syncthing")
            .let(::File).takeIf { it.canExecute() }

        /**
         * Starts one, or skips the calling test when there is no Syncthing binary. With [localAnnouncePort] it does
         * local discovery on that port and listens on all interfaces, since it never announces loopback addresses.
         */
        fun start(localAnnouncePort: Int? = null): SyncthingRig {
            assumeTrue("no Syncthing binary (set LANSYNC_SYNCTHING)", binary != null)
            val home = Files.createTempDirectory("lansync-st").toFile()
            val run = { args: List<String> ->
                ProcessBuilder(listOf(binary!!.absolutePath) + args)
                    .apply { environment()["HOME"] = home.absolutePath }
                    .redirectErrorStream(true)
                    .redirectOutput(ProcessBuilder.Redirect.appendTo(File(home, "syncthing.log")))
                    .start()
            }
            val st = File(home, "st")
            check(run(listOf("generate", "--home", st.path, "--no-port-probing")).waitFor() == 0) {
                File(home, "syncthing.log").readText()
            }
            val apiPort = freePort()
            val listenPort = freePort()
            val apiKey = UUID.randomUUID().toString()
            val config = File(st, "config.xml")
            val listenHost = if (localAnnouncePort == null) "127.0.0.1" else "0.0.0.0"
            var text = config.readText()
                .replace("<listenAddress>default</listenAddress>", "<listenAddress>tcp://$listenHost:$listenPort</listenAddress>")
                .replace(Regex("<(globalAnnounceEnabled|localAnnounceEnabled|relaysEnabled|natEnabled|startBrowser|crashReportingEnabled)>true<"), "<$1>false<")
                .replace("<urAccepted>0</urAccepted>", "<urAccepted>-1</urAccepted>")
                .replace(Regex("<reconnectionIntervalS>\\d+<"), "<reconnectionIntervalS>2<")
            if (localAnnouncePort != null) {
                text = text
                    .replace("<localAnnounceEnabled>false<", "<localAnnounceEnabled>true<")
                    .replace("<localAnnouncePort>21027<", "<localAnnouncePort>$localAnnouncePort<")
                    .replace("[ff12::8384]:21027<", "[ff12::8384]:$localAnnouncePort<")
            }
            config.writeText(text)
            val process = run(
                listOf(
                    "serve", "--home", st.path, "--no-browser", "--no-upgrade", "--no-restart",
                    "--gui-address=http://127.0.0.1:$apiPort", "--gui-apikey=$apiKey",
                ),
            )
            val rig = SyncthingRig(home, process, apiPort, listenPort, apiKey)
            val up = poll(20_000) { process.isAlive && runCatching { rig.get("/rest/system/status") }.isSuccess }
            if (!up) {
                val log = rig.log.readText()
                rig.close()
                error("Syncthing did not come up:\n$log")
            }
            return rig
        }

        fun freePort(): Int = ServerSocket(0).use { it.localPort }

        fun poll(timeoutMs: Long, condition: () -> Boolean): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (condition()) return true
                Thread.sleep(200)
            }
            return condition()
        }
    }
}
