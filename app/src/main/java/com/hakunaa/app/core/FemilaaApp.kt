package com.hakunaa.app.core

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import com.hakunaa.app.CrashReportActivity
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Safety net: the app must never crash without showing the exact error.
 * [install] is called twice on purpose — once from [CrashInitProvider]
 * (which runs before Application.onCreate, so even a crash in another
 * startup component is caught) and once from [onCreate] as a backup.
 * On an unexpected error it:
 *  1. writes the full crash report to app-private storage
 *     (files/crash/, excluded from backup/transfer, auto-deleted
 *     after 7 days, at most 5 kept — never uploaded, the app has
 *     no Internet permission), and
 *  2. opens [CrashReportActivity] (a plain screen, no Material) showing
 *     the exact error, so the user can screenshot it and tell us.
 * It deliberately does NOT restart the home screen — the restart loop
 * is what turned earlier crashes into a black-screen freeze.
 */
class FemilaaApp : Application() {
    override fun onCreate() {
        super.onCreate()
        install(this)
        // Dark Mode: night mode + colour-remap walker (colour only).
        // v0.1.364: each install is isolated — a corrupt-type
        // pref read inside one must not crash-loop startup or
        // block the other.
        try { AppTheme.install(this) } catch (_: Throwable) { }
        try { AppIconManager.install(this) } catch (_: Throwable) { }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // System Dark on/off while running (Theme = System):
        // keep the source-colour state in sync before activities
        // rebuild; AppTheme's resume check catches any screen
        // built under the old state.
        try { AppTheme.refresh(this) } catch (_: Throwable) { }
    }

    companion object {
        @Volatile
        private var installed = false

        fun install(appContext: Context) {
            if (installed) return
            // v0.1.364: `installed` is set only at the END, so
            // if the provider-time install ever failed part-way
            // the Application.onCreate backup call retries
            // instead of leaving no crash handler.
            val app = appContext.applicationContext
            // PDFBox fonts (Standard 14 AFM) load from the APK assets
            // ONLY after PDFBoxResourceLoader.init(). Without this call
            // PDType1Font.HELVETICA / HELVETICA_BOLD fail to initialise
            // and every text-stamping tool (Page Numbers, Watermark)
            // throws. Must run once at startup, before any PDFBox use.
            try {
                PDFBoxResourceLoader.init(app)
            } catch (_: Throwable) {
                // Font stamping will fail without it, but the app must
                // still start.
            }
            // Housekeeping: drop crash reports older than 7 days /
            // beyond the newest 5, even if the app never crashes
            // again. Cheap (one small private folder listing).
            try {
                pruneCrashLogs(app)
            } catch (_: Throwable) {
            }
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                val detail = try {
                    val sw = StringWriter()
                    error.printStackTrace(PrintWriter(sw))
                    sw.toString()
                } catch (_: Throwable) {
                    error.toString()
                }
                var report = detail
                try {
                    report = writeCrashLog(app, thread, error, detail)
                    // v0.1.358 (L6): pending marker — if the
                    // system blocks starting the crash screen
                    // from background, Main shows it on next
                    // launch instead of it never appearing.
                    // v0.1.364: the marker carries the full
                    // report header (app version, Android,
                    // device, thread), not just the stack, and
                    // is written via temp+rename so a death
                    // mid-write cannot leave a torn marker.
                    val pending = File(app.filesDir, "crash/pending.txt")
                    pending.parentFile?.mkdirs()
                    val tmp = File(app.filesDir, "crash/pending.tmp")
                    tmp.writeText(report.take(4000))
                    if (!tmp.renameTo(pending)) {
                        pending.writeText(report.take(4000))
                        try { tmp.delete() } catch (_: Throwable) { }
                    }
                } catch (_: Throwable) {
                    // Logging must never make a crash worse.
                }
                try {
                    // Show the error on screen instead of restarting.
                    // A plain Activity (no Material) so it opens even
                    // if the home screen's UI is what crashed.
                    val show = Intent(app, CrashReportActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                        putExtra(CrashReportActivity.EXTRA_DETAIL, report.take(4000))
                    }
                    app.startActivity(show)
                    // v0.1.358 (L6): give AMS a moment to
                    // start the crash screen before killing
                    // this process (immediate kill could
                    // cancel the start).
                    try { Thread.sleep(350) } catch (_: Throwable) { }
                    android.os.Process.killProcess(android.os.Process.myPid())
                    return@setDefaultUncaughtExceptionHandler
                } catch (_: Throwable) {
                    // Fall through to the default handler below.
                }
                previous?.uncaughtException(thread, error)
            }
            installed = true
        }

        private fun writeCrashLog(app: Context, thread: Thread, error: Throwable, detail: String): String {
            val stamp = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.US).format(Date())
            // 2026-12-06 (L-F1): the version was hardcoded as
            // "App 0.1.5" while the app is 0.1.276 — every crash
            // report mislabelled the version. Read it from
            // PackageManager, as MainActivity already does.
            val version = try {
                app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "?"
            } catch (_: Throwable) {
                "?"
            }
            val report = buildString {
                appendLine("Femilaa crash report — $stamp")
                appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), ${Build.MANUFACTURER} ${Build.MODEL}")
                appendLine("App $version, thread: ${thread.name}")
                appendLine()
                append(detail)
            }
            // App-private only: files/crash/crash-log-*.txt. The
            // old Download/Femilaa copy stayed in shared storage
            // forever, visible to every app with storage access.
            // The crash screen (screenshot flow) is unchanged; this
            // copy exists so the report survives the screen being
            // dismissed, and pruneCrashLogs caps its lifetime.
            val dir = File(app.filesDir, "crash").apply { mkdirs() }
            File(dir, "crash-log-$stamp.txt").writeText(report)
            pruneCrashLogs(app)
            return report
        }

        /** Keep at most the newest 5 crash reports and none older
         *  than 7 days. Also removes the old cache-root copies
         *  written by earlier versions. */
        private fun pruneCrashLogs(app: Context) {
            val cutoff = System.currentTimeMillis() - 7L * 24 * 60 * 60 * 1000
            val dir = File(app.filesDir, "crash")
            val logs = dir.listFiles { f ->
                f.isFile && f.name.startsWith("crash-log-")
            }?.sortedByDescending { it.lastModified() } ?: emptyList()
            logs.forEachIndexed { index, log ->
                if (index >= 5 || log.lastModified() < cutoff) {
                    runCatching { log.delete() }
                }
            }
            // v0.1.364: a pending marker older than 7 days is
            // stale — never surface a weeks-old crash.
            val pending = File(dir, "pending.txt")
            if (pending.exists() && pending.lastModified() < cutoff) {
                runCatching { pending.delete() }
            }
            runCatching { File(dir, "pending.tmp").delete() }
            // Pre-private-storage versions left crash-log-*.txt in
            // the cache root; they are not needed any more.
            app.cacheDir?.listFiles { f ->
                f.isFile && f.name.startsWith("crash-log-")
            }?.forEach { runCatching { it.delete() } }
        }
    }
}
