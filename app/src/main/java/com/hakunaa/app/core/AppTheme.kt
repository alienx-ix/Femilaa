package com.hakunaa.app.core

import android.app.Activity
import android.app.Application
import android.app.Dialog
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.graphics.ColorUtils
import androidx.core.view.WindowInsetsControllerCompat
import java.util.Collections
import java.util.WeakHashMap

/**
 * Dark Mode — COLOUR ONLY, no element/design/layout change.
 *
 * v0.1.299 lesson (user phone screenshots): the previous in-place
 * colour-remap walker failed both ways — GradientDrawable fills
 * stayed white in Dark (hidden-API reflection blocked, so cards
 * were white with white titles), and switching back to Light left
 * a half-theme (dark page/nav, white cards, white titles) because
 * mutated views were never restored. That approach is REMOVED.
 *
 * Now every screen chooses its colours AT CREATION TIME through
 * the helpers below ([bg], [page], [text], [border], [tint],
 * [pick]): in Light they return the original colour untouched
 * (exact original light UI), in Dark they return the sampled
 * Old UI Dark equivalent. Nothing is mutated after creation, so
 * there is nothing stale to restore. A theme switch recreates
 * the activity stack (see [setChoice] + generation tracking in
 * [install]), so every screen is rebuilt with the new palette —
 * full Dark one way, exact original Light the other, no
 * half-theme. Scanner activities are never recreated by a theme
 * switch and never read these helpers (always dark, user rule);
 * they also pin the fixed-light Material theme in the manifest.
 *
 * Default theme is LIGHT; Dark only when the user picks it in
 * Profile. Palette sampled pixel-exact from the user's approved
 * Old UI Dark reference images.
 */
object AppTheme {

    private const val PREFS = "femilaa_main"
    private const val KEY_THEME = "theme_choice"
    private const val KEY_THEME_MIGRATED = "theme_default_light_migrated"
    private const val SCANNER_PACKAGE = "com.hakunaa.app.scanner"
    // Image Crop is a black screen in BOTH themes, so its
    // system-bar icons must stay light even in Light theme.
    private const val IMAGE_CROP_ACTIVITY = "com.hakunaa.app.image.ImageCropActivity"

    // Professional dark palette with NEON category borders
    // (user 2026-12-10: v0.1.300 neon was right, v0.1.301
    // muted was poor — neon border back, handled
    // professionally everywhere else). Rich category-tinted
    // card faces sampled from the approved Old UI Dark
    // reference, full-identity neon outlines, icon tiles one
    // clearly LIGHTER rich step above the card (never
    // invisible), readable text/secondary on every card.
    val BG: Int = Color.parseColor("#0F1216")
    val SURFACE: Int = Color.parseColor("#171C22")
    val SURFACE_NEUTRAL: Int = Color.parseColor("#1B2129")
    val RAISED: Int = Color.parseColor("#232B35")
    val BORDER: Int = Color.parseColor("#2A333F")
    val TEXT: Int = Color.parseColor("#E8ECEF")
    val SECONDARY: Int = Color.parseColor("#9AA7B4")

    // MINIMAL category card faces (user 2026-12-10: menu
    // backgrounds were too much / saturated — professional
    // minimal needed). Near-neutral dark surface with only a
    // slight category hint; the NEON border carries identity.
    val CARD_PDF: Int = Color.parseColor("#151B24")
    val CARD_IMAGE: Int = Color.parseColor("#151C1B")
    val CARD_VIDEO: Int = Color.parseColor("#1B171C")
    val CARD_WHATSAPP: Int = Color.parseColor("#151C17")
    // Icon tiles / pale-tint surfaces (menu cards map here):
    // one subtle elevation step lighter than the card face,
    // slight category hint only — never saturated, never the
    // same colour as the card (v0.1.300 tiles vanished).
    val TILE_PDF: Int = Color.parseColor("#1E2A3C")
    val TILE_IMAGE: Int = Color.parseColor("#1D2E2A")
    val TILE_VIDEO: Int = Color.parseColor("#2C2129")
    val TILE_WHATSAPP: Int = Color.parseColor("#1E2E23")
    // NEON identity outlines (full category colour).
    val BORDER_PDF: Int = Color.parseColor("#2584D6")
    val BORDER_IMAGE: Int = Color.parseColor("#11B7A0")
    val BORDER_VIDEO: Int = Color.parseColor("#E66992")
    val BORDER_WHATSAPP: Int = Color.parseColor("#25D366")

    /**
     * Current effective dark state, kept in sync by [install],
     * [setChoice], [applyNightMode] and [refresh] (system uiMode
     * changes). Colour helpers read this so call sites deep inside
     * view-building lambdas need no Context plumbing. It is only
     * ever read while building views, and a switch recreates the
     * screens, so it can never disagree with what is on screen.
     */
    @Volatile
    var darkActive: Boolean = false
        private set

    fun choice(context: Context): String =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_THEME, "Light") ?: "Light"

    /** One-time migration: a stored "System" from before the
     *  Light-default rule becomes "Light". */
    private fun migrateDefaultToLight(context: Context) {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (prefs.getBoolean(KEY_THEME_MIGRATED, false)) return
        val editor = prefs.edit().putBoolean(KEY_THEME_MIGRATED, true)
        if (prefs.getString(KEY_THEME, null) == "System") {
            editor.putString(KEY_THEME, "Light")
        }
        editor.apply()
    }

    fun isDark(context: Context): Boolean = when (choice(context)) {
        "Dark" -> true
        "Light" -> false
        else -> (context.resources.configuration.uiMode and
            Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    /** Recompute [darkActive] (app start / system uiMode change). */
    fun refresh(context: Context) {
        darkActive = isDark(context)
    }

    /** Apply the saved choice to AppCompat night mode so
     *  values-night resources (dialogs, menus, @color) match.
     *
     *  Splash white-flash root fix (v0.1.343): AppCompat night
     *  mode is in-process only, so the Android 12+ system
     *  splash / starting window — drawn by the system BEFORE
     *  the app process starts — resolved values vs values-night
     *  from the SYSTEM light/dark setting. App Dark + system
     *  Light therefore opened with a light (#F6F7F9, seen as
     *  white) splash, then flipped dark; app Light + system
     *  Dark flipped the other way. UiModeManager
     *  .setApplicationNightMode (API 31+) registers the app's
     *  own night mode WITH THE SYSTEM, which persists it and
     *  applies it to the starting window/splash of the next
     *  cold start — so the very first frame is already
     *  dark-matched in Dark and light-matched in Light,
     *  whichever way the system setting points. Called on
     *  every app start and every theme switch (setChoice ->
     *  applyNightMode), so it is always registered before the
     *  next cold open. Limits: the first cold open after
     *  installing this version (before it has run once) and
     *  Android <12 starting windows can still follow the
     *  system setting for that one frame. */
    fun applyNightMode(context: Context) {
        refresh(context)
        AppCompatDelegate.setDefaultNightMode(
            when (choice(context)) {
                "Dark" -> AppCompatDelegate.MODE_NIGHT_YES
                "Light" -> AppCompatDelegate.MODE_NIGHT_NO
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            }
        )
        if (android.os.Build.VERSION.SDK_INT >= 31) {
            try {
                val uiMode = context.getSystemService(
                    android.app.UiModeManager::class.java
                )
                uiMode?.setApplicationNightMode(
                    when (choice(context)) {
                        "Dark" -> android.app.UiModeManager.MODE_NIGHT_YES
                        "Light" -> android.app.UiModeManager.MODE_NIGHT_NO
                        else -> android.app.UiModeManager.MODE_NIGHT_AUTO
                    }
                )
            } catch (_: Throwable) {
            }
        }
    }

    // ------------------------------------------------------------------
    // Theme switch: explicit recreate, whole stack, both directions
    // ------------------------------------------------------------------

    /** Bumped on every effective theme change. Each activity
     *  records the generation it was created under; a background
     *  activity resumed under a newer generation recreates itself
     *  once, so no screen in the stack keeps the old theme. */
    @Volatile
    private var generation: Int = 0

    private val activityGeneration: MutableMap<Activity, Int> =
        Collections.synchronizedMap(WeakHashMap())

    /** Effective dark state each activity was built under; a
     *  mismatch on resume (theme switch or system uiMode change
     *  while backgrounded) rebuilds it once. */
    private val activityBuiltDark: MutableMap<Activity, Boolean> =
        Collections.synchronizedMap(WeakHashMap())

    @Volatile
    private var resumedActivity: Activity? = null

    /**
     * Switch theme: persist, flip [darkActive] BEFORE recreating
     * (so rebuilt screens pick the new palette), apply AppCompat
     * night mode (values-night resources), then explicitly
     * recreate the resumed activity. Background activities are
     * caught by the generation check on resume. Scanner
     * activities are excluded — untouched by a switch.
     * Re-selecting the current theme is a no-op (no flash/loop).
     */
    fun setChoice(context: Context, value: String) {
        if (choice(context) == value) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY_THEME, value).apply()
        generation++
        applyNightMode(context)
        val top = resumedActivity
        if (top != null && !top.isFinishing && !top.isDestroyed &&
            !top.javaClass.name.startsWith(SCANNER_PACKAGE)
        ) {
            // Record the new generation first so the resume check
            // does not recreate the fresh instance a second time.
            activityGeneration[top] = generation
            activityBuiltDark[top] = darkActive
            top.recreate()
        }
    }

    /**
     * Install once from the Application: default-Light migration,
     * night mode, activity generation tracking (stack refresh on
     * switch) and system-bar icon colours. No view mutation.
     */
    fun install(app: Application) {
        migrateDefaultToLight(app)
        applyNightMode(app)
        app.registerActivityLifecycleCallbacks(
            object : Application.ActivityLifecycleCallbacks {
                // Scanner pin: local night mode OFF before onCreate,
                // so values-night colours can never leak into the
                // Scanner's screens (Pages / PDF Export are light;
                // the camera screens are always dark by design).
                // Scanner stays exactly as it was in both themes.
                override fun onActivityPreCreated(activity: Activity, b: Bundle?) {
                    if (activity.javaClass.name.startsWith(SCANNER_PACKAGE) &&
                        activity is AppCompatActivity
                    ) {
                        try {
                            activity.delegate.localNightMode =
                                AppCompatDelegate.MODE_NIGHT_NO
                        } catch (_: Throwable) {
                        }
                    }
                }

                override fun onActivityCreated(activity: Activity, b: Bundle?) {
                    activityGeneration[activity] = generation
                    activityBuiltDark[activity] = darkActive
                    if (activity.javaClass.name.startsWith(SCANNER_PACKAGE)) return
                    // Window background matches the theme before the
                    // first frame: no light flash entering Dark, no
                    // dark flash returning to Light. Light uses the
                    // splash/Home tone #F6F7F9, never pure white
                    // (v0.1.343: pure white here was the full-white
                    // flash at splash start/close).
                    try {
                        activity.window.setBackgroundDrawable(
                            ColorDrawable(if (darkActive) BG else Color.parseColor("#F6F7F9"))
                        )
                        val controller = WindowInsetsControllerCompat(
                            activity.window, activity.window.decorView
                        )
                        val lightBars = !darkActive &&
                            activity.javaClass.name != IMAGE_CROP_ACTIVITY
                        controller.isAppearanceLightStatusBars = lightBars
                        controller.isAppearanceLightNavigationBars = lightBars
                    } catch (_: Throwable) {
                    }
                }

                override fun onActivityResumed(activity: Activity) {
                    resumedActivity = activity
                    if (activity.javaClass.name.startsWith(SCANNER_PACKAGE)) return
                    // Stack refresh: built under an older theme
                    // generation -> rebuild once with the new one.
                    refresh(activity)
                    val builtUnder = activityGeneration[activity]
                    val builtDark = activityBuiltDark[activity]
                    if (((builtUnder != null && builtUnder != generation) ||
                            (builtDark != null && builtDark != darkActive)) &&
                        !activity.isFinishing && !activity.isDestroyed
                    ) {
                        activityGeneration[activity] = generation
                        activityBuiltDark[activity] = darkActive
                        activity.recreate()
                        return
                    }
                    try {
                        val controller = WindowInsetsControllerCompat(
                            activity.window, activity.window.decorView
                        )
                        val lightBars = !darkActive &&
                            activity.javaClass.name != IMAGE_CROP_ACTIVITY
                        controller.isAppearanceLightStatusBars = lightBars
                        controller.isAppearanceLightNavigationBars = lightBars
                    } catch (_: Throwable) {
                    }
                }

                override fun onActivityPaused(activity: Activity) {
                    if (resumedActivity === activity) resumedActivity = null
                }

                override fun onActivityDestroyed(activity: Activity) {
                    activityGeneration.remove(activity)
                    activityBuiltDark.remove(activity)
                    if (resumedActivity === activity) resumedActivity = null
                }

                override fun onActivityStarted(a: Activity) = Unit
                override fun onActivityStopped(a: Activity) = Unit
                override fun onActivitySaveInstanceState(a: Activity, b: Bundle) = Unit
            }
        )
    }

    // ------------------------------------------------------------------
    // Dialog factories: AppCompat Material dialogs, so title, items,
    // buttons and window surface follow values / values-night.
    // (Platform android.app.AlertDialog rendered grey in Dark.)
    // ------------------------------------------------------------------

    /** Plain Dialog. NEVER touch the window background here:
     *  the old onShow listener overwrote callers' transparent
     *  window with an opaque surface, flattening every intro /
     *  leave card into a full-width sheet with no box or border
     *  visible (user screenshots 2026-12-11). Callers own their
     *  window: transparent + rounded bordered card, or the
     *  platform theme surface when they set nothing. */
    fun dialog(context: Context): Dialog = Dialog(context)

    /** Lite border for dialog/intro/leave cards: soft outline
     *  in Light, clearly visible lite grey in Dark so the
     *  rounded box reads as a perfect box on the dark page. */
    fun liteBorder(): Int =
        pick(Color.parseColor("#E2E8F0"), Color.parseColor("#46566B"))

    /** Progress track: pale in Light, visible mid-grey in Dark
     *  (theme-default track was invisible on dark cards). */
    fun progressTrack(light: Int): Int =
        pick(light, Color.parseColor("#4A586B"))

    fun alertBuilder(context: Context): AlertDialog.Builder =
        AlertDialog.Builder(context)

    /** Kept name for existing call sites; now AppCompat too. */
    fun platformAlertBuilder(context: Context): AlertDialog.Builder =
        AlertDialog.Builder(context)

    // ------------------------------------------------------------------
    // Source colour helpers. Light: identity (exact original).
    // Dark: sampled Old UI Dark equivalent, hue preserved.
    // ------------------------------------------------------------------

    /** Explicit light/dark pair where a heuristic is not enough
     *  (search field, active pill, chips). */
    fun pick(light: Int, dark: Int): Int = if (darkActive) dark else light

    /** Card / chip / tile / button background. */
    fun bg(color: Int): Int = if (darkActive) mapBackground(color) else color

    /** Full-page background (light page -> sampled near-black). */
    fun page(color: Int): Int = if (darkActive) mapPage(color) else color

    /** Text colour (dark -> white, grey -> readable grey,
     *  coloured -> lightened; white on coloured buttons kept). */
    fun text(color: Int): Int = if (darkActive) mapText(color) else color

    /** Border/stroke (light outline -> dark outline, category
     *  border -> sampled border; white ring kept white). */
    fun border(color: Int): Int = when {
        !darkActive -> color
        color == Color.WHITE -> Color.WHITE
        else -> mapBorder(color)
    }

    /** Icon tint (dark/grey glyph -> light, colour kept). */
    fun tint(color: Int): Int = if (darkActive) mapTint(color) else color

    // ------------------------------------------------------------------
    // Mapping (pure functions; also used by BubbleCard's own draw)
    // ------------------------------------------------------------------

    private fun hsl(color: Int): FloatArray {
        val out = FloatArray(3)
        ColorUtils.colorToHSL(color, out)
        return out
    }

    private fun withHsl(color: Int, sat: Float, light: Float): Int {
        val h = hsl(color)[0]
        return ColorUtils.HSLToColor(floatArrayOf(h, sat, light)) or
            (Color.alpha(color) shl 24)
    }

    fun mapPage(color: Int): Int {
        if (Color.alpha(color) < 10) return color
        val (_, _, light) = hsl(color)
        if (light < 0.5f) return color
        return BG
    }

    private fun categoryCard(hue: Float): Int? = when {
        hue in 195f..245f -> CARD_PDF
        hue in 150f..195f -> CARD_IMAGE
        hue in 95f..150f -> CARD_WHATSAPP
        hue >= 300f -> CARD_VIDEO
        else -> null
    }

    private fun categoryBorder(hue: Float): Int? = when {
        hue in 195f..245f -> BORDER_PDF
        hue in 150f..195f -> BORDER_IMAGE
        hue in 95f..150f -> BORDER_WHATSAPP
        hue >= 300f -> BORDER_VIDEO
        else -> null
    }

    private fun categoryTile(hue: Float): Int? = when {
        hue in 195f..245f -> TILE_PDF
        hue in 150f..195f -> TILE_IMAGE
        hue in 95f..150f -> TILE_WHATSAPP
        hue >= 300f -> TILE_VIDEO
        else -> null
    }

    /**
     * Card FACE for a pale category tint (BubbleCard): muted
     * card tint, one step BELOW the icon tile that sits on it.
     * Generic pale tints elsewhere (tiles/chips) go through
     * [mapBackground] and land on the lighter tile step.
     */
    fun mapCardFace(color: Int): Int {
        if (Color.alpha(color) < 10) return color
        val (hue, sat, _) = hsl(color)
        return if (sat < 0.10f) SURFACE
        else categoryCard(hue)
            ?: withHsl(color, sat.coerceIn(0.16f, 0.30f), 0.11f)
    }

    /** Wave/badge accent: full identity hue (neon family),
     *  readable lightness. */
    fun mapAccent(color: Int): Int =
        withHsl(color, hsl(color)[1].coerceIn(0.55f, 0.85f), 0.55f)

    fun mapBackground(color: Int): Int {
        if (Color.alpha(color) < 10) return color
        val (hue, sat, light) = hsl(color)
        return when {
            // White card -> elevation surface.
            light > 0.96f && sat < 0.25f -> SURFACE
            // Pale tint = icon tile / chip / tinted row: the
            // LIGHTER muted tile step, so it reads on top of
            // its card face (never the same colour as the card).
            light > 0.85f ->
                if (sat < 0.10f) SURFACE_NEUTRAL
                else categoryTile(hue)
                    ?: withHsl(color, sat.coerceIn(0.18f, 0.34f), 0.15f)
            light > 0.70f ->
                if (sat < 0.10f) RAISED
                else categoryTile(hue)
                    ?: withHsl(color, sat.coerceIn(0.18f, 0.34f), 0.17f)
            light > 0.55f && sat < 0.15f -> BORDER
            // Saturated action button: keep full identity.
            sat > 0.75f && light in 0.35f..0.65f -> color
            else -> color // identity / already dark: keep
        }
    }

    fun mapBorder(color: Int): Int {
        if (Color.alpha(color) < 10) return color
        val (hue, sat, light) = hsl(color)
        return when {
            sat > 0.40f && light in 0.30f..0.85f ->
                categoryBorder(hue) ?: color
            // Near-neutral pale outline (#CFD8DC unselected
            // option/chip borders): lite white-grey in Dark.
            // It used to fall into the blue category border,
            // giving Video tools a pink+blue mix (user
            // 2026-12-11). Selected borders stay identity.
            light > 0.80f ->
                if (sat < 0.28f) Color.parseColor("#8A99AD")
                else categoryBorder(hue)
                    ?: withHsl(color, sat.coerceIn(0.55f, 0.85f), 0.55f)
            light in 0.55f..0.80f && sat < 0.25f ->
                Color.parseColor("#74849A")
            light < 0.35f && sat > 0.40f ->
                categoryBorder(hue) ?: withHsl(color, sat.coerceIn(0.55f, 0.85f), 0.55f)
            else -> color
        }
    }

    fun mapText(color: Int): Int {
        if (Color.alpha(color) < 10) return color
        val (_, sat, light) = hsl(color)
        return when {
            light > 0.90f -> color // white text on coloured buttons
            light < 0.30f ->
                if (sat < 0.55f) TEXT
                else withHsl(color, sat.coerceIn(0.55f, 0.80f), 0.72f)
            light <= 0.62f ->
                if (sat < 0.30f) SECONDARY
                else withHsl(color, sat.coerceIn(0.50f, 0.78f), 0.70f)
            else -> color
        }
    }

    fun mapTint(color: Int): Int {
        if (Color.alpha(color) < 10) return color
        val (_, sat, light) = hsl(color)
        return when {
            light > 0.90f -> color
            light < 0.30f ->
                if (sat < 0.55f) Color.parseColor("#D7DEE6")
                else withHsl(color, sat.coerceIn(0.55f, 0.82f), 0.66f)
            light <= 0.62f && sat < 0.30f -> SECONDARY
            light <= 0.50f && sat >= 0.30f ->
                withHsl(color, sat.coerceIn(0.55f, 0.82f), 0.63f)
            else -> color
        }
    }
}
