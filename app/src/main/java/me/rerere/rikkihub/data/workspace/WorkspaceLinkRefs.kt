package me.rerere.rikkihub.data.workspace

import me.rerere.workspace.WorkspaceManager

/**
 * Parsed workspace file target from a Markdown/HTML link in chat, steward view, or reviews.
 */
data class WorkspaceLinkRef(
    val guestPath: String,
    val fallbackPath: String? = null,
    val lines: IntRange? = null,
)

object WorkspaceLinkRefs {
    private val SCHEME_REGEX = Regex("^[A-Za-z][A-Za-z0-9+.-]*:")
    private val FRAGMENT_LINE_REGEX =
        Regex("^[Ll]?([0-9]+)(?:[Cc][0-9]+)?(?:-[Ll]?([0-9]+)(?:[Cc][0-9]+)?)?$")
    private val QUERY_LINE_REGEX = Regex("(?:^|&)line=([0-9]+)(?:&|$)")
    private val COLON_LINE_REGEX =
        Regex("^(.+?):([0-9]+)(?::[0-9]+)?(?:-[Ll]?([0-9]+)(?::[0-9]+)?)?$")

    private val ALLOWED_SCHEMELESS_GUEST_PREFIXES = buildList {
        add("${WorkspaceManager.ROOTFS_WORKSPACE_DIR}/")
        WorkspaceManager.OPTIONAL_AGENT_MOUNT_TARGETS.forEach { add("$it/") }
        add("/device/")
        add("/tmp/")
        add("/var/tmp/")
    }

    private val ROOT_MOUNT_DIRECTORIES = buildSet {
        add(WorkspaceManager.ROOTFS_WORKSPACE_DIR)
        addAll(WorkspaceManager.OPTIONAL_AGENT_MOUNT_TARGETS)
        add("/device")
        add("/tmp")
        add("/var/tmp")
    }

    /**
     * Strips `file://` when authority is empty (`file:///...`) or `localhost` (`file://localhost/...`),
     * returning the `/...` suffix (including any query/fragment). Returns null for non-`file:` inputs
     * or remote hosts (`file://server/share`).
     */
    fun stripLocalFileScheme(raw: String): String? {
        if (!raw.startsWith("file://", ignoreCase = true)) return null
        val afterSlashes = raw.substring("file://".length)
        return when {
            afterSlashes.startsWith("/") -> afterSlashes
            afterSlashes.startsWith("localhost/", ignoreCase = true) ->
                afterSlashes.substring("localhost".length)
            else -> null
        }
    }

    fun unwrapLinkTarget(raw: String): String {
        val trimmed = raw.trim()
        return if (trimmed.startsWith("<") && trimmed.endsWith(">") && trimmed.length >= 2) {
            trimmed.substring(1, trimmed.length - 1).trim()
        } else {
            trimmed
        }
    }

    /**
     * If [raw] points to the transient command-only `/.freehand/...` mount, returns the decoded path
     * so the UI can explain why it is not persistently previewable instead of reporting a 404.
     */
    fun extractFreehandExchangePath(raw: String): String? {
        var value = unwrapLinkTarget(raw)
        if (value.isEmpty() || value.any { it.code < 0x20 || it == '\\' }) return null
        if (value.startsWith("file:", ignoreCase = true)) {
            value = stripLocalFileScheme(value) ?: return null
        } else if (SCHEME_REGEX.containsMatchIn(value)) {
            return null
        }
        val cut = value.indexOfFirst { it == '?' || it == '#' }
        if (cut >= 0) value = value.substring(0, cut)
        val decoded = WorkspaceImageRefs.percentDecode(value)
        if (decoded.any { it.code < 0x20 || it == '\\' }) return null
        val segments = decoded.split('/').filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty() || segments.any { it == ".." }) return null
        val normalized = "/" + segments.joinToString("/")
        return normalized.takeIf { it == "/.freehand" || it.startsWith("/.freehand/") }
    }

    /**
     * True when [raw] looks like an intended workspace guest path (`/workspace/...`, `file:///workspace/...`,
     * `./...`, etc.) so an unbound conversation can explain that no workspace is attached.
     */
    fun looksLikeWorkspacePath(raw: String): Boolean {
        var value = unwrapLinkTarget(raw)
        if (value.isEmpty() || value.any { it.code < 0x20 || it == '\\' }) return false
        if (value.startsWith("file:", ignoreCase = true)) {
            value = stripLocalFileScheme(value) ?: return false
        } else if (SCHEME_REGEX.containsMatchIn(value)) {
            return false
        }
        val cut = value.indexOfFirst { it == '?' || it == '#' }
        if (cut >= 0) value = value.substring(0, cut)
        val decoded = WorkspaceImageRefs.percentDecode(value)
        if (decoded.isEmpty() || decoded.any { it.code < 0x20 || it == '\\' }) return false
        return decoded == WorkspaceManager.ROOTFS_WORKSPACE_DIR ||
            ALLOWED_SCHEMELESS_GUEST_PREFIXES.any { decoded.startsWith(it) } ||
            decoded.startsWith("./")
    }

    /**
     * Readable path for user-opted clipboard copy when a local/unbound file link cannot be opened.
     */
    fun readableLocalPath(raw: String): String {
        val unwrapped = unwrapLinkTarget(raw)
        val stripped = stripLocalFileScheme(unwrapped) ?: unwrapped
        val cut = stripped.indexOfFirst { it == '?' || it == '#' }
        val body = if (cut >= 0) stripped.substring(0, cut) else stripped
        return WorkspaceImageRefs.percentDecode(body).ifBlank { unwrapped }
    }

    fun parse(reference: String, cwd: String): WorkspaceLinkRef? {
        var value = unwrapLinkTarget(reference)
        if (
            value.isEmpty() ||
            value.startsWith("//") ||
            value.startsWith("#") ||
            value.any { it.code < 0x20 || it == '\\' }
        ) {
            return null
        }

        val isFileScheme = value.startsWith("file:", ignoreCase = true)
        if (isFileScheme) {
            value = stripLocalFileScheme(value) ?: return null
        } else if (SCHEME_REGEX.containsMatchIn(value)) {
            return null
        }

        val hashIdx = value.indexOf('#')
        val fragment = if (hashIdx >= 0) value.substring(hashIdx + 1) else null
        if (hashIdx >= 0) value = value.substring(0, hashIdx)

        val queryIdx = value.indexOf('?')
        val query = if (queryIdx >= 0) value.substring(queryIdx + 1) else null
        if (queryIdx >= 0) value = value.substring(0, queryIdx)

        val anchorLines = parseFragmentLines(fragment) ?: parseQueryLine(query)

        val decoded = WorkspaceImageRefs.percentDecode(value)
        if (decoded.isEmpty() || decoded.any { it.code < 0x20 || it == '\\' }) return null

        if (!isFileScheme) {
            val allowedSchemeless = decoded.startsWith("./") ||
                ALLOWED_SCHEMELESS_GUEST_PREFIXES.any { decoded.startsWith(it) }
            if (!allowedSchemeless) return null
        }

        if (anchorLines == null) {
            val colonMatch = COLON_LINE_REGEX.matchEntire(decoded)
            if (colonMatch != null) {
                val baseCandidate = colonMatch.groupValues[1]
                val colonLines = parseLineRange(
                    colonMatch.groupValues[2],
                    colonMatch.groupValues[3].takeIf { it.isNotEmpty() },
                )
                if (colonLines != null) {
                    val primary = normalizeGuestFilePath(baseCandidate, cwd)
                    if (primary != null) {
                        val literal = normalizeGuestFilePath(decoded, cwd)?.takeIf { it != primary }
                        return WorkspaceLinkRef(
                            guestPath = primary,
                            fallbackPath = literal,
                            lines = colonLines,
                        )
                    }
                }
            }
        }

        val normalized = normalizeGuestFilePath(decoded, cwd) ?: return null
        return WorkspaceLinkRef(
            guestPath = normalized,
            lines = anchorLines,
        )
    }

    private fun normalizeGuestFilePath(path: String, cwd: String): String? {
        val combined = when {
            path.startsWith("/") -> path
            path.startsWith("./") -> "$cwd/${path.removePrefix("./")}"
            else -> return null
        }
        val rawSegments = combined.split('/')
        if (rawSegments.any { it == ".." }) return null
        val segments = rawSegments.filter { it.isNotEmpty() && it != "." }
        if (segments.isEmpty()) return null
        val normalized = "/" + segments.joinToString("/")
        if (normalized in ROOT_MOUNT_DIRECTORIES) return null
        if (normalized == "/.freehand" || normalized.startsWith("/.freehand/")) return null
        if (WorkspaceManager.FILE_TOOL_RESERVED_PATHS.any { normalized == it || normalized.startsWith("$it/") }) {
            return null
        }
        return normalized
    }

    private fun parseFragmentLines(fragment: String?): IntRange? {
        if (fragment.isNullOrBlank()) return null
        val match = FRAGMENT_LINE_REGEX.matchEntire(fragment.trim()) ?: return null
        return parseLineRange(
            match.groupValues[1],
            match.groupValues[2].takeIf { it.isNotEmpty() },
        )
    }

    private fun parseQueryLine(query: String?): IntRange? {
        if (query.isNullOrBlank()) return null
        val match = QUERY_LINE_REGEX.find(query) ?: return null
        return parseLineRange(match.groupValues[1], null)
    }

    private fun parseLineRange(startStr: String, endStr: String?): IntRange? {
        val start = startStr.toIntOrNull()?.takeIf { it >= 1 } ?: return null
        val end = if (endStr != null) {
            endStr.toIntOrNull()?.takeIf { it >= 1 } ?: return null
        } else {
            start
        }
        return start..maxOf(start, end)
    }
}
