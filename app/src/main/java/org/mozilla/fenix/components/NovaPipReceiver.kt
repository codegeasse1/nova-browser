/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.components

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import mozilla.components.browser.state.selector.selectedTab
import mozilla.components.concept.engine.mediasession.MediaSession
import mozilla.components.feature.media.ext.findActiveMediaTab
import org.mozilla.fenix.ext.components

/**
 * Nova: handles the Play/Pause RemoteAction inside Android's Picture-in-Picture window.
 */
class NovaPipReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ACTION_TOGGLE_PLAY_PAUSE) return
        val store = context.applicationContext.components.core.store
        val tab = store.state.selectedTab ?: store.state.findActiveMediaTab() ?: return
        val media = tab.mediaSessionState ?: return
        if (media.playbackState == MediaSession.PlaybackState.PLAYING) {
            media.controller.pause()
        } else {
            (tab.engineState.engineSession as? mozilla.components.browser.engine.gecko.GeckoEngineSession)
                ?.keepVisibleInBackground()
            media.controller.play()
            NovaMediaBridge.requestResumeVideoInPip()
        }
    }

    companion object {
        const val ACTION_TOGGLE_PLAY_PAUSE = "org.mozilla.fenix.NOVA_PIP_TOGGLE_PLAY_PAUSE"
    }
}
