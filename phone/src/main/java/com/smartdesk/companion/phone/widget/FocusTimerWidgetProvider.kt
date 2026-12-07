package com.smartdesk.companion.phone.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.widget.RemoteViews
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.ValueEventListener
import com.smartdesk.companion.phone.MainActivity
import com.smartdesk.companion.phone.R
import com.smartdesk.companion.phone.config.PhoneSyncPreferences
import com.smartdesk.companion.phone.timer.PhoneTimerManager
import com.smartdesk.companion.shared.TimerConfig
import com.smartdesk.companion.shared.TimerEngine
import com.smartdesk.companion.shared.TimerPhase
import com.smartdesk.companion.shared.TimerStatus

/**
 * Compact 2x1 Focus / Pomodoro home-screen widget (Section 7.2.3).
 *
 * Uses a countdown `Chronometer` in RemoteViews set to `elapsedRealtime() + remainingMs`
 * so the display counts down every second with zero background polling or per-second updates.
 */
class FocusTimerWidgetProvider : AppWidgetProvider() {

    override fun onUpdate(
        context: Context,
        appWidgetManager: AppWidgetManager,
        appWidgetIds: IntArray
    ) {
        for (id in appWidgetIds) {
            updateSingleWidget(context, appWidgetManager, id)
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        super.onReceive(context, intent)
        when (intent.action) {
            ACTION_TOGGLE_FOCUS_TIMER -> handleQuickToggle(context.applicationContext)
            Intent.ACTION_BOOT_COMPLETED -> updateAllWidgets(context.applicationContext)
        }
    }

    private fun handleQuickToggle(context: Context) {
        val syncPrefs = PhoneSyncPreferences(context)
        val pending = goAsync()
        syncPrefs.resolveTimerStateReference().addListenerForSingleValueEvent(object : ValueEventListener {
            override fun onDataChange(snapshot: DataSnapshot) {
                val cfg = TimerConfig()
                val current = PhoneTimerManager.parseTimerState(snapshot, cfg)
                val now = System.currentTimeMillis()
                val next = when (current.status) {
                    TimerStatus.RUNNING -> TimerEngine.pause(current, now, "phone")
                    TimerStatus.PAUSED -> TimerEngine.resume(current, now, "phone")
                    TimerStatus.IDLE -> TimerEngine.start(
                        current = current,
                        durationMs = current.remainingMs.takeIf { it >= 60_000L } ?: cfg.durationMsFor(current.phase),
                        config = cfg,
                        serverNowMs = now,
                        updatedBy = "phone"
                    )
                }
                syncPrefs.resolveTimerStateReference().setValue(next.toFirebaseMap())
                val rem = TimerEngine.remainingMs(next, now)
                saveSnapshotAndRefresh(
                    context = context,
                    status = next.status,
                    phase = next.phase,
                    remainingMs = rem,
                    cycle = next.cycle,
                    cyclesBeforeLongBreak = next.cyclesBeforeLongBreak
                )
                pending.finish()
            }

            override fun onCancelled(error: DatabaseError) {
                pending.finish()
            }
        })
    }

    companion object {
        const val ACTION_TOGGLE_FOCUS_TIMER =
            "com.smartdesk.companion.phone.action.TOGGLE_FOCUS_TIMER"

        private const val PREFS_NAME = "smart_desk_focus_widget_prefs"
        private const val KEY_STATUS = "status"
        private const val KEY_PHASE = "phase"
        private const val KEY_REMAINING_MS = "remaining_ms"
        private const val KEY_BASE_ELAPSED_MS = "base_elapsed_ms"
        private const val KEY_CYCLE = "cycle"
        private const val KEY_CYCLES_TOTAL = "cycles_total"

        fun saveSnapshotAndRefresh(
            context: Context,
            status: TimerStatus,
            phase: TimerPhase,
            remainingMs: Long,
            cycle: Int,
            cyclesBeforeLongBreak: Int
        ) {
            val appCtx = context.applicationContext
            val baseElapsed = SystemClock.elapsedRealtime() + remainingMs.coerceAtLeast(0L)
            appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_STATUS, status.wireValue)
                .putString(KEY_PHASE, phase.wireValue)
                .putLong(KEY_REMAINING_MS, remainingMs.coerceAtLeast(0L))
                .putLong(KEY_BASE_ELAPSED_MS, baseElapsed)
                .putInt(KEY_CYCLE, cycle)
                .putInt(KEY_CYCLES_TOTAL, cyclesBeforeLongBreak)
                .apply()
            updateAllWidgets(appCtx)
        }

        fun updateAllWidgets(context: Context) {
            val appCtx = context.applicationContext
            val manager = AppWidgetManager.getInstance(appCtx)
            val component = ComponentName(appCtx, FocusTimerWidgetProvider::class.java)
            val ids = manager.getAppWidgetIds(component)
            for (id in ids) {
                updateSingleWidget(appCtx, manager, id)
            }
        }

        private fun updateSingleWidget(
            context: Context,
            appWidgetManager: AppWidgetManager,
            appWidgetId: Int
        ) {
            val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val status = TimerStatus.fromWire(prefs.getString(KEY_STATUS, TimerStatus.IDLE.wireValue))
            val phase = TimerPhase.fromWire(prefs.getString(KEY_PHASE, TimerPhase.FOCUS.wireValue))
            val remainingMs = prefs.getLong(KEY_REMAINING_MS, 25 * 60_000L)
            val baseElapsed = prefs.getLong(KEY_BASE_ELAPSED_MS, SystemClock.elapsedRealtime() + remainingMs)
            val cycle = prefs.getInt(KEY_CYCLE, 1)
            val cyclesTotal = prefs.getInt(KEY_CYCLES_TOTAL, 4)

            val views = RemoteViews(context.packageName, R.layout.widget_focus_timer)
            val phaseLabel = buildString {
                append(phase.displayLabel)
                append(" • $cycle/$cyclesTotal")
                if (status == TimerStatus.PAUSED) append(" (Paused)")
            }
            views.setTextViewText(R.id.widget_focus_phase, phaseLabel)

            if (status == TimerStatus.RUNNING) {
                views.setViewVisibility(R.id.widget_focus_chronometer, View.VISIBLE)
                views.setViewVisibility(R.id.widget_focus_static_time, View.GONE)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    views.setChronometerCountDown(R.id.widget_focus_chronometer, true)
                }
                views.setChronometer(R.id.widget_focus_chronometer, baseElapsed, null, true)
                views.setImageViewResource(R.id.widget_focus_toggle_btn, android.R.drawable.ic_media_pause)
            } else {
                views.setViewVisibility(R.id.widget_focus_chronometer, View.GONE)
                views.setViewVisibility(R.id.widget_focus_static_time, View.VISIBLE)
                views.setChronometer(R.id.widget_focus_chronometer, SystemClock.elapsedRealtime(), null, false)
                views.setTextViewText(R.id.widget_focus_static_time, TimerEngine.formatCountdown(remainingMs))
                views.setImageViewResource(R.id.widget_focus_toggle_btn, android.R.drawable.ic_media_play)
            }

            val openIntent = Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
                putExtra(MainActivity.EXTRA_OPEN_DESTINATION, MainActivity.DEST_FOCUS_TIMER)
            }
            val openPi = PendingIntent.getActivity(
                context,
                5001,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_focus_root, openPi)

            val toggleIntent = Intent(context, FocusTimerWidgetProvider::class.java).apply {
                action = ACTION_TOGGLE_FOCUS_TIMER
            }
            val togglePi = PendingIntent.getBroadcast(
                context,
                5002,
                toggleIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            views.setOnClickPendingIntent(R.id.widget_focus_toggle_btn, togglePi)

            appWidgetManager.updateAppWidget(appWidgetId, views)
        }
    }
}
