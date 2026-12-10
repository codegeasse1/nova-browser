@file:Suppress("DEPRECATION")

/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.components.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import java.util.Locale

/**
 * Adaptive video track metadata mapped from ExoPlayer [Tracks].
 */
data class AdaptiveTrackEntry(
    val id: String,
    val label: String,
    val detail: String,
    val height: Int,
    val bitrate: Int,
    val group: Tracks.Group,
    val trackIndex: Int,
)

/**
 * Helper utilities for building Media3 [MediaSource] instances with browser headers/cookies
 * and extracting adaptive video, audio, and subtitle tracks.
 */
@OptIn(UnstableApi::class)
object NovaPlayerEngineHelper {

    private const val KILOBIT = 1000
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val READ_TIMEOUT_MS = 20_000

    /**
     * Builds an ExoPlayer [MediaSource] for [option], merging separate audio or subtitle
     * streams when needed.
     */
    fun buildMediaSource(
        option: PlayerQualityOption,
        session: NovaPlayerSession,
        selectedSubtitle: PlayerSubtitleOption?,
    ): MediaSource {
        val dsFactory = createDataSourceFactory(option, session)
        val videoSource = buildSingleSource(option.videoUrl, option.kind, dsFactory)
        val extraSources = mutableListOf<MediaSource>()

        val audioUrl = option.audioUrl
        if (!audioUrl.isNullOrEmpty()) {
            extraSources.add(buildSingleSource(audioUrl, PlayerStreamKind.DIRECT, dsFactory))
        }
        if (selectedSubtitle != null) {
            val subConfig = MediaItem.SubtitleConfiguration.Builder(Uri.parse(selectedSubtitle.url))
                .setMimeType(selectedSubtitle.mimeType)
                .setLanguage(selectedSubtitle.language)
                .setLabel(selectedSubtitle.label)
                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                .build()
            extraSources.add(
                SingleSampleMediaSource.Factory(dsFactory).createMediaSource(subConfig, C.TIME_UNSET),
            )
        }
        return if (extraSources.isEmpty()) {
            videoSource
        } else {
            MergingMediaSource(videoSource, *extraSources.toTypedArray())
        }
    }

    private fun createDataSourceFactory(
        option: PlayerQualityOption,
        session: NovaPlayerSession,
    ): DefaultHttpDataSource.Factory {
        val props = LinkedHashMap<String, String>()
        if (!session.referer.isNullOrBlank()) props["Referer"] = session.referer
        if (!session.cookies.isNullOrBlank()) props["Cookie"] = session.cookies
        option.headers.forEach { (k, v) ->
            if (!k.equals("User-Agent", ignoreCase = true) && v.isNotBlank()) {
                props[k] = v
            }
        }
        val explicitUa = option.headers.entries
            .firstOrNull { it.key.equals("User-Agent", ignoreCase = true) }
            ?.value
            ?.takeIf { it.isNotBlank() }
        val ua = explicitUa ?: if (!NovaVideoExtractor.isYouTube(session.targetUrl)) {
            session.userAgent.takeIf { it.isNotBlank() }
        } else {
            null
        }
        val factory = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(CONNECT_TIMEOUT_MS)
            .setReadTimeoutMs(READ_TIMEOUT_MS)
        if (!ua.isNullOrBlank()) factory.setUserAgent(ua)
        if (props.isNotEmpty()) factory.setDefaultRequestProperties(props)
        return factory
    }

    private fun buildSingleSource(
        url: String,
        kind: PlayerStreamKind,
        dsFactory: DefaultHttpDataSource.Factory,
    ): MediaSource {
        val item = MediaItem.fromUri(url)
        val pathLower = url.substringBefore('?').substringBefore('#').lowercase(Locale.US)
        return when {
            kind == PlayerStreamKind.HLS || pathLower.endsWith(".m3u8") || pathLower.endsWith(".m3u") ->
                HlsMediaSource.Factory(dsFactory).setAllowChunklessPreparation(true).createMediaSource(item)
            kind == PlayerStreamKind.DASH || pathLower.endsWith(".mpd") ->
                DashMediaSource.Factory(dsFactory).createMediaSource(item)
            else ->
                ProgressiveMediaSource.Factory(dsFactory).createMediaSource(item)
        }
    }

    /**
     * Collects adaptive video quality variants exposed by ExoPlayer's current [Tracks].
     */
    fun collectAdaptiveVideoTracks(tracks: Tracks): List<AdaptiveTrackEntry> {
        val out = mutableListOf<AdaptiveTrackEntry>()
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_VIDEO || !group.isSupported) continue
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val fmt = group.getTrackFormat(i)
                val height = minOfNonZero(fmt.width, fmt.height)
                val label = when {
                    height > 0 -> "${height}p"
                    fmt.bitrate > 0 -> "${fmt.bitrate / KILOBIT} kbps"
                    else -> "Track ${i + 1}"
                }
                val detail = buildList {
                    add("Adaptive")
                    if (fmt.bitrate > 0) add("${fmt.bitrate / KILOBIT} kbps")
                }.joinToString(" · ")
                out.add(
                    AdaptiveTrackEntry(
                        id = "adaptive:${group.mediaTrackGroup.id}:$i",
                        label = label,
                        detail = detail,
                        height = height,
                        bitrate = fmt.bitrate.coerceAtLeast(0),
                        group = group,
                        trackIndex = i,
                    ),
                )
            }
        }
        return out.sortedWith(
            compareByDescending<AdaptiveTrackEntry> { it.height }
                .thenByDescending { it.bitrate },
        )
    }

    /**
     * Collects selectable audio tracks from ExoPlayer [Tracks].
     */
    fun collectAudioTracks(tracks: Tracks): List<Pair<PlayerTrackChoice, Pair<Tracks.Group, Int>>> {
        val out = mutableListOf<Pair<PlayerTrackChoice, Pair<Tracks.Group, Int>>>()
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_AUDIO || !group.isSupported) continue
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val fmt = group.getTrackFormat(i)
                val label = fmt.label ?: fmt.language?.let { Locale.forLanguageTag(it).displayLanguage } ?: "Audio ${out.size + 1}"
                out.add(
                    PlayerTrackChoice(
                        id = "aud:${group.mediaTrackGroup.id}:$i",
                        label = label,
                        selected = group.isTrackSelected(i),
                    ) to (group to i),
                )
            }
        }
        return out
    }

    /**
     * Collects embedded subtitle/text tracks from ExoPlayer [Tracks].
     */
    fun collectTextTracks(tracks: Tracks): List<Pair<PlayerTrackChoice, Pair<Tracks.Group, Int>>> {
        val out = mutableListOf<Pair<PlayerTrackChoice, Pair<Tracks.Group, Int>>>()
        for (group in tracks.groups) {
            if (group.type != C.TRACK_TYPE_TEXT || !group.isSupported) continue
            for (i in 0 until group.length) {
                if (!group.isTrackSupported(i)) continue
                val fmt = group.getTrackFormat(i)
                val label = fmt.label ?: fmt.language?.let { Locale.forLanguageTag(it).displayLanguage } ?: "Subtitles ${out.size + 1}"
                out.add(
                    PlayerTrackChoice(
                        id = "txt:${group.mediaTrackGroup.id}:$i",
                        label = label,
                        selected = group.isTrackSelected(i),
                    ) to (group to i),
                )
            }
        }
        return out
    }

    /**
     * Applies an adaptive video quality selection or resets back to Auto.
     */
    fun applyVideoTrackOverride(
        trackSelector: DefaultTrackSelector,
        entry: AdaptiveTrackEntry?,
    ) {
        val builder = trackSelector.buildUponParameters().clearOverridesOfType(C.TRACK_TYPE_VIDEO)
        if (entry != null) {
            builder.addOverride(TrackSelectionOverride(entry.group.mediaTrackGroup, entry.trackIndex))
        }
        trackSelector.parameters = builder.build()
    }

    /**
     * Applies an audio track override on [trackSelector].
     */
    fun applyAudioTrackOverride(
        trackSelector: DefaultTrackSelector,
        group: Tracks.Group,
        index: Int,
    ) {
        trackSelector.parameters = trackSelector.buildUponParameters()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO)
            .addOverride(TrackSelectionOverride(group.mediaTrackGroup, index))
            .build()
    }

    /**
     * Enables or disables embedded text tracks on [trackSelector].
     */
    fun applyTextTrackOverride(
        trackSelector: DefaultTrackSelector,
        target: Pair<Tracks.Group, Int>?,
    ) {
        val builder = trackSelector.buildUponParameters().clearOverridesOfType(C.TRACK_TYPE_TEXT)
        if (target == null) {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
        } else {
            builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            builder.addOverride(TrackSelectionOverride(target.first.mediaTrackGroup, target.second))
        }
        trackSelector.parameters = builder.build()
    }

    /**
     * Queries whether the player is currently live or seekable.
     */
    fun isCurrentWindowLive(player: ExoPlayer): Boolean =
        player.isCurrentMediaItemLive

    private fun minOfNonZero(w: Int, h: Int): Int = when {
        w > 0 && h > 0 -> minOf(w, h)
        h > 0 -> h
        else -> 0
    }
}
