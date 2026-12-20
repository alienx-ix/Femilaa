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
 *  1. writes the full crash report to Download/Femilaa/, and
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
        AppTheme.install(this)
        AppIconManager.install(this)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // System Dark on/off while running (Theme = System):
        // keep the source-colour state in sync before activities
        // rebuild; AppTheme's resume check catches any screen
        // built under the old state.
        AppTheme.refresh(this)
    }

    companion object {
        @Volatile
        private var installed = false

        fun install(appContext: Context) {
            if (installed) return
            installed = true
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
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                val detail = try {
                    val sw = StringWriter()
                    error.printStackTrace(PrintWriter(sw))
                    sw.toString()
                } catch (_: Throwable) {
                    error.toString()
                }
                try {
                    writeCrashLog(app, thread, error, detail)
                } catch (_: Throwable) {
                    // Logging must never make a crash worse.
                }
                try {
                    // Show the error on screen instead of restarting.
                    // A plain Activity (no Material) so it opens even
                    // if the home screen's UI is what crashed.
                    val show = Intent(app, CrashReportActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                        putExtra(CrashReportActivity.EXTRA_DETAIL, detail.take(4000))
                    }
                    app.startActivity(show)
                    android.os.Process.killProcess(android.os.Process.myPid())
                    return@setDefaultUncaughtExceptionHandler
                } catch (_: Throwable) {
                    // Fall through to the default handler below.
                }
                previous?.uncaughtException(thread, error)
            }
        }

        private fun writeCrashLog(app: Context, thread: Thread, error: Throwable, detail: String) {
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
            val file = File(app.cacheDir, "crash-log-$stamp.txt").apply {
                writeText(report)
            }
            // Visible in the Files app: Download/Femilaa/crash-log-*.txt
            // (text/plain — the earlier build saved the .txt as
            // application/pdf and MediaStore silently dropped it).
            // Fall back to Documents if Downloads fails.
            val saved = MediaStoreSaver.save(app, file, MediaStoreSaver.Kind.LOG, file.name)
            if (saved == null) {
                MediaStoreSaver.save(app, file, MediaStoreSaver.Kind.DOCUMENT, file.name)
            }
        }
    }
}
