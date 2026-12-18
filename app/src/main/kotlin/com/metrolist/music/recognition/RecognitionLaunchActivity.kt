package com.metrolist.music.recognition

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import androidx.core.content.ContextCompat
import com.metrolist.music.MainActivity

class RecognitionLaunchActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleRecognitionLaunch()
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handleRecognitionLaunch()
    }

    private fun handleRecognitionLaunch() {
        if (hasRecordPermission()) {
            if (wantsInternalAudio() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                requestProjection()
            } else {
                startRecognitionService()
                finish()
            }
        } else {
            // Ask from this transparent activity so the app itself never opens.
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQUEST_RECORD_AUDIO)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray,
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_RECORD_AUDIO) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                if (wantsInternalAudio() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    requestProjection()
                    return
                }
                startRecognitionService()
            } else {
                // Denied for good ("don't ask again"): only then fall back to the app's permission flow.
                if (!shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) {
                    openRecognitionPermissionFlow()
                }
            }
            finish()
        }
    }

    private fun wantsInternalAudio() = intent?.getBooleanExtra(EXTRA_INTERNAL_AUDIO, false) == true

    // Android asks for screen-capture consent every time; the audio is the only thing we use.
    private fun requestProjection() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        @Suppress("DEPRECATION")
        startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_PROJECTION)
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_PROJECTION && resultCode == RESULT_OK && data != null) {
            val serviceIntent = Intent(this, RecognitionForegroundService::class.java)
                .putExtra(RecognitionForegroundService.EXTRA_PROJECTION_RESULT_CODE, resultCode)
                .putExtra(RecognitionForegroundService.EXTRA_PROJECTION_DATA, data)
            startForegroundService(serviceIntent)
        }
        finish()
    }

    private fun hasRecordPermission(): Boolean {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun openRecognitionPermissionFlow() {
        val intent =
            Intent(this, MainActivity::class.java).apply {
                action = MainActivity.ACTION_RECOGNITION
                putExtra(MainActivity.EXTRA_AUTO_START_RECOGNITION, true)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
        startActivity(intent)
    }

    private fun startRecognitionService() {
        if (!hasRecordPermission()) return

        val serviceIntent = Intent(this, RecognitionForegroundService::class.java)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(serviceIntent)
        } else {
            startService(serviceIntent)
        }
    }

    companion object {
        const val EXTRA_INTERNAL_AUDIO = "recognition_internal_audio"
        private const val REQUEST_RECORD_AUDIO = 4101
        private const val REQUEST_PROJECTION = 4102
    }
}
