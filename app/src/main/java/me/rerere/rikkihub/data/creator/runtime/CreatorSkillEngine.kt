package me.rerere.rikkihub.data.creator.runtime

import kotlinx.serialization.json.*
import me.rerere.rikkihub.data.ai.SENSITIVE_QUERY_PARAMS
import me.rerere.rikkihub.data.creator.session.CreatorListObjectsInput
import me.rerere.rikkihub.data.creator.session.CreatorObjectKind
import me.rerere.rikkihub.data.creator.storage.CreatorReadDomain
import me.rerere.rikkihub.data.management.adapters.SettingsCollectionInterpreter
import me.rerere.rikkihub.utils.JsonInstant

internal object CreatorSkillEngine {
    suspend fun readObject(surface: CreatorToolSurface, kind: CreatorObjectKind, args: JsonObject): String {
        val id = args.getValue("id").jsonPrimitive.content
        val requested = args["fields"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet().orEmpty()
        val fields = if (kind == CreatorObjectKind.CONVERSATION && requested.isEmpty()) setOf("title") else requested
        val count = args["lastMessages"]?.jsonPrimitive?.intOrNull?.coerceAtLeast(0) ?: 0
        return when (val result = surface.readDomain.read(kind, id, fields, count)) {
            is CreatorReadDomain.DetailResult.Missing -> errorResult(result.code, result.detail)
            is CreatorReadDomain.DetailResult.Ok -> {
                val output = result.output
                buildJsonObject {
                    put("kind", kind.name)
                    put("id", id)
                    val projected = output.contentJson.redacted()
                    val field = fields.singleOrNull()
                    val value = field?.let { (projected as? JsonObject)?.get(it) as? JsonPrimitive }
                    val length = args["length"]?.jsonPrimitive?.intOrNull
                    if (field != null && value?.isString == true && (length != null || "offset" in args)) {
                        val text = value.content
                        val total = text.codePointCount(0, text.length)
                        val offset = (args["offset"]?.jsonPrimitive?.intOrNull ?: 0).coerceIn(0, total)
                        val end = offset + (length ?: total).coerceIn(0, total - offset)
                        put("contentJson", buildJsonObject {
                            put(field, text.substring(text.offsetByCodePoints(0, offset), text.offsetByCodePoints(0, end)))
                        })
                        put("offset", offset)
                        put("total", total)
                        if (end < total) put("nextOffset", end)
                    } else put("contentJson", projected)
                    output.readOnly?.let { put("readOnly", it.redacted()) }
                    output.refs?.let { put("refs", JsonInstant.encodeToJsonElement(it).redacted()) }
                    output.hint?.let { put("hint", it.safeText()) }
                }.toString()
            }
        }
    }

    private fun errorResult(code: String, detail: String) = CreatorToolSurface.unavailableJson(code, detail)

    suspend fun listObjects(surface: CreatorToolSurface, kind: CreatorObjectKind, args: JsonObject): String {
        val input = JsonInstant.decodeFromJsonElement<CreatorListObjectsInput>(args)
        val result = surface.readDomain.list(input)
        if (result !is CreatorReadDomain.ReadResult.Ok) return errorResult("UNAVAILABLE", "Directory unavailable.")
        val items = result.output.items
        val data = buildJsonObject {
            put("kind", kind.name)
            put("items", JsonArray(items.map { item ->
                buildJsonObject {
                    put("id", item.id.safeText())
                    put("title", item.title.safeText())
                }
            }))
            result.output.nextPageToken?.let { put("nextPageToken", it) }
        }
        return data.toString()
    }

    private val credentialPattern = Regex(
        """(?i)-----BEGIN [A-Z ]*PRIVATE KEY-----[\s\S]*?(?:-----END [A-Z ]*PRIVATE KEY-----|$)|\b(?:sk-[a-z0-9_-]{12,}|AIza[a-z0-9_-]{24,}|gh[pousr]_[a-z0-9]{20,})\b|""" +
            """\bbearer\s+[a-z0-9._~+/=-]{6,}|https?://[^\s/@]+:[^\s/@]+@|""" +
            """(?:\b(?:api[_ -]?key|access[_ -]?token|refresh[_ -]?token|authorization|password|client[_ -]?secret|private[_ -]?key)|密钥|密码)["']?\s*[:=：]\s*(?:"[^"]*"|'[^']*'|(?:bearer\s+)?[^\s"',]+)|""" +
            """[?&](?:${SENSITIVE_QUERY_PARAMS.joinToString("|")})=[^&#\s]+"""
    )

    fun containsCredential(text: String): Boolean = credentialPattern.containsMatchIn(text)

    internal fun redactCredentials(text: String): String = credentialPattern.replace(text, "[hidden]")

    private val protectedFields = (SettingsCollectionInterpreter.providerSecretFields + setOf(
        "customHeaders", "customBodies", "providerOverwrite", "balanceOption", "quotaQuery", "accessToken", "refreshToken",
        "password", "authorization", "credentials", "headers", "clientSecret", "cookie",
    )).mapTo(mutableSetOf()) { it.lowercase() }

    private fun isProtectedField(key: String) = key.filter(Char::isLetterOrDigit).lowercase() in protectedFields

    private fun String.safeText(): String = redactCredentials(this)

    private fun JsonElement.redacted(): JsonElement = when (this) {
        is JsonObject -> buildJsonObject {
            for ((key, value) in this@redacted.jsonObject) {
                if (!isProtectedField(key) && !containsCredential(key)) put(key, value.redacted())
            }
        }
        is JsonArray -> JsonArray(map { it.redacted() })
        is JsonPrimitive -> if (isString) JsonPrimitive(content.safeText()) else this
    }

    fun describe(kind: CreatorObjectKind, command: String?): String {
        val full = CreatorSchemaCatalog.describe(kind, command)
        if (kind != CreatorObjectKind.PROVIDER) return full.toString()
        return buildJsonObject {
            put("kind", kind.name)
            put("summary", "Manage providers and their order. Credentials and custom headers belong in Settings > Providers.")
            put("fields", JsonArray(full.getValue("fields").jsonArray.filterNot {
                isProtectedField(it.jsonPrimitive.content.substringAfter("] ").substringBefore(':'))
            }))
            put("commands", JsonArray(full.getValue("commands").jsonArray.map { item ->
                buildJsonObject {
                    put("command", item.jsonObject.getValue("command"))
                    put("params", item.jsonObject.getValue("params").jsonPrimitive.content.replace(", apiKey", ""))
                    put("example", item.jsonObject.getValue("example").redacted())
                }
            }))
        }.toString()
    }

}
