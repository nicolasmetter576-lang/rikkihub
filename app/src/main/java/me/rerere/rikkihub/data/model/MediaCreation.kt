package me.rerere.rikkihub.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import me.rerere.mediagen.model.ImageRole
import me.rerere.mediagen.model.MediaGenerationInput
import me.rerere.mediagen.model.MediaGenerationRequest
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationCapabilities
import me.rerere.mediagen.provider.MediaGenerationParameter
import java.time.Instant
import kotlin.uuid.Uuid

/**
 * 媒体创作的一个会话：一条生成记录的时间线，加上输入区的草稿。
 */
data class MediaCreationSession(
    val id: Uuid = Uuid.random(),
    val title: String = "",
    val draft: MediaCreationDraft = MediaCreationDraft(),
    val createAt: Instant = Instant.now(),
    val updateAt: Instant = Instant.now(),
    /** 时间线上的项数，同一项的多个版本只算一次。 */
    val nodeCount: Int = 0,
    val activeCount: Int = 0,
    /** 时间线上最新一项成功的生成的第一个产出，会话列表拿它当封面；还没有产出时为 null。 */
    val cover: MediaCreationOutput? = null,
)

/**
 * 输入区的内容。[modelId] 是 MediaGenerationModel.id，模型被删除后草稿里的选择自然失效。
 *
 * [assets] 是用户放进来的全部素材，不随模型增减；当前模型实际用得上哪些由 [adaptTo] 算出来。
 *
 * [editingNodeId] 非空表示输入区的内容是从时间线上那一项填回来修改的，生成的结果会成为它的新版本。
 */
@Serializable
data class MediaCreationDraft(
    val modelId: Uuid? = null,
    val prompt: String = "",
    val assets: List<MediaCreationAsset> = emptyList(),
    val params: MediaCreationParams = MediaCreationParams(),
    /** 换到别的模型时，离开的那个模型当时的参数。全部是默认值的不存，当前模型的只在 [params] 里。 */
    val paramsByModel: Map<Uuid, MediaCreationParams> = emptyMap(),
    val editingNodeId: Uuid? = null,
    /** 同一素材可供多个版本使用，删除时仍按填回草稿的那条记录处理。 */
    val inputRecordId: Uuid? = null,
) {
    val isEmpty: Boolean
        get() = prompt.isEmpty() && assets.isEmpty() && editingNodeId == null &&
            inputRecordId == null && params == MediaCreationParams() && paramsByModel.isEmpty()
}

@Serializable
enum class MediaCreationAssetType {
    IMAGE,
    VIDEO,
}

/**
 * 一份输入素材。[path] 相对于应用的 filesDir；[role] 只对图片有意义。
 */
@Serializable
data class MediaCreationAsset(
    val path: String,
    val type: MediaCreationAssetType = MediaCreationAssetType.IMAGE,
    val role: ImageRole = ImageRole.REFERENCE,
    val sourcePath: String? = null,
    val isolateMask: Boolean = false,
    /** 这张原图已经随上一次生成发出去了，只为还没发出去的编辑图层留着。 */
    val keptForLayer: Boolean = false,
)

/**
 * 用户选择的公共参数，null 表示交给接口的默认值。
 */
@Serializable
data class MediaCreationParams(
    val count: Int? = null,
    val resolution: String? = null,
    val aspectRatio: String? = null,
    val durationSeconds: Int? = null,
    val generateAudio: Boolean? = null,
    val watermark: Boolean? = null,
    val seed: Long? = null,
    val promptEnhancement: Boolean? = null,
    val image26: Image26? = null,
) {
    @Serializable
    data class Image26(
        val quality: String? = null,
        val complexity: String? = null,
        val background: String? = null,
        val moderation: String? = null,
        @SerialName("output_format") val format: String? = null,
        @SerialName("output_compression") val compression: Int? = null,
        @SerialName("frame_count") val frames: Int? = null,
        @SerialName("frame_duration_ms") val frameDurationMs: Int? = null,
        val partialImages: Int? = null,
        val svgModel: String? = null,
        val svgEffort: String? = null,
    ) {
        fun withFormat(value: String?) = copy(
            format = value,
            compression = compression.takeIf { value == "jpeg" || value == "webp" },
            frames = frames.takeIf { value == "gif" },
            frameDurationMs = frameDurationMs.takeIf { value == "gif" },
            svgModel = svgModel.takeIf { value == "svg" },
            svgEffort = svgEffort.takeIf { value == "svg" },
            partialImages = partialImages.takeUnless { value == "gif" || value == "svg" },
            background = background.takeUnless {
                it == "transparent" && value != null && value != "png" && value != "webp"
            },
        )

        fun parameters(): JsonObject = buildJsonObject {
            quality?.let { put("quality", it) }
            complexity?.let { put("complexity", it) }
            background?.let { put("background", it) }
            moderation?.let { put("moderation", it) }
            format?.let { put("output_format", it) }
            when (format) {
                "jpeg", "webp" -> compression?.let { put("output_compression", it) }
                "gif" -> {
                    frames?.let { put("frame_count", it) }
                    frameDurationMs?.let { put("frame_duration_ms", it) }
                }
                "svg" -> if (!svgModel.isNullOrBlank()) {
                    putJsonObject("svg") {
                        put("model", svgModel)
                        svgEffort?.let { putJsonObject("reasoning") { put("effort", it) } }
                    }
                }
            }
            partialImages?.let {
                put("stream", true)
                put("partial_images", it)
            }
        }
    }
}

/**
 * 一项已经落盘的产出，路径都相对于应用的 filesDir。
 */
@Serializable
data class MediaCreationOutput(
    val path: String,
    val mimeType: String,
    val width: Int? = null,
    val height: Int? = null,
    val durationSeconds: Double? = null,
    /** 视频的封面图。 */
    val posterPath: String? = null,
    /** 接口随视频返回的尾帧图。 */
    val lastFramePath: String? = null,
    /** 整次请求的用量，只在首个产出上保存一次。 */
    val requestTokens: Long? = null,
    /** 局部编辑的未合成返回图。合成失败时与 path 相同。 */
    val patchPath: String? = null,
    val selectionCleared: Boolean = false,
) {
    val isVideo: Boolean
        get() = mimeType.startsWith("video/")
}

enum class MediaCreationStatus {
    /** 正在上传素材，还没有提交给接口。 */
    PREPARING,
    QUEUED,
    RUNNING,

    /** 接口已经给出结果，正在下载到本地。 */
    DOWNLOADING,
    SUCCEEDED,
    FAILED,
    CANCELLED;

    val isActive: Boolean
        get() = this in ACTIVE

    companion object {
        val ACTIVE = setOf(PREPARING, QUEUED, RUNNING, DOWNLOADING)
    }
}

/**
 * 一次生成。
 *
 * [nodeId] 是它在时间线上所属的那一项：再来一次、修改后重新生成的记录沿用原来的 [nodeId]，成为同一项的新版本。
 *
 * [taskId] 只在服务端还有任务可以查询时非空：同步接口没有任务，任务在服务端失败后也会清空。
 * 因此被中断的记录（应用被杀、取消等待、轮询或下载出错）只要还带着 [taskId]，就可以接着查询而不必重新提交。
 */
data class MediaCreationRecord(
    val id: Uuid = Uuid.random(),
    val sessionId: Uuid,
    val nodeId: Uuid = Uuid.random(),
    val providerId: Uuid,
    val providerName: String,
    /** 下发给接口的模型名。 */
    val modelId: String,
    val kind: MediaKind,
    val prompt: String,
    val params: MediaCreationParams = MediaCreationParams(),
    val inputs: List<MediaCreationAsset> = emptyList(),
    val status: MediaCreationStatus = MediaCreationStatus.PREPARING,
    val taskId: String? = null,
    val error: String? = null,
    val outputs: List<MediaCreationOutput> = emptyList(),
    val createAt: Instant = Instant.now(),
    val updateAt: Instant = Instant.now(),
)

/**
 * 时间线上的一项：同一个位置上的若干个版本，界面只显示选中的那一个 [record]。
 */
data class MediaCreationNode(
    val record: MediaCreationRecord,
    /** [record] 是第几个版本，从 0 开始。 */
    val versionIndex: Int = 0,
    val versionCount: Int = 1,
) {
    val id: Uuid
        get() = record.nodeId
}

/**
 * 只保留 [capabilities] 声明支持的参数：切换模型后，上一个模型留下的选项不应该被带进请求。
 */
fun MediaCreationParams.supportedBy(capabilities: MediaGenerationCapabilities): MediaCreationParams {
    fun <T> T?.takeIfSupported(parameter: MediaGenerationParameter): T? =
        takeIf { parameter in capabilities.parameters }
    return MediaCreationParams(
        image26 = image26.takeIf { capabilities.supportsImage26 },
        count = count.takeIfSupported(MediaGenerationParameter.COUNT),
        resolution = resolution?.takeIf(String::isNotBlank).takeIfSupported(MediaGenerationParameter.RESOLUTION),
        aspectRatio = aspectRatio?.takeIf(String::isNotBlank).takeIfSupported(MediaGenerationParameter.ASPECT_RATIO),
        durationSeconds = durationSeconds.takeIfSupported(MediaGenerationParameter.DURATION),
        generateAudio = generateAudio.takeIfSupported(MediaGenerationParameter.GENERATE_AUDIO),
        watermark = watermark.takeIfSupported(MediaGenerationParameter.WATERMARK),
        seed = seed.takeIfSupported(MediaGenerationParameter.SEED),
        promptEnhancement = promptEnhancement.takeIfSupported(MediaGenerationParameter.PROMPT_ENHANCEMENT),
    )
}

/**
 * 接口必填、但还没有设置的参数用 [defaults] 里的值补上，其余保持原样。
 */
fun MediaCreationParams.withRequired(
    capabilities: MediaGenerationCapabilities,
    defaults: MediaCreationParams,
): MediaCreationParams {
    fun <T> T?.orRequired(parameter: MediaGenerationParameter, default: T?): T? =
        this ?: default.takeIf { parameter in capabilities.requiredParameters }
    return copy(
        image26 = image26.takeIf { capabilities.supportsImage26 },
        count = count.orRequired(MediaGenerationParameter.COUNT, defaults.count),
        resolution = resolution?.takeIf(String::isNotBlank)
            .orRequired(MediaGenerationParameter.RESOLUTION, defaults.resolution),
        aspectRatio = aspectRatio?.takeIf(String::isNotBlank)
            .orRequired(MediaGenerationParameter.ASPECT_RATIO, defaults.aspectRatio),
        durationSeconds = durationSeconds.orRequired(MediaGenerationParameter.DURATION, defaults.durationSeconds),
        generateAudio = generateAudio.orRequired(MediaGenerationParameter.GENERATE_AUDIO, defaults.generateAudio),
        watermark = watermark.orRequired(MediaGenerationParameter.WATERMARK, defaults.watermark),
        seed = seed.orRequired(MediaGenerationParameter.SEED, defaults.seed),
        promptEnhancement = promptEnhancement
            .orRequired(MediaGenerationParameter.PROMPT_ENHANCEMENT, defaults.promptEnhancement),
    )
}

/** 只能放一份的位置：首帧、尾帧和编辑图层，蒙版和标注共用一个。参考图和视频没有这个限制，为 null。 */
internal val MediaCreationAsset.slot: ImageRole?
    get() = when {
        type == MediaCreationAssetType.VIDEO || role == ImageRole.REFERENCE -> null
        role.isEditLayer -> ImageRole.MASK
        else -> role
    }

/**
 * 每份素材在 [capabilities] 下以什么形态发送，与原列表逐项对应，null 表示这一次不参与。
 *
 * 首尾帧可以退回参考图，独立的编辑图层不能当作参考图。同一个位置只用最后放进去的一份；参考图和视频按顺序取前
 * [MAX_REFERENCES] 份，退回参考图的首尾帧也算在内。为编辑图层留着的原图跟着图层一起停用，不会重复发送。
 */
fun List<MediaCreationAsset>.adaptTo(capabilities: MediaGenerationCapabilities): List<MediaCreationAsset?> {
    val pausedSources = mapNotNullTo(HashSet()) { layer ->
        layer.sourcePath.takeIf { layer.role.isEditLayer && layer.role !in capabilities.imageRoles }
    }
    val converted = map { asset ->
        when {
            asset.keptForLayer && asset.path in pausedSources -> null
            asset.type == MediaCreationAssetType.VIDEO -> asset.takeIf { capabilities.videoInput }
            capabilities.imageRoles.isEmpty() -> null
            asset.role in capabilities.imageRoles -> asset
            asset.role.isEditLayer -> null
            else -> asset.copy(role = ImageRole.REFERENCE)
        }?.copy(keptForLayer = false)
    }
    var references = 0
    return converted.mapIndexed { index, asset ->
        val slot = asset?.slot
        when {
            asset == null -> null
            slot != null -> asset.takeIf { converted.indexOfLast { it?.slot == slot } == index }
            else -> asset.takeIf { references++ < MAX_REFERENCES }
        }
    }
}

/** 在 [capabilities] 下实际会发送的素材。 */
fun List<MediaCreationAsset>.supportedBy(capabilities: MediaGenerationCapabilities): List<MediaCreationAsset> =
    adaptTo(capabilities).filterNotNull()

/** 换成 [assets]，首帧、尾帧、编辑图层各留最后放进去的一份，并清理不再被编辑图层引用的暂留标记。不看模型，用不上的也留着。 */
fun MediaCreationDraft.withAssets(assets: List<MediaCreationAsset>): MediaCreationDraft {
    // 用户又主动放进来的图照常发送，不再算作只为图层留着的原图
    val added = assets.filterNot { it.keptForLayer }.mapTo(HashSet()) { it.path }
    val kept = assets.distinct().filterNot { it.keptForLayer && it.path in added }
    val slotted = kept.filterIndexed { index, asset ->
        asset.slot == null || kept.indexOfLast { it.slot == asset.slot } == index
    }
    val layerSources = slotted.mapNotNullTo(HashSet()) { layer ->
        layer.sourcePath.takeIf { layer.role.isEditLayer }
    }
    return copy(
        assets = slotted.map { asset ->
            if (asset.keptForLayer && asset.path !in layerSources) asset.copy(keptForLayer = false) else asset
        }
    )
}

/**
 * 换成 [modelId] 指向的模型，素材不动。[previousCapabilities] 是原来那个模型的能力，模型已经不在时为 null。
 *
 * [sameShape] 表示厂商和类型都没变，参数的取值通用，直接带过去；否则恢复这个模型上次的参数，没有就用默认。
 */
fun MediaCreationDraft.withModel(
    modelId: Uuid,
    capabilities: MediaGenerationCapabilities,
    previousCapabilities: MediaGenerationCapabilities?,
    sameShape: Boolean,
): MediaCreationDraft {
    val left = this.modelId
    val saved = when {
        left == null -> paramsByModel
        params == MediaCreationParams() -> paramsByModel - left
        else -> paramsByModel + (left to params)
    }
    val remembered = saved[modelId]
    // 从不支持 2.6 的模型换回来，专用参数才是换模型时丢的；两个 2.6 模型之间为空说明用户自己清掉了
    val lostImage26 = previousCapabilities?.supportsImage26 != true && params.image26 == null
    val next = when {
        !sameShape -> remembered ?: MediaCreationParams()
        lostImage26 -> params.copy(image26 = remembered?.image26)
        else -> params
    }
    return copy(modelId = modelId, params = next.supportedBy(capabilities), paramsByModel = saved - modelId)
}

/**
 * 在 [capabilities] 下提交成功之后的草稿：发出去的清掉，没参与的留下。
 * 编辑图层没发出去时，它的原图也留下，但不再单独发送。
 */
fun MediaCreationDraft.afterSubmit(capabilities: MediaGenerationCapabilities): MediaCreationDraft {
    val adapted = assets.adaptTo(capabilities)
    val layerSources = assets.filterIndexed { index, asset -> adapted[index] == null && asset.role.isEditLayer }
        .mapNotNullTo(HashSet()) { it.sourcePath }
    return copy(
        prompt = "",
        editingNodeId = null,
        inputRecordId = null,
        assets = assets.mapIndexedNotNull { index, asset ->
            when {
                adapted[index] == null -> asset
                asset.path in layerSources -> asset.copy(keptForLayer = true)
                else -> null
            }
        }.distinct(),
    )
}

/**
 * 素材里同时有首帧 / 尾帧和参考素材，而 [capabilities] 不允许两者出现在同一个请求里。
 */
fun List<MediaCreationAsset>.mixesFramesWithReferences(capabilities: MediaGenerationCapabilities): Boolean {
    if (!capabilities.framesExcludeReferences) return false
    val (references, frames) = partition { it.type == MediaCreationAssetType.VIDEO || it.role == ImageRole.REFERENCE }
    return references.isNotEmpty() && frames.isNotEmpty()
}

/**
 * 草稿在 [capabilities] 下是否可以提交，只看实际会发送的素材。
 */
fun MediaCreationDraft.canSubmit(capabilities: MediaGenerationCapabilities): Boolean {
    val active = assets.supportedBy(capabilities)
    return (prompt.isNotBlank() || (!capabilities.requiresPrompt && active.isNotEmpty())) &&
        !active.mixesFramesWithReferences(capabilities)
}

/**
 * 组装下发给适配器的请求。[inputUrls] 与 [assets] 一一对应，是适配器可以直接使用的地址
 * （公网地址或本地文件路径）。
 */
fun buildMediaGenerationRequest(
    prompt: String,
    params: MediaCreationParams,
    assets: List<MediaCreationAsset>,
    inputUrls: List<String>,
    capabilities: MediaGenerationCapabilities,
    onPartialImage: ((ByteArray) -> Unit)? = null,
): MediaGenerationRequest {
    require(assets.size == inputUrls.size) { "assets and inputUrls must have the same size" }
    val supported = params.supportedBy(capabilities)
    return MediaGenerationRequest(
        prompt = prompt.takeIf(String::isNotBlank),
        inputs = assets.zip(inputUrls) { asset, url ->
            when (asset.type) {
                MediaCreationAssetType.IMAGE -> MediaGenerationInput.Image(url = url, role = asset.role)
                MediaCreationAssetType.VIDEO -> MediaGenerationInput.Video(url = url)
            }
        },
        extraParameters = supported.image26?.parameters() ?: JsonObject(emptyMap()),
        onPartialImage = onPartialImage,
        count = supported.count,
        resolution = supported.resolution,
        aspectRatio = supported.aspectRatio,
        durationSeconds = supported.durationSeconds,
        generateAudio = supported.generateAudio,
        watermark = supported.watermark,
        seed = supported.seed,
        promptEnhancement = supported.promptEnhancement,
    )
}

/** 会话还没有标题时，用第一条提示词的开头命名。 */
fun deriveMediaCreationTitle(prompt: String): String =
    prompt.lineSequence().map(String::trim).firstOrNull(String::isNotEmpty).orEmpty().take(TITLE_MAX_LENGTH)

private const val TITLE_MAX_LENGTH = 24
private const val MAX_REFERENCES = 16
