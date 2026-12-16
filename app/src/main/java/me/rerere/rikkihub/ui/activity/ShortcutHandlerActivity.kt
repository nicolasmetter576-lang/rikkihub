package me.rerere.rikkihub.ui.activity

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.core.net.toUri
import me.rerere.rikkihub.BuildConfig
import me.rerere.rikkihub.RouteActivity
import java.io.File
import kotlin.uuid.Uuid

class ShortcutHandlerActivity : ComponentActivity() {
    private var photoURI: Uri? = null

    private val requestPermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { isGranted ->
        if (isGranted) {
            launchCamera()
        } else {
            finish()
        }
    }

    private val takePictureLauncher = registerForActivityResult(ActivityResultContracts.TakePicture()) { success ->
        if (success) {
            photoURI?.let {
                val intent = Intent(this, RouteActivity::class.java).apply {
                    action = Intent.ACTION_SEND
                    putExtra(Intent.EXTRA_STREAM, it.toString())
                }
                startActivity(intent)
            }
        } else {
            photoURI?.let { contentResolver.delete(it, null, null) }
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) {
            requestPermissionLauncher.launch(Manifest.permission.CAMERA)
        } else {
            photoURI = savedInstanceState.getString("cameraUri")?.toUri()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString("cameraUri", photoURI?.toString())
        super.onSaveInstanceState(outState)
    }

    private fun launchCamera() {
        val imageFile = File(cacheDir, "shortcut_camera_${Uuid.random()}.jpg")
        photoURI = FileProvider.getUriForFile(this, "${BuildConfig.APPLICATION_ID}.fileprovider", imageFile)
        photoURI?.let {
            takePictureLauncher.launch(it)
        } ?: finish()
    }
}
