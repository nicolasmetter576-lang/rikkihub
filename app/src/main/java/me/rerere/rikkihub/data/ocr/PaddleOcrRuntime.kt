package me.rerere.rikkihub.data.ocr

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.lang.reflect.InvocationTargetException
import java.nio.Buffer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil
import kotlin.uuid.Uuid

private const val TAG = "PaddleOcrRuntime"

/**
 * Single-mutex coordinator owning both atomic offline PP-OCRv6 model package storage
 * (`noBackupFilesDir/offline_ocr`) and lazy ONNX Runtime sessions with 30s idle release.
 *
 * Lock hierarchy: [runtimeMutex] (outer, suspending) -> [downloadStateLock] (inner, short leaf).
 * Download I/O runs outside [runtimeMutex] in an isolated `staging-<token>/` directory and
 * commits atomically via an immutable `v1-<token>/` directory + `current.txt` pointer swap.
 */
class PaddleOcrRuntime(
    private val baseDir: File,
    private val okHttpClient: OkHttpClient,
    private val runtimeScope: CoroutineScope,
    private val modelFiles: List<OfflineOcrModelFileSpec> = OfflineOcrModelSpec.FILES,
    private val idleReleaseDelayMs: Long = DEFAULT_IDLE_RELEASE_DELAY_MS,
) {
    constructor(
        context: Context,
        okHttpClient: OkHttpClient,
        runtimeScope: CoroutineScope,
    ) : this(
        baseDir = File(context.noBackupFilesDir, DEFAULT_STORAGE_DIR),
        okHttpClient = okHttpClient,
        runtimeScope = runtimeScope,
    )

    private val totalExpectedBytes: Long = modelFiles.sumOf { it.expectedBytes }

    private val runtimeMutex = Mutex()
    private val downloadStateLock = Any()

    // Guarded by downloadStateLock
    private var activeDownloadToken: Uuid? = null
    private var downloadJob: Job? = null
    private var activeHttpCall: Call? = null

    // Guarded by runtimeMutex
    private var usageGeneration: Long = 0L
    private var idleReleaseJob: Job? = null
    private val leaseTracker = OcrLeaseTracker()
    private var ortEnv: OrtEnvironment? = null
    private var detSession: OrtSession? = null
    private var recSession: OrtSession? = null
    private var detInputName: String? = null
    private var recInputName: String? = null
    private var characterList: List<String>? = null
    private var loadedInstallDirName: String? = null

    private val _modelState = MutableStateFlow<OfflineOcrModelState>(OfflineOcrModelState.NotInstalled)
    val modelState: StateFlow<OfflineOcrModelState> = _modelState.asStateFlow()

    init {
        initializeStorage()
    }

    fun isInstalled(): Boolean = resolveLiveDir() != null

    internal fun currentInstalledDir(): File? = resolveLiveDir()?.first

    fun startDownload() {
        val token = Uuid.random()
        val job: Job
        synchronized(downloadStateLock) {
            if (activeDownloadToken != null && downloadJob?.isActive == true) return
            activeDownloadToken = token
            _modelState.value = OfflineOcrModelState.Downloading(
                progress = 0f,
                currentFileIndex = if (modelFiles.isEmpty()) 0 else 1,
                totalFiles = modelFiles.size,
                downloadedBytes = 0L,
                totalBytes = totalExpectedBytes,
            )
            job = runtimeScope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
                runDownload(token)
            }
            downloadJob = job
        }
        job.start()
    }

    fun cancelDownload() {
        val jobToCancel: Job?
        val callToCancel: Call?
        synchronized(downloadStateLock) {
            activeDownloadToken = null
            jobToCancel = downloadJob
            callToCancel = activeHttpCall
            activeHttpCall = null
        }
        callToCancel?.cancel()
        jobToCancel?.cancel()
        val restoredState = resolveStateFromDisk()
        synchronized(downloadStateLock) {
            if (activeDownloadToken == null) {
                _modelState.value = restoredState
            }
        }
    }

    suspend fun deleteModel() {
        val jobToCancel: Job?
        val callToCancel: Call?
        synchronized(downloadStateLock) {
            activeDownloadToken = null
            jobToCancel = downloadJob
            downloadJob = null
            callToCancel = activeHttpCall
            activeHttpCall = null
        }
        callToCancel?.cancel()
        jobToCancel?.cancel()
        // Join outside runtimeMutex so a download waiting to commit cannot deadlock with deletion.
        jobToCancel?.join()

        withContext(Dispatchers.IO) {
            runtimeMutex.withLock {
                usageGeneration++
                cancelIdleReleaseLocked()
                closeSessionsLocked()
                deleteInstalledFilesLocked()
                synchronized(downloadStateLock) {
                    if (activeDownloadToken == null) {
                        _modelState.value = OfflineOcrModelState.NotInstalled
                    }
                }
            }
        }
    }

    fun beginAutoWatch(): Long = leaseTracker.beginWatch()

    /**
     * Marks [watchToken] ended immediately (safe to call mid-inference) and schedules lock-guarded
     * immediate session release if no newer caller (e.g. manual screenshot translate) claimed ownership.
     */
    fun endAutoWatch(watchToken: Long) {
        leaseTracker.markWatchEnded(watchToken)
        runtimeScope.launch(Dispatchers.Default) {
            releaseWatchIfStillOwner(watchToken)
        }
    }

    suspend fun endAutoWatchAndAwait(watchToken: Long) {
        leaseTracker.markWatchEnded(watchToken)
        withContext(Dispatchers.Default) {
            releaseWatchIfStillOwner(watchToken)
        }
    }

    private suspend fun releaseWatchIfStillOwner(watchToken: Long) {
        runtimeMutex.withLock {
            if (leaseTracker.consumeImmediateReleaseOnStopLocked(watchToken)) {
                usageGeneration++
                cancelIdleReleaseLocked()
                closeSessionsLocked()
            }
        }
    }

    suspend fun recognize(
        bitmap: Bitmap,
        ownerToken: Long = OcrLeaseTracker.MANUAL_OWNER_TOKEN,
    ): OcrRecognitionResult = withContext(Dispatchers.Default) {
        runtimeMutex.withLock {
            if (leaseTracker.isWatchAlreadyEnded(ownerToken)) {
                throw CancellationException("AutoWatch OCR lease ended")
            }
            val (liveDir, _) = resolveLiveDir() ?: run {
                synchronized(downloadStateLock) {
                    if (activeDownloadToken == null && _modelState.value is OfflineOcrModelState.Ready) {
                        _modelState.value = OfflineOcrModelState.NotInstalled
                    }
                }
                throw OfflineOcrNotInstalledException()
            }

            require(!bitmap.isRecycled) { "Input bitmap is recycled" }

            usageGeneration++
            leaseTracker.recordUsageStartLocked(ownerToken)
            cancelIdleReleaseLocked()
            try {
                ensureSessionsLoadedLocked(liveDir)
                runRecognitionLocked(bitmap)
            } finally {
                if (leaseTracker.shouldCloseImmediatelyOnExitLocked(ownerToken)) {
                    closeSessionsLocked()
                } else {
                    scheduleIdleReleaseLocked(usageGeneration)
                }
            }
        }
    }

    fun onTrimMemory() {
        runtimeScope.launch(Dispatchers.Default) {
            if (runtimeMutex.tryLock()) {
                try {
                    usageGeneration++
                    cancelIdleReleaseLocked()
                    closeSessionsLocked()
                } finally {
                    runtimeMutex.unlock()
                }
            }
        }
    }

    suspend fun releaseNow() {
        withContext(Dispatchers.Default) {
            runtimeMutex.withLock {
                usageGeneration++
                cancelIdleReleaseLocked()
                closeSessionsLocked()
            }
        }
    }

    private fun initializeStorage() {
        val live = resolveLiveDir()
        val keepDirName = live?.first?.name

        baseDir.listFiles()?.forEach { entry ->
            val name = entry.name
            when {
                name.startsWith(STAGING_DIR_PREFIX) -> entry.deleteRecursively()
                name.startsWith(CURRENT_TEMP_PREFIX) && name.endsWith(CURRENT_TEMP_SUFFIX) -> entry.delete()
                name.startsWith(VERSION_DIR_PREFIX) && name != keepDirName -> entry.deleteRecursively()
            }
        }

        if (live == null) {
            File(baseDir, CURRENT_POINTER_FILE).delete()
            _modelState.value = OfflineOcrModelState.NotInstalled
        } else {
            _modelState.value = OfflineOcrModelState.Ready(live.second)
        }
    }

    private suspend fun runDownload(token: Uuid) {
        val currentJob = currentCoroutineContext()[Job]
        val stagingDir = File(baseDir, "$STAGING_DIR_PREFIX$token")
        var committed = false

        try {
            if (!baseDir.exists() && !baseDir.mkdirs() && !baseDir.isDirectory) {
                throw StorageException("Failed to create offline OCR storage directory")
            }
            if (!stagingDir.mkdirs() && !stagingDir.isDirectory) {
                throw StorageException("Failed to create offline OCR staging directory")
            }

            var completedBytes = 0L
            for ((fileIndex, spec) in modelFiles.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (!isCurrentOwner(token)) throw CancellationException("Download invalidated")
                val displayFileIndex = fileIndex + 1

                publishStateIfOwner(
                    token,
                    OfflineOcrModelState.Downloading(
                        progress = computeProgress(completedBytes),
                        currentFileIndex = displayFileIndex,
                        totalFiles = modelFiles.size,
                        downloadedBytes = completedBytes,
                        totalBytes = totalExpectedBytes,
                    ),
                )

                downloadFileWithMirrors(
                    token = token,
                    spec = spec,
                    fileIndex = displayFileIndex,
                    completedBytesBeforeFile = completedBytes,
                    stagingDir = stagingDir,
                )
                completedBytes += spec.expectedBytes
            }

            currentCoroutineContext().ensureActive()
            if (!isCurrentOwner(token)) throw CancellationException("Download invalidated")
            publishStateIfOwner(token, OfflineOcrModelState.Verifying)

            writeManifest(stagingDir)
            if (validateInstallDir(stagingDir) == null) {
                throw ChecksumMismatchException("Staged model package failed final verification")
            }

            runtimeMutex.withLock {
                if (!isCurrentOwner(token)) {
                    throw CancellationException("Download invalidated before commit")
                }

                usageGeneration++
                cancelIdleReleaseLocked()
                closeSessionsLocked()

                val targetDirName = "$VERSION_DIR_PREFIX$token"
                val targetDir = File(baseDir, targetDirName)
                if (!stagingDir.renameTo(targetDir)) {
                    throw StorageException("Failed to promote staging directory to $targetDirName")
                }

                try {
                    writeCurrentPointerAtomically(targetDirName)
                } catch (t: Throwable) {
                    targetDir.deleteRecursively()
                    throw StorageException("Failed to swap current model pointer", t)
                }

                committed = true
                synchronized(downloadStateLock) {
                    if (activeDownloadToken == token) {
                        activeDownloadToken = null
                        _modelState.value = OfflineOcrModelState.Ready(totalExpectedBytes)
                    } else if (activeDownloadToken == null) {
                        _modelState.value = OfflineOcrModelState.Ready(totalExpectedBytes)
                    }
                }
                cleanupOldVersionDirsLocked(keepDirName = targetDirName)
            }
        } catch (ce: CancellationException) {
            synchronized(downloadStateLock) {
                if (activeDownloadToken == token) {
                    activeDownloadToken = null
                    _modelState.value = resolveStateFromDisk()
                }
            }
            throw ce
        } catch (t: Throwable) {
            val reason = when (t) {
                is ChecksumMismatchException -> OfflineOcrErrorReason.CHECKSUM_MISMATCH
                is StorageException -> OfflineOcrErrorReason.STORAGE
                else -> OfflineOcrErrorReason.NETWORK
            }
            synchronized(downloadStateLock) {
                if (activeDownloadToken == token) {
                    activeDownloadToken = null
                    _modelState.value = OfflineOcrModelState.Error(
                        reason = reason,
                        detail = t.message?.take(200),
                    )
                }
            }
        } finally {
            if (!committed) {
                stagingDir.deleteRecursively()
            }
            synchronized(downloadStateLock) {
                if (activeDownloadToken == token) {
                    activeDownloadToken = null
                }
                if (downloadJob === currentJob) {
                    downloadJob = null
                }
            }
        }
    }

    private suspend fun downloadFileWithMirrors(
        token: Uuid,
        spec: OfflineOcrModelFileSpec,
        fileIndex: Int,
        completedBytesBeforeFile: Long,
        stagingDir: File,
    ) {
        if (spec.urls.isEmpty()) {
            throw IOException("No download URLs configured for ${spec.localName}")
        }

        var lastError: Throwable? = null
        for ((mirrorIndex, url) in spec.urls.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (!isCurrentOwner(token)) throw CancellationException("Download invalidated")

            val partFile = File(stagingDir, "${spec.localName}.part")
            partFile.delete()
            try {
                downloadSingleUrl(
                    token = token,
                    url = url,
                    spec = spec,
                    fileIndex = fileIndex,
                    completedBytesBeforeFile = completedBytesBeforeFile,
                    partFile = partFile,
                )
                val finalFile = File(stagingDir, spec.localName)
                finalFile.delete()
                if (!partFile.renameTo(finalFile)) {
                    throw StorageException("Failed to rename ${spec.localName}.part")
                }
                return
            } catch (ce: CancellationException) {
                partFile.delete()
                throw ce
            } catch (se: StorageException) {
                partFile.delete()
                throw se
            } catch (t: Throwable) {
                partFile.delete()
                // Call.cancel() surfaces as IOException; abort immediately without touching fallback mirrors.
                if (!currentCoroutineContext().isActive || !isCurrentOwner(token)) {
                    throw CancellationException("Download cancelled", t)
                }
                lastError = t
                Log.w(
                    TAG,
                    "OCR mirror ${mirrorIndex + 1}/${spec.urls.size} failed for ${spec.localName}: ${t.javaClass.simpleName}",
                )
            }
        }
        throw lastError ?: IOException("Failed to download ${spec.localName}")
    }

    private suspend fun downloadSingleUrl(
        token: Uuid,
        url: String,
        spec: OfflineOcrModelFileSpec,
        fileIndex: Int,
        completedBytesBeforeFile: Long,
        partFile: File,
    ) {
        val call = okHttpClient.newCall(Request.Builder().url(url).get().build())
        val cancellationHandle = currentCoroutineContext()[Job]?.invokeOnCompletion {
            call.cancel()
        }
        synchronized(downloadStateLock) {
            if (activeDownloadToken != token) {
                call.cancel()
                throw CancellationException("Download invalidated")
            }
            activeHttpCall = call
        }

        try {
            call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("HTTP ${response.code} for ${spec.localName}")
                }
                val body = response.body
                val declaredLength = body.contentLength()
                if (declaredLength > spec.expectedBytes) {
                    throw ChecksumMismatchException(
                        "${spec.localName} Content-Length $declaredLength exceeds limit ${spec.expectedBytes}",
                    )
                }

                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(DOWNLOAD_BUFFER_BYTES)
                var fileBytesRead = 0L
                var lastEmitBytes = 0L

                body.byteStream().use { input ->
                    FileOutputStream(partFile).use { output ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            if (!isCurrentOwner(token)) throw CancellationException("Download invalidated")

                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue

                            fileBytesRead += read
                            if (fileBytesRead > spec.expectedBytes) {
                                throw ChecksumMismatchException(
                                    "${spec.localName} exceeded expected byte limit ${spec.expectedBytes}",
                                )
                            }

                            try {
                                output.write(buffer, 0, read)
                            } catch (e: IOException) {
                                throw StorageException("Failed writing ${spec.localName}", e)
                            }
                            digest.update(buffer, 0, read)

                            if (
                                fileBytesRead - lastEmitBytes >= PROGRESS_EMIT_INTERVAL_BYTES ||
                                fileBytesRead == spec.expectedBytes
                            ) {
                                lastEmitBytes = fileBytesRead
                                val totalRead = completedBytesBeforeFile + fileBytesRead
                                publishStateIfOwner(
                                    token,
                                    OfflineOcrModelState.Downloading(
                                        progress = computeProgress(totalRead),
                                        currentFileIndex = fileIndex,
                                        totalFiles = modelFiles.size,
                                        downloadedBytes = totalRead,
                                        totalBytes = totalExpectedBytes,
                                    ),
                                )
                            }
                        }

                        try {
                            output.flush()
                            output.fd.sync()
                        } catch (e: IOException) {
                            throw StorageException("Failed syncing ${spec.localName}", e)
                        }
                    }
                }

                if (fileBytesRead != spec.expectedBytes) {
                    throw ChecksumMismatchException(
                        "${spec.localName} size mismatch: expected ${spec.expectedBytes}, got $fileBytesRead",
                    )
                }
                val actualSha256 = digest.digest().toHexLower()
                if (!actualSha256.equals(spec.sha256, ignoreCase = true)) {
                    throw ChecksumMismatchException("${spec.localName} SHA-256 mismatch")
                }
            }
        } finally {
            cancellationHandle?.dispose()
            synchronized(downloadStateLock) {
                if (activeHttpCall === call) {
                    activeHttpCall = null
                }
            }
        }
    }

    private fun writeManifest(stagingDir: File) {
        val manifest = OcrModelManifest(
            packVersion = OfflineOcrModelSpec.PACK_VERSION,
            files = modelFiles.map { spec ->
                OcrModelManifestFile(
                    name = spec.localName,
                    sizeBytes = spec.expectedBytes,
                    sha256 = spec.sha256,
                )
            },
        )
        val payload = manifestJson.encodeToString(OcrModelManifest.serializer(), manifest)
            .toByteArray(Charsets.UTF_8)
        val manifestFile = File(stagingDir, MANIFEST_FILE_NAME)
        try {
            FileOutputStream(manifestFile).use { out ->
                out.write(payload)
                out.flush()
                out.fd.sync()
            }
        } catch (e: IOException) {
            throw StorageException("Failed writing $MANIFEST_FILE_NAME", e)
        }
    }

    private fun writeCurrentPointerAtomically(targetDirName: String) {
        val tmpFile = File(baseDir, "$CURRENT_TEMP_PREFIX${Uuid.random()}$CURRENT_TEMP_SUFFIX")
        try {
            FileOutputStream(tmpFile).use { out ->
                out.write(targetDirName.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            val pointerFile = File(baseDir, CURRENT_POINTER_FILE)
            if (!tmpFile.renameTo(pointerFile)) {
                throw IOException("Failed to rename ${tmpFile.name} to $CURRENT_POINTER_FILE")
            }
        } catch (t: Throwable) {
            tmpFile.delete()
            throw t
        }
    }

    private fun resolveStateFromDisk(): OfflineOcrModelState {
        val live = resolveLiveDir()
        return if (live != null) {
            OfflineOcrModelState.Ready(live.second)
        } else {
            OfflineOcrModelState.NotInstalled
        }
    }

    private fun resolveLiveDir(): Pair<File, Long>? {
        val pointerFile = File(baseDir, CURRENT_POINTER_FILE)
        if (!pointerFile.isFile) return null
        val dirName = try {
            pointerFile.readText(Charsets.UTF_8).trim()
        } catch (_: IOException) {
            return null
        }
        if (!isValidVersionDirName(dirName)) return null
        val dir = File(baseDir, dirName)
        val sizeBytes = validateInstallDir(dir) ?: return null
        return dir to sizeBytes
    }

    private fun validateInstallDir(dir: File): Long? {
        if (!dir.isDirectory) return null
        val manifestFile = File(dir, MANIFEST_FILE_NAME)
        if (!manifestFile.isFile) return null

        val manifest = try {
            manifestJson.decodeFromString(
                OcrModelManifest.serializer(),
                manifestFile.readText(Charsets.UTF_8),
            )
        } catch (_: Throwable) {
            return null
        }

        if (manifest.packVersion != OfflineOcrModelSpec.PACK_VERSION) return null
        if (manifest.files.size != modelFiles.size) return null

        val entriesByName = manifest.files.associateBy { it.name }
        if (entriesByName.size != modelFiles.size) return null

        for (spec in modelFiles) {
            val entry = entriesByName[spec.localName] ?: return null
            if (entry.sizeBytes != spec.expectedBytes) return null
            if (!entry.sha256.equals(spec.sha256, ignoreCase = true)) return null
            val modelFile = File(dir, spec.localName)
            if (!modelFile.isFile || modelFile.length() != spec.expectedBytes) return null
        }
        return totalExpectedBytes
    }

    private fun cleanupOldVersionDirsLocked(keepDirName: String) {
        baseDir.listFiles()?.forEach { entry ->
            if (entry.name.startsWith(VERSION_DIR_PREFIX) && entry.name != keepDirName) {
                entry.deleteRecursively()
            }
        }
    }

    private fun deleteInstalledFilesLocked() {
        File(baseDir, CURRENT_POINTER_FILE).delete()
        baseDir.listFiles()?.forEach { entry ->
            val name = entry.name
            when {
                name.startsWith(VERSION_DIR_PREFIX) -> entry.deleteRecursively()
                name.startsWith(CURRENT_TEMP_PREFIX) && name.endsWith(CURRENT_TEMP_SUFFIX) -> entry.delete()
            }
        }
    }

    private fun isValidVersionDirName(name: String): Boolean =
        name.startsWith(VERSION_DIR_PREFIX) &&
            name.length > VERSION_DIR_PREFIX.length &&
            '/' !in name &&
            '\\' !in name &&
            ".." !in name

    private fun isCurrentOwner(token: Uuid): Boolean =
        synchronized(downloadStateLock) { activeDownloadToken == token }

    private fun publishStateIfOwner(token: Uuid, state: OfflineOcrModelState) {
        synchronized(downloadStateLock) {
            if (activeDownloadToken == token) {
                _modelState.value = state
            }
        }
    }

    private fun computeProgress(downloadedBytes: Long): Float {
        if (totalExpectedBytes <= 0L) return 0f
        return (downloadedBytes.toFloat() / totalExpectedBytes.toFloat()).coerceIn(0f, 1f)
    }

    private fun ensureSessionsLoadedLocked(liveDir: File) {
        if (
            detSession != null &&
            recSession != null &&
            characterList != null &&
            loadedInstallDirName == liveDir.name
        ) {
            return
        }

        closeSessionsLocked()

        val detFile = File(liveDir, OfflineOcrModelSpec.DET_MODEL_FILE)
        val recFile = File(liveDir, OfflineOcrModelSpec.REC_MODEL_FILE)
        val dictFile = File(liveDir, OfflineOcrModelSpec.REC_DICT_FILE)
        val dict = OcrDictParser.parse(dictFile)

        val env = OrtEnvironment.getEnvironment()
        val opts = OrtSession.SessionOptions()
        try {
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            opts.setIntraOpNumThreads(
                minOf(MAX_ORT_THREADS, Runtime.getRuntime().availableProcessors().coerceAtLeast(1)),
            )
            opts.setCPUArenaAllocator(false)
            opts.setMemoryPatternOptimization(false)

            val det = env.createSession(detFile.absolutePath, opts)
            val rec = try {
                env.createSession(recFile.absolutePath, opts)
            } catch (t: Throwable) {
                runCatching { det.close() }
                throw t
            }

            val detIn: String
            val recIn: String
            try {
                detIn = det.inputNames.first()
                recIn = rec.inputNames.first()
            } catch (t: Throwable) {
                runCatching { rec.close() }
                runCatching { det.close() }
                throw t
            }

            ortEnv = env
            detSession = det
            recSession = rec
            detInputName = detIn
            recInputName = recIn
            characterList = dict
            loadedInstallDirName = liveDir.name
        } finally {
            opts.close()
        }
    }

    private suspend fun runRecognitionLocked(bitmap: Bitmap): OcrRecognitionResult {
        val env = checkNotNull(ortEnv)
        val det = checkNotNull(detSession)
        val rec = checkNotNull(recSession)
        val detIn = checkNotNull(detInputName)
        val recIn = checkNotNull(recInputName)
        val dict = checkNotNull(characterList)

        val softwareBitmap = if (bitmap.config == Bitmap.Config.HARDWARE) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
                ?: throw IllegalStateException("Failed to copy hardware bitmap to ARGB_8888")
        } else {
            bitmap
        }

        return try {
            val origW = softwareBitmap.width
            val origH = softwareBitmap.height
            if (origW <= 0 || origH <= 0) {
                return OcrRecognitionResult(emptyList(), "")
            }

            currentCoroutineContext().ensureActive()
            // Each tensor is closed before the next crop overwrites the same direct buffer.
            val buffer = InputBuffer()
            val detInput = preprocessDet(softwareBitmap, buffer)
            val (detOut, detShape) = OnnxTensor.createTensor(
                env,
                detInput.data,
                longArrayOf(1L, 3L, detInput.height.toLong(), detInput.width.toLong()),
            ).use { inTensor ->
                det.run(mapOf(detIn to inTensor)).use { result ->
                    val outTensor = result.get(0) as OnnxTensor
                    val shape = outTensor.info.shape
                    // ORT returns an independent FloatBuffer copy for FLOAT outputs.
                    val fb = outTensor.floatBuffer
                    fb.rewind()
                    val out = if (fb.hasArray() && fb.arrayOffset() == 0 && fb.remaining() == fb.array().size) {
                        fb.array()
                    } else {
                        FloatArray(fb.remaining()).also { fb.get(it) }
                    }
                    out to shape
                }
            }

            if (detShape.size < 4) {
                return OcrRecognitionResult(emptyList(), "")
            }
            val sortedQuads = DbPostProcessor.process(
                pred = detOut,
                predHeight = detShape[2].toInt(),
                predWidth = detShape[3].toInt(),
                originalHeight = origH,
                originalWidth = origW,
            )
            if (sortedQuads.isEmpty()) {
                return OcrRecognitionResult(emptyList(), "")
            }

            val blocks = ArrayList<OcrTextBlock>(sortedQuads.size)
            var rowBuffer: FloatArray? = null

            for (quad in sortedQuads) {
                currentCoroutineContext().ensureActive()
                val crop = QuadTextCrop.crop(softwareBitmap, quad) ?: continue
                try {
                    val recInput = preprocessRecSingle(crop, buffer)
                    val decoded = OnnxTensor.createTensor(
                        env,
                        recInput.data,
                        longArrayOf(1L, 3L, REC_FIXED_HEIGHT.toLong(), recInput.width.toLong()),
                    ).use { inTensor ->
                        rec.run(mapOf(recIn to inTensor)).use { result ->
                            val outTensor = result.get(0) as OnnxTensor
                            val rShape = outTensor.info.shape
                            val numClasses = if (rShape.size >= 3) rShape[2].toInt() else 0
                            val existingRow = rowBuffer
                            val activeRow = if (numClasses > 0 && (existingRow == null || existingRow.size < numClasses)) {
                                FloatArray(numClasses).also { rowBuffer = it }
                            } else {
                                existingRow
                            }
                            decodeRecognition(outTensor, rShape, dict, activeRow)
                        }
                    }

                    if (decoded != null) {
                        blocks.add(
                            OcrTextBlock(
                                text = decoded.text,
                                confidence = decoded.confidence,
                                left = quad.minOf { it.x },
                                top = quad.minOf { it.y },
                                right = quad.maxOf { it.x },
                                bottom = quad.maxOf { it.y },
                                quad = quad,
                            ),
                        )
                    }
                } finally {
                    crop.recycle()
                }
            }

            OcrRecognitionResult(
                blocks = blocks,
                joinedText = BoxSorter.joinOcrLines(blocks),
            )
        } finally {
            if (softwareBitmap !== bitmap) {
                softwareBitmap.recycle()
            }
        }
    }

    // ORT 1.21.1 copies the whole prediction matrix in getFloatBuffer(). Its internal CPU
    // view is only valid while the enclosing Result is open, so decode it synchronously here.
    private val recognitionView by lazy {
        try {
            OnnxTensor::class.java.getDeclaredMethod("getBuffer").apply { isAccessible = true }
        } catch (_: Exception) {
            null
        }
    }

    private fun decodeRecognition(
        tensor: OnnxTensor,
        shape: LongArray,
        dictionary: List<String>,
        row: FloatArray?,
    ): CtcDecodeResult? {
        val getter = recognitionView
        val view = if (getter != null && shape.size == 3 && tensor.info.type == OnnxJavaType.FLOAT) {
            try {
                val bytes = getter.invoke(tensor) as? ByteBuffer
                if (bytes != null && bytes.isDirect && bytes.order() == ByteOrder.nativeOrder() &&
                    bytes.remaining().toLong() == tensor.info.numElements * Float.SIZE_BYTES
                ) {
                    bytes.asFloatBuffer()
                } else null
            } catch (e: InvocationTargetException) {
                throw e.targetException
            } catch (_: IllegalAccessException) {
                // A runtime that cannot expose this view still supports its public copying reader.
                null
            }
        } else null
        return CtcDecoder.decode(view ?: tensor.floatBuffer, shape, dictionary, row)
    }

    private fun scheduleIdleReleaseLocked(targetGeneration: Long) {
        idleReleaseJob?.cancel()
        if (detSession == null && recSession == null && characterList == null) {
            idleReleaseJob = null
            return
        }
        // Launched on long-lived runtimeScope so a cancelled caller still schedules release.
        idleReleaseJob = runtimeScope.launch(Dispatchers.Default) {
            delay(idleReleaseDelayMs)
            runtimeMutex.withLock {
                if (usageGeneration == targetGeneration) {
                    closeSessionsLocked()
                }
            }
        }
    }

    private fun cancelIdleReleaseLocked() {
        idleReleaseJob?.cancel()
        idleReleaseJob = null
    }

    private fun closeSessionsLocked() {
        leaseTracker.onSessionsClosedLocked()
        try {
            detSession?.close()
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to close OCR detection session", t)
        } finally {
            detSession = null
        }
        try {
            recSession?.close()
        } catch (t: Throwable) {
            Log.w(TAG, "Failed to close OCR recognition session", t)
        } finally {
            recSession = null
        }
        detInputName = null
        recInputName = null
        characterList = null
        loadedInstallDirName = null
    }

    private class InputBuffer {
        private var tensor: FloatBuffer? = null
        private var pixels = IntArray(0)
        private var slab = FloatArray(0)

        inline fun fill(
            source: Bitmap,
            width: Int,
            height: Int,
            normalize: (IntArray, FloatArray, Int) -> Unit,
        ): FloatBuffer {
            val area = width * height
            val required = 3 * area
            val data = tensor?.takeIf { it.capacity() >= required }
                ?: ByteBuffer.allocateDirect(required * Float.SIZE_BYTES)
                    .order(ByteOrder.nativeOrder()).asFloatBuffer().also { tensor = it }
            val cursor: Buffer = data
            cursor.clear()
            cursor.limit(required)
            val rows = minOf(16, height)
            val stripe = width * rows
            if (pixels.size < stripe) {
                pixels = IntArray(stripe)
                slab = FloatArray(3 * stripe)
            }
            val scaled = if (source.width == width && source.height == height) {
                source
            } else {
                Bitmap.createScaledBitmap(source, width, height, true)
            }
            try {
                // Each stripe is planar. Use bulk copies instead of direct-buffer writes per pixel.
                for (y in 0 until height step rows) {
                    val lines = minOf(rows, height - y)
                    val count = width * lines
                    scaled.getPixels(pixels, 0, width, 0, y, width, lines)
                    normalize(pixels, slab, count)
                    for (plane in 0..2) {
                        cursor.position(plane * area + y * width)
                        data.put(slab, plane * count, count)
                    }
                }
            } finally {
                if (scaled !== source) scaled.recycle()
            }
            cursor.rewind()
            return data
        }
    }

    private fun preprocessDet(bitmap: Bitmap, buffer: InputBuffer): DetInput {
        val origW = bitmap.width
        val origH = bitmap.height
        val maxOrig = maxOf(origW, origH)
        val ratio = if (maxOrig > DET_MAX_SIDE) DET_MAX_SIDE.toDouble() / maxOrig.toDouble() else 1.0
        val newW = maxOf(roundHalfToEven((origW * ratio) / 32.0) * 32, 32)
        val newH = maxOf(roundHalfToEven((origH * ratio) / 32.0) * 32, 32)

        // PP-OCRv6 det expects BGR channel order with ImageNet normalization.
        val s0 = 1f / (255f * 0.229f)
        val s1 = 1f / (255f * 0.224f)
        val s2 = 1f / (255f * 0.225f)
        val o0 = 0.485f / 0.229f
        val o1 = 0.456f / 0.224f
        val o2 = 0.406f / 0.225f
        val data = buffer.fill(bitmap, newW, newH) { pixels, values, area ->
            val plane2 = 2 * area
            for (i in 0 until area) {
                val p = pixels[i]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                values[i] = b * s0 - o0
                values[area + i] = g * s1 - o1
                values[plane2 + i] = r * s2 - o2
            }
        }
        return DetInput(data = data, height = newH, width = newW)
    }

    private fun preprocessRecSingle(crop: Bitmap, buffer: InputBuffer): RecInput {
        val h = crop.height
        val w = crop.width
        val aspect = if (h > 0) w.toDouble() / h.toDouble() else 1.0
        val newW = ceil(REC_FIXED_HEIGHT * aspect).toInt().coerceIn(1, REC_MAX_WIDTH)

        // PP-OCRv6 rec expects RGB channel order normalized to [-1, 1].
        val data = buffer.fill(crop, newW, REC_FIXED_HEIGHT) { pixels, values, area ->
            val plane2 = 2 * area
            for (i in 0 until area) {
                val p = pixels[i]
                val r = (p ushr 16) and 0xFF
                val g = (p ushr 8) and 0xFF
                val b = p and 0xFF
                values[i] = r / 127.5f - 1.0f
                values[area + i] = g / 127.5f - 1.0f
                values[plane2 + i] = b / 127.5f - 1.0f
            }
        }
        return RecInput(data = data, width = newW)
    }

    private data class DetInput(
        val data: FloatBuffer,
        val height: Int,
        val width: Int,
    )

    private data class RecInput(
        val data: FloatBuffer,
        val width: Int,
    )

    @Serializable
    private data class OcrModelManifest(
        val packVersion: String,
        val files: List<OcrModelManifestFile>,
    )

    @Serializable
    private data class OcrModelManifestFile(
        val name: String,
        val sizeBytes: Long,
        val sha256: String,
    )

    private class ChecksumMismatchException(message: String) : IOException(message)
    private class StorageException(message: String, cause: Throwable? = null) : IOException(message, cause)

    companion object {
        const val DEFAULT_STORAGE_DIR = "offline_ocr"
        const val DEFAULT_IDLE_RELEASE_DELAY_MS = 30_000L

        internal const val CURRENT_POINTER_FILE = "current.txt"
        internal const val MANIFEST_FILE_NAME = "manifest.json"
        internal const val VERSION_DIR_PREFIX = "v1-"
        internal const val STAGING_DIR_PREFIX = "staging-"
        internal const val CURRENT_TEMP_PREFIX = "current-"
        internal const val CURRENT_TEMP_SUFFIX = ".tmp"

        private const val DET_MAX_SIDE = 960
        private const val REC_FIXED_HEIGHT = 48
        private const val REC_MAX_WIDTH = 3200
        private const val MAX_ORT_THREADS = 4
        private const val DOWNLOAD_BUFFER_BYTES = 32 * 1024
        private const val PROGRESS_EMIT_INTERVAL_BYTES = 64 * 1024L

        private val manifestJson = Json {
            ignoreUnknownKeys = true
        }
    }
}

private fun ByteArray.toHexLower(): String {
    val hexChars = "0123456789abcdef"
    val out = CharArray(size * 2)
    for (i in indices) {
        val v = this[i].toInt() and 0xFF
        out[i * 2] = hexChars[v ushr 4]
        out[i * 2 + 1] = hexChars[v and 0x0F]
    }
    return String(out)
}

/**
 * Lock-coordinated owner lease tracker preventing mid-inference stop leaks while protecting
 * newer manual Screenshot Translate sessions from being closed by a stale AutoWatch stop (B7).
 */
internal class OcrLeaseTracker {
    private val nextWatchToken = AtomicLong(1L)
    private val endedWatchTokens = ConcurrentHashMap.newKeySet<Long>()

    // Guarded by caller's runtimeMutex
    private var lastOwnerToken: Long = MANUAL_OWNER_TOKEN

    fun beginWatch(): Long = nextWatchToken.getAndIncrement()

    fun markWatchEnded(watchToken: Long) {
        if (watchToken != MANUAL_OWNER_TOKEN) {
            endedWatchTokens.add(watchToken)
        }
    }

    fun isWatchAlreadyEnded(ownerToken: Long): Boolean =
        ownerToken != MANUAL_OWNER_TOKEN && ownerToken in endedWatchTokens

    fun recordUsageStartLocked(ownerToken: Long) {
        lastOwnerToken = ownerToken
    }

    fun shouldCloseImmediatelyOnExitLocked(ownerToken: Long): Boolean {
        if (ownerToken == MANUAL_OWNER_TOKEN) return false
        if (ownerToken in endedWatchTokens && lastOwnerToken == ownerToken) {
            endedWatchTokens.remove(ownerToken)
            return true
        }
        return false
    }

    fun consumeImmediateReleaseOnStopLocked(watchToken: Long): Boolean {
        if (watchToken == MANUAL_OWNER_TOKEN) return false
        val stillOwner = lastOwnerToken == watchToken
        endedWatchTokens.remove(watchToken)
        return stillOwner
    }

    fun onSessionsClosedLocked() {
        lastOwnerToken = MANUAL_OWNER_TOKEN
    }

    companion object {
        const val MANUAL_OWNER_TOKEN = 0L
    }
}
