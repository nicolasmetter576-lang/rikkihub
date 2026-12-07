package me.rerere.rikkihub.web.routes

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.contentLength
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import me.rerere.common.prompt.ImportReport
import me.rerere.common.prompt.PromptIssue
import me.rerere.common.prompt.PromptParseResult
import me.rerere.common.prompt.PromptRegistry
import me.rerere.common.prompt.PromptTemplate
import me.rerere.common.prompt.PromptTemplateCodec
import me.rerere.rikkihub.data.ai.prompts.freePromptTemplateId
import me.rerere.rikkihub.data.ai.prompts.promptImportState
import me.rerere.rikkihub.data.ai.prompts.promptKnownToolNames
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.web.ApiException
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.ConflictException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.PayloadTooLargeException

/**
 * 提示词模板：选全局模板、列出模板（不含条目正文）、导入（先 `dryRun` 预览再提交）、导出、删除自定义模板。
 * 逐条编辑在 App 里做；这里只管选择、导入导出。助手选模板走 `PUT /api/assistants/{id}/prompt-template`。
 */
fun Route.promptTemplateRoutes(settingsStore: SettingsStore) {
    route("/prompt-templates") {
        get {
            call.respond(HttpStatusCode.OK, projectPromptTemplates(settingsStore.settingsFlow.value))
        }

        put("/selected") {
            val id = (call.receive<JsonObject>()["id"] as? JsonPrimitive)?.contentOrNull
                ?: throw BadRequestException("id is required")
            var failure: ApiException? = null
            settingsStore.update { latest ->
                runCatching { selectPromptTemplate(latest, id) }.getOrElse {
                    failure = it as? ApiException ?: throw it
                    latest
                }
            }
            failure?.let { throw it }
            call.respond(HttpStatusCode.OK, projectPromptTemplates(settingsStore.settingsFlow.value))
        }

        post("/import") {
            // 请求体是 JSON 包着模板文本，转义后最多约两倍；超过就不读进内存
            if ((call.request.contentLength() ?: 0L) > 2L * PromptTemplateCodec.MAX_IMPORT_BYTES) {
                throw PayloadTooLargeException("Prompt template is too large")
            }
            val request = call.receive<PromptTemplateImportRequest>()
            val parsed = PromptTemplateCodec.parse(request.text, PromptRegistry.data, promptKnownToolNames)
            if (parsed is PromptParseResult.Rejected) {
                call.respond(HttpStatusCode.OK, PromptTemplateImportResult(ok = false, rejection = parsed.reason.name))
                return@post
            }
            parsed as PromptParseResult.Ok
            val preview = previewPromptTemplateImport(settingsStore.settingsFlow.value, parsed.template, parsed.report)
            if (request.dryRun) {
                call.respond(HttpStatusCode.OK, preview)
                return@post
            }
            var failure: ApiException? = null
            settingsStore.update { latest ->
                runCatching { importPromptTemplate(latest, parsed.template, request.mode, request.state) }.getOrElse {
                    failure = it as? ApiException ?: throw it
                    latest
                }
            }
            failure?.let { throw it }
            call.respond(HttpStatusCode.OK, preview.copy(applied = true))
        }

        get("/{id}/export") {
            val id = call.parameters["id"].orEmpty()
            val settings = settingsStore.settingsFlow.value
            val template = findPromptTemplate(settings, id) ?: throw NotFoundException("Prompt template not found")
            val full = call.request.queryParameters["mode"] == "full" || template.id in PromptRegistry.data.builtins
            call.respondText(PromptTemplateCodec.export(template, PromptRegistry.data, full), ContentType.Application.Json)
        }

        delete("/{id}") {
            val id = call.parameters["id"].orEmpty()
            var failure: ApiException? = null
            settingsStore.update { latest ->
                runCatching { deletePromptTemplate(latest, id) }.getOrElse {
                    failure = it as? ApiException ?: throw it
                    latest
                }
            }
            failure?.let { throw it }
            call.respond(HttpStatusCode.OK, projectPromptTemplates(settingsStore.settingsFlow.value))
        }
    }
}

@Serializable
data class PromptTemplateSummaryDto(
    val id: String,
    val name: String,
    val builtin: Boolean,
    val base: String? = null,
    val locale: String? = null,
    val entries: Int,
    /** 当前有几处在用它：全局选择算一处，每个选了它的助手算一处。 */
    val usedBy: Int,
)

@Serializable
data class PromptTemplateAssistantDto(val id: String, val name: String, val promptTemplateId: String? = null)

@Serializable
data class PromptTemplatesDto(
    val selected: String,
    val templates: List<PromptTemplateSummaryDto>,
    val assistants: List<PromptTemplateAssistantDto>,
)

@Serializable
data class PromptTemplateImportRequest(
    val text: String,
    /** 缺省只预览；提交要显式传 false，并带上预览返回的 `state`。 */
    val dryRun: Boolean = true,
    val state: String? = null,
    /** `add`（id 已存在则冲突）、`overwrite`（id 必须已存在）、`save_new`（总是另存为新 id）。 */
    val mode: String = "add",
)

@Serializable
data class PromptIssueDto(val kind: String, val key: String, val detail: String = "")

@Serializable
data class PromptTemplateImportResult(
    val ok: Boolean,
    val rejection: String? = null,
    val id: String? = null,
    val name: String? = null,
    val base: String? = null,
    val entries: Int = 0,
    val dropped: List<PromptIssueDto> = emptyList(),
    val warnings: List<PromptIssueDto> = emptyList(),
    val exists: Boolean = false,
    val affected: Int = 0,
    /** 和底版文字不一样的条目数。 */
    val changed: Int = 0,
    val affectedAssistants: List<String> = emptyList(),
    /** 带链接或命令样内容的条目键。 */
    val suspicious: List<String> = emptyList(),
    /** 提交时原样带回；期间别处改动过就 409。 */
    val state: String? = null,
    val applied: Boolean = false,
)

private fun PromptIssue.toDto() = PromptIssueDto(kind.name, key, detail)

internal fun findPromptTemplate(settings: Settings, id: String): PromptTemplate? =
    PromptRegistry.data.builtins[id] ?: settings.promptTemplates.firstOrNull { it.id == id }

private fun Settings.usedBy(id: String): Int =
    assistants.count { it.promptTemplateId == id } + if (promptTemplateId == id) 1 else 0

internal fun projectPromptTemplates(settings: Settings): PromptTemplatesDto {
    val data = PromptRegistry.data
    val builtins = PromptRegistry.BUILTIN_IDS.map { id ->
        val template = data.builtins.getValue(id)
        PromptTemplateSummaryDto(id, template.name, builtin = true, locale = template.locale, entries = template.entries.size, usedBy = settings.usedBy(id))
    }
    val custom = settings.promptTemplates.map {
        PromptTemplateSummaryDto(it.id, it.name, builtin = false, base = it.base, locale = data.localeOf(it), entries = it.entries.size, usedBy = settings.usedBy(it.id))
    }
    return PromptTemplatesDto(
        selected = settings.promptTemplateId,
        templates = builtins + custom,
        assistants = settings.assistants.map { PromptTemplateAssistantDto(it.id.toString(), it.name, it.promptTemplateId) },
    )
}

internal fun selectPromptTemplate(settings: Settings, id: String): Settings {
    if (findPromptTemplate(settings, id) == null) throw BadRequestException("Unknown prompt template")
    return settings.copy(promptTemplateId = id)
}

internal fun deletePromptTemplate(settings: Settings, id: String): Settings {
    if (id in PromptRegistry.data.builtins) throw BadRequestException("Built-in templates cannot be deleted")
    if (settings.promptTemplates.none { it.id == id }) throw NotFoundException("Prompt template not found")
    // 引用它的全局选择和助手选择不改写，解析时回落（见 Settings.promptTemplateFor）
    return settings.copy(promptTemplates = settings.promptTemplates.filterNot { it.id == id })
}

internal fun previewPromptTemplateImport(settings: Settings, template: PromptTemplate, report: ImportReport) =
    PromptTemplateImportResult(
        ok = true,
        id = template.id,
        name = template.name,
        base = template.base,
        entries = template.entries.size,
        changed = PromptTemplateCodec.changedFromBase(template, PromptRegistry.data),
        dropped = report.dropped.map { it.toDto() },
        warnings = report.warnings.map { it.toDto() },
        exists = settings.promptTemplates.any { it.id == template.id },
        affected = settings.usedBy(template.id),
        affectedAssistants = settings.assistants.filter { it.promptTemplateId == template.id }.map { it.name },
        suspicious = PromptTemplateCodec.suspiciousKeys(template),
        state = settings.promptImportState(template.id),
    )

/** 在最新设置上提交导入：状态必须与预览时（[state]）和 [mode] 一致，否则让调用方重新预览。 */
internal fun importPromptTemplate(settings: Settings, template: PromptTemplate, mode: String, state: String?): Settings {
    if (mode != "save_new" && settings.promptImportState(template.id) != state) {
        throw ConflictException("Settings changed since the preview; preview again")
    }
    val existing = settings.promptTemplates.any { it.id == template.id }
    val target = when (mode) {
        "add" -> {
            if (existing) throw ConflictException("A template with this id already exists")
            template
        }
        "overwrite" -> {
            if (!existing) throw ConflictException("The template to overwrite no longer exists")
            template
        }
        "save_new" -> template.copy(id = settings.freePromptTemplateId(template.id))
        else -> throw BadRequestException("mode must be add, overwrite or save_new")
    }
    return settings.copy(promptTemplates = settings.promptTemplates.filterNot { it.id == target.id } + target)
}
