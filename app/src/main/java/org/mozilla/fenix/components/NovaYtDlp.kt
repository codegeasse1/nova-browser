/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.components

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import mozilla.components.browser.state.action.DownloadAction
import mozilla.components.browser.state.state.content.DownloadState
import mozilla.components.concept.engine.EngineSession
import mozilla.components.concept.engine.webextension.MessageHandler
import mozilla.components.concept.engine.webextension.WebExtension
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.fenix.components.player.NovaPlayerStore
import org.mozilla.fenix.components.player.NovaVideoExtractor
import org.mozilla.fenix.components.player.NovaVideoPlayerActivity
import org.mozilla.fenix.components.player.PlayerQualityOption
import org.mozilla.fenix.components.player.PlayerStreamKind
import org.mozilla.fenix.ext.components
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Nova: native bridge for the bundled Nova Video Downloader extension.
 *
 * The extension alone can only download what the page exposes as a plain media
 * file or a HLS/DASH manifest. This bridge gives it a second path: the page URL
 * is handed to a bundled `yt-dlp` (via the youtubedl-android library), which
 * extracts the media itself, runs inside [NovaYtDlpService], and mirrors live
 * progress and completion into Fenix's Downloads list.
 */
object NovaYtDlp {

    /** Name the extension uses in `runtime.sendNativeMessage` / `connectNative`. */
    const val NATIVE_APP = "novaVideoYtdlp"

    private const val STORE_ID_PREFIX = "nova-ytdlp-"
    private const val CHANNEL_ID = "nova_downloads"
    private const val CHANNEL_NAME = "Downloads"
    private const val PREFERENCES_NAME = "NovaVideoDownloader"
    private const val KEY_LAST_UPDATE = "novaYtDlpLastUpdate"
    private const val UPDATE_INTERVAL_MS = 7L * 24L * 60L * 60L * 1000L
    private const val JOB_TTL_MS = 10L * 60L * 1000L
    private const val MAX_CONCURRENT_DOWNLOADS = 3

    private val mainHandler = Handler(Looper.getMainLooper())

    /** Matches the size + speed chunk of a yt-dlp progress line. */
    private val sizeSpeed = Regex("""of\s+~?\s*([\d.]+\s*[KMGT]?i?B)(?:\s+at\s+([^\s]+/s))?""")
    private val etaPattern = Regex("""ETA\s+(\d+(?::\d+)+|\d+)""")

    private val initExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "nova-ytdlp-init")
    }
    private val downloadExecutor = Executors.newFixedThreadPool(MAX_CONCURRENT_DOWNLOADS) { runnable ->
        Thread(runnable, "nova-ytdlp-dl")
    }
    private val initLock = Any()
    private val jobs = ConcurrentHashMap<String, DownloadJob>()
    private val notificationIds = AtomicInteger(4200)
    private val activeCount = AtomicInteger(0)
    private val registered = AtomicBoolean(false)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var ready = false

    @Volatile
    private var lastError: String? = null

    private class DownloadJob(
        val id: String,
        val storeId: String,
        val url: String,
        val displayTitle: String,
        val isPrivate: Boolean,
        val notificationId: Int,
    ) {
        @Volatile var state: String = "running"
        @Volatile var progress: Float = 0f
        @Volatile var message: String = ""
        @Volatile var filename: String = ""
        @Volatile var contentType: String = "video/mp4"
        @Volatile var totalBytes: Long = 0L
        @Volatile var error: String? = null
        @Volatile var processId: String? = null
        @Volatile var canceled: Boolean = false
        @Volatile var lastNotify: Long = 0L
        @Volatile var lastStoreSync: Long = 0L
    }

    /**
     * Prepares the bundled yt-dlp/ffmpeg binaries off the main thread. Safe to
     * call on every launch: after the first run the binaries are already
     * extracted, so this is cheap.
     */
    fun init(context: Context) {
        appContext = context.applicationContext
        initExecutor.execute {
            ensureInitialized(context.applicationContext)
            Thread { maybeUpdate(context.applicationContext) }.start()
        }
    }

    /**
     * Hooks the bridge up to the installed extension. Idempotent - the engine
     * only allows one handler per name, and install is re-run on every launch.
     */
    fun registerHandler(extension: WebExtension) {
        if (!registered.compareAndSet(false, true)) return
        registerOnMain(extension, 0)
    }

    private fun registerOnMain(extension: WebExtension, attempt: Int) {
        mainHandler.post {
            try {
                extension.registerBackgroundMessageHandler(NATIVE_APP, handler)
                appContext?.let { NovaDebugLog.log(it, "Nova yt-dlp bridge registered") }
            } catch (e: Throwable) {
                if (attempt < 30) {
                    val delay = minOf(3000L, 400L * (attempt + 1))
                    mainHandler.postDelayed({ registerOnMain(extension, attempt + 1) }, delay)
                } else {
                    registered.set(false)
                    appContext?.let { NovaDebugLog.log(it, "Nova yt-dlp bridge registration failed: ${e.message}") }
                }
            }
        }
    }

    /**
     * Ensures the bundled yt-dlp and ffmpeg binaries are initialized.
     */
    fun ensureReady(context: Context): Boolean = ensureInitialized(context.applicationContext)

    private fun ensureInitialized(ctx: Context): Boolean {
        if (ready) return true
        synchronized(initLock) {
            if (ready) return true
            return try {
                YoutubeDL.getInstance().init(ctx)
                FFmpeg.getInstance().init(ctx)
                ready = true
                lastError = null
                NovaDebugLog.log(ctx, "Nova yt-dlp ready (${YoutubeDL.versionName(ctx) ?: "unknown"})")
                true
            } catch (e: Throwable) {
                lastError = e.message ?: e.toString()
                NovaDebugLog.log(ctx, "Nova yt-dlp init failed: $lastError")
                false
            }
        }
    }

    /*
     * yt-dlp itself is what breaks when a site changes, so refresh the bundled
     * binary from the official release feed about once a week.
     */
    private fun maybeUpdate(ctx: Context) {
        try {
            if (!ensureInitialized(ctx)) return
            val prefs = ctx.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
            val last = prefs.getLong(KEY_LAST_UPDATE, 0L)
            if (System.currentTimeMillis() - last < UPDATE_INTERVAL_MS) return
            YoutubeDL.getInstance().updateYoutubeDL(ctx)
            prefs.edit().putLong(KEY_LAST_UPDATE, System.currentTimeMillis()).apply()
            NovaDebugLog.log(ctx, "Nova yt-dlp updated to ${YoutubeDL.versionName(ctx) ?: "unknown"}")
        } catch (e: Throwable) {
            NovaDebugLog.log(ctx, "Nova yt-dlp update failed: ${e.message}")
        }
    }

    private val handler: MessageHandler = object : MessageHandler {
        override fun onMessage(message: Any, source: EngineSession?): Any? {
            val json = toJson(message) ?: return error("Unsupported message")
            return try {
                when (json.optString("action")) {
                    "ping" -> ping()
                    "prefs" -> prefs()
                    "preExtract" -> preExtract(json)
                    "openPlayer" -> openPlayer(json)
                    "start" -> start(json)
                    "status" -> status(json)
                    "cancel" -> cancel(json)
                    "list" -> list()
                    "directDownload" -> directDownload(json)
                    else -> error("Unknown action")
                }
            } catch (e: Throwable) {
                error(e.message ?: e.toString())
            }
        }
    }

    private fun toJson(message: Any): JSONObject? = when (message) {
        is JSONObject -> message
        is String -> try {
            JSONObject(message)
        } catch (e: Throwable) {
            null
        }
        else -> null
    }

    private fun error(message: String) = JSONObject().put("ok", false).put("error", message)

    private fun ping(): JSONObject {
        val out = JSONObject().put("ok", true).put("ready", ready)
        appContext?.let { out.put("version", YoutubeDL.versionName(it) ?: "") }
        if (!ready && lastError != null) out.put("error", lastError)
        return out
    }

    private fun prefs(): JSONObject {
        val ctx = appContext
        val out = JSONObject().put("ok", true)
        out.put("downloader", ctx?.let { NovaVideoDownloader.isEnabled(it) } ?: true)
        return out
    }

    private fun sanitizeBaseTitle(raw: String): String {
        val cleaned = raw
            .replace(Regex("""[\\/:*?"<>|\r\n\t]+"""), " ")
            .replace(Regex("""\s+"""), " ")
            .trim()
            .take(80)
        return cleaned.ifEmpty { "video" }
    }

    private fun directDownload(json: JSONObject): JSONObject {
        val url = json.optString("url").trim()
        if (url.isEmpty() || (!url.startsWith("http://") && !url.startsWith("https://"))) {
            return error("Unsupported direct URL")
        }
        val ctx = appContext ?: return error("Not ready")
        val filename = json.optString("filename").trim().ifEmpty { "video.mp4" }
        val contentType = json.optString("contentType").trim().ifEmpty { mimeOf(filename) }
        val referrer = json.optString("referrer").trim().ifEmpty { null }
        val isPrivate = json.optBoolean("private", false)

        val download = DownloadState(
            url = url,
            fileName = filename,
            contentType = contentType,
            status = DownloadState.Status.INITIATED,
            referrerUrl = referrer,
            skipConfirmation = true,
            private = isPrivate,
        )
        mainHandler.post {
            try {
                ctx.components.core.store.dispatch(DownloadAction.AddDownloadAction(download))
            } catch (_: Throwable) {
            }
        }
        return JSONObject().put("ok", true).put("id", download.id)
    }

    private fun preExtract(json: JSONObject): JSONObject {
        val ctx = appContext ?: return error("Not ready")
        val targetUrl = json.optString("targetUrl").trim().ifEmpty { json.optString("pageUrl").trim() }
        if (targetUrl.isEmpty()) return error("Missing targetUrl")
        val cookies = json.optString("cookies").trim().ifEmpty { null }
        val userAgent = json.optString("userAgent").trim().ifEmpty { null }
        val referer = json.optString("referer").trim().ifEmpty { null }
        NovaVideoExtractor.preExtract(ctx, targetUrl, cookies, userAgent, referer)
        return JSONObject().put("ok", true)
    }

    private fun openPlayer(json: JSONObject): JSONObject {
        val ctx = appContext ?: return error("Not ready")
        val pageUrl = json.optString("pageUrl").trim()
        val targetUrl = json.optString("targetUrl").trim().ifEmpty { pageUrl }
        val title = json.optString("title").trim().ifEmpty { "Video" }
        val userAgent = json.optString("userAgent").trim()
        val referer = json.optString("referer").trim().ifEmpty { pageUrl.ifEmpty { null } }
        val cookies = json.optString("cookies").trim().ifEmpty { null }
        val isPrivate = json.optBoolean("private", false)
        val isVideoSite = json.optBoolean("isVideoSite", false)
        val shouldProbeYtdlp = json.optBoolean("shouldProbeYtdlp", false)
        val initialStreams = parsePlayerStreams(json.optJSONArray("streams"))

        val sessionId = NovaPlayerStore.create(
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
        mainHandler.post {
            val intent = Intent(ctx, NovaVideoPlayerActivity::class.java).apply {
                putExtra(NovaVideoPlayerActivity.EXTRA_SESSION_ID, sessionId)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(intent)
        }
        return JSONObject().put("ok", true).put("sessionId", sessionId)
    }

    private fun parsePlayerStreams(arr: JSONArray?): List<PlayerQualityOption> {
        if (arr == null) return emptyList()
        val out = mutableListOf<PlayerQualityOption>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val url = obj.optString("url").trim()
            if (!url.startsWith("http://") && !url.startsWith("https://")) continue
            val kindStr = obj.optString("kind", "video").lowercase()
            val kind = when (kindStr) {
                "hls" -> PlayerStreamKind.HLS
                "dash" -> PlayerStreamKind.DASH
                else -> PlayerStreamKind.DIRECT
            }
            val headers = mutableMapOf<String, String>()
            val hdrObj = obj.optJSONObject("headers")
            if (hdrObj != null) {
                val keys = hdrObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    val v = hdrObj.optString(k)
                    if (v.isNotEmpty()) headers[k] = v
                }
            }
            val label = obj.optString("label").ifEmpty { "Auto" }
            val detail = obj.optString("detail")
            val height = obj.optInt("height", 0)
            val bitrate = obj.optLong("bitrate", 0L)
            val isAudio = obj.optBoolean("isAudioOnly", false)
            out.add(
                PlayerQualityOption(
                    id = obj.optString("id").ifEmpty { "stream:$i" },
                    label = label,
                    subLabel = detail,
                    kind = kind,
                    videoUrl = url,
                    headers = headers,
                    height = height,
                    bitrateBps = bitrate,
                    isAudioOnly = isAudio,
                ),
            )
        }
        return out
    }

    private fun start(json: JSONObject): JSONObject {
        val url = json.optString("url").trim()
        if (url.isEmpty()) return error("Missing url")
        val audioOnly = json.optBoolean("audioOnly", false)
        val rawTitle = json.optString("title", "").trim()
        val isPrivate = json.optBoolean("private", false)
        val formatId = json.optString("formatId").trim().ifEmpty { null }
        val cookies = json.optString("cookies").trim().ifEmpty { null }
        val referer = json.optString("referer").trim().ifEmpty { null }
        val userAgent = json.optString("userAgent").trim().ifEmpty { null }
        val id = startDownloadInternal(
            url = url,
            title = rawTitle,
            audioOnly = audioOnly,
            isPrivate = isPrivate,
            formatId = formatId,
            cookies = cookies,
            referer = referer,
            userAgent = userAgent,
        ) ?: return error("Not ready")
        return JSONObject().put("ok", true).put("id", id)
    }

    /**
     * Starts a background yt-dlp download with optional format selection and browser
     * context (cookies, referer, user-agent). Used by both the extension and the
     * built-in video player.
     */
    fun startDownloadInternal(
        url: String,
        title: String,
        audioOnly: Boolean = false,
        isPrivate: Boolean = false,
        formatId: String? = null,
        cookies: String? = null,
        referer: String? = null,
        userAgent: String? = null,
    ): String? {
        val ctx = appContext ?: return null
        val id = UUID.randomUUID().toString()
        val storeId = STORE_ID_PREFIX + id
        val ext = if (audioOnly) "mp3" else "mp4"
        val initialFileName = "${sanitizeBaseTitle(title)}.$ext"
        val job = DownloadJob(
            id = id,
            storeId = storeId,
            url = url,
            displayTitle = title.ifEmpty { initialFileName },
            isPrivate = isPrivate,
            notificationId = notificationIds.incrementAndGet(),
        ).apply {
            filename = initialFileName
            contentType = if (audioOnly) "audio/mpeg" else "video/mp4"
            message = "Starting\u2026"
        }
        jobs[id] = job
        activeCount.incrementAndGet()

        NovaYtDlpService.startOrUpdate(ctx, "Starting download\u2026", job.displayTitle, -1)
        post(ctx, job, builder(ctx, job, "Starting download\u2026", ongoing = true).build())
        dispatchAddDownload(ctx, job)

        downloadExecutor.execute {
            runJob(ctx, id, job, url, audioOnly, formatId, cookies, referer, userAgent)
        }
        return id
    }

    /**
     * Queues a direct HTTP file download into Fenix's standard download manager.
     */
    fun enqueueDirectDownload(
        context: Context,
        url: String,
        filename: String,
        contentType: String,
        referrer: String?,
        isPrivate: Boolean,
    ): String {
        val download = DownloadState(
            url = url,
            fileName = filename,
            contentType = contentType.ifEmpty { mimeOf(filename) },
            status = DownloadState.Status.INITIATED,
            referrerUrl = referrer,
            skipConfirmation = true,
            private = isPrivate,
        )
        mainHandler.post {
            try {
                context.applicationContext.components.core.store.dispatch(
                    DownloadAction.AddDownloadAction(download),
                )
            } catch (_: Throwable) {
            }
        }
        return download.id
    }

    /**
     * Returns a lightweight status snapshot for an active download job by [jobId].
     */
    fun getJobSnapshot(jobId: String): Triple<String, Float, String>? {
        val job = jobs[jobId] ?: return null
        return Triple(job.state, job.progress, job.message)
    }

    /**
     * Cancels a running download job by its [jobId].
     */
    fun cancelJobById(jobId: String) {
        val job = jobs[jobId] ?: return
        cancelJob(job)
        appContext?.let { dispatchUpdateDownload(it, job, DownloadState.Status.CANCELLED) }
    }

    private fun status(json: JSONObject): JSONObject {
        val job = jobs[json.optString("id")] ?: return error("Unknown job")
        val out = JSONObject()
            .put("ok", true)
            .put("url", job.url)
            .put("state", job.state)
            .put("progress", job.progress.toDouble())
            .put("message", job.message)
        if (job.filename.isNotEmpty()) out.put("filename", job.filename)
        job.error?.let { out.put("error", it) }
        return out
    }

    private fun cancel(json: JSONObject): JSONObject {
        val job = jobs[json.optString("id")] ?: return error("Unknown job")
        cancelJob(job)
        return JSONObject().put("ok", true)
    }

    /** Called from Fenix's Downloads screen when the user cancels a `nova-ytdlp-*` entry. */
    fun cancelByDownloadId(downloadId: String) {
        val id = downloadId.removePrefix(STORE_ID_PREFIX)
        val job = jobs[id] ?: return
        cancelJob(job)
        appContext?.let { dispatchUpdateDownload(it, job, DownloadState.Status.CANCELLED) }
    }

    private fun cancelJob(job: DownloadJob) {
        job.canceled = true
        job.message = "Cancelling\u2026"
        job.processId?.let {
            try {
                YoutubeDL.getInstance().destroyProcessById(it)
            } catch (_: Throwable) {
            }
        }
    }

    /**
     * Every job the bridge currently knows about. The extension uses this to
     * re-attach to downloads after its UI was closed/reopened.
     */
    private fun list(): JSONObject {
        val array = org.json.JSONArray()
        for (job in jobs.values) {
            val item = JSONObject()
                .put("id", job.id)
                .put("url", job.url)
                .put("state", job.state)
                .put("progress", job.progress.toDouble())
                .put("message", job.message)
            if (job.filename.isNotEmpty()) item.put("filename", job.filename)
            job.error?.let { item.put("error", it) }
            array.put(item)
        }
        return JSONObject().put("ok", true).put("jobs", array)
    }

    private fun scheduleCleanup(job: DownloadJob) {
        mainHandler.postDelayed({ jobs.remove(job.id) }, JOB_TTL_MS)
    }

    private fun onJobFinished(ctx: Context) {
        if (activeCount.decrementAndGet() <= 0) {
            activeCount.set(0)
            NovaYtDlpService.stop(ctx)
        }
    }

    private fun runJob(
        ctx: Context,
        id: String,
        job: DownloadJob,
        url: String,
        audioOnly: Boolean,
        formatId: String? = null,
        cookies: String? = null,
        referer: String? = null,
        userAgent: String? = null,
    ) {
        if (!ensureInitialized(ctx)) {
            job.state = "error"
            job.error = lastError ?: "The downloader could not initialize."
            job.message = job.error ?: "Download failed"
            cancelNotification(ctx, job)
            dispatchUpdateDownload(ctx, job, DownloadState.Status.FAILED)
            onJobFinished(ctx)
            scheduleCleanup(job)
            return
        }
        val baseDir = ctx.getExternalFilesDir(null) ?: ctx.filesDir
        val outDir = File(File(baseDir, "nova-ytdlp"), id)
        outDir.mkdirs()
        val cookieFile = NovaVideoExtractor.writeTempCookieFile(ctx, url, cookies)
        try {
            job.message = "Preparing\u2026"
            publishProgress(ctx, job, "Preparing\u2026")

            val request = YoutubeDLRequest(url)
            request.addOption("--no-playlist")
            request.addOption("--no-mtime")
            request.addOption("--newline")
            request.addOption("--restrict-filenames")
            if (cookieFile != null) {
                request.addOption("--cookies", cookieFile.absolutePath)
            }
            if (!referer.isNullOrBlank()) {
                request.addOption("--add-headers", "Referer:$referer")
            }
            if (!NovaVideoExtractor.isYouTube(url) && !userAgent.isNullOrBlank()) {
                request.addOption("--add-headers", "User-Agent:$userAgent")
            }
            if (audioOnly) {
                request.addOption("-f", "bestaudio[ext=m4a]/bestaudio/best")
                request.addOption("-x")
                request.addOption("--audio-format", "mp3")
                request.addOption("--audio-quality", "0")
            } else if (!formatId.isNullOrBlank() && formatId != "best") {
                request.addOption("-f", formatId)
                request.addOption("--merge-output-format", "mp4")
                request.addOption("--postprocessor-args", "Merger:-movflags +faststart")
            } else {
                request.addOption(
                    "-f",
                    "bv*[vcodec^=avc1]+ba[acodec^=mp4a]/b[vcodec^=avc1][acodec^=mp4a]/b[ext=mp4]/b",
                )
                request.addOption("-S", "vcodec:h264,acodec:aac,res:1080")
                request.addOption("--merge-output-format", "mp4")
                request.addOption("--postprocessor-args", "Merger:-movflags +faststart")
            }
            request.addOption("-o", File(outDir, "%(title).120B [%(id)s].%(ext)s").absolutePath)

            val processId = "nova-ytdlp-$id"
            job.processId = processId
            YoutubeDL.getInstance().execute(request, processId) { progress, eta, line ->
                if (job.canceled) return@execute
                val ratio = when {
                    progress < 0f -> 0f
                    progress > 1f -> progress / 100f
                    else -> progress
                }.coerceIn(0f, 1f)
                job.progress = ratio
                parseTotalBytes(line)?.let { if (it > job.totalBytes) job.totalBytes = it }
                job.message = describeProgress(ratio, eta, line) ?: job.message
                publishProgress(ctx, job, job.message)
                throttledStoreUpdate(ctx, job, DownloadState.Status.DOWNLOADING)
            }
            job.processId = null

            if (job.canceled) {
                job.state = "canceled"
                job.message = "Canceled"
                cancelNotification(ctx, job)
                dispatchUpdateDownload(ctx, job, DownloadState.Status.CANCELLED)
                cleanup(outDir)
                onJobFinished(ctx)
                scheduleCleanup(job)
                return
            }

            val produced = outDir.listFiles()
                ?.filter { it.isFile && !it.name.endsWith(".part") }
                ?.maxByOrNull { it.length() }
            if (produced == null) {
                job.state = "error"
                job.error = "The download finished but produced no file."
                cancelNotification(ctx, job)
                dispatchUpdateDownload(ctx, job, DownloadState.Status.FAILED)
                cleanup(outDir)
                onJobFinished(ctx)
                scheduleCleanup(job)
                return
            }

            job.filename = produced.name
            job.totalBytes = produced.length()
            job.contentType = mimeOf(produced.name)
            job.progress = 1f
            job.message = "Saving\u2026"
            publishProgress(ctx, job, "Saving\u2026")

            val savedName = publish(ctx, produced)
            if (savedName != null) {
                job.filename = savedName
                job.message = "Saved to Downloads/$savedName"
            } else {
                job.message = "Saved to app storage: ${produced.name}"
            }
            job.state = "done"
            finishNotification(ctx, job)
            dispatchUpdateDownload(ctx, job, DownloadState.Status.COMPLETED)
            cleanup(outDir)
            cookieFile?.delete()
            onJobFinished(ctx)
            scheduleCleanup(job)
        } catch (e: Throwable) {
            job.processId = null
            if (job.canceled) {
                job.state = "canceled"
                job.message = "Canceled"
                cancelNotification(ctx, job)
                dispatchUpdateDownload(ctx, job, DownloadState.Status.CANCELLED)
            } else {
                job.state = "error"
                job.error = friendly(e)
                job.message = job.error ?: "Download failed"
                cancelNotification(ctx, job)
                dispatchUpdateDownload(ctx, job, DownloadState.Status.FAILED)
                NovaDebugLog.log(ctx, "Nova yt-dlp download failed: ${e.message}")
            }
            cleanup(outDir)
            cookieFile?.delete()
            onJobFinished(ctx)
            scheduleCleanup(job)
        }
    }

    /* ------------------------- BrowserStore sync ---------------------------- */

    private fun buildDownloadState(job: DownloadJob, status: DownloadState.Status): DownloadState {
        val total = job.totalBytes.takeIf { it > 0L } ?: 100L
        val copied = when (status) {
            DownloadState.Status.COMPLETED -> job.totalBytes.takeIf { it > 0L } ?: total
            else -> if (job.totalBytes > 0L) {
                (job.progress * job.totalBytes).toLong().coerceIn(0L, job.totalBytes)
            } else {
                (job.progress * 100f).toLong().coerceIn(0L, 100L)
            }
        }
        return DownloadState(
            id = job.storeId,
            url = job.url,
            fileName = job.filename.ifEmpty { job.displayTitle },
            contentType = job.contentType,
            contentLength = total,
            currentBytesCopied = copied,
            status = status,
            directoryPath = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS).path,
            skipConfirmation = true,
            private = job.isPrivate,
            notificationId = job.notificationId,
        )
    }

    private fun dispatchAddDownload(ctx: Context, job: DownloadJob) {
        val state = buildDownloadState(job, DownloadState.Status.DOWNLOADING)
        mainHandler.post {
            try {
                ctx.components.core.store.dispatch(DownloadAction.AddDownloadAction(state))
            } catch (_: Throwable) {
            }
        }
    }

    private fun dispatchUpdateDownload(ctx: Context, job: DownloadJob, status: DownloadState.Status) {
        val state = buildDownloadState(job, status)
        mainHandler.post {
            try {
                ctx.components.core.store.dispatch(DownloadAction.UpdateDownloadAction(state))
            } catch (_: Throwable) {
            }
        }
    }

    private fun throttledStoreUpdate(ctx: Context, job: DownloadJob, status: DownloadState.Status) {
        val now = System.currentTimeMillis()
        if (now - job.lastStoreSync < 800L) return
        job.lastStoreSync = now
        dispatchUpdateDownload(ctx, job, status)
    }

    private fun parseTotalBytes(line: String): Long? {
        val raw = sizeSpeed.find(line)?.groupValues?.getOrNull(1)?.trim() ?: return null
        val match = Regex("""^([\d.]+)\s*([KMGT]?)(i?B)$""", RegexOption.IGNORE_CASE).find(raw) ?: return null
        val num = match.groupValues[1].toDoubleOrNull() ?: return null
        val unit = match.groupValues[2].uppercase()
        val factor = when (unit) {
            "K" -> 1024.0
            "M" -> 1024.0 * 1024.0
            "G" -> 1024.0 * 1024.0 * 1024.0
            "T" -> 1024.0 * 1024.0 * 1024.0 * 1024.0
            else -> 1.0
        }
        return (num * factor).toLong()
    }

    /* --------------------------- progress text ------------------------------ */

    private fun describeProgress(ratio: Float, eta: Long, line: String): String? {
        val trimmed = line.trim()
        if (trimmed.isEmpty()) {
            return if (ratio > 0f) "Downloading ${(ratio * 100).toInt()}%" else null
        }
        if (ratio <= 0f && !trimmed.startsWith("[download]")) {
            val tag = trimmed.substringAfter('[', "").substringBefore(']')
            return when {
                tag.startsWith("Merger") -> "Merging video and audio\u2026"
                tag.startsWith("ExtractAudio") -> "Extracting audio\u2026"
                tag.startsWith("VideoConvertor") || tag.startsWith("VideoRemuxer") -> "Converting\u2026"
                tag.startsWith("Metadata") -> "Writing metadata\u2026"
                tag.startsWith("Fixup") -> "Finalising\u2026"
                else -> null
            }
        }
        val parts = mutableListOf("Downloading ${(ratio * 100).toInt()}%")
        sizeSpeed.find(trimmed)?.let { match ->
            match.groupValues[1].takeIf { it.isNotEmpty() }?.let { parts.add(it.trim()) }
            match.groupValues[2].takeIf { it.isNotEmpty() }?.let { parts.add(it.trim()) }
        }
        val seconds = if (eta > 0) {
            eta
        } else {
            etaPattern.find(trimmed)?.groupValues?.get(1)?.let { parseEta(it) } ?: 0L
        }
        if (seconds > 0) parts.add("ETA ${formatEta(seconds)}")
        return parts.joinToString(" \u00b7 ")
    }

    private fun parseEta(value: String): Long {
        val bits = value.split(":").mapNotNull { it.trim().toLongOrNull() }
        if (bits.isEmpty()) return 0L
        var seconds = 0L
        for (bit in bits) seconds = seconds * 60 + bit
        return seconds
    }

    private fun formatEta(seconds: Long): String {
        if (seconds < 60) return "${seconds}s"
        val minutes = seconds / 60
        val rest = seconds % 60
        return if (minutes < 60) "${minutes}m ${rest}s" else "${minutes / 60}h ${minutes % 60}m"
    }

    private fun friendly(e: Throwable): String {
        val raw = (e.message ?: e.toString()).trim()
        if (raw.isEmpty()) return "Download failed"
        val lines = raw.split("\n").map { it.trim() }.filter { it.isNotEmpty() }
        val line = lines.lastOrNull { it.startsWith("ERROR") } ?: lines.lastOrNull() ?: raw
        return if (line.length > 220) line.substring(0, 220) else line
    }

    private fun cleanup(dir: File) {
        try {
            dir.walkBottomUp().forEach { it.delete() }
        } catch (_: Throwable) {
        }
    }

    private fun publish(ctx: Context, file: File): String? {
        val name = file.name
        val mime = mimeOf(name)
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                publishQ(ctx, file, name, mime)
            } else {
                publishLegacy(ctx, file, name, mime)
            }
        } catch (e: Throwable) {
            NovaDebugLog.log(ctx, "Nova yt-dlp publish failed: ${e.message}")
            null
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun publishQ(ctx: Context, file: File, name: String, mime: String): String? {
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val resolver = ctx.contentResolver
        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
        try {
            val stream = resolver.openOutputStream(uri) ?: run {
                resolver.delete(uri, null, null)
                return null
            }
            stream.use { output ->
                file.inputStream().use { input -> input.copyTo(output) }
            }
            val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
            resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)
                    if (idx >= 0) return c.getString(idx) ?: name
                }
            }
            return name
        } catch (e: Throwable) {
            try {
                resolver.delete(uri, null, null)
            } catch (_: Throwable) {
            }
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private fun publishLegacy(ctx: Context, file: File, name: String, mime: String): String? {
        val downloads = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        if (!downloads.exists() && !downloads.mkdirs()) return null
        val dest = File(downloads, name)
        file.copyTo(dest, overwrite = true)
        try {
            MediaScannerConnection.scanFile(ctx, arrayOf(dest.absolutePath), arrayOf(mime), null)
        } catch (_: Throwable) {
        }
        return dest.name
    }

    private fun mimeOf(name: String): String =
        when (name.substringAfterLast('.', "").lowercase()) {
            "mp4", "m4v" -> "video/mp4"
            "webm" -> "video/webm"
            "mkv" -> "video/x-matroska"
            "mov" -> "video/quicktime"
            "avi" -> "video/x-msvideo"
            "3gp" -> "video/3gpp"
            "m4a", "m4b" -> "audio/mp4"
            "mp3" -> "audio/mpeg"
            "aac" -> "audio/aac"
            "opus", "ogg", "oga" -> "audio/ogg"
            "wav" -> "audio/wav"
            "flac" -> "audio/flac"
            else -> "application/octet-stream"
        }

    /* ----------------------------- notifications ---------------------------- */

    private fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW)
        channel.description = "Nova Browser downloads"
        manager.createNotificationChannel(channel)
    }

    private fun builder(ctx: Context, job: DownloadJob, title: String, ongoing: Boolean): NotificationCompat.Builder {
        val notification = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(job.filename.ifEmpty { job.message })
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
        if (ongoing && job.progress > 0f) {
            notification.setProgress(100, (job.progress * 100).toInt(), false)
        }
        return notification
    }

    @SuppressLint("MissingPermission")
    private fun post(ctx: Context, job: DownloadJob, notification: Notification) {
        try {
            ensureChannel(ctx)
            NotificationManagerCompat.from(ctx).notify(job.notificationId, notification)
        } catch (_: Throwable) {
        }
    }

    private fun publishProgress(ctx: Context, job: DownloadJob, title: String) {
        val now = System.currentTimeMillis()
        if (now - job.lastNotify < 500L) return
        job.lastNotify = now
        val pct = if (job.progress > 0f) (job.progress * 100).toInt() else -1
        NovaYtDlpService.startOrUpdate(ctx, title, job.filename.ifEmpty { job.displayTitle }, pct)
        post(ctx, job, builder(ctx, job, title, true).build())
    }

    private fun finishNotification(ctx: Context, job: DownloadJob) {
        val notification = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Download complete")
            .setContentText(job.filename)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
        post(ctx, job, notification)
    }

    private fun cancelNotification(ctx: Context, job: DownloadJob) {
        try {
            NotificationManagerCompat.from(ctx).cancel(job.notificationId)
        } catch (_: Throwable) {
        }
    }
}
