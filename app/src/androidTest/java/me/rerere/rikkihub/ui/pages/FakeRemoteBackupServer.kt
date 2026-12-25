package me.rerere.rikkihub.ui.pages

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

/**
 * 进程内假远端，同一端口同时应答 WebDAV 和 S3（路径样式）。第一段路径是目录名或桶名，只绑本机。
 * 每次回应后都关闭连接：复用的连接断开时网络库会自己重发，请求次数就数不准了。
 */
internal class FakeRemoteBackupServer : Closeable {
    class Request(val method: String, val path: String, val query: Map<String, String>, val depth: String?) {
        override fun toString() = "$method $path"
    }

    class Reply(val status: Int, val body: ByteArray = ByteArray(0)) {
        constructor(status: Int, body: String) : this(status, body.toByteArray())
    }

    /** [path] 是目录或桶内的完整路径，未编码。 */
    class RemoteFile(
        val path: String,
        val size: Long,
        val displayName: String? = path.substringAfterLast('/'),
        val href: String? = null,
        val modified: Instant? = Instant.parse("2026-12-24T12:30:00Z"),
    )

    /** 返回 null 走默认应答，返回 [DROP] 收下请求后直接断开。 */
    inner class Place(val name: String) {
        val files = CopyOnWriteArrayList<RemoteFile>()

        @Volatile var on: (Request) -> Reply? = { null }

        /** WebDAV 目录自己排在最后。 */
        @Volatile var selfLast = false

        fun requests(method: String) = this@FakeRemoteBackupServer.requests
            .filter { it.method == method && it.path.trimStart('/').substringBefore('/') == name }

        fun completed(method: String) = this@FakeRemoteBackupServer.completed
            .filter { it.method == method && it.path.trimStart('/').substringBefore('/') == name }
    }

    val requests = CopyOnWriteArrayList<Request>()
    val completed = CopyOnWriteArrayList<Request>()
    private val places = ConcurrentHashMap<String, Place>()
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port = server.localPort
    val url = "http://127.0.0.1:$port"

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                thread(isDaemon = true) { runCatching { socket.use(::serve) } }
            }
        }
    }

    fun place(name: String): Place = places.getOrPut(name) { Place(name) }

    override fun close() = server.close()

    private fun serve(socket: Socket) {
        val input = socket.getInputStream().buffered()
        val (method, target) = input.line().split(' ')
        val headers = generateSequence { input.line().takeIf(String::isNotEmpty) }
            .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
        if (headers["expect"] != null) {
            socket.getOutputStream().apply { write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray()) }.flush()
        }
        input.skipBody(headers)
        val request = Request(
            method = method,
            path = decode(target.substringBefore('?')),
            query = target.substringAfter('?', "").split('&').filter(String::isNotEmpty)
                .associate { decode(it.substringBefore('=')) to decode(it.substringAfter('=', "")) },
            depth = headers["depth"],
        )
        requests += request
        val place = place(request.path.trimStart('/').substringBefore('/'))
        try {
            val reply = place.on(request) ?: place.answer(request)
            if (reply !== DROP) {
                socket.getOutputStream().apply {
                    write(
                        ("HTTP/1.1 ${reply.status} Status\r\nContent-Length: ${reply.body.size}\r\n" +
                            "Content-Type: application/xml\r\nConnection: close\r\n\r\n").toByteArray()
                    )
                    write(reply.body)
                }.flush()
            }
            socket.close()
        } finally {
            completed += request
        }
    }

    private fun Place.answer(request: Request): Reply {
        val key = request.path.trimStart('/').substringAfter('/', "")
        return when (request.method) {
            "PROPFIND" -> Reply(207, multistatus(if (request.depth == "0") emptyList() else files))
            "MKCOL" -> Reply(405)
            "PUT", "MOVE" -> Reply(201, "<CopyObjectResult><ETag>x</ETag></CopyObjectResult>")
            "DELETE" -> if (files.removeIf { it.path == key }) Reply(204) else Reply(404)
            "GET" -> when {
                key.isEmpty() -> Reply(200, bucket(files))
                files.any { it.path == key } -> Reply(200, ARCHIVE)
                else -> Reply(404)
            }
            else -> Reply(501)
        }
    }

    fun Place.multistatus(files: List<RemoteFile>): String {
        val self = "<D:response><D:href>/$name/</D:href><D:propstat><D:prop><D:displayname>$name</D:displayname>" +
            "<D:resourcetype><D:collection/></D:resourcetype></D:prop></D:propstat></D:response>"
        val items = files.joinToString("") { file ->
            "<D:response><D:href>${file.href ?: "/$name/${file.path}"}</D:href><D:propstat><D:prop>" +
                file.displayName?.let { "<D:displayname>$it</D:displayname>" }.orEmpty() +
                "<D:getcontentlength>${file.size}</D:getcontentlength>" +
                file.modified?.let { "<D:getlastmodified>${HTTP_DATE.format(it)}</D:getlastmodified>" }.orEmpty() +
                "<D:resourcetype/></D:prop></D:propstat></D:response>"
        }
        return """<?xml version="1.0"?><D:multistatus xmlns:D="DAV:">""" +
            (if (selfLast) items + self else self + items) + "</D:multistatus>"
    }

    fun bucket(files: List<RemoteFile>, next: String? = null): String =
        """<?xml version="1.0"?><ListBucketResult>""" +
            "<IsTruncated>${next != null}</IsTruncated>" +
            next?.let { "<NextContinuationToken>$it</NextContinuationToken>" }.orEmpty() +
            files.joinToString("") {
                "<Contents><Key>${it.path}</Key><LastModified>${it.modified}</LastModified><Size>${it.size}</Size></Contents>"
            } + "</ListBucketResult>"

    private fun InputStream.line(): String {
        val out = ByteArrayOutputStream()
        while (true) {
            val next = read()
            if (next < 0 || next == '\n'.code) break
            if (next != '\r'.code) out.write(next)
        }
        return out.toString("UTF-8")
    }

    private fun InputStream.skipBody(headers: Map<String, String>) {
        fun drop(count: Long) {
            var left = count
            while (left > 0) {
                val skipped = skip(left)
                if (skipped > 0) left -= skipped else if (read() < 0) return else left--
            }
        }
        if (headers["transfer-encoding"] == "chunked") {
            while (true) {
                val size = line().substringBefore(';').trim().toLong(16)
                drop(size)
                line()
                if (size == 0L) return
            }
        }
        drop(headers["content-length"]?.toLong() ?: 0)
    }

    private fun decode(value: String) = URLDecoder.decode(value.replace("+", "%2B"), "UTF-8")

    companion object {
        val DROP = Reply(0)
        private val HTTP_DATE = DateTimeFormatter.RFC_1123_DATE_TIME.withZone(ZoneOffset.UTC)

        /** 能走到恢复预检的最小备份：一份设置和一个附件。 */
        private val ARCHIVE = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                listOf("settings.json", "upload/note.txt").forEach {
                    zip.putNextEntry(ZipEntry(it))
                    zip.write("{}".toByteArray())
                    zip.closeEntry()
                }
            }
        }.toByteArray()
    }
}
