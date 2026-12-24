package me.rerere.rikkihub.desktop.web

import io.ktor.http.HttpStatusCode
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import me.rerere.ai.provider.ApiKeyEntry
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.VertexServiceAccount
import me.rerere.ai.provider.effectiveApiKeyEntries
import me.rerere.ai.provider.effectiveServiceAccounts
import me.rerere.ai.provider.providers.google.GoogleProvider
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.util.CredentialHealthStatus
import me.rerere.ai.util.HttpException
import me.rerere.rikkihub.desktop.storage.DesktopSettingsStore
import me.rerere.rikkihub.web.BadRequestException
import me.rerere.rikkihub.web.NotFoundException
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlin.uuid.Uuid

private const val REMOTE_MODELS_TIMEOUT_MS = 20_000L
private const val MAX_MODEL_ID_LENGTH = 512

private val CREDENTIAL_TARGET_FIELDS = setOf(
    "type", "baseUrl", "customHeaders", "vertexAI", "useServiceAccount", "location",
)
private val PROVIDER_SCALAR_DEFAULTS = setOf(
    "enabled", "name", "baseUrl", "chatCompletionsPath", "responsesPath", "useResponseApi",
    "includeHistoryReasoning", "promptCaching", "promptCacheTtl", "vertexAI", "useServiceAccount",
    "serviceAccountEmail", "projectId", "location", "clientVersion",
)
private val PROVIDER_NON_CREDENTIAL_SCALARS = PROVIDER_SCALAR_DEFAULTS + setOf(
    "rotationStrategy", "useInteractionsApi", "streamFunctionCallArguments",
)

fun Route.desktopProviderRoutes(
    settingsStore: DesktopSettingsStore,
    providerManager: ProviderManager,
) {
    route("/providers") {
        // Basic model slot routes shared with web-settings (chat / fast / title / assistant)
        route("/antigravity-cli") {
            put("/slots/{slot}") {
                val slot = call.parameters["slot"].orEmpty()
                val assistantId = call.request.queryParameters["id"]
                    ?.takeIf { it.isNotBlank() }
                    ?.toDesktopUuid("assistant id")
                val body = call.receive<JsonObject>()
                val rawModelId = when (val el = body["modelId"]) {
                    null, JsonNull -> null
                    is JsonPrimitive -> el.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
                        ?: if (el.isString) null else throw BadRequestException("modelId must be a string or null")
                    else -> throw BadRequestException("modelId must be a string or null")
                }
                val modelId = rawModelId?.toDesktopUuid("modelId")
                val cliEffort = when (val el = body["cliEffort"]) {
                    null, JsonNull -> null
                    is JsonPrimitive -> el.takeIf { it.isString }?.content?.trim()?.takeIf { it.isNotEmpty() }
                    else -> throw BadRequestException("cliEffort must be a string or null")
                }
                settingsStore.updateModelSlot(
                    slot = slot,
                    modelId = modelId,
                    assistantId = assistantId,
                    cliEffort = cliEffort,
                )
                call.respond(HttpStatusCode.NoContent)
            }

            post("/reset-effort") {
                val req = call.receive<DesktopCliSlotResetRequest>()
                val assistantId = req.id?.takeIf { it.isNotBlank() }?.toDesktopUuid("assistant id")
                val current = settingsStore.current
                val existingModelId = when (req.slot) {
                    "chat" -> current.chatModelId
                    "fast" -> current.fastModelId
                    "title" -> current.titleModelId
                    "assistant" -> assistantId?.let { current.getAssistant(it)?.chatModelId }
                    else -> throw BadRequestException("Unknown model slot: ${req.slot}")
                }
                settingsStore.updateModelSlot(
                    slot = req.slot,
                    modelId = existingModelId,
                    assistantId = assistantId,
                    cliEffort = null,
                )
                call.respond(HttpStatusCode.NoContent)
            }
        }

        // POST /api/providers
        post {
            val request = call.receive<DesktopCreateProviderRequest>()
            val created = settingsStore.createProvider(type = request.type, name = request.name)
            call.respond(HttpStatusCode.Created, DesktopSettingsStore.projectProviderForWeb(created))
        }

        // GET /api/providers/model-capabilities?modelId=...
        get("/model-capabilities") {
            val modelId = call.request.queryParameters["modelId"]?.trim().orEmpty()
            if (modelId.isEmpty() || modelId.length > MAX_MODEL_ID_LENGTH) {
                throw BadRequestException("Missing or too long model id")
            }
            val detected = ModelRegistry.withDetectedCapabilities(Model(modelId = modelId))
            call.respond(
                HttpStatusCode.OK,
                DesktopModelCapabilitiesResponse(
                    inputModalities = detected.inputModalities,
                    outputModalities = detected.outputModalities,
                    abilities = detected.abilities,
                    contextLength = ModelRegistry.MODEL_CONTEXT_LENGTH.getData(modelId)?.let { detected.contextLength },
                    referencePrice = ModelRegistry.referencePrice(modelId),
                    recognized = ModelRegistry.recognizes(modelId),
                ),
            )
        }

        // PUT /api/providers/order
        put("/order") {
            val request = call.receive<DesktopReorderIdsRequest>()
            val ids = request.ids.map { it.toDesktopUuid("provider id") }
            val ordered = settingsStore.reorderProviders(ids)
            call.respond(
                HttpStatusCode.OK,
                JsonArray(ordered.map(DesktopSettingsStore::projectProviderForWeb)),
            )
        }

        // PUT /api/providers/{id}/enabled
        put("/{id}/enabled") {
            val id = call.parameters["id"].toDesktopUuid("providerId")
            val request = call.receive<DesktopProviderEnablementDto>()
            val saved = settingsStore.setProviderEnabled(id, request.enabled)
            call.respond(HttpStatusCode.OK, DesktopProviderEnablementDto(saved.enabled))
        }

        // PUT /api/providers/{id}
        put("/{id}") {
            val id = call.parameters["id"].toDesktopUuid("providerId")
            val body = call.receive<JsonObject>()
            val editBase = body["webProviderEditBase"]?.let {
                it as? JsonObject ?: throw BadRequestException("webProviderEditBase must be an object")
            }

            val existing = settingsStore.current.providers.find { it.id == id }
                ?: throw NotFoundException("Provider not found")

            val effectiveBody = if (editBase == null) {
                body
            } else {
                val latest = DesktopSettingsStore.projectProviderForWeb(existing.copyProvider(models = emptyList()))
                if (editBase.any { (key, before) -> latest[key] != before && latest[key] != body[key] }) {
                    call.respond(
                        HttpStatusCode.Conflict,
                        buildJsonObject {
                            put("error", "Provider connection changed")
                            put("errorCode", "PROVIDER_CHANGED")
                            put("provider", DesktopSettingsStore.projectProviderForWeb(existing))
                        },
                    )
                    return@put
                }
                val updatingServiceAccounts = "serviceAccounts" in body
                val edited = body.filterKeys {
                    it != "webProviderEditBase" && (
                        it !in PROVIDER_NON_CREDENTIAL_SCALARS ||
                            it in editBase ||
                            (updatingServiceAccounts && (it == "serviceAccountEmail" || it == "projectId"))
                        )
                }
                JsonObject(latest.filterKeys { it in PROVIDER_SCALAR_DEFAULTS || it == "type" } + edited)
            }

            val saved = settingsStore.updateProvider(id, effectiveBody)
            providerManager.credentialPool.resetChanged(id.toString(), existing, saved)
            call.respond(HttpStatusCode.OK, DesktopSettingsStore.projectProviderForWeb(saved))
        }

        // DELETE /api/providers/{id}
        delete("/{id}") {
            val id = call.parameters["id"].toDesktopUuid("providerId")
            val removed = settingsStore.deleteProvider(id)
            if (!removed) throw NotFoundException("Provider not found")
            providerManager.credentialPool.resetProvider(id.toString())
            call.respond(HttpStatusCode.NoContent)
        }

        // GET /api/providers/{id}/credential-status
        get("/{id}/credential-status") {
            val id = call.parameters["id"].toDesktopUuid("providerId")
            val provider = settingsStore.current.providers.find { it.id == id }
                ?: throw NotFoundException("Provider not found")
            call.respond(HttpStatusCode.OK, buildDesktopCredentialStatusResponse(providerManager, provider))
        }

        // POST /api/providers/{id}/credentials/reset
        post("/{id}/credentials/reset") {
            val id = call.parameters["id"].toDesktopUuid("providerId")
            val provider = settingsStore.current.providers.find { it.id == id }
                ?: throw NotFoundException("Provider not found")
            val req = runCatching { call.receive<DesktopResetCredentialsRequest>() }
                .getOrDefault(DesktopResetCredentialsRequest())
            val targetId = req.credentialId?.trim()?.takeIf { it.isNotEmpty() }
            if (targetId != null) {
                providerManager.credentialPool.resetCredential(id.toString(), targetId)
            } else {
                providerManager.credentialPool.resetProvider(id.toString())
            }
            call.respond(HttpStatusCode.OK, buildDesktopCredentialStatusResponse(providerManager, provider))
        }

        // POST /api/providers/{id}/credentials/test
        post("/{id}/credentials/test") {
            val id = call.parameters["id"].toDesktopUuid("providerId")
            val req = call.receive<DesktopTestCredentialRequest>()
            val provider = settingsStore.current.providers.find { it.id == id }
                ?: throw NotFoundException("Provider not found")
            if (req.expectedTarget != null &&
                req.expectedTarget != DesktopSettingsStore.projectProviderForWeb(provider)
                    .filterKeys { it in CREDENTIAL_TARGET_FIELDS }
            ) {
                call.respond(HttpStatusCode.OK, DesktopTestCredentialResponse(ok = false, error = "TARGET_CHANGED"))
                return@post
            }
            val response = when (req.type.lowercase()) {
                "api_key" -> testDesktopApiKey(providerManager, provider, req)
                "service_account" -> testDesktopServiceAccount(providerManager, provider, req)
                else -> throw BadRequestException("Unsupported credential test type")
            }
            call.respond(HttpStatusCode.OK, response)
        }

        // GET /api/providers/{id}/remote-models
        get("/{id}/remote-models") {
            val id = call.parameters["id"].toDesktopUuid("providerId")
            val provider = settingsStore.current.providers.find { it.id == id }
                ?: throw NotFoundException("Provider not found")
            val response = try {
                withTimeout(REMOTE_MODELS_TIMEOUT_MS) {
                    providerManager.getProviderByType(provider).listModels(provider)
                }.let { models ->
                    DesktopRemoteModelsResponse(models = models.map(ModelRegistry::withDetectedCapabilities))
                }
            } catch (_: TimeoutCancellationException) {
                DesktopRemoteModelsResponse(error = "Timed out after ${REMOTE_MODELS_TIMEOUT_MS / 1000}s")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                val status = (error as? HttpException)?.statusCode
                val reason = if (status != null) {
                    "HTTP $status"
                } else {
                    DesktopSecretMasker.mask(
                        error.message.orEmpty().ifBlank { error.javaClass.simpleName },
                        DesktopSecretMasker.secretsOf(provider),
                    ).replace(Regex("https?://\\S+", RegexOption.IGNORE_CASE), "***")
                }
                DesktopRemoteModelsResponse(error = reason)
            }

            if (call.request.queryParameters["includeSource"] != "true") {
                call.respond(HttpStatusCode.OK, response)
                return@get
            }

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
            call.respond(
                HttpStatusCode.OK,
                buildJsonObject {
                    put("source", listOfNotNull(provider.name, source).joinToString(" · "))
                    put("models", JsonArray(response.models.map(DesktopSettingsStore::projectModelForWeb)))
                    response.error?.let { put("error", it) }
                },
            )
        }

        // Models CRUD under /api/providers/{id}/models
        route("/{id}/models") {
            post {
                val id = call.parameters["id"].toDesktopUuid("providerId")
                val raw = call.receive<JsonObject>()
                val created = settingsStore.addModelFromJson(id, raw)
                call.respond(HttpStatusCode.Created, DesktopSettingsStore.projectModelForWeb(created))
            }

            put("/{modelId}") {
                val id = call.parameters["id"].toDesktopUuid("providerId")
                val modelId = call.parameters["modelId"].toDesktopUuid("modelId")
                val raw = call.receive<JsonObject>()
                val updated = settingsStore.updateModel(id, modelId, raw)
                call.respond(HttpStatusCode.OK, DesktopSettingsStore.projectModelForWeb(updated))
            }

            delete("/{modelId}") {
                val id = call.parameters["id"].toDesktopUuid("providerId")
                val modelId = call.parameters["modelId"].toDesktopUuid("modelId")
                val deleted = settingsStore.deleteModel(id, modelId)
                if (!deleted) throw NotFoundException("Model not found")
                call.respond(HttpStatusCode.NoContent)
            }
        }
    }
}

private fun buildDesktopCredentialStatusResponse(
    providerManager: ProviderManager,
    provider: ProviderSetting,
): DesktopCredentialStatusResponse {
    val ids = buildList {
        provider.effectiveApiKeyEntries().forEach { add(it.id) }
        if (provider is ProviderSetting.Google) {
            provider.effectiveServiceAccounts().forEach { add(it.id) }
        }
    }.distinct()
    val snapshots = providerManager.credentialPool.snapshotsFor(provider.id.toString(), ids)
    val dtoMap = snapshots.mapValues { (_, snap) ->
        DesktopCredentialRuntimeStatusDto(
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
    return DesktopCredentialStatusResponse(statuses = dtoMap)
}

private suspend fun testDesktopApiKey(
    providerManager: ProviderManager,
    provider: ProviderSetting,
    req: DesktopTestCredentialRequest,
): DesktopTestCredentialResponse {
    val credId = req.credentialId?.trim()?.takeIf { it.isNotEmpty() } ?: "temp"
    val savedKey = provider.effectiveApiKeyEntries().find { it.id == credId }?.key
    val resolvedKey = req.key?.trim()?.takeIf { req.expectedTarget != null || it.isNotEmpty() } ?: savedKey.orEmpty()
    val temporary = resolvedKey != savedKey
    val entry = ApiKeyEntry(
        id = if (temporary) Uuid.random().toString() else credId,
        key = resolvedKey,
        enabled = true,
    )
    val isolated: ProviderSetting = when (provider) {
        is ProviderSetting.OpenAI -> provider.copy(apiKey = "", apiKeys = listOf(entry))
        is ProviderSetting.Google -> provider.copy(apiKey = "", apiKeys = listOf(entry), useServiceAccount = false)
        is ProviderSetting.Claude -> provider.copy(apiKey = "", apiKeys = listOf(entry))
        else -> throw BadRequestException("Provider does not support API keys")
    }
    val secrets = (DesktopSecretMasker.secretsOf(provider) + resolvedKey)
        .filter { it.length >= 6 }
        .distinct()
        .sortedByDescending { it.length }
    return try {
        val models = withTimeout(REMOTE_MODELS_TIMEOUT_MS) {
            providerManager.getProviderByType(isolated).listModels(isolated)
        }
        if (!temporary) providerManager.credentialPool.resetCredential(provider.id.toString(), credId)
        DesktopTestCredentialResponse(ok = true, modelCount = models.size)
    } catch (_: TimeoutCancellationException) {
        DesktopTestCredentialResponse(ok = false, error = "Timed out after ${REMOTE_MODELS_TIMEOUT_MS / 1000}s")
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Throwable) {
        val msg = DesktopSecretMasker.mask(error.message ?: error.javaClass.simpleName, secrets)
        DesktopTestCredentialResponse(ok = false, error = msg.take(400))
    } finally {
        if (temporary) providerManager.credentialPool.resetCredential(provider.id.toString(), entry.id)
    }
}

private suspend fun testDesktopServiceAccount(
    providerManager: ProviderManager,
    provider: ProviderSetting,
    req: DesktopTestCredentialRequest,
): DesktopTestCredentialResponse {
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
        return DesktopTestCredentialResponse(ok = false, error = "Service account email and private key are required")
    }
    val secrets = (DesktopSecretMasker.secretsOf(provider) + account.privateKey.split(Regex("[\\s,]+")))
        .map { it.trim() }
        .filter { it.length >= 6 }
        .distinct()
        .sortedByDescending { it.length }
    return try {
        val googleProvider = providerManager.getProviderByType(provider) as GoogleProvider
        withTimeout(REMOTE_MODELS_TIMEOUT_MS) {
            googleProvider.verifyServiceAccountToken(account)
        }
        if (existing != null &&
            existing.serviceAccountEmail == account.serviceAccountEmail &&
            existing.privateKey == account.privateKey
        ) {
            providerManager.credentialPool.resetCredential(provider.id.toString(), credId)
        }
        DesktopTestCredentialResponse(ok = true)
    } catch (_: TimeoutCancellationException) {
        DesktopTestCredentialResponse(ok = false, error = "Timed out after ${REMOTE_MODELS_TIMEOUT_MS / 1000}s")
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (error: Throwable) {
        val msg = DesktopSecretMasker.mask(error.message ?: error.javaClass.simpleName, secrets)
        DesktopTestCredentialResponse(ok = false, error = msg.take(400))
    }
}
