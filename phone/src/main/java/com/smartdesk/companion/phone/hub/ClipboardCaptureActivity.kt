package com.smartdesk.companion.phone.hub

import android.os.Bundle
import androidx.activity.ComponentActivity

/**
 * Brief transparent foreground activity used to legally read the Android clipboard on API 29+
 * when triggered by:
 * - Quick Settings tile ("Send clipboard")
 * - Persistent notification action ("Send clipboard")
 * - Opt-in READ_LOGS background copy detector
 *
 * Waits for `onWindowFocusChanged(true)` (required by Android 10+ clipboard access rules),
 * captures & sends the clipboard with sensitive/size/echo filtering, and finishes immediately.
 */
class ClipboardCaptureActivity : ComponentActivity() {

    private var captured = false
    private var explicitUserAction = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        explicitUserAction = intent?.getBooleanExtra(EXTRA_EXPLICIT_USER_ACTION, true) ?: true
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && !captured) {
            captured = true
            PhoneClipboardSyncManager.captureAndSendCurrentClipboard(
                context = applicationContext,
                explicitUserAction = explicitUserAction
            )
            finish()
        }
    }

    companion object {
        const val EXTRA_EXPLICIT_USER_ACTION = "extra_explicit_user_action"
    }
}
