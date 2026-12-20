package com.hakunaa.app.core

import android.app.Activity
import android.graphics.Color
import android.view.View
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

/** Status bar, the professional way (v0.1.98). Like
 *  CamScanner and other apps, the bar is TRANSPARENT and
 *  handled DYNAMICALLY — never a solid colour band:
 *  - The screen's own background runs seamlessly behind the
 *    bar, so there is NO colour difference or edge at the
 *    top — light screens stay light, dark screens stay dark.
 *  - The icons adapt to the screen: DARK icons on a light
 *    screen, LIGHT icons on a dark screen.
 *  - The activity's root layout takes the status bar inset
 *    as padding, so its CONTENT (buttons, top bar) sits
 *    below the bar while its BACKGROUND extends behind it.
 *  Call once in each Activity's onCreate, after
 *  setContentView, with true for a light screen and false
 *  for a dark one.
 *  applyInsets (v0.1.102): pass false for a full-screen
 *  camera screen (Book) whose PREVIEW must run truly
 *  edge-to-edge behind the bar — no inset padding, no
 *  black band at the top. The screen's own buttons then
 *  place themselves below the bar with explicit margins.
 *
 *  Navigation bar (2026-12-07, user phone test): on a
 *  3-BUTTON navigation phone the bar is tall, and the PDF /
 *  Video tool overlays' bottom buttons slid UNDER it and
 *  could not be tapped (gesture navigation's thin bar hid
 *  the bug on the user's own phone; Image tools were fine
 *  because their screens live inside the padded root). Two
 *  parts to the fix:
 *  - setup() no longer uses fitsSystemWindows on the root:
 *    that CONSUMED the insets, so a full-screen overlay
 *    added later as a SIBLING of the root (PdfToolsActivity
 *    / VideoToolsActivity tool screens, added to
 *    android.R.id.content) never received them and got no
 *    bottom padding. The root now takes the same system-bar
 *    insets as padding through a listener that returns the
 *    insets UNCONSUMED, so overlays receive them too — on
 *    the first dispatch and on every later one (e.g. the
 *    user switches navigation mode).
 *  - applyNavigationBarBottomPadding() gives such an
 *    overlay root the REAL navigation-bar bottom inset on
 *    top of its own bottom padding, so its bottom action
 *    bar sits above the bar in both navigation modes. */
object StatusBar {

    fun setup(
        activity: Activity,
        lightBackground: Boolean,
        applyInsets: Boolean = true,
        // v0.1.349: screens with the shared bottom navigation
        // (Main / Files / Help / Privacy) pass true — the nav
        // bar itself then absorbs the REAL navigation-bar
        // bottom inset (its solid background extends through
        // the gesture / 3-button area, 0 when navigation is
        // hidden), so the root must NOT also pad the bottom
        // or there would be a dead gap under the nav. Every
        // other screen keeps the root bottom padding.
        bottomNavOwnsNavigationInset: Boolean = false
    ) {
        val window = activity.window
        // Edge-to-edge: the content runs behind the system
        // bars, and the status bar itself is transparent.
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        // Icon colour follows the screen behind the bar.
        WindowInsetsControllerCompat(window, window.decorView)
            .isAppearanceLightStatusBars = lightBackground
        if (!applyInsets) return
        // The root layout consumes the status bar inset as
        // padding: content below the bar, background behind
        // it — one seamless screen, no band, no overlap.
        // (v0.1.133, Batch 17: DpAdjustActivity and
        // ImageToPdfActivity called this BEFORE setContentView,
        // so getChildAt(0) was null and the inset was silently
        // never applied — the header overlapped the status bar.
        // If the content view is not there yet, retry once it
        // is attached instead of silently doing nothing.)
        val content = activity.findViewById<ViewGroup>(android.R.id.content)
        val root = content.getChildAt(0)
        if (root != null) {
            applyRootInsets(root, bottomNavOwnsNavigationInset)
        } else {
            content.post {
                val lateRoot = content.getChildAt(0)
                if (lateRoot != null) {
                    applyRootInsets(lateRoot, bottomNavOwnsNavigationInset)
                }
            }
        }
    }

    /** The root takes the system-bar insets as padding —
     *  exactly what fitsSystemWindows did before — but the
     *  insets are returned UNCONSUMED so full-screen overlays
     *  added later as siblings of the root still receive
     *  them (see the object doc). No child in the app
     *  consumes insets itself, so nothing double-pads. */
    private fun applyRootInsets(
        root: View,
        bottomNavOwnsNavigationInset: Boolean
    ) {
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            view.setPadding(
                bars.left, bars.top, bars.right,
                if (bottomNavOwnsNavigationInset) 0 else bars.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    /** Add the REAL navigation-bar bottom inset to [view]'s
     *  bottom padding, on top of [baseBottomPaddingPx] (the
     *  view's own designed bottom padding). For full-screen
     *  overlays added to android.R.id.content, whose bottom
     *  action bar would otherwise slide under a tall
     *  3-button navigation bar. The view's left/top/right
     *  padding is captured as-is and never changed, so the
     *  top (status bar) handling is untouched. Gesture
     *  navigation reports a small inset, so the padding
     *  stays small there. */
    fun applyNavigationBarBottomPadding(view: View, baseBottomPaddingPx: Int) {
        applyNavigationBarPadding(
            view,
            includeLeft = false,
            includeRight = false,
            baseBottomPaddingPx = baseBottomPaddingPx
        )
    }

    /** Like [applyNavigationBarBottomPadding], but also adds
     *  the navigation-bar inset on the left and/or right —
     *  for a landscape screen (Book) where a 3-button bar
     *  can sit on a SIDE instead of the bottom. The view's
     *  current padding is the base on every side except the
     *  bottom, which uses [baseBottomPaddingPx] (pass the
     *  view's current bottom padding for the designed one). */
    fun applyNavigationBarPadding(
        view: View,
        includeLeft: Boolean,
        includeRight: Boolean,
        baseBottomPaddingPx: Int = view.paddingBottom
    ) {
        val baseLeft = view.paddingLeft
        val baseTop = view.paddingTop
        val baseRight = view.paddingRight
        ViewCompat.setOnApplyWindowInsetsListener(view) { v, insets ->
            val nav = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
            v.setPadding(
                baseLeft + if (includeLeft) nav.left else 0,
                baseTop,
                baseRight + if (includeRight) nav.right else 0,
                baseBottomPaddingPx + nav.bottom
            )
            insets
        }
        // The overlay is usually not attached yet when this is
        // called (it is added to android.R.id.content right
        // after) — request the insets once it attaches, so
        // the first layout already has the padding. Later
        // dispatches reach it through the hierarchy because
        // the activity root no longer consumes the insets.
        if (view.isAttachedToWindow) {
            ViewCompat.requestApplyInsets(view)
        } else {
            view.addOnAttachStateChangeListener(
                object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) {
                        v.removeOnAttachStateChangeListener(this)
                        ViewCompat.requestApplyInsets(v)
                    }

                    override fun onViewDetachedFromWindow(v: View) = Unit
                }
            )
        }
    }
}
