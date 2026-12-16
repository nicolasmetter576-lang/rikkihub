package me.rerere.rikkihub.ui.components.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.lifecycleScope
import coil3.compose.rememberAsyncImagePainter
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import com.jvziyaoyao.scale.image.pager.ImagePager
import com.jvziyaoyao.scale.zoomable.pager.rememberZoomablePagerState
import kotlinx.coroutines.launch
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.Download01
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.ui.context.LocalToaster
import org.koin.compose.koinInject
import androidx.compose.foundation.layout.RowScope
import coil3.request.ImageRequest
import coil3.size.Precision
import androidx.compose.runtime.remember

@Composable
fun ImagePreviewDialog(
    images: List<String>,
    initialPage: Int = 0,
    // 底部操作栏里额外的按钮，参数是当前页
    actions: @Composable RowScope.(page: Int) -> Unit = {},
    validateSave: (suspend () -> Boolean)? = null,
    onDismissRequest: () -> Unit,
) {
    val context = LocalContext.current
    val maxDimPx = remember(context) {
        val dm = context.resources.displayMetrics
        (maxOf(dm.widthPixels, dm.heightPixels) * 2).coerceIn(2048, 4096)
    }
    val filesManager: FilesManager = koinInject()
    val state = rememberZoomablePagerState(initialPage = initialPage) { images.size }
    val toaster = LocalToaster.current
    val lifecycleOwner = LocalLifecycleOwner.current
    Dialog(
        onDismissRequest = onDismissRequest,
        properties = DialogProperties(
            dismissOnClickOutside = false,
            usePlatformDefaultWidth = false
        )
    ) {
        Box {
            ImagePager(
                modifier = Modifier.fillMaxSize(),
                pagerState = state,
                imageLoader = { index ->
                    val imgModel = images[index]
                    val request = remember(context, imgModel, maxDimPx) {
                        ImageRequest.Builder(context)
                            .data(imgModel)
                            .size(maxDimPx, maxDimPx)
                            .precision(Precision.INEXACT)
                            .build()
                    }
                    val painter = rememberAsyncImagePainter(request)
                    return@ImagePager Pair(painter, painter.intrinsicSize)
                },
            )

            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .zIndex(1f)
                    .padding(8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                IconButton(
                    onClick = {
                        lifecycleOwner.lifecycleScope.launch {
                            runCatching {
                                val progress = toaster.showProgress(context.getString(R.string.image_preview_saving))
                                try {
                                    if (validateSave?.invoke() == false) error(context.getString(R.string.tablet_missing))
                                    val imgUrl = images[state.currentPage]
                                    filesManager.saveMessageImage(context, imgUrl)
                                } finally {
                                    progress.dismiss()
                                }
                                toaster.show(
                                    message = context.getString(R.string.image_preview_saved),
                                    type = ToastType.Success,
                                )
                            }.onFailure {
                                it.printStackTrace()
                                toaster.show(
                                    message = it.toString(),
                                    type = ToastType.Error
                                )
                            }
                        }
                    }
                ) {
                    Icon(HugeIcons.Download01, null, tint = Color.White)
                }
                actions(state.currentPage)
            }
        }
    }
}
