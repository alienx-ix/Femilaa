package com.hakunaa.app.image

import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.Window
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.femilaa.app.R
import com.hakunaa.app.core.AppTheme
import com.hakunaa.app.core.CacheManager
import com.hakunaa.app.core.FileUtils
import com.hakunaa.app.core.MediaStoreSaver
import com.hakunaa.app.core.StatusBar
import java.io.File

/**
 * DP Crop — professional adjust step (v0.1.124, crop tool
 * v0.1.133 Batch 17). Tapping a DP preview opens this screen:
 * the CROP TOOL itself — drag the circle/square frame to move
 * it, drag a corner (Square) or the edge (Circle) to resize it
 * — and pick the outer area (Blur / Color / Transparent for
 * Circle), drawn live exactly as the saved DP will look. Save
 * renders full-res via [ImageCompressor.dpCircleRect] (Circle)
 * or crop-to-frame + [ImageCompressor.dpSquare] (Square — the
 * dragged frame IS the saved crop, 2026-12-06 audit H-9) and
 * shows the professional Saved popup.
 */
class DpAdjustActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_IMAGE_URI = "image_uri"
        const val EXTRA_CIRCLE = "circle"
        const val EXTRA_DP_BG = "dp_bg"
        const val EXTRA_DP_COLOR = "dp_color"
    }

    private var inputFile: File? = null
    private var bitmap: Bitmap? = null
    private var circle = false
    private var dpBackground = ImageCompressor.DpBackground.BLUR
    private var dpBgColor = 0xFFFFFFFF.toInt()
    private var saving = false
    /** Saved state waiting to be applied once the bitmap loads
     *  (2026-12-06, audit I-M4 — the load is async). */
    private var pendingRestore: Bundle? = null

    private lateinit var adjustView: DpAdjustView
    private lateinit var tvStatus: TextView
    private lateinit var colorRow: LinearLayout
    private val dpBgChips = mutableListOf<TextView>()

    /** The rendered preview file (v0.1.135, Batch 19): the real
     *  cropped output, shown in the preview dialog after the user
     *  taps Save — saved to Pictures from the preview, deleted
     *  if the user goes back to the crop tool. */
    private var previewFile: File? = null
    private var previewDialog: Dialog? = null

    /** Height of a system bar (status / navigation) in px, 0 if
     *  the device has none (gesture nav). Falls back to
     *  [fallbackDp]. */
    private fun systemBarHeight(name: String, fallbackDp: Int): Int {
        val density = resources.displayMetrics.density
        val id = resources.getIdentifier(name, "dimen", "android")
        return if (id > 0) resources.getDimensionPixelSize(id)
        else (fallbackDp * density).toInt()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val density = resources.displayMetrics.density
        pendingRestore = savedInstanceState
        circle = intent.getBooleanExtra(EXTRA_CIRCLE, false)
        dpBackground = try {
            ImageCompressor.DpBackground.valueOf(
                intent.getStringExtra(EXTRA_DP_BG) ?: "BLUR"
            )
        } catch (_: Throwable) {
            ImageCompressor.DpBackground.BLUR
        }
        dpBgColor = intent.getIntExtra(EXTRA_DP_COLOR, 0xFFFFFFFF.toInt())

        // System bar heights (explicit — this screen is
        // full-screen like Book, so StatusBar.setup runs with
        // applyInsets = false and the bars place themselves below
        // the status bar / above the nav bar).
        val statusBarH = systemBarHeight("status_bar_height", 24)
        val navBarH = systemBarHeight("navigation_bar_height", 0)

        // Full-screen crop (v0.1.135, Batch 19): the photo fills
        // the screen. Root is a FrameLayout — the crop view takes
        // the whole screen, with margins leaving room for the top
        // bar and the bottom panel. The old LinearLayout stacked
        // the photo as a small square between the bars; the user
        // called DP Crop "nala vae ila" and asked for a full-screen
        // crop, so the photo now fills all the space the bars
        // leave. The bottom panel is a compact overlay that does
        // not shrink the photo beyond its own height.
        val root = FrameLayout(this).apply {
            setBackgroundColor(getColor(R.color.femilaa_background))
        }
        // The crop view: full screen, margins for the bars.
        adjustView = DpAdjustView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ).apply {
                topMargin = statusBarH + (56 * density).toInt()
                // Bottom margin: estimated first (chips 52 +
                // colour 52 + hint 28 + buttons 80 + panel
                // padding 16), refined once the panel is measured
                // below.
                bottomMargin = (228 * density).toInt() + navBarH
            }
        }
        root.addView(adjustView)
        // Top bar overlay: X + title, below the status bar.
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(getColor(R.color.femilaa_background))
            setPadding(
                (8 * density).toInt(), 0,
                (16 * density).toInt(), 0
            )
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                (56 * density).toInt(),
                Gravity.TOP
            ).apply { topMargin = statusBarH }
        }
        val close = ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(getColor(R.color.femilaa_text))
            setPadding(
                (8 * density).toInt(), (8 * density).toInt(),
                (8 * density).toInt(), (8 * density).toInt()
            )
            layoutParams = LinearLayout.LayoutParams(
                (40 * density).toInt(), (40 * density).toInt()
            )
        }
        close.setOnClickListener { finish() }
        val title = TextView(this).apply {
            text = if (circle) "DP Crop — Circle" else "DP Crop — Square"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            setPadding((12 * density).toInt(), 0, 0, 0)
        }
        topBar.addView(close)
        topBar.addView(title)
        root.addView(topBar)

        // Bottom panel overlay: chips + swatches + hint + status
        // + Back/Save, pinned to the bottom over the photo.
        val bottomPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.femilaa_background))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
            setPadding(0, 0, 0, (16 * density).toInt() + navBarH)
        }
        // Outer-area chips: Blur / Color / Transparent.
        // 2026-12-06 (audit I-H5): Transparent is offered for
        // Square too now — the Square save goes through dpSquare
        // (fit + outer area, PNG when transparent), so all three
        // choices are real for both shapes. The old "Circle only"
        // limit left Square + Transparent arriving here with no
        // chip selected and saving as a plain JPG crop.
        val chipsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, (16 * density).toInt(), 0, 0)
        }
        dpBgChips.clear()
        val chipDefs = mutableListOf(
            ImageCompressor.DpBackground.BLUR to "Blur",
            ImageCompressor.DpBackground.COLOR to "Color",
            ImageCompressor.DpBackground.TRANSPARENT to "Transparent"
        )
        for ((bg, label) in chipDefs) {
            val chip = TextView(this).apply {
                text = label
                textSize = 13f
                setTypeface(null, Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding(
                    (14 * density).toInt(), (10 * density).toInt(),
                    (14 * density).toInt(), (10 * density).toInt()
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (8 * density).toInt() }
            }
            chip.setOnClickListener {
                dpBackground = bg
                updateDpChips()
                adjustView.setBackgroundChoice(dpBackground, dpBgColor)
            }
            dpBgChips.add(chip)
            chipsRow.addView(chip)
        }
        bottomPanel.addView(chipsRow)

        // Colour swatches — only when Color is picked.
        colorRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, (12 * density).toInt(), 0, 0)
            visibility = View.GONE
        }
        val colors = listOf(
            0xFFFFFFFF.toInt() to "White",
            0xFF111827.toInt() to "Black",
            0xFF00BFA5.toInt() to "Teal",
            0xFFE1306C.toInt() to "Pink",
            0xFF1877F2.toInt() to "Blue",
            0xFFF77737.toInt() to "Orange"
        )
        for ((color, name) in colors) {
            val swatch = View(this).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(color)
                    setStroke(
                        (2 * density).toInt(),
                        if (color == dpBgColor) getColor(R.color.femilaa_teal)
                        else AppTheme.border(0xFFD0D5DD.toInt())
                    )
                }
                contentDescription = name
                layoutParams = LinearLayout.LayoutParams(
                    (40 * density).toInt(), (40 * density).toInt()
                ).apply {
                    marginStart = (6 * density).toInt()
                    marginEnd = (6 * density).toInt()
                }
                tag = color
            }
            swatch.setOnClickListener {
                dpBgColor = color
                updateDpChips()
                adjustView.setBackgroundChoice(dpBackground, dpBgColor)
            }
            colorRow.addView(swatch)
        }
        bottomPanel.addView(colorRow)

        val hint = TextView(this).apply {
            // 2026-12-06 (audit H-9): the Square frame is LIVE
            // now — Save crops to it, so the hint promises the
            // frame, not a whole-photo fit.
            text = if (circle) "Drag the circle to move • Drag the edge to resize"
            else "Drag the square to move • Drag a corner to resize"
            textSize = 13f
            setTextColor(getColor(R.color.femilaa_text_secondary))
            gravity = Gravity.CENTER
            setPadding(0, (12 * density).toInt(), 0, 0)
        }
        bottomPanel.addView(hint)

        tvStatus = TextView(this).apply {
            text = ""
            textSize = 14f
            setTextColor(getColor(R.color.femilaa_text))
            gravity = Gravity.CENTER
            setPadding(0, (8 * density).toInt(), 0, 0)
            visibility = View.GONE
        }
        bottomPanel.addView(tvStatus)

        // Bottom bar: Back / Save.
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(
                (16 * density).toInt(), (8 * density).toInt(),
                (16 * density).toInt(), (16 * density).toInt()
            )
        }
        val backBtn = MaterialButton(this).apply {
            text = "Back"
            setTextColor(getColor(R.color.femilaa_teal))
            backgroundTintList =
                android.content.res.ColorStateList.valueOf(getColor(R.color.femilaa_surface))
            strokeColor = android.content.res.ColorStateList.valueOf(getColor(R.color.femilaa_teal))
            strokeWidth = (2 * density).toInt()
            cornerRadius = (12 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(
                0, (56 * density).toInt(), 1f
            ).apply { marginEnd = (6 * density).toInt() }
        }
        backBtn.setOnClickListener { finish() }
        val saveBtn = MaterialButton(this).apply {
            text = "Save"
            setTextColor(getColor(android.R.color.white))
            backgroundTintList =
                android.content.res.ColorStateList.valueOf(getColor(R.color.femilaa_teal))
            cornerRadius = (12 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(
                0, (56 * density).toInt(), 1f
            ).apply { marginStart = (6 * density).toInt() }
        }
        saveBtn.setOnClickListener { save() }
        bottomBar.addView(backBtn)
        bottomBar.addView(saveBtn)
        bottomPanel.addView(bottomBar)
        root.addView(bottomPanel)

        // Refine the crop view's bottom margin once the panel is
        // measured (its height is constant — the colour row is
        // INVISIBLE, never GONE — so this is a safety net).
        bottomPanel.post {
            val lp = adjustView.layoutParams as FrameLayout.LayoutParams
            if (lp.bottomMargin != bottomPanel.height) {
                lp.bottomMargin = bottomPanel.height
                adjustView.layoutParams = lp
            }
        }

        setContentView(root)
        // Full-screen (Book pattern): no inset padding on the root
        // — the top bar and bottom panel place themselves
        // explicitly below the status bar / above the nav bar.
        // (v0.1.133: setup must run AFTER setContentView.)
        StatusBar.setup(this, true, applyInsets = false)
        updateDpChips()

        val uriString = intent.getStringExtra(EXTRA_IMAGE_URI)
        if (uriString == null) {
            Toast.makeText(this, "No image", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        Thread {
            try {
                // 2026-12-06 (audit I-H7): copyUriToCache now
                // returns null when the source cannot be read —
                // never adopt a stale "input_image" from a previous
                // pick. (I-H10) TIFF cannot be decoded here at all
                // and HEIC needs the FFmpeg decode below.
                var file = FileUtils.copyUriToCache(this, Uri.parse(uriString), "input_image")
                if (file == null || !file.exists() || file.length() == 0L) {
                    runOnUiThread {
                        Toast.makeText(this, "Could not read this image", Toast.LENGTH_SHORT).show()
                        finish()
                    }
                    return@Thread
                }
                if (ImageCompressor.formatOf(file) == ImageCompressor.Format.TIFF) {
                    runOnUiThread {
                        Toast.makeText(this, "This format can't be opened here", Toast.LENGTH_SHORT).show()
                        finish()
                    }
                    return@Thread
                }
                if (ImageCompressor.formatOf(file) == ImageCompressor.Format.HEIC) {
                    val png = File(cacheDir, "femilaa_heic_${System.currentTimeMillis()}.png")
                    if (ImageCompressor.decodeHeicToPng(file, png)) {
                        try { file.delete() } catch (_: Throwable) { }
                        file = png
                    } else {
                        runOnUiThread {
                            Toast.makeText(this, "This format can't be opened here", Toast.LENGTH_SHORT).show()
                            finish()
                        }
                        return@Thread
                    }
                }
                val bmp = decodeDownsampled(file)
                // Best effort: keep the source URI readable if the
                // activity is recreated (e.g. process death).
                try {
                    contentResolver.takePersistableUriPermission(
                        Uri.parse(uriString),
                        android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Throwable) { }
                runOnUiThread {
                    if (bmp == null) {
                        Toast.makeText(this, "Couldn't open the image", Toast.LENGTH_SHORT).show()
                        finish()
                        return@runOnUiThread
                    }
                    inputFile = file
                    // v0.1.270 (C5): register the adopted input
                    // in-use so cleanExpired cannot delete it
                    // mid-session; dropped again in onDestroy.
                    try { CacheManager.markInUse(file) } catch (_: Throwable) { }
                    bitmap = bmp
                    adjustView.setImage(bmp, circle, dpBackground, dpBgColor)
                    // 2026-12-06 (audit I-M4): restore the frame
                    // and outer-area choice lost on process death.
                    restoreAdjustState()
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    Toast.makeText(this, "Couldn't open the image", Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        }.start()
    }

    /** 2026-12-06 (audit I-M4): restore the frame and the
     *  outer-area choice saved in onSaveInstanceState. A no-op
     *  on a fresh launch. (The shape itself comes from the
     *  intent extra, which survives recreation.) */
    private fun restoreAdjustState() {
        val saved = pendingRestore ?: return
        pendingRestore = null
        val bg = saved.getString("dp_bg")
        if (bg != null) {
            try { dpBackground = ImageCompressor.DpBackground.valueOf(bg) } catch (_: Throwable) { }
            dpBgColor = saved.getInt("dp_color", dpBgColor)
            updateDpChips()
            adjustView.setBackgroundChoice(dpBackground, dpBgColor)
        }
        val frame = saved.getFloatArray("frame")
        if (frame != null) adjustView.setFrameFractions(frame)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // 2026-12-06 (audit I-M4): the frame and the outer-area
        // choice are small state — save them so process death
        // does not lose the user's framing.
        outState.putFloatArray("frame", adjustView.getFrameFractions())
        outState.putString("dp_bg", dpBackground.name)
        outState.putInt("dp_color", dpBgColor)
    }

    /** Paint the Outer-area chips + colour swatches for the current
     *  selection. The colour row only shows when Color is picked. */
    private fun updateDpChips() {
        val density = resources.displayMetrics.density
        // 2026-12-06 (audit I-H5): Transparent is a real choice
        // for Square too now — all three chips always exist.
        val defs = mutableListOf(
            ImageCompressor.DpBackground.BLUR,
            ImageCompressor.DpBackground.COLOR,
            ImageCompressor.DpBackground.TRANSPARENT
        )
        for ((i, chip) in dpBgChips.withIndex()) {
            val selected = defs[i] == dpBackground
            chip.background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * density
                if (selected) setColor(getColor(R.color.femilaa_teal))
                else {
                    setColor(getColor(R.color.femilaa_surface))
                    setStroke((1 * density).toInt(), getColor(R.color.femilaa_teal))
                }
            }
            chip.setTextColor(
                if (selected) getColor(android.R.color.white)
                else getColor(R.color.femilaa_teal)
            )
        }
        // v0.1.135 (Batch 19): INVISIBLE, never GONE — the
        // colour row reserves its space even when Color is not
        // picked, so the bottom panel's height (and the crop
        // view's bottom margin) never changes when the row
        // appears or disappears.
        colorRow.visibility =
            if (dpBackground == ImageCompressor.DpBackground.COLOR) View.VISIBLE else View.INVISIBLE
        for (i in 0 until colorRow.childCount) {
            val swatch = colorRow.getChildAt(i)
            val color = swatch.tag as? Int ?: continue
            swatch.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(color)
                setStroke(
                    (2 * density).toInt(),
                    if (color == dpBgColor) getColor(R.color.femilaa_teal)
                    else AppTheme.border(0xFFD0D5DD.toInt())
                )
            }
        }
    }

    private fun decodeDownsampled(file: File): Bitmap? {
        // 2026-12-06 (audit I-H11): the shared EXIF-aware decode
        // (≤1600px) — the hand-rolled version here only rotated
        // 90/180/270 and ignored the mirrored orientations 2, 4,
        // 5, 7, so mirrored photos showed flipped.
        return FileUtils.decodeBitmapWithExif(file.absolutePath, 1600)
    }

    /** EXIF-corrected full-res dims of [input] (the dimensions
     *  the user sees), or null when they cannot be read.
     *  exifCorrectedDims swaps on 90°/270° AND on the transposes
     *  (5, 7) — the old rotation-degrees check missed the mirrors. */
    private fun fullResDims(input: File): Pair<Int, Int>? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(input.absolutePath, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) null
            else FileUtils.exifCorrectedDims(
                input.absolutePath, bounds.outWidth, bounds.outHeight
            )
        } catch (_: Throwable) {
            null
        }
    }

    /** Scale a rect from the downsampled preview bitmap's pixels to
     * full-res pixels (v0.1.260, audit H8). The preview bitmap is
     * EXIF-rotated, so the full-res dimensions are EXIF-corrected
     * too (swapped on 90°/270°). Returns the rect unchanged if the
     * sizes can't be read. */
    private fun scaleRectToFullRes(
        rect: android.graphics.Rect, input: File
    ): android.graphics.Rect {
        val down = bitmap ?: return rect
        if (down.width <= 0 || down.height <= 0) return rect
        return try {
            val (fullW, fullH) = fullResDims(input) ?: return rect
            val scaleX = fullW.toFloat() / down.width
            val scaleY = fullH.toFloat() / down.height
            android.graphics.Rect(
                (rect.left * scaleX).toInt(),
                (rect.top * scaleY).toInt(),
                (rect.right * scaleX).toInt(),
                (rect.bottom * scaleY).toInt()
            )
        } catch (_: Throwable) {
            rect
        }
    }

    /** Save tap (v0.1.135, Batch 19): render the picked frame
     *  full-res, then show a PREVIEW of the cropped result — the
     *  user sees the actual DP before it is saved. Saving happens
     *  from the preview ([saveRendered]). */
    /** C-4 (2026-12-06): the DP render runs on a raw Thread with
     *  no cancellation — a preview dialog posted after the user
     *  left used to crash with WindowManager$BadTokenException.
     *  Same isAlive() pattern as WhatsAppOptimizeActivity. */
    private fun isAlive(): Boolean = !isDestroyed && !isFinishing

    private fun save() {
        if (saving) return
        val input = inputFile ?: return
        saving = true
        tvStatus.text = "Rendering preview…"
        tvStatus.visibility = View.VISIBLE
        Thread {
            try {
                // 2026-12-06 (audit I-H5): the extension follows
                // the outer area for BOTH shapes — PNG when
                // Transparent (JPEG cannot hold transparency), JPG
                // otherwise. The old code only did this for
                // Circle; Square + Transparent saved as .jpg.
                val ext =
                    if (dpBackground == ImageCompressor.DpBackground.TRANSPARENT) "png" else "jpg"
                val outFile = File(cacheDir, "femilaa_dp_${System.currentTimeMillis()}.$ext")
                // Crop tool (v0.1.133, Batch 17): the frame the
                // user picked, in bitmap pixels — Circle masks it
                // with the outer area.
                // 2026-12-06 (audit H-9): Square now CROPS to the
                // dragged frame too (decision (b) — frame made
                // live, not hidden): crop the frame to a temp,
                // then fit that crop with dpSquare and the chosen
                // outer area. The frame is square in bitmap pixels
                // (DpAdjustView enforces 1:1), so the fit is exact
                // and the bands are zero-width; the outer-area
                // choice still governs the fit call (PNG when
                // Transparent, blur/colour otherwise). The crop
                // temp is deleted right after the fit, in the
                // same call — no other thread touches it. When the
                // frame already covers the whole photo, skip the
                // crop and call dpSquare on the input directly —
                // byte-identical to today's path for users who
                // never drag on a square photo. Circle is
                // untouched (same dpCircleRect path as before).
                // v0.1.260 (audit H8): the rect is in the DOWNSAMPLED
                // bitmap's pixels (≤1600px), but dpCircleRect
                // decodes the FULL-RES file — passing the rect raw
                // saved the wrong region (a centred frame on a
                // 4000×3000 photo saved a top-left quarter-sized
                // region). Scale it to full-res pixels first.
                val rect = scaleRectToFullRes(adjustView.getCropRectPx(), input)
                // v0.1.364 (M5): honest large-photo outcome —
                // a huge DP render is bounded/reduced and the
                // user is told, never silently shrunk.
                val outcome = if (circle) {
                    ImageCompressor.dpCircleRectOutcome(
                        input, outFile, rect.left, rect.top, rect.width(),
                        dpBackground, dpBgColor
                    )
                } else {
                    val (fullW, fullH) = fullResDims(input) ?: (0 to 0)
                    val coversWhole = fullW > 0 && fullH > 0 &&
                        rect.left <= 0 && rect.top <= 0 &&
                        rect.right >= fullW && rect.bottom >= fullH
                    if (coversWhole) {
                        ImageCompressor.dpSquareOutcome(
                            input, outFile, dpBackground, dpBgColor
                        )
                    } else {
                        val cropTmp = File(
                            cacheDir,
                            "femilaa_dp_crop_${System.currentTimeMillis()}.jpg"
                        )
                        try {
                            val cropOutcome = ImageCompressor.cropOutcome(
                                input, cropTmp,
                                rect.left, rect.top, rect.right, rect.bottom
                            )
                            if (cropOutcome ==
                                ImageCompressor.LargeOutcome.FULL ||
                                cropOutcome ==
                                ImageCompressor.LargeOutcome.REDUCED
                            ) {
                                val squareOutcome = ImageCompressor
                                    .dpSquareOutcome(
                                        cropTmp, outFile,
                                        dpBackground, dpBgColor
                                    )
                                // Reduced at either step is a
                                // reduced result overall.
                                if (cropOutcome ==
                                    ImageCompressor.LargeOutcome.REDUCED &&
                                    squareOutcome ==
                                    ImageCompressor.LargeOutcome.FULL
                                ) {
                                    ImageCompressor.LargeOutcome.REDUCED
                                } else {
                                    squareOutcome
                                }
                            } else {
                                cropOutcome
                            }
                        } finally {
                            try { cropTmp.delete() } catch (_: Throwable) { }
                        }
                    }
                }
                val ok = outcome == ImageCompressor.LargeOutcome.FULL ||
                    outcome == ImageCompressor.LargeOutcome.REDUCED
                runOnUiThread {
                    saving = false
                    tvStatus.text = ""
                    tvStatus.visibility = View.GONE
                    if (ok && outFile.exists()) {
                        if (outcome ==
                            ImageCompressor.LargeOutcome.REDUCED
                        ) {
                            tvStatus.text =
                                "Reduced size — photo was too large for full size"
                            tvStatus.visibility = View.VISIBLE
                        }
                        previewFile = outFile
                        // 2026-12-06 (audit L-7): the rendered
                        // preview is a live result file — mark it
                        // in-use so a cache clear cannot delete it
                        // while the preview dialog is up; unmarked
                        // when it is saved or dropped.
                        try { CacheManager.markInUse(outFile) } catch (_: Throwable) { }
                        showCropPreview(outFile)
                    } else {
                        tvStatus.text =
                            if (outcome ==
                                ImageCompressor.LargeOutcome.FAILED_TOO_LARGE
                            ) "This photo is too large to save — try a smaller photo"
                            else "Failed — try another image"
                        tvStatus.visibility = View.VISIBLE
                    }
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    saving = false
                    tvStatus.text = "Failed — try another image"
                    tvStatus.visibility = View.VISIBLE
                }
            }
        }.start()
    }

    /** The after-crop preview (v0.1.135, Batch 19): the REAL
     *  rendered output, full screen and pinch-zoomable
     *  ([ZoomableImageView], 1x–4x, double-tap to reset) — Back
     *  returns to the crop tool (frame unchanged, preview file
     *  deleted), Save writes it to Pictures and shows the
     *  professional Saved popup. */
    private fun showCropPreview(outFile: File) {
        // C-4 (2026-12-06): called from a worker thread's
        // runOnUiThread — the user may have left by then.
        if (!isAlive()) return
        val density = resources.displayMetrics.density
        val dialog = com.hakunaa.app.core.AppTheme.dialog(this)
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
        dialog.setCancelable(true)
        dialog.setOnDismissListener {
            previewDialog = null
            // The rendered preview was not saved — drop it; a
            // fresh one is rendered if the user taps Save again.
            previewFile?.let { f ->
                if (f == outFile) {
                    try { CacheManager.unmarkInUse(f) } catch (_: Throwable) { }
                    try { f.delete() } catch (_: Throwable) {}
                    previewFile = null
                }
            }
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(getColor(R.color.femilaa_background))
        }
        // Top bar: X + "Preview".
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                (8 * density).toInt(), (8 * density).toInt(),
                (16 * density).toInt(), (8 * density).toInt()
            )
        }
        val close = ImageView(this).apply {
            setImageResource(R.drawable.ic_close)
            setColorFilter(getColor(R.color.femilaa_text))
            setPadding(
                (8 * density).toInt(), (8 * density).toInt(),
                (8 * density).toInt(), (8 * density).toInt()
            )
            layoutParams = LinearLayout.LayoutParams(
                (40 * density).toInt(), (40 * density).toInt()
            )
        }
        close.setOnClickListener { if (!saving) dialog.dismiss() }
        val title = TextView(this).apply {
            text = "Preview"
            textSize = 20f
            setTypeface(null, Typeface.BOLD)
            setTextColor(getColor(R.color.femilaa_text))
            setPadding((12 * density).toInt(), 0, 0, 0)
        }
        topBar.addView(close)
        topBar.addView(title)
        root.addView(topBar)
        // The rendered DP, pinch-zoomable.
        val previewView = ZoomableImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0, 1f
            )
            setBackgroundColor(getColor(R.color.femilaa_background))
        }
        previewView.setImageFile(outFile)
        root.addView(previewView)
        // Bottom bar: Back / Save.
        val bottomBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(
                (16 * density).toInt(), (8 * density).toInt(),
                (16 * density).toInt(), (16 * density).toInt()
            )
        }
        val backBtn = MaterialButton(this).apply {
            text = "Back"
            setTextColor(getColor(R.color.femilaa_teal))
            backgroundTintList =
                android.content.res.ColorStateList.valueOf(getColor(R.color.femilaa_surface))
            strokeColor = android.content.res.ColorStateList.valueOf(getColor(R.color.femilaa_teal))
            strokeWidth = (2 * density).toInt()
            cornerRadius = (12 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(
                0, (56 * density).toInt(), 1f
            ).apply { marginEnd = (6 * density).toInt() }
        }
        backBtn.setOnClickListener { if (!saving) dialog.dismiss() }
        val saveBtn = MaterialButton(this).apply {
            text = "Save"
            setTextColor(getColor(android.R.color.white))
            backgroundTintList =
                android.content.res.ColorStateList.valueOf(getColor(R.color.femilaa_teal))
            cornerRadius = (12 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(
                0, (56 * density).toInt(), 1f
            ).apply { marginStart = (6 * density).toInt() }
        }
        saveBtn.setOnClickListener { saveRendered(outFile, dialog) }
        bottomBar.addView(backBtn)
        bottomBar.addView(saveBtn)
        root.addView(bottomBar)
        dialog.setContentView(root)
        dialog.window?.setLayout(
            android.view.ViewGroup.LayoutParams.MATCH_PARENT,
            android.view.ViewGroup.LayoutParams.MATCH_PARENT
        )
        dialog.show()
        previewDialog = dialog
    }

    /** Save the previewed output to Pictures (from the preview
     *  dialog) and show the professional Saved popup. */
    private fun saveRendered(outFile: File, dialog: Dialog) {
        if (saving) return
        val input = inputFile ?: return
        saving = true
        Thread {
            try {
                val fmt = ImageCompressor.formatOf(outFile)
                val saved = MediaStoreSaver.save(
                    this, outFile, MediaStoreSaver.Kind.IMAGE, outFile.name, fmt.mime
                )
                runOnUiThread {
                    saving = false
                    if (saved != null) {
                        // The preview did its job — close it first
                        // (previewFile = null so the dismiss
                        // listener does not delete the saved file),
                        // then the professional Saved popup. The
                        // cache copy is now the user's saved file's
                        // twin — unmark it so a later cache clear
                        // can take it (L-7).
                        try { CacheManager.unmarkInUse(outFile) } catch (_: Throwable) { }
                        previewFile = null
                        dialog.dismiss()
                        SavedDialog.show(
                            this, outFile, saved, fmt, input,
                            onDismiss = { finish() }
                        )
                    } else {
                        Toast.makeText(
                            this,
                            "Couldn't save to Pictures — please try again",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    saving = false
                    Toast.makeText(
                        this,
                        "Couldn't save — please try again",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }.start()
    }

    override fun onDestroy() {
        super.onDestroy()
        previewDialog?.dismiss()
        previewDialog = null
        previewFile?.let { f ->
            try { CacheManager.unmarkInUse(f) } catch (_: Throwable) { }
            try { f.delete() } catch (_: Throwable) {}
            previewFile = null
        }
        // v0.1.270 (C5): drop the in-use registration on a real
        // finish — but NOT on a configuration change, where the
        // new instance is created first and has already re-marked
        // the file (same pattern as WhatsAppOptimizeActivity).
        if (!isChangingConfigurations) {
            inputFile?.let { try { CacheManager.unmarkInUse(it) } catch (_: Throwable) { } }
        }
        bitmap?.recycle()
        bitmap = null
    }
}
