/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

@file:Suppress("unused", "UNUSED_PARAMETER", "DEPRECATION")

package org.mozilla.fenix.browser

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlinx.coroutines.delay
import org.mozilla.fenix.safariplayer.SafariPlayerBridge

/**
 * Safari / AVPlayerViewController style floating fullscreen video player.
 *
 * This overlay is mounted by [BaseBrowserFragment] whenever the currently
 * selected tab enters DOM fullscreen. It renders a frosted glass control layer
 * on top of the engine view and implements the AVPlayer style gesture system:
 *
 *  - Touch anywhere horizontal scrubbing with a large time preview pill.
 *  - Double tap on the left/right third of the screen to seek by 15 seconds.
 *  - Pinch to zoom the engine view between fit (1.0f) and fill.
 *  - Swipe down to interactively shrink and dismiss the fullscreen player.
 *
 * @param viewportWidth Width of the underlying engine view in pixels.
 * @param viewportHeight Height of the underlying engine view in pixels.
 * @param pipAvailable Whether the host activity supports Picture-in-Picture.
 * @param onTransform Applies a scale/translation transform to the engine view.
 * @param onTransformSettled Animates the engine view back to the provided resting scale.
 * @param onDismiss Called when a swipe down gesture should close fullscreen.
 * @param onClose Called when the close button is pressed.
 * @param onPictureInPicture Called when the Picture-in-Picture button is pressed.
 */
@Composable
fun SafariFullscreenPlayerOverlay(
    viewportWidth: Int,
    viewportHeight: Int,
    pipAvailable: Boolean,
    onTransform: (Float, Float) -> Unit,
    onTransformSettled: (Float) -> Unit,
    onDismiss: () -> Unit,
    onClose: () -> Unit,
    onPictureInPicture: () -> Unit,
) {
    val state by SafariPlayerBridge.state.collectAsState()
    if (!state.active) {
        return
    }

    var controlsVisible by remember { mutableStateOf(true) }
    var scrubbing by remember { mutableStateOf(false) }
    var scrubTarget by remember { mutableStateOf<Double?>(null) }
    var zoom by remember { mutableStateOf(1f) }
    var dismissOffset by remember { mutableStateOf(0f) }
    var feedbackToken by remember { mutableStateOf(0) }
    var feedbackDelta by remember { mutableStateOf(0.0) }
    var menuExpanded by remember { mutableStateOf(false) }

    val maxZoom = remember(state.videoWidth, state.videoHeight, viewportWidth, viewportHeight) {
        fillScale(state.videoWidth, state.videoHeight, viewportWidth, viewportHeight)
    }

    // Auto hide the controls after a few seconds of uninterrupted playback.
    LaunchedEffect(state.paused, controlsVisible, scrubbing, menuExpanded) {
        if (!state.paused && controlsVisible && !scrubbing && !menuExpanded) {
            delay(AUTO_HIDE_DELAY_MS)
            controlsVisible = false
        }
    }

    // Fade out the seek feedback pill.
    LaunchedEffect(feedbackToken) {
        if (feedbackToken > 0) {
            delay(SEEK_FEEDBACK_DURATION_MS)
            feedbackToken = 0
        }
    }

    val effectiveTime = scrubTarget ?: state.currentTime
    val playedFraction =
        if (state.duration > 0.0) {
            (effectiveTime / state.duration).toFloat().coerceIn(0f, 1f)
        } else {
            0f
        }
    val dismissProgress = (dismissOffset / DISMISS_THRESHOLD).coerceIn(0f, 1f)
    val scrimAlpha =
        when {
            dismissOffset > 0f -> 0.12f + 0.33f * dismissProgress
            controlsVisible || menuExpanded -> 0.12f
            else -> 0f
        }

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = scrimAlpha))
                .pointerInput(maxZoom) {
                    val containerWidth = size.width.toFloat().coerceAtLeast(1f)
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        var mode = MODE_NONE
                        var totalDrag = Offset.Zero
                        var pinchStartDistance = 0f
                        var zoomAtPinchStart = 1f
                        var lastScrubSend = 0L
                        var cancelled = false
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) {
                                break
                            }
                            if (event.changes.any { it.isConsumed }) {
                                cancelled = true
                                break
                            }
                            if (pressed.size >= 2) {
                                if (mode != MODE_PINCH) {
                                    mode = MODE_PINCH
                                    pinchStartDistance =
                                        distanceBetween(pressed[0].position, pressed[1].position)
                                    zoomAtPinchStart = zoom
                                }
                                if (pinchStartDistance > 1f) {
                                    val currentDistance =
                                        distanceBetween(pressed[0].position, pressed[1].position)
                                    val nextZoom =
                                        (zoomAtPinchStart * (currentDistance / pinchStartDistance))
                                            .coerceIn(1f, maxZoom)
                                    zoom = nextZoom
                                    onTransform(zoom, dismissOffset)
                                }
                                event.changes.forEach { change -> change.consume() }
                                continue
                            }
                            if (mode == MODE_PINCH) {
                                continue
                            }
                            val change = pressed.first()
                            val delta = change.position - change.previousPosition
                            totalDrag += delta
                            if (mode == MODE_NONE && totalDrag.getDistance() > viewConfiguration.touchSlop) {
                                mode =
                                    when {
                                        abs(totalDrag.x) > abs(totalDrag.y) -> MODE_SCRUB
                                        totalDrag.y > 0f -> MODE_DISMISS
                                        else -> MODE_NONE
                                    }
                                if (mode != MODE_NONE) {
                                    controlsVisible = true
                                }
                            }
                            when (mode) {
                                MODE_SCRUB -> {
                                    val duration = state.duration.coerceAtLeast(0.0)
                                    val base = scrubTarget ?: state.currentTime
                                    val target =
                                        (base + (delta.x / containerWidth) * duration)
                                            .coerceIn(0.0, duration)
                                    scrubTarget = target
                                    scrubbing = true
                                    val now = System.currentTimeMillis()
                                    if (now - lastScrubSend >= SCRUB_COMMAND_INTERVAL_MS) {
                                        lastScrubSend = now
                                        SafariPlayerBridge.seekTo(target)
                                    }
                                    change.consume()
                                }
                                MODE_DISMISS -> {
                                    dismissOffset =
                                        (dismissOffset + delta.y * 0.7f).coerceAtLeast(0f)
                                    val progress =
                                        (dismissOffset / DISMISS_THRESHOLD).coerceIn(0f, 1f)
                                    onTransform(zoom * (1f - 0.25f * progress), dismissOffset)
                                    change.consume()
                                }
                                else -> Unit
                            }
                        }
                        if (cancelled) {
                            when (mode) {
                                MODE_SCRUB -> {
                                    scrubTarget = null
                                    scrubbing = false
                                }
                                MODE_DISMISS -> {
                                    dismissOffset = 0f
                                    onTransform(zoom, 0f)
                                    onTransformSettled(zoom)
                                }
                                MODE_PINCH -> {
                                    onTransform(zoom, 0f)
                                    onTransformSettled(zoom)
                                }
                                else -> Unit
                            }
                        } else {
                            when (mode) {
                                MODE_SCRUB -> {
                                    scrubTarget?.let { target -> SafariPlayerBridge.seekTo(target) }
                                    scrubTarget = null
                                    scrubbing = false
                                }
                                MODE_DISMISS -> {
                                    if (dismissOffset > DISMISS_THRESHOLD) {
                                        onDismiss()
                                    } else {
                                        dismissOffset = 0f
                                        onTransform(zoom, 0f)
                                        onTransformSettled(zoom)
                                    }
                                }
                                MODE_PINCH -> {
                                    zoom =
                                        when {
                                            zoom < 1.08f -> 1f
                                            zoom > maxZoom * 0.9f -> maxZoom
                                            else -> zoom
                                        }
                                    onTransform(zoom, 0f)
                                    onTransformSettled(zoom)
                                }
                                else -> Unit
                            }
                        }
                    }
                }
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = { controlsVisible = !controlsVisible },
                        onDoubleTap = { position ->
                            val third = size.width / 3f
                            when {
                                position.x < third -> {
                                    SafariPlayerBridge.seekBy(-SEEK_STEP_SECONDS)
                                    feedbackDelta = -SEEK_STEP_SECONDS
                                    feedbackToken += 1
                                }
                                position.x > 2f * third -> {
                                    SafariPlayerBridge.seekBy(SEEK_STEP_SECONDS)
                                    feedbackDelta = SEEK_STEP_SECONDS
                                    feedbackToken += 1
                                }
                                else -> SafariPlayerBridge.togglePlay()
                            }
                            controlsVisible = true
                        },
                    )
                },
    ) {
        AnimatedVisibility(
            visible = controlsVisible && scrubTarget == null,
            modifier = Modifier.align(Alignment.TopCenter),
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Row(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 18.dp, vertical = 18.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GlassPill {
                    GlassIconButton(onClick = onClose) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = "Exit fullscreen",
                            tint = Color.White,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    if (pipAvailable) {
                        Spacer(modifier = Modifier.width(6.dp))
                        GlassIconButton(onClick = onPictureInPicture) {
                            Text(
                                text = "PiP",
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
                GlassPill {
                    GlassIconButton(onClick = { SafariPlayerBridge.toggleMute() }) {
                        SpeakerIcon(muted = state.muted)
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = controlsVisible && scrubTarget == null,
            modifier = Modifier.align(Alignment.Center),
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(28.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                GlassIconButton(
                    onClick = { SafariPlayerBridge.seekBy(-SEEK_STEP_SECONDS) },
                    buttonSize = 58.dp,
                    backgroundColor = GlassBackground,
                ) {
                    Text(
                        text = "-15",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                GlassIconButton(
                    onClick = { SafariPlayerBridge.togglePlay() },
                    buttonSize = 72.dp,
                    backgroundColor = GlassBackground,
                ) {
                    if (state.paused) {
                        Icon(
                            imageVector = Icons.Filled.PlayArrow,
                            contentDescription = "Play",
                            tint = Color.White,
                            modifier = Modifier.size(38.dp),
                        )
                    } else {
                        PauseIcon()
                    }
                }
                GlassIconButton(
                    onClick = { SafariPlayerBridge.seekBy(SEEK_STEP_SECONDS) },
                    buttonSize = 58.dp,
                    backgroundColor = GlassBackground,
                ) {
                    Text(
                        text = "+15",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = controlsVisible && (scrubTarget == null || scrubbing),
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            GlassPill(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 20.dp),
            ) {
                Text(
                    text = formatClock(effectiveTime),
                    color = Color.White,
                    fontSize = 13.sp,
                )
                Spacer(modifier = Modifier.width(10.dp))
                GlassScrubber(
                    progress = playedFraction,
                    onScrubStart = {
                        scrubbing = true
                        scrubTarget = state.currentTime
                    },
                    onScrub = { fraction ->
                        val duration = state.duration.coerceAtLeast(0.0)
                        scrubTarget = fraction.toDouble() * duration
                    },
                    onScrubEnd = {
                        scrubTarget?.let { target -> SafariPlayerBridge.seekTo(target) }
                        scrubTarget = null
                        scrubbing = false
                    },
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(10.dp))
                Text(
                    text = "-" + formatClock(state.duration - effectiveTime),
                    color = Color.White.copy(alpha = 0.8f),
                    fontSize = 13.sp,
                )
                Spacer(modifier = Modifier.width(4.dp))
                GlassIconButton(
                    onClick = { menuExpanded = true },
                    buttonSize = 34.dp,
                    backgroundColor = Color.White.copy(alpha = 0.10f),
                ) {
                    Icon(
                        imageVector = Icons.Filled.MoreVert,
                        contentDescription = "Playback settings",
                        tint = Color.White,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }

        val previewTarget = scrubTarget
        if (previewTarget != null) {
            Box(modifier = Modifier.align(Alignment.Center)) {
                GlassPill {
                    Column(
                        modifier = Modifier.padding(horizontal = 22.dp, vertical = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(
                            text = formatClock(previewTarget),
                            color = Color.White,
                            fontSize = 28.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "of " + formatClock(state.duration),
                            color = Color.White.copy(alpha = 0.7f),
                            fontSize = 12.sp,
                        )
                    }
                }
            }
        }

        if (feedbackToken > 0) {
            Box(
                modifier =
                    Modifier
                        .align(
                            if (feedbackDelta < 0) Alignment.CenterStart else Alignment.CenterEnd,
                        )
                        .padding(horizontal = 56.dp),
            ) {
                GlassPill {
                    Text(
                        text = if (feedbackDelta < 0) "-15s" else "+15s",
                        color = Color.White,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
        }

        if (menuExpanded) {
            Box(
                modifier =
                    Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            detectTapGestures(onTap = { menuExpanded = false })
                        },
            )
            Column(
                modifier =
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(end = 22.dp, bottom = 92.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(GlassBackground)
                        .border(1.dp, GlassBorder, RoundedCornerShape(18.dp))
                        .padding(vertical = 6.dp),
            ) {
                PLAYBACK_RATES.forEach { rate ->
                    val selected = abs(state.playbackRate - rate) < 0.01f
                    Text(
                        text = formatRate(rate),
                        color = if (selected) AccentColor else Color.White,
                        fontSize = 15.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    SafariPlayerBridge.setRate(rate)
                                    menuExpanded = false
                                }
                                .padding(horizontal = 24.dp, vertical = 10.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun GlassPill(
    modifier: Modifier = Modifier,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier =
            modifier
                .clip(RoundedCornerShape(percent = 50))
                .background(GlassBackground)
                .border(1.dp, GlassBorder, RoundedCornerShape(percent = 50))
                .padding(horizontal = 8.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
private fun GlassIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    buttonSize: Dp = 44.dp,
    backgroundColor: Color = Color.White.copy(alpha = 0.14f),
    content: @Composable () -> Unit,
) {
    Box(
        modifier =
            modifier
                .size(buttonSize)
                .clip(CircleShape)
                .background(backgroundColor)
                .border(1.dp, GlassBorder, CircleShape)
                .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

@Composable
private fun GlassScrubber(
    progress: Float,
    onScrubStart: () -> Unit,
    onScrub: (Float) -> Unit,
    onScrubEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var trackWidth by remember { mutableStateOf(1) }
    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .height(32.dp)
                .onSizeChanged { trackWidth = it.width.coerceAtLeast(1) }
                .pointerInput(Unit) {
                    awaitEachGesture {
                        var started = false
                        try {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            onScrubStart()
                            started = true
                            onScrub((down.position.x / trackWidth.toFloat()).coerceIn(0f, 1f))
                            down.consume()
                            while (true) {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.filter { it.pressed }
                                if (pressed.isEmpty()) {
                                    break
                                }
                                val change = pressed.first()
                                onScrub((change.position.x / trackWidth.toFloat()).coerceIn(0f, 1f))
                                change.consume()
                            }
                        } finally {
                            if (started) {
                                onScrubEnd()
                            }
                        }
                    }
                },
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val trackHeight = 5.dp.toPx()
            val centerY = size.height / 2f
            val radius = trackHeight / 2f
            drawRoundRect(
                color = Color.White.copy(alpha = 0.24f),
                topLeft = Offset(0f, centerY - radius),
                size = Size(size.width, trackHeight),
                cornerRadius = CornerRadius(radius),
            )
            val filled = size.width * progress.coerceIn(0f, 1f)
            drawRoundRect(
                color = Color.White,
                topLeft = Offset(0f, centerY - radius),
                size = Size(filled, trackHeight),
                cornerRadius = CornerRadius(radius),
            )
            drawCircle(
                color = Color.White,
                radius = 7.dp.toPx(),
                center = Offset(filled, centerY),
            )
        }
    }
}

@Composable
private fun PauseIcon() {
    Canvas(modifier = Modifier.size(24.dp)) {
        val barWidth = size.width * 0.26f
        val barHeight = size.height * 0.9f
        val top = (size.height - barHeight) / 2f
        val radius = CornerRadius(barWidth / 3f)
        drawRoundRect(
            color = Color.White,
            topLeft = Offset(size.width * 0.14f, top),
            size = Size(barWidth, barHeight),
            cornerRadius = radius,
        )
        drawRoundRect(
            color = Color.White,
            topLeft = Offset(size.width * 0.6f, top),
            size = Size(barWidth, barHeight),
            cornerRadius = radius,
        )
    }
}

@Composable
private fun SpeakerIcon(muted: Boolean) {
    Canvas(modifier = Modifier.size(20.dp)) {
        val width = size.width
        val height = size.height
        val body =
            Path().apply {
                moveTo(width * 0.06f, height * 0.34f)
                lineTo(width * 0.28f, height * 0.34f)
                lineTo(width * 0.52f, height * 0.12f)
                lineTo(width * 0.52f, height * 0.88f)
                lineTo(width * 0.28f, height * 0.66f)
                lineTo(width * 0.06f, height * 0.66f)
                close()
            }
        drawPath(path = body, color = Color.White)
        if (muted) {
            drawLine(
                color = Color.White,
                start = Offset(width * 0.62f, height * 0.3f),
                end = Offset(width * 0.94f, height * 0.7f),
                strokeWidth = width * 0.08f,
            )
            drawLine(
                color = Color.White,
                start = Offset(width * 0.94f, height * 0.3f),
                end = Offset(width * 0.62f, height * 0.7f),
                strokeWidth = width * 0.08f,
            )
        } else {
            drawArc(
                color = Color.White,
                startAngle = -55f,
                sweepAngle = 110f,
                useCenter = false,
                topLeft = Offset(width * 0.42f, height * 0.18f),
                size = Size(width * 0.5f, height * 0.64f),
                style = Stroke(width = width * 0.07f),
            )
        }
    }
}

private fun distanceBetween(first: Offset, second: Offset): Float = (first - second).getDistance()

private fun fillScale(
    videoWidth: Int,
    videoHeight: Int,
    viewportWidth: Int,
    viewportHeight: Int,
): Float {
    if (videoWidth <= 0 || videoHeight <= 0 || viewportWidth <= 0 || viewportHeight <= 0) {
        return 1f
    }
    val videoAspect = videoWidth.toFloat() / videoHeight.toFloat()
    val viewportAspect = viewportWidth.toFloat() / viewportHeight.toFloat()
    val scale = max(viewportAspect / videoAspect, videoAspect / viewportAspect)
    return scale.coerceIn(1f, 3f)
}

private fun formatClock(seconds: Double): String {
    val totalSeconds = seconds.coerceAtLeast(0.0).toLong()
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val remainingSeconds = totalSeconds % 60L
    return if (hours > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hours, minutes, remainingSeconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, remainingSeconds)
    }
}

private fun formatRate(rate: Float): String =
    when (rate) {
        0.5f -> "0.5x"
        1f -> "1.0x"
        1.25f -> "1.25x"
        1.5f -> "1.5x"
        2f -> "2.0x"
        else -> "${rate}x"
    }

private val GlassBackground = Color(0xFF1C1C1E).copy(alpha = 0.65f)
private val GlassBorder = Color.White.copy(alpha = 0.22f)
private val AccentColor = Color(0xFFFF9F0A)
private val PLAYBACK_RATES = listOf(0.5f, 1f, 1.25f, 1.5f, 2f)

private const val AUTO_HIDE_DELAY_MS = 3_500L
private const val SEEK_FEEDBACK_DURATION_MS = 750L
private const val SCRUB_COMMAND_INTERVAL_MS = 80L
private const val SEEK_STEP_SECONDS = 15.0
private const val DISMISS_THRESHOLD = 180f

private const val MODE_NONE = 0
private const val MODE_SCRUB = 1
private const val MODE_DISMISS = 2
private const val MODE_PINCH = 3
