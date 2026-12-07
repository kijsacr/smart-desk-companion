package com.smartdesk.companion.shared

import kotlin.math.ceil

enum class TimerStatus(val wireValue: String) {
    IDLE("idle"),
    RUNNING("running"),
    PAUSED("paused");

    companion object {
        fun fromWire(raw: String?): TimerStatus =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: IDLE
    }
}

enum class TimerPhase(val wireValue: String, val displayLabel: String) {
    FOCUS("focus", "Focus"),
    SHORT_BREAK("short_break", "Short break"),
    LONG_BREAK("long_break", "Long break");

    val isBreak: Boolean get() = this != FOCUS

    companion object {
        fun fromWire(raw: String?): TimerPhase =
            entries.firstOrNull { it.wireValue.equals(raw?.trim(), ignoreCase = true) } ?: FOCUS
    }
}

data class TimerConfig(
    val focusMin: Int = AppConfigConstants.TIMER_DEFAULT_FOCUS_MIN,
    val shortBreakMin: Int = AppConfigConstants.TIMER_DEFAULT_SHORT_BREAK_MIN,
    val longBreakMin: Int = AppConfigConstants.TIMER_DEFAULT_LONG_BREAK_MIN,
    val cyclesBeforeLongBreak: Int = AppConfigConstants.TIMER_DEFAULT_CYCLES_BEFORE_LONG_BREAK,
    val pomodoroCycles: Boolean = AppConfigConstants.TIMER_DEFAULT_POMODORO_CYCLES,
    val autoStartNextPhase: Boolean = AppConfigConstants.TIMER_DEFAULT_AUTO_START_NEXT_PHASE,
    val soundOnComplete: Boolean = AppConfigConstants.TIMER_DEFAULT_SOUND_ON_COMPLETE,
    val suppressTabletNotificationsDuringFocus: Boolean = AppConfigConstants.TIMER_DEFAULT_SUPPRESS_TABLET_NOTIFS
) {
    fun durationMsFor(phase: TimerPhase): Long {
        val minutes = when (phase) {
            TimerPhase.FOCUS -> focusMin.coerceIn(1, 599)
            TimerPhase.SHORT_BREAK -> shortBreakMin.coerceIn(1, 120)
            TimerPhase.LONG_BREAK -> longBreakMin.coerceIn(1, 180)
        }
        return minutes * 60_000L
    }

    fun toFirebaseMap(): Map<String, Any> = mapOf(
        "focusMin" to focusMin.coerceIn(1, 599),
        "shortBreakMin" to shortBreakMin.coerceIn(1, 120),
        "longBreakMin" to longBreakMin.coerceIn(1, 180),
        "cyclesBeforeLongBreak" to cyclesBeforeLongBreak.coerceIn(1, 12),
        "pomodoroCycles" to pomodoroCycles,
        "autoStartNextPhase" to autoStartNextPhase,
        "soundOnComplete" to soundOnComplete,
        "suppressTabletNotificationsDuringFocus" to suppressTabletNotificationsDuringFocus
    )
}

data class TimerState(
    val status: TimerStatus = TimerStatus.IDLE,
    val phase: TimerPhase = TimerPhase.FOCUS,
    val totalMs: Long = AppConfigConstants.TIMER_DEFAULT_FOCUS_MIN * 60_000L,
    val endsAt: Long = 0L,
    val remainingMs: Long = AppConfigConstants.TIMER_DEFAULT_FOCUS_MIN * 60_000L,
    val cycle: Int = 1,
    val cyclesBeforeLongBreak: Int = AppConfigConstants.TIMER_DEFAULT_CYCLES_BEFORE_LONG_BREAK,
    val rev: Long = 0L,
    val updatedBy: String = "phone",
    val updatedAt: Long = 0L
) {
    val isActive: Boolean get() = status == TimerStatus.RUNNING || status == TimerStatus.PAUSED

    fun toFirebaseMap(): Map<String, Any> = mapOf(
        "status" to status.wireValue,
        "phase" to phase.wireValue,
        "totalMs" to totalMs,
        "endsAt" to endsAt,
        "remainingMs" to remainingMs,
        "cycle" to cycle,
        "cyclesBeforeLongBreak" to cyclesBeforeLongBreak,
        "rev" to rev,
        "updatedBy" to updatedBy,
        "updatedAt" to updatedAt
    )
}

/**
 * Pure, deterministic Pomodoro / Focus timer state machine and math.
 * Shared by `:phone` and `:tablet` and covered by unit tests in `TimerLogicTest`.
 */
object TimerEngine {

    fun remainingMs(state: TimerState, serverNowMs: Long): Long = when (state.status) {
        TimerStatus.RUNNING -> (state.endsAt - serverNowMs).coerceAtLeast(0L)
        TimerStatus.PAUSED -> state.remainingMs.coerceIn(0L, state.totalMs.coerceAtLeast(0L))
        TimerStatus.IDLE -> state.remainingMs.coerceAtLeast(0L)
    }

    /**
     * Liquid fill fraction in `0f..1f`.
     * Empty (`0f`) at phase start, rising continuously to full (`1f`) at phase end.
     */
    fun fillFraction(state: TimerState, serverNowMs: Long): Float {
        if (state.status == TimerStatus.IDLE || state.totalMs <= 0L) return 0f
        val rem = remainingMs(state, serverNowMs)
        val elapsed = (state.totalMs - rem).coerceIn(0L, state.totalMs)
        return (elapsed.toDouble() / state.totalMs.toDouble()).toFloat().coerceIn(0f, 1f)
    }

    fun isFinished(state: TimerState, serverNowMs: Long): Boolean =
        state.status == TimerStatus.RUNNING && serverNowMs >= state.endsAt

    /**
     * True if `endsAt` is more than 60s in the past when first observed —
     * caller should advance/settle WITHOUT playing completion alerts.
     */
    fun isStaleFinished(state: TimerState, serverNowMs: Long): Boolean =
        state.status == TimerStatus.RUNNING &&
            (serverNowMs - state.endsAt) > AppConfigConstants.TIMER_STALE_EXPIRY_GRACE_MS

    fun start(
        current: TimerState,
        durationMs: Long,
        config: TimerConfig,
        serverNowMs: Long,
        updatedBy: String,
        phaseOverride: TimerPhase? = null
    ): TimerState {
        val safeDuration = durationMs.coerceAtLeast(60_000L)
        val nextPhase = phaseOverride ?: current.phase
        val safeCycles = config.cyclesBeforeLongBreak.coerceIn(1, 12)
        val safeCycle = current.cycle.coerceIn(1, safeCycles)
        return TimerState(
            status = TimerStatus.RUNNING,
            phase = nextPhase,
            totalMs = safeDuration,
            endsAt = serverNowMs + safeDuration,
            remainingMs = safeDuration,
            cycle = safeCycle,
            cyclesBeforeLongBreak = safeCycles,
            rev = current.rev + 1L,
            updatedBy = updatedBy,
            updatedAt = serverNowMs
        )
    }

    fun pause(
        current: TimerState,
        serverNowMs: Long,
        updatedBy: String
    ): TimerState {
        if (current.status != TimerStatus.RUNNING) return current
        val rem = remainingMs(current, serverNowMs)
        return current.copy(
            status = TimerStatus.PAUSED,
            endsAt = 0L,
            remainingMs = rem,
            rev = current.rev + 1L,
            updatedBy = updatedBy,
            updatedAt = serverNowMs
        )
    }

    fun resume(
        current: TimerState,
        serverNowMs: Long,
        updatedBy: String
    ): TimerState {
        if (current.status != TimerStatus.PAUSED) return current
        val rem = current.remainingMs.coerceAtLeast(1_000L)
        return current.copy(
            status = TimerStatus.RUNNING,
            endsAt = serverNowMs + rem,
            remainingMs = rem,
            rev = current.rev + 1L,
            updatedBy = updatedBy,
            updatedAt = serverNowMs
        )
    }

    fun reset(
        current: TimerState,
        config: TimerConfig,
        durationMsOverride: Long? = null,
        serverNowMs: Long,
        updatedBy: String
    ): TimerState {
        val dur = (durationMsOverride ?: config.durationMsFor(TimerPhase.FOCUS)).coerceAtLeast(60_000L)
        return TimerState(
            status = TimerStatus.IDLE,
            phase = TimerPhase.FOCUS,
            totalMs = dur,
            endsAt = 0L,
            remainingMs = dur,
            cycle = 1,
            cyclesBeforeLongBreak = config.cyclesBeforeLongBreak.coerceIn(1, 12),
            rev = current.rev + 1L,
            updatedBy = updatedBy,
            updatedAt = serverNowMs
        )
    }

    fun completePhase(
        current: TimerState,
        config: TimerConfig,
        serverNowMs: Long,
        updatedBy: String
    ): TimerState {
        val safeCycles = config.cyclesBeforeLongBreak.coerceIn(1, 12)
        if (!config.pomodoroCycles) {
            val dur = config.durationMsFor(TimerPhase.FOCUS)
            return TimerState(
                status = TimerStatus.IDLE,
                phase = TimerPhase.FOCUS,
                totalMs = dur,
                endsAt = 0L,
                remainingMs = dur,
                cycle = 1,
                cyclesBeforeLongBreak = safeCycles,
                rev = current.rev + 1L,
                updatedBy = updatedBy,
                updatedAt = serverNowMs
            )
        }

        val (nextPhase, nextCycle) = when (current.phase) {
            TimerPhase.FOCUS -> {
                if (current.cycle >= safeCycles) {
                    TimerPhase.LONG_BREAK to safeCycles
                } else {
                    TimerPhase.SHORT_BREAK to current.cycle.coerceAtLeast(1)
                }
            }
            TimerPhase.SHORT_BREAK -> {
                TimerPhase.FOCUS to (current.cycle + 1).coerceIn(1, safeCycles)
            }
            TimerPhase.LONG_BREAK -> {
                TimerPhase.FOCUS to 1
            }
        }

        val nextDuration = config.durationMsFor(nextPhase)
        val autoStart = config.autoStartNextPhase
        return TimerState(
            status = if (autoStart) TimerStatus.RUNNING else TimerStatus.IDLE,
            phase = nextPhase,
            totalMs = nextDuration,
            endsAt = if (autoStart) serverNowMs + nextDuration else 0L,
            remainingMs = nextDuration,
            cycle = nextCycle,
            cyclesBeforeLongBreak = safeCycles,
            rev = current.rev + 1L,
            updatedBy = updatedBy,
            updatedAt = serverNowMs
        )
    }

    fun formatCountdown(remainingMs: Long): String {
        val totalSec = ceil(remainingMs.coerceAtLeast(0L) / 1000.0).toLong()
        val hours = totalSec / 3600L
        val mins = (totalSec % 3600L) / 60L
        val secs = totalSec % 60L
        return if (hours > 0L) {
            String.format("%d:%02d:%02d", hours, mins, secs)
        } else {
            String.format("%02d:%02d", mins, secs)
        }
    }

    fun formatDialDuration(hours: Int, minutes: Int): String =
        String.format("%02d:%02d", hours.coerceIn(0, 9), minutes.coerceIn(0, 59))
}
