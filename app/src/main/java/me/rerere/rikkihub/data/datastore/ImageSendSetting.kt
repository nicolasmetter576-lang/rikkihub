package me.rerere.rikkihub.data.datastore

import androidx.core.net.toUri
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import me.rerere.ai.ui.UIMessagePart
import me.rerere.ai.util.ImageCompression
import me.rerere.ai.util.ImageFacts
import me.rerere.ai.util.ImageSend
import me.rerere.ai.util.ImageSendFormat
import me.rerere.ai.util.imageFacts
import java.io.File

/** 发图设置。提示线三项各自为 0 时不检查，任一项超过就算超限。 */
@Serializable
data class ImageSendSetting(
    val maxMegabytes: Int = 5,
    val maxMegapixels: Int = 16,
    val maxEdge: Int = 8000,
    val overLimit: ImageOverLimit = ImageOverLimit.ASK,
    val stripMetadata: Boolean = true,
    val plan: ImagePlan = ImagePlan.BALANCED,
    val custom: ImageCompression = ImageCompression(),
) {
    val original get() = ImageSend(stripMetadata = stripMetadata)
    val compressed get() = ImageSend(plan.compression ?: custom, stripMetadata)

    /** 超过提示线时返回图片的尺寸和体积。GIF 只能原样发送，不提示。 */
    fun overLimit(file: File): ImageFacts? {
        if (file.isGif()) return null
        val facts = file.imageFacts() ?: return null
        if (maxEdge > 0 && maxOf(facts.width, facts.height) > maxEdge ||
            maxMegapixels > 0 && facts.width.toLong() * facts.height > maxMegapixels * 1_000_000L
        ) return facts
        val maxBytes = maxMegabytes * 1024L * 1024
        if (maxBytes == 0L || facts.bytes <= maxBytes) return null
        // 动态照片附带视频，发送时会去掉，按实际发出的体积判断
        return file.imageFacts(original)?.takeIf { it.bytes > maxBytes }
    }

    /** 没有人能点选时的处理方式。 */
    fun automatic(file: File): ImageSend =
        if (overLimit == ImageOverLimit.ORIGINAL || overLimit(file) == null) original else compressed
}

@Serializable
enum class ImageOverLimit {
    @SerialName("ask")
    ASK,

    @SerialName("compress")
    COMPRESS,

    @SerialName("original")
    ORIGINAL,
}

@Serializable
enum class ImagePlan(val compression: ImageCompression?) {
    @SerialName("balanced")
    BALANCED(ImageCompression()),

    @SerialName("sharp")
    SHARP(ImageCompression(maxEdge = 4096, quality = 92)),

    @SerialName("text")
    TEXT(ImageCompression(maxEdge = 3072, format = ImageSendFormat.PNG)),

    @SerialName("saver")
    SAVER(ImageCompression(maxEdge = 1568, quality = 80, maxKilobytes = 1024)),

    @SerialName("custom")
    CUSTOM(null),
}

private fun File.isGif(): Boolean = inputStream().use { input ->
    val header = ByteArray(3)
    input.read(header) == 3 && header.decodeToString() == "GIF"
}

/** 给还没定处理方式的本地图片按设置定下来，已经选过的不动。 */
fun List<UIMessagePart>.withImageSend(setting: ImageSendSetting): List<UIMessagePart> = map { part ->
    if (part is UIMessagePart.Image) part.withImageSend(setting) else part
}

fun UIMessagePart.Image.withImageSend(setting: ImageSendSetting): UIMessagePart.Image {
    if (send != null || !url.startsWith("file://")) return this
    val file = url.toUri().path?.let(::File)?.takeIf(File::isFile) ?: return this
    return copy(send = setting.automatic(file))
}
