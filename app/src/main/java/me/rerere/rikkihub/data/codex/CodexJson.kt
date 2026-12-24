package me.rerere.rikkihub.data.codex

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Headers
import java.util.Base64

internal data class CodexIdentity(
    val accountId: String,
    val userId: String,
    val email: String,
    val name: String,
    val planType: String? = null,
)

private const val OPENAI_AUTH_CLAIM = "https://api.openai.com/auth"

private fun parseCodexJwtClaims(token: String, json: Json): JsonObject? {
    val parts = token.split('.')
    if (parts.size != 3 || parts[1].isBlank()) return null
    return runCatching {
        val payload = Base64.getUrlDecoder().decode(parts[1])
        json.parseToJsonElement(payload.decodeToString()).jsonObject
    }.getOrNull()
}

private fun JsonObject.extractCodexPlanType(): String? {
    val auth = get(OPENAI_AUTH_CLAIM) as? JsonObject ?: return null
    return (auth["chatgpt_plan_type"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        ?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
}

internal fun parseCodexPlanType(
    token: String?,
    expectedAccountId: String?,
    json: Json,
): String? {
    if (token.isNullOrBlank()) return null
    val claims = parseCodexJwtClaims(token, json) ?: return null
    if (expectedAccountId != null) {
        val auth = claims[OPENAI_AUTH_CLAIM] as? JsonObject ?: return null
        val tokenAccountId = (auth["chatgpt_account_id"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        if (tokenAccountId != expectedAccountId) return null
    }
    return claims.extractCodexPlanType()
}

internal fun resolveCodexPlanType(
    idToken: String?,
    accessToken: String?,
    expectedAccountId: String,
    json: Json,
): String? = parseCodexPlanType(idToken, expectedAccountId, json)
    ?: parseCodexPlanType(accessToken, expectedAccountId, json)

internal fun parseCodexIdentity(
    idToken: String,
    json: Json,
    accessToken: String? = null,
): CodexIdentity {
    val parts = idToken.split('.')
    require(parts.size == 3) { "Invalid ID token" }
    val payload = Base64.getUrlDecoder().decode(parts[1])
    val claims = json.parseToJsonElement(payload.decodeToString()).jsonObject
    val auth = claims[OPENAI_AUTH_CLAIM]?.jsonObject ?: JsonObject(emptyMap())
    val accountId = auth["chatgpt_account_id"]?.jsonPrimitive?.contentOrNull
        ?: error("Missing ChatGPT account ID")
    val planType = claims.extractCodexPlanType() ?: parseCodexPlanType(accessToken, accountId, json)
    return CodexIdentity(
        accountId = accountId,
        userId = auth["chatgpt_user_id"]?.jsonPrimitive?.contentOrNull
            ?: claims["sub"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        email = claims["email"]?.jsonPrimitive?.contentOrNull.orEmpty(),
        name = claims["name"]?.jsonPrimitive?.contentOrNull
            ?: claims["email"]?.jsonPrimitive?.contentOrNull
            ?: "OpenAI",
        planType = planType,
    )
}

internal fun parseCodexUsage(jsonObject: JsonObject): CodexUsageSnapshot {
    val rateLimit = jsonObject["rate_limit"] as? JsonObject
    return CodexUsageSnapshot(
        primary = (rateLimit?.get("primary_window") as? JsonObject)?.toUsageWindow(),
        secondary = (rateLimit?.get("secondary_window") as? JsonObject)?.toUsageWindow(),
    )
}

internal fun parseCodexUsage(headers: Headers): CodexUsageSnapshot? {
    fun window(prefix: String): CodexUsageWindow? {
        val used = headers["x-codex-$prefix-used-percent"]?.toDoubleOrNull() ?: return null
        val windowMinutes = headers["x-codex-$prefix-window-minutes"]?.toLongOrNull()
        if (windowMinutes != null && windowMinutes <= 0) return null
        val resetsAt = headers["x-codex-$prefix-reset-at"]?.toLongOrNull()
            ?: headers["x-codex-$prefix-reset-after-seconds"]?.toLongOrNull()
                ?.let { System.currentTimeMillis() / 1000 + it }
        return CodexUsageWindow(
            usedPercent = used,
            windowMinutes = windowMinutes,
            resetsAt = resetsAt,
        )
    }
    val primary = window("primary")
    val secondary = window("secondary")
    if (primary == null && secondary == null) return null
    return CodexUsageSnapshot(primary = primary, secondary = secondary)
}

private fun JsonObject.toUsageWindow(): CodexUsageWindow? {
    val used = this["used_percent"]?.jsonPrimitive?.doubleOrNull ?: return null
    val windowSeconds = this["limit_window_seconds"]?.jsonPrimitive?.longOrNull
    if (windowSeconds != null && windowSeconds <= 0) return null
    return CodexUsageWindow(
        usedPercent = used,
        windowMinutes = windowSeconds?.div(60),
        resetsAt = this["reset_at"]?.jsonPrimitive?.longOrNull,
    )
}

internal fun parseCodexModels(root: JsonObject): List<CodexCapability> {
    val models = root["models"] as? JsonArray ?: error("Invalid Codex model catalog")
    return models.mapNotNull { value ->
        val item = value as? JsonObject ?: return@mapNotNull null
        fun text(key: String) = (item[key] as? JsonPrimitive)?.contentOrNull
        fun flag(key: String) = (item[key] as? JsonPrimitive)?.booleanOrNull
        fun values(key: String, field: String? = null) = (item[key] as? JsonArray)?.mapNotNull {
            ((if (it is JsonObject && field != null) it[field] else it) as? JsonPrimitive)?.contentOrNull
        }
        val slug = text("slug")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val inputs = values("input_modalities")
        CodexCapability(
            slug, text("display_name") ?: slug,
            efforts = values("supported_reasoning_levels", "effort").orEmpty(),
            summary = flag("supports_reasoning_summary_parameter") ?: flag("supports_reasoning_summaries"),
            context = text("context_window")?.toIntOrNull()?.takeIf { it > 0 },
            fast = "priority" in values("service_tiers", "id").orEmpty() ||
                "fast" in values("additional_speed_tiers").orEmpty(),
            image = inputs == null || "image" in inputs,
            audio = "audio" in inputs.orEmpty(),
            original = flag("supports_image_detail_original") == true,
            search = flag("supports_web_search") ?: text("web_search_tool_type")?.let { it != "disabled" },
            listed = text("visibility") == "list",
            maxContext = text("max_context_window")?.toIntOrNull()?.takeIf { it > 0 },
            useResponsesLite = flag("use_responses_lite"),
        )
    }.distinctBy { it.slug }
}
