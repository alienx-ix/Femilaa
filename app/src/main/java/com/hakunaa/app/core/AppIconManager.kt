package com.hakunaa.app.core

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.app.ActivityManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.hakunaa.app.R

/** App Icon picker (v0.1.331): 5 launcher icons via activity-alias.
 *  Prism Morph is the default. "Later" stores a pending choice and
 *  applies it when the app leaves the foreground (all activities
 *  stopped), so the icon changes after the user closes the app.
 *  "Restart Now" applies immediately and restarts the process. */
object AppIconManager {

    data class IconOption(
        val key: String,
        val name: String,
        val alias: String,
        val iconRes: Int
    )

    val options: List<IconOption> = listOf(
        IconOption("prism", "Prism Morph", "com.hakunaa.app.MainActivityPrism", R.mipmap.ic_icon_prism),
        IconOption("butterfly", "Butterfly Heart", "com.hakunaa.app.MainActivityButterfly", R.mipmap.ic_icon_butterfly),
        IconOption("feather", "Feather Heart", "com.hakunaa.app.MainActivityFeather", R.mipmap.ic_icon_feather),
        IconOption("anglefish", "Angle Fish", "com.hakunaa.app.MainActivityAngleFish", R.mipmap.ic_icon_anglefish),
        IconOption("anglemagic", "Angle Magic", "com.hakunaa.app.MainActivityAngleMagic", R.mipmap.ic_icon_anglemagic)
    )

    private const val PREFS = "hakunaa_main"
    private const val KEY_CURRENT = "app_icon_current"
    private const val KEY_PENDING = "app_icon_pending"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun current(context: Context): IconOption {
        val key = prefs(context).getString(KEY_CURRENT, "prism") ?: "prism"
        return options.firstOrNull { it.key == key } ?: options[0]
    }

    fun pending(context: Context): IconOption? {
        val key = prefs(context).getString(KEY_PENDING, null) ?: return null
        return options.firstOrNull { it.key == key }
    }

    /** What the picker shows as selected (pending wins). */
    fun effective(context: Context): IconOption = pending(context) ?: current(context)

    /** Save a Later choice; applied on app close/background. */
    fun setPending(context: Context, option: IconOption) {
        val editor = prefs(context).edit()
        if (option.key == current(context).key) editor.remove(KEY_PENDING)
        else editor.putString(KEY_PENDING, option.key)
        editor.apply()
    }

    /** Enable [option]'s alias, disable the rest. DONT_KILL_APP so
     *  applying in the background never kills a running encode. */
    fun applyNow(context: Context, option: IconOption) {
        val pm = context.packageManager
        for (opt in options) {
            val state = if (opt.key == option.key)
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            else
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            try {
                pm.setComponentEnabledSetting(
                    ComponentName(context.packageName, opt.alias),
                    state,
                    PackageManager.DONT_KILL_APP
                )
            } catch (_: Throwable) {
                // A failed toggle must never crash the app; the
                // stored choice is re-applied on next background.
            }
        }
        prefs(context).edit()
            .putString(KEY_CURRENT, option.key)
            .remove(KEY_PENDING)
            .apply()
    }

    private var startedCount = 0
    private var resumedCount = 0
    private var createdCount = 0
    private var installed = false
    private val handler = Handler(Looper.getMainLooper())
    private var applyCheck: Runnable? = null

    /** Apply a pending Later choice ONLY when the app is truly
     *  closed/background. v0.1.333 applied the moment every
     *  activity stopped — that also happens while USING the app:
     *  system file picker, share sheet, permission screen, or
     *  another app's screen on top. Disabling the launcher alias
     *  then removed the task, so the app force-closed mid-use.
     *  Now: wait, re-check that nothing is started/resumed, and
     *  that the process is no longer visible (a picker/share
     *  sheet keeps it IMPORTANCE_VISIBLE; Home/close drops it to
     *  cached). Any activity coming back cancels the apply. */
    fun install(app: Application) {
        if (installed) return
        installed = true
        app.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(a: android.app.Activity, b: Bundle?) {
                    createdCount++
                }
                override fun onActivityStarted(activity: android.app.Activity) {
                    startedCount++
                    cancelApplyCheck()
                }
                override fun onActivityResumed(a: android.app.Activity) {
                    resumedCount++
                    cancelApplyCheck()
                }
                override fun onActivityPaused(a: android.app.Activity) {
                    if (resumedCount > 0) resumedCount--
                }
                override fun onActivityStopped(activity: android.app.Activity) {
                    if (startedCount > 0) startedCount--
                    if (startedCount == 0 && resumedCount == 0) {
                        scheduleApplyCheck(app)
                    }
                }
                override fun onActivitySaveInstanceState(a: android.app.Activity, b: Bundle) {}
                override fun onActivityDestroyed(a: android.app.Activity) {
                    if (createdCount > 0) createdCount--
                    // Backed right out of the app: truly closed.
                    if (createdCount == 0 && startedCount == 0 &&
                        resumedCount == 0
                    ) {
                        scheduleApplyCheck(app)
                    }
                }
            }
        )
    }

    private fun cancelApplyCheck() {
        applyCheck?.let { handler.removeCallbacks(it) }
        applyCheck = null
    }

    private fun scheduleApplyCheck(app: Application) {
        if (pending(app) == null) return
        cancelApplyCheck()
        val check = object : Runnable {
            override fun run() {
                // Foreground again (tool screen, dialog host,
                // returning from picker): never apply now.
                if (startedCount > 0 || resumedCount > 0) return
                val pending = pending(app) ?: return
                if (createdCount == 0 || !processInUse(app)) {
                    applyCheck = null
                    applyNow(app, pending)
                } else {
                    // Still visible behind a picker / share sheet /
                    // permission screen: wait and check again.
                    handler.postDelayed(this, 4000)
                }
            }
        }
        applyCheck = check
        // Grace period: internal screen changes start the next
        // activity before the old one stops, and a quick
        // minimise/reopen must not trigger the change mid-use.
        handler.postDelayed(check, 2500)
    }

    private fun processInUse(app: Application): Boolean {
        return try {
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            // VISIBLE = picker/share on top; PERCEPTIBLE =
            // foreground-service work (encode) still running.
            info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_PERCEPTIBLE
        } catch (_: Throwable) {
            // Unknown: treat as visible so we never apply mid-use;
            // the check retries while backgrounded.
            true
        }
    }
}
