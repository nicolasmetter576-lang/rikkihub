package me.rerere.rikkihub.data.board

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.roundToInt

enum class BoardThemeMode { LIGHT, DARK, AMOLED, AMOLED_STRONG }

data class ResolvedBoardThemeVars(
    val vars: Map<String, String>,
    val skinId: String,
    val inheritHostColors: Boolean,
)

/**
 * Resolves final board CSS variables in deterministic priority order:
 * 1. Host Material You base (`baseVars`)
 * 2. Skin `shared`
 * 3. Skin `modes[light|dark|amoled]` (+ `amoledStrongOverrides` when `AMOLED_STRONG`)
 * 4. Board-level overrides (`theme.vars`, `theme.accent`, `theme.radius`)
 *
 * Every non-host key/value is filtered through [BoardSafeCss] and host-managed runtime vars
 * (`--rk-is-dark`, `--rk-is-amoled`, `--rk-dock-*`) can never be overwritten.
 */
object BoardSkinResolver {
    const val DEFAULT_SKIN_ID = "skin.native_modern"

    fun validateSkin(skin: BoardSkinSpec) {
        if (!BoardIdentifiers.isSafeAssetId(skin.id)) {
            throw BoardPackException("invalid skin id \"${skin.id}\"")
        }
        if (skin.name.isBlank()) {
            throw BoardPackException("skin \"${skin.id}\" is missing name")
        }
        if (!skin.inheritHostColors && skin.modes.light.isEmpty() && skin.modes.dark.isEmpty()) {
            throw BoardPackException("skin \"${skin.id}\" must provide at least light or dark mode vars")
        }
        validateVarMap(skin.shared, "${skin.id}.shared")
        validateVarMap(skin.modes.light, "${skin.id}.modes.light")
        validateVarMap(skin.modes.dark, "${skin.id}.modes.dark")
        validateVarMap(skin.modes.amoled, "${skin.id}.modes.amoled")
        validateVarMap(skin.amoledStrongOverrides, "${skin.id}.amoledStrongOverrides")
    }

    private fun validateVarMap(map: Map<String, String>, ref: String) {
        for ((key, value) in map) {
            if (!BoardSafeCss.isValidKey(key)) {
                throw BoardPackException("$ref contains invalid or reserved CSS variable key \"$key\"")
            }
            if (!BoardSafeCss.isValidValue(value, key)) {
                throw BoardPackException("$ref contains unsafe CSS value for \"$key\"")
            }
        }
    }

    fun skinIdOf(theme: JsonObject): String =
        (theme["skinId"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_SKIN_ID

    fun resolve(
        baseVars: Map<String, String>,
        skin: BoardSkinSpec?,
        mode: BoardThemeMode,
        theme: JsonObject = JsonObject(emptyMap()),
    ): ResolvedBoardThemeVars {
        val merged = linkedMapOf<String, String>()
        merged.putAll(baseVars)

        // Default skin extension variables (backwards-compatible fallbacks)
        merged.putIfAbsent("--rk-font-display", "var(--rk-font)")
        merged.putIfAbsent("--rk-card-radius", "calc(var(--rk-radius) - 3px)")
        merged.putIfAbsent("--rk-chip-radius", "999px")
        merged.putIfAbsent("--rk-btn-radius", "10px")
        merged.putIfAbsent("--rk-border-width", "1px")
        merged.putIfAbsent("--rk-panel-alpha", "92%")
        merged.putIfAbsent("--rk-surface-pattern", "none")
        merged.putIfAbsent("--rk-surface-pattern-size", "auto")

        fun applySafe(map: Map<String, String>) {
            for ((k, v) in map) {
                if (BoardSafeCss.isValidKey(k)) {
                    BoardSafeCss.sanitizeValue(v, k)?.let { merged[k] = it }
                }
            }
        }

        if (skin != null) {
            applySafe(skin.shared)
            when (mode) {
                BoardThemeMode.LIGHT -> applySafe(skin.modes.light)
                BoardThemeMode.DARK -> applySafe(skin.modes.dark)
                BoardThemeMode.AMOLED -> {
                    // Fall back to dark first when amoled omits some keys
                    applySafe(skin.modes.dark)
                    applySafe(skin.modes.amoled)
                }
                BoardThemeMode.AMOLED_STRONG -> {
                    applySafe(skin.modes.dark)
                    applySafe(skin.modes.amoled)
                    applySafe(skin.amoledStrongOverrides)
                    // Enforce pure-black AMOLED strong guardrails regardless of skin omissions
                    merged["--rk-bg"] = "#000000"
                    merged["--rk-surface-low"] = "#000000"
                    merged["--rk-surface"] = "#000000"
                    merged["--rk-surface-2"] = "#000000"
                    merged["--rk-panel-alpha"] = "100%"
                    merged["--rk-surface-pattern"] = "none"
                }
            }
        } else if (mode == BoardThemeMode.AMOLED_STRONG) {
            merged["--rk-panel-alpha"] = "100%"
            merged["--rk-hairline"] = "var(--rk-border)"
            merged["--rk-surface-pattern"] = "none"
        }

        // Board-level custom overrides (highest priority, still filtered)
        (theme["vars"] as? JsonObject)?.forEach { (k, el) ->
            val v = (el as? JsonPrimitive)?.takeIf { it.isString }?.content
            if (BoardSafeCss.isValidKey(k)) {
                BoardSafeCss.sanitizeValue(v, k)?.let { merged[k] = it }
            }
        }
        (theme["accent"] as? JsonPrimitive)?.contentOrNull?.let { accent ->
            BoardSafeCss.sanitizeValue(accent)?.let { merged["--rk-accent"] = it }
        }
        (theme["radius"] as? JsonPrimitive)?.doubleOrNull?.takeIf { it.isFinite() }?.let { r ->
            merged["--rk-radius"] = "${r.roundToInt().coerceIn(0, 32)}px"
        }

        // Re-assert host-managed runtime vars so skins/themes can never spoof them
        merged["--rk-is-dark"] = if (mode == BoardThemeMode.LIGHT) "0" else "1"
        merged["--rk-is-amoled"] = when (mode) {
            BoardThemeMode.LIGHT, BoardThemeMode.DARK -> "0"
            BoardThemeMode.AMOLED -> "1"
            BoardThemeMode.AMOLED_STRONG -> "2"
        }
        baseVars["--rk-dock-lines"]?.let { merged["--rk-dock-lines"] = it }
        baseVars["--rk-dock-cap"]?.let { merged["--rk-dock-cap"] = it }
        baseVars["--rk-dock-style"]?.let { merged["--rk-dock-style"] = it }

        return ResolvedBoardThemeVars(
            vars = merged,
            skinId = skin?.id ?: DEFAULT_SKIN_ID,
            inheritHostColors = skin?.inheritHostColors ?: true,
        )
    }
}
