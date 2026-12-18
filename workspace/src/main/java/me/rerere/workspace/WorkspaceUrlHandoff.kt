package me.rerere.workspace

import java.io.File
import java.nio.file.Files

/**
 * Lets programs in the rootfs open links with Android apps (e.g. `agy` sign-in calls `xdg-open`).
 * The rootfs gets an `xdg-open` that drops the URL as a file into [GUEST_DIR], a bind of an app
 * directory; the app watches that directory and opens each URL.
 */
object WorkspaceUrlHandoff {
    const val GUEST_DIR = "/run/rikkihub/open-url"
    const val REQUEST_SUFFIX = ".url"
    const val MAX_REQUEST_BYTES = 16 * 1024

    private const val XDG_OPEN_PATH = "usr/local/bin/xdg-open"
    private const val MARKER = "# rikkihub-xdg-open"
    private val APP_URL = Regex("""^([a-zA-Z][a-zA-Z0-9+.-]*):(.+)$""")
    private val HTTP_URL = Regex("""^https?://[^/?#\s]+.*""", RegexOption.IGNORE_CASE)

    // Written atomically (temp file + mv) so the app never reads half a URL.
    internal val XDG_OPEN_SCRIPT = """
        |#!/bin/sh
        |$MARKER: written by RikkiHub on every workspace start.
        |# Opens links with Android apps. Delete the line above to keep your own edits.
        |dir=$GUEST_DIR
        |case "${'$'}1" in
        |  [a-zA-Z]*:?*) ;;
        |  *) echo "xdg-open: expected a link: ${'$'}1" >&2; exit 1 ;;
        |esac
        |[ -d "${'$'}dir" ] || { echo "xdg-open: RikkiHub link handoff is not available" >&2; exit 3; }
        |name="${'$'}(date +%s)-${'$'}${'$'}"
        |printf '%s\n' "${'$'}1" > "${'$'}dir/.${'$'}name" && mv "${'$'}dir/.${'$'}name" "${'$'}dir/${'$'}name$REQUEST_SUFFIX" || exit 4
        |
    """.trimMargin()

    /**
     * Prepares a rootfs: creates the mount point (PRoot does not create a missing nested bind target such
     * as `/run/rikkihub/…`, the bind just stays invisible) and installs or refreshes our `xdg-open`.
     * An `xdg-open` file or link the user put there themselves is left alone.
     */
    fun install(linuxDir: File) {
        File(linuxDir, GUEST_DIR.trimStart('/')).mkdirs()
        val target = File(linuxDir, XDG_OPEN_PATH)
        if (Files.isSymbolicLink(target.toPath())) return
        if (target.exists()) {
            val current = target.takeIf { it.isFile }?.readText() ?: return
            if (MARKER !in current) return
            if (current == XDG_OPEN_SCRIPT && target.canExecute()) return
        }
        val parent = target.parentFile?.apply { mkdirs() } ?: return
        val temp = File(parent, ".xdg-open.tmp.${System.nanoTime()}.${java.util.UUID.randomUUID().toString().take(8)}")
        try {
            temp.writeText(XDG_OPEN_SCRIPT)
            temp.setReadable(true, false)
            temp.setWritable(true, true)
            temp.setExecutable(true, false)
            if (!temp.renameTo(target)) {
                Files.move(
                    temp.toPath(),
                    target.toPath(),
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } finally {
            if (temp.exists()) temp.delete()
        }
    }

    /** Only hand off links, never local files, script code or serialized intents. */
    fun parseRequest(text: String): String? {
        val url = text.trim()
        if (url.any { it.isWhitespace() || it.isISOControl() }) return null
        val scheme = APP_URL.matchEntire(url)?.groupValues?.get(1)?.lowercase() ?: return null
        return when (scheme) {
            "http", "https" -> url.takeIf { HTTP_URL.matches(it) }
            "file", "content", "android.resource", "data", "javascript", "intent" -> null
            else -> url
        }
    }
}
