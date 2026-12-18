package me.rerere.rikkihub.data.board

/**
 * Shared CSS value validator matching `board.js` `safeCss()` exactly (plus length & dangerous-function guards).
 * Only the surface pattern accepts a standalone HTTP(S) background image.
 */
object BoardSafeCss {
    private const val MAX_LEN = 512
    private val ALLOWED_CHARS = Regex("^[#A-Za-z0-9_\\s.,%()+-]+$")
    private val CSS_VAR_KEY = Regex("^--rk-[a-z0-9-]+$")
    private val HEX_COLOR = Regex("^#([0-9a-fA-F]{3}|[0-9a-fA-F]{6}|[0-9a-fA-F]{8})$")
    private val SURFACE_IMAGE = Regex("""^url\(\s*(["']?)https?://[^\s"'()<>\\{};]+\1\s*\)$""", RegexOption.IGNORE_CASE)
    private val FORBIDDEN_TOKENS = listOf(
        "url(",
        "expression(",
        "image-set(",
        "cross-fade(",
        "backdrop-filter",
        "-webkit-backdrop-filter",
        "@import",
    )

    /** Host-managed runtime CSS vars that skins and board theme overrides must never overwrite. */
    val RESERVED_HOST_VARS: Set<String> = setOf(
        "--rk-is-dark",
        "--rk-is-amoled",
        "--rk-dock-lines",
        "--rk-dock-cap",
        "--rk-dock-style",
    )

    fun isValidKey(key: String): Boolean =
        CSS_VAR_KEY.matches(key) && key !in RESERVED_HOST_VARS

    fun isValidValue(value: String?, key: String? = null): Boolean {
        if (value == null) return false
        val trimmed = value.trim()
        if (key == "--rk-surface-pattern" && SURFACE_IMAGE.matches(trimmed)) return true
        if (trimmed.isEmpty() || trimmed.length > MAX_LEN) return false
        if (!ALLOWED_CHARS.matches(trimmed)) return false
        val normalized = trimmed.lowercase().replace(Regex("\\s+"), "")
        return FORBIDDEN_TOKENS.none { normalized.contains(it) }
    }

    fun sanitizeValue(value: String?, key: String? = null): String? = value?.trim()?.takeIf { isValidValue(it, key) }

    fun isValidHexColor(value: String?): Boolean =
        value != null && HEX_COLOR.matches(value.trim())

    /** Parses `#RGB`, `#RRGGBB`, or `#RRGGBBAA` to ARGB `Int`, or null if invalid. */
    fun parseHexArgb(value: String?): Int? {
        val s = value?.trim() ?: return null
        if (!HEX_COLOR.matches(s)) return null
        val hex = s.substring(1)
        return when (hex.length) {
            3 -> {
                val r = hex[0].digitToInt(16) * 17
                val g = hex[1].digitToInt(16) * 17
                val b = hex[2].digitToInt(16) * 17
                (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
            6 -> (0xFF shl 24) or hex.toInt(16)
            8 -> {
                val rgb = hex.substring(0, 6).toInt(16)
                val a = hex.substring(6, 8).toInt(16)
                (a shl 24) or rgb
            }
            else -> null
        }
    }
}
