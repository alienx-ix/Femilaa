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
        const val EXTRA_TEXT = "text"
        private var instance: SingleCompressService? = null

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
        startForeground(NOTIF_ID, buildNotification(text))
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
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
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Femilaa — Compress Video")
            .setContentText(text)
            .setContentIntent(pending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }
}
