package me.rerere.rikkihub.web.routes

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveMultipart
import io.ktor.utils.io.jvm.javaio.toInputStream
import me.rerere.ai.provider.AIAvatar
import me.rerere.rikkihub.data.cli.AntigravityCliProvider
import me.rerere.rikkihub.data.cli.CliAgent
import me.rerere.rikkihub.data.cli.CliSourceException
import me.rerere.rikkihub.data.cli.cliProvider
import me.rerere.rikkihub.web.dto.CliProviderStatus
import me.rerere.rikkihub.web.dto.CliHostRequest
import me.rerere.rikkihub.web.dto.CliSlotRequest
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import me.rerere.ai.provider.ApiKeyEntry
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ModelAbility
import me.rerere.ai.provider.VertexServiceAccount
import me.rerere.ai.provider.effectiveApiKeyEntries
import me.rerere.ai.provider.effectiveServiceAccounts
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.util.CredentialHealthStatus
import me.rerere.ai.util.HttpException
import me.rerere.rikkihub.data.creator.runtime.CreatorProviderTester
import me.rerere.rikkihub.data.datastore.DEFAULT_SIWC_PROVIDER_ID
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.files.AIAvatarFiles
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.data.siwc.SiwcFailure
import me.rerere.rikkihub.data.siwc.SiwcProvider
import me.rerere.rikkihub.web.ForbiddenException
import me.rerere.rikkihub.web.PayloadTooLargeException
import me.rerere.rikkihub.web.canUseSiwc
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.NotFoundException
import me.rerere.rikkihub.web.projectModelForWeb
import me.rerere.rikkihub.web.projectProviderForWeb
import me.rerere.rikkihub.web.dto.CreateProviderRequest
import me.rerere.rikkihub.web.dto.RemoteModelsResponse
import me.rerere.rikkihub.web.dto.ReorderIdsRequest
import kotlin.uuid.Uuid
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private const val REMOTE_MODELS_TIMEOUT_MS = 20_000L
private const val MAX_MODEL_ID_LENGTH = 512
private val credentialTargetFields = setOf("type", "baseUrl", "customHeaders", "vertexAI", "useServiceAccount", "location")
// mergeProvider already preserves absent credential pools, secrets, headers and Google switches.
private val providerScalarDefaults = setOf(
    "enabled", "name", "baseUrl", "chatCompletionsPath", "responsesPath", "useResponseApi",
    "includeHistoryReasoning", "promptCaching", "promptCacheTtl", "vertexAI", "useServiceAccount",
    "serviceAccountEmail", "projectId", "location", "clientVersion",
)
private val providerNonCredentialScalars = providerScalarDefaults + setOf(
    "rotationStrategy", "useInteractionsApi", "streamFunctionCallArguments",
)

@Serializable
data class CredentialRuntimeStatusDto(
    val credentialId: String,
    val status: String,
    val cooldownUntil: Long,
    val remainingMillis: Long,
    val consecutiveRateLimits: Int,
    val lastStatusCode: Int? = null,
    val lastErrorSummary: String? = null,
    val modelCooldowns: Map<String, Long> = emptyMap(),
)

@Serializable
data class CredentialStatusResponse(
    val statuses: Map<String, CredentialRuntimeStatusDto>,
)

@Serializable
private data class ProviderEnablement(val enabled: Boolean)

@Serializable
data class ResetCredentialsRequest(
    val credentialId: String? = null,
)

@Serializable
data class TestCredentialRequest(
    val type: String,
    val credentialId: String? = null,
    val key: String? = null,
    val projectId: String? = null,
    val serviceAccountEmail: String? = null,
    val privateKey: String? = null,
    val location: String? = null,
    val expectedTarget: JsonObject? = null,
)

@Serializable
data class TestCredentialResponse(
    val ok: Boolean,
    val modelCount: Int? = null,
    val error: String? = null,
)
@Serializable
data class ModelCapabilitiesResponse(
    val inputModalities: List<Modality>,
    val outputModalities: List<Modality>,
    val abilities: List<ModelAbility>,
    val contextLength: Int?,
    /** models.dev 参考价（美元 / 百万 token），网页端「填入参考价」用 */
    val referencePrice: me.rerere.ai.provider.ModelPricing? = null,
    val recognized: Boolean = false,
)

internal fun modelCapabilitiesFor(modelId: String): ModelCapabilitiesResponse {
    val detected = ModelRegistry.withDetectedCapabilities(Model(modelId = modelId))
    return ModelCapabilitiesResponse(
        inputModalities = detected.inputModalities,
        outputModalities = detected.outputModalities,
        abilities = detected.abilities,
        contextLength = ModelRegistry.MODEL_CONTEXT_LENGTH.getData(modelId)?.let { detected.contextLength },
        referencePrice = ModelRegistry.referencePrice(modelId),
        recognized = ModelRegistry.recognizes(modelId),
    )
}

fun Route.providerRoutes(
    settingsStore: SettingsStore,
    providerManager: ProviderManager,
    chatService: me.rerere.rikkihub.service.ChatService? = null,
    filesManager: FilesManager? = null,
) {
    route("/providers") {
        route("/antigravity-cli") {
            fun runtime() = (providerManager.getProvider("antigravity_cli") as AntigravityCliProvider).runtime
            suspend fun status(): CliProviderStatus {
                val runtime = runtime()
                val settings = settingsStore.settingsFlow.value
                val provider = settings.cliProvider()
                val override = settings.builtInCliEnvOverrides.any { entry ->
                    entry.id == CliAgent.AGY && entry.envVars.any { it.name == "GEMINI_API_KEY" && it.value.isNotBlank() }
                }
                val titleFailures = chatService?.cliTitleFailures?.value?.map(kotlin.uuid.Uuid::toString).orEmpty()
                return CliProviderStatus(provider.hostId, runtime.hosts(), override, provider.needsBinding,
                    runtime.refreshing.value, provider.refreshError, provider.catalog, provider.models,
                    provider.sourceRevision, runtime.queue.states.value, titleFailures)
            }
            get("/status") { call.respond(status()) }
            post("/ensure") {
                try { runtime().ensureCatalogIfNeeded() } catch (_: CliSourceException) { }
                call.respond(status())
            }
            post("/refresh") {
                try { runtime().refresh() } catch (_: CliSourceException) { }
                call.respond(status())
            }
            put("/host") {
                val host = call.receive<CliHostRequest>().hostId ?: throw BadRequestException("Missing hostId")
                if (runtime().hosts().none { it.id == host && it.ready }) throw BadRequestException("本机 CLI 环境未就绪")
                try { runtime().refresh(host) } catch (_: CliSourceException) { }
                call.respond(status())
            }
            post("/preempt/{id}") {
                runtime().queue.preempt(call.parameters["id"].toUuid("queue id"))
                call.respond(status())
            }
            put("/slots/{slot}") {
                val slot = call.parameters["slot"].orEmpty()
                val id = call.request.queryParameters["id"]
                val body = call.receive<JsonObject>()
                settingsStore.update { it.withCliSlot(slot, id, body) }
                call.respond(HttpStatusCode.NoContent)
            }
            post("/reset-effort") {
                val target = call.receive<CliSlotRequest>()
                settingsStore.update { it.withCliSlot(target.slot, target.id, JsonObject(emptyMap()), reset = true) }
                call.respond(HttpStatusCode.NoContent)
            }
            get("/tasks") { call.respond(runtime().pendingLongText(call.longOwner)) }
            delete("/tasks/{id}") {
                val id = call.parameters["id"].orEmpty()
                call.longStreams.discard(call.longOwner, id)
                runtime().discardLongText(id, call.longOwner)
                call.respond(HttpStatusCode.NoContent)
            }
        }
        post {
            val request = call.receive<CreateProviderRequest>()
            val provider = createProvider(request.type, request.name)
            settingsStore.update { settings ->
                settings.copy(providers = settings.providers + provider)
            }
            call.respond(HttpStatusCode.Created, projectProviderForWeb(provider))
        }

        // 添加模型时按型号自动识别图片输入/输出、工具、推理和上下文长度（与 App 同一套识别）
        get("/model-capabilities") {
            val modelId = call.request.queryParameters["modelId"]?.trim().orEmpty()
            if (modelId.isEmpty() || modelId.length > MAX_MODEL_ID_LENGTH) {
                throw BadRequestException("Missing or too long model id")
            }
            call.respond(HttpStatusCode.OK, modelCapabilitiesFor(modelId))
        }

        put("/order") {
            val request = call.receive<ReorderIdsRequest>()
            val ids = parseUuidList(request.ids)
            settingsStore.update { settings ->
                settings.copy(providers = reorderByIds(settings.providers, ids) { it.id })
            }
            call.respond(
                HttpStatusCode.OK,
                kotlinx.serialization.json.JsonArray(
                    settingsStore.settingsFlow.value.providers.map { projectProviderForWeb(it) }
                )
            )
        }

        put("/{id}/enabled") {
            val id = call.parameters["id"].toUuid("providerId")
            val request = call.receive<ProviderEnablement>()
            val saved = updateProvider(settingsStore, id) { it.copyProvider(enabled = request.enabled) }
            call.respond(HttpStatusCode.OK, ProviderEnablement(saved.enabled))
        }

        // PUT /api/providers/{id}/avatar — multipart 图片上传或 JSON emoji/内置图标
        put("/{id}/avatar") {
            val id = call.parameters["id"].toUuid("providerId")
            val (nextAvatar, uploadedRelPath) = receiveValidatedAvatarUpload(call, filesManager)
            try {
                val saved = updateProvider(settingsStore, id) { it.copyProvider(avatar = nextAvatar) }
                uploadedRelPath?.let { filesManager?.attachmentLeases?.release(it) }
                call.respond(HttpStatusCode.OK, projectProviderForWeb(saved))
            } catch (failure: Throwable) {
                uploadedRelPath?.let { path ->
                    filesManager?.releaseDedicatedAvatarPaths(listOf(path), reason = "web-avatar-commit-failed")
                    filesManager?.attachmentLeases?.release(path)
                }
                throw failure
            }
        }

        // DELETE /api/providers/{id}/avatar — 恢复默认自动匹配
        delete("/{id}/avatar") {
            val id = call.parameters["id"].toUuid("providerId")
            val saved = updateProvider(settingsStore, id) { it.copyProvider(avatar = null) }
            call.respond(HttpStatusCode.OK, projectProviderForWeb(saved))
        }

        put("/{id}") {
            val id = call.parameters["id"].toUuid("providerId")
            val body = call.receive<JsonObject>()
            val editBase = body["webProviderEditBase"]?.let {
                it as? JsonObject ?: throw BadRequestException("webProviderEditBase must be an object")
            }
            var previous: ProviderSetting? = null
            var merged: ProviderSetting? = null
            settingsStore.update { current ->
                val existing = current.providers.find { it.id == id }
                    ?: throw NotFoundException("Provider not found")
                previous = existing
                // Older clients send the complete connection. A field edit uses the latest
                // stored scalars, without re-submitting projected credentials as replacements.
                val raw = if (editBase == null) body else {
                    val latest = projectProviderForWeb(existing.copyProvider(models = emptyList()))
                    if (editBase.any { (key, before) -> latest[key] != before && latest[key] != body[key] }) {
                        return@update current
                    }
                    // Untouched non-credential scalars may still be sent for old-server compat;
                    // apply only fields recorded in editBase plus non-scalar/credential updates
                    // (including explicit serviceAccountEmail/projectId clear with serviceAccounts).
                    val updatingServiceAccounts = "serviceAccounts" in body
                    val edited = body.filterKeys {
                        it != "webProviderEditBase" && (
                            it !in providerNonCredentialScalars ||
                            it in editBase ||
                            (updatingServiceAccounts && (it == "serviceAccountEmail" || it == "projectId"))
                        )
                    }
                    JsonObject(latest.filterKeys { it in providerScalarDefaults } + edited)
                }
                val draft = parseProviderUpdate(raw)
                val next = mergeProvider(existing, draft)
                merged = next
                current.copy(providers = current.providers.map { if (it.id == id) next else it })
            }
            val saved = merged ?: run {
                call.respond(HttpStatusCode.Conflict, buildJsonObject {
                    put("error", "Provider connection changed")
                    put("errorCode", "PROVIDER_CHANGED")
                    put("provider", projectProviderForWeb(requireNotNull(previous)))
                })
                return@put
            }
            previous?.let { prev ->
                providerManager.credentialPool.resetChanged(id.toString(), prev, saved)
            }
            call.respond(HttpStatusCode.OK, projectProviderForWeb(saved))
        }

        delete("/{id}") {
            val id = call.parameters["id"].toUuid("providerId")
            if (isBuiltInProvider(id)) {
                throw BadRequestException("Cannot delete built-in provider")
            }
            val settings = settingsStore.settingsFlow.value
            if (settings.providers.none { it.id == id }) {
                throw NotFoundException("Provider not found")
            }
            settingsStore.update { current ->
                current.copy(providers = current.providers.filter { it.id != id })
            }
            call.respond(HttpStatusCode.NoContent)
        }

        get("/{id}/credential-status") {
            val id = call.parameters["id"].toUuid("providerId")
            val provider = settingsStore.settingsFlow.value.providers.find { it.id == id }
                ?: throw NotFoundException("Provider not found")
            call.respond(HttpStatusCode.OK, buildCredentialStatusResponse(providerManager, provider))
        }

        post("/{id}/credentials/reset") {
            val id = call.parameters["id"].toUuid("providerId")
            val provider = settingsStore.settingsFlow.value.providers.find { it.id == id }
                ?: throw NotFoundException("Provider not found")
            val req = runCatching { call.receive<ResetCredentialsRequest>() }.getOrDefault(ResetCredentialsRequest())
            val targetId = req.credentialId?.trim()?.takeIf { it.isNotEmpty() }
            if (targetId != null) {
                providerManager.credentialPool.resetCredential(id.toString(), targetId)
            } else {
                providerManager.credentialPool.resetProvider(id.toString())
            }
            call.respond(HttpStatusCode.OK, buildCredentialStatusResponse(providerManager, provider))
        }

        post("/{id}/credentials/test") {
            val id = call.parameters["id"].toUuid("providerId")
            val req = call.receive<TestCredentialRequest>()
            val provider = settingsStore.settingsFlow.value.providers.find { it.id == id }
                ?: throw NotFoundException("Provider not found")
            // Check the same masked connection fields the editor saw, before sending a draft credential.
            if (req.expectedTarget != null &&
                req.expectedTarget != projectProviderForWeb(provider).filterKeys { it in credentialTargetFields }
            ) {
                call.respond(HttpStatusCode.OK, TestCredentialResponse(ok = false, error = "TARGET_CHANGED"))
                return@post
            }
            val response = when (req.type.lowercase()) {
                "api_key" -> testSingleApiKey(providerManager, provider, req)
                "service_account" -> testSingleServiceAccount(providerManager, provider, req)
                else -> throw BadRequestException("Unsupported credential test type")
            }
            call.respond(HttpStatusCode.OK, response)
        }

        post("/{id}/refresh-catalog") {
            if (call.parameters["id"].toUuid("providerId") != DEFAULT_SIWC_PROVIDER_ID) {
                throw BadRequestException("Expected ChatGPT provider")
            }
            if (!call.canUseSiwc()) throw ForbiddenException("Sign in to use your ChatGPT plan")
            val accounts = (providerManager.getProvider("siwc") as SiwcProvider).accounts
            try {
                accounts.load()
                accounts.refreshCatalog()
            } catch (e: SiwcFailure) {
                throw BadRequestException(e.code)
            }
            call.respond(HttpStatusCode.OK, mapOf("status" to "ok"))
        }

        get("/{id}/remote-models") {
            val id = call.parameters["id"].toUuid("providerId")
            val provider = settingsStore.settingsFlow.value.providers.find { it.id == id }
                ?: throw NotFoundException("Provider not found")
            val response = try {
                withTimeout(REMOTE_MODELS_TIMEOUT_MS) {
                    providerManager.getProviderByType(provider).listModels(provider)
                }.let { models ->
                    // 与 App 一致：按型号认出图片输入/输出、工具、推理和上下文长度，导入时不用逐个勾
                    RemoteModelsResponse(models = if (provider is ProviderSetting.AntigravityCli || provider is ProviderSetting.Codex) models else models.map(ModelRegistry::withDetectedCapabilities))
                }
            } catch (error: TimeoutCancellationException) {
                RemoteModelsResponse(error = "Timed out after ${REMOTE_MODELS_TIMEOUT_MS / 1000}s")
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                // Gateways can echo Authorization headers or signed URLs in an HTTP error body.
                val status = (error as? HttpException)?.statusCode
                val reason = if (status != null) "HTTP $status" else CreatorProviderTester.mask(
                    error.message.orEmpty().ifBlank { error.javaClass.simpleName },
                    CreatorProviderTester.secretsOf(provider),
                ).replace(Regex("https?://\\S+", RegexOption.IGNORE_CASE), "***")
                RemoteModelsResponse(error = reason)
            }
            if (call.request.queryParameters["includeSource"] != "true") {
                call.respond(HttpStatusCode.OK, response)
                return@get
            }
            // Use the same snapshot that supplied the credentials, even if another client edited it mid-request.
            fun origin(baseUrl: String) = baseUrl.toHttpUrlOrNull()?.let { url ->
                url.newBuilder().username("").password("").encodedPath("/").query(null).fragment(null)
                    .build().toString().removeSuffix("/")
            }
            val source = when (provider) {
                is ProviderSetting.Google -> if (provider.vertexAI) "Vertex AI" else origin(provider.baseUrl)
                is ProviderSetting.OpenAI -> origin(provider.baseUrl)
                is ProviderSetting.Claude -> origin(provider.baseUrl)
                else -> null
            }
            call.respond(HttpStatusCode.OK, buildJsonObject {
                put("source", listOfNotNull(provider.name, source).joinToString(" · "))
                put("models", JsonArray(response.models.map(::projectModelForWeb)))
                response.error?.let { put("error", it) }
            })
        }

        route("/{id}/models") {
            post {
                val id = call.parameters["id"].toUuid("providerId")
                val raw = call.receive<JsonObject>()
                val draft = parseModelUpdate(raw)
                val model = draft.incoming.copy(
                    id = kotlin.uuid.Uuid.random(),
                    avatar = null,
                    providerOverwrite = mergeProviderOverwrite(null, draft.providerOverwrite),
                )
                val updated = updateProvider(settingsStore, id) {
                    if (it is ProviderSetting.AntigravityCli) throw BadRequestException("Refresh the CLI catalog instead")
                    it.addModel(model)
                }
                val created = updated.models.find { it.id == model.id }
                    ?: throw BadRequestException("Failed to add model")
                call.respond(HttpStatusCode.Created, projectModelForWeb(created))
            }

            // PUT /api/providers/{id}/models/{modelId}/avatar — multipart 图片上传或 JSON emoji/内置图标
            put("/{modelId}/avatar") {
                val id = call.parameters["id"].toUuid("providerId")
                val modelId = call.parameters["modelId"].toUuid("modelId")
                val (nextAvatar, uploadedRelPath) = receiveValidatedAvatarUpload(call, filesManager)
                try {
                    val updated = updateProvider(settingsStore, id) { provider ->
                        val target = requireModel(provider, modelId)
                        provider.editModel(target.copy(avatar = nextAvatar))
                    }
                    uploadedRelPath?.let { filesManager?.attachmentLeases?.release(it) }
                    call.respond(HttpStatusCode.OK, projectModelForWeb(requireModel(updated, modelId)))
                } catch (failure: Throwable) {
                    uploadedRelPath?.let { path ->
                        filesManager?.releaseDedicatedAvatarPaths(listOf(path), reason = "web-avatar-commit-failed")
                        filesManager?.attachmentLeases?.release(path)
                    }
                    throw failure
                }
            }

            // DELETE /api/providers/{id}/models/{modelId}/avatar — 恢复默认自动匹配
            delete("/{modelId}/avatar") {
                val id = call.parameters["id"].toUuid("providerId")
                val modelId = call.parameters["modelId"].toUuid("modelId")
                val updated = updateProvider(settingsStore, id) { provider ->
                    val target = requireModel(provider, modelId)
                    provider.editModel(target.copy(avatar = null))
                }
                call.respond(HttpStatusCode.OK, projectModelForWeb(requireModel(updated, modelId)))
            }

            put("/{modelId}") {
                val id = call.parameters["id"].toUuid("providerId")
                val modelId = call.parameters["modelId"].toUuid("modelId")
                val existingProvider = settingsStore.settingsFlow.value.providers.find { it.id == id }
                    ?: throw NotFoundException("Provider not found")
                val existingModel = requireModel(existingProvider, modelId)
                val raw = call.receive<JsonObject>()
                val draft = parseModelUpdate(raw)
                val merged = mergeModel(existingModel, draft).let { model ->
                    if (existingProvider is ProviderSetting.Codex && draft.incoming.codexManualContext == null &&
                        model.contextLength != existingModel.contextLength
                    ) model.copy(codexManualContext = true) else model
                }
                if (existingProvider is ProviderSetting.Siwc) {
                    (providerManager.getProvider("siwc") as SiwcProvider).accounts.rememberCatalogDefaults(existingProvider.models)
                }
                val updated = updateProvider(settingsStore, id) { it.editModel(merged) }
                call.respond(HttpStatusCode.OK, projectModelForWeb(requireModel(updated, modelId)))
            }

            delete("/{modelId}") {
                val id = call.parameters["id"].toUuid("providerId")
                val modelId = call.parameters["modelId"].toUuid("modelId")
                val existingProvider = settingsStore.settingsFlow.value.providers.find { it.id == id }
                    ?: throw NotFoundException("Provider not found")
                if (existingProvider is ProviderSetting.AntigravityCli) throw BadRequestException("CLI models are managed locally")
                val model = requireModel(existingProvider, modelId)
                updateProvider(settingsStore, id) { it.delModel(model) }
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

private suspend fun receiveValidatedAvatarUpload(
    call: io.ktor.server.application.ApplicationCall,
    filesManager: FilesManager?,
): Pair<AIAvatar, String?> {
    val contentType = call.request.contentType()
    if (contentType.match(ContentType.MultiPart.FormData)) {
        val manager = filesManager ?: throw BadRequestException("Avatar image upload is unavailable")
        val multipart = call.receiveMultipart(formFieldLimit = AIAvatarFiles.MAX_UPLOAD_BYTES.toLong())
        var rawBytes: ByteArray? = null
        while (true) {
            val part = multipart.readPart() ?: break
            try {
                if (part is PartData.FileItem && rawBytes == null) {
                    val out = java.io.ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    var total = 0
                    part.provider().toInputStream().use { input ->
                        while (true) {
                            val read = input.read(buf)
                            if (read < 0) break
                            total += read
                            if (total > AIAvatarFiles.MAX_UPLOAD_BYTES) {
                                throw PayloadTooLargeException("Avatar image exceeds size limit")
                            }
                            out.write(buf, 0, read)
                        }
                    }
                    rawBytes = out.toByteArray()
                }
            } finally {
                part.dispose()
            }
        }
        val bytes = rawBytes ?: throw BadRequestException("Missing avatar image file")
        val entity = try {
            manager.saveDedicatedAvatarFromRawBytes(bytes)
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            throw BadRequestException(e.message ?: "Invalid avatar image")
        }
        return AIAvatar.image(entity.relativePath) to entity.relativePath
    }

    val body = call.receive<JsonObject>()
    val kind = (body["kind"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content?.trim()
        ?: throw BadRequestException("Missing avatar kind")
    val value = (body["value"] as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
        ?: throw BadRequestException("Missing avatar value")
    val validated = when (kind) {
        AIAvatar.KIND_EMOJI -> AIAvatar.emoji(value).emojiOrNull?.let(AIAvatar::emoji)
            ?: throw BadRequestException("Invalid emoji avatar")
        AIAvatar.KIND_ICON -> AIAvatar.icon(value).iconKeyOrNull?.let(AIAvatar::icon)
            ?: throw BadRequestException("Invalid built-in icon key")
        AIAvatar.KIND_IMAGE -> throw BadRequestException("Use multipart upload for image avatars")
        else -> throw BadRequestException("Unsupported avatar kind: $kind")
    }
    return validated to null
}

private suspend fun updateProvider(
    settingsStore: SettingsStore,
    id: Uuid,
    transform: (ProviderSetting) -> ProviderSetting,
): ProviderSetting {
    var updated: ProviderSetting? = null
    settingsStore.update { settings ->
        val existing = settings.providers.find { it.id == id }
            ?: throw NotFoundException("Provider not found")
        val next = transform(existing)
        updated = next
        settings.copy(
            providers = settings.providers.map { provider ->
                if (provider.id == id) next else provider
            }
        )
    }
    return updated ?: throw NotFoundException("Provider not found")
}

private fun buildCredentialStatusResponse(
    providerManager: ProviderManager,
    provider: ProviderSetting,
): CredentialStatusResponse {
    val ids = buildList {
        provider.effectiveApiKeyEntries().forEach { add(it.id) }
        if (provider is ProviderSetting.Google) {
            provider.effectiveServiceAccounts().forEach { add(it.id) }
        }
    }.distinct()
    val snapshots = providerManager.credentialPool.snapshotsFor(provider.id.toString(), ids)
    val dtoMap = snapshots.mapValues { (_, snap) ->
        CredentialRuntimeStatusDto(
            credentialId = snap.credentialId,
            status = when (snap.status) {
                CredentialHealthStatus.HEALTHY -> "healthy"
                CredentialHealthStatus.COOLING_DOWN -> "cooling_down"
                CredentialHealthStatus.AUTH_ERROR -> "auth_error"
            },
            cooldownUntil = snap.cooldownUntil,
            remainingMillis = snap.remainingMillis,
            consecutiveRateLimits = snap.consecutiveRateLimits,
            lastStatusCode = snap.lastStatusCode,
            lastErrorSummary = snap.lastErrorSummary,
            modelCooldowns = snap.modelCooldowns,
        )
    }
    return CredentialStatusResponse(statuses = dtoMap)
}

private suspend fun testSingleApiKey(
    providerManager: ProviderManager,
    provider: ProviderSetting,
    req: TestCredentialRequest,
): TestCredentialResponse {
    val credId = req.credentialId?.trim()?.takeIf { it.isNotEmpty() } ?: "temp"
    val savedKey = provider.effectiveApiKeyEntries().find { it.id == credId }?.key
    val resolvedKey = (req.key?.trim()?.takeIf { req.expectedTarget != null || it.isNotEmpty() } ?: savedKey)
        ?.takeIf { it.isNotBlank() }
        ?: return TestCredentialResponse(ok = false, error = "API key not configured")
    // The pool tracks errors by id. A replacement key must not cool down the saved one.
    val temporary = resolvedKey != savedKey
    val entry = ApiKeyEntry(id = if (temporary) Uuid.random().toString() else credId, key = resolvedKey, enabled = true)
    val isolated: ProviderSetting = when (provider) {
        is ProviderSetting.OpenAI -> provider.copy(apiKey = "", apiKeys = listOf(entry))
        is ProviderSetting.Google -> provider.copy(apiKey = "", apiKeys = listOf(entry), useServiceAccount = false)
        is ProviderSetting.Claude -> provider.copy(apiKey = "", apiKeys = listOf(entry))
        else -> throw BadRequestException("Provider does not support API keys")
    }
    val secrets = (CreatorProviderTester.secretsOf(provider) + resolvedKey)
        .filter { it.length >= 6 }
        .distinct()
        .sortedByDescending { it.length }
    return try {
        val models = withTimeout(REMOTE_MODELS_TIMEOUT_MS) {
            providerManager.getProviderByType(isolated).listModels(isolated)
        }
        if (!temporary) providerManager.credentialPool.resetCredential(provider.id.toString(), credId)
        TestCredentialResponse(ok = true, modelCount = models.size)
    } catch (error: TimeoutCancellationException) {
        TestCredentialResponse(ok = false, error = "Timed out after ${REMOTE_MODELS_TIMEOUT_MS / 1000}s")
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        val msg = CreatorProviderTester.mask(error.message ?: error.javaClass.simpleName, secrets)
        TestCredentialResponse(ok = false, error = msg.take(400))
    } finally {
        if (temporary) providerManager.credentialPool.resetCredential(provider.id.toString(), entry.id)
    }
}

private suspend fun testSingleServiceAccount(
    providerManager: ProviderManager,
    provider: ProviderSetting,
    req: TestCredentialRequest,
): TestCredentialResponse {
    if (provider !is ProviderSetting.Google) {
        throw BadRequestException("Service accounts are only supported on Google providers")
    }
    val credId = req.credentialId?.trim()?.takeIf { it.isNotEmpty() } ?: "temp"
    val existing = provider.effectiveServiceAccounts().find { it.id == credId }
    val account = VertexServiceAccount(
        id = credId,
        projectId = req.projectId?.trim()?.takeIf { it.isNotEmpty() } ?: existing?.projectId.orEmpty(),
        serviceAccountEmail = req.serviceAccountEmail?.trim()?.takeIf { req.expectedTarget != null || it.isNotEmpty() }
            ?: existing?.serviceAccountEmail.orEmpty(),
        privateKey = req.privateKey?.trim()?.takeIf { req.expectedTarget != null || it.isNotEmpty() }
            ?: existing?.privateKey.orEmpty(),
        location = req.location?.trim()?.takeIf { it.isNotEmpty() } ?: existing?.location.orEmpty(),
        enabled = true,
    )
    if (account.serviceAccountEmail.isBlank() || account.privateKey.isBlank()) {
        return TestCredentialResponse(ok = false, error = "Service account email and private key are required")
    }
    val secrets = (CreatorProviderTester.secretsOf(provider) +
        account.privateKey.split(Regex("[\\s,]+")))
        .map { it.trim() }
        .filter { it.length >= 6 }
        .distinct()
        .sortedByDescending { it.length }
    return try {
        val googleProvider = providerManager.getProviderByType(provider) as GoogleProvider
        withTimeout(REMOTE_MODELS_TIMEOUT_MS) {
            googleProvider.verifyServiceAccountToken(account)
        }
        if (existing != null && existing.serviceAccountEmail == account.serviceAccountEmail && existing.privateKey == account.privateKey) {
            providerManager.credentialPool.resetCredential(provider.id.toString(), credId)
        }
        TestCredentialResponse(ok = true)
    } catch (error: TimeoutCancellationException) {
        TestCredentialResponse(ok = false, error = "Timed out after ${REMOTE_MODELS_TIMEOUT_MS / 1000}s")
    } catch (error: CancellationException) {
        throw error
    } catch (error: Throwable) {
        val msg = CreatorProviderTester.mask(error.message ?: error.javaClass.simpleName, secrets)
        TestCredentialResponse(ok = false, error = msg.take(400))
    }
}
