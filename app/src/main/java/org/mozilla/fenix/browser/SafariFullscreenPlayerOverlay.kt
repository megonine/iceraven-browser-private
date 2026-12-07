/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

@file:Suppress("unused", "UNUSED_PARAMETER", "DEPRECATION")

package org.mozilla.fenix.browser

import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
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
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withTimeoutOrNull
import org.mozilla.fenix.safariplayer.SafariPlayerBridge

/**
 * Safari / AVPlayerViewController style floating fullscreen video player.
 *
 * This overlay is mounted by [BaseBrowserFragment] whenever the currently
 * selected tab enters DOM fullscreen. It renders a frosted glass control layer
 * on top of the engine view and implements the AVPlayer style gesture system:
 *
 *  - Touch anywhere horizontal scrubbing with a live video-frame preview and a
 *    compact time badge (there is no large time bubble).
 *  - Double tap on the left/right third of the screen to seek by 10 seconds.
 *  - Pinch to zoom the engine view between fit (1.0f) and fill.
 *  - Swipe down to interactively shrink and dismiss the fullscreen player.
 *  - Rotate button locking the activity orientation to landscape/portrait.
 *
 * Picture-in-Picture is intentionally not available: the player owns the
 * fullscreen experience until the user closes it or swipes down.
 *
 * Performance: the top level only observes [SafariPlayerBridge.state]'s
 * `active` flag. Frequently updating values (playback time, paused state,
 * volume, rate) are read by small leaf composables or during the draw phase so
 * the relatively expensive control layer is not recomposed for every state
 * message from the content script.
 *
 * @param viewportWidth Width of the underlying engine view in pixels.
 * @param viewportHeight Height of the underlying engine view in pixels.
 * @param onTransform Applies a scale/translation transform to the engine view.
 * @param onTransformSettled Animates the engine view back to the provided resting scale.
 * @param onDismiss Called when a swipe down gesture should close fullscreen.
 * @param onClose Called when the close button is pressed.
 * @param onToggleOrientation Called when the rotate button is pressed. Returns
 *   true when the orientation lock was applied, false when the platform refused
 *   it (a visible fallback message is shown in that case).
 * @param onCaptureFrame Requests a snapshot of the current video frame for the seek-bar
 *   preview; it is invoked with a small bitmap (or null while the capture is unavailable).
 */
@Composable
fun SafariFullscreenPlayerOverlay(
    viewportWidth: Int,
    viewportHeight: Int,
    onTransform: (Float, Float) -> Unit,
    onTransformSettled: (Float) -> Unit,
    onDismiss: () -> Unit,
    onClose: () -> Unit,
    onToggleOrientation: () -> Boolean,
    onCaptureFrame: ((Bitmap?) -> Unit) -> Unit,
) {
    val activeFlow = remember {
        SafariPlayerBridge.state.map { it.active }.distinctUntilChanged()
    }
    val active by activeFlow.collectAsState(initial = SafariPlayerBridge.state.value.active)
    if (!active) {
        return
    }

    var controlsVisible by remember { mutableStateOf(true) }
    var scrubbing by remember { mutableStateOf(false) }
    val scrubTarget = remember { mutableStateOf<Double?>(null) }
    var bottomScrubLastSeekAt by remember { mutableStateOf(0L) }
    var zoom by remember { mutableStateOf(1f) }
    var dismissOffset by remember { mutableStateOf(0f) }
    var feedbackToken by remember { mutableStateOf(0) }
    var feedbackDelta by remember { mutableStateOf(0.0) }
    var orientationFeedback by remember { mutableStateOf<String?>(null) }
    var orientationFeedbackToken by remember { mutableStateOf(0) }
    var menuExpanded by remember { mutableStateOf(false) }
    val previewBitmap = remember { mutableStateOf<Bitmap?>(null) }
    val currentOnCaptureFrame by rememberUpdatedState(onCaptureFrame)

    // The content script reports every time a scrub seek actually settled, so the preview
    // captures the frame at the target position instead of whatever frame happened to be
    // composited when a timer fired. Captures stay throttled because each one is a full-size
    // engine pixel copy and the scrub gesture must stay smooth.
    LaunchedEffect(scrubbing) {
        if (!scrubbing) {
            return@LaunchedEffect
        }
        previewBitmap.value = null
        var lastCaptureAt = 0L
        try {
            SafariPlayerBridge.scrubFrameRequests.collect { capturedTarget ->
                // Only display frames whose settled target is still the position under the
                // finger; a superseded seek must never overwrite the preview.
                val liveTarget = scrubTarget.value
                if (liveTarget == null || abs(capturedTarget - liveTarget) > SCRUB_TARGET_MATCH_TOLERANCE_S) {
                    return@collect
                }
                // Defer instead of dropping: the latest settled target must get a frame even
                // when several requests arrive inside the throttle window.
                val wait = SCRUB_FRAME_MIN_CAPTURE_INTERVAL_MS - (System.currentTimeMillis() - lastCaptureAt)
                if (wait > 0) {
                    delay(wait)
                }
                lastCaptureAt = System.currentTimeMillis()
                currentOnCaptureFrame { bitmap ->
                    // Ignore null/transient failures: the last good frame stays visible.
                    if (bitmap != null && scrubTarget.value != null) {
                        previewBitmap.value = bitmap
                    }
                }
            }
        } finally {
            previewBitmap.value = null
        }
    }

    // Auto hide the controls after a few seconds of uninterrupted playback.
    // The playback state is read from the flow directly (not from a snapshot
    // state in composition) so that playback updates do not recompose the
    // overlay just to keep this timer up to date. No polling is involved.
    LaunchedEffect(controlsVisible, scrubbing, menuExpanded) {
        if (!controlsVisible || scrubbing || menuExpanded) {
            return@LaunchedEffect
        }
        if (SafariPlayerBridge.state.value.paused) {
            return@LaunchedEffect
        }
        val interrupted =
            withTimeoutOrNull(AUTO_HIDE_DELAY_MS) {
                SafariPlayerBridge.state.first { state -> state.paused || !state.active }
            } != null
        if (!interrupted) {
            controlsVisible = false
        }
    }

    // Fade out the seek / orientation feedback pills.
    LaunchedEffect(feedbackToken) {
        if (feedbackToken > 0) {
            delay(SEEK_FEEDBACK_DURATION_MS)
            feedbackToken = 0
        }
    }
    LaunchedEffect(orientationFeedbackToken) {
        if (orientationFeedbackToken > 0) {
            delay(ORIENTATION_FEEDBACK_DURATION_MS)
            orientationFeedback = null
        }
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
                .pointerInput(Unit) {
                    val containerWidth = size.width.toFloat().coerceAtLeast(1f)
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        var mode = MODE_NONE
                        var totalDrag = Offset.Zero
                        var pinchStartDistance = 0f
                        var zoomAtPinchStart = 1f
                        var maxZoom = 1f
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
                            // Read the current playback state without subscribing
                            // the composition to it.
                            val currentState = SafariPlayerBridge.state.value
                            maxZoom =
                                fillScale(
                                    currentState.videoWidth,
                                    currentState.videoHeight,
                                    viewportWidth,
                                    viewportHeight,
                                )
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
                                    val duration = currentState.duration.coerceAtLeast(0.0)
                                    val base = scrubTarget.value ?: currentState.currentTime
                                    val target =
                                        (base + (delta.x / containerWidth) * duration)
                                            .coerceIn(0.0, duration)
                                    scrubTarget.value = target
                                    scrubbing = true
                                    val now = System.currentTimeMillis()
                                    if (now - lastScrubSend >= SCRUB_COMMAND_INTERVAL_MS) {
                                        lastScrubSend = now
                                        SafariPlayerBridge.scrubTo(target)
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
                                    SafariPlayerBridge.endScrub()
                                    scrubTarget.value = null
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
                                    scrubTarget.value?.let { target ->
                                        SafariPlayerBridge.scrubTo(target)
                                    }
                                    SafariPlayerBridge.endScrub()
                                    scrubTarget.value = null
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
            visible = controlsVisible && !scrubbing,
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
                    GlassIconButton(
                        onClick = onClose,
                        buttonDescription = "Exit fullscreen",
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
                GlassPill {
                    val configuration = LocalConfiguration.current
                    GlassIconButton(
                        onClick = {
                            val targetLabel =
                                if (configuration.orientation == Configuration.ORIENTATION_LANDSCAPE) {
                                    "Portrait"
                                } else {
                                    "Landscape"
                                }
                            val locked = onToggleOrientation()
                            orientationFeedback =
                                if (locked) {
                                    "$targetLabel locked"
                                } else {
                                    "Rotation lock unavailable"
                                }
                            orientationFeedbackToken += 1
                            controlsVisible = true
                        },
                        buttonDescription = "Lock screen orientation",
                    ) {
                        RotateIcon()
                    }
                    Spacer(modifier = Modifier.width(6.dp))
                    MuteButton()
                }
            }
        }

        AnimatedVisibility(
            visible = controlsVisible && !scrubbing,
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
                    buttonDescription = "Rewind 10 seconds",
                ) {
                    Text(
                        text = "-${SEEK_STEP_SECONDS.toInt()}",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                PlayPauseButton()
                GlassIconButton(
                    onClick = { SafariPlayerBridge.seekBy(SEEK_STEP_SECONDS) },
                    buttonSize = 58.dp,
                    backgroundColor = GlassBackground,
                    buttonDescription = "Fast forward 10 seconds",
                ) {
                    Text(
                        text = "+${SEEK_STEP_SECONDS.toInt()}",
                        color = Color.White,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = controlsVisible,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            BottomControls(
                scrubTarget = scrubTarget,
                scrubbing = scrubbing,
                onScrubStart = {
                    scrubbing = true
                    scrubTarget.value = SafariPlayerBridge.state.value.currentTime
                },
                onScrub = { fraction ->
                    val duration = SafariPlayerBridge.state.value.duration.coerceAtLeast(0.0)
                    val target = fraction.toDouble() * duration
                    scrubTarget.value = target
                    // Keep sending throttled seeks while the bar is dragged so the page
                    // settles on the target and the preview captures its frame.
                    val now = System.currentTimeMillis()
                    if (now - bottomScrubLastSeekAt >= SCRUB_COMMAND_INTERVAL_MS) {
                        bottomScrubLastSeekAt = now
                        SafariPlayerBridge.scrubTo(target)
                    }
                },
                onScrubEnd = {
                    scrubTarget.value?.let { target -> SafariPlayerBridge.scrubTo(target) }
                    SafariPlayerBridge.endScrub()
                    scrubTarget.value = null
                    scrubbing = false
                },
                onOpenMenu = { menuExpanded = true },
            )
        }

        ScrubPreview(scrubTarget = scrubTarget, previewFrame = previewBitmap)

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
                        text = "${if (feedbackDelta < 0) "-" else "+"}${SEEK_STEP_SECONDS.toInt()}s",
                        color = Color.White,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                    )
                }
            }
        }

        orientationFeedback?.let { feedback ->
            Box(modifier = Modifier.align(Alignment.Center)) {
                GlassPill {
                    Text(
                        text = feedback,
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 10.dp),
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
            PlaybackSpeedMenu(
                onRateSelected = { menuExpanded = false },
            )
        }
    }
}

/** Play/pause button which only recomposes when the paused state changes. */
@Composable
private fun PlayPauseButton() {
    val pausedFlow = remember {
        SafariPlayerBridge.state.map { it.paused }.distinctUntilChanged()
    }
    val paused by pausedFlow.collectAsState(initial = SafariPlayerBridge.state.value.paused)
    GlassIconButton(
        onClick = { SafariPlayerBridge.togglePlay() },
        buttonSize = 72.dp,
        backgroundColor = GlassBackground,
        buttonDescription = if (paused) "Play" else "Pause",
    ) {
        if (paused) {
            Icon(
                imageVector = Icons.Filled.PlayArrow,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(38.dp),
            )
        } else {
            PauseIcon()
        }
    }
}

/** Mute toggle which only recomposes when the muted state changes. */
@Composable
private fun MuteButton() {
    val mutedFlow = remember {
        SafariPlayerBridge.state.map { it.muted }.distinctUntilChanged()
    }
    val muted by mutedFlow.collectAsState(initial = SafariPlayerBridge.state.value.muted)
    GlassIconButton(
        onClick = { SafariPlayerBridge.toggleMute() },
        buttonDescription = if (muted) "Unmute" else "Mute",
    ) {
        SpeakerIcon(muted = muted)
    }
}

/**
 * Bottom glass bar with elapsed time, scrubber, remaining time and the
 * playback speed menu button.
 *
 * Playback time is only read inside [derivedStateOf] calculations (text) or
 * during the draw phase (scrubber), so state updates do not recompose the whole
 * overlay at the content script update rate.
 */
@Composable
private fun BottomControls(
    scrubTarget: State<Double?>,
    scrubbing: Boolean,
    onScrubStart: () -> Unit,
    onScrub: (Float) -> Unit,
    onScrubEnd: () -> Unit,
    onOpenMenu: () -> Unit,
) {
    val state by SafariPlayerBridge.state.collectAsState()
    val elapsed by remember {
        derivedStateOf { formatClock(scrubTarget.value ?: state.currentTime) }
    }
    val remaining by remember {
        derivedStateOf {
            val effective = scrubTarget.value ?: state.currentTime
            "-" + formatClock(state.duration - effective)
        }
    }
    GlassPill(
        modifier =
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 20.dp),
    ) {
        Text(
            text = elapsed,
            color = Color.White,
            fontSize = 13.sp,
        )
        Spacer(modifier = Modifier.width(10.dp))
        GlassScrubber(
            progressProvider = {
                val effective = scrubTarget.value ?: state.currentTime
                val duration = state.duration
                if (duration > 0.0) {
                    (effective / duration).toFloat().coerceIn(0f, 1f)
                } else {
                    0f
                }
            },
            onScrubStart = onScrubStart,
            onScrub = onScrub,
            onScrubEnd = onScrubEnd,
            isScrubbing = scrubbing,
            modifier = Modifier.weight(1f),
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = remaining,
            color = Color.White.copy(alpha = 0.8f),
            fontSize = 13.sp,
        )
        Spacer(modifier = Modifier.width(4.dp))
        GlassIconButton(
            onClick = onOpenMenu,
            buttonSize = 44.dp,
            backgroundColor = Color.White.copy(alpha = 0.10f),
            buttonDescription = "Playback settings",
        ) {
            Icon(
                imageVector = Icons.Filled.MoreVert,
                contentDescription = null,
                tint = Color.White,
                modifier = Modifier.size(18.dp),
            )
        }
    }
}

/**
 * Seek preview shown while scrubbing: the live video frame when one has been captured,
 * otherwise a compact time badge. The frame is read from the passed [State] inside this leaf
 * so only this composable recomposes when a new preview lands.
 */
@Composable
private fun BoxScope.ScrubPreview(scrubTarget: State<Double?>, previewFrame: State<Bitmap?>) {
    val previewText by remember {
        derivedStateOf { scrubTarget.value?.let { target -> formatClock(target) } }
    }
    val previewTextValue = previewText ?: return
    val previewBitmap = previewFrame.value
    Box(modifier = Modifier.align(Alignment.Center)) {
        if (previewBitmap != null) {
            Box(
                modifier =
                    Modifier
                        .width(208.dp)
                        .aspectRatio(16f / 9f)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black)
                        .border(1.dp, GlassBorder, RoundedCornerShape(12.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = previewBitmap.asImageBitmap(),
                    contentDescription = "Seek preview",
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
                Text(
                    text = previewTextValue,
                    color = Color.White,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier =
                        Modifier
                            .align(Alignment.BottomEnd)
                            .padding(6.dp)
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color.Black.copy(alpha = 0.6f))
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                )
            }
        } else {
            // Compact time badge until the first frame capture lands (replaces the old
            // large time pill).
            GlassPill {
                Text(
                    text = previewTextValue,
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 2.dp),
                )
            }
        }
    }
}

/** Playback speed popup menu which only recomposes while it is open. */
@Composable
private fun BoxScope.PlaybackSpeedMenu(onRateSelected: (Float) -> Unit = {}) {
    val playbackRateFlow = remember {
        SafariPlayerBridge.state.map { it.playbackRate }.distinctUntilChanged()
    }
    val playbackRate by playbackRateFlow.collectAsState(
        initial = SafariPlayerBridge.state.value.playbackRate,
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
            val selected = abs(playbackRate - rate) < 0.01f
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
                            onRateSelected(rate)
                        }
                        .padding(horizontal = 24.dp, vertical = 12.dp),
            )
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
    buttonDescription: String? = null,
    content: @Composable () -> Unit,
) {
    Box(
        modifier =
            modifier
                .size(buttonSize)
                .clip(CircleShape)
                .background(backgroundColor)
                .border(1.dp, GlassBorder, CircleShape)
                .clickable(onClick = onClick)
                .semantics {
                    role = Role.Button
                    if (buttonDescription != null) {
                        this.contentDescription = buttonDescription
                    }
                },
        contentAlignment = Alignment.Center,
    ) {
        content()
    }
}

/**
 * Glass scrubber. The progress is provided as a lambda and evaluated during
 * the draw phase, so content script playback updates trigger a redraw but not
 * a recomposition of this composable.
 */
@Composable
private fun GlassScrubber(
    progressProvider: () -> Float,
    onScrubStart: () -> Unit,
    onScrub: (Float) -> Unit,
    onScrubEnd: () -> Unit,
    isScrubbing: Boolean,
    modifier: Modifier = Modifier,
) {
    var trackWidth by remember { mutableStateOf(1) }
    Box(
        modifier =
            modifier
                .fillMaxWidth()
                .height(44.dp)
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
            val progress = progressProvider().coerceIn(0f, 1f)
            drawRoundRect(
                color = Color.White.copy(alpha = 0.24f),
                topLeft = Offset(0f, centerY - radius),
                size = Size(size.width, trackHeight),
                cornerRadius = CornerRadius(radius),
            )
            val filled = size.width * progress
            drawRoundRect(
                color = Color.White,
                topLeft = Offset(0f, centerY - radius),
                size = Size(filled, trackHeight),
                cornerRadius = CornerRadius(radius),
            )
            drawCircle(
                color = Color.White,
                radius = if (isScrubbing) 9.dp.toPx() else 7.dp.toPx(),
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
private fun RotateIcon() {
    Canvas(modifier = Modifier.size(22.dp)) {
        val width = size.width
        val height = size.height
        // Rotated phone outline.
        drawRoundRect(
            color = Color.White,
            topLeft = Offset(width * 0.3f, height * 0.16f),
            size = Size(width * 0.4f, height * 0.68f),
            cornerRadius = CornerRadius(width * 0.1f),
            style = Stroke(width = width * 0.08f),
        )
        // Rotation arrow.
        drawArc(
            color = Color.White,
            startAngle = -80f,
            sweepAngle = 220f,
            useCenter = false,
            topLeft = Offset(width * 0.08f, height * 0.08f),
            size = Size(width * 0.84f, height * 0.84f),
            style = Stroke(width = width * 0.07f),
        )
        val arrow = Path().apply {
            moveTo(width * 0.78f, height * 0.3f)
            lineTo(width * 0.98f, height * 0.34f)
            lineTo(width * 0.82f, height * 0.48f)
            close()
        }
        drawPath(path = arrow, color = Color.White)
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
private const val ORIENTATION_FEEDBACK_DURATION_MS = 1_200L
private const val SCRUB_COMMAND_INTERVAL_MS = 80L
private const val SCRUB_FRAME_MIN_CAPTURE_INTERVAL_MS = 200L
private const val SCRUB_TARGET_MATCH_TOLERANCE_S = 0.4
private const val SEEK_STEP_SECONDS = 10.0
private const val DISMISS_THRESHOLD = 180f

private const val MODE_NONE = 0
private const val MODE_SCRUB = 1
private const val MODE_DISMISS = 2
private const val MODE_PINCH = 3
