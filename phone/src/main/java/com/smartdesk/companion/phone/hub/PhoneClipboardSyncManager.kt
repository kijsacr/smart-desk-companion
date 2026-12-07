package com.smartdesk.companion.phone.hub

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.smartdesk.companion.shared.ClipboardSyncGuard
import com.smartdesk.companion.shared.HubClipboardItem
import com.smartdesk.companion.shared.PerformanceStorageAndCacheManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Coordinates two-way Tailscale clipboard sync on the phone with:
 * - SHA-256 echo suppression (prevents laptop <-> phone ping-pong)
 * - Sensitive clip filtering (ClipDescription.EXTRA_IS_SENSITIVE, API 33+ and fallback key)
 * - 8 KB UTF-8 size limit with short toast feedback
 * - Complete suppression while Performance Mode is active
 * - Zero logging of clipboard contents
 */
object PhoneClipboardSyncManager {

    const val CLIPBOARD_CHANNEL_ID = "smart_desk_hub_clipboard"
    const val ACTION_APPLY_CLIP_FROM_NOTIF = "com.smartdesk.companion.phone.action.APPLY_CLIP_FROM_NOTIF"
    const val EXTRA_CLIP_TEXT = "extra_clip_text"
    const val EXTRA_CLIP_SHA = "extra_clip_sha"
    private const val EXTRA_IS_SENSITIVE_KEY = "android.content.extra.IS_SENSITIVE"
    private const val FALLBACK_NOTIF_ID = 7501

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val echoSuppressor = ClipboardSyncGuard.EchoSuppressor()

    @Volatile
    private var lastSentSha: String = ""

    fun isReadLogsGranted(context: Context): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_LOGS
        ) == PackageManager.PERMISSION_GRANTED

    /**
     * Applies an incoming `origin == "pc"` clipboard item to the phone clipboard and
     * posts a low-importance fallback notification with a Copy action.
     */
    suspend fun handleIncomingPcClip(context: Context, item: HubClipboardItem) {
        val appCtx = context.applicationContext
        val prefs = HubPreferences(appCtx)
        if (!prefs.isPaired() || !prefs.isClipboardAutoSyncEnabled()) return
        if (PerformanceStorageAndCacheManager.isPerformanceModeEnabled(appCtx)) return
        if (item.text.isBlank()) return

        val sha = item.sha256.ifBlank { ClipboardSyncGuard.sha256Hex(item.text) }
        if (sha == prefs.getLastAppliedClipboardSha()) return

        prefs.setLastAppliedClipboardSha(sha)
        echoSuppressor.recordRemoteApplied(sha, System.currentTimeMillis())
        lastSentSha = sha

        val appliedDirectly = withContext(Dispatchers.Main.immediate) {
            runCatching {
                val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                    ?: return@runCatching false
                cm.setPrimaryClip(ClipData.newPlainText("Smart Desk", item.text))
                true
            }.getOrDefault(false)
        }

        // Always post a low-importance fallback notification with a Copy action
        postIncomingClipNotification(appCtx, item.text, sha, appliedDirectly)
    }

    /**
     * Reads the current Android primary clipboard (must be called while in foreground / window focus),
     * enforces privacy & size filters, and sends it to the laptop hub.
     */
    fun captureAndSendCurrentClipboard(
        context: Context,
        explicitUserAction: Boolean,
        onComplete: ((sent: Boolean, message: String?) -> Unit)? = null
    ) {
        val appCtx = context.applicationContext
        val prefs = HubPreferences(appCtx)
        if (!prefs.isPaired()) {
            if (explicitUserAction) showToast(appCtx, "Pair Share Hub first")
            onComplete?.invoke(false, "Not paired")
            return
        }
        if (!explicitUserAction && !prefs.isClipboardAutoSyncEnabled()) {
            onComplete?.invoke(false, null)
            return
        }
        val perfActive = PerformanceStorageAndCacheManager.isPerformanceModeEnabled(appCtx)
        if (perfActive) {
            onComplete?.invoke(false, null)
            return
        }

        val cm = appCtx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        val clip = runCatching { cm?.primaryClip }.getOrNull()
        if (clip == null || clip.itemCount == 0) {
            if (explicitUserAction) showToast(appCtx, "Clipboard is empty")
            onComplete?.invoke(false, "Empty")
            return
        }

        val isSensitive = isClipSensitive(clip.description)
        // Text-only policy: use item.text directly (do not coerce non-text URIs/binary clips)
        val rawText = clip.getItemAt(0)?.text?.toString()

        val decision = ClipboardSyncGuard.evaluateOutgoing(
            rawText = rawText,
            isSensitive = isSensitive,
            isPerformanceModeActive = perfActive,
            echoSuppressor = echoSuppressor,
            nowMs = System.currentTimeMillis()
        )

        when (decision) {
            is ClipboardSyncGuard.FilterDecision.Reject -> {
                when (decision.reason) {
                    ClipboardSyncGuard.RejectReason.SENSITIVE -> {
                        if (explicitUserAction) {
                            showToast(appCtx, "Skipped sensitive clipboard item")
                        }
                    }
                    ClipboardSyncGuard.RejectReason.TOO_LARGE -> {
                        showToast(appCtx, "Clipboard text exceeds 8 KB limit")
                    }
                    ClipboardSyncGuard.RejectReason.EMPTY -> {
                        if (explicitUserAction) {
                            showToast(appCtx, "Clipboard has no text to send")
                        }
                    }
                    ClipboardSyncGuard.RejectReason.SUPPRESSED_ECHO,
                    ClipboardSyncGuard.RejectReason.PERFORMANCE_MODE_ACTIVE -> Unit
                }
                onComplete?.invoke(false, null)
            }
            is ClipboardSyncGuard.FilterDecision.Accept -> {
                if (!explicitUserAction && decision.sha256 == lastSentSha) {
                    onComplete?.invoke(false, null)
                    return
                }
                lastSentSha = decision.sha256
                val endpoint = prefs.getEndpoint() ?: return
                val token = prefs.getToken() ?: return
                scope.launch {
                    val result = runCatching {
                        ShareHubRepository.apiClient().postClipboard(endpoint, token, decision.text)
                    }
                    if (result.isSuccess) {
                        if (explicitUserAction) {
                            showToast(appCtx, "Sent clipboard to laptop")
                        }
                        onComplete?.invoke(true, "Sent")
                    } else {
                        if (explicitUserAction) {
                            showToast(appCtx, "Hub unreachable — clipboard not sent")
                        }
                        onComplete?.invoke(false, "Hub unreachable")
                    }
                }
            }
        }
    }

    fun applyClipFromFallbackAction(context: Context, text: String, sha: String) {
        if (text.isBlank()) return
        val resolvedSha = sha.ifBlank { ClipboardSyncGuard.sha256Hex(text) }
        echoSuppressor.recordRemoteApplied(resolvedSha, System.currentTimeMillis())
        lastSentSha = resolvedSha
        mainHandler.post {
            val cm = context.applicationContext.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("Smart Desk", text))
            Toast.makeText(context.applicationContext, "Copied to clipboard", Toast.LENGTH_SHORT).show()
        }
        context.applicationContext.getSystemService(NotificationManager::class.java)
            ?.cancel(FALLBACK_NOTIF_ID)
    }

    private fun isClipSensitive(description: ClipDescription?): Boolean {
        val extras = description?.extras ?: return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (extras.getBoolean(ClipDescription.EXTRA_IS_SENSITIVE, false)) {
                return true
            }
        }
        return extras.getBoolean(EXTRA_IS_SENSITIVE_KEY, false)
    }

    private fun postIncomingClipNotification(
        context: Context,
        text: String,
        sha: String,
        appliedDirectly: Boolean
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CLIPBOARD_CHANNEL_ID,
                "Share Hub Clipboard",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Fallback Copy action when laptop clipboard sync arrives"
                setShowBadge(false)
            }
            context.getSystemService(NotificationManager::class.java)
                ?.createNotificationChannel(channel)
        }

        val copyIntent = Intent(context, ClipboardCopyActionReceiver::class.java).apply {
            action = ACTION_APPLY_CLIP_FROM_NOTIF
            putExtra(EXTRA_CLIP_TEXT, text)
            putExtra(EXTRA_CLIP_SHA, sha)
        }
        val copyPi = PendingIntent.getBroadcast(
            context,
            7502,
            copyIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val subtitle = if (appliedDirectly) {
            "Synced to clipboard (${text.length} chars) • Tap Copy if needed"
        } else {
            "Tap Copy to apply (${text.length} chars)"
        }

        val notif = NotificationCompat.Builder(context, CLIPBOARD_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_edit)
            .setContentTitle("Clipboard from laptop")
            .setContentText(subtitle)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setAutoCancel(true)
            .addAction(android.R.drawable.ic_menu_set_as, "Copy", copyPi)
            .build()

        context.getSystemService(NotificationManager::class.java)
            ?.notify(FALLBACK_NOTIF_ID, notif)
    }

    private fun showToast(context: Context, msg: String) {
        mainHandler.post {
            Toast.makeText(context, msg, Toast.LENGTH_SHORT).show()
        }
    }
}

class ClipboardCopyActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != PhoneClipboardSyncManager.ACTION_APPLY_CLIP_FROM_NOTIF) return
        val text = intent.getStringExtra(PhoneClipboardSyncManager.EXTRA_CLIP_TEXT) ?: return
        val sha = intent.getStringExtra(PhoneClipboardSyncManager.EXTRA_CLIP_SHA).orEmpty()
        PhoneClipboardSyncManager.applyClipFromFallbackAction(context, text, sha)
    }
}
