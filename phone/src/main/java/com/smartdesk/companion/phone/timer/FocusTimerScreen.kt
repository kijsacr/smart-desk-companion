package com.smartdesk.companion.phone.timer

import android.content.res.Configuration
import android.view.HapticFeedbackConstants
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.smartdesk.companion.shared.LiquidTimerCircle
import com.smartdesk.companion.shared.TimerConfig
import com.smartdesk.companion.shared.TimerEngine
import com.smartdesk.companion.shared.TimerPhase
import com.smartdesk.companion.shared.TimerStatus
import kotlinx.coroutines.delay
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Phone Pomodoro / Focus Timer controller (Section 7.2):
 * - Middle: glass-rimmed LiquidTimerCircle (Reference A) showing chosen duration (`HH:MM`)
 *   while idle or live countdown while running/paused, plus phase & cycle label.
 * - Bottom-right: two concentric quarter-ring arc dials (Reference B) centred on the bottom-right
 *   corner — outer arc = minutes (0..59), inner arc = hours (0..9), with ticks, draggable thumbs,
 *   CLOCK_TICK haptics, and accessibility increment/decrement actions.
 * - Corner centre (>= 60 dp round button): tap = start/pause/resume, long-press = reset;
 *   small Reset button appears next to it while paused.
 */
@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
fun FocusTimerScreen(
    timerManager: PhoneTimerManager,
    onOpenAppSettings: () -> Unit,
    modifier: Modifier = Modifier
) {
    val state by timerManager.timerState.collectAsState()
    val config by timerManager.timerConfig.collectAsState()
    val serverOffsetMs by timerManager.serverTimeOffsetMs.collectAsState()
    val firebaseError by timerManager.firebaseError.collectAsState()

    val view = LocalView.current
    val isLandscape = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

    var dialHours by remember { mutableIntStateOf((config.focusMin / 60).coerceIn(0, 9)) }
    var dialMinutes by remember { mutableIntStateOf((config.focusMin % 60).coerceIn(0, 59)) }
    var showTimerSettingsSheet by remember { mutableStateOf(false) }

    // Sync dial defaults when config changes while idle
    LaunchedEffect(config.focusMin, state.status, state.phase) {
        if (state.status == TimerStatus.IDLE) {
            val baseMin = if (config.pomodoroCycles && state.phase != TimerPhase.FOCUS) {
                (config.durationMsFor(state.phase) / 60_000L).toInt()
            } else {
                config.focusMin
            }
            dialHours = (baseMin / 60).coerceIn(0, 9)
            dialMinutes = (baseMin % 60).coerceIn(0, 59)
            if (dialHours == 0 && dialMinutes == 0) dialMinutes = 1
        }
    }

    // 250ms display clock ticker while running (liquid wave itself animates at display refresh in Canvas)
    var displayNowMs by remember { mutableLongStateOf(System.currentTimeMillis() + serverOffsetMs) }
    LaunchedEffect(state.status, state.endsAt, state.rev, serverOffsetMs) {
        displayNowMs = System.currentTimeMillis() + serverOffsetMs
        if (state.status == TimerStatus.RUNNING) {
            while (true) {
                val now = System.currentTimeMillis() + serverOffsetMs
                displayNowMs = now
                if (TimerEngine.isFinished(state, now)) {
                    val stale = TimerEngine.isStaleFinished(state, now)
                    timerManager.completePhaseIfCurrent(
                        expectedRev = state.rev,
                        playLocalAlert = !stale
                    )
                    break
                }
                delay(200L)
            }
        }
    }

    val totalDialMinutes = (dialHours * 60 + dialMinutes).coerceAtLeast(1)
    val dialDurationMs = totalDialMinutes * 60_000L
    val dialsLocked = state.isActive

    val centerText = if (state.status == TimerStatus.IDLE) {
        TimerEngine.formatDialDuration(dialHours, dialMinutes)
    } else {
        TimerEngine.formatCountdown(TimerEngine.remainingMs(state, displayNowMs))
    }

    val phaseText = buildString {
        append(state.phase.displayLabel)
        if (config.pomodoroCycles) {
            append(" • ${state.cycle}/${state.cyclesBeforeLongBreak}")
        }
        if (state.status == TimerStatus.PAUSED) {
            append(" (Paused)")
        }
    }

    fun updateDials(newH: Int, newM: Int) {
        val clampedH = newH.coerceIn(0, 9)
        var clampedM = newM.coerceIn(0, 59)
        if (clampedH == 0 && clampedM < 1) clampedM = 1
        if (clampedH != dialHours || clampedM != dialMinutes) {
            dialHours = clampedH
            dialMinutes = clampedM
            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color(0xFF07090F), Color(0xFF0B1020), Color(0xFF06070B))
                )
            )
    ) {
        // Top Header Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            IconButton(
                onClick = onOpenAppSettings,
                modifier = Modifier
                    .size(44.dp)
                    .background(Color(0xFF1A1B1E), RoundedCornerShape(12.dp))
                    .border(1.dp, Color(0xFF2E3036), RoundedCornerShape(12.dp))
            ) {
                Icon(
                    imageVector = Icons.Default.Settings,
                    contentDescription = "App Settings",
                    tint = Color.White,
                    modifier = Modifier.size(22.dp)
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Focus",
                    color = Color.White,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Black
                )
                Text(
                    text = if (config.pomodoroCycles) {
                        "Pomodoro • ${config.focusMin}m / ${config.shortBreakMin}m / ${config.longBreakMin}m"
                    } else {
                        "One-shot countdown"
                    },
                    color = Color(0xFF9AA0A6),
                    fontSize = 12.sp
                )
            }

            IconButton(
                onClick = { showTimerSettingsSheet = true },
                modifier = Modifier
                    .size(44.dp)
                    .background(Color(0xFF1A1B1E), RoundedCornerShape(12.dp))
                    .border(1.dp, Color(0xFF2E3036), RoundedCornerShape(12.dp))
            ) {
                Icon(
                    imageVector = Icons.Default.Tune,
                    contentDescription = "Timer Settings",
                    tint = Color(0xFF63B8FF),
                    modifier = Modifier.size(22.dp)
                )
            }
        }

        // Firebase Error State Banner (e.g., HTTP 401 / permission denied)
        if (!firebaseError.isNullOrBlank()) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 74.dp, start = 20.dp, end = 20.dp)
                    .fillMaxWidth()
                    .background(Color(0xFF331416), RoundedCornerShape(14.dp))
                    .border(1.dp, Color(0xFFEF4444), RoundedCornerShape(14.dp))
                    .padding(12.dp)
            ) {
                Text(
                    text = firebaseError.orEmpty(),
                    color = Color(0xFFFCA5A5),
                    fontSize = 13.sp
                )
            }
        }

        // Liquid Circle (centred in remaining space in landscape, or upper-middle in portrait)
        Box(
            modifier = if (isLandscape) {
                Modifier
                    .align(Alignment.CenterStart)
                    .fillMaxWidth(0.55f)
                    .fillMaxHeight()
                    .padding(top = 64.dp, bottom = 16.dp, start = 20.dp)
            } else {
                Modifier
                    .align(Alignment.Center)
                    .padding(bottom = 130.dp)
            },
            contentAlignment = Alignment.Center
        ) {
            LiquidTimerCircle(
                fillFractionProvider = {
                    val liveNow = System.currentTimeMillis() + serverOffsetMs
                    TimerEngine.fillFraction(state, liveNow)
                },
                centerText = centerText,
                phaseLabel = phaseText,
                isBreakPhase = state.phase.isBreak,
                animate = state.status == TimerStatus.RUNNING,
                centerFontSize = if (isLandscape) 44.sp else 54.sp,
                labelFontSize = 15.sp,
                modifier = Modifier.size(if (isLandscape) 210.dp else 256.dp)
            )
        }

        // Bottom-Right Concentric Quarter-Ring Arc Dials + Corner Start/Pause Button
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 12.dp, bottom = 12.dp)
                .size(if (isLandscape) 248.dp else 284.dp)
        ) {
            QuarterRingArcDials(
                hours = dialHours,
                minutes = dialMinutes,
                locked = dialsLocked,
                onHoursChanged = { h -> updateDials(h, dialMinutes) },
                onMinutesChanged = { m -> updateDials(dialHours, m) },
                modifier = Modifier.fillMaxSize()
            )

            // Small Reset control next to the corner button while paused
            if (state.status == TimerStatus.PAUSED) {
                IconButton(
                    onClick = {
                        view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                        timerManager.resetTimer(dialDurationMs)
                    },
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 86.dp, bottom = 12.dp)
                        .size(46.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF1F2430))
                        .border(1.dp, Color(0xFF3E4658), CircleShape)
                ) {
                    Icon(
                        imageVector = Icons.Default.Refresh,
                        contentDescription = "Reset Timer",
                        tint = Color.White,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            // Corner Start / Pause / Resume round button (>= 56dp, long-press = reset)
            Box(
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 8.dp, bottom = 8.dp)
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(
                        Brush.linearGradient(
                            colors = if (state.phase.isBreak) {
                                listOf(Color(0xFF14B8A6), Color(0xFF0F766E))
                            } else {
                                listOf(Color(0xFF7C4DFF), Color(0xFF2563EB))
                            }
                        )
                    )
                    .border(2.dp, Color.White.copy(alpha = 0.35f), CircleShape)
                    .combinedClickable(
                        onClick = {
                            view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                            timerManager.toggleStartPauseResume(dialDurationMs)
                        },
                        onLongClick = {
                            view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                            timerManager.resetTimer(dialDurationMs)
                        }
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (state.status == TimerStatus.RUNNING) {
                        Icons.Default.Pause
                    } else {
                        Icons.Default.PlayArrow
                    },
                    contentDescription = when (state.status) {
                        TimerStatus.RUNNING -> "Pause Focus Timer"
                        TimerStatus.PAUSED -> "Resume Focus Timer"
                        TimerStatus.IDLE -> "Start Focus Timer"
                    },
                    tint = Color.White,
                    modifier = Modifier.size(32.dp)
                )
            }
        }
    }

    if (showTimerSettingsSheet) {
        ModalBottomSheet(
            onDismissRequest = { showTimerSettingsSheet = false },
            containerColor = Color(0xFF14161D)
        ) {
            FocusTimerSettingsSheetContent(
                config = config,
                onSave = { updated ->
                    timerManager.saveConfig(updated)
                },
                onClose = { showTimerSettingsSheet = false }
            )
        }
    }
}

/**
 * Reference B concentric quarter-ring arc dials anchored to the bottom-right corner:
 * - Outer arc (larger radius) = Minutes (0..59), stronger tick every 5 min
 * - Inner arc (smaller radius) = Hours (0..9), tick every hour
 * - Translucent blue band styling harmonized with the dark theme
 * - Visually dimmed & non-interactive when [locked] is true
 */
@Composable
private fun QuarterRingArcDials(
    hours: Int,
    minutes: Int,
    locked: Boolean,
    onHoursChanged: (Int) -> Unit,
    onMinutesChanged: (Int) -> Unit,
    modifier: Modifier = Modifier
) {
    // Active drag ring: 0 = none, 1 = inner (hours), 2 = outer (minutes)
    var activeRing by remember { mutableIntStateOf(0) }

    fun handleTouchAt(offset: Offset, size: Size, isInitialDown: Boolean) {
        if (locked) return
        val originX = size.width - 36f
        val originY = size.height - 36f
        val dx = offset.x - originX
        val dy = offset.y - originY
        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()

        val maxR = minOf(originX, originY)
        val outerR = maxR * 0.86f
        val innerR = maxR * 0.56f
        val midSplit = (outerR + innerR) / 2f

        val ring = if (isInitialDown) {
            when {
                dist < innerR * 0.55f -> 0 // Inside the corner Start button
                dist >= midSplit -> 2
                else -> 1
            }.also { activeRing = it }
        } else {
            activeRing
        }
        if (ring == 0) return

        // Quarter arc spans from 180° (left, horizontal) to 270° (top, vertical) in screen coords
        var angleDeg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
        if (angleDeg < 0f) angleDeg += 360f
        // Map [180..270] -> fraction [0..1]
        val clamped = angleDeg.coerceIn(180f, 270f)
        val fraction = (clamped - 180f) / 90f

        if (ring == 2) {
            val snappedMin = (fraction * 59f).roundToInt().coerceIn(0, 59)
            onMinutesChanged(snappedMin)
        } else if (ring == 1) {
            val snappedHr = (fraction * 9f).roundToInt().coerceIn(0, 9)
            onHoursChanged(snappedHr)
        }
    }

    val alphaScale = if (locked) 0.35f else 1f

    Box(
        modifier = modifier
            .semantics {
                contentDescription = "Focus timer dials: $hours hours, $minutes minutes"
                customActions = listOf(
                    CustomAccessibilityAction("Increase minutes") {
                        if (!locked) onMinutesChanged((minutes + 1).coerceAtMost(59))
                        true
                    },
                    CustomAccessibilityAction("Decrease minutes") {
                        if (!locked) onMinutesChanged((minutes - 1).coerceAtLeast(0))
                        true
                    },
                    CustomAccessibilityAction("Increase hours") {
                        if (!locked) onHoursChanged((hours + 1).coerceAtMost(9))
                        true
                    },
                    CustomAccessibilityAction("Decrease hours") {
                        if (!locked) onHoursChanged((hours - 1).coerceAtLeast(0))
                        true
                    }
                )
            }
            .pointerInput(locked, hours, minutes) {
                detectTapGestures { pos ->
                    handleTouchAt(pos, Size(size.width.toFloat(), size.height.toFloat()), true)
                    activeRing = 0
                }
            }
            .pointerInput(locked, hours, minutes) {
                detectDragGestures(
                    onDragStart = { pos ->
                        handleTouchAt(pos, Size(size.width.toFloat(), size.height.toFloat()), true)
                    },
                    onDragEnd = { activeRing = 0 },
                    onDragCancel = { activeRing = 0 },
                    onDrag = { change, _ ->
                        change.consume()
                        handleTouchAt(change.position, Size(size.width.toFloat(), size.height.toFloat()), false)
                    }
                )
            }
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val origin = Offset(size.width - 36f, size.height - 36f)
            val maxR = minOf(origin.x, origin.y)
            val outerR = maxR * 0.86f
            val innerR = maxR * 0.56f
            val outerBandWidth = 28.dp.toPx()
            val innerBandWidth = 24.dp.toPx()

            fun drawArcBand(radius: Float, strokeW: Float, color: Color, sweep: Float = 90f) {
                drawArc(
                    color = color,
                    startAngle = 180f,
                    sweepAngle = sweep,
                    useCenter = false,
                    topLeft = Offset(origin.x - radius, origin.y - radius),
                    size = Size(radius * 2f, radius * 2f),
                    style = Stroke(width = strokeW, cap = StrokeCap.Round)
                )
            }

            // Outer translucent blue quarter-ring band (Minutes 0..59)
            drawArcBand(outerR, outerBandWidth, Color(0xFF1D4ED8).copy(alpha = 0.24f * alphaScale))
            val minSweep = (minutes / 59f) * 90f
            if (minSweep > 0.5f) {
                drawArcBand(outerR, outerBandWidth * 0.65f, Color(0xFF38BDF8).copy(alpha = 0.45f * alphaScale), minSweep)
            }

            // Minute tick marks (0..59, stronger every 5 min)
            for (m in 0..59) {
                val deg = 180.0 + (m / 59.0) * 90.0
                val rad = Math.toRadians(deg)
                val major = (m % 5 == 0)
                val rIn = outerR - (if (major) outerBandWidth * 0.42f else outerBandWidth * 0.22f)
                val rOut = outerR + (if (major) outerBandWidth * 0.42f else outerBandWidth * 0.22f)
                drawLine(
                    color = Color.White.copy(alpha = (if (major) 0.72f else 0.28f) * alphaScale),
                    start = Offset(origin.x + cos(rad).toFloat() * rIn, origin.y + sin(rad).toFloat() * rIn),
                    end = Offset(origin.x + cos(rad).toFloat() * rOut, origin.y + sin(rad).toFloat() * rOut),
                    strokeWidth = if (major) 2.dp.toPx() else 1.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }

            // Inner translucent indigo/blue quarter-ring band (Hours 0..9)
            drawArcBand(innerR, innerBandWidth, Color(0xFF3B82F6).copy(alpha = 0.22f * alphaScale))
            val hrSweep = (hours / 9f) * 90f
            if (hrSweep > 0.5f) {
                drawArcBand(innerR, innerBandWidth * 0.65f, Color(0xFF818CF8).copy(alpha = 0.52f * alphaScale), hrSweep)
            }

            // Hour tick marks (0..9)
            for (h in 0..9) {
                val deg = 180.0 + (h / 9.0) * 90.0
                val rad = Math.toRadians(deg)
                val rIn = innerR - innerBandWidth * 0.38f
                val rOut = innerR + innerBandWidth * 0.38f
                drawLine(
                    color = Color.White.copy(alpha = 0.75f * alphaScale),
                    start = Offset(origin.x + cos(rad).toFloat() * rIn, origin.y + sin(rad).toFloat() * rIn),
                    end = Offset(origin.x + cos(rad).toFloat() * rOut, origin.y + sin(rad).toFloat() * rOut),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }

            // Draggable Minute Thumb
            val minRad = Math.toRadians(180.0 + (minutes / 59.0) * 90.0)
            val minThumb = Offset(
                origin.x + cos(minRad).toFloat() * outerR,
                origin.y + sin(minRad).toFloat() * outerR
            )
            drawCircle(
                color = Color(0xFF38BDF8).copy(alpha = alphaScale),
                radius = 11.dp.toPx(),
                center = minThumb
            )
            drawCircle(
                color = Color.White.copy(alpha = alphaScale),
                radius = 5.dp.toPx(),
                center = minThumb
            )

            // Draggable Hour Thumb
            val hrRad = Math.toRadians(180.0 + (hours / 9.0) * 90.0)
            val hrThumb = Offset(
                origin.x + cos(hrRad).toFloat() * innerR,
                origin.y + sin(hrRad).toFloat() * innerR
            )
            drawCircle(
                color = Color(0xFFA78BFA).copy(alpha = alphaScale),
                radius = 10.dp.toPx(),
                center = hrThumb
            )
            drawCircle(
                color = Color.White.copy(alpha = alphaScale),
                radius = 4.5.dp.toPx(),
                center = hrThumb
            )
        }

        // Compact value legend labels on the left/top edges of the arcs
        Text(
            text = "${minutes}m",
            color = Color(0xFF7DD3FC).copy(alpha = alphaScale),
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 4.dp, end = 48.dp)
        )
        Text(
            text = "${hours}h",
            color = Color(0xFFC4B5FD).copy(alpha = alphaScale),
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = 6.dp, bottom = 46.dp)
        )
    }
}

@Composable
private fun FocusTimerSettingsSheetContent(
    config: TimerConfig,
    onSave: (TimerConfig) -> Unit,
    onClose: () -> Unit
) {
    var shortBreak by remember(config) { mutableIntStateOf(config.shortBreakMin) }
    var longBreak by remember(config) { mutableIntStateOf(config.longBreakMin) }
    var cycles by remember(config) { mutableIntStateOf(config.cyclesBeforeLongBreak) }
    var pomodoroCycles by remember(config) { mutableStateOf(config.pomodoroCycles) }
    var autoStart by remember(config) { mutableStateOf(config.autoStartNextPhase) }
    var soundOnComplete by remember(config) { mutableStateOf(config.soundOnComplete) }
    var suppressTabletNotifs by remember(config) { mutableStateOf(config.suppressTabletNotificationsDuringFocus) }

    fun push() {
        onSave(
            config.copy(
                shortBreakMin = shortBreak,
                longBreakMin = longBreak,
                cyclesBeforeLongBreak = cycles,
                pomodoroCycles = pomodoroCycles,
                autoStartNextPhase = autoStart,
                soundOnComplete = soundOnComplete,
                suppressTabletNotificationsDuringFocus = suppressTabletNotifs
            )
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            text = "Focus Timer Settings",
            color = Color.White,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold
        )

        TimerStepperRow(
            label = "Short break (min)",
            value = shortBreak,
            min = 1,
            max = 30,
            onChange = { shortBreak = it; push() }
        )
        TimerStepperRow(
            label = "Long break (min)",
            value = longBreak,
            min = 5,
            max = 60,
            onChange = { longBreak = it; push() }
        )
        TimerStepperRow(
            label = "Cycles before long break",
            value = cycles,
            min = 1,
            max = 8,
            onChange = { cycles = it; push() }
        )

        TimerSwitchRow(
            label = "Pomodoro cycles",
            subtitle = "Off = plain one-shot countdown set by dials",
            checked = pomodoroCycles,
            onCheckedChange = { pomodoroCycles = it; push() }
        )
        TimerSwitchRow(
            label = "Auto-start next phase",
            subtitle = "Begin breaks and next focus block automatically",
            checked = autoStart,
            onCheckedChange = { autoStart = it; push() }
        )
        TimerSwitchRow(
            label = "Chime on complete",
            subtitle = "Play a gentle sound when a phase finishes",
            checked = soundOnComplete,
            onCheckedChange = { soundOnComplete = it; push() }
        )
        TimerSwitchRow(
            label = "Quiet tablet notifications during focus",
            subtitle = "Hides notification cards on tablet (OTP overlays still show)",
            checked = suppressTabletNotifs,
            onCheckedChange = { suppressTabletNotifs = it; push() }
        )

        OutlinedButton(
            onClick = onClose,
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp, bottom = 16.dp),
            shape = RoundedCornerShape(12.dp)
        ) {
            Text("Done", color = Color.White)
        }
    }
}

@Composable
private fun TimerStepperRow(
    label: String,
    value: Int,
    min: Int,
    max: Int,
    onChange: (Int) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = label, color = Color.White, fontSize = 14.sp)
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = { if (value > min) onChange(value - 1) },
                enabled = value > min,
                shape = RoundedCornerShape(10.dp)
            ) { Text("-") }
            Text(
                text = value.toString(),
                color = Color(0xFF63B8FF),
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold
            )
            OutlinedButton(
                onClick = { if (value < max) onChange(value + 1) },
                enabled = value < max,
                shape = RoundedCornerShape(10.dp)
            ) { Text("+") }
        }
    }
}

@Composable
private fun TimerSwitchRow(
    label: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = label, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(text = subtitle, color = Color(0xFF9AA0A6), fontSize = 12.sp)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(checkedTrackColor = Color(0xFF7C4DFF))
        )
    }
}
