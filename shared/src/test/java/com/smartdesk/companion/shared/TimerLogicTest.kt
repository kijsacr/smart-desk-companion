package com.smartdesk.companion.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for Pomodoro / Focus timer pure logic:
 * - pause/resume math with absolute server timestamps
 * - phase ending exactly on the boundary
 * - full 4-cycle progression into long break and reset to cycle 1
 * - one-shot mode (pomodoroCycles = false)
 * - stale running state (> 60s past endsAt)
 */
class TimerLogicTest {

    private val defaultConfig = TimerConfig(
        focusMin = 25,
        shortBreakMin = 5,
        longBreakMin = 15,
        cyclesBeforeLongBreak = 4,
        pomodoroCycles = true,
        autoStartNextPhase = false
    )

    @Test
    fun `start pause and resume preserve remaining time and fill fraction`() {
        val t0 = 1_000_000L
        val started = TimerEngine.start(
            current = TimerState(),
            durationMs = 25 * 60_000L,
            config = defaultConfig,
            serverNowMs = t0,
            updatedBy = "phone"
        )
        assertEquals(TimerStatus.RUNNING, started.status)
        assertEquals(t0 + 25 * 60_000L, started.endsAt)
        assertEquals(0.0f, TimerEngine.fillFraction(started, t0), 0.0001f)

        // 10 minutes elapsed -> 15 minutes remaining, 40% filled
        val tPause = t0 + 10 * 60_000L
        assertEquals(15 * 60_000L, TimerEngine.remainingMs(started, tPause))
        assertEquals(0.4f, TimerEngine.fillFraction(started, tPause), 0.001f)

        val paused = TimerEngine.pause(started, serverNowMs = tPause, updatedBy = "phone")
        assertEquals(TimerStatus.PAUSED, paused.status)
        assertEquals(15 * 60_000L, paused.remainingMs)
        assertEquals(0L, paused.endsAt)
        assertEquals(started.rev + 1L, paused.rev)

        // Time passes while paused; remaining does not shrink
        val tResume = tPause + 300_000L
        assertEquals(15 * 60_000L, TimerEngine.remainingMs(paused, tResume))
        assertEquals(0.4f, TimerEngine.fillFraction(paused, tResume), 0.001f)

        val resumed = TimerEngine.resume(paused, serverNowMs = tResume, updatedBy = "phone")
        assertEquals(TimerStatus.RUNNING, resumed.status)
        assertEquals(tResume + 15 * 60_000L, resumed.endsAt)
        assertEquals(paused.rev + 1L, resumed.rev)
        assertEquals(15 * 60_000L, TimerEngine.remainingMs(resumed, tResume))
    }

    @Test
    fun `phase boundary exact equality marks finished and full`() {
        val t0 = 5_000_000L
        val running = TimerEngine.start(
            current = TimerState(),
            durationMs = 60_000L,
            config = defaultConfig,
            serverNowMs = t0,
            updatedBy = "phone"
        )
        assertFalse(TimerEngine.isFinished(running, t0 + 59_999L))
        assertTrue(TimerEngine.isFinished(running, t0 + 60_000L))
        assertEquals(0L, TimerEngine.remainingMs(running, t0 + 60_000L))
        assertEquals(1.0f, TimerEngine.fillFraction(running, t0 + 60_000L), 0.0001f)
        assertFalse(TimerEngine.isStaleFinished(running, t0 + 60_000L))
    }

    @Test
    fun `stale running state more than 60s past endsAt is detected`() {
        val t0 = 10_000_000L
        val running = TimerEngine.start(
            current = TimerState(),
            durationMs = 60_000L,
            config = defaultConfig,
            serverNowMs = t0,
            updatedBy = "phone"
        )
        // Exactly 60s past endsAt is NOT stale; 60_001ms past IS stale
        assertFalse(TimerEngine.isStaleFinished(running, running.endsAt + 60_000L))
        assertTrue(TimerEngine.isStaleFinished(running, running.endsAt + 60_001L))
    }

    @Test
    fun `pomodoro cycles advance to long break after cyclesBeforeLongBreak and wrap to cycle 1`() {
        val cfg = defaultConfig.copy(cyclesBeforeLongBreak = 2, autoStartNextPhase = true)
        var state = TimerEngine.start(TimerState(), cfg.durationMsFor(TimerPhase.FOCUS), cfg, 1000L, "phone")
        assertEquals(TimerPhase.FOCUS, state.phase)
        assertEquals(1, state.cycle)

        // Focus 1 -> Short Break 1 (auto-started)
        state = TimerEngine.completePhase(state, cfg, 2000L, "phone")
        assertEquals(TimerPhase.SHORT_BREAK, state.phase)
        assertEquals(1, state.cycle)
        assertEquals(TimerStatus.RUNNING, state.status)
        assertEquals(5 * 60_000L, state.totalMs)

        // Short Break 1 -> Focus 2
        state = TimerEngine.completePhase(state, cfg, 3000L, "phone")
        assertEquals(TimerPhase.FOCUS, state.phase)
        assertEquals(2, state.cycle)

        // Focus 2 -> Long Break (since cycle == cyclesBeforeLongBreak)
        state = TimerEngine.completePhase(state, cfg, 4000L, "phone")
        assertEquals(TimerPhase.LONG_BREAK, state.phase)
        assertEquals(2, state.cycle)
        assertEquals(15 * 60_000L, state.totalMs)

        // Long Break -> Focus 1
        state = TimerEngine.completePhase(state, cfg, 5000L, "phone")
        assertEquals(TimerPhase.FOCUS, state.phase)
        assertEquals(1, state.cycle)
    }

    @Test
    fun `one-shot mode returns to idle focus on completion`() {
        val oneShotCfg = defaultConfig.copy(pomodoroCycles = false, autoStartNextPhase = true)
        val running = TimerEngine.start(TimerState(), 120_000L, oneShotCfg, 1000L, "phone")
        val done = TimerEngine.completePhase(running, oneShotCfg, 121_000L, "phone")
        assertEquals(TimerStatus.IDLE, done.status)
        assertEquals(TimerPhase.FOCUS, done.phase)
        assertEquals(1, done.cycle)
    }
}
