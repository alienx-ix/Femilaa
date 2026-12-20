package com.hakunaa.app.image

import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.card.MaterialCardView
import com.femilaa.app.R
import com.hakunaa.app.core.AppTheme
import com.hakunaa.app.core.FileUtils
import com.hakunaa.app.core.StatusBar
import com.hakunaa.app.ui.EXTRA_OPEN_TOOL
import com.hakunaa.app.ui.EXTRA_SHOW_INTRO

/**
 * Image tools hub (v0.1.111) — box-by-box menu, importance order,
 * professional look like the approved mockup. All 10 tools fit
 * one screen (v0.1.121: no search bar, no status card).
 *
 * Pick a photo, then tap a tool.
 *
 * - Compress: reduce file size — pick a resolution, see every
 *   level's real size, tap one to save (Smart results).
 * - Quick squish: one tap, just make the image smaller (best
 *   compression — tries every level, keeps the smallest).
 * - Crop: remove unwanted parts of the photo.
 * - Resize: change photo resolution.
 * - Social Media Crop: 1:1, 9:16, 4:5 (Instagram / TikTok / FB).
 * - Convert: change format to PNG, JPG, WebP.
 * - Color Correction: adjust colours, light and more.
 * - DP Edit: Circle or Square profile photo.
 * - Image to PDF: one A4 page per photo.
 * - Remove Metadata: strip location / camera / date (EXIF).
 *   (Target Size lives inside Compress — no separate card.)
 *
 * Everything is on-device. A compress output is never bigger than
 * the original.
 */
class ImageCompressActivity : AppCompatActivity() {

    private var inputUri: Uri? = null
    private var inputSize: Long = -1

    /** True while a tool screen is open — the pick is cleared on return. */
    private var launchedTool = false

    /** True while a tool launch is in flight (2026-12-06, LOW:
     *  a double-tap on a tool card used to launch the tool
     *  activity twice). Cleared in onResume, with launchedTool. */
    private var launchingTool = false

    private val pickImage =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
            inputUri = uri
            if (uri != null) {
                inputSize = FileUtils.fileSize(contentResolver, uri)
                // The tool that was tapped waits for the pick — run it now.
                val action = pendingAction
                pendingAction = null
                action?.invoke()
            } else {
                pendingAction = null
                // Direct Govt routing (Favorites/Quick/search):
                // cancelling its one pick returns to Main, not
                // this menu. Menu pick cancel stays on the menu.
                if (govtDirectReturn) {
                    govtDirectReturn = false
                    finish()
                }
            }
        }

    /** Forget the picked photo — a NEW photo is picked every time. */
    private fun clearPickedPhoto() {
        inputUri = null
        inputSize = -1
    }

    override fun onResume() {
        super.onResume()
        // Back from a tool: the photo goes away, next tap picks fresh.
        if (launchedTool) {
            launchedTool = false
            clearPickedPhoto()
        }
        launchingTool = false
    }

    /** The tool tapped while no image was picked yet — runs after the pick. */
    private var pendingAction: (() -> Unit)? = null

    /** Direct-routed Govt pick in flight — cancel returns to Main. */
    private var govtDirectReturn = false

    /** Run [action] with an image: now if one is picked, else ask first. */
    private fun withImage(action: () -> Unit) {
        if (inputUri != null) {
            action()
        } else {
            pendingAction = action
            pickImage.launch("image/*")
        }
    }

    private data class ToolDef(
        val title: String,
        val subtitle: String,
        val iconKind: ImageIconView.Kind,
        // Intro popup bullets (menu card tap + Favorites /
        // Quick pick / search direct routing, PDF/Video pattern).
        val explain: String = "",
        val pickLabel: String = "Pick Image",
        val fullWidth: Boolean = false,
        val action: () -> Unit
    )

    private lateinit var toolDefs: List<ToolDef>

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_image_compress)

        // Status bar (v0.1.97): keep it visible, no overlap.
        StatusBar.setup(this, true)
        findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar)
            .setNavigationOnClickListener { finish() }

        toolDefs = listOf(
            // Smart Compress FIRST (v0.1.125) — top-left, ahead
            // of Compress. Icons: code-drawn gradient (v0.1.169,
            // user-approved mockup v40) — ImageIconView.Kind.
            ToolDef("Smart Compress", "Try all levels, pick the best", ImageIconView.Kind.SMART, "• Try all levels, pick the best\n• Real sizes before you save\n• Smaller file, same look") {
                withImage { openTool(ImageToolActivity.MODE_SMART) }
            },
            ToolDef("Govt Form Resize", "Photo & Sign exact size", ImageIconView.Kind.GOVT, "• Photo & signature for govt forms\n• Exact px, cm or mm size\n• File size in your KB range") {
                // Intro Pick Image is THE pick (like every other
                // tool): picker first, Govt opens with the image
                // already loaded — no second Pick inside.
                withImage { openGovt() }
            },
            ToolDef("Crop", "Remove unwanted parts", ImageIconView.Kind.CROP, "• Remove unwanted parts\n• Drag the frame to fit\n• Keep only what matters") {
                withImage { openCrop() }
            },
            ToolDef("Resize", "Change photo resolution", ImageIconView.Kind.RESIZE, "• Change photo resolution\n• Set width and height\n• Smaller dimensions, smaller file") {
                withImage { openTool(ImageToolActivity.MODE_RESIZE) }
            },
            ToolDef("Social Media Crop", "1:1, 9:16, 4:5", ImageIconView.Kind.SOCIAL, "• Ready sizes for social apps\n• 1:1, 9:16 and 4:5 ratios\n• Fits the frame perfectly") {
                withImage { openTool(ImageToolActivity.MODE_FIT_SOCIAL) }
            },
            ToolDef("Convert", "PNG, JPG, WebP", ImageIconView.Kind.CONVERT, "• Change photo format\n• PNG, JPG and WebP\n• Pick the format you need") {
                withImage { openTool(ImageToolActivity.MODE_CONVERT) }
            },
            ToolDef("Color Correction", "Adjust colors, light & more", ImageIconView.Kind.COLOR, "• Adjust colours and light\n• Brightness, contrast and more\n• Preview before you save") {
                withImage { openEdit() }
            },
            ToolDef("DP Crop", "Circle & Square", ImageIconView.Kind.DP, "• Profile photo crop\n• Circle and square shapes\n• Perfect for WhatsApp DP") {
                withImage { openTool(ImageToolActivity.MODE_DP) }
            },
            ToolDef("Image to PDF", "Photo to PDF", ImageIconView.Kind.PDF, "• Turn your photos into a PDF\n• Pick the ones you want, reorder them", "Pick Images") {
                // v0.1.132 (Batch 16): multi-page screen — pick
                // MULTIPLE images, drag to reorder, then Create
                // PDF. The old single-image flow is gone.
                if (launchingTool) return@ToolDef
                launchingTool = true
                launchedTool = true
                startActivity(Intent(this, ImageToPdfActivity::class.java))
            },
            ToolDef("Remove Metadata", "Strip location & metadata", ImageIconView.Kind.META, "• Strip location and camera info\n• Removes EXIF metadata\n• Photo stays exactly the same") {
                withImage { openTool(ImageToolActivity.MODE_METADATA) }
            }
        )

        buildToolGrid()

        // Direct open from Main UI Quick pick / Favorites / search
        // (navigation routing only): show the tool intro popup
        // first (icon + bullets + Back / Pick Image, PDF/Video
        // pattern) — never the picker directly (user 2026-12-14).
        // Back from the intro finishes this activity, returning to
        // Main; Pick runs the SAME entry the menu card runs.
        // Without the intro flag the entry runs straight away, as
        // before. Skipped on rotation so a recreated activity
        // never reopens the picker.
        if (savedInstanceState == null) {
            val openId = intent.getStringExtra(EXTRA_OPEN_TOOL)
            val introTool = if (
                intent.getBooleanExtra(EXTRA_SHOW_INTRO, false)
            ) {
                val introTitle = mapOf(
                    "compress_image" to "Smart Compress",
                    "image_govt_form" to "Govt Form Resize",
                    "image_crop" to "Crop",
                    "image_resize" to "Resize",
                    "image_social" to "Social Media Crop",
                    "image_convert" to "Convert",
                    "image_color" to "Color Correction",
                    "image_dp" to "DP Crop",
                    "image_metadata" to "Remove Metadata",
                    "image_to_pdf" to "Image to PDF"
                )[openId]
                toolDefs.firstOrNull { it.title == introTitle }
            } else null
            if (introTool != null) {
                showToolPopup(introTool, finishOnBack = true)
            } else when (openId) {
                "compress_image" -> withImage { openTool(ImageToolActivity.MODE_SMART) }
                "image_govt_form" -> withImage { openGovt() }
                "image_crop" -> withImage { openCrop() }
                "image_resize" -> withImage { openTool(ImageToolActivity.MODE_RESIZE) }
                "image_social" -> withImage { openTool(ImageToolActivity.MODE_FIT_SOCIAL) }
                "image_convert" -> withImage { openTool(ImageToolActivity.MODE_CONVERT) }
                "image_color" -> withImage { openEdit() }
                "image_dp" -> withImage { openTool(ImageToolActivity.MODE_DP) }
                "image_metadata" -> withImage { openTool(ImageToolActivity.MODE_METADATA) }
                "image_to_pdf" -> {
                    if (!launchingTool) {
                        launchingTool = true
                        launchedTool = true
                        startActivity(Intent(this, ImageToPdfActivity::class.java))
                    }
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // Tool intro popup (PDF/Video pattern): menu card tap and
    // direct routing open this FIRST — icon in a teal-tinted
    // circle, short bullets, Back / Pick Image pills. Menu Back
    // returns to this menu; direct-routing Back returns to Main.
    // ------------------------------------------------------------------

    /** True while an intro popup is showing — a fast double-tap
     *  on a menu card must never stack two intro dialogs. */
    private var introShowing = false

    private fun popupPillButton(
        text: String, filled: Boolean, onClick: () -> Unit
    ): TextView {
        return TextView(this).apply {
            this.text = text
            textSize = 15f
            setTypeface(null, Typeface.BOLD)
            gravity = Gravity.CENTER
            isClickable = true
            isFocusable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                if (filled) {
                    setColor(AppTheme.bg(getColor(R.color.femilaa_teal)))
                } else {
                    setColor(AppTheme.bg(Color.WHITE))
                    setStroke(dp(1), AppTheme.border(getColor(R.color.femilaa_teal)))
                }
            }
            setTextColor(
                if (filled) Color.WHITE else getColor(R.color.femilaa_teal_dark)
            )
            setOnClickListener { onClick() }
        }
    }

    private fun showToolPopup(tool: ToolDef, finishOnBack: Boolean = false) {
        if (introShowing) return
        introShowing = true
        val dialog = AppTheme.dialog(this)
        dialog.setOnDismissListener { introShowing = false }
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * resources.displayMetrics.density
                setColor(AppTheme.bg(Color.WHITE))
                setStroke(dp(1), AppTheme.liteBorder())
            }
            setPadding(dp(24), dp(24), dp(24), dp(24))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }
        val iconWrap = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(AppTheme.bg(0xFFEFF8F4.toInt()))
            }
            layoutParams = LinearLayout.LayoutParams(dp(76), dp(76)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        val icon = ImageIconView(this).apply {
            kind = tool.iconKind
            // 56dp in the 76dp circle — exact PDF intro measure.
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(56))
        }
        iconWrap.addView(icon)
        card.addView(iconWrap)
        val title = TextView(this).apply {
            text = tool.title
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(16) }
        }
        card.addView(title)
        val explain = TextView(this).apply {
            text = tool.explain
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.START
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(12)
            }
        }
        card.addView(explain)
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(24) }
        }
        val btnBack = popupPillButton("Back", false) {
            dialog.dismiss()
            // Direct routing (Favorites / Quick pick / search):
            // Back returns to Main, not to this category menu.
            if (finishOnBack) finish()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                marginEnd = dp(8)
            }
        }
        val btnPick = popupPillButton(tool.pickLabel, true) {
            dialog.dismiss()
            if (finishOnBack && tool.title == "Govt Form Resize") {
                govtDirectReturn = true
            }
            tool.action()
        }.apply {
            layoutParams = LinearLayout.LayoutParams(0, dp(52), 1f).apply {
                marginStart = dp(8)
            }
        }
        btnRow.addView(btnBack)
        btnRow.addView(btnPick)
        card.addView(btnRow)
        outer.addView(card)
        dialog.setContentView(outer)
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        // Force the window to full width (PDF Fix #1 root cause:
        // a WRAP_CONTENT dialog measures the card collapsed).
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        if (finishOnBack) {
            // System Back / outside tap on the intro also returns
            // to Main. Pick dismisses (not cancels), so it never
            // finishes the activity.
            dialog.setOnCancelListener { finish() }
        }
        dialog.show()
    }

    /** dp -> px, same helper as VideoToolsActivity. */
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /** Build the box grid (2 per row; a full-width card gets its own row).
     *  v0.1.122: every row shares the screen height equally (weight),
     *  and each card fills its row — the grid FILLS the full screen,
     *  no empty space at the bottom.
     *  v0.1.170: EXACT Video Tools measurements — card margins dp(6)
     *  on all sides (the old setMargins(6, 4, 6, 4) was RAW PIXELS,
     *  not dp — that is why the Image cards were bigger with tiny
     *  gaps while the Video cards had proper 12dp gaps). */
    private fun buildToolGrid() {
        val container = findViewById<LinearLayout>(R.id.toolsContainer)
        container.removeAllViews()
        val tools = toolDefs
        var i = 0
        while (i < tools.size) {
            val tool = tools[i]
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
                )
            }
            val m = dp(6)
            val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 1f)
                .apply { setMargins(m, m, m, m) }
            row.addView(makeToolCard(tool), lp)
            if (!tool.fullWidth && i + 1 < tools.size && !tools[i + 1].fullWidth) {
                row.addView(makeToolCard(tools[i + 1]), lp)
                i += 2
            } else {
                i++
            }
            container.addView(row)
        }
    }

    private fun makeToolCard(tool: ToolDef): View {
        val card = layoutInflater.inflate(R.layout.item_image_tool, null) as MaterialCardView
        // Dark: the layout card fill is a light teal (#EFF8F4) —
        // set it at creation through AppTheme (Light = exact
        // #EFF8F4, Dark = sampled Image card) so the night-aware
        // white title is never on a light card. Stroke likewise.
        card.setCardBackgroundColor(AppTheme.bg(0xFFEFF8F4.toInt()))
        card.strokeColor = AppTheme.border(0xFF00BFA5.toInt())
        val icon = card.findViewById<ImageIconView>(R.id.ivIcon)
        icon.kind = tool.iconKind
        card.findViewById<TextView>(R.id.tvTitle).text = tool.title
        card.findViewById<TextView>(R.id.tvSubtitle).text = tool.subtitle
        // Menu card tap shows the intro first (PDF/Video pattern,
        // user 2026-12-14): Back returns to this menu, Pick runs
        // the exact same entry the card used to run directly.
        card.setOnClickListener { showToolPopup(tool) }
        return card
    }

    private fun requireImage(): Boolean {
        if (inputUri == null) {
            Toast.makeText(this, getString(R.string.pick_first_image), Toast.LENGTH_SHORT).show()
            return false
        }
        return true
    }

    private fun openTool(mode: String) {
        if (!requireImage()) return
        if (launchingTool) return
        launchingTool = true
        launchedTool = true
        val intent = Intent(this, ImageToolActivity::class.java)
        intent.putExtra(ImageToolActivity.EXTRA_MODE, mode)
        intent.putExtra(ImageToolActivity.EXTRA_IMAGE_URI, inputUri.toString())
        startActivity(intent)
    }

    private fun openGovt() {
        if (!requireImage()) return
        if (launchingTool) return
        launchingTool = true
        launchedTool = true
        govtDirectReturn = false
        val intent = Intent(this, GovtFormActivity::class.java)
        intent.putExtra(GovtFormActivity.EXTRA_IMAGE_URI, inputUri.toString())
        startActivity(intent)
    }

    private fun openEdit() {
        if (!requireImage()) return
        if (launchingTool) return
        launchingTool = true
        launchedTool = true
        val intent = Intent(this, ImageEditActivity::class.java)
        intent.putExtra(ImageEditActivity.EXTRA_IMAGE_URI, inputUri.toString())
        startActivity(intent)
    }

    private fun openCrop() {
        if (!requireImage()) return
        if (launchingTool) return
        launchingTool = true
        launchedTool = true
        val intent = Intent(this, ImageCropActivity::class.java)
        intent.putExtra(ImageCropActivity.EXTRA_IMAGE_URI, inputUri.toString())
        startActivity(intent)
    }

}
