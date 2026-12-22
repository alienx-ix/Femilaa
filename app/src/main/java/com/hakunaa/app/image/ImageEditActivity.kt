package com.hakunaa.app.image

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.ImageView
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
import java.io.File
import java.io.FileOutputStream
import com.hakunaa.app.core.StatusBar

/**
 * Color Correction — full professional Adjust panel (v0.1.117).
 *
 * A row of tools (Auto, Exposure, Brightness, Contrast, Highlights,
 * Shade, Saturation, Vibrance, Color temp, Tone, Sharpness, Fading,
 * Vignette, Enhance, Dehaze) and one slider that controls the
 * selected tool. Every slider really changes the image via
 * ImageCompressor.adjustFull; the preview updates live as the
 * slider moves; Save writes the edited image. Rotate is kept.
 */
class ImageEditActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_IMAGE_URI = "image_uri"
    }

    private class ToolState(
        val name: String,
        val min: Int,
        val max: Int,
        val def: Int,
        var value: Int = def
    )

    private val tools = listOf(
        ToolState("Exposure", -100, 100, 0),
        ToolState("Brightness", -100, 100, 0),
        ToolState("Contrast", 50, 200, 100),
        ToolState("Highlights", -100, 100, 0),
        ToolState("Shade", -100, 100, 0),
        ToolState("Saturation", 0, 200, 100),
        ToolState("Vibrance", -100, 100, 0),
        ToolState("Color temp", -100, 100, 0),
        ToolState("Tone", -100, 100, 0),
        ToolState("Sharpness", 0, 100, 0),
        ToolState("Fading", 0, 100, 0),
        ToolState("Vignette", 0, 100, 0),
        ToolState("Enhance", 0, 100, 0),
        ToolState("Dehaze", 0, 100, 0)
    )

    private var bitmap: Bitmap? = null
    private var inputFile: File? = null
    /** The file adjustments start from (the original, or the Auto result). */
    private var baseFile: File? = null
    private var selectedTool = 1 // Brightness by default (index into tools).
    private var rotation = 0f
    /** True while a Save is running (2026-12-06, audit I-H8:
     *  a double-tap used to start two save threads). */
    private var saving = false
    /** True while an Auto enhance is running (2026-12-06, LOW:
     *  a second tap used to delete oldBase while the first run
     *  still referenced it, so the next Save failed). */
    private var autoRunning = false
    /** Saved state waiting to be applied once the bitmap loads
     *  (2026-12-06, audit I-M4 — the load is async). */
    private var pendingRestore: Bundle? = null
    /** Bitmaps retired by applyAuto while a preview thread may
     *  still hold them (2026-12-06, LOW): they are recycled only
     *  once no preview thread is in flight — recycling one
     *  mid-flight used to drop the preview silently (or crash
     *  the draw). Guarded by [previewLock]. */
    private val previewLock = Any()
    private var previewInFlight = 0
    private val pendingRecycle = mutableListOf<Bitmap>()
    // v0.1.200 instant preview: debounce + latest-only guard + the
    // currently displayed preview bitmap (recycled on replace).
    private val previewHandler = Handler(Looper.getMainLooper())
    private var previewGen = 0
    private var pendingPreview: Runnable? = null
    private var displayedPreview: Bitmap? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_image_edit)
        pendingRestore = savedInstanceState

        StatusBar.setup(this, true)
        findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar)
            .setNavigationOnClickListener { finish() }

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
                // v0.1.260 (audit H10): the preview is display-only
                // (edits are applied to the FILE, not this bitmap) —
                // decode capped at 2048px, not full-res. EXIF-aware
                // too, so a portrait photo shows upright.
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
                    baseFile = file
                    // v0.1.270 (C5): register the adopted input
                    // in-use so cleanExpired cannot delete it
                    // mid-session; dropped again in onDestroy.
                    try { CacheManager.markInUse(file) } catch (_: Throwable) { }
                    // 2026-12-06 (audit I-M5): restore the Auto
                    // result lost on process death — baseFile is the
                    // edit_auto_*.jpg temp, not the original. Only
                    // adopt it when it is really an Auto temp in
                    // this cache dir and still on disk; anything
                    // else falls back to the original input (never
                    // crash on a missing temp). Read BEFORE
                    // restoreEditState() below consumes the bundle.
                    var previewBmp = bmp
                    val autoPath = pendingRestore?.getString("auto_base")
                    if (autoPath != null) {
                        val autoFile = File(autoPath)
                        if (autoFile.exists() && autoFile.isFile &&
                            autoFile.name.startsWith("edit_auto_") &&
                            autoFile.parent == cacheDir.absolutePath
                        ) {
                            val autoBmp = FileUtils.decodeBitmapWithExif(autoPath, 2048)
                            if (autoBmp != null) {
                                baseFile = autoFile
                                previewBmp = autoBmp
                                try { CacheManager.markInUse(autoFile) } catch (_: Throwable) { }
                                if (previewBmp !== bmp) {
                                    try { bmp.recycle() } catch (_: Throwable) { }
                                }
                            }
                        }
                    }
                    bitmap = previewBmp
                    findViewById<ImageView>(R.id.ivPreview).setImageBitmap(previewBmp)
                    // 2026-12-06 (audit I-M4): restore the slider
                    // values, selected tool and rotation lost on
                    // process death.
                    restoreEditState()
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    Toast.makeText(this, "Couldn't open the image", Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        }.start()

        buildToolRow()
        selectTool(selectedTool)
        findViewById<SeekBar>(R.id.sbValue).setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val tool = tools[selectedTool]
                    tool.value = progress + tool.min
                    findViewById<TextView>(R.id.tvToolValue).text = tool.value.toString()
                    updatePreview()
                }

                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            }
        )
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnRotate)
            .setOnClickListener {
                rotation = (rotation + 90f) % 360f
                updatePreview()
            }
        findViewById<com.google.android.material.button.MaterialButton>(R.id.btnSave)
            .setOnClickListener { save() }
    }

    /** Chip pill, same shapes as the drawables it replaces
     *  (selected = bg_teal_button: 8dp teal; unselected =
     *  bg_search: 24dp white pill, 1dp #D9DEE6 outline), with
     *  colours chosen through AppTheme at creation — Light is
     *  exact, Dark gets the sampled surface/border instead of a
     *  white pill under the night-aware white chip text. */
    private fun chipBackground(selected: Boolean): GradientDrawable {
        val density = resources.displayMetrics.density
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            if (selected) {
                cornerRadius = 8f * density
                setColor(AppTheme.bg(0xFF00BFA5.toInt()))
            } else {
                cornerRadius = 24f * density
                setColor(AppTheme.bg(Color.WHITE))
                setStroke((1 * density).toInt(), AppTheme.border(0xFFD9DEE6.toInt()))
            }
        }
    }

    /** The tool chips row — Auto first, then every Adjust tool. */
    private fun buildToolRow() {
        val row = findViewById<LinearLayout>(R.id.toolRow)
        row.removeAllViews()
        val density = resources.displayMetrics.density
        // Auto: one-tap auto enhance.
        val auto = TextView(this).apply {
            text = "Auto"
            textSize = 14f
            setTypeface(null, android.graphics.Typeface.BOLD)
            gravity = Gravity.CENTER
            setPadding((16 * density).toInt(), (10 * density).toInt(), (16 * density).toInt(), (10 * density).toInt())
            setTextColor(getColor(R.color.femilaa_text))
            background = chipBackground(selected = false)
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
            lp.marginEnd = (8 * density).toInt()
            layoutParams = lp
        }
        auto.setOnClickListener { applyAuto() }
        row.addView(auto)
        for ((i, tool) in tools.withIndex()) {
            val chip = TextView(this).apply {
                text = tool.name
                textSize = 14f
                setTypeface(null, android.graphics.Typeface.BOLD)
                gravity = Gravity.CENTER
                setPadding((16 * density).toInt(), (10 * density).toInt(), (16 * density).toInt(), (10 * density).toInt())
                val selected = i == selectedTool
                setTextColor(
                    if (selected) getColor(android.R.color.white)
                    else getColor(R.color.femilaa_text)
                )
                background = chipBackground(selected)
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.marginEnd = (8 * density).toInt()
                layoutParams = lp
            }
            chip.setOnClickListener { selectTool(i) }
            row.addView(chip)
        }
    }

    private fun selectTool(index: Int) {
        selectedTool = index
        buildToolRow()
        val tool = tools[index]
        findViewById<TextView>(R.id.tvToolName).text = tool.name
        findViewById<TextView>(R.id.tvToolValue).text = tool.value.toString()
        // Offset range (0..max-min) so no SeekBar.setMin is needed (API 24 safe).
        val seek = findViewById<SeekBar>(R.id.sbValue)
        seek.max = tool.max - tool.min
        seek.progress = tool.value - tool.min
    }

    /** Current slider values as an AdjustParams. */
    private fun buildParams(): ImageCompressor.AdjustParams {
        val p = ImageCompressor.AdjustParams()
        for (t in tools) {
            when (t.name) {
                "Exposure" -> p.exposure = t.value.toFloat()
                "Brightness" -> p.brightness = t.value.toFloat()
                "Contrast" -> p.contrast = t.value / 100f
                "Highlights" -> p.highlights = t.value.toFloat()
                "Shade" -> p.shade = t.value.toFloat()
                "Saturation" -> p.saturation = t.value / 100f
                "Vibrance" -> p.vibrance = t.value.toFloat()
                "Color temp" -> p.temperature = t.value.toFloat()
                "Tone" -> p.tone = t.value.toFloat()
                "Sharpness" -> p.sharpness = t.value.toFloat()
                "Fading" -> p.fading = t.value.toFloat()
                "Vignette" -> p.vignette = t.value.toFloat()
                "Enhance" -> p.enhance = t.value.toFloat()
                "Dehaze" -> p.dehaze = t.value.toFloat()
            }
        }
        return p
    }

    /** Queue [bmp] for recycling once no preview thread is in
     *  flight (see pendingRecycle). Recycles immediately when
     *  nothing is in flight. Called on the main thread. */
    private fun retireBitmap(bmp: Bitmap?) {
        if (bmp == null) return
        synchronized(previewLock) {
            if (previewInFlight == 0) {
                try { bmp.recycle() } catch (_: Throwable) { }
            } else {
                pendingRecycle.add(bmp)
            }
        }
    }

    /** Recycle every retired bitmap, once no preview thread is
     *  in flight. Called when a preview thread finishes. */
    private fun recycleRetired() {
        val toRecycle: List<Bitmap>
        synchronized(previewLock) {
            if (previewInFlight != 0) return
            toRecycle = pendingRecycle.toList()
            pendingRecycle.clear()
        }
        for (b in toRecycle) {
            try { b.recycle() } catch (_: Throwable) { }
        }
    }

    /** 2026-12-06 (audit I-M4): restore the slider values, the
     *  selected tool and the rotation saved in
     *  onSaveInstanceState. A no-op on a fresh launch. */
    private fun restoreEditState() {
        val saved = pendingRestore ?: return
        pendingRestore = null
        val values = saved.getIntArray("tool_values")
        if (values != null) {
            for (i in tools.indices) {
                if (i < values.size) tools[i].value = values[i]
            }
        }
        selectedTool = saved.getInt("selected_tool", 1).coerceIn(0, tools.size - 1)
        rotation = saved.getFloat("rotation", 0f)
        selectTool(selectedTool)
        updatePreview()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // 2026-12-06 (audit I-M4): all 14 slider values, the
        // selected tool and the rotation are small state — save
        // them so process death does not lose the user's edits.
        // The image itself is re-derived from the intent extra.
        outState.putIntArray("tool_values", tools.map { it.value }.toIntArray())
        outState.putInt("selected_tool", selectedTool)
        outState.putFloat("rotation", rotation)
        // 2026-12-06 (audit I-M5): the Auto temp path — the cheap
        // slice that saves the Auto result across process death.
        // Only when an Auto result is actually the base; a plain
        // session saves nothing extra.
        val base = baseFile
        if (base != null && base != inputFile) {
            outState.putString("auto_base", base.absolutePath)
        }
    }

    /** Auto: run the one-tap auto enhance, then reset the sliders. */
    private fun applyAuto() {
        // 2026-12-06 (LOW): one Auto at a time — a second tap
        // used to delete oldBase while the first run still
        // referenced it, so the next Save failed. Also blocked
        // while a Save is running (Save reads baseFile).
        if (autoRunning || saving) return
        autoRunning = true
        val input = baseFile ?: run { autoRunning = false; return }
        val status = findViewById<TextView>(R.id.tvStatus)
        status.text = "Auto enhancing…"
        Thread {
            try {
                val out = File(cacheDir, "edit_auto_${System.currentTimeMillis()}.jpg")
                val ok = ImageCompressor.autoEnhance(input, out)
                runOnUiThread {
                    autoRunning = false
                    // 2026-12-06 (audit L-8): the flag above is
                    // cleared first — a dead activity must never
                    // leave Auto stuck — but no view is touched
                    // once the activity is gone.
                    if (!isAlive()) return@runOnUiThread
                    if (ok && out.exists()) {
                        // v0.1.260 (audit H10): preview only — decode
                        // capped at 2048px, not full-res.
                        val bmp = FileUtils.decodeBitmapWithExif(out.absolutePath, 2048)
                        if (bmp != null) {
                            // v0.1.260 (audit L-I4): recycle the
                            // previous source bitmap before replacing
                            // it, and drop the previous Auto temp file
                            // (never the original input copy). The
                            // pending preview is cancelled + its
                            // generation bumped first, so no in-flight
                            // preview thread can draw from the bitmap
                            // being recycled (its stale post is
                            // dropped by the gen check anyway).
                            // 2026-12-06 (LOW): the old bitmap is
                            // RETIRED, not recycled outright — a
                            // preview thread that already captured it
                            // may still be reading its pixels; it is
                            // recycled once that thread finishes.
                            pendingPreview?.let { previewHandler.removeCallbacks(it) }
                            previewGen++
                            val oldBitmap = bitmap
                            val oldBase = baseFile
                            baseFile = out
                            bitmap = bmp
                            retireBitmap(oldBitmap)
                            if (oldBase != null && oldBase != inputFile) {
                                // 2026-12-06 (audit L-7): drop the
                                // in-use mark before deleting the
                                // retired Auto temp.
                                try { CacheManager.unmarkInUse(oldBase) } catch (_: Throwable) { }
                                try { oldBase.delete() } catch (_: Throwable) { }
                            }
                            // 2026-12-06 (audit L-7): the new Auto
                            // temp is a live result file — mark it
                            // in-use (it exists: ok && out.exists()
                            // above); unmarked on destroy / replace.
                            try { CacheManager.markInUse(out) } catch (_: Throwable) { }
                            displayedPreview?.recycle()
                            displayedPreview = null
                            for (t in tools) t.value = t.def
                            selectTool(selectedTool)
                            findViewById<ImageView>(R.id.ivPreview).setImageBitmap(bmp)
                            status.text = "Auto applied — adjust further if you like"
                        } else {
                            status.text = "Auto failed — try again"
                        }
                    } else {
                        status.text = "Auto failed — try again"
                    }
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    autoRunning = false
                    if (!isAlive()) return@runOnUiThread
                    status.text = "Auto failed — try again"
                }
            }
        }.start()
    }

    /**
     * Instant preview (v0.1.200): the old version wrote the preview to
     * a JPEG file, ran the file-based adjustFull, then decoded it back
     * — on EVERY slider move, with no debounce, so threads piled up
     * and the preview lagged ~5s behind the slider. Now the adjust
     * runs IN-MEMORY on the 800px preview (ImageCompressor.adjustBitmap
     * — the exact same math as Save, no file I/O), slider moves are
     * debounced 40ms, and only the NEWEST slider position is ever
     * shown (stale results are dropped, never displayed).
     */
    private fun updatePreview() {
        pendingPreview?.let { previewHandler.removeCallbacks(it) }
        val gen = ++previewGen
        val runnable = Runnable {
            val bmp = bitmap ?: return@Runnable
            val params = buildParams()
            val rot = rotation
            // 2026-12-06 (LOW): counted on the MAIN thread, before
            // the worker starts — applyAuto's retire (also main
            // thread) sees the count and defers recycling the
            // bitmap this thread is about to read.
            synchronized(previewLock) { previewInFlight++ }
            Thread {
                try {
                    var preview = Bitmap.createScaledBitmap(
                        bmp, 800, (800f * bmp.height / bmp.width).toInt(), true
                    )
                    if (rot != 0f) {
                        val matrix = Matrix()
                        matrix.postRotate(rot)
                        val rotated = Bitmap.createBitmap(
                            preview, 0, 0, preview.width, preview.height, matrix, true
                        )
                        preview.recycle()
                        preview = rotated
                    }
                    val adjusted = ImageCompressor.adjustBitmap(preview, params)
                    preview.recycle()
                    runOnUiThread {
                        if (gen == previewGen) {
                            val old = displayedPreview
                            displayedPreview = adjusted
                            findViewById<ImageView>(R.id.ivPreview).setImageBitmap(adjusted)
                            old?.recycle()
                        } else {
                            adjusted.recycle()
                        }
                    }
                } catch (_: Throwable) {
                } finally {
                    synchronized(previewLock) { previewInFlight-- }
                    recycleRetired()
                }
            }.start()
        }
        pendingPreview = runnable
        previewHandler.postDelayed(runnable, 40)
    }

    /** C-4 pattern (2026-12-06, audit L-8): this activity's
     *  worker threads post only toasts / status text, never
     *  dialogs — no BadToken risk was found — but the posts are
     *  still guarded so a finished activity is never touched.
     *  There is genuinely no dialog site here to guard. */
    private fun isAlive(): Boolean = !isDestroyed && !isFinishing

    private fun save() {
        // 2026-12-06 (audit I-H8): one Save at a time — a
        // double-tap used to start two save threads and publish
        // the same result twice. Also blocked while Auto is
        // running (Auto replaces baseFile mid-save otherwise).
        if (saving || autoRunning) return
        val input = baseFile ?: return
        saving = true
        val params = buildParams()
        val status = findViewById<TextView>(R.id.tvStatus)
        status.text = "Saving…"
        Thread {
            try {
                // Apply rotation first, then the adjustments.
                // 2026-12-06 (audit L-2): the rotation intermediate
                // is a lossless PNG temp, not JPEG 92 — the old
                // rotate() (JPEG 92) + adjustFull (JPEG 90) was a
                // double lossy encode, the same flaw Crop fixed with
                // its PNG temp. Same pixels as rotate() (EXIF-aware
                // decode + the same matrix rotation); only the
                // intermediate format changed. The temp is deleted below,
                // exactly as the old JPEG temp was.
                var working = input
                // v0.1.364 (M5): a huge photo's rotation decode
                // is bounded (was full-decode + rotated copy,
                // ~1.6 GB at 200 MP); reduced is reported with
                // the save result, never silent. A rotation
                // that cannot be applied fails the save instead
                // of silently saving the unrotated photo.
                var rotateReduced = false
                var rotateFailed = false
                if (rotation != 0f) {
                    val rotatedBmp = try {
                        ImageCompressor.decodeBoundedWithExif(input)
                            ?.let { decoded ->
                            rotateReduced = decoded.second
                            val src = decoded.first
                            try {
                                val matrix = Matrix().apply { postRotate(rotation) }
                                Bitmap.createBitmap(
                                    src, 0, 0, src.width, src.height, matrix, true
                                )
                            } catch (_: Throwable) {
                                null
                            } finally {
                                try { src.recycle() } catch (_: Throwable) { }
                            }
                            }
                    } catch (_: Throwable) {
                        null
                    }
                    if (rotatedBmp != null) {
                        val rotated = File(cacheDir, "edit_rotated_${System.currentTimeMillis()}.png")
                        var wrote = false
                        try {
                            FileOutputStream(rotated).use { out ->
                                rotatedBmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                            }
                            wrote = rotated.exists() && rotated.length() > 0
                        } catch (_: Throwable) { }
                        try { rotatedBmp.recycle() } catch (_: Throwable) { }
                        if (wrote) working = rotated
                        else {
                            try { rotated.delete() } catch (_: Throwable) { }
                            rotateFailed = true
                        }
                    } else {
                        rotateFailed = true
                    }
                }
                if (rotateFailed) {
                    runOnUiThread {
                        saving = false
                        if (isAlive()) {
                            status.text =
                                "This photo is too large to save — try a smaller photo"
                        }
                    }
                    return@Thread
                }
                val out = File(cacheDir, "femilaa_edited_${System.currentTimeMillis()}.jpg")
                val outcome = ImageCompressor.adjustFull(working, out, params)
                val ok = outcome == ImageCompressor.AdjustOutcome.FULL ||
                    outcome == ImageCompressor.AdjustOutcome.REDUCED
                if (working != input) {
                    try { working.delete() } catch (_: Throwable) { }
                }
                runOnUiThread {
                    saving = false
                    // 2026-12-06 (audit L-8): the flag above is
                    // cleared first — a dead activity must never
                    // leave Save stuck — but no view is touched
                    // once the activity is gone.
                    if (!isAlive()) return@runOnUiThread
                    if (ok) {
                        val saved = MediaStoreSaver.save(
                            this, out, MediaStoreSaver.Kind.IMAGE, out.name,
                            ImageCompressor.formatOf(out).mime
                        )
                        status.text = when {
                            saved == null ->
                                "Done, but couldn't save to Pictures — please try again"
                            outcome == ImageCompressor.AdjustOutcome.REDUCED ||
                                rotateReduced ->
                                "Done — saved at reduced size (photo was too large for full size)"
                            else ->
                                "Done — edited image saved to Pictures/Femilaa"
                        }
                    } else {
                        // v0.1.363: graceful message for extremely
                        // large photos instead of a plain failure.
                        status.text =
                            if (outcome ==
                                ImageCompressor.AdjustOutcome.FAILED_TOO_LARGE
                            ) "This photo is too large to save — try a smaller photo"
                            else "Save failed — try again"
                    }
                }
            } catch (_: Throwable) {
                runOnUiThread {
                    saving = false
                    if (!isAlive()) return@runOnUiThread
                    status.text = "Save failed — try again"
                }
            }
        }.start()
    }

    override fun onDestroy() {
        pendingPreview?.let { previewHandler.removeCallbacks(it) }
        // v0.1.270 (C5): drop the in-use registration on a real
        // finish — but NOT on a configuration change, where the
        // new instance is created first and has already re-marked
        // the file (same pattern as WhatsAppOptimizeActivity).
        if (!isChangingConfigurations) {
            inputFile?.let { try { CacheManager.unmarkInUse(it) } catch (_: Throwable) { } }
            // 2026-12-06 (audit L-7): the Auto temp too — same
            // pattern as the input (the new instance re-marks it
            // on adopt, I-M5 restore).
            baseFile?.let { b ->
                if (b != inputFile) {
                    try { CacheManager.unmarkInUse(b) } catch (_: Throwable) { }
                }
            }
        }
        displayedPreview?.recycle()
        bitmap?.recycle()
        synchronized(previewLock) {
            for (b in pendingRecycle) {
                try { b.recycle() } catch (_: Throwable) { }
            }
            pendingRecycle.clear()
        }
        super.onDestroy()
    }
}
