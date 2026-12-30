package me.rerere.workspace.sandbox

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

internal val SandboxJson = Json { ignoreUnknownKeys = true }
internal val JSON_MEDIA_TYPE = "application/json".toMediaType()

@Serializable
internal data class E2bSandbox(
    val sandboxID: String,
    val envdVersion: String = "",
    val envdAccessToken: String? = null,
    val domain: String? = null,
) {
    override fun toString(): String =
        "E2bSandbox(sandboxID=$sandboxID, envdVersion=$envdVersion, " +
            "envdAccessToken=${if (envdAccessToken != null) "***" else "null"}, domain=$domain)"
}

internal data class ValidatedSandbox(
    val sandbox: E2bSandbox,
    val effectiveDomain: ParsedSandboxDomain,
)

/**
 * E2B 控制面 REST 客户端：负责探测、创建、连接唤醒、续期、暂停、终止与只读状态查询。
 *
 * 安全约束：
 * - 禁用自动重定向与连接故障自动重发，防止凭据外泄和不确定写重放；
 * - 严格按主机与协议语法校验 API 基地址、响应 sandboxID 及响应 domain；
 * - 错误详情脱敏，禁止将 API Key / Bearer Token 写入异常信息。
 */
internal class E2bApi(
    http: OkHttpClient,
    private val config: SandboxConnectionConfig,
) {
    private val http: OkHttpClient = http.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS)
        .build()

    internal val baseUrl: HttpUrl = parseSandboxApiUrl(config.apiUrl)

    private val secretValues: List<String> = listOfNotNull(config.apiKey.takeIf { it.isNotEmpty() })

    /** 只读探测地址与凭据，绝不创建、唤醒或续期沙箱 */
    fun verify() {
        val v2Url = url("v2", "sandboxes").newBuilder().addQueryParameter("limit", "1").build()
        val fallbackToV1 = call(request(v2Url).get().build()) { response ->
            if (config.dialect == SandboxDialect.QWEN && (response.code == 404 || response.code == 405)) {
                true
            } else {
                response.requireSuccess()
                false
            }
        }
        if (fallbackToV1) {
            val v1Url = url("sandboxes").newBuilder().addQueryParameter("limit", "1").build()
            call(request(v1Url).get().build()) { it.requireSuccess() }
        }
    }

    /**
     * 创建新沙箱。取消时不中断底层 HTTP 请求：服务端可能已完成创建，拿到 sandboxID 后交由
     * [killAbandoned] 清理以避免孤儿计费；若请求已发出却丢失响应且无 ID，则抛出 [SandboxUncertainCreateException]。
     */
    fun create(
        timeoutSeconds: Int,
        onAbandonedKillFailed: (sandboxId: String) -> Unit = {},
        onAbandonedUncertain: () -> Unit = {},
    ): ValidatedSandbox {
        val body = buildJsonObject {
            put("templateID", config.template)
            put("timeout", timeoutSeconds)
            put("autoPause", config.autoPause)
            // 显式传 allowPublicTraffic，避免未传时由服务商默认暴露公网端口
            putJsonObject("network") { put("allowPublicTraffic", config.publicAccess) }
            // 旧版接口默认不启用 envd 鉴权，显式要求开启
            if (config.dialect == SandboxDialect.QWEN) put("secure", true)
            putJsonObject("metadata") { put("app", "rikkihub") }
        }
        val requestSent = AtomicBoolean(false)
        val call = http.newCall(
            request(lifecycleUrl("sandboxes"))
                .post(OneShotBody(body.toBody(), onWriteStarted = { requestSent.set(true) }))
                .build()
        )
        val sandbox = try {
            awaitInterruptibly(
                step = { call.execute().use { it.decodeSandbox() } },
                onAbandoned = { created ->
                    val validId = runCatching { validateSandboxId(created.sandboxID) }.getOrNull() ?: return@awaitInterruptibly
                    if (!killAbandoned(validId)) {
                        onAbandonedKillFailed(validId)
                    }
                },
                onAbandonedFailure = { error ->
                    if (requestSent.get() && error !is SandboxException) {
                        onAbandonedUncertain()
                    }
                },
            )
        } catch (e: SandboxException) {
            throw e
        } catch (e: IOException) {
            if (requestSent.get()) {
                throw SandboxUncertainCreateException(
                    "The sandbox creation request was sent, but the response was lost before receiving an ID. " +
                        "A sandbox may have been created and started billing. Check your provider console before creating another.",
                    e,
                )
            }
            throw e
        }
        return validateSandboxResponse(sandbox, killOnInvalidDomain = true)
    }

    /** 连接并保证至少还能运行 [timeoutSeconds]；暂停中的沙箱会被唤醒 */
    fun connect(sandboxId: String, timeoutSeconds: Int): ValidatedSandbox {
        val validId = validateSandboxId(sandboxId)
        val sandbox = call(
            request(lifecycleUrl("sandboxes", validId, "connect"))
                .post(OneShotBody(timeoutBody(timeoutSeconds)))
                .build()
        ) {
            if (it.code == 404) throw SandboxNotFoundException(validId)
            it.decodeSandbox()
        }
        return validateSandboxResponse(sandbox, killOnInvalidDomain = false)
    }

    fun setTimeout(sandboxId: String, timeoutSeconds: Int) {
        val validId = validateSandboxId(sandboxId)
        call(
            request(url("sandboxes", validId, "timeout"))
                .post(OneShotBody(timeoutBody(timeoutSeconds)))
                .build()
        ) {
            if (it.code == 404) throw SandboxNotFoundException(validId)
            it.requireSuccess()
        }
    }

    fun pause(sandboxId: String) {
        val validId = validateSandboxId(sandboxId)
        call(
            request(url("sandboxes", validId, "pause"))
                .post(OneShotBody(JsonObject(emptyMap()).toBody()))
                .build()
        ) {
            if (it.code == 404) throw SandboxNotFoundException(validId)
            // 409 表示已经处于暂停状态
            if (it.code != 409) it.requireSuccess()
        }
    }

    /** 终止远端沙箱；404 表示已不存在，视为成功 */
    fun kill(sandboxId: String) {
        val validId = validateSandboxId(sandboxId)
        call(request(url("sandboxes", validId)).delete().build()) {
            if (it.code != 404) it.requireSuccess()
        }
    }

    /** 终止未落库/被取消的沙箱，失败时重试一次；线程已被中断也会执行完毕，返回是否成功 */
    fun killAbandoned(sandboxId: String): Boolean {
        val validId = runCatching { validateSandboxId(sandboxId) }.getOrNull() ?: return false
        return awaitUninterruptibly {
            (1..2).any { runCatching { kill(validId) }.isSuccess }
        }
    }

    /** 只读查询状态，不创建、不唤醒、不续期；404 返回 [SandboxStatus.LOST] */
    fun status(sandboxId: String): SandboxStatus {
        val validId = validateSandboxId(sandboxId)
        return call(request(url("sandboxes", validId)).get().build()) { response ->
            if (response.code == 404) return@call SandboxStatus.LOST
            response.requireSuccess()
            val rawBody = response.body.string()
            val state = try {
                SandboxJson.parseToJsonElement(rawBody).jsonObject["state"]?.jsonPrimitive?.contentOrNull
            } catch (_: Exception) {
                throw SandboxException("Sandbox service returned an invalid status response")
            }
            if (state.equals("paused", ignoreCase = true)) SandboxStatus.PAUSED else SandboxStatus.RUNNING
        }
    }

    private fun validateSandboxResponse(sandbox: E2bSandbox, killOnInvalidDomain: Boolean): ValidatedSandbox {
        val validId = validateSandboxId(sandbox.sandboxID)
        val effectiveDomain = try {
            val resolved = resolveSandboxDomain(baseUrl, config.domain, sandbox.domain)
            // 同时校验组装后的 envd URL 完整合法，提前拦截畸形响应
            buildValidatedEnvdBaseUrl(baseUrl.scheme, validId, resolved)
            resolved
        } catch (e: SandboxException) {
            if (killOnInvalidDomain) {
                killAbandoned(validId)
            }
            throw e
        }
        return ValidatedSandbox(
            sandbox = sandbox.copy(sandboxID = validId),
            effectiveDomain = effectiveDomain,
        )
    }

    private fun <T> call(request: Request, read: (Response) -> T): T =
        http.newCall(request).executeInterruptibly { it.use(read) }

    private fun url(vararg segments: String): HttpUrl =
        baseUrl.newBuilder().apply { segments.forEach(::addPathSegment) }.build()

    private fun lifecycleUrl(vararg segments: String): HttpUrl = when (config.dialect) {
        SandboxDialect.E2B -> url("v2", *segments)
        SandboxDialect.QWEN -> url(*segments)
    }

    private fun request(url: HttpUrl): Request.Builder = Request.Builder().url(url).apply {
        when (config.dialect) {
            SandboxDialect.E2B -> header("X-API-KEY", config.apiKey)
            SandboxDialect.QWEN -> header("Authorization", "Bearer ${config.apiKey}")
        }
    }

    private fun timeoutBody(seconds: Int): RequestBody =
        buildJsonObject { put("timeout", seconds) }.toBody()

    private fun Response.decodeSandbox(): E2bSandbox {
        requireSuccess()
        val rawBody = body.string()
        return try {
            SandboxJson.decodeFromString<E2bSandbox>(rawBody)
        } catch (_: Exception) {
            // 不回显原始响应体，防止其中包含 envdAccessToken 或凭据片段
            throw SandboxException("Sandbox service returned an invalid sandbox payload")
        }
    }

    private fun Response.requireSuccess() {
        if (isSuccessful) return
        redirectError()?.let { throw it }
        val detail = body.string().errorMessage(secretValues)
        throw when (code) {
            401, 403 -> SandboxAuthException(code, detail)
            else -> SandboxRequestException(code, detail)
        }
    }

    private companion object {
        const val CALL_TIMEOUT_SECONDS = 60L
    }
}

/** 执行请求并读完响应；线程被中断时立即取消请求 */
internal fun <T> Call.executeInterruptibly(read: (Response) -> T): T = try {
    awaitInterruptibly(step = { read(execute()) }, onAbandoned = {})
} catch (e: InterruptedException) {
    cancel()
    throw e
}

internal fun JsonObject.toBody(): RequestBody = toString().toByteArray().toRequestBody(JSON_MEDIA_TYPE)

/** 不允许 OkHttp 在请求可能已送达后自动重发，用于有副作用的写请求 */
internal class OneShotBody(
    private val delegate: RequestBody,
    private val onWriteStarted: (() -> Unit)? = null,
) : RequestBody() {
    override fun contentType() = delegate.contentType()

    override fun contentLength() = delegate.contentLength()

    override fun writeTo(sink: BufferedSink) {
        onWriteStarted?.invoke()
        delegate.writeTo(sink)
    }

    override fun isOneShot() = true
}

/** 不跟随重定向，仅暴露目标 scheme 与 host（脱敏 userinfo/path/query）提示用户核对配置 */
internal fun Response.redirectError(): SandboxException? {
    if (!isRedirect) return null
    val target = header("Location")
        ?.let { request.url.resolve(it) }
        ?.let { resolved ->
            val host = if (':' in resolved.host) "[${resolved.host}]" else resolved.host
            val defaultPort = if (resolved.scheme == "https") 443 else 80
            val portSuffix = if (resolved.port != defaultPort) ":${resolved.port}" else ""
            "${resolved.scheme}://$host$portSuffix"
        }
    return SandboxRedirectException(code, target)
}

/** 提取错误响应中的 message（或原文开头），脱敏所有已知凭据与令牌头并做合理展示截断 */
internal fun String.errorMessage(secrets: Collection<String> = emptyList()): String {
    val parsedMessage = runCatching {
        val obj = SandboxJson.parseToJsonElement(this).jsonObject
        (obj["message"] as? JsonPrimitive)?.contentOrNull
            ?: (obj["error"] as? JsonPrimitive)?.contentOrNull
    }.getOrNull()
    val raw = (parsedMessage ?: this).trim()
    val sanitized = sanitizeSecrets(raw, secrets).trim()
    return sanitized.take(MAX_ERROR_LENGTH).ifEmpty { "no details" }
}

private const val MAX_ERROR_LENGTH = 500
