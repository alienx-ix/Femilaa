package com.hakunaa.app

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.widget.ScrollView
import android.widget.TextView
import com.hakunaa.app.core.AppTheme
import com.hakunaa.app.core.StatusBar

/**
 * Shows the exact crash error on screen (plain Activity, no Material,
 * no layout file) so the user can screenshot it and tell us what
 * broke. Opened by [com.hakunaa.app.core.FemilaaApp]'s crash handler
 * instead of restarting the home screen.
 */
class CrashReportActivity : Activity() {
    companion object {
        const val EXTRA_DETAIL = "crash_detail"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // v0.1.364: the pending marker is cleared at the END of
        // onCreate, once this screen is actually up — clearing
        // it first lost the report if building the screen (or
        // the process) failed before anything was shown.
        val detail = intent?.getStringExtra(EXTRA_DETAIL) ?: "No details captured."
        val text = TextView(this).apply {
            text = "Femilaa crashed. Please screenshot this screen and send it.\n\n" +
                "A copy of this report is kept privately inside the app " +
                "and auto-deleted after 7 days. It is not uploaded.\n\n$detail"
            textSize = 14f
            // Dark: deep-amber page + light text (black-on-yellow
            // identity kept exact in Light; white-on-yellow would
            // be invisible, so this pair is picked, not mapped).
            setTextColor(AppTheme.pick(Color.BLACK, AppTheme.TEXT))
            setBackgroundColor(AppTheme.pick(Color.YELLOW, 0xFF332A00.toInt()))
            setPadding(32, 32, 32, 32)
        }
        val scroll = ScrollView(this).apply { addView(text) }
        setContentView(scroll)
        // Status bar (v0.1.97): keep it visible, no overlap.
        StatusBar.setup(this, true)
        // v0.1.358 (L6): shown — clear the pending marker so
        // next launch does not show it again.
        try {
            java.io.File(filesDir, "crash/pending.txt").delete()
        } catch (_: Throwable) {
        }
    }
}
