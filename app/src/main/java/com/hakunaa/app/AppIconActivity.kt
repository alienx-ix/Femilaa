package com.hakunaa.app

import com.femilaa.app.R

import android.app.Dialog
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.WindowInsetsCompat
import com.hakunaa.app.core.AppIconManager
import com.hakunaa.app.core.AppTheme
import com.hakunaa.app.video.VideoIconView

/** App Icon settings (v0.1.333, approved mockup app-icon-redesign4):
 *  top current icon (no box), 3x2 grid = 5 icons + Coming Soon,
 *  bottom restart-note box (rotate icon first, centred text).
 *  Tap a new icon -> popup: applies after restart; Later applies
 *  when the app is closed, Restart Now restarts immediately. */
class AppIconActivity : AppCompatActivity() {

    private var rootView: View? = null

    private fun statusBarHeight(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id) else dp(24)
    }

    private fun reapplyInsets() {
        val root = rootView ?: return
        // This screen never called StatusBar.setup, so on
        // targetSdk 36 edge-to-edge the window state could be
        // lost across minimize/reopen. Re-assert it every time.
        window?.let { w ->
            WindowCompat.setDecorFitsSystemWindows(w, false)
            WindowInsetsControllerCompat(w, w.decorView)
                .isAppearanceLightStatusBars = !AppTheme.darkActive
        }
        // Minimize/reopen bug: a freshly rebuilt root can miss the
        // insets dispatch, leaving content under the status bar.
        // Force a new dispatch and also apply the decor view's
        // current insets directly as a fallback.
        ViewCompat.requestApplyInsets(root)
        val decorInsets = window?.decorView?.rootWindowInsets
        if (decorInsets != null) {
            val bars = WindowInsetsCompat.toWindowInsetsCompat(decorInsets)
                .getInsets(WindowInsetsCompat.Type.systemBars())
            if (bars.top > 0) {
                root.setPadding(dp(20), bars.top + dp(14), dp(20), bars.bottom + dp(18))
            }
        }
        root.post { ViewCompat.requestApplyInsets(root) }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun pick(light: String, dark: String): Int =
        AppTheme.pick(Color.parseColor(light), Color.parseColor(dark))

    private fun rounded(fill: Int, radiusDp: Float, stroke: Int? = null, strokeDp: Int = 1) =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp * resources.displayMetrics.density
            setColor(fill)
            if (stroke != null) setStroke(dp(strokeDp), stroke)
        }

    private fun text(s: String, size: Float, color: Int, bold: Boolean = false) =
        TextView(this).apply {
            text = s; textSize = size; setTextColor(color)
            if (bold) typeface = Typeface.DEFAULT_BOLD
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        buildUi()
        reapplyInsets()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) reapplyInsets()
    }

    private fun buildUi() {
        val pageBg = pick("#F7F5FA", "#0F1216")
        val cardBg = pick("#FFFFFF", "#171C22")
        val textMain = pick("#17142B", "#E8ECEF")
        val textSub = pick("#6B6785", "#9AA7B4")
        val border = pick("#E7E3F2", "#2A333F")
        val accent = Color.parseColor("#7C3AED")
        // Dark: #7C3AED on the dark card/pill was invisible
        // (v0.1.333 phone test) — light violet text in Dark.
        val accentText = pick("#7C3AED", "#C4B5FD")
        val selected = AppIconManager.effective(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(pageBg)
            setPadding(dp(20), statusBarHeight() + dp(14), dp(20), dp(18))
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(dp(20), bars.top + dp(14), dp(20), bars.bottom + dp(18))
            insets
        }

        // Header
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        }
        header.addView(FrameLayout(this).apply {
            background = rounded(cardBg, 14f, border)
            layoutParams = LinearLayout.LayoutParams(dp(40), dp(40))
            isClickable = true; isFocusable = true
            setOnClickListener { finish() }
            addView(ImageView(this@AppIconActivity).apply {
                setImageResource(R.drawable.ic_main_back)
                setColorFilter(textMain)
                layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
            })
        })
        val titles = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(14) }
        }
        titles.addView(text("App Icon", 20f, textMain, bold = true))
        header.addView(titles)
        root.addView(header)

        val scroll = ScrollView(this).apply {
            isFillViewport = true
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        // Current icon — no background box (user rule)
        col.addView(text("CURRENT ICON", 11f, textSub, bold = true).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(18) }
        })
        col.addView(ImageView(this).apply {
            setImageResource(selected.iconRes)
            layoutParams = LinearLayout.LayoutParams(dp(96), dp(96)).apply {
                gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(12)
            }
        })
        col.addView(text(selected.name, 20f, textMain, bold = true).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })
        val pillText = when {
            AppIconManager.pending(this) != null -> "Applies after restart"
            selected.key == "prism" -> "Default  ·  Selected"
            else -> "Selected"
        }
        col.addView(text(pillText, 12f, accentText, bold = true).apply {
            gravity = Gravity.CENTER
            background = rounded(pick("#EFE9FD", "#2A2145"), 999f)
            setPadding(dp(14), dp(5), dp(14), dp(5))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.CENTER_HORIZONTAL; topMargin = dp(8) }
        })

        col.addView(text("Choose your icon", 17f, textMain, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(26) }
        })

        // 3 x 2 grid: 5 icons + Coming Soon
        val cells = ArrayList<View>()
        for (opt in AppIconManager.options) {
            val isSel = opt.key == selected.key
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                background = rounded(
                    cardBg, 20f,
                    if (isSel) Color.parseColor("#EC4899") else border,
                    if (isSel) 2 else 1
                )
                setPadding(dp(8), dp(14), dp(8), dp(12))
                isClickable = true; isFocusable = true
                setOnClickListener { if (!isSel) showPopup(opt) }
            }
            // Icon exact centre of the box (v0.1.332: tick badge
            // removed — it shifted the icon off-centre).
            card.addView(ImageView(this).apply {
                setImageResource(opt.iconRes)
                scaleType = ImageView.ScaleType.FIT_CENTER
                layoutParams = LinearLayout.LayoutParams(dp(64), dp(64)).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                }
            })
            card.addView(text(opt.name, 13f, textMain, bold = true).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            })
            card.addView(
                text(if (isSel) "Selected" else "Tap to use", 11f,
                    if (isSel) accentText else textSub, bold = isSel).apply {
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(2) }
                }
            )
            cells.add(card)
        }
        // Coming Soon (disabled)
        val soon = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * resources.displayMetrics.density
                setColor(pick("#FBFAFD", "#14181E"))
                // Dark: dashed border was too faint to see.
                setStroke(dp(1), pick("#E7E3F2", "#46536A"), dp(6).toFloat(), dp(4).toFloat())
            }
            setPadding(dp(8), dp(14), dp(8), dp(12))
            isClickable = true; isFocusable = true
            setOnClickListener {
                Toast.makeText(this@AppIconActivity, "New icon coming soon", Toast.LENGTH_SHORT).show()
            }
        }
        soon.addView(FrameLayout(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 18f * resources.displayMetrics.density
                colors = if (AppTheme.darkActive)
                    intArrayOf(Color.parseColor("#2A2145"), Color.parseColor("#3B1F35"))
                else
                    intArrayOf(Color.parseColor("#EDE9FE"), Color.parseColor("#FCE7F3"))
                orientation = GradientDrawable.Orientation.TL_BR
            }
            layoutParams = LinearLayout.LayoutParams(dp(64), dp(64))
            addView(text("✨", 26f, accentText).apply {
                gravity = Gravity.CENTER
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER
                )
            })
        })
        soon.addView(text("Coming Soon", 13f, textMain, bold = true).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(10) }
        })
        soon.addView(text("New icon soon", 11f, textSub).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        })
        cells.add(soon)

        for (rowIdx in 0 until 2) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(12) }
            }
            for (colIdx in 0 until 3) {
                val cell = cells[rowIdx * 3 + colIdx]
                cell.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply {
                        if (colIdx > 0) marginStart = dp(12)
                    }
                row.addView(cell)
            }
            col.addView(row)
        }
        scroll.addView(col)
        root.addView(scroll)

        // Bottom restart-note box: rotate icon first, centred text group
        val noteBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            background = rounded(cardBg, 20f, border)
            setPadding(dp(18), dp(16), dp(18), dp(16))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        // Original Video Tools Rotate icon, first in the box.
        noteBox.addView(VideoIconView(this).apply {
            kind = VideoIconView.Kind.ROTATE
            rotateVioletDisc = true
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
        })
        val noteTexts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(14) }
        }
        noteTexts.addView(text("App will restart to apply the icon", 14f, textMain, bold = true))
        noteTexts.addView(text("Your files and settings stay unchanged.", 12f, textSub).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(2) }
        })
        noteBox.addView(noteTexts)
        root.addView(noteBox)

        rootView = root
        setContentView(root)
        reapplyInsets()
    }

    private fun showPopup(option: AppIconManager.IconOption) {
        val cardBg = pick("#FFFFFF", "#1B2129")
        val textMain = pick("#17142B", "#E8ECEF")
        val textSub = pick("#6B6785", "#9AA7B4")

        val dialog = Dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            background = rounded(cardBg, 28f)
            setPadding(dp(28), dp(28), dp(28), dp(24))
        }
        box.addView(ImageView(this).apply {
            setImageResource(option.iconRes)
            layoutParams = LinearLayout.LayoutParams(dp(84), dp(84))
        })
        box.addView(text("Use ${option.name} icon?", 20f, textMain, bold = true).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        })
        box.addView(text("The new icon will apply after the app restarts.", 14f, textSub).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        })
        box.addView(text("Choose Later and it will apply when you close the app.", 13f, textSub).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(4) }
        })
        val buttons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(22) }
        }
        buttons.addView(text("Later", 15f, textMain, bold = true).apply {
            gravity = Gravity.CENTER
            background = rounded(pick("#F1EFF7", "#2A333F"), 999f)
            setPadding(dp(10), dp(14), dp(10), dp(14))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            isClickable = true; isFocusable = true
            setOnClickListener {
                AppIconManager.setPending(this@AppIconActivity, option)
                dialog.dismiss()
                buildUi()
                Toast.makeText(
                    this@AppIconActivity,
                    "Icon will apply when you close the app",
                    Toast.LENGTH_LONG
                ).show()
            }
        })
        buttons.addView(text("Restart Now", 15f, Color.WHITE, bold = true).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 999f * resources.displayMetrics.density
                colors = intArrayOf(Color.parseColor("#7C3AED"), Color.parseColor("#EC4899"))
                orientation = GradientDrawable.Orientation.LEFT_RIGHT
            }
            setPadding(dp(10), dp(14), dp(10), dp(14))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(12) }
            isClickable = true; isFocusable = true
            setOnClickListener {
                dialog.dismiss()
                // v0.1.356 (H9): Restart Now exits the process —
                // never kill running work. The old guard only
                // checked the video/WhatsApp services; PDF /
                // Image / Scanner jobs run on plain threads and
                // were killed mid-work. Defer to Later (applies
                // on app close; the Later apply itself uses
                // DONT_KILL_APP, so it never kills a job) when
                // ANY of these hold: a video/WhatsApp service is
                // running, another tool screen is alive under
                // App Icon, or a background thread is still
                // inside tool code. Unknown = defer (safe).
                val jobRunning = try {
                    com.hakunaa.app.video.MultiCompressService.isRunning() ||
                        com.hakunaa.app.video.SingleCompressService.isRunning() ||
                        com.hakunaa.app.whatsapp.WhatsAppOptimizeService.isRunning() ||
                        AppIconManager.hasOtherLiveActivity() ||
                        AppIconManager.hasRunningToolThread()
                } catch (_: Throwable) { true }
                if (jobRunning) {
                    AppIconManager.setPending(this@AppIconActivity, option)
                    buildUi()
                    Toast.makeText(
                        this@AppIconActivity,
                        "Work is still processing — icon will apply when you close the app",
                        Toast.LENGTH_LONG
                    ).show()
                    return@setOnClickListener
                }
                AppIconManager.applyNow(this@AppIconActivity, option)
                restartApp(option)
            }
        })
        box.addView(buttons)
        dialog.setContentView(box)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        dialog.window?.setLayout(
            (resources.displayMetrics.widthPixels * 0.88).toInt(),
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        dialog.show()
    }

    private fun restartApp(option: AppIconManager.IconOption) {
        val component = ComponentName(packageName, option.alias)
        val intent = Intent.makeRestartActivityTask(component)
        Handler(Looper.getMainLooper()).postDelayed({
            try {
                startActivity(intent)
            } catch (_: Throwable) {
                // Fall back to the main activity if the alias is not
                // resolvable yet; the icon is already applied.
                startActivity(Intent(this, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)
                })
            }
            finishAffinity()
            Runtime.getRuntime().exit(0)
        }, 350)
    }
}
