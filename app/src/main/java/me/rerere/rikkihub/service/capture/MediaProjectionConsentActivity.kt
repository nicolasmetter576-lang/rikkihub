package me.rerere.rikkihub.service.capture

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * Single-purpose translucent Activity hosted in its own task (`taskAffinity=""`) so requesting
 * MediaProjection consent over an external app never drags `RouteActivity` to the foreground.
 */
class MediaProjectionConsentActivity : AppCompatActivity() {
    private var requestId: String? = null
    private var pickerLaunched: Boolean = false
    private var resultReported: Boolean = false

    private val consentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        resultReported = true
        val id = requestId
        val data = result.data
        if (id != null && result.resultCode == Activity.RESULT_OK && data != null) {
            if (MediaProjectionHub.onConsentGranted(id, result.resultCode, data)) {
                val continuous = MediaProjectionHub.modeFor(id) == ProjectionMode.CONTINUOUS
                val serviceIntent = ScreenshotProjectionService.createStartIntent(this, id, continuous = continuous)
                val started = runCatching {
                    ContextCompat.startForegroundService(this, serviceIntent)
                }.isSuccess
                if (!started) {
                    MediaProjectionHub.onServiceStartFailed(id)
                }
            }
        } else if (id != null) {
            MediaProjectionHub.onConsentCancelled(id)
        }
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestId = savedInstanceState?.getString(KEY_REQUEST_ID)
            ?: intent?.getStringExtra(EXTRA_REQUEST_ID)
        pickerLaunched = savedInstanceState?.getBoolean(KEY_PICKER_LAUNCHED, false) ?: false

        val id = requestId
        if (id == null || !MediaProjectionHub.onActivityCreated(id)) {
            resultReported = true
            finish()
            return
        }

        if (!pickerLaunched) {
            pickerLaunched = true
            val manager = getSystemService(MediaProjectionManager::class.java)
            if (manager == null) {
                resultReported = true
                MediaProjectionHub.onConsentUnavailable(id)
                finish()
                return
            }
            val launchOk = runCatching {
                consentLauncher.launch(manager.createScreenCaptureIntent())
            }.isSuccess
            if (!launchOk) {
                resultReported = true
                MediaProjectionHub.onConsentUnavailable(id)
                finish()
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_REQUEST_ID, requestId)
        outState.putBoolean(KEY_PICKER_LAUNCHED, pickerLaunched)
    }

    override fun onDestroy() {
        val id = requestId
        if (isFinishing && id != null) {
            if (!resultReported) {
                MediaProjectionHub.onConsentCancelled(id)
            }
            MediaProjectionHub.onActivityFinished(id)
        }
        super.onDestroy()
    }

    companion object {
        private const val EXTRA_REQUEST_ID = "me.rerere.rikkihub.extra.PROJECTION_REQUEST_ID"
        private const val KEY_REQUEST_ID = "projection_request_id"
        private const val KEY_PICKER_LAUNCHED = "projection_picker_launched"

        internal fun createLaunchIntent(context: Context, requestId: String): Intent =
            Intent(context, MediaProjectionConsentActivity::class.java).apply {
                addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_MULTIPLE_TASK or
                        Intent.FLAG_ACTIVITY_NO_ANIMATION,
                )
                putExtra(EXTRA_REQUEST_ID, requestId)
            }
    }
}
