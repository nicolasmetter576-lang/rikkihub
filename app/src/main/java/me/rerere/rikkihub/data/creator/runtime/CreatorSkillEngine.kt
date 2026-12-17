package me.rerere.rikkihub.data.creator.runtime

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.ai.core.InputSchema
import me.rerere.ai.core.MessageRole
import me.rerere.ai.core.Tool
import me.rerere.ai.core.ToolProgressException
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.rikkihub.data.ai.GenerationChunk
import me.rerere.rikkihub.data.ai.GenerationLoop
import me.rerere.rikkihub.data.ai.SENSITIVE_QUERY_PARAMS
import me.rerere.rikkihub.data.ai.prompts.promptTexts
import me.rerere.rikkihub.data.ai.tools.ChatToolSnapshot
import me.rerere.rikkihub.data.ai.tools.applyBuiltinOverrides
import me.rerere.rikkihub.data.ai.tools.buildToolBindings
import me.rerere.rikkihub.data.ai.tools.builtinToolPlaceholders
import me.rerere.rikkihub.data.ai.tools.isToolCapableChatModel
import me.rerere.rikkihub.data.creator.CreatorSkillRequest
import me.rerere.rikkihub.data.creator.definition.AssistantRegistry
import me.rerere.rikkihub.data.creator.definition.CreatorAssistantDefinition.ToolIds
import me.rerere.rikkihub.data.creator.session.CreatorCanonicalizer
import me.rerere.rikkihub.data.creator.session.CreatorListObjectsInput
import me.rerere.rikkihub.data.creator.session.CreatorObjectKind
import me.rerere.rikkihub.data.creator.storage.CreatorReadDomain
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import me.rerere.rikkihub.data.management.adapters.SettingsCollectionInterpreter
import me.rerere.rikkihub.data.management.proposal.ProposalStatus
import me.rerere.rikkihub.data.model.Assistant
import me.rerere.rikkihub.data.model.AssistantPresets
import me.rerere.rikkihub.service.ContextMaintenance
import me.rerere.rikkihub.utils.JsonInstant
import me.rerere.rikkihub.utils.JsonInstantPretty
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlin.uuid.Uuid

class CreatorSkillEngine(
    private val context: Context,
    private val settingsStore: SettingsStore,
    private val generationLoop: GenerationLoop,
    private val surface: CreatorToolSurface,
) {
    suspend fun run(
        request: CreatorSkillRequest,
        onPermission: suspend (String) -> Boolean,
        onProgress: (String) -> Unit,
    ): String = withContext(Dispatchers.IO) {
        request.checkActive()
        val settings = settingsStore.settingsFlow.value
        val model = settings.findModelById(Uuid.parse(request.modelId))
        val provider = model?.findProvider(settings.providers)
        require(model != null && isToolCapableChatModel(model) && provider != null && provider.enabled &&
            model.findProvider(settings.providers, checkOverwrite = false)?.enabled == true) {
            tr("请选择支持工具的可用聊天模型。", "Select an available chat model with tool support.")
        }
        Run(request, settings, model, provider, onPermission, onProgress).generate()
    }

    private fun tr(zh: String, en: String): String =
        if (context.resources.configuration.locales[0].language == "zh") zh else en

    private inner class Run(
        val request: CreatorSkillRequest,
        val settings: Settings,
        val model: Model,
        val provider: ProviderSetting,
        val onPermission: suspend (String) -> Boolean,
        val onProgress: (String) -> Unit,
    ) {
        private val session = Uuid.parse(request.sessionId)
        private val source = CreatorCallSource(session, request.runId, Uuid.random().toString())
        private val target = settings.assistants.firstOrNull { it.id.toString() == request.targetId &&
            !AssistantRegistry.isReservedAssistantId(it.id) }
        private val recipient = "${provider.destination()} · ${model.modelId.safeText()}"
        private val decisions = mutableMapOf<String, Boolean>()
        private val probes = mutableMapOf<String, String>()
        private val texts = settings.promptTexts(settings.assistants.find { it.id.toString() == request.assistantId })

        private fun checkCurrent() {
            request.checkActive()
            val latest = settingsStore.settingsFlow.value
            check(latest.findModelById(model.id) == model &&
                model.findProvider(latest.providers) == provider &&
                model.findProvider(latest.providers, checkOverwrite = false)?.enabled == true) {
                tr("模型或提供商已更改，请核对后重新发送。", "Model or provider changed. Check the destination and send again.")
            }
        }

        suspend fun generate(): String {
            require(listOf(request.prompt, request.quote, request.previous).none(::containsCredential)) {
                tr("检测到疑似凭据，请在提供商设置中填写。", "Enter credentials in provider settings.")
            }
            val instructions = context.assets.open("system_skills/rikkihub-creator/SKILL.md").bufferedReader().use { it.readText() }
            val assistant = Assistant(
                id = request.assistantId.takeIf { it.isNotBlank() }?.let(Uuid::parse) ?: session,
                chatModelId = model.id,
                promptPreset = AssistantPresets.withSystemPrompt(instructions),
            )
            val message = buildJsonObject {
                target?.let {
                    putJsonObject("selectedAssistant") {
                        put("id", it.id.toString())
                        put("name", it.name.safeText())
                    }
                }
                if (request.previous.isNotBlank()) put("earlierWork", request.previous)
                if (request.quote.isNotBlank()) put("quotedText", request.quote)
                put("request", request.prompt)
            }
            val statuses = status(null)
            val messages = buildList {
                if (statuses.isNotEmpty()) add(UIMessage.user("<creator_proposal_updates>$statuses</creator_proposal_updates>")
                    .copy(isSynthetic = true))
                add(UIMessage.user(message.toString()))
            }
            var reply = ""
            try {
                generationLoop.generateTextObserved(
                    settings = settings,
                    assistant = assistant,
                    model = model.copy(tools = emptySet()),
                    messages = messages,
                    conversationId = session,
                    maxSteps = 24,
                    exposeUpload = false,
                    toolSnapshotProvider = ::snapshot,
                    promptTexts = texts,
                ).collect { chunk ->
                    when (chunk) {
                        is GenerationChunk.Messages -> Unit
                        is GenerationChunk.StepFinished -> {
                            reply = chunk.stepMessages?.lastOrNull()?.takeIf { it.role == MessageRole.ASSISTANT }
                                ?.parts.orEmpty().takeLastWhile { it !is UIMessagePart.Tool }
                                .filterIsInstance<UIMessagePart.Text>().joinToString("") { it.text }.trim()
                        }
                        is GenerationChunk.GenerationEnd -> check(chunk.reason == GenerationChunk.GenerationEnd.Reason.COMPLETED) {
                            tr("本次配置未完成，请缩小改动范围后重试。", "Configuration did not finish. Try fewer changes.")
                        }
                    }
                }
            } catch (_: Published) {
                currentCoroutineContext().ensureActive()
                return tr("已生成改动，核对并应用后生效。", "Changes are ready to review and apply.")
            }
            checkCurrent()
            check(reply.isNotBlank()) { tr("模型没有返回内容，请重试。", "The model returned no answer. Try again.") }
            return reply.safeText()
        }

        private suspend fun snapshot(): ChatToolSnapshot {
            currentCoroutineContext().ensureActive()
            checkCurrent()
            val tools = surface.tools(session)
                .applyBuiltinOverrides(settings.toolOverrides, builtinToolPlaceholders() + CreatorToolSurface.placeholders(), texts = texts)
                .map { scopedTool(it) }
            return ChatToolSnapshot(
                tools = tools,
                bindings = buildToolBindings(tools),
                texts = texts,
                sensitiveContent = true,
                isCurrent = {
                    checkCurrent()
                    true
                },
            )
        }

        private fun scopedTool(tool: Tool): Tool {
            val id = tool.name
            val schema = tool.parameters() as InputSchema.Obj
            val parameters = when (id) {
                ToolIds.READ_OBJECT -> schema.copy(properties = buildJsonObject {
                    schema.properties.forEach { (key, value) -> put(key, value) }
                    putJsonObject("fields") {
                        put("type", "array")
                        putJsonObject("items") { put("type", "string") }
                        put("description", "Only the contentJson or readOnly field names needed for this task. For the selected assistant the default is name and enabled.")
                    }
                    putJsonObject("lastMessages") {
                        put("type", "integer")
                        put("description", "CONVERSATION: include this many newest selected messages, 1..50. Default none.")
                    }
                })
                ToolIds.TEST_PROVIDER -> schema.copy(properties = buildJsonObject {
                    schema.properties.forEach { (key, value) -> put(key, value) }
                    putJsonObject("listModels") {
                        put("type", "boolean")
                        put("description", "true = fetch model names only, without sending a test message.")
                    }
                })
                else -> schema
            }
            return tool.copy(
                description = tool.description + when (id) {
                    ToolIds.READ_OBJECT -> " In this panel only authorized fields are returned. Use fields and lastMessages to limit the scope."
                    ToolIds.TEST_PROVIDER -> " In this panel listModels=true ONLY fetches names. Testing always needs a separate explicit request."
                    ToolIds.GET_CHANGE_STATUS -> " In this panel the result only includes authorized proposal IDs and states."
                    else -> ""
                },
                parameters = { parameters },
                systemPrompt = { current, history ->
                    tool.systemPrompt(current, history)
                        .replace("the Proposals button at the top right of this chat", "the changes shown in this panel")
                        .replace("聊天右上角的「提案」按钮处", "本面板显示的改动中")
                },
                executeWithContext = null,
                execute = { args ->
                    currentCoroutineContext().ensureActive()
                    checkCurrent()
                    val result = try {
                        execute(id, args.jsonObject)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (progress: ToolProgressException) {
                        throw progress
                    } catch (_: IllegalArgumentException) {
                        errorResult("INVALID", "Check the arguments with creator_describe.")
                    } catch (_: Exception) {
                        errorResult("UNAVAILABLE", "The operation could not be completed.")
                    }
                    listOf(UIMessagePart.Text(result))
                },
            )
        }

        private suspend fun execute(id: String, args: JsonObject): String {
            if (args.hasCredentials()) return errorResult("CREDENTIALS", "Use Settings > Providers for credentials and headers.")
            val kind = args.string("kind")?.let(CreatorObjectKind::parse)
            onProgress(when (id) {
                ToolIds.PREVIEW_CHANGE, ToolIds.PROPOSE_UNDO -> tr("正在核对改动", "Checking changes")
                ToolIds.CLI_CONTEXT -> tr("正在核对 CLI 上下文", "Checking CLI context")
                ToolIds.TEST_PROVIDER -> tr("正在核对连接", "Checking the connection")
                else -> tr("正在核对配置", "Checking settings")
            })
            return when (id) {
                ToolIds.LIST_OBJECTS -> listObjects(requireNotNull(kind), args)
                ToolIds.READ_OBJECT -> readObject(requireNotNull(kind), args)
                ToolIds.DESCRIBE -> describe(requireNotNull(kind), args.string("command"))
                ToolIds.GET_CHANGE_STATUS -> status(args.string("proposalId")).toString()
                ToolIds.PREVIEW_CHANGE, ToolIds.PROPOSE_UNDO -> preview(id, args)
                ToolIds.TEST_PROVIDER -> probes.getOrPut(CreatorCanonicalizer.canonicalDigest(args)) { probe(args) }
                ToolIds.CLI_CONTEXT -> when (args.string("action")) {
                    "guide" -> ContextMaintenance.guide()
                    "status" -> ContextMaintenance.status()
                    "refresh" -> probes.getOrPut("refresh") { refresh() }
                    else -> errorResult("BAD_INPUT", "Expected guide, status or refresh.")
                }
                else -> errorResult("UNKNOWN_TOOL", "Tool unavailable.")
            }
        }

        private suspend fun listObjects(kind: CreatorObjectKind, args: JsonObject): String {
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
            if (kind == CreatorObjectKind.ASSISTANT && items.size == 1 && items.single().id == request.targetId) {
                return data.toString()
            }
            val scope = tr("${kind.label()}名称和标识（${items.size} 项）", "${kind.label()} names and IDs (${items.size})")
            val filter = input.filter.takeIf { it.isNotBlank() }?.let { tr("，搜索「$it」", ", search “$it”") }.orEmpty()
            return share(scope + filter, data)
        }

        private suspend fun readObject(kind: CreatorObjectKind, args: JsonObject): String {
            val id = requireNotNull(args.string("id"))
            val fields = args["fields"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet().orEmpty()
            val count = args["lastMessages"]?.jsonPrimitive?.intOrNull ?: 0
            require(count in 0..50)
            if (kind == CreatorObjectKind.ASSISTANT && target != null && id == target.id.toString() &&
                fields.all { it == "name" || it == "enabled" }) {
                return buildJsonObject {
                    put("id", id)
                    putJsonObject("contentJson") {
                        put("name", target.name.safeText())
                        put("enabled", target.enabled)
                    }
                    put("note", "For other settings request the necessary field names explicitly.")
                }.toString()
            }
            val result = surface.readDomain.read(kind, id)
            if (result !is CreatorReadDomain.DetailResult.Ok) return errorResult("UNAVAILABLE", "Object unavailable.")
            val output = result.output
            if (output.truncated) return errorResult("TOO_LARGE", "Cannot read the whole object. Ask for a selected excerpt.")
            val conversation = kind == CreatorObjectKind.CONVERSATION
            val requested = fields.ifEmpty { if (conversation) setOf("title") else emptySet() }
            val writable = output.contentJson.jsonObject.filterKeys { requested.isEmpty() || it in requested }
            val readOnly = buildJsonObject {
                output.readOnly.orEmpty().forEach { (key, value) ->
                    if (key in requested && key != "nodes") put(key, value)
                }
                if (conversation && count > 0) {
                    val nodes = output.readOnly?.get("nodes")?.jsonArray.orEmpty().takeLast(count)
                    put("nodes", JsonArray(nodes.map { element ->
                        val node = element.jsonObject
                        val index = node.getValue("selectIndex").jsonPrimitive.intOrNull ?: 0
                        buildJsonObject {
                            put("nodeId", node.getValue("nodeId"))
                            put("selectIndex", index)
                            put("selected", node.getValue("candidates").jsonArray[index])
                        }
                    }))
                }
            }
            val data = buildJsonObject {
                put("kind", kind.name)
                put("id", id)
                put("contentJson", JsonObject(writable).redacted())
                if (readOnly.isNotEmpty()) put("readOnly", readOnly.redacted())
                if ("refs" in requested) {
                    putJsonObject("refs") { output.refs?.forEach { (key, value) -> put(key, value.safeText()) } }
                }
            }
            val title = (output.contentJson.jsonObject.string("name") ?: output.contentJson.jsonObject.string("title"))
                ?.safeText()?.takeIf { it.isNotBlank() }?.let { "「$it」" }.orEmpty()
            val scope = if (conversation && count > 0) {
                val size = readOnly.getValue("nodes").jsonArray.size
                tr("$title 当前分支最后 $size 条消息及所列字段，不含附件或其他候选",
                    "Last $size messages on the selected branch of $title and the fields below, excluding files and alternatives")
            } else "${kind.label()} $title"
            return share(scope, data)
        }

        private suspend fun share(scope: String, data: JsonObject): String {
            val content = data.toString()
            val key = CreatorCanonicalizer.canonicalDigest(data)
            val approved = decisions.getOrPut(key) {
                val heading = tr("将以下${scope}发送给 $recipient？仅限本次配置，可拒绝并手动填写。",
                    "Send $scope to $recipient for this request? You can decline and provide the details yourself.")
                val preview = data["items"]?.jsonArray?.joinToString("\n") {
                    "${it.jsonObject.string("title")} · ${it.jsonObject.string("id")}"
                } ?: JsonInstantPretty.encodeToString(JsonObject.serializer(), data)
                onPermission("$heading\n\n$preview")
            }
            currentCoroutineContext().ensureActive()
            checkCurrent()
            return if (approved) content else errorResult("DENIED", "The user declined. Continue with the supplied text only.")
        }

        private suspend fun status(id: String?): JsonArray {
            if (request.proposalIds.isEmpty()) return JsonArray(emptyList())
            val proposals = surface.bridge.sessionProposals(session).filter {
                it.proposalId in request.proposalIds && it.runId?.startsWith("skill:") == true &&
                    (id == null || it.proposalId == id)
            }
            return JsonArray(proposals.sortedByDescending { it.createdAtMillis }.take(30).map {
                buildJsonObject {
                    put("proposalId", it.proposalId)
                    put("status", it.status.name)
                }
            })
        }

        private suspend fun preview(id: String, args: JsonObject): String {
            if (id == ToolIds.PROPOSE_UNDO) {
                val original = status(requireNotNull(args.string("proposalId"))).singleOrNull()
                if (original?.jsonObject?.string("status") != ProposalStatus.APPLIED.name) {
                    return errorResult("NOT_APPLIED", "No such applied change for this configuration.")
                }
            }
            checkCurrent()
            val raw = surface.execute(id, source, args).filterIsInstance<UIMessagePart.Text>().single().text
            val result = JsonInstant.parseToJsonElement(raw).jsonObject
            val ids = result["proposals"]?.jsonArray.orEmpty().map { it.jsonObject.getValue("proposalId").jsonPrimitive.content }
            if (ids.isNotEmpty()) {
                currentCoroutineContext().ensureActive()
                checkCurrent()
                try {
                    request.publish(ids)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    throw ToolProgressException(failure)
                }
                // GenerationLoop unwraps progress signals without echoing them to the model.
                throw ToolProgressException(Published())
            }
            // Management diagnostics, paths and diffs can contain data the model was never authorized to read.
            val reasons = result["rejected"]?.jsonArray.orEmpty().map {
                val rejection = it.jsonObject
                buildJsonObject {
                    put("index", rejection.getValue("index"))
                    put("code", rejection.getValue("code"))
                }
            }
            return buildJsonObject {
                put("status", "unavailable")
                put("reason", result.string("reason") ?: "REJECTED")
                put("rejected", JsonArray(reasons))
                put("note", "Nothing was proposed. Check the operation formats with creator_describe before retrying.")
            }.toString()
        }

        private suspend fun probe(args: JsonObject): String {
            val tester = surface.providerTester ?: return errorResult("UNAVAILABLE", "No provider tester.")
            val raw = tester.test(args) { service, selected, message ->
                val destination = service.destination()
                val action = if (selected == null) {
                    tr("只向 $destination 查询可用模型名称，不发送测试消息。", "Fetch only model names from $destination. No test message.")
                } else {
                    tr("向 $destination 的 ${selected.modelId.safeText()} 发送一条测试消息，可能产生费用。",
                        "Send a test message to ${selected.modelId.safeText()} at $destination? This may incur charges.") + "\n\n$message"
                }
                val notice = tr("会使用保存的连接凭据，仅将结果状态或模型名称告知 $recipient。",
                    "Uses saved credentials. Only status or model names will be shared with $recipient.")
                val approved = onPermission("$action\n\n$notice")
                currentCoroutineContext().ensureActive()
                checkCurrent()
                approved && settingsStore.settingsFlow.value.providers.find { it.id == service.id } == service
            }
            val response = JsonInstant.parseToJsonElement(raw).jsonObject
            if (response["reason"] != null) return errorResult(response.string("reason")!!, "No request was sent.")
            return buildJsonObject {
                for (key in listOf("ok", "latencyMs", "remoteModels", "remoteModelCount")) {
                    response[key]?.let { put(key, it) }
                }
                if (response.string("remoteModelsError") != null || response.string("error") != null) {
                    put("error", "Provider request failed. Check the saved connection in Settings.")
                }
            }.redacted().toString()
        }

        private suspend fun refresh(): String {
            val approved = onPermission(tr("在本机重新校准 CLI 上下文并重建适用记录？只向 $recipient 发送检查状态。",
                "Recalibrate CLI context locally and rebuild eligible records? Only status will be sent to $recipient."))
            currentCoroutineContext().ensureActive()
            checkCurrent()
            if (!approved) return errorResult("DENIED", "The user declined recalibration.")
            return if (ContextMaintenance.refresh() >= 0) ContextMaintenance.status()
                else errorResult("FAILED", "Recalibration did not finish.")
        }

        private fun CreatorObjectKind.label(): String = tr(when (this) {
            CreatorObjectKind.ASSISTANT -> "助手"
            CreatorObjectKind.ASSISTANT_TAG -> "助手标签"
            CreatorObjectKind.QUICK_MESSAGE -> "快捷消息"
            CreatorObjectKind.LOREBOOK -> "世界书"
            CreatorObjectKind.LOREBOOK_ENTRY -> "世界书条目"
            CreatorObjectKind.PRESET_ENTRY -> "提示词条目"
            CreatorObjectKind.MODE_INJECTION -> "提示词库"
            CreatorObjectKind.TAVERN_SETTINGS -> "酒馆设置"
            CreatorObjectKind.REGEX_SCRIPT -> "正则脚本"
            CreatorObjectKind.DICE -> "骰子"
            CreatorObjectKind.SKILL -> "技能"
            CreatorObjectKind.SUBAGENT_PRESET -> "专家预设"
            CreatorObjectKind.DEFAULT_SLOT -> "默认模型"
            CreatorObjectKind.MODEL_DEFINITION -> "模型"
            CreatorObjectKind.PROMPT -> "默认提示词"
            CreatorObjectKind.CONVERSATION -> "会话"
            CreatorObjectKind.CHARACTER -> "角色卡"
            CreatorObjectKind.PROVIDER -> "提供商"
            CreatorObjectKind.BOARD_PRESET -> "看板预设"
            CreatorObjectKind.BOARD_SKIN -> "看板皮肤"
            CreatorObjectKind.BOARD_BLUEPRINT -> "看板蓝图"
            CreatorObjectKind.MCP_SERVER -> "MCP 服务器"
            CreatorObjectKind.WORKSPACE -> "工作区"
        }, name.lowercase().replace('_', ' '))
    }

    private class Published : RuntimeException()

    companion object {
        private val credentialPattern = Regex(
            """(?i)-----BEGIN [A-Z ]*PRIVATE KEY-----|\b(?:sk-[a-z0-9_-]{12,}|AIza[a-z0-9_-]{24,}|gh[pousr]_[a-z0-9]{20,})\b|""" +
                """\bbearer\s+[a-z0-9._~+/=-]{6,}|https?://[^\s/@]+:[^\s/@]+@|""" +
                """(?:\b(?:api[_ -]?key|access[_ -]?token|refresh[_ -]?token|authorization|password|client[_ -]?secret|private[_ -]?key)|密钥|密码)["']?\s*[:=：]\s*["']?[^\s"',]{4,}|""" +
                """[?&](?:${SENSITIVE_QUERY_PARAMS.joinToString("|")})=[^&#\s]+"""
        )

        fun containsCredential(text: String): Boolean = credentialPattern.containsMatchIn(text)

        private val protectedFields = (SettingsCollectionInterpreter.providerSecretFields + setOf(
            "customHeaders", "customBodies", "providerOverwrite", "balanceOption", "accessToken", "refreshToken",
            "password", "authorization", "credentials", "headers", "clientSecret", "cookie",
        )).mapTo(mutableSetOf()) { it.lowercase() }

        private fun isProtectedField(key: String) = key.filter(Char::isLetterOrDigit).lowercase() in protectedFields

        private fun JsonElement.hasCredentials(): Boolean = when (this) {
            is JsonObject -> any { (key, value) -> isProtectedField(key) || containsCredential(key) || value.hasCredentials() }
            is JsonArray -> any { it.hasCredentials() }
            is JsonPrimitive -> isString && containsCredential(content)
        }

        private fun String.safeText(): String = if (containsCredential(this)) "[hidden]" else this

        private fun JsonElement.redacted(): JsonElement = when (this) {
            is JsonObject -> buildJsonObject {
                for ((key, value) in this@redacted.jsonObject) {
                    if (!isProtectedField(key) && !containsCredential(key)) put(key, value.redacted())
                }
            }
            is JsonArray -> JsonArray(map { it.redacted() })
            is JsonPrimitive -> if (isString) JsonPrimitive(content.safeText()) else this
        }

        private fun describe(kind: CreatorObjectKind, command: String?): String {
            val full = CreatorSchemaCatalog.describe(kind, command)
            if (kind != CreatorObjectKind.PROVIDER) return full.toString()
            return buildJsonObject {
                put("kind", kind.name)
                put("summary", "Create or patch a provider. Credentials and custom headers belong in Settings > Providers.")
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

        private fun ProviderSetting.destination(): String {
            val address = when (this) {
                is ProviderSetting.OpenAI -> baseUrl
                is ProviderSetting.Claude -> baseUrl
                is ProviderSetting.Google -> if (vertexAI) "Vertex AI" else baseUrl
                is ProviderSetting.Codex -> "Codex"
                is ProviderSetting.Siwc -> "ChatGPT"
                is ProviderSetting.Antigravity -> "Antigravity"
                is ProviderSetting.Devin -> "Devin"
            }
            val url = address.toHttpUrlOrNull()
            val destination = url?.newBuilder()?.username("")?.password("")?.query(null)?.fragment(null)?.build()?.toString()
                ?: address
            return "${name.safeText()} · ${destination.safeText()}"
        }

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        private fun errorResult(code: String, detail: String): String = CreatorToolSurface.unavailableJson(code, detail)
    }
}
