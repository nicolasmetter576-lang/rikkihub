package me.rerere.ai.provider.providers.openai

import org.slf4j.LoggerFactory
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import kotlinx.serialization.json.addJsonObject
import me.rerere.ai.provider.EmbeddingGenerationParams
import me.rerere.ai.provider.EmbeddingGenerationResult
import me.rerere.ai.provider.ImageEditParams
import me.rerere.ai.provider.ImageGenerationParams
import me.rerere.ai.provider.Model
import me.rerere.ai.provider.Provider
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.provider.TextGenerationResult
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.provider.rotationStrategyOrDefault
import me.rerere.ai.ui.ImageGenerationItem
import me.rerere.ai.ui.StreamChunk
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.util.CredentialLogTag
import me.rerere.ai.util.CredentialPool
import me.rerere.ai.util.HttpException
import me.rerere.ai.util.PooledCredential
import me.rerere.ai.util.StreamingJsonRequestBody
import me.rerere.ai.util.apiKeyCandidates
import me.rerere.ai.util.configureReferHeaders
import me.rerere.ai.util.encodeBase64Streaming
import me.rerere.ai.util.encodeToBase64Streaming
import me.rerere.ai.util.json
import me.rerere.ai.util.mergeCustomBody
import me.rerere.ai.util.mergeCustomHeaders
import me.rerere.ai.util.parseRetryAfterMillis
import me.rerere.common.http.await
import me.rerere.common.http.getByKey
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MultipartBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException

private val logger = LoggerFactory.getLogger("OpenAIProvider")

class OpenAIProvider(
    private val client: OkHttpClient,
    private val credentialPool: CredentialPool = CredentialPool(),
    generationCalls: Call.Factory = client,
) : Provider<ProviderSetting.OpenAI> {
    private val chatCompletionsAPI = ChatCompletionsAPI(client = generationCalls, credentialPool = credentialPool)
    private val responseAPI = ResponseAPI(client = generationCalls, credentialPool = credentialPool)


    override suspend fun listModels(providerSetting: ProviderSetting.OpenAI): List<Model> =
        withContext(Dispatchers.IO) {
            credentialPool.executeWithFailover(
                providerId = providerSetting.id.toString(),
                modelId = null,
                candidates = providerSetting.apiKeyCandidates(),
                strategy = providerSetting.rotationStrategyOrDefault(),
            ) { cred ->
                val request = Request.Builder()
                    .url("${providerSetting.baseUrl}/models")
                    .headers(providerSetting.mergeCustomHeaders())
                    .addHeader("Authorization", "Bearer ${cred.value}")
                    .tag(CredentialLogTag::class.java, CredentialLogTag(cred.displayLabel))
                    .get()
                    .build()

                client.newCall(request).await().use { response ->
                    if (!response.isSuccessful) {
                        throw HttpException(
                            "Failed to get models: ${response.code} ${response.body?.string()}",
                            statusCode = response.code,
                            retryAfterMillis = parseRetryAfterMillis(response.header("Retry-After")),
                        )
                    }

                    val bodyStr = response.body?.string() ?: ""
                    val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
                    check(bodyJson["data"] !is JsonNull) { "OpenAI models data must be an array, received null" }
                    val data = bodyJson["data"]?.jsonArray ?: return@executeWithFailover emptyList()

                    data.mapNotNull { modelJson ->
                        val modelObj = modelJson.jsonObject
                        val id = modelObj["id"]?.jsonPrimitive?.contentOrNull ?: return@mapNotNull null

                        Model(
                            modelId = id,
                            displayName = id,
                        )
                    }
                }
            }
        }

    override suspend fun getBalance(providerSetting: ProviderSetting.OpenAI): String = withContext(Dispatchers.IO) {
        val url = if (providerSetting.balanceOption.apiPath.startsWith("http")) {
            providerSetting.balanceOption.apiPath
        } else {
            "${providerSetting.baseUrl}${providerSetting.balanceOption.apiPath}"
        }
        credentialPool.executeWithFailover(
            providerId = providerSetting.id.toString(),
            modelId = null,
            candidates = providerSetting.apiKeyCandidates(),
            strategy = providerSetting.rotationStrategyOrDefault(),
        ) { cred ->
            val request = Request.Builder()
                .url(url)
                .headers(providerSetting.mergeCustomHeaders())
                .addHeader("Authorization", "Bearer ${cred.value}")
                .tag(CredentialLogTag::class.java, CredentialLogTag(cred.displayLabel))
                .get()
                .build()
            client.newCall(request).await().use { response ->
                if (!response.isSuccessful) {
                    throw HttpException(
                        "Failed to get balance: ${response.code} ${response.body?.string()}",
                        statusCode = response.code,
                        retryAfterMillis = parseRetryAfterMillis(response.header("Retry-After")),
                    )
                }

                val bodyStr = response.body.string()
                val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
                val value = bodyJson.getByKey(providerSetting.balanceOption.resultPath)
                val digitalValue = value.toFloatOrNull()
                if (digitalValue != null) {
                    "%.2f".format(digitalValue)
                } else {
                    value
                }
            }
        }
    }

    override suspend fun streamText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): Flow<StreamChunk> = if (providerSetting.useResponseApi) {
        responseAPI.streamText(
            providerSetting = providerSetting,
            messages = messages,
            params = params
        )
    } else {
        chatCompletionsAPI.streamText(
            providerSetting = providerSetting,
            messages = messages,
            params = params
        )
    }

    override suspend fun generateText(
        providerSetting: ProviderSetting.OpenAI,
        messages: List<UIMessage>,
        params: TextGenerationParams
    ): TextGenerationResult = if (providerSetting.useResponseApi) {
        responseAPI.generateText(
            providerSetting = providerSetting,
            messages = messages,
            params = params
        )
    } else {
        chatCompletionsAPI.generateText(
            providerSetting = providerSetting,
            messages = messages,
            params = params
        )
    }

    override suspend fun generateEmbedding(
        providerSetting: ProviderSetting.OpenAI,
        params: EmbeddingGenerationParams
    ): EmbeddingGenerationResult = withContext(Dispatchers.IO) {
        require(params.input.isNotEmpty()) { "Embedding input cannot be empty" }

        val requestBody = json.encodeToString(
            buildJsonObject {
                put("model", params.model.modelId)
                if (params.input.size == 1) {
                    put("input", params.input.first())
                } else {
                    putJsonArray("input") {
                        params.input.forEach { add(JsonPrimitive(it)) }
                    }
                }
                params.dimensions?.let { put("dimensions", it) }
            }.mergeCustomBody(params.customBody)
        )

        credentialPool.executeWithFailover(
            providerId = providerSetting.id.toString(),
            modelId = params.model.modelId,
            candidates = providerSetting.apiKeyCandidates(),
            strategy = providerSetting.rotationStrategyOrDefault(),
        ) { cred ->
            val request = Request.Builder()
                .url("${providerSetting.baseUrl}/embeddings")
                .headers(providerSetting.mergeCustomHeaders(params.customHeaders))
                .addHeader("Authorization", "Bearer ${cred.value}")
                .addHeader("Content-Type", "application/json")
                .tag(CredentialLogTag::class.java, CredentialLogTag(cred.displayLabel))
                .post(requestBody.toRequestBody("application/json".toMediaType()))
                .build()

            client.newCall(request).await().use { response ->
                if (!response.isSuccessful) {
                    throw HttpException(
                        "Failed to generate embedding: ${response.code} ${response.body?.string()}",
                        statusCode = response.code,
                        retryAfterMillis = parseRetryAfterMillis(response.header("Retry-After")),
                    )
                }

                val bodyStr = response.body?.string() ?: ""
                val bodyJson = json.parseToJsonElement(bodyStr).jsonObject
                val data = bodyJson["data"]?.jsonArray ?: error("No data in response")
                val model = bodyJson["model"]?.jsonPrimitive?.contentOrNull ?: params.model.modelId

                val embeddings = data.map { embeddingJson ->
                    val embeddingArray = embeddingJson.jsonObject["embedding"]?.jsonArray
                        ?: error("No embedding in response")
                    embeddingArray.map { it.jsonPrimitive.content.toFloat() }
                }

                EmbeddingGenerationResult(
                    model = model,
                    embeddings = embeddings
                )
            }
        }
    }

    override suspend fun generateImage(
        providerSetting: ProviderSetting,
        params: ImageGenerationParams
    ): Flow<ImageGenerationItem> = flow {
        require(providerSetting is ProviderSetting.OpenAI) {
            "Expected OpenAI provider setting"
        }

        val requestBody = json.encodeToString(
            buildJsonObject {
                put("model", params.model.modelId)
                put("prompt", params.prompt)
                put("n", params.numOfImages)

                // 不能对整个 baseUrl 字符串 contains("x.ai") —— max.ai 中转、
                // query/路径里含 x.ai 的 URL 都会被误判成 Grok 丢 size。
                // 只认真实 URL host == x.ai 或其正规子域（api.x.ai 等）；
                // 恶意串（x.ai.evil、example.org?x.ai）与解析失败不误标。
                val isGrok = isXAiApiHost(providerSetting.baseUrl) ||
                    params.model.modelId.contains("grok", ignoreCase = true)

                // Grok 不接受 size；size 空白/auto 一律不发送，其余 size 正常带上
                if (params.size.isNotBlank() && !params.size.equals("auto", ignoreCase = true) && !isGrok) {
                    put("size", params.size)
                }
            }
                .mergeCustomBody(params.customBody)
        )

        logger.info("generateImage: $requestBody")

        val items = withContext(Dispatchers.IO) {
            credentialPool.executeWithFailover(
                providerId = providerSetting.id.toString(),
                modelId = params.model.modelId,
                candidates = providerSetting.apiKeyCandidates(),
                strategy = providerSetting.rotationStrategyOrDefault(),
            ) { cred ->
                val request = Request.Builder()
                    .url("${providerSetting.baseUrl}/images/generations")
                    .headers(providerSetting.mergeCustomHeaders(params.customHeaders))
                    .addHeader("Authorization", "Bearer ${cred.value}")
                    .addHeader("Content-Type", "application/json")
                    .tag(CredentialLogTag::class.java, CredentialLogTag(cred.displayLabel))
                    .post(requestBody.toRequestBody("application/json".toMediaType()))
                    .configureReferHeaders(providerSetting.baseUrl)
                    .build()

                client.newCall(request).await().use { response ->
                    if (!response.isSuccessful) {
                        throw HttpException(
                            "Failed to generate image: ${response.code} ${response.body?.string()}",
                            statusCode = response.code,
                            retryAfterMillis = parseRetryAfterMillis(response.header("Retry-After")),
                        )
                    }
                    parseImageResponse(response.body.string())
                }
            }
        }

        items.forEach { emit(it) }
    }

    override suspend fun editImage(
        providerSetting: ProviderSetting,
        params: ImageEditParams
    ): Flow<ImageGenerationItem> = flow {
        require(providerSetting is ProviderSetting.OpenAI) {
            "Expected OpenAI provider setting"
        }
        require(params.images.isNotEmpty()) {
            "At least one image is required"
        }

        // OpenRouter 没有 /images/edits，参考图要经图像生成接口的 input_references 传入
        if (providerSetting.baseUrl.toHttpUrlOrNull()?.host?.lowercase() == "openrouter.ai") {
            val items = withContext(Dispatchers.IO) {
                credentialPool.executeWithFailover(
                    providerId = providerSetting.id.toString(),
                    modelId = params.model.modelId,
                    candidates = providerSetting.apiKeyCandidates(),
                    strategy = providerSetting.rotationStrategyOrDefault(),
                ) { cred ->
                    editImageWithInputReferences(providerSetting, params, cred)
                }
            }
            items.forEach { emit(it) }
            return@flow
        }

        val bodyBuilder = MultipartBody.Builder()
            .setType(MultipartBody.FORM)
            .addFormDataPart("model", params.model.modelId)
            .addFormDataPart("prompt", params.prompt)
            .addFormDataPart("n", params.numOfImages.toString())
        if (params.size.isNotBlank()) {
            bodyBuilder.addFormDataPart("size", params.size)
        }

        val imageFieldName = if (params.images.size == 1) "image" else "image[]"
        params.images.forEach { path ->
            val imageFile = File(path)
            require(imageFile.exists()) {
                "Image file does not exist: $path"
            }
            require(imageFile.extension.lowercase() in SUPPORTED_EDIT_IMAGE_EXTENSIONS) {
                "Unsupported image file type for OpenAI edit: ${imageFile.extension}"
            }
            bodyBuilder.addFormDataPart(
                imageFieldName,
                imageFile.name,
                imageFile.asRequestBody(imageFile.imageMediaType().toMediaType())
            )
        }

        params.customBody.forEach { customBody ->
            val value = when (val element = customBody.value) {
                is JsonPrimitive -> element.contentOrNull ?: element.toString()
                else -> element.toString()
            }
            bodyBuilder.addFormDataPart(customBody.key, value)
        }

        val multipartBody = bodyBuilder.build()

        val items = withContext(Dispatchers.IO) {
            credentialPool.executeWithFailover(
                providerId = providerSetting.id.toString(),
                modelId = params.model.modelId,
                candidates = providerSetting.apiKeyCandidates(),
                strategy = providerSetting.rotationStrategyOrDefault(),
            ) { cred ->
                val request = Request.Builder()
                    .url("${providerSetting.baseUrl}/images/edits")
                    .headers(providerSetting.mergeCustomHeaders(params.customHeaders))
                    .addHeader("Authorization", "Bearer ${cred.value}")
                    .tag(CredentialLogTag::class.java, CredentialLogTag(cred.displayLabel))
                    .post(multipartBody)
                    .configureReferHeaders(providerSetting.baseUrl)
                    .build()

                client.newCall(request).await().use { response ->
                    if (!response.isSuccessful) {
                        throw HttpException(
                            "Failed to edit image: ${response.code} ${response.body?.string()}",
                            statusCode = response.code,
                            retryAfterMillis = parseRetryAfterMillis(response.header("Retry-After")),
                        )
                    }
                    parseImageResponse(response.body.string())
                }
            }
        }

        items.forEach { emit(it) }
    }

    private suspend fun editImageWithInputReferences(
        providerSetting: ProviderSetting.OpenAI,
        params: ImageEditParams,
        credential: PooledCredential<String>,
    ): List<ImageGenerationItem> = withContext(Dispatchers.IO) {
        val requestBody = StreamingJsonRequestBody(
            json,
            JsonObject.serializer(),
            buildJsonObject {
                put("model", params.model.modelId)
                put("prompt", params.prompt)
                put("n", params.numOfImages)
                if (params.size.isNotBlank() && !params.size.equals("auto", ignoreCase = true)) {
                    put("size", params.size)
                }
                putJsonArray("input_references") {
                    params.images.forEach { path ->
                        val imageFile = File(path)
                        require(imageFile.exists()) {
                            "Image file does not exist: $path"
                        }
                        addJsonObject {
                            put("type", "image_url")
                            putJsonObject("image_url") {
                                put(
                                    "url",
                                    imageFile.encodeToBase64Streaming("data:${imageFile.imageMediaType()};base64,")
                                )
                            }
                        }
                    }
                }
            }.mergeCustomBody(params.customBody),
            mediaType = "application/json; charset=utf-8".toMediaType(),
        )
        // Validate custom JSON here so encoding errors stay with the caller. OkHttp reuses the cached length.
        requestBody.contentLength()

        val request = Request.Builder()
            .url("${providerSetting.baseUrl}/images/generations")
            .headers(providerSetting.mergeCustomHeaders(params.customHeaders))
            .addHeader("Authorization", "Bearer ${credential.value}")
            .addHeader("Content-Type", "application/json")
            .tag(CredentialLogTag::class.java, CredentialLogTag(credential.displayLabel))
            .post(requestBody)
            .configureReferHeaders(providerSetting.baseUrl)
            .build()

        client.newCall(request).await().use { response ->
            if (!response.isSuccessful) {
                throw HttpException(
                    "Failed to edit image: ${response.code} ${response.body?.string()}",
                    statusCode = response.code,
                    retryAfterMillis = parseRetryAfterMillis(response.header("Retry-After")),
                )
            }
            parseImageResponse(response.body.string())
        }
    }

    private suspend fun parseImageResponse(bodyStr: String): List<ImageGenerationItem> {
        val body = json.parseToJsonElement(bodyStr).jsonObject
        val defaultFormat = body["output_format"]?.jsonPrimitive?.contentOrNull ?: "png"
        val data = body["data"]?.jsonArray ?: error("No data in image response")
        return data.map { element ->
            val obj = element.jsonObject
            val b64Json = obj["b64_json"]?.jsonPrimitive?.contentOrNull
            if (b64Json != null) {
                val outputFormat = obj["output_format"]?.jsonPrimitive?.contentOrNull ?: defaultFormat
                ImageGenerationItem(
                    data = b64Json,
                    mimeType = outputFormat.toImageMimeType(),
                )
            } else {
                val url = obj["url"]?.jsonPrimitive?.contentOrNull
                    ?: error("No b64_json or url in image response")
                downloadImageAsBase64(url)
            }
        }
    }

    private suspend fun downloadImageAsBase64(url: String): ImageGenerationItem {
        val request = Request.Builder()
            .url(url)
            .get()
            .build()

        client.newCall(request).await().use { response ->
            if (!response.isSuccessful) {
                error("Failed to download generated image: ${response.code} ${response.body.string()}")
            }

            val body = response.body
            val mimeType = body.contentType()?.toString() ?: "image/png"
            // Keep ResponseBody.bytes() length checks without retaining a second copy of the whole image.
            val expected = body.contentLength()
            if (expected > Int.MAX_VALUE) throw IOException("Cannot buffer entire body for content length: $expected")
            val base64 = encodeBase64Streaming("", expected) { output ->
                val actual = body.byteStream().use { it.copyTo(output) }
                if (expected != -1L && actual != expected) {
                    throw IOException("Content-Length ($expected) and stream length ($actual) disagree")
                }
            }

            return ImageGenerationItem(
                data = base64,
                mimeType = mimeType
            )
        }
    }

    private fun File.imageMediaType(): String = when (extension.lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        else -> "image/png"
    }

    private fun String.toImageMimeType(): String = when (lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        "webp" -> "image/webp"
        else -> "image/png"
    }

    companion object {
        private val SUPPORTED_EDIT_IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "webp")

        /**
         * baseUrl 的 host 是否为 `x.ai` 本身或其正规子域（api.x.ai、api.grok.x.ai …）。
         * host 大小写归一后比较；URL 解析失败返回 false（宁缺勿滥，不当 Grok）。
         */
        internal fun isXAiApiHost(baseUrl: String): Boolean {
            val host = baseUrl.toHttpUrlOrNull()?.host?.lowercase() ?: return false
            return host == "x.ai" || host.endsWith(".x.ai")
        }
    }
}
