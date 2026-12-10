/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.components.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.view.TextureView
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.CueGroup
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import org.mozilla.fenix.components.NovaYtDlp
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Coordinates ExoPlayer playback, Prism yt-dlp probing, track switching, and
 * background downloads for [NovaVideoPlayerActivity].
 */
@OptIn(UnstableApi::class)
class NovaPlayerController(
    context: Context,
    private val session: NovaPlayerSession,
    private val onPlayingChanged: (Boolean) -> Unit,
    private val onRequestClose: () -> Unit,
) {
    companion object {
        private const val PROGRESS_TICK_MS = 400L
        private const val DOWNLOAD_TICK_MS = 700L
        private const val AUTO_HIDE_DELAY_MS = 3500L
        private const val OSD_CLEAR_DELAY_MS = 1100L
        private const val BOOST_SPEED = 2.0f
        private const val PERCENT_SCALE = 100
        private const val DEFAULT_BRIGHTNESS = 0.5f
        private const val HD_MIN_HEIGHT = 720
        private const val FULL_HD_HEIGHT = 1080
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val trackSelector = DefaultTrackSelector(appContext)
    private val player = ExoPlayer.Builder(appContext).setTrackSelector(trackSelector).build()

    private var attachedTextureView: TextureView? = null
    private var audioFocusRequest: AudioFocusRequest? = null
    private var adaptiveEntries: List<AdaptiveTrackEntry> = emptyList()
    private var embeddedAudioRefs: List<Pair<String, Pair<Tracks.Group, Int>>> = emptyList()
    private var embeddedTextRefs: List<Pair<String, Pair<Tracks.Group, Int>>> = emptyList()
    private var externalSubtitles: List<PlayerSubtitleOption> = emptyList()
    private var selectedExternalSub: PlayerSubtitleOption? = null
    private var activeOption: PlayerQualityOption? = null
    private var activeDownloadJobId: String? = null
    private var baseSpeed = 1.0f
    private var destroyed = false
    private var inPipMode = false

    var uiState by mutableStateOf(initialUiState())
        private set

    private val hideControlsTask = Runnable {
        if (!inPipMode && uiState.isPlaying && !uiState.isLocked) {
            uiState = uiState.copy(controlsVisible = false)
        }
    }

    private val clearOsdTask = Runnable {
        uiState = uiState.copy(osdText = null, osdType = null, osdProgress = null)
    }

    private val progressTicker = object : Runnable {
        override fun run() {
            if (!destroyed) {
                uiState = uiState.copy(
                    currentPosMs = player.currentPosition.coerceAtLeast(0L),
                    bufferedPosMs = player.bufferedPosition.coerceAtLeast(0L),
                    durationMs = player.duration.takeIf { it > 0L } ?: uiState.durationMs,
                    isLive = NovaPlayerEngineHelper.isCurrentWindowLive(player),
                )
                mainHandler.postDelayed(this, PROGRESS_TICK_MS)
            }
        }
    }

    private val downloadTicker = object : Runnable {
        override fun run() {
            val jobId = activeDownloadJobId ?: return
            val snap = NovaYtDlp.getJobSnapshot(jobId) ?: return
            uiState = uiState.copy(
                downloadStatus = PlayerDownloadStatus(jobId, snap.first, snap.second, snap.third),
            )
            if (!destroyed && (snap.first == "running" || snap.first == "starting")) {
                mainHandler.postDelayed(this, DOWNLOAD_TICK_MS)
            }
        }
    }

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
            if (player.isPlaying) player.pause()
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onPlaybackStateChanged(playbackState: Int) {
            uiState = uiState.copy(
                isBuffering = playbackState == Player.STATE_BUFFERING,
                durationMs = player.duration.takeIf { it > 0L } ?: uiState.durationMs,
            )
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            uiState = uiState.copy(isPlaying = isPlaying)
            onPlayingChanged(isPlaying)
            if (isPlaying) {
                requestAudioFocus()
                scheduleAutoHide()
            } else {
                mainHandler.removeCallbacks(hideControlsTask)
            }
        }

        override fun onVideoSizeChanged(videoSize: VideoSize) {
            if (videoSize.width > 0 && videoSize.height > 0) {
                uiState = uiState.copy(videoWidth = videoSize.width, videoHeight = videoSize.height)
            }
        }

        override fun onTracksChanged(tracks: Tracks) {
            syncTracksFromPlayer(tracks)
        }

        override fun onCues(cueGroup: CueGroup) {
            val lines = cueGroup.cues.mapNotNull { it.text?.toString()?.trim() }.filter { it.isNotEmpty() }
            uiState = uiState.copy(cueLines = lines)
        }

        override fun onPlayerError(error: PlaybackException) {
            handlePlaybackFailure(error)
        }
    }

    init {
        player.addListener(playerListener)
        mainHandler.post(progressTicker)
        loadSessionMedia()
    }

    private fun initialUiState(): PlayerUiState {
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val curVol = (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / maxVol.toFloat())
            .coerceIn(0f, 1f)
        return PlayerUiState(
            title = session.title,
            isExtracting = true,
            isPlaying = false,
            isBuffering = false,
            isLive = false,
            isMuted = false,
            isLocked = false,
            controlsVisible = true,
            currentPosMs = 0L,
            bufferedPosMs = 0L,
            durationMs = 0L,
            videoWidth = 0,
            videoHeight = 0,
            aspectMode = PlayerAspectMode.FIT,
            currentSpeed = 1.0f,
            currentQualityLabel = "Auto",
            selectedQualityId = null,
            adaptiveAutoSelected = true,
            hasAdaptiveTracks = false,
            qualities = emptyList(),
            audioTracks = emptyList(),
            subtitleTracks = emptyList(),
            cueLines = emptyList(),
            brightness = DEFAULT_BRIGHTNESS,
            volume = curVol,
            osdText = null,
            osdType = null,
            osdProgress = null,
            errorMessage = null,
            downloadStatus = null,
        )
    }

    /**
     * Attaches the rendering [TextureView] to ExoPlayer.
     */
    fun attachTextureView(tv: TextureView) {
        attachedTextureView = tv
        player.setVideoTextureView(tv)
    }

    /**
     * Starts or retries loading the session's streams / yt-dlp extraction.
     */
    fun loadSessionMedia() {
        uiState = uiState.copy(errorMessage = null, isExtracting = true)
        val initial = session.initialStreams
        if (initial.isNotEmpty() && !session.isVideoSite) {
            uiState = uiState.copy(qualities = initial, isExtracting = false)
            playOption(initial.first(), resumePosMs = 0L)
            if (session.shouldProbeYtdlp) {
                probeViaYtDlp(backgroundEnrichOnly = true)
            }
            return
        }
        probeViaYtDlp(backgroundEnrichOnly = false)
    }

    private fun probeViaYtDlp(backgroundEnrichOnly: Boolean) {
        NovaVideoExtractor.probeAsync(
            context = appContext,
            url = session.targetUrl,
            cookies = session.cookies,
            userAgent = session.userAgent,
            referer = session.referer,
        ).whenComplete { result, _ ->
            mainHandler.post {
                if (!destroyed) onProbeFinished(result, backgroundEnrichOnly)
            }
        }
    }

    private fun onProbeFinished(result: VideoProbeResult?, backgroundEnrichOnly: Boolean) {
        if (result != null && result.ok && result.qualities.isNotEmpty()) {
            externalSubtitles = result.subtitles
            val updatedTitle = if (result.title.isNotEmpty() && result.title != "Video") result.title else uiState.title
            uiState = uiState.copy(
                title = updatedTitle,
                isLive = result.isLive,
                qualities = result.qualities,
                subtitleTracks = buildSubtitleChoices(),
                isExtracting = false,
            )
            if (!backgroundEnrichOnly) {
                val best = result.qualities.firstOrNull {
                    !it.isAudioOnly && it.height in HD_MIN_HEIGHT..FULL_HD_HEIGHT
                }
                    ?: result.qualities.firstOrNull { !it.isAudioOnly }
                    ?: result.qualities.first()
                playOption(best, resumePosMs = 0L)
            }
            return
        }
        val fallback = session.initialStreams
        if (!backgroundEnrichOnly && fallback.isNotEmpty()) {
            uiState = uiState.copy(qualities = fallback, isExtracting = false)
            playOption(fallback.first(), resumePosMs = 0L)
        } else if (!backgroundEnrichOnly) {
            uiState = uiState.copy(
                isExtracting = false,
                errorMessage = result?.error ?: "Could not extract playable video stream.",
            )
        }
    }

    private fun playOption(option: PlayerQualityOption, resumePosMs: Long) {
        activeOption = option
        adaptiveEntries = emptyList()
        NovaPlayerEngineHelper.applyVideoTrackOverride(trackSelector, null)
        player.setMediaSource(NovaPlayerEngineHelper.buildMediaSource(option, session, selectedExternalSub))
        if (resumePosMs > 0L) player.seekTo(resumePosMs)
        player.prepare()
        player.playWhenReady = true
        uiState = uiState.copy(
            errorMessage = null,
            isExtracting = false,
            selectedQualityId = option.id,
            adaptiveAutoSelected = option.kind == PlayerStreamKind.HLS || option.kind == PlayerStreamKind.DASH,
            currentQualityLabel = option.label,
        )
    }

    private fun handlePlaybackFailure(error: PlaybackException) {
        val currentIdx = uiState.qualities.indexOfFirst { it.id == activeOption?.id }
        val nextFallback = uiState.qualities.getOrNull(currentIdx + 1)
        if (currentIdx >= 0 && nextFallback != null && !nextFallback.isAudioOnly) {
            playOption(nextFallback, player.currentPosition.coerceAtLeast(0L))
            return
        }
        uiState = uiState.copy(
            isExtracting = false,
            isBuffering = false,
            errorMessage = error.localizedMessage ?: "Playback failed (${error.errorCodeName}).",
        )
    }

    private fun syncTracksFromPlayer(tracks: Tracks) {
        val adaptive = NovaPlayerEngineHelper.collectAdaptiveVideoTracks(tracks)
        val audio = NovaPlayerEngineHelper.collectAudioTracks(tracks)
        val text = NovaPlayerEngineHelper.collectTextTracks(tracks)
        adaptiveEntries = adaptive
        embeddedAudioRefs = audio.map { it.first.id to it.second }
        embeddedTextRefs = text.map { it.first.id to it.second }
        val qualities = if (adaptive.size > 1) {
            adaptive.map { entry ->
                PlayerQualityOption(
                    id = entry.id,
                    label = entry.label,
                    subLabel = entry.detail,
                    kind = activeOption?.kind ?: PlayerStreamKind.HLS,
                    videoUrl = activeOption?.videoUrl.orEmpty(),
                    height = entry.height,
                    bitrateBps = entry.bitrate.toLong(),
                )
            }
        } else {
            uiState.qualities
        }
        val activeAdaptive = adaptive.firstOrNull { it.group.isTrackSelected(it.trackIndex) }
        val label = when {
            uiState.adaptiveAutoSelected && activeAdaptive != null -> "Auto (${activeAdaptive.label})"
            activeOption != null -> activeOption!!.label
            else -> uiState.currentQualityLabel
        }
        uiState = uiState.copy(
            hasAdaptiveTracks = adaptive.size > 1,
            qualities = qualities,
            currentQualityLabel = label,
            audioTracks = audio.map { it.first },
            subtitleTracks = buildSubtitleChoices(),
        )
    }

    private fun buildSubtitleChoices(): List<PlayerTrackChoice> {
        val embedded = embeddedTextRefs.map { (id, pair) ->
            val fmt = pair.first.getTrackFormat(pair.second)
            val label = fmt.label ?: fmt.language?.let { Locale.forLanguageTag(it).displayLanguage } ?: "Embedded"
            PlayerTrackChoice(id, label, selectedExternalSub == null && pair.first.isTrackSelected(pair.second))
        }
        val external = externalSubtitles.map { sub ->
            PlayerTrackChoice(sub.id, sub.label, selectedExternalSub?.id == sub.id)
        }
        return embedded + external
    }

    /**
     * Handles user actions from [NovaVideoPlayerScreen].
     */
    fun togglePlayPause() {
        if (player.isPlaying) player.pause() else player.play()
        scheduleAutoHide()
    }

    /**
     * Seeks playback by [deltaMs] relative to the current position.
     */
    fun seekBy(deltaMs: Long) = seekTo(player.currentPosition + deltaMs)

    /**
     * Seeks playback to [posMs].
     */
    fun seekTo(posMs: Long) {
        val dur = player.duration.takeIf { it > 0L } ?: uiState.durationMs
        val target = if (dur > 0L) posMs.coerceIn(0L, dur) else posMs.coerceAtLeast(0L)
        player.seekTo(target)
        uiState = uiState.copy(currentPosMs = target)
        scheduleAutoHide()
    }

    /**
     * Toggles audio mute state.
     */
    fun toggleMute() {
        val next = !uiState.isMuted
        player.volume = if (next) 0f else 1f
        uiState = uiState.copy(isMuted = next)
        showOsd(PlayerOsdType.VOLUME, if (next) "Muted" else "Audio On")
    }

    /**
     * Toggles screen control lock.
     */
    fun toggleLock() {
        val next = !uiState.isLocked
        uiState = uiState.copy(isLocked = next, controlsVisible = true)
        if (!next) scheduleAutoHide()
    }

    /**
     * Cycles aspect ratio modes and displays an OSD banner.
     */
    fun cycleAspectMode() {
        val next = uiState.aspectMode.next()
        uiState = uiState.copy(aspectMode = next)
        showOsd(PlayerOsdType.INFO, "Aspect: ${next.label}")
    }

    /**
     * Toggles control overlay visibility and resets the auto-hide timer.
     */
    fun toggleControls() {
        val next = !uiState.controlsVisible
        uiState = uiState.copy(controlsVisible = next)
        if (next && uiState.isPlaying && !uiState.isLocked) scheduleAutoHide()
        else mainHandler.removeCallbacks(hideControlsTask)
    }

    /**
     * Updates normalized audio volume (`0f..1f`) and shows an OSD bar.
     */
    fun setVolumeLevel(level: Float) {
        val clamped = level.coerceIn(0f, 1f)
        val maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, (clamped * maxVol).roundToInt(), 0)
        uiState = uiState.copy(volume = clamped, isMuted = clamped <= 0f)
        if (clamped > 0f && player.volume == 0f) player.volume = 1f
        showOsd(PlayerOsdType.VOLUME, "${(clamped * PERCENT_SCALE).roundToInt()}%", clamped)
    }

    /**
     * Displays the brightness percentage OSD when updated by the Activity.
     */
    fun updateBrightnessState(level: Float) {
        uiState = uiState.copy(brightness = level)
        showOsd(PlayerOsdType.BRIGHTNESS, "${(level * PERCENT_SCALE).roundToInt()}%", level)
    }

    /**
     * Applies a persistent playback [speed].
     */
    fun applyPlaybackSpeed(speed: Float) {
        baseSpeed = speed
        player.playbackParameters = PlaybackParameters(speed)
        uiState = uiState.copy(currentSpeed = speed)
        showOsd(PlayerOsdType.SPEED, "${speed}x")
    }

    /**
     * Applies or clears temporary 2x playback speed while long-pressing.
     */
    fun setTempBoost(active: Boolean) {
        val target = if (active) BOOST_SPEED else baseSpeed
        player.playbackParameters = PlaybackParameters(target)
        if (active) showOsd(PlayerOsdType.SPEED, "${BOOST_SPEED}x >>")
    }

    /**
     * Switches adaptive streaming back to Auto quality selection.
     */
    fun selectAutoAdaptiveQuality() {
        NovaPlayerEngineHelper.applyVideoTrackOverride(trackSelector, null)
        uiState = uiState.copy(adaptiveAutoSelected = true, currentQualityLabel = "Auto")
        showOsd(PlayerOsdType.INFO, "Quality: Auto")
    }

    /**
     * Switches playback to the chosen [option] while preserving position.
     */
    fun selectQualityOption(option: PlayerQualityOption) {
        val adaptiveMatch = adaptiveEntries.firstOrNull { it.id == option.id }
        if (adaptiveMatch != null) {
            NovaPlayerEngineHelper.applyVideoTrackOverride(trackSelector, adaptiveMatch)
            uiState = uiState.copy(
                adaptiveAutoSelected = false,
                selectedQualityId = option.id,
                currentQualityLabel = option.label,
            )
            showOsd(PlayerOsdType.INFO, "Quality: ${option.label}")
            return
        }
        playOption(option, resumePosMs = player.currentPosition.coerceAtLeast(0L))
        showOsd(PlayerOsdType.INFO, "Quality: ${option.label}")
    }

    /**
     * Switches the active embedded audio track.
     */
    fun selectAudioTrack(choice: PlayerTrackChoice) {
        val ref = embeddedAudioRefs.firstOrNull { it.first == choice.id }?.second ?: return
        NovaPlayerEngineHelper.applyAudioTrackOverride(trackSelector, ref.first, ref.second)
        showOsd(PlayerOsdType.INFO, "Audio: ${choice.label}")
    }

    /**
     * Enables the selected subtitle track or disables captions when [choice] is null.
     */
    fun selectSubtitleTrack(choice: PlayerTrackChoice?) {
        if (choice == null) {
            selectedExternalSub = null
            NovaPlayerEngineHelper.applyTextTrackOverride(trackSelector, null)
            if (externalSubtitles.isNotEmpty()) {
                activeOption?.let { playOption(it, player.currentPosition.coerceAtLeast(0L)) }
            }
            uiState = uiState.copy(cueLines = emptyList(), subtitleTracks = buildSubtitleChoices())
            showOsd(PlayerOsdType.INFO, "Subtitles: Off")
            return
        }
        val embedded = embeddedTextRefs.firstOrNull { it.first == choice.id }?.second
        if (embedded != null) {
            selectedExternalSub = null
            NovaPlayerEngineHelper.applyTextTrackOverride(trackSelector, embedded)
            showOsd(PlayerOsdType.INFO, "Subtitles: ${choice.label}")
            return
        }
        selectedExternalSub = externalSubtitles.firstOrNull { it.id == choice.id } ?: return
        activeOption?.let { playOption(it, player.currentPosition.coerceAtLeast(0L)) }
        showOsd(PlayerOsdType.INFO, "Subtitles: ${choice.label}")
    }

    /**
     * Starts downloading the current or selected quality in the background.
     */
    fun triggerDownload(option: PlayerQualityOption?, audioOnly: Boolean) {
        val chosen = option ?: activeOption
        val directProgressive = !audioOnly && !session.isVideoSite &&
            chosen != null && chosen.kind == PlayerStreamKind.DIRECT && chosen.headers.isEmpty()
        if (chosen != null && directProgressive) {
            val safeName = uiState.title.replace(Regex("""[\\/:*?"<>|]+"""), " ").trim().ifEmpty { "video" }
            NovaYtDlp.enqueueDirectDownload(
                appContext,
                chosen.videoUrl,
                "$safeName.mp4",
                "video/mp4",
                session.referer,
                session.isPrivate,
            )
            showOsd(PlayerOsdType.INFO, "Download started")
            return
        }
        val dlUrl = if (session.isVideoSite || chosen == null || chosen.kind == PlayerStreamKind.YTDLP_MERGED) {
            session.targetUrl
        } else {
            chosen.videoUrl
        }
        val jobId = NovaYtDlp.startDownloadInternal(
            url = dlUrl,
            title = uiState.title,
            audioOnly = audioOnly,
            isPrivate = session.isPrivate,
            formatId = if (audioOnly) null else chosen?.formatId,
            cookies = session.cookies,
            referer = session.referer,
            userAgent = session.userAgent,
        ) ?: return
        activeDownloadJobId = jobId
        uiState = uiState.copy(downloadStatus = PlayerDownloadStatus(jobId, "starting", 0f, "Starting\u2026"))
        mainHandler.removeCallbacks(downloadTicker)
        mainHandler.post(downloadTicker)
        showOsd(PlayerOsdType.INFO, "Downloading in background")
    }

    /**
     * Cancels the currently active download job started from this player.
     */
    fun cancelActiveDownload() {
        activeDownloadJobId?.let { NovaYtDlp.cancelJobById(it) }
    }

    /**
     * Notifies the controller of PiP state transitions and pauses if backgrounded.
     */
    fun onPipChanged(pip: Boolean) {
        inPipMode = pip
        uiState = uiState.copy(controlsVisible = !pip)
    }

    /**
     * Pauses playback when the Activity stops unless Picture-in-Picture is active.
     */
    fun pauseIfNotInPip() {
        if (!inPipMode && player.isPlaying) player.pause()
    }

    /**
     * Requests the Activity to close and return to the browser page.
     */
    fun close() = onRequestClose()

    /**
     * Pauses playback immediately (e.g. headphones unplugged).
     */
    fun pauseForNoisyAudio() {
        if (player.isPlaying) player.pause()
    }

    /**
     * Releases ExoPlayer, audio focus, and timers.
     */
    fun release() {
        destroyed = true
        mainHandler.removeCallbacksAndMessages(null)
        audioFocusRequest?.let { runCatching { audioManager.abandonAudioFocusRequest(it) } }
        attachedTextureView?.let { player.clearVideoTextureView(it) }
        player.release()
    }

    private fun scheduleAutoHide() {
        mainHandler.removeCallbacks(hideControlsTask)
        mainHandler.postDelayed(hideControlsTask, AUTO_HIDE_DELAY_MS)
    }

    private fun showOsd(type: PlayerOsdType, text: String, progress: Float? = null) {
        mainHandler.removeCallbacks(clearOsdTask)
        uiState = uiState.copy(osdType = type, osdText = text, osdProgress = progress)
        mainHandler.postDelayed(clearOsdTask, OSD_CLEAR_DELAY_MS)
    }

    private fun requestAudioFocus() {
        if (audioFocusRequest != null) return
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener(audioFocusListener)
            .build()
        audioFocusRequest = req
        audioManager.requestAudioFocus(req)
    }
}
