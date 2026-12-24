package me.rerere.rikkihub.desktop.storage

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

object DesktopDraftScopes {
    const val DRAFTS = "drafts"
    const val EDITORS = "editors"
    const val HOME_DRAFT_KEYS = "homeDraftKeys"
    const val FIRST_SENDS = "firstSends"
    const val DRAFT_POSITIONS = "draftPositions"
    const val READING_POSITIONS = "readingPositions"
    const val HANDOFF = "handoff"

    val STANDARD_SCOPES: List<String> = listOf(
        DRAFTS,
        EDITORS,
        HOME_DRAFT_KEYS,
        FIRST_SENDS,
        DRAFT_POSITIONS,
        READING_POSITIONS,
    )

    val ALLOWED_SCOPES: Set<String> = (STANDARD_SCOPES + HANDOFF).toSet()
}

@Serializable
data class DraftUpsert(
    val scope: String,
    val key: String,
    val payload: JsonElement,
)

@Serializable
data class DraftDelete(
    val scope: String,
    val key: String,
)

@Serializable
data class DesktopDraftsSnapshot(
    val drafts: Map<String, JsonElement> = emptyMap(),
    val editors: Map<String, JsonElement> = emptyMap(),
    val homeDraftKeys: Map<String, JsonElement> = emptyMap(),
    val firstSends: Map<String, JsonElement> = emptyMap(),
    val draftPositions: Map<String, JsonElement> = emptyMap(),
    val readingPositions: Map<String, JsonElement> = emptyMap(),
    val handoff: Map<String, JsonElement> = emptyMap(),
)

/**
 * SQLite-backed persistence for desktop drafts, edit sessions, cursor positions,
 * reading scroll anchors, and future handoff drafts (`desktop_drafts`).
 */
class DesktopDraftStore(
    private val database: DesktopDatabase,
    private val nowMillis: () -> Long = System::currentTimeMillis,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = true
    }

    suspend fun loadAll(): DesktopDraftsSnapshot = database.read { conn ->
        val byScope = DesktopDraftScopes.ALLOWED_SCOPES.associateWith { linkedMapOf<String, JsonElement>() }
        conn.prepareStatement(
            "SELECT scope, draft_key, payload_json FROM desktop_drafts ORDER BY updated_at ASC",
        ).use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val scope = rs.getString(1)
                    val key = rs.getString(2)
                    val payloadRaw = rs.getString(3)
                    val target = byScope[scope] ?: continue
                    val parsed = runCatching { json.parseToJsonElement(payloadRaw) }.getOrNull() ?: continue
                    target[key] = parsed
                }
            }
        }
        DesktopDraftsSnapshot(
            drafts = byScope.getValue(DesktopDraftScopes.DRAFTS),
            editors = byScope.getValue(DesktopDraftScopes.EDITORS),
            homeDraftKeys = byScope.getValue(DesktopDraftScopes.HOME_DRAFT_KEYS),
            firstSends = byScope.getValue(DesktopDraftScopes.FIRST_SENDS),
            draftPositions = byScope.getValue(DesktopDraftScopes.DRAFT_POSITIONS),
            readingPositions = byScope.getValue(DesktopDraftScopes.READING_POSITIONS),
            handoff = byScope.getValue(DesktopDraftScopes.HANDOFF),
        )
    }

    suspend fun loadScope(scope: String): Map<String, JsonElement> {
        validateScope(scope)
        return database.read { conn ->
            val out = linkedMapOf<String, JsonElement>()
            conn.prepareStatement(
                "SELECT draft_key, payload_json FROM desktop_drafts WHERE scope = ? ORDER BY updated_at ASC",
            ).use { ps ->
                ps.setString(1, scope)
                ps.executeQuery().use { rs ->
                    while (rs.next()) {
                        val key = rs.getString(1)
                        val parsed = runCatching { json.parseToJsonElement(rs.getString(2)) }.getOrNull() ?: continue
                        out[key] = parsed
                    }
                }
            }
            out
        }
    }

    suspend fun batchSync(upserts: List<DraftUpsert>, deletes: List<DraftDelete>) {
        if (upserts.isEmpty() && deletes.isEmpty()) return
        for (item in upserts) {
            validateScope(item.scope)
            require(item.key.isNotEmpty()) { "Draft key must not be empty" }
        }
        for (item in deletes) {
            validateScope(item.scope)
            require(item.key.isNotEmpty()) { "Draft key must not be empty" }
        }
        val now = nowMillis()
        database.writeTransaction { conn ->
            if (deletes.isNotEmpty()) {
                conn.prepareStatement("DELETE FROM desktop_drafts WHERE scope = ? AND draft_key = ?").use { ps ->
                    for (item in deletes) {
                        ps.setString(1, item.scope)
                        ps.setString(2, item.key)
                        ps.addBatch()
                    }
                    ps.executeBatch()
                }
            }
            if (upserts.isNotEmpty()) {
                conn.prepareStatement(
                    """
                    INSERT INTO desktop_drafts(scope, draft_key, payload_json, updated_at)
                    VALUES (?, ?, ?, ?)
                    ON CONFLICT(scope, draft_key) DO UPDATE SET
                        payload_json = excluded.payload_json,
                        updated_at = excluded.updated_at
                    """.trimIndent(),
                ).use { ps ->
                    for (item in upserts) {
                        ps.setString(1, item.scope)
                        ps.setString(2, item.key)
                        ps.setString(3, json.encodeToString(JsonElement.serializer(), item.payload))
                        ps.setLong(4, now)
                        ps.addBatch()
                    }
                    ps.executeBatch()
                }
            }
        }
    }

    suspend fun delete(scope: String, key: String): Boolean {
        validateScope(scope)
        require(key.isNotEmpty()) { "Draft key must not be empty" }
        return database.writeTransaction { conn ->
            conn.prepareStatement("DELETE FROM desktop_drafts WHERE scope = ? AND draft_key = ?").use { ps ->
                ps.setString(1, scope)
                ps.setString(2, key)
                ps.executeUpdate() > 0
            }
        }
    }

    /**
     * Scans all persisted draft payloads and returns normalized managed relative paths
     * (e.g. `upload/<uuid>.webp`) referenced via `/api/files/path/...`, `file://.../files/...`,
     * or direct `upload/...` paths so attachment cleanup never deletes files still in drafts.
     */
    suspend fun referencedUploadPaths(): Set<String> = database.read { conn ->
        val paths = linkedSetOf<String>()
        conn.prepareStatement("SELECT payload_json FROM desktop_drafts").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val raw = rs.getString(1)
                    val parsed = runCatching { json.parseToJsonElement(raw) }.getOrNull()
                    if (parsed != null) {
                        collectUploadPaths(parsed, paths)
                    } else {
                        extractUploadPathsFromString(raw, paths)
                    }
                }
            }
        }
        paths
    }

    /**
     * Scans all persisted draft payloads for `/api/files/id/<id>` references.
     */
    suspend fun referencedUploadIds(): Set<Long> = database.read { conn ->
        val ids = linkedSetOf<Long>()
        conn.prepareStatement("SELECT payload_json FROM desktop_drafts").use { ps ->
            ps.executeQuery().use { rs ->
                while (rs.next()) {
                    val raw = rs.getString(1)
                    val parsed = runCatching { json.parseToJsonElement(raw) }.getOrNull()
                    if (parsed != null) {
                        collectUploadIds(parsed, ids)
                    } else {
                        extractUploadIdsFromString(raw, ids)
                    }
                }
            }
        }
        ids
    }

    private fun validateScope(scope: String) {
        require(scope in DesktopDraftScopes.ALLOWED_SCOPES) {
            "Unsupported draft scope: $scope"
        }
    }

    companion object {
        private val API_FILES_PATH_REGEX = Regex("""/api/files/path/([^\s"'?#\\]+)""")
        private val API_FILES_ID_REGEX = Regex("""/api/files/id/(\d+)(?:[/?#\s"']|$)""")
        private val FILE_URL_FILES_REGEX = Regex("""file://[^\s"'?#\\]*?/files/([^\s"'?#\\]+)""")
        private val DIRECT_UPLOAD_PATH_REGEX = Regex("""(?:^|[\s"'/])(upload/[^\s"'?#\\/]+)""")

        private fun collectUploadPaths(element: JsonElement, out: MutableSet<String>) {
            when (element) {
                is JsonPrimitive -> if (element.isString) extractUploadPathsFromString(element.content, out)
                is JsonArray -> element.forEach { collectUploadPaths(it, out) }
                is JsonObject -> element.values.forEach { collectUploadPaths(it, out) }
            }
        }

        private fun collectUploadIds(element: JsonElement, out: MutableSet<Long>) {
            when (element) {
                is JsonPrimitive -> if (element.isString) extractUploadIdsFromString(element.content, out)
                is JsonArray -> element.forEach { collectUploadIds(it, out) }
                is JsonObject -> element.values.forEach { collectUploadIds(it, out) }
            }
        }

        internal fun extractUploadPathsFromString(text: String, out: MutableSet<String>) {
            if ("upload/" !in text && "/api/files/path/" !in text && "file://" !in text) return
            for (match in API_FILES_PATH_REGEX.findAll(text)) {
                normalizeManagedUploadPath(match.groupValues[1])?.let(out::add)
            }
            for (match in FILE_URL_FILES_REGEX.findAll(text)) {
                normalizeManagedUploadPath(match.groupValues[1])?.let(out::add)
            }
            for (match in DIRECT_UPLOAD_PATH_REGEX.findAll(text)) {
                normalizeManagedUploadPath(match.groupValues[1])?.let(out::add)
            }
        }

        internal fun extractUploadIdsFromString(text: String, out: MutableSet<Long>) {
            if ("/api/files/id/" !in text) return
            for (match in API_FILES_ID_REGEX.findAll(text)) {
                match.groupValues[1].toLongOrNull()?.let(out::add)
            }
        }

        internal fun normalizeManagedUploadPath(raw: String): String? {
            val decoded = runCatching {
                URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8.name())
            }.getOrDefault(raw)
            val normalized = decoded.replace('\\', '/').trim('/')
            val segments = normalized.split('/')
            if (segments.size < 2 || segments.first() != "upload") return null
            if (segments.any { it.isEmpty() || it == "." || it == ".." || it.contains('\u0000') }) return null
            return normalized
        }
    }
}
