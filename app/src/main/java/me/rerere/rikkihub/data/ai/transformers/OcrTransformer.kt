package me.rerere.rikkihub.data.ai.transformers

import me.rerere.rikkihub.data.ai.UsageRecorder
import me.rerere.rikkihub.data.ai.UsageSource
import me.rerere.rikkihub.data.ai.UsageTag
import me.rerere.rikkihub.data.ai.wrapOrSelf
import android.content.Context
import android.graphics.BitmapFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import me.rerere.ai.provider.CliVision
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.util.encodeBase64
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.ocr.PaddleOcrRuntime
import java.security.MessageDigest
import kotlin.io.encoding.Base64
import kotlin.uuid.Uuid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import me.rerere.ai.core.MessageRole
import me.rerere.ai.provider.Modality
import me.rerere.ai.provider.ProviderManager
import me.rerere.ai.provider.TextGenerationParams
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import me.rerere.common.cache.LruCache
import me.rerere.common.cache.SingleFileCacheStore
import me.rerere.rikkihub.data.datastore.SettingsStore
import me.rerere.rikkihub.data.datastore.findModelById
import me.rerere.rikkihub.data.datastore.findProvider
import org.koin.core.component.KoinComponent
import org.koin.core.component.get
import java.io.File
import kotlin.time.Duration.Companion.days

sealed interface OcrRecovery {
    data object TextOnly : OcrRecovery
    data object Offline : OcrRecovery
    data class Model(val id: Uuid, val effort: String? = null) : OcrRecovery
}

class OcrFailureException(val originalMessages: List<UIMessage>, val modelId: Uuid?, reason: String) :
    IllegalStateException("图片识字未完成：$reason")

internal fun cliOcrKey(bytes: ByteArray, modelId: Uuid, effort: String?, prompt: String, source: ProviderSetting.AntigravityCli): String {
    val digest = MessageDigest.getInstance("SHA-256")
    val image = digest.digest(bytes).toHexString()
    val identity = Json.encodeToString(listOf(image, modelId.toString(), effort, prompt, source.hostId, source.generation, source.sourceRevision))
    return "cli-ocr:" + digest.digest(identity.encodeToByteArray()).toHexString()
}

internal suspend fun checkedOcr(
    original: List<UIMessage>, modelId: Uuid?, recognize: suspend () -> String,
): String {
    val text = try {
        recognize()
    } catch (cancel: CancellationException) {
        throw cancel
    } catch (e: Exception) {
        throw OcrFailureException(original, modelId, e.message?.takeIf { it.isNotBlank() } ?: "请检查图片和识图模型，或改用离线识字")
    }
    currentCoroutineContext().ensureActive()
    if (text.isBlank()) throw OcrFailureException(original, modelId, "识图模型未返回文字")
    return text
}

object OcrTransformer : InputMessageTransformer, KoinComponent {
    private val cache by lazy {
        val context = get<Context>()
        val json = Json { allowStructuredMapKeys = true }
        val store = SingleFileCacheStore(
            file = File(context.cacheDir, "ocr_cache.json"),
            keySerializer = String.serializer(),
            valueSerializer = String.serializer(),
            json = json
        )
        LruCache(
            capacity = 64,
            store = store,
            deleteOnEvict = true,
            preloadFromStore = true,
            expireAfterWriteMillis = 3.days.inWholeMilliseconds,
        )
    }

    fun forRequest(recovery: OcrRecovery?): InputMessageTransformer =
        if (recovery == null) this else object : InputMessageTransformer {
            override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>) =
                convert(ctx, messages, recovery)
        }

    override suspend fun transform(ctx: TransformerContext, messages: List<UIMessage>) = convert(ctx, messages, null)

    private suspend fun convert(ctx: TransformerContext, messages: List<UIMessage>, recovery: OcrRecovery?): List<UIMessage> {
        val owner = ctx.model.findProvider(ctx.settings.providers)
        val direct = if (owner is ProviderSetting.AntigravityCli) {
            owner.catalog[ctx.model.modelId]?.vision != CliVision.UNSUPPORTED
        } else Modality.IMAGE in ctx.model.inputModalities
        if (direct && recovery == null) return messages
        if (recovery == OcrRecovery.TextOnly) return messages.map { message ->
            message.copy(parts = message.parts.filterNot { it is UIMessagePart.Image })
        }
        val selection = recovery as? OcrRecovery.Model
        val settings = selection?.let { ctx.settings.copy(ocrModelId = it.id, ocrCliEffort = it.effort) } ?: ctx.settings
        val allowInline = recovery != null ||
            settings.findModelById(settings.ocrModelId)?.findProvider(settings.providers) is ProviderSetting.AntigravityCli
        fun needsOcr(part: UIMessagePart) = part is UIMessagePart.Image &&
            (part.url.startsWith("file:") || allowInline && part.url.startsWith("data:image/"))
        if (messages.none { m -> m.parts.any(::needsOcr) }) return messages
        return withContext(Dispatchers.IO) {
            try {
                ctx.processingStatus.value = "正在识别图片..."
                val pending = mutableMapOf<String, String>()
                val converted = messages.map { message ->
                    message.copy(parts = message.parts.map { part ->
                        if (part !is UIMessagePart.Image || !needsOcr(part)) part
                        else if (recovery == OcrRecovery.Offline) {
                            val text = checkedOcr(messages, null) {
                                val bytes = Base64.decode(part.encodeBase64(false, preserve = true).getOrThrow().base64)
                                val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
                                try { get<PaddleOcrRuntime>().recognize(bitmap).joinedText } finally { bitmap.recycle() }
                            }
                            UIMessagePart.Text(wrap(text))
                        } else UIMessagePart.Text(performOcr(part, settings, messages, selection != null, pending))
                    })
                }
                currentCoroutineContext().ensureActive()
                pending.forEach { (key, result) -> cache.put(key, result) }
                converted
            } finally {
                ctx.processingStatus.value = null
            }
        }
    }

    suspend fun performOcr(part: UIMessagePart.Image): String =
        performOcr(part, get<SettingsStore>().settingsFlow.value, listOf(UIMessage(role = MessageRole.USER, parts = listOf(part))), false)

    private suspend fun performOcr(
        part: UIMessagePart.Image, settings: Settings, messages: List<UIMessage>, explicit: Boolean,
        pending: MutableMap<String, String>? = null,
    ): String {
        val model = settings.findModelById(settings.ocrModelId)
        val source = model?.findProvider(settings.providers)
        if (model == null || source == null) {
            if (explicit) throw OcrFailureException(messages, settings.ocrModelId, "所选模型不可用")
            return "[Image]"
        }
        val cli = source as? ProviderSetting.AntigravityCli
        val image = if (cli != null) {
            checkedOcr(messages, model.id) { part.encodeBase64(withPrefix = true, preserve = true).getOrThrow().base64 }
        } else part.url
        val key = if (cli == null) part.url else try {
            cliOcrKey(Base64.decode(image.substringAfter("base64,")), model.id, settings.ocrCliEffort, settings.ocrPrompt, cli)
        } catch (_: Exception) {
            throw OcrFailureException(messages, model.id, "无法读取图片")
        }
        pending?.get(key)?.let { return it }
        if (!explicit) cache.get(key)?.let { return it }
        suspend fun request(): String {
            val provider = getKoin().getOrNull<UsageRecorder>()
                .wrapOrSelf(get<ProviderManager>().getProviderByType(source), UsageTag(UsageSource.OCR))
            return provider.generateText(
                providerSetting = source,
                messages = listOf(UIMessage.system(settings.ocrPrompt),
                    UIMessage(role = MessageRole.USER, parts = listOf(UIMessagePart.Image(image)))),
                params = TextGenerationParams(
                    model = model, customHeaders = model.customHeaders, customBody = model.customBodies,
                    cliEffort = settings.ocrCliEffort,
                ),
            ).message.toText()
        }
        val content = if (cli != null || explicit) checkedOcr(messages, model.id) { request() }
        else try {
            request().ifBlank { "[ERROR, OCR failed]" }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (error: Exception) {
            return "[ERROR, OCR failed: $error]"
        }
        currentCoroutineContext().ensureActive()
        val result = wrap(content)
        if (cli != null && pending != null) pending[key] = result
        else if (!explicit || cli != null) cache.put(key, result)
        return result
    }

    private fun wrap(content: String) = """
        <image_file_ocr>
           $content
        </image_file_ocr>
        * The image_file_ocr tag contains a description of an image that the user uploaded to you, not the user's prompt.
    """.trimIndent()
}
