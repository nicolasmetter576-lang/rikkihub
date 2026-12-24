package me.rerere.rikkihub.desktop.web

import io.ktor.http.HttpStatusCode
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.registry.ModelRegistry
import me.rerere.ai.util.HttpException
import me.rerere.rikkihub.desktop.storage.DesktopOnboardingSetupRequest
import me.rerere.rikkihub.desktop.storage.DesktopSettingsStore
import me.rerere.rikkihub.web.BadRequestException
import kotlin.uuid.Uuid

private const val PROBE_MODELS_TIMEOUT_MS = 20_000L

fun Route.desktopOnboardingRoutes(
    settingsStore: DesktopSettingsStore,
    providerManager: ProviderManager,
) {
    route("/desktop") {
        // POST /api/desktop/providers/probe-models - Stateless model discovery; never writes to SQLite
        post("/providers/probe-models") {
            val request = call.receive<DesktopProbeModelsRequest>()
            val type = request.type.trim().lowercase()
            val baseUrl = request.baseUrl.trim()
            if (baseUrl.isEmpty()) {
                throw BadRequestException("baseUrl must not be blank")
            }

            val ephemeralId = Uuid.random()
            val ephemeralProvider: ProviderSetting = when (type) {
                "openai" -> ProviderSetting.OpenAI(
                    id = ephemeralId,
                    enabled = true,
                    name = "Probe",
                    apiKey = request.apiKey,
                    baseUrl = baseUrl,
                    customHeaders = request.customHeaders,
                )

                "claude" -> ProviderSetting.Claude(
                    id = ephemeralId,
                    enabled = true,
                    name = "Probe",
                    apiKey = request.apiKey,
                    baseUrl = baseUrl,
                    customHeaders = request.customHeaders,
                )

                "google" -> ProviderSetting.Google(
                    id = ephemeralId,
                    enabled = true,
                    name = "Probe",
                    apiKey = request.apiKey,
                    baseUrl = baseUrl,
                    customHeaders = request.customHeaders,
                )

                else -> throw BadRequestException("Unsupported provider type: ${request.type}")
            }

            val response = try {
                val remote = withTimeout(PROBE_MODELS_TIMEOUT_MS) {
                    providerManager.getProviderByType(ephemeralProvider).listModels(ephemeralProvider)
                }
                DesktopProbeModelsResponse(
                    models = remote.map { model ->
                        DesktopProbedModelDto(
                            modelId = model.modelId,
                            displayName = model.displayName.ifBlank { model.modelId },
                        )
                    },
                    error = null,
                )
            } catch (_: TimeoutCancellationException) {
                DesktopProbeModelsResponse(
                    models = emptyList(),
                    error = "Timed out after ${PROBE_MODELS_TIMEOUT_MS / 1000}s",
                )
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Throwable) {
                val secrets = DesktopSecretMasker.secretsOf(ephemeralProvider)
                val status = (error as? HttpException)?.statusCode
                val reason = if (status != null) {
                    "HTTP $status"
                } else {
                    DesktopSecretMasker.mask(
                        error.message.orEmpty().ifBlank { error.javaClass.simpleName },
                        secrets,
                    ).take(400)
                }
                DesktopProbeModelsResponse(models = emptyList(), error = reason)
            } finally {
                providerManager.credentialPool.resetProvider(ephemeralId.toString())
            }

            call.respond(HttpStatusCode.OK, response)
        }

        // POST /api/desktop/onboarding/setup - Single-transaction provider + model + default slot setup
        post("/onboarding/setup") {
            val request = call.receive<DesktopOnboardingRequestDto>()
            val trimmedModelId = request.modelId.trim()
            if (trimmedModelId.isEmpty()) {
                throw BadRequestException("modelId must not be blank")
            }
            val detected = ModelRegistry.withDetectedCapabilities(Model(modelId = trimmedModelId))
            val result = settingsStore.applyOnboardingSetup(
                DesktopOnboardingSetupRequest(
                    type = request.type,
                    name = request.name,
                    baseUrl = request.baseUrl,
                    apiKey = request.apiKey,
                    modelId = trimmedModelId,
                    displayName = request.displayName,
                    customHeaders = request.customHeaders,
                    inputModalities = detected.inputModalities,
                    outputModalities = detected.outputModalities,
                    abilities = detected.abilities,
                ),
            )
            call.respond(
                HttpStatusCode.OK,
                buildJsonObject {
                    put("provider", result.projectedProvider)
                    put("model", result.projectedModel)
                    put("settings", result.projectedSettings)
                },
            )
        }
    }
}
