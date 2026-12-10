/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.components.player

import android.view.TextureView
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.mozilla.fenix.R
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private const val MAX_ZOOM = 4.0f
private const val MIN_ZOOM = 1.0f
private const val ZOOM_ACTIVE_THRESHOLD = 1.04f
private const val DOUBLE_TAP_WINDOW_MS = 270L
private const val LONG_PRESS_DELAY_MS = 450L
private const val DRAG_SLOP_PX = 18f
private const val LEFT_ZONE_RATIO = 0.36f
private const val RIGHT_ZONE_RATIO = 0.64f
private const val FULL_SWIPE_SEEK_MS = 90_000f
private const val SEEK_STEP_MS = 10_000L
private const val MILLIS_PER_SECOND = 1000L
private const val SECONDS_PER_MINUTE = 60L
private const val MINUTES_PER_HOUR = 60L

private val AccentIndigo = Color(0xFF7F9DFF)
private val ControlChipBg = Color(0x99151722)
private val ControlChipBorder = Color(0x33FFFFFF)

/**
 * Immutable UI snapshot rendered by [NovaVideoPlayerScreen].
 */
data class PlayerUiState(
    val title: String,
    val isExtracting: Boolean,
    val isPlaying: Boolean,
    val isBuffering: Boolean,
    val isLive: Boolean,
    val isMuted: Boolean,
    val isLocked: Boolean,
    val controlsVisible: Boolean,
    val currentPosMs: Long,
    val bufferedPosMs: Long,
    val durationMs: Long,
    val videoWidth: Int,
    val videoHeight: Int,
    val aspectMode: PlayerAspectMode,
    val currentSpeed: Float,
    val currentQualityLabel: String,
    val selectedQualityId: String?,
    val adaptiveAutoSelected: Boolean,
    val hasAdaptiveTracks: Boolean,
    val qualities: List<PlayerQualityOption>,
    val audioTracks: List<PlayerTrackChoice>,
    val subtitleTracks: List<PlayerTrackChoice>,
    val cueLines: List<String>,
    val brightness: Float,
    val volume: Float,
    val osdText: String?,
    val osdType: PlayerOsdType?,
    val osdProgress: Float?,
    val errorMessage: String?,
    val downloadStatus: PlayerDownloadStatus?,
)

/**
 * Icon category shown in the temporary on-screen gesture indicator.
 */
enum class PlayerOsdType {
    BRIGHTNESS,
    VOLUME,
    SEEK,
    SPEED,
    INFO,
}

/**
 * Full-fledged video player UI with pinch-to-zoom, swipe brightness/volume/seek,
 * quality/speed/subtitle/download sheets, orientation rotate, and top close button.
 */
@Composable
fun NovaVideoPlayerScreen(
    state: PlayerUiState,
    onAttachTextureView: (TextureView) -> Unit,
    onToggleControls: () -> Unit,
    onPlayPause: () -> Unit,
    onSeekBy: (Long) -> Unit,
    onSeekTo: (Long) -> Unit,
    onToggleMute: () -> Unit,
    onToggleLock: () -> Unit,
    onCycleAspect: () -> Unit,
    onToggleRotate: () -> Unit,
    onEnterPip: () -> Unit,
    onAdjustBrightness: (Float) -> Unit,
    onAdjustVolume: (Float) -> Unit,
    onTempSpeedBoost: (Boolean) -> Unit,
    onSelectAutoQuality: () -> Unit,
    onSelectQuality: (PlayerQualityOption) -> Unit,
    onSelectSpeed: (Float) -> Unit,
    onSelectAudioTrack: (PlayerTrackChoice) -> Unit,
    onSelectSubtitleTrack: (PlayerTrackChoice?) -> Unit,
    onStartDownload: (PlayerQualityOption?, Boolean) -> Unit,
    onCancelDownload: () -> Unit,
    onRetry: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var activeSheet by remember { mutableStateOf(PlayerSheetKind.NONE) }
    var zoom by remember { mutableFloatStateOf(1f) }
    var pan by remember { mutableStateOf(Offset.Zero) }
    var scrubbingPosMs by remember { mutableLongStateOf(-1L) }
    var dragSeekTargetMs by remember { mutableLongStateOf(-1L) }
    var doubleTapText by remember { mutableStateOf<String?>(null) }

    Box(modifier = modifier.fillMaxSize().background(Color.Black)) {
        VideoViewport(
            videoWidth = state.videoWidth,
            videoHeight = state.videoHeight,
            aspectMode = state.aspectMode,
            zoom = zoom,
            pan = pan,
            onAttachTextureView = onAttachTextureView,
        )

        PlayerGestureLayer(
            isLocked = state.isLocked,
            isLive = state.isLive,
            durationMs = state.durationMs,
            currentPosMs = state.currentPosMs,
            zoom = zoom,
            pan = pan,
            initialBrightness = state.brightness,
            initialVolume = state.volume,
            onZoomPanChange = { nextZoom, nextPan ->
                zoom = nextZoom
                pan = nextPan
            },
            onSingleTap = onToggleControls,
            onDoubleTapZone = { zone ->
                when (zone) {
                    -1 -> {
                        onSeekBy(-SEEK_STEP_MS)
                        doubleTapText = "-10s"
                    }
                    1 -> {
                        onSeekBy(SEEK_STEP_MS)
                        doubleTapText = "+10s"
                    }
                    else -> onPlayPause()
                }
            },
            onTempSpeedBoost = onTempSpeedBoost,
            onDragBrightness = onAdjustBrightness,
            onDragVolume = onAdjustVolume,
            onDragSeekPreview = { targetMs -> dragSeekTargetMs = targetMs },
            onDragSeekCommit = { targetMs ->
                dragSeekTargetMs = -1L
                onSeekTo(targetMs)
            },
        )

        PlayerOverlaysHost(
            state = state,
            zoom = zoom,
            doubleTapText = doubleTapText,
            dragSeekTargetMs = dragSeekTargetMs,
            scrubbingPosMs = scrubbingPosMs,
            activeSheet = activeSheet,
            onClearDoubleTap = { doubleTapText = null },
            onScrubChange = { scrubbingPosMs = it },
            onScrubFinish = { target ->
                scrubbingPosMs = -1L
                onSeekTo(target)
            },
            onResetZoom = {
                zoom = 1f
                pan = Offset.Zero
            },
            onPlayPause = onPlayPause,
            onSeekBy = onSeekBy,
            onToggleMute = onToggleMute,
            onToggleLock = onToggleLock,
            onCycleAspect = onCycleAspect,
            onToggleRotate = onToggleRotate,
            onEnterPip = onEnterPip,
            onOpenSheet = { activeSheet = it },
            onDismissSheet = { activeSheet = PlayerSheetKind.NONE },
            onSelectAutoQuality = onSelectAutoQuality,
            onSelectQuality = onSelectQuality,
            onSelectSpeed = onSelectSpeed,
            onSelectAudioTrack = onSelectAudioTrack,
            onSelectSubtitleTrack = onSelectSubtitleTrack,
            onStartDownload = onStartDownload,
            onCancelDownload = onCancelDownload,
            onRetry = onRetry,
            onClose = onClose,
        )
    }
}

@Composable
private fun PlayerOverlaysHost(
    state: PlayerUiState,
    zoom: Float,
    doubleTapText: String?,
    dragSeekTargetMs: Long,
    scrubbingPosMs: Long,
    activeSheet: PlayerSheetKind,
    onClearDoubleTap: () -> Unit,
    onScrubChange: (Long) -> Unit,
    onScrubFinish: (Long) -> Unit,
    onResetZoom: () -> Unit,
    onPlayPause: () -> Unit,
    onSeekBy: (Long) -> Unit,
    onToggleMute: () -> Unit,
    onToggleLock: () -> Unit,
    onCycleAspect: () -> Unit,
    onToggleRotate: () -> Unit,
    onEnterPip: () -> Unit,
    onOpenSheet: (PlayerSheetKind) -> Unit,
    onDismissSheet: () -> Unit,
    onSelectAutoQuality: () -> Unit,
    onSelectQuality: (PlayerQualityOption) -> Unit,
    onSelectSpeed: (Float) -> Unit,
    onSelectAudioTrack: (PlayerTrackChoice) -> Unit,
    onSelectSubtitleTrack: (PlayerTrackChoice?) -> Unit,
    onStartDownload: (PlayerQualityOption?, Boolean) -> Unit,
    onCancelDownload: () -> Unit,
    onRetry: () -> Unit,
    onClose: () -> Unit,
) {
    Box(modifier = Modifier.fillMaxSize()) {
        SubtitleOverlay(
            cues = state.cueLines,
            controlsVisible = state.controlsVisible && !state.isLocked,
            modifier = Modifier.align(Alignment.BottomCenter),
        )

        CenterFeedbackOverlay(
            state = state,
            zoom = zoom,
            doubleTapText = doubleTapText,
            dragSeekTargetMs = dragSeekTargetMs,
            onClearDoubleTap = onClearDoubleTap,
            onRetry = onRetry,
            onOpenDownload = { onOpenSheet(PlayerSheetKind.DOWNLOAD) },
            onClose = onClose,
        )

        AnimatedVisibility(
            visible = state.controlsVisible && !state.isLocked && !state.isExtracting && state.errorMessage == null,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            PlayerControlsOverlay(
                state = state,
                zoom = zoom,
                scrubbingPosMs = scrubbingPosMs,
                onScrubChange = onScrubChange,
                onScrubFinish = onScrubFinish,
                onResetZoom = onResetZoom,
                onPlayPause = onPlayPause,
                onSeekBy = onSeekBy,
                onToggleMute = onToggleMute,
                onToggleLock = onToggleLock,
                onCycleAspect = onCycleAspect,
                onToggleRotate = onToggleRotate,
                onEnterPip = onEnterPip,
                onOpenSheet = onOpenSheet,
                onClose = onClose,
            )
        }

        if (state.isLocked && state.controlsVisible) {
            LockedUnlockPill(
                onUnlock = onToggleLock,
                modifier = Modifier.align(Alignment.CenterStart).padding(start = 20.dp),
            )
        }

        if (state.isExtracting || state.errorMessage != null) {
            TopCloseFloatingButton(
                onClose = onClose,
                modifier = Modifier.align(Alignment.TopStart).statusBarsPadding().padding(12.dp),
            )
        }

        NovaPlayerSheetHost(
            sheetKind = activeSheet,
            qualities = state.qualities,
            selectedQualityId = state.selectedQualityId,
            adaptiveAutoSelected = state.adaptiveAutoSelected,
            hasAdaptiveTracks = state.hasAdaptiveTracks,
            currentSpeed = state.currentSpeed,
            audioTracks = state.audioTracks,
            subtitleTracks = state.subtitleTracks,
            downloadStatus = state.downloadStatus,
            onSelectAutoQuality = onSelectAutoQuality,
            onSelectQuality = onSelectQuality,
            onSelectSpeed = onSelectSpeed,
            onSelectAudioTrack = onSelectAudioTrack,
            onSelectSubtitleTrack = onSelectSubtitleTrack,
            onStartDownload = onStartDownload,
            onCancelDownload = onCancelDownload,
            onDismiss = onDismissSheet,
        )
    }
}

@Composable
private fun VideoViewport(
    videoWidth: Int,
    videoHeight: Int,
    aspectMode: PlayerAspectMode,
    zoom: Float,
    pan: Offset,
    onAttachTextureView: (TextureView) -> Unit,
) {
    BoxWithConstraints(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        val density = LocalDensity.current
        val boxW = with(density) { maxWidth.toPx() }.coerceAtLeast(1f)
        val boxH = with(density) { maxHeight.toPx() }.coerceAtLeast(1f)
        val targetRatio = computeTargetAspect(videoWidth, videoHeight, aspectMode, boxW / boxH)
        val (viewW, viewH) = computeSurfaceSize(boxW, boxH, targetRatio, aspectMode)
        val wDp = with(density) { viewW.toDp() }
        val hDp = with(density) { viewH.toDp() }

        Box(
            modifier = Modifier
                .size(wDp, hDp)
                .graphicsLayer(
                    scaleX = zoom,
                    scaleY = zoom,
                    translationX = pan.x,
                    translationY = pan.y,
                ),
        ) {
            AndroidView(
                factory = { ctx ->
                    val frame = FrameLayout(ctx)
                    val tv = TextureView(ctx).apply {
                        layoutParams = FrameLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        )
                    }
                    frame.addView(tv)
                    onAttachTextureView(tv)
                    frame
                },
                modifier = Modifier.fillMaxSize(),
            )
        }
    }
}

private fun computeTargetAspect(
    videoW: Int,
    videoH: Int,
    mode: PlayerAspectMode,
    containerRatio: Float,
): Float {
    val natural = if (videoW > 0 && videoH > 0) videoW.toFloat() / videoH.toFloat() else containerRatio
    return when (mode) {
        PlayerAspectMode.FIT, PlayerAspectMode.FILL -> natural
        PlayerAspectMode.STRETCH -> containerRatio
        PlayerAspectMode.RATIO_16_9 -> 16f / 9f
        PlayerAspectMode.RATIO_4_3 -> 4f / 3f
    }
}

private fun computeSurfaceSize(
    boxW: Float,
    boxH: Float,
    targetRatio: Float,
    mode: PlayerAspectMode,
): Pair<Float, Float> {
    if (mode == PlayerAspectMode.STRETCH) return boxW to boxH
    val containerRatio = boxW / boxH
    val fill = mode == PlayerAspectMode.FILL
    val useWidth = if (fill) targetRatio < containerRatio else targetRatio > containerRatio
    return if (useWidth) {
        boxW to (boxW / targetRatio)
    } else {
        (boxH * targetRatio) to boxH
    }
}

private class GestureSession(
    val startX: Float,
    val startY: Float,
    var zoom: Float,
    var pan: Offset,
    var brightness: Float,
    var volume: Float,
    var previewPos: Long,
    var dragMode: Int = 0,
    var moved: Boolean = false,
    var boosted: Boolean = false,
)

@Composable
private fun PlayerGestureLayer(
    isLocked: Boolean,
    isLive: Boolean,
    durationMs: Long,
    currentPosMs: Long,
    zoom: Float,
    pan: Offset,
    initialBrightness: Float,
    initialVolume: Float,
    onZoomPanChange: (Float, Offset) -> Unit,
    onSingleTap: () -> Unit,
    onDoubleTapZone: (Int) -> Unit,
    onTempSpeedBoost: (Boolean) -> Unit,
    onDragBrightness: (Float) -> Unit,
    onDragVolume: (Float) -> Unit,
    onDragSeekPreview: (Long) -> Unit,
    onDragSeekCommit: (Long) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var boxSize by remember { mutableStateOf(IntSize(1, 1)) }
    var lastTapAt by remember { mutableLongStateOf(0L) }
    var lastTapX by remember { mutableFloatStateOf(0f) }
    var pendingSingleTap by remember { mutableStateOf<Job?>(null) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .onSizeChanged { boxSize = it }
            .pointerInput(isLocked, isLive, durationMs) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val gs = GestureSession(
                        startX = down.position.x,
                        startY = down.position.y,
                        zoom = zoom,
                        pan = pan,
                        brightness = initialBrightness,
                        volume = initialVolume,
                        previewPos = currentPosMs,
                    )
                    val longPressJob = if (!isLocked) {
                        scope.launch {
                            delay(LONG_PRESS_DELAY_MS)
                            if (!gs.moved) {
                                gs.boosted = true
                                onTempSpeedBoost(true)
                            }
                        }
                    } else {
                        null
                    }
                    trackPointerSequence(
                        gs = gs,
                        isLocked = isLocked,
                        isLive = isLive,
                        durationMs = durationMs,
                        currentPosMs = currentPosMs,
                        boxSize = boxSize,
                        longPressJob = longPressJob,
                        onZoomPanChange = onZoomPanChange,
                        onDragBrightness = onDragBrightness,
                        onDragVolume = onDragVolume,
                        onDragSeekPreview = onDragSeekPreview,
                    )
                    longPressJob?.cancel()
                    if (gs.boosted) {
                        onTempSpeedBoost(false)
                    } else if (gs.dragMode == 2) {
                        onDragSeekCommit(gs.previewPos)
                    } else if (!gs.moved) {
                        val tapState = handleGestureTap(
                            isLocked = isLocked,
                            startX = gs.startX,
                            boxWidth = boxSize.width,
                            lastTapAt = lastTapAt,
                            lastTapX = lastTapX,
                            pendingSingleTap = pendingSingleTap,
                            scope = scope,
                            onSingleTap = onSingleTap,
                            onDoubleTapZone = onDoubleTapZone,
                        )
                        lastTapAt = tapState.first
                        lastTapX = tapState.second
                        pendingSingleTap = tapState.third
                    }
                }
            },
    )
}

private suspend fun androidx.compose.ui.input.pointer.AwaitPointerEventScope.trackPointerSequence(
    gs: GestureSession,
    isLocked: Boolean,
    isLive: Boolean,
    durationMs: Long,
    currentPosMs: Long,
    boxSize: IntSize,
    longPressJob: Job?,
    onZoomPanChange: (Float, Offset) -> Unit,
    onDragBrightness: (Float) -> Unit,
    onDragVolume: (Float) -> Unit,
    onDragSeekPreview: (Long) -> Unit,
) {
    while (true) {
        val event = awaitPointerEvent(PointerEventPass.Main)
        val pressed = event.changes.filter { it.pressed }
        if (pressed.isEmpty()) break
        if (!isLocked && pressed.size >= 2) {
            gs.moved = true
            longPressJob?.cancel()
            gs.dragMode = 1
            gs.zoom = (gs.zoom * event.calculateZoom()).coerceIn(MIN_ZOOM, MAX_ZOOM)
            gs.pan = if (gs.zoom <= ZOOM_ACTIVE_THRESHOLD) {
                Offset.Zero
            } else {
                clampPan(gs.pan + event.calculatePan(), gs.zoom, boxSize)
            }
            onZoomPanChange(gs.zoom, gs.pan)
            event.changes.forEach { it.consume() }
            continue
        }
        val change = pressed.first()
        val dx = change.position.x - gs.startX
        val dy = change.position.y - gs.startY
        if (!gs.moved && (abs(dx) > DRAG_SLOP_PX || abs(dy) > DRAG_SLOP_PX)) {
            gs.moved = true
            longPressJob?.cancel()
            if (!isLocked) {
                gs.dragMode = pickSingleDragMode(
                    zoom = gs.zoom,
                    dx = dx,
                    dy = dy,
                    startX = gs.startX,
                    width = boxSize.width.toFloat(),
                    canSeek = !isLive && durationMs > 0L,
                )
            }
        }
        if (!isLocked && gs.moved && !gs.boosted) {
            applySingleDragStep(
                gs = gs,
                dx = dx,
                step = change.position - change.previousPosition,
                durationMs = durationMs,
                currentPosMs = currentPosMs,
                boxSize = boxSize,
                onZoomPanChange = onZoomPanChange,
                onDragBrightness = onDragBrightness,
                onDragVolume = onDragVolume,
                onDragSeekPreview = onDragSeekPreview,
            )
            change.consume()
        }
    }
}

private fun applySingleDragStep(
    gs: GestureSession,
    dx: Float,
    step: Offset,
    durationMs: Long,
    currentPosMs: Long,
    boxSize: IntSize,
    onZoomPanChange: (Float, Offset) -> Unit,
    onDragBrightness: (Float) -> Unit,
    onDragVolume: (Float) -> Unit,
    onDragSeekPreview: (Long) -> Unit,
) {
    when (gs.dragMode) {
        1 -> {
            gs.pan = clampPan(gs.pan + step, gs.zoom, boxSize)
            onZoomPanChange(gs.zoom, gs.pan)
        }
        2 -> {
            val frac = dx / boxSize.width.coerceAtLeast(1)
            val deltaMs = (frac * FULL_SWIPE_SEEK_MS).toLong()
            gs.previewPos = (currentPosMs + deltaMs).coerceIn(0L, durationMs)
            onDragSeekPreview(gs.previewPos)
        }
        3 -> {
            val delta = -step.y / boxSize.height.coerceAtLeast(1)
            gs.brightness = (gs.brightness + delta).coerceIn(0.01f, 1f)
            onDragBrightness(gs.brightness)
        }
        4 -> {
            val delta = -step.y / boxSize.height.coerceAtLeast(1)
            gs.volume = (gs.volume + delta).coerceIn(0f, 1f)
            onDragVolume(gs.volume)
        }
    }
}

private fun handleGestureTap(
    isLocked: Boolean,
    startX: Float,
    boxWidth: Int,
    lastTapAt: Long,
    lastTapX: Float,
    pendingSingleTap: Job?,
    scope: kotlinx.coroutines.CoroutineScope,
    onSingleTap: () -> Unit,
    onDoubleTapZone: (Int) -> Unit,
): Triple<Long, Float, Job?> {
    val now = System.currentTimeMillis()
    if (!isLocked && now - lastTapAt <= DOUBLE_TAP_WINDOW_MS && abs(startX - lastTapX) < boxWidth * 0.35f) {
        pendingSingleTap?.cancel()
        val ratio = startX / boxWidth.coerceAtLeast(1)
        val zone = when {
            ratio < LEFT_ZONE_RATIO -> -1
            ratio > RIGHT_ZONE_RATIO -> 1
            else -> 0
        }
        onDoubleTapZone(zone)
        return Triple(0L, startX, null)
    }
    pendingSingleTap?.cancel()
    val job = scope.launch {
        delay(DOUBLE_TAP_WINDOW_MS)
        onSingleTap()
    }
    return Triple(now, startX, job)
}

private fun pickSingleDragMode(
    zoom: Float,
    dx: Float,
    dy: Float,
    startX: Float,
    width: Float,
    canSeek: Boolean,
): Int {
    if (zoom > ZOOM_ACTIVE_THRESHOLD) return 1
    if (abs(dx) > abs(dy)) return if (canSeek) 2 else 0
    return if (startX < width / 2f) 3 else 4
}

private fun clampPan(pan: Offset, zoom: Float, size: IntSize): Offset {
    val maxX = ((zoom - 1f) * size.width) / 2f
    val maxY = ((zoom - 1f) * size.height) / 2f
    return Offset(
        x = pan.x.coerceIn(-maxX, maxX),
        y = pan.y.coerceIn(-maxY, maxY),
    )
}

@Composable
private fun SubtitleOverlay(
    cues: List<String>,
    controlsVisible: Boolean,
    modifier: Modifier = Modifier,
) {
    if (cues.isEmpty()) return
    val bottomPad = if (controlsVisible) 132.dp else 28.dp
    Column(
        modifier = modifier
            .padding(horizontal = 24.dp)
            .padding(bottom = bottomPad),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        cues.forEach { line ->
            Text(
                text = line,
                color = Color.White,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .padding(vertical = 2.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color(0xB8000000))
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun CenterFeedbackOverlay(
    state: PlayerUiState,
    zoom: Float,
    doubleTapText: String?,
    dragSeekTargetMs: Long,
    onClearDoubleTap: () -> Unit,
    onRetry: () -> Unit,
    onOpenDownload: () -> Unit,
    onClose: () -> Unit,
) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (state.isExtracting) {
            ExtractingCard(title = state.title)
        } else if (state.errorMessage != null) {
            ErrorCard(
                message = state.errorMessage,
                onRetry = onRetry,
                onDownload = onOpenDownload,
                onClose = onClose,
            )
        } else if (state.isBuffering && !state.controlsVisible) {
            CircularProgressIndicator(color = AccentIndigo, strokeWidth = 3.dp, modifier = Modifier.size(42.dp))
        }

        if (dragSeekTargetMs >= 0L) {
            OsdPill(
                iconRes = if (dragSeekTargetMs >= state.currentPosMs) {
                    R.drawable.nova_ic_player_forward_10
                } else {
                    R.drawable.nova_ic_player_rewind_10
                },
                text = formatTimeMs(dragSeekTargetMs),
                progress = null,
            )
        } else if (state.osdText != null) {
            val iconRes = when (state.osdType) {
                PlayerOsdType.BRIGHTNESS -> R.drawable.nova_ic_player_brightness
                PlayerOsdType.VOLUME -> R.drawable.nova_ic_player_volume_up
                PlayerOsdType.SPEED -> R.drawable.nova_ic_player_speed
                PlayerOsdType.SEEK -> R.drawable.nova_ic_player_forward_10
                else -> R.drawable.nova_ic_player_aspect
            }
            OsdPill(iconRes = iconRes, text = state.osdText, progress = state.osdProgress)
        } else if (doubleTapText != null) {
            androidx.compose.runtime.LaunchedEffect(doubleTapText) {
                delay(650L)
                onClearDoubleTap()
            }
            val iconRes = if (doubleTapText.startsWith("-")) {
                R.drawable.nova_ic_player_rewind_10
            } else {
                R.drawable.nova_ic_player_forward_10
            }
            OsdPill(iconRes = iconRes, text = doubleTapText, progress = null)
        } else if (zoom > ZOOM_ACTIVE_THRESHOLD && !state.controlsVisible) {
            Text(
                text = String.format(Locale.US, "%.1fx", zoom),
                color = Color.White,
                fontSize = 12.sp,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .statusBarsPadding()
                    .padding(16.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(ControlChipBg)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
            )
        }
    }
}

@Composable
private fun OsdPill(iconRes: Int, text: String, progress: Float?) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xCC12141E))
            .border(1.dp, ControlChipBorder, RoundedCornerShape(16.dp))
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(
            painter = painterResource(id = iconRes),
            contentDescription = null,
            tint = AccentIndigo,
            modifier = Modifier.size(20.dp),
        )
        Text(text = text, color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        if (progress != null) {
            Box(
                modifier = Modifier
                    .width(70.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Color(0x44FFFFFF)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(progress.coerceIn(0f, 1f))
                        .height(4.dp)
                        .background(AccentIndigo),
                )
            }
        }
    }
}

@Composable
private fun ExtractingCard(title: String) {
    Column(
        modifier = Modifier
            .padding(24.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xDD141620))
            .border(1.dp, ControlChipBorder, RoundedCornerShape(18.dp))
            .padding(horizontal = 24.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        CircularProgressIndicator(color = AccentIndigo, strokeWidth = 3.dp, modifier = Modifier.size(36.dp))
        Text(
            text = "Extracting video streams\u2026",
            color = Color.White,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
        )
        if (title.isNotBlank()) {
            Text(
                text = title,
                color = Color(0xFFA7AAB8),
                fontSize = 12.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun ErrorCard(
    message: String,
    onRetry: () -> Unit,
    onDownload: () -> Unit,
    onClose: () -> Unit,
) {
    Column(
        modifier = Modifier
            .padding(24.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(Color(0xE6141620))
            .border(1.dp, ControlChipBorder, RoundedCornerShape(18.dp))
            .padding(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(text = "Unable to play video", color = Color.White, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        Text(text = message, color = Color(0xFFD0D3DF), fontSize = 13.sp, textAlign = TextAlign.Center)
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(
                onClick = onRetry,
                colors = ButtonDefaults.buttonColors(containerColor = AccentIndigo, contentColor = Color.Black),
            ) {
                Icon(imageVector = Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Retry")
            }
            OutlinedButton(onClick = onDownload) {
                Text("Download", color = Color.White)
            }
            OutlinedButton(onClick = onClose) {
                Text("Close", color = Color(0xFFA7AAB8))
            }
        }
    }
}

@Composable
private fun TopCloseFloatingButton(onClose: () -> Unit, modifier: Modifier = Modifier) {
    IconButton(
        onClick = onClose,
        modifier = modifier
            .size(40.dp)
            .clip(CircleShape)
            .background(ControlChipBg)
            .border(1.dp, ControlChipBorder, CircleShape),
    ) {
        Icon(imageVector = Icons.Filled.Close, contentDescription = "Close player", tint = Color.White)
    }
}

@Composable
private fun LockedUnlockPill(onUnlock: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(24.dp))
            .background(ControlChipBg)
            .border(1.dp, ControlChipBorder, RoundedCornerShape(24.dp))
            .clickable { onUnlock() }
            .padding(horizontal = 14.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(
            painter = painterResource(id = R.drawable.nova_ic_player_unlock),
            contentDescription = "Unlock controls",
            tint = AccentIndigo,
            modifier = Modifier.size(18.dp),
        )
        Text(text = "Unlock", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun PlayerControlsOverlay(
    state: PlayerUiState,
    zoom: Float,
    scrubbingPosMs: Long,
    onScrubChange: (Long) -> Unit,
    onScrubFinish: (Long) -> Unit,
    onResetZoom: () -> Unit,
    onPlayPause: () -> Unit,
    onSeekBy: (Long) -> Unit,
    onToggleMute: () -> Unit,
    onToggleLock: () -> Unit,
    onCycleAspect: () -> Unit,
    onToggleRotate: () -> Unit,
    onEnterPip: () -> Unit,
    onOpenSheet: (PlayerSheetKind) -> Unit,
    onClose: () -> Unit,
) {
    Box(modifier = Modifier.fillMaxSize()) {
        TopPlayerBar(
            state = state,
            onOpenSheet = onOpenSheet,
            onEnterPip = onEnterPip,
            onClose = onClose,
            modifier = Modifier.align(Alignment.TopCenter),
        )

        CenterTransportBar(
            isPlaying = state.isPlaying,
            isBuffering = state.isBuffering,
            onPlayPause = onPlayPause,
            onSeekBy = onSeekBy,
            modifier = Modifier.align(Alignment.Center),
        )

        BottomPlayerBar(
            state = state,
            zoom = zoom,
            scrubbingPosMs = scrubbingPosMs,
            onScrubChange = onScrubChange,
            onScrubFinish = onScrubFinish,
            onResetZoom = onResetZoom,
            onToggleMute = onToggleMute,
            onToggleLock = onToggleLock,
            onCycleAspect = onCycleAspect,
            onToggleRotate = onToggleRotate,
            onOpenSheet = onOpenSheet,
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

@Composable
private fun TopPlayerBar(
    state: PlayerUiState,
    onOpenSheet: (PlayerSheetKind) -> Unit,
    onEnterPip: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color(0xCC000000), Color.Transparent)))
            .statusBarsPadding()
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        IconButton(
            onClick = onClose,
            modifier = Modifier
                .size(38.dp)
                .clip(CircleShape)
                .background(ControlChipBg)
                .border(1.dp, ControlChipBorder, CircleShape),
        ) {
            Icon(
                imageVector = Icons.Filled.Close,
                contentDescription = "Close player",
                tint = Color.White,
                modifier = Modifier.size(20.dp),
            )
        }

        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = state.title,
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = state.currentQualityLabel,
                color = AccentIndigo,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium,
            )
        }

        TopActionIconButton(
            iconRes = R.drawable.nova_ic_player_pip,
            contentDescription = "Picture in picture",
            onClick = onEnterPip,
        )

        val dlActive = state.downloadStatus?.state == "running" || state.downloadStatus?.state == "starting"
        Box {
            TopActionIconButton(
                iconRes = R.drawable.nova_ic_player_download,
                contentDescription = "Download video",
                tint = if (dlActive) AccentIndigo else Color.White,
                onClick = { onOpenSheet(PlayerSheetKind.DOWNLOAD) },
            )
            if (dlActive) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .align(Alignment.TopEnd)
                        .clip(CircleShape)
                        .background(AccentIndigo),
                )
            }
        }
    }
}

@Composable
private fun TopActionIconButton(
    iconRes: Int,
    contentDescription: String,
    tint: Color = Color.White,
    onClick: () -> Unit,
) {
    IconButton(
        onClick = onClick,
        modifier = Modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(ControlChipBg)
            .border(1.dp, ControlChipBorder, CircleShape),
    ) {
        Icon(
            painter = painterResource(id = iconRes),
            contentDescription = contentDescription,
            tint = tint,
            modifier = Modifier.size(19.dp),
        )
    }
}

@Composable
private fun CenterTransportBar(
    isPlaying: Boolean,
    isBuffering: Boolean,
    onPlayPause: () -> Unit,
    onSeekBy: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(28.dp),
    ) {
        IconButton(
            onClick = { onSeekBy(-SEEK_STEP_MS) },
            modifier = Modifier.size(48.dp).clip(CircleShape).background(Color(0x66000000)),
        ) {
            Icon(
                painter = painterResource(id = R.drawable.nova_ic_player_rewind_10),
                contentDescription = "Rewind 10 seconds",
                tint = Color.White,
                modifier = Modifier.size(28.dp),
            )
        }

        Box(
            modifier = Modifier
                .size(64.dp)
                .clip(CircleShape)
                .background(Color(0xAA161926))
                .border(1.dp, Color(0x44FFFFFF), CircleShape)
                .clickable { onPlayPause() },
            contentAlignment = Alignment.Center,
        ) {
            if (isBuffering) {
                CircularProgressIndicator(color = AccentIndigo, strokeWidth = 3.dp, modifier = Modifier.size(30.dp))
            } else if (isPlaying) {
                Icon(
                    painter = painterResource(id = R.drawable.nova_ic_player_pause),
                    contentDescription = "Pause",
                    tint = Color.White,
                    modifier = Modifier.size(34.dp),
                )
            } else {
                Icon(
                    imageVector = Icons.Filled.PlayArrow,
                    contentDescription = "Play",
                    tint = Color.White,
                    modifier = Modifier.size(38.dp),
                )
            }
        }

        IconButton(
            onClick = { onSeekBy(SEEK_STEP_MS) },
            modifier = Modifier.size(48.dp).clip(CircleShape).background(Color(0x66000000)),
        ) {
            Icon(
                painter = painterResource(id = R.drawable.nova_ic_player_forward_10),
                contentDescription = "Forward 10 seconds",
                tint = Color.White,
                modifier = Modifier.size(28.dp),
            )
        }
    }
}

@Composable
private fun BottomPlayerBar(
    state: PlayerUiState,
    zoom: Float,
    scrubbingPosMs: Long,
    onScrubChange: (Long) -> Unit,
    onScrubFinish: (Long) -> Unit,
    onResetZoom: () -> Unit,
    onToggleMute: () -> Unit,
    onToggleLock: () -> Unit,
    onCycleAspect: () -> Unit,
    onToggleRotate: () -> Unit,
    onOpenSheet: (PlayerSheetKind) -> Unit,
    modifier: Modifier = Modifier,
) {
    val activePos = if (scrubbingPosMs >= 0L) scrubbingPosMs else state.currentPosMs
    val duration = state.durationMs.coerceAtLeast(0L)
    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color(0xDD000000))))
            .navigationBarsPadding()
            .padding(horizontal = 14.dp, vertical = 10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (state.isLive) {
                Text(
                    text = "● LIVE",
                    color = Color(0xFFFF5C6C),
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
            } else {
                Text(
                    text = "${formatTimeMs(activePos)} / ${formatTimeMs(duration)}",
                    color = Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
            Spacer(modifier = Modifier.weight(1f))
            if (zoom > ZOOM_ACTIVE_THRESHOLD) {
                UtilityChip(
                    iconRes = R.drawable.nova_ic_player_zoom_reset,
                    label = String.format(Locale.US, "%.1fx Reset", zoom),
                    onClick = onResetZoom,
                )
            }
        }

        if (!state.isLive && duration > 0L) {
            val fraction = (activePos.toFloat() / duration.toFloat()).coerceIn(0f, 1f)
            Slider(
                value = fraction,
                onValueChange = { next -> onScrubChange((next * duration).toLong()) },
                onValueChangeFinished = {
                    val target = if (scrubbingPosMs >= 0L) scrubbingPosMs else activePos
                    onScrubFinish(target)
                },
                colors = SliderDefaults.colors(
                    thumbColor = AccentIndigo,
                    activeTrackColor = AccentIndigo,
                    inactiveTrackColor = Color(0x44FFFFFF),
                ),
                modifier = Modifier.fillMaxWidth().height(28.dp),
            )
        } else {
            Spacer(modifier = Modifier.height(6.dp))
        }

        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            UtilityChip(
                iconRes = R.drawable.nova_ic_player_quality,
                label = state.currentQualityLabel,
                onClick = { onOpenSheet(PlayerSheetKind.QUALITY) },
            )
            UtilityChip(
                iconRes = R.drawable.nova_ic_player_speed,
                label = "${state.currentSpeed}x",
                onClick = { onOpenSheet(PlayerSheetKind.SPEED) },
            )
            UtilityChip(
                iconRes = R.drawable.nova_ic_player_aspect,
                label = state.aspectMode.label,
                onClick = onCycleAspect,
            )
            UtilityChip(
                iconRes = R.drawable.nova_ic_player_rotate,
                label = "Rotate",
                onClick = onToggleRotate,
            )
            UtilityChip(
                iconRes = R.drawable.nova_ic_player_subtitles,
                label = "Tracks",
                onClick = { onOpenSheet(PlayerSheetKind.TRACKS) },
            )
            UtilityChip(
                iconRes = if (state.isMuted) {
                    R.drawable.nova_ic_player_volume_off
                } else {
                    R.drawable.nova_ic_player_volume_up
                },
                label = if (state.isMuted) "Muted" else "Audio",
                onClick = onToggleMute,
            )
            UtilityChip(
                iconRes = R.drawable.nova_ic_player_lock,
                label = "Lock",
                onClick = onToggleLock,
            )
        }
    }
}

@Composable
private fun UtilityChip(
    iconRes: Int,
    label: String,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .background(ControlChipBg)
            .border(1.dp, ControlChipBorder, RoundedCornerShape(10.dp))
            .clickable { onClick() }
            .padding(horizontal = 10.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(
            painter = painterResource(id = iconRes),
            contentDescription = label,
            tint = Color.White,
            modifier = Modifier.size(15.dp),
        )
        Text(text = label, color = Color.White, fontSize = 11.5.sp, fontWeight = FontWeight.Medium)
    }
}

private fun formatTimeMs(ms: Long): String {
    val totalSec = (ms.coerceAtLeast(0L) / MILLIS_PER_SECOND)
    val sec = totalSec % SECONDS_PER_MINUTE
    val min = (totalSec / SECONDS_PER_MINUTE) % MINUTES_PER_HOUR
    val hr = totalSec / (SECONDS_PER_MINUTE * MINUTES_PER_HOUR)
    return if (hr > 0L) {
        String.format(Locale.US, "%d:%02d:%02d", hr, min, sec)
    } else {
        String.format(Locale.US, "%02d:%02d", min, sec)
    }
}
