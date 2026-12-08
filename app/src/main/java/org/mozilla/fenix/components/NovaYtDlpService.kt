/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.components

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import org.mozilla.fenix.R

/**
 * Nova: keeps active `yt-dlp` video downloads and `ffmpeg` merges alive in the
 * background via a `dataSync` foreground service notification.
 */
class NovaYtDlpService : Service() {

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel(this)
        val notification = buildNotification(
            this,
            title = intent?.getStringExtra(EXTRA_TITLE) ?: getString(R.string.nova_ytdlp_downloading_title),
            text = intent?.getStringExtra(EXTRA_TEXT) ?: getString(R.string.nova_ytdlp_downloading_text),
            progress = intent?.getIntExtra(EXTRA_PROGRESS, -1) ?: -1,
        )
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                ServiceCompat.startForeground(
                    this,
                    NOTIFICATION_ID,
                    notification,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC,
                )
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            isRunning = true
        } catch (_: Throwable) {
            isRunning = false
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        const val CHANNEL_ID = "nova_downloads"
        private const val CHANNEL_NAME = "Downloads"
        private const val NOTIFICATION_ID = 4199
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_TEXT = "text"
        private const val EXTRA_PROGRESS = "progress"

        @Volatile
        var isRunning: Boolean = false

        fun startOrUpdate(context: Context, title: String, text: String, progress: Int = -1) {
            try {
                val intent = Intent(context, NovaYtDlpService::class.java).apply {
                    putExtra(EXTRA_TITLE, title)
                    putExtra(EXTRA_TEXT, text)
                    putExtra(EXTRA_PROGRESS, progress)
                }
                if (isRunning) {
                    val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
                    ensureChannel(context)
                    nm?.notify(NOTIFICATION_ID, buildNotification(context, title, text, progress))
                } else {
                    ContextCompat.startForegroundService(context, intent)
                }
            } catch (_: Throwable) {
                // Background start may be restricted if no window is visible; per-job notification still runs.
            }
        }

        fun stop(context: Context) {
            isRunning = false
            try {
                context.stopService(Intent(context, NovaYtDlpService::class.java))
            } catch (_: Throwable) {
            }
        }

        private fun ensureChannel(context: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            if (nm.getNotificationChannel(CHANNEL_ID) != null) return
            val channel = NotificationChannel(CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW)
            channel.description = "Nova Browser downloads"
            nm.createNotificationChannel(channel)
        }

        private fun buildNotification(
            context: Context,
            title: String,
            text: String,
            progress: Int,
        ): Notification {
            val builder = NotificationCompat.Builder(context, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle(title)
                .setContentText(text)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
            if (progress in 0..100) {
                builder.setProgress(100, progress, false)
            } else {
                builder.setProgress(0, 0, true)
            }
            return builder.build()
        }
    }
}
