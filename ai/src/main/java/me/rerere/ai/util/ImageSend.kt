package me.rerere.ai.util

import android.graphics.BitmapFactory
import android.util.Log
import androidx.core.net.toUri
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.ai.provider.ProviderSetting
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import java.io.File
import kotlin.math.sqrt

private const val TAG = "ImageSend"

/** 长截图按宽度保字，长边放宽到各家接口普遍接受的上限。 */
internal const val LONG_IMAGE_EDGE = 8_000

/**
 * 一张图片发给模型时的处理方式，在添加图片时定下并随消息保存。
 * 之后改设置不影响已有消息，历史图片每轮发出的字节保持不变。
 */
@Serializable
data class ImageSend(
    /** 为空时发原图，只在格式不通用或方向未摆正时转码。 */
    val compression: ImageCompression? = null,
    val stripMetadata: Boolean = true,
)

@Serializable
data class ImageCompression(
    /** 长边上限，0 表示不缩小。 */
    val maxEdge: Int = 2560,
    val format: ImageSendFormat = ImageSendFormat.AUTO,
    val quality: Int = 88,
    /** 单张体积上限（KB），0 表示不限。先降质量，再缩尺寸。 */
    val maxKilobytes: Int = 0,
    /** 长宽比达到 2 的图只按总像素缩小，避免长截图的字被压没。 */
    val keepLongImageWidth: Boolean = true,
)

@Serializable
enum class ImageSendFormat {
    /** 有透明像素用 PNG，其余用 JPEG。 */
    @SerialName("auto")
    AUTO,

    @SerialName("jpeg")
    JPEG,

    @SerialName("png")
    PNG,

    @SerialName("webp")
    WEBP,
}

/** 按 [ImageCompression] 的规则算出缩小后的宽高，不放大。 */
fun ImageCompression.fit(width: Int, height: Int): Pair<Int, Int> {
    if (maxEdge <= 0) return width to height
    val long = maxOf(width, height)
    return if (keepLongImageWidth && long >= 2L * minOf(width, height)) {
        fitImageSize(width, height, maxOf(maxEdge, LONG_IMAGE_EDGE), maxEdge.toLong() * maxEdge)
    } else {
        fitImageSize(width, height, maxEdge, Long.MAX_VALUE)
    }
}

internal fun fitImageSize(width: Int, height: Int, maxEdge: Int, maxPixels: Long): Pair<Int, Int> {
    val scale = minOf(
        1.0,
        maxEdge.toDouble() / maxOf(width, height),
        sqrt(maxPixels.toDouble() / (width.toDouble() * height)),
    )
    if (scale >= 1.0) return width to height
    return (width * scale).toInt().coerceAtLeast(1) to (height * scale).toInt().coerceAtLeast(1)
}

/** 接口对图片的硬性限制，超出会被整条拒绝。体积按 Base64 编码前计算。 */
internal enum class ImageLimits(
    val maxEdge: Int = 65_535,
    val maxPixels: Long = Long.MAX_VALUE,
    val maxBytes: Long = Long.MAX_VALUE,
    val totalBytes: Long = 48L * 1024 * 1024,
    /** 一次请求超过这么多张图时，单边上限降到 [crowdedEdge]。 */
    val crowdedCount: Int = Int.MAX_VALUE,
    val crowdedEdge: Int = maxEdge,
) {
    // 单边 8000px、单张 Base64 10 MB；超过 20 张时单边 3000px
    CLAUDE(maxEdge = 8_000, maxBytes = 7L * 1024 * 1024, crowdedCount = 20, crowdedEdge = 3_000),

    // 单张最多 30000 个 32×32 图块，边缘不满一块也算一块，留出余量
    OPENAI(maxPixels = 30_000_000L),

    // 内联数据连同文字一共 20 MB
    GOOGLE(totalBytes = 14L * 1024 * 1024),

    OTHER,
}

private fun ProviderSetting.imageLimits(): ImageLimits? = when (this) {
    is ProviderSetting.Claude -> ImageLimits.CLAUDE
    is ProviderSetting.OpenAI, is ProviderSetting.Codex, is ProviderSetting.Siwc -> ImageLimits.OPENAI
    is ProviderSetting.Google, is ProviderSetting.Antigravity -> ImageLimits.GOOGLE
    is ProviderSetting.Devin -> ImageLimits.OTHER
    is ProviderSetting.AntigravityCli -> null
}

/** 这张图即使选了原图，发给 [provider] 时也会缩到的宽高；不受影响时返回 null。 */
fun ImageFacts.reducedFor(provider: ProviderSetting): Pair<Int, Int>? {
    val limits = provider.imageLimits() ?: return null
    return fitImageSize(width, height, limits.maxEdge, limits.maxPixels).takeIf { it != width to height }
}

/** 图片太多，总体积或张数超过 [provider] 一次请求的上限，部分图会再缩小后发送。 */
fun List<UIMessage>.shrinksCrowdedImages(provider: ProviderSetting): Boolean {
    val limits = provider.imageLimits() ?: return false
    val facts = flatMap { it.parts.images() }.mapNotNull { it.localFacts(it.send) }
    return facts.sumOf { it.bytes } > limits.totalBytes ||
        facts.size > limits.crowdedCount && facts.any { maxOf(it.width, it.height) > limits.crowdedEdge }
}

/** 请求总量超限时，较早图片改用的方案。 */
private val EARLIER_IMAGES = ImageCompression(maxEdge = 1_600, quality = 80)

/** 把超出 [limits] 的图片换成更小的处理方式。只影响这次请求，不改保存的消息和原图。 */
internal fun List<UIMessage>.fitImages(limits: ImageLimits): List<UIMessage> {
    val images = flatMap { it.parts.images() }
    if (images.isEmpty()) return this
    val edge = if (images.size > limits.crowdedCount) limits.crowdedEdge else limits.maxEdge
    val adjusted = java.util.IdentityHashMap<UIMessagePart.Image, ImageSend>()
    val sizes = LongArray(images.size)

    fun adjust(index: Int, compression: ImageCompression) {
        val image = images[index]
        val send = ImageSend(compression, image.send?.stripMetadata ?: true)
        val facts = image.localFacts(send) ?: return
        adjusted[image] = send
        sizes[index] = facts.bytes
    }

    images.forEachIndexed { index, image ->
        val facts = image.localFacts(image.send) ?: return@forEachIndexed
        sizes[index] = facts.bytes
        val (width, height) = fitImageSize(facts.width, facts.height, edge, limits.maxPixels)
        if (width == facts.width && height == facts.height && facts.bytes <= limits.maxBytes) return@forEachIndexed
        val current = image.send?.compression ?: ImageCompression(quality = 92)
        val maxKilobytes = (limits.maxBytes / 1024).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        adjust(
            index,
            current.copy(
                maxEdge = maxOf(width, height),
                keepLongImageWidth = false,
                maxKilobytes = when {
                    limits.maxBytes == Long.MAX_VALUE -> current.maxKilobytes
                    current.maxKilobytes > 0 -> minOf(current.maxKilobytes, maxKilobytes)
                    else -> maxKilobytes
                },
            ),
        )
    }

    if (sizes.sum() > limits.totalBytes) {
        // 最近一条带图的消息最可能正被讨论，先缩更早的；还不够才动它，最后一张始终保留
        val latest = last { it.parts.images().isNotEmpty() }.parts.images().size
        for (range in listOf(0 until images.size - latest, images.size - latest until images.size - 1)) {
            if (sizes.sum() <= limits.totalBytes) break
            for (index in range) if (sizes[index] > 0) adjust(index, EARLIER_IMAGES)
        }
    }

    if (adjusted.isEmpty()) return this
    Log.i(TAG, "Reduced ${adjusted.size} of ${images.size} images to fit $limits")
    return map { message ->
        if (message.parts.images().none(adjusted::containsKey)) message
        else message.copy(parts = message.parts.replaceImages(adjusted))
    }
}

private fun List<UIMessagePart>.images(): List<UIMessagePart.Image> = flatMap { part ->
    when (part) {
        is UIMessagePart.Image -> listOf(part)
        is UIMessagePart.Tool -> part.output.images()
        else -> emptyList()
    }
}

private fun List<UIMessagePart>.replaceImages(sends: Map<UIMessagePart.Image, ImageSend>): List<UIMessagePart> = map { part ->
    when (part) {
        is UIMessagePart.Image -> sends[part]?.let { part.copy(send = it, originalDetail = false) } ?: part
        is UIMessagePart.Tool -> part.copy(output = part.output.replaceImages(sends))
        else -> part
    }
}

data class ImageFacts(val width: Int, val height: Int, val bytes: Long)

private fun UIMessagePart.Image.localFacts(send: ImageSend?): ImageFacts? {
    if (!url.startsWith("file://")) return null
    // 缺失或损坏的图留给编码那一步，按各接口原有方式报告
    return runCatching {
        val file = File(checkNotNull(url.toUri().path))
        val effective = if (originalDetail) send?.copy(compression = null) else send
        // 原图直接用文件大小估算，省得每轮多读一遍
        if (effective != null && file.sendsOriginal(effective)) file.imageFacts() else file.imageFacts(effective)
    }.getOrNull()
}

/** 图片本身的宽高和体积，不解码像素。读不出时返回 null。 */
fun File.imageFacts(): ImageFacts? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(absolutePath, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    return ImageFacts(bounds.outWidth, bounds.outHeight, length())
}

/** 按 [send] 处理后实际发出的宽高和体积。GIF 总是原样发送。 */
fun File.imageFacts(send: ImageSend?): ImageFacts? {
    val sent = sendableImage(send)
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    when (sent) {
        is SendableImage.Stored -> BitmapFactory.decodeFile(sent.file.absolutePath, bounds)
        is SendableImage.Encoded -> BitmapFactory.decodeByteArray(sent.bytes, 0, sent.bytes.size, bounds)
    }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    return ImageFacts(bounds.outWidth, bounds.outHeight, sent.size)
}
