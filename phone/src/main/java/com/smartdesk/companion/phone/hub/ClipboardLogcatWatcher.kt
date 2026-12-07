package com.smartdesk.companion.phone.hub

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import com.smartdesk.companion.shared.PerformanceStorageAndCacheManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedReader
import java.io.InputStreamReader

/**
 * Optional Tier-2 background clipboard copy detector using `android.permission.READ_LOGS`
 * (granted once via `adb shell pm grant com.smartdesk.companion.phone android.permission.READ_LOGS`).
 *
 * Security & privacy constraints:
 * - Off by default; runs ONLY when READ_LOGS is granted AND the user explicitly enables the switch.
 * - Filters logcat tightly to clipboard system tags (`ClipboardService:I ClipboardManager:I *:S`).
 * - NEVER logs or persists any line read from logcat.
 * - Debounces triggers and launches [ClipboardCaptureActivity] briefly to read the clip legitimately.
 */
class ClipboardLogcatWatcher(
    private val context: Context,
    private val scope: CoroutineScope
) {
    private var watchJob: Job? = null
    @Volatile
    private var activeProcess: Process? = null

    fun refreshState() {
        val prefs = HubPreferences(context)
        val shouldRun = prefs.isPaired() &&
            prefs.isClipboardAutoSyncEnabled() &&
            prefs.isReadLogsClipboardAutoSendEnabled() &&
            PhoneClipboardSyncManager.isReadLogsGranted(context)

        if (shouldRun) {
            if (watchJob?.isActive != true) {
                startInternal()
            }
        } else {
            stop()
        }
    }

    fun stop() {
        watchJob?.cancel()
        watchJob = null
        runCatching { activeProcess?.destroy() }
        activeProcess = null
    }

    private fun startInternal() {
        stop()
        watchJob = scope.launch(Dispatchers.IO) {
            var lastTriggerElapsedMs = 0L
            while (isActive) {
                val prefs = HubPreferences(context)
                if (!prefs.isPaired() ||
                    !prefs.isClipboardAutoSyncEnabled() ||
                    !prefs.isReadLogsClipboardAutoSendEnabled() ||
                    !PhoneClipboardSyncManager.isReadLogsGranted(context)
                ) {
                    break
                }
                if (PerformanceStorageAndCacheManager.isPerformanceModeEnabled(context)) {
                    delay(5_000L)
                    continue
                }

                try {
                    val proc = ProcessBuilder(
                        "logcat",
                        "-v", "brief",
                        "-T", "1",
                        "ClipboardService:I",
                        "ClipboardManager:I",
                        "*:S"
                    ).redirectErrorStream(false).start()
                    activeProcess = proc

                    BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                        while (isActive) {
                            val line = reader.readLine() ?: break
                            if (PerformanceStorageAndCacheManager.isPerformanceModeEnabled(context)) {
                                continue
                            }
                            if (matchesCopyEvent(line)) {
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastTriggerElapsedMs >= DEBOUNCE_MS) {
                                    lastTriggerElapsedMs = now
                                    triggerForegroundCapture()
                                }
                            }
                        }
                    }
                    proc.destroy()
                } catch (_: Exception) {
                    // Do not log logcat errors or output
                } finally {
                    activeProcess = null
                }
                delay(5_000L)
            }
        }
    }

    private fun matchesCopyEvent(line: String): Boolean {
        val lower = line.lowercase()
        // Ignore our own package's writes to avoid waking on laptop->phone apply
        if (lower.contains(context.packageName.lowercase())) return false
        return lower.contains("setprimaryclip") ||
            lower.contains("clip changed") ||
            lower.contains("clipboard") && lower.contains("copy")
    }

    private fun triggerForegroundCapture() {
        runCatching {
            val intent = Intent(context.applicationContext, ClipboardCaptureActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_NO_ANIMATION or
                    Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS
                putExtra(ClipboardCaptureActivity.EXTRA_EXPLICIT_USER_ACTION, false)
            }
            context.applicationContext.startActivity(intent)
        }
    }

    companion object {
        private const val DEBOUNCE_MS = 1_500L
    }
}
