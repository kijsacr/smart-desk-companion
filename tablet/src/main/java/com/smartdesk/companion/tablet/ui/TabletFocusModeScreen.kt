package com.smartdesk.companion.tablet.ui

import android.media.RingtoneManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.smartdesk.companion.shared.ClockTheme
import com.smartdesk.companion.shared.LiquidTimerCircle
import com.smartdesk.companion.shared.TimerConfig
import com.smartdesk.companion.shared.TimerEngine
import com.smartdesk.companion.shared.TimerState
import com.smartdesk.companion.shared.TimerStatus
import com.smartdesk.companion.tablet.media.MediaPlaybackState
import com.smartdesk.companion.tablet.sync.SyncConnectionStatus
import com.smartdesk.companion.tablet.ui.touch.ghostTouchSafeClickable
import kotlinx.coroutines.delay

/**
 * Section 7.3: Dedicated Tablet Focus Layout (display-only timer + music controls + clock).
 *
 * Shown in the DeskCompanionScreen base layer whenever `timer/state.status` is `running` or
 * `paused`. Contains ONLY:
 *   1. Liquid circle timer (Reference A, display-only — no timer buttons to avoid ghost touches)
 *   2. Compact Float clock (harmonized with effectiveClockTheme)
 *   3. Music controls (reusing SpotifyMediaControllerManager & ghostTouchSafeClickable)
 *
 * Always-on care:
 *   - Lives inside DeskCompanionScreen's Pixel Shift & GhostTouchMitigation container
 *   - Drops wave animation to ~30 fps when Night Schedule is active
 *   - Stops all animation when screen is off or Activity is not RESUMED
 *   - Never covers OTP, Timetable, Battery overlays, or Performance Mode
 */
@Composable
fun TabletFocusModeScreen(
    timerState: TimerState,
    timerConfig: TimerConfig,
    timerSyncError: String?,
    serverTimeOffsetMs: Long,
    clockTheme: ClockTheme,
    syncStatus: SyncConnectionStatus,
    mediaState: MediaPlaybackState,
    isNightScheduleActive: Boolean,
    isScreenOffByProximity: Boolean,
    onTimerPhaseFinished: (expectedRev: Long, isStale: Boolean) -> Unit,
    onPlayPause: () -> Unit,
    onSkipPrevious: () -> Unit,
    onSkipNext: () -> Unit,
    onTrackAreaClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var isResumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, _ ->
            isResumed = lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    var displayNowMs by remember { mutableLongStateOf(System.currentTimeMillis() + serverTimeOffsetMs) }
    var lastHandledRev by remember { mutableLongStateOf(-1L) }
    val completionShimmer = remember { Animatable(0f) }

    LaunchedEffect(timerState.status, timerState.endsAt, timerState.rev, serverTimeOffsetMs) {
        displayNowMs = System.currentTimeMillis() + serverTimeOffsetMs
        if (timerState.status == TimerStatus.RUNNING) {
            while (true) {
                val now = System.currentTimeMillis() + serverTimeOffsetMs
                displayNowMs = now
                if (TimerEngine.isFinished(timerState, now) && lastHandledRev != timerState.rev) {
                    lastHandledRev = timerState.rev
                    val isStale = TimerEngine.isStaleFinished(timerState, now)
                    if (!isStale) {
                        if (timerConfig.soundOnComplete) {
                            runCatching {
                                val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                                RingtoneManager.getRingtone(context, uri)?.play()
                            }
                        }
                        // Gentle full-circle shimmer pulse before transitioning
                        completionShimmer.snapTo(0f)
                        completionShimmer.animateTo(1f, tween(durationMillis = 450))
                        completionShimmer.animateTo(0f, tween(durationMillis = 650))
                    }
                    onTimerPhaseFinished(timerState.rev, isStale)
                    break
                }
                delay(200L)
            }
        }
    }

    val animateLiquid = isResumed &&
        !isScreenOffByProximity &&
        timerState.status == TimerStatus.RUNNING

    val countdownText = TimerEngine.formatCountdown(
        TimerEngine.remainingMs(timerState, displayNowMs)
    )
    val phaseText = buildString {
        append(timerState.phase.displayLabel)
        if (timerConfig.pomodoroCycles) {
            append(" • ${timerState.cycle}/${timerState.cyclesBeforeLongBreak}")
        }
        if (timerState.status == TimerStatus.PAUSED) {
            append(" • Paused")
        }
    }

    Box(modifier = modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(32.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // LEFT HALF: Large Glass Liquid Timer Circle (display-only)
            Box(
                modifier = Modifier
                    .weight(0.54f)
                    .fillMaxHeight(),
                contentAlignment = Alignment.Center
            ) {
                LiquidTimerCircle(
                    fillFractionProvider = {
                        val liveNow = System.currentTimeMillis() + serverTimeOffsetMs
                        TimerEngine.fillFraction(timerState, liveNow)
                    },
                    centerText = countdownText,
                    phaseLabel = phaseText,
                    isBreakPhase = timerState.phase.isBreak,
                    animate = animateLiquid,
                    reducedFrameRate = isNightScheduleActive,
                    completionShimmerProgress = completionShimmer.value,
                    centerFontSize = 68.sp,
                    labelFontSize = 18.sp,
                    modifier = Modifier.size(340.dp)
                )
            }

            // RIGHT HALF: Clock (top) + Music Controls (bottom)
            Column(
                modifier = Modifier
                    .weight(0.46f)
                    .fillMaxHeight()
                    .padding(vertical = 12.dp),
                verticalArrangement = Arrangement.SpaceEvenly,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                FloatClockAndDateSectionShared(
                    clockTheme = clockTheme,
                    syncStatus = syncStatus,
                    onSyncDotClick = {},
                    enableInternalPixelShift = false,
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                )

                Spacer(Modifier.height(12.dp))

                FocusMusicControlsCard(
                    clockTheme = clockTheme,
                    mediaState = mediaState,
                    onPlayPause = onPlayPause,
                    onSkipPrevious = onSkipPrevious,
                    onSkipNext = onSkipNext,
                    onTrackAreaClick = onTrackAreaClick,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        if (!timerSyncError.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .background(Color(0xCC3A1215), RoundedCornerShape(12.dp))
                    .border(1.dp, Color(0xFFEF4444), RoundedCornerShape(12.dp))
                    .padding(horizontal = 14.dp, vertical = 6.dp)
            ) {
                Text(
                    text = timerSyncError,
                    color = Color(0xFFFCA5A5),
                    fontSize = 12.sp
                )
            }
        }
    }
}

@Composable
private fun FocusMusicControlsCard(
    clockTheme: ClockTheme,
    mediaState: MediaPlaybackState,
    onPlayPause: () -> Unit,
    onSkipPrevious: () -> Unit,
    onSkipNext: () -> Unit,
    onTrackAreaClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val accent = clockTheme.digitColors.firstOrNull() ?: Color(0xFF9B6BFF)
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(24.dp))
            .background(Color(0xFF12131A))
            .border(1.dp, Color(0xFF262938), RoundedCornerShape(24.dp))
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .ghostTouchSafeClickable(onClick = onTrackAreaClick),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xFF1E202C)),
                contentAlignment = Alignment.Center
            ) {
                val art = mediaState.albumArt
                if (art != null) {
                    Image(
                        bitmap = art.asImageBitmap(),
                        contentDescription = "Album art",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Icon(
                        imageVector = Icons.Default.MusicNote,
                        contentDescription = null,
                        tint = accent,
                        modifier = Modifier.size(28.dp)
                    )
                }
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = mediaState.trackTitle.ifBlank { "No track playing" },
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = mediaState.artistName.ifBlank { "Spotify" },
                    color = Color(0xFF9AA0A6),
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF1D202D))
                    .ghostTouchSafeClickable(onClick = onSkipPrevious),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.FastRewind,
                    contentDescription = "Previous track",
                    tint = Color.White,
                    modifier = Modifier.size(28.dp)
                )
            }

            Box(
                modifier = Modifier
                    .size(66.dp)
                    .clip(CircleShape)
                    .background(accent)
                    .ghostTouchSafeClickable(onClick = onPlayPause),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (mediaState.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                    contentDescription = if (mediaState.isPlaying) "Pause music" else "Play music",
                    tint = Color.Black,
                    modifier = Modifier.size(34.dp)
                )
            }

            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF1D202D))
                    .ghostTouchSafeClickable(onClick = onSkipNext),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Default.FastForward,
                    contentDescription = "Next track",
                    tint = Color.White,
                    modifier = Modifier.size(28.dp)
                )
            }
        }
    }
}
