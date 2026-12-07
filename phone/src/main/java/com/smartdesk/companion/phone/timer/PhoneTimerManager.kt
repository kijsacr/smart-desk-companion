package com.smartdesk.companion.phone.timer

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import com.google.firebase.database.DataSnapshot
import com.google.firebase.database.DatabaseError
import com.google.firebase.database.MutableData
import com.google.firebase.database.Transaction
import com.google.firebase.database.ValueEventListener
import com.smartdesk.companion.phone.MainActivity
import com.smartdesk.companion.phone.config.PhoneSyncPreferences
import com.smartdesk.companion.phone.widget.FocusTimerWidgetProvider
import com.smartdesk.companion.shared.TimerConfig
import com.smartdesk.companion.shared.TimerEngine
import com.smartdesk.companion.shared.TimerPhase
import com.smartdesk.companion.shared.TimerState
import com.smartdesk.companion.shared.TimerStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Phone-side Pomodoro / Focus timer controller synced via Firebase RTDB (`timer/state` & `config/timer`).
 *
 * Uses `.info/serverTimeOffset` for sub-250ms clock agreement with the tablet, rev-checked
 * Firebase transactions so phone and tablet never double-advance a finished phase, and
 * `AlarmManager.setAlarmClock` (requires no special exact-alarm permission) so completion
 * alerts fire reliably in the background.
 */
class PhoneTimerManager(
    private val context: Context,
    private val syncPreferences: PhoneSyncPreferences
) {
    private val appContext = context.applicationContext

    private val _timerState = MutableStateFlow(TimerState())
    val timerState: StateFlow<TimerState> = _timerState.asStateFlow()

    private val _timerConfig = MutableStateFlow(TimerConfig())
    val timerConfig: StateFlow<TimerConfig> = _timerConfig.asStateFlow()

    private val _serverTimeOffsetMs = MutableStateFlow(0L)
    val serverTimeOffsetMs: StateFlow<Long> = _serverTimeOffsetMs.asStateFlow()

    private val _firebaseError = MutableStateFlow<String?>(null)
    val firebaseError: StateFlow<String?> = _firebaseError.asStateFlow()

    private var stateListener: ValueEventListener? = null
    private var configListener: ValueEventListener? = null
    private var offsetListener: ValueEventListener? = null
    private var lastAlertedRev: Long = -1L

    init {
        attachListeners()
    }

    fun serverNowMs(): Long = System.currentTimeMillis() + _serverTimeOffsetMs.value

    fun reconnect() {
        detachListeners()
        attachListeners()
    }

    private fun attachListeners() {
        runCatching {
            val offsetL = object : ValueEventListener {
                override fun onDataChange(snapshot: DataSnapshot) {
                    _serverTimeOffsetMs.value = snapshot.getValue(Long::class.java) ?: 0L
                }
                override fun onCancelled(error: DatabaseError) = Unit
            }
            offsetListener = offsetL
            syncPreferences.resolveServerTimeOffsetReference().addValueEventListener(offsetL)

            val cfgL = object : ValueEventListener {
                override fun onDataChange(snapshot: DataSnapshot) {
                    _firebaseError.value = null
                    _timerConfig.value = parseTimerConfig(snapshot)
                }
                override fun onCancelled(error: DatabaseError) {
                    _firebaseError.value = "Timer config unavailable: ${error.message}"
                }
            }
            configListener = cfgL
            syncPreferences.resolveTimerConfigReference().addValueEventListener(cfgL)

            val stL = object : ValueEventListener {
                override fun onDataChange(snapshot: DataSnapshot) {
                    _firebaseError.value = null
                    val parsed = parseTimerState(snapshot, _timerConfig.value)
                    _timerState.value = parsed
                    persistWidgetSnapshot(parsed)
                    syncCompletionAlarm(parsed)
                    handleIfAlreadyFinishedOnObserve(parsed)
                }
                override fun onCancelled(error: DatabaseError) {
                    _firebaseError.value = "Timer sync unavailable: ${error.message}"
                }
            }
            stateListener = stL
            syncPreferences.resolveTimerStateReference().addValueEventListener(stL)
        }.onFailure {
            _firebaseError.value = it.message ?: "Firebase timer connection failed"
        }
    }

    private fun handleIfAlreadyFinishedOnObserve(state: TimerState) {
        val now = serverNowMs()
        if (state.status == TimerStatus.RUNNING && TimerEngine.isFinished(state, now)) {
            val isStale = TimerEngine.isStaleFinished(state, now)
            completePhaseIfCurrent(expectedRev = state.rev, playLocalAlert = !isStale)
        }
    }

    fun startTimer(durationMs: Long) {
        val current = _timerState.value
        val config = _timerConfig.value
        val now = serverNowMs()
        val minutes = (durationMs / 60_000L).toInt().coerceIn(1, 599)
        if (config.pomodoroCycles && current.phase == TimerPhase.FOCUS && config.focusMin != minutes) {
            saveConfig(config.copy(focusMin = minutes))
        }
        val next = TimerEngine.start(
            current = current,
            durationMs = durationMs,
            config = config,
            serverNowMs = now,
            updatedBy = "phone"
        )
        writeState(next)
    }

    fun pauseTimer() {
        val next = TimerEngine.pause(_timerState.value, serverNowMs(), "phone")
        writeState(next)
    }

    fun resumeTimer() {
        val next = TimerEngine.resume(_timerState.value, serverNowMs(), "phone")
        writeState(next)
    }

    fun resetTimer(dialDurationMs: Long? = null) {
        val next = TimerEngine.reset(
            current = _timerState.value,
            config = _timerConfig.value,
            durationMsOverride = dialDurationMs,
            serverNowMs = serverNowMs(),
            updatedBy = "phone"
        )
        writeState(next)
    }

    fun toggleStartPauseResume(dialDurationMs: Long) {
        when (_timerState.value.status) {
            TimerStatus.IDLE -> startTimer(dialDurationMs)
            TimerStatus.RUNNING -> pauseTimer()
            TimerStatus.PAUSED -> resumeTimer()
        }
    }

    fun saveConfig(updated: TimerConfig) {
        _timerConfig.value = updated
        runCatching {
            syncPreferences.resolveTimerConfigReference()
                .setValue(updated.toFirebaseMap())
                .addOnFailureListener { e ->
                    _firebaseError.value = "Could not save timer settings: ${e.message}"
                }
        }.onFailure { e ->
            _firebaseError.value = "Could not save timer settings: ${e.message}"
        }
    }

    /**
     * Advances a finished phase using a Firebase transaction keyed on `rev` so two devices
     * finishing at the same moment never double-advance the pomodoro cycle.
     */
    fun completePhaseIfCurrent(expectedRev: Long, playLocalAlert: Boolean) {
        val current = _timerState.value
        val config = _timerConfig.value
        val now = serverNowMs()

        if (playLocalAlert && lastAlertedRev != expectedRev) {
            lastAlertedRev = expectedRev
            FocusTimerAlarmReceiver.fireCompletionAlert(
                context = appContext,
                finishedPhase = current.phase,
                soundOnComplete = config.soundOnComplete
            )
        }

        runCatching {
            syncPreferences.resolveTimerStateReference().runTransaction(object : Transaction.Handler {
                override fun doTransaction(mutableData: MutableData): Transaction.Result {
                    val liveRev = (mutableData.child("rev").value as? Number)?.toLong() ?: 0L
                    val liveStatus = TimerStatus.fromWire(mutableData.child("status").value as? String)
                    if (liveRev != expectedRev || liveStatus != TimerStatus.RUNNING) {
                        return Transaction.abort()
                    }
                    val livePhase = TimerPhase.fromWire(mutableData.child("phase").value as? String)
                    val liveCycle = (mutableData.child("cycle").value as? Number)?.toInt() ?: current.cycle
                    val liveState = current.copy(
                        status = liveStatus,
                        phase = livePhase,
                        cycle = liveCycle,
                        rev = liveRev
                    )
                    val next = TimerEngine.completePhase(
                        current = liveState,
                        config = config,
                        serverNowMs = now,
                        updatedBy = "phone"
                    )
                    mutableData.value = next.toFirebaseMap()
                    return Transaction.success(mutableData)
                }

                override fun onComplete(
                    error: DatabaseError?,
                    committed: Boolean,
                    currentData: DataSnapshot?
                ) {
                    if (error != null) {
                        _firebaseError.value = "Timer completion sync error: ${error.message}"
                    }
                }
            })
        }
    }

    private fun writeState(next: TimerState) {
        _timerState.value = next
        persistWidgetSnapshot(next)
        syncCompletionAlarm(next)
        runCatching {
            syncPreferences.resolveTimerStateReference()
                .setValue(next.toFirebaseMap())
                .addOnFailureListener { e ->
                    _firebaseError.value = "Timer write failed: ${e.message}"
                }
        }.onFailure { e ->
            _firebaseError.value = "Timer write failed: ${e.message}"
        }
    }

    private fun syncCompletionAlarm(state: TimerState) {
        val alarmManager = appContext.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val fireIntent = Intent(appContext, FocusTimerAlarmReceiver::class.java).apply {
            action = FocusTimerAlarmReceiver.ACTION_TIMER_COMPLETE
            putExtra(FocusTimerAlarmReceiver.EXTRA_FINISHED_PHASE, state.phase.wireValue)
            putExtra(FocusTimerAlarmReceiver.EXTRA_EXPECTED_REV, state.rev)
            putExtra(FocusTimerAlarmReceiver.EXTRA_SOUND_ON_COMPLETE, _timerConfig.value.soundOnComplete)
        }
        val alarmPi = PendingIntent.getBroadcast(
            appContext,
            ALARM_REQUEST_CODE,
            fireIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        if (state.status != TimerStatus.RUNNING) {
            alarmManager.cancel(alarmPi)
            return
        }

        val remaining = TimerEngine.remainingMs(state, serverNowMs())
        if (remaining <= 0L) {
            alarmManager.cancel(alarmPi)
            return
        }

        val triggerAtRtcMs = System.currentTimeMillis() + remaining
        val showIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(MainActivity.EXTRA_OPEN_DESTINATION, MainActivity.DEST_FOCUS_TIMER)
        }
        val showPi = PendingIntent.getActivity(
            appContext,
            ALARM_SHOW_REQUEST_CODE,
            showIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        // AlarmManager.setAlarmClock needs no special permission and wakes reliably in Doze.
        runCatching {
            alarmManager.setAlarmClock(
                AlarmManager.AlarmClockInfo(triggerAtRtcMs, showPi),
                alarmPi
            )
        }.onFailure {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtRtcMs, alarmPi)
        }
    }

    private fun persistWidgetSnapshot(state: TimerState) {
        val rem = TimerEngine.remainingMs(state, serverNowMs())
        FocusTimerWidgetProvider.saveSnapshotAndRefresh(
            context = appContext,
            status = state.status,
            phase = state.phase,
            remainingMs = rem,
            cycle = state.cycle,
            cyclesBeforeLongBreak = state.cyclesBeforeLongBreak
        )
    }

    fun release() {
        detachListeners()
    }

    private fun detachListeners() {
        stateListener?.let { l -> runCatching { syncPreferences.resolveTimerStateReference().removeEventListener(l) } }
        configListener?.let { l -> runCatching { syncPreferences.resolveTimerConfigReference().removeEventListener(l) } }
        offsetListener?.let { l -> runCatching { syncPreferences.resolveServerTimeOffsetReference().removeEventListener(l) } }
        stateListener = null
        configListener = null
        offsetListener = null
    }

    companion object {
        private const val ALARM_REQUEST_CODE = 7601
        private const val ALARM_SHOW_REQUEST_CODE = 7602

        fun parseTimerConfig(snapshot: DataSnapshot): TimerConfig {
            if (!snapshot.exists()) return TimerConfig()
            return TimerConfig(
                focusMin = (snapshot.child("focusMin").value as? Number)?.toInt()
                    ?: TimerConfig().focusMin,
                shortBreakMin = (snapshot.child("shortBreakMin").value as? Number)?.toInt()
                    ?: TimerConfig().shortBreakMin,
                longBreakMin = (snapshot.child("longBreakMin").value as? Number)?.toInt()
                    ?: TimerConfig().longBreakMin,
                cyclesBeforeLongBreak = (snapshot.child("cyclesBeforeLongBreak").value as? Number)?.toInt()
                    ?: TimerConfig().cyclesBeforeLongBreak,
                pomodoroCycles = (snapshot.child("pomodoroCycles").value as? Boolean)
                    ?: TimerConfig().pomodoroCycles,
                autoStartNextPhase = (snapshot.child("autoStartNextPhase").value as? Boolean)
                    ?: TimerConfig().autoStartNextPhase,
                soundOnComplete = (snapshot.child("soundOnComplete").value as? Boolean)
                    ?: TimerConfig().soundOnComplete,
                suppressTabletNotificationsDuringFocus =
                    (snapshot.child("suppressTabletNotificationsDuringFocus").value as? Boolean)
                        ?: TimerConfig().suppressTabletNotificationsDuringFocus
            )
        }

        fun parseTimerState(snapshot: DataSnapshot, config: TimerConfig): TimerState {
            if (!snapshot.exists()) {
                val dur = config.durationMsFor(TimerPhase.FOCUS)
                return TimerState(
                    status = TimerStatus.IDLE,
                    phase = TimerPhase.FOCUS,
                    totalMs = dur,
                    remainingMs = dur,
                    cyclesBeforeLongBreak = config.cyclesBeforeLongBreak
                )
            }
            val defaultDur = config.durationMsFor(TimerPhase.FOCUS)
            return TimerState(
                status = TimerStatus.fromWire(snapshot.child("status").value as? String),
                phase = TimerPhase.fromWire(snapshot.child("phase").value as? String),
                totalMs = (snapshot.child("totalMs").value as? Number)?.toLong() ?: defaultDur,
                endsAt = (snapshot.child("endsAt").value as? Number)?.toLong() ?: 0L,
                remainingMs = (snapshot.child("remainingMs").value as? Number)?.toLong() ?: defaultDur,
                cycle = (snapshot.child("cycle").value as? Number)?.toInt() ?: 1,
                cyclesBeforeLongBreak = (snapshot.child("cyclesBeforeLongBreak").value as? Number)?.toInt()
                    ?: config.cyclesBeforeLongBreak,
                rev = (snapshot.child("rev").value as? Number)?.toLong() ?: 0L,
                updatedBy = (snapshot.child("updatedBy").value as? String) ?: "phone",
                updatedAt = (snapshot.child("updatedAt").value as? Number)?.toLong() ?: 0L
            )
        }
    }
}
