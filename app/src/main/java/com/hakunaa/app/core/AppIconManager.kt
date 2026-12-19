package com.hakunaa.app.core

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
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
    private var installed = false

    /** Apply a pending Later choice once the app is fully in the
     *  background (user closed/minimised it). */
    fun install(app: Application) {
        if (installed) return
        installed = true
        app.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityStarted(activity: android.app.Activity) {
                    startedCount++
                }
                override fun onActivityStopped(activity: android.app.Activity) {
                    startedCount--
                    if (startedCount <= 0) {
                        startedCount = 0
                        val pending = pending(app)
                        if (pending != null) applyNow(app, pending)
                    }
                }
                override fun onActivityCreated(a: android.app.Activity, b: Bundle?) {}
                override fun onActivityResumed(a: android.app.Activity) {}
                override fun onActivityPaused(a: android.app.Activity) {}
                override fun onActivitySaveInstanceState(a: android.app.Activity, b: Bundle) {}
                override fun onActivityDestroyed(a: android.app.Activity) {}
            }
        )
    }
}
