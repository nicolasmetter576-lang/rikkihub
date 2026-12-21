package me.rerere.rikkihub.ui.pages.mediacreation

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import coil3.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Play
import me.rerere.mediagen.model.ImageRole
import me.rerere.mediagen.model.MediaKind
import me.rerere.mediagen.provider.MediaGenerationProviderSetting
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.files.MediaCreationFiles
import me.rerere.rikkihub.data.model.MediaCreationParams
import me.rerere.rikkihub.data.model.MediaCreationStatus
import me.rerere.rikkihub.utils.getActivity
import me.rerere.rikkihub.ui.components.ui.AlertDialog
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import me.rerere.rikkihub.ui.components.ui.OutlinedTextField
import androidx.compose.foundation.layout.fillMaxWidth
import java.io.File

internal val ImageRole.label: String
    @Composable get() = when (this) {
        ImageRole.FIRST_FRAME -> stringResource(R.string.media_creation_role_first_frame)
        ImageRole.LAST_FRAME -> stringResource(R.string.media_creation_role_last_frame)
        ImageRole.REFERENCE -> stringResource(R.string.media_creation_role_reference)
        ImageRole.MASK -> stringResource(R.string.media_image26_mask)
        ImageRole.MARKUP -> stringResource(R.string.media_image26_markup)
    }

internal val MediaCreationStatus.label: String
    @Composable get() = when (this) {
        MediaCreationStatus.PREPARING -> stringResource(R.string.media_creation_status_preparing)
        MediaCreationStatus.QUEUED -> stringResource(R.string.media_creation_status_queued)
        MediaCreationStatus.RUNNING -> stringResource(R.string.media_creation_status_running)
        MediaCreationStatus.DOWNLOADING -> stringResource(R.string.media_creation_status_downloading)
        MediaCreationStatus.SUCCEEDED -> stringResource(R.string.media_creation_status_succeeded)
        MediaCreationStatus.FAILED -> stringResource(R.string.media_creation_status_failed)
        MediaCreationStatus.CANCELLED -> stringResource(R.string.media_creation_status_cancelled)
    }

/** 时长的特殊取值：交给模型决定（智能时长）。 */
internal const val AUTO_DURATION = -1

internal fun MediaCreationParams.image26Error(): Int? {
    if (count != null && count !in 1..10) return R.string.media_image26_count_error
    if (image26?.compression?.let { it !in 0..100 } == true ||
        image26?.frames?.let { it !in 2..16 } == true ||
        image26?.frameDurationMs?.let { it !in 20..2000 } == true
    ) return R.string.media_image26_range_error

    val size = resolution ?: return null
    if (size.equals("auto", ignoreCase = true)) return null
    val width = size.substringBefore('x').toIntOrNull()
    val height = size.substringAfter('x', "").toIntOrNull()
    if (width == null || height == null || width <= 0 || height <= 0 || width % 16 != 0 || height % 16 != 0) {
        return R.string.media_image26_multiple_error
    }
    // GIF 按所有帧的总像素计，具体预算由模型决定。
    if (image26?.format == "gif") return null
    if (width > 3840 || height > 3840 || width > height * 3 || height > width * 3 ||
        width * height !in 655360..8294400
    ) return R.string.media_image26_size_error
    return null
}

@Composable
internal fun image26Labels() = mapOf(
    "none" to stringResource(R.string.reasoning_off),
    "minimal" to stringResource(R.string.media_image26_minimal),
    "low" to stringResource(R.string.media_image26_low),
    "medium" to stringResource(R.string.media_image26_medium),
    "high" to stringResource(R.string.media_image26_high),
    "xhigh" to stringResource(R.string.media_image26_xhigh),
    "max" to stringResource(R.string.media_image26_max),
    "opaque" to stringResource(R.string.media_image26_opaque),
    "transparent" to stringResource(R.string.media_image26_transparent),
)

/** 用户改过的参数，按「比例 · 分辨率 · 时长 · 数量」的顺序列出；都没改时为空。 */
@Composable
internal fun MediaCreationParams.summary(kind: MediaKind): List<String> = listOfNotNull(
    aspectRatio,
    resolution,
    durationSeconds?.let {
        if (it == AUTO_DURATION) {
            stringResource(R.string.media_creation_page_summary_auto_duration)
        } else {
            stringResource(R.string.media_creation_page_summary_seconds, it)
        }
    },
    count?.let {
        if (kind == MediaKind.VIDEO) {
            stringResource(R.string.media_creation_page_summary_video_count, it)
        } else {
            stringResource(R.string.media_creation_page_summary_image_count, it)
        }
    },
    generateAudio?.let {
        stringResource(
            if (it) R.string.media_creation_page_summary_audio_on else R.string.media_creation_page_summary_audio_off
        )
    },
    watermark?.let {
        stringResource(
            if (it) {
                R.string.media_creation_page_summary_watermark_on
            } else {
                R.string.media_creation_page_summary_watermark_off
            }
        )
    },
    promptEnhancement?.let {
        stringResource(
            if (it) {
                R.string.media_creation_page_param_prompt_enhancement
            } else {
                R.string.media_creation_page_summary_prompt_enhancement_off
            }
        )
    },
    seed?.let { stringResource(R.string.media_creation_page_summary_seed, it) },
) + if (image26 == null) emptyList() else {
    val labels = image26Labels()
    listOfNotNull(
        image26.quality?.let { "${stringResource(R.string.media_image26_quality)} ${labels[it]}" },
        image26.complexity?.let { "${stringResource(R.string.media_image26_complexity)} ${labels[it]}" },
        image26.format?.uppercase(),
        image26.svgModel,
        image26.svgEffort?.let { "${stringResource(R.string.media_image26_effort)} ${labels[it]}" },
        image26.partialImages?.let { "${stringResource(R.string.media_image26_preview)} $it" },
        image26.compression?.let { "$it%" },
        image26.background?.let { labels[it] },
        image26.frames?.let { stringResource(R.string.media_image26_frames_summary, it) },
        image26.frameDurationMs?.let { "$it ms" },
        image26.moderation?.let { "${stringResource(R.string.media_image26_moderation)} ${labels[it]}" },
    )
}

/**
 * 各厂商常用的参数取值，只是输入时的快捷选项：模型之间的差异很大，实际能用哪些值以接口为准，
 * 列表里没有的可以手动输入。
 */
internal data class MediaCreationPresets(
    val resolutions: List<String> = emptyList(),
    val aspectRatios: List<String> = emptyList(),
    val durations: List<Int> = emptyList(),
    val counts: List<Int> = emptyList(),
) {
    /** 接口必填的参数没有设置时使用的值：各自的第一个快捷选项。 */
    val defaults: MediaCreationParams
        get() = MediaCreationParams(
            count = counts.firstOrNull(),
            resolution = resolutions.firstOrNull(),
            aspectRatio = aspectRatios.firstOrNull(),
            durationSeconds = durations.firstOrNull(),
        )
}

internal fun MediaGenerationProviderSetting.presets(kind: MediaKind): MediaCreationPresets = when (this) {
    is MediaGenerationProviderSetting.OpenAI -> MediaCreationPresets(
        resolutions = listOf("1024x1024", "1536x1024", "1024x1536"),
        counts = IMAGE_COUNTS,
    )

    is MediaGenerationProviderSetting.Volcengine -> when (kind) {
        // 各代 Seedream 的档位不同：5.0 pro / flash 是 1K、1.5K、2K，5.0 lite 是 2K、3K、4K，4.5 是 2K、4K
        MediaKind.IMAGE -> MediaCreationPresets(resolutions = listOf("1K", "1.5K", "2K", "3K", "4K"))
        // 智能时长是 Seedance 2.0 起才有的
        MediaKind.VIDEO -> MediaCreationPresets(
            resolutions = listOf("480p", "720p", "1080p"),
            aspectRatios = VIDEO_ASPECT_RATIOS + "adaptive",
            durations = VIDEO_DURATIONS + AUTO_DURATION,
        )
    }

    is MediaGenerationProviderSetting.Aliyun -> when (kind) {
        // 千问 3.0 的 size 只接受像素尺寸，万相 2.7 另外还接受 1K、2K 档位
        MediaKind.IMAGE -> MediaCreationPresets(
            resolutions = listOf("1024x1024", "1536x1024", "1024x1536", "2048x2048"),
            counts = IMAGE_COUNTS,
        )
        MediaKind.VIDEO -> MediaCreationPresets(
            resolutions = listOf("480P", "720P", "1080P"),
            aspectRatios = VIDEO_ASPECT_RATIOS,
            durations = VIDEO_DURATIONS + AUTO_DURATION,
        )
    }

    // 分辨率、比例、时长是必填的，排在最前面的作为默认值；768P 是 H3 和 H3-Max 都支持的档位
    is MediaGenerationProviderSetting.MiniMax -> MediaCreationPresets(
        resolutions = listOf("768P", "2K", "480P"),
        aspectRatios = VIDEO_ASPECT_RATIOS + "adaptive",
        durations = VIDEO_DURATIONS,
    )

    // 背后是各家的模型，取值取的是多数模型都接受的那些
    is MediaGenerationProviderSetting.OpenRouter -> when (kind) {
        MediaKind.IMAGE -> MediaCreationPresets(
            resolutions = listOf("1K", "2K", "4K"),
            aspectRatios = listOf("1:1", "3:2", "2:3", "4:3", "3:4", "16:9", "9:16"),
            counts = IMAGE_COUNTS,
        )

        MediaKind.VIDEO -> MediaCreationPresets(
            resolutions = listOf("480p", "720p", "1080p", "4K"),
            aspectRatios = VIDEO_ASPECT_RATIOS,
            durations = listOf(4, 5, 6, 8, 10),
        )
    }
}

private val IMAGE_COUNTS = listOf(1, 2, 3, 4)
private val VIDEO_ASPECT_RATIOS = listOf("16:9", "9:16", "1:1", "4:3", "3:4", "21:9")
private val VIDEO_DURATIONS = listOf(5, 10)

/**
 * 素材或产出的缩略图。视频显示 [poster]，没有封面文件时从视频里取第一帧。
 */
@Composable
internal fun MediaThumbnail(
    file: File,
    isVideo: Boolean,
    modifier: Modifier = Modifier,
    poster: File? = null,
    playIconSize: Dp = 20.dp,
    contentScale: ContentScale = ContentScale.Crop,
    placeholder: Painter? = null,
    onLoaded: (() -> Unit)? = null,
) {
    val context = LocalContext.current
    Box(
        modifier = if (contentScale == ContentScale.Fit) modifier else modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        val modelFile = if (!isVideo || poster != null) {
            poster ?: file
        } else {
            val thumbnailFile by produceState<File?>(
                initialValue = null,
                key1 = file.absolutePath,
                key2 = file.lastModified(),
            ) {
                value = withContext(Dispatchers.IO) {
                    MediaCreationFiles.cachedVideoThumbnail(context.cacheDir, file)
                }
            }
            thumbnailFile
        }
        if (modelFile != null) {
            AsyncImage(
                model = modelFile,
                placeholder = placeholder,
                onSuccess = { onLoaded?.invoke() },
                contentDescription = null,
                contentScale = contentScale,
                modifier = Modifier.fillMaxSize(),
            )
        }
        if (isVideo) {
            Icon(
                imageVector = HugeIcons.Play,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier
                    .size(playIconSize + 12.dp)
                    .background(Color.Black.copy(alpha = 0.45f), CircleShape)
                    .padding(6.dp),
            )
        }
    }
}

/**
 * 把生成的图片或视频存进系统相册。
 */
internal suspend fun saveMediaToGallery(context: Context, file: File, mimeType: String) = withContext(Dispatchers.IO) {
    check(file.isFile) { context.getString(R.string.media_creation_page_file_missing) }
    val isVideo = mimeType.startsWith("video/")
    val name = "RikkiHub_${System.currentTimeMillis()}.${file.extension}"
    val directory = if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, directory)
        }
        val collection = if (isVideo) {
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        } else {
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        }
        val uri = resolver.insert(collection, values)
            ?: error(context.getString(R.string.media_creation_page_gallery_write_failed))
        try {
            val output = resolver.openOutputStream(uri)
                ?: error(context.getString(R.string.media_creation_page_gallery_write_failed))
            output.use { target -> file.inputStream().use { it.copyTo(target) } }
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            throw e
        }
    } else {
        // Android 9 及以下直接写公共目录，需要存储权限
        val permission = Manifest.permission.WRITE_EXTERNAL_STORAGE
        if (ContextCompat.checkSelfPermission(context, permission) != PackageManager.PERMISSION_GRANTED) {
            context.getActivity()?.let { ActivityCompat.requestPermissions(it, arrayOf(permission), 1) }
            error(context.getString(R.string.media_creation_page_storage_permission_required))
        }
        // 批量保存时同一毫秒里会有好几个文件，重名的另取一个名字，不能互相覆盖（Android 10 起由 MediaStore 处理）
        val dir = Environment.getExternalStoragePublicDirectory(directory)
        val target = generateSequence(0) { it + 1 }
            .map { if (it == 0) File(dir, name) else File(dir, "${name.substringBeforeLast('.')}_$it.${file.extension}") }
            .first { !it.exists() }
        file.copyTo(target)
        MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(mimeType), null)
    }
}

internal fun shareMedia(context: Context, file: File, mimeType: String) {
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = mimeType
        putExtra(Intent.EXTRA_STREAM, uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    context.startActivity(Intent.createChooser(intent, null))
}

@Composable
internal fun RenameSessionDialog(
    initialTitle: String,
    onConfirm: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var title by remember { mutableStateOf(initialTitle) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.media_creation_page_rename_session)) },
        text = {
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(title) }) {
                Text(stringResource(R.string.confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.cancel))
            }
        },
    )
}
