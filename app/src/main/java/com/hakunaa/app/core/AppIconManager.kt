package com.hakunaa.app.core

import android.app.Activity
import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.app.ActivityManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.femilaa.app.R
import java.util.Collections
import java.util.WeakHashMap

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
        IconOption("prism", "Prism Morph", "com.femilaa.app.MainActivityPrism", R.mipmap.ic_icon_prism),
        IconOption("butterfly", "Butterfly Heart", "com.femilaa.app.MainActivityButterfly", R.mipmap.ic_icon_butterfly),
        IconOption("feather", "Feather Heart", "com.femilaa.app.MainActivityFeather", R.mipmap.ic_icon_feather),
        IconOption("anglefish", "Angle Fish", "com.femilaa.app.MainActivityAngleFish", R.mipmap.ic_icon_anglefish),
        IconOption("anglemagic", "Angle Magic", "com.femilaa.app.MainActivityAngleMagic", R.mipmap.ic_icon_anglemagic)
    )

    private const val PREFS = "femilaa_main"
    private const val KEY_CURRENT = "app_icon_current"
    private const val KEY_PENDING = "app_icon_pending"
    private const val KEY_APPLYING = "app_icon_applying"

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
        editor.commit()
    }

    private fun component(context: Context, opt: IconOption) =
        ComponentName(context.packageName, opt.alias)

    /** Aliases the launcher can currently show. DEFAULT counts as
     *  enabled only for Prism (manifest android:enabled=true);
     *  every other alias is manifest-disabled. */
    private fun enabledOptions(context: Context): List<IconOption> {
        val pm = context.packageManager
        return options.filter { opt ->
            try {
                when (pm.getComponentEnabledSetting(component(context, opt))) {
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED -> true
                    PackageManager.COMPONENT_ENABLED_STATE_DEFAULT ->
                        opt.key == options[0].key
                    else -> false
                }
            } catch (_: Throwable) {
                false
            }
        }
    }

    /** Exactly-one invariant: only [option] enabled, all others
     *  explicitly disabled. */
    private fun isExactlyApplied(context: Context, option: IconOption): Boolean {
        val enabled = enabledOptions(context)
        return enabled.size == 1 && enabled[0].key == option.key
    }

    private fun applying(context: Context): IconOption? {
        val key = prefs(context).getString(KEY_APPLYING, null) ?: return null
        return options.firstOrNull { it.key == key }
    }

    /** Target that still needs applying/repair, if any: a pending
     *  Later choice, an interrupted apply (process death between
     *  enabling the new alias and disabling the old ones — the
     *  duplicate-icon bug), or stale multiple-enabled aliases. */
    private fun repairTarget(context: Context): IconOption? {
        pending(context)?.let { return it }
        applying(context)?.let { return it }
        val enabled = enabledOptions(context)
        val cur = current(context)
        return if (enabled.size != 1 || enabled[0].key != cur.key) cur else null
    }

    /** Enable [option]'s alias, disable ALL others, then VERIFY
     *  exactly one alias is enabled. DONT_KILL_APP so applying in
     *  the background never kills a running encode.
     *
     *  v0.1.335 cleared pending and stored current even when a
     *  disable toggle failed or the process died mid-apply, so a
     *  duplicate launcher icon became permanent with no retry.
     *  Now the target is journalled (KEY_APPLYING + pending)
     *  BEFORE any toggle, pending is cleared only after the
     *  exactly-one state is verified, and any failure keeps the
     *  journal so the next background/launch repairs it. */
    fun applyNow(context: Context, option: IconOption): Boolean {
        // Journal first: if the process dies after enabling the
        // new alias but before disabling the old ones, the next
        // launch knows the intended target and repairs the
        // duplicate instead of leaving two icons.
        prefs(context).edit()
            .putString(KEY_APPLYING, option.key)
            .putString(KEY_PENDING, option.key)
            .commit()
        val pm = context.packageManager
        // Enable the new alias FIRST so a launcher entry always
        // exists; only then disable every other alias.
        val ordered = listOf(option) + options.filter { it.key != option.key }
        repeat(3) {
            for (opt in ordered) {
                val state = if (opt.key == option.key)
                    PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                else
                    PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                try {
                    pm.setComponentEnabledSetting(
                        component(context, opt), state,
                        PackageManager.DONT_KILL_APP
                    )
                } catch (_: Throwable) {
                    // Never crash; verification below decides and
                    // the journal keeps the repair alive.
                }
            }
            if (isExactlyApplied(context, option)) {
                prefs(context).edit()
                    .putString(KEY_CURRENT, option.key)
                    .remove(KEY_PENDING)
                    .remove(KEY_APPLYING)
                    .commit()
                return true
            }
        }
        // Not verified: pending + applying stay stored, so the
        // background check / next launch retries until exactly
        // one alias is enabled.
        return false
    }

    private var startedCount = 0
    private var resumedCount = 0
    private var createdCount = 0
    private var installed = false

    // v0.1.356 (H9): every live activity, for the Restart Now
    // guard. Restart Now exits the process; the old guard only
    // checked the video/WhatsApp foreground services, so a
    // PDF / Image / Scanner screen alive under App Icon (its
    // job runs on a plain thread, no service) was killed with
    // its work. Weak keys + explicit removal on destroy, so
    // the set never keeps a dead activity alive.
    private val liveActivities: MutableSet<Activity> =
        Collections.synchronizedSet(
            Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())
        )

    /** True when any screen other than Main / App Icon itself
     *  is alive in the back stack — its job or unsaved state
     *  would die with the process on Restart Now. */
    fun hasOtherLiveActivity(): Boolean {
        return try {
            synchronized(liveActivities) {
                liveActivities.any { activity ->
                    val name = activity.javaClass.name
                    name != "com.hakunaa.app.MainActivity" &&
                        name != "com.hakunaa.app.AppIconActivity"
                }
            }
        } catch (_: Throwable) {
            // Unknown: deferring to Later is always safe.
            true
        }
    }

    /** True when a background thread is currently inside
     *  PDF / Image / Scanner / Video / WhatsApp tool code —
     *  a job that outlived its screen (plain threads are not
     *  stopped by activity destroy) and would be killed
     *  mid-write by Restart Now's process exit. Idle executor
     *  threads carry no app frames, so they do not match.
     *  Checked only on the Restart Now tap. */
    fun hasRunningToolThread(): Boolean {
        return try {
            val me = Thread.currentThread()
            Thread.getAllStackTraces().any { (thread, frames) ->
                thread !== me && thread.isAlive && frames.any { frame ->
                    val name = frame.className
                    name.startsWith("com.hakunaa.app.pdf.") ||
                        name.startsWith("com.hakunaa.app.image.") ||
                        name.startsWith("com.hakunaa.app.scanner.") ||
                        name.startsWith("com.hakunaa.app.video.") ||
                        name.startsWith("com.hakunaa.app.whatsapp.")
                }
            }
        } catch (_: Throwable) {
            true
        }
    }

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
        // Stale duplicate / interrupted apply from a previous
        // process: repair it when safely backgrounded. If this
        // process is a foreground launch, the activity start
        // cancels the check and process importance blocks it;
        // it then runs on the next true exit/background.
        if (repairTarget(app) != null) scheduleApplyCheck(app)
        app.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(a: android.app.Activity, b: Bundle?) {
                    createdCount++
                    liveActivities.add(a)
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
                    // Home / recents / Back-out all pass through
                    // pause first: start the exit check early so
                    // the apply lands before a quick recents-swipe
                    // can kill the process. The importance guard
                    // still blocks picker/share/permission screens
                    // and a running encode, and any activity
                    // resuming cancels the check.
                    if (resumedCount == 0) scheduleApplyCheck(app)
                }
                override fun onActivityStopped(activity: android.app.Activity) {
                    if (startedCount > 0) startedCount--
                    if (startedCount == 0 && resumedCount == 0) {
                        scheduleApplyCheck(app)
                    }
                }
                override fun onActivitySaveInstanceState(a: android.app.Activity, b: Bundle) {}
                override fun onActivityDestroyed(a: android.app.Activity) {
                    liveActivities.remove(a)
                    if (createdCount > 0) createdCount--
                    // Backed right out of the app: truly closed.
                    if (createdCount == 0 && startedCount == 0 &&
                        resumedCount == 0
                    ) {
                        // Every activity destroyed = truly closed;
                        // apply right away, no waiting.
                        val target = repairTarget(app)
                        if (target != null) {
                            cancelApplyCheck()
                            if (!applyNow(app, target)) {
                                scheduleApplyCheck(app)
                            }
                        }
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
        if (repairTarget(app) == null) return
        cancelApplyCheck()
        val check = object : Runnable {
            override fun run() {
                // Foreground again (tool screen, dialog host,
                // returning from picker): never apply now.
                if (startedCount > 0 || resumedCount > 0) return
                val target = repairTarget(app) ?: return
                if (createdCount == 0 || !processInUse(app)) {
                    applyCheck = null
                    if (!applyNow(app, target)) {
                        // Unverified (a toggle failed): keep
                        // retrying while backgrounded; journal
                        // also repairs on next launch.
                        handler.postDelayed(this, 1000)
                        applyCheck = this
                    }
                } else {
                    // Still visible behind a picker / share sheet /
                    // permission screen: wait and check again.
                    handler.postDelayed(this, 100)
                }
            }
        }
        applyCheck = check
        // Short grace only: internal screen changes start the
        // next activity before the old one stops, and the
        // process-importance drop after Home needs a moment to
        // register. 150ms + 100ms re-checks land the apply well
        // under a second after exit — before a quick
        // recents-swipe can kill the process — while the
        // importance check still blocks the picker/share-sheet
        // case; any activity returning cancels the check. If
        // the process is killed anyway (swipe/force-stop), the
        // journalled pending choice repairs on next launch.
        handler.postDelayed(check, 150)
    }

    private fun processInUse(app: Application): Boolean {
        return try {
            val info = ActivityManager.RunningAppProcessInfo()
            ActivityManager.getMyMemoryState(info)
            // FOREGROUND_SERVICE (encode running) and VISIBLE
            // (picker/share/permission screen on top, app still
            // in use) block the apply. PERCEPTIBLE or lower
            // priority means truly backgrounded (Home/close) —
            // v0.1.334 also blocked PERCEPTIBLE, so the icon
            // only changed after a long delay or a reopen.
            info.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_VISIBLE
        } catch (_: Throwable) {
            // Unknown: treat as visible so we never apply mid-use;
            // the check retries while backgrounded.
            true
        }
    }
}
