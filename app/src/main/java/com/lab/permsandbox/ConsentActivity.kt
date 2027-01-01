package com.lab.permsandbox

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts

/**
 * Transparent one-shot activity launched by CenterPromptActivity's button.
 * It requests MediaProjection consent, starts ScreenStreamService on approval,
 * and returns RESULT_OK so the center prompt can close. On denial or dismissal
 * it returns RESULT_CANCELED and schedules the prompt re-show.
 */
class ConsentActivity : ComponentActivity() {

    private var handled = false

    private val captureLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (handled) return@registerForActivityResult
        handled = true
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            BootReceiver.cancelStandbyRetry(this)
            val signalingUrl = AppPrefs.signalingUrl(this)
            val roomId = AppPrefs.roomId(this)
            try {
                ScreenStreamService.start(this, result.resultCode, data, signalingUrl, roomId)
                Log.i(TAG, "MediaProjection granted; ScreenStreamService start requested")
                setResult(Activity.RESULT_OK)
            } catch (e: Exception) {
                Log.e(TAG, "Failed to start ScreenStreamService", e)
                setResult(Activity.RESULT_CANCELED)
                BootReceiver.scheduleStandbyRetry(this)
            }
        } else {
            Log.i(TAG, "Screen capture consent not granted")
            setResult(Activity.RESULT_CANCELED)
            BootReceiver.scheduleStandbyRetry(this)
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            handled = true
            setResult(Activity.RESULT_CANCELED)
            finish()
            return
        }
        val manager = getSystemService(MediaProjectionManager::class.java)
        if (manager == null) {
            handled = true
            setResult(Activity.RESULT_CANCELED)
            BootReceiver.scheduleStandbyRetry(this)
            finish()
            return
        }
        try {
            captureLauncher.launch(manager.createScreenCaptureIntent())
        } catch (e: Exception) {
            handled = true
            Log.e(TAG, "Failed to launch MediaProjection consent", e)
            setResult(Activity.RESULT_CANCELED)
            BootReceiver.scheduleStandbyRetry(this)
            finish()
        }
    }

    override fun onDestroy() {
        if (!handled && !isChangingConfigurations) {
            BootReceiver.scheduleStandbyRetry(this)
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "ConsentActivity"
        const val ACTION_START_CONSENT = "com.lab.permsandbox.action.START_CONSENT"
    }
}
