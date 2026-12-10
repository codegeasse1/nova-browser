/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.components.player

import android.content.Context
import android.net.Uri
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.fenix.components.NovaDebugLog
import org.mozilla.fenix.components.NovaYtDlp
import java.io.File
import java.util.Locale
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.roundToInt

/**
 * Prism-inspired video extraction engine built on Nova's bundled `yt-dlp`.
 *
 * Probes any video page (`yt-dlp -J`), ranks playable muxed/DASH/HLS streams
 * using Prism's codec & resolution heuristics, handles browser cookies via a
 * temporary Netscape `cookies.txt` file, and caches results for instant playback.
 */
object NovaVideoExtractor {

    private const val PROBE_CACHE_TTL_MS = 10L * 60L * 1000L
    private const val MAX_HEIGHT = 4320
    private const val FPS_HIGH_THRESHOLD = 30.5
    private const val KILOBYTE = 1000.0
    private const val BITS_PER_BYTE = 8.0
    private const val BYTES_UNIT_THRESHOLD = 1000.0
    private const val MAX_SUBTITLE_TRACKS = 16
    private const val ERROR_PREVIEW_LEN = 160
    private const val SECONDS_PER_DAY = 86_400L
    private const val LINKEDIN_MIN_PATH_LEN = 6
    private const val CODEC_RANK_PREFERRED = 0
    private const val CODEC_RANK_SECONDARY = 1
    private const val CODEC_RANK_TERTIARY = 2
    private const val CODEC_RANK_FALLBACK = 3
    private const val CODEC_RANK_UNKNOWN = 5
    private const val CODEC_RANK_REJECTED = 20

    private val probeExecutor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "nova-video-probe")
    }

    private data class CachedProbe(
        val timestampMs: Long,
        val result: VideoProbeResult,
    )

    private val cache = ConcurrentHashMap<String, CachedProbe>()
    private val inFlight = ConcurrentHashMap<String, CompletableFuture<VideoProbeResult>>()

    private data class RawFormat(
        val formatId: String,
        val url: String,
        val ext: String,
        val protocol: String,
        val vcodec: String?,
        val acodec: String?,
        val width: Int,
        val height: Int,
        val fps: Double,
        val tbr: Double,
        val abr: Double,
        val vbr: Double,
        val filesize: Long,
        val dynamicRange: String?,
        val formatNote: String?,
        val languagePref: Int,
        val isDrc: Boolean,
        val headers: Map<String, String>,
        val cookies: String?,
        val hasDrm: Boolean,
    ) {
        val hasVideo: Boolean get() = !vcodec.isNullOrEmpty() && vcodec != "none" && vcodec != "images"
        val hasAudio: Boolean get() = !acodec.isNullOrEmpty() && acodec != "none"
        val isMuxed: Boolean get() = hasVideo && hasAudio
        val isVideoOnly: Boolean get() = hasVideo && !hasAudio
        val isAudioOnly: Boolean get() = hasAudio && !hasVideo
        val isHdr: Boolean get() = !dynamicRange.isNullOrEmpty() && !dynamicRange.equals("SDR", ignoreCase = true)
        val isHls: Boolean get() = protocol.contains("m3u8", ignoreCase = true)
        val isDash: Boolean get() = protocol.contains("dash", ignoreCase = true)
        val isProgressiveHttp: Boolean
            get() = (protocol == "http" || protocol == "https") && !isHls && !isDash
    }

    /**
     * Triggers a quiet background probe when the user has not tapped Play yet,
     * warming the cache for instant playback.
     */
    fun preExtract(
        context: Context,
        url: String,
        cookies: String?,
        userAgent: String?,
        referer: String?,
    ) {
        if (url.isBlank()) return
        val key = cacheKey(url, cookies)
        val existing = cache[key]
        if (existing != null && System.currentTimeMillis() - existing.timestampMs < PROBE_CACHE_TTL_MS) {
            return
        }
        probeAsync(context, url, cookies, userAgent, referer)
    }

    /**
     * Returns a cached or newly probed [VideoProbeResult] asynchronously,
     * deduplicating concurrent probes for the same URL.
     */
    fun probeAsync(
        context: Context,
        url: String,
        cookies: String?,
        userAgent: String?,
        referer: String?,
    ): CompletableFuture<VideoProbeResult> {
        val key = cacheKey(url, cookies)
        val cached = cache[key]
        if (cached != null && System.currentTimeMillis() - cached.timestampMs < PROBE_CACHE_TTL_MS) {
            if (cached.result.ok) {
                return CompletableFuture.completedFuture(cached.result)
            }
        }
        val existing = inFlight[key]
        if (existing != null && !existing.isDone) {
            return existing
        }
        val future = CompletableFuture<VideoProbeResult>()
        val prev = inFlight.putIfAbsent(key, future)
        if (prev != null && !prev.isDone) {
            return prev
        }
        val appCtx = context.applicationContext
        probeExecutor.execute {
            try {
                val res = probeBlocking(appCtx, url, cookies, userAgent, referer)
                if (res.ok && res.qualities.isNotEmpty()) {
                    cache[key] = CachedProbe(System.currentTimeMillis(), res)
                }
                future.complete(res)
            } catch (e: Throwable) {
                future.complete(VideoProbeResult(ok = false, error = readableProbeError(e.message ?: e.toString())))
            } finally {
                inFlight.remove(key, future)
            }
        }
        return future
    }

    /**
     * Cancels a running probe process by its process identifier.
     */
    fun cancelProbe(processId: String) {
        try {
            YoutubeDL.getInstance().destroyProcessById(processId)
        } catch (_: Throwable) {
        }
    }

    /**
     * Runs `yt-dlp -J` synchronously, automatically retrying YouTube URLs without
     * cookies if the browser session triggers an auth/bot rejection (Prism rule).
     */
    fun probeBlocking(
        context: Context,
        url: String,
        cookies: String?,
        userAgent: String?,
        referer: String?,
        processId: String = "nova-probe-${UUID.randomUUID()}",
    ): VideoProbeResult {
        if (!NovaYtDlp.ensureReady(context)) {
            return VideoProbeResult(ok = false, error = "Extractor is still warming up. Try again in a moment.")
        }
        val first = runSingleProbe(context, url, cookies, userAgent, referer, processId)
        if (first.ok) return first
        if (!cookies.isNullOrBlank() && isYouTube(url) && isRejectedSession(first.error)) {
            NovaDebugLog.log(context, "YouTube probe rejected cookies; retrying without session")
            return runSingleProbe(context, url, null, userAgent, referer, "$processId-retry")
        }
        return first
    }

    private fun runSingleProbe(
        context: Context,
        url: String,
        cookies: String?,
        userAgent: String?,
        referer: String?,
        processId: String,
    ): VideoProbeResult {
        val cookieFile = writeTempCookieFile(context, url, cookies)
        try {
            val request = buildProbeRequest(url, cookieFile, userAgent, referer)
            val response = YoutubeDL.getInstance().execute(request, processId, null)
            val jsonLine = response.out.lineSequence()
                .lastOrNull { it.trimStart().startsWith('{') }
                ?: return VideoProbeResult(ok = false, error = readableProbeError(response.err))
            return parseProbeJson(JSONObject(jsonLine), url, referer, userAgent, cookies)
        } catch (e: Throwable) {
            return VideoProbeResult(ok = false, error = readableProbeError(e.message ?: e.toString()))
        } finally {
            cookieFile?.delete()
        }
    }

    private fun buildProbeRequest(
        url: String,
        cookieFile: File?,
        userAgent: String?,
        referer: String?,
    ): YoutubeDLRequest {
        val request = YoutubeDLRequest(url)
        request.addOption("--ignore-config")
        request.addOption("-J")
        request.addOption("--no-warnings")
        request.addOption("--no-playlist")
        if (cookieFile != null) {
            request.addOption("--cookies", cookieFile.absolutePath)
        }
        if (!referer.isNullOrBlank()) {
            request.addOption("--add-headers", "Referer:$referer")
        }
        if (!isYouTube(url) && !userAgent.isNullOrBlank()) {
            request.addOption("--add-headers", "User-Agent:$userAgent")
        }
        return request
    }

    /**
     * Writes a Netscape `cookies.txt` file respecting Prism's LinkedIn public-post
     * and HTTPS-only security rules.
     */
    fun writeTempCookieFile(context: Context, url: String, cookieHeader: String?): File? {
        if (cookieHeader.isNullOrBlank() || isPublicPageOnly(url)) return null
        val text = buildNetscapeCookies(url, cookieHeader) ?: return null
        return try {
            val file = File.createTempFile("nova-cookies-", ".txt", context.cacheDir)
            file.writeText(text)
            file
        } catch (_: Throwable) {
            null
        }
    }

    private fun buildNetscapeCookies(url: String, cookieHeader: String): String? {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return null
        val rawHost = uri.host?.lowercase(Locale.US)?.removePrefix("www.") ?: return null
        val isIp = rawHost.all { it.isDigit() || it == '.' || it == ':' }
        val domain = if (isIp) rawHost else ".$rawHost"
        val includeSub = if (domain.startsWith('.')) "TRUE" else "FALSE"
        val secure = if (uri.scheme.equals("https", ignoreCase = true)) "TRUE" else "FALSE"
        val expires = (System.currentTimeMillis() / 1000L) + SECONDS_PER_DAY
        val sb = StringBuilder("# Netscape HTTP Cookie File\n# Generated by Nova\n\n")
        var count = 0
        for (pair in cookieHeader.split(';')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val name = pair.substring(0, idx).trim()
            val value = pair.substring(idx + 1).trim()
            if (name.isEmpty() || name.any { it == '\t' || it == '\r' || it == '\n' }) continue
            if (value.any { it == '\t' || it == '\r' || it == '\n' }) continue
            sb.append("$domain\t$includeSub\t/\t$secure\t$expires\t$name\t$value\n")
            count++
        }
        return if (count > 0) sb.toString() else null
    }

    private fun parseProbeJson(
        root: JSONObject,
        pageUrl: String,
        referer: String?,
        userAgent: String?,
        pageCookies: String?,
    ): VideoProbeResult {
        val entries = root.optJSONArray("entries")
        val target = if (entries != null && entries.length() > 0) {
            entries.optJSONObject(0) ?: root
        } else {
            root
        }
        val title = target.optString("title").ifEmpty { "Video" }
        val duration = target.optDouble("duration", 0.0).takeIf { !it.isNaN() && it > 0.0 } ?: 0.0
        val liveStatus = target.optString("live_status")
        val isLive = target.optBoolean("is_live", false) ||
            liveStatus == "is_live" || liveStatus == "post_live"
        val hasDrm = target.optBoolean("has_drm", false) || target.optBoolean("_has_drm", false)
        if (hasDrm) {
            return VideoProbeResult(ok = false, title = title, error = "This video is DRM protected.")
        }

        val rawFormats = parseFormats(target.optJSONArray("formats"), target)
        val qualities = computeQualities(rawFormats, duration, pageUrl, referer, userAgent, pageCookies)
        val subtitles = parseSubtitles(target)
        return if (qualities.isEmpty()) {
            VideoProbeResult(ok = false, title = title, error = "No playable video formats found.")
        } else {
            VideoProbeResult(
                ok = true,
                title = title,
                durationSec = duration,
                isLive = isLive,
                qualities = qualities,
                subtitles = subtitles,
            )
        }
    }

    private fun parseFormats(arr: JSONArray?, fallbackRoot: JSONObject): List<RawFormat> {
        val list = mutableListOf<RawFormat>()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                parseOneFormat(obj)?.let { list.add(it) }
            }
        }
        if (list.isEmpty()) {
            parseOneFormat(fallbackRoot)?.let { list.add(it) }
        }
        return list
    }

    private fun parseOneFormat(obj: JSONObject): RawFormat? {
        val url = obj.optString("url").trim()
        if (url.isEmpty() || (!url.startsWith("http://") && !url.startsWith("https://"))) return null
        val ext = obj.optString("ext").lowercase(Locale.US)
        if (ext == "mhtml") return null
        val vcodec = obj.optString("vcodec").takeIf { it.isNotEmpty() }
        val acodec = obj.optString("acodec").takeIf { it.isNotEmpty() }
        if (vcodec == "images") return null
        val hasDrm = obj.optBoolean("has_drm", false)
        if (hasDrm) return null

        val headersMap = mutableMapOf<String, String>()
        val hdrObj = obj.optJSONObject("http_headers")
        if (hdrObj != null) {
            val keys = hdrObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = hdrObj.optString(k)
                if (v.isNotEmpty()) headersMap[k] = v
            }
        }
        val size = obj.optLong("filesize", 0L).takeIf { it > 0L }
            ?: obj.optLong("filesize_approx", 0L).takeIf { it > 0L }
            ?: 0L
        val fmtNote = obj.optString("format_note").takeIf { it.isNotEmpty() }
        return RawFormat(
            formatId = obj.optString("format_id", ""),
            url = url,
            ext = ext,
            protocol = obj.optString("protocol").lowercase(Locale.US),
            vcodec = vcodec,
            acodec = acodec,
            width = obj.optInt("width", 0),
            height = obj.optInt("height", 0),
            fps = obj.optDouble("fps", 0.0).takeIf { !it.isNaN() } ?: 0.0,
            tbr = obj.optDouble("tbr", 0.0).takeIf { !it.isNaN() } ?: 0.0,
            abr = obj.optDouble("abr", 0.0).takeIf { !it.isNaN() } ?: 0.0,
            vbr = obj.optDouble("vbr", 0.0).takeIf { !it.isNaN() } ?: 0.0,
            filesize = size,
            dynamicRange = obj.optString("dynamic_range").takeIf { it.isNotEmpty() },
            formatNote = fmtNote,
            languagePref = obj.optInt("language_preference", -1),
            isDrc = fmtNote?.contains("DRC", ignoreCase = true) == true,
            headers = headersMap,
            cookies = obj.optString("cookies").takeIf { it.isNotEmpty() },
            hasDrm = false,
        )
    }

    private fun computeQualities(
        formats: List<RawFormat>,
        durationSec: Double,
        pageUrl: String,
        referer: String?,
        userAgent: String?,
        pageCookies: String?,
    ): List<PlayerQualityOption> {
        val out = mutableListOf<PlayerQualityOption>()
        val bestAudio = pickBestAudio(formats)
        val hasAudioOnly = formats.any { it.isAudioOnly }
        val buckets = formats.filter { it.hasVideo && it.height <= MAX_HEIGHT }
            .groupBy { it.height to it.isHdr }
        val sortedKeys = buckets.keys.sortedWith(
            compareByDescending<Pair<Int, Boolean>> { it.first }
                .thenByDescending { it.second },
        )

        for (key in sortedKeys) {
            val candidates = buckets[key].orEmpty()
            val best = pickBestForBucket(candidates, hasAudioOnly) ?: continue
            val pairAudio = if (best.isMuxed || best.isHls) null else bestAudio
            val mergedHeaders = buildStreamHeaders(best, pairAudio, pageUrl, referer, userAgent, pageCookies)
            val option = buildVideoOption(best, pairAudio, durationSec, mergedHeaders)
            out.add(option)
        }

        if (bestAudio != null) {
            val audioHeaders = buildStreamHeaders(bestAudio, null, pageUrl, referer, userAgent, pageCookies)
            val audioSize = estimateSize(bestAudio, durationSec)
            val audioNote = buildList {
                audioCodecLabel(bestAudio.acodec)?.let { add(it) }
                if (bestAudio.abr > 0) add("${bestAudio.abr.roundToInt()} kbps")
                if (audioSize > 0L) add("~${humanSize(audioSize)}")
            }.joinToString(" · ")
            out.add(
                PlayerQualityOption(
                    id = "audio:${bestAudio.formatId}",
                    label = "Audio only",
                    subLabel = audioNote,
                    kind = if (bestAudio.isHls) PlayerStreamKind.HLS else PlayerStreamKind.DIRECT,
                    videoUrl = bestAudio.url,
                    headers = audioHeaders,
                    formatId = bestAudio.formatId,
                    bitrateBps = (bestAudio.abr * KILOBYTE).toLong(),
                    isAudioOnly = true,
                ),
            )
        }
        return out
    }

    private fun pickBestForBucket(candidates: List<RawFormat>, hasAudioOnly: Boolean): RawFormat? =
        candidates.minWithOrNull(
            compareByDescending<RawFormat> { it.fps.roundToInt() }
                .thenBy { videoCodecRank(it.vcodec, it.isHdr) }
                .thenBy { it.isMuxed && hasAudioOnly }
                .thenByDescending { it.isProgressiveHttp }
                .thenByDescending { it.tbr },
        )

    private fun pickBestAudio(formats: List<RawFormat>): RawFormat? =
        formats.filter { it.isAudioOnly }
            .minWithOrNull(
                compareByDescending<RawFormat> { it.languagePref }
                    .thenBy { it.isDrc }
                    .thenBy { audioCodecRank(it.acodec) }
                    .thenByDescending { it.isProgressiveHttp }
                    .thenByDescending { it.abr.takeIf { v -> v > 0 } ?: it.tbr },
            )

    private fun buildVideoOption(
        best: RawFormat,
        pairAudio: RawFormat?,
        durationSec: Double,
        headers: Map<String, String>,
    ): PlayerQualityOption {
        val label = buildQualityLabel(best)
        val estBytes = estimateSize(best, durationSec) + (pairAudio?.let { estimateSize(it, durationSec) } ?: 0L)
        val details = buildList {
            videoCodecLabel(best.vcodec)?.let { add(it) }
            if (best.isHdr) add("HDR")
            if (best.isHls) add("HLS")
            if (estBytes > 0L) add("~${humanSize(estBytes)}")
        }.joinToString(" · ")
        val kind = when {
            best.isHls -> PlayerStreamKind.HLS
            best.isDash && pairAudio == null -> PlayerStreamKind.DASH
            pairAudio != null -> PlayerStreamKind.YTDLP_MERGED
            else -> PlayerStreamKind.YTDLP_MUXED
        }
        val formatExpr = if (pairAudio != null) "${best.formatId}+${pairAudio.formatId}" else best.formatId
        return PlayerQualityOption(
            id = "yt:${best.formatId}:${pairAudio?.formatId.orEmpty()}",
            label = label,
            subLabel = details,
            kind = kind,
            videoUrl = best.url,
            audioUrl = pairAudio?.url,
            headers = headers,
            formatId = formatExpr,
            height = best.height,
            bitrateBps = ((best.tbr.takeIf { it > 0 } ?: best.vbr) * KILOBYTE).toLong(),
        )
    }

    private fun buildQualityLabel(f: RawFormat): String {
        val note = f.formatNote
        if (!note.isNullOrEmpty() && looksLikeResolutionLabel(note)) {
            return note
        }
        if (f.height > 0) {
            val fpsPart = if (f.fps > FPS_HIGH_THRESHOLD) "${f.fps.roundToInt()}" else ""
            return "${f.height}p$fpsPart"
        }
        return note?.takeIf { it.isNotEmpty() } ?: "Auto"
    }

    private fun looksLikeResolutionLabel(s: String): Boolean {
        val p = s.indexOf('p')
        if (p <= 0) return false
        return s.substring(0, p).all { it.isDigit() } && s.substring(p + 1).all { it.isDigit() }
    }

    private fun buildStreamHeaders(
        fmt: RawFormat,
        pairAudio: RawFormat?,
        pageUrl: String,
        referer: String?,
        userAgent: String?,
        pageCookies: String?,
    ): Map<String, String> {
        val out = LinkedHashMap<String, String>(fmt.headers)
        pairAudio?.headers?.forEach { (k, v) -> out.putIfAbsent(k, v) }
        if (out.keys.none { it.equals("Cookie", ignoreCase = true) }) {
            val cookie = fmt.cookies?.let { parseCookieAttributes(it) }
                ?: pageCookies?.takeIf { cookiesMayGo(pageUrl, fmt.url) }
            if (!cookie.isNullOrEmpty()) out["Cookie"] = cookie
        }
        if (out.keys.none { it.equals("Referer", ignoreCase = true) } && !referer.isNullOrBlank()) {
            out["Referer"] = referer
        }
        if (out.keys.none { it.equals("User-Agent", ignoreCase = true) } &&
            !isYouTube(pageUrl) && !userAgent.isNullOrBlank()
        ) {
            out["User-Agent"] = userAgent
        }
        return out
    }

    private fun parseCookieAttributes(raw: String): String? {
        val attrs = setOf("domain", "path", "expires", "max-age", "secure", "httponly", "samesite", "version")
        val pairs = raw.split(';')
            .map { it.trim() }
            .filter { it.contains('=') }
            .mapNotNull { part ->
                val eq = part.indexOf('=')
                val k = part.substring(0, eq).trim()
                val v = part.substring(eq + 1).trim()
                if (k.lowercase(Locale.US) in attrs) null else "$k=$v"
            }
        return if (pairs.isNotEmpty()) pairs.joinToString("; ") else null
    }

    private fun parseSubtitles(root: JSONObject): List<PlayerSubtitleOption> {
        val out = mutableListOf<PlayerSubtitleOption>()
        collectSubMap(root.optJSONObject("subtitles"), auto = false, out = out)
        if (out.size < MAX_SUBTITLE_TRACKS) {
            collectSubMap(root.optJSONObject("automatic_captions"), auto = true, out = out)
        }
        return out.take(MAX_SUBTITLE_TRACKS)
    }

    private fun collectSubMap(
        map: JSONObject?,
        auto: Boolean,
        out: MutableList<PlayerSubtitleOption>,
    ) {
        if (map == null) return
        val keys = map.keys()
        while (keys.hasNext() && out.size < MAX_SUBTITLE_TRACKS) {
            val lang = keys.next()
            if (auto && !lang.startsWith("en", ignoreCase = true) && !lang.endsWith("-orig")) continue
            val tracks = map.optJSONArray(lang) ?: continue
            val picked = pickSubtitleTrack(tracks) ?: continue
            val ext = picked.optString("ext").lowercase(Locale.US)
            val subUrl = picked.optString("url")
            if (subUrl.isEmpty()) continue
            val mime = if (ext == "srt") "application/x-subrip" else "text/vtt"
            val name = picked.optString("name").ifEmpty { lang }
            val label = if (auto) "$name (Auto)" else name
            out.add(
                PlayerSubtitleOption(
                    id = "sub:${if (auto) "auto" else "man"}:$lang",
                    label = label,
                    language = lang,
                    url = subUrl,
                    mimeType = mime,
                ),
            )
        }
    }

    private fun pickSubtitleTrack(tracks: JSONArray): JSONObject? {
        var srt: JSONObject? = null
        for (i in 0 until tracks.length()) {
            val item = tracks.optJSONObject(i) ?: continue
            val ext = item.optString("ext").lowercase(Locale.US)
            if (ext == "vtt") return item
            if (ext == "srt" && srt == null) srt = item
        }
        return srt
    }

    private fun estimateSize(f: RawFormat, durationSec: Double): Long {
        if (f.filesize > 0L) return f.filesize
        val rate = f.tbr.takeIf { it > 0.0 } ?: f.vbr.takeIf { it > 0.0 } ?: f.abr
        if (rate > 0.0 && durationSec > 0.0) {
            return ((rate * KILOBYTE / BITS_PER_BYTE) * durationSec).toLong()
        }
        return 0L
    }

    private fun videoCodecRank(vcodec: String?, hdr: Boolean): Int {
        val c = vcodec?.lowercase(Locale.US) ?: return CODEC_RANK_UNKNOWN
        return when {
            c.startsWith("avc") || c.startsWith("h264") ->
                if (hdr) CODEC_RANK_FALLBACK else CODEC_RANK_PREFERRED
            c.startsWith("hev") || c.startsWith("hvc") || c.startsWith("h265") -> CODEC_RANK_SECONDARY
            c.startsWith("vp09") || c.startsWith("vp9") -> CODEC_RANK_TERTIARY
            c.startsWith("av01") || c == "av1" ->
                if (hdr) CODEC_RANK_PREFERRED else CODEC_RANK_FALLBACK
            c.startsWith("vp8") -> CODEC_RANK_REJECTED
            else -> CODEC_RANK_UNKNOWN
        }
    }

    private fun audioCodecRank(acodec: String?): Int {
        val c = acodec?.lowercase(Locale.US) ?: return CODEC_RANK_UNKNOWN
        return when {
            c.startsWith("mp4a") || c == "aac" -> CODEC_RANK_PREFERRED
            c.startsWith("opus") -> CODEC_RANK_SECONDARY
            c == "mp3" -> CODEC_RANK_TERTIARY
            c.startsWith("flac") || c.startsWith("vorbis") -> CODEC_RANK_FALLBACK
            else -> CODEC_RANK_UNKNOWN
        }
    }

    private fun videoCodecLabel(vcodec: String?): String? {
        val c = vcodec?.lowercase(Locale.US) ?: return null
        return when {
            c.startsWith("avc") || c.startsWith("h264") -> "H.264"
            c.startsWith("hev") || c.startsWith("hvc") || c.startsWith("h265") -> "HEVC"
            c.startsWith("vp09") || c.startsWith("vp9") -> "VP9"
            c.startsWith("av01") || c == "av1" -> "AV1"
            else -> null
        }
    }

    private fun audioCodecLabel(acodec: String?): String? {
        val c = acodec?.lowercase(Locale.US) ?: return null
        return when {
            c.startsWith("mp4a") || c == "aac" -> "AAC"
            c.startsWith("opus") -> "Opus"
            c == "mp3" -> "MP3"
            c.startsWith("flac") -> "FLAC"
            else -> null
        }
    }

    private fun humanSize(bytes: Long): String {
        val units = arrayOf("B", "KB", "MB", "GB", "TB")
        var value = bytes.toDouble()
        var idx = 0
        while (value >= BYTES_UNIT_THRESHOLD && idx < units.lastIndex) {
            value /= BYTES_UNIT_THRESHOLD
            idx++
        }
        return if (idx == 0 || value >= 100.0) {
            "${value.roundToInt()} ${units[idx]}"
        } else {
            String.format(Locale.US, "%.1f %s", value, units[idx])
        }
    }

    private fun cacheKey(url: String, cookies: String?): String {
        val hasCookie = if (cookies.isNullOrBlank()) "0" else "1"
        return "$url|$hasCookie"
    }

    /**
     * Returns true when [url] belongs to YouTube or youtu.be.
     */
    fun isYouTube(url: String): Boolean {
        val host = runCatching { Uri.parse(url).host?.lowercase(Locale.US) }.getOrNull() ?: return false
        return host == "youtu.be" || host.endsWith("youtube.com") || host.endsWith("youtube-nocookie.com")
    }

    private fun isPublicPageOnly(url: String): Boolean {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        val path = uri.path ?: return false
        val isLinkedIn = host == "linkedin.com" || host.endsWith(".linkedin.com")
        return isLinkedIn && path.length > LINKEDIN_MIN_PATH_LEN &&
            (path.startsWith("/posts/") || path.startsWith("/feed/update/"))
    }

    private fun cookiesMayGo(ownerUrl: String, targetUrl: String): Boolean {
        val owner = runCatching { Uri.parse(ownerUrl) }.getOrNull() ?: return false
        val target = runCatching { Uri.parse(targetUrl) }.getOrNull() ?: return false
        val oh = owner.host?.lowercase(Locale.US) ?: return false
        val th = target.host?.lowercase(Locale.US) ?: return false
        val sameSite = oh == th || baseDomain(oh) == baseDomain(th)
        val ownerSecure = owner.scheme.equals("https", ignoreCase = true)
        val targetSecure = target.scheme.equals("https", ignoreCase = true)
        return sameSite && (targetSecure || !ownerSecure)
    }

    private fun baseDomain(host: String): String {
        val parts = host.trimEnd('.').split('.')
        return if (parts.size >= 2) "${parts[parts.size - 2]}.${parts.last()}" else host
    }

    private fun isRejectedSession(error: String?): Boolean {
        val m = error?.lowercase(Locale.US) ?: return false
        return m.contains("sign in") || m.contains("cookies") ||
            m.contains("bot") || m.contains("403")
    }

    private fun readableProbeError(raw: String): String {
        val m = raw.lowercase(Locale.US)
        return when {
            m.contains("login") || m.contains("sign in") || m.contains("authwall") ->
                "Sign in on this site in Nova Browser and try again."
            m.contains("unsupported url") ->
                "No standalone video stream found on this page."
            m.contains("private") || m.contains("unavailable") || m.contains("removed") ->
                "This video is private or unavailable."
            m.contains("unable to extract") ->
                "Could not extract video stream from this page."
            else -> raw.lineSequence()
                .lastOrNull { it.trimStart().startsWith("ERROR") }
                ?.removePrefix("ERROR:")
                ?.trim()
                ?.take(ERROR_PREVIEW_LEN)
                ?: raw.trim().take(ERROR_PREVIEW_LEN).ifEmpty { "Could not load video." }
        }
    }
}
