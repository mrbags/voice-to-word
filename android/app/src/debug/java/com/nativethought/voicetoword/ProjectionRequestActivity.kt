// Part of Voice-to-Word Transcriber. GPLv3 or later; see the LICENSE file.
//
// Debug builds only. Shows Android's "Start recording?" consent prompt and
// keeps the answer, so the automated test can start "Phone audio" without
// going through the main screen.

package com.nativethought.voicetoword

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle

class ProjectionRequestActivity : Activity() {
    companion object {
        @Volatile var resultCode: Int? = null
        @Volatile var resultData: Intent? = null
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val intent = if (Build.VERSION.SDK_INT >= 34)
            mpm.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        else mpm.createScreenCaptureIntent()
        @Suppress("DEPRECATION")
        startActivityForResult(intent, 1)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, code: Int, data: Intent?) {
        super.onActivityResult(requestCode, code, data)
        resultData = data
        resultCode = code
        finish()
    }
}
