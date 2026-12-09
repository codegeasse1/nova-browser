/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.components

import android.content.Context
import android.os.Handler
import android.os.Looper
import mozilla.components.concept.engine.webextension.MessageHandler
import mozilla.components.concept.engine.webextension.Port
import mozilla.components.concept.engine.webextension.WebExtension
import org.json.JSONObject

/**
 * Native bridge between Nova's 3-dot browser menu and the bundled
 * `nova-devtools` WebExtension. Opens the Quetta-style DevTools inspector tab
 * against the active web page without touching GeckoView internals.
 */
object NovaDevToolsBridge {
    private const val PORT_NAME = "novaDevTools"
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var activePort: Port? = null

    @Volatile
    private var pendingPageUrl: String? = null

    private val handler: MessageHandler = object : MessageHandler {
        override fun onPortConnected(port: Port) {
            activePort = port
            appContext?.let { NovaDebugLog.log(it, "NovaDevToolsBridge port connected") }
            val pending = pendingPageUrl
            if (pending != null) {
                pendingPageUrl = null
                sendOpenCommand(port, pending)
            }
        }

        override fun onPortDisconnected(port: Port) {
            if (activePort === port) {
                activePort = null
            }
        }

        override fun onPortMessage(message: Any, port: Port) {
            if (activePort !== port) {
                activePort = port
            }
        }
    }

    fun registerHandler(context: Context, extension: WebExtension) {
        appContext = context.applicationContext
        registerWithRetry(extension, attempt = 0)
    }

    private fun registerWithRetry(extension: WebExtension, attempt: Int) {
        mainHandler.post {
            try {
                extension.registerBackgroundMessageHandler(PORT_NAME, handler)
                appContext?.let {
                    NovaDebugLog.log(it, "NovaDevToolsBridge registered handler on attempt $attempt")
                }
            } catch (e: Throwable) {
                if (attempt < 30) {
                    mainHandler.postDelayed({ registerWithRetry(extension, attempt + 1) }, 300L)
                } else {
                    appContext?.let {
                        NovaDebugLog.log(it, "NovaDevToolsBridge handler failed: ${e.message}")
                    }
                }
            }
        }
    }

    /**
     * Requests the `nova-devtools` extension to open or focus the DevTools tab
     * for [pageUrl] (or the currently active non-DevTools tab).
     */
    fun openDevTools(pageUrl: String) {
        mainHandler.post {
            val port = activePort
            if (port != null) {
                sendOpenCommand(port, pageUrl)
            } else {
                pendingPageUrl = pageUrl
                appContext?.let {
                    NovaDebugLog.log(it, "NovaDevToolsBridge queued openDevTools (port not ready yet)")
                }
            }
        }
    }

    private fun sendOpenCommand(port: Port, pageUrl: String) {
        try {
            val payload = JSONObject()
                .put("action", "openDevTools")
                .put("pageUrl", pageUrl)
            port.postMessage(payload)
        } catch (e: Throwable) {
            appContext?.let {
                NovaDebugLog.log(it, "NovaDevToolsBridge postMessage failed: ${e.message}")
            }
        }
    }
}
