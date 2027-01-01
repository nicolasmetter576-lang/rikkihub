package me.rerere.rikkihub.data.ai.tools

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.uuid.Uuid
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlin.io.encoding.Base64
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.Tool
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.db.entity.WorkspaceEntity
import me.rerere.rikkihub.data.repository.WorkspaceRepository
import me.rerere.rikkihub.service.WorkRun
import me.rerere.workspace.WorkspaceFileEntry
import me.rerere.workspace.WorkspaceFilesScope
import me.rerere.workspace.WorkspaceManager
import java.io.InputStreamReader
import java.security.DigestInputStream
import java.security.MessageDigest

internal fun createDiscoveryTool(
    id: String,
    workspace: WorkspaceEntity,
    cwd: String?,
    filesScope: String?,
    repository: WorkspaceRepository?,
    approval: Boolean,
    allowRealAbsolutePath: Boolean,
): Tool {
    val search = id == BuiltinToolIds.WORKSPACE_SEARCH
    return Tool(
        name = id,
        description = BuiltinToolCatalog.require(id).defaultDescription,
        parameters = {
            InputSchema.Obj(
                properties = buildJsonObject {
                    putPathProperty(false, workspace.isSsh, allowRealAbsolutePath, isSandbox = workspace.isSandbox)
                    if (search) put("query", buildJsonObject {
                        put("type", "string")
                        put("description", "Literal text to find, ignoring case.")
                    })
                    put("recursive", buildJsonObject {
                        put("type", "boolean")
                        put("description", "Include subdirectories. Defaults to $search.")
                    })
                    put("cursor", buildJsonObject {
                        put("type", "string")
                        put("description", "Pass nextCursor from the previous page. Keep path, query and recursive unchanged.")
                    })
                },
                required = if (search) listOf("query") else emptyList(),
            )
        },
        needsApproval = { approval },
        execute = { args ->
            val params = args.jsonObject
            val repo = requireWorkspaceRepo(repository)
            val path = if (params["path"]?.jsonPrimitive?.contentOrNull.isNullOrEmpty()) {
                val base = cwd?.takeUnless { it.isBlank() || it == "." } ?: filesScope.orEmpty()
                when {
                    base.isEmpty() -> "/workspace"
                    base.startsWith('/') || workspace.isSsh && me.rerere.workspace.ssh.SshRemotePaths.isStrictWindowsAbsolutePath(base) -> base
                    else -> WorkspaceFilesScope.guestPath(base)
                }
            } else repo.readPath(workspace, params, filesScope)
            val query = if (search) params["query"]?.jsonPrimitive?.contentOrNull.also {
                require(!it.isNullOrEmpty()) { "query is required" }
            } else null
            val recursive = params["recursive"]?.jsonPrimitive?.booleanOrNull ?: search
            val cursor = params["cursor"]?.jsonPrimitive?.contentOrNull
            val text = repo.discover(workspace.id, path, filesScope, recursive, query, cursor)
            currentCoroutineContext()[WorkRun]?.observedLookup(workspace, id, cwd, filesScope, text, cursor, query, recursive)
            listOf(UIMessagePart.Text(text))
        },
    )
}

internal suspend fun WorkspaceRepository.readPath(
    workspace: WorkspaceEntity,
    params: JsonObject,
    scope: String?,
    withoutWake: Boolean = false,
): String {
    val exact = params.absolutePath("path", remoteEnabled = workspace.isSsh, exactName = true)
    if (exact == exact.trimEnd()) return exact
    val exists = if (withoutWake && workspace.isSandbox) {
        try {
            statRootfsWithoutWake(workspace.id, exact, scope).exists
        } catch (_: me.rerere.workspace.sandbox.SandboxNotCreatedException) {
            false
        } catch (_: me.rerere.workspace.sandbox.SandboxPausedException) {
            // Never wake a PAUSED cloud sandbox during approval preview; keep exact path consistent.
            return exact
        }
    } else {
        statRootfs(workspace.id, exact, scope).exists
    }
    if (exists) return exact
    return params.absolutePath("path", remoteEnabled = workspace.isSsh)
}

// A cursor describes a position, never a number of rows to skip. Its version index
// is expendable: after process death the same position can still be resumed.
private class DiscoveryPage(val key: String, val root: String, cursor: String?) {
    private companion object {
        val snapshots = object : LinkedHashMap<String, Map<String, String>>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Map<String, String>>) = size > 24
        }
    }

    private val boundary = cursor?.let {
        val values = Json.parseToJsonElement(Base64.UrlSafe.decode(it).decodeToString()).jsonArray
        require(values.size == 4 && values.first().jsonPrimitive.content == key) {
            "This cursor belongs to a different workspace, path or query. Omit it to start here."
        }
        values
    }
    private val previous = boundary?.let { synchronized(snapshots) { snapshots[cursor] } }
    private val after = boundary?.get(1)?.jsonPrimitive?.content
    private val afterOffset = boundary?.get(2)?.jsonPrimitive?.content?.toLong() ?: -1L
    private val versions = linkedMapOf<String, String>()
    private var position = ""
    private var last = ""
    private var lastOffset = -1L
    private var chars = JsonPrimitive(root).toString().length
    val rows = mutableListOf<JsonObject>()
    var files = 0
    var unreadable = 0
    var more = false

    fun enter(entry: WorkspaceFileEntry) {
        val relative = entry.path.removePrefix(root.trimEnd('/')).trimStart('/')
        val parts = relative.split('/')
        position = if (relative.isEmpty()) "" else buildString {
            parts.forEachIndexed { index, name ->
                append(if (index == parts.lastIndex && !entry.isDirectory) '1' else '0')
                append(name.lowercase()).append('\u0000').append(name).append('\u0000')
            }
        }
    }

    fun record(path: String, version: String) {
        versions[path] = version
    }

    fun ahead(offset: Long): Boolean =
        after == null || position > after || position == after && offset > afterOffset

    fun isStrictlyBeforeCursor(): Boolean = after != null && position < after

    fun previousValidDigest(path: String): String? {
        if (after == null || position >= after) return null
        val prev = previous?.get(path) ?: return null
        return prev.takeIf(::isSha256Hex)
    }

    fun add(row: JsonObject) {
        val offset = row["offset"]?.jsonPrimitive?.longOrNull ?: -1L
        if (!ahead(offset)) return
        val size = row.toString().length + 1
        // The resume position is encoded with JSON escapes, then Base64.
        val cursorSize = 4 * (JsonPrimitive(position).toString().encodeToByteArray().size + 180) / 3
        if (rows.isNotEmpty() && chars + size + cursorSize > WORKSPACE_READ_FILE_HARD_JSON_LIMIT - 520) {
            more = true
            return
        }
        rows += row
        chars += size
        last = position
        lastOffset = offset
    }

    fun problem(path: String, message: String) {
        unreadable++
        record(path, "error:$message")
        add(buildJsonObject {
            put("path", path)
            put("type", "unreadable")
            put("reason", message.take(512))
        })
    }

    fun nextCursor(): String {
        val hash = fingerprint(versions.entries.joinToString("\u0000") { it.key + '\u0000' + it.value })
        val token = Base64.UrlSafe.encode(JsonArray(listOf(
            JsonPrimitive(key), JsonPrimitive(last), JsonPrimitive(lastOffset), JsonPrimitive(hash),
        )).toString().encodeToByteArray())
        synchronized(snapshots) { snapshots[token] = versions }
        return token
    }

    fun changes(): List<JsonObject> {
        if (boundary == null) return emptyList()
        if (previous == null) return listOf(buildJsonObject {
            put("path", root)
            put("reason", "Previous versions expired. Continued at the original position. Recheck earlier paths.")
        })
        val changed = mutableListOf<JsonObject>()
        for ((path, version) in previous) {
            if (versions[path] != version) changed += buildJsonObject {
                put("path", path)
                put("reason", if (path in versions) "modified" else "removed")
            }
        }
        for (path in earlierPaths) {
            if (path !in previous) changed += buildJsonObject { put("path", path); put("reason", "added") }
        }
        return changed
    }

    private val earlierPaths = mutableSetOf<String>()
    fun noteEarlier(path: String) {
        if (after != null && position <= after) earlierPaths += path
    }
}

private class DiscoveryChanges(
    val key: String, val path: String, val rows: List<JsonObject>, val resume: String?,
    val files: Int, val unreadable: Int, val field: String,
) {
    companion object {
        private val changes = object : LinkedHashMap<String, DiscoveryChanges>() {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, DiscoveryChanges>) = size > 24
        }
        fun resume(cursor: String, key: String): String {
            val token = cursor.substringBeforeLast(':')
            val saved = synchronized(changes) { changes[token] }
            require(saved?.key == key) { "Change list expired or belongs to another search. Repeat the previous page to refresh it." }
            return saved.render(token, cursor.substringAfterLast(':').toInt(), emptyList())
        }
    }

    fun first(matches: List<JsonObject>): String {
        val token = "changes:${Uuid.random()}"
        val result = render(token, 0, matches)
        if (result.contains(token)) synchronized(changes) { changes[token] = this }
        return result
    }

    private fun render(token: String, start: Int, matches: List<JsonObject>): String {
        fun encode(end: Int) = buildJsonObject {
            val next = if (end < rows.size) "$token:$end" else resume
            put("path", path)
            put(field, JsonArray(matches))
            put("filesVisited", files)
            put("unreadable", unreadable)
            put("complete", false)
            put("hasMore", next != null)
            if (next != null) put("nextCursor", next)
            put("changedCount", rows.size)
            put("recheck", JsonArray(rows.subList(start, end)))
            put("instruction", "Continue paging. Recheck only the listed paths and replace their earlier matches.")
        }.toString()
        var end = start
        var remaining = WORKSPACE_READ_FILE_HARD_JSON_LIMIT - encode(start).length
        while (end < rows.size) {
            remaining -= rows[end].toString().length + 1
            if (remaining < 0) break
            end++
        }
        if (end == rows.size && resume != null && encode(end).length > WORKSPACE_READ_FILE_HARD_JSON_LIMIT) {
            if (end - start > 1) end-- else if (matches.isNotEmpty()) end = start
        }
        require(matches.isNotEmpty() || end > start) { "Change path exceeds the response budget. Narrow the path and retry." }
        return encode(end)
    }
}

private fun fingerprint(value: String) =
    MessageDigest.getInstance("SHA-256").digest(value.encodeToByteArray()).toHexString()

private fun isSha256Hex(value: String): Boolean =
    value.length == 64 && value.all { it in '0'..'9' || it in 'a'..'f' }

internal suspend fun WorkspaceRepository.discover(
    workspaceId: String,
    path: String,
    scope: String?,
    recursive: Boolean,
    query: String?,
    cursor: String?,
    backgroundLogOwnerDir: java.io.File? = null,
): String {
    val context = currentCoroutineContext()
    val review = context[WorkRun]?.takeIf { it.task.independent }
    val key = fingerprint(listOf(workspaceId, path, scope, recursive.toString(), query).joinToString("\u0000") { "${it?.length}:$it" })
    if (cursor?.startsWith("changes:") == true) return DiscoveryChanges.resume(cursor, key)
    val info = statRootfs(workspaceId, path, scope, backgroundLogOwnerDir = backgroundLogOwnerDir)
    require(info.exists) { "Path does not exist: $path" }
    val order = compareBy<WorkspaceFileEntry> { !it.isDirectory }.thenBy { it.name.lowercase() }.thenBy { it.name }

    suspend fun scan(page: DiscoveryPage) {
        val pending = ArrayDeque<WorkspaceFileEntry>()
        pending.add(WorkspaceFileEntry(path, path.substringAfterLast('/'), info.isDirectory, info.sizeBytes, info.updatedAt))
        while (pending.isNotEmpty() && !page.more) {
            context.ensureActive()
            val entry = pending.removeLast()
            val name = entry.path
            val root = name == path
            try {
                if (WorkspaceManager.isReservedFileToolPath(name)) continue
                page.enter(entry)
                page.noteEarlier(name)
                if (query == null || entry.isDirectory) {
                    page.record(name, if (entry.isDirectory) "directory" else "${entry.sizeBytes}:${entry.updatedAt}")
                }
                if (entry.symbolicLink && (query != null || recursive)) {
                    page.problem(name, "Symbolic link not followed during traversal")
                    continue
                }
                if (!entry.isDirectory) page.files++
                if (query == null && (!root || !entry.isDirectory)) {
                    page.add(buildJsonObject {
                        put("path", name)
                        put("type", if (entry.isDirectory) "directory" else "file")
                        put("sizeBytes", entry.sizeBytes)
                        put("updatedAt", entry.updatedAt)
                    })
                }
                if (page.more) break
                if (entry.isDirectory) {
                    if (root || recursive) {
                        val children = listRootfs(workspaceId, name, scope, backgroundLogOwnerDir = backgroundLogOwnerDir).sortedWith(order)
                        for (child in children.asReversed()) pending.addLast(child)
                    }
                } else if (query != null) {
                    val previousDigest = page.previousValidDigest(name)
                    val remoteDigest = if (previousDigest != null) {
                        rootfsFileSha256OrNull(workspaceId, name, scope, backgroundLogOwnerDir)
                            ?.takeIf(::isSha256Hex)
                    } else {
                        null
                    }
                    if (previousDigest != null && remoteDigest == previousDigest) {
                        review?.checkReviewSource(workspaceId, name, remoteDigest)
                        page.record(name, remoteDigest)
                    } else {
                        val skipMatches = page.isStrictlyBeforeCursor()
                        val hash = MessageDigest.getInstance("SHA-256")
                        val matches = mutableListOf<JsonObject>()
                        var collected = 0
                        readRootfsBounded(workspaceId, name, Long.MAX_VALUE, scope, backgroundLogOwnerDir = backgroundLogOwnerDir) { raw ->
                            val reader = InputStreamReader(DigestInputStream(raw, hash), Charsets.UTF_8.newDecoder())
                            val buffer = CharArray(8192)
                            var carry = ""
                            var offset = 0L
                            var line = 1L
                            var last = '\u0000'
                            var nextMatch = 0L
                            while (true) {
                                context.ensureActive()
                                val count = reader.read(buffer)
                                if (count < 0) break
                                require(buffer.indexOf('\u0000').let { it < 0 || it >= count }) { "Binary file" }
                                if (skipMatches || collected > WORKSPACE_READ_FILE_HARD_JSON_LIMIT) continue
                                val text = carry + buffer.concatToString(0, count)
                                val end = (text.length - query.length + 1).coerceAtLeast(0)
                                var i = 0
                                fun advance(to: Int) {
                                    while (i < to) {
                                        val c = text[i++]
                                        if (c == '\r' || c == '\n' && last != '\r') line++
                                        last = c
                                    }
                                }
                                var pos = text.indexOf(query, (nextMatch - offset).coerceAtLeast(0).toInt(), ignoreCase = true)
                                while (pos >= 0 && collected <= WORKSPACE_READ_FILE_HARD_JSON_LIMIT) {
                                    advance(pos)
                                    if (page.ahead(offset + pos)) {
                                        val begin = (pos - 72).coerceAtLeast(0)
                                        val finish = minOf(text.length, pos + minOf(query.length, 256) + 96)
                                        val snippet = text.substring(begin, finish).trimStart { it.isLowSurrogate() }.trimEnd { it.isHighSurrogate() }
                                        matches += buildJsonObject {
                                            put("path", name)
                                            put("type", "match")
                                            put("line", line)
                                            put("offset", offset + pos)
                                            put("text", snippet)
                                        }
                                        collected += matches.last().toString().length + 1
                                    }
                                    nextMatch = offset + pos + query.length
                                    pos = text.indexOf(query, pos + query.length, ignoreCase = true)
                                }
                                advance(end)
                                offset += end
                                carry = text.substring(end)
                            }
                        }
                        val digest = hash.digest().toHexString()
                        review?.checkReviewSource(workspaceId, name, digest)
                        page.record(name, digest)
                        for (match in matches) {
                            if (page.more) break
                            page.add(match)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (root && info.isDirectory) throw error
                page.problem(name, error.message ?: "Could not read file")
            }
        }
    }
    val page = DiscoveryPage(key, path, cursor)
    scan(page)
    val changed = page.changes()
    val field = if (query == null) "entries" else "matches"
    val next = if (page.more) page.nextCursor() else null
    if (changed.isNotEmpty()) {
        return DiscoveryChanges(key, path, changed, next, page.files, page.unreadable, field).first(page.rows)
    }
    return buildJsonObject {
        put("path", path)
        put(field, JsonArray(page.rows))
        put("filesVisited", page.files)
        put("unreadable", page.unreadable)
        put("complete", !page.more && page.unreadable == 0)
        put("hasMore", page.more)
        if (next != null) put("nextCursor", next)
    }.toString()
}
