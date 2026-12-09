/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.components

import android.app.Activity
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Rational
import mozilla.components.browser.state.selector.selectedTab
import mozilla.components.browser.state.state.SessionState
import mozilla.components.concept.engine.mediasession.MediaSession
import mozilla.components.concept.engine.webextension.MessageHandler
import mozilla.components.concept.engine.webextension.Port
import mozilla.components.concept.engine.webextension.WebExtension
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.fenix.R
import org.mozilla.fenix.ext.components
import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicBoolean
import mozilla.components.ui.icons.R as iconsR

/**
 * Nova: native bridge for the `nova-media@nova.browser` WebExtension.
 *
 * Coordinates:
 *  - Video-only Picture-in-Picture (DOM isolation of the active <video>, clamped
 *    aspect ratio, and Play/Pause RemoteAction controls).
 *  - Syncing `NovaBackgroundSites` allowlist to page content scripts.
 */
object NovaMediaBridge {

    private const val PORT_NAME = "novaMedia"
    private const val MIN_ASPECT = 0.42f
    private const val MAX_ASPECT = 2.38f

    private val mainHandler = Handler(Looper.getMainLooper())
    private val registered = AtomicBoolean(false)

    @Volatile
    private var activePort: Port? = null

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var lastVideoWidth: Int = 0

    @Volatile
    private var lastVideoHeight: Int = 0

    @Volatile
    private var activeActivityRef: WeakReference<Activity>? = null

    fun registerHandler(context: Context, extension: WebExtension) {
        appContext = context.applicationContext
        if (!registered.compareAndSet(false, true)) return
        registerOnMain(extension, 0)
    }

    private fun registerOnMain(extension: WebExtension, attempt: Int) {
        mainHandler.post {
            try {
                extension.registerBackgroundMessageHandler(PORT_NAME, handler)
                appContext?.let { NovaDebugLog.log(it, "Nova Media bridge registered") }
            } catch (e: Throwable) {
                if (attempt < 30) {
                    val delay = minOf(3000L, 400L * (attempt + 1))
                    mainHandler.postDelayed({ registerOnMain(extension, attempt + 1) }, delay)
                } else {
                    registered.set(false)
                    appContext?.let { NovaDebugLog.log(it, "Nova Media bridge failed: ${e.message}") }
                }
            }
        }
    }

    private val handler = object : MessageHandler {
        override fun onPortConnected(port: Port) {
            activePort = port
            appContext?.let { syncKeepAliveHosts(it) }
        }

        override fun onPortDisconnected(port: Port) {
            if (activePort === port) {
                activePort = null
            }
        }

        override fun onPortMessage(message: Any, port: Port) {
            val json = message as? JSONObject ?: return
            when (json.optString("action")) {
                "ready" -> appContext?.let { syncKeepAliveHosts(it) }
                "pipMeta" -> {
                    val w = json.optInt("width", 0)
                    val h = json.optInt("height", 0)
                    if (w > 0 && h > 0) {
                        lastVideoWidth = w
                        lastVideoHeight = h
                        updateActiveActivityPipParams(autoEnter = null)
                    }
                }
            }
        }
    }

    fun bindActivity(activity: Activity?) {
        activeActivityRef = activity?.let { WeakReference(it) }
    }

    fun syncKeepAliveHosts(context: Context) {
        val port = activePort ?: return
        val hosts = NovaBackgroundSites.keepAliveHosts(context)
        try {
            val array = JSONArray()
            hosts.forEach { array.put(it) }
            port.postMessage(JSONObject().put("action", "keepAliveHosts").put("hosts", array))
        } catch (_: Exception) {
        }
    }

    /** Isolates the active `<video>` element in the foreground tab for video-only PiP. */
    fun requestIsolateVideoForPip() {
        try {
            activePort?.postMessage(JSONObject().put("action", "enterPip"))
        } catch (_: Exception) {
        }
    }

    /** Restores the page DOM after exiting PiP. */
    fun requestRestoreVideoFromPip() {
        try {
            activePort?.postMessage(JSONObject().put("action", "exitPip"))
        } catch (_: Exception) {
        }
    }

    fun requestProbeVideo() {
        try {
            activePort?.postMessage(JSONObject().put("action", "probeVideo"))
        } catch (_: Exception) {
        }
    }

    /** Nudges the isolated PiP `<video>` to resume playback if a player suppressed MediaSession play. */
    fun requestResumeVideoInPip() {
        try {
            activePort?.postMessage(JSONObject().put("action", "resumePip"))
        } catch (_: Exception) {
        }
    }

    fun buildPipParams(
        context: Context,
        session: SessionState?,
        autoEnterEnabled: Boolean = false,
    ): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
        aspectRatioFor(session)?.let { builder.setAspectRatio(it) }
        builder.setActions(listOf(buildPlayPauseAction(context, session)))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(autoEnterEnabled)
        }
        return builder.build()
    }

    fun updateActivityPipParams(
        activity: Activity,
        session: SessionState?,
        autoEnterEnabled: Boolean,
    ) {
        if (!activity.packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) return
        try {
            activity.setPictureInPictureParams(buildPipParams(activity, session, autoEnterEnabled))
        } catch (_: Exception) {
        }
    }

    private fun updateActiveActivityPipParams(autoEnter: Boolean?) {
        val activity = activeActivityRef?.get() ?: return
        if (activity.isFinishing || activity.isDestroyed) return
        try {
            val session = activity.components.core.store.state.selectedTab
            val auto = autoEnter ?: (
                session?.content?.fullScreen == true &&
                    session.mediaSessionState?.playbackState == MediaSession.PlaybackState.PLAYING
                )
            updateActivityPipParams(activity, session, auto)
        } catch (_: Exception) {
        }
    }

    private fun aspectRatioFor(session: SessionState?): Rational? {
        val meta = session?.mediaSessionState?.elementMetadata
        val rawW = when {
            meta != null && meta.width > 0 && meta.height > 0 -> meta.width.toInt()
            lastVideoWidth > 0 && lastVideoHeight > 0 -> lastVideoWidth
            else -> 16
        }
        val rawH = when {
            meta != null && meta.width > 0 && meta.height > 0 -> meta.height.toInt()
            lastVideoWidth > 0 && lastVideoHeight > 0 -> lastVideoHeight
            else -> 9
        }
        if (rawW <= 0 || rawH <= 0) return Rational(16, 9)
        val ratio = rawW.toFloat() / rawH.toFloat()
        return when {
            ratio < MIN_ASPECT -> Rational(42, 100)
            ratio > MAX_ASPECT -> Rational(238, 100)
            else -> Rational(rawW, rawH)
        }
    }

    private fun buildPlayPauseAction(context: Context, session: SessionState?): RemoteAction {
        val isPlaying = session?.mediaSessionState?.playbackState == MediaSession.PlaybackState.PLAYING
        val iconRes = if (isPlaying) {
            iconsR.drawable.mozac_ic_pause_24
        } else {
            iconsR.drawable.mozac_ic_play_fill_24
        }
        val title = context.getString(
            if (isPlaying) R.string.nova_pip_action_pause else R.string.nova_pip_action_play,
        )
        val intent = Intent(context, NovaPipReceiver::class.java).apply {
            action = NovaPipReceiver.ACTION_TOGGLE_PLAY_PAUSE
        }
        val pendingIntent = PendingIntent.getBroadcast(
            context,
            0,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return RemoteAction(
            Icon.createWithResource(context, iconRes),
            title,
            title,
            pendingIntent,
        )
    }
}
