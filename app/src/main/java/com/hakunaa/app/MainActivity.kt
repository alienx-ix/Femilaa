package com.hakunaa.app

import com.femilaa.app.R

import android.animation.ValueAnimator
import android.app.ActivityOptions
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationManagerCompat
import com.hakunaa.app.core.CacheManager
import com.hakunaa.app.core.StatusBar
import com.hakunaa.app.files.FilesActivity
import com.hakunaa.app.scanner.ScannerActivity
import com.hakunaa.app.ui.BubbleCard
import com.hakunaa.app.ui.EXTRA_MAIN_TAB
import com.hakunaa.app.ui.EXTRA_OPEN_TOOL
import com.hakunaa.app.ui.EXTRA_SHOW_INTRO
import com.hakunaa.app.ui.MainBottomNav
import com.hakunaa.app.ui.MainColors
import com.hakunaa.app.ui.MainNavTab
import com.hakunaa.app.ui.MainTool
import com.hakunaa.app.ui.ToolCatalogue
import com.hakunaa.app.ui.ToolSearch
import com.hakunaa.app.ui.buildMainBottomNav
import com.hakunaa.app.ui.chevron
import com.hakunaa.app.ui.dp
import com.hakunaa.app.ui.iconView
import com.hakunaa.app.ui.ovalBg
import com.hakunaa.app.ui.roundedBg
import com.hakunaa.app.ui.textView
import com.hakunaa.app.ui.toolTile
import com.hakunaa.app.ui.waveColor

/**
 * Main UI redesign (Home / Favorites / Profile in one activity,
 * switched by the bottom nav; Scanner and Files open their existing
 * activities). UI ONLY — every tool opens the same existing activity
 * the old home cards opened. Built in code to match the approved
 * mockups exactly (square category boxes, one soft bubble per card,
 * raised sky-blue Scanner button).
 */
class MainActivity : AppCompatActivity() {

    private enum class Tab { HOME, FAVORITES, PROFILE }

    private var tab = Tab.HOME
    private lateinit var homePage: View
    private lateinit var favoritesPage: View
    private lateinit var profilePage: View
    private lateinit var favoritesGrid: LinearLayout
    private lateinit var favoritesEmpty: View
    private lateinit var favoritesCount: TextView
    private lateinit var favoritesSearch: EditText
    private lateinit var homeSections: LinearLayout
    private lateinit var favoritesHint: TextView
    private lateinit var bottomNav: MainBottomNav
    // Dropdown search (user direction): tapping the Home search bar
    // opens a compact dropdown panel UNDER the bar with the 3-5
    // most related tools; Home stays visible behind/below it and
    // is never hidden or rebuilt. Tap outside / Back / clear closes.
    private lateinit var searchScrim: View
    private lateinit var searchDropdown: LinearLayout
    private lateinit var searchInput: EditText
    private lateinit var searchClear: View
    private lateinit var searchResults: LinearLayout
    private var searchOpen = false
    private var versionName: String = ""
    private var themeValue: TextView? = null
    private var cacheValue: TextView? = null
    private var notifValue: TextView? = null
    private var profileIcon: ImageView? = null
    // v0.1.356: App Icon row value — refreshed on resume
    // (it showed the old icon name after a picker change).
    private var appIconValue: TextView? = null
    // Splash Candy Pop (v0.1.344): cold launcher overlay only.
    private var splashOverlay: View? = null
    private var splashDismiss: Runnable? = null
    private var splashAnimator: ValueAnimator? = null
    private val splashHandler = Handler(Looper.getMainLooper())

    private val prefs get() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    // v0.1.364: double-tap guard for Home tool cards / Scanner /
    // Files — a fast second tap launched a duplicate screen on
    // top of the first. One launch per 700ms; onResume resets
    // it, so returning and tapping again works at once.
    private var lastLaunchAtMs = 0L
    private fun launchAllowed(): Boolean {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastLaunchAtMs < 700L) return false
        lastLaunchAtMs = now
        return true
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ensureDefaultFavorites()
        setContentView(R.layout.activity_main)

        // Status bar (v0.1.97): keep it visible, no overlap. The root
        // also takes the REAL navigation-bar inset as bottom padding,
        // so the bottom nav sits above a tall 3-button bar too.
        StatusBar.setup(this, true, bottomNavOwnsNavigationInset = true)

        // Installed version, shown small on Home and in Profile, so a
        // test result can always be tied to the exact build that ran.
        versionName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Throwable) {
            ""
        }

        val root = findViewById<FrameLayout>(R.id.mainRoot)
        // The raised Scanner circle overlaps the top edge of the
        // bottom nav (negative top margin). EVERY ancestor must let
        // it draw outside the nav's bounds — clipChildren defaults to
        // true, which is exactly what clipped the circle's top flat
        // on the v0.1.287 phone screenshot (nav/row/cell already had
        // it off; shell, content and root did not).
        root.clipChildren = false
        root.clipToPadding = false
        val shell = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(com.hakunaa.app.core.AppTheme.page(Color.WHITE))
            clipChildren = false
            clipToPadding = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(shell)

        val content = FrameLayout(this).apply {
            // Solid bottom nav (v0.1.349): page content CLIPS to
            // the area above the nav, so a long Profile/Home
            // scroll can never draw under/behind the nav or into
            // the system navigation area (the Files overlap fix
            // of 2026-12-12, now applied to Main too). The raised
            // Scanner circle is in the nav, a sibling of this
            // content under the shell, so shell/root keep clip
            // off and the circle still overlaps the nav top edge.
            clipChildren = true
            clipToPadding = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        shell.addView(content)
        homePage = buildHome()
        favoritesPage = buildFavorites()
        profilePage = buildProfile()
        content.addView(homePage)
        content.addView(favoritesPage)
        content.addView(profilePage)
        bottomNav = buildMainBottomNav(
            active = MainNavTab.HOME,
            onHome = { showTab(Tab.HOME) },
            onFavorites = { showTab(Tab.FAVORITES) },
            onScanner = {
                if (launchAllowed()) {
                    startActivity(Intent(this, ScannerActivity::class.java))
                }
            },
            onFiles = { openFiles() },
            onProfile = { showTab(Tab.PROFILE) }
        )
        shell.addView(bottomNav.view)
        showTab(tabFromIntent(intent))

        // Splash (v0.1.344): ONLY a fresh launcher entry
        // (cold start / new process / Restart Now via alias).
        // Warm resume never reaches onCreate; rotation, theme
        // recreate and process-death restore carry a saved
        // state, and in-app returns (Files/Profile tabs) have
        // no ACTION_MAIN — none of those replay the splash.
        // v0.1.358 (L6): a crash whose screen was blocked
        // from background shows now, on this launch.
        val pendingCrash = try {
            val f = java.io.File(filesDir, "crash/pending.txt")
            // v0.1.364: a weeks-old marker is stale (same 7-day
            // life as the crash logs) — drop it instead of
            // surprising the user with an ancient crash. A fresh
            // marker is NOT deleted here: CrashReportActivity
            // deletes it once its screen is actually shown, so
            // a failed launch keeps it for the next launch
            // instead of losing the report.
            if (f.exists() && f.length() > 0L &&
                System.currentTimeMillis() - f.lastModified() >
                7L * 24 * 60 * 60 * 1000
            ) {
                try { f.delete() } catch (_: Throwable) { }
                null
            } else if (f.exists() && f.length() > 0L) {
                f.readText().take(4000)
            } else null
        } catch (_: Throwable) {
            null
        }
        if (pendingCrash != null) {
            try {
                startActivity(
                    Intent(this, CrashReportActivity::class.java)
                        .putExtra(
                            CrashReportActivity.EXTRA_DETAIL,
                            pendingCrash
                        )
                )
            } catch (_: Throwable) {
            }
        } else if (savedInstanceState == null &&
            intent?.action == Intent.ACTION_MAIN
        ) {
            showSplash(root)
        }

        // Cache cycle (v0.1.249, off-thread since 2026-12-06): delete
        // expired cache files on app start.
        Thread {
            try {
                CacheManager.cleanExpired(this)
            } catch (_: Throwable) {
            }
        }.start()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Returning from the Files tab's bottom navigation lands on
        // the tapped tab (Files finishes itself, Main was underneath).
        showTab(tabFromIntent(intent))
    }

    private fun tabFromIntent(intent: Intent?): Tab =
        when (intent?.getStringExtra(EXTRA_MAIN_TAB)) {
            "favorites" -> Tab.FAVORITES
            "profile" -> Tab.PROFILE
            else -> Tab.HOME
        }

    override fun onResume() {
        super.onResume()
        lastLaunchAtMs = 0L
        // Notification state can change in system Settings while away.
        notifValue?.text = if (notificationsOn()) "On" else "Off"
        // App Icon choice can change in the picker while away
        // (Later pending included): Profile top box shows the
        // currently selected icon.
        profileIcon?.setImageResource(
            com.hakunaa.app.core.AppIconManager.effective(this).iconRes
        )
        appIconValue?.text =
            com.hakunaa.app.core.AppIconManager.effective(this).name
    }

    override fun onDestroy() {
        splashAnimator?.cancel()
        splashAnimator = null
        splashDismiss?.let { splashHandler.removeCallbacks(it) }
        splashDismiss = null
        splashOverlay = null
        super.onDestroy()
    }

    /** Splash Candy Pop fix (v0.1.345; timing v0.1.346;
     *  size/weight/fade v0.1.347): ONE
     *  full-screen canvas
     *  view draws the current selected icon, the lowercase
     *  heavy-italic "femilaa" wordmark (all letters one colour)
     *  and the heart/sparkle accents, every position computed
     *  from the view's own width/height — exact centre on every
     *  screen. (v0.1.343 used nested wrap-content layouts whose
     *  MATCH_PARENT accents child expanded to the full screen,
     *  pushing the icon to the top and the word to the left.)
     *  Attached to the decor view so system-bar padding cannot
     *  shift the centre. Light #F6F7F9 / Dark #0F1216 matched
     *  window + system-splash backgrounds: no white flash.
     *  Timeline 1.30s: icon grow/fade, word fade/rise, hold,
     *  then the WHOLE splash (background + icon + shadow +
     *  wordmark) fades as ONE composited layer into the
     *  already-built Home, so the dark centre icon can never
     *  linger as a ghost (v0.1.346 faded each element over
     *  Home separately, which over-weighted the icon).
     *  Icon/wordmark 12% smaller, wordmark letters lighter
     *  (same Candy artwork, heart/sparkles unchanged). Cold
     *  launcher entry only (caller checks savedInstanceState +
     *  ACTION_MAIN); taps consumed; Back exits. */
    private fun showSplash(root: FrameLayout) {
        val dark = com.hakunaa.app.core.AppTheme.isDark(this)
        val bg = if (dark) com.hakunaa.app.core.AppTheme.BG
            else Color.parseColor("#F6F7F9")
        try {
            window.setBackgroundDrawable(ColorDrawable(bg))
            if (Build.VERSION.SDK_INT >= 31) {
                splashScreen.setOnExitAnimationListener { it.remove() }
            }
        } catch (_: Throwable) {
        }
        val overlay = SplashView(
            this, dark, bg,
            com.hakunaa.app.core.AppIconManager.effective(this).iconRes
        ).apply {
            isClickable = true
            isFocusable = true
            contentDescription = "Femilaa"
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        (window.decorView as ViewGroup).addView(overlay)
        splashOverlay = overlay
        // v0.1.358 (L3): tap dismisses the splash at once
        // (was: taps consumed/blocked for the full 1.3s),
        // and the timeline starts part-faded so the first
        // frame is never a blank background.
        overlay.setOnClickListener {
            splashAnimator?.cancel()
            splashAnimator = null
            splashDismiss?.let { splashHandler.removeCallbacks(it) }
            splashDismiss = null
            splashOverlay = null
            (overlay.parent as? ViewGroup)?.removeView(overlay)
        }
        overlay.setTime(120f)
        val animator = ValueAnimator.ofFloat(120f, 1300f).apply {
            duration = 1180
            interpolator = android.view.animation.LinearInterpolator()
            addUpdateListener { overlay.setTime(it.animatedValue as Float) }
        }
        splashAnimator = animator
        overlay.post {
            if (splashOverlay === overlay && !isFinishing && !isDestroyed) {
                animator.start()
            }
        }
        val dismiss = Runnable {
            if (splashOverlay !== overlay) return@Runnable
            splashOverlay = null
            splashDismiss = null
            splashAnimator = null
            (overlay.parent as? ViewGroup)?.removeView(overlay)
        }
        splashDismiss = dismiss
        splashHandler.postDelayed(dismiss, 1320)
    }

    /** Full-screen Candy Pop splash canvas. Geometry is pure
     *  width/height maths: icon centre x = w/2, the whole
     *  icon+word block centred vertically, word centred under
     *  the icon, accents placed from the measured word bounds. */
    private class SplashView(
        context: Context,
        private val dark: Boolean,
        private val bg: Int,
        iconRes: Int
    ) : View(context) {
        private val d = resources.displayMetrics.density
        private fun px(v: Float) = v * d
        private var timeMs = 0f

        private val iconBitmap: Bitmap? = try {
            val dr = context.getDrawable(iconRes)
            if (dr == null) null else {
                val size = px(184f).toInt().coerceAtLeast(1)
                val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                dr.setBounds(0, 0, size, size)
                dr.draw(Canvas(bmp))
                bmp
            }
        } catch (_: Throwable) {
            null
        }

        private val bgPaint = Paint()
        private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#021C57")
            setShadowLayer(px(10f), 0f, px(5f), Color.argb(70, 15, 23, 42))
        }
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        // Exact approved candy-final wordmark artwork (font,
        // heart and sparkles as in the image Alien approved),
        // light/dark variants; drawn scaled by screen width.
        private val wordBitmap: Bitmap? = try {
            BitmapFactory.decodeResource(
                resources,
                if (dark) R.drawable.splash_wordmark_dark
                else R.drawable.splash_wordmark_light
            )
        } catch (_: Throwable) {
            null
        }
        private val wordPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        // Fade-out layer (v0.1.347): the whole splash is drawn
        // opaque into this layer and the layer alpha alone
        // crossfades into Home — one uniform invisible fade.
        private val layerPaint = Paint()

        fun setTime(ms: Float) {
            timeMs = ms
            invalidate()
        }

        private fun ease(t: Float): Float {
            val c = t.coerceIn(0f, 1f)
            return 1f - (1f - c) * (1f - c) * (1f - c)
        }

        // Fade-out only (v0.1.346): smootherstep starts and
        // ends at zero velocity, so the crossfade eases in
        // gently instead of dropping at full speed (ease-out).
        private fun smooth(t: Float): Float {
            val c = t.coerceIn(0f, 1f)
            return c * c * c * (c * (c * 6f - 15f) + 10f)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            // Timeline (total 1.30s): icon 0-560, word
            // 170-690, hold to 820, smooth fade-out 820-1300
            // (480ms, smootherstep) into Home beneath.
            val outAlpha = if (timeMs <= 820f) 1f
                else 1f - smooth((timeMs - 820f) / 480f)
            if (outAlpha <= 0f) return // fully invisible
            // ONE layer for background + icon + shadow + word:
            // composited opaque first, then faded uniformly.
            // (Per-element alpha over Home left the dark icon
            // and its shadow visibly darker than everything
            // else mid-fade — the v0.1.346 ghost.)
            layerPaint.alpha = (255f * outAlpha + 0.5f).toInt()
                .coerceIn(0, 255)
            val layer = canvas.saveLayer(0f, 0f, w, h, layerPaint)
            bgPaint.color = bg
            bgPaint.alpha = 255
            canvas.drawRect(0f, 0f, w, h, bgPaint)

            val iconT = ease(timeMs / 560f)
            val wordT = ease((timeMs - 170f) / 520f)
            val grow = 1f + 0.025f * (1f - outAlpha)

            // Candy-final proportions (1080-wide approved image):
            // icon 278, gap 62, wordmark artwork 781x180,
            // scaled 0.88 (v0.1.347: icon and name a bit
            // smaller, professional size; on a 360dp screen
            // icon ~82dp, wordmark ~229dp wide, no clipping).
            val unit = minOf(w / 1080f, px(110f) / 278f) * 0.88f
            val iconSize = 278f * unit
            val gap = 62f * unit
            val wordW = 781f * unit
            val wordH = 180f * unit
            val blockH = iconSize + gap + wordH
            val cx = w / 2f
            val blockTop = h / 2f - blockH / 2f

            canvas.save()
            canvas.scale(grow, grow, cx, h / 2f)
            // Icon: exact centre horizontally, grow + fade.
            val s = iconSize * (0.78f + 0.22f * iconT)
            val iconRect = RectF(cx - s / 2f, blockTop + (iconSize - s) / 2f,
                cx + s / 2f, blockTop + (iconSize + s) / 2f)
            val iconAlpha = (255 * iconT).toInt()
            shadowPaint.alpha = iconAlpha
            canvas.drawRoundRect(iconRect, px(22f) * s / iconSize,
                px(22f) * s / iconSize, shadowPaint)
            val bmp = iconBitmap
            if (bmp != null) {
                iconPaint.alpha = iconAlpha
                canvas.save()
                val clip = Path().apply {
                    addRoundRect(iconRect, px(22f) * s / iconSize,
                        px(22f) * s / iconSize, Path.Direction.CW)
                }
                canvas.clipPath(clip)
                canvas.drawBitmap(bmp, null, iconRect, iconPaint)
                canvas.restore()
            }
            // Wordmark artwork: centred under icon, fade + rise.
            val wm = wordBitmap
            if (wm != null) {
                val rise = 14f * unit * (1f - wordT)
                val top = blockTop + iconSize + gap + rise
                wordPaint.alpha = (255 * wordT).toInt()
                canvas.drawBitmap(
                    wm, null,
                    RectF(cx - wordW / 2f, top, cx + wordW / 2f, top + wordH),
                    wordPaint
                )
            }
            canvas.restore()
            canvas.restoreToCount(layer)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when {
            // Back during the splash exits, as on Home; the
            // pending dismiss must not fire after finish.
            splashOverlay != null -> {
                splashAnimator?.cancel()
                splashAnimator = null
                splashDismiss?.let { splashHandler.removeCallbacks(it) }
                splashDismiss = null
                splashOverlay = null
                finish()
            }
            // Back first closes the search dropdown; Home
            // underneath was never touched.
            searchOpen -> closeSearch()
            tab != Tab.HOME -> showTab(Tab.HOME)
            else -> super.onBackPressed()
        }
    }

    // ------------------------------------------------------------------
    // Navigation helpers
    // ------------------------------------------------------------------

    private fun openTool(tool: MainTool) {
        if (!launchAllowed()) return
        // Quick-pick / Favorites / search tools: the tool id rides
        // along and the receiving activity shows that tool's
        // EXISTING intro popup first (icon + bullets + Back /
        // Pick) — never the picker directly (user 2026-12-14).
        // Back from the intro returns here; Pick runs the tool's
        // normal entry. Category boxes carry their category id,
        // which no receiver routes, so they land on their menu
        // exactly as before. WhatsApp / Scanner / Files have no
        // intro popup and open directly as before.
        val intent = Intent(this, tool.destination).apply {
            putExtra(EXTRA_OPEN_TOOL, tool.id)
            if (tool.direct && tool.category in
                setOf("PDF tool", "Video tool", "Image tool")
            ) {
                putExtra(EXTRA_SHOW_INTRO, true)
            }
        }
        if (tool.destination == FilesActivity::class.java) {
            // Files is a bottom-nav tab: instant switch, no slide.
            intent.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
            startActivity(intent, ActivityOptions.makeCustomAnimation(this, 0, 0).toBundle())
            @Suppress("DEPRECATION")
            overridePendingTransition(0, 0)
        } else {
            startActivity(intent)
        }
    }

    private fun showTab(newTab: Tab) {
        if (searchOpen) closeSearch()
        tab = newTab
        homePage.visibility = if (newTab == Tab.HOME) View.VISIBLE else View.GONE
        favoritesPage.visibility = if (newTab == Tab.FAVORITES) View.VISIBLE else View.GONE
        profilePage.visibility = if (newTab == Tab.PROFILE) View.VISIBLE else View.GONE
        if (::bottomNav.isInitialized) {
            bottomNav.setActive(
                when (newTab) {
                    Tab.HOME -> MainNavTab.HOME
                    Tab.FAVORITES -> MainNavTab.FAVORITES
                    Tab.PROFILE -> MainNavTab.PROFILE
                }
            )
        }
        if (newTab == Tab.FAVORITES) refreshFavorites()
    }

    /** Files tab: separate activity, instant tab-switch (no slide). */
    private fun openFiles() {
        if (!launchAllowed()) return
        val intent = Intent(this, FilesActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION)
        startActivity(intent, ActivityOptions.makeCustomAnimation(this, 0, 0).toBundle())
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun pageScroll(content: LinearLayout): ScrollView = ScrollView(this).apply {
        setBackgroundColor(com.hakunaa.app.core.AppTheme.page(Color.WHITE))
        isFillViewport = true
        // No visible scrollbar bar on Main UI pages (user correction).
        isVerticalScrollBarEnabled = false
        isHorizontalScrollBarEnabled = false
        scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
        // v0.1.349: scrolled rows clip at the viewport edge
        // (above the bottom nav), never under it.
        clipChildren = true
        clipToPadding = true
        layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        addView(content)
    }

    private fun pageColumn(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        // Bottom 32dp (v0.1.348): clears the raised Scanner circle
        // (20dp above the nav) so the last row / Favorites hint is
        // never under it when the page is scrolled to the end or
        // the content fills a short screen. Top-anchored content
        // does not move; on tall Favorites the flexible spacer
        // absorbs the extra 12dp, so the hint stays put there too.
        setPadding(dp(20), dp(14), dp(20), dp(32))
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private fun sectionTitle(text: String): TextView =
        textView(text, 18f, MainColors.text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(20); bottomMargin = dp(12) }
        }

    // ------------------------------------------------------------------
    // Home
    // ------------------------------------------------------------------

    /**
     * Home, laid out to FILL the screen on tall phones (v0.1.287
     * phone test: ~25% dead space under Categories). The column is
     * measured at least as tall as the ScrollView viewport
     * (isFillViewport), and weighted spacers between the sections
     * absorb whatever height is left over, so the rhythm stretches
     * evenly instead of pooling at the bottom. On a short screen
     * the spacers sit at their minimum heights and the page simply
     * scrolls, exactly as before. Element sizes also step up a
     * little on wide/tall screens (Quick tiles, search, title).
     */
    private fun buildHome(): View {
        val col = pageColumn()
        // Slightly wider side margins on wide phones keep the square
        // category boxes from growing out of proportion.
        val widthDp = resources.configuration.screenWidthDp
        val heightDp = resources.configuration.screenHeightDp
        val sidePad = if (widthDp >= 400) 24 else 20
        col.setPadding(dp(sidePad), dp(16), dp(sidePad), dp(16))
        val tall = heightDp >= 780

        // Title only (user correction: no version text on Home;
        // version stays in Profile). Exact splash Candy Pop
        // wordmark artwork (lowercase italic "femilaa" + pink
        // heart/sparkles), Light/Dark variants, so Home matches
        // the splash font/heart exactly; v0.1.347 uses the
        // lighter-weight letters and a slightly smaller
        // 31dp tall x 134dp wide (781x180 artwork ratio),
        // fitting a 360dp screen inside the side padding with
        // room to spare.
        col.addView(ImageView(this).apply {
            setImageResource(
                if (com.hakunaa.app.core.AppTheme.isDark(this@MainActivity))
                    R.drawable.splash_wordmark_dark
                else R.drawable.splash_wordmark_light
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Femilaa"
            layoutParams = LinearLayout.LayoutParams(dp(134), dp(31))
        })

        col.addView(buildHomeSearchBar())

        homeSections = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        col.addView(homeSections)

        addHomeSpacer(homeSections, minDp = 24, weight = 1f)

        // Quick pick (no "See all" — removed per user; search
        // above covers finding every tool).
        val quickHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        quickHeader.addView(textView("Quick pick", 18f, MainColors.text, bold = true)
            .apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
        homeSections.addView(quickHeader)

        // One row of 5 quick tools (original icons + labels). Tile
        // size follows the cell width so the row fills its width on
        // wide phones instead of floating small in the middle.
        val cellDp = (widthDp - sidePad * 2 - 8 * 4) / 5
        // Tile never wider than its cell (v0.1.348): the old 56dp
        // floor overflowed the ~50dp cell on a 320dp screen.
        // Normal widths are untouched (360dp cell 57 -> tile 57,
        // 411dp cell 66 -> tile 66, exactly as before).
        val tileDp = cellDp.coerceAtMost(68)
        val quickRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(12) }
        }
        for ((index, tool) in ToolCatalogue.quickPick.withIndex()) {
            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { if (index > 0) marginStart = dp(8) }
                isClickable = true
                isFocusable = true
                setOnClickListener { openTool(tool) }
            }
            cell.addView(toolTile(tool, tileDp = tileDp, iconDp = tileDp * 2 / 3, radiusDp = 16f))
            // Uniform forced two-line labels: every cell breaks at
            // the same point, so no label wraps awkwardly or sits
            // on a different baseline (Merge PDF was single-line).
            val quickLabel = when (tool.id) {
                "compress_pdf" -> "Compress\nPDF"
                "merge_pdf" -> "Merge\nPDF"
                // Forced break like the others (v0.1.348): the raw
                // 3-word name wrapped to 3 lines at large font and
                // maxLines=2 hid "Resize". At normal font it already
                // broke exactly here, so the look is unchanged.
                "image_govt_form" -> "Govt Form\nResize"
                "compress_image" -> "Compress\nImage"
                "compress_video" -> "Compress\nVideo"
                "video_convert" -> "Convert\nVideo"
                else -> tool.name
            }
            cell.addView(textView(quickLabel, quickLabelSize(cellDp), MainColors.text).apply {
                gravity = Gravity.CENTER
                maxLines = 2
                setLineSpacing(0f, 1.05f)
                // Two full lines at the fitted size, never less
                // than the original 36dp (normal font: 36dp).
                minHeight = maxOf(dp(36), lineHeight * 2)
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            })
            quickRow.addView(cell)
        }
        homeSections.addView(quickRow)

        addHomeSpacer(homeSections, minDp = 28, weight = 1.15f)

        homeSections.addView(textView("Categories", 18f, MainColors.text, bold = true)
            .apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(12) }
            })

        // 2x2 PERFECT-SQUARE category boxes (BubbleCard measures
        // height = width, so they stay square at any screen width).
        val categories = listOf(
            "pdf_tools" to "16 tools",
            "video_tools" to "10 tools",
            "image_tools" to "10 tools",
            "whatsapp" to "3 types"
        )
        for (row in 0..1) {
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { if (row > 0) topMargin = dp(14) }
            }
            for (c in 0..1) {
                val (id, count) = categories[row * 2 + c]
                val tool = ToolCatalogue.byId(id)!!
                val card = categoryCard(tool, count)
                card.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { if (c > 0) marginStart = dp(14) }
                rowLayout.addView(card)
            }
            homeSections.addView(rowLayout)
        }

        // Bottom breathing room that also stretches: Categories end
        // a comfortable margin above the nav (clear of the raised
        // Scanner circle) instead of a dead white pool.
        addHomeSpacer(homeSections, minDp = 20, weight = 0.85f)

        // Dropdown search layers above the Home scroll: a
        // transparent scrim (tap outside closes; Home stays fully
        // visible) and the results panel anchored under the
        // search bar (title ~40dp + gap 16 + bar 54 + gap 8).
        val frame = FrameLayout(this).apply {
            clipChildren = false
            clipToPadding = false
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        frame.addView(pageScroll(col))
        searchScrim = View(this).apply {
            visibility = View.GONE
            isClickable = true
            setOnClickListener { closeSearch() }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        frame.addView(searchScrim)
        searchResults = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        searchDropdown = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            background = roundedBg(Color.WHITE, 20f, this@MainActivity, MainColors.border)
            elevation = dp(12).toFloat()
            setPadding(dp(8), dp(8), dp(8), dp(8))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(134)
                marginStart = dp(sidePad)
                marginEnd = dp(sidePad)
            }
            addView(searchResults)
        }
        frame.addView(searchDropdown)
        return frame
    }

    /**
     * Flexible section gap for Home: [minDp] tall on a short screen
     * (page scrolls), growing with its [weight] share of any extra
     * viewport height on a tall screen (page fills, no dead zone).
     */
    private fun addHomeSpacer(parent: LinearLayout, minDp: Int, weight: Float) {
        // Fixed minimum + separate flexible part (v0.1.348). A
        // single weighted view with a base height SHRINKS below
        // that base when the column is taller than the viewport
        // (large font / short screen) — that is how the category
        // row ended up under the raised Scanner button. Split in
        // two, the minimum always holds and the page scrolls
        // instead; on a tall screen min + flexible share totals
        // exactly what the old single spacer measured, so the
        // normal layout is unchanged.
        parent.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(minDp)
            )
        })
        parent.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, weight
            )
        })
    }

    /**
     * Quick-pick label size (v0.1.348): the normal 13sp, stepped
     * down 0.5sp at a time only until the longest label line
     * ("Compress" / "Govt Form", measured with the real typeface
     * at the user's font scale) fits the cell width — at large
     * font "Compress" broke mid-word ("Compr / ess"). The floor
     * keeps the effective size near normal instead of breaking
     * the word; at fontScale 1.0 on 360dp+ it stays 13sp.
     */
    private fun quickLabelSize(cellDp: Int): Float {
        val availPx = (cellDp - 2f) * resources.displayMetrics.density
        val paint = Paint().apply {
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            letterSpacing = 0f
        }
        var size = 13f
        while (size > 7.5f) {
            paint.textSize = size * resources.displayMetrics.scaledDensity
            val widest = maxOf(
                paint.measureText("Compress"),
                paint.measureText("Govt Form")
            )
            if (widest <= availPx) break
            size -= 0.5f
        }
        return size
    }

    private fun categoryCard(tool: MainTool, count: String): BubbleCard {
        // Smaller, softer bubble than the other cards (phone test:
        // the old one was too big/prominent in the corner).
        val card = BubbleCard(
            this, tool.bubble, heightRatio = 1f,
            bubbleFraction = 0.23f, bubbleAlpha = 150,
            // Grow past square only when large-font text needs it;
            // 18dp of the group's 28dp vertical padding may
            // compress first (normal font stays a perfect square).
            contentPaddingAllowanceDp = 18
        )
        card.setOnClickListener { openTool(tool) }
        card.addView(chevron())
        // Icon, name and count as ONE grouped block, centred
        // vertically in the square — no hollow middle between an
        // icon pinned to the top and text pinned to the bottom.
        val group = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(14), dp(14), dp(14))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        group.addView(toolTile(tool, tileDp = 60, iconDp = 34, radiusDp = 16f))
        group.addView(textView(tool.name, 16f, MainColors.text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        })
        group.addView(textView(count, 13f, MainColors.secondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(6) }
        })
        card.addView(group)
        return card
    }

    // ------------------------------------------------------------------
    // Dropdown search (user direction): tap the Home search bar and
    // a compact dropdown opens UNDER it with the 3-5 most related
    // tools (smart analysis in ToolSearch — synonyms, category
    // words, partial/typo tolerant). Home stays visible behind and
    // below the panel; tap a result and the tool opens directly.
    // Tap outside, Back, or clear closes the dropdown.
    // ------------------------------------------------------------------

    /** Home search bar: a real field; focus opens the dropdown. */
    private fun buildHomeSearchBar(): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(MainColors.searchBg, 26f, this@MainActivity)
            setPadding(dp(18), 0, dp(10), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(54)
            ).apply { topMargin = dp(16) }
        }
        row.addView(iconView(R.drawable.ic_main_search, MainColors.grey, 22))
        searchInput = EditText(this).apply {
            hint = "Search tools"
            textSize = 15f
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setTextColor(MainColors.text)
            setHintTextColor(MainColors.grey)
            background = null
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(12) }
            setOnFocusChangeListener { _, hasFocus ->
                if (hasFocus) openSearch()
            }
            setOnClickListener { openSearch() }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                    val first = ToolSearch.search(
                        text?.toString().orEmpty(), limit = 5
                    ).firstOrNull()
                    if (first != null) openFromSearch(first)
                    true
                } else false
            }
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    val q = s?.toString().orEmpty()
                    if (::searchClear.isInitialized) {
                        searchClear.visibility =
                            if (q.isBlank()) View.GONE else View.VISIBLE
                    }
                    if (searchOpen) refreshSearchResults(q)
                }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            })
        }
        row.addView(searchInput)
        searchClear = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            contentDescription = "Clear search"
            addView(textView("✕", 15f, MainColors.grey, bold = true).apply {
                gravity = Gravity.CENTER
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            })
            setOnClickListener {
                searchInput.setText("")
                refreshSearchResults("")
            }
        }
        row.addView(searchClear)
        return row
    }

    private fun openSearch() {
        if (searchOpen) return
        searchOpen = true
        searchScrim.visibility = View.VISIBLE
        searchDropdown.visibility = View.VISIBLE
        refreshSearchResults(searchInput.text?.toString().orEmpty())
    }

    private fun closeSearch() {
        if (!searchOpen) return
        searchOpen = false
        if (::searchScrim.isInitialized) searchScrim.visibility = View.GONE
        if (::searchDropdown.isInitialized) searchDropdown.visibility = View.GONE
        if (::searchInput.isInitialized) {
            searchInput.setText("")
            searchInput.clearFocus()
            val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(searchInput.windowToken, 0)
        }
        if (::searchClear.isInitialized) searchClear.visibility = View.GONE
        // Home underneath was never touched: exact state kept.
    }

    /** Tap a result: close the dropdown, open the tool directly. */
    private fun openFromSearch(tool: MainTool) {
        closeSearch()
        openTool(tool)
    }

    /** Category label shown under a tool name in search results. */
    private fun toolCategoryLabel(tool: MainTool): String = tool.category

    private fun searchToolRow(tool: MainTool): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            isClickable = true
            isFocusable = true
            setOnClickListener { openFromSearch(tool) }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        row.addView(toolTile(tool, tileDp = 44, iconDp = 32, radiusDp = 13f))
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(12) }
        }
        texts.addView(textView(tool.name, 15f, MainColors.text, bold = true))
        texts.addView(textView(toolCategoryLabel(tool), 13f, MainColors.secondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(1) }
        })
        row.addView(texts)
        row.addView(iconView(
            R.drawable.ic_main_chevron, Color.parseColor("#9AA3B2"), 18
        ).apply { layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)) })
        return row
    }

    /**
     * Dropdown content: empty query -> pinned tools first, then the
     * most-used tools (5 rows max); a query -> the 3-5 most related
     * tools from smart analysis; no match -> honest message with
     * example searches. Home remains visible below the panel.
     */
    private fun refreshSearchResults(query: String) {
        if (!::searchResults.isInitialized) return
        searchResults.removeAllViews()
        val q = query.trim()
        if (q.isEmpty()) {
            val pinned = favoriteIds().mapNotNull { ToolCatalogue.byId(it) }
                .filter { it.direct }
            val suggestions = (pinned + ToolSearch.search("", limit = 5))
                .distinctBy { it.id }.take(5)
            searchResults.addView(textView(
                if (pinned.isNotEmpty()) "Pinned & popular" else "Popular tools",
                12f, MainColors.grey, bold = true
            ).apply { setPadding(dp(10), dp(6), dp(10), dp(4)) })
            for (tool in suggestions) searchResults.addView(searchToolRow(tool))
            return
        }
        val matches = ToolSearch.search(q, limit = 5)
        if (matches.isEmpty()) {
            searchResults.addView(textView(
                "No tool matches \"$q\".\nTry \"compress\", \"merge\" or \"scan\".",
                14f, MainColors.secondary
            ).apply { setPadding(dp(10), dp(12), dp(10), dp(12)) })
            return
        }
        for ((index, tool) in matches.withIndex()) {
            if (index > 0) {
                searchResults.addView(View(this).apply {
                    setBackgroundColor(com.hakunaa.app.core.AppTheme.border(Color.parseColor("#EEF2F7")))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
                    ).apply { marginStart = dp(66); marginEnd = dp(10) }
                })
            }
            searchResults.addView(searchToolRow(tool))
        }
    }

    // ------------------------------------------------------------------
    // Favorites
    // ------------------------------------------------------------------

    /**
     * First install (no favorites pref yet): pin the 8 default
     * tools (user 2026-12-14) so Favorites is useful immediately.
     * Anyone who already set favorites — including intentionally
     * empty (key present with "") — is left exactly as-is; the
     * initialized flag then stops defaults ever re-seeding after
     * the user removes pins.
     */
    // v0.1.364: corrupt-type prefs must not crash-loop startup —
    // a value stored under the wrong type makes getBoolean /
    // getString throw ClassCastException on every launch. The
    // bad key is dropped and the default used instead.
    private fun prefsBoolean(key: String, fallback: Boolean): Boolean =
        try {
            prefs.getBoolean(key, fallback)
        } catch (_: ClassCastException) {
            try { prefs.edit().remove(key).apply() } catch (_: Throwable) { }
            fallback
        }

    private fun prefsString(key: String, fallback: String): String =
        try {
            prefs.getString(key, fallback) ?: fallback
        } catch (_: ClassCastException) {
            try { prefs.edit().remove(key).apply() } catch (_: Throwable) { }
            fallback
        }

    private fun ensureDefaultFavorites() {
        if (prefsBoolean(KEY_FAVORITES_INIT, false)) return
        if (prefs.contains(KEY_FAVORITES)) {
            prefs.edit().putBoolean(KEY_FAVORITES_INIT, true).apply()
            return
        }
        val defaults = DEFAULT_FAVORITE_IDS
            .filter { ToolCatalogue.byId(it) != null }
        prefs.edit()
            .putString(KEY_FAVORITES, defaults.joinToString(","))
            .putBoolean(KEY_FAVORITES_INIT, true)
            .apply()
    }

    private fun favoriteIds(): MutableList<String> {
        val raw = prefsString(KEY_FAVORITES, "")
        // Compress was replaced by Govt Form Resize (2026-12-15):
        // an old pin moves to the new tool, never duplicates.
        val ids = raw.split(",").filter { it.isNotBlank() }
            .map { if (it == "image_compress") "image_govt_form" else it }
            .distinct()
            .filter { ToolCatalogue.byId(it) != null }.toMutableList()
        if (ids.joinToString(",") != raw) saveFavoriteIds(ids)
        return ids
    }

    private fun saveFavoriteIds(ids: List<String>) {
        prefs.edit()
            .putString(KEY_FAVORITES, ids.joinToString(","))
            .putBoolean(KEY_FAVORITES_INIT, true)
            .apply()
    }

    private fun buildFavorites(): View {
        val col = pageColumn()

        // Header: "Favorites" + round add button.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(textView("Favorites", 24f, MainColors.text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(FrameLayout(this).apply {
            background = ovalBg(Color.parseColor("#E3EDFD"))
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            isClickable = true
            isFocusable = true
            addView(iconView(R.drawable.ic_main_plus, MainColors.blue, 22).apply {
                layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
            })
            setOnClickListener { showAddFavorite() }
        })
        col.addView(header)

        // Inline search pill: filters the pinned tools as you type.
        val searchRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = roundedBg(MainColors.searchBg, 26f, this@MainActivity)
            setPadding(dp(18), 0, dp(18), 0)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52)
            ).apply { topMargin = dp(14) }
        }
        searchRow.addView(iconView(R.drawable.ic_main_search, MainColors.grey, 22))
        favoritesSearch = EditText(this).apply {
            hint = "Search favorites"
            textSize = 15f
            setTextColor(MainColors.text)
            setHintTextColor(MainColors.grey)
            background = null
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(12) }
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) = refreshFavorites()
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            })
        }
        searchRow.addView(favoritesSearch)
        // Clear (x), same behaviour as Home search.
        val favClear = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            addView(textView("✕", 15f, MainColors.grey, bold = true).apply {
                gravity = Gravity.CENTER
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            })
            setOnClickListener { favoritesSearch.setText("") }
        }
        searchRow.addView(favClear)
        favoritesSearch.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                favClear.visibility =
                    if (s.isNullOrEmpty()) View.GONE else View.VISIBLE
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
        })
        col.addView(searchRow)

        // Pinned header + count.
        val pinnedHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(20); bottomMargin = dp(12) }
        }
        pinnedHeader.addView(textView("Pinned tools", 18f, MainColors.text, bold = true)
            .apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            })
        favoritesCount = textView("", 13f, MainColors.grey)
        pinnedHeader.addView(favoritesCount)
        col.addView(pinnedHeader)

        favoritesGrid = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            // No clipping surprises for card badges/shadows.
            clipChildren = false
            clipToPadding = false
        }
        col.addView(favoritesGrid)
        favoritesEmpty = buildFavoritesEmpty()
        col.addView(favoritesEmpty)
        // Flexible gap so the hint rests near the bottom on tall
        // phones instead of floating under the grid. Fixed 24dp
        // minimum + separate flexible part (v0.1.348, same reason
        // as Home): a single weighted view shrank below 24dp on
        // short / large-font screens and the hint slid under the
        // raised Scanner button. Tall-screen total is unchanged.
        col.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(24)
            )
        })
        col.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        })
        favoritesHint = textView(
            "★  Long-press a tool to remove", 13f, MainColors.grey
        ).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        col.addView(favoritesHint)
        refreshFavorites()
        return pageScroll(col)
    }

    private fun buildFavoritesEmpty(): View {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(56), 0, dp(24))
        }
        // Soft amber circle + outlined star (empty-state mockup).
        col.addView(FrameLayout(this).apply {
            background = ovalBg(Color.parseColor("#FFF6DB"))
            layoutParams = LinearLayout.LayoutParams(dp(140), dp(140))
            addView(iconView(R.drawable.ic_main_star_outline, MainColors.star, 64).apply {
                layoutParams = FrameLayout.LayoutParams(dp(64), dp(64), Gravity.CENTER)
            })
        })
        col.addView(textView("No favorites yet", 20f, MainColors.text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(26) }
        })
        col.addView(textView(
            "Pin your favourite tools here\nfor quick access.", 14f, MainColors.secondary
        ).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })
        col.addView(textView("+  Add favorite", 15f, Color.WHITE, bold = true).apply {
            gravity = Gravity.CENTER
            background = roundedBg(MainColors.blue, 28f, this@MainActivity)
            setPadding(dp(36), dp(15), dp(36), dp(15))
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(28) }
            setOnClickListener { showAddFavorite() }
        })
        col.addView(textView(
            "Long-press a tool to remove it later", 13f, MainColors.grey
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(20) }
        })
        return col
    }

    private fun refreshFavorites() {
        if (!::favoritesGrid.isInitialized) return
        val ids = favoriteIds()
        val query = if (::favoritesSearch.isInitialized)
            favoritesSearch.text?.toString()?.trim()?.lowercase().orEmpty() else ""
        val pinnedAll = ids.mapNotNull { ToolCatalogue.byId(it) }
        val pinned = if (query.isEmpty()) pinnedAll
            else ToolSearch.search(query, limit = 50)
                .filter { it.id in ids }
        favoritesCount.text = when (ids.size) {
            0 -> ""
            1 -> "1 tool"
            else -> "${ids.size} tools"
        }
        favoritesEmpty.visibility = if (ids.isEmpty()) View.VISIBLE else View.GONE
        favoritesGrid.visibility = if (ids.isEmpty()) View.GONE else View.VISIBLE
        favoritesGrid.removeAllViews()
        if (::favoritesHint.isInitialized) {
            favoritesHint.visibility = if (ids.isEmpty()) View.GONE else View.VISIBLE
        }
        if (ids.isEmpty()) {
            return
        }

        // 3-column grid of pinned cards + dashed Add tile at the end
        // (the Add tile shows only when not filtering).
        // One auto-fit name size for the WHOLE grid (based on all
        // pinned names, so it stays stable while searching) —
        // every box keeps equal metrics, no name is cut.
        val nameSize = favoriteNameSize(pinnedAll.map { it.name } + "Add favorite")
        val cells = mutableListOf<View>()
        for (tool in pinned) cells.add(favoriteCard(tool, nameSize))
        if (query.isEmpty()) cells.add(addFavoriteTile(nameSize))
        if (pinned.isEmpty()) {
            favoritesGrid.addView(textView(
                "No pinned tool matches \"$query\".", 15f, MainColors.secondary
            ))
            return
        }
        var i = 0
        while (i < cells.size) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                clipChildren = false
                clipToPadding = false
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { if (i > 0) topMargin = dp(14) }
            }
            for (c in 0..2) {
                if (i < cells.size) {
                    val cell = cells[i]
                    cell.layoutParams =
                        LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                            .apply { if (c > 0) marginStart = dp(12) }
                    row.addView(cell)
                    i++
                } else {
                    row.addView(View(this).apply {
                        layoutParams =
                            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                                .apply { marginStart = dp(12) }
                    })
                }
            }
            favoritesGrid.addView(row)
        }
    }


    /**
     * Favorites card metrics, responsive by screen width so the
     * star badge NEVER touches the icon tile: the badge sits a
     * little higher/right (6dp from both edges, fully inside,
     * never clipped) and the icon/name block is anchored below
     * it with a clear 4dp gap (badge bottom 30dp, tile top 34dp
     * on normal phones; 27dp / 31dp on narrow <350dp phones,
     * where the tile also scales down so the name still clears
     * the bottom wave).
     * Returns [tile, icon, contentTop, badge, badgePad,
     * nameMargin, nameMinHeight] in dp.
     */
    private fun favoriteMetrics(): IntArray {
        val screenDp = resources.configuration.screenWidthDp
        val boxDp = (screenDp - 64) / 3
        return if (screenDp < 350) {
            intArrayOf(40, 30, 31, 22, 5, 5, 26)
        } else {
            val tile = (boxDp * 0.46f).toInt().coerceIn(44, 50)
            intArrayOf(tile, tile * 72 / 100, 34, 24, 6, 6, 30)
        }
    }

    /**
     * Auto-fit pinned-name size: ONE uniform size for every box
     * (equal metrics), measured with the real bold typeface at
     * the user's font scale. Starts at the normal size and steps
     * down 0.5sp at a time until EVERY name fits inside the box
     * padding in at most 2 centred lines (greedy word wrap, the
     * same way TextView breaks it). Ellipsize in the card is
     * only a last resort if even the minimum size cannot fit.
     */
    private fun favoriteNameSize(names: List<String>): Float {
        val screenDp = resources.configuration.screenWidthDp
        val base = if (screenDp < 350) 12.5f else 13.5f
        // Box width minus inner padding (8dp x2) and name padding
        // (2dp x2): the width glyphs may actually use.
        val boxDp = (screenDp - 64) / 3f
        val availPx = (boxDp - 20f) * resources.displayMetrics.density
        val paint = Paint().apply {
            typeface = Typeface.create("sans-serif", Typeface.BOLD)
            letterSpacing = 0f
        }
        fun fits(name: String): Boolean {
            val space = paint.measureText(" ")
            var lines = 1
            var lineWidth = 0f
            for (word in name.split(' ', '\n')) {
                if (word.isEmpty()) continue
                val wordWidth = paint.measureText(word)
                if (wordWidth > availPx) return false
                lineWidth = when {
                    lineWidth == 0f -> wordWidth
                    lineWidth + space + wordWidth <= availPx ->
                        lineWidth + space + wordWidth
                    else -> {
                        lines++
                        if (lines > 2) return false
                        wordWidth
                    }
                }
            }
            return true
        }
        var size = base
        // Floor 8.5sp (v0.1.348, was 10): on narrow + large-font
        // screens even 10sp names overflowed the box and clipped;
        // the effective size there is still ~13dp. Normal font
        // never reaches the floor.
        while (size > 8.5f) {
            paint.textSize = size * resources.displayMetrics.scaledDensity
            if (names.all { fits(it) }) return size
            size -= 0.5f
        }
        return 8.5f
    }

    /**
     * Professional remove-favorite dialog matching the app theme
     * (rounded white card, app font/colours, tool icon + name,
     * styled Cancel / Remove buttons) instead of the default
     * Android dialog look.
     */
    private fun showRemoveFavorite(tool: MainTool) {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(Color.WHITE, 24f, this@MainActivity, MainColors.border)
            setPadding(dp(24), dp(24), dp(24), dp(20))
        }
        container.addView(textView("Remove favorite?", 19f, MainColors.text, bold = true))
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(18) }
        }
        row.addView(toolTile(tool, tileDp = 48, iconDp = 34, radiusDp = 14f))
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            ).apply { marginStart = dp(14) }
        }
        texts.addView(textView(tool.name, 16f, MainColors.text, bold = true))
        texts.addView(textView(toolCategoryLabel(tool), 13f, MainColors.secondary).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        })
        row.addView(texts)
        container.addView(row)
        container.addView(textView(
            "Remove \"${tool.name}\" from your pinned tools?",
            14f, MainColors.secondary
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        })
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(22) }
        }
        lateinit var dialog: androidx.appcompat.app.AlertDialog
        fun dialogButton(label: String, bg: Int, fg: Int, stroke: Int?, action: () -> Unit) =
            textView(label, 15f, fg, bold = true).apply {
                gravity = Gravity.CENTER
                background = roundedBg(bg, 14f, this@MainActivity, stroke)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
                setOnClickListener { action() }
            }
        buttons.addView(dialogButton(
            "Cancel", MainColors.searchBg, MainColors.text, MainColors.border
        ) { dialog.dismiss() })
        buttons.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(12), dp(1))
        })
        buttons.addView(dialogButton(
            "Remove", Color.parseColor("#D32F2F"), Color.WHITE, null
        ) {
            saveFavoriteIds(favoriteIds().filter { it != tool.id })
            refreshFavorites()
            dialog.dismiss()
        })
        container.addView(buttons)
        dialog = com.hakunaa.app.core.AppTheme.platformAlertBuilder(this).setView(container).create()
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val widthDp = minOf(340, resources.configuration.screenWidthDp - 48)
            setLayout(dp(widthDp), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun favoriteCard(tool: MainTool, nameSize: Float): BubbleCard {
        // Old taller box style kept (user confirmed OK): equal
        // boxes, icon tile + name centred, premium gold star
        // badge fully inside the top-right, and the wave
        // gradient along the bottom (user pick option 3,
        // replacing the bubble): pale tint fading into the
        // tool colour, clear of icon and name text.
        val card = BubbleCard(
            this, tool.tileBg, heightRatio = 1.30f,
            waveColor = tool.waveColor()
        )
        card.clipChildren = false
        card.clipToPadding = false
        card.setOnClickListener { openTool(tool) }
        card.setOnLongClickListener {
            showRemoveFavorite(tool)
            true
        }
        val m = favoriteMetrics()
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            // Anchored below the star badge (clear gap, badge
            // never touches the tile) and above the wave band,
            // so neither touches icon or name glyphs.
            setPadding(dp(8), dp(m[2]), dp(8), dp(8))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        inner.addView(toolTile(tool, tileDp = m[0], iconDp = m[1], radiusDp = 16f))
        inner.addView(textView(tool.name, nameSize, MainColors.text, bold = true).apply {
            gravity = Gravity.CENTER
            maxLines = 2
            // Auto-fit size already guarantees the fit; ellipsize
            // is only a last resort at the minimum size.
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(dp(2), 0, dp(2), 0)
            setLineSpacing(0f, 1.05f)
            // Two full lines at the fitted size (v0.1.348): the
            // fixed dp minimum was shorter than 2 large-font
            // lines, so 1-line and 2-line cards measured
            // differently and the second line clipped.
            minHeight = maxOf(dp(m[6]), lineHeight * 2)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(m[5]) }
        })
        card.addView(inner)
        // Premium star badge FULLY INSIDE the top-right corner,
        // a little higher/right than before (6dp from both edges
        // on normal phones) with a clear gap above the icon
        // tile — never touching it, never clipped.
        card.addView(FrameLayout(this).apply {
            background = ovalBg(
                Color.parseColor("#FFF1C2"),
                Color.parseColor("#F0C75E"), 1, this@MainActivity
            )
            elevation = dp(1).toFloat()
            isClickable = false
            isFocusable = false
            layoutParams = FrameLayout.LayoutParams(dp(m[3]), dp(m[3]), Gravity.TOP or Gravity.END)
                .apply { topMargin = dp(m[4]); marginEnd = dp(m[4]) }
            val starDp = if (m[3] >= 24) 14 else 13
            addView(iconView(R.drawable.ic_main_star, MainColors.star, starDp).apply {
                layoutParams = FrameLayout.LayoutParams(dp(starDp), dp(starDp), Gravity.CENTER)
            })
        })
        return card
    }

    private fun addFavoriteTile(nameSize: Float): BubbleCard {
        // Same taller box + centred metrics as pinned boxes.
        val card = BubbleCard(this, Color.TRANSPARENT, heightRatio = 1.30f, dashed = true)
        card.setOnClickListener { showAddFavorite() }
        val m = favoriteMetrics()
        val inner = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            // Same anchored metrics as pinned boxes so icon/name
            // stay aligned across the grid row.
            setPadding(dp(8), dp(m[2]), dp(8), dp(8))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        inner.addView(FrameLayout(this).apply {
            background = ovalBg(Color.parseColor("#E3EDFD"))
            layoutParams = LinearLayout.LayoutParams(dp(m[0]), dp(m[0]))
            addView(iconView(R.drawable.ic_main_plus, MainColors.blue, 22).apply {
                layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
            })
        })
        inner.addView(textView("Add\nfavorite", nameSize, MainColors.secondary).apply {
            setPadding(dp(2), 0, dp(2), 0)
            setLineSpacing(0f, 1.05f)
            minHeight = maxOf(dp(m[6]), lineHeight * 2)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(m[5]) }
        })
        card.addView(inner)
        return card
    }

    /**
     * Add favorite, category-first (user direction): the picker
     * opens on just the categories — PDF / Video / Image /
     * WhatsApp (+ More: Scanner, Files). Press a category and ALL
     * its tools list with a pin toggle on each; pin/unpin as many
     * as you like right there, back returns to the categories,
     * Done closes. The pinned grid refreshes live behind it.
     */
    private fun showAddFavorite() {
        val categories = listOf(
            Triple("PDF Tools", "PDF tool", "pdf_tools"),
            Triple("Video Tools", "Video tool", "video_tools"),
            Triple("Image Tools", "Image tool", "image_tools"),
            Triple("WhatsApp Optimize", "WhatsApp", "whatsapp"),
            Triple("More", "More", "more")
        )
        var openCategory: Triple<String, String, String>? = null

        // Professional theme-matching card (2026-12-11: the old
        // platform AlertDialog rendered as a plain grey square
        // box). Same card language as the remove-favorite dialog:
        // rounded themed surface + lite border on a transparent
        // window, in-card title/subtitle, bordered rows, and
        // styled Cancel / Done buttons. Flow is unchanged:
        // categories -> tools -> pin/unpin many -> Done.
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(
                Color.WHITE, 24f, this@MainActivity,
                com.hakunaa.app.core.AppTheme.liteBorder()
            )
            setPadding(dp(20), dp(20), dp(20), dp(16))
        }
        // Header row: back tile (in a category) + title/subtitle.
        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val backBtn = FrameLayout(this).apply {
            background = roundedBg(
                MainColors.searchBg, 12f, this@MainActivity,
                com.hakunaa.app.core.AppTheme.liteBorder()
            )
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40)).apply {
                marginEnd = dp(12)
            }
            visibility = View.GONE
            isClickable = true
            isFocusable = true
            contentDescription = "Back to categories"
            addView(iconView(R.drawable.ic_main_back, MainColors.text, 22).apply {
                layoutParams = FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER)
            })
        }
        val headerTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
            )
        }
        headerTexts.addView(textView("Add favorite", 19f, MainColors.text, bold = true))
        val headerText = textView(
            "Choose a category", 13f, MainColors.secondary
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        }
        headerTexts.addView(headerText)
        headerRow.addView(backBtn)
        headerRow.addView(headerTexts)
        container.addView(headerRow)
        // Hairline under the header, themed in both modes.
        container.addView(View(this).apply {
            setBackgroundColor(
                com.hakunaa.app.core.AppTheme.pick(
                    Color.parseColor("#E8ECF2"), Color.parseColor("#2A333F")
                )
            )
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
            ).apply { topMargin = dp(14) }
        })

        val listCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val scroll = ScrollView(this).apply {
            // No black scrollbar bar on the right edge (user screenshot).
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            scrollBarStyle = View.SCROLLBARS_INSIDE_OVERLAY
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                dp(
                    minOf(
                        440,
                        (resources.configuration.screenHeightDp - 240)
                            .coerceAtLeast(240)
                    )
                )
            ).apply { topMargin = dp(12) }
            addView(listCol)
        }
        container.addView(scroll)

        fun toolRow(tool: MainTool, rebuild: () -> Unit): LinearLayout {
            val isPinned = tool.id in favoriteIds()
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                // Minimal themed face + lite border; pinned rows
                // take a warm gold face/border in BOTH modes so
                // the selected state is unmistakable (the old
                // white row face vanished into the dark dialog).
                background = roundedBg(
                    if (isPinned) com.hakunaa.app.core.AppTheme.pick(
                        Color.parseColor("#FFF6DB"), Color.parseColor("#2E2A1A")
                    ) else com.hakunaa.app.core.AppTheme.pick(
                        Color.parseColor("#F8FAFC"),
                        com.hakunaa.app.core.AppTheme.SURFACE
                    ),
                    16f, this@MainActivity,
                    if (isPinned) com.hakunaa.app.core.AppTheme.pick(
                        Color.parseColor("#F5D98B"), Color.parseColor("#8A6D2F")
                    ) else com.hakunaa.app.core.AppTheme.liteBorder()
                )
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    val idsNow = favoriteIds()
                    if (tool.id in idsNow) idsNow.remove(tool.id)
                    else idsNow.add(tool.id)
                    saveFavoriteIds(idsNow)
                    refreshFavorites()
                    rebuild()
                }
            }
            row.addView(toolTile(tool, tileDp = 46, iconDp = 32, radiusDp = 13f))
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginStart = dp(14) }
            }
            texts.addView(textView(tool.name, 15f, MainColors.text, bold = true))
            texts.addView(textView(tool.category, 13f, MainColors.secondary).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(1) }
            })
            row.addView(texts)
            // Pin state as a clear pill chip, not bare text.
            row.addView(textView(
                if (isPinned) "★ Pinned" else "＋ Pin", 13f,
                if (isPinned) com.hakunaa.app.core.AppTheme.pick(
                    Color.parseColor("#B26A00"), Color.parseColor("#F0C75E")
                ) else MainColors.blue,
                bold = true
            ).apply {
                gravity = Gravity.CENTER
                setPadding(dp(10), dp(5), dp(10), dp(5))
                background = roundedBg(
                    if (isPinned) com.hakunaa.app.core.AppTheme.pick(
                        Color.parseColor("#FFF1C2"), Color.parseColor("#3A3018")
                    ) else com.hakunaa.app.core.AppTheme.pick(
                        Color.parseColor("#E3EDFD"), Color.parseColor("#1E2A3C")
                    ),
                    12f, this@MainActivity,
                    if (isPinned) com.hakunaa.app.core.AppTheme.pick(
                        Color.parseColor("#F0C75E"), Color.parseColor("#8A6D2F")
                    ) else com.hakunaa.app.core.AppTheme.pick(
                        Color.parseColor("#B9D2F5"), Color.parseColor("#3D5A80")
                    )
                )
            })
            return row
        }

        fun rebuild() {
            listCol.removeAllViews()
            val cat = openCategory
            if (cat == null) {
                backBtn.visibility = View.GONE
                headerText.text = "Choose a category, then pin its tools."
                val pinned = favoriteIds().toSet()
                for ((title, category, catId) in categories) {
                    val tools = if (category == "More")
                        ToolCatalogue.searchable.filter {
                            it.category == "Scanner" || it.category == "Files"
                        }
                    else ToolCatalogue.toolsInCategory(category)
                    val pinnedCount = tools.count { it.id in pinned }
                    val catTool = ToolCatalogue.byId(catId)
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(dp(14), dp(12), dp(14), dp(12))
                        background = roundedBg(
                            com.hakunaa.app.core.AppTheme.pick(
                                Color.parseColor("#F8FAFC"),
                                com.hakunaa.app.core.AppTheme.SURFACE
                            ),
                            16f, this@MainActivity,
                            com.hakunaa.app.core.AppTheme.liteBorder()
                        )
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { bottomMargin = dp(10) }
                        isClickable = true
                        isFocusable = true
                        setOnClickListener {
                            openCategory = Triple(title, category, catId)
                            rebuild()
                            scroll.scrollTo(0, 0)
                        }
                    }
                    if (catTool != null) {
                        row.addView(toolTile(catTool, tileDp = 52, iconDp = 36, radiusDp = 14f))
                    }
                    val texts = LinearLayout(this).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                        ).apply { marginStart = dp(14) }
                    }
                    texts.addView(textView(title, 16f, MainColors.text, bold = true))
                    texts.addView(textView(
                        "${tools.size} tools" +
                            if (pinnedCount > 0) "  •  $pinnedCount pinned" else "",
                        13f, MainColors.secondary
                    ).apply {
                        layoutParams = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT
                        ).apply { topMargin = dp(2) }
                    })
                    row.addView(texts)
                    row.addView(iconView(
                        R.drawable.ic_main_chevron, Color.parseColor("#9AA3B2"), 18
                    ).apply { layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)) })
                    listCol.addView(row)
                }
            } else {
                backBtn.visibility = View.VISIBLE
                headerText.text = "${cat.first} — tap a tool to pin or unpin it."
                val tools = if (cat.second == "More")
                    ToolCatalogue.searchable.filter {
                        it.category == "Scanner" || it.category == "Files"
                    }
                else ToolCatalogue.toolsInCategory(cat.second)
                for (tool in tools) listCol.addView(toolRow(tool) { rebuild() })
            }
        }
        backBtn.setOnClickListener {
            openCategory = null
            rebuild()
            scroll.scrollTo(0, 0)
        }
        rebuild()
        // Cancel / Done: pinning already saved live above, so
        // both simply close — exactly what Done, Back and
        // outside-tap did before.
        lateinit var dialog: androidx.appcompat.app.AlertDialog
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(14) }
        }
        fun dialogButton(label: String, bg: Int, fg: Int, stroke: Int?) =
            textView(label, 15f, fg, bold = true).apply {
                gravity = Gravity.CENTER
                background = roundedBg(bg, 14f, this@MainActivity, stroke)
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(0, dp(48), 1f)
                setOnClickListener { dialog.dismiss() }
            }
        buttons.addView(dialogButton(
            "Cancel", MainColors.searchBg, MainColors.text,
            com.hakunaa.app.core.AppTheme.liteBorder()
        ))
        buttons.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(12), dp(1))
        })
        buttons.addView(dialogButton(
            "Done",
            com.hakunaa.app.core.AppTheme.pick(
                Color.parseColor("#0B57D0"), Color.parseColor("#1D6FB8")
            ),
            Color.WHITE, null
        ))
        container.addView(buttons)
        dialog = com.hakunaa.app.core.AppTheme.platformAlertBuilder(this)
            .setView(container).create()
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val widthDp = minOf(360, resources.configuration.screenWidthDp - 32)
            setLayout(dp(widthDp), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    // ------------------------------------------------------------------
    // Profile
    // ------------------------------------------------------------------

    private fun buildProfile(): View {
        val col = pageColumn()
        col.addView(textView("Profile", 24f, MainColors.text, bold = true))

        // App card: selected app icon, name, real version, on-device pill.
        val appCard = BubbleCard(
            this, Color.parseColor("#EDF3FE"), heightRatio = 0.34f,
            // Same adaptive grow as Home categories (v0.1.348):
            // large-font text grows the card instead of clipping.
            contentPaddingAllowanceDp = 18
        )
        appCard.isClickable = false
        appCard.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = dp(16) }
        val appRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        // Selected app icon (App Icon picker choice; Prism Morph
        // default) in the same 64dp box the H tile occupied.
        profileIcon = ImageView(this).apply {
            setImageResource(
                com.hakunaa.app.core.AppIconManager.effective(this@MainActivity).iconRes
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
            contentDescription = "Femilaa app icon"
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
        }
        appRow.addView(profileIcon)
        val appTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(16) }
        }
        appTexts.addView(textView("Femilaa", 20f, MainColors.text, bold = true))
        appTexts.addView(textView(
            if (versionName.isNotBlank()) "Version $versionName" else "Version",
            13f, MainColors.secondary
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(3) }
        })
        appTexts.addView(textView(
            "100% on-device  •  No account needed", 12f,
            Color.parseColor("#137333"), bold = true
        ).apply {
            background = roundedBg(Color.parseColor("#E2F2E5"), 12f, this@MainActivity)
            setPadding(dp(10), dp(4), dp(10), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })
        appRow.addView(appTexts)
        appCard.addView(appRow)
        col.addView(appCard)

        // Settings
        col.addView(sectionTitle("Settings"))
        themeValue = textView(themeChoice(), 14f, MainColors.secondary)
        cacheValue = textView(
            CacheManager.durationLabel(CacheManager.getDurationMinutes(this)),
            14f, MainColors.secondary
        )
        notifValue = textView(
            if (notificationsOn()) "On" else "Off", 14f, MainColors.secondary
        )
        appIconValue = textView(
            com.hakunaa.app.core.AppIconManager.effective(this).name,
            14f, MainColors.secondary
        )
        col.addView(settingsCard(Color.parseColor("#FFF7E0"), listOf(
            ProfileRow(R.drawable.ic_main_theme, "#E3EDFD", MainColors.blue,
                "Theme", themeValue) { showThemeDialog() },
            ProfileRow(R.drawable.ic_main_app_icon, "#EFE9FD", Color.parseColor("#7C3AED"),
                "App Icon", appIconValue) { startActivity(Intent(this, AppIconActivity::class.java)) },
            ProfileRow(R.drawable.ic_main_bell, "#FCE4F1", Color.parseColor("#C2185B"),
                "Notifications", notifValue) { openNotificationSettings() },
            ProfileRow(R.drawable.ic_main_clock, "#FFF3D6", Color.parseColor("#B26A00"),
                "Cache auto-clear", cacheValue) { showCacheDialog() }
        )))

        // Support
        col.addView(sectionTitle("Support"))
        col.addView(settingsCard(Color.parseColor("#EAF6EE"), listOf(
            ProfileRow(R.drawable.ic_main_help, "#E3EDFD", MainColors.blue,
                "Help & FAQ", null) {
                // Full-screen professional Help & FAQ (approved
                // mockup 2026-12-13), replacing the plain dialog.
                startActivity(Intent(this, HelpFaqActivity::class.java))
            },
            ProfileRow(R.drawable.ic_main_add_box, "#E1F3E6", Color.parseColor("#137333"),
                "Request a Tool", null) { openRequestToolMail() },
            ProfileRow(R.drawable.ic_main_share, "#E0F3FD", Color.parseColor("#0288D1"),
                "Share Femilaa", null) { shareApp() },
            ProfileRow(R.drawable.ic_main_star, "#FFF3D6", MainColors.star,
                "Rate us", textView("Coming soon", 14f, MainColors.secondary)) { rateApp() }
        )))

        // About
        col.addView(sectionTitle("About"))
        col.addView(settingsCard(Color.parseColor("#FDEBF4"), listOf(
            ProfileRow(R.drawable.ic_main_shield, "#E3EDFD", MainColors.blue,
                "Privacy & About", null) {
                // Full-screen professional Privacy & About + licenses
                // (approved mockup 2026-12-13), replacing the dialog.
                startActivity(Intent(this, PrivacyAboutActivity::class.java))
            }
        )))
        return pageScroll(col)
    }

    private data class ProfileRow(
        val icon: Int,
        val tileBg: String,
        val iconTint: Int,
        val title: String,
        val value: TextView?,
        val onTap: () -> Unit
    )

    /** White rounded card holding profile rows with hairline dividers. */
    private fun settingsCard(bubble: Int, rows: List<ProfileRow>): BubbleCard {
        // Height wraps the rows (heightRatio 0), full width.
        val card = BubbleCard(this, bubble, heightRatio = 0f)
        card.isClickable = false
        card.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        val rowsCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
        for ((index, row) in rows.withIndex()) {
            if (index > 0) {
                rowsCol.addView(View(this).apply {
                    setBackgroundColor(com.hakunaa.app.core.AppTheme.border(Color.parseColor("#E8ECF2")))
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(1)
                    ).apply { marginStart = dp(76); marginEnd = dp(16) }
                })
            }
            val rowLayout = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(16), dp(13), dp(14), dp(13))
                isClickable = true
                isFocusable = true
                setOnClickListener { row.onTap() }
            }
            rowLayout.addView(FrameLayout(this).apply {
                background = roundedBg(Color.parseColor(row.tileBg), 12f, this@MainActivity)
                layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                addView(iconView(row.icon, row.iconTint, 24).apply {
                    layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
                })
            })
            rowLayout.addView(textView(row.title, 16f, MainColors.text).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginStart = dp(16) }
            })
            if (row.value != null) rowLayout.addView(row.value)
            rowLayout.addView(iconView(
                R.drawable.ic_main_chevron, Color.parseColor("#9AA3B2"), 18
            ).apply {
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
                    .apply { marginStart = dp(6) }
            })
            rowsCol.addView(rowLayout)
        }
        card.addView(rowsCol)
        return card
    }

    // --- Profile actions (real where a mechanism exists) ---

    // Default LIGHT (user rule); Dark only if user picks it here.
    private fun themeChoice(): String =
        com.hakunaa.app.core.AppTheme.choice(this)

    /**
     * Theme (Dark Mode, 2026-12-10): System / Light / Dark, applied
     * immediately app-wide via AppTheme (colour only; Scanner is
     * always dark and unchanged). Activities recreate on change.
     */
    private fun showThemeDialog() {
        // Compact clean redesign (2026-12-13): centre popup,
        // NO top image, title + subtitle, 3 compact option cards,
        // close X, no bottom note. Theme logic unchanged:
        // tap applies immediately via AppTheme.setChoice.
        val pick = { light: Int, dark: Int ->
            com.hakunaa.app.core.AppTheme.pick(light, dark)
        }
        fun cardBg(fill: Int, radiusDp: Float, stroke: Int?, strokeDp: Int = 1) =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = radiusDp * resources.displayMetrics.density
                setColor(fill)
                if (stroke != null) setStroke(dp(strokeDp), stroke)
            }
        fun oval(fill: Int, stroke: Int?, strokeDp: Int = 1) =
            GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(fill)
                if (stroke != null) setStroke(dp(strokeDp), stroke)
            }
        val surface = pick(Color.WHITE, Color.parseColor("#12161C"))
        val accent = pick(Color.parseColor("#0B57D0"), Color.parseColor("#2F7CF6"))
        lateinit var dialog: androidx.appcompat.app.AlertDialog

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg(surface, 24f, MainColors.border)
                    }
        // Header: centred title + close X (no top image)
        val header = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(20) }
        }
        header.addView(textView("Theme", 21f, MainColors.text, bold = true).apply {
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            )
        })
        header.addView(textView("\u2715", 13f, MainColors.secondary, bold = true).apply {
            gravity = Gravity.CENTER
            contentDescription = "Close"
            background = oval(
                pick(Color.parseColor("#EEF1F5"), Color.parseColor("#1E242D")), null
            )
            isClickable = true
            isFocusable = true
            layoutParams = FrameLayout.LayoutParams(dp(30), dp(30), Gravity.CENTER_VERTICAL or Gravity.END)
                .apply { marginEnd = dp(18) }
            setOnClickListener { dialog.dismiss() }
        })
        card.addView(header)
        card.addView(textView(
            "Choose how Femilaa looks", 12.5f, MainColors.secondary
        ).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4); bottomMargin = dp(18) }
        })

        data class Opt(
            val name: String, val desc: String, val icon: Int,
            val tile: Int, val tint: Int
        )
        val options = listOf(
            Opt("System", "Follow your phone setting", R.drawable.ic_theme_system,
                pick(Color.parseColor("#E8EDF3"), Color.parseColor("#232B35")),
                MainColors.text),
            Opt("Light", "Bright, clean look", R.drawable.ic_theme_light,
                pick(Color.parseColor("#FFF1C7"), Color.parseColor("#2B2A20")),
                Color.parseColor("#F5A623")),
            Opt("Dark", "Easy on the eyes at night", R.drawable.ic_theme_dark,
                Color.parseColor("#1B2A4A"), Color.parseColor("#F7E8B0"))
        )
        val current = themeChoice()
        val body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), dp(20))
        }
        options.forEachIndexed { index, opt ->
            val selected = opt.name == current
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = cardBg(
                    if (selected) pick(
                        Color.parseColor("#E3EEFD"), Color.parseColor("#14263E")
                    ) else pick(
                        Color.parseColor("#F7F9FC"), Color.parseColor("#171C22")
                    ),
                    14f,
                    if (selected) accent else MainColors.border,
                    if (selected) 2 else 1
                )
                setPadding(dp(16), dp(14), dp(16), dp(14))
                isClickable = true
                isFocusable = true
                contentDescription = opt.name
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { if (index < options.lastIndex) bottomMargin = dp(12) }
                setOnClickListener {
                    themeValue?.text = opt.name
                    dialog.dismiss()
                    com.hakunaa.app.core.AppTheme.setChoice(this@MainActivity, opt.name)
                }
            }
            val tile = FrameLayout(this).apply {
                background = cardBg(opt.tile, 11f, null)
                layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
            }
            tile.addView(iconView(opt.icon, opt.tint, 24).apply {
                layoutParams = FrameLayout.LayoutParams(dp(24), dp(24), Gravity.CENTER)
            })
            row.addView(tile)
            val texts = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginStart = dp(14) }
            }
            texts.addView(textView(opt.name, 15.5f, MainColors.text, bold = true))
            texts.addView(textView(opt.desc, 12f, MainColors.secondary).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(2) }
            })
            row.addView(texts)
            row.addView(textView(
                if (selected) "\u2713" else "", 13f, Color.WHITE, bold = true
            ).apply {
                gravity = Gravity.CENTER
                background = if (selected) oval(accent, null)
                    else oval(Color.TRANSPARENT, MainColors.secondary, 2)
                layoutParams = LinearLayout.LayoutParams(dp(24), dp(24))
            })
            body.addView(row)
        }
        card.addView(body)

        // Lag fix: no ScrollView wrapper / clipToOutline /
        // window animation on normal screens - direct card,
        // instant lightweight open. Scroll only tiny heights.
        val cfg = resources.configuration
        val smallHeight = cfg.screenHeightDp < 660
        val content: View = if (smallHeight) ScrollView(this).apply {
            isFillViewport = true
            addView(card)
        } else card
        dialog = com.hakunaa.app.core.AppTheme.platformAlertBuilder(this)
            .setView(content).create()
        dialog.window?.apply {
            setWindowAnimations(0)
            setDimAmount(0.35f)
        }
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val widthDp = minOf(360, cfg.screenWidthDp - 24)
            val height = if (smallHeight) dp(cfg.screenHeightDp - 48)
                else ViewGroup.LayoutParams.WRAP_CONTENT
            setLayout(dp(widthDp), height)
            setGravity(Gravity.CENTER)
        }
    }

    /** Real: writes CacheManager's own duration preference.
     *  Professional redesign (2026-12-11) matching the Theme
     *  dialog: themed rounded card + selectable rows in BOTH
     *  Light and Dark (was the plain Android list dialog).
     *  Profile page itself unchanged. */
    private fun showCacheDialog() {
        val durations = CacheManager.DURATIONS_MINUTES
        val current = CacheManager.getDurationMinutes(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = roundedBg(Color.WHITE, 24f, this@MainActivity, MainColors.border)
            setPadding(dp(24), dp(24), dp(24), dp(20))
        }
        container.addView(textView("Cache auto-clear", 19f, MainColors.text, bold = true))
        container.addView(textView(
            "Unsaved results are deleted after this time", 13f, MainColors.secondary
        ).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        })
        lateinit var dialog: androidx.appcompat.app.AlertDialog
        val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        durations.forEach { minutes ->
            val label = CacheManager.durationLabel(minutes)
            val selected = minutes == current
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                background = roundedBg(
                    if (selected) MainColors.activePill else MainColors.searchBg,
                    16f, this@MainActivity,
                    if (selected) MainColors.blue else MainColors.border
                )
                setPadding(dp(16), dp(12), dp(16), dp(12))
                isClickable = true
                isFocusable = true
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
                setOnClickListener {
                    CacheManager.setDurationMinutes(this@MainActivity, minutes)
                    cacheValue?.text = label
                    dialog.dismiss()
                }
            }
            row.addView(textView(label, 16f, MainColors.text, bold = true).apply {
                layoutParams = LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f
                )
            })
            if (selected) row.addView(
                textView("✓", 18f, MainColors.blue, bold = true)
            )
            rows.addView(row)
        }
        // 7 rows: scroll-capped so header + Cancel always fit
        // small phones; no scroll needed on tall screens.
        val maxRowsDp = minOf(430, resources.configuration.screenHeightDp - 280)
            .coerceAtLeast(200)
        container.addView(android.widget.ScrollView(this).apply {
            isVerticalScrollBarEnabled = false
            addView(rows)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(maxRowsDp)
            )
        })
        container.addView(textView("Cancel", 15f, MainColors.text, bold = true).apply {
            gravity = Gravity.CENTER
            background = roundedBg(MainColors.searchBg, 14f, this@MainActivity, MainColors.border)
            isClickable = true
            isFocusable = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(48)
            ).apply { topMargin = dp(16) }
            setOnClickListener { dialog.dismiss() }
        })
        dialog = com.hakunaa.app.core.AppTheme.platformAlertBuilder(this)
            .setView(container).create()
        dialog.show()
        dialog.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            val widthDp = minOf(340, resources.configuration.screenWidthDp - 48)
            setLayout(dp(widthDp), ViewGroup.LayoutParams.WRAP_CONTENT)
        }
    }

    private fun notificationsOn(): Boolean =
        NotificationManagerCompat.from(this).areNotificationsEnabled()

    /** Real: opens the system notification settings for this app. */
    private fun openNotificationSettings() {
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            } else {
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                    .setData(Uri.parse("package:$packageName"))
            }
            startActivity(intent)
        } catch (_: Throwable) {
            Toast.makeText(this, "Could not open notification settings", Toast.LENGTH_SHORT)
                .show()
        }
    }

    /**
     * Request a Tool: opens the mail app compose directly, pre-filled
     * but fully editable before sending. Body carries ONLY the app
     * version, phone model and Android version.
     */
    private fun openRequestToolMail() {
        val model = listOf(Build.MANUFACTURER, Build.MODEL)
            .filter { it.isNotBlank() }
            .distinctBy { it.lowercase() }
            .joinToString(" ")
        val body = "Tool name:\n" +
            "What it should do:\n\n" +
            "\u2014\n" +
            "App version: ${versionName.ifBlank { "-" }}\n" +
            "Phone: $model\n" +
            "Android: ${Build.VERSION.RELEASE}"
        val intent = Intent(Intent.ACTION_SENDTO).apply {
            data = Uri.parse("mailto:")
            putExtra(Intent.EXTRA_EMAIL, arrayOf("black.ix.dev@gmail.com"))
            putExtra(Intent.EXTRA_SUBJECT, "Femilaa Tool Request")
            putExtra(Intent.EXTRA_TEXT, body)
        }
        try {
            startActivity(intent)
        } catch (_: android.content.ActivityNotFoundException) {
            Toast.makeText(this, "No mail app found on this phone", Toast.LENGTH_SHORT)
                .show()
        } catch (_: Throwable) {
            Toast.makeText(this, "Could not open your mail app", Toast.LENGTH_SHORT)
                .show()
        }
    }

    private fun shareApp() {
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Femilaa")
            putExtra(
                Intent.EXTRA_TEXT,
                "Femilaa — PDF, image and video tools that run 100% on your device. " +
                    "No account needed."
            )
        }
        try {
            startActivity(Intent.createChooser(send, "Share Femilaa"))
        } catch (_: Throwable) {
            Toast.makeText(this, "No app found to share with", Toast.LENGTH_SHORT).show()
        }
    }

    private fun rateApp() {
        // Play listing is not live yet (user 2026-12-21): show
        // Coming soon instead of opening a not-found store page.
        Toast.makeText(this, "Coming soon", Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val PREFS = "femilaa_main"
        private const val KEY_FAVORITES = "favorite_tool_ids"
        private const val KEY_FAVORITES_INIT = "favorite_tool_ids_initialized"
        private const val KEY_THEME = "theme_choice"

        /** Default pinned tools on first install
         * (user 2026-12-14, updated 2026-12-15): PDF Smart Compress,
         * Govt Form Resize, Organize PDF, Video Quick Compress,
         * Multi Compress, Convert Video, Image Smart Compress,
         * Remove Metadata. */
        private val DEFAULT_FAVORITE_IDS = listOf(
            "compress_pdf", "image_govt_form", "organize_pdf",
            "compress_video", "video_multi", "video_convert",
            "compress_image", "image_metadata"
        )
    }
}
