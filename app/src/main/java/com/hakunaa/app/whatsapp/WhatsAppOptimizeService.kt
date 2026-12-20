package com.hakunaa.app.whatsapp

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
 * Foreground service for WhatsApp video optimize (v0.1.276, H-10):
 * WhatsAppOptimizeActivity.optimizeVideo runs VideoCompressor
 * .compressForWhatsApp — a plain FFmpeg ladder with at most 3 attempts (WA-owned ladder in the Activity) and no service, wake lock or
 * notification. Background the app mid-encode of a large video and
 * Android may kill the process; the run dies with no result (the
 * only mitigation was W-M4's "Optimization was interrupted" message
 * on return). Same failure mode that motivated SingleCompressService
 * (v0.1.267) for the other video tools.
 *
 * This is a WhatsApp-scoped copy of SingleCompressService (same
 * keep-alive + notification only pattern: the FFmpeg encode still
 * runs on FFmpegKit's async thread in WhatsAppOptimizeActivity).
 * Scoped, not reused, because SingleCompressService's tap target is
 * VideoToolsActivity — wrong for WhatsApp; this one taps back to
 * WhatsAppOptimizeActivity. Own channel ("femilaa_whatsapp_compress")
 * and own notification id (4104 — 4101 Multi, 4102 Single, 4103
 * Video Tools done, so no collision).
 *
 * Lifecycle is owned by WhatsAppOptimizeActivity: started at encode
 * start, progress forwarded from the ladder, stopped on EVERY exit
 * path (success, failure, dead screen, destroy). A stuck foreground
 * service would be worse than no service, so every stop path is a
 * plain no-op when the service is not running.
 */
class WhatsAppOptimizeService : Service() {

    companion object {
        const val CHANNEL_ID = "femilaa_whatsapp_compress"
        const val NOTIF_ID = 4104
        const val EXTRA_TEXT = "text"
        private var instance: WhatsAppOptimizeService? = null

        /**
         * Live % for the foreground notification. The Activity
         * already receives the live % from FFmpeg, so it just
         * forwards it here. Throttled: only re-posts when the
         * integer % actually changed. No-op when no encode runs.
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
            val intent = Intent(context, WhatsAppOptimizeService::class.java).apply {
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
                context.stopService(Intent(context, WhatsAppOptimizeService::class.java))
            } catch (_: Throwable) {
            }
        }
    }

    // Base text ("Optimizing video for WhatsApp…") + last posted % —
    // updateProgress appends the % to this.
    private var currentText = "Optimizing video for WhatsApp…"
    private var currentPercent = -1

    override fun onCreate() {
        super.onCreate()
        instance = this
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                CHANNEL_ID,
                "WhatsApp Optimize",
                NotificationManager.IMPORTANCE_DEFAULT
            )
            nm.createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val text = intent?.getStringExtra(EXTRA_TEXT) ?: "Optimizing video for WhatsApp…"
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
        val openIntent = Intent(this, WhatsAppOptimizeActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val cancelIntent = Intent(this, WhatsAppOptimizeActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("wa_cancel", true)
        }
        val cancelPending = PendingIntent.getActivity(
            this, 1, cancelIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Femilaa — WhatsApp Optimize")
            .setContentText(text)
            .setContentIntent(pending)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, "Cancel", cancelPending)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }
}
