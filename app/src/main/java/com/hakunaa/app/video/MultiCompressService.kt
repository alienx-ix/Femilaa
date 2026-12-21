package com.hakunaa.app.video

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * Foreground service for Multi Compress (v0.1.217, user Build
 * 2026-12-01 14:04 IST). Keeps the app process alive while a
 * Multi Compress queue runs, so compression continues when the
 * user switches to another app. The notification is SIMPLE
 * (v0.1.228, user 2026-12-02 11:54 IST): NO progress bar, just
 * "Compressing videos…" — enough to say the compress is
 * running. Tapping it returns to Video Tools.
 *
 * v0.1.228 fix: the notification NEVER appeared on the user's
 * phone. Two causes: (1) the app never declared/requested the
 * POST_NOTIFICATIONS permission (Android 13+), (2) the channel
 * was IMPORTANCE_LOW, so it sat in the collapsed "silent"
 * section. Now the permission is declared + requested when
 * compress starts, and the channel is IMPORTANCE_DEFAULT
 * (visible in the shade + status-bar icon). The old LOW
 * channel is deleted first so existing installs pick up the
 * new importance (createNotificationChannel never updates an
 * existing channel).
 *
 * The service is a keep-alive + notification only: the actual
 * sequential worker thread lives in VideoToolsActivity (it owns
 * the queue and the UI). If the activity itself is destroyed
 * (user kills the app), the worker stops and the service stops
 * with it — background here means "app in background", not
 * "app killed".
 */
class MultiCompressService : Service() {

    companion object {
        const val CHANNEL_ID = "femilaa_multi_compress"
        const val NOTIF_ID = 4101
        const val TIMEOUT_NOTIF_ID = 4112
        const val ACTION_CANCEL = "com.femilaa.app.CANCEL_MULTI"
        private var instance: MultiCompressService? = null

        /** v0.1.350: the queue's timeout handler (cancel queue +
         *  UI restore), registered by VideoToolsActivity while
         *  the worker runs. Invoked from onTimeout. */
        @Volatile
        var timeoutHandler: (() -> Unit)? = null

        /**
         * Live overall % for the notification (v0.1.268, user
         * 2026-12-04 19:35 IST: "Multi kum.. Notification % add
         * panitu.. Others mari"). Called from multiUpdateOverall()
         * in VideoToolsActivity, which already computes the overall
         * pct — one call site covers the whole queue. Throttled:
         * only re-posts when the integer % actually changed, so a
         * fast encode does not spam notification updates. No-op
         * when no queue runs. Text stays simple (no progress bar,
         * user v0.1.228): "Compressing videos… 45%".
         */
        fun updateProgress(percent: Int) {
            val svc = instance ?: return
            if (percent == svc.currentPercent) return
            svc.currentPercent = percent
            try {
                val nm = svc.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIF_ID, svc.buildNotification("Compressing videos… $percent%"))
            } catch (_: Throwable) {
            }
        }

        /** True while the service is alive (started, not yet destroyed). */
        fun isRunning(): Boolean = instance != null

        fun start(context: Context) {
            val intent = Intent(context, MultiCompressService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, MultiCompressService::class.java))
            } catch (_: Throwable) {
            }
        }
    }

    // Last posted % — updateProgress appends the % to the text.
    private var currentPercent = -1

    override fun onCreate() {
        super.onCreate()
        // L-V3 (2026-12-06 audit): instance used to be set in
        // onStartCommand, so the first updateProgress tick (posted
        // before onStartCommand ran) was dropped. Set it here, like
        // SingleCompressService does.
        instance = this
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            // Channel migration (v0.1.228): drop the old
            // IMPORTANCE_LOW channel so the new DEFAULT channel is
            // actually created (an existing channel's importance can
            // never be changed in place). 2026-12-06 audit: this
            // ran on EVERY start, wiping the user's channel
            // customisations each time — now it runs ONCE (prefs
            // flag), never again.
            val prefs = getSharedPreferences("femilaa_multi", Context.MODE_PRIVATE)
            if (!prefs.getBoolean("multi_channel_migrated", false)) {
                try { nm.deleteNotificationChannel(CHANNEL_ID) } catch (_: Throwable) { }
                try { prefs.edit().putBoolean("multi_channel_migrated", true).apply() } catch (_: Throwable) { }
            }
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Multi Compress",
                NotificationManager.IMPORTANCE_DEFAULT
            ).apply {
                description = "Shows that Multi Compress is running while videos compress in the background"
            }
            nm.createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        instance = this
        currentPercent = -1
        startForegroundTyped(buildNotification("Compressing videos…"))
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    private fun startForegroundTyped(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIF_ID, notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    /** v0.1.350: Android 15 mediaProcessing time budget ran
     *  out — stop safely instead of crashing: cancel the queue
     *  via its handler (current video -> Cancelled, waiting
     *  videos stay Waiting, partial output deleted by the
     *  worker), cancel the encode, tell the user, stop. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        try { timeoutHandler?.invoke() } catch (_: Throwable) { }
        try { VideoCompressor.cancel() } catch (_: Throwable) { }
        try { VideoToolsEngine.cancel() } catch (_: Throwable) { }
        postTimeoutNotification()
        try { stopForeground(STOP_FOREGROUND_REMOVE) } catch (_: Throwable) { }
        try { stopSelf() } catch (_: Throwable) { }
    }

    private fun postTimeoutNotification() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val openIntent = Intent(this, VideoToolsActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val pending = PendingIntent.getActivity(
                this, 0, openIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val notification = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Femilaa — Processing stopped")
                .setContentText("Android time limit reached. Please try again.")
                .setContentIntent(pending)
                .setAutoCancel(true)
                .build()
            nm.notify(TIMEOUT_NOTIF_ID, notification)
        } catch (_: Throwable) {
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun buildNotification(text: String): Notification {
        val openIntent = Intent(this, VideoToolsActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        // v0.1.350: exactly ONE direct Cancel action (like
        // WhatsApp Optimize), distinct action + request code
        // from the Single Cancel. Handled in
        // VideoToolsActivity.onNewIntent.
        val cancelIntent = Intent(this, VideoToolsActivity::class.java).apply {
            action = ACTION_CANCEL
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("femilaa_cancel", "multi")
        }
        val cancelPending = PendingIntent.getActivity(
            this, 12, cancelIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Femilaa — Multi Compress")
            .setContentText(text)
            .setContentIntent(pending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }
}
