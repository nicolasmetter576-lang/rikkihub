package me.rerere.mediagen.provider.providers.openai

import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import me.rerere.common.http.SseEvent
import me.rerere.common.http.sseFlow
import me.rerere.mediagen.model.ImageRole
import me.rerere.mediagen.model.MediaGenerationInput
import me.rerere.mediagen.model.MediaGenerationModel
import me.rerere.mediagen.model.MediaGenerationOutput
import me.rerere.mediagen.model.MediaGenerationRequest
import me.rerere.mediagen.model.MediaGenerationStatus
import me.rerere.mediagen.model.MediaGenerationTask
import me.rerere.mediagen.model.MediaGenerationUsage
import me.rerere.mediagen.provider.MediaGenerationProvider
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.mediagen.provider.providers.executeJson
import me.rerere.mediagen.provider.providers.imageMimeType
import me.rerere.mediagen.provider.providers.int
import me.rerere.mediagen.provider.providers.long
import me.rerere.mediagen.provider.providers.mediaError
import me.rerere.mediagen.provider.providers.mediaGenerationJson
import me.rerere.mediagen.provider.providers.obj
import me.rerere.mediagen.provider.providers.postJson
import me.rerere.mediagen.provider.providers.string
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import java.io.File
import java.io.IOException
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid

/**
 * 请求带图片时走编辑接口，否则走生成接口。流式请求可回传预览，[create] 只返回最终结果。
 */
class OpenAIMediaGenerationProvider(
    private val client: OkHttpClient,
) : MediaGenerationProvider<MediaGenerationProviderSetting.OpenAI> {
    override val id: String = PROVIDER_ID

    @OptIn(ExperimentalSerializationApi::class)
    override suspend fun create(
        setting: MediaGenerationProviderSetting.OpenAI,
        model: MediaGenerationModel,
        request: MediaGenerationRequest,
    ): Result<MediaGenerationTask> = runCatching {
        val baseUrl = setting.baseUrl.trimEnd('/')
        val builder = Request.Builder().addHeader("Authorization", "Bearer ${setting.apiKey}")
        val httpRequest = if (request.inputs.isEmpty()) {
            builder.url("$baseUrl/images/generations").postJson(buildGenerationBody(setting, model, request))
        } else {
            builder.url("$baseUrl/images/edits").post(buildEditBody(setting, model, request))
        }.build()
        val image26 = setting.supportsImage26(model.modelId)
        val format = if (image26) request.extraParameters.string("output_format") else null
        if (image26 && request.extraParameters["stream"] == JsonPrimitive(true)) {
            require((request.count ?: 1) == 1 && format != "svg" && format != "gif") {
                "Image previews require a single PNG, JPEG or WebP image"
            }
            streamImage(httpRequest, model.modelId, format, request)
        } else {
            val response = if (image26) {
                // 多张大图共用一个 JSON 响应，避免再保留一份完整的响应字符串。
                client.executeJson(httpRequest, id) { mediaGenerationJson.decodeFromStream<JsonObject>(it.byteStream()) }
            } else {
                client.executeJson(httpRequest, id)
            }
            parseTask(response, model.modelId, format)
        }
    }

    private suspend fun streamImage(
        request: Request,
        model: String,
        format: String?,
        generation: MediaGenerationRequest,
    ): MediaGenerationTask {
        var lastIndex = -1
        // 一帧可能有数 MB。只保留当前帧，收到最终图后立即关闭连接。
        return client.sseFlow(request) { it.mediaError(id) }.buffer(0).mapNotNull { event ->
            when (event) {
                SseEvent.Open, SseEvent.Closed -> null
                is SseEvent.Failure -> throw event.throwable ?: IOException("Image stream failed")
                is SseEvent.Event -> {
                    if (event.data == "[DONE]") return@mapNotNull null
                    val body = mediaGenerationJson.parseToJsonElement(event.data).jsonObject
                    val error = body.obj("error")
                    val type = body.string("type")?.takeIf { it.isNotBlank() } ?: event.type
                    val index = body.int("partial_image_index")
                    generation.onImageEvent?.let { log ->
                        fun safe(name: String?) = name?.takeIf { it in IMAGE_EVENTS } ?: if (name == null) "-" else "unknown"
                        log("event=${safe(event.type)} type=${safe(body.string("type"))} index=$index length=${event.data.length}")
                    }
                    if (error != null || type == "error") {
                        throw IOException((error ?: body).string("message") ?: "Image stream failed")
                    }
                    when (type) {
                        "image_generation.partial_image", "image_edit.partial_image" -> {
                            if (index != null && index <= lastIndex) return@mapNotNull null
                            val encoded = (body["b64_json"] as? JsonPrimitive)?.contentOrNull
                            if (encoded.isNullOrBlank()) return@mapNotNull null
                            val bytes = try {
                                Base64.decode(encoded.substringAfter("base64,"))
                            } catch (_: IllegalArgumentException) {
                                generation.onImageEvent?.invoke("invalid preview base64")
                                return@mapNotNull null
                            }
                            generation.onPartialImage?.invoke(bytes)
                            if (index != null) lastIndex = index
                            null
                        }
                        "image_generation.completed", "image_edit.completed" -> {
                            completedTask(
                                model = model,
                                metadata = JsonObject(body - "b64_json"),
                                outputs = listOf(parseOutput(body, format, body.string("size"))),
                            )
                        }
                        else -> null
                    }
                }
            }
        }.firstOrNull() ?: throw IOException("Image stream ended without a final image")
    }

    internal fun buildGenerationBody(
        setting: MediaGenerationProviderSetting.OpenAI,
        model: MediaGenerationModel,
        request: MediaGenerationRequest,
    ): JsonObject = buildJsonObject {
        validate(request)
        request.extraParameters.forEach { (key, value) -> put(key, value) }
        put("model", model.modelId)
        put("prompt", request.prompt)
        request.count?.let { put("n", it) }
        resolveSize(setting, model, request.resolution)?.let { put("size", it) }
    }

    internal fun buildEditBody(
        setting: MediaGenerationProviderSetting.OpenAI,
        model: MediaGenerationModel,
        request: MediaGenerationRequest,
    ): MultipartBody {
        validate(request)
        val fields = linkedMapOf<String, String>()
        request.extraParameters.forEach { (key, value) ->
            if (key == "svg" && value is JsonObject && setting.supportsImage26(model.modelId)) {
                value.string("model")?.let { fields["svg[model]"] = it }
                value.obj("reasoning")?.string("effort")?.let { fields["svg[reasoning][effort]"] = it }
            } else {
                fields[key] = (value as? JsonPrimitive)?.contentOrNull ?: value.toString()
            }
        }
        fields["model"] = model.modelId
        fields["prompt"] = request.prompt.orEmpty()
        request.count?.let { fields["n"] = it.toString() }
        resolveSize(setting, model, request.resolution)?.let { fields["size"] = it }

        val builder = MultipartBody.Builder().setType(MultipartBody.FORM)
        fields.forEach { (key, value) -> builder.addFormDataPart(key, value) }

        val layers = request.inputs.filterIsInstance<MediaGenerationInput.Image>().filter { it.role.isEditLayer }
        if (layers.isNotEmpty()) {
            require(layers.size == 1 && request.inputs.size > 1) { "Use one mask or markup with a source image" }
            require(layers.single().role != ImageRole.MASK || fields["output_format"] != "gif") {
                "GIF output does not support masks"
            }
        }
        val imageFieldName = if (request.inputs.size - layers.size == 1) "image" else "image[]"
        request.inputs.forEach { input ->
            require(input is MediaGenerationInput.Image) {
                "OpenAI image generation does not support ${input::class.simpleName} input"
            }
            val file = File(input.url.removePrefix("file://"))
            require(file.exists()) { "Image file does not exist: ${input.url}" }
            val mediaType = EDIT_IMAGE_MEDIA_TYPES[file.extension.lowercase()]
                ?: throw IllegalArgumentException("Unsupported image file type for OpenAI edit: ${file.extension}")
            val field = when (input.role) {
                ImageRole.MASK -> "mask"
                ImageRole.MARKUP -> "markup"
                ImageRole.REFERENCE, ImageRole.FIRST_FRAME, ImageRole.LAST_FRAME -> imageFieldName
            }
            builder.addFormDataPart(field, file.name, file.asRequestBody(mediaType.toMediaType()))
        }
        return builder.build()
    }

    internal fun parseTask(
        root: JsonObject,
        fallbackModel: String? = null,
        fallbackFormat: String? = null,
    ): MediaGenerationTask {
        val defaultFormat = root.string("output_format") ?: fallbackFormat
        val data = root["data"] as? JsonArray ?: error("OpenAI response does not contain data")
        return completedTask(
            model = fallbackModel,
            metadata = JsonObject(root - "data"),
            outputs = data.map { parseOutput(it.jsonObject, defaultFormat, root.string("size")) },
        )
    }

    private fun completedTask(
        model: String?,
        metadata: JsonObject,
        outputs: List<MediaGenerationOutput>,
    ) = MediaGenerationTask(
        id = Uuid.random().toString(),
        provider = id,
        model = model,
        status = MediaGenerationStatus.SUCCEEDED,
        outputs = outputs,
        createdAtEpochSeconds = metadata.long("created") ?: metadata.long("created_at"),
        usage = metadata.obj("usage")?.let { image ->
            // 同一次 SVG 请求分两段计量；绘制模型的推理 token 已计入其输出。
            val svg = metadata.obj("svg_usage")
            fun tokens(key: String): Long? {
                val rendered = image.long(key) ?: return null
                return if (svg == null) rendered else svg.long(key)?.plus(rendered)
            }
            MediaGenerationUsage(
                totalTokens = tokens("total_tokens"),
                inputTokens = tokens("input_tokens"),
                outputTokens = tokens("output_tokens"),
            )
        },
        metadata = metadata,
    )

    private fun parseOutput(item: JsonObject, format: String?, size: String?): MediaGenerationOutput {
        // 部分中转同时给 url 和空字符串的 b64_json，空串不能写出 0 字节图片。
        val base64 = item.string("b64_json")?.takeIf { it.isNotBlank() }
        val url = item.string("url")?.takeIf { it.isNotBlank() }
        if (base64 == null && url == null) error("OpenAI image contains neither b64_json nor url")
        return MediaGenerationOutput(
            url = url,
            data = base64?.let { Base64.decode(it.substringAfter("base64,")) },
            mimeType = imageMimeType(item.string("output_format") ?: format, "image/png"),
            resolution = size,
        )
    }

    private fun validate(request: MediaGenerationRequest) {
        require(!request.prompt.isNullOrBlank()) { "OpenAI image generation requires a non-empty prompt" }
        require(request.aspectRatio == null) { "OpenAI image generation uses resolution instead of aspectRatio" }
        require(request.durationSeconds == null) { "OpenAI image generation does not expose duration" }
        require(request.generateAudio == null) { "OpenAI image generation does not expose generateAudio" }
        require(request.watermark == null) { "OpenAI image generation does not expose watermark" }
        require(request.seed == null) { "OpenAI image generation does not expose seed" }
        require(request.promptEnhancement == null) { "OpenAI image generation does not expose prompt enhancement" }
        require(request.callbackUrl == null) { "OpenAI image generation returns results synchronously" }
    }

    // "auto" 交给服务端默认值；Grok 的兼容接口不接受 size
    private fun resolveSize(
        setting: MediaGenerationProviderSetting.OpenAI,
        model: MediaGenerationModel,
        size: String?,
    ): String? {
        if (size.isNullOrBlank() || size.equals("auto", ignoreCase = true)) return null
        return size.takeUnless { isGrok(setting, model) }
    }

    // 只匹配 x.ai 本身及其子域名，避免 "xxx-max.ai" 之类的中转域名被误判
    private fun isGrok(setting: MediaGenerationProviderSetting.OpenAI, model: MediaGenerationModel): Boolean {
        val host = setting.baseUrl.toHttpUrlOrNull()?.host?.lowercase()
        return host == "x.ai" || host?.endsWith(".x.ai") == true || model.modelId.contains("grok", ignoreCase = true)
    }

    private companion object {
        const val PROVIDER_ID = "openai"
        val IMAGE_EVENTS = setOf(
            "image_generation.partial_image", "image_edit.partial_image",
            "image_generation.completed", "image_edit.completed", "error",
        )
        val EDIT_IMAGE_MEDIA_TYPES = mapOf(
            "png" to "image/png",
            "jpg" to "image/jpeg",
            "jpeg" to "image/jpeg",
            "webp" to "image/webp",
        )
    }
}
