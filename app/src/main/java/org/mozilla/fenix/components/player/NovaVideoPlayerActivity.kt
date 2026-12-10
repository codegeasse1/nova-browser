/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.components.player

import android.app.PictureInPictureParams
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.media.AudioManager
import android.os.Bundle
import android.util.Rational
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.roundToInt

/**
 * Full-fledged built-in video player activity for Nova Browser.
 *
 * Hosts [NovaVideoPlayerScreen] backed by [NovaPlayerController]. Closing this
 * activity finishes cleanly back to Nova Browser on the same webpage.
 */
class NovaVideoPlayerActivity : ComponentActivity() {

    companion object {
        const val EXTRA_SESSION_ID = "nova_player_session_id"
        private const val MIN_PIP_RATIO = 0.42f
        private const val MAX_PIP_RATIO = 2.38f
        private const val PERCENT_SCALE = 100
        private const val DEFAULT_PIP_W = 16
        private const val DEFAULT_PIP_H = 9
    }

    private lateinit var session: NovaPlayerSession
    private lateinit var controller: NovaPlayerController
    private var noisyReceiverRegistered = false
    private var isLandscape = false

    private val noisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY && ::controller.isInitialized) {
                controller.pauseForNoisyAudio()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)

        val sid = intent?.getStringExtra(EXTRA_SESSION_ID)
        val loaded = NovaPlayerStore.get(sid)
        if (loaded == null) {
            finish()
            return
        }
        session = loaded
        isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

        controller = NovaPlayerController(
            context = this,
            session = session,
            onPlayingChanged = { playing -> onPlaybackStateChanged(playing) },
            onRequestClose = { finish() },
        )

        setContent {
            val state = controller.uiState
            applySystemBarsVisibility(state.controlsVisible && !state.isLocked)
            NovaVideoPlayerScreen(
                state = state,
                onAttachTextureView = { tv -> controller.attachTextureView(tv) },
                onToggleControls = { controller.toggleControls() },
                onPlayPause = { controller.togglePlayPause() },
                onSeekBy = { delta -> controller.seekBy(delta) },
                onSeekTo = { pos -> controller.seekTo(pos) },
                onToggleMute = { controller.toggleMute() },
                onToggleLock = { controller.toggleLock() },
                onCycleAspect = { controller.cycleAspectMode() },
                onToggleRotate = { toggleRotation() },
                onEnterPip = { enterPipMode() },
                onAdjustBrightness = { level -> setBrightnessLevel(level) },
                onAdjustVolume = { level -> controller.setVolumeLevel(level) },
                onTempSpeedBoost = { active -> controller.setTempBoost(active) },
                onSelectAutoQuality = { controller.selectAutoAdaptiveQuality() },
                onSelectQuality = { option -> controller.selectQualityOption(option) },
                onSelectSpeed = { speed -> controller.applyPlaybackSpeed(speed) },
                onSelectAudioTrack = { choice -> controller.selectAudioTrack(choice) },
                onSelectSubtitleTrack = { choice -> controller.selectSubtitleTrack(choice) },
                onStartDownload = { option, audioOnly -> controller.triggerDownload(option, audioOnly) },
                onCancelDownload = { controller.cancelActiveDownload() },
                onRetry = { controller.loadSessionMedia() },
                onClose = { controller.close() },
            )
        }
    }

    private fun onPlaybackStateChanged(playing: Boolean) {
        if (playing) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (!noisyReceiverRegistered) {
                registerReceiver(noisyReceiver, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
                noisyReceiverRegistered = true
            }
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun setBrightnessLevel(level: Float) {
        val clamped = level.coerceIn(0.01f, 1f)
        val lp = window.attributes
        lp.screenBrightness = clamped
        window.attributes = lp
        controller.updateBrightnessState(clamped)
    }

    private fun toggleRotation() {
        isLandscape = !isLandscape
        requestedOrientation = if (isLandscape) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT
        }
    }

    private fun enterPipMode() {
        val state = controller.uiState
        val w = state.videoWidth.takeIf { it > 0 } ?: DEFAULT_PIP_W
        val h = state.videoHeight.takeIf { it > 0 } ?: DEFAULT_PIP_H
        val ratio = (w.toFloat() / h.toFloat()).coerceIn(MIN_PIP_RATIO, MAX_PIP_RATIO)
        val params = PictureInPictureParams.Builder()
            .setAspectRatio(Rational((ratio * PERCENT_SCALE).roundToInt(), PERCENT_SCALE))
            .build()
        enterPictureInPictureMode(params)
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        if (::controller.isInitialized) controller.onPipChanged(isInPictureInPictureMode)
    }

    private fun applySystemBarsVisibility(visible: Boolean) {
        val insets = WindowCompat.getInsetsController(window, window.decorView)
        insets.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        if (visible) {
            insets.show(WindowInsetsCompat.Type.systemBars())
        } else {
            insets.hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    override fun onStop() {
        super.onStop()
        if (::controller.isInitialized) controller.pauseIfNotInPip()
    }

    override fun onDestroy() {
        if (noisyReceiverRegistered) {
            runCatching { unregisterReceiver(noisyReceiver) }
            noisyReceiverRegistered = false
        }
        if (::controller.isInitialized) controller.release()
        if (::session.isInitialized) NovaPlayerStore.remove(session.sessionId)
        super.onDestroy()
    }
}
