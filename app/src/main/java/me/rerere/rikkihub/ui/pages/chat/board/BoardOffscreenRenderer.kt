package me.rerere.rikkihub.ui.pages.chat.board

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.util.Log
import android.view.View
import android.webkit.MimeTypeMap
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.net.toUri
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonObject
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.board.BoardLongPngResult
import me.rerere.rikkihub.data.board.BoardMap
import me.rerere.rikkihub.data.board.BoardOfflineHtmlExporter
import me.rerere.rikkihub.data.board.BoardPanelType
import me.rerere.rikkihub.data.board.BoardPresetRegistry
import me.rerere.rikkihub.data.board.BoardReachableAssets
import me.rerere.rikkihub.data.board.BoardSkinResolver
import me.rerere.rikkihub.data.board.BoardSnapshotCaptureRequest
import me.rerere.rikkihub.data.board.BoardSnapshotCaptureResult
import me.rerere.rikkihub.data.board.BoardSnapshotRenderer
import me.rerere.rikkihub.data.board.BoardStateFilter
import me.rerere.rikkihub.data.board.BoardThemeMode
import me.rerere.rikkihub.data.repository.BoardRepository
import me.rerere.rikkihub.ui.components.webview.WebViewLocalAssets
import me.rerere.rikkihub.utils.JsonInstant
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Software-rendered offscreen [WebView] capture engine shared by E1 (multimodal agent visual self-check)
 * and E6 (high-resolution long PNG export).
 *
 * Security & lifecycle invariants (P0-1, P0-7, P1-1, P1-7):
 * - Serialized by [renderMutex] so at most one offscreen WebView exists at a time.
 * - No `RkBoardHost` JS bridge, no DOM storage, no file/content access, no network egress.
 * - Asset requests are strictly gated to `boardId` + [allowedAssets] (staged assets first, then disk).
 * - Guaranteed teardown on completion, timeout, cancellation, or renderer crash (`onRenderProcessGone`).
 * - JPEG/PNG compression and file writes run off the main thread.
 */
class BoardOffscreenRenderer(
    private val context: Context,
    private val repository: BoardRepository,
    private val presetRegistry: BoardPresetRegistry,
) : BoardSnapshotRenderer {
    private val renderMutex = Mutex()

    override suspend fun renderDraftThumbnail(request: BoardSnapshotCaptureRequest): BoardSnapshotCaptureResult? {
        val catalog = presetRegistry.ensureLoaded()
        // P0-1: Always compute anti-spoiler state filter, map fog projection, and reachable asset allowlist
        // on the FULL draft snapshot + blobs before narrowing by panelIds.
        val filtered = BoardStateFilter.filterForViewer(
            state = request.snapshot.state,
            revealHidden = request.revealHidden,
            emitRedactedFlags = true,
        )
        val viewerState = BoardMap.fogFilterState(
            snapshot = request.snapshot,
            blobs = request.blobs,
            state = filtered.state,
            revealHidden = request.revealHidden,
            omittedEntityIds = filtered.omittedEntityIds,
        )
        val allowedAssets = BoardReachableAssets.collectReferencedAssetNames(
            snapshot = request.snapshot,
            blobs = request.blobs,
            revealHidden = request.revealHidden,
        )

        val requestedIds = request.panelIds?.mapNotNull { it.trim().takeIf(String::isNotEmpty) }?.toSet()
        val panels = if (requestedIds != null && requestedIds.isNotEmpty()) {
            request.snapshot.panels.filter { it.id in requestedIds }
        } else {
            request.snapshot.panels
        }

        val skinId = BoardSkinResolver.skinIdOf(request.snapshot.theme)
        val skin = catalog.resolveSkin(skinId)?.spec
        val baseVars = request.baseVars ?: defaultBaseVarsFor(request.themeMode)
        val resolvedVars = BoardSkinResolver.resolve(
            baseVars = baseVars,
            skin = skin,
            mode = request.themeMode,
            theme = request.snapshot.theme,
        ).vars

        val effectiveMode = when (request.mode.trim().lowercase()) {
            "dock" -> "dock"
            "tray" -> "tray"
            else -> "focus"
        }

        val payload = JsonObject(
            mapOf(
                "mode" to JsonPrimitive(effectiveMode),
                "boardId" to JsonPrimitive(request.boardId),
                "panelId" to JsonNull,
                "revisionId" to JsonNull,
                "parentRevisionId" to JsonNull,
                "revisionSource" to JsonNull,
                "trayView" to JsonPrimitive("auto"),
                "revealHidden" to JsonPrimitive(request.revealHidden),
                "paused" to JsonPrimitive(true),
                "ambientEnabled" to JsonPrimitive(false),
                "dice" to JsonArray(emptyList()),
                "panels" to JsonArray(panels.map { p ->
                    val rawContent = request.blobs[p.contentHash].orEmpty()
                    val rawDock = p.dockHash?.let(request.blobs::get)
                    val projectedContent = if (!request.revealHidden && p.type == BoardPanelType.COMPONENT) {
                        BoardMap.projectMapForViewer(rawContent, revealHidden = false)
                    } else {
                        rawContent
                    }
                    val projectedDock = if (!request.revealHidden && p.type == BoardPanelType.COMPONENT && rawDock != null) {
                        BoardMap.projectMapForViewer(rawDock, revealHidden = false)
                    } else {
                        rawDock
                    }
                    JsonObject(
                        mapOf(
                            "id" to JsonPrimitive(p.id),
                            "title" to JsonPrimitive(p.title),
                            "type" to JsonPrimitive(p.type.name),
                            "content" to JsonPrimitive(projectedContent),
                            "dock" to (projectedDock?.let(::JsonPrimitive) ?: JsonNull),
                            "pinned" to JsonPrimitive(p.pinned),
                            "collapsed" to JsonPrimitive(p.collapsed),
                            "background" to JsonPrimitive(p.background),
                            "bare" to JsonPrimitive(p.bare),
                            "dockOnly" to JsonPrimitive(p.dockOnly),
                            "tray" to JsonPrimitive(p.tray),
                            "presetId" to (p.presetId?.let(::JsonPrimitive) ?: JsonNull),
                            "userLocked" to JsonPrimitive(p.userLocked),
                        )
                    )
                }),
                "state" to viewerState,
                "theme" to request.snapshot.theme,
                "vars" to JsonObject(resolvedVars.mapValues { JsonPrimitive(it.value) }),
                "labels" to JsonObject(defaultLabels(context).mapValues { JsonPrimitive(it.value) }),
                "local" to JsonObject(emptyMap()),
            )
        )

        val widthPx = request.widthPx.coerceIn(180, 1080)
        val maxHeightPx = request.maxHeightPx.coerceIn(180, 2048)
        val bgColor = resolveBackgroundColor(resolvedVars)

        return renderMutex.withLock {
            var bitmap: Bitmap? = null
            try {
                val capture = withTimeout(THUMBNAIL_TIMEOUT_MS) {
                    runOffscreenSession(
                        boardId = request.boardId,
                        payload = payload,
                        iconPacksJson = catalog.runtimeIconPacksJson,
                        allowedAssets = allowedAssets,
                        stagedAssets = request.stagedAssets,
                        widthPx = widthPx,
                        initialHeightPx = maxHeightPx,
                        backgroundColor = bgColor,
                    ) { session ->
                        val metrics = session.measureDocument() ?: return@runOffscreenSession null
                        val actualScale = widthPx.toDouble() / metrics.viewportWidthCss.coerceAtLeast(1.0)
                        val naturalHeightPx = ceil(metrics.scrollHeightCss * actualScale).toInt().coerceAtLeast(96)
                        val truncated = naturalHeightPx > maxHeightPx
                        val captureHeightPx = naturalHeightPx.coerceAtMost(maxHeightPx)
                        if (captureHeightPx != maxHeightPx) {
                            session.layout(widthPx, captureHeightPx)
                            session.waitFrame()
                        }
                        val bmp = Bitmap.createBitmap(widthPx, captureHeightPx, Bitmap.Config.ARGB_8888)
                        bitmap = bmp
                        val canvas = Canvas(bmp)
                        canvas.drawColor(bgColor)
                        session.drawInto(canvas)
                        Triple(bmp, captureHeightPx, truncated)
                    }
                } ?: return@withLock null

                val (bmp, captureHeightPx, truncated) = capture
                val jpegBytes = withContext(Dispatchers.Default) {
                    ByteArrayOutputStream(32 * 1024).use { out ->
                        if (!bmp.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out)) return@withContext null
                        out.toByteArray()
                    }
                } ?: return@withLock null
                BoardSnapshotCaptureResult(
                    jpegBytes = jpegBytes,
                    widthPx = widthPx,
                    heightPx = captureHeightPx,
                    truncated = truncated,
                )
            } catch (_: TimeoutCancellationException) {
                Log.w(TAG, "renderDraftThumbnail timed out (${THUMBNAIL_TIMEOUT_MS}ms)")
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "renderDraftThumbnail failed", e)
                null
            } finally {
                bitmap?.recycle()
            }
        }
    }

    override suspend fun renderLongPng(
        payload: JsonObject,
        boardId: String,
        cacheFile: File,
        allowedAssets: Set<String>?,
        widthPx: Int,
        maxPixels: Int,
    ): BoardLongPngResult? {
        val catalog = presetRegistry.ensureLoaded()
        val safeWidth = widthPx.coerceIn(320, 1440)
        val safeMaxPixels = maxPixels.coerceIn(safeWidth * 320, 16_000_000)
        val maxAllowedHeightPx = (safeMaxPixels / safeWidth).coerceAtLeast(320)
        val initialSliceH = min(MAX_SLICE_HEIGHT_PX, maxAllowedHeightPx)

        val renderPayload = JsonObject(
            buildMap {
                payload.forEach { (k, v) -> if (k != "token") put(k, v) }
                put("paused", JsonPrimitive(true))
                put("ambientEnabled", JsonPrimitive(false))
            }
        )
        val varsMap = (payload["vars"] as? JsonObject)
            ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }
            ?.toMap()
            .orEmpty()
        val bgColor = resolveBackgroundColor(varsMap)

        return renderMutex.withLock {
            var outputBmp: Bitmap? = null
            var sliceBmp: Bitmap? = null
            try {
                val rendered = withTimeout(LONG_PNG_TIMEOUT_MS) {
                    runOffscreenSession(
                        boardId = boardId,
                        payload = renderPayload,
                        iconPacksJson = catalog.runtimeIconPacksJson,
                        allowedAssets = allowedAssets,
                        stagedAssets = emptyMap(),
                        widthPx = safeWidth,
                        initialHeightPx = initialSliceH,
                        backgroundColor = bgColor,
                    ) { session ->
                        val metrics = session.measureDocument() ?: return@runOffscreenSession null
                        val actualScale = safeWidth.toDouble() / metrics.viewportWidthCss.coerceAtLeast(1.0)
                        val fullHeightPx = ceil(metrics.scrollHeightCss * actualScale).toInt().coerceAtLeast(120)
                        val truncated = fullHeightPx > maxAllowedHeightPx
                        val targetHeightPx = fullHeightPx.coerceAtMost(maxAllowedHeightPx)
                        val sliceHeightPx = min(MAX_SLICE_HEIGHT_PX, targetHeightPx)
                        if (sliceHeightPx != initialSliceH) {
                            session.layout(safeWidth, sliceHeightPx)
                            session.waitFrame()
                        }

                        val outBitmap = Bitmap.createBitmap(safeWidth, targetHeightPx, Bitmap.Config.ARGB_8888)
                        outputBmp = outBitmap
                        val outCanvas = Canvas(outBitmap)
                        outCanvas.drawColor(bgColor)

                        val tmpSlice = Bitmap.createBitmap(safeWidth, sliceHeightPx, Bitmap.Config.ARGB_8888)
                        sliceBmp = tmpSlice
                        val sliceCanvas = Canvas(tmpSlice)

                        var destY = 0
                        var fixedHidden = false
                        while (destY < targetHeightPx) {
                            if (destY > 0 && !fixedHidden) {
                                // P1-7: Hide fixed/sticky overlays after slice 0 so they render only once.
                                session.hideFixedAndSticky()
                                fixedHidden = true
                            }
                            val desiredScrollCss = destY.toDouble() / actualScale
                            val actualScrollCss = session.scrollToAndReadY(desiredScrollCss)
                                ?: return@runOffscreenSession null
                            val actualScrollPx = (actualScrollCss * actualScale).roundToInt()
                            val rawSrcTopPx = destY - actualScrollPx
                            if (rawSrcTopPx >= sliceHeightPx) break
                            val srcTopPx = rawSrcTopPx.coerceAtLeast(0)
                            val copyHeightPx = min(targetHeightPx - destY, sliceHeightPx - srcTopPx)
                            if (copyHeightPx <= 0) break

                            sliceCanvas.drawColor(bgColor)
                            session.drawInto(sliceCanvas)
                            outCanvas.drawBitmap(
                                tmpSlice,
                                Rect(0, srcTopPx, safeWidth, srcTopPx + copyHeightPx),
                                Rect(0, destY, safeWidth, destY + copyHeightPx),
                                null,
                            )
                            destY += copyHeightPx
                        }

                        tmpSlice.recycle()
                        sliceBmp = null
                        Triple(outBitmap, targetHeightPx, Pair(truncated, session.missingAssets()))
                    }
                } ?: return@withLock null

                val (bmp, targetHeightPx, flags) = rendered
                val (truncated, missingAssets) = flags
                val saved = withContext(Dispatchers.IO) {
                    cacheFile.parentFile?.mkdirs()
                    FileOutputStream(cacheFile).use { fos ->
                        if (!bmp.compress(Bitmap.CompressFormat.PNG, 100, fos)) return@withContext false
                        fos.flush()
                    }
                    true
                }
                if (!saved) return@withLock null
                BoardLongPngResult(
                    file = cacheFile,
                    widthPx = safeWidth,
                    heightPx = targetHeightPx,
                    truncated = truncated,
                    missingAssets = missingAssets,
                )
            } catch (_: TimeoutCancellationException) {
                Log.w(TAG, "renderLongPng timed out (${LONG_PNG_TIMEOUT_MS}ms)")
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "renderLongPng failed", e)
                null
            } finally {
                sliceBmp?.recycle()
                outputBmp?.recycle()
            }
        }
    }

    private data class DocumentMetrics(
        val viewportWidthCss: Double,
        val scrollHeightCss: Double,
    )

    private class OffscreenSession(
        private val webView: WebView,
        private val rendererGone: AtomicBoolean,
        private val activeEval: AtomicReference<CancellableContinuation<String?>?>,
        private val missingAssetSet: MutableSet<String>,
    ) {
        fun layout(widthPx: Int, heightPx: Int) {
            val wSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
            val hSpec = View.MeasureSpec.makeMeasureSpec(heightPx, View.MeasureSpec.EXACTLY)
            webView.measure(wSpec, hSpec)
            webView.layout(0, 0, widthPx, heightPx)
        }

        fun drawInto(canvas: Canvas) {
            val save = canvas.save()
            canvas.translate(-webView.scrollX.toFloat(), -webView.scrollY.toFloat())
            webView.draw(canvas)
            canvas.restoreToCount(save)
        }

        fun missingAssets(): List<String> = synchronized(missingAssetSet) { missingAssetSet.toList().sorted() }

        suspend fun evalJs(script: String): String? {
            if (rendererGone.get()) return null
            return suspendCancellableCoroutine { cont ->
                val completed = AtomicBoolean(false)
                fun finish(value: String?) {
                    if (completed.compareAndSet(false, true)) {
                        activeEval.compareAndSet(cont, null)
                        if (cont.isActive) cont.resume(value)
                    }
                }
                activeEval.set(cont)
                cont.invokeOnCancellation {
                    completed.set(true)
                    activeEval.compareAndSet(cont, null)
                }
                if (rendererGone.get()) {
                    finish(null)
                    return@suspendCancellableCoroutine
                }
                try {
                    webView.evaluateJavascript(script) { value -> finish(value) }
                } catch (_: Throwable) {
                    finish(null)
                }
            }
        }

        suspend fun waitForRenderReady() {
            evalJs(
                """
                (function(){
                  window.__rkOffscreenReady=false;
                  var done=false;
                  function mark(){
                    if(done)return;
                    done=true;
                    if(document.body){
                      document.body.style.minHeight="0";
                      if(document.body.classList.contains("mode-focus")){
                        document.body.style.paddingBottom="16px";
                      }
                    }
                    if(document.documentElement)document.documentElement.style.minHeight="0";
                    void (document.body&&document.body.offsetHeight);
                    window.__rkOffscreenReady=true;
                  }
                  function finishFrames(){
                    var f=false;
                    function go(){if(!f){f=true;mark();}}
                    if(typeof requestAnimationFrame==="function"){
                      requestAnimationFrame(function(){requestAnimationFrame(go);});
                    }
                    setTimeout(go,document.querySelectorAll("iframe").length>0?240:140);
                  }
                  var imgs=Array.prototype.slice.call(document.images||[]);
                  var pending=0;
                  for(var i=0;i<imgs.length;i++){
                    if(!imgs[i].complete){
                      pending++;
                      var onDone=function(){pending--;if(pending<=0)finishFrames();};
                      imgs[i].addEventListener("load",onDone,{once:true});
                      imgs[i].addEventListener("error",onDone,{once:true});
                    }
                  }
                  if(pending<=0){finishFrames();}else{setTimeout(finishFrames,1000);}
                })();
                """.trimIndent()
            )
            repeat(40) {
                if (rendererGone.get()) return
                if (evalJs("window.__rkOffscreenReady===true") == "true") return
                delay(40)
            }
        }

        suspend fun waitFrame() {
            evalJs(
                """
                (function(){
                  window.__rkFrameReady=false;
                  var done=false;
                  function go(){if(!done){done=true;window.__rkFrameReady=true;}}
                  if(typeof requestAnimationFrame==="function")requestAnimationFrame(go);
                  setTimeout(go,60);
                })();
                """.trimIndent()
            )
            repeat(8) {
                if (rendererGone.get()) return
                if (evalJs("window.__rkFrameReady===true") == "true") return
                delay(20)
            }
        }

        suspend fun measureDocument(): DocumentMetrics? {
            val raw = evalJs(
                """
                (function(){
                  var w=(document.documentElement&&document.documentElement.clientWidth)||window.innerWidth||360;
                  var b=document.body;
                  var sy=window.scrollY||0;
                  var padB=b?(parseFloat(window.getComputedStyle(b).paddingBottom)||0):0;
                  var contentH=0;
                  if(b){
                    var kids=b.children;
                    for(var i=0;i<kids.length;i++){
                      var r=kids[i].getBoundingClientRect();
                      if(r&&r.height>0){
                        var bot=Math.ceil(r.bottom+sy+padB);
                        if(bot>contentH) contentH=bot;
                      }
                    }
                    if(contentH<=0) contentH=Math.ceil(b.getBoundingClientRect().height);
                    if(b.scrollHeight>contentH&&b.scrollHeight>(window.innerHeight||0)) contentH=b.scrollHeight;
                  }
                  if(contentH<=0) contentH=(document.documentElement&&document.documentElement.scrollHeight)||360;
                  return JSON.stringify({w:w,sh:contentH});
                })();
                """.trimIndent()
            ) ?: return null
            val unwrapped = runCatching {
                JsonInstant.parseToJsonElement(raw).let { el ->
                    if (el is JsonPrimitive && el.isString) JsonInstant.parseToJsonElement(el.content).jsonObject else el.jsonObject
                }
            }.getOrNull() ?: return null
            val w = (unwrapped["w"] as? JsonPrimitive)?.doubleOrNull ?: return null
            val sh = (unwrapped["sh"] as? JsonPrimitive)?.doubleOrNull ?: return null
            if (!w.isFinite() || !sh.isFinite() || w <= 0.0) return null
            return DocumentMetrics(viewportWidthCss = w, scrollHeightCss = sh)
        }

        suspend fun hideFixedAndSticky() {
            evalJs(
                """
                (function(){
                  var all=document.querySelectorAll("*");
                  for(var i=0;i<all.length;i++){
                    var cs=window.getComputedStyle(all[i]);
                    if(cs&&(cs.position==="fixed"||cs.position==="sticky")){
                      all[i].style.visibility="hidden";
                    }
                  }
                })();
                """.trimIndent()
            )
        }

        suspend fun scrollToAndReadY(targetCssY: Double): Double? {
            val clamped = if (targetCssY.isFinite() && targetCssY >= 0.0) targetCssY else 0.0
            evalJs("window.scrollTo(0,$clamped);")
            waitFrame()
            val raw = evalJs("String(window.scrollY||(document.documentElement&&document.documentElement.scrollTop)||0)")
                ?: return null
            val parsed = runCatching {
                val el = JsonInstant.parseToJsonElement(raw)
                if (el is JsonPrimitive) el.content.toDoubleOrNull() else null
            }.getOrNull()
            return parsed?.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun <T> runOffscreenSession(
        boardId: String,
        payload: JsonObject,
        iconPacksJson: String,
        allowedAssets: Set<String>?,
        stagedAssets: Map<String, ByteArray>,
        widthPx: Int,
        initialHeightPx: Int,
        backgroundColor: Int,
        block: suspend (OffscreenSession) -> T?,
    ): T? = withContext(Dispatchers.Main) {
        val pageReady = CompletableDeferred<Boolean>()
        val rendererGone = AtomicBoolean(false)
        val activeEval = AtomicReference<CancellableContinuation<String?>?>(null)
        val missingAssets = Collections.synchronizedSet(LinkedHashSet<String>())
        var webView: WebView? = null
        try {
            val appCtx = context.applicationContext ?: context
            val wv = WebView(appCtx).apply {
                setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                setBackgroundColor(backgroundColor)
                isVerticalScrollBarEnabled = false
                isHorizontalScrollBarEnabled = false
                setInitialScale(scalePercentForWidth(widthPx))
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = false
                settings.allowFileAccess = false
                settings.allowContentAccess = false
                settings.mediaPlaybackRequiresUserGesture = true
                settings.setSupportZoom(false)
                settings.javaScriptCanOpenWindowsAutomatically = false
                settings.setSupportMultipleWindows(false)
                webViewClient = object : WebViewClient() {
                    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse {
                        val uri = request.url
                        if (uri.host.equals("rikkihub.local", ignoreCase = true) &&
                            uri.path.orEmpty().startsWith("/assets/board/")
                        ) {
                            WebViewLocalAssets.intercept(appCtx, uri)?.let { return it }
                        }
                        val segments = uri.pathSegments
                        if (uri.host.equals("rikkihub.local", ignoreCase = true) &&
                            segments.size == 3 &&
                            segments[0] == "board-asset" &&
                            segments[1] == boardId
                        ) {
                            val name = segments[2]
                            val allowed = BoardReachableAssets.isValidAssetName(name) &&
                                (allowedAssets == null || name in allowedAssets)
                            if (allowed) {
                                stagedAssets[name]?.let { bytes ->
                                    return WebResourceResponse(mimeTypeForAsset(name), null, ByteArrayInputStream(bytes))
                                }
                                repository.assetFile(boardId, name)?.let { file ->
                                    return WebResourceResponse(mimeTypeForAsset(file.name), null, file.inputStream())
                                }
                                missingAssets.add(name)
                            }
                        }
                        return WebResourceResponse(
                            "text/plain",
                            "utf-8",
                            403,
                            "Forbidden",
                            emptyMap(),
                            ByteArrayInputStream(ByteArray(0)),
                        )
                    }

                    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                        request.url != BOARD_URL.toUri()

                    override fun onPageFinished(view: WebView, url: String) {
                        if (url == BOARD_URL) pageReady.complete(true)
                    }

                    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                        rendererGone.set(true)
                        pageReady.complete(false)
                        activeEval.getAndSet(null)?.let { cont ->
                            if (cont.isActive) cont.resume(null)
                        }
                        return true
                    }
                }
            }
            webView = wv

            val session = OffscreenSession(wv, rendererGone, activeEval, missingAssets)
            session.layout(widthPx, initialHeightPx)
            wv.loadUrl(BOARD_URL)
            if (!pageReady.await() || rendererGone.get()) return@withContext null

            val safeIconJson = BoardOfflineHtmlExporter.escapeJsonForInlineScript(iconPacksJson.ifBlank { "{}" })
            session.evalJs("window.rkBoardIcons&&rkBoardIcons.loadPacks($safeIconJson);")
            val payloadJson = BoardOfflineHtmlExporter.escapeJsonForInlineScript(
                JsonInstant.encodeToString(JsonObject.serializer(), payload)
            )
            session.evalJs("window.rkBoard&&(rkBoard.setPaused(true),rkBoard.render($payloadJson),rkBoard.setPaused(true));")
            if (rendererGone.get()) return@withContext null

            session.waitForRenderReady()
            if (rendererGone.get()) return@withContext null

            block(session)
        } finally {
            activeEval.getAndSet(null)?.let { cont ->
                if (cont.isActive) cont.resume(null)
            }
            withContext(NonCancellable + Dispatchers.Main.immediate) {
                webView?.apply {
                    runCatching { stopLoading() }
                    runCatching { webViewClient = WebViewClient() }
                    runCatching { destroy() }
                }
                webView = null
            }
        }
    }

    companion object {
        private const val TAG = "BoardOffscreenRenderer"
        private const val BOARD_URL = "https://rikkihub.local/assets/board/board.html"
        private const val THUMBNAIL_TIMEOUT_MS = 8_000L
        private const val LONG_PNG_TIMEOUT_MS = 20_000L
        private const val MAX_SLICE_HEIGHT_PX = 2048
        private const val TARGET_CSS_WIDTH_PX = 360.0
        private const val JPEG_QUALITY = 78

        private val DEFAULT_LIGHT_BASE_VARS: Map<String, String> = mapOf(
            "--rk-bg" to "#FAF9F7",
            "--rk-surface-low" to "#F4F3F0",
            "--rk-surface" to "#EEEDE9",
            "--rk-surface-2" to "#E7E6E1",
            "--rk-surface-highest" to "#DFDED8",
            "--rk-fg" to "#1C1B1F",
            "--rk-muted" to "#5F5E64",
            "--rk-border" to "#D5D4CE",
            "--rk-accent" to "#3B5CCC",
            "--rk-accent-2" to "#6356A8",
            "--rk-accent-3" to "#2E7D6F",
            "--rk-accent-soft" to "#DFE6FF",
            "--rk-on-accent" to "#FFFFFF",
            "--rk-ok" to "#15803D",
            "--rk-warn" to "#B45309",
            "--rk-info" to "#1D4ED8",
            "--rk-danger" to "#B3261E",
            "--rk-is-dark" to "0",
        )

        private val DEFAULT_DARK_BASE_VARS: Map<String, String> = mapOf(
            "--rk-bg" to "#141318",
            "--rk-surface-low" to "#1B1A20",
            "--rk-surface" to "#212027",
            "--rk-surface-2" to "#292831",
            "--rk-surface-highest" to "#34333E",
            "--rk-fg" to "#E6E1E5",
            "--rk-muted" to "#A9A5B2",
            "--rk-border" to "#464552",
            "--rk-accent" to "#9BB4FF",
            "--rk-accent-2" to "#C4B7FF",
            "--rk-accent-3" to "#7AD4C4",
            "--rk-accent-soft" to "#263459",
            "--rk-on-accent" to "#111A33",
            "--rk-ok" to "#4ADE80",
            "--rk-warn" to "#FBBF24",
            "--rk-info" to "#60A5FA",
            "--rk-danger" to "#F87171",
            "--rk-is-dark" to "1",
        )

        private val DEFAULT_AMOLED_BASE_VARS: Map<String, String> = DEFAULT_DARK_BASE_VARS + mapOf(
            "--rk-bg" to "#000000",
            "--rk-surface-low" to "#08080A",
            "--rk-surface" to "#101014",
            "--rk-surface-2" to "#16161C",
            "--rk-surface-highest" to "#202028",
        )

        private fun defaultBaseVarsFor(mode: BoardThemeMode): Map<String, String> = when (mode) {
            BoardThemeMode.LIGHT -> DEFAULT_LIGHT_BASE_VARS
            BoardThemeMode.DARK -> DEFAULT_DARK_BASE_VARS
            BoardThemeMode.AMOLED, BoardThemeMode.AMOLED_STRONG -> DEFAULT_AMOLED_BASE_VARS
        }

        private fun scalePercentForWidth(widthPx: Int): Int =
            if (widthPx <= 480) 100
            else ((widthPx.toDouble() / TARGET_CSS_WIDTH_PX) * 100.0).roundToInt().coerceIn(100, 300)

        private fun resolveBackgroundColor(vars: Map<String, String>): Int {
            val raw = vars["--rk-bg"]?.trim().orEmpty()
            if (raw.startsWith("#")) {
                runCatching { Color.parseColor(raw) }.getOrNull()?.let { return it }
            }
            return if (vars["--rk-is-dark"] == "1") Color.parseColor("#141318") else Color.parseColor("#FAF9F7")
        }

        private fun mimeTypeForAsset(name: String): String {
            val ext = name.substringAfterLast('.', "").lowercase()
            return when (ext) {
                "png" -> "image/png"
                "jpg", "jpeg" -> "image/jpeg"
                "webp" -> "image/webp"
                "gif" -> "image/gif"
                "svg" -> "image/svg+xml"
                else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
            }
        }

        private fun defaultLabels(context: Context): Map<String, String> = mapOf(
            "empty" to context.getString(R.string.board_no_panels),
            "pin" to context.getString(R.string.board_pin),
            "expand" to context.getString(R.string.board_expand),
            "component" to context.getString(R.string.board_badge_component),
            "free" to context.getString(R.string.board_badge_free),
            "details" to context.getString(R.string.board_label_details),
            "secretLabel" to context.getString(R.string.board_label_secret),
            "redacted" to context.getString(R.string.board_label_redacted),
            "pendingImage" to context.getString(R.string.board_label_pending_image),
            "generating" to context.getString(R.string.board_label_generating),
            "mapGrid" to context.getString(R.string.board_label_map_grid),
            "mapRecenter" to context.getString(R.string.board_label_map_recenter),
            "mapFrom" to context.getString(R.string.board_label_map_from),
            "mapUnsupported" to context.getString(R.string.board_label_map_unsupported),
            "mapPresent" to context.getString(R.string.board_label_map_present),
            "flip" to context.getString(R.string.board_label_flip),
            "front" to context.getString(R.string.board_label_front),
            "declassified" to context.getString(R.string.board_label_declassified),
            "nextTurn" to context.getString(R.string.board_label_next_turn),
            "round" to context.getString(R.string.board_label_round),
        )
    }
}
