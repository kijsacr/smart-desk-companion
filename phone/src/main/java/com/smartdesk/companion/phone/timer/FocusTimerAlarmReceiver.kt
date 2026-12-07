package com.smartdesk.companion.phone.timer

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.RingtoneManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.app.NotificationCompat
import com.smartdesk.companion.phone.MainActivity
import com.smartdesk.companion.shared.PerformanceStorageAndCacheManager
import com.smartdesk.companion.shared.TimerPhase

/**
 * Fired by `AlarmManager.setAlarmClock` when a Focus or Break phase finishes in the background.
 * Suppressed completely while Performance Mode is active.
 */
class FocusTimerAlarmReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_TIMER_COMPLETE) return
        val phase = TimerPhase.fromWire(intent.getStringExtra(EXTRA_FINISHED_PHASE))
        val soundOnComplete = intent.getBooleanExtra(EXTRA_SOUND_ON_COMPLETE, false)
        fireCompletionAlert(context.applicationContext, phase, soundOnComplete)
    }

    companion object {
        const val ACTION_TIMER_COMPLETE = "com.smartdesk.companion.phone.action.FOCUS_TIMER_COMPLETE"
        const val EXTRA_FINISHED_PHASE = "extra_finished_phase"
        const val EXTRA_EXPECTED_REV = "extra_expected_rev"
        const val EXTRA_SOUND_ON_COMPLETE = "extra_sound_on_complete"
        private const val CHANNEL_ID = "smart_desk_focus_timer_channel"
        private const val NOTIF_ID = 7610

        fun fireCompletionAlert(
            context: Context,
            finishedPhase: TimerPhase,
            soundOnComplete: Boolean
        ) {
            if (PerformanceStorageAndCacheManager.isPerformanceModeEnabled(context)) {
                return
            }

            // Gentle vibration
            runCatching {
                val pattern = longArrayOf(0L, 180L, 110L, 240L)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                    vm?.defaultVibrator?.vibrate(VibrationEffect.createWaveform(pattern, -1))
                } else {
                    @Suppress("DEPRECATION")
                    val vib = context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        vib?.vibrate(VibrationEffect.createWaveform(pattern, -1))
                    } else {
                        @Suppress("DEPRECATION")
                        vib?.vibrate(pattern, -1)
                    }
                }
            }

            if (soundOnComplete) {
                runCatching {
                    val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                    RingtoneManager.getRingtone(context, uri)?.play()
                }
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Focus Timer",
                    NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "Alerts when a Focus or Break session completes"
                }
                context.getSystemService(NotificationManager::class.java)
                    ?.createNotificationChannel(channel)
            }

            val title = if (finishedPhase == TimerPhase.FOCUS) {
                "Focus done, take a break"
            } else {
                "Break over"
            }
            val body = if (finishedPhase == TimerPhase.FOCUS) {
                "Great session — open Focus timer to start your break."
            } else {
                "Ready for the next Focus block."
            }

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_OPEN_DESTINATION, MainActivity.DEST_FOCUS_TIMER)
            }
            val pi = PendingIntent.getActivity(
                context,
                NOTIF_ID,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )

            val notif = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .setContentTitle(title)
                .setContentText(body)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setAutoCancel(true)
                .setContentIntent(pi)
                .build()

            context.getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, notif)
        }
    }
}
