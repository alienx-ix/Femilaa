package com.hakunaa.app.image

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.femilaa.app.R
import com.hakunaa.app.core.AppTheme
import com.hakunaa.app.core.CacheManager
import com.hakunaa.app.core.FileUtils
import com.hakunaa.app.core.MediaStoreSaver
import com.hakunaa.app.core.StatusBar
import java.io.File
import java.io.FileOutputStream

/**
 * Crop — professional rectangular crop (Google Photos style).
 *
 * Uses [ProCropView]: a rectangle-only frame (never a tilted quad),
 * corner handles to resize, drag-inside to pan, a rotation slider
 * (-45..+45°) and aspect-ratio chips. Launched 3 ways:
 *  - plain Crop tool: no aspect extras -> Freestyle
 *  - Fit to social media: EXTRA_ASPECT_W/H set -> that aspect, pre-selected
 *  - DP Edit: EXTRA_CIRCLE true -> circle frame, square, aspect row hidden
 *
 * Save: the rotated bitmap is written to a cache file (only when the
 * rotation is non-zero; otherwise the original input file is used),
 * then cropped with ImageCompressor.crop / dpCircleRect using the
 * crop rect in rotated-bitmap pixels, and saved via MediaStoreSaver.
 */
class ImageCropActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_IMAGE_URI = "image_uri"
        /** Locked aspect ratio for the frame (0 = free crop). */
        const val EXTRA_ASPECT_W = "aspect_w"
        const val EXTRA_ASPECT_H = "aspect_h"
        /** Circle frame (DP Circle) — the frame is a circle. */
        const val EXTRA_CIRCLE = "circle"
        /** DP Crop outer area: "BLUR" (default), "COLOR" or
         *  "TRANSPARENT" (see ImageCompressor.DpBackground). */
        const val EXTRA_DP_BG = "dp_bg"
        /** DP Crop outer-area colour (ARGB int) when COLOR is picked. */
        const val EXTRA_DP_COLOR = "dp_color"
    }

    private var bitmap: Bitmap? = null
    private var inputFile: File? = null
    /** EXIF-corrected FULL-RES dims of the input (2026-12-06,
     *  audit I-M8): the interactive bitmap is capped at 2048px,
     *  so the frame/rect math needs the real dims to scale back
     *  up for saving. 0 = unknown (no scaling applied). */
    private var fullW = 0
    private var fullH = 0
    private var circleMode = false
    private var saving = false
    /** DP Crop outer area (from the DP screen; Blur by default). */
    private var dpBackground = ImageCompressor.DpBackground.BLUR
    private var dpBgColor = 0xFFFFFFFF.toInt()

    private lateinit var cropView: ProCropView
    private lateinit var tvDimensions: TextView
    private lateinit var tvAngle: TextView
    private lateinit var sbRotation: SeekBar
    private lateinit var tvStatus: TextView

    /** Currently selected aspect chip: null = Freestyle, "original", or "w:h". */
    private var selectedAspect: String? = null
    private val aspectChips = mutableListOf<TextView>()
    private val aspectChipKeys = mutableListOf<String?>()
    /** Saved state waiting to be applied once the bitmap loads
     *  (2026-12-06, audit I-M4 — the load is async). */
    private var pendingRestore: Bundle? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        pendingRestore = savedInstanceState
        setContentView(R.layout.activity_image_crop)

        // Status bar (v0.1.97): keep it visible, no overlap.
        StatusBar.setup(this, false)
        findViewById<ImageButton>(R.id.btnBack).setOnClickListener { finish() }

        cropView = findViewById(R.id.cropView)
        tvDimensions = findViewById(R.id.tvDimensions)
        tvAngle = findViewById(R.id.tvAngle)
        sbRotation = findViewById(R.id.sbRotation)
        tvStatus = findViewById(R.id.tvStatus)

        cropView.onFrameChanged = { w, h ->
            // 2026-12-06 (audit I-M8): the label shows the REAL
            // crop size (full-res), not the capped display size.
            val (fw, fh) = scaleCropDims(w, h)
            tvDimensions.text = "$fw × $fh"
        }

        sbRotation.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val degrees = (progress - 45).toFloat()
                tvAngle.text = "${degrees.toInt()}°"
                // Angle stands out (teal) whenever a rotation is applied.
                tvAngle.setTextColor(
                    AppTheme.text(
                        if (degrees == 0f) Color.parseColor("#FFFFFF")
                        else Color.parseColor("#00BFA5")
                    )
                )
                cropView.setCropRotation(degrees)
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        })
        findViewById<TextView>(R.id.btnRotateReset).setOnClickListener { resetRotation() }
        findViewById<TextView>(R.id.btnRestore).setOnClickListener { restore() }
        findViewById<ImageButton>(R.id.btnSave).setOnClickListener { save() }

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
                // and HEIC needs the FFmpeg decode below — say so
                // instead of running the crop on a blank image.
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
                // 2026-12-06 (audit I-M8): the INTERACTIVE decode
                // is capped at 2048px — a 50 MP photo held full-res
                // for the whole session was ~200 MB and OOMed low-
                // RAM phones. EXIF-aware as before (a portrait
                // photo shows upright in the frame). The cap affects
                // ONLY the interactive / display bitmap: the saved
                // crop re-reads the source file (crop() /
                // dpCircleRect decode full-res), and the frame rect
                // is scaled back to full-res pixels in save()
                // (scaleRectToFullRes). 2048px keeps the frame
                // precise (≤1px error at full-res scale, absorbed
                // by crop()'s clamp) and the session to ~16 MB
                // of bitmap.
                val bmp = FileUtils.decodeBitmapWithExif(file.absolutePath, 2048)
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
                    // 2026-12-06 (audit I-M8): the full-res dims
                    // the rect scaling needs — read before the view
                    // is set up, so the first frame label is already
                    // scaled (onFrameChanged fires in setBitmap).
                    val fullBounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.absolutePath, fullBounds)
                    if (fullBounds.outWidth > 0 && fullBounds.outHeight > 0) {
                        val (cw, ch) = FileUtils.exifCorrectedDims(
                            file.absolutePath, fullBounds.outWidth, fullBounds.outHeight
                        )
                        fullW = cw
                        fullH = ch
                    }
                    val aspectW = intent.getIntExtra(EXTRA_ASPECT_W, 0)
                    val aspectH = intent.getIntExtra(EXTRA_ASPECT_H, 0)
                    circleMode = intent.getBooleanExtra(EXTRA_CIRCLE, false)
                    dpBackground = try {
                        ImageCompressor.DpBackground.valueOf(
                            intent.getStringExtra(EXTRA_DP_BG) ?: "BLUR"
                        )
                    } catch (_: Throwable) {
                        ImageCompressor.DpBackground.BLUR
                    }
                    dpBgColor = intent.getIntExtra(EXTRA_DP_COLOR, 0xFFFFFFFF.toInt())
                    cropView.setBitmap(bmp)
                    if (circleMode) {
                        cropView.setCircleMode(true)
                        findViewById<TextView>(R.id.tvCropTitle).text = "DP Crop — Circle"
                        tvStatus.text = "Drag the circle to frame your DP"
                        findViewById<View>(R.id.aspectScroll).visibility = View.GONE
                    } else if (aspectW > 0 && aspectH > 0) {
                        cropView.setAspectRatio(aspectW, aspectH)
                        findViewById<TextView>(R.id.tvCropTitle).text = "Fit to social media"
                        tvStatus.text = "Drag the frame to choose the portion to keep"
                        selectedAspect = "$aspectW:$aspectH"
                        buildAspectChips(extraKey = selectedAspect)
                    } else {
                        selectedAspect = null
                        buildAspectChips()
                    }
                    updateChipSelection()
                    // 2026-12-06 (audit I-M4): restore the frame /
                    // rotation / aspect tweaks lost on process death
                    // (saved in onSaveInstanceState below).
                    restoreCropState()
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    Toast.makeText(this, "Couldn't open the image", Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        }.start()
    }

    /** 2026-12-06 (audit I-M4): small-state restore — the frame
     *  fractions, rotation slider and aspect choice. Called once
     *  the bitmap is on screen; a no-op on a fresh launch. The
     *  aspect extras from the intent (circle / fit-to-social)
     *  already set the frame above; a saved frame wins over them
     *  because the user may have moved it. */
    private fun restoreCropState() {
        val saved = pendingRestore ?: return
        pendingRestore = null
        val aspect = saved.getString("aspect")
        if (aspect != null) {
            selectedAspect = aspect
            when (aspect) {
                "original" -> cropView.setAspectOriginal()
                else -> {
                    val parts = aspect.split(":")
                    val w = parts.getOrNull(0)?.toIntOrNull()
                    val h = parts.getOrNull(1)?.toIntOrNull()
                    if (w != null && h != null) cropView.setAspectRatio(w, h)
                }
            }
            updateChipSelection()
        }
        sbRotation.progress = saved.getInt("rotation_progress", 45)
        val frame = saved.getFloatArray("frame")
        if (frame != null) cropView.setFrameFractions(frame)
    }

    /** Scale from the capped interactive bitmap's rotated pixels
     *  to full-res rotated pixels (2026-12-06, audit I-M8).
     *  The view's rect/dims are computed from the capped bitmap
     *  (≤2048px); the save decodes the full-res source, so the
     *  rect must be scaled by the rotated-bounding-box ratio
     *  (|w·cos|+|h·sin| — the same formula getCropRectPx uses).
     *  Null when the full dims are unknown — callers then use the
     *  rect/dims as-is (the pre-cap behaviour). */
    private fun fullResScale(): Pair<Float, Float>? {
        val bmp = bitmap ?: return null
        if (fullW <= 0 || fullH <= 0 || bmp.width <= 0 || bmp.height <= 0) return null
        return try {
            val rotation = cropView.getCropRotation()
            val rad = Math.toRadians(rotation.toDouble())
            val cos = kotlin.math.abs(kotlin.math.cos(rad)).toFloat()
            val sin = kotlin.math.abs(kotlin.math.sin(rad)).toFloat()
            val cappedRotW = (bmp.width * cos + bmp.height * sin).coerceAtLeast(1f)
            val cappedRotH = (bmp.width * sin + bmp.height * cos).coerceAtLeast(1f)
            val fullRotW = (fullW * cos + fullH * sin).coerceAtLeast(1f)
            val fullRotH = (fullW * sin + fullH * cos).coerceAtLeast(1f)
            (fullRotW / cappedRotW) to (fullRotH / cappedRotH)
        } catch (_: Throwable) {
            null
        }
    }

    /** A crop rect in interactive pixels → full-res pixels. */
    private fun scaleRectToFullRes(rect: android.graphics.Rect): android.graphics.Rect {
        val (sx, sy) = fullResScale() ?: return rect
        return try {
            android.graphics.Rect(
                (rect.left * sx).toInt(),
                (rect.top * sy).toInt(),
                (rect.right * sx).toInt(),
                (rect.bottom * sy).toInt()
            )
        } catch (_: Throwable) {
            rect
        }
    }

    /** Crop dims in interactive pixels → full-res pixels (for the
     *  dimensions label). */
    private fun scaleCropDims(w: Int, h: Int): Pair<Int, Int> {
        val (sx, sy) = fullResScale() ?: return w to h
        return ((w * sx).toInt().coerceAtLeast(1) to
            (h * sy).toInt().coerceAtLeast(1))
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // 2026-12-06 (audit I-M4): the frame, rotation and aspect
        // are small state — save them so process death does not
        // lose the user's crop tweaks. The input itself is
        // re-derived from the intent extra on recreate.
        outState.putFloatArray("frame", cropView.getFrameFractions())
        outState.putInt("rotation_progress", sbRotation.progress)
        selectedAspect?.let { outState.putString("aspect", it) }
    }

    // ------------------------------------------------------------------ aspects

    private fun buildAspectChips(extraKey: String? = null) {
        val row = findViewById<LinearLayout>(R.id.aspectRow)
        row.removeAllViews()
        aspectChips.clear()
        aspectChipKeys.clear()
        // label -> (w, h); null = Freestyle, "original" handled separately.
        // Fit-to-social can pass an aspect outside the standard row
        // (9:16, 4:5, 3:2) — include it as a chip so it can be pre-selected.
        val chips = mutableListOf<Pair<String, String?>>(
            "Freestyle" to null,
            "Original" to "original",
            "1:1" to "1:1",
            "4:3" to "4:3",
            "3:4" to "3:4",
            "16:9" to "16:9"
        )
        if (extraKey != null && chips.none { it.second == extraKey }) {
            chips.add(2, extraKey to extraKey)
        }
        for ((label, key) in chips) {
            val chip = TextView(this).apply {
                text = label
                textSize = 14f
                // Pill padding (dp) + an 8dp gap to the next chip.
                val d = resources.displayMetrics.density
                setPadding((18 * d).toInt(), (9 * d).toInt(), (18 * d).toInt(), (9 * d).toInt())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (8 * d).toInt() }
                setOnClickListener { selectAspect(key) }
            }
            styleChip(chip, selected = false)
            row.addView(chip)
            aspectChips.add(chip)
            aspectChipKeys.add(key)
        }
    }

    /**
     * Professional pill button for an aspect chip.
     * Selected: teal fill + white bold text. Unselected: dark surface
     * with a clear grey border + light text. Same size/shape either way,
     * so selecting never shifts the row.
     */
    private fun styleChip(chip: TextView, selected: Boolean) {
        val d = resources.displayMetrics.density
        chip.background = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 20f * d
            if (selected) {
                setColor(AppTheme.bg(Color.parseColor("#00BFA5")))
            } else {
                setColor(AppTheme.bg(Color.parseColor("#1E1E1E")))
                setStroke((1 * d).toInt(), AppTheme.border(Color.parseColor("#4D4D4D")))
            }
        }
        chip.setTextColor(
            AppTheme.text(
                if (selected) Color.parseColor("#FFFFFF")
                else Color.parseColor("#E0E0E0")
            )
        )
        chip.setTypeface(null, if (selected) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun selectAspect(key: String?) {
        selectedAspect = key
        when (key) {
            null -> cropView.setAspectRatio(null as Float?)
            "original" -> cropView.setAspectOriginal()
            else -> {
                val parts = key.split(":")
                cropView.setAspectRatio(parts[0].toInt(), parts[1].toInt())
            }
        }
        updateChipSelection()
    }

    private fun updateChipSelection() {
        for (i in aspectChips.indices) {
            styleChip(aspectChips[i], aspectChipKeys[i] == selectedAspect)
        }
    }

    // ------------------------------------------------------------------ rotation / restore

    private fun resetRotation() {
        sbRotation.progress = 45 // listener applies 0° to the view
    }

    private fun restore() {
        resetRotation()
        cropView.restore()
        tvStatus.text = if (circleMode) "Drag the circle to frame your DP"
        else "Drag the corners to frame the part to keep"
    }

    // ------------------------------------------------------------------ save

    /** C-4 (2026-12-06): the crop runs on a raw Thread with no
     *  cancellation — a preview dialog posted after the user
     *  left used to crash with WindowManager$BadTokenException.
     *  Same isAlive() pattern as WhatsAppOptimizeActivity. */
    private fun isAlive(): Boolean = !isDestroyed && !isFinishing

    private fun save() {
        if (saving) return
        // 2026-12-06 (audit I-M8): the view's rect is in the
        // CAPPED interactive bitmap's pixels — scale it to
        // full-res pixels before the save decodes the source.
        val rect = scaleRectToFullRes(cropView.getCropRectPx())
        if (rect.width() <= 0 || rect.height() <= 0 || inputFile == null) return
        saving = true
        tvStatus.text = "Cropping…"
        Thread {
            try {
                // Source for the crop: the rotated bitmap, written to a
                // cache file only when a rotation was applied; otherwise
                // the original input file (no extra re-encode).
                val rotation = cropView.getCropRotation()
                // v0.1.364 (M5): bounded rotation decode for a
                // huge photo; the rect is scaled into the
                // reduced temp and the reduction is reported.
                var rotateReduced = false
                var effectiveRect = rect
                val sourceFile: File = if (rotation == 0f) {
                    inputFile!!
                } else {
                    // 2026-12-06 (audit I-H9): the full-res rotate
                    // happens HERE, on the worker thread — the
                    // slider only ever rotated the downsampled live
                    // view. 2026-12-06 (LOW): the temp is PNG, not
                    // JPEG 95 — a lossless intermediate, so the
                    // crop's JPEG 92 is the ONLY lossy pass (the
                    // old JPEG-95-then-JPEG-92 double encode is
                    // gone). No EXIF survives the PNG temp, and
                    // crop() decodes EXIF-aware, so the rect —
                    // already in the corrected pixels — applies
                    // directly.
                    // 2026-12-06 (audit I-M8): rotate the FULL-RES
                    // source file, not the view's capped bitmap —
                    // the view's getFullResRotatedBitmap rotates
                    // its (now capped) original, which would save
                    // a 2048px crop instead of a full-res one.
                    val decoded = ImageCompressor
                        .decodeBoundedWithExif(inputFile!!)
                    if (decoded == null) {
                        runOnUiThread {
                            tvStatus.text =
                                "This photo is too large to save — try a smaller photo"
                            saving = false
                        }
                        return@Thread
                    }
                    val fullBmp = decoded.first
                    rotateReduced = decoded.second
                    val rotatedBmp = try {
                        val matrix = Matrix().apply { postRotate(rotation) }
                        Bitmap.createBitmap(
                            fullBmp, 0, 0, fullBmp.width, fullBmp.height, matrix, true
                        )
                    } catch (_: Throwable) {
                        null
                    }
                    try { fullBmp.recycle() } catch (_: Throwable) { }
                    if (rotatedBmp == null) {
                        runOnUiThread {
                            tvStatus.text =
                                "This photo is too large to save — try a smaller photo"
                            saving = false
                        }
                        return@Thread
                    }
                    if (rotateReduced && fullW > 0 && fullH > 0) {
                        // Scale the full-res rect into the
                        // reduced rotated temp (same rotated
                        // bounding-box formula as fullResScale).
                        val rad = Math.toRadians(rotation.toDouble())
                        val cos = kotlin.math.abs(kotlin.math.cos(rad)).toFloat()
                        val sin = kotlin.math.abs(kotlin.math.sin(rad)).toFloat()
                        val fullRotW = (fullW * cos + fullH * sin)
                            .coerceAtLeast(1f)
                        val fullRotH = (fullW * sin + fullH * cos)
                            .coerceAtLeast(1f)
                        val sx = rotatedBmp.width / fullRotW
                        val sy = rotatedBmp.height / fullRotH
                        effectiveRect = android.graphics.Rect(
                            (rect.left * sx).toInt(),
                            (rect.top * sy).toInt(),
                            (rect.right * sx).toInt(),
                            (rect.bottom * sy).toInt()
                        )
                    }
                    val tmp = File(cacheDir, "femilaa_rotated_${System.currentTimeMillis()}.png")
                    FileOutputStream(tmp).use { out ->
                        rotatedBmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                    }
                    try { rotatedBmp.recycle() } catch (_: Throwable) { }
                    tmp
                }
                val out = if (circleMode) {
                    // Transparent outer area saves as PNG; Blur /
                    // Color save as JPG (smaller).
                    val ext =
                        if (dpBackground == ImageCompressor.DpBackground.TRANSPARENT) "png" else "jpg"
                    File(cacheDir, "femilaa_dp_${System.currentTimeMillis()}.$ext")
                } else {
                    File(cacheDir, "femilaa_cropped_${System.currentTimeMillis()}.jpg")
                }
                val outcome = if (circleMode) {
                    // 2026-12-06 (audit I-H2): the rect is already
                    // in EXIF-corrected pixels — the preview bitmap
                    // is EXIF-aware now, and dpCircleRect decodes
                    // EXIF-aware too — so no mapRectForExif is
                    // needed any more (it only existed because the
                    // preview used to be raw while the save was
                    // corrected). A user-rotated source is a fresh
                    // PNG temp with no EXIF, so its pixels match
                    // the rect as well.
                    val size = minOf(
                        effectiveRect.width(), effectiveRect.height()
                    )
                    ImageCompressor.dpCircleRectOutcome(
                        sourceFile, out,
                        effectiveRect.left, effectiveRect.top, size,
                        dpBackground, dpBgColor
                    )
                } else {
                    ImageCompressor.cropOutcome(
                        sourceFile, out,
                        effectiveRect.left, effectiveRect.top,
                        effectiveRect.right, effectiveRect.bottom
                    )
                }
                val ok = outcome == ImageCompressor.LargeOutcome.FULL ||
                    outcome == ImageCompressor.LargeOutcome.REDUCED
                val reduced = rotateReduced ||
                    outcome == ImageCompressor.LargeOutcome.REDUCED
                runOnUiThread {
                    // C-4 (2026-12-06): worker thread finished after
                    // the user left — no preview dialog on a dead activity.
                    if (!isAlive()) return@runOnUiThread
                    saving = false
                    if (ok && reduced) {
                        tvStatus.text =
                            "Reduced size — photo was too large for full size"
                    }
                    if (ok) {
                        // v0.1.260 (audit M-I3): preview BEFORE save,
                        // like every sibling tool (Resize/Convert/Fit
                        // show FullPreviewDialog first; DP Adjust shows
                        // a zoomable preview). The crop used to save
                        // straight to Pictures with no chance to see
                        // the exact result. Save happens ONLY on the
                        // Save tap inside the preview; dismissing it
                        // saves nothing (the cache file is left for
                        // CacheManager to clean up).
                        // 2026-12-06 (audit I-M9): the Before
                        // dims / size / format describe the ORIGINAL
                        // photo, not the rotation temp. The old code
                        // passed the source file's raw bounds, so an
                        // EXIF-portrait photo showed 4032×3024 — and
                        // when rotation was applied, srcSize was the
                        // lossless PNG temp's size, so the shown
                        // "saved %" was inflated/meaningless. The
                        // displayed Before IMAGE stays the source
                        // file (the rotated photo, matching what the
                        // user framed); only its label numbers come
                        // from the original. Unrotated crops are
                        // unchanged (sourceFile IS the input there).
                        val input = inputFile ?: sourceFile
                        val srcSize = input.length()
                        val (beforeW, beforeH) = try {
                            val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                            BitmapFactory.decodeFile(input.absolutePath, b)
                            if (b.outWidth > 0 && b.outHeight > 0)
                                FileUtils.exifCorrectedDims(
                                    input.absolutePath, b.outWidth, b.outHeight
                                )
                            else b.outWidth to b.outHeight
                        } catch (_: Throwable) {
                            0 to 0
                        }
                        val savingPct = if (srcSize > 0) ((1.0 - out.length().toDouble() / srcSize.toDouble()) * 100.0).toInt().coerceIn(0, 100) else 0
                        val result = ImageCompressor.LevelResult(
                            label = if (circleMode) "DP Circle" else "Cropped",
                            format = ImageCompressor.formatOf(out),
                            quality = 0,
                            file = out,
                            size = out.length(),
                            savingPercent = savingPct
                        )
                        FullPreviewDialog(
                            this, sourceFile, result, srcSize,
                            ImageCompressor.formatOf(input),
                            beforeW, beforeH
                        ) {
                            // Save ONLY here — the user tapped Save
                            // in the preview.
                            val saved = MediaStoreSaver.save(
                                this, out, MediaStoreSaver.Kind.IMAGE, out.name,
                                ImageCompressor.formatOf(out).mime
                            )
                            if (saved != null) {
                                // Professional Saved popup on EVERY save
                                // (v0.1.124) — Crop / Fit to social / DP.
                                // v0.1.364 (M5): keep the reduced
                                // note visible after the save.
                                tvStatus.text = if (reduced) {
                                    "Done — saved at reduced size (photo was too large for full size)"
                                } else {
                                    ""
                                }
                                SavedDialog.show(
                                    this, out, saved,
                                    ImageCompressor.formatOf(out), inputFile
                                )
                            } else {
                                tvStatus.text = "Done, but couldn't save to Pictures — please try again"
                            }
                        }.show()
                    } else {
                        tvStatus.text =
                            if (outcome ==
                                ImageCompressor.LargeOutcome.FAILED_TOO_LARGE
                            ) "This photo is too large to save — try a smaller photo"
                            else "Crop failed — try again"
                    }
                }
            } catch (_: Throwable) {
                runOnUiThread { saving = false; tvStatus.text = "Crop failed — try again" }
            }
        }.start()
    }

    override fun onDestroy() {
        // v0.1.270 (C5): drop the in-use registration on a real
        // finish — but NOT on a configuration change, where the
        // new instance is created first and has already re-marked
        // the file (same pattern as WhatsAppOptimizeActivity).
        if (!isChangingConfigurations) {
            inputFile?.let { try { CacheManager.unmarkInUse(it) } catch (_: Throwable) { } }
        }
        super.onDestroy()
        cropView.release()
        bitmap?.recycle()
        bitmap = null
    }
}
