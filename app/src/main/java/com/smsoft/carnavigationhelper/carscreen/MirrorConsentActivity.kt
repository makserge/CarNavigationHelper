package com.smsoft.carnavigationhelper.carscreen

import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat

/** Invisible: Android hands out a screen capture only as an activity result. */
class MirrorConsentActivity : ComponentActivity() {
    private val consent = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val data = result.data
        if (result.resultCode == RESULT_OK && data != null) {
            try {
                ContextCompat.startForegroundService(this, ScreenMirrorService.intent(this, result.resultCode, data))
            } catch (e: Exception) {
                Log.w("ScreenMirror", "Could not start the capture service", e)
                ScreenMirror.startFailed()
            }
        } else {
            ScreenMirror.startFailed()
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return // the running request delivers its result to this new instance
        val manager = getSystemService(MediaProjectionManager::class.java)
        consent.launch(
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                // The whole screen, not one app
                manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            } else {
                manager.createScreenCaptureIntent()
            },
        )
    }
}
