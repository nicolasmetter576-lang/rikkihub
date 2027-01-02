package me.rerere.rikkihub.ui.components.richtext

import android.app.Activity
import android.content.Context
import android.graphics.BitmapFactory
import android.util.Base64
import android.webkit.JavascriptInterface
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import me.rerere.rikkihub.ui.theme.AppIcon as Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.hugeicons.HugeIcons
import me.rerere.hugeicons.stroke.ArrowUp01
import me.rerere.hugeicons.stroke.Download01
import me.rerere.hugeicons.stroke.View
import me.rerere.rikkihub.R
import me.rerere.rikkihub.Screen
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import me.rerere.rikkihub.ui.components.webview.WEB_VIEW_ASSET_URL
import me.rerere.rikkihub.ui.components.webview.WEB_VIEW_BASE_URL
import me.rerere.rikkihub.ui.components.webview.WebView
import me.rerere.rikkihub.ui.components.webview.WebViewContentCache
import me.rerere.rikkihub.ui.components.webview.rememberWebViewState
import me.rerere.rikkihub.ui.pages.chat.LocalChatReadingPosition
import me.rerere.rikkihub.ui.pages.chat.rememberDeferWhileEnteringDrag
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.theme.LocalDarkMode
import me.rerere.rikkihub.utils.escapeHtml
import me.rerere.rikkihub.utils.exportImage
import me.rerere.rikkihub.utils.toCssHex

private const val MERMAID_PREVIEW_MAX_DIMENSION_PX = 1080
private const val MERMAID_CACHE_MAX_BYTES = 16 * 1024 * 1024

internal data class MermaidCacheKey(
    val code: String,
    val themeSignature: Int,
)

internal class MermaidCachedEntry(
    val previewBitmap: ImageBitmap,
    val hiResPngBytes: ByteArray,
    val svgWidth: Float,
    val svgHeight: Float,
) {
    val byteWeight: Int =
        (previewBitmap.width * previewBitmap.height * 4 + hiResPngBytes.size).coerceAtLeast(1)
}

internal object MermaidSnapshotCache {
    private val lock = Any()
    private var currentBytes = 0
    private val map = LinkedHashMap<MermaidCacheKey, MermaidCachedEntry>(16, 0.75f, true)

    fun get(key: MermaidCacheKey): MermaidCachedEntry? = synchronized(lock) {
        map[key]
    }

    fun put(key: MermaidCacheKey, entry: MermaidCachedEntry) {
        if (entry.byteWeight > MERMAID_CACHE_MAX_BYTES) return
        synchronized(lock) {
            val prev = map.put(key, entry)
            if (prev != null) {
                currentBytes -= prev.byteWeight
            }
            currentBytes += entry.byteWeight
            val iterator = map.entries.iterator()
            while (currentBytes > MERMAID_CACHE_MAX_BYTES && iterator.hasNext()) {
                val eldest = iterator.next()
                currentBytes -= eldest.value.byteWeight
                iterator.remove()
            }
        }
    }

    fun clear() = synchronized(lock) {
        map.clear()
        currentBytes = 0
    }
}

internal fun computeMermaidSampleSize(
    srcWidth: Int,
    srcHeight: Int,
    maxDimensionPx: Int = MERMAID_PREVIEW_MAX_DIMENSION_PX,
): Int {
    if (srcWidth <= 0 || srcHeight <= 0 || maxDimensionPx <= 0) return 1
    var sampleSize = 1
    while ((srcWidth / sampleSize) > maxDimensionPx || (srcHeight / sampleSize) > maxDimensionPx) {
        sampleSize *= 2
    }
    return sampleSize
}

internal fun mermaidThemeSignature(colorScheme: ColorScheme): Int {
    var result = colorScheme.primaryContainer.value.hashCode()
    result = 31 * result + colorScheme.secondaryContainer.value.hashCode()
    result = 31 * result + colorScheme.tertiaryContainer.value.hashCode()
    result = 31 * result + colorScheme.background.value.hashCode()
    result = 31 * result + colorScheme.surface.value.hashCode()
    result = 31 * result + colorScheme.onPrimaryContainer.value.hashCode()
    result = 31 * result + colorScheme.onSecondaryContainer.value.hashCode()
    result = 31 * result + colorScheme.onTertiaryContainer.value.hashCode()
    result = 31 * result + colorScheme.onBackground.value.hashCode()
    result = 31 * result + colorScheme.error.value.hashCode()
    result = 31 * result + colorScheme.onError.value.hashCode()
    return result
}

private fun decodeMermaidPreviewEntry(
    pngBytes: ByteArray,
    svgWidth: Float,
    svgHeight: Float,
): MermaidCachedEntry? {
    if (pngBytes.isEmpty()) return null
    val boundsOpts = BitmapFactory.Options().apply {
        inJustDecodeBounds = true
    }
    BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, boundsOpts)
    if (boundsOpts.outWidth <= 0 || boundsOpts.outHeight <= 0) return null

    val decodeOpts = BitmapFactory.Options().apply {
        inSampleSize = computeMermaidSampleSize(boundsOpts.outWidth, boundsOpts.outHeight)
    }
    val preview = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, decodeOpts) ?: return null
    return MermaidCachedEntry(
        previewBitmap = preview.asImageBitmap(),
        hiResPngBytes = pngBytes,
        svgWidth = svgWidth.takeIf { it > 0f } ?: boundsOpts.outWidth.toFloat(),
        svgHeight = svgHeight.takeIf { it > 0f } ?: boundsOpts.outHeight.toFloat(),
    )
}

private fun exportMermaidPngBytes(
    context: Context,
    activity: Activity,
    pngBytes: ByteArray,
) {
    require(pngBytes.isNotEmpty()) { "Empty mermaid PNG bytes" }
    val bitmap = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size)
        ?: error("Failed to decode mermaid PNG")
    try {
        context.exportImage(
            activity,
            bitmap,
            "mermaid_${System.currentTimeMillis()}.png",
            throwOnFailure = true,
        )
    } finally {
        bitmap.recycle()
    }
}

@Composable
fun Mermaid(
    code: String,
    modifier: Modifier = Modifier,
) {
    val colorScheme = MaterialTheme.colorScheme
    val darkMode = LocalDarkMode.current
    val context = LocalContext.current
    val activity = LocalActivity.current
    val toaster = LocalToaster.current
    val navController = LocalNavController.current
    val scope = rememberCoroutineScope()

    val cacheKey = remember(code, colorScheme, darkMode) {
        MermaidCacheKey(code = code, themeSignature = mermaidThemeSignature(colorScheme))
    }
    var cached by remember(cacheKey) { mutableStateOf(MermaidSnapshotCache.get(cacheKey)) }
    var interactive by remember(cacheKey) { mutableStateOf(false) }
    var captureFailed by remember(cacheKey) { mutableStateOf(false) }

    val latestActivity by rememberUpdatedState(activity)
    val latestContext by rememberUpdatedState(context)
    val latestToaster by rememberUpdatedState(toaster)
    val latestCacheKey by rememberUpdatedState(cacheKey)

    val runExportWithToast: (suspend () -> ByteArray) -> Unit = remember(scope) {
        { bytesProvider ->
            scope.launch {
                val act = latestActivity ?: return@launch
                val ctx = latestContext
                val tst = latestToaster
                runCatching {
                    withContext(Dispatchers.IO) {
                        val bytes = bytesProvider()
                        exportMermaidPngBytes(ctx, act, bytes)
                    }
                }.onSuccess {
                    tst.show(
                        ctx.getString(R.string.mermaid_export_success),
                        type = ToastType.Success,
                    )
                }.onFailure { err ->
                    err.printStackTrace()
                    tst.show(
                        ctx.getString(R.string.mermaid_export_failed),
                        type = ToastType.Error,
                    )
                }
            }
        }
    }

    val jsInterface = remember(cacheKey) {
        val targetKey = cacheKey
        MermaidInterface(
            onExportImage = { base64Image ->
                runExportWithToast {
                    require(base64Image.isNotBlank()) { "Empty mermaid base64 payload" }
                    Base64.decode(base64Image, Base64.DEFAULT)
                }
            },
            onPreviewReady = { base64Png, svgWidth, svgHeight ->
                if (base64Png.isBlank()) {
                    scope.launch {
                        if (latestCacheKey == targetKey) captureFailed = true
                    }
                } else {
                    scope.launch {
                        val entry = withContext(Dispatchers.Default) {
                            runCatching {
                                val bytes = Base64.decode(base64Png, Base64.DEFAULT)
                                decodeMermaidPreviewEntry(bytes, svgWidth, svgHeight)
                            }.getOrNull()
                        }
                        if (entry != null) {
                            MermaidSnapshotCache.put(targetKey, entry)
                            if (latestCacheKey == targetKey) {
                                cached = entry
                            }
                        } else if (latestCacheKey == targetKey) {
                            captureFailed = true
                        }
                    }
                }
            },
            onPreviewFailed = {
                scope.launch {
                    if (latestCacheKey == targetKey) {
                        captureFailed = true
                    }
                }
            },
        )
    }

    val html = remember(code, colorScheme, darkMode) {
        buildMermaidHtml(
            code = code,
            colorScheme = colorScheme,
        )
    }

    val showStaticSnapshot = cached != null && !interactive
    val reading = LocalChatReadingPosition.current
    val deferDuringDrag = rememberDeferWhileEnteringDrag(code, reading)
    val deferWebView = !showStaticSnapshot && deferDuringDrag
    val webViewState = if (deferWebView) {
        null
    } else {
        rememberWebViewState(
            data = html,
            baseUrl = WEB_VIEW_BASE_URL,
            mimeType = "text/html",
            encoding = "UTF-8",
            interfaces = mapOf(
                "AndroidInterface" to jsInterface
            ),
            settings = {
                builtInZoomControls = true
                displayZoomControls = false
                useWideViewPort = true
                loadWithOverviewMode = true
            }
        )
    }

    Column(
        modifier = modifier
    ) {
        val currentCached = cached
        if (showStaticSnapshot && currentCached != null) {
            Image(
                bitmap = currentCached.previewBitmap,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 80.dp, max = 240.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(colorScheme.background)
                    .clickable { interactive = true },
            )
        } else if (webViewState == null) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(200.dp)
                    .clip(RoundedCornerShape(4.dp))
                    .background(colorScheme.surfaceContainerLow),
            )
        } else {
            WebView(
                state = webViewState,
                modifier = Modifier
                    .clip(RoundedCornerShape(4.dp))
                    .height(200.dp),
            )
        }

        if (activity != null) {
            Row(
                modifier = Modifier
                    .align(Alignment.End)
                    .padding(4.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (interactive && currentCached != null && !captureFailed) {
                    IconButton(
                        onClick = { interactive = false },
                    ) {
                        Icon(
                            HugeIcons.ArrowUp01,
                            contentDescription = null,
                        )
                    }
                }
                IconButton(
                    onClick = {
                        val contentId = WebViewContentCache.store(context.cacheDir, html)
                        navController.navigate(Screen.WebView(contentId = contentId))
                    },
                ) {
                    Icon(
                        HugeIcons.View,
                        contentDescription = stringResource(R.string.code_block_preview)
                    )
                }
                IconButton(
                    onClick = {
                        val liveWebView = webViewState?.webView
                        if (!showStaticSnapshot && liveWebView != null) {
                            liveWebView.evaluateJavascript(
                                "exportSvgToPng();",
                                null
                            )
                        } else if (currentCached != null) {
                            runExportWithToast { currentCached.hiResPngBytes }
                        }
                    },
                ) {
                    Icon(
                        HugeIcons.Download01,
                        contentDescription = stringResource(R.string.mermaid_export)
                    )
                }
            }
        }
    }
}

private class MermaidInterface(
    private val onExportImage: (String) -> Unit,
    private val onPreviewReady: (String, Float, Float) -> Unit,
    private val onPreviewFailed: () -> Unit,
) {
    @JavascriptInterface
    fun exportImage(base64Image: String) {
        onExportImage(base64Image)
    }

    @JavascriptInterface
    fun onPreviewReady(base64Png: String, svgWidth: Float, svgHeight: Float) {
        onPreviewReady.invoke(base64Png, svgWidth, svgHeight)
    }

    @JavascriptInterface
    fun onPreviewFailed() {
        onPreviewFailed.invoke()
    }
}

private fun buildMermaidHtml(
    code: String,
    colorScheme: ColorScheme,
): String {
    val primaryColor = colorScheme.primaryContainer.toCssHex()
    val secondaryColor = colorScheme.secondaryContainer.toCssHex()
    val tertiaryColor = colorScheme.tertiaryContainer.toCssHex()
    val background = colorScheme.background.toCssHex()
    val surface = colorScheme.surface.toCssHex()
    val onPrimary = colorScheme.onPrimaryContainer.toCssHex()
    val onSecondary = colorScheme.onSecondaryContainer.toCssHex()
    val onTertiary = colorScheme.onTertiaryContainer.toCssHex()
    val onBackground = colorScheme.onBackground.toCssHex()
    val errorColor = colorScheme.error.toCssHex()
    val onErrorColor = colorScheme.onError.toCssHex()

    return """
        <!DOCTYPE html>
        <html>
        <head>
            <meta charset="UTF-8">
            <meta name="viewport" content="width=1024">
            <script src="${WEB_VIEW_ASSET_URL}/html/mermaid.min.js"></script>
            <style>
                body {
                    margin: 0;
                    padding: 0;
                    display: flex;
                    justify-content: center;
                    background-color: ${background};
                }
                .mermaid {
                    padding: 8px;
                    width: fit-content;
                    min-width: 100%;
                }
                .mermaid svg {
                    background: transparent !important;
                }
            </style>
        </head>
        <body>
            <pre class="mermaid">
                ${code.escapeHtml()}
            </pre>
            <script>
              mermaid.initialize({
                    startOnLoad: false,
                    theme: 'base',
                    themeVariables: {
                        primaryColor: '${primaryColor}',
                        primaryTextColor: '${onPrimary}',
                        primaryBorderColor: '${primaryColor}',

                        secondaryColor: '${secondaryColor}',
                        secondaryTextColor: '${onSecondary}',
                        secondaryBorderColor: '${secondaryColor}',

                        tertiaryColor: '${tertiaryColor}',
                        tertiaryTextColor: '${onTertiary}',
                        tertiaryBorderColor: '${tertiaryColor}',

                        background: '${background}',
                        mainBkg: '${primaryColor}',
                        secondBkg: '${secondaryColor}',

                        lineColor: '${onBackground}',
                        textColor: '${onBackground}',

                        nodeBkg: '${surface}',
                        nodeBorder: '${primaryColor}',
                        clusterBkg: '${surface}',
                        clusterBorder: '${primaryColor}',

                        actorBorder: '${primaryColor}',
                        actorBkg: '${surface}',
                        actorTextColor: '${onBackground}',
                        actorLineColor: '${primaryColor}',

                        taskBorderColor: '${primaryColor}',
                        taskBkgColor: '${primaryColor}',
                        taskTextLightColor: '${onPrimary}',
                        taskTextDarkColor: '${onBackground}',

                        labelColor: '${onBackground}',
                        errorBkgColor: '${errorColor}',
                        errorTextColor: '${onErrorColor}'
                    }
              });

              function renderSvgToPng(onSuccess, onError) {
                try {
                    const svgElement = document.querySelector('.mermaid svg');
                    if (!svgElement) {
                        onError();
                        return;
                    }

                    const svgRect = svgElement.getBoundingClientRect();
                    let width = svgRect.width;
                    let height = svgRect.height;
                    if ((!width || !height) && svgElement.viewBox && svgElement.viewBox.baseVal) {
                        width = svgElement.viewBox.baseVal.width;
                        height = svgElement.viewBox.baseVal.height;
                    }
                    if (!width || !height || width <= 0 || height <= 0) {
                        onError();
                        return;
                    }

                    const rawScale = (window.devicePixelRatio || 1) * 2;
                    const maxSide = Math.max(width, height);
                    const scaleFactor = Math.min(rawScale, 2560 / maxSide);

                    const canvas = document.createElement('canvas');
                    canvas.width = Math.max(1, Math.round(width * scaleFactor));
                    canvas.height = Math.max(1, Math.round(height * scaleFactor));
                    const ctx = canvas.getContext('2d');

                    const clonedSvg = svgElement.cloneNode(true);
                    clonedSvg.setAttribute('width', String(width));
                    clonedSvg.setAttribute('height', String(height));
                    const svgXml = new XMLSerializer().serializeToString(clonedSvg);
                    const svgBase64 = btoa(unescape(encodeURIComponent(svgXml)));

                    const img = new Image();
                    img.onload = function() {
                        try {
                            ctx.fillStyle = '${background}';
                            ctx.fillRect(0, 0, canvas.width, canvas.height);
                            ctx.drawImage(img, 0, 0, canvas.width, canvas.height);

                            const dataUrl = canvas.toDataURL('image/png');
                            const pngBase64 = dataUrl.indexOf(',') >= 0 ? dataUrl.split(',')[1] : '';
                            if (pngBase64) {
                                onSuccess(pngBase64, width, height);
                            } else {
                                onError();
                            }
                        } catch (err) {
                            onError();
                        }
                    };
                    img.onerror = function() {
                        onError();
                    };
                    img.src = 'data:image/svg+xml;base64,' + svgBase64;
                } catch (e) {
                    onError();
                }
              }

              window.exportSvgToPng = function() {
                renderSvgToPng(
                    function(pngBase64) {
                        if (typeof AndroidInterface !== 'undefined' && AndroidInterface.exportImage) {
                            AndroidInterface.exportImage(pngBase64);
                        }
                    },
                    function() {
                        if (typeof AndroidInterface !== 'undefined' && AndroidInterface.exportImage) {
                            AndroidInterface.exportImage('');
                        }
                    }
                );
              };

              (async function() {
                try {
                    const nodes = document.querySelectorAll('.mermaid');
                    await mermaid.run({ nodes: nodes });
                    if (typeof AndroidInterface !== 'undefined' && AndroidInterface.onPreviewReady) {
                        requestAnimationFrame(function() {
                            requestAnimationFrame(function() {
                                renderSvgToPng(
                                    function(pngBase64, w, h) {
                                        AndroidInterface.onPreviewReady(pngBase64, w, h);
                                    },
                                    function() {
                                        if (AndroidInterface.onPreviewFailed) AndroidInterface.onPreviewFailed();
                                    }
                                );
                            });
                        });
                    }
                } catch (e) {
                    if (typeof AndroidInterface !== 'undefined' && AndroidInterface.onPreviewFailed) {
                        AndroidInterface.onPreviewFailed();
                    }
                }
              })();
            </script>
        </body>
        </html>
    """.trimIndent()
}
