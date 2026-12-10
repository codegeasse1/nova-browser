/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.components.player

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Transport kind for a playable stream in [NovaVideoPlayerActivity].
 */
enum class PlayerStreamKind {
    DIRECT,
    HLS,
    DASH,
    YTDLP_MUXED,
    YTDLP_MERGED,
}

/**
 * Aspect/crop modes cycled by the player's aspect-ratio button.
 */
enum class PlayerAspectMode(val label: String) {
    FIT("Fit"),
    FILL("Fill"),
    STRETCH("Stretch"),
    RATIO_16_9("16:9"),
    RATIO_4_3("4:3"),
    ;

    /**
     * Returns the next aspect mode in display order.
     */
    fun next(): PlayerAspectMode {
        val all = entries
        return all[(ordinal + 1) % all.size]
    }
}

/**
 * Single playable quality choice presented in the player's quality picker and download sheet.
 */
data class PlayerQualityOption(
    val id: String,
    val label: String,
    val subLabel: String = "",
    val kind: PlayerStreamKind,
    val videoUrl: String,
    val audioUrl: String? = null,
    val headers: Map<String, String> = emptyMap(),
    val formatId: String? = null,
    val height: Int = 0,
    val bitrateBps: Long = 0L,
    val isAudioOnly: Boolean = false,
)

/**
 * Subtitle or caption track extracted for a video.
 */
data class PlayerSubtitleOption(
    val id: String,
    val label: String,
    val language: String,
    val url: String,
    val mimeType: String,
)

/**
 * Result of probing a page URL with yt-dlp.
 */
data class VideoProbeResult(
    val ok: Boolean,
    val title: String = "",
    val durationSec: Double = 0.0,
    val isLive: Boolean = false,
    val qualities: List<PlayerQualityOption> = emptyList(),
    val subtitles: List<PlayerSubtitleOption> = emptyList(),
    val error: String? = null,
)

/**
 * Launch payload passed via [NovaPlayerStore] to [NovaVideoPlayerActivity].
 */
data class NovaPlayerSession(
    val sessionId: String,
    val pageUrl: String,
    val targetUrl: String,
    val title: String,
    val userAgent: String,
    val referer: String?,
    val cookies: String?,
    val isPrivate: Boolean,
    val isVideoSite: Boolean,
    val shouldProbeYtdlp: Boolean,
    val initialStreams: List<PlayerQualityOption>,
)

/**
 * In-memory store for active [NovaPlayerSession] instances so launching the player
 * never hits Android's Binder transaction size limit.
 */
object NovaPlayerStore {

    private const val MAX_SESSIONS = 12
    private val sessions = ConcurrentHashMap<String, Pair<Long, NovaPlayerSession>>()

    /**
     * Stores a new [NovaPlayerSession] and returns its generated identifier.
     */
    fun create(
        pageUrl: String,
        targetUrl: String,
        title: String,
        userAgent: String,
        referer: String?,
        cookies: String?,
        isPrivate: Boolean,
        isVideoSite: Boolean,
        shouldProbeYtdlp: Boolean,
        initialStreams: List<PlayerQualityOption>,
    ): String {
        prune()
        val id = UUID.randomUUID().toString()
        val session = NovaPlayerSession(
            sessionId = id,
            pageUrl = pageUrl,
            targetUrl = targetUrl,
            title = title,
            userAgent = userAgent,
            referer = referer,
            cookies = cookies,
            isPrivate = isPrivate,
            isVideoSite = isVideoSite,
            shouldProbeYtdlp = shouldProbeYtdlp,
            initialStreams = initialStreams,
        )
        sessions[id] = System.currentTimeMillis() to session
        return id
    }

    /**
     * Retrieves a previously stored [NovaPlayerSession] by [sessionId].
     */
    fun get(sessionId: String?): NovaPlayerSession? {
        if (sessionId.isNullOrEmpty()) return null
        return sessions[sessionId]?.second
    }

    /**
     * Removes a [NovaPlayerSession] once the player closes.
     */
    fun remove(sessionId: String?) {
        if (sessionId.isNullOrEmpty()) return
        sessions.remove(sessionId)
    }

    private fun prune() {
        if (sessions.size < MAX_SESSIONS) return
        val oldest = sessions.entries.minByOrNull { it.value.first }?.key ?: return
        sessions.remove(oldest)
    }
}
