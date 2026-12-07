package com.smartdesk.companion.shared

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for clipboard sync hash-based echo suppression, sensitive flag filtering,
 * 8 KB byte limit enforcement, and Performance Mode suppression.
 */
class ClipboardSyncGuardTest {

    @Test
    fun `echo suppressor blocks matching hash within window and allows after expiry`() {
        val suppressor = ClipboardSyncGuard.EchoSuppressor(windowMs = 3_000L)
        val text = "sync-me-once"
        val sha = ClipboardSyncGuard.sha256Hex(text)

        suppressor.recordRemoteApplied(sha, nowMs = 10_000L)
        assertTrue(suppressor.isSuppressed(sha, nowMs = 10_500L))
        assertTrue(suppressor.isSuppressed(sha, nowMs = 12_999L))

        val blocked = ClipboardSyncGuard.evaluateOutgoing(
            rawText = text,
            isSensitive = false,
            isPerformanceModeActive = false,
            echoSuppressor = suppressor,
            nowMs = 11_000L
        )
        assertEquals(
            ClipboardSyncGuard.FilterDecision.Reject(ClipboardSyncGuard.RejectReason.SUPPRESSED_ECHO),
            blocked
        )

        // After 3s window expires, same text is allowed again
        assertFalse(suppressor.isSuppressed(sha, nowMs = 13_001L))
        val allowed = ClipboardSyncGuard.evaluateOutgoing(
            rawText = text,
            isSensitive = false,
            isPerformanceModeActive = false,
            echoSuppressor = suppressor,
            nowMs = 13_001L
        )
        assertTrue(allowed is ClipboardSyncGuard.FilterDecision.Accept)
    }

    @Test
    fun `sensitive clipboard items are never sent`() {
        val suppressor = ClipboardSyncGuard.EchoSuppressor()
        val decision = ClipboardSyncGuard.evaluateOutgoing(
            rawText = "super-secret-password",
            isSensitive = true,
            isPerformanceModeActive = false,
            echoSuppressor = suppressor,
            nowMs = 1_000L
        )
        assertEquals(
            ClipboardSyncGuard.FilterDecision.Reject(ClipboardSyncGuard.RejectReason.SENSITIVE),
            decision
        )
    }

    @Test
    fun `enforces 8 KB UTF-8 byte limit accurately`() {
        val suppressor = ClipboardSyncGuard.EchoSuppressor()
        val exactLimit = "a".repeat(ClipboardSyncGuard.MAX_CLIPBOARD_BYTES)
        val ok = ClipboardSyncGuard.evaluateOutgoing(
            rawText = exactLimit,
            isSensitive = false,
            isPerformanceModeActive = false,
            echoSuppressor = suppressor,
            nowMs = 1_000L
        )
        assertTrue(ok is ClipboardSyncGuard.FilterDecision.Accept)

        val oneOver = "a".repeat(ClipboardSyncGuard.MAX_CLIPBOARD_BYTES + 1)
        val rejected = ClipboardSyncGuard.evaluateOutgoing(
            rawText = oneOver,
            isSensitive = false,
            isPerformanceModeActive = false,
            echoSuppressor = suppressor,
            nowMs = 1_000L
        )
        assertEquals(
            ClipboardSyncGuard.FilterDecision.Reject(ClipboardSyncGuard.RejectReason.TOO_LARGE),
            rejected
        )

        // Multi-byte UTF-8 (3 bytes per char): 2731 chars = 8193 bytes > 8192
        val multiByteTooBig = "\u20AC".repeat(2731)
        val rejectedUtf8 = ClipboardSyncGuard.evaluateOutgoing(
            rawText = multiByteTooBig,
            isSensitive = false,
            isPerformanceModeActive = false,
            echoSuppressor = suppressor,
            nowMs = 1_000L
        )
        assertEquals(
            ClipboardSyncGuard.FilterDecision.Reject(ClipboardSyncGuard.RejectReason.TOO_LARGE),
            rejectedUtf8
        )
    }

    @Test
    fun `suppresses clipboard syncing during Performance Mode and rejects blanks`() {
        val suppressor = ClipboardSyncGuard.EchoSuppressor()
        val perfBlocked = ClipboardSyncGuard.evaluateOutgoing(
            rawText = "normal text",
            isSensitive = false,
            isPerformanceModeActive = true,
            echoSuppressor = suppressor,
            nowMs = 1_000L
        )
        assertEquals(
            ClipboardSyncGuard.FilterDecision.Reject(ClipboardSyncGuard.RejectReason.PERFORMANCE_MODE_ACTIVE),
            perfBlocked
        )

        val blankBlocked = ClipboardSyncGuard.evaluateOutgoing(
            rawText = "   \n  ",
            isSensitive = false,
            isPerformanceModeActive = false,
            echoSuppressor = suppressor,
            nowMs = 1_000L
        )
        assertEquals(
            ClipboardSyncGuard.FilterDecision.Reject(ClipboardSyncGuard.RejectReason.EMPTY),
            blankBlocked
        )
    }
}
