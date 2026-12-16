package me.rerere.rikkihub.ui.components.ai

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.core.content.FileProvider
import me.rerere.rikkihub.ui.components.ui.toast.ToastType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.rerere.rikkihub.R
import me.rerere.rikkihub.data.datastore.Settings
import me.rerere.rikkihub.data.files.FilesManager
import me.rerere.rikkihub.ui.components.ui.permission.PermissionCamera
import me.rerere.rikkihub.ui.components.ui.permission.PermissionManager
import me.rerere.rikkihub.ui.components.ui.permission.rememberPermissionState
import me.rerere.rikkihub.ui.context.LocalNavController
import me.rerere.rikkihub.ui.context.LocalToaster
import me.rerere.rikkihub.ui.pages.files.FileManagerPicks
import me.rerere.rikkihub.Screen
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.core.net.toUri
import me.rerere.rikkihub.data.model.localFileUrls
import java.io.Serializable
import me.rerere.rikkihub.ui.hooks.ChatInputState
import org.koin.compose.koinInject
import java.io.File
import java.io.IOException
import kotlin.uuid.Uuid
import androidx.compose.runtime.remember
import me.rerere.rikkihub.ui.components.sketch.SketchResult
import me.rerere.rikkihub.ui.components.sketch.SketchDialog

internal data class ChatAttachmentPickerActions(
    val onTakePicture: () -> Unit,
    val onPickImage: () -> Unit,
    val onPickVideo: () -> Unit,
    val onPickAudio: () -> Unit,
    val onPickFile: () -> Unit,
    val onSketch: () -> Unit,
)

private data class AttachmentRequest(
    val recipient: String,
    val type: String,
    val id: String = Uuid.random().toString(),
) : Serializable

@Composable
internal fun rememberChatAttachmentPickerActions(
    inputState: ChatInputState,
    setting: Settings,
    owner: ViewModel,
    recipient: String?,
    onAttachmentAdded: () -> Unit,
): ChatAttachmentPickerActions {
    val context = LocalContext.current
    val navController = LocalNavController.current
    val fileManagerPicks: FileManagerPicks = koinInject()
    val resources = LocalResources.current
    val toaster = LocalToaster.current
    val filesManager: FilesManager = koinInject()
    val scope = rememberCoroutineScope()
    val cameraPermission = rememberPermissionState(PermissionCamera)
    PermissionManager(permissionState = cameraPermission)

    val latestRecipient by rememberUpdatedState(recipient)
    val latestAdded by rememberUpdatedState(onAttachmentAdded)
    var external by rememberSaveable { mutableStateOf<AttachmentRequest?>(null) }
    var cropping by rememberSaveable { mutableStateOf<AttachmentRequest?>(null) }
    var manager by rememberSaveable { mutableStateOf<AttachmentRequest?>(null) }

    fun matches(request: AttachmentRequest): Boolean {
        if (request.recipient == latestRecipient) return true
        toaster.show(resources.getString(R.string.tablet_picker_changed), type = ToastType.Warning)
        return false
    }

    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val requests = fileManagerPicks.chat
    manager?.let { target ->
        LaunchedEffect(target, lifecycle) {
            lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
                val parts = requests.await(target.id)
                if (manager == target) manager = null
                if (parts == null) return@repeatOnLifecycle
                if (matches(target)) {
                    inputState.messageContent += parts
                    latestAdded()
                } else filesManager.deleteChatFiles(parts.localFileUrls().map { it.toUri() })
            }
        }
    }

    suspend fun attach(request: AttachmentRequest, copy: suspend () -> List<Uri>) {
        if (!matches(request)) return
        var copied = emptyList<Uri>()
        var accepted = false
        try {
            withContext(Dispatchers.IO) { copied = copy() }
            if (copied.isEmpty()) throw IOException(resources.getString(R.string.chat_crop_save_failed))
            if (!matches(request)) return
            when (request.type) {
                "audio/*" -> inputState.addAudios(copied)
                "video/*" -> inputState.addVideos(copied)
                else -> inputState.addImages(copied)
            }
            accepted = true
            latestAdded()
        } finally {
            if (!accepted && copied.isNotEmpty()) filesManager.deleteChatFiles(copied)
        }
    }

    fun addSelection(request: AttachmentRequest, copy: suspend () -> List<Uri>) {
        scope.launch {
            try {
                attach(request, copy)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                toaster.show(error.message ?: resources.getString(R.string.chat_crop_save_failed), type = ToastType.Error)
            }
        }
    }

    val launchCrop = useCropLauncher(onCroppedImageReady = { uri ->
        val target = cropping
        if (target != null) {
            attach(target) { filesManager.createChatFilesByContents(listOf(uri)) }
            if (cropping == target) cropping = null
        }
    })
    var cameraOutputUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    var cameraOutputFile by rememberSaveable { mutableStateOf<File?>(null) }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { successful ->
        val request = external?.takeIf { it.type == "camera" } ?: return@rememberLauncherForActivityResult
        external = null
        val captured = cameraOutputUri
        val temporary = cameraOutputFile
        cameraOutputFile = null
        cameraOutputUri = null
        if (successful && captured != null && matches(request) && !setting.displaySetting.skipCropImage) {
            cropping = request
            launchCrop(captured, temporary)
        } else {
            scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    if (successful && captured != null) {
                        attach(request) { filesManager.createChatFilesByContents(listOf(captured)) }
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    toaster.show(error.message ?: resources.getString(R.string.chat_crop_save_failed), type = ToastType.Error)
                } finally {
                    withContext(NonCancellable + Dispatchers.IO) {
                        deleteOwnedCameraFile(context.cacheDir, temporary?.path)
                    }
                }
            }
        }
    }
    val mediaPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        val request = external?.takeIf { it.type != "camera" } ?: return@rememberLauncherForActivityResult
        external = null
        if (uris.isEmpty() || !matches(request)) return@rememberLauncherForActivityResult
        if (request.type == "image/*" && !setting.displaySetting.skipCropImage && uris.size == 1) {
            cropping = request
            launchCrop(uris.single(), null)
        } else addSelection(request) { filesManager.createChatFilesByContents(uris) }
    }

    fun launch(type: String) {
        if (external != null || recipient == null) return
        external = AttachmentRequest(recipient, type)
        try {
            if (type == "camera") {
                cameraOutputFile = context.cacheDir.resolve("camera_${Uuid.random()}.jpg")
                cameraOutputUri = FileProvider.getUriForFile(
                    context, "${context.packageName}.fileprovider", cameraOutputFile!!
                )
                cameraLauncher.launch(cameraOutputUri!!)
            } else mediaPicker.launch(type)
        } catch (error: Exception) {
            external = null
            deleteOwnedCameraFile(context.cacheDir, cameraOutputFile?.path)
            cameraOutputFile = null
            cameraOutputUri = null
            throw error
        }
    }

    var sketch by remember { mutableStateOf<AttachmentRequest?>(null) }
    sketch?.let { request ->
        SketchDialog(
            onDismiss = { sketch = null },
            onConfirm = { result ->
                sketch = null
                addSelection(request) { listOfNotNull(filesManager.createChatFileBySketch(result)) }
            },
        )
    }
    return ChatAttachmentPickerActions(
        onTakePicture = {
            if (cameraPermission.allRequiredPermissionsGranted) launch("camera")
            else cameraPermission.requestPermissions()
        },
        onPickImage = { launch("image/*") },
        onPickVideo = { launch("video/*") },
        onPickAudio = { launch("audio/*") },
        onPickFile = {
            if (recipient != null) {
                val id = requests.open()
                owner.addCloseable("chat-attachments") {
                    requests.take(id)?.let { parts ->
                        filesManager.deleteChatFiles(parts.localFileUrls().map { it.toUri() })
                    }
                }
                manager = AttachmentRequest(recipient, "file", id)
                navController.navigate(Screen.FileManager(pickRequest = id))
            }
        },
        onSketch = { if (recipient != null) sketch = AttachmentRequest(recipient, "sketch") },
    )
}

/** 把画板的结果存成聊天附件。编码在 IO 线程上做 */
internal suspend fun FilesManager.createChatFileBySketch(result: SketchResult): Uri? = withContext(Dispatchers.IO) {
    createChatFilesByByteArrays(
        byteArrays = listOf(result.encode()),
        displayName = "sketch.${result.extension}",
        mimeType = result.mimeType,
    ).firstOrNull()
}
