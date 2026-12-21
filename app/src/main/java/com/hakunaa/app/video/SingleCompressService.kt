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
 * Foreground service for single-video work (v0.1.267, user report
 * 2026-12-04 19:24 IST): a 2.5hr MP4→MOV convert died midway
 * because Convert only had a plain NotificationManager
 * notification — no foreground service — so Android killed the
 * process in the background. A foreground service keeps the
 * process alive while the encode runs, the same protection Multi
 * Compress already has (MultiCompressService, v0.1.217). Covers
 * everything that calls showSingleCompressNotification: Quick,
 * Smart, Advanced, Convert, Rotate, Video to Audio, Crop.
 *
 * The service is keep-alive + notification only: the FFmpeg
 * encode still runs on FFmpegKit's async thread in
 * VideoToolsActivity. If the activity itself is destroyed (user
 * kills the app / presses Back out of Video Tools), onDestroy
 * cancels the encode and stops this service — background here
 * means "app in background", not "app killed".
 */
class SingleCompressService : Service() {

    companion object {
        const val CHANNEL_ID = "femilaa_compress"
        const val NOTIF_ID = 4102
        const val TIMEOUT_NOTIF_ID = 4111
        const val EXTRA_TEXT = "text"
        const val ACTION_CANCEL = "com.femilaa.app.CANCEL_SINGLE"
        private var instance: SingleCompressService? = null

        /** v0.1.350: the running tool's timeout handler (UI
         *  restore + temp cleanup), registered by
         *  VideoToolsActivity for the active run. Invoked from
         *  onTimeout before the service stops itself. */
        @Volatile
        var timeoutHandler: (() -> Unit)? = null

        /**
         * Live % for the foreground notification (v0.1.267, user
         * 2026-12-04 19:28 IST: "% Display pana easy aa?"). The
         * Activity already receives the live % from FFmpeg, so it
         * just forwards it here. Throttled: only re-posts when the
         * integer % actually changed, so a fast encode does not
         * spam notification updates. No-op when no encode runs.
         */
        fun updateProgress(percent: Int) {
            val svc = instance ?: return
            if (percent == svc.currentPercent) return
            svc.currentPercent = percent
            try {
                val nm = svc.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                nm.notify(NOTIF_ID, svc.buildNotification("${svc.currentText} $percent%"))
            } catch (_: Throwable) {
            }
        }

        /** True while the service is alive (started, not yet destroyed). */
        fun isRunning(): Boolean = instance != null

        fun start(context: Context, text: String) {
            val intent = Intent(context, SingleCompressService::class.java).apply {
                putExtra(EXTRA_TEXT, text)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            try {
                context.stopService(Intent(context, SingleCompressService::class.java))
            } catch (_: Throwable) {
            }
        }
    }

    // Base text ("Compressing video…" / "Converting video…" …)
    // + last posted % — updateProgress appends the % to this.
    private var currentText = "Compressing video…"
    private var currentPercent = -1

    override fun onCreate() {
        super.onCreate()
        instance = this
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Compress",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            nm.createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "Compressing video…"
        currentText = text
        currentPercent = -1
        startForegroundTyped(buildNotification(text))
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    /** startForeground with the mediaProcessing type declared
     *  explicitly on Android 10+ (the manifest type alone is
     *  what older Android reads). */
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

    /** v0.1.350: Android 15 mediaProcessing foreground services
     *  have a time budget; when it runs out the system calls
     *  onTimeout and the service MUST stop promptly or the app
     *  crashes (RemoteServiceException). Stop safely: restore
     *  the tool UI via its handler, cancel the encode, clean
     *  up via the handler, tell the user, stop foreground. */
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
        // WhatsApp Optimize). Distinct action + request code so
        // it can never be confused with the Multi Cancel or the
        // tap-to-open intent (PendingIntent identity ignores
        // extras). VideoToolsActivity.onNewIntent handles it.
        val cancelIntent = Intent(this, VideoToolsActivity::class.java).apply {
            action = ACTION_CANCEL
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("femilaa_cancel", "single")
        }
        val cancelPending = PendingIntent.getActivity(
            this, 11, cancelIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Femilaa — Compress Video")
            .setContentText(text)
            .setContentIntent(pending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }
}
